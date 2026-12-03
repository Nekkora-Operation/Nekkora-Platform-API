#!/usr/bin/env bash
# CATALOGO-SALDO-001 (E1) — procedimento administrativo do CATÁLOGO COMERCIAL e das DEMANDAS, do lado da Nekkora.
# Candidato: preparado e testado em laboratório; NÃO aplicado em produção (só na implantação aprovada). Exige as migrations 079–081.
#
#   catalogo.sh ofertas                                                     (versão vigente de cada oferta)
#   catalogo.sh publicar <oferta.json> <quem autorizou> <chamado> <motivo>  (oferta nova, ou versão nova da mesma oferta)
#   catalogo.sh retirar  <código> <quem autorizou> <chamado> <motivo>       (versão nova RETIRADA: some das solicitações novas)
#   catalogo.sh demandas [abertas|todas]                                    (de todas as organizações; padrão: abertas)
#   catalogo.sh ver      <demanda>                                          (texto completo e trilha)
#   catalogo.sh analisar <demanda> <quem autorizou> <chamado>               (RECEBIDA -> EM ANÁLISE)
#   catalogo.sh encerrar <demanda> <quem autorizou> <chamado> <nota para a organização>
#
# D8 = B (decisão da titular, 02/12/2026): publicar, alterar e retirar ofertas é ato do MIGRADOR COMUM (migrador_nekkora), sem
# elevação e sem tela. A Platform só lê. Cada versão guarda quem autorizou, chamado e motivo (a Platform não lê esses campos).
# A primeira instrução de cada transação é SET LOCAL ROLE migrador_nekkora: valem as políticas da 080 (leitura das demandas de
# todas as organizações, passar a EM ANÁLISE e ENCERRAR); a Platform nunca faz esses dois atos (o banco recusa).
#
# NADA AQUI COBRA, CREDITA, CONTRATA OU CONCEDE LICENÇA. A nota de encerramento é texto para a organização: não prometa preço,
# prazo ou condição que não tenham sido aprovados por fora.
#
# Laboratório: NEKKORA_PG_CONTAINER=<container do PostgreSQL>. Produção/homologação: o compose do host (como o operador.sh).
set -euo pipefail
falha() { echo "ERRO: $*" >&2; exit 1; }
LOGS="${NEKKORA_LOG_DIR:-/var/log/nekkora}/catalogo"
if [ -n "${NEKKORA_PG_CONTAINER:-}" ]; then
    adm() { docker exec -i "$NEKKORA_PG_CONTAINER" sh -c 'PGPASSWORD="$POSTGRES_PASSWORD" psql -X -q -At -F "|" -v ON_ERROR_STOP=1 -U "$POSTGRES_USER" -d nekkora "$@"' -- "$@"; }
    LOGS="${NEKKORA_LOG_DIR:-$HOME/.nekkora/catalogo-lab}"
else
    cd "${NEKKORA_HOST_DIR:-/opt/nekkora/host}"
    read -ra DC <<<"${NEKKORA_DC:-docker compose -f compose.producao.yml}"
    adm() { "${DC[@]}" exec -T postgres sh -c 'PGPASSWORD="$POSTGRES_PASSWORD" psql -X -q -At -F "|" -v ON_ERROR_STOP=1 -U "$POSTGRES_USER" -d nekkora "$@"' -- "$@"; }
fi
mig() {   # mig [-v nome=valor ...] < sql : como o migrador comum, numa transação
    { echo "BEGIN;"; echo "SET LOCAL ROLE migrador_nekkora;"; cat; echo "COMMIT;"; } | adm "$@"
}
UUID_RE='^[0-9a-f]{8}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{12}$'
texto() { local n="$1" v="$2" min="$3" max="$4"
          [ "${#v}" -ge "$min" ] && [ "${#v}" -le "$max" ] || falha "$n: de $min a $max caracteres"
          case "$v" in *$'\n'*) falha "$n: sem quebra de linha" ;; esac; }
registrar() { mkdir -p "$LOGS"; printf '%s\t%s\n' "$(date -u +%Y-%m-%dT%H:%M:%SZ)" "$*" >> "$LOGS/catalogo.log"; }

acao="${1:-}"; shift || true
case "$acao" in
ofertas)
    mig <<'SQL'
SELECT o.code, CASE o.kind WHEN 1 THEN 'CONTRATACAO' ELSE 'ORCAMENTO' END, v.version_number,
       CASE v.state WHEN 1 THEN 'PUBLICADA' ELSE 'RETIRADA' END, v.title,
       CASE v.price_mode WHEN 1 THEN 'fixo' WHEN 2 THEN 'a partir de' ELSE 'sob orcamento' END, coalesce(v.price_cents::text, '-'),
       coalesce(v.price_unit, '-'), v.created_at, v.ticket
  FROM public.catalog_offers o
  JOIN LATERAL (SELECT * FROM public.catalog_offer_versions x WHERE x.offer_id = o.offer_id ORDER BY x.version_number DESC LIMIT 1) v ON true
 ORDER BY o.code;
SQL
    ;;
publicar)
    [ $# -eq 4 ] || falha "uso: catalogo.sh publicar <oferta.json> <quem autorizou> <chamado> <motivo>"
    [ -f "$1" ] || falha "arquivo $1 não existe"
    texto "quem autorizou" "$2" 3 200; texto chamado "$3" 3 200; texto motivo "$4" 10 1000
    # o JSON vai como texto para o banco, que valida tudo (tipo, preço, listas); nada é interpretado pelo shell
    mig -v oferta="$(cat "$1")" -v quem="$2" -v chamado="$3" -v motivo="$4" <<'SQL'
SELECT set_config('cs.oferta', :'oferta', true), set_config('cs.quem', :'quem', true), set_config('cs.chamado', :'chamado', true),
       set_config('cs.motivo', :'motivo', true) \g /dev/null
DO $$
DECLARE
    j JSONB := current_setting('cs.oferta')::jsonb;
    v_code TEXT := j->>'code';
    v_kind SMALLINT := CASE j->>'kind' WHEN 'CONTRACT' THEN 1 WHEN 'QUOTE' THEN 2 END;
    v_id UUID;
    v_next INTEGER;
BEGIN
    IF v_kind IS NULL THEN RAISE EXCEPTION 'kind: CONTRACT ou QUOTE'; END IF;
    SELECT offer_id INTO v_id FROM public.catalog_offers WHERE code = v_code;
    IF v_id IS NULL THEN
        INSERT INTO public.catalog_offers (code, kind) VALUES (v_code, v_kind) RETURNING offer_id INTO v_id;
    ELSIF (SELECT kind FROM public.catalog_offers WHERE offer_id = v_id) <> v_kind THEN
        RAISE EXCEPTION 'o tipo de uma oferta nao muda (crie outra oferta)';
    END IF;
    SELECT coalesce(max(version_number), 0) + 1 INTO v_next FROM public.catalog_offer_versions WHERE offer_id = v_id;
    INSERT INTO public.catalog_offer_versions (offer_id, version_number, kind, state, title, summary, description, includes, requirements,
        additional_costs, price_mode, price_cents, price_unit, authorized_by, ticket, reason)
    VALUES (v_id, v_next, v_kind, 1, j->>'title', j->>'summary', j->>'description',
        ARRAY(SELECT jsonb_array_elements_text(j->'includes')), ARRAY(SELECT jsonb_array_elements_text(coalesce(j->'requirements', '[]'))),
        ARRAY(SELECT jsonb_array_elements_text(coalesce(j->'additionalCosts', '[]'))),
        CASE j->'price'->>'mode' WHEN 'FIXED' THEN 1 WHEN 'FROM' THEN 2 WHEN 'ON_QUOTE' THEN 3 END,
        (j->'price'->>'amountCents')::bigint, j->'price'->>'unit',
        current_setting('cs.quem'), current_setting('cs.chamado'), current_setting('cs.motivo'));
    RAISE NOTICE 'publicada % versao %', v_code, v_next;
END;
$$;
SQL
    registrar "publicar codigo=$(sed -n 's/.*"code" *: *"\([a-z0-9-]*\)".*/\1/p' "$1" | head -1) chamado=$3"
    ;;
retirar)
    [ $# -eq 4 ] || falha "uso: catalogo.sh retirar <código> <quem autorizou> <chamado> <motivo>"
    [[ "$1" =~ ^[a-z][a-z0-9-]{2,40}$ ]] || falha "código inválido"
    texto "quem autorizou" "$2" 3 200; texto chamado "$3" 3 200; texto motivo "$4" 10 1000
    mig -v code="$1" -v quem="$2" -v chamado="$3" -v motivo="$4" <<'SQL'
INSERT INTO public.catalog_offer_versions (offer_id, version_number, kind, state, title, summary, description, includes, requirements,
    additional_costs, price_mode, price_cents, price_unit, authorized_by, ticket, reason)
SELECT v.offer_id, v.version_number + 1, v.kind, 2, v.title, v.summary, v.description, v.includes, v.requirements, v.additional_costs,
       v.price_mode, v.price_cents, v.price_unit, :'quem', :'chamado', :'motivo'
  FROM public.catalog_offers o
  JOIN LATERAL (SELECT * FROM public.catalog_offer_versions x WHERE x.offer_id = o.offer_id ORDER BY x.version_number DESC LIMIT 1) v ON true
 WHERE o.code = :'code'
RETURNING 'retirada ' || :'code' || ' versao ' || version_number;
SQL
    registrar "retirar codigo=$1 chamado=$3"
    ;;
demandas)
    filtro="${1:-abertas}"
    case "$filtro" in abertas) estados="1,2" ;; todas) estados="1,2,3,4" ;; *) falha "use abertas ou todas" ;; esac
    mig <<SQL
SELECT d.demand_id, d.organization_id, CASE d.state WHEN 1 THEN 'RECEBIDA' WHEN 2 THEN 'EM_ANALISE' WHEN 3 THEN 'CANCELADA' ELSE 'ENCERRADA' END,
       d.created_at, o.code || ' v' || d.offer_version, d.title
  FROM public.demands d JOIN public.catalog_offers o ON o.offer_id = d.offer_id
 WHERE d.state IN ($estados) ORDER BY d.created_at;
SQL
    ;;
ver)
    [[ "${1:-}" =~ $UUID_RE ]] || falha "uso: catalogo.sh ver <demanda>"
    mig -v d="$1" <<'SQL'
SELECT 'demanda', d.demand_id, d.organization_id, d.workspace_id, d.state, d.title FROM public.demands d WHERE d.demand_id = :'d';
SELECT 'descricao', d.description FROM public.demands d WHERE d.demand_id = :'d';
SELECT 'nota', coalesce(d.closing_note, '-') FROM public.demands d WHERE d.demand_id = :'d';
SELECT 'evento', e.act, e.at, coalesce(e.authorized_by, 'organizacao'), coalesce(e.ticket, '-') FROM public.demand_events e
 WHERE e.demand_id = :'d' ORDER BY e.at;
SQL
    ;;
analisar)
    [ $# -eq 3 ] && [[ "$1" =~ $UUID_RE ]] || falha "uso: catalogo.sh analisar <demanda> <quem autorizou> <chamado>"
    texto "quem autorizou" "$2" 3 200; texto chamado "$3" 3 200
    mig -v d="$1" -v quem="$2" -v chamado="$3" <<'SQL'
-- o evento so nasce se a situacao mudou agora; sem mudanca (inexistente ou fora de RECEBIDA): erro, nada gravado
WITH u AS (UPDATE public.demands SET state = 2 WHERE demand_id = :'d' AND state = 1 RETURNING organization_id, demand_id),
     e AS (INSERT INTO public.demand_events (organization_id, demand_id, act, authorized_by, ticket, correlation_id)
           SELECT organization_id, demand_id, 2, :'quem', :'chamado', gen_random_uuid() FROM u RETURNING demand_id)
SELECT count(*) AS n FROM e \gset
\if :n
\echo em analise :d
\else
\echo ERRO: a demanda nao existe ou nao esta RECEBIDA; nada foi gravado
SELECT 1/0;
\endif
SQL
    registrar "analisar demanda=$1 chamado=$3"
    ;;
encerrar)
    [ $# -eq 4 ] && [[ "$1" =~ $UUID_RE ]] || falha "uso: catalogo.sh encerrar <demanda> <quem autorizou> <chamado> <nota>"
    texto "quem autorizou" "$2" 3 200; texto chamado "$3" 3 200; texto nota "$4" 10 1000
    mig -v d="$1" -v quem="$2" -v chamado="$3" -v nota="$4" <<'SQL'
WITH u AS (UPDATE public.demands SET state = 4, closing_note = :'nota' WHERE demand_id = :'d' AND state IN (1, 2) RETURNING organization_id, demand_id),
     e AS (INSERT INTO public.demand_events (organization_id, demand_id, act, authorized_by, ticket, correlation_id)
           SELECT organization_id, demand_id, 4, :'quem', :'chamado', gen_random_uuid() FROM u RETURNING demand_id)
SELECT count(*) AS n FROM e \gset
\if :n
\echo encerrada :d
\else
\echo ERRO: a demanda nao existe ou ja foi cancelada ou encerrada; nada foi gravado
SELECT 1/0;
\endif
SQL
    registrar "encerrar demanda=$1 chamado=$3"
    ;;
*)
    sed -n '2,12p' "$0"; exit 2 ;;
esac
