-- Nekkora Platform - INDICES DAS EXECUCOES para o Inicio e o Acompanhamento (SEGURANCA-001, achados CAP-01 e CAP-02).
-- Missao SEGURANCA-001 (revisao de seguranca e capacidade, 12/12/2026), segunda rodada; seguranca-001/ACHADOS.md.
--
-- CANDIDATA ate a aprovacao do PR. Numero 086: o proximo livre em dev e em todas as branches remotas em 12/12/2026 (ultima: 085).
-- Sem elevacao (o migrador e dono de executions); nao entra em elevacao.txt. Nao muda dados, colunas, funcoes nem permissoes.
--
-- CAP-01 (lista de automacoes do Inicio, ExecutionSummaryReads): a ultima execucao de cada automacao era procurada por um indice
--   so de automation_id (006) seguido de ordenacao; com 400 mil execucoes, 16,7 s por pagina (laboratorio). Com a consulta da
--   API #140 e este indice: 2,3 ms (EXPLAIN ANALYZE no laboratorio, seguranca-001/RELATORIO-CARGA.md).
-- CAP-02 (aba "Em andamento" do Acompanhamento, ActivityReads): a situacao vem de um CASE, que nenhum indice atende; a aba lia
--   todas as execucoes da organizacao a cada pedido (varredura paralela). A API passa a pre-filtrar cada origem por estado
--   (e.status IN (1, 2, 3) etc.); o indice parcial abaixo atende esse filtro e so tem as execucoes ABERTAS (poucas linhas).
-- CAP-03 (lista de execucoes e historico do Acompanhamento, paginados pelo pedido mais recente): sem indice por
--   (organizacao, created_at), cada pagina lia todas as execucoes da organizacao. Lista de execucoes, 400 mil execucoes em
--   12 meses no laboratorio: 0,28 s -> 0,019 s por pagina. O historico tambem passa a cortar a pagina dentro de cada origem.
--
-- APLICACAO: CREATE INDEX comum (nao CONCURRENTLY: o migrador aplica cada arquivo numa transacao, com os servicos parados na janela
--   de atualizacao, migrar.sh). Bloqueia escrita em executions durante a criacao; em producao, a tabela tem poucas linhas.
--
-- REVERSAO (manual, sem elevacao):
--   BEGIN;
--   DROP INDEX public.ix_executions_automation_recent;
--   DROP INDEX public.ix_executions_open;
--   DROP INDEX public.ix_executions_recent;
--   COMMIT;

BEGIN;

DO $$
BEGIN
    IF to_regclass('public.executions') IS NULL OR to_regprocedure('public.admin_license_grant_result(text, text, uuid)') IS NULL THEN
        RAISE EXCEPTION '086 exige a 085 aplicada';
    END IF;
    IF to_regclass('public.ix_executions_automation_recent') IS NOT NULL OR to_regclass('public.ix_executions_open') IS NOT NULL
       OR to_regclass('public.ix_executions_recent') IS NOT NULL THEN
        RAISE EXCEPTION '086: indices ja existem';
    END IF;
END;
$$;

-- CAP-01: ultima execucao por automacao (ORDER BY created_at DESC LIMIT 1 por automacao, sempre com a organizacao)
CREATE INDEX ix_executions_automation_recent ON public.executions (organization_id, automation_id, created_at DESC);

-- CAP-02: execucoes abertas (1=PENDING, 2=STARTING, 3=RUNNING) da organizacao, pela ordem do pedido
CREATE INDEX ix_executions_open ON public.executions (organization_id, created_at DESC) WHERE status IN (1, 2, 3);

-- CAP-03: execucoes da organizacao pela ordem do pedido (lista de execucoes, historico; desempate pelo id, como o cursor)
CREATE INDEX ix_executions_recent ON public.executions (organization_id, created_at DESC, execution_id DESC);

COMMENT ON INDEX public.ix_executions_automation_recent IS '086 (SEGURANCA-001 CAP-01): ultima execucao por automacao no Inicio';
COMMENT ON INDEX public.ix_executions_open IS '086 (SEGURANCA-001 CAP-02): execucoes abertas na aba Em andamento';
COMMENT ON INDEX public.ix_executions_recent IS '086 (SEGURANCA-001 CAP-03): execucoes pela ordem do pedido (listas paginadas)';

COMMIT;
