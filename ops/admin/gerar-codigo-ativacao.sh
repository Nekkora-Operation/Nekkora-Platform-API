#!/usr/bin/env bash
# PUBLICACAO-003 - gera o CODIGO DE ATIVACAO de um administrador do Nekkora Admin NO COMPUTADOR DE QUEM VAI ENTREGA-LO (D6).
#
# Uso, no proprio terminal (Git Bash no Windows, ou bash no Linux/macOS), NUNCA por SSM, por um assistente nem por script remoto:
#     bash ops/admin/gerar-codigo-ativacao.sh
#
# Mostra duas coisas, uma unica vez:
#   1. o CODIGO (XXXXX-XXXXX-XXXXX-XXXXX): so para a pessoa que vai ativar, pelo canal combinado. Nao copie para chamado, e-mail,
#      conversa, log ou relatorio. Nao e gravado em lugar nenhum;
#   2. o SHA-256 do codigo: e SO ISTO que vai para o servidor, em NEKKORA_ADMIN_CODIGO_SHA256 do admin-operador.sh (destino
#      producao). O hash nao permite recuperar o codigo.
# Mesmo formato do gerado pelo admin-operador.sh no laboratorio: 20 caracteres de A-Z2-7 (100 bits); o hash e do codigo SEM hifens.
set -euo pipefail
c=""
for i in 1 2 3 4 5 6 7 8; do
    c+="$(head -c 256 /dev/urandom | LC_ALL=C tr -dc 'A-Z2-7')"
    [ "${#c}" -ge 20 ] && break
done
c="${c:0:20}"
[ "${#c}" = 20 ] || { echo "ERRO: gerador de codigo" >&2; exit 1; }
h="$(printf '%s' "$c" | sha256sum | cut -c1-64)"
echo "============================================================"
echo "CODIGO DE ATIVACAO (so para a pessoa, pelo canal combinado; vale 24 h depois do provisionamento, uso unico):"
echo "    ${c:0:5}-${c:5:5}-${c:10:5}-${c:15:5}"
echo
echo "SHA-256 (e so isto que vai para o servidor, em NEKKORA_ADMIN_CODIGO_SHA256):"
echo "    $h"
echo "============================================================"
c=""
