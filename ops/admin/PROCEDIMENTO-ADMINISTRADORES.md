# Procedimento: administradores internos do Nekkora Admin

NEKKORA-ADMIN-001, etapa E1. Migration 082 (identidade administrativa). Script: `ops/admin/admin-operador.sh`.

**Estado:** laboratório em uso desde a E1. **Produção preparada pela PUBLICACAO-003** (destino `producao`, seção 6). Ela só é usada depois que a titular autorizar a habilitação do Admin em produção; até lá, a API de produção não recebe `NEKKORA_ADMIN`.

## Princípios
- **Único caminho:** criar, mudar permissões, desativar e recuperar administradores só acontece por este procedimento. A API e o aplicativo não cadastram ninguém e não têm rota para isso.
- **Separação dos clientes:** administradores não são usuários da Platform. O mesmo e-mail pode existir como cliente e como administrador, com senhas, fatores e sessões independentes.
- **Quem executa:**
  - o script conecta pelo socket local do container PostgreSQL como administrador do cluster, pelo mesmo caminho do `migrar.sh`;
  - cada ato roda numa transação com `SET LOCAL ROLE migrador_nekkora`. Esse papel só tem `EXECUTE` nas funções `admin_op_*`, então nenhuma instrução do ato roda como superusuário;
  - o banco confirma o destino pelo `cluster_name`: o script recusa o cluster de produção no destino `laboratorio` e exige `nekkora-producao` no destino `producao`.
- **Registro:** cada ato exige executor, chamado e motivo (de 10 a 1000 caracteres). O banco grava tudo em `admin_events`, com fonte `procedimento` e o usuário do sistema operacional, e esse histórico não pode ser alterado nem apagado. O script grava ainda uma evidência por ato em `evidencias-admin/`, com o SHA-256 do arquivo.
- **Segredos:** nada de senha, segredo, token ou código de ativação em log, chamado ou evidência.
- **Código de ativação em produção:** é gerado no computador de quem entrega, com `ops/admin/gerar-codigo-ativacao.sh`. O servidor recebe só o SHA-256, em `NEKKORA_ADMIN_CODIGO_SHA256`. O código nunca passa pelo SSM, pelos logs do servidor, por conversas nem por relatórios (seção 6).

## Permissões (matriz D4)

| Permissão | Libera | Confirmação recente |
|---|---|---|
| `admin.metrics.read` | Visão geral | não |
| `admin.users.read` | Busca e ficha de usuário | não |
| `admin.licenses.read` | Consulta de licenças | não |
| `admin.licenses.write` | Conceder, renovar e encerrar licença | sim |
| `admin.access.password` | Iniciar recuperação de senha de cliente | sim |
| `admin.access.mfa` | Iniciar recuperação de MFA de cliente | sim |
| `admin.audit.read` | Auditoria administrativa | não |
| `admin.organizations.approve` | Aprovar organização que aguarda aprovação (ADMIN-005; na ficha do usuário, que exige também `admin.users.read`) | sim |

Minha sessão (ver, encerrar, trocar a própria senha) vale para todo administrador. Na E1, só Minha sessão existe; as outras permissões passam a ter efeito nas etapas seguintes.

## Comandos
No laboratório (padrão), defina o container: `export NEKKORA_PG_CONTAINER=<container postgres do laboratório>`. Para produção, veja a seção 6.

```
admin-operador.sh consultar         <e-mail>
admin-operador.sh provisionar       <e-mail> <nome> <permissões> <executor> <chamado> <motivo>
admin-operador.sh permissoes        <e-mail> <permissões> <executor> <chamado> <motivo>
admin-operador.sh desativar         <e-mail> <executor> <chamado> <motivo>
admin-operador.sh reemitir-ativacao <e-mail> <executor> <chamado> <motivo>
admin-operador.sh reativar-acesso   <e-mail> <executor> <chamado> <motivo>
```

As permissões são separadas por vírgula, por exemplo `admin.metrics.read,admin.audit.read`.

## 1. Provisionar
1. Confirme no chamado quem pediu, quem autorizou e quais permissões a pessoa precisa.
2. Rode `provisionar`. O script gera o **código de ativação** no seu terminal e o mostra uma única vez. O banco recebe só o SHA-256 do código.
3. Entregue o código à pessoa pelo canal combinado (D6). Nunca por e-mail nem no chamado. O código vale 24 horas e uma única vez.
4. A pessoa abre o Nekkora Admin e escolhe **Ativar acesso**. Ela informa o e-mail e o código, define a senha e cadastra o autenticador, recebendo então os 10 códigos de recuperação. A ativação termina pedindo um login normal.
5. Rode `consultar` e confira que a situação é "ativo" e o fator está "confirmado".

**Se o código venceu ou se perdeu antes da ativação:** rode `reemitir-ativacao`. O código anterior deixa de valer.

## 2. Mudar permissões
Rode `permissoes` com o conjunto completo desejado. As permissões retiradas ficam registradas como revogadas, e nada é apagado.

As permissões são lidas em cada chamada da sessão. Uma retirada vale na próxima ação do administrador, sem precisar de novo login.

## 3. Desativar
Rode `desativar`. O efeito é definitivo:
- na mesma transação, todas as sessões abertas são encerradas e os códigos de ativação pendentes são revogados;
- a próxima chamada do aplicativo recebe 401 e volta ao login, e o login passa a ser recusado.

Para a pessoa voltar, provisione **outra** identidade com o mesmo e-mail. A desativada fica no histórico.

## 4. Recuperação de emergência de um administrador
Use quando um administrador ativo perdeu o autenticador **e** os códigos de recuperação, ou quando o acesso dele pode ter sido comprometido.

**Se ele ainda tem um código de recuperação:** não use este procedimento. No login, ele escolhe "Usar código de recuperação" e entra numa sessão restrita, que só cadastra um novo autenticador (D5). Ao concluir, faz um novo login.

**Antes de executar:**
- confirme a identidade de quem pede por um canal já conhecido (não pelo canal do próprio pedido);
- registre no chamado quem confirmou e como.

**Execução:** rode `reativar-acesso`. Numa única transação, o banco:
1. encerra todas as sessões;
2. invalida o fator, os códigos de recuperação e a senha;
3. revoga as ativações pendentes;
4. emite um novo código de ativação.

O administrador volta à situação "provisionado" e refaz a ativação completa, com senha e autenticador novos.

**Garantias:**
- **Um único administrador basta:** o procedimento não depende de sessão administrativa aberta nem de outro administrador.
- **Sem senha compartilhada:** não existe conta de emergência nem senha fixa compartilhada.
- **Sem autoatendimento:** uma sessão que ainda não concluiu o MFA (de ativação ou restrita) não troca o próprio fator por outro caminho. A sessão completa também não troca o fator.

## 5. Conferências depois de cada ato
- `consultar <e-mail>` mostra situação, permissões, fator, sessões abertas e ativação pendente, sem hashes.
- No banco do laboratório, como migrador: `SELECT event_type, executor, ticket, occurred_at FROM admin_events WHERE admin_id = ...`.

## 6. Produção (PUBLICACAO-003)

Pré-requisitos, todos com autorização da titular:
- migrations 082–084 aplicadas em produção, com elevação;
- `NEKKORA_ADMIN=true`, `NEKKORA_ADMIN_AMBIENTE=producao` e chaves de MFA **próprias** do Admin (segredo separado no Secrets Manager);
- acesso de rede restrito à API administrativa, conforme a decisão da titular. A borda pública (CloudFront) responde 404 em `/api/admin/`.

O procedimento só mexe no banco. Ele pode rodar antes da habilitação da API; nesse caso, a ativação espera a API.

### 6.1 Provisionar em produção
1. **No computador de quem vai entregar o código** (a titular), no próprio terminal, nunca por SSM nem por um assistente:
   `bash ops/admin/gerar-codigo-ativacao.sh`
   - o **código** fica só nesse terminal e vai para a pessoa pelo canal combinado (D6);
   - o **SHA-256** é a única coisa que segue para o servidor.
2. **No host de produção** (SSM), na pasta da revisão ativa:
   ```
   NEKKORA_ADMIN_DESTINO=producao NEKKORA_ADMIN_CODIGO_SHA256=<sha-256 do passo 1>      ops/admin/admin-operador.sh provisionar <e-mail> <nome> <permissões> <executor> <chamado> <motivo>
   ```
   - o script não gera nem mostra código em produção, e recusa rodar sem o hash;
   - a evidência vai para `/srv/nekkora/evidencias-admin/` (volume de dados, `700`).
3. A pessoa ativa no Nekkora Admin (destino Produção) com o código: define a senha, cadastra o autenticador e guarda os 10 códigos de recuperação. Os códigos de recuperação só aparecem no aplicativo dela.
4. `NEKKORA_ADMIN_DESTINO=producao ops/admin/admin-operador.sh consultar <e-mail>`: situação "ativo" e fator "confirmado".

`reemitir-ativacao` e `reativar-acesso` seguem o mesmo modelo: um código novo gerado no passo 1 e só o hash no servidor.

### 6.2 Permissões mínimas
Dê só o que a pessoa vai usar. Para a conferência da publicação: `admin.metrics.read,admin.users.read`; acrescente `admin.access.password` só se ela for iniciar recuperação de senha de cliente.

`admin.organizations.approve` (ADMIN-005) é concedida à parte, só a quem vai aprovar organizações, sempre junto com `admin.users.read` (a ação fica na ficha do usuário). A aprovação ainda depende da chave `NEKKORA_ADMIN_APROVACAO_ORGANIZACOES`, desligada por padrão: com ela desligada, a ficha mostra a situação, mas a ação não aparece e a API recusa.

### 6.3 Habilitação da aprovação de organizações (ADMIN-005)
Cada passo precisa de autorização da titular. A publicação do código não habilita nada sozinha.

1. **Migrations, em ordem numérica.** A publicação da SEGURANCA-001 #142 (086: índices, sem elevação) vem **antes da #148 ou junto dela**. A 087 tem elevação, como a 085, e é aplicada depois da 086.
   - **Exigência operacional desta entrega.** O ensaio local em ordem inversa foi só diagnóstico e não autoriza publicar a 087 antes da 086.
   - O `migrar.sh atualizar` aplica só de ATUAL+1 em diante. Uma 086 que chegasse depois da 087 seria pulada.
   - A trava contra lacunas na sequência está proposta na Infra (`migrar.sh` recusa antes de qualquer ação). Até ela ser publicada, a conferência é manual: a revisão publicada tem 001..087 sem lacuna.
2. **Revisão da API com a 087, chave desligada.** A `NEKKORA_ADMIN_APROVACAO_ORGANIZACOES` fica ausente ou `false` (padrão). A ficha passa a mostrar a situação das organizações, mas não oferece a aprovação.
3. **Permissão.** O comando `permissoes` **substitui o conjunto inteiro**.
   - Para uma conta que já tem as sete permissões anteriores, informe as **oito**:
     `admin.access.mfa,admin.access.password,admin.audit.read,admin.licenses.read,admin.licenses.write,admin.metrics.read,admin.organizations.approve,admin.users.read`.
   - Informar só a permissão nova **retira as outras sete**.
   - Antes da 087, o banco recusa a permissão nova.
   - Confira com `consultar` que as oito aparecem.
4. **Chave ligada** só com uma autorização própria. A capacidade da aprovação é fixa (50 máquinas, 5 execuções simultâneas, 50 pendentes, sem limiar de alerta).
5. **Aplicativo.** O Nekkora Admin precisa de uma versão com a ADMIN-005. A instalação é manual, nunca por atualização automática.

### 6.4 Futuro
Quando o IdP corporativo e a CA operacional existirem, o caminho pode passar para a `nekkora-ops`, com certificado de 15 minutos.
