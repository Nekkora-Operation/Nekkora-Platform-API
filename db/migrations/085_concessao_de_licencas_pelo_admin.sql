-- Nekkora Platform - CONCESSAO MANUAL DE LICENCAS DE MONITORACAO pelo Nekkora Admin (NEKKORA-ADMIN-004, migration ADM-C1).
-- Pedido de 08/12/2026; proposta admin-004/PROPOSTA.md; decisoes da titular em 08/12:
--   D1 a licenca e a do modelo atual (061): UMA licenca = execucao e monitoracao de UMA automacao, depois de vinculada na Platform.
--      Nao ha tipo novo.
--   D2 de 1 a 20 licencas por operacao. Mais que isso: outra operacao, com confirmacao e registro proprios.
--   D3 validade a partir do instante da concessao (relogio do banco), de 1 a 12 meses inteiros. O FIM e calculado AQUI, no
--      calendario de Brasilia (America/Sao_Paulo): mesmo dia e hora, N meses depois; se o dia nao existe no mes final, o ultimo dia
--      desse mes (31/01 + 1 mes = 28/02, ou 29/02 em ano bissexto; 31/03 + 1 mes = 30/04). O fim e exclusivo ([inicio, fim)), como
--      em todos os periodos (061). A validade corre mesmo antes de a licenca ser vinculada a uma automacao.
--   D4 recusa organizacao inexistente, SUSPENSA (status 2), ENCERRADA (status 3) ou com BLOQUEIO NEKKORA vigente (075). Aceita a
--      que aguarda ativacao (nao ativa nada) e a do modelo ANTERIOR (as regras dela continuam: as licencas ficam registradas e
--      visiveis, mas so passam a ser exigidas quando o operador ligar o modelo por licenca). A organizacao INTERNA nao e recusada
--      por ser interna: valem as mesmas regras.
--   D5 ler exige admin.licenses.read; conceder exige tambem admin.licenses.write, confirmacao recente (5 min) e justificativa.
--
-- CANDIDATA ate a aprovacao do PR. Depende da 082-084 (ja na dev/main). NUMERO 085 conferido em 08/12 contra a dev (2925a99, a maior
-- era 084) e todas as branches remotas da API (nenhuma usa 085 ou mais).
--
-- *** ELEVACAO: cria funcoes SECURITY DEFINER do dono de LICENCAS (nekkora_licensing_owner) e do dono ADMINISTRATIVO
-- *** (nekkora_admin_owner), papeis sem membros. Exige a janela de SUPERUSER do migrador (db/bootstrap/aplicar_como_migrador.sh),
-- *** como a 063 e a 084. AUTORIZADA SO NO LABORATORIO DESTA MISSAO; nao esta em elevacao.txt.
--
-- COMO FUNCIONA
--   * license_admin_grants (nova, so inclusao): UMA linha por operacao do administrador (operacao, administrador, sessao, ambiente,
--     organizacao, quantidade, meses, inicio, fim, justificativa, chamado SUP-<n>). Unica por (administrador, operacao).
--   * organization_license_acts ganha admin_grant_id: o ato 1 (CONCEDIDA) e do operador da Platform (operator_user_id) OU de uma
--     operacao administrativa (admin_grant_id), nunca dos dois, nunca de nenhum. CADA licenca criada fica ligada a operacao.
--   * license_admin_grant (dono de licencas; EXECUTE so do dono administrativo): sob a mesma trava compartilhada do modelo da
--     organizacao que a concessao do operador usa (063), reconfere a organizacao, calcula o periodo e grava a operacao e as N
--     licencas, N periodos (kind 1) e N atos 1 NUMA SO TRANSACAO: ou todas, ou nenhuma. Nenhuma nasce vinculada.
--   * admin_license_grant (dono administrativo; EXECUTE so da Platform): sessao COMPLETA desta instancia e ambiente, as duas
--     permissoes, repeticao (antes da confirmacao recente, como na 084), confirmacao recente, elegibilidade, chamado SUP-<n> da
--     sequencia da 084 (SO depois de tudo conferido: recusa nao gasta numero), a concessao e o evento 'licencas_concedidas'.
--   * IDEMPOTENCIA: a mesma operacao com os MESMOS dados (organizacao, quantidade, meses, justificativa) devolve o resultado
--     gravado, sem conceder de novo; com dados diferentes, {"conflito": true}, sem efeito. A sessao do administrador e travada pela
--     conferencia e a operacao por trava propria: repeticoes concorrentes sao serializadas e a segunda ve a primeira.
--   * admin_license_grant_result: o resultado gravado de uma operacao do PROPRIO administrador (resposta perdida), sem criar nada.
--   * admin_license_organizations / admin_license_list: leitura para a tela (admin.licenses.read).
--   * O dono administrativo continua SEM acesso as tabelas de licenca (invariante da 082): le e grava so pelas funcoes do dono de
--     licencas. A Platform continua so lendo as tabelas de licenca; a concessao do operador (license_op_grant, 063) NAO muda.
--
-- REVERSAO (manual, com a mesma elevacao; so se nenhuma operacao administrativa tiver sido gravada):
--   BEGIN;
--   DROP FUNCTION public.admin_license_grant(text, text, uuid, uuid, integer, integer, text, text),
--                 public.admin_license_grant_result(text, text, uuid), public.admin_license_organizations(text, text, text),
--                 public.admin_license_list(text, text, uuid), public.license_admin_grant(uuid, uuid, text, uuid, uuid, integer, integer, text, text),
--                 public.license_admin_grant_find(uuid, uuid), public.license_admin_organization(uuid),
--                 public.license_admin_organizations(text), public.license_admin_licenses(uuid), public.license_admin_validity_end(timestamptz, integer);
--   ALTER TABLE public.organization_license_acts DROP CONSTRAINT organization_license_acts_who_085_check;
--   ALTER TABLE public.organization_license_acts ADD CONSTRAINT organization_license_acts_who_067_check CHECK ((act IN (4, 8)) = (operator_user_id IS NULL));
--   ALTER TABLE public.organization_license_acts DROP COLUMN admin_grant_id;
--   DROP TABLE public.license_admin_grants;
--   DROP INDEX public.ux_admin_events_licencas_concedidas;
--   (a restricao de event_type de admin_events volta a lista da 084 so se nao houver evento 'licencas_concedidas')
--   REVOKE SELECT (organization_id, name, status) ON public.organizations FROM nekkora_licensing_owner;
--   DROP POLICY licensing_owner_admin_read ON public.organizations;
--   REVOKE SELECT (organization_id, lifted_at) ON public.organization_nekkora_holds FROM nekkora_licensing_owner;
--   DROP POLICY licensing_owner_admin_read ON public.organization_nekkora_holds;
--   COMMIT;

BEGIN;

-- === 1. Pre-condicao ===
DO $$
BEGIN
    IF to_regprocedure('public.admin_password_recovery_start(text, text, uuid, uuid, text, text, text, integer, uuid)') IS NULL
       OR to_regprocedure('public.license_op_grant(uuid, uuid, integer, timestamptz, timestamptz, text)') IS NULL
       OR to_regprocedure('public.organization_held(uuid)') IS NULL
       OR to_regclass('public.admin_support_ticket_seq') IS NULL THEN
        RAISE EXCEPTION '085 exige a 063, a 075 e a 084 aplicadas';
    END IF;
    IF to_regclass('public.license_admin_grants') IS NOT NULL THEN
        RAISE EXCEPTION '085: license_admin_grants ja existe';
    END IF;
    IF (SELECT pg_get_constraintdef(oid) FROM pg_constraint
         WHERE conrelid = 'public.organization_license_acts'::regclass AND conname = 'organization_license_acts_who_067_check')
       IS DISTINCT FROM 'CHECK (((act = ANY (ARRAY[4, 8])) = (operator_user_id IS NULL)))' THEN
        RAISE EXCEPTION '085: organization_license_acts_who_067_check diferente do esperado';
    END IF;
    IF EXISTS (SELECT 1 FROM pg_roles WHERE rolname IN ('nekkora_licensing_owner', 'nekkora_admin_owner')
                  AND (rolsuper OR rolcreaterole OR rolcreatedb OR rolbypassrls OR rolreplication OR rolcanlogin))
       OR (SELECT count(*) FROM pg_roles WHERE rolname IN ('nekkora_licensing_owner', 'nekkora_admin_owner')) <> 2 THEN
        RAISE EXCEPTION '085: papeis nekkora_licensing_owner / nekkora_admin_owner ausentes ou com atributo indevido';
    END IF;
END;
$$;

-- === 2. Operacoes administrativas de concessao ===
CREATE TABLE public.license_admin_grants (
    grant_id         UUID PRIMARY KEY DEFAULT gen_random_uuid(),
    operation_id     UUID NOT NULL,
    admin_id         UUID NOT NULL REFERENCES public.admin_identities (admin_id) ON DELETE RESTRICT,
    session_id       UUID NOT NULL,
    environment      TEXT NOT NULL CHECK (environment IN ('desenvolvimento', 'producao')),
    organization_id  UUID NOT NULL REFERENCES public.organizations (organization_id) ON DELETE RESTRICT,
    quantity         SMALLINT NOT NULL CHECK (quantity BETWEEN 1 AND 20),
    months           SMALLINT NOT NULL CHECK (months BETWEEN 1 AND 12),
    starts_at        TIMESTAMPTZ NOT NULL,
    ends_at          TIMESTAMPTZ NOT NULL,
    justification    TEXT NOT NULL CHECK (length(btrim(justification)) BETWEEN 10 AND 500 AND justification = btrim(justification)),
    ticket           TEXT NOT NULL CHECK (ticket ~ '^SUP-[0-9]{1,18}$'),
    created_at       TIMESTAMPTZ NOT NULL DEFAULT clock_timestamp(),
    UNIQUE (admin_id, operation_id),
    UNIQUE (organization_id, grant_id),
    CHECK (ends_at > starts_at)
);
COMMENT ON TABLE public.license_admin_grants IS
    'Concessao manual de licencas pelo Nekkora Admin (085, ADMIN-004): uma linha por operacao do administrador; as licencas criadas '
    'apontam para ela pelo ato 1 (organization_license_acts.admin_grant_id). Manual, sem cobranca. So inclusao.';
CREATE TRIGGER trg_license_admin_grants_prevent_update BEFORE UPDATE ON public.license_admin_grants
    FOR EACH ROW EXECUTE FUNCTION public.prevent_update();
CREATE TRIGGER trg_license_admin_grants_prevent_delete BEFORE DELETE ON public.license_admin_grants
    FOR EACH ROW EXECUTE FUNCTION public.prevent_delete();
CREATE TRIGGER trg_license_admin_grants_prevent_truncate BEFORE TRUNCATE ON public.license_admin_grants
    FOR EACH STATEMENT EXECUTE FUNCTION public.prevent_truncate();
ALTER TABLE public.license_admin_grants ENABLE ROW LEVEL SECURITY;
ALTER TABLE public.license_admin_grants FORCE ROW LEVEL SECURITY;
CREATE POLICY licensing_owner ON public.license_admin_grants AS PERMISSIVE FOR ALL TO nekkora_licensing_owner USING (true) WITH CHECK (true);
REVOKE ALL ON public.license_admin_grants FROM PUBLIC;
GRANT SELECT, INSERT ON public.license_admin_grants TO nekkora_licensing_owner;

-- === 3. Cada licenca ligada a operacao que a originou ===
ALTER TABLE public.organization_license_acts ADD COLUMN admin_grant_id UUID;
ALTER TABLE public.organization_license_acts
    ADD CONSTRAINT organization_license_acts_admin_grant_fk FOREIGN KEY (organization_id, admin_grant_id)
        REFERENCES public.license_admin_grants (organization_id, grant_id) ON DELETE RESTRICT;
ALTER TABLE public.organization_license_acts DROP CONSTRAINT organization_license_acts_who_067_check;
-- quem fez: 4 e 8 sem operador; 1 do operador da Platform OU de uma operacao administrativa (exatamente um); os demais, do operador
ALTER TABLE public.organization_license_acts ADD CONSTRAINT organization_license_acts_who_085_check CHECK (
    CASE WHEN act IN (4, 8) THEN operator_user_id IS NULL AND admin_grant_id IS NULL
         WHEN act = 1 THEN (operator_user_id IS NULL) <> (admin_grant_id IS NULL)
         ELSE operator_user_id IS NOT NULL AND admin_grant_id IS NULL END);
CREATE INDEX ix_organization_license_acts_admin_grant ON public.organization_license_acts (admin_grant_id)
    WHERE admin_grant_id IS NOT NULL;
COMMENT ON COLUMN public.organization_license_acts.admin_grant_id IS
    'Ato 1 feito por uma operacao do Nekkora Admin (085): a concessao em license_admin_grants que criou a licenca. Exclusivo com operator_user_id.';

-- === 4. Leitura minima, por coluna, para o dono de licencas reconferir a organizacao ===
GRANT SELECT (organization_id, name, status) ON public.organizations TO nekkora_licensing_owner;
CREATE POLICY licensing_owner_admin_read ON public.organizations AS PERMISSIVE FOR SELECT TO nekkora_licensing_owner USING (true);
GRANT SELECT (organization_id, lifted_at) ON public.organization_nekkora_holds TO nekkora_licensing_owner;
CREATE POLICY licensing_owner_admin_read ON public.organization_nekkora_holds AS PERMISSIVE FOR SELECT TO nekkora_licensing_owner USING (true);

-- === 5. Eventos administrativos ===
ALTER TABLE public.admin_events DROP CONSTRAINT admin_events_event_type_check;
ALTER TABLE public.admin_events ADD CONSTRAINT admin_events_event_type_check CHECK (event_type IN (
    'provisionado', 'permissoes_alteradas', 'desativado', 'ativacao_reemitida', 'acesso_redefinido',
    'ativacao_iniciada', 'ativacao_recusada', 'senha_definida', 'mfa_cadastrado', 'ativacao_concluida',
    'login_senha_aceita', 'login_senha_recusada', 'login_concluido', 'mfa_recusado', 'codigo_de_recuperacao_usado',
    'confirmacao_recente', 'sessao_encerrada', 'sessao_expirada', 'senha_trocada', 'fator_trocado',
    'acesso_recusado', 'usuario_consultado', 'recuperacao_senha_iniciada', 'licencas_concedidas'));
ALTER TABLE public.admin_events ADD CONSTRAINT admin_events_licencas_concedidas_check CHECK (
    event_type <> 'licencas_concedidas'
    OR (source = 'api' AND admin_id IS NOT NULL AND session_id IS NOT NULL AND environment IS NOT NULL
        AND ticket ~ '^SUP-[0-9]{1,18}$' AND reason IS NOT NULL AND length(btrim(reason)) BETWEEN 10 AND 500
        AND (detail ->> 'organizacao') ~ '^[0-9a-f]{8}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{12}$'
        AND (detail ->> 'operacao') ~ '^[0-9a-f]{8}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{12}$'
        AND (detail ->> 'concessao') ~ '^[0-9a-f]{8}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{12}$'
        AND jsonb_typeof(detail -> 'quantidade') = 'number' AND jsonb_typeof(detail -> 'meses') = 'number'
        AND detail - 'organizacao' - 'operacao' - 'concessao' - 'quantidade' - 'meses' = '{}'::jsonb));
CREATE UNIQUE INDEX ux_admin_events_licencas_concedidas ON public.admin_events (admin_id, ((detail ->> 'operacao')))
    WHERE event_type = 'licencas_concedidas';

-- === 6. Funcoes do dono de licencas (EXECUTE so do dono administrativo) ===

-- Fim da validade: N meses de calendario em Brasilia, a partir do inicio (D3). Interna.
CREATE FUNCTION public.license_admin_validity_end(p_starts TIMESTAMPTZ, p_months INTEGER) RETURNS TIMESTAMPTZ
LANGUAGE sql STABLE SECURITY DEFINER SET search_path = pg_catalog, pg_temp AS $$
    SELECT ((p_starts AT TIME ZONE 'America/Sao_Paulo') + make_interval(months => p_months)) AT TIME ZONE 'America/Sao_Paulo';
$$;

-- Situacao de UMA organizacao para a concessao: {"existe": false} ou {existe, id, nome, situacao (1|2|3), bloqueada, modelo (1|2)}.
CREATE FUNCTION public.license_admin_organization(p_org UUID) RETURNS JSONB
LANGUAGE plpgsql STABLE SECURITY DEFINER SET search_path = pg_catalog, pg_temp AS $$
DECLARE
    o RECORD;
BEGIN
    SELECT g.organization_id, g.name, g.status INTO o FROM public.organizations g WHERE g.organization_id = p_org;
    IF NOT FOUND THEN
        RETURN jsonb_build_object('existe', false);
    END IF;
    RETURN jsonb_build_object('existe', true, 'id', o.organization_id, 'nome', o.name, 'situacao', o.status,
        'bloqueada', EXISTS (SELECT 1 FROM public.organization_nekkora_holds h WHERE h.organization_id = p_org AND h.lifted_at IS NULL),
        'modelo', coalesce((SELECT e.model FROM public.organization_license_enforcement e WHERE e.organization_id = p_org), 1));
END;
$$;

-- Resultado gravado de uma operacao (NULL se nao existe): a operacao e as licencas que ela criou, pelo numero.
CREATE FUNCTION public.license_admin_grant_find(p_admin UUID, p_operation UUID) RETURNS JSONB
LANGUAGE plpgsql STABLE SECURITY DEFINER SET search_path = pg_catalog, pg_temp AS $$
DECLARE
    g public.license_admin_grants;
BEGIN
    SELECT * INTO g FROM public.license_admin_grants x WHERE x.admin_id = p_admin AND x.operation_id = p_operation;
    IF NOT FOUND THEN
        RETURN NULL;
    END IF;
    RETURN jsonb_build_object(
        'concessao', g.grant_id, 'operacao', g.operation_id, 'organizacao', g.organization_id,
        'organizacaoNome', (SELECT o.name FROM public.organizations o WHERE o.organization_id = g.organization_id),
        'quantidade', g.quantity, 'meses', g.months, 'inicio', g.starts_at, 'fim', g.ends_at, 'justificativa', g.justification,
        'chamado', g.ticket, 'ambiente', g.environment, 'registradoEm', g.created_at,
        'licencas', (SELECT coalesce(jsonb_agg(jsonb_build_object('id', l.license_id, 'numero', l.license_number) ORDER BY l.license_number), '[]'::jsonb)
                       FROM public.organization_license_acts a
                       JOIN public.organization_licenses l ON l.organization_id = a.organization_id AND l.license_id = a.license_id
                      WHERE a.organization_id = g.organization_id AND a.admin_grant_id = g.grant_id AND a.act = 1));
END;
$$;

-- A concessao. Recusas de parametro: 22023. Organizacao que deixou de ser elegivel entre a conferencia e a gravacao: 55000 (nada
-- gravado). Sucesso: o mesmo formato de license_admin_grant_find.
CREATE FUNCTION public.license_admin_grant(p_admin UUID, p_session UUID, p_environment TEXT, p_operation UUID, p_org UUID,
                                           p_quantity INTEGER, p_months INTEGER, p_justification TEXT, p_ticket TEXT)
RETURNS JSONB
LANGUAGE plpgsql SECURITY DEFINER SET search_path = pg_catalog, pg_temp AS $$
DECLARE
    v_org JSONB;
    v_starts TIMESTAMPTZ;
    v_ends TIMESTAMPTZ;
    v_grant UUID;
    v_license UUID;
    v_period UUID;
BEGIN
    IF p_admin IS NULL OR p_session IS NULL OR p_operation IS NULL OR p_org IS NULL OR p_environment IS NULL
       OR p_quantity IS NULL OR p_quantity NOT BETWEEN 1 AND 20 OR p_months IS NULL OR p_months NOT BETWEEN 1 AND 12
       OR p_justification IS NULL OR length(btrim(p_justification)) NOT BETWEEN 10 AND 500
       OR p_ticket IS NULL OR p_ticket !~ '^SUP-[0-9]{1,18}$' THEN
        RAISE EXCEPTION 'licenca admin: parametros invalidos' USING ERRCODE = '22023';
    END IF;
    -- a mesma trava compartilhada da concessao do operador (063): ligar/desligar o modelo (exclusiva) nao corre junto
    PERFORM pg_catalog.pg_advisory_xact_lock_shared(pg_catalog.hashtextextended('organization_license_model:' || p_org::text, 0));
    v_org := public.license_admin_organization(p_org);
    IF NOT (v_org ->> 'existe')::boolean OR (v_org ->> 'situacao')::int <> 1 OR (v_org ->> 'bloqueada')::boolean THEN
        RAISE EXCEPTION 'licenca admin: organizacao inelegivel' USING ERRCODE = '55000';
    END IF;
    v_starts := clock_timestamp();
    v_ends := public.license_admin_validity_end(v_starts, p_months);
    INSERT INTO public.license_admin_grants AS g (operation_id, admin_id, session_id, environment, organization_id, quantity, months,
                                                  starts_at, ends_at, justification, ticket)
    VALUES (p_operation, p_admin, p_session, p_environment, p_org, p_quantity, p_months, v_starts, v_ends, btrim(p_justification), p_ticket)
    RETURNING g.grant_id INTO v_grant;
    FOR i IN 1..p_quantity LOOP
        INSERT INTO public.organization_licenses AS l (organization_id, license_number) VALUES (p_org, 1)
        RETURNING l.license_id INTO v_license;
        INSERT INTO public.organization_license_periods AS p (organization_id, license_id, period_number, kind, starts_at, ends_at)
        VALUES (p_org, v_license, 1, 1, v_starts, v_ends) RETURNING p.period_id INTO v_period;
        INSERT INTO public.organization_license_acts (organization_id, act, license_id, period_id, admin_grant_id, justification, detail)
        VALUES (p_org, 1, v_license, v_period, v_grant, btrim(p_justification),
                jsonb_build_object('origem', 'nekkora_admin', 'chamado', p_ticket, 'operacao', p_operation));
    END LOOP;
    RETURN public.license_admin_grant_find(p_admin, p_operation);
END;
$$;

-- Organizacoes para a tela (busca por parte do nome ou identificador exato; ate 50), com os totais de licencas.
CREATE FUNCTION public.license_admin_organizations(p_query TEXT) RETURNS JSONB
LANGUAGE plpgsql STABLE SECURITY DEFINER SET search_path = pg_catalog, pg_temp AS $$
DECLARE
    v_q TEXT := btrim(coalesce(p_query, ''));
    v_id UUID;
    v_now TIMESTAMPTZ := clock_timestamp();
    v_items JSONB;
BEGIN
    IF v_q ~ '^[0-9a-fA-F]{8}-[0-9a-fA-F]{4}-[0-9a-fA-F]{4}-[0-9a-fA-F]{4}-[0-9a-fA-F]{12}$' THEN
        v_id := v_q::uuid;
    END IF;
    SELECT coalesce(jsonb_agg(x.item ORDER BY x.nome, x.id), '[]'::jsonb) INTO v_items FROM (
        SELECT o.name AS nome, o.organization_id AS id, jsonb_build_object(
            'id', o.organization_id, 'nome', o.name, 'situacao', o.status,
            'bloqueada', EXISTS (SELECT 1 FROM public.organization_nekkora_holds h WHERE h.organization_id = o.organization_id AND h.lifted_at IS NULL),
            'modelo', coalesce((SELECT e.model FROM public.organization_license_enforcement e WHERE e.organization_id = o.organization_id), 1),
            'vigentes', (SELECT count(*) FROM public.organization_licenses l WHERE l.organization_id = o.organization_id AND l.ended_at IS NULL
                           AND EXISTS (SELECT 1 FROM public.organization_license_periods p WHERE p.organization_id = l.organization_id
                                          AND p.license_id = l.license_id AND p.starts_at <= v_now AND p.ends_at > v_now)),
            'total', (SELECT count(*) FROM public.organization_licenses l WHERE l.organization_id = o.organization_id)) AS item
          FROM public.organizations o
         WHERE (v_id IS NOT NULL AND o.organization_id = v_id)
            OR (v_id IS NULL AND (v_q = '' OR strpos(lower(o.name), lower(v_q)) > 0))
         ORDER BY o.name, o.organization_id
         LIMIT 50) x;
    RETURN jsonb_build_object('items', v_items);
END;
$$;

-- As licencas de uma organizacao (ate 500, pelo numero), com a mesma regra de situacao da Platform (LicenseReadController):
-- ended, active (periodo vigente agora), scheduled (so periodo futuro), expired. "vinculada": ha vinculo aberto a uma automacao.
-- "operacao": a operacao administrativa que a criou (ou nulo: concedida pelo operador da Platform).
CREATE FUNCTION public.license_admin_licenses(p_org UUID) RETURNS JSONB
LANGUAGE plpgsql STABLE SECURITY DEFINER SET search_path = pg_catalog, pg_temp AS $$
DECLARE
    v_now TIMESTAMPTZ := clock_timestamp();
    v_org JSONB := public.license_admin_organization(p_org);
    v_items JSONB;
    v_total BIGINT;
BEGIN
    IF NOT (v_org ->> 'existe')::boolean THEN
        RETURN jsonb_build_object('organizacao', v_org);
    END IF;
    SELECT count(*) INTO v_total FROM public.organization_licenses l WHERE l.organization_id = p_org;
    SELECT coalesce(jsonb_agg(x.item ORDER BY x.numero), '[]'::jsonb) INTO v_items FROM (
        SELECT l.license_number AS numero, jsonb_build_object(
            'id', l.license_id, 'numero', l.license_number,
            'situacao', CASE WHEN l.ended_at IS NOT NULL THEN 'ended'
                             WHEN EXISTS (SELECT 1 FROM public.organization_license_periods p WHERE p.organization_id = l.organization_id
                                             AND p.license_id = l.license_id AND p.starts_at <= v_now AND p.ends_at > v_now) THEN 'active'
                             WHEN (SELECT max(p.ends_at) FROM public.organization_license_periods p
                                    WHERE p.organization_id = l.organization_id AND p.license_id = l.license_id) > v_now THEN 'scheduled'
                             ELSE 'expired' END,
            'inicio', (SELECT min(p.starts_at) FROM public.organization_license_periods p WHERE p.organization_id = l.organization_id AND p.license_id = l.license_id),
            'fim', (SELECT max(p.ends_at) FROM public.organization_license_periods p WHERE p.organization_id = l.organization_id AND p.license_id = l.license_id),
            'vinculada', EXISTS (SELECT 1 FROM public.organization_license_assignments g
                                  WHERE g.organization_id = l.organization_id AND g.license_id = l.license_id AND g.released_at IS NULL),
            'operacao', (SELECT ag.operation_id FROM public.organization_license_acts a
                           JOIN public.license_admin_grants ag ON ag.organization_id = a.organization_id AND ag.grant_id = a.admin_grant_id
                          WHERE a.organization_id = l.organization_id AND a.license_id = l.license_id AND a.act = 1),
            'chamado', (SELECT ag.ticket FROM public.organization_license_acts a
                          JOIN public.license_admin_grants ag ON ag.organization_id = a.organization_id AND ag.grant_id = a.admin_grant_id
                         WHERE a.organization_id = l.organization_id AND a.license_id = l.license_id AND a.act = 1)) AS item
          FROM public.organization_licenses l
         WHERE l.organization_id = p_org
         ORDER BY l.license_number
         LIMIT 500) x;
    RETURN jsonb_build_object('organizacao', v_org, 'items', v_items, 'total', v_total, 'truncated', v_total > 500, 'em', v_now);
END;
$$;

-- === 7. Funcoes do dono administrativo (EXECUTE so da Platform) ===
-- Formato comum: {"sessao": false} = sessao invalida (sem erro, para nao desfazer o registro de expiracao); 42501 sem permissao;
-- 22023 parametro invalido.

CREATE FUNCTION public.admin_license_organizations(p_token_hash TEXT, p_environment TEXT, p_query TEXT) RETURNS JSONB
LANGUAGE plpgsql SECURITY DEFINER SET search_path = pg_catalog, pg_temp AS $$
DECLARE
    s public.admin_sessions;
BEGIN
    IF p_query IS NOT NULL AND length(p_query) > 100 THEN
        RAISE EXCEPTION 'admin: busca longa demais' USING ERRCODE = '22023';
    END IF;
    s := public.admin_session_require(p_token_hash, p_environment, ARRAY[3]::smallint[], false);
    IF s.session_id IS NULL THEN
        RETURN jsonb_build_object('sessao', false);
    END IF;
    IF NOT public.admin_permission_held(s.admin_id, 'admin.licenses.read') THEN
        RAISE EXCEPTION 'admin: sem permissao' USING ERRCODE = '42501';
    END IF;
    RETURN jsonb_build_object('sessao', true) || public.license_admin_organizations(p_query);
END;
$$;

CREATE FUNCTION public.admin_license_list(p_token_hash TEXT, p_environment TEXT, p_org UUID) RETURNS JSONB
LANGUAGE plpgsql SECURITY DEFINER SET search_path = pg_catalog, pg_temp AS $$
DECLARE
    s public.admin_sessions;
BEGIN
    IF p_org IS NULL THEN
        RAISE EXCEPTION 'admin: organizacao obrigatoria' USING ERRCODE = '22023';
    END IF;
    s := public.admin_session_require(p_token_hash, p_environment, ARRAY[3]::smallint[], false);
    IF s.session_id IS NULL THEN
        RETURN jsonb_build_object('sessao', false);
    END IF;
    IF NOT public.admin_permission_held(s.admin_id, 'admin.licenses.read') THEN
        RAISE EXCEPTION 'admin: sem permissao' USING ERRCODE = '42501';
    END IF;
    RETURN jsonb_build_object('sessao', true) || public.license_admin_licenses(p_org);
END;
$$;

-- A concessao. Respostas (alem das comuns): {"confirmacao": false} = falta confirmacao recente; {"recusa": "inexistente" |
-- "suspensa" | "encerrada" | "bloqueada"} = nada gravado; {"conflito": true} = a operacao ja foi usada com outros dados (nada
-- gravado); {"novo": true|false, "evento", "chamado", ...o resultado de license_admin_grant_find}. 55000 (de license_admin_grant):
-- a organizacao deixou de ser elegivel entre a conferencia e a gravacao (nada gravado).
CREATE FUNCTION public.admin_license_grant(p_token_hash TEXT, p_environment TEXT, p_org UUID, p_operation UUID, p_quantity INTEGER,
                                          p_months INTEGER, p_justification TEXT, p_ticket TEXT)
RETURNS JSONB
LANGUAGE plpgsql SECURITY DEFINER SET search_path = pg_catalog, pg_temp AS $$
DECLARE
    s public.admin_sessions;
    v_reason TEXT := btrim(coalesce(p_justification, ''));
    v_prev JSONB;
    v_org JSONB;
    v_ticket TEXT;
    v JSONB;
    v_event BIGINT;
BEGIN
    IF p_org IS NULL OR p_operation IS NULL OR p_ticket IS NOT NULL OR p_quantity IS NULL OR p_quantity NOT BETWEEN 1 AND 20
       OR p_months IS NULL OR p_months NOT BETWEEN 1 AND 12 OR length(v_reason) NOT BETWEEN 10 AND 500
       OR v_reason ~ '[\x01-\x08\x0b\x0c\x0e-\x1f\x7f]' THEN
        RAISE EXCEPTION 'admin: parametros da concessao invalidos' USING ERRCODE = '22023';
    END IF;
    s := public.admin_session_require(p_token_hash, p_environment, ARRAY[3]::smallint[], false);
    IF s.session_id IS NULL THEN
        RETURN jsonb_build_object('sessao', false);
    END IF;
    IF NOT (public.admin_permission_held(s.admin_id, 'admin.licenses.read')
            AND public.admin_permission_held(s.admin_id, 'admin.licenses.write')) THEN
        RAISE EXCEPTION 'admin: sem permissao' USING ERRCODE = '42501';
    END IF;
    -- a operacao e serializada (alem da sessao, ja travada): a segunda requisicao igual espera e ve o resultado da primeira
    PERFORM pg_catalog.pg_advisory_xact_lock(pg_catalog.hashtextextended('admin_license_grant:' || s.admin_id::text || ':' || p_operation::text, 0));
    -- repeticao da mesma operacao: o resultado gravado, nada novo, mesmo que a confirmacao recente ja tenha vencido
    v_prev := public.license_admin_grant_find(s.admin_id, p_operation);
    IF v_prev IS NOT NULL THEN
        IF v_prev ->> 'organizacao' <> p_org::text OR (v_prev ->> 'quantidade')::int <> p_quantity
           OR (v_prev ->> 'meses')::int <> p_months OR v_prev ->> 'justificativa' <> v_reason THEN
            RETURN jsonb_build_object('sessao', true, 'conflito', true);
        END IF;
        RETURN jsonb_build_object('sessao', true, 'novo', false,
                                  'evento', (SELECT e.event_id FROM public.admin_events e WHERE e.event_type = 'licencas_concedidas'
                                               AND e.admin_id = s.admin_id AND e.detail ->> 'operacao' = p_operation::text)) || v_prev;
    END IF;
    IF s.step_up_at IS NULL OR clock_timestamp() >= s.step_up_at + interval '5 minutes' THEN
        RETURN jsonb_build_object('sessao', true, 'confirmacao', false);
    END IF;
    v_org := public.license_admin_organization(p_org);
    IF NOT (v_org ->> 'existe')::boolean THEN
        RETURN jsonb_build_object('sessao', true, 'recusa', 'inexistente');
    ELSIF (v_org ->> 'situacao')::int = 2 THEN
        RETURN jsonb_build_object('sessao', true, 'recusa', 'suspensa');
    ELSIF (v_org ->> 'situacao')::int = 3 THEN
        RETURN jsonb_build_object('sessao', true, 'recusa', 'encerrada');
    ELSIF (v_org ->> 'situacao')::int <> 1 THEN
        RETURN jsonb_build_object('sessao', true, 'recusa', 'indisponivel');
    ELSIF (v_org ->> 'bloqueada')::boolean THEN
        RETURN jsonb_build_object('sessao', true, 'recusa', 'bloqueada');
    END IF;
    -- so aqui, com tudo conferido: chamado gerado (recusa acima nao gasta numero) e a concessao, que reconfere a organizacao sob a
    -- trava do modelo; se ela mudou nesse meio-tempo, 55000 desfaz tudo (a transacao inteira, inclusive este numero)
    v_ticket := 'SUP-' || nextval('public.admin_support_ticket_seq');
    v := public.license_admin_grant(s.admin_id, s.session_id, p_environment, p_operation, p_org, p_quantity, p_months, v_reason, v_ticket);
    v_event := public.admin_event('licencas_concedidas', 'api', s.admin_id, s.session_id, p_environment,
                                  jsonb_build_object('organizacao', p_org::text, 'operacao', p_operation::text, 'concessao', v ->> 'concessao',
                                                     'quantidade', p_quantity, 'meses', p_months),
                                  NULL, NULL, v_ticket, v_reason);
    RETURN jsonb_build_object('sessao', true, 'novo', true, 'evento', v_event) || v;
END;
$$;

-- Resultado de uma operacao do proprio administrador (resposta perdida). Nao cria nada. {"encontrado": false} se nao houve concessao.
CREATE FUNCTION public.admin_license_grant_result(p_token_hash TEXT, p_environment TEXT, p_operation UUID) RETURNS JSONB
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
    IF NOT (public.admin_permission_held(s.admin_id, 'admin.licenses.read')
            AND public.admin_permission_held(s.admin_id, 'admin.licenses.write')) THEN
        RAISE EXCEPTION 'admin: sem permissao' USING ERRCODE = '42501';
    END IF;
    v := public.license_admin_grant_find(s.admin_id, p_operation);
    IF v IS NULL THEN
        RETURN jsonb_build_object('sessao', true, 'encontrado', false);
    END IF;
    RETURN jsonb_build_object('sessao', true, 'encontrado', true,
                              'evento', (SELECT e.event_id FROM public.admin_events e WHERE e.event_type = 'licencas_concedidas'
                                           AND e.admin_id = s.admin_id AND e.detail ->> 'operacao' = p_operation::text)) || v;
END;
$$;

-- === 8. Donos e privilegios ===
DO $$
DECLARE
    f TEXT;
BEGIN
    FOREACH f IN ARRAY ARRAY['public.license_admin_validity_end(timestamptz, integer)', 'public.license_admin_organization(uuid)',
                             'public.license_admin_grant_find(uuid, uuid)',
                             'public.license_admin_grant(uuid, uuid, text, uuid, uuid, integer, integer, text, text)',
                             'public.license_admin_organizations(text)', 'public.license_admin_licenses(uuid)'] LOOP
        EXECUTE format('ALTER FUNCTION %s OWNER TO nekkora_licensing_owner', f);
        EXECUTE format('REVOKE ALL ON FUNCTION %s FROM PUBLIC', f);
        EXECUTE format('GRANT EXECUTE ON FUNCTION %s TO nekkora_admin_owner', f);
    END LOOP;
    FOREACH f IN ARRAY ARRAY['public.admin_license_organizations(text, text, text)', 'public.admin_license_list(text, text, uuid)',
                             'public.admin_license_grant(text, text, uuid, uuid, integer, integer, text, text)',
                             'public.admin_license_grant_result(text, text, uuid)'] LOOP
        EXECUTE format('ALTER FUNCTION %s OWNER TO nekkora_admin_owner', f);
        EXECUTE format('REVOKE ALL ON FUNCTION %s FROM PUBLIC', f);
        EXECUTE format('GRANT EXECUTE ON FUNCTION %s TO nekkora_platform', f);
    END LOOP;
END;
$$;
COMMENT ON FUNCTION public.admin_license_grant(text, text, uuid, uuid, integer, integer, text, text) IS
    'ADMIN-004: concessao manual de 1 a 20 licencas (execucao e monitoracao de uma automacao cada, depois de vinculadas na Platform) '
    'por 1 a 12 meses; admin.licenses.read + admin.licenses.write, confirmacao recente, justificativa, chamado SUP-<n> gerado; '
    'atomica e idempotente por operacao; sem cobranca, sem vinculo e sem ativacao automatica';

-- === 9. Invariantes ===
DO $$
DECLARE
    p RECORD;
    t TEXT;
BEGIN
    -- as funcoes novas: dono certo, SECURITY DEFINER, search_path fixo, sem EXECUTE publico; quem executa cada uma
    FOR p IN SELECT q.oid, q.proname, pg_get_userbyid(q.proowner) AS dono, q.prosecdef, q.proconfig FROM pg_proc q
              WHERE q.pronamespace = 'public'::regnamespace AND (q.proname LIKE 'license\_admin\_%' OR q.proname LIKE 'admin\_license\_%') LOOP
        IF NOT p.prosecdef OR NOT coalesce(p.proconfig @> ARRAY['search_path=pg_catalog, pg_temp'], false)
           OR has_function_privilege('public', p.oid, 'EXECUTE') THEN
            RAISE EXCEPTION '085: funcao % fora do padrao', p.proname;
        END IF;
        IF p.proname LIKE 'license\_admin\_%' AND (p.dono <> 'nekkora_licensing_owner'
           OR has_function_privilege('nekkora_platform', p.oid, 'EXECUTE') OR NOT has_function_privilege('nekkora_admin_owner', p.oid, 'EXECUTE')) THEN
            RAISE EXCEPTION '085: % deve ser do dono de licencas e executada so pelo dono administrativo', p.proname;
        END IF;
        IF p.proname LIKE 'admin\_license\_%' AND (p.dono <> 'nekkora_admin_owner' OR NOT has_function_privilege('nekkora_platform', p.oid, 'EXECUTE')) THEN
            RAISE EXCEPTION '085: % deve ser do dono administrativo e executada pela Platform', p.proname;
        END IF;
    END LOOP;
    IF (SELECT count(*) FROM pg_proc q WHERE q.pronamespace = 'public'::regnamespace
          AND (q.proname LIKE 'license\_admin\_%' OR q.proname LIKE 'admin\_license\_%')) <> 10 THEN
        RAISE EXCEPTION '085: quantidade de funcoes inesperada';
    END IF;
    -- o dono administrativo continua sem acesso direto as tabelas de licenca (082) e a operacao administrativa
    FOREACH t IN ARRAY ARRAY['organization_licenses', 'organization_license_periods', 'organization_license_assignments',
                             'organization_license_acts', 'organization_license_enforcement', 'license_admin_grants', 'license_operators'] LOOP
        IF has_any_column_privilege('nekkora_admin_owner', 'public.' || t, 'SELECT')
           OR has_any_column_privilege('nekkora_admin_owner', 'public.' || t, 'INSERT')
           OR has_any_column_privilege('nekkora_admin_owner', 'public.' || t, 'UPDATE') THEN
            RAISE EXCEPTION '085: nekkora_admin_owner nao pode acessar %', t;
        END IF;
    END LOOP;
    -- a Platform nao escreve licencas nem operacoes administrativas; so le as licencas (061)
    IF has_table_privilege('nekkora_platform', 'public.license_admin_grants', 'SELECT,INSERT,UPDATE,DELETE')
       OR has_table_privilege('nekkora_platform', 'public.organization_licenses', 'INSERT,UPDATE,DELETE')
       OR has_table_privilege('nekkora_platform', 'public.organization_license_periods', 'INSERT,UPDATE,DELETE') THEN
        RAISE EXCEPTION '085: privilegio indevido da Platform nas licencas';
    END IF;
    -- o dono de licencas le so as colunas necessarias das organizacoes e dos bloqueios, sem escrever nelas
    IF has_column_privilege('nekkora_licensing_owner', 'public.organizations', 'name', 'UPDATE')
       OR has_table_privilege('nekkora_licensing_owner', 'public.organizations', 'INSERT,UPDATE,DELETE')
       OR has_table_privilege('nekkora_licensing_owner', 'public.organization_nekkora_holds', 'INSERT,UPDATE,DELETE')
       OR has_table_privilege('nekkora_licensing_owner', 'public.admin_events', 'SELECT,INSERT,UPDATE,DELETE') THEN
        RAISE EXCEPTION '085: privilegio indevido do dono de licencas';
    END IF;
    -- fim de mes (D3): 31/01 + 1 mes = 28/02 (ou 29/02); 31/03 + 1 = 30/04; 15/01 + 12 = 15/01 do ano seguinte; hora preservada
    IF public.license_admin_validity_end('2027-01-31 10:00-03', 1) <> '2027-02-28 10:00-03'::timestamptz
       OR public.license_admin_validity_end('2028-01-31 10:00-03', 1) <> '2028-02-29 10:00-03'::timestamptz
       OR public.license_admin_validity_end('2027-03-31 23:30-03', 1) <> '2027-04-30 23:30-03'::timestamptz
       OR public.license_admin_validity_end('2027-01-15 08:00-03', 12) <> '2028-01-15 08:00-03'::timestamptz THEN
        RAISE EXCEPTION '085: calculo do fim da validade fora da regra';
    END IF;
END;
$$;

COMMIT;
