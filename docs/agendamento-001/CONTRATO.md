# AGENDAMENTO-001: Agendamentos de execuções remotas

Este é o contrato da API. As decisões estão em `agendamento-001/PROPOSTA.md` (D1 a D7, decididas pela titular em 01/12/2026).

## 0. Escopo

**Muda:** a Platform API e a Web.

**Não muda:** o Client e o Agent anterior. O Client recebe uma solicitação remota comum e não sabe nada de recorrência nem de calendário.

**O modelo antigo não participa.** Estas peças são ligadas à tabela `executions` do modelo anterior, nunca foram usadas pela aplicação e não são lidas, alteradas nem reaproveitadas:
- as tabelas `automation_schedules`, `automation_schedule_revisions` e `automation_schedule_occurrences` (009/010);
- os papéis `nekkora_scheduler` e `nekkora_scheduler_owner` (012);
- as funções `process_schedule_occurrence` e `create_schedule_occurrence` (012).

## 1. Chave

Os valores entre parênteses são os padrões.

| Variável | Uso |
|---|---|
| `NEKKORA_AGENDAMENTOS` | Liga os agendamentos (padrão **false**). Só vale com `NEKKORA_EXECUCAO_REMOTA`. |
| `NEKKORA_AGENDAMENTOS_CICLO_SEGUNDOS` | Intervalo do ciclo (15; de 5 a 300; 0 desliga só o ciclo). |
| `NEKKORA_AGENDAMENTOS_TOLERANCIA_SEGUNDOS` | Atraso máximo do processamento normal (60). |
| `NEKKORA_AGENDAMENTOS_OFERTA_MINUTOS` | Até quanto tempo **depois do horário previsto** a máquina pode buscar a oferta (5). |

**Com a chave desligada:**
- as rotas respondem 404 `schedules_unavailable`;
- `/me` traz `schedulesAvailable: false`, e a tela esconde "Agendamentos";
- o ciclo não existe.

Os agendamentos que já existirem continuam no banco e não disparam.

## 2. Permissões e responsável

**Permissões (D2):**
- **Ler:** `automation_schedule.read` no ambiente da automação.
- **Prévia e gestão:** `automation_schedule.manage` e também `automation.execute` no ambiente.

Hoje isso vale para ORG_ADMIN e WORKSPACE_ADMIN. O OPERATOR continua só com a execução manual, e as pessoas externas não têm sessão na organização. Sem a permissão, a resposta é 404, a convenção de visibilidade da API.

**Confirmação de identidade (D4):** é exigida nos seis atos de gestão (criar, editar, pausar, reativar, excluir e assumir a responsabilidade), pelo mecanismo da sessão. Nenhuma ocorrência automática pede confirmação, e nenhuma senha, sessão ou código é guardado.

**Responsável:**
- É quem criou o agendamento. Ele vira o `requested_by_membership_id` de cada solicitação automática, e o banco reconfere a permissão dele (046).
- Só muda pela ação explícita "assumir a responsabilidade", com trilha. Editar, pausar e excluir não transferem.

**Perda de autorização do responsável (D3):**
- **Quando acontece:** o vínculo ou o papel deixam de valer, ou a pessoa perde `automation_schedule.manage` ou `automation.execute` no ambiente.
- **O que o ciclo faz:**
  - registra a ocorrência como **não iniciada**, com o motivo `RESPONSIBLE_UNAUTHORIZED`;
  - **pausa o agendamento automaticamente** (`pauseReason = RESPONSIBLE_UNAUTHORIZED`);
  - grava o ato `AUTO_PAUSED` na trilha, sem pessoa.
- **Restaurar o acesso não reativa o agendamento.** Outra pessoa autorizada assume e depois reativa, as duas coisas de forma explícita.

## 3. Configuração e cálculo

**Recorrência:**
- `ONCE`: data e horário.
- `DAILY`: o horário, todo dia.
- `WEEKLY`: os dias (`MONDAY` a `SUNDAY`, pelo menos um) e o horário.

**Horário e fuso:**
- O horário é guardado em minutos. A data e o horário são **locais**, no fuso **IANA** do agendamento (D6).
- Deslocamento fixo é recusado: `UTC-3`, `-03:00` e `Etc/GMT+3`, por exemplo.
- Os instantes ficam em UTC.

**A API é a autoridade do cálculo** (`ScheduleCalendar`). A Web mostra a resposta da prévia. As regras são estas:
- A próxima ocorrência é o próximo horário válido **depois** do instante da ativação ou do salvamento. Uma ocorrência `ONCE` no passado é recusada (`IN_PAST`).
- Horário local **inexistente** (o relógio adianta): a ocorrência daquele dia é registrada como não iniciada, com `NONEXISTENT_LOCAL_TIME`.
- Horário local **repetido** (o relógio atrasa): gera uma única ocorrência, na primeira correspondência.

**Versão fixa:** o agendamento usa uma versão publicada específica. Publicar outra não muda o agendamento.

**Referências (D7):** a revisão guarda duas referências, sem caminhos e sem segredos:
- o Python escolhido para a automação naquela máquina (o identificador da instalação e a versão);
- no ambiente por execução, o **aceite vigente** (`managed_authorization_id`).

**Salvar não instala nem autoriza nada.** Se faltar a autorização da versão, o Python, o aceite ou a licença, a gravação é recusada. A prévia diz o que falta.

## 4. O ciclo

O ciclo roda dentro da API. Ele lê a fila `remote_schedule_queue` sem contexto de organização: essa fila só guarda identificadores e o instante da próxima ocorrência, como a 055. Depois, entra em cada organização, até 50 agendamentos por rodada.

Cada agendamento é travado com `FOR UPDATE SKIP LOCKED`. Por isso, duas instâncias nunca tratam o mesmo agendamento ao mesmo tempo, e uma pausa ou edição em andamento não fica esperando o ciclo.

**Cada ocorrência vencida é tratada nesta ordem:**
1. Horário inexistente: `NONEXISTENT_LOCAL_TIME`.
2. Mais de 60 s depois do previsto: `MISSED`. Nada é disparado em atraso. Depois de uma parada longa, cada ocorrência perdida fica registrada e a próxima é a futura.
3. O responsável perdeu a autorização: `RESPONSIBLE_UNAUTHORIZED`, com a pausa automática da seção 2.
4. A organização está bloqueada pela Nekkora: `ORGANIZATION_HELD`. Isso é conferido aqui, explicitamente, e de novo dentro da solicitação e pelo banco.
5. A solicitação anterior **do mesmo agendamento** ainda está pendente ou executando: `OVERLAP`. A automação não é travada.
6. Se nada disso impedir, a solicitação é criada por `RemoteExecutionService.requestScheduled`, o **mesmo núcleo** da solicitação manual (`createRequest`). As exigências e a gravação são as mesmas, na mesma ordem: versão publicada, licença, pacote, dependências, máquina, autorização da versão, Python, aceite e fila.
   - Qualquer recusa vira não iniciada, com o motivo da recusa.
   - Se o Python ou o aceite forem diferentes do que foi salvo (ou tiverem sido revogados, ou estiverem desatualizados, ou fora do inventário), o motivo é `PYTHON_CHANGED` ou `ACCEPTANCE_CHANGED`. Nada é adotado em silêncio: há uma **pausa automática** com `pauseReason = REVIEW_REQUIRED`.

**Uma ocorrência `ONCE` já tratada** (solicitada ou impedida) passa a `ENDED`.

**Prazo de admissão (D5):** a oferta vale até `horário previsto + 5 min`, no `offer_valid_until`, que não pode ser alterado. Depois disso, a tentativa expira como não iniciada e **não é oferecida** ao Client. Por isso, uma máquina desligada não executa o agendamento depois, quando reconectar.

Limitação: depois que a máquina pega a oferta, o recebimento e o início não conferem esse prazo. Isso é do canal da máquina (046/RemoteDelivery) e não foi alterado. O preparo do ambiente por execução também atrasa o início. A tela diz que a tolerância não garante o início exato.

## 5. Garantias

| Garantia | Como é obtida |
|---|---|
| A Platform não cria duas solicitações para a mesma ocorrência | A ocorrência é única por (agendamento, instante previsto). A ocorrência e a solicitação são gravadas na **mesma transação**. A `requestKey` é derivada do agendamento e do instante: se a mesma ocorrência for repetida, cai na chave única da 046. |
| Reiniciar o servidor ou ter duas instâncias não duplica | É a mesma garantia acima, com `SKIP LOCKED`. |
| Uma resposta incerta não causa reenvio cego | Não há resposta entre a Platform e ela mesma: a transação grava as duas coisas ou nenhuma. Se o commit for incerto, a ocorrência já gravada não é refeita. |
| Edições concorrentes são detectadas | `expectedRevision` é obrigatório na edição. Se a revisão mudou, a resposta é 409 `schedule_changed`. |
| Pausa ou exclusão durante um disparo dá resultado consistente | Os dois travam a mesma linha. O que for confirmado primeiro vale, e a trilha registra. |

Não há promessa de execução "exatamente uma vez" na máquina.

## 6. Dados (078, sem elevação)

| Tabela | O que guarda |
|---|---|
| `remote_schedules` | O agendamento: nome, situação (ACTIVE, PAUSED, ENDED, DELETED), motivo da pausa, responsável, revisão vigente e próxima ocorrência. |
| `remote_schedule_revisions` | A configuração de cada revisão. Não muda depois de gravada. |
| `remote_schedule_occurrences` | Cada ocorrência tratada. Não muda depois de gravada. A configuração usada é a revisão daquele momento. |
| `remote_schedule_events` | A trilha. O ator é a pessoa, ou nenhum quando é o agendador. |
| `remote_schedule_queue` | Fila sem contexto, só com identificadores e instantes. |

Todas as tabelas têm RLS por organização (forçado), não aceitam DELETE e guardam o histórico quando o agendamento é excluído. Nenhuma alteração é feita em `remote_executions` nem em `remote_attempts`: a origem "Agendamento" é lida a partir da ocorrência.

## 7. Rotas

| Método | Rota | Para quê |
|---|---|---|
| GET | `/o/{org}/schedules/automations?q=&workspaceId=` | A página Agendamentos. |
| GET, POST | `/o/{org}/automations/{a}/schedules` | Listar e criar. |
| POST | `/o/{org}/automations/{a}/schedules/preview` | Validar e calcular, sem gravar. |
| GET, PUT, DELETE | `/o/{org}/schedules/{s}` | Ler, editar (com `expectedRevision`) e excluir. |
| POST | `/o/{org}/schedules/{s}/pause`, `/resume`, `/take-responsibility` | Pausar, reativar e assumir a responsabilidade. |
| GET | `/o/{org}/schedules/{s}/occurrences?before=&limit=` | O histórico. |
| GET | `/o/{org}/schedules/{s}/events` | A trilha. |

**Origem nas leituras:**
- a execução remota traz `origin: {kind: SCHEDULE, scheduleId, scheduleName, occurrenceId, scheduledFor}` quando veio de um agendamento;
- a atividade (tela Execuções) traz `schedule: {id, name}`.

**Códigos de erro novos:**
- `schedules_unavailable` (404);
- `schedule_invalid` (400);
- `schedule_not_activatable` (409);
- `schedule_changed` (409).
