#!/usr/bin/env bash
# NEKKORA-ADMIN-001 - procedimento operacional dos ADMINISTRADORES INTERNOS do Nekkora Admin (migration 082).
# Procedimento completo: ops/admin/PROCEDIMENTO-ADMINISTRADORES.md.
#
#   admin-operador.sh consultar         <e-mail>
#   admin-operador.sh provisionar       <e-mail> <nome> <permissoes,separadas,por,virgula> <executor> <chamado> <motivo>
#   admin-operador.sh permissoes        <e-mail> <permissoes,separadas,por,virgula> <executor> <chamado> <motivo>
#   admin-operador.sh desativar         <e-mail> <executor> <chamado> <motivo>
#   admin-operador.sh reemitir-ativacao <e-mail> <executor> <chamado> <motivo>     (provisionado que ainda nao ativou)
#   admin-operador.sh reativar-acesso   <e-mail> <executor> <chamado> <motivo>     (EMERGENCIA: administrador ativo)
#
# E o UNICO caminho para criar, mudar permissoes, desativar e recuperar administradores: a API e o aplicativo nao cadastram
# ninguem. Cada ato roda como o MIGRADOR (SET LOCAL ROLE migrador_nekkora), que so executa as funcoes admin_op_* da 082; o
# banco exige executor, chamado e motivo e grava o ato em admin_events (fonte "procedimento", com o usuario do sistema).
#
# CODIGO DE ATIVACAO (D6): 20 caracteres base32 (100 bits), mostrado UMA vez. O banco recebe so o SHA-256; o codigo nao e gravado
# em arquivo, log nem evidencia. Vale 24 h e uma vez; reemitir invalida o anterior. Entregar a pessoa pelo canal combinado (D6),
# nunca por e-mail ou chamado.
#   - laboratorio: gerado AQUI e mostrado nesta saida (ou, se NEKKORA_ADMIN_CODIGO_SHA256 vier definido, usado so o hash);
#   - producao (PUBLICACAO-003): NUNCA gerado nem mostrado aqui. Quem entrega o codigo gera no PROPRIO computador com
#     ops/admin/gerar-codigo-ativacao.sh (o codigo aparece so naquele terminal) e passa so o hash em NEKKORA_ADMIN_CODIGO_SHA256.
#     Assim o codigo nao passa pelo SSM, pelos logs do servidor, por conversas nem por relatorios.
#
# DESTINO (NEKKORA_ADMIN_DESTINO, padrao laboratorio):
#   laboratorio  NEKKORA_PG_CONTAINER = container PostgreSQL do laboratorio. Recusa o cluster de producao (cluster_name).
#   producao     SO no host de producao (/opt/nekkora/host/compose.producao.yml), pelo mesmo caminho do migrar.sh (docker compose
#                exec -T postgres, socket local). Exige cluster_name = nekkora-producao e a API com NEKKORA_ADMIN ligada nao e
#                pre-requisito (o procedimento so mexe no banco). Habilitar a producao e decisao da titular (PUBLICACAO-003).
# Conexao: pelo socket local do container, como o administrador do cluster; CADA ato roda numa transacao com SET LOCAL ROLE
# migrador_nekkora, que so executa as funcoes admin_op_* (nenhuma instrucao do ato roda como superusuario).
#
# Evidencia: um arquivo por ato em $NEKKORA_ADMIN_EVIDENCIAS (laboratorio: padrao ./evidencias-admin; producao: padrao
# /srv/nekkora/evidencias-admin, no volume de dados, 700), com quem, chamado, motivo, quando, usuario do sistema e o retrato
# depois do ato, mais o SHA-256 do arquivo. Sem senha, codigo, segredo ou token. Contem e-mail e nome do administrador.
set -euo pipefail
falha() { echo "ERRO: $*" >&2; exit 1; }

DESTINO="${NEKKORA_ADMIN_DESTINO:-laboratorio}"
OS_USER="$(id -un 2>/dev/null || echo desconhecido)@$(hostname 2>/dev/null || echo host)"
PSQL='PGPASSWORD="$POSTGRES_PASSWORD" psql -X -q -At -v ON_ERROR_STOP=1 -U "$POSTGRES_USER" -d "${NEKKORA_DB:-nekkora}" "$@"'
case "$DESTINO" in
    laboratorio)
        [ -n "${NEKKORA_PG_CONTAINER:-}" ] || falha "laboratorio: defina NEKKORA_PG_CONTAINER (container PostgreSQL do laboratorio)"
        case "$NEKKORA_PG_CONTAINER" in *prod*|*producao*) falha "container com nome de producao recusado no destino laboratorio" ;; esac
        EVID="${NEKKORA_ADMIN_EVIDENCIAS:-./evidencias-admin}"
        ALVO="container $NEKKORA_PG_CONTAINER"
        adm() { MSYS_NO_PATHCONV=1 docker exec -i "$NEKKORA_PG_CONTAINER" sh -c "$PSQL" -- "$@"; } ;;
    producao)
        HOST_DIR="${NEKKORA_HOST_DIR:-/opt/nekkora/host}"
        [ -f "$HOST_DIR/compose.producao.yml" ] || falha "producao: rode no host de producao ($HOST_DIR/compose.producao.yml ausente)"
        [ -z "${NEKKORA_PG_CONTAINER:-}" ] || falha "producao: nao use NEKKORA_PG_CONTAINER (o alvo e o compose de producao)"
        [ -f /opt/nekkora/revisao.env ] && { set -a; . /opt/nekkora/revisao.env; set +a; }   # NEKKORA_API_COMMIT (interpolacao do compose)
        EVID="${NEKKORA_ADMIN_EVIDENCIAS:-/srv/nekkora/evidencias-admin}"
        ALVO="producao ($HOST_DIR/compose.producao.yml)"
        adm() { (cd "$HOST_DIR" && docker compose -f compose.producao.yml exec -T postgres sh -c "$PSQL" -- "$@"); } ;;
    *) falha "NEKKORA_ADMIN_DESTINO: laboratorio ou producao" ;;
esac
# o banco confirma o destino: o cluster de producao tem cluster_name=nekkora-producao (compose.producao.yml)
CLUSTER="$(adm -c 'SHOW cluster_name' | tr -d '\r')" || falha "sem conexao com o banco ($ALVO)"
case "$DESTINO:$CLUSTER" in
    laboratorio:nekkora-producao) falha "o banco de $ALVO e o cluster de PRODUCAO: recusado no destino laboratorio" ;;
    producao:nekkora-producao) ;;
    producao:*) falha "producao: cluster_name '$CLUSTER' diferente de nekkora-producao" ;;
esac
# como o migrador, numa transacao: SQL (stdin) entre BEGIN; SET LOCAL ROLE ...; e COMMIT
mig() { { echo "BEGIN;"; echo "SET LOCAL ROLE migrador_nekkora;"; cat; echo "COMMIT;"; } | adm "$@"; }

texto() { local n="$1" v="$2" min="$3" max="$4"
          [ "${#v}" -ge "$min" ] && [ "${#v}" -le "$max" ] || falha "$n: de $min a $max caracteres"
          case "$v" in *$'\n'*) falha "$n: sem quebra de linha" ;; esac; }
email_ok() { [[ "$1" =~ ^[^@[:space:]]+@[^@[:space:]]+$ ]] && [ "${#1}" -le 254 ] || falha "e-mail invalido"; }
perms_ok() { local p; IFS=',' read -ra P <<<"$1"; [ "${#P[@]}" -ge 1 ] || falha "pelo menos uma permissao"
             for p in "${P[@]}"; do case "$p" in
                 admin.metrics.read|admin.users.read|admin.licenses.read|admin.licenses.write|admin.access.password|admin.access.mfa|admin.audit.read|admin.organizations.approve) ;;
                 *) falha "permissao desconhecida: $p (matriz D4)" ;; esac; done; }

novo_codigo() {   # define CODIGO_HASH (e, so no laboratorio sem hash externo, CODIGO para mostrar)
    if [ -n "${NEKKORA_ADMIN_CODIGO_SHA256:-}" ]; then
        [[ "$NEKKORA_ADMIN_CODIGO_SHA256" =~ ^[0-9a-f]{64}$ ]] || falha "NEKKORA_ADMIN_CODIGO_SHA256: 64 hexadecimais minusculos"
        CODIGO=""; CODIGO_HASH="$NEKKORA_ADMIN_CODIGO_SHA256"; return
    fi
    [ "$DESTINO" = laboratorio ] || falha "producao: o codigo e gerado no computador de quem entrega (ops/admin/gerar-codigo-ativacao.sh); informe so NEKKORA_ADMIN_CODIGO_SHA256"
    novo_codigo_local
}

novo_codigo_local() {   # 20 caracteres de A-Z2-7 (uniformes: tr descarta o resto) -> XXXXX-XXXXX-XXXXX-XXXXX
    # leitura FINITA de /dev/urandom: "tr </dev/urandom | head" termina com SIGPIPE (141) e o pipefail abortaria o script
    local c="" i
    for i in 1 2 3 4 5 6 7 8; do
        c+="$(head -c 256 /dev/urandom | LC_ALL=C tr -dc 'A-Z2-7')"
        [ "${#c}" -ge 20 ] && break
    done
    c="${c:0:20}"
    [ "${#c}" = 20 ] || falha "gerador de codigo"
    CODIGO="${c:0:5}-${c:5:5}-${c:10:5}-${c:15:5}"
    CODIGO_HASH="$(printf '%s' "$c" | sha256sum | cut -c1-64)"
}

retrato() {   # somente leitura; sem hashes
    mig -v email="$1" <<'SQL'
SELECT 'administrador ' || s.admin_id || ' | ' || s.email || ' | ' || s.display_name || ' | situacao '
       || CASE s.status WHEN 1 THEN 'provisionado (aguarda ativacao)' WHEN 2 THEN 'ativo' ELSE 'desativado' END
       || ' | permissoes ' || coalesce(array_to_string(s.permissions, ','), '-')
       || ' | fator ' || CASE WHEN s.mfa_confirmed THEN 'confirmado' ELSE 'nao' END
       || ' | sessoes abertas ' || s.open_sessions
       || ' | ativacao pendente ' || coalesce(to_char(s.activation_expires_at AT TIME ZONE 'UTC', '"ate "YYYY-MM-DD"T"HH24:MI:SS"Z"'), 'nao')
  FROM public.admin_op_status(:'email') s;
SQL
}

admin_vigente() {
    mig -v email="$1" <<'SQL'
SELECT coalesce((SELECT s.admin_id::text FROM public.admin_op_status(:'email') s WHERE s.status <> 3), '');
SQL
}

evidencia() {   # evidencia <ato> <e-mail> <executor> <chamado> <motivo>
    (umask 077; mkdir -p "$EVID")
    local f; f="$EVID/$(date -u +%Y%m%dT%H%M%SZ)-$1-$(printf '%s' "$2" | sha256sum | cut -c1-8).txt"
    { echo "ato: $1"; echo "quando: $(date -u +%Y-%m-%dT%H:%M:%SZ)"; echo "executor: $3"; echo "chamado: $4"; echo "motivo: $5"
      echo "usuario do sistema: $OS_USER"; echo "destino: $DESTINO ($ALVO)"; echo "retrato depois do ato:"; retrato "$2"; } > "$f"
    sha256sum "$f" | cut -c1-64 > "$f.sha256"
    echo "evidencia: $f"
}

mostrar_codigo() {
    if [ -z "$CODIGO" ]; then
        echo "codigo de ativacao: o informado pelo hash (gerado e mostrado so no computador de quem entrega; nada exibido aqui)"
        return
    fi
    echo "============================================================"
    echo "CODIGO DE ATIVACAO (mostrado UMA vez; nao e gravado; vale 24 h, uso unico):"
    echo "    $CODIGO"
    echo "Entregue pelo canal combinado. Na ativacao, a pessoa define a senha e cadastra o autenticador."
    echo "============================================================"
}

[ $# -ge 1 ] || { sed -n '2,12p' "$0"; exit 2; }
cmd="$1"; shift
case "$cmd" in
    consultar)
        [ $# = 1 ] || falha "uso: consultar <e-mail>"
        email_ok "$1"; r="$(retrato "$1")"; echo "${r:-(nenhum administrador com este e-mail)}" ;;
    provisionar)
        [ $# = 6 ] || falha "uso: provisionar <e-mail> <nome> <permissoes> <executor> <chamado> <motivo>"
        email_ok "$1"; texto nome "$2" 1 120; perms_ok "$3"; texto executor "$4" 3 200; texto chamado "$5" 2 200; texto motivo "$6" 10 1000
        novo_codigo
        id="$(mig -v email="$1" -v nome="$2" -v perms="$3" -v h="$CODIGO_HASH" -v ex="$4" -v ch="$5" -v mo="$6" -v os="$OS_USER" <<'SQL'
SELECT public.admin_op_provision(:'email', :'nome', string_to_array(:'perms', ','), :'h', :'ex', :'ch', :'mo', :'os');
SQL
)"
        echo "provisionado: $id"; mostrar_codigo; evidencia provisionar "$1" "$4" "$5" "$6" ;;
    permissoes)
        [ $# = 5 ] || falha "uso: permissoes <e-mail> <permissoes> <executor> <chamado> <motivo>"
        email_ok "$1"; perms_ok "$2"; texto executor "$3" 3 200; texto chamado "$4" 2 200; texto motivo "$5" 10 1000
        id="$(admin_vigente "$1")"; [ -n "$id" ] || falha "nenhum administrador vigente com este e-mail"
        mig -v id="$id" -v perms="$2" -v ex="$3" -v ch="$4" -v mo="$5" -v os="$OS_USER" >/dev/null <<'SQL'
SELECT public.admin_op_set_permissions(:'id'::uuid, string_to_array(:'perms', ','), :'ex', :'ch', :'mo', :'os');
SQL
        echo "permissoes alteradas"; evidencia permissoes "$1" "$3" "$4" "$5" ;;
    desativar)
        [ $# = 4 ] || falha "uso: desativar <e-mail> <executor> <chamado> <motivo>"
        email_ok "$1"; texto executor "$2" 3 200; texto chamado "$3" 2 200; texto motivo "$4" 10 1000
        id="$(admin_vigente "$1")"; [ -n "$id" ] || falha "nenhum administrador vigente com este e-mail"
        n="$(mig -v id="$id" -v ex="$2" -v ch="$3" -v mo="$4" -v os="$OS_USER" <<'SQL'
SELECT public.admin_op_deactivate(:'id'::uuid, :'ex', :'ch', :'mo', :'os');
SQL
)"
        echo "desativado (definitivo): $id; sessoes encerradas: $n"; evidencia desativar "$1" "$2" "$3" "$4" ;;
    reemitir-ativacao|reativar-acesso)
        [ $# = 4 ] || falha "uso: $cmd <e-mail> <executor> <chamado> <motivo>"
        email_ok "$1"; texto executor "$2" 3 200; texto chamado "$3" 2 200; texto motivo "$4" 10 1000
        id="$(admin_vigente "$1")"; [ -n "$id" ] || falha "nenhum administrador vigente com este e-mail"
        novo_codigo
        if [ "$cmd" = reemitir-ativacao ]; then
            mig -v id="$id" -v h="$CODIGO_HASH" -v ex="$2" -v ch="$3" -v mo="$4" -v os="$OS_USER" >/dev/null <<'SQL'
SELECT public.admin_op_reissue_activation(:'id'::uuid, :'h', :'ex', :'ch', :'mo', :'os');
SQL
        else
            mig -v id="$id" -v h="$CODIGO_HASH" -v ex="$2" -v ch="$3" -v mo="$4" -v os="$OS_USER" >/dev/null <<'SQL'
SELECT public.admin_op_reset_access(:'id'::uuid, :'h', :'ex', :'ch', :'mo', :'os');
SQL
        fi
        [ "$cmd" = reativar-acesso ] && echo "acesso redefinido: sessoes, fator, codigos de recuperacao e senha invalidados; refazer a ativacao"
        mostrar_codigo; evidencia "$cmd" "$1" "$2" "$3" "$4" ;;
    *) falha "comando desconhecido: $cmd" ;;
esac
