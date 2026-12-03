-- Nekkora Platform - Catalogo comercial (CATALOGO-SALDO-001, entrega E1).
-- Contrato: docs/catalogo-saldo-001/CONTRATO.md. Procedimento: ops/catalogo/catalogo.sh.
--
-- CANDIDATA ate a aprovacao do PR. Vem depois da 078 (AGENDAMENTO-001). Numero 079 conferido em 02/12/2026 contra a dev (078) e
-- os branches remotos; se outra 079 entrar antes, esta e renumerada.
--
-- O QUE FAZ
--   1. catalog_offers: a identidade da oferta (codigo estavel e tipo). O tipo nao muda: CONTRATACAO (preco fixo, por exemplo o
--      Monitor) ou ORCAMENTO (sob orcamento, por exemplo o AI Piloto; a pessoa solicita uma demanda, 080).
--   2. catalog_offer_versions: o conteudo de cada versao, IMUTAVEL: titulo, resumo, descricao, o que inclui, requisitos, preco
--      (centavos BRL) ou "sob orcamento", unidade do preco, custos adicionais DISCRIMINADOS (so texto) e a situacao da versao
--      (PUBLICADA ou RETIRADA). Alterar uma oferta = versao nova; retirar = versao nova RETIRADA; a vigente e a de maior numero.
--      Quem autorizou, o chamado e o motivo de cada versao ficam na versao (a aplicacao nao os mostra ao cliente).
--
-- D8 = B (decisao da titular, 02/12): publicar, alterar e retirar ofertas e um PROCEDIMENTO DO MIGRADOR (catalogo.sh), auditavel,
-- com quem autorizou, chamado e motivo. A Platform so LE. Nenhuma tela de operador comercial nesta entrega.
--
-- O QUE NAO FAZ: nao cria nenhuma oferta (o conteudo comercial entra pelo procedimento, nao pela migration); nao guarda cobranca,
-- contratacao, pagamento, saldo nem momento de cobranca (E2/E3, ainda nao autorizadas); nao concede licenca; nao torna nenhuma
-- oferta "contratavel": nesta entrega a contratacao nao existe, e a Platform nunca oferece o botao de contratar.
--
-- DADOS EXISTENTES: nenhuma linha existente e alterada.
--
-- REVERSAO (manual, so enquanto nenhuma demanda referenciar uma oferta; a 080 tem de ser revertida antes):
--   BEGIN;
--   DROP TABLE public.catalog_offer_versions, public.catalog_offers;
--   DROP FUNCTION public.catalog_offer_on_insert(), public.catalog_offer_version_on_insert();
--   COMMIT;
--
-- SEM ELEVACAO: tabelas novas do proprio migrador, gatilhos SECURITY INVOKER. Nenhum papel novo, nenhuma funcao SECURITY DEFINER.
-- A Platform recebe so SELECT. As tabelas nao tem organization_id (o catalogo e o mesmo para todas as organizacoes) e nao tem RLS:
-- nao ha nada de organizacao nelas.

BEGIN;

-- === 1. Pre-condicoes ===
DO $$
BEGIN
    IF to_regclass('public.remote_schedules') IS NULL THEN
        RAISE EXCEPTION '079: a 078 nao foi aplicada';
    END IF;
    IF to_regclass('public.catalog_offers') IS NOT NULL THEN
        RAISE EXCEPTION '079: catalog_offers ja existe';
    END IF;
    IF EXISTS (SELECT 1 FROM pg_roles WHERE rolname = current_user AND (rolsuper OR rolbypassrls OR rolcreaterole)) THEN
        RAISE EXCEPTION '079 roda SEM elevacao: o papel % esta com SUPERUSER, BYPASSRLS ou CREATEROLE', current_user;
    END IF;
END;
$$;

-- === 2. Oferta ===
CREATE TABLE public.catalog_offers (
    offer_id      UUID PRIMARY KEY DEFAULT gen_random_uuid(),
    code          TEXT NOT NULL UNIQUE CHECK (code ~ '^[a-z][a-z0-9-]{2,40}$'),
    kind          SMALLINT NOT NULL CHECK (kind IN (1, 2)),
    created_at    TIMESTAMPTZ NOT NULL DEFAULT clock_timestamp(),
    UNIQUE (offer_id, kind)
);
COMMENT ON TABLE public.catalog_offers IS
    'Oferta do catalogo comercial (079). Identidade e tipo, imutaveis. O conteudo vigente e a versao de maior numero. So o '
    'procedimento do migrador (catalogo.sh) escreve; a Platform so le.';
COMMENT ON COLUMN public.catalog_offers.kind IS
    '1=CONTRACT (oferta de contratacao, preco fixo; nesta entrega a contratacao NAO existe), 2=QUOTE (sob orcamento: solicitar demanda)';

-- === 3. Versoes (imutaveis) ===
CREATE TABLE public.catalog_offer_versions (
    offer_id          UUID NOT NULL,
    version_number    INTEGER NOT NULL CHECK (version_number >= 1),
    kind              SMALLINT NOT NULL,
    state             SMALLINT NOT NULL CHECK (state IN (1, 2)),
    title             TEXT NOT NULL CHECK (char_length(title) BETWEEN 3 AND 80 AND title = btrim(title)),
    summary           TEXT NOT NULL CHECK (char_length(summary) BETWEEN 10 AND 280 AND summary = btrim(summary)),
    description       TEXT NOT NULL CHECK (char_length(description) BETWEEN 10 AND 4000 AND description = btrim(description)),
    includes          TEXT[] NOT NULL CHECK (cardinality(includes) BETWEEN 1 AND 20 AND array_position(includes, NULL) IS NULL),
    requirements      TEXT[] NOT NULL DEFAULT '{}' CHECK (cardinality(requirements) <= 20 AND array_position(requirements, NULL) IS NULL),
    additional_costs  TEXT[] NOT NULL DEFAULT '{}' CHECK (cardinality(additional_costs) <= 10 AND array_position(additional_costs, NULL) IS NULL),
    price_mode        SMALLINT NOT NULL CHECK (price_mode IN (1, 2, 3)),
    price_cents       BIGINT CHECK (price_cents > 0 AND price_cents <= 100000000000),
    currency          CHAR(3) NOT NULL DEFAULT 'BRL' CHECK (currency = 'BRL'),
    price_unit        TEXT CHECK (char_length(price_unit) BETWEEN 3 AND 60 AND price_unit = btrim(price_unit)),
    authorized_by     TEXT NOT NULL CHECK (char_length(btrim(authorized_by)) BETWEEN 3 AND 200),
    ticket            TEXT NOT NULL CHECK (char_length(btrim(ticket)) BETWEEN 3 AND 200),
    reason            TEXT NOT NULL CHECK (char_length(btrim(reason)) BETWEEN 10 AND 1000),
    created_at        TIMESTAMPTZ NOT NULL DEFAULT clock_timestamp(),
    PRIMARY KEY (offer_id, version_number),
    FOREIGN KEY (offer_id, kind) REFERENCES public.catalog_offers (offer_id, kind) ON DELETE RESTRICT,
    -- preco: fixo e "a partir de" sempre com valor e unidade; "sob orcamento" sem nenhum dos dois
    CHECK ((price_mode = 3) = (price_cents IS NULL)),
    CHECK ((price_mode = 3) = (price_unit IS NULL)),
    -- contratacao: so preco fixo; orcamento: "a partir de" ou "sob orcamento"
    CHECK ((kind = 1 AND price_mode = 1) OR (kind = 2 AND price_mode IN (2, 3)))
);
COMMENT ON TABLE public.catalog_offer_versions IS
    'Conteudo de cada versao de uma oferta (079), imutavel. A vigente e a de maior numero; state=2 (RETIRADA) esconde a oferta das '
    'solicitacoes novas e da listagem, sem mudar o que ja foi solicitado (a demanda guarda a versao). authorized_by/ticket/reason: '
    'trilha do procedimento (D8 = B), nunca mostrados ao cliente. additional_costs: so a descricao de cada custo adicional.';
COMMENT ON COLUMN public.catalog_offer_versions.state IS '1=PUBLISHED, 2=WITHDRAWN';
COMMENT ON COLUMN public.catalog_offer_versions.price_mode IS '1=FIXED (valor exato), 2=FROM ("a partir de"), 3=ON_QUOTE (sob orcamento, sem valor)';
COMMENT ON COLUMN public.catalog_offer_versions.price_cents IS 'Centavos de BRL (BIGINT); nunca ponto flutuante';

-- === 4. Regras ===
CREATE FUNCTION public.catalog_offer_on_insert() RETURNS TRIGGER
LANGUAGE plpgsql SET search_path = pg_catalog, pg_temp AS $$
BEGIN
    NEW.created_at := clock_timestamp();
    RETURN NEW;
END;
$$;
CREATE TRIGGER trg_catalog_offers_on_insert BEFORE INSERT ON public.catalog_offers
    FOR EACH ROW EXECUTE FUNCTION public.catalog_offer_on_insert();

CREATE FUNCTION public.catalog_offer_version_on_insert() RETURNS TRIGGER
LANGUAGE plpgsql SET search_path = pg_catalog, pg_temp AS $$
DECLARE
    v_last INTEGER;
    v_state SMALLINT;
    i TEXT;
BEGIN
    NEW.created_at := clock_timestamp();
    -- a oferta e travada: duas publicacoes concorrentes nao pegam o mesmo numero
    PERFORM 1 FROM public.catalog_offers o WHERE o.offer_id = NEW.offer_id FOR UPDATE;
    SELECT v.version_number, v.state INTO v_last, v_state FROM public.catalog_offer_versions v
     WHERE v.offer_id = NEW.offer_id ORDER BY v.version_number DESC LIMIT 1;
    IF NEW.version_number <> coalesce(v_last, 0) + 1 THEN
        RAISE EXCEPTION 'versao fora da sequencia (esperada %)', coalesce(v_last, 0) + 1 USING ERRCODE = '23514';
    END IF;
    IF v_last IS NULL AND NEW.state <> 1 THEN
        RAISE EXCEPTION 'a primeira versao e uma publicacao' USING ERRCODE = '23514';
    END IF;
    IF v_state = 2 AND NEW.state = 2 THEN
        RAISE EXCEPTION 'a oferta ja esta retirada' USING ERRCODE = '23514';
    END IF;
    FOREACH i IN ARRAY NEW.includes || NEW.requirements || NEW.additional_costs LOOP
        IF char_length(i) NOT BETWEEN 3 AND 200 OR i <> btrim(i) THEN
            RAISE EXCEPTION 'item de lista com 3 a 200 caracteres, sem espacos nas pontas' USING ERRCODE = '23514';
        END IF;
    END LOOP;
    RETURN NEW;
END;
$$;
CREATE TRIGGER trg_catalog_offer_versions_on_insert BEFORE INSERT ON public.catalog_offer_versions
    FOR EACH ROW EXECUTE FUNCTION public.catalog_offer_version_on_insert();

-- imutaveis: nada e alterado nem apagado (alterar e retirar = versao nova)
DO $$
DECLARE
    t TEXT;
BEGIN
    FOREACH t IN ARRAY ARRAY['catalog_offers', 'catalog_offer_versions'] LOOP
        EXECUTE format('CREATE TRIGGER trg_%s_prevent_update BEFORE UPDATE ON public.%I FOR EACH ROW EXECUTE FUNCTION public.prevent_update()', t, t);
        EXECUTE format('CREATE TRIGGER trg_%s_prevent_delete BEFORE DELETE ON public.%I FOR EACH ROW EXECUTE FUNCTION public.prevent_delete()', t, t);
        EXECUTE format('CREATE TRIGGER trg_%s_prevent_truncate BEFORE TRUNCATE ON public.%I FOR EACH STATEMENT EXECUTE FUNCTION public.prevent_truncate()', t, t);
        EXECUTE format('REVOKE ALL ON public.%I FROM PUBLIC', t);
    END LOOP;
END;
$$;

-- === 5. Privilegios: a Platform so le ===
REVOKE ALL ON FUNCTION public.catalog_offer_on_insert(), public.catalog_offer_version_on_insert() FROM PUBLIC;
GRANT SELECT ON public.catalog_offers TO nekkora_platform;
GRANT SELECT (offer_id, version_number, kind, state, title, summary, description, includes, requirements, additional_costs, price_mode,
              price_cents, currency, price_unit, created_at) ON public.catalog_offer_versions TO nekkora_platform;

-- === 6. Invariantes ===
DO $$
DECLARE
    r TEXT;
    t TEXT;
BEGIN
    FOREACH t IN ARRAY ARRAY['catalog_offers', 'catalog_offer_versions'] LOOP
        IF has_table_privilege('nekkora_platform', 'public.' || t, 'INSERT, UPDATE, DELETE, TRUNCATE') THEN
            RAISE EXCEPTION '079: a Platform escreve em %', t;
        END IF;
        FOREACH r IN ARRAY ARRAY['nekkora_portal', 'nekkora_provisioning', 'nekkora_ingestion'] LOOP
            CONTINUE WHEN to_regrole(r) IS NULL;
            IF has_table_privilege(r, 'public.' || t, 'SELECT, INSERT, UPDATE, DELETE') THEN
                RAISE EXCEPTION '079: o papel % alcanca %', r, t;
            END IF;
        END LOOP;
    END LOOP;
    -- a trilha do procedimento (quem autorizou, chamado, motivo) nao e lida pela Platform
    IF has_column_privilege('nekkora_platform', 'public.catalog_offer_versions', 'authorized_by', 'SELECT')
       OR has_column_privilege('nekkora_platform', 'public.catalog_offer_versions', 'ticket', 'SELECT')
       OR has_column_privilege('nekkora_platform', 'public.catalog_offer_versions', 'reason', 'SELECT') THEN
        RAISE EXCEPTION '079: a Platform le a trilha do procedimento';
    END IF;
    IF EXISTS (SELECT 1 FROM public.catalog_offers) THEN
        RAISE EXCEPTION '079: nasce sem ofertas';
    END IF;
END;
$$;

COMMIT;
