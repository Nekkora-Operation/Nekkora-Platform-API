-- Nekkora Platform - Demandas (CATALOGO-SALDO-001, entrega E1).
-- Contrato: docs/catalogo-saldo-001/CONTRATO.md. Procedimento do lado da Nekkora: ops/catalogo/catalogo.sh.
--
-- CANDIDATA ate a aprovacao do PR. Vem depois da 079.
--
-- O QUE FAZ
--   1. demands: a SOLICITACAO GRATUITA de uma oferta sob orcamento (por exemplo o AI Piloto), feita por quem tem demand.request
--      (081) NO AMBIENTE DE TRABALHO da demanda (D10 = b: ORG_ADMIN em qualquer ambiente; WORKSPACE_ADMIN so nos que administra).
--      Guarda a VERSAO da oferta vista ao solicitar, titulo, descricao, a chave idempotente do navegador e a situacao:
--      RECEBIDA -> EM ANALISE -> ENCERRADA (Nekkora, pelo procedimento) ou CANCELADA (pela organizacao, antes de encerrar).
--   2. demand_events: a trilha imutavel dos atos (solicitar, cancelar: pessoa da organizacao; analisar, encerrar: Nekkora, com
--      quem autorizou e chamado).
--
-- NAO GERA COBRANCA, CREDITO, CONTRATACAO, ORCAMENTO NEM LICENCA: nenhuma coluna de valor, nenhum vinculo financeiro. O orcamento
-- (E2) ainda depende de decisoes da titular (D12 e a revisao de parcelas) e da autorizacao de elevacao no laboratorio.
--
-- QUEM FAZ O QUE
--   - Platform (nekkora_platform): le e cria demandas da organizacao do contexto (RLS); so CANCELA (estado 3); grava os eventos 1 e 3.
--   - Procedimento do migrador (catalogo.sh, D8 = B): le as demandas de todas as organizacoes (e para a Nekkora que elas foram
--     enviadas), passa a EM ANALISE (2) ou ENCERRADA (4, com a nota mostrada a organizacao) e grava os eventos 2 e 4. Sem elevacao:
--     as tabelas sao do migrador; as politicas migrator_demand_* sao so dele.
--
-- REVERSAO (manual):
--   BEGIN;
--   DROP TABLE public.demand_events, public.demands;
--   DROP FUNCTION public.demand_on_insert(), public.demand_on_update(), public.demand_event_on_insert();
--   COMMIT;
--
-- SEM ELEVACAO: tabelas novas do migrador, gatilhos SECURITY INVOKER, nenhum papel novo, nenhuma funcao SECURITY DEFINER.

BEGIN;

-- === 1. Pre-condicoes ===
DO $$
BEGIN
    IF to_regclass('public.catalog_offer_versions') IS NULL THEN
        RAISE EXCEPTION '080: a 079 nao foi aplicada';
    END IF;
    IF to_regprocedure('public.access_workspace_permission(uuid, uuid, uuid, text)') IS NULL
       OR to_regprocedure('public.organization_held(uuid)') IS NULL THEN
        RAISE EXCEPTION '080 exige a 071 e a 075 aplicadas';
    END IF;
    IF to_regclass('public.demands') IS NOT NULL THEN
        RAISE EXCEPTION '080: demands ja existe';
    END IF;
    IF EXISTS (SELECT 1 FROM pg_roles WHERE rolname = current_user AND (rolsuper OR rolbypassrls OR rolcreaterole)) THEN
        RAISE EXCEPTION '080 roda SEM elevacao: o papel % esta com SUPERUSER, BYPASSRLS ou CREATEROLE', current_user;
    END IF;
END;
$$;

-- === 2. Demanda ===
CREATE TABLE public.demands (
    demand_id                    UUID PRIMARY KEY DEFAULT gen_random_uuid(),
    organization_id              UUID NOT NULL,
    workspace_id                 UUID NOT NULL,
    offer_id                     UUID NOT NULL,
    offer_version                INTEGER NOT NULL,
    title                        TEXT NOT NULL CHECK (char_length(title) BETWEEN 5 AND 120 AND title = btrim(title)),
    description                  TEXT NOT NULL CHECK (char_length(description) BETWEEN 20 AND 4000 AND description = btrim(description)),
    request_key                  UUID NOT NULL,
    state                        SMALLINT NOT NULL CHECK (state BETWEEN 1 AND 4),
    requested_by_membership_id   UUID NOT NULL,
    cancelled_by_membership_id   UUID,
    closing_note                 TEXT CHECK (char_length(closing_note) BETWEEN 10 AND 1000 AND closing_note = btrim(closing_note)),
    created_at                   TIMESTAMPTZ NOT NULL DEFAULT clock_timestamp(),
    updated_at                   TIMESTAMPTZ NOT NULL DEFAULT clock_timestamp(),
    closed_at                    TIMESTAMPTZ,
    UNIQUE (organization_id, demand_id),
    UNIQUE (organization_id, request_key),
    FOREIGN KEY (organization_id, workspace_id) REFERENCES public.workspaces (organization_id, workspace_id) ON DELETE RESTRICT,
    FOREIGN KEY (offer_id, offer_version) REFERENCES public.catalog_offer_versions (offer_id, version_number) ON DELETE RESTRICT,
    FOREIGN KEY (organization_id, requested_by_membership_id) REFERENCES public.organization_memberships (organization_id, membership_id) ON DELETE RESTRICT,
    FOREIGN KEY (organization_id, cancelled_by_membership_id) REFERENCES public.organization_memberships (organization_id, membership_id) ON DELETE RESTRICT,
    -- cancelada: com quem cancelou; encerrada: com a nota; terminais (3, 4): com o instante
    CHECK ((state = 3) = (cancelled_by_membership_id IS NOT NULL)),
    CHECK ((state = 4) = (closing_note IS NOT NULL)),
    CHECK ((state IN (3, 4)) = (closed_at IS NOT NULL))
);
CREATE INDEX ix_demands_listing ON public.demands (organization_id, created_at DESC, demand_id DESC);
CREATE INDEX ix_demands_open ON public.demands (state, created_at) WHERE state IN (1, 2);
COMMENT ON TABLE public.demands IS
    'Demanda (080): solicitacao GRATUITA de uma oferta sob orcamento, num ambiente de trabalho. Nao gera cobranca, credito, '
    'contratacao nem licenca. offer_version: a versao vista ao solicitar. closing_note: a resposta da Nekkora ao encerrar, '
    'mostrada a organizacao.';
COMMENT ON COLUMN public.demands.state IS '1=SUBMITTED (recebida), 2=IN_REVIEW (em analise), 3=CANCELLED (pela organizacao), 4=CLOSED (pela Nekkora)';

-- === 3. Trilha ===
CREATE TABLE public.demand_events (
    event_id               UUID PRIMARY KEY DEFAULT gen_random_uuid(),
    organization_id        UUID NOT NULL,
    demand_id              UUID NOT NULL,
    act                    SMALLINT NOT NULL CHECK (act BETWEEN 1 AND 4),
    actor_membership_id    UUID,
    authorized_by          TEXT CHECK (char_length(btrim(authorized_by)) BETWEEN 3 AND 200),
    ticket                 TEXT CHECK (char_length(btrim(ticket)) BETWEEN 3 AND 200),
    correlation_id         UUID NOT NULL,
    at                     TIMESTAMPTZ NOT NULL DEFAULT clock_timestamp(),
    FOREIGN KEY (organization_id, demand_id) REFERENCES public.demands (organization_id, demand_id) ON DELETE RESTRICT,
    FOREIGN KEY (organization_id, actor_membership_id) REFERENCES public.organization_memberships (organization_id, membership_id) ON DELETE RESTRICT,
    -- atos da organizacao (1, 3): com a pessoa e sem a trilha do procedimento; atos da Nekkora (2, 4): o contrario
    CHECK ((act IN (1, 3)) = (actor_membership_id IS NOT NULL)),
    CHECK ((act IN (2, 4)) = (authorized_by IS NOT NULL)),
    CHECK ((act IN (2, 4)) = (ticket IS NOT NULL))
);
CREATE INDEX ix_demand_events_demand ON public.demand_events (organization_id, demand_id, at);
COMMENT ON COLUMN public.demand_events.act IS
    '1=SUBMITTED, 3=CANCELLED (pessoa da organizacao); 2=REVIEW_STARTED, 4=CLOSED (Nekkora, pelo procedimento: authorized_by e ticket)';

-- === 4. Regras ===
CREATE FUNCTION public.demand_on_insert() RETURNS TRIGGER
LANGUAGE plpgsql SET search_path = pg_catalog, pg_temp AS $$
DECLARE
    v RECORD;
BEGIN
    NEW.created_at := clock_timestamp();
    NEW.updated_at := NEW.created_at;
    IF NEW.state <> 1 OR NEW.cancelled_by_membership_id IS NOT NULL OR NEW.closing_note IS NOT NULL OR NEW.closed_at IS NOT NULL THEN
        RAISE EXCEPTION 'demanda nasce recebida' USING ERRCODE = '23514';
    END IF;
    -- D10 = b, no escopo do ambiente: demand.request no ambiente da demanda (papel da organizacao ou do proprio ambiente)
    IF NOT public.access_workspace_permission(NEW.organization_id, NEW.requested_by_membership_id, NEW.workspace_id, 'demand.request') THEN
        RAISE EXCEPTION 'sem demand.request no ambiente' USING ERRCODE = '42501';
    END IF;
    IF public.organization_held(NEW.organization_id) THEN
        RAISE EXCEPTION 'organizacao bloqueada pela Nekkora' USING ERRCODE = '42501';
    END IF;
    -- so a versao VIGENTE, publicada, de uma oferta sob orcamento
    SELECT cv.version_number, cv.state, cv.kind INTO v FROM public.catalog_offer_versions cv
     WHERE cv.offer_id = NEW.offer_id ORDER BY cv.version_number DESC LIMIT 1;
    IF v IS NULL OR v.version_number <> NEW.offer_version OR v.state <> 1 OR v.kind <> 2 THEN
        RAISE EXCEPTION 'oferta indisponivel para demanda' USING ERRCODE = '23514';
    END IF;
    RETURN NEW;
END;
$$;
CREATE TRIGGER trg_demands_on_insert BEFORE INSERT ON public.demands
    FOR EACH ROW EXECUTE FUNCTION public.demand_on_insert();

CREATE FUNCTION public.demand_on_update() RETURNS TRIGGER
LANGUAGE plpgsql SET search_path = pg_catalog, pg_temp AS $$
BEGIN
    IF NEW.demand_id <> OLD.demand_id OR NEW.organization_id <> OLD.organization_id OR NEW.workspace_id <> OLD.workspace_id
       OR NEW.offer_id <> OLD.offer_id OR NEW.offer_version <> OLD.offer_version OR NEW.title <> OLD.title
       OR NEW.description <> OLD.description OR NEW.request_key <> OLD.request_key
       OR NEW.requested_by_membership_id <> OLD.requested_by_membership_id OR NEW.created_at <> OLD.created_at THEN
        RAISE EXCEPTION 'conteudo da demanda imutavel' USING ERRCODE = '23514';
    END IF;
    IF OLD.state IN (3, 4) THEN
        RAISE EXCEPTION 'demanda encerrada nao muda' USING ERRCODE = '23514';
    END IF;
    -- transicoes: 1 -> 2 (Nekkora); 1|2 -> 3 (organizacao); 1|2 -> 4 (Nekkora)
    IF NOT ((OLD.state = 1 AND NEW.state = 2) OR NEW.state IN (3, 4)) THEN
        RAISE EXCEPTION 'transicao de demanda invalida' USING ERRCODE = '23514';
    END IF;
    -- a Platform so cancela; analisar e encerrar sao do procedimento da Nekkora
    IF current_user = 'nekkora_platform' AND NEW.state <> 3 THEN
        RAISE EXCEPTION 'a Platform so cancela demandas' USING ERRCODE = '42501';
    END IF;
    IF current_user <> 'nekkora_platform' AND NEW.state = 3 THEN
        RAISE EXCEPTION 'so a organizacao cancela' USING ERRCODE = '42501';
    END IF;
    IF NEW.state = 3 AND NOT public.access_workspace_permission(NEW.organization_id, NEW.cancelled_by_membership_id, NEW.workspace_id, 'demand.request') THEN
        RAISE EXCEPTION 'sem demand.request no ambiente' USING ERRCODE = '42501';
    END IF;
    NEW.updated_at := clock_timestamp();
    IF NEW.state IN (3, 4) THEN
        NEW.closed_at := NEW.updated_at;
    END IF;
    RETURN NEW;
END;
$$;
CREATE TRIGGER trg_demands_on_update BEFORE UPDATE ON public.demands
    FOR EACH ROW EXECUTE FUNCTION public.demand_on_update();

CREATE FUNCTION public.demand_event_on_insert() RETURNS TRIGGER
LANGUAGE plpgsql SET search_path = pg_catalog, pg_temp AS $$
DECLARE
    v_state SMALLINT;
BEGIN
    NEW.at := clock_timestamp();
    IF (current_user = 'nekkora_platform') <> (NEW.act IN (1, 3)) THEN
        RAISE EXCEPTION 'ato fora de quem o registra' USING ERRCODE = '42501';
    END IF;
    -- o evento acompanha a situacao ja gravada na mesma transacao
    SELECT d.state INTO v_state FROM public.demands d WHERE d.organization_id = NEW.organization_id AND d.demand_id = NEW.demand_id;
    IF v_state IS NULL OR (NEW.act = 1 AND v_state <> 1) OR (NEW.act = 2 AND v_state <> 2) OR (NEW.act = 3 AND v_state <> 3)
       OR (NEW.act = 4 AND v_state <> 4) THEN
        RAISE EXCEPTION 'evento fora da situacao da demanda' USING ERRCODE = '23514';
    END IF;
    -- cada ato no maximo uma vez por demanda (um ato repetido sem mudanca de situacao nao entra na trilha)
    IF EXISTS (SELECT 1 FROM public.demand_events e WHERE e.organization_id = NEW.organization_id AND e.demand_id = NEW.demand_id AND e.act = NEW.act) THEN
        RAISE EXCEPTION 'ato ja registrado nesta demanda' USING ERRCODE = '23514';
    END IF;
    RETURN NEW;
END;
$$;
CREATE TRIGGER trg_demand_events_on_insert BEFORE INSERT ON public.demand_events
    FOR EACH ROW EXECUTE FUNCTION public.demand_event_on_insert();

CREATE TRIGGER trg_demand_events_prevent_update BEFORE UPDATE ON public.demand_events
    FOR EACH ROW EXECUTE FUNCTION public.prevent_update();
DO $$
DECLARE
    t TEXT;
BEGIN
    FOREACH t IN ARRAY ARRAY['demands', 'demand_events'] LOOP
        EXECUTE format('CREATE TRIGGER trg_%s_prevent_delete BEFORE DELETE ON public.%I FOR EACH ROW EXECUTE FUNCTION public.prevent_delete()', t, t);
        EXECUTE format('CREATE TRIGGER trg_%s_prevent_truncate BEFORE TRUNCATE ON public.%I FOR EACH STATEMENT EXECUTE FUNCTION public.prevent_truncate()', t, t);
        EXECUTE format('ALTER TABLE public.%I ENABLE ROW LEVEL SECURITY', t);
        EXECUTE format('ALTER TABLE public.%I FORCE ROW LEVEL SECURITY', t);
        EXECUTE format('CREATE POLICY tenant_request_context ON public.%I AS PERMISSIVE FOR ALL TO nekkora_platform '
                       'USING (organization_id = current_setting(''nekkora.organization_id'', true)::uuid) '
                       'WITH CHECK (organization_id = current_setting(''nekkora.organization_id'', true)::uuid)', t);
        EXECUTE format('REVOKE ALL ON public.%I FROM PUBLIC', t);
    END LOOP;
END;
$$;

-- === 5. Politicas do procedimento (so o migrador: a RLS forcada vale tambem para o dono) ===
CREATE POLICY migrator_demand_read ON public.demands AS PERMISSIVE FOR SELECT TO CURRENT_USER USING (true);
CREATE POLICY migrator_demand_update ON public.demands AS PERMISSIVE FOR UPDATE TO CURRENT_USER USING (true) WITH CHECK (true);
CREATE POLICY migrator_demand_read ON public.demand_events AS PERMISSIVE FOR SELECT TO CURRENT_USER USING (true);
CREATE POLICY migrator_demand_insert ON public.demand_events AS PERMISSIVE FOR INSERT TO CURRENT_USER WITH CHECK (act IN (2, 4));

-- === 6. Privilegios ===
REVOKE ALL ON FUNCTION public.demand_on_insert(), public.demand_on_update(), public.demand_event_on_insert() FROM PUBLIC;
GRANT SELECT, INSERT ON public.demands TO nekkora_platform;
GRANT UPDATE (state, cancelled_by_membership_id, updated_at, closed_at) ON public.demands TO nekkora_platform;
-- a trilha do procedimento (quem autorizou, chamado) fica com a Nekkora: a Platform le so as demais colunas
GRANT INSERT ON public.demand_events TO nekkora_platform;
GRANT SELECT (event_id, organization_id, demand_id, act, actor_membership_id, correlation_id, at) ON public.demand_events TO nekkora_platform;

-- === 7. Invariantes ===
DO $$
DECLARE
    r TEXT;
    t TEXT;
BEGIN
    FOREACH t IN ARRAY ARRAY['demands', 'demand_events'] LOOP
        IF NOT EXISTS (SELECT 1 FROM pg_class c WHERE c.oid = ('public.' || t)::regclass AND c.relrowsecurity AND c.relforcerowsecurity) THEN
            RAISE EXCEPTION '080: RLS ausente em %', t;
        END IF;
        IF has_table_privilege('nekkora_platform', 'public.' || t, 'DELETE, TRUNCATE') THEN
            RAISE EXCEPTION '080: a Platform apaga em %', t;
        END IF;
        FOREACH r IN ARRAY ARRAY['nekkora_portal', 'nekkora_provisioning', 'nekkora_ingestion'] LOOP
            CONTINUE WHEN to_regrole(r) IS NULL;
            IF has_table_privilege(r, 'public.' || t, 'SELECT, INSERT, UPDATE, DELETE') THEN
                RAISE EXCEPTION '080: o papel % alcanca %', r, t;
            END IF;
        END LOOP;
    END LOOP;
    IF has_column_privilege('nekkora_platform', 'public.demands', 'closing_note', 'UPDATE')
       OR has_column_privilege('nekkora_platform', 'public.demands', 'title', 'UPDATE')
       OR has_column_privilege('nekkora_platform', 'public.demands', 'offer_version', 'UPDATE')
       OR has_table_privilege('nekkora_platform', 'public.demand_events', 'UPDATE')
       OR has_column_privilege('nekkora_platform', 'public.demand_events', 'ticket', 'SELECT') THEN
        RAISE EXCEPTION '080: privilegio alem do previsto';
    END IF;
    SELECT string_agg(p.tablename || '.' || p.policyname, ', ') INTO t FROM pg_policies p
     WHERE p.policyname LIKE 'migrator_demand_%' AND p.roles <> ARRAY[current_user::name];
    IF t IS NOT NULL THEN RAISE EXCEPTION '080: politica fora do migrador: %', t; END IF;
END;
$$;

COMMIT;
