-- Nekkora Platform - Agendamentos de execucoes remotas (AGENDAMENTO-001).
-- Contrato: docs/agendamento-001/CONTRATO.md.
--
-- CANDIDATA ate a aprovacao do PR. Vem depois da 077 (AMBIENTE-PYTHON-002). Numero 078 conferido em 01/12/2026 contra a dev
-- (077) e todos os branches remotos; se outra 078 entrar antes, esta e renumerada.
--
-- O MODELO ANTIGO NAO PARTICIPA (D1): as tabelas automation_schedules, automation_schedule_revisions e
-- automation_schedule_occurrences (009/010), os papeis nekkora_scheduler(_owner) e as funcoes da 012 sao ligados a tabela
-- executions do modelo antigo, nunca foram usados pela aplicacao e NAO sao lidos, alterados nem reaproveitados aqui.
--
-- O QUE FAZ
--   1. remote_schedules: o agendamento (nome, situacao, responsavel, revisao vigente, proxima ocorrencia em UTC). Exclusao e
--      logica (situacao 4): o historico continua.
--   2. remote_schedule_revisions: a configuracao IMUTAVEL de cada revisao: recorrencia (uma vez, todos os dias, dias da
--      semana), data/dias/horario LOCAIS e o fuso IANA; versao publicada fixa, maquina, modo do ambiente e as REFERENCIAS do
--      Python escolhido (instalacao e versao) e, no ambiente por execucao, do aceite vigente (D7). Nenhum caminho, nenhum segredo.
--   3. remote_schedule_occurrences: cada ocorrencia tratada, unica por (agendamento, instante previsto): solicitacao criada
--      (com a execucao remota) ou nao iniciada (com o motivo), com a revisao e o responsavel daquele momento.
--   4. remote_schedule_events: a trilha dos atos (criar, editar, pausar, reativar, excluir, assumir a responsabilidade) e dos
--      atos do agendador (pausa automatica, encerramento). Ato do agendador = sem pessoa (actor_membership_id nulo).
--   5. remote_schedule_queue: uma linha por agendamento com o instante da proxima ocorrencia, SO identificadores e instante.
--      E a unica leitura sem contexto de organizacao (como a 055): o ciclo descobre o que venceu e entra em cada organizacao.
--
-- O QUE NAO FAZ: nao cria execucoes (quem cria e a aplicacao, pelo mesmo caminho da solicitacao manual, que o banco reconfere
-- pela 046/064/066/075); nao altera remote_executions nem remote_attempts (a origem "agendamento" e lida pela ocorrencia);
-- nao concede licenca, autorizacao nem capacidade.
--
-- DADOS EXISTENTES: nenhuma linha existente e alterada.
--
-- REVERSAO (manual, so enquanto nao houver agendamento em uso):
--   BEGIN;
--   DROP TABLE public.remote_schedule_queue, public.remote_schedule_events, public.remote_schedule_occurrences,
--              public.remote_schedule_revisions, public.remote_schedules;
--   DROP FUNCTION public.remote_schedule_on_insert(), public.remote_schedule_on_update(), public.remote_schedule_sync_queue(),
--                 public.remote_schedule_revision_on_insert(), public.remote_schedule_occurrence_on_insert(),
--                 public.remote_schedule_event_on_insert();
--   COMMIT;
--
-- SEM ELEVACAO: tabelas novas, gatilhos SECURITY INVOKER. Nenhum papel novo, nenhuma funcao SECURITY DEFINER, nenhum
-- privilegio para o canal das maquinas (nekkora_ingestion nao le nada daqui).

BEGIN;

-- === 1. Pre-condicoes ===
DO $$
BEGIN
    IF NOT EXISTS (SELECT 1 FROM information_schema.columns WHERE table_schema = 'public' AND table_name = 'automation_runtime_requirements'
                    AND column_name = 'automation_version_id') THEN
        RAISE EXCEPTION '078: a 077 nao foi aplicada';
    END IF;
    IF to_regclass('public.managed_environment_authorizations') IS NULL OR to_regprocedure('public.organization_held(uuid)') IS NULL
       OR to_regprocedure('public.agent_workspace_permission(uuid, uuid, uuid, text)') IS NULL THEN
        RAISE EXCEPTION '078 exige a 025, a 075 e a 076 aplicadas';
    END IF;
    IF to_regclass('public.remote_schedules') IS NOT NULL THEN
        RAISE EXCEPTION '078: remote_schedules ja existe';
    END IF;
    IF NOT EXISTS (SELECT 1 FROM public.permissions WHERE code = 'automation_schedule.manage')
       OR NOT EXISTS (SELECT 1 FROM public.permissions WHERE code = 'automation_schedule.read') THEN
        RAISE EXCEPTION '078: as permissoes automation_schedule.read/manage (009) nao existem';
    END IF;
END;
$$;

-- === 2. Agendamento ===
CREATE TABLE public.remote_schedules (
    schedule_id                  UUID PRIMARY KEY DEFAULT gen_random_uuid(),
    organization_id              UUID NOT NULL,
    workspace_id                 UUID NOT NULL,
    automation_id                UUID NOT NULL,
    name                         TEXT NOT NULL CHECK (char_length(btrim(name)) BETWEEN 1 AND 80 AND name = btrim(name)),
    state                        SMALLINT NOT NULL CHECK (state BETWEEN 1 AND 4),
    pause_reason                 SMALLINT CHECK (pause_reason BETWEEN 1 AND 3),
    pause_detail                 TEXT CHECK (pause_detail ~ '^[A-Z_]{1,60}$'),
    revision_number              INTEGER NOT NULL CHECK (revision_number >= 1),
    responsible_membership_id    UUID NOT NULL,
    responsible_since            TIMESTAMPTZ NOT NULL DEFAULT clock_timestamp(),
    next_occurrence_at           TIMESTAMPTZ,
    created_by_membership_id     UUID NOT NULL,
    created_at                   TIMESTAMPTZ NOT NULL DEFAULT clock_timestamp(),
    updated_at                   TIMESTAMPTZ NOT NULL DEFAULT clock_timestamp(),
    deleted_at                   TIMESTAMPTZ,
    UNIQUE (organization_id, schedule_id),
    FOREIGN KEY (organization_id, workspace_id, automation_id) REFERENCES public.automations (organization_id, workspace_id, automation_id) ON DELETE RESTRICT,
    FOREIGN KEY (organization_id, responsible_membership_id) REFERENCES public.organization_memberships (organization_id, membership_id) ON DELETE RESTRICT,
    FOREIGN KEY (organization_id, created_by_membership_id) REFERENCES public.organization_memberships (organization_id, membership_id) ON DELETE RESTRICT,
    -- ativo: sempre com a proxima ocorrencia; pausado: sempre com o motivo; excluido: sempre com o instante
    CHECK ((state = 1) = (next_occurrence_at IS NOT NULL)),
    CHECK ((state = 2) = (pause_reason IS NOT NULL)),
    CHECK (pause_detail IS NULL OR pause_reason IS NOT NULL),
    CHECK ((state = 4) = (deleted_at IS NOT NULL))
);
CREATE INDEX ix_remote_schedules_automation ON public.remote_schedules (organization_id, automation_id) WHERE state <> 4;
COMMENT ON TABLE public.remote_schedules IS
    'Agendamento de execucoes remotas de uma automacao (078). A configuracao vigente e a revisao revision_number; o responsavel e '
    'quem responde pelas solicitacoes automaticas (requested_by das execucoes). Editar nao troca o responsavel.';
COMMENT ON COLUMN public.remote_schedules.state IS '1=ACTIVE, 2=PAUSED, 3=ENDED (uma vez, ja tratada), 4=DELETED (exclusao logica)';
COMMENT ON COLUMN public.remote_schedules.pause_reason IS
    '1=PERSON (pausado por alguem), 2=RESPONSIBLE_UNAUTHORIZED (pausa automatica: o responsavel perdeu a autorizacao), '
    '3=REVIEW_REQUIRED (pausa automatica: o Python escolhido ou o aceite do ambiente mudou)';

-- === 3. Revisoes (imutaveis) ===
CREATE TABLE public.remote_schedule_revisions (
    organization_id              UUID NOT NULL,
    schedule_id                  UUID NOT NULL,
    revision_number              INTEGER NOT NULL CHECK (revision_number >= 1),
    workspace_id                 UUID NOT NULL,
    automation_id                UUID NOT NULL,
    recurrence                   SMALLINT NOT NULL CHECK (recurrence BETWEEN 1 AND 3),
    local_date                   DATE,
    weekdays                     SMALLINT CHECK (weekdays BETWEEN 1 AND 127),
    local_time                   TIME NOT NULL CHECK (local_time = date_trunc('minute', local_time)),
    time_zone                    TEXT NOT NULL CHECK (time_zone ~ '^[A-Za-z][A-Za-z0-9_+/-]{0,63}$'),
    automation_version_id        UUID NOT NULL,
    agent_id                     UUID NOT NULL,
    environment_mode             SMALLINT NOT NULL CHECK (environment_mode IN (1, 2)),
    python_environment_id        TEXT NOT NULL CHECK (python_environment_id ~ '^[A-Za-z0-9_-]{43}$'),
    python_version               TEXT NOT NULL CHECK (python_version ~ '^3\.[0-9]{1,2}\.[0-9]{1,3}([abc]|rc)?[0-9]{0,2}$'),
    managed_authorization_id     UUID,
    created_by_membership_id     UUID NOT NULL,
    created_at                   TIMESTAMPTZ NOT NULL DEFAULT clock_timestamp(),
    PRIMARY KEY (schedule_id, revision_number),
    UNIQUE (organization_id, schedule_id, revision_number),
    FOREIGN KEY (organization_id, schedule_id) REFERENCES public.remote_schedules (organization_id, schedule_id) ON DELETE RESTRICT,
    FOREIGN KEY (organization_id, workspace_id, automation_id, automation_version_id)
        REFERENCES public.automation_versions (organization_id, workspace_id, automation_id, automation_version_id) ON DELETE RESTRICT,
    FOREIGN KEY (organization_id, agent_id) REFERENCES public.agents (organization_id, agent_id) ON DELETE RESTRICT,
    FOREIGN KEY (organization_id, managed_authorization_id)
        REFERENCES public.managed_environment_authorizations (organization_id, authorization_id) ON DELETE RESTRICT,
    FOREIGN KEY (organization_id, created_by_membership_id) REFERENCES public.organization_memberships (organization_id, membership_id) ON DELETE RESTRICT,
    -- uma vez: so a data; todos os dias: nada; dias da semana: so os dias (bit 0 = segunda ... bit 6 = domingo, ISO)
    CHECK ((recurrence = 1) = (local_date IS NOT NULL)),
    CHECK ((recurrence = 3) = (weekdays IS NOT NULL)),
    -- ambiente por execucao: sempre com a referencia do aceite; Python preparado: nunca
    CHECK ((environment_mode = 2) = (managed_authorization_id IS NOT NULL))
);
COMMENT ON TABLE public.remote_schedule_revisions IS
    'Configuracao de cada revisao de um agendamento (078), imutavel. Horario e data LOCAIS no fuso IANA time_zone; a versao e fixa; '
    'python_environment_id/python_version e managed_authorization_id sao REFERENCIAS ao que estava escolhido/aceito ao salvar (D7): '
    'se mudar, o disparo e impedido e o agendamento pede revisao.';
COMMENT ON COLUMN public.remote_schedule_revisions.recurrence IS '1=ONCE, 2=DAILY, 3=WEEKLY';
COMMENT ON COLUMN public.remote_schedule_revisions.weekdays IS 'Bitmask ISO: 1=segunda, 2=terca, 4=quarta, 8=quinta, 16=sexta, 32=sabado, 64=domingo';
COMMENT ON COLUMN public.remote_schedule_revisions.environment_mode IS '1=PREPARED (Python preparado), 2=MANAGED (ambiente por execucao)';

-- === 4. Ocorrencias ===
CREATE TABLE public.remote_schedule_occurrences (
    occurrence_id                UUID PRIMARY KEY,
    organization_id              UUID NOT NULL,
    schedule_id                  UUID NOT NULL,
    revision_number              INTEGER NOT NULL,
    scheduled_for                TIMESTAMPTZ NOT NULL,
    processed_at                 TIMESTAMPTZ NOT NULL DEFAULT clock_timestamp(),
    outcome                      SMALLINT NOT NULL CHECK (outcome IN (1, 2)),
    reason                       TEXT CHECK (reason ~ '^[A-Z_]{1,60}$'),
    detail                       TEXT CHECK (detail ~ '^[a-z0-9_]{1,80}$'),
    remote_execution_id          UUID,
    responsible_membership_id    UUID NOT NULL,
    UNIQUE (schedule_id, scheduled_for),
    UNIQUE (organization_id, occurrence_id),
    FOREIGN KEY (organization_id, schedule_id, revision_number)
        REFERENCES public.remote_schedule_revisions (organization_id, schedule_id, revision_number) ON DELETE RESTRICT,
    FOREIGN KEY (organization_id, remote_execution_id) REFERENCES public.remote_executions (organization_id, remote_execution_id) ON DELETE RESTRICT,
    FOREIGN KEY (organization_id, responsible_membership_id) REFERENCES public.organization_memberships (organization_id, membership_id) ON DELETE RESTRICT,
    -- solicitacao criada: com a execucao e sem motivo; nao iniciada: com o motivo e sem execucao
    CHECK ((outcome = 1) = (remote_execution_id IS NOT NULL)),
    CHECK ((outcome = 2) = (reason IS NOT NULL))
);
CREATE INDEX ix_remote_schedule_occurrences_history ON public.remote_schedule_occurrences (organization_id, schedule_id, scheduled_for DESC);
CREATE UNIQUE INDEX ux_remote_schedule_occurrences_execution ON public.remote_schedule_occurrences (remote_execution_id) WHERE remote_execution_id IS NOT NULL;
COMMENT ON TABLE public.remote_schedule_occurrences IS
    'Ocorrencias tratadas de um agendamento (078). Uma por (agendamento, instante previsto em UTC): o banco impede uma segunda '
    'solicitacao para a mesma ocorrencia (duas instancias, reinicio, repeticao). A requestKey da execucao e o occurrence_id.';
COMMENT ON COLUMN public.remote_schedule_occurrences.outcome IS '1=REQUESTED (solicitacao criada), 2=NOT_STARTED (com o motivo)';

-- === 5. Trilha ===
CREATE TABLE public.remote_schedule_events (
    event_id                     UUID PRIMARY KEY DEFAULT gen_random_uuid(),
    organization_id              UUID NOT NULL,
    schedule_id                  UUID NOT NULL,
    workspace_id                 UUID NOT NULL,
    automation_id                UUID NOT NULL,
    act                          SMALLINT NOT NULL CHECK (act BETWEEN 1 AND 8),
    actor_membership_id          UUID,
    revision_number              INTEGER NOT NULL,
    details                      JSONB NOT NULL DEFAULT '{}'::jsonb CHECK (jsonb_typeof(details) = 'object' AND octet_length(details::text) <= 4096),
    correlation_id               UUID NOT NULL,
    at                           TIMESTAMPTZ NOT NULL DEFAULT clock_timestamp(),
    FOREIGN KEY (organization_id, schedule_id, revision_number)
        REFERENCES public.remote_schedule_revisions (organization_id, schedule_id, revision_number) ON DELETE RESTRICT,
    FOREIGN KEY (organization_id, actor_membership_id) REFERENCES public.organization_memberships (organization_id, membership_id) ON DELETE RESTRICT,
    -- atos de pessoa (1-6) sempre com quem fez; atos do agendador (7, 8) sem pessoa
    CHECK ((act <= 6) = (actor_membership_id IS NOT NULL))
);
CREATE INDEX ix_remote_schedule_events_schedule ON public.remote_schedule_events (organization_id, schedule_id, at DESC);
COMMENT ON COLUMN public.remote_schedule_events.act IS
    '1=CREATED, 2=EDITED, 3=PAUSED, 4=RESUMED, 5=DELETED, 6=RESPONSIBILITY_TAKEN (pessoa); 7=AUTO_PAUSED, 8=ENDED (agendador, sem pessoa)';

-- === 6. Fila sem contexto (so identificadores e instante, como a 055) ===
CREATE TABLE public.remote_schedule_queue (
    schedule_id      UUID PRIMARY KEY,
    organization_id  UUID NOT NULL,
    due_at           TIMESTAMPTZ
);
CREATE INDEX ix_remote_schedule_queue_due ON public.remote_schedule_queue (due_at) WHERE due_at IS NOT NULL;
COMMENT ON TABLE public.remote_schedule_queue IS
    'O instante da proxima ocorrencia de cada agendamento ativo (078), mantido por gatilho. A Platform le sem contexto para saber '
    'em que organizacao entrar; so identificadores e instante. Nada de nome, automacao, maquina ou pessoa.';

-- === 7. Regras ===
CREATE FUNCTION public.remote_schedule_on_insert() RETURNS TRIGGER
LANGUAGE plpgsql SET search_path = pg_catalog, pg_temp AS $$
BEGIN
    NEW.created_at := clock_timestamp();
    NEW.updated_at := NEW.created_at;
    NEW.responsible_since := NEW.created_at;
    IF NEW.state = 4 OR NEW.revision_number <> 1 OR NEW.responsible_membership_id <> NEW.created_by_membership_id THEN
        RAISE EXCEPTION 'agendamento nasce na revisao 1, com quem criou como responsavel' USING ERRCODE = '23514';
    END IF;
    -- quem cria gerencia agendamentos E executa a automacao no ambiente (D2)
    IF NOT public.agent_workspace_permission(NEW.organization_id, NEW.created_by_membership_id, NEW.workspace_id, 'automation_schedule.manage')
       OR NOT public.agent_workspace_permission(NEW.organization_id, NEW.created_by_membership_id, NEW.workspace_id, 'automation.execute') THEN
        RAISE EXCEPTION 'sem automation_schedule.manage e automation.execute no ambiente' USING ERRCODE = '42501';
    END IF;
    RETURN NEW;
END;
$$;
CREATE TRIGGER trg_remote_schedules_on_insert BEFORE INSERT ON public.remote_schedules
    FOR EACH ROW EXECUTE FUNCTION public.remote_schedule_on_insert();

CREATE FUNCTION public.remote_schedule_on_update() RETURNS TRIGGER
LANGUAGE plpgsql SET search_path = pg_catalog, pg_temp AS $$
BEGIN
    IF NEW.schedule_id <> OLD.schedule_id OR NEW.organization_id <> OLD.organization_id OR NEW.workspace_id <> OLD.workspace_id
       OR NEW.automation_id <> OLD.automation_id OR NEW.created_by_membership_id <> OLD.created_by_membership_id OR NEW.created_at <> OLD.created_at THEN
        RAISE EXCEPTION 'identidade do agendamento imutavel' USING ERRCODE = '23514';
    END IF;
    IF OLD.state = 4 THEN
        RAISE EXCEPTION 'agendamento excluido nao muda' USING ERRCODE = '23514';
    END IF;
    IF NEW.revision_number < OLD.revision_number OR NEW.revision_number > OLD.revision_number + 1 THEN
        RAISE EXCEPTION 'revisao fora da sequencia' USING ERRCODE = '23514';
    END IF;
    IF NEW.revision_number <> OLD.revision_number AND NOT EXISTS (SELECT 1 FROM public.remote_schedule_revisions r
            WHERE r.organization_id = NEW.organization_id AND r.schedule_id = NEW.schedule_id AND r.revision_number = NEW.revision_number) THEN
        RAISE EXCEPTION 'revisao inexistente' USING ERRCODE = '23514';
    END IF;
    IF NEW.responsible_membership_id <> OLD.responsible_membership_id THEN
        NEW.responsible_since := clock_timestamp();
        -- quem assume a responsabilidade gerencia agendamentos e executa a automacao no ambiente
        IF NOT public.agent_workspace_permission(NEW.organization_id, NEW.responsible_membership_id, NEW.workspace_id, 'automation_schedule.manage')
           OR NOT public.agent_workspace_permission(NEW.organization_id, NEW.responsible_membership_id, NEW.workspace_id, 'automation.execute') THEN
            RAISE EXCEPTION 'o novo responsavel nao tem as permissoes no ambiente' USING ERRCODE = '42501';
        END IF;
    ELSE
        NEW.responsible_since := OLD.responsible_since;
    END IF;
    NEW.updated_at := clock_timestamp();
    RETURN NEW;
END;
$$;
CREATE TRIGGER trg_remote_schedules_on_update BEFORE UPDATE ON public.remote_schedules
    FOR EACH ROW EXECUTE FUNCTION public.remote_schedule_on_update();

CREATE FUNCTION public.remote_schedule_sync_queue() RETURNS TRIGGER
LANGUAGE plpgsql SET search_path = pg_catalog, pg_temp AS $$
BEGIN
    INSERT INTO public.remote_schedule_queue (schedule_id, organization_id, due_at)
    VALUES (NEW.schedule_id, NEW.organization_id, CASE WHEN NEW.state = 1 THEN NEW.next_occurrence_at END)
    ON CONFLICT (schedule_id) DO UPDATE SET due_at = EXCLUDED.due_at;
    RETURN NULL;
END;
$$;
CREATE TRIGGER trg_remote_schedules_sync_queue AFTER INSERT OR UPDATE ON public.remote_schedules
    FOR EACH ROW EXECUTE FUNCTION public.remote_schedule_sync_queue();

CREATE FUNCTION public.remote_schedule_revision_on_insert() RETURNS TRIGGER
LANGUAGE plpgsql SET search_path = pg_catalog, pg_temp AS $$
DECLARE
    s RECORD;
BEGIN
    NEW.created_at := clock_timestamp();
    SELECT workspace_id, automation_id, revision_number, state INTO s FROM public.remote_schedules
     WHERE organization_id = NEW.organization_id AND schedule_id = NEW.schedule_id;
    -- a revisao 1 nasce com o agendamento (mesma transacao); as seguintes, uma depois da vigente
    -- (sem CASE dentro do IF: o PL/pgSQL corta a condicao no primeiro THEN)
    IF s IS NULL OR s.state = 4 OR (NEW.revision_number > 1 AND NEW.revision_number <> s.revision_number + 1)
       OR NEW.workspace_id <> s.workspace_id OR NEW.automation_id <> s.automation_id THEN
        RAISE EXCEPTION 'revisao fora do agendamento ou da sequencia' USING ERRCODE = '23514';
    END IF;
    IF NOT EXISTS (SELECT 1 FROM pg_catalog.pg_timezone_names WHERE name = NEW.time_zone) THEN
        RAISE EXCEPTION 'fuso horario desconhecido' USING ERRCODE = '23514';
    END IF;
    -- versao fixa e PUBLICADA (D: versao fixa; publicar outra nao muda o agendamento)
    IF NOT EXISTS (SELECT 1 FROM public.automation_versions v WHERE v.organization_id = NEW.organization_id
                      AND v.automation_version_id = NEW.automation_version_id AND v.status = 2) THEN
        RAISE EXCEPTION 'a versao do agendamento precisa estar publicada' USING ERRCODE = '23514';
    END IF;
    IF NOT public.agent_workspace_permission(NEW.organization_id, NEW.created_by_membership_id, NEW.workspace_id, 'automation_schedule.manage') THEN
        RAISE EXCEPTION 'sem automation_schedule.manage no ambiente' USING ERRCODE = '42501';
    END IF;
    -- a referencia do aceite e da mesma versao e maquina
    IF NEW.managed_authorization_id IS NOT NULL AND NOT EXISTS (SELECT 1 FROM public.managed_environment_authorizations m
            WHERE m.organization_id = NEW.organization_id AND m.authorization_id = NEW.managed_authorization_id
              AND m.automation_version_id = NEW.automation_version_id AND m.agent_id = NEW.agent_id) THEN
        RAISE EXCEPTION 'o aceite referenciado e de outra versao ou maquina' USING ERRCODE = '23514';
    END IF;
    RETURN NEW;
END;
$$;
CREATE TRIGGER trg_remote_schedule_revisions_on_insert BEFORE INSERT ON public.remote_schedule_revisions
    FOR EACH ROW EXECUTE FUNCTION public.remote_schedule_revision_on_insert();

CREATE FUNCTION public.remote_schedule_occurrence_on_insert() RETURNS TRIGGER
LANGUAGE plpgsql SET search_path = pg_catalog, pg_temp AS $$
BEGIN
    NEW.processed_at := clock_timestamp();
    -- a solicitacao criada e da mesma automacao do agendamento, pedida em nome do responsavel daquele momento
    IF NEW.remote_execution_id IS NOT NULL AND NOT EXISTS (
            SELECT 1 FROM public.remote_executions x JOIN public.remote_schedules s ON s.organization_id = x.organization_id AND s.automation_id = x.automation_id
             WHERE x.organization_id = NEW.organization_id AND x.remote_execution_id = NEW.remote_execution_id AND s.schedule_id = NEW.schedule_id
               AND x.requested_by_membership_id = NEW.responsible_membership_id AND x.request_key = NEW.occurrence_id) THEN
        RAISE EXCEPTION 'a execucao nao corresponde a ocorrencia' USING ERRCODE = '23514';
    END IF;
    RETURN NEW;
END;
$$;
CREATE TRIGGER trg_remote_schedule_occurrences_on_insert BEFORE INSERT ON public.remote_schedule_occurrences
    FOR EACH ROW EXECUTE FUNCTION public.remote_schedule_occurrence_on_insert();

CREATE FUNCTION public.remote_schedule_event_on_insert() RETURNS TRIGGER
LANGUAGE plpgsql SET search_path = pg_catalog, pg_temp AS $$
BEGIN
    NEW.at := clock_timestamp();
    IF NOT EXISTS (SELECT 1 FROM public.remote_schedules s WHERE s.organization_id = NEW.organization_id AND s.schedule_id = NEW.schedule_id
                      AND s.workspace_id = NEW.workspace_id AND s.automation_id = NEW.automation_id) THEN
        RAISE EXCEPTION 'evento fora do agendamento' USING ERRCODE = '23514';
    END IF;
    RETURN NEW;
END;
$$;
CREATE TRIGGER trg_remote_schedule_events_on_insert BEFORE INSERT ON public.remote_schedule_events
    FOR EACH ROW EXECUTE FUNCTION public.remote_schedule_event_on_insert();

-- imutaveis: revisoes, ocorrencias e trilha; nada e apagado (o agendamento e excluido logicamente)
CREATE TRIGGER trg_remote_schedule_revisions_prevent_update BEFORE UPDATE ON public.remote_schedule_revisions
    FOR EACH ROW EXECUTE FUNCTION public.prevent_update();
CREATE TRIGGER trg_remote_schedule_occurrences_prevent_update BEFORE UPDATE ON public.remote_schedule_occurrences
    FOR EACH ROW EXECUTE FUNCTION public.prevent_update();
CREATE TRIGGER trg_remote_schedule_events_prevent_update BEFORE UPDATE ON public.remote_schedule_events
    FOR EACH ROW EXECUTE FUNCTION public.prevent_update();
DO $$
DECLARE
    t TEXT;
BEGIN
    FOREACH t IN ARRAY ARRAY['remote_schedules', 'remote_schedule_revisions', 'remote_schedule_occurrences', 'remote_schedule_events'] LOOP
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
REVOKE ALL ON public.remote_schedule_queue FROM PUBLIC;

-- === 8. Privilegios ===
REVOKE ALL ON FUNCTION public.remote_schedule_on_insert(), public.remote_schedule_on_update(), public.remote_schedule_sync_queue(),
    public.remote_schedule_revision_on_insert(), public.remote_schedule_occurrence_on_insert(), public.remote_schedule_event_on_insert() FROM PUBLIC;
GRANT SELECT, INSERT ON public.remote_schedules TO nekkora_platform;
GRANT UPDATE (name, state, pause_reason, pause_detail, revision_number, responsible_membership_id, responsible_since, next_occurrence_at,
              updated_at, deleted_at) ON public.remote_schedules TO nekkora_platform;
GRANT SELECT, INSERT ON public.remote_schedule_revisions TO nekkora_platform;
GRANT SELECT, INSERT ON public.remote_schedule_occurrences TO nekkora_platform;
GRANT SELECT, INSERT ON public.remote_schedule_events TO nekkora_platform;
GRANT SELECT, INSERT ON public.remote_schedule_queue TO nekkora_platform;
GRANT UPDATE (due_at) ON public.remote_schedule_queue TO nekkora_platform;

-- === 9. Invariantes ===
DO $$
DECLARE
    t TEXT;
BEGIN
    FOREACH t IN ARRAY ARRAY['remote_schedules', 'remote_schedule_revisions', 'remote_schedule_occurrences', 'remote_schedule_events'] LOOP
        IF NOT EXISTS (SELECT 1 FROM pg_class c WHERE c.oid = ('public.' || t)::regclass AND c.relrowsecurity AND c.relforcerowsecurity) THEN
            RAISE EXCEPTION '078: RLS ausente em %', t;
        END IF;
        IF has_table_privilege('nekkora_platform', 'public.' || t, 'DELETE') OR has_table_privilege('nekkora_ingestion', 'public.' || t, 'SELECT') THEN
            RAISE EXCEPTION '078: privilegio alem do previsto em %', t;
        END IF;
    END LOOP;
    IF has_table_privilege('nekkora_platform', 'public.remote_schedule_queue', 'DELETE')
       OR has_table_privilege('nekkora_ingestion', 'public.remote_schedule_queue', 'SELECT')
       OR has_column_privilege('nekkora_platform', 'public.remote_schedules', 'created_by_membership_id', 'UPDATE')
       OR has_column_privilege('nekkora_platform', 'public.remote_schedules', 'automation_id', 'UPDATE') THEN
        RAISE EXCEPTION '078: privilegio alem do previsto';
    END IF;
END;
$$;

COMMIT;
