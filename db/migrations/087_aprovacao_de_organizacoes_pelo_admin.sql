-- Nekkora Platform - APROVACAO MANUAL DE ORGANIZACOES pelo Nekkora Admin (NEKKORA-ADMIN-005).
-- Pedido de 14/12/2026; levantamento e proposta em admin-005/PROPOSTA.md; decisoes da titular em 14/12:
--   D1 a capacidade concedida na aprovacao vem de uma CONFIGURACAO unica (organization_approval_capacity), escrita so por procedimento
--      administrativo, mostrada no dialogo e gravada na auditoria. Valores iniciais = os da capacidade tecnica (066): 50 maquinas,
--      5 execucoes simultaneas, 50 pendentes, sem limiar de alerta de registros e de eventos. O administrador nao digita numeros.
--   D2 a revisao de limite passa a ter como autor UMA conta da Platform (caminho do operador, sem mudanca) OU UMA aprovacao
--      administrativa (coluna nova), nunca os dois, nunca nenhum. As identidades administrativas continuam fora de users.
--   D3 organizacao com BLOQUEIO NEKKORA aberto (075) nao e aprovada: a aprovacao nao retira bloqueio.
--   D4 organizacao do MODELO POR LICENCA nao e aprovada: nela nao ha ativacao a esperar (066).
--
-- O QUE "APROVAR" E: a MESMA transicao da 022 (ops_activation.organization_states 1 AGUARDANDO_ATIVACAO -> 2 ATIVADA, unica, sem
-- volta), com os mesmos efeitos (estado + cinco revisoes de limite + evento de auditoria na mesma transacao) e as mesmas travas
-- (organizacao -> estado). Nao cria estado novo. A situacao administrativa (organizations.status) nao muda e nao e criterio que a
-- aprovacao retire: suspensa ou encerrada e recusada, como na 022.
--
-- O QUE NAO FAZ: nao concede licenca; nao muda papel, vinculo nem permissao de ninguem; nao ativa automacao nem agendamento; nao
-- muda situacao, bloqueio nem modelo da organizacao; nao manda mensagem nem e-mail. O ato do operador (org_activation_activate e
-- org_activation_revise, 022) NAO muda.
--
-- CANDIDATA ate a aprovacao do PR. Depende da 082-085 (ja na dev/main). NUMERO 087 conferido em 14/12 contra a dev (1f1627e, a maior
-- era 085) e todas as branches remotas da API: a 086 e da SEGURANCA-001 (PR #142, indices das execucoes), sem relacao com esta. As
-- duas sao independentes: a ordem entre elas nao muda o conteudo.
--
-- *** ELEVACAO: cria funcoes SECURITY DEFINER dos donos da ATIVACAO (nekkora_ops_mfa_owner), do PROVISIONAMENTO
-- *** (nekkora_provisioning_owner) e ADMINISTRATIVO (nekkora_admin_owner), papeis sem membros; altera restricoes da 010, 022 e 082.
-- *** Exige a janela de SUPERUSER do migrador (db/bootstrap/aplicar_como_migrador.sh), como a 022, a 084 e a 085. AUTORIZADA SO NO
-- *** LABORATORIO DESTA MISSAO; nao esta em elevacao.txt.
--
-- COMO FUNCIONA
--   * organization_approval_capacity (nova, uma linha): os cinco valores da D1 e quem os definiu. Mudar e procedimento administrativo
--     (UPDATE na janela do migrador, com updated_by), nao ato do dia a dia; a aprovacao grava os valores usados.
--   * organization_admin_approvals (nova, so inclusao): UMA linha por aprovacao (operacao, administrador, sessao, ambiente,
--     organizacao, situacao anterior e posterior, justificativa, chamado SUP-<n>, limites aplicados). Unica por (administrador,
--     operacao) e por ORGANIZACAO: a transicao e unica, a segunda aprovacao da mesma organizacao e impossivel no banco.
--   * organization_resource_limit_revisions ganha admin_approval_id (D2): autor = provisioned_by_user_id OU admin_approval_id.
--   * ops_activation.activation_events ganha o ato 3 = APROVACAO_ADMINISTRATIVA, sem operador, certificado nem conta responsavel, com
--     admin_approval_id. Os atos 1 e 2 continuam exigindo operador e conta responsavel, como na 022.
--   * Funcoes do dono da ATIVACAO (EXECUTE so do dono administrativo):
--       org_admin_approval_situation(org): situacao, bloqueio, modelo, ativacao e se e elegivel (leitura);
--       org_admin_approval_lock(org): trava a organizacao (e a trava compartilhada do modelo, 063) e o estado, e devolve a situacao;
--       org_admin_approval_apply(...): reconfere sob as travas e aplica a transicao, os limites e a auditoria NUMA transacao;
--       org_admin_approval_find(admin, operacao): o resultado gravado;
--       org_admin_approval_capacity(): a capacidade que a aprovacao aplicaria agora (para o dialogo).
--   * provision_resource_limit_by_approval (dono do PROVISIONAMENTO; EXECUTE so do dono da ativacao): a revisao de limite com autor =
--     aprovacao. O gatilho da 022 continua valendo: so passa com o ato em curso na mesma transacao.
--   * Funcoes do dono ADMINISTRATIVO (EXECUTE so da Platform):
--       admin_org_approve: sessao COMPLETA desta instancia e ambiente, permissao admin.organizations.approve, repeticao (antes da
--         confirmacao recente, como na 084/085), confirmacao recente (5 min), travas, elegibilidade, chamado SUP-<n> da sequencia da
--         084 (SO depois de tudo conferido e travado: recusa nao gasta numero), a aprovacao e o evento 'organizacao_aprovada';
--       admin_org_approval_result: o resultado gravado de uma operacao do PROPRIO administrador (resposta perdida), sem criar nada.
--   * admin_user_detail (083) passa a trazer, em cada vinculo, a situacao de aprovacao da organizacao (para todos com
--     admin.users.read; aprovar continua exigindo a permissao propria) e, so para quem tem a permissao, a capacidade da D1.
--   * IDEMPOTENCIA E CONCORRENCIA: a mesma operacao com a MESMA organizacao e justificativa devolve o resultado gravado; com outros
--     dados, {"conflito": true}. A operacao e serializada por trava propria; a organizacao, pela trava de linha (organizacao -> estado,
--     a ordem da 022): dois administradores ao mesmo tempo -> o segundo espera e recebe "ja_aprovada", sem efeito e sem numero.
--
-- REVERSAO (manual, com a mesma elevacao; so se nenhuma aprovacao administrativa tiver sido gravada):
--   BEGIN;
--   DROP FUNCTION public.admin_org_approve(text, text, uuid, uuid, text, text), public.admin_org_approval_result(text, text, uuid),
--                 public.org_admin_approval_apply(uuid, uuid, text, uuid, uuid, text, text), public.org_admin_approval_find(uuid, uuid),
--                 public.org_admin_approval_lock(uuid), public.org_admin_approval_situation(uuid), public.org_admin_approval_capacity(),
--                 public.provision_resource_limit_by_approval(uuid, integer, smallint, bigint, uuid);
--   recriar public.admin_user_detail(text, text, uuid, uuid) com o corpo da 083;
--   ALTER TABLE ops_activation.activation_events DROP CONSTRAINT activation_events_who_087_check, DROP CONSTRAINT activation_events_act_087_check;
--   ALTER TABLE ops_activation.activation_events DROP COLUMN admin_approval_id;  -- e recriar as duas restricoes da 022 (act IN (1, 2); OK)
--   ALTER TABLE public.organization_resource_limit_revisions DROP CONSTRAINT organization_resource_limit_revisions_author_087_check;
--   ALTER TABLE public.organization_resource_limit_revisions DROP COLUMN admin_approval_id;
--   ALTER TABLE public.organization_resource_limit_revisions ALTER COLUMN provisioned_by_user_id SET NOT NULL;
--   DROP TABLE public.organization_admin_approvals, public.organization_approval_capacity;
--   admin_permissions e admin_events: as restricoes voltam a lista da 085 so se nao houver permissao/evento novos;
--   DROP INDEX public.ux_admin_events_organizacao_aprovada;
--   REVOKE EXECUTE ON FUNCTION public.license_admin_organization(uuid) FROM nekkora_ops_mfa_owner;
--   COMMIT;

BEGIN;

-- === 1. Pre-condicao ===
DO $$
BEGIN
    IF to_regprocedure('public.org_activation_activate(uuid,uuid,text,bigint,bigint,bigint,bigint,bigint)') IS NULL
       OR to_regprocedure('public.license_admin_organization(uuid)') IS NULL
       OR to_regprocedure('public.admin_user_detail(text, text, uuid, uuid)') IS NULL
       OR to_regprocedure('public.admin_license_grant(text, text, uuid, uuid, integer, integer, text, text)') IS NULL
       OR to_regclass('public.admin_support_ticket_seq') IS NULL THEN
        RAISE EXCEPTION '087 exige a 022, a 083, a 084 e a 085 aplicadas';
    END IF;
    IF to_regclass('public.organization_admin_approvals') IS NOT NULL THEN
        RAISE EXCEPTION '087: organization_admin_approvals ja existe';
    END IF;
    IF EXISTS (SELECT 1 FROM pg_roles WHERE rolname IN ('nekkora_ops_mfa_owner', 'nekkora_provisioning_owner', 'nekkora_admin_owner')
                  AND (rolsuper OR rolcreaterole OR rolcreatedb OR rolbypassrls OR rolreplication OR rolcanlogin))
       OR (SELECT count(*) FROM pg_roles WHERE rolname IN ('nekkora_ops_mfa_owner', 'nekkora_provisioning_owner', 'nekkora_admin_owner')) <> 3 THEN
        RAISE EXCEPTION '087: papeis donos ausentes ou com atributo indevido';
    END IF;
    -- as restricoes que esta migration substitui tem de ser exatamente as conhecidas
    IF (SELECT count(*) FROM pg_constraint WHERE conrelid = 'ops_activation.activation_events'::regclass AND contype = 'c'
          AND pg_get_constraintdef(oid) LIKE '%cardinality(limit_revision_ids) = 5%') <> 1
       OR (SELECT count(*) FROM pg_constraint WHERE conrelid = 'ops_activation.activation_events'::regclass AND contype = 'c'
          AND pg_get_constraintdef(oid) = 'CHECK ((act = ANY (ARRAY[1, 2])))') <> 1
       OR (SELECT count(*) FROM pg_constraint WHERE conrelid = 'public.admin_permissions'::regclass AND contype = 'c'
          AND pg_get_constraintdef(oid) LIKE '%admin.metrics.read%') <> 1 THEN
        RAISE EXCEPTION '087: restricoes da 022/082 diferentes do esperado';
    END IF;
END;
$$;

-- === 2. Capacidade concedida na aprovacao (D1) ===
CREATE TABLE public.organization_approval_capacity (
    singleton                BOOLEAN PRIMARY KEY DEFAULT true CHECK (singleton),
    workers_registered       BIGINT NOT NULL CHECK (workers_registered >= 1),
    concurrent_executions    BIGINT NOT NULL CHECK (concurrent_executions >= 1),
    pending_executions       BIGINT NOT NULL CHECK (pending_executions >= 1),
    log_bytes_daily_alert    BIGINT CHECK (log_bytes_daily_alert IS NULL OR log_bytes_daily_alert >= 1),
    event_bytes_daily_alert  BIGINT CHECK (event_bytes_daily_alert IS NULL OR event_bytes_daily_alert >= 1),
    updated_at               TIMESTAMPTZ NOT NULL DEFAULT clock_timestamp(),
    updated_by               TEXT NOT NULL CHECK (length(btrim(updated_by)) BETWEEN 3 AND 200)
);
COMMENT ON TABLE public.organization_approval_capacity IS
    'Capacidade concedida a uma organizacao do modelo anterior quando o Nekkora Admin a aprova (087, D1). Uma linha. Mudar e '
    'procedimento administrativo (janela do migrador), com updated_by = quem autorizou. Alerta nulo = sem limiar (modo UNLIMITED).';
INSERT INTO public.organization_approval_capacity (workers_registered, concurrent_executions, pending_executions, log_bytes_daily_alert,
                                                   event_bytes_daily_alert, updated_by)
VALUES (50, 5, 50, NULL, NULL, 'migration 087 (decisao D1 da titular, 14/12/2026: os valores iniciais da capacidade tecnica da 066)');
ALTER TABLE public.organization_approval_capacity ENABLE ROW LEVEL SECURITY;
ALTER TABLE public.organization_approval_capacity FORCE ROW LEVEL SECURITY;
CREATE POLICY ops_owner_read ON public.organization_approval_capacity AS PERMISSIVE FOR SELECT TO nekkora_ops_mfa_owner USING (true);
REVOKE ALL ON public.organization_approval_capacity FROM PUBLIC;
GRANT SELECT ON public.organization_approval_capacity TO nekkora_ops_mfa_owner;

-- === 3. Aprovacoes administrativas ===
CREATE TABLE public.organization_admin_approvals (
    approval_id              UUID PRIMARY KEY DEFAULT gen_random_uuid(),
    operation_id             UUID NOT NULL,
    admin_id                 UUID NOT NULL REFERENCES public.admin_identities (admin_id) ON DELETE RESTRICT,
    session_id               UUID NOT NULL,
    environment              TEXT NOT NULL CHECK (environment IN ('desenvolvimento', 'producao')),
    organization_id          UUID NOT NULL REFERENCES public.organizations (organization_id) ON DELETE RESTRICT,
    -- situacao anterior e posterior: a administrativa nao muda (so 1 e aprovada); a de ativacao vai de 1 a 2
    organization_status      SMALLINT NOT NULL CHECK (organization_status = 1),
    activation_before        SMALLINT NOT NULL CHECK (activation_before = 1),
    activation_after         SMALLINT NOT NULL CHECK (activation_after = 2),
    activation_event_id      UUID NOT NULL UNIQUE,
    workers_registered       BIGINT NOT NULL CHECK (workers_registered >= 1),
    concurrent_executions    BIGINT NOT NULL CHECK (concurrent_executions >= 1),
    pending_executions       BIGINT NOT NULL CHECK (pending_executions >= 1),
    log_bytes_daily_alert    BIGINT CHECK (log_bytes_daily_alert IS NULL OR log_bytes_daily_alert >= 1),
    event_bytes_daily_alert  BIGINT CHECK (event_bytes_daily_alert IS NULL OR event_bytes_daily_alert >= 1),
    justification            TEXT NOT NULL CHECK (length(btrim(justification)) BETWEEN 10 AND 500 AND justification = btrim(justification)),
    ticket                   TEXT NOT NULL CHECK (ticket ~ '^SUP-[0-9]{1,18}$'),
    created_at               TIMESTAMPTZ NOT NULL DEFAULT clock_timestamp(),
    UNIQUE (admin_id, operation_id),
    UNIQUE (organization_id),
    UNIQUE (organization_id, approval_id)
);
COMMENT ON TABLE public.organization_admin_approvals IS
    'Aprovacao de organizacao pelo Nekkora Admin (087, ADMIN-005): a transicao AGUARDANDO_ATIVACAO -> ATIVADA da 022 feita por um '
    'administrador, com os limites da organization_approval_capacity. Uma por organizacao (a transicao e unica). So inclusao.';
CREATE TRIGGER trg_organization_admin_approvals_prevent_update BEFORE UPDATE ON public.organization_admin_approvals
    FOR EACH ROW EXECUTE FUNCTION public.prevent_update();
CREATE TRIGGER trg_organization_admin_approvals_prevent_delete BEFORE DELETE ON public.organization_admin_approvals
    FOR EACH ROW EXECUTE FUNCTION public.prevent_delete();
CREATE TRIGGER trg_organization_admin_approvals_prevent_truncate BEFORE TRUNCATE ON public.organization_admin_approvals
    FOR EACH STATEMENT EXECUTE FUNCTION public.prevent_truncate();
ALTER TABLE public.organization_admin_approvals ENABLE ROW LEVEL SECURITY;
ALTER TABLE public.organization_admin_approvals FORCE ROW LEVEL SECURITY;
CREATE POLICY ops_owner ON public.organization_admin_approvals AS PERMISSIVE FOR ALL TO nekkora_ops_mfa_owner USING (true) WITH CHECK (true);
REVOKE ALL ON public.organization_admin_approvals FROM PUBLIC;
GRANT SELECT, INSERT ON public.organization_admin_approvals TO nekkora_ops_mfa_owner;

-- === 4. Autoria das revisoes de limite (D2) ===
ALTER TABLE public.organization_resource_limit_revisions ALTER COLUMN provisioned_by_user_id DROP NOT NULL;
ALTER TABLE public.organization_resource_limit_revisions ADD COLUMN admin_approval_id UUID;
ALTER TABLE public.organization_resource_limit_revisions
    ADD CONSTRAINT organization_resource_limit_revisions_admin_approval_fk FOREIGN KEY (organization_id, admin_approval_id)
        REFERENCES public.organization_admin_approvals (organization_id, approval_id) ON DELETE RESTRICT;
ALTER TABLE public.organization_resource_limit_revisions
    ADD CONSTRAINT organization_resource_limit_revisions_author_087_check CHECK ((provisioned_by_user_id IS NULL) <> (admin_approval_id IS NULL));
CREATE INDEX ix_org_resource_limit_revisions_admin_approval ON public.organization_resource_limit_revisions (admin_approval_id)
    WHERE admin_approval_id IS NOT NULL;
COMMENT ON COLUMN public.organization_resource_limit_revisions.provisioned_by_user_id IS
    'registra autoria do provisionamento operacional da Nekkora - nao concede autoridade, ver identity_provisioning_events (003). '
    'Exclusivo com admin_approval_id (087).';
COMMENT ON COLUMN public.organization_resource_limit_revisions.admin_approval_id IS
    'Revisao gravada por uma aprovacao do Nekkora Admin (087, D2): a autoria e a aprovacao, nunca uma conta da Platform.';

-- === 5. Auditoria da ativacao: ato 3 = APROVACAO_ADMINISTRATIVA ===
ALTER TABLE ops_activation.activation_events ADD COLUMN admin_approval_id UUID
    REFERENCES public.organization_admin_approvals (approval_id) ON DELETE RESTRICT;
DO $$
DECLARE
    c TEXT;
BEGIN
    SELECT conname INTO c FROM pg_constraint WHERE conrelid = 'ops_activation.activation_events'::regclass AND contype = 'c'
       AND pg_get_constraintdef(oid) = 'CHECK ((act = ANY (ARRAY[1, 2])))';
    EXECUTE format('ALTER TABLE ops_activation.activation_events DROP CONSTRAINT %I', c);
    SELECT conname INTO c FROM pg_constraint WHERE conrelid = 'ops_activation.activation_events'::regclass AND contype = 'c'
       AND pg_get_constraintdef(oid) LIKE '%cardinality(limit_revision_ids) = 5%';
    EXECUTE format('ALTER TABLE ops_activation.activation_events DROP CONSTRAINT %I', c);
END;
$$;
ALTER TABLE ops_activation.activation_events ADD CONSTRAINT activation_events_act_087_check CHECK (act IN (1, 2, 3));
-- OK: organizacao, motivo e os tres limites de execucao, com as cinco revisoes; atos 1 e 2 do operador (como na 022); ato 3 da
-- aprovacao administrativa, sem operador, certificado nem conta da Platform. O ato 3 so registra o OK (as recusas do Admin nao
-- gravam nada aqui: nada foi tentado na ativacao).
ALTER TABLE ops_activation.activation_events ADD CONSTRAINT activation_events_who_087_check CHECK (
    (act = 3) = (admin_approval_id IS NOT NULL)
    AND (act <> 3 OR (result = 'OK' AND operator_id IS NULL AND cert_issuer_dn IS NULL AND cert_serial IS NULL AND responsible_user_id IS NULL))
    AND (result <> 'OK' OR (organization_id IS NOT NULL AND motive IS NOT NULL AND workers_registered >= 1 AND concurrent_executions >= 1
                            AND pending_executions >= 1 AND cardinality(limit_revision_ids) = 5
                            AND (act = 3 OR (operator_id IS NOT NULL AND responsible_user_id IS NOT NULL)))));
COMMENT ON COLUMN ops_activation.activation_events.act IS
    '1=ATIVACAO (org_activation_activate), 2=REVISAO_DE_CAPACIDADE (org_activation_revise), 3=APROVACAO_ADMINISTRATIVA (087, Nekkora Admin)';

-- === 6. Permissao e evento administrativos ===
DO $$
DECLARE
    c TEXT;
BEGIN
    SELECT conname INTO c FROM pg_constraint WHERE conrelid = 'public.admin_permissions'::regclass AND contype = 'c'
       AND pg_get_constraintdef(oid) LIKE '%admin.metrics.read%';
    EXECUTE format('ALTER TABLE public.admin_permissions DROP CONSTRAINT %I', c);
END;
$$;
ALTER TABLE public.admin_permissions ADD CONSTRAINT admin_permissions_permission_087_check CHECK (permission IN (
    'admin.metrics.read', 'admin.users.read', 'admin.licenses.read', 'admin.licenses.write', 'admin.access.password', 'admin.access.mfa',
    'admin.audit.read', 'admin.organizations.approve'));

ALTER TABLE public.admin_events DROP CONSTRAINT admin_events_event_type_check;
ALTER TABLE public.admin_events ADD CONSTRAINT admin_events_event_type_check CHECK (event_type IN (
    'provisionado', 'permissoes_alteradas', 'desativado', 'ativacao_reemitida', 'acesso_redefinido',
    'ativacao_iniciada', 'ativacao_recusada', 'senha_definida', 'mfa_cadastrado', 'ativacao_concluida',
    'login_senha_aceita', 'login_senha_recusada', 'login_concluido', 'mfa_recusado', 'codigo_de_recuperacao_usado',
    'confirmacao_recente', 'sessao_encerrada', 'sessao_expirada', 'senha_trocada', 'fator_trocado',
    'acesso_recusado', 'usuario_consultado', 'recuperacao_senha_iniciada', 'licencas_concedidas', 'licenca_encerrada',
    'organizacao_aprovada'));
ALTER TABLE public.admin_events ADD CONSTRAINT admin_events_organizacao_aprovada_check CHECK (
    event_type <> 'organizacao_aprovada'
    OR (source = 'api' AND admin_id IS NOT NULL AND session_id IS NOT NULL AND environment IS NOT NULL
        AND ticket ~ '^SUP-[0-9]{1,18}$' AND reason IS NOT NULL AND length(btrim(reason)) BETWEEN 10 AND 500
        AND (detail ->> 'organizacao') ~ '^[0-9a-f]{8}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{12}$'
        AND (detail ->> 'operacao') ~ '^[0-9a-f]{8}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{12}$'
        AND (detail ->> 'aprovacao') ~ '^[0-9a-f]{8}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{12}$'
        AND detail ->> 'anterior' = 'aguardando_aprovacao' AND detail ->> 'posterior' = 'aprovada'
        AND detail - 'organizacao' - 'operacao' - 'aprovacao' - 'anterior' - 'posterior' = '{}'::jsonb));
CREATE UNIQUE INDEX ux_admin_events_organizacao_aprovada ON public.admin_events (admin_id, ((detail ->> 'operacao')))
    WHERE event_type = 'organizacao_aprovada';

-- === 7. Funcoes do dono do PROVISIONAMENTO (EXECUTE so do dono da ativacao) ===

-- A revisao de limite com autor = aprovacao administrativa (D2). Mesmas regras de provision_resource_limit (012); o gatilho da 022
-- (organizacao ativada so com o ato em curso) continua decidindo.
CREATE FUNCTION public.provision_resource_limit_by_approval(p_organization_id UUID, p_resource_code INTEGER, p_limit_mode SMALLINT,
                                                            p_limit_value BIGINT, p_approval UUID)
RETURNS UUID
LANGUAGE plpgsql SECURITY DEFINER SET search_path = pg_catalog, pg_temp AS $$
DECLARE
    v_prev_fn_org TEXT;
    v_revision_id UUID;
BEGIN
    IF p_organization_id IS NULL OR p_resource_code IS NULL OR p_limit_mode IS NULL OR p_approval IS NULL THEN
        RAISE EXCEPTION 'limite por aprovacao exige organizacao, recurso, modo e aprovacao' USING ERRCODE = '22004';
    END IF;
    IF p_resource_code NOT IN (1, 2, 3, 4, 5) THEN
        RAISE EXCEPTION 'resource_code invalido (%)', p_resource_code USING ERRCODE = '22023';
    END IF;
    IF NOT ((p_limit_mode = 1 AND p_limit_value IS NOT NULL AND p_limit_value >= 0) OR (p_limit_mode = 2 AND p_limit_value IS NULL)) THEN
        RAISE EXCEPTION 'modo/valor de limite invalidos (resource_code=%)', p_resource_code USING ERRCODE = '22023';
    END IF;
    v_prev_fn_org := current_setting('nekkora.fn_organization_id', true);
    PERFORM set_config('nekkora.fn_organization_id', p_organization_id::text, true);
    BEGIN
        INSERT INTO public.organization_resource_limit_revisions (organization_id, resource_code, limit_mode, limit_value, admin_approval_id)
        VALUES (p_organization_id, p_resource_code, p_limit_mode, p_limit_value, p_approval)
        RETURNING revision_id INTO v_revision_id;
    EXCEPTION WHEN OTHERS THEN
        PERFORM set_config('nekkora.fn_organization_id', coalesce(v_prev_fn_org, ''), true);
        RAISE;
    END;
    PERFORM set_config('nekkora.fn_organization_id', coalesce(v_prev_fn_org, ''), true);
    RETURN v_revision_id;
END;
$$;

-- === 8. Funcoes do dono da ATIVACAO (EXECUTE so do dono administrativo) ===

-- Situacao de aprovacao de UMA organizacao: {"existe": false} ou {existe, id, nome, situacao (1|2|3), bloqueada, modelo (1|2),
-- ativacao (1|2|null), ativadaEm, origemAtivacao ('nekkora_admin' | 'operador' | 'anterior'), chamado (so pelo Admin), elegivel}.
-- elegivel = existe, situacao 1, sem bloqueio, modelo anterior e aguardando ativacao.
CREATE FUNCTION public.org_admin_approval_situation(p_org UUID) RETURNS JSONB
LANGUAGE plpgsql STABLE SECURITY DEFINER SET search_path = pg_catalog, pg_temp AS $$
DECLARE
    v JSONB;
    st RECORD;
    a RECORD;
BEGIN
    v := public.license_admin_organization(p_org);
    IF NOT (v ->> 'existe')::boolean THEN
        RETURN v;
    END IF;
    SELECT s.state, s.activated_at, s.activation_event_id INTO st FROM ops_activation.organization_states s WHERE s.organization_id = p_org;
    SELECT x.ticket, x.created_at INTO a FROM public.organization_admin_approvals x WHERE x.organization_id = p_org;
    RETURN v || jsonb_build_object(
        'ativacao', st.state,
        'ativadaEm', st.activated_at,
        'origemAtivacao', CASE WHEN st.state IS DISTINCT FROM 2 THEN NULL
                               WHEN a.ticket IS NOT NULL THEN 'nekkora_admin'
                               WHEN st.activation_event_id IS NOT NULL THEN 'operador'
                               ELSE 'anterior' END,
        'chamado', a.ticket,
        'elegivel', (v ->> 'situacao')::int = 1 AND NOT (v ->> 'bloqueada')::boolean AND (v ->> 'modelo')::int = 1
                    AND st.state IS NOT DISTINCT FROM 1);
END;
$$;

-- Trava a organizacao para a aprovacao e devolve a situacao. Ordem: trava compartilhada do modelo (a mesma da concessao do operador,
-- 063: mudar o modelo, exclusiva, nao corre junto) -> organizacao (FOR UPDATE) -> estado de ativacao (FOR UPDATE), a ordem da 022.
-- As travas valem ate o fim da transacao: uma segunda aprovacao (ou uma ativacao do operador) da mesma organizacao espera e, depois,
-- ve o estado ja confirmado.
CREATE FUNCTION public.org_admin_approval_lock(p_org UUID) RETURNS JSONB
LANGUAGE plpgsql SECURITY DEFINER
SET search_path = pg_catalog, pg_temp SET nekkora.fn_organization_id = ''
AS $$
BEGIN
    PERFORM ops.exigir_read_committed();
    PERFORM pg_catalog.pg_advisory_xact_lock_shared(pg_catalog.hashtextextended('organization_license_model:' || p_org::text, 0));
    PERFORM set_config('nekkora.fn_organization_id', p_org::text, true);
    PERFORM 1 FROM public.organizations o WHERE o.organization_id = p_org FOR UPDATE;
    PERFORM 1 FROM ops_activation.organization_states s WHERE s.organization_id = p_org FOR UPDATE;
    PERFORM set_config('nekkora.fn_organization_id', '', true);
    RETURN public.org_admin_approval_situation(p_org);
END;
$$;

-- A capacidade que a aprovacao aplicaria agora (D1), para o dialogo mostrar antes da confirmacao. Os valores gravados sao os lidos
-- na transacao da aprovacao (org_admin_approval_apply), que vao no resultado.
CREATE FUNCTION public.org_admin_approval_capacity() RETURNS JSONB
LANGUAGE sql STABLE SECURITY DEFINER SET search_path = pg_catalog, pg_temp AS $$
    SELECT jsonb_build_object('maquinas', c.workers_registered, 'simultaneas', c.concurrent_executions, 'pendentes', c.pending_executions,
                              'alertaRegistros', c.log_bytes_daily_alert, 'alertaEventos', c.event_bytes_daily_alert)
      FROM public.organization_approval_capacity c WHERE c.singleton
$$;

-- Resultado gravado de uma aprovacao (NULL se nao existe).
CREATE FUNCTION public.org_admin_approval_find(p_admin UUID, p_operation UUID) RETURNS JSONB
LANGUAGE plpgsql STABLE SECURITY DEFINER SET search_path = pg_catalog, pg_temp AS $$
DECLARE
    g public.organization_admin_approvals;
BEGIN
    SELECT * INTO g FROM public.organization_admin_approvals x WHERE x.admin_id = p_admin AND x.operation_id = p_operation;
    IF NOT FOUND THEN
        RETURN NULL;
    END IF;
    RETURN jsonb_build_object(
        'aprovacao', g.approval_id, 'operacao', g.operation_id, 'organizacao', g.organization_id,
        'organizacaoNome', public.license_admin_organization(g.organization_id) ->> 'nome',
        'anterior', 'aguardando_aprovacao', 'posterior', 'aprovada',
        'justificativa', g.justification, 'chamado', g.ticket, 'ambiente', g.environment, 'registradoEm', g.created_at,
        'limites', jsonb_build_object('maquinas', g.workers_registered, 'simultaneas', g.concurrent_executions,
                                      'pendentes', g.pending_executions, 'alertaRegistros', g.log_bytes_daily_alert,
                                      'alertaEventos', g.event_bytes_daily_alert),
        'situacao', public.org_admin_approval_situation(g.organization_id));
END;
$$;

-- A aprovacao. Chamada DEPOIS de org_admin_approval_lock na mesma transacao (retoma as travas, que ja sao dela). Reconfere a
-- elegibilidade; se a organizacao deixou de ser elegivel, 55000 (nada gravado). Efeitos NUMA transacao, como na 022: aprovacao,
-- estado (primeiro: o gatilho dos limites o le), as cinco revisoes de limite com autor = aprovacao, o evento do ato 3.
CREATE FUNCTION public.org_admin_approval_apply(p_admin UUID, p_session UUID, p_environment TEXT, p_operation UUID, p_org UUID,
                                                p_justification TEXT, p_ticket TEXT)
RETURNS JSONB
LANGUAGE plpgsql SECURITY DEFINER
SET search_path = pg_catalog, pg_temp SET nekkora.fn_organization_id = ''
AS $$
DECLARE
    v_sit JSONB;
    cap public.organization_approval_capacity;
    v_agora TIMESTAMPTZ;
    v_aprovacao UUID := gen_random_uuid();
    v_evento UUID := gen_random_uuid();
    v_rev UUID[];
BEGIN
    IF p_admin IS NULL OR p_session IS NULL OR p_operation IS NULL OR p_org IS NULL OR p_environment IS NULL
       OR p_justification IS NULL OR length(btrim(p_justification)) NOT BETWEEN 10 AND 500
       OR p_ticket IS NULL OR p_ticket !~ '^SUP-[0-9]{1,18}$' THEN
        RAISE EXCEPTION 'aprovacao admin: parametros invalidos' USING ERRCODE = '22023';
    END IF;
    v_sit := public.org_admin_approval_lock(p_org);
    IF NOT coalesce((v_sit ->> 'elegivel')::boolean, false) THEN
        RAISE EXCEPTION 'aprovacao admin: organizacao inelegivel' USING ERRCODE = '55000';
    END IF;
    SELECT * INTO cap FROM public.organization_approval_capacity WHERE singleton;
    IF NOT FOUND THEN
        RAISE EXCEPTION 'aprovacao admin: capacidade da aprovacao nao configurada' USING ERRCODE = '55000';
    END IF;
    v_agora := clock_timestamp();
    INSERT INTO public.organization_admin_approvals (approval_id, operation_id, admin_id, session_id, environment, organization_id,
        organization_status, activation_before, activation_after, activation_event_id, workers_registered, concurrent_executions,
        pending_executions, log_bytes_daily_alert, event_bytes_daily_alert, justification, ticket, created_at)
    VALUES (v_aprovacao, p_operation, p_admin, p_session, p_environment, p_org, 1, 1, 2, v_evento, cap.workers_registered,
            cap.concurrent_executions, cap.pending_executions, cap.log_bytes_daily_alert, cap.event_bytes_daily_alert,
            btrim(p_justification), p_ticket, v_agora);
    UPDATE ops_activation.organization_states SET state = 2, activated_at = v_agora, activation_event_id = v_evento
     WHERE organization_id = p_org AND state = 1;
    IF NOT FOUND THEN
        RAISE EXCEPTION 'aprovacao admin: estado mudou sob a trava' USING ERRCODE = '55000';
    END IF;
    INSERT INTO ops_activation.open_acts (organization_id, txid) VALUES (p_org, pg_current_xact_id());
    v_rev := ARRAY[
        public.provision_resource_limit_by_approval(p_org, 1, 1::smallint, cap.workers_registered, v_aprovacao),
        public.provision_resource_limit_by_approval(p_org, 2, 1::smallint, cap.concurrent_executions, v_aprovacao),
        public.provision_resource_limit_by_approval(p_org, 3, 1::smallint, cap.pending_executions, v_aprovacao),
        public.provision_resource_limit_by_approval(p_org, 4, CASE WHEN cap.log_bytes_daily_alert IS NULL THEN 2 ELSE 1 END::smallint,
                                                    cap.log_bytes_daily_alert, v_aprovacao),
        public.provision_resource_limit_by_approval(p_org, 5, CASE WHEN cap.event_bytes_daily_alert IS NULL THEN 2 ELSE 1 END::smallint,
                                                    cap.event_bytes_daily_alert, v_aprovacao)];
    DELETE FROM ops_activation.open_acts WHERE organization_id = p_org AND txid = pg_current_xact_id();
    INSERT INTO ops_activation.activation_events (event_id, act, organization_id, result, motive, workers_registered, concurrent_executions,
        pending_executions, log_bytes_daily_alert, event_bytes_daily_alert, limit_revision_ids, admin_approval_id, created_at)
    VALUES (v_evento, 3, p_org, 'OK', btrim(p_justification), cap.workers_registered, cap.concurrent_executions, cap.pending_executions,
            cap.log_bytes_daily_alert, cap.event_bytes_daily_alert, v_rev, v_aprovacao, v_agora);
    RETURN public.org_admin_approval_find(p_admin, p_operation);
END;
$$;

-- === 9. Funcoes do dono ADMINISTRATIVO (EXECUTE so da Platform) ===

-- A aprovacao. Respostas (alem de {"sessao": false}): {"confirmacao": false} = falta confirmacao recente; {"recusa": "inexistente" |
-- "suspensa" | "encerrada" | "indisponivel" | "bloqueada" | "por_licenca" | "ja_aprovada" | "sem_estado"} = nada gravado, sem gastar
-- numero; {"conflito": true} = a operacao ja foi usada com outros dados; {"novo": true|false, "evento", ...o resultado de
-- org_admin_approval_find}. 55000 (de org_admin_approval_apply): a organizacao deixou de ser elegivel sob a trava (nada gravado).
CREATE FUNCTION public.admin_org_approve(p_token_hash TEXT, p_environment TEXT, p_org UUID, p_operation UUID, p_justification TEXT,
                                         p_ticket TEXT)
RETURNS JSONB
LANGUAGE plpgsql SECURITY DEFINER SET search_path = pg_catalog, pg_temp AS $$
DECLARE
    s public.admin_sessions;
    v_reason TEXT := btrim(coalesce(p_justification, ''));
    v_prev JSONB;
    v_sit JSONB;
    v_ticket TEXT;
    v JSONB;
    v_event BIGINT;
BEGIN
    IF p_org IS NULL OR p_operation IS NULL OR p_ticket IS NOT NULL OR length(v_reason) NOT BETWEEN 10 AND 500
       OR v_reason ~ '[\x01-\x08\x0b\x0c\x0e-\x1f\x7f]' THEN
        RAISE EXCEPTION 'admin: parametros da aprovacao invalidos' USING ERRCODE = '22023';
    END IF;
    s := public.admin_session_require(p_token_hash, p_environment, ARRAY[3]::smallint[], false);
    IF s.session_id IS NULL THEN
        RETURN jsonb_build_object('sessao', false);
    END IF;
    IF NOT public.admin_permission_held(s.admin_id, 'admin.organizations.approve') THEN
        RAISE EXCEPTION 'admin: sem permissao' USING ERRCODE = '42501';
    END IF;
    -- a operacao e serializada (alem da sessao, ja travada): a segunda requisicao igual espera e ve o resultado da primeira
    PERFORM pg_catalog.pg_advisory_xact_lock(pg_catalog.hashtextextended('admin_org_approve:' || s.admin_id::text || ':' || p_operation::text, 0));
    -- repeticao da mesma operacao: o resultado gravado, nada novo, mesmo que a confirmacao recente ja tenha vencido
    v_prev := public.org_admin_approval_find(s.admin_id, p_operation);
    IF v_prev IS NOT NULL THEN
        IF v_prev ->> 'organizacao' <> p_org::text OR v_prev ->> 'justificativa' <> v_reason THEN
            RETURN jsonb_build_object('sessao', true, 'conflito', true);
        END IF;
        RETURN jsonb_build_object('sessao', true, 'novo', false,
                                  'evento', (SELECT e.event_id FROM public.admin_events e WHERE e.event_type = 'organizacao_aprovada'
                                               AND e.admin_id = s.admin_id AND e.detail ->> 'operacao' = p_operation::text)) || v_prev;
    END IF;
    IF s.step_up_at IS NULL OR clock_timestamp() >= s.step_up_at + interval '5 minutes' THEN
        RETURN jsonb_build_object('sessao', true, 'confirmacao', false);
    END IF;
    -- trava ANTES de conferir: a decisao e tomada sobre o estado confirmado mais recente, e quem chegou depois espera
    v_sit := public.org_admin_approval_lock(p_org);
    IF NOT (v_sit ->> 'existe')::boolean THEN
        RETURN jsonb_build_object('sessao', true, 'recusa', 'inexistente');
    ELSIF (v_sit ->> 'situacao')::int = 2 THEN
        RETURN jsonb_build_object('sessao', true, 'recusa', 'suspensa', 'organizacaoSituacao', v_sit);
    ELSIF (v_sit ->> 'situacao')::int = 3 THEN
        RETURN jsonb_build_object('sessao', true, 'recusa', 'encerrada', 'organizacaoSituacao', v_sit);
    ELSIF (v_sit ->> 'situacao')::int <> 1 THEN
        RETURN jsonb_build_object('sessao', true, 'recusa', 'indisponivel', 'organizacaoSituacao', v_sit);
    ELSIF (v_sit ->> 'bloqueada')::boolean THEN
        RETURN jsonb_build_object('sessao', true, 'recusa', 'bloqueada', 'organizacaoSituacao', v_sit);
    ELSIF (v_sit ->> 'modelo')::int = 2 THEN
        RETURN jsonb_build_object('sessao', true, 'recusa', 'por_licenca', 'organizacaoSituacao', v_sit);
    ELSIF (v_sit ->> 'ativacao')::int = 2 THEN
        RETURN jsonb_build_object('sessao', true, 'recusa', 'ja_aprovada', 'organizacaoSituacao', v_sit);
    ELSIF NOT coalesce((v_sit ->> 'elegivel')::boolean, false) THEN
        RETURN jsonb_build_object('sessao', true, 'recusa', 'sem_estado', 'organizacaoSituacao', v_sit);
    END IF;
    -- so aqui, com tudo conferido e travado: o chamado (recusa acima nao gasta numero) e a aprovacao
    v_ticket := 'SUP-' || nextval('public.admin_support_ticket_seq');
    v := public.org_admin_approval_apply(s.admin_id, s.session_id, p_environment, p_operation, p_org, v_reason, v_ticket);
    v_event := public.admin_event('organizacao_aprovada', 'api', s.admin_id, s.session_id, p_environment,
                                  jsonb_build_object('organizacao', p_org::text, 'operacao', p_operation::text, 'aprovacao', v ->> 'aprovacao',
                                                     'anterior', 'aguardando_aprovacao', 'posterior', 'aprovada'),
                                  NULL, NULL, v_ticket, v_reason);
    RETURN jsonb_build_object('sessao', true, 'novo', true, 'evento', v_event) || v;
END;
$$;

-- Resultado de uma aprovacao do proprio administrador (resposta perdida). Nao cria nada. {"encontrado": false} se nao houve aprovacao.
CREATE FUNCTION public.admin_org_approval_result(p_token_hash TEXT, p_environment TEXT, p_operation UUID) RETURNS JSONB
LANGUAGE plpgsql SECURITY DEFINER SET search_path = pg_catalog, pg_temp AS $$
DECLARE
    s public.admin_sessions;
    v JSONB;
BEGIN
    IF p_operation IS NULL THEN
        RAISE EXCEPTION 'admin: operacao obrigatoria' USING ERRCODE = '22023';
    END IF;
    s := public.admin_session_require(p_token_hash, p_environment, ARRAY[3]::smallint[], false);
    IF s.session_id IS NULL THEN
        RETURN jsonb_build_object('sessao', false);
    END IF;
    IF NOT public.admin_permission_held(s.admin_id, 'admin.organizations.approve') THEN
        RAISE EXCEPTION 'admin: sem permissao' USING ERRCODE = '42501';
    END IF;
    v := public.org_admin_approval_find(s.admin_id, p_operation);
    IF v IS NULL THEN
        RETURN jsonb_build_object('sessao', true, 'encontrado', false);
    END IF;
    RETURN jsonb_build_object('sessao', true, 'encontrado', true,
                              'evento', (SELECT e.event_id FROM public.admin_events e WHERE e.event_type = 'organizacao_aprovada'
                                           AND e.admin_id = s.admin_id AND e.detail ->> 'operacao' = p_operation::text)) || v;
END;
$$;

-- A ficha (083) passa a trazer, em cada vinculo, a situacao de aprovacao da organizacao. O resto e identico a 083.
CREATE OR REPLACE FUNCTION public.admin_user_detail(p_token_hash TEXT, p_environment TEXT, p_identity UUID, p_operation UUID) RETURNS JSONB
LANGUAGE plpgsql SECURITY DEFINER SET search_path = pg_catalog, pg_temp AS $$
DECLARE
    s public.admin_sessions;
    v JSONB;
    v_prev TEXT;
BEGIN
    IF p_identity IS NULL OR p_operation IS NULL THEN
        RAISE EXCEPTION 'admin: usuario e operacao obrigatorios' USING ERRCODE = '22023';
    END IF;
    s := public.admin_session_require(p_token_hash, p_environment, ARRAY[3]::smallint[], false);
    IF s.session_id IS NULL THEN
        RETURN jsonb_build_object('sessao', false);
    END IF;
    IF NOT public.admin_permission_held(s.admin_id, 'admin.users.read') THEN
        RAISE EXCEPTION 'admin: sem permissao' USING ERRCODE = '42501';
    END IF;
    SELECT jsonb_build_object(
               'id', i.identity_id, 'displayName', i.display_name, 'email', i.email, 'status', i.status,
               'emailVerifiedAt', i.email_verified_at, 'createdAt', i.created_at,
               'links', coalesce((
                   SELECT jsonb_agg(jsonb_build_object(
                              'organizationId', o.organization_id, 'organizationName', o.name, 'organizationStatus', o.status,
                              'accountType', u.account_type, 'accountStatus', u.status,
                              'membershipStatus', coalesce(om.status, cm.status),
                              'roles', coalesce((SELECT jsonb_agg(r.code ORDER BY r.code)
                                                   FROM public.organization_role_assignments a
                                                   JOIN public.roles r ON r.role_id = a.role_id
                                                  WHERE om.membership_id IS NOT NULL AND a.organization_id = om.organization_id
                                                    AND a.membership_id = om.membership_id AND a.status = 1), '[]'::jsonb),
                              'approval', public.org_admin_approval_situation(o.organization_id))
                              ORDER BY o.name, o.organization_id)
                     FROM public.identity_users iu
                     JOIN public.users u ON u.user_id = iu.user_id
                     JOIN public.organizations o ON o.organization_id = u.organization_id
                     LEFT JOIN public.organization_memberships om ON om.user_id = u.user_id AND om.organization_id = u.organization_id
                     LEFT JOIN public.client_memberships cm ON cm.user_id = u.user_id AND cm.organization_id = u.organization_id
                    WHERE iu.identity_id = i.identity_id), '[]'::jsonb),
               'canApproveOrganizations', public.admin_permission_held(s.admin_id, 'admin.organizations.approve'),
               'approvalCapacity', CASE WHEN public.admin_permission_held(s.admin_id, 'admin.organizations.approve')
                                        THEN public.org_admin_approval_capacity() END)
      INTO v
      FROM public.identities i WHERE i.identity_id = p_identity;
    IF v IS NULL THEN
        RETURN jsonb_build_object('sessao', true, 'encontrado', false);
    END IF;
    SELECT e.detail ->> 'usuario' INTO v_prev FROM public.admin_events e
     WHERE e.event_type = 'usuario_consultado' AND e.admin_id = s.admin_id AND e.detail ->> 'operacao' = p_operation::text;
    IF v_prev IS NOT NULL AND v_prev <> p_identity::text THEN
        RAISE EXCEPTION 'admin: operacao ja usada para outro usuario' USING ERRCODE = '22023';
    END IF;
    IF v_prev IS NULL THEN
        INSERT INTO public.admin_events (instance_id, environment, source, event_type, admin_id, session_id, detail)
        VALUES ((SELECT instance_id FROM public.admin_instance), p_environment, 'api', 'usuario_consultado', s.admin_id, s.session_id,
                jsonb_build_object('usuario', p_identity::text, 'operacao', p_operation::text))
        ON CONFLICT DO NOTHING;
    END IF;
    RETURN v || jsonb_build_object('sessao', true, 'encontrado', true);
END;
$$;

-- === 10. Donos e privilegios ===
DO $$
DECLARE
    f TEXT;
BEGIN
    EXECUTE 'ALTER FUNCTION public.provision_resource_limit_by_approval(uuid, integer, smallint, bigint, uuid) OWNER TO nekkora_provisioning_owner';
    EXECUTE 'REVOKE ALL ON FUNCTION public.provision_resource_limit_by_approval(uuid, integer, smallint, bigint, uuid) FROM PUBLIC';
    EXECUTE 'GRANT EXECUTE ON FUNCTION public.provision_resource_limit_by_approval(uuid, integer, smallint, bigint, uuid) TO nekkora_ops_mfa_owner';
    FOREACH f IN ARRAY ARRAY['public.org_admin_approval_situation(uuid)', 'public.org_admin_approval_lock(uuid)',
                             'public.org_admin_approval_find(uuid, uuid)', 'public.org_admin_approval_capacity()',
                             'public.org_admin_approval_apply(uuid, uuid, text, uuid, uuid, text, text)'] LOOP
        EXECUTE format('ALTER FUNCTION %s OWNER TO nekkora_ops_mfa_owner', f);
        EXECUTE format('REVOKE ALL ON FUNCTION %s FROM PUBLIC', f);
        EXECUTE format('GRANT EXECUTE ON FUNCTION %s TO nekkora_admin_owner', f);
    END LOOP;
    FOREACH f IN ARRAY ARRAY['public.admin_org_approve(text, text, uuid, uuid, text, text)', 'public.admin_org_approval_result(text, text, uuid)'] LOOP
        EXECUTE format('ALTER FUNCTION %s OWNER TO nekkora_admin_owner', f);
        EXECUTE format('REVOKE ALL ON FUNCTION %s FROM PUBLIC', f);
        EXECUTE format('GRANT EXECUTE ON FUNCTION %s TO nekkora_platform', f);
    END LOOP;
END;
$$;
-- o dono da ativacao le a organizacao pela funcao do dono de licencas (situacao, bloqueio, modelo), sem acesso novo a tabelas
GRANT EXECUTE ON FUNCTION public.license_admin_organization(uuid) TO nekkora_ops_mfa_owner;
COMMENT ON FUNCTION public.admin_org_approve(text, text, uuid, uuid, text, text) IS
    'ADMIN-005: aprovacao de organizacao (AGUARDANDO_ATIVACAO -> ATIVADA da 022) pelo Nekkora Admin; admin.organizations.approve, '
    'confirmacao recente, justificativa, chamado SUP-<n> gerado; capacidade da organization_approval_capacity; atomica e idempotente por '
    'operacao; nao concede licenca, nao muda papeis, automacoes, situacao, bloqueio nem modelo';

-- === 11. Invariantes ===
DO $$
DECLARE
    p RECORD;
    t TEXT;
BEGIN
    FOR p IN SELECT q.oid, q.proname, pg_get_userbyid(q.proowner) AS dono, q.prosecdef, q.proconfig FROM pg_proc q
              WHERE q.pronamespace = 'public'::regnamespace
                AND (q.proname LIKE 'org\_admin\_approval\_%' OR q.proname LIKE 'admin\_org\_approv%'
                     OR q.proname = 'provision_resource_limit_by_approval') LOOP
        IF NOT p.prosecdef OR NOT coalesce(p.proconfig @> ARRAY['search_path=pg_catalog, pg_temp'], false)
           OR has_function_privilege('public', p.oid, 'EXECUTE') THEN
            RAISE EXCEPTION '087: funcao % fora do padrao', p.proname;
        END IF;
        IF p.proname LIKE 'org\_admin\_approval\_%' AND (p.dono <> 'nekkora_ops_mfa_owner'
           OR has_function_privilege('nekkora_platform', p.oid, 'EXECUTE') OR NOT has_function_privilege('nekkora_admin_owner', p.oid, 'EXECUTE')) THEN
            RAISE EXCEPTION '087: % deve ser do dono da ativacao e executada so pelo dono administrativo', p.proname;
        END IF;
        IF p.proname LIKE 'admin\_org\_approv%' AND (p.dono <> 'nekkora_admin_owner' OR NOT has_function_privilege('nekkora_platform', p.oid, 'EXECUTE')) THEN
            RAISE EXCEPTION '087: % deve ser do dono administrativo e executada pela Platform', p.proname;
        END IF;
        IF p.proname = 'provision_resource_limit_by_approval' AND (p.dono <> 'nekkora_provisioning_owner'
           OR NOT has_function_privilege('nekkora_ops_mfa_owner', p.oid, 'EXECUTE')
           OR has_function_privilege('nekkora_platform', p.oid, 'EXECUTE') OR has_function_privilege('nekkora_admin_owner', p.oid, 'EXECUTE')
           OR has_function_privilege('nekkora_provisioning', p.oid, 'EXECUTE')) THEN
            RAISE EXCEPTION '087: provision_resource_limit_by_approval deve ser do dono do provisionamento e executada so pelo dono da ativacao';
        END IF;
    END LOOP;
    IF (SELECT count(*) FROM pg_proc q WHERE q.pronamespace = 'public'::regnamespace
          AND (q.proname LIKE 'org\_admin\_approval\_%' OR q.proname LIKE 'admin\_org\_approv%'
               OR q.proname = 'provision_resource_limit_by_approval')) <> 8 THEN
        RAISE EXCEPTION '087: quantidade de funcoes inesperada';
    END IF;
    IF pg_get_userbyid((SELECT proowner FROM pg_proc WHERE oid = 'public.admin_user_detail(text, text, uuid, uuid)'::regprocedure)) <> 'nekkora_admin_owner' THEN
        RAISE EXCEPTION '087: admin_user_detail mudou de dono';
    END IF;
    -- o dono administrativo continua sem acesso direto ao estado de ativacao, as aprovacoes, a capacidade e aos limites
    IF has_schema_privilege('nekkora_admin_owner', 'ops_activation', 'USAGE') THEN
        RAISE EXCEPTION '087: nekkora_admin_owner nao pode usar ops_activation';
    END IF;
    FOREACH t IN ARRAY ARRAY['organization_admin_approvals', 'organization_approval_capacity', 'organization_resource_limit_revisions'] LOOP
        IF has_any_column_privilege('nekkora_admin_owner', 'public.' || t, 'SELECT')
           OR has_any_column_privilege('nekkora_admin_owner', 'public.' || t, 'INSERT')
           OR has_any_column_privilege('nekkora_admin_owner', 'public.' || t, 'UPDATE') THEN
            RAISE EXCEPTION '087: nekkora_admin_owner nao pode acessar %', t;
        END IF;
    END LOOP;
    -- a Platform nao le nem escreve as aprovacoes nem a configuracao
    IF has_table_privilege('nekkora_platform', 'public.organization_admin_approvals', 'SELECT,INSERT,UPDATE,DELETE')
       OR has_table_privilege('nekkora_platform', 'public.organization_approval_capacity', 'SELECT,INSERT,UPDATE,DELETE') THEN
        RAISE EXCEPTION '087: privilegio indevido da Platform';
    END IF;
    -- o dono da ativacao so le a configuracao; nas aprovacoes, so le e inclui
    IF has_table_privilege('nekkora_ops_mfa_owner', 'public.organization_approval_capacity', 'INSERT,UPDATE,DELETE')
       OR has_table_privilege('nekkora_ops_mfa_owner', 'public.organization_admin_approvals', 'UPDATE,DELETE,TRUNCATE') THEN
        RAISE EXCEPTION '087: privilegio indevido do dono da ativacao';
    END IF;
    -- a capacidade inicial e a da 066 (D1)
    IF (SELECT count(*) FROM public.organization_approval_capacity c
         WHERE c.workers_registered = 50 AND c.concurrent_executions = 5 AND c.pending_executions = 50
           AND c.log_bytes_daily_alert IS NULL AND c.event_bytes_daily_alert IS NULL) <> 1 THEN
        RAISE EXCEPTION '087: capacidade inicial da aprovacao diferente da decisao D1 (50/5/50, sem limiar)';
    END IF;
END;
$$;

COMMIT;
