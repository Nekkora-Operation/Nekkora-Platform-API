-- Nekkora Platform - IDENTIDADE ADMINISTRATIVA do aplicativo Nekkora Admin (NEKKORA-ADMIN-001, etapa E1, migration ADM-A).
-- Proposta e decisoes da titular (05/12/2026): admin-001/PROPOSTA.md, secoes 3 a 6 e decisoes D3, D4, D5, D6, D10 e D12.
--
-- CANDIDATA ate a aprovacao do PR. Depende da 081. NUMERO 082 (era o provisorio 082): renumerada em 06/12 pela PUBLICACAO-003,
-- conforme a decisao D10 (numeracao contigua na implantacao; a 082 nao existia na dev 4775c1a, cuja maior era a 081). So o numero
-- e as citacoes mudaram; a logica e a mesma. A reserva 082-085 da proposta da CATALOGO-SALDO-001 (E2/E3, nao autorizadas)
-- passa a valer a partir do proximo numero livre quando aquelas etapas forem abertas.
--
-- *** ELEVACAO: cria um papel (nekkora_admin_owner) e funcoes SECURITY DEFINER desse dono. Exige a janela de SUPERUSER do
-- *** migrador (db/bootstrap/aplicar_como_migrador.sh, padrao com 082). AUTORIZADA SO EM LABORATORIO. A janela em homologacao
-- *** e producao (ops/homologacao/implantacao/elevacao.txt) NAO faz parte desta migration nem deste PR e nao foi pedida.
--
-- POR QUE UM DONO PROPRIO: administradores internos NAO sao usuarios da Platform. Nada aqui le ou escreve identities, users,
-- sessoes, fatores ou codigos dos clientes; e nada dos clientes alcanca estas tabelas. A Platform (nekkora_platform) nao tem
-- privilegio em nenhuma tabela admin_*: so executa funcoes especificas, que reconferem DENTRO DO BANCO o tipo e o estado da
-- sessao, o ambiente, a instancia e o estado do administrador. Provisionar, mudar permissoes, desativar e reemitir ativacao
-- sao funcoes executaveis SO pelo migrador (procedimento operacional ops/admin/admin-operador.sh), nunca pela Platform: nao
-- existe cadastro de administrador por API, convite ou formulario.
--
-- O QUE O BANCO GUARDA E O QUE NAO: senha so como hash Argon2id (calculado na aplicacao); segredo TOTP so cifrado (AES-256-GCM
-- com chave PROPRIA do Admin, na aplicacao); codigos de ativacao e de recuperacao so como SHA-256; tokens de sessao so como
-- SHA-256. Nenhuma funcao devolve hash de codigo ou de token. O codigo de ativacao em claro nunca chega ao banco: o
-- procedimento o gera no terminal de quem executa e manda so o hash.
--
-- PRAZOS (D12, impostos aqui, nao pelo aplicativo): sessao completa ate 8 h; encerra depois de 15 min sem atividade HUMANA
-- (so a chamada marcada como acao da pessoa renova; a consulta automatica nao); confirmacao recente vale 5 min; uma sessao
-- completa por administrador nesta instancia (abrir outra encerra a anterior). Desafio de MFA: 5 min. Sessao de ativacao e
-- sessao restrita de recuperacao: 30 min, 15 sem atividade. Codigo de ativacao: 24 h, uso unico; reemitir invalida o anterior.
--
-- INSTANCIA: cada banco recebe um identificador proprio (admin_instance). Toda sessao grava a instancia e o ambiente em que foi
-- emitida, e a consulta da sessao reconfere os dois: um token de um laboratorio nao vale em outro, nem num ambiente diferente.
--
-- O QUE NAO FAZ: nao cria administrador; nao le dados de clientes; nao cria metricas, licencas nem recuperacao de clientes
-- (etapas E2 a E5); nao cria chaves de idempotencia (so ha atos repetiveis a partir da E3).
--
-- REVERSAO (manual, com a mesma elevacao, so enquanto nao houver administrador provisionado):
--   BEGIN;
--   DROP FUNCTION <as funcoes admin_* desta migration>;
--   DROP TABLE public.admin_events, public.admin_sessions, public.admin_recovery_codes, public.admin_mfa_factors,
--              public.admin_activation_codes, public.admin_permissions, public.admin_credentials, public.admin_identities,
--              public.admin_instance;
--   DROP FUNCTION public.admin_events_append_only();
--   DROP ROLE nekkora_admin_owner;
--   COMMIT;

BEGIN;

-- === 1. Pre-condicao ===
DO $$
BEGIN
    IF to_regclass('public.catalog_offers') IS NULL OR NOT EXISTS (SELECT 1 FROM public.permissions WHERE code = 'demand.request') THEN
        RAISE EXCEPTION '082 exige a 081 aplicada';
    END IF;
    IF to_regclass('public.admin_identities') IS NOT NULL THEN
        RAISE EXCEPTION '082: admin_identities ja existe';
    END IF;
    IF EXISTS (SELECT 1 FROM pg_roles WHERE rolname = 'nekkora_admin_owner'
                  AND (rolsuper OR rolcreaterole OR rolcreatedb OR rolbypassrls OR rolreplication OR rolcanlogin)) THEN
        RAISE EXCEPTION '082: papel nekkora_admin_owner pre-existente com atributo indevido';
    END IF;
END;
$$;

-- === 2. Dono ===
DO $$
BEGIN
    IF NOT EXISTS (SELECT 1 FROM pg_roles WHERE rolname = 'nekkora_admin_owner') THEN
        CREATE ROLE nekkora_admin_owner NOLOGIN;
    END IF;
END;
$$;
ALTER ROLE nekkora_admin_owner NOLOGIN NOSUPERUSER NOCREATEDB NOCREATEROLE NOREPLICATION NOBYPASSRLS;

-- === 3. Tabelas ===
CREATE TABLE public.admin_instance (
    singleton   BOOLEAN PRIMARY KEY DEFAULT true CHECK (singleton),
    instance_id UUID NOT NULL DEFAULT gen_random_uuid(),
    created_at  TIMESTAMPTZ NOT NULL DEFAULT clock_timestamp()
);
COMMENT ON TABLE public.admin_instance IS
    'Identificador desta instancia da API administrativa (082). Gerado uma vez, entra no token e em cada sessao: um token emitido '
    'em outro banco (outro laboratorio ou outro ambiente) nao e aceito aqui.';
INSERT INTO public.admin_instance DEFAULT VALUES;

CREATE TABLE public.admin_identities (
    admin_id        UUID PRIMARY KEY DEFAULT gen_random_uuid(),
    email           TEXT NOT NULL CHECK (length(email) BETWEEN 3 AND 254 AND email = lower(btrim(email)) AND email ~ '^[^@[:space:]]+@[^@[:space:]]+$'),
    display_name    TEXT NOT NULL CHECK (length(btrim(display_name)) BETWEEN 1 AND 120),
    status          SMALLINT NOT NULL DEFAULT 1 CHECK (status IN (1, 2, 3)),
    created_at      TIMESTAMPTZ NOT NULL DEFAULT clock_timestamp(),
    activated_at    TIMESTAMPTZ,
    deactivated_at  TIMESTAMPTZ,
    CHECK ((status = 3) = (deactivated_at IS NOT NULL))
);
COMMENT ON TABLE public.admin_identities IS
    'Administradores internos do Nekkora Admin (082). Independentes de identities e users: o mesmo e-mail pode existir como cliente. '
    'status: 1 provisionado (aguarda ativacao), 2 ativo, 3 desativado (definitivo). So o procedimento operacional cria e desativa.';
CREATE UNIQUE INDEX ux_admin_identities_email_vigente ON public.admin_identities (email) WHERE status <> 3;

CREATE TABLE public.admin_credentials (
    admin_id      UUID PRIMARY KEY REFERENCES public.admin_identities (admin_id) ON DELETE RESTRICT,
    password_hash TEXT CHECK (password_hash IS NULL OR password_hash LIKE '$argon2id$%'),
    updated_at    TIMESTAMPTZ NOT NULL DEFAULT clock_timestamp()
);
COMMENT ON TABLE public.admin_credentials IS 'Senha do administrador (082), so o hash Argon2id. Nula depois de uma recuperacao de acesso.';

CREATE TABLE public.admin_permissions (
    admin_id    UUID NOT NULL REFERENCES public.admin_identities (admin_id) ON DELETE RESTRICT,
    permission  TEXT NOT NULL CHECK (permission IN ('admin.metrics.read', 'admin.users.read', 'admin.licenses.read', 'admin.licenses.write',
                                                    'admin.access.password', 'admin.access.mfa', 'admin.audit.read')),
    granted_at  TIMESTAMPTZ NOT NULL DEFAULT clock_timestamp(),
    granted_by  TEXT NOT NULL,
    revoked_at  TIMESTAMPTZ,
    revoked_by  TEXT,
    CHECK ((revoked_at IS NULL) = (revoked_by IS NULL))
);
COMMENT ON TABLE public.admin_permissions IS
    'Permissoes por administrador (082, matriz D4). Atribuidas e retiradas SO pelo procedimento operacional; a retirada fica registrada.';
CREATE UNIQUE INDEX ux_admin_permissions_vigente ON public.admin_permissions (admin_id, permission) WHERE revoked_at IS NULL;

CREATE TABLE public.admin_activation_codes (
    code_id     UUID PRIMARY KEY DEFAULT gen_random_uuid(),
    admin_id    UUID NOT NULL REFERENCES public.admin_identities (admin_id) ON DELETE RESTRICT,
    code_hash   TEXT NOT NULL UNIQUE CHECK (code_hash ~ '^[0-9a-f]{64}$'),
    purpose     SMALLINT NOT NULL CHECK (purpose IN (1, 2)),
    issued_at   TIMESTAMPTZ NOT NULL DEFAULT clock_timestamp(),
    expires_at  TIMESTAMPTZ NOT NULL,
    used_at     TIMESTAMPTZ,
    revoked_at  TIMESTAMPTZ,
    CHECK (expires_at > issued_at)
);
COMMENT ON TABLE public.admin_activation_codes IS
    'Codigos de ativacao (082, D6): so o SHA-256. purpose 1 primeira ativacao, 2 recuperacao de acesso. Uso unico, 24 h; reemitir revoga o anterior.';

CREATE TABLE public.admin_mfa_factors (
    factor_id      UUID PRIMARY KEY DEFAULT gen_random_uuid(),
    admin_id       UUID NOT NULL REFERENCES public.admin_identities (admin_id) ON DELETE RESTRICT,
    ciphertext     BYTEA NOT NULL,
    nonce          BYTEA NOT NULL CHECK (length(nonce) = 12),
    key_id         TEXT NOT NULL CHECK (length(key_id) BETWEEN 1 AND 64),
    created_at     TIMESTAMPTZ NOT NULL DEFAULT clock_timestamp(),
    confirmed_at   TIMESTAMPTZ,
    invalidated_at TIMESTAMPTZ,
    last_used_step BIGINT
);
COMMENT ON TABLE public.admin_mfa_factors IS
    'Fator TOTP do administrador (082): segredo cifrado com a chave PROPRIA do Admin (nunca a dos clientes). Um fator confirmado e '
    'nao invalidado por administrador. last_used_step: anti-reuso do codigo.';
CREATE UNIQUE INDEX ux_admin_mfa_factor_vigente ON public.admin_mfa_factors (admin_id) WHERE confirmed_at IS NOT NULL AND invalidated_at IS NULL;

CREATE TABLE public.admin_recovery_codes (
    admin_id       UUID NOT NULL REFERENCES public.admin_identities (admin_id) ON DELETE RESTRICT,
    code_hash      TEXT NOT NULL CHECK (code_hash ~ '^[0-9a-f]{64}$'),
    created_at     TIMESTAMPTZ NOT NULL DEFAULT clock_timestamp(),
    used_at        TIMESTAMPTZ,
    invalidated_at TIMESTAMPTZ,
    PRIMARY KEY (admin_id, code_hash)
);
COMMENT ON TABLE public.admin_recovery_codes IS
    'Codigos de recuperacao do administrador (082, D5): so o SHA-256, uso unico. Um codigo so abre a sessao RESTRITA ao novo '
    'cadastro do fator; nenhuma funcao administrativa.';

CREATE TABLE public.admin_sessions (
    session_id       UUID PRIMARY KEY DEFAULT gen_random_uuid(),
    admin_id         UUID NOT NULL REFERENCES public.admin_identities (admin_id) ON DELETE RESTRICT,
    token_hash       TEXT NOT NULL UNIQUE CHECK (token_hash ~ '^[0-9a-f]{64}$'),
    kind             SMALLINT NOT NULL CHECK (kind IN (1, 2, 3, 4)),
    instance_id      UUID NOT NULL,
    environment      TEXT NOT NULL CHECK (environment IN ('desenvolvimento', 'producao')),
    created_at       TIMESTAMPTZ NOT NULL DEFAULT clock_timestamp(),
    last_activity_at TIMESTAMPTZ NOT NULL DEFAULT clock_timestamp(),
    expires_at       TIMESTAMPTZ NOT NULL,
    step_up_at       TIMESTAMPTZ,
    password_set_at  TIMESTAMPTZ,
    ended_at         TIMESTAMPTZ,
    end_reason       TEXT CHECK (end_reason IN ('encerrada', 'expirada', 'inativa', 'substituida', 'administrador_desativado', 'acesso_redefinido',
                                                'cadastro_concluido', 'mfa_confirmado', 'codigo_de_recuperacao', 'senha_trocada', 'fator_trocado')),
    CHECK ((ended_at IS NULL) = (end_reason IS NULL))
);
COMMENT ON TABLE public.admin_sessions IS
    'Sessoes administrativas (082). kind: 1 ativacao (so senha e cadastro do fator), 2 desafio de MFA (so o codigo), 3 completa, '
    '4 restrita de recuperacao (so o novo cadastro do fator). Token so como SHA-256. Instancia e ambiente reconferidos a cada uso.';
CREATE UNIQUE INDEX ux_admin_sessions_completa_vigente ON public.admin_sessions (admin_id, instance_id) WHERE kind = 3 AND ended_at IS NULL;
CREATE INDEX ix_admin_sessions_admin_abertas ON public.admin_sessions (admin_id) WHERE ended_at IS NULL;

CREATE TABLE public.admin_events (
    event_id      BIGINT GENERATED ALWAYS AS IDENTITY PRIMARY KEY,
    occurred_at   TIMESTAMPTZ NOT NULL DEFAULT clock_timestamp(),
    instance_id   UUID NOT NULL,
    environment   TEXT CHECK (environment IN ('desenvolvimento', 'producao')),
    source        TEXT NOT NULL CHECK (source IN ('api', 'procedimento')),
    event_type    TEXT NOT NULL CHECK (event_type IN (
                      'provisionado', 'permissoes_alteradas', 'desativado', 'ativacao_reemitida', 'acesso_redefinido',
                      'ativacao_iniciada', 'ativacao_recusada', 'senha_definida', 'mfa_cadastrado', 'ativacao_concluida',
                      'login_senha_aceita', 'login_senha_recusada', 'login_concluido', 'mfa_recusado', 'codigo_de_recuperacao_usado',
                      'confirmacao_recente', 'sessao_encerrada', 'sessao_expirada', 'senha_trocada', 'fator_trocado',
                      'acesso_recusado')),
    admin_id      UUID REFERENCES public.admin_identities (admin_id) ON DELETE RESTRICT,
    session_id    UUID,
    executor      TEXT CHECK (executor IS NULL OR length(btrim(executor)) BETWEEN 3 AND 200),
    os_user       TEXT CHECK (os_user IS NULL OR length(os_user) BETWEEN 1 AND 200),
    ticket        TEXT CHECK (ticket IS NULL OR length(btrim(ticket)) BETWEEN 2 AND 200),
    reason        TEXT CHECK (reason IS NULL OR length(btrim(reason)) BETWEEN 10 AND 1000),
    detail        JSONB NOT NULL DEFAULT '{}'::jsonb CHECK (jsonb_typeof(detail) = 'object'),
    CHECK (source = 'api' OR (executor IS NOT NULL AND ticket IS NOT NULL AND reason IS NOT NULL))
);
COMMENT ON TABLE public.admin_events IS
    'Historico dos atos administrativos (082), so acrescimo. source procedimento: provisionamento, permissoes, desativacao e '
    'reemissao, com executor, chamado e motivo. source api: autenticacao, sessao e recusas. Nunca senha, token, segredo ou codigo.';
CREATE INDEX ix_admin_events_admin ON public.admin_events (admin_id, occurred_at DESC);

CREATE FUNCTION public.admin_events_append_only() RETURNS TRIGGER
LANGUAGE plpgsql SET search_path = pg_catalog, pg_temp AS $$
BEGIN
    RAISE EXCEPTION 'admin_events e so de acrescimo' USING ERRCODE = 'P0001';
END;
$$;
REVOKE ALL ON FUNCTION public.admin_events_append_only() FROM PUBLIC;
CREATE TRIGGER trg_082_admin_events_no_update BEFORE UPDATE OR DELETE ON public.admin_events
    FOR EACH ROW EXECUTE FUNCTION public.admin_events_append_only();
CREATE TRIGGER trg_082_admin_events_no_truncate BEFORE TRUNCATE ON public.admin_events
    FOR EACH STATEMENT EXECUTE FUNCTION public.admin_events_append_only();

-- Nada e apagado em nenhuma tabela admin_*
DO $$
DECLARE
    t TEXT;
BEGIN
    FOREACH t IN ARRAY ARRAY['admin_instance', 'admin_identities', 'admin_credentials', 'admin_permissions', 'admin_activation_codes',
                             'admin_mfa_factors', 'admin_recovery_codes', 'admin_sessions', 'admin_events'] LOOP
        EXECUTE format('ALTER TABLE public.%I ENABLE ROW LEVEL SECURITY', t);
        EXECUTE format('ALTER TABLE public.%I FORCE ROW LEVEL SECURITY', t);
        EXECUTE format('CREATE POLICY admin_owner ON public.%I AS PERMISSIVE FOR ALL TO nekkora_admin_owner USING (true) WITH CHECK (true)', t);
        EXECUTE format('REVOKE ALL ON public.%I FROM PUBLIC', t);
        IF t IN ('admin_instance') THEN
            EXECUTE format('GRANT SELECT ON public.%I TO nekkora_admin_owner', t);
        ELSIF t = 'admin_events' THEN
            EXECUTE format('GRANT SELECT, INSERT ON public.%I TO nekkora_admin_owner', t);
        ELSE
            EXECUTE format('GRANT SELECT, INSERT, UPDATE ON public.%I TO nekkora_admin_owner', t);
        END IF;
    END LOOP;
END;
$$;

-- === 4. Funcoes internas (so o dono executa) ===

-- Registro de um ato. Interna: as funcoes publicas decidem o que registrar.
CREATE FUNCTION public.admin_event(p_type TEXT, p_source TEXT, p_admin UUID, p_session UUID, p_environment TEXT, p_detail JSONB,
                                   p_executor TEXT DEFAULT NULL, p_os_user TEXT DEFAULT NULL, p_ticket TEXT DEFAULT NULL,
                                   p_reason TEXT DEFAULT NULL) RETURNS BIGINT
LANGUAGE plpgsql SECURITY DEFINER SET search_path = pg_catalog, pg_temp AS $$
DECLARE
    v_id BIGINT;
BEGIN
    INSERT INTO public.admin_events (instance_id, environment, source, event_type, admin_id, session_id, executor, os_user, ticket, reason, detail)
    VALUES ((SELECT instance_id FROM public.admin_instance), p_environment, p_source, p_type, p_admin, p_session,
            nullif(btrim(p_executor), ''), nullif(p_os_user, ''), nullif(btrim(p_ticket), ''), nullif(btrim(p_reason), ''),
            coalesce(p_detail, '{}'::jsonb))
    RETURNING event_id INTO v_id;
    RETURN v_id;
END;
$$;

-- Encerra as sessoes abertas de um administrador (todas, ou todas menos uma). Interna.
CREATE FUNCTION public.admin_end_sessions(p_admin UUID, p_reason TEXT, p_except UUID DEFAULT NULL) RETURNS INTEGER
LANGUAGE plpgsql SECURITY DEFINER SET search_path = pg_catalog, pg_temp AS $$
DECLARE
    n INTEGER;
BEGIN
    UPDATE public.admin_sessions SET ended_at = clock_timestamp(), end_reason = p_reason
     WHERE admin_id = p_admin AND ended_at IS NULL AND (p_except IS NULL OR session_id <> p_except);
    GET DIAGNOSTICS n = ROW_COUNT;
    RETURN n;
END;
$$;

-- Conferencia comum do procedimento (interna): executor, chamado e motivo.
CREATE FUNCTION public.admin_op_require(p_executor TEXT, p_ticket TEXT, p_reason TEXT) RETURNS VOID
LANGUAGE plpgsql SECURITY DEFINER SET search_path = pg_catalog, pg_temp AS $$
BEGIN
    IF p_executor IS NULL OR length(btrim(p_executor)) NOT BETWEEN 3 AND 200 THEN
        RAISE EXCEPTION 'executor obrigatorio (3 a 200 caracteres)' USING ERRCODE = '22023';
    END IF;
    IF p_ticket IS NULL OR length(btrim(p_ticket)) NOT BETWEEN 2 AND 200 THEN
        RAISE EXCEPTION 'chamado obrigatorio' USING ERRCODE = '22023';
    END IF;
    IF p_reason IS NULL OR length(btrim(p_reason)) NOT BETWEEN 10 AND 1000 THEN
        RAISE EXCEPTION 'motivo obrigatorio (10 a 1000 caracteres)' USING ERRCODE = '22023';
    END IF;
END;
$$;

-- Sessao aberta, no prazo, desta instancia e deste ambiente, do tipo pedido, com o administrador no estado que o tipo exige.
-- Encerra (e registra) a que venceu por prazo ou inatividade. Devolve a linha travada ou nada. Interna.
CREATE FUNCTION public.admin_session_require(p_token_hash TEXT, p_environment TEXT, p_kinds SMALLINT[], p_human BOOLEAN)
RETURNS public.admin_sessions
LANGUAGE plpgsql SECURITY DEFINER SET search_path = pg_catalog, pg_temp AS $$
DECLARE
    s public.admin_sessions;
    v_status SMALLINT;
    v_now TIMESTAMPTZ := clock_timestamp();
    v_idle INTERVAL;
BEGIN
    SELECT * INTO s FROM public.admin_sessions WHERE token_hash = p_token_hash FOR UPDATE;
    IF NOT FOUND OR s.ended_at IS NOT NULL OR s.environment <> p_environment
       OR s.instance_id <> (SELECT instance_id FROM public.admin_instance) THEN
        RETURN NULL;
    END IF;
    v_idle := CASE s.kind WHEN 2 THEN interval '5 minutes' ELSE interval '15 minutes' END;
    IF v_now >= s.expires_at OR v_now >= s.last_activity_at + v_idle THEN
        UPDATE public.admin_sessions SET ended_at = v_now, end_reason = CASE WHEN v_now >= s.expires_at THEN 'expirada' ELSE 'inativa' END
         WHERE session_id = s.session_id;
        PERFORM public.admin_event('sessao_expirada', 'api', s.admin_id, s.session_id, s.environment,
                                   jsonb_build_object('motivo', CASE WHEN v_now >= s.expires_at THEN 'prazo' ELSE 'inatividade' END));
        RETURN NULL;
    END IF;
    SELECT status INTO v_status FROM public.admin_identities WHERE admin_id = s.admin_id;
    IF (s.kind = 1 AND v_status <> 1) OR (s.kind <> 1 AND v_status <> 2) THEN
        RETURN NULL;
    END IF;
    IF NOT (s.kind = ANY (p_kinds)) THEN
        RETURN NULL;
    END IF;
    IF p_human THEN
        UPDATE public.admin_sessions SET last_activity_at = v_now WHERE session_id = s.session_id;
        s.last_activity_at := v_now;
    END IF;
    RETURN s;
END;
$$;

-- === 5. Procedimento operacional (EXECUTE so do migrador) ===

-- Provisiona um administrador: identidade, permissoes e o primeiro codigo de ativacao (so o hash; 24 h).
CREATE FUNCTION public.admin_op_provision(p_email TEXT, p_display_name TEXT, p_permissions TEXT[], p_activation_hash TEXT,
                                          p_executor TEXT, p_ticket TEXT, p_reason TEXT, p_os_user TEXT) RETURNS UUID
LANGUAGE plpgsql SECURITY DEFINER SET search_path = pg_catalog, pg_temp AS $$
DECLARE
    v_admin UUID;
    v_perm TEXT;
BEGIN
    PERFORM public.admin_op_require(p_executor, p_ticket, p_reason);
    IF p_permissions IS NULL OR cardinality(p_permissions) = 0 THEN
        RAISE EXCEPTION 'pelo menos uma permissao' USING ERRCODE = '22023';
    END IF;
    IF EXISTS (SELECT 1 FROM public.admin_identities WHERE email = lower(btrim(p_email)) AND status <> 3) THEN
        RAISE EXCEPTION 'ja existe administrador vigente com este e-mail' USING ERRCODE = '23505';
    END IF;
    INSERT INTO public.admin_identities (email, display_name) VALUES (lower(btrim(p_email)), btrim(p_display_name)) RETURNING admin_id INTO v_admin;
    INSERT INTO public.admin_credentials (admin_id) VALUES (v_admin);
    FOREACH v_perm IN ARRAY (SELECT array_agg(DISTINCT x) FROM unnest(p_permissions) x) LOOP
        INSERT INTO public.admin_permissions (admin_id, permission, granted_by) VALUES (v_admin, v_perm, btrim(p_executor));
    END LOOP;
    INSERT INTO public.admin_activation_codes (admin_id, code_hash, purpose, expires_at)
    VALUES (v_admin, p_activation_hash, 1, clock_timestamp() + interval '24 hours');
    PERFORM public.admin_event('provisionado', 'procedimento', v_admin, NULL, NULL,
                               jsonb_build_object('permissoes', (SELECT jsonb_agg(DISTINCT x ORDER BY x) FROM unnest(p_permissions) x),
                                                  'ativacao_valida_ate', clock_timestamp() + interval '24 hours'),
                               p_executor, p_os_user, p_ticket, p_reason);
    RETURN v_admin;
END;
$$;

-- Substitui o conjunto de permissoes de um administrador nao desativado (retirada registrada; nada apagado).
CREATE FUNCTION public.admin_op_set_permissions(p_admin UUID, p_permissions TEXT[], p_executor TEXT, p_ticket TEXT, p_reason TEXT,
                                                p_os_user TEXT) RETURNS VOID
LANGUAGE plpgsql SECURITY DEFINER SET search_path = pg_catalog, pg_temp AS $$
DECLARE
    v_before JSONB;
    v_perm TEXT;
BEGIN
    PERFORM public.admin_op_require(p_executor, p_ticket, p_reason);
    PERFORM 1 FROM public.admin_identities WHERE admin_id = p_admin AND status <> 3 FOR UPDATE;
    IF NOT FOUND THEN
        RAISE EXCEPTION 'administrador inexistente ou desativado' USING ERRCODE = 'P0002';
    END IF;
    IF p_permissions IS NULL OR cardinality(p_permissions) = 0 THEN
        RAISE EXCEPTION 'pelo menos uma permissao (para tirar todo o acesso, desative)' USING ERRCODE = '22023';
    END IF;
    SELECT coalesce(jsonb_agg(permission ORDER BY permission), '[]'::jsonb) INTO v_before
      FROM public.admin_permissions WHERE admin_id = p_admin AND revoked_at IS NULL;
    UPDATE public.admin_permissions SET revoked_at = clock_timestamp(), revoked_by = btrim(p_executor)
     WHERE admin_id = p_admin AND revoked_at IS NULL AND NOT (permission = ANY (p_permissions));
    FOREACH v_perm IN ARRAY (SELECT array_agg(DISTINCT x) FROM unnest(p_permissions) x) LOOP
        IF NOT EXISTS (SELECT 1 FROM public.admin_permissions WHERE admin_id = p_admin AND permission = v_perm AND revoked_at IS NULL) THEN
            INSERT INTO public.admin_permissions (admin_id, permission, granted_by) VALUES (p_admin, v_perm, btrim(p_executor));
        END IF;
    END LOOP;
    PERFORM public.admin_event('permissoes_alteradas', 'procedimento', p_admin, NULL, NULL,
                               jsonb_build_object('antes', v_before,
                                                  'depois', (SELECT jsonb_agg(DISTINCT x ORDER BY x) FROM unnest(p_permissions) x)),
                               p_executor, p_os_user, p_ticket, p_reason);
END;
$$;

-- Desativa (definitivo): encerra TODAS as sessoes e revoga os codigos de ativacao abertos, na mesma transacao.
CREATE FUNCTION public.admin_op_deactivate(p_admin UUID, p_executor TEXT, p_ticket TEXT, p_reason TEXT, p_os_user TEXT) RETURNS INTEGER
LANGUAGE plpgsql SECURITY DEFINER SET search_path = pg_catalog, pg_temp AS $$
DECLARE
    n INTEGER;
BEGIN
    PERFORM public.admin_op_require(p_executor, p_ticket, p_reason);
    UPDATE public.admin_identities SET status = 3, deactivated_at = clock_timestamp() WHERE admin_id = p_admin AND status <> 3;
    IF NOT FOUND THEN
        RAISE EXCEPTION 'administrador inexistente ou ja desativado' USING ERRCODE = 'P0002';
    END IF;
    n := public.admin_end_sessions(p_admin, 'administrador_desativado');
    UPDATE public.admin_activation_codes SET revoked_at = clock_timestamp() WHERE admin_id = p_admin AND used_at IS NULL AND revoked_at IS NULL;
    PERFORM public.admin_event('desativado', 'procedimento', p_admin, NULL, NULL, jsonb_build_object('sessoes_encerradas', n),
                               p_executor, p_os_user, p_ticket, p_reason);
    RETURN n;
END;
$$;

-- Reemite o codigo de ativacao de quem ainda NAO ativou (o anterior deixa de valer).
CREATE FUNCTION public.admin_op_reissue_activation(p_admin UUID, p_activation_hash TEXT, p_executor TEXT, p_ticket TEXT, p_reason TEXT,
                                                   p_os_user TEXT) RETURNS VOID
LANGUAGE plpgsql SECURITY DEFINER SET search_path = pg_catalog, pg_temp AS $$
BEGIN
    PERFORM public.admin_op_require(p_executor, p_ticket, p_reason);
    PERFORM 1 FROM public.admin_identities WHERE admin_id = p_admin AND status = 1 FOR UPDATE;
    IF NOT FOUND THEN
        RAISE EXCEPTION 'so administrador provisionado e ainda nao ativado (para quem ja ativou, use reativar-acesso)' USING ERRCODE = 'P0002';
    END IF;
    PERFORM public.admin_end_sessions(p_admin, 'acesso_redefinido');
    UPDATE public.admin_activation_codes SET revoked_at = clock_timestamp() WHERE admin_id = p_admin AND used_at IS NULL AND revoked_at IS NULL;
    INSERT INTO public.admin_activation_codes (admin_id, code_hash, purpose, expires_at)
    VALUES (p_admin, p_activation_hash, 1, clock_timestamp() + interval '24 hours');
    PERFORM public.admin_event('ativacao_reemitida', 'procedimento', p_admin, NULL, NULL,
                               jsonb_build_object('ativacao_valida_ate', clock_timestamp() + interval '24 hours'),
                               p_executor, p_os_user, p_ticket, p_reason);
END;
$$;

-- Recuperacao de EMERGENCIA de um administrador ativo (proposta, secao 6): na mesma transacao encerra as sessoes, invalida o
-- fator, os codigos de recuperacao e a senha, revoga ativacoes abertas e emite um codigo novo (purpose 2). O administrador volta
-- a "provisionado" e refaz a ativacao completa. Nao depende de sessao administrativa: funciona com um unico administrador.
CREATE FUNCTION public.admin_op_reset_access(p_admin UUID, p_activation_hash TEXT, p_executor TEXT, p_ticket TEXT, p_reason TEXT,
                                             p_os_user TEXT) RETURNS INTEGER
LANGUAGE plpgsql SECURITY DEFINER SET search_path = pg_catalog, pg_temp AS $$
DECLARE
    v_now TIMESTAMPTZ := clock_timestamp();
    n INTEGER;
BEGIN
    PERFORM public.admin_op_require(p_executor, p_ticket, p_reason);
    UPDATE public.admin_identities SET status = 1, activated_at = NULL WHERE admin_id = p_admin AND status = 2;
    IF NOT FOUND THEN
        RAISE EXCEPTION 'so administrador ativo (provisionado: reemitir-ativacao; desativado: nao volta)' USING ERRCODE = 'P0002';
    END IF;
    n := public.admin_end_sessions(p_admin, 'acesso_redefinido');
    UPDATE public.admin_mfa_factors SET invalidated_at = v_now WHERE admin_id = p_admin AND invalidated_at IS NULL;
    UPDATE public.admin_recovery_codes SET invalidated_at = v_now WHERE admin_id = p_admin AND used_at IS NULL AND invalidated_at IS NULL;
    UPDATE public.admin_credentials SET password_hash = NULL, updated_at = v_now WHERE admin_id = p_admin;
    UPDATE public.admin_activation_codes SET revoked_at = v_now WHERE admin_id = p_admin AND used_at IS NULL AND revoked_at IS NULL;
    INSERT INTO public.admin_activation_codes (admin_id, code_hash, purpose, expires_at) VALUES (p_admin, p_activation_hash, 2, v_now + interval '24 hours');
    PERFORM public.admin_event('acesso_redefinido', 'procedimento', p_admin, NULL, NULL,
                               jsonb_build_object('sessoes_encerradas', n, 'ativacao_valida_ate', v_now + interval '24 hours'),
                               p_executor, p_os_user, p_ticket, p_reason);
    RETURN n;
END;
$$;

-- Consulta do procedimento: estado, permissoes vigentes, fator, sessoes abertas e ativacao pendente. Nunca devolve hash.
CREATE FUNCTION public.admin_op_status(p_email TEXT)
RETURNS TABLE (admin_id UUID, email TEXT, display_name TEXT, status SMALLINT, permissions TEXT[], mfa_confirmed BOOLEAN,
               open_sessions INTEGER, activation_expires_at TIMESTAMPTZ, created_at TIMESTAMPTZ, deactivated_at TIMESTAMPTZ)
LANGUAGE sql STABLE SECURITY DEFINER SET search_path = pg_catalog, pg_temp AS $$
    SELECT i.admin_id, i.email, i.display_name, i.status,
           ARRAY(SELECT p.permission FROM public.admin_permissions p WHERE p.admin_id = i.admin_id AND p.revoked_at IS NULL ORDER BY 1),
           EXISTS (SELECT 1 FROM public.admin_mfa_factors f WHERE f.admin_id = i.admin_id AND f.confirmed_at IS NOT NULL AND f.invalidated_at IS NULL),
           (SELECT count(*)::int FROM public.admin_sessions s WHERE s.admin_id = i.admin_id AND s.ended_at IS NULL AND s.expires_at > clock_timestamp()),
           (SELECT max(c.expires_at) FROM public.admin_activation_codes c
             WHERE c.admin_id = i.admin_id AND c.used_at IS NULL AND c.revoked_at IS NULL AND c.expires_at > clock_timestamp()),
           i.created_at, i.deactivated_at
      FROM public.admin_identities i
     WHERE i.email = lower(btrim(p_email))
     ORDER BY i.created_at;
$$;

-- === 6. Funcoes da API administrativa (EXECUTE so da Platform) ===

-- Identificador desta instancia (a API o le na partida e o poe no prefixo do token).
CREATE FUNCTION public.admin_instance_id() RETURNS UUID
LANGUAGE sql STABLE SECURITY DEFINER SET search_path = pg_catalog, pg_temp AS $$
    SELECT instance_id FROM public.admin_instance;
$$;

-- Ativacao, passo 1: e-mail e codigo (hash). Codigo valido de administrador PROVISIONADO -> consome o codigo e abre a sessao de
-- ativacao (30 min). Qualquer outro caso: nada (a API responde igual, sem dizer o motivo).
CREATE FUNCTION public.admin_activation_begin(p_email TEXT, p_code_hash TEXT, p_token_hash TEXT, p_environment TEXT) RETURNS UUID
LANGUAGE plpgsql SECURITY DEFINER SET search_path = pg_catalog, pg_temp AS $$
DECLARE
    v_admin UUID;
    v_code UUID;
    v_session UUID;
    v_now TIMESTAMPTZ := clock_timestamp();
BEGIN
    SELECT admin_id INTO v_admin FROM public.admin_identities WHERE email = lower(btrim(p_email)) AND status = 1 FOR UPDATE;
    IF NOT FOUND THEN
        RETURN NULL;
    END IF;
    SELECT code_id INTO v_code FROM public.admin_activation_codes
     WHERE admin_id = v_admin AND code_hash = p_code_hash AND used_at IS NULL AND revoked_at IS NULL AND expires_at > v_now FOR UPDATE;
    IF NOT FOUND THEN
        PERFORM public.admin_event('ativacao_recusada', 'api', v_admin, NULL, p_environment, '{}'::jsonb);
        RETURN NULL;
    END IF;
    UPDATE public.admin_activation_codes SET used_at = v_now WHERE code_id = v_code;
    PERFORM public.admin_end_sessions(v_admin, 'substituida');
    INSERT INTO public.admin_sessions (admin_id, token_hash, kind, instance_id, environment, expires_at)
    VALUES (v_admin, p_token_hash, 1, (SELECT instance_id FROM public.admin_instance), p_environment, v_now + interval '30 minutes')
    RETURNING session_id INTO v_session;
    PERFORM public.admin_event('ativacao_iniciada', 'api', v_admin, v_session, p_environment, '{}'::jsonb);
    RETURN v_session;
END;
$$;

-- Ativacao, passo 2: a senha (hash Argon2id calculado na aplicacao, depois da politica).
CREATE FUNCTION public.admin_activation_set_password(p_token_hash TEXT, p_environment TEXT, p_password_hash TEXT) RETURNS BOOLEAN
LANGUAGE plpgsql SECURITY DEFINER SET search_path = pg_catalog, pg_temp AS $$
DECLARE
    s public.admin_sessions;
BEGIN
    s := public.admin_session_require(p_token_hash, p_environment, ARRAY[1]::smallint[], true);
    IF s.session_id IS NULL THEN
        RETURN false;
    END IF;
    UPDATE public.admin_credentials SET password_hash = p_password_hash, updated_at = clock_timestamp() WHERE admin_id = s.admin_id;
    UPDATE public.admin_sessions SET password_set_at = clock_timestamp() WHERE session_id = s.session_id;
    PERFORM public.admin_event('senha_definida', 'api', s.admin_id, s.session_id, p_environment, '{}'::jsonb);
    RETURN true;
END;
$$;

-- Cadastro do fator (ativacao, depois da senha; ou sessao restrita de recuperacao): grava o fator PENDENTE (cifrado na
-- aplicacao) e invalida pendentes anteriores. Devolve o id do fator e o e-mail (rotulo do autenticador).
CREATE FUNCTION public.admin_mfa_enroll_begin(p_token_hash TEXT, p_environment TEXT, p_factor UUID, p_ciphertext BYTEA, p_nonce BYTEA,
                                              p_key_id TEXT) RETURNS TEXT
LANGUAGE plpgsql SECURITY DEFINER SET search_path = pg_catalog, pg_temp AS $$
DECLARE
    s public.admin_sessions;
BEGIN
    s := public.admin_session_require(p_token_hash, p_environment, ARRAY[1, 4]::smallint[], true);
    IF s.session_id IS NULL OR (s.kind = 1 AND s.password_set_at IS NULL) THEN
        RETURN NULL;
    END IF;
    UPDATE public.admin_mfa_factors SET invalidated_at = clock_timestamp()
     WHERE admin_id = s.admin_id AND confirmed_at IS NULL AND invalidated_at IS NULL;
    INSERT INTO public.admin_mfa_factors (factor_id, admin_id, ciphertext, nonce, key_id) VALUES (p_factor, s.admin_id, p_ciphertext, p_nonce, p_key_id);
    RETURN (SELECT email FROM public.admin_identities WHERE admin_id = s.admin_id);
END;
$$;

-- Fator a conferir: o PENDENTE (cadastro) ou o VIGENTE (desafio, confirmacao recente). Sem renovar atividade.
CREATE FUNCTION public.admin_mfa_factor_for(p_token_hash TEXT, p_environment TEXT, p_pending BOOLEAN)
RETURNS TABLE (factor_id UUID, admin_id UUID, ciphertext BYTEA, nonce BYTEA, key_id TEXT, last_used_step BIGINT)
LANGUAGE plpgsql SECURITY DEFINER SET search_path = pg_catalog, pg_temp AS $$
DECLARE
    s public.admin_sessions;
BEGIN
    s := public.admin_session_require(p_token_hash, p_environment,
                                      CASE WHEN p_pending THEN ARRAY[1, 4] ELSE ARRAY[2, 3] END::smallint[], false);
    IF s.session_id IS NULL THEN
        RETURN;
    END IF;
    RETURN QUERY SELECT f.factor_id, f.admin_id, f.ciphertext, f.nonce, f.key_id, f.last_used_step FROM public.admin_mfa_factors f
                  WHERE f.admin_id = s.admin_id AND f.invalidated_at IS NULL
                    AND (CASE WHEN p_pending THEN f.confirmed_at IS NULL ELSE f.confirmed_at IS NOT NULL END)
                  ORDER BY f.created_at DESC LIMIT 1;
END;
$$;

-- Confirma o cadastro do fator com o PASSO aceito (anti-reuso) e grava os novos codigos de recuperacao (hashes). Na ativacao,
-- o administrador passa a ativo; na recuperacao, o fator anterior e os codigos antigos sao invalidados. Nos dois casos ESTA
-- sessao termina e as demais sao encerradas: o acesso exige novo login com senha e o fator novo (D5).
CREATE FUNCTION public.admin_mfa_enroll_confirm(p_token_hash TEXT, p_environment TEXT, p_factor UUID, p_step BIGINT, p_recovery_hashes TEXT[])
RETURNS BOOLEAN
LANGUAGE plpgsql SECURITY DEFINER SET search_path = pg_catalog, pg_temp AS $$
DECLARE
    s public.admin_sessions;
    v_now TIMESTAMPTZ := clock_timestamp();
    h TEXT;
BEGIN
    s := public.admin_session_require(p_token_hash, p_environment, ARRAY[1, 4]::smallint[], true);
    IF s.session_id IS NULL OR (s.kind = 1 AND s.password_set_at IS NULL) OR cardinality(p_recovery_hashes) <> 10 THEN
        RETURN false;
    END IF;
    PERFORM 1 FROM public.admin_mfa_factors WHERE factor_id = p_factor AND admin_id = s.admin_id AND confirmed_at IS NULL AND invalidated_at IS NULL FOR UPDATE;
    IF NOT FOUND THEN
        RETURN false;
    END IF;
    UPDATE public.admin_mfa_factors SET invalidated_at = v_now WHERE admin_id = s.admin_id AND factor_id <> p_factor AND invalidated_at IS NULL;
    UPDATE public.admin_mfa_factors SET confirmed_at = v_now, last_used_step = p_step WHERE factor_id = p_factor;
    UPDATE public.admin_recovery_codes SET invalidated_at = v_now WHERE admin_id = s.admin_id AND used_at IS NULL AND invalidated_at IS NULL;
    FOREACH h IN ARRAY p_recovery_hashes LOOP
        INSERT INTO public.admin_recovery_codes (admin_id, code_hash) VALUES (s.admin_id, h);
    END LOOP;
    PERFORM public.admin_end_sessions(s.admin_id, CASE WHEN s.kind = 1 THEN 'cadastro_concluido' ELSE 'fator_trocado' END);
    IF s.kind = 1 THEN
        UPDATE public.admin_identities SET status = 2, activated_at = v_now WHERE admin_id = s.admin_id;
        PERFORM public.admin_event('mfa_cadastrado', 'api', s.admin_id, s.session_id, p_environment, '{}'::jsonb);
        PERFORM public.admin_event('ativacao_concluida', 'api', s.admin_id, s.session_id, p_environment, '{}'::jsonb);
    ELSE
        PERFORM public.admin_event('fator_trocado', 'api', s.admin_id, s.session_id, p_environment, '{}'::jsonb);
    END IF;
    RETURN true;
END;
$$;

-- Login, passo 1: dados para conferir a senha. So administrador ATIVO com senha e fator confirmado; senao nada (a API faz a
-- verificacao ficticia com o mesmo custo e responde igual).
CREATE FUNCTION public.admin_login_lookup(p_email TEXT) RETURNS TABLE (admin_id UUID, password_hash TEXT)
LANGUAGE sql STABLE SECURITY DEFINER SET search_path = pg_catalog, pg_temp AS $$
    SELECT i.admin_id, c.password_hash FROM public.admin_identities i JOIN public.admin_credentials c USING (admin_id)
     WHERE i.email = lower(btrim(p_email)) AND i.status = 2 AND c.password_hash IS NOT NULL
       AND EXISTS (SELECT 1 FROM public.admin_mfa_factors f WHERE f.admin_id = i.admin_id AND f.confirmed_at IS NOT NULL AND f.invalidated_at IS NULL);
$$;

-- Login, resultado da senha. Aceita: abre o desafio de MFA (5 min; desafios anteriores encerrados). Recusada: so o registro.
CREATE FUNCTION public.admin_login_password_result(p_admin UUID, p_accepted BOOLEAN, p_token_hash TEXT, p_environment TEXT) RETURNS UUID
LANGUAGE plpgsql SECURITY DEFINER SET search_path = pg_catalog, pg_temp AS $$
DECLARE
    v_session UUID;
    v_now TIMESTAMPTZ := clock_timestamp();
BEGIN
    PERFORM 1 FROM public.admin_identities WHERE admin_id = p_admin AND status = 2 FOR UPDATE;
    IF NOT FOUND THEN
        RETURN NULL;
    END IF;
    IF NOT p_accepted THEN
        PERFORM public.admin_event('login_senha_recusada', 'api', p_admin, NULL, p_environment, '{}'::jsonb);
        RETURN NULL;
    END IF;
    UPDATE public.admin_sessions SET ended_at = v_now, end_reason = 'substituida' WHERE admin_id = p_admin AND kind = 2 AND ended_at IS NULL;
    INSERT INTO public.admin_sessions (admin_id, token_hash, kind, instance_id, environment, expires_at)
    VALUES (p_admin, p_token_hash, 2, (SELECT instance_id FROM public.admin_instance), p_environment, v_now + interval '5 minutes')
    RETURNING session_id INTO v_session;
    PERFORM public.admin_event('login_senha_aceita', 'api', p_admin, v_session, p_environment, '{}'::jsonb);
    RETURN v_session;
END;
$$;

-- Login, passo 2: codigo TOTP aceito (passo maior que o ultimo usado). Encerra o desafio e a sessao completa anterior desta
-- instancia (uma por administrador por ambiente) e abre a completa: 8 h, 15 min sem atividade, confirmacao recente agora.
CREATE FUNCTION public.admin_login_mfa_complete(p_challenge_hash TEXT, p_environment TEXT, p_factor UUID, p_step BIGINT, p_token_hash TEXT)
RETURNS UUID
LANGUAGE plpgsql SECURITY DEFINER SET search_path = pg_catalog, pg_temp AS $$
DECLARE
    s public.admin_sessions;
    v_session UUID;
    v_now TIMESTAMPTZ := clock_timestamp();
BEGIN
    s := public.admin_session_require(p_challenge_hash, p_environment, ARRAY[2]::smallint[], false);
    IF s.session_id IS NULL THEN
        RETURN NULL;
    END IF;
    UPDATE public.admin_mfa_factors SET last_used_step = p_step
     WHERE factor_id = p_factor AND admin_id = s.admin_id AND confirmed_at IS NOT NULL AND invalidated_at IS NULL
       AND (last_used_step IS NULL OR last_used_step < p_step);
    IF NOT FOUND THEN
        PERFORM public.admin_event('mfa_recusado', 'api', s.admin_id, s.session_id, p_environment, jsonb_build_object('motivo', 'codigo_reusado'));
        RETURN NULL;
    END IF;
    UPDATE public.admin_sessions SET ended_at = v_now, end_reason = 'mfa_confirmado' WHERE session_id = s.session_id;
    UPDATE public.admin_sessions SET ended_at = v_now, end_reason = 'substituida'
     WHERE admin_id = s.admin_id AND kind = 3 AND ended_at IS NULL AND instance_id = s.instance_id;
    INSERT INTO public.admin_sessions (admin_id, token_hash, kind, instance_id, environment, expires_at, step_up_at)
    VALUES (s.admin_id, p_token_hash, 3, s.instance_id, p_environment, v_now + interval '8 hours', v_now)
    RETURNING session_id INTO v_session;
    PERFORM public.admin_event('login_concluido', 'api', s.admin_id, v_session, p_environment, '{}'::jsonb);
    RETURN v_session;
END;
$$;

-- Codigo de MFA errado em qualquer etapa (desafio, confirmacao recente, cadastro): so o registro.
CREATE FUNCTION public.admin_mfa_failed(p_token_hash TEXT, p_environment TEXT) RETURNS VOID
LANGUAGE plpgsql SECURITY DEFINER SET search_path = pg_catalog, pg_temp AS $$
DECLARE
    s public.admin_sessions;
BEGIN
    s := public.admin_session_require(p_token_hash, p_environment, ARRAY[1, 2, 3, 4]::smallint[], false);
    IF s.session_id IS NOT NULL THEN
        PERFORM public.admin_event('mfa_recusado', 'api', s.admin_id, s.session_id, p_environment, '{}'::jsonb);
    END IF;
END;
$$;

-- Login com CODIGO DE RECUPERACAO (D5): consome o codigo, encerra o desafio e TODAS as outras sessoes e abre a sessao RESTRITA
-- (30 min), que so cadastra um novo fator. Nenhuma funcao administrativa nessa sessao.
CREATE FUNCTION public.admin_login_recovery_code(p_challenge_hash TEXT, p_environment TEXT, p_code_hash TEXT, p_token_hash TEXT) RETURNS UUID
LANGUAGE plpgsql SECURITY DEFINER SET search_path = pg_catalog, pg_temp AS $$
DECLARE
    s public.admin_sessions;
    v_session UUID;
    v_now TIMESTAMPTZ := clock_timestamp();
BEGIN
    s := public.admin_session_require(p_challenge_hash, p_environment, ARRAY[2]::smallint[], false);
    IF s.session_id IS NULL THEN
        RETURN NULL;
    END IF;
    UPDATE public.admin_recovery_codes SET used_at = v_now
     WHERE admin_id = s.admin_id AND code_hash = p_code_hash AND used_at IS NULL AND invalidated_at IS NULL;
    IF NOT FOUND THEN
        PERFORM public.admin_event('mfa_recusado', 'api', s.admin_id, s.session_id, p_environment, jsonb_build_object('meio', 'codigo_de_recuperacao'));
        RETURN NULL;
    END IF;
    PERFORM public.admin_end_sessions(s.admin_id, 'codigo_de_recuperacao');
    INSERT INTO public.admin_sessions (admin_id, token_hash, kind, instance_id, environment, expires_at)
    VALUES (s.admin_id, p_token_hash, 4, s.instance_id, p_environment, v_now + interval '30 minutes')
    RETURNING session_id INTO v_session;
    PERFORM public.admin_event('codigo_de_recuperacao_usado', 'api', s.admin_id, v_session, p_environment,
                               jsonb_build_object('restantes', (SELECT count(*) FROM public.admin_recovery_codes
                                                                 WHERE admin_id = s.admin_id AND used_at IS NULL AND invalidated_at IS NULL)));
    RETURN v_session;
END;
$$;

-- Sessao corrente (rotas administrativas): COMPLETA, desta instancia e ambiente, no prazo. p_human renova a atividade. Devolve
-- o estado para a API decidir; sessao de ativacao ou restrita volta com o tipo (a API responde 403 de cadastro pendente).
CREATE FUNCTION public.admin_session_current(p_token_hash TEXT, p_environment TEXT, p_human BOOLEAN)
RETURNS TABLE (session_id UUID, admin_id UUID, kind SMALLINT, email TEXT, display_name TEXT, permissions TEXT[], created_at TIMESTAMPTZ,
               expires_at TIMESTAMPTZ, idle_expires_at TIMESTAMPTZ, step_up_until TIMESTAMPTZ)
LANGUAGE plpgsql SECURITY DEFINER SET search_path = pg_catalog, pg_temp AS $$
DECLARE
    s public.admin_sessions;
BEGIN
    s := public.admin_session_require(p_token_hash, p_environment, ARRAY[1, 3, 4]::smallint[], p_human);
    IF s.session_id IS NULL THEN
        RETURN;
    END IF;
    RETURN QUERY SELECT s.session_id, s.admin_id, s.kind, i.email, i.display_name,
                        CASE WHEN s.kind = 3 THEN ARRAY(SELECT p.permission FROM public.admin_permissions p
                                                         WHERE p.admin_id = s.admin_id AND p.revoked_at IS NULL ORDER BY 1)
                             ELSE ARRAY[]::text[] END,
                        s.created_at, s.expires_at, least(s.expires_at, s.last_activity_at + interval '15 minutes'),
                        CASE WHEN s.step_up_at IS NULL THEN NULL ELSE s.step_up_at + interval '5 minutes' END
                   FROM public.admin_identities i WHERE i.admin_id = s.admin_id;
END;
$$;

-- Confirmacao recente (D12): codigo TOTP aceito na sessao COMPLETA -> vale 5 min.
CREATE FUNCTION public.admin_step_up(p_token_hash TEXT, p_environment TEXT, p_factor UUID, p_step BIGINT) RETURNS TIMESTAMPTZ
LANGUAGE plpgsql SECURITY DEFINER SET search_path = pg_catalog, pg_temp AS $$
DECLARE
    s public.admin_sessions;
    v_now TIMESTAMPTZ := clock_timestamp();
BEGIN
    s := public.admin_session_require(p_token_hash, p_environment, ARRAY[3]::smallint[], true);
    IF s.session_id IS NULL THEN
        RETURN NULL;
    END IF;
    UPDATE public.admin_mfa_factors SET last_used_step = p_step
     WHERE factor_id = p_factor AND admin_id = s.admin_id AND confirmed_at IS NOT NULL AND invalidated_at IS NULL
       AND (last_used_step IS NULL OR last_used_step < p_step);
    IF NOT FOUND THEN
        PERFORM public.admin_event('mfa_recusado', 'api', s.admin_id, s.session_id, p_environment, jsonb_build_object('motivo', 'codigo_reusado'));
        RETURN NULL;
    END IF;
    UPDATE public.admin_sessions SET step_up_at = v_now WHERE session_id = s.session_id;
    PERFORM public.admin_event('confirmacao_recente', 'api', s.admin_id, s.session_id, p_environment, '{}'::jsonb);
    RETURN v_now + interval '5 minutes';
END;
$$;

-- Troca da propria senha: sessao COMPLETA com confirmacao recente (reconferida aqui). Devolve o hash atual so para a API
-- conferir a senha atual ANTES (p_new_hash nulo); com p_new_hash grava e encerra as outras sessoes do administrador.
CREATE FUNCTION public.admin_password_current_hash(p_token_hash TEXT, p_environment TEXT) RETURNS TEXT
LANGUAGE plpgsql SECURITY DEFINER SET search_path = pg_catalog, pg_temp AS $$
DECLARE
    s public.admin_sessions;
BEGIN
    s := public.admin_session_require(p_token_hash, p_environment, ARRAY[3]::smallint[], true);
    IF s.session_id IS NULL THEN
        RETURN NULL;
    END IF;
    RETURN (SELECT password_hash FROM public.admin_credentials WHERE admin_id = s.admin_id);
END;
$$;

CREATE FUNCTION public.admin_password_change(p_token_hash TEXT, p_environment TEXT, p_new_hash TEXT) RETURNS TEXT
LANGUAGE plpgsql SECURITY DEFINER SET search_path = pg_catalog, pg_temp AS $$
DECLARE
    s public.admin_sessions;
    n INTEGER;
BEGIN
    s := public.admin_session_require(p_token_hash, p_environment, ARRAY[3]::smallint[], true);
    IF s.session_id IS NULL THEN
        RETURN 'sessao';
    END IF;
    IF s.step_up_at IS NULL OR clock_timestamp() >= s.step_up_at + interval '5 minutes' THEN
        RETURN 'confirmacao';
    END IF;
    UPDATE public.admin_credentials SET password_hash = p_new_hash, updated_at = clock_timestamp() WHERE admin_id = s.admin_id;
    n := public.admin_end_sessions(s.admin_id, 'senha_trocada', s.session_id);
    PERFORM public.admin_event('senha_trocada', 'api', s.admin_id, s.session_id, p_environment, jsonb_build_object('outras_sessoes_encerradas', n));
    RETURN 'ok';
END;
$$;

-- Encerrar a propria sessao (qualquer tipo, mesmo vencida: so registra se ainda estava aberta). Nunca depende de prazo.
CREATE FUNCTION public.admin_session_end(p_token_hash TEXT) RETURNS BOOLEAN
LANGUAGE plpgsql SECURITY DEFINER SET search_path = pg_catalog, pg_temp AS $$
DECLARE
    s public.admin_sessions;
BEGIN
    UPDATE public.admin_sessions SET ended_at = clock_timestamp(), end_reason = 'encerrada'
     WHERE token_hash = p_token_hash AND ended_at IS NULL
    RETURNING * INTO s;
    IF NOT FOUND THEN
        RETURN false;
    END IF;
    PERFORM public.admin_event('sessao_encerrada', 'api', s.admin_id, s.session_id, s.environment, '{}'::jsonb);
    RETURN true;
END;
$$;

-- Recusa relevante (permissao ou tipo de sessao) numa rota administrativa: so o registro, com a rota e o motivo.
CREATE FUNCTION public.admin_access_refused(p_token_hash TEXT, p_environment TEXT, p_route TEXT, p_reason TEXT) RETURNS VOID
LANGUAGE plpgsql SECURITY DEFINER SET search_path = pg_catalog, pg_temp AS $$
DECLARE
    s public.admin_sessions;
BEGIN
    SELECT * INTO s FROM public.admin_sessions WHERE token_hash = p_token_hash AND environment = p_environment;
    IF FOUND THEN
        PERFORM public.admin_event('acesso_recusado', 'api', s.admin_id, s.session_id, p_environment,
                                   jsonb_build_object('rota', left(p_route, 200), 'motivo', left(p_reason, 100)));
    END IF;
END;
$$;

-- === 7. Dono e privilegios ===
DO $$
DECLARE
    f TEXT;
    v_platform TEXT[] := ARRAY['public.admin_instance_id()',
        'public.admin_activation_begin(text, text, text, text)', 'public.admin_activation_set_password(text, text, text)',
        'public.admin_mfa_enroll_begin(text, text, uuid, bytea, bytea, text)', 'public.admin_mfa_factor_for(text, text, boolean)',
        'public.admin_mfa_enroll_confirm(text, text, uuid, bigint, text[])', 'public.admin_login_lookup(text)',
        'public.admin_login_password_result(uuid, boolean, text, text)', 'public.admin_login_mfa_complete(text, text, uuid, bigint, text)',
        'public.admin_mfa_failed(text, text)', 'public.admin_login_recovery_code(text, text, text, text)',
        'public.admin_session_current(text, text, boolean)', 'public.admin_step_up(text, text, uuid, bigint)',
        'public.admin_password_current_hash(text, text)', 'public.admin_password_change(text, text, text)',
        'public.admin_session_end(text)', 'public.admin_access_refused(text, text, text, text)'];
    v_operator TEXT[] := ARRAY['public.admin_op_provision(text, text, text[], text, text, text, text, text)',
        'public.admin_op_set_permissions(uuid, text[], text, text, text, text)', 'public.admin_op_deactivate(uuid, text, text, text, text)',
        'public.admin_op_reissue_activation(uuid, text, text, text, text, text)', 'public.admin_op_reset_access(uuid, text, text, text, text, text)',
        'public.admin_op_status(text)'];
    v_internal TEXT[] := ARRAY['public.admin_event(text, text, uuid, uuid, text, jsonb, text, text, text, text)',
        'public.admin_end_sessions(uuid, text, uuid)', 'public.admin_op_require(text, text, text)',
        'public.admin_session_require(text, text, smallint[], boolean)'];
BEGIN
    FOREACH f IN ARRAY v_platform || v_operator || v_internal LOOP
        EXECUTE format('ALTER FUNCTION %s OWNER TO nekkora_admin_owner', f);
        EXECUTE format('REVOKE ALL ON FUNCTION %s FROM PUBLIC', f);
    END LOOP;
    FOREACH f IN ARRAY v_platform LOOP
        EXECUTE format('GRANT EXECUTE ON FUNCTION %s TO nekkora_platform', f);
    END LOOP;
    -- o procedimento operacional roda como o migrador (o papel que aplica esta migration)
    FOREACH f IN ARRAY v_operator LOOP
        EXECUTE format('GRANT EXECUTE ON FUNCTION %s TO %I', f, current_user);
    END LOOP;
END;
$$;

-- === 8. Invariantes ===
DO $$
DECLARE
    p RECORD;
    t TEXT;
    v_bad TEXT;
BEGIN
    FOR p IN SELECT q.oid, q.proname, q.proowner, q.prosecdef, q.proconfig FROM pg_proc q
              WHERE q.pronamespace = 'public'::regnamespace AND q.proname LIKE 'admin\_%' AND q.proname <> 'admin_events_append_only' LOOP
        IF pg_get_userbyid(p.proowner) <> 'nekkora_admin_owner' OR NOT p.prosecdef
           OR NOT coalesce(p.proconfig @> ARRAY['search_path=pg_catalog, pg_temp'], false) OR has_function_privilege('public', p.oid, 'EXECUTE') THEN
            RAISE EXCEPTION '082: funcao % fora do padrao', p.proname;
        END IF;
        IF (p.proname LIKE 'admin\_op\_%' OR p.proname IN ('admin_event', 'admin_end_sessions', 'admin_session_require'))
           = has_function_privilege('nekkora_platform', p.oid, 'EXECUTE') THEN
            RAISE EXCEPTION '082: EXECUTE da Platform fora do previsto em %', p.proname;
        END IF;
    END LOOP;
    IF (SELECT count(*) FROM pg_proc q WHERE q.pronamespace = 'public'::regnamespace AND q.proname LIKE 'admin\_%') <> 28 THEN
        RAISE EXCEPTION '082: esperadas 28 funcoes admin_* (17 da Platform, 6 do procedimento, 4 internas e o gatilho)';
    END IF;
    SELECT string_agg(r || ':' || q.proname, ', ') INTO v_bad
      FROM pg_proc q, unnest(ARRAY['nekkora_portal', 'nekkora_ingestion', 'nekkora_provisioning', 'nekkora_agent_gateway']) r
     WHERE q.pronamespace = 'public'::regnamespace AND q.proname LIKE 'admin\_%' AND to_regrole(r) IS NOT NULL
       AND has_function_privilege(r, q.oid, 'EXECUTE');
    IF v_bad IS NOT NULL THEN RAISE EXCEPTION '082: EXECUTE indevido: %', v_bad; END IF;
    -- nenhum papel de servico alcanca as tabelas admin_* direto
    FOREACH t IN ARRAY ARRAY['admin_instance', 'admin_identities', 'admin_credentials', 'admin_permissions', 'admin_activation_codes',
                             'admin_mfa_factors', 'admin_recovery_codes', 'admin_sessions', 'admin_events'] LOOP
        SELECT string_agg(r, ', ') INTO v_bad FROM unnest(ARRAY['nekkora_platform', 'nekkora_portal', 'nekkora_ingestion', 'nekkora_provisioning']) r
         WHERE to_regrole(r) IS NOT NULL AND has_table_privilege(r, 'public.' || t, 'SELECT, INSERT, UPDATE, DELETE');
        IF v_bad IS NOT NULL THEN RAISE EXCEPTION '082: % alcanca %', v_bad, t; END IF;
        IF has_table_privilege('nekkora_admin_owner', 'public.' || t, 'DELETE') THEN
            RAISE EXCEPTION '082: o dono nao apaga (%)', t;
        END IF;
    END LOOP;
    -- o dono novo: sem atributos e sem alcance nas tabelas dos clientes
    IF EXISTS (SELECT 1 FROM pg_roles WHERE rolname = 'nekkora_admin_owner'
                  AND (rolsuper OR rolcreaterole OR rolcreatedb OR rolbypassrls OR rolreplication OR rolcanlogin)) THEN
        RAISE EXCEPTION '082: nekkora_admin_owner com atributo indevido';
    END IF;
    FOREACH t IN ARRAY ARRAY['identities', 'identity_sessions', 'identity_credentials', 'identity_mfa_factors', 'users', 'user_sessions',
                             'user_credentials', 'organizations', 'organization_licenses'] LOOP
        IF to_regclass('public.' || t) IS NOT NULL AND has_table_privilege('nekkora_admin_owner', 'public.' || t, 'SELECT, INSERT, UPDATE, DELETE') THEN
            RAISE EXCEPTION '082: nekkora_admin_owner alcanca %', t;
        END IF;
    END LOOP;
    -- nasce sem administrador
    IF EXISTS (SELECT 1 FROM public.admin_identities) THEN
        RAISE EXCEPTION '082: administrador criado pela migration';
    END IF;
END;
$$;

COMMIT;
