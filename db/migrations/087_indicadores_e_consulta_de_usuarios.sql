-- Nekkora Platform - INDICADORES E CONSULTA DE USUARIOS no Nekkora Admin (NEKKORA-ADMIN-002, migration ADM-B).
-- Missao ADMIN-002 (06/12/2026) e proposta admin-001/PROPOSTA.md, secoes 4 e 7.
--
-- CANDIDATA ate a aprovacao do PR. Depende da 086 (NEKKORA-ADMIN-001, PR #128 ainda nao mesclado). NUMERO PROVISORIO 087,
-- conferido em 06/12 contra todas as branches remotas (a maior era a 086 da ADMIN-001; 082 a 085 seguem reservadas pela
-- CATALOGO-SALDO-001). Se a numeracao mudar no merge, esta migration e renumerada sem mudar o conteudo (decisao D10).
--
-- *** ELEVACAO: concede ao dono administrativo (nekkora_admin_owner, 086) LEITURA DE COLUNAS ESPECIFICAS de tabelas dos
-- *** clientes, cria politicas de leitura para ele e funcoes SECURITY DEFINER desse dono. Exige a janela de SUPERUSER do
-- *** migrador (db/bootstrap/aplicar_como_migrador.sh). AUTORIZADA SO EM LABORATORIO; nao esta em elevacao.txt.
--
-- O QUE O DONO ADMINISTRATIVO PASSA A LER (e so isto, por coluna):
--   identities (identity_id, email, display_name, email_verified_at, status, created_at), identity_users (identity_id, user_id),
--   users (user_id, organization_id, account_type, status), organizations (organization_id, name, status),
--   organization_memberships (membership_id, organization_id, user_id, status), client_memberships (organization_id, user_id,
--   status), organization_role_assignments (organization_id, membership_id, role_id, status), roles (role_id, code).
--   NUNCA: credenciais/hashes, fatores e segredos de MFA, codigos de recuperacao, tokens, sessoes, convites, e-mails de contas
--   por organizacao, documentos, automacoes, arquivos ou registros de execucao. Nada e escrito nessas tabelas.
--
-- DEFINICAO DOS INDICADORES (admin_users_metrics):
--   cadastrados = identidades globais (identities), uma por pessoa, em qualquer estado. Uma pessoa com vinculos em tres
--                 organizacoes conta uma vez (a contagem e de identities, nao de vinculos).
--   ativos      = identities.status = 2 (ACTIVE): cadastro confirmado pelo e-mail. NAO significa acesso recente, sessao aberta,
--                 uso do aplicativo nem licenca.
--   pendentes   = identities.status = 1 (PENDING): cadastro iniciado, e-mail ainda nao confirmado (estado persistido pela 017).
--   suspensos e encerrados = status 3 e 4: existem no esquema, mas nenhum fluxo do produto os produz hoje.
--   As categorias por estado NAO se sobrepoem: ativos + pendentes + suspensos + encerrados = cadastrados.
--   Administradores internos (admin_identities, 086) sao outra tabela e nunca entram nesses numeros.
--   contas_sem_identidade = contas por organizacao (users) sem identidade global vinculada: contadas a parte, NAO somam ao total
--   (sao contas, nao pessoas; a mesma pessoa pode ter mais de uma).
--
-- AUDITORIA: cada abertura de ficha grava admin_events 'usuario_consultado' com administrador, sessao, ambiente, instancia, data,
-- usuario consultado e identificador da operacao (enviado pelo aplicativo a cada abertura feita pela pessoa). A mesma operacao
-- repetida (nova tentativa da mesma requisicao) nao duplica o evento. Nunca o conteudo da ficha nem o texto da busca.
--
-- REVERSAO (manual, com a mesma elevacao):
--   BEGIN;
--   DROP FUNCTION public.admin_users_metrics(text, text), public.admin_users_search(text, text, text, integer, integer, smallint, uuid, smallint),
--                 public.admin_user_detail(text, text, uuid, uuid), public.admin_organizations_list(text, text),
--                 public.admin_permission_held(uuid, text);
--   DROP INDEX public.ux_admin_events_usuario_consultado;
--   (politicas admin_owner_read e privilegios de coluna concedidos a nekkora_admin_owner nas tabelas listadas acima: DROP POLICY
--    e REVOKE SELECT; a restricao de event_type volta a lista da 086 so se nao houver evento 'usuario_consultado')
--   COMMIT;

BEGIN;

-- === 1. Pre-condicao ===
DO $$
BEGIN
    IF to_regclass('public.admin_identities') IS NULL OR to_regprocedure('public.admin_session_require(text, text, smallint[], boolean)') IS NULL THEN
        RAISE EXCEPTION '087 exige a 086 aplicada';
    END IF;
    IF to_regprocedure('public.admin_users_metrics(text, text)') IS NOT NULL THEN
        RAISE EXCEPTION '087: admin_users_metrics ja existe';
    END IF;
END;
$$;

-- === 2. Auditoria da consulta individual ===
ALTER TABLE public.admin_events DROP CONSTRAINT admin_events_event_type_check;
ALTER TABLE public.admin_events ADD CONSTRAINT admin_events_event_type_check CHECK (event_type IN (
    'provisionado', 'permissoes_alteradas', 'desativado', 'ativacao_reemitida', 'acesso_redefinido',
    'ativacao_iniciada', 'ativacao_recusada', 'senha_definida', 'mfa_cadastrado', 'ativacao_concluida',
    'login_senha_aceita', 'login_senha_recusada', 'login_concluido', 'mfa_recusado', 'codigo_de_recuperacao_usado',
    'confirmacao_recente', 'sessao_encerrada', 'sessao_expirada', 'senha_trocada', 'fator_trocado',
    'acesso_recusado', 'usuario_consultado'));
ALTER TABLE public.admin_events ADD CONSTRAINT admin_events_usuario_consultado_check CHECK (
    event_type <> 'usuario_consultado'
    OR (source = 'api' AND admin_id IS NOT NULL AND session_id IS NOT NULL AND environment IS NOT NULL
        AND (detail ->> 'usuario') ~ '^[0-9a-f]{8}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{12}$'
        AND (detail ->> 'operacao') ~ '^[0-9a-f]{8}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{12}$'
        AND detail - 'usuario' - 'operacao' = '{}'::jsonb));
-- uma abertura = uma operacao do administrador: a repeticao da mesma requisicao nao duplica o registro
CREATE UNIQUE INDEX ux_admin_events_usuario_consultado ON public.admin_events (admin_id, ((detail ->> 'operacao')))
    WHERE event_type = 'usuario_consultado';

-- === 3. Leitura minima, por coluna, para o dono administrativo ===
DO $$
DECLARE
    g RECORD;
BEGIN
    FOR g IN SELECT * FROM (VALUES
            ('identities', 'identity_id, email, display_name, email_verified_at, status, created_at'),
            ('identity_users', 'identity_id, user_id'),
            ('users', 'user_id, organization_id, account_type, status'),
            ('organizations', 'organization_id, name, status'),
            ('organization_memberships', 'membership_id, organization_id, user_id, status'),
            ('client_memberships', 'organization_id, user_id, status'),
            ('organization_role_assignments', 'organization_id, membership_id, role_id, status'),
            ('roles', 'role_id, code')) AS v(tabela, colunas) LOOP
        EXECUTE format('GRANT SELECT (%s) ON public.%I TO nekkora_admin_owner', g.colunas, g.tabela);
        IF (SELECT relrowsecurity FROM pg_class WHERE oid = format('public.%I', g.tabela)::regclass) THEN
            EXECUTE format('CREATE POLICY admin_owner_read ON public.%I AS PERMISSIVE FOR SELECT TO nekkora_admin_owner USING (true)', g.tabela);
        END IF;
    END LOOP;
END;
$$;

-- === 4. Funcoes ===

-- Permissao vigente do administrador (matriz D4). Interna.
CREATE FUNCTION public.admin_permission_held(p_admin UUID, p_permission TEXT) RETURNS BOOLEAN
LANGUAGE sql STABLE SECURITY DEFINER SET search_path = pg_catalog, pg_temp AS $$
    SELECT EXISTS (SELECT 1 FROM public.admin_permissions p
                    WHERE p.admin_id = p_admin AND p.permission = p_permission AND p.revoked_at IS NULL);
$$;

-- Indicadores (admin.metrics.read). Sessao COMPLETA desta instancia e ambiente; a consulta nao renova a atividade (quem renova e a
-- conferencia da sessao na API, so quando a chamada e acao da pessoa). Sem sessao valida: nenhuma linha. Sem permissao: 42501.
CREATE FUNCTION public.admin_users_metrics(p_token_hash TEXT, p_environment TEXT)
RETURNS TABLE (registered BIGINT, active BIGINT, pending BIGINT, suspended BIGINT, closed BIGINT, accounts_without_identity BIGINT,
               computed_at TIMESTAMPTZ)
LANGUAGE plpgsql SECURITY DEFINER SET search_path = pg_catalog, pg_temp AS $$
DECLARE
    s public.admin_sessions;
BEGIN
    s := public.admin_session_require(p_token_hash, p_environment, ARRAY[3]::smallint[], false);
    IF s.session_id IS NULL THEN
        RETURN;
    END IF;
    IF NOT public.admin_permission_held(s.admin_id, 'admin.metrics.read') THEN
        RAISE EXCEPTION 'admin: sem permissao' USING ERRCODE = '42501';
    END IF;
    RETURN QUERY
    SELECT count(*), count(*) FILTER (WHERE i.status = 2), count(*) FILTER (WHERE i.status = 1),
           count(*) FILTER (WHERE i.status = 3), count(*) FILTER (WHERE i.status = 4),
           (SELECT count(*) FROM public.users u WHERE NOT EXISTS (SELECT 1 FROM public.identity_users iu WHERE iu.user_id = u.user_id)),
           clock_timestamp()
      FROM public.identities i;
END;
$$;

-- Busca paginada (admin.users.read). Termo: vazio = todos; um UUID = o identificador exato; senao, trecho do nome ou do e-mail
-- (sem diferenciar maiusculas; % e _ do termo sao literais). Filtros que combinam com o termo (E):
--   p_status       situacao do CADASTRO (identities.status): NULL = todos; 2 ativos; 1 pendentes (os estados que o produto produz);
--   p_organization pessoas com conta naquela organizacao (identity_users -> users.organization_id); NULL = todas;
--   p_link_status  situacao do VINCULO naquela organizacao (organization_memberships ou client_memberships .status, 1..4);
--                  so com p_organization (senao 22023). E separado da situacao do cadastro.
-- Ordem estavel: cadastro mais recente primeiro, desempate pelo id. Pagina de 1 a 50 itens; no maximo 10.000 posicoes.
-- Devolve {"sessao", "total", "items"}; total = resultados do termo com os filtros. Sessao invalida: {"sessao": false} (sem erro,
-- para nao desfazer o registro de expiracao). Parametro invalido: 22023.
CREATE FUNCTION public.admin_users_search(p_token_hash TEXT, p_environment TEXT, p_query TEXT, p_page INTEGER, p_page_size INTEGER,
                                          p_status SMALLINT, p_organization UUID, p_link_status SMALLINT)
RETURNS JSONB
LANGUAGE plpgsql SECURITY DEFINER SET search_path = pg_catalog, pg_temp AS $$
DECLARE
    s public.admin_sessions;
    v_q TEXT := btrim(coalesce(p_query, ''));
    v_id UUID;
    v_like TEXT;
    v_total BIGINT;
    v_items JSONB;
BEGIN
    IF p_page IS NULL OR p_page < 1 OR p_page_size IS NULL OR p_page_size NOT BETWEEN 1 AND 50
       OR (p_page::bigint * p_page_size) > 10000 OR length(v_q) > 100
       OR (p_status IS NOT NULL AND p_status NOT IN (1, 2))
       OR (p_link_status IS NOT NULL AND (p_link_status NOT BETWEEN 1 AND 4 OR p_organization IS NULL)) THEN
        RAISE EXCEPTION 'admin: parametros de busca invalidos' USING ERRCODE = '22023';
    END IF;
    s := public.admin_session_require(p_token_hash, p_environment, ARRAY[3]::smallint[], false);
    IF s.session_id IS NULL THEN
        RETURN jsonb_build_object('sessao', false);
    END IF;
    IF NOT public.admin_permission_held(s.admin_id, 'admin.users.read') THEN
        RAISE EXCEPTION 'admin: sem permissao' USING ERRCODE = '42501';
    END IF;
    IF v_q ~* '^[0-9a-f]{8}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{12}$' THEN
        v_id := v_q::uuid;
    ELSIF v_q <> '' THEN
        -- escape do LIKE: '!' (o termo e literal: !, % e _ digitados nao sao curingas)
        v_like := '%' || replace(replace(replace(lower(v_q), '!', '!!'), '%', '!%'), '_', '!_') || '%';
    END IF;
    WITH alvo AS (
        SELECT i.identity_id, i.display_name, i.email, i.status, i.created_at
          FROM public.identities i
         WHERE (v_id IS NULL OR i.identity_id = v_id)
           AND (v_like IS NULL OR lower(i.display_name) LIKE v_like ESCAPE '!' OR lower(i.email) LIKE v_like ESCAPE '!')
           AND (p_status IS NULL OR i.status = p_status)
           AND (p_organization IS NULL OR EXISTS (
                   SELECT 1 FROM public.identity_users iu
                     JOIN public.users u ON u.user_id = iu.user_id
                     LEFT JOIN public.organization_memberships om ON om.user_id = u.user_id AND om.organization_id = u.organization_id
                     LEFT JOIN public.client_memberships cm ON cm.user_id = u.user_id AND cm.organization_id = u.organization_id
                    WHERE iu.identity_id = i.identity_id AND u.organization_id = p_organization
                      AND (p_link_status IS NULL OR coalesce(om.status, cm.status) = p_link_status)))
    )
    SELECT (SELECT count(*) FROM alvo),
           coalesce((SELECT jsonb_agg(jsonb_build_object('id', x.identity_id, 'displayName', x.display_name, 'email', x.email,
                                                         'status', x.status, 'createdAt', x.created_at) ORDER BY x.created_at DESC, x.identity_id DESC)
                       FROM (SELECT * FROM alvo ORDER BY created_at DESC, identity_id DESC
                              LIMIT p_page_size OFFSET (p_page - 1) * p_page_size) x), '[]'::jsonb)
      INTO v_total, v_items;
    RETURN jsonb_build_object('sessao', true, 'total', v_total, 'items', v_items);
END;
$$;

-- Organizacoes para o filtro da busca (admin.users.read): identificador, nome e situacao, por nome. No maximo 1.000; "truncated"
-- diz se havia mais. Inclui a organizacao interna (decisao P1 de 06/12: incluida por padrao).
CREATE FUNCTION public.admin_organizations_list(p_token_hash TEXT, p_environment TEXT) RETURNS JSONB
LANGUAGE plpgsql SECURITY DEFINER SET search_path = pg_catalog, pg_temp AS $$
DECLARE
    s public.admin_sessions;
    v_items JSONB;
    v_total BIGINT;
BEGIN
    s := public.admin_session_require(p_token_hash, p_environment, ARRAY[3]::smallint[], false);
    IF s.session_id IS NULL THEN
        RETURN jsonb_build_object('sessao', false);
    END IF;
    IF NOT public.admin_permission_held(s.admin_id, 'admin.users.read') THEN
        RAISE EXCEPTION 'admin: sem permissao' USING ERRCODE = '42501';
    END IF;
    SELECT count(*) INTO v_total FROM public.organizations;
    SELECT coalesce(jsonb_agg(jsonb_build_object('id', o.organization_id, 'name', o.name, 'status', o.status) ORDER BY o.name, o.organization_id),
                    '[]'::jsonb)
      INTO v_items
      FROM (SELECT organization_id, name, status FROM public.organizations ORDER BY name, organization_id LIMIT 1000) o;
    RETURN jsonb_build_object('sessao', true, 'items', v_items, 'truncated', v_total > 1000);
END;
$$;

-- Ficha (admin.users.read). Devolve so os campos de suporte e os vinculos; {"encontrado": false} se a identidade nao existe (sem
-- evento); {"sessao": false} se a sessao nao serve. Cada
-- abertura bem-sucedida grava 'usuario_consultado' (operacao repetida: nao duplica; operacao reaproveitada para outra pessoa: 22023).
CREATE FUNCTION public.admin_user_detail(p_token_hash TEXT, p_environment TEXT, p_identity UUID, p_operation UUID) RETURNS JSONB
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
                                                    AND a.membership_id = om.membership_id AND a.status = 1), '[]'::jsonb))
                              ORDER BY o.name, o.organization_id)
                     FROM public.identity_users iu
                     JOIN public.users u ON u.user_id = iu.user_id
                     JOIN public.organizations o ON o.organization_id = u.organization_id
                     LEFT JOIN public.organization_memberships om ON om.user_id = u.user_id AND om.organization_id = u.organization_id
                     LEFT JOIN public.client_memberships cm ON cm.user_id = u.user_id AND cm.organization_id = u.organization_id
                    WHERE iu.identity_id = i.identity_id), '[]'::jsonb))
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

-- === 5. Dono e privilegios ===
DO $$
DECLARE
    f TEXT;
    v_platform TEXT[] := ARRAY['public.admin_users_metrics(text, text)', 'public.admin_users_search(text, text, text, integer, integer, smallint, uuid, smallint)',
                               'public.admin_user_detail(text, text, uuid, uuid)', 'public.admin_organizations_list(text, text)'];
    v_internal TEXT[] := ARRAY['public.admin_permission_held(uuid, text)'];
BEGIN
    FOREACH f IN ARRAY v_platform || v_internal LOOP
        EXECUTE format('ALTER FUNCTION %s OWNER TO nekkora_admin_owner', f);
        EXECUTE format('REVOKE ALL ON FUNCTION %s FROM PUBLIC', f);
    END LOOP;
    FOREACH f IN ARRAY v_platform LOOP
        EXECUTE format('GRANT EXECUTE ON FUNCTION %s TO nekkora_platform', f);
    END LOOP;
END;
$$;

-- === 6. Invariantes ===
DO $$
DECLARE
    p RECORD;
    t TEXT;
BEGIN
    FOR p IN SELECT q.oid, q.proname, q.proowner, q.prosecdef, q.proconfig FROM pg_proc q
              WHERE q.pronamespace = 'public'::regnamespace
                AND q.proname IN ('admin_users_metrics', 'admin_users_search', 'admin_user_detail', 'admin_organizations_list',
                                  'admin_permission_held') LOOP
        IF pg_get_userbyid(p.proowner) <> 'nekkora_admin_owner' OR NOT p.prosecdef
           OR NOT coalesce(p.proconfig @> ARRAY['search_path=pg_catalog, pg_temp'], false) OR has_function_privilege('public', p.oid, 'EXECUTE') THEN
            RAISE EXCEPTION '087: funcao % fora do padrao', p.proname;
        END IF;
        IF (p.proname = 'admin_permission_held') = has_function_privilege('nekkora_platform', p.oid, 'EXECUTE') THEN
            RAISE EXCEPTION '087: privilegio de execucao indevido em %', p.proname;
        END IF;
    END LOOP;
    -- o dono administrativo nunca le credenciais, segredos, codigos, tokens nem sessoes dos clientes
    FOREACH t IN ARRAY ARRAY['identity_credentials', 'identity_mfa_factors', 'identity_mfa_recovery_codes', 'identity_sessions',
                             'identity_auth_challenges', 'identity_email_tokens', 'identity_link_challenges', 'user_credentials',
                             'user_sessions', 'identity_invitations'] LOOP
        IF to_regclass('public.' || t) IS NOT NULL AND has_any_column_privilege('nekkora_admin_owner', 'public.' || t, 'SELECT') THEN
            RAISE EXCEPTION '087: nekkora_admin_owner nao pode ler %', t;
        END IF;
    END LOOP;
    -- nem escreve nas tabelas dos clientes
    FOREACH t IN ARRAY ARRAY['identities', 'identity_users', 'users', 'organizations', 'organization_memberships', 'client_memberships',
                             'organization_role_assignments', 'roles'] LOOP
        IF has_any_column_privilege('nekkora_admin_owner', 'public.' || t, 'INSERT') OR has_any_column_privilege('nekkora_admin_owner', 'public.' || t, 'UPDATE')
           OR has_table_privilege('nekkora_admin_owner', 'public.' || t, 'DELETE') THEN
            RAISE EXCEPTION '087: nekkora_admin_owner nao pode escrever em %', t;
        END IF;
    END LOOP;
    -- e nao le o hash de senha nem colunas fora da lista
    IF has_column_privilege('nekkora_admin_owner', 'public.users', 'email', 'SELECT') THEN
        RAISE EXCEPTION '087: leitura de coluna fora da lista em users';
    END IF;
END;
$$;

COMMIT;
