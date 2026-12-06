-- Nekkora Platform - RECUPERACAO DE SENHA DE CLIENTE INICIADA PELO SUPORTE no Nekkora Admin (NEKKORA-ADMIN-003, migration ADM-D1).
-- Pedido de 06/12/2026 e proposta admin-001/PROPOSTA.md, secao 9.1. Decisao D9 aprovada em 06/12: (1) as sessoes do cliente sao
-- encerradas so quando ele CONFIRMA a senha nova (iniciar nao interrompe o acesso; revogacao imediata, se um dia existir, sera acao
-- separada e explicita); (2) chave PROPRIA para o fluxo iniciado pelo suporte, desligada por padrao, que funciona com o "esqueci a
-- senha" publico desligado sem habilitar pedidos publicos.
--
-- CANDIDATA ate a aprovacao do PR. Depende da 086 (ADMIN-001, PR #128) e da 087 (ADMIN-002, PR #129), ainda nao mescladas. NUMERO
-- PROVISORIO 088, conferido em 06/12 contra todas as branches remotas (a maior era a 087; 082 a 085 seguem reservadas pela
-- CATALOGO-SALDO-001). Se a numeracao mudar no merge, renumerar sem mudar o conteudo (D10).
--
-- *** ELEVACAO: cria uma funcao SECURITY DEFINER do dono de IDENTIDADE (nekkora_identity_owner, sem membros) e da a ele INSERT por
-- *** coluna em identity_email_tokens. Exige a janela de SUPERUSER do migrador (db/bootstrap/aplicar_como_migrador.sh), como a 020.
-- *** AUTORIZADA SO EM LABORATORIO; nao esta em elevacao.txt.
--
-- COMO FUNCIONA (o administrador nunca ve nem define a senha; nunca ve o token nem o link):
--   * admin_password_recovery_start (dono nekkora_admin_owner; EXECUTE so da Platform): sessao COMPLETA desta instancia e ambiente,
--     permissao admin.access.password, CONFIRMACAO RECENTE (5 min, a mesma da troca de senha do administrador), chamado e
--     justificativa (10 a 500). CHAMADO (decisao da titular em 06/12): opcional; em branco, o banco gera SUP-<n> pela sequencia
--     admin_support_ticket_seq, unica para as acoes do suporte, SO depois de todas as conferencias e recusas (cancelado ou recusado
--     nao gasta numero; a repeticao da mesma operacao devolve o chamado ja gravado). Informado, vale o texto (2 a 64), exceto o
--     formato SUP-<numero>, reservado a sequencia. Chama a funcao de identidade abaixo e grava admin_events 'recuperacao_senha_iniciada' com
--     administrador, sessao, ambiente, instancia, chamado, justificativa, usuario e operacao.
--   * identity_password_recovery_by_support (dono nekkora_identity_owner; EXECUTE SO do dono administrativo): sob o lock da
--     identidade, exige ACTIVE com e-mail verificado; revoga os tokens de recuperacao vivos (publicos ou do suporte); grava o novo
--     (so o HASH; proposito 2, o mesmo da recuperacao publica, para que a confirmacao seja a mesma rota e a mesma funcao 020);
--     evento de identidade 24. NAO encerra sessoes, NAO troca senha, NAO mexe no MFA: tudo isso so na confirmacao (020).
--   * destino: SO o e-mail da identidade, lido dentro da funcao; nao e parametro. O token bruto existe so na API, ate o e-mail.
--   * IDEMPOTENCIA: o aplicativo manda um identificador de operacao por pedido; repetir a MESMA operacao (falha de rede) devolve o
--     mesmo registro sem emitir outro token nem outro e-mail (indice unico; a sessao do administrador e travada pela conferencia,
--     entao repeticoes concorrentes da mesma sessao sao serializadas). A operacao usada para outra pessoa e recusada (22023).
--   * recusas sem efeito e sem registro: identidade inexistente, pendente, suspensa, encerrada ou sem e-mail verificado.
--
-- REVERSAO (manual, com a mesma elevacao):
--   BEGIN;
--   DROP FUNCTION public.admin_password_recovery_start(text, text, uuid, uuid, text, text, text, integer, uuid),
--                 public.identity_password_recovery_by_support(uuid, text, integer, uuid);
--   REVOKE INSERT (purpose, identity_id, target_email, token_hash, expires_at) ON public.identity_email_tokens FROM nekkora_identity_owner;
--   DROP INDEX public.ux_admin_events_recuperacao_senha;
--   DROP SEQUENCE public.admin_support_ticket_seq;
--   (as restricoes de event_type voltam as listas da 087 e da 037 so se nao houver evento 'recuperacao_senha_iniciada' nem 24)
--   COMMIT;

BEGIN;

-- === 1. Pre-condicao ===
DO $$
BEGIN
    IF to_regprocedure('public.admin_users_search(text, text, text, integer, integer, smallint, uuid, smallint)') IS NULL
       OR to_regprocedure('public.identity_password_reset(text, text)') IS NULL THEN
        RAISE EXCEPTION '088 exige a 087 e a 020 aplicadas';
    END IF;
    IF to_regprocedure('public.admin_password_recovery_start(text, text, uuid, uuid, text, text, text, integer, uuid)') IS NOT NULL THEN
        RAISE EXCEPTION '088: admin_password_recovery_start ja existe';
    END IF;
    IF (SELECT pg_get_constraintdef(oid) FROM pg_constraint WHERE conname = 'identity_events_event_type_check')
       <> 'CHECK (((event_type >= 1) AND (event_type <= 23)))' THEN
        RAISE EXCEPTION '088: identity_events_event_type_check diferente do esperado (1 a 23)';
    END IF;
END;
$$;

-- === 2. Eventos ===
ALTER TABLE public.identity_events DROP CONSTRAINT identity_events_event_type_check;
ALTER TABLE public.identity_events ADD CONSTRAINT identity_events_event_type_check CHECK (event_type BETWEEN 1 AND 24);
COMMENT ON COLUMN public.identity_events.event_type IS '1=SIGNUP_REQUESTED, 2=SIGNUP_CONFIRMED, 3=MFA_ENROLLED, 4=MFA_VERIFIED, '
    '5=RECOVERY_CODE_USED, 6=ORG_CREATED, 7=ORG_SESSION_ISSUED, 8=ORG_SESSION_DENIED, 9=IDENTITY_LINKED, 10=LOGOUT, 11=MFA_REPLACED, '
    '12=PASSWORD_CHANGED, 13=STEP_UP, 14=ORG_STEP_UP, 15=RECOVERY_CODES_REGENERATED, 16=PASSWORD_RECOVERY_REQUESTED, 17=PASSWORD_RESET, '
    '18=LOGIN_WITHOUT_SECOND_FACTOR, 19=PASSWORD_RECONFIRMED, 20=MFA_ACTIVATED, 21=DESKTOP_LOGIN_AUTHORIZED, 22=DESKTOP_SESSION_ISSUED, '
    '23=DESKTOP_SESSION_REVOKED, 24=PASSWORD_RECOVERY_BY_SUPPORT';

ALTER TABLE public.admin_events DROP CONSTRAINT admin_events_event_type_check;
ALTER TABLE public.admin_events ADD CONSTRAINT admin_events_event_type_check CHECK (event_type IN (
    'provisionado', 'permissoes_alteradas', 'desativado', 'ativacao_reemitida', 'acesso_redefinido',
    'ativacao_iniciada', 'ativacao_recusada', 'senha_definida', 'mfa_cadastrado', 'ativacao_concluida',
    'login_senha_aceita', 'login_senha_recusada', 'login_concluido', 'mfa_recusado', 'codigo_de_recuperacao_usado',
    'confirmacao_recente', 'sessao_encerrada', 'sessao_expirada', 'senha_trocada', 'fator_trocado',
    'acesso_recusado', 'usuario_consultado', 'recuperacao_senha_iniciada'));
ALTER TABLE public.admin_events ADD CONSTRAINT admin_events_recuperacao_senha_check CHECK (
    event_type <> 'recuperacao_senha_iniciada'
    OR (source = 'api' AND admin_id IS NOT NULL AND session_id IS NOT NULL AND environment IS NOT NULL
        AND ticket IS NOT NULL AND length(btrim(ticket)) <= 64 AND reason IS NOT NULL AND length(btrim(reason)) <= 500
        AND (detail ->> 'usuario') ~ '^[0-9a-f]{8}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{12}$'
        AND (detail ->> 'operacao') ~ '^[0-9a-f]{8}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{12}$'
        AND detail - 'usuario' - 'operacao' = '{}'::jsonb));
-- um pedido = uma operacao do administrador: repetir a mesma requisicao nao emite outro token nem outro e-mail
CREATE UNIQUE INDEX ux_admin_events_recuperacao_senha ON public.admin_events (admin_id, ((detail ->> 'operacao')))
    WHERE event_type = 'recuperacao_senha_iniciada';

-- chamados do suporte gerados pela API (SUP-<n>); so o dono administrativo usa, dentro das funcoes
CREATE SEQUENCE public.admin_support_ticket_seq AS BIGINT START 1 NO CYCLE;
ALTER SEQUENCE public.admin_support_ticket_seq OWNER TO nekkora_admin_owner;
REVOKE ALL ON SEQUENCE public.admin_support_ticket_seq FROM PUBLIC;

-- === 3. Dono de identidade: gravar o token (so as colunas do INSERT; a leitura e a atualizacao sao as da 017/020) ===
GRANT INSERT (purpose, identity_id, target_email, token_hash, expires_at) ON public.identity_email_tokens TO nekkora_identity_owner;

-- === 4. Funcoes ===

-- Emissao do token de recuperacao pelo suporte (dono de identidade). Recusa = {"ok": false, "motivo": ...}, sem efeito.
CREATE FUNCTION public.identity_password_recovery_by_support(p_identity UUID, p_token_hash TEXT, p_validity_seconds INTEGER,
                                                             p_correlation UUID)
RETURNS JSONB
LANGUAGE plpgsql SECURITY DEFINER SET search_path = pg_catalog, pg_temp AS $$
DECLARE
    v_status SMALLINT;
    v_email TEXT;
    v_verified TIMESTAMPTZ;
    v_t TIMESTAMPTZ;
    v_expira TIMESTAMPTZ;
BEGIN
    PERFORM public.identity_require_read_committed();
    IF p_identity IS NULL OR p_correlation IS NULL OR p_token_hash IS NULL OR p_token_hash !~ '^[0-9a-f]{64}$'
       OR p_validity_seconds IS NULL OR p_validity_seconds NOT BETWEEN 60 AND 3600 THEN
        RAISE EXCEPTION 'identidade: parametros da recuperacao pelo suporte invalidos' USING ERRCODE = '22023';
    END IF;
    -- locks: identidade -> tokens de recuperacao vivos (a mesma ordem da 020)
    SELECT i.status, i.email, i.email_verified_at INTO v_status, v_email, v_verified
      FROM public.identities i WHERE i.identity_id = p_identity FOR UPDATE;
    IF NOT FOUND THEN
        RETURN jsonb_build_object('ok', false, 'motivo', 'inexistente');
    END IF;
    IF v_status <> 2 THEN
        RETURN jsonb_build_object('ok', false, 'motivo', CASE v_status WHEN 1 THEN 'pendente' WHEN 3 THEN 'suspensa' WHEN 4 THEN 'encerrada'
                                                                       ELSE 'indisponivel' END);
    END IF;
    IF v_verified IS NULL OR v_email IS NULL THEN
        RETURN jsonb_build_object('ok', false, 'motivo', 'email_nao_verificado');
    END IF;
    -- sem credencial de senha a confirmacao (020) recusaria sempre: nao envia um link que nao pode funcionar. So a existencia da
    -- linha (sem lock, sem ler o hash): a ordem de locks da 020 continua a mesma
    IF NOT EXISTS (SELECT 1 FROM public.identity_credentials c WHERE c.identity_id = p_identity) THEN
        RETURN jsonb_build_object('ok', false, 'motivo', 'sem_senha');
    END IF;
    PERFORM 1 FROM public.identity_email_tokens t
     WHERE t.identity_id = p_identity AND t.purpose = 2 AND t.consumed_at IS NULL AND t.revoked_at IS NULL FOR UPDATE;
    v_t := pg_catalog.clock_timestamp();
    v_expira := v_t + make_interval(secs => p_validity_seconds);
    UPDATE public.identity_email_tokens SET revoked_at = greatest(v_t, created_at)
     WHERE identity_id = p_identity AND purpose = 2 AND consumed_at IS NULL AND revoked_at IS NULL;
    INSERT INTO public.identity_email_tokens (purpose, identity_id, target_email, token_hash, expires_at)
    VALUES (2, p_identity, v_email, p_token_hash, v_expira);
    INSERT INTO public.identity_events (identity_id, event_type, correlation_id) VALUES (p_identity, 24, p_correlation);
    RETURN jsonb_build_object('ok', true, 'email', v_email, 'expiresAt', v_expira);
END;
$$;

-- Pedido do administrador (dono administrativo). {"sessao": false} = sessao invalida (sem erro, para nao desfazer o registro de
-- expiracao); {"confirmacao": false} = falta confirmacao recente; {"recusa": motivo} = identidade sem condicao (nada emitido);
-- {"novo": true|false, "evento", "chamado", "email" (so quando novo, para a API montar o e-mail), "expiresAt"}. 42501 sem permissao;
-- 22023 parametro invalido ou operacao ja usada para outra pessoa.
CREATE FUNCTION public.admin_password_recovery_start(p_token_hash TEXT, p_environment TEXT, p_identity UUID, p_operation UUID,
                                                     p_ticket TEXT, p_reason TEXT, p_recovery_hash TEXT, p_validity_seconds INTEGER,
                                                     p_correlation UUID)
RETURNS JSONB
LANGUAGE plpgsql SECURITY DEFINER SET search_path = pg_catalog, pg_temp AS $$
DECLARE
    s public.admin_sessions;
    v_ticket TEXT := btrim(coalesce(p_ticket, ''));
    v_reason TEXT := btrim(coalesce(p_reason, ''));
    v_prev public.admin_events;
    v JSONB;
    v_event BIGINT;
BEGIN
    IF p_identity IS NULL OR p_operation IS NULL OR (v_ticket <> '' AND length(v_ticket) NOT BETWEEN 2 AND 64)
       OR v_ticket ~* '^SUP-[0-9]+$' OR length(v_reason) NOT BETWEEN 10 AND 500
       OR v_ticket ~ '[[:cntrl:]]' OR v_reason ~ '[\x01-\x08\x0b\x0c\x0e-\x1f\x7f]' THEN
        RAISE EXCEPTION 'admin: parametros da recuperacao invalidos' USING ERRCODE = '22023';
    END IF;
    s := public.admin_session_require(p_token_hash, p_environment, ARRAY[3]::smallint[], false);
    IF s.session_id IS NULL THEN
        RETURN jsonb_build_object('sessao', false);
    END IF;
    IF NOT public.admin_permission_held(s.admin_id, 'admin.access.password') THEN
        RAISE EXCEPTION 'admin: sem permissao' USING ERRCODE = '42501';
    END IF;
    -- repeticao da mesma operacao: o mesmo registro, nada novo (nem token, nem e-mail), mesmo que a confirmacao recente ja tenha vencido
    SELECT * INTO v_prev FROM public.admin_events e
     WHERE e.event_type = 'recuperacao_senha_iniciada' AND e.admin_id = s.admin_id AND e.detail ->> 'operacao' = p_operation::text;
    IF FOUND THEN
        IF v_prev.detail ->> 'usuario' <> p_identity::text THEN
            RAISE EXCEPTION 'admin: operacao ja usada para outro usuario' USING ERRCODE = '22023';
        END IF;
        RETURN jsonb_build_object('sessao', true, 'novo', false, 'evento', v_prev.event_id, 'registradoEm', v_prev.occurred_at,
                                  'chamado', v_prev.ticket);
    END IF;
    IF s.step_up_at IS NULL OR clock_timestamp() >= s.step_up_at + interval '5 minutes' THEN
        RETURN jsonb_build_object('sessao', true, 'confirmacao', false);
    END IF;
    v := public.identity_password_recovery_by_support(p_identity, p_recovery_hash, p_validity_seconds, p_correlation);
    IF NOT (v ->> 'ok')::boolean THEN
        RETURN jsonb_build_object('sessao', true, 'recusa', v ->> 'motivo');
    END IF;
    -- so aqui, com tudo conferido e o link emitido: chamado gerado (a recusa acima nao gasta numero)
    IF v_ticket = '' THEN
        v_ticket := 'SUP-' || nextval('public.admin_support_ticket_seq');
    END IF;
    v_event := public.admin_event('recuperacao_senha_iniciada', 'api', s.admin_id, s.session_id, p_environment,
                                  jsonb_build_object('usuario', p_identity::text, 'operacao', p_operation::text),
                                  NULL, NULL, v_ticket, v_reason);
    RETURN jsonb_build_object('sessao', true, 'novo', true, 'evento', v_event, 'registradoEm', clock_timestamp(), 'chamado', v_ticket,
                              'email', v ->> 'email', 'expiresAt', v -> 'expiresAt');
END;
$$;

-- === 5. Donos e privilegios ===
ALTER FUNCTION public.identity_password_recovery_by_support(uuid, text, integer, uuid) OWNER TO nekkora_identity_owner;
REVOKE ALL ON FUNCTION public.identity_password_recovery_by_support(uuid, text, integer, uuid) FROM PUBLIC;
GRANT EXECUTE ON FUNCTION public.identity_password_recovery_by_support(uuid, text, integer, uuid) TO nekkora_admin_owner;
ALTER FUNCTION public.admin_password_recovery_start(text, text, uuid, uuid, text, text, text, integer, uuid) OWNER TO nekkora_admin_owner;
REVOKE ALL ON FUNCTION public.admin_password_recovery_start(text, text, uuid, uuid, text, text, text, integer, uuid) FROM PUBLIC;
GRANT EXECUTE ON FUNCTION public.admin_password_recovery_start(text, text, uuid, uuid, text, text, text, integer, uuid) TO nekkora_platform;
COMMENT ON FUNCTION public.admin_password_recovery_start(text, text, uuid, uuid, text, text, text, integer, uuid) IS
    'ADMIN-003: recuperacao de senha de cliente iniciada pelo suporte; permissao admin.access.password, confirmacao recente, chamado '
    '(em branco: SUP-<n> gerado), '
    'justificativa; idempotente por operacao; sessoes do cliente so encerradas na confirmacao (D9)';

-- === 6. Invariantes ===
DO $$
DECLARE
    f OID := 'public.identity_password_recovery_by_support(uuid, text, integer, uuid)'::regprocedure;
    a OID := 'public.admin_password_recovery_start(text, text, uuid, uuid, text, text, text, integer, uuid)'::regprocedure;
    t TEXT;
BEGIN
    IF has_function_privilege('nekkora_platform', f, 'EXECUTE') OR has_function_privilege('public', f, 'EXECUTE')
       OR NOT has_function_privilege('nekkora_admin_owner', f, 'EXECUTE') THEN
        RAISE EXCEPTION '088: a emissao pelo suporte so pode ser executada pelo dono administrativo';
    END IF;
    IF NOT has_function_privilege('nekkora_platform', a, 'EXECUTE') OR has_function_privilege('public', a, 'EXECUTE') THEN
        RAISE EXCEPTION '088: privilegio de execucao indevido em admin_password_recovery_start';
    END IF;
    IF has_sequence_privilege('nekkora_platform', 'public.admin_support_ticket_seq', 'USAGE,SELECT,UPDATE')
       OR has_sequence_privilege('public', 'public.admin_support_ticket_seq', 'USAGE,SELECT,UPDATE') THEN
        RAISE EXCEPTION '088: a sequencia de chamados e so do dono administrativo';
    END IF;
    IF (SELECT count(*) FROM pg_proc WHERE oid IN (f, a) AND prosecdef AND proconfig @> ARRAY['search_path=pg_catalog, pg_temp']) <> 2 THEN
        RAISE EXCEPTION '088: funcoes fora do padrao';
    END IF;
    -- o dono administrativo continua sem ler nem escrever credenciais, segredos, codigos, tokens e sessoes dos clientes
    FOREACH t IN ARRAY ARRAY['identity_credentials', 'identity_mfa_factors', 'identity_mfa_recovery_codes', 'identity_sessions',
                             'identity_auth_challenges', 'identity_email_tokens', 'identity_link_challenges', 'user_credentials',
                             'user_sessions'] LOOP
        IF to_regclass('public.' || t) IS NOT NULL AND (has_any_column_privilege('nekkora_admin_owner', 'public.' || t, 'SELECT')
           OR has_any_column_privilege('nekkora_admin_owner', 'public.' || t, 'INSERT')
           OR has_any_column_privilege('nekkora_admin_owner', 'public.' || t, 'UPDATE')) THEN
            RAISE EXCEPTION '088: nekkora_admin_owner nao pode acessar %', t;
        END IF;
    END LOOP;
    -- o dono de identidade continua sem ler o hash nem trocar senha fora das funcoes da 017/020
    IF has_column_privilege('nekkora_identity_owner', 'public.identity_email_tokens', 'target_email', 'SELECT') THEN
        RAISE EXCEPTION '088: leitura de coluna fora da lista em identity_email_tokens';
    END IF;
END;
$$;

COMMIT;
