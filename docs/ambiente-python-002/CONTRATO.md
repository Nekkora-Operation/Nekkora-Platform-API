# AMBIENTE-PYTHON-002 — dependências Python por versão e o requirements.txt do pacote (contrato)

Decisões da titular de 30/11/2026 (D1–D4): `ambiente-python-002/PROPOSTA.md` (fora do repositório). Vem depois da
AMBIENTE-PYTHON-001 (`docs/ambiente-python-001/CONTRATO.md`, migration 076), que continua valendo inteira.

## 0. Regras
- **D1, por versão.** A declaração e as revisões dela pertencem à **versão**. Declarar na versão 2 não muda a lista, a
  revisão aplicável nem o aceite do ambiente por execução da versão 1.
- **D2, as do pacote são fixas.** As dependências do manifesto (ou descritor) do pacote da versão não são editadas nem
  removidas na Platform; mudá-las exige outro pacote. Só as **acrescentadas na Platform** se editam e removem.
- **D3, importação integral.** Uma linha inválida ou um conflito bloqueia a confirmação; a lista atual fica como está até a
  confirmação.
- **Leitura estática.** O `requirements.txt` é lido como texto (`RequirementsText`, as mesmas regras e vetores do Client).
  Nada é executado, instalado ou buscado.

## 1. Banco: migration `077_dependencias_por_versao.sql` (candidata)
| Mudança | Conteúdo |
|---|---|
| `automation_runtime_requirements.automation_version_id` | NULL = declaração **da automação** (as de antes da 077); preenchido = declaração **só desta versão** |
| `automation_runtime_requirements.items` | só na declaração por versão: `[{"dependency", "origin"}]`, na ordem de `dependencies`; origem `PACKAGE_FILE` (adotada do requirements.txt do pacote), `IMPORT`, `MANUAL` ou `AUTOMATION` (trazida da declaração antiga) |
| origem `5 = COMPOSED` | a lista montada na tela; a declaração por versão é sempre 5, e as antigas continuam 1–4 |
| `automation_requirements_revision_for(org, automação, versão)` | a revisão **aplicável**: a mais recente da versão; sem nenhuma, a mais recente da automação |
| `automation_latest_published_version(org, automação)` | a última versão publicada |
| gatilhos da 046, 054 e 076 | passam a exigir a revisão **aplicável à versão** (054: à última publicada), em vez da maior da automação; o resto das funções é copiado literalmente |
| `automation_artifacts.requirements_file` | a leitura do requirements.txt da raiz feita no envio; NULL = pacote enviado antes da 077 |
| trilha, ato 10 | pode apontar a versão |

A numeração das revisões continua **uma por automação** (a chave da 045 não muda): a primeira declaração da versão 2 pode
ser a revisão 7. O aceite (076) guarda o número, e só a revisão **aplicável à versão** o torna desatualizado.

## 2. Como os registros antigos são interpretados (sem conversão)
- **Declarações de antes da 077** (`automation_version_id` NULL, origens 1–4) **não são alteradas**. Valem para toda versão
  que **não** tiver declaração própria, exatamente como antes: para essas versões, a revisão aplicável é a mesma de antes
  (a maior da automação, enquanto ninguém declarar por versão).
- **Consequência:** a 077 não muda o estado de nenhum aceite (076), solicitação ou verificação. Um aceite antigo só fica
  desatualizado se alguém declarar na versão dele (ou se o Python mudar).
- **A tela** mostra a declaração antiga como "declaração anterior da automação", com as bibliotecas de origem `AUTOMATION`.
  Ao salvar a lista de uma versão pela primeira vez, a declaração passa a ser dela; as outras versões continuam com a antiga.
- **A rota antiga** `PUT /automations/{a}/runtime-requirements` deixa de gravar (409 `runtime_requirements_by_version`,
  nada escrito): gravar ali mudaria todas as versões de uma vez. O `GET` e a `analysis` continuam respondendo (o `GET`
  mostra o que vale para a última versão publicada).
- **Pacotes enviados antes da 077** ficam "não lidos" (`packageFile.status = NOT_READ`); a pessoa pode importar o arquivo.
  Nenhum pacote guardado é reaberto.

## 3. Rotas (pessoas, `/api/v1/o/{org}`)
| Rota | Permissão | O que faz |
|---|---|---|
| `GET /automation-versions/{v}/runtime-requirements` | `automation.read` | fixas do pacote, `packageFile` (status, linhas, `notInList`, `conflicts`), `declared` (`scope` VERSION ou AUTOMATION, `items` com origem), `effective`, `acceptedMachines` |
| `POST …/runtime-requirements/preview` | `automation.manage` | prévia **sem gravar**: `current` (a lista da tela), `text`, `mode` ADD ou REPLACE (substitui só as acrescentadas), `origin` IMPORT ou MANUAL; cada linha com `outcome` (ADDED, ALREADY_IN_PACKAGE, ALREADY_LISTED, CONFLICT_PACKAGE, CONFLICT_LISTED, INVALID) e a lista final `items` |
| `PUT …/runtime-requirements` | `automation.manage` | `{items, expectedRevision}`: cria a revisão seguinte, só desta versão |

Recusas do `PUT`: 409 `runtime_requirements_unresolved` (item que não é `nome==versão`), 409 `runtime_requirements_conflict`
(outra versão de uma fixa do pacote, ou duas acrescentadas que se contradizem), 409 `runtime_requirements_changed` (a
revisão vista mudou), 400 (origem desconhecida, mais de 200). Igual a uma fixa: não é gravada de novo; repetida igual: uma
só. Nada é gravado em nenhuma recusa.

## 4. O que não muda
- O canal da máquina: ela recebe a lista efetiva congelada, como antes. Clients sem `MANAGED_ENV_1_0` não são afetados.
- O modo "Python preparado", a chave `NEKKORA_AMBIENTE_GERENCIADO` (desligada por padrão) e as regras de licença, bloqueio,
  capacidade e permissões.
- A regra do aceite (076): uma nova lista que falha **não** derruba um aceite vigente; só a revisão aplicável ou o Python
  base mudam o aceite.

## 5. Testes
| Requisito | Teste |
|---|---|
| Leitura do requirements.txt no envio: raiz, ausente, fora da lista do pacote, subpasta, tamanho, UTF-8, BOM, 400 linhas, pacote do Studio | `PackageRequirementsTest` |
| Normalização PEP 503 (sequências de separadores), igual no Client | `RequirementsTextTest` (vetor novo em `requirements-vectors.json`) |
| Prévia, lista final, conflitos, versão 2 não muda a 1, antiga preservada, rota antiga não grava, permissões, guardas do banco | `RuntimeRequirementsByVersionIT` |
| O aceite da versão 1 continua vigente depois de declarar na 2 e depois de uma nova lista que falha | `ManagedEnvironmentIT.aDeclaracaoDaVersao2NaoMudaOAceiteDaVersao1EUmaNovaListaQueFalhaNaoDerrubaOAceite` |
| Comportamento da declaração antiga (cenários da 001 com as declarações gravadas como estavam) | `ManagedEnvironmentIT`, `RemoteExecutionIT`, `RuntimeRequirementsIT` |
