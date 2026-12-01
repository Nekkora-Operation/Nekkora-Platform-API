-- Nekkora Platform - dependencias Python declaradas POR VERSAO e o requirements.txt do pacote (AMBIENTE-PYTHON-002).
-- Contrato: docs/ambiente-python-002/CONTRATO.md.
--
-- CANDIDATA ate a aprovacao do PR. Vem depois da 076 (AMBIENTE-PYTHON-001, PR #122), que vem depois das 073-075 (#121).
-- Numero 077 conferido em 30/11 contra a dev (072) e os PRs abertos; se outra 077 entrar antes, esta e renumerada.
--
-- O QUE FAZ
--   1. automation_runtime_requirements (045) ganha automation_version_id e items:
--      - automation_version_id NULL: a declaracao DA AUTOMACAO, como sempre foi (linhas existentes, origens 1-4);
--      - automation_version_id preenchido: a declaracao DE UMA VERSAO, sempre com a origem nova 5 = COMPOSED (lista montada na
--        tela) e items = cada biblioteca acrescentada com a origem dela (PACKAGE_FILE, IMPORT ou MANUAL).
--      A numeracao das revisoes continua UMA por automacao (a chave da 045 nao muda): uma declaracao da versao 2 recebe o numero
--      seguinte, mas so vale para a versao 2.
--   2. automation_requirements_revision_for(org, automacao, versao): a revisao APLICAVEL a uma versao = a mais recente da
--      propria versao; sem nenhuma, a mais recente da automacao (as antigas). automation_latest_published_version: a ultima
--      versao publicada.
--   3. Os gatilhos da 046 (solicitacao), 054 (verificacao sob demanda) e 076 (resolucao do ambiente) passam a exigir a revisao
--      APLICAVEL a versao (054: a da ultima versao publicada, como a tela de verificacao ja usa), e nao mais a maior revisao da
--      automacao. So essa condicao muda: o resto das funcoes e copiado literalmente das migrations originais.
--   4. automation_artifacts ganha requirements_file: o resultado da leitura ESTATICA do requirements.txt da RAIZ do pacote,
--      feita na conferencia do envio (FOUND, ABSENT, TOO_LARGE, UNREADABLE; linhas e situacoes). Informativo: a lista fixa da
--      versao continua sendo a do manifesto.
--   5. Trilha: o ato 10 (dependencias declaradas) passa a poder apontar a versao.
--
-- DADOS EXISTENTES (sem conversao):
--   - nenhuma linha e alterada. As revisoes existentes ficam com automation_version_id NULL e continuam valendo para TODAS as
--     versoes que nao tiverem declaracao propria - exatamente o que valia antes (para essas versoes a revisao aplicavel e a
--     maior da automacao, como antes, enquanto ninguem declarar por versao);
--   - por isso nenhum aceite (076), nenhuma solicitacao e nenhuma verificacao muda de estado com esta migration;
--   - pacotes enviados antes ficam com requirements_file NULL ("nao lido"); nada e reaberto.
--
-- REVERSAO (manual, so enquanto nao houver revisao com automation_version_id): recriar as tres funcoes com o texto original
--   (046, 054, 076); DROP FUNCTION public.automation_requirements_revision_for(uuid, uuid, uuid),
--   public.automation_latest_published_version(uuid, uuid); DROP TRIGGER trg_automation_runtime_requirements_items_on_insert;
--   DROP FUNCTION public.automation_runtime_requirement_items_on_insert(); ALTER TABLE ... DROP COLUMN automation_version_id,
--   items; ALTER TABLE public.automation_artifacts DROP COLUMN requirements_file; recriar os CHECKs da 045 (origem 1-4; so 2 e 3
--   acrescentam) e o automation_admin_events_requirements_declared da 045.
--
-- SEM ELEVACAO: colunas novas em tabelas existentes, funcoes e gatilhos SECURITY INVOKER. Nenhum papel novo, nenhuma funcao
-- SECURITY DEFINER, nenhum privilegio novo para a maquina (nekkora_ingestion continua sem ler declaracoes nem requirements_file).

BEGIN;

-- === 1. Pre-condicoes ===
DO $$
BEGIN
    IF to_regclass('public.managed_environment_resolutions') IS NULL THEN
        RAISE EXCEPTION '077: a 076 nao foi aplicada';
    END IF;
    IF EXISTS (SELECT 1 FROM information_schema.columns WHERE table_schema = 'public' AND table_name = 'automation_runtime_requirements'
                AND column_name = 'automation_version_id') THEN
        RAISE EXCEPTION '077: automation_runtime_requirements.automation_version_id ja existe';
    END IF;
    IF (SELECT count(*) FROM pg_proc p WHERE p.pronamespace = 'public'::regnamespace
          AND p.proname IN ('remote_execution_on_insert', 'remote_dependency_check_on_insert', 'managed_env_resolution_on_insert')
          AND p.prosrc LIKE '%max(r.revision_number) FROM public.automation_runtime_requirements r%') <> 3 THEN
        RAISE EXCEPTION '077: os gatilhos da 046/054/076 nao sao os esperados';
    END IF;
END;
$$;

-- === 2. Declaracao por versao ===
ALTER TABLE public.automation_runtime_requirements
    ADD COLUMN automation_version_id UUID,
    ADD COLUMN items JSONB CHECK (items IS NULL OR (jsonb_typeof(items) = 'array' AND jsonb_array_length(items) <= 200
                                                    AND octet_length(items::text) <= 32768)),
    ADD CONSTRAINT automation_runtime_requirements_version_fk FOREIGN KEY (organization_id, workspace_id, automation_id, automation_version_id)
        REFERENCES public.automation_versions (organization_id, workspace_id, automation_id, automation_version_id) ON DELETE RESTRICT;

-- os CHECKs da 045 (origem 1-4; so FILE e TEXT acrescentam) dao lugar aos de agora, sem mudar o que vale para as linhas antigas
DO $$
DECLARE
    c RECORD;
BEGIN
    FOR c IN SELECT conname FROM pg_constraint WHERE conrelid = 'public.automation_runtime_requirements'::regclass AND contype = 'c'
               AND (pg_get_constraintdef(oid) LIKE '%source = ANY%' OR pg_get_constraintdef(oid) LIKE '%jsonb_array_length(dependencies) = 0%')
               AND pg_get_constraintdef(oid) NOT LIKE '%octet_length%' LOOP
        EXECUTE format('ALTER TABLE public.automation_runtime_requirements DROP CONSTRAINT %I', c.conname);
    END LOOP;
END;
$$;
ALTER TABLE public.automation_runtime_requirements
    ADD CONSTRAINT automation_runtime_requirements_source_check CHECK (source IN (1, 2, 3, 4, 5)),
    -- declaracao da automacao: as origens de sempre; declaracao da versao: so a lista montada (5), com os itens
    ADD CONSTRAINT automation_runtime_requirements_scope_check CHECK (
        (automation_version_id IS NULL AND source IN (1, 2, 3, 4) AND items IS NULL
            AND (source IN (2, 3) OR jsonb_array_length(dependencies) = 0))
        OR (automation_version_id IS NOT NULL AND source = 5 AND items IS NOT NULL));
COMMENT ON COLUMN public.automation_runtime_requirements.source IS
    '1=PACKAGE (so as do pacote), 2=FILE (requirements.txt enviado), 3=TEXT (digitado), 4=NONE_CONFIRMED (sem dependencias externas, confirmado '
    'por uma pessoa), 5=COMPOSED (077: lista montada na tela da versao; a origem de cada biblioteca fica em items)';
COMMENT ON COLUMN public.automation_runtime_requirements.automation_version_id IS
    '077: NULL = declaracao da automacao (vale para as versoes sem declaracao propria); preenchido = declaracao so desta versao.';
COMMENT ON COLUMN public.automation_runtime_requirements.items IS
    '077: so na declaracao por versao. [{"dependency": "nome==versao", "origin": "PACKAGE_FILE|IMPORT|MANUAL|AUTOMATION"}], na mesma ordem de dependencies. AUTOMATION = trazida da declaracao antiga da automacao.';

-- itens coerentes com a lista: mesma ordem, mesmas dependencias, origem conhecida
CREATE FUNCTION public.automation_runtime_requirement_items_on_insert() RETURNS TRIGGER
LANGUAGE plpgsql SET search_path = pg_catalog, pg_temp AS $$
BEGIN
    IF NEW.items IS NULL THEN
        RETURN NEW;
    END IF;
    IF EXISTS (SELECT 1 FROM pg_catalog.jsonb_array_elements(NEW.items) i
                WHERE pg_catalog.jsonb_typeof(i) <> 'object'
                   OR (i ->> 'origin') IS NULL OR (i ->> 'origin') NOT IN ('PACKAGE_FILE', 'IMPORT', 'MANUAL', 'AUTOMATION')
                   OR (SELECT count(*) FROM pg_catalog.jsonb_object_keys(i)) <> 2)
       OR coalesce((SELECT pg_catalog.jsonb_agg(i -> 'dependency') FROM pg_catalog.jsonb_array_elements(NEW.items) i), '[]'::jsonb)
          IS DISTINCT FROM NEW.dependencies THEN
        RAISE EXCEPTION 'itens da declaracao fora do formato ou diferentes da lista' USING ERRCODE = '23514';
    END IF;
    RETURN NEW;
END;
$$;
CREATE TRIGGER trg_automation_runtime_requirements_items_on_insert BEFORE INSERT ON public.automation_runtime_requirements
    FOR EACH ROW EXECUTE FUNCTION public.automation_runtime_requirement_items_on_insert();

-- === 3. A revisao aplicavel a uma versao ===
CREATE FUNCTION public.automation_requirements_revision_for(p_org UUID, p_automation UUID, p_version UUID) RETURNS INTEGER
LANGUAGE sql STABLE SET search_path = pg_catalog, pg_temp AS $$
    SELECT coalesce(
        (SELECT max(r.revision_number) FROM public.automation_runtime_requirements r
          WHERE r.organization_id = p_org AND r.automation_id = p_automation AND r.automation_version_id = p_version),
        (SELECT max(r.revision_number) FROM public.automation_runtime_requirements r
          WHERE r.organization_id = p_org AND r.automation_id = p_automation AND r.automation_version_id IS NULL))
$$;
COMMENT ON FUNCTION public.automation_requirements_revision_for(UUID, UUID, UUID) IS
    '077: a revisao de dependencias que vale para a versao: a mais recente da propria versao; sem nenhuma, a mais recente da automacao.';

CREATE FUNCTION public.automation_latest_published_version(p_org UUID, p_automation UUID) RETURNS UUID
LANGUAGE sql STABLE SET search_path = pg_catalog, pg_temp AS $$
    SELECT v.automation_version_id FROM public.automation_versions v
     WHERE v.organization_id = p_org AND v.automation_id = p_automation AND v.status = 2
     ORDER BY v.version_number DESC LIMIT 1
$$;

REVOKE ALL ON FUNCTION public.automation_requirements_revision_for(UUID, UUID, UUID) FROM PUBLIC;
REVOKE ALL ON FUNCTION public.automation_latest_published_version(UUID, UUID) FROM PUBLIC;
REVOKE ALL ON FUNCTION public.automation_runtime_requirement_items_on_insert() FROM PUBLIC;
GRANT EXECUTE ON FUNCTION public.automation_requirements_revision_for(UUID, UUID, UUID) TO nekkora_platform;
GRANT EXECUTE ON FUNCTION public.automation_latest_published_version(UUID, UUID) TO nekkora_platform;

-- === 4. Gatilhos da 046, 054 e 076: so a condicao da revisao muda ===
CREATE OR REPLACE FUNCTION public.remote_execution_on_insert() RETURNS TRIGGER
LANGUAGE plpgsql SET search_path = pg_catalog, pg_temp AS $$
BEGIN
    NEW.requested_at := clock_timestamp();
    IF NEW.cancel_requested_at IS NOT NULL THEN
        RAISE EXCEPTION 'a solicitacao nasce sem pedido de cancelamento' USING ERRCODE = '23514';
    END IF;
    -- (a) quem pede tem automation.execute no ambiente
    IF NOT public.agent_workspace_permission(NEW.organization_id, NEW.requested_by_membership_id, NEW.workspace_id, 'automation.execute') THEN
        RAISE EXCEPTION 'sem automation.execute no ambiente' USING ERRCODE = '42501';
    END IF;
    -- a versao e PUBLICADA e o pacote e o dela; automacao e ambiente ativos
    IF NOT EXISTS (SELECT 1 FROM public.automation_versions v
                     JOIN public.automations a ON a.organization_id = v.organization_id AND a.automation_id = v.automation_id AND a.status = 1
                     JOIN public.workspaces w ON w.organization_id = v.organization_id AND w.workspace_id = v.workspace_id AND w.status = 1
                    WHERE v.organization_id = NEW.organization_id AND v.automation_version_id = NEW.automation_version_id
                      AND v.automation_id = NEW.automation_id AND v.workspace_id = NEW.workspace_id AND v.status = 2
                      AND (v.command_json -> 'agent_package' ->> 'fingerprint_rule') = NEW.package_fingerprint_rule
                      AND (v.command_json -> 'agent_package' ->> 'fingerprint') = NEW.package_fingerprint) THEN
        RAISE EXCEPTION 'versao nao publicada, pacote diferente do publicado, ou automacao/ambiente inativo' USING ERRCODE = '23514';
    END IF;
    -- a revisao das dependencias e a VIGENTE da automacao
    IF NEW.requirements_revision IS DISTINCT FROM public.automation_requirements_revision_for(NEW.organization_id, NEW.automation_id,
                                                                                 NEW.automation_version_id) THEN
        RAISE EXCEPTION 'a solicitacao fixa a revisao vigente das dependencias' USING ERRCODE = '23514';
    END IF;
    RETURN NEW;
END;
$$;

CREATE OR REPLACE FUNCTION public.remote_dependency_check_on_insert() RETURNS TRIGGER
LANGUAGE plpgsql SET search_path = pg_catalog, pg_temp AS $$
BEGIN
    NEW.requested_at := clock_timestamp();
    IF NEW.answer_valid_until IS NULL OR NEW.answer_valid_until <= NEW.requested_at OR NEW.answer_valid_until > NEW.requested_at + interval '10 minutes' THEN
        RAISE EXCEPTION 'prazo da resposta fora do permitido' USING ERRCODE = '23514';
    END IF;
    IF NEW.delivered_at IS NOT NULL OR NEW.outcome IS NOT NULL OR NEW.missing IS NOT NULL OR NEW.answered_at IS NOT NULL THEN
        RAISE EXCEPTION 'a verificacao nasce sem entrega e sem resposta' USING ERRCODE = '23514';
    END IF;
    -- quem pede pode mandar esta maquina executar esta automacao (automation.execute no ambiente)
    IF NOT public.agent_workspace_permission(NEW.organization_id, NEW.requested_by_membership_id, NEW.workspace_id, 'automation.execute') THEN
        RAISE EXCEPTION 'sem automation.execute no ambiente' USING ERRCODE = '42501';
    END IF;
    -- a maquina esta habilitada, e o que sera conferido e a ESCOLHA vigente e a revisao VIGENTE das dependencias
    IF NOT EXISTS (SELECT 1 FROM public.agent_remote_enablements e
                     JOIN public.agents a ON a.organization_id = e.organization_id AND a.agent_id = e.agent_id AND a.status = 2
                    WHERE e.organization_id = NEW.organization_id AND e.agent_id = NEW.agent_id) THEN
        RAISE EXCEPTION 'maquina nao habilitada' USING ERRCODE = '23514';
    END IF;
    IF NOT EXISTS (SELECT 1 FROM public.automation_python_selections s
                    WHERE s.organization_id = NEW.organization_id AND s.automation_id = NEW.automation_id AND s.agent_id = NEW.agent_id
                      AND s.workspace_id = NEW.workspace_id AND s.environment_id = NEW.environment_id) THEN
        RAISE EXCEPTION 'o ambiente conferido e o escolhido para esta automacao nesta maquina' USING ERRCODE = '23514';
    END IF;
    IF NEW.requirements_revision IS DISTINCT FROM public.automation_requirements_revision_for(NEW.organization_id, NEW.automation_id,
                                                    public.automation_latest_published_version(NEW.organization_id, NEW.automation_id)) THEN
        RAISE EXCEPTION 'a verificacao usa a revisao vigente das dependencias' USING ERRCODE = '23514';
    END IF;
    -- limite: uma por minuto por maquina e automacao
    IF EXISTS (SELECT 1 FROM public.remote_dependency_checks c
                WHERE c.organization_id = NEW.organization_id AND c.automation_id = NEW.automation_id AND c.agent_id = NEW.agent_id
                  AND c.requested_at > NEW.requested_at - interval '60 seconds') THEN
        RAISE EXCEPTION 'DEPENDENCY_CHECK_TOO_SOON' USING ERRCODE = '23P01';
    END IF;
    RETURN NEW;
END;
$$;

CREATE OR REPLACE FUNCTION public.managed_env_resolution_on_insert() RETURNS TRIGGER
LANGUAGE plpgsql SET search_path = pg_catalog, pg_temp AS $$
BEGIN
    NEW.requested_at := clock_timestamp();
    IF NEW.answer_valid_until IS NULL OR NEW.answer_valid_until <= NEW.requested_at OR NEW.answer_valid_until > NEW.requested_at + interval '30 minutes' THEN
        RAISE EXCEPTION 'prazo da resposta fora do permitido' USING ERRCODE = '23514';
    END IF;
    IF NEW.delivered_at IS NOT NULL OR NEW.outcome IS NOT NULL OR NEW.answered_at IS NOT NULL OR NEW.lock IS NOT NULL THEN
        RAISE EXCEPTION 'a resolucao nasce sem entrega e sem resposta' USING ERRCODE = '23514';
    END IF;
    -- quem pede prepara um aceite: automation.manage no ambiente
    IF NOT public.agent_workspace_permission(NEW.organization_id, NEW.requested_by_membership_id, NEW.workspace_id, 'automation.manage') THEN
        RAISE EXCEPTION 'sem automation.manage no ambiente' USING ERRCODE = '42501';
    END IF;
    IF NOT EXISTS (SELECT 1 FROM public.agent_remote_enablements e
                     JOIN public.agents a ON a.organization_id = e.organization_id AND a.agent_id = e.agent_id AND a.status = 2
                    WHERE e.organization_id = NEW.organization_id AND e.agent_id = NEW.agent_id) THEN
        RAISE EXCEPTION 'maquina nao habilitada' USING ERRCODE = '23514';
    END IF;
    -- o Python base e a ESCOLHA vigente desta automacao nesta maquina e e uma INSTALACAO (D6)
    IF NOT EXISTS (SELECT 1 FROM public.automation_python_selections s
                     JOIN public.agent_python_environments p ON p.agent_id = s.agent_id AND p.environment_id = s.environment_id AND p.kind = 1
                    WHERE s.organization_id = NEW.organization_id AND s.automation_id = NEW.automation_id AND s.agent_id = NEW.agent_id
                      AND s.workspace_id = NEW.workspace_id AND s.environment_id = NEW.environment_id) THEN
        RAISE EXCEPTION 'o Python base e a instalacao escolhida para esta automacao nesta maquina' USING ERRCODE = '23514';
    END IF;
    IF NEW.requirements_revision IS DISTINCT FROM public.automation_requirements_revision_for(NEW.organization_id, NEW.automation_id,
                                                                                 NEW.automation_version_id) THEN
        RAISE EXCEPTION 'a resolucao usa a revisao vigente das dependencias' USING ERRCODE = '23514';
    END IF;
    IF NOT EXISTS (SELECT 1 FROM public.automation_versions v WHERE v.organization_id = NEW.organization_id
                      AND v.automation_version_id = NEW.automation_version_id AND v.status = 2) THEN
        RAISE EXCEPTION 'so versao publicada' USING ERRCODE = '23514';
    END IF;
    IF EXISTS (SELECT 1 FROM public.managed_environment_resolutions c
                WHERE c.organization_id = NEW.organization_id AND c.automation_id = NEW.automation_id AND c.agent_id = NEW.agent_id
                  AND c.outcome IS NULL AND c.answer_valid_until > NEW.requested_at) THEN
        RAISE EXCEPTION 'MANAGED_ENV_RESOLUTION_PENDING' USING ERRCODE = '23P01';
    END IF;
    RETURN NEW;
END;
$$;

-- === 5. O requirements.txt do pacote ===
ALTER TABLE public.automation_artifacts
    ADD COLUMN requirements_file JSONB CHECK (requirements_file IS NULL OR (jsonb_typeof(requirements_file) = 'object'
        AND requirements_file ->> 'status' IN ('FOUND', 'ABSENT', 'TOO_LARGE', 'UNREADABLE') AND octet_length(requirements_file::text) <= 262144));
COMMENT ON COLUMN public.automation_artifacts.requirements_file IS
    '077: leitura estatica do requirements.txt da raiz do pacote, feita no envio. NULL = pacote enviado antes da 077 (nao lido).';

-- === 6. Trilha: o ato 10 pode apontar a versao ===
ALTER TABLE public.automation_admin_events DROP CONSTRAINT automation_admin_events_requirements_declared;
ALTER TABLE public.automation_admin_events ADD CONSTRAINT automation_admin_events_requirements_declared
    CHECK (act <> 10 OR (automation_id IS NOT NULL AND artifact_id IS NULL));

-- === 7. Invariantes ===
DO $$
BEGIN
    IF (SELECT count(*) FROM pg_proc p WHERE p.pronamespace = 'public'::regnamespace
          AND p.proname IN ('remote_execution_on_insert', 'remote_dependency_check_on_insert', 'managed_env_resolution_on_insert')
          AND p.prosrc LIKE '%automation_requirements_revision_for%' AND p.prosrc NOT LIKE '%max(r.revision_number)%') <> 3 THEN
        RAISE EXCEPTION '077: gatilhos nao atualizados';
    END IF;
    IF EXISTS (SELECT 1 FROM pg_proc p WHERE p.pronamespace = 'public'::regnamespace AND p.prosecdef
                  AND p.proname IN ('automation_requirements_revision_for', 'automation_latest_published_version',
                                    'automation_runtime_requirement_items_on_insert')) THEN
        RAISE EXCEPTION '077: funcao SECURITY DEFINER inesperada';
    END IF;
    IF has_table_privilege('nekkora_ingestion', 'public.automation_runtime_requirements', 'SELECT')
       OR has_column_privilege('nekkora_ingestion', 'public.automation_artifacts', 'requirements_file', 'SELECT')
       OR has_table_privilege('nekkora_platform', 'public.automation_runtime_requirements', 'UPDATE')
       OR has_table_privilege('nekkora_platform', 'public.automation_runtime_requirements', 'DELETE') THEN
        RAISE EXCEPTION '077: privilegio alem do previsto';
    END IF;
    IF EXISTS (SELECT 1 FROM public.automation_runtime_requirements WHERE automation_version_id IS NOT NULL OR items IS NOT NULL)
       OR EXISTS (SELECT 1 FROM public.automation_artifacts WHERE requirements_file IS NOT NULL) THEN
        RAISE EXCEPTION '077: linha existente alterada';
    END IF;
END;
$$;

COMMIT;
