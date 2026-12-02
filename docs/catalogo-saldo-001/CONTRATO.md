# CATALOGO-SALDO-001, entrega E1: catálogo comercial e demandas (sem cobrança)

Decisões da titular aplicadas (02/12/2026): **D8 = B** (ofertas pelo procedimento do migrador, sem tela e sem elevação), **D10 = b**
(ORG_ADMIN e WORKSPACE_ADMIN solicitam, no escopo dos ambientes que administram), **D11** (Monitor = oferta de contratação, AI Piloto =
solicitação de orçamento, Hosting fora). Catálogo e demandas **não geram cobrança, crédito, contratação nem licença**.

**Candidata, só laboratório.** Nada foi aplicado em homologação ou produção.

## 1. Migrations (sem elevação)

| Migration | Conteúdo | Quem escreve |
|---|---|---|
| `079_catalogo_comercial.sql` | `catalog_offers` (código e tipo, imutáveis) e `catalog_offer_versions` (versões imutáveis: título, resumo, descrição, o que inclui, requisitos, custos adicionais discriminados, preço em **centavos BRL** ou "sob orçamento", unidade, situação PUBLICADA/RETIRADA, e quem autorizou, chamado e motivo) | Só o procedimento do migrador. A Platform tem `SELECT` só nas colunas de conteúdo e **não** lê a trilha (quem, chamado, motivo). |
| `080_demandas.sql` | `demands` (ambiente, oferta e **versão vista**, título, descrição, chave idempotente, situação) e `demand_events` (trilha imutável), com RLS por organização | Platform: criar e **cancelar**. Procedimento: **analisar** e **encerrar** (o banco recusa esses dois atos à Platform). |
| `081_permissoes_catalogo_e_demandas.sql` | `catalog.read` (ORG_ADMIN, WORKSPACE_ADMIN, OPERATOR, VIEWER) e `demand.request` (ORG_ADMIN, WORKSPACE_ADMIN), ambas de escopo de ambiente | — |

**Regras garantidas pelo banco:**
- versões em sequência, sem UPDATE nem DELETE (inclusive para o migrador);
- contratação só com preço fixo, e "sob orçamento" sem valor nem unidade;
- demanda só da versão **vigente e publicada** de uma oferta **sob orçamento**, com `demand.request` no ambiente da demanda e com a organização sem bloqueio;
- transições 1→2 (Nekkora), 1|2→3 (organização) e 1|2→4 (Nekkora, com a nota); o que foi encerrado não muda;
- nenhuma tabela ou coluna financeira.

**Reversão:** está no cabeçalho de cada migration (ordem 081 → 080 → 079).

## 2. Rotas (chave `NEKKORA_CATALOGO`, desligada por padrão: 404 `catalog_unavailable`)

| Rota | Permissão | Observação |
|---|---|---|
| `GET /o/{org}/catalog/offers` | `catalog.read` (pelo papel da organização ou de qualquer ambiente) | Só as ofertas com versão vigente publicada. `availability`: `CONTRACTING_NOT_AVAILABLE` (oferta de contratação: **sem botão**) ou `REQUEST_QUOTE`. |
| `GET /o/{org}/catalog/offers/{offer}` | `catalog.read` | Retirada ou inexistente: 404. |
| `GET /o/{org}/demands/workspaces` | `demand.request` | Os ambientes em que a pessoa pode solicitar. Vazio: a tela não oferece a solicitação. |
| `POST /o/{org}/demands` | `demand.request` no ambiente | Sem step-up (não compromete a organização). Mesma chave e mesmo conteúdo: a mesma demanda (200). Outro conteúdo: 409. Versão desatualizada, oferta retirada ou de contratação: 409 `offer_unavailable`. Bloqueio: 403 `organization_held`. |
| `GET /o/{org}/demands?state=open\|all` | `demand.request` | Só as dos ambientes em que a pessoa tem a permissão (o ORG_ADMIN vê todas). Até 200. |
| `GET /o/{org}/demands/{id}` e `/demands/by-key/{key}` | `demand.request` no ambiente | Sem permissão: 404, igual a inexistente. A consulta pela chave serve para o resultado incerto. |
| `POST /o/{org}/demands/{id}/cancel` | `demand.request` no ambiente | Já cancelada ou encerrada: 409 `demand_closed`. Aceita com bloqueio, porque só encerra. |

`/me` ganha `catalogAvailable`, só como indicação para a tela.

## 3. Procedimento da Nekkora (`ops/catalogo/catalogo.sh`)

O procedimento roda como migrador comum (`SET LOCAL ROLE migrador_nekkora`), sem elevação, e grava um registro local de cada ato.
- **Ofertas:** `publicar` (oferta nova ou versão nova, a partir de um JSON validado pelo banco), `retirar` (versão nova RETIRADA) e `ofertas`.
- **Demandas:** `demandas`, `ver`, `analisar` e `encerrar`. A nota de encerramento é mostrada à organização.
- **Exemplos para o laboratório:** `ops/catalogo/exemplos/monitor.json` e `ai-piloto.json`, com os valores da tabela de 20/11 (`Nekkora-Commercial/src/precos.ts`). Lá eles constam com **aprovação pendente (PUB-14)**. Publicar ofertas reais fora do laboratório exige decisão própria da titular.

## 4. Fora da E1

Orçamento, contratação, cobrança, pagamento, carteira, saldo, licença por contratação e tela de operador comercial. A E2 e a E3
aguardam decisões e a autorização de elevação no laboratório.
