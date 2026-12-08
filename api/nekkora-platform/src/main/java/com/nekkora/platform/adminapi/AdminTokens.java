package com.nekkora.platform.adminapi;

import java.util.Locale;
import java.util.UUID;
import java.util.regex.Pattern;

import com.nekkora.core.token.Tokens;

/**
 * Token da sessao administrativa: {@code nkadm_<ambiente>_<instancia>_<32 bytes base64url>}. Ambiente {@code dev} ou {@code prd};
 * instancia = os 12 primeiros hexadecimais do identificador da instancia (082). O banco guarda so o SHA-256 do token inteiro.
 * O prefixo e conferido ANTES de qualquer consulta, e a sessao reconfere ambiente e instancia no banco: um token de outro
 * ambiente ou de outro laboratorio e recusado nas duas pontas. Nao confundir com a credencial de maquina {@code nka1} do
 * canal do Agent.
 */
public final class AdminTokens {

    private static final Pattern FORMAT = Pattern.compile("^nkadm_(dev|prd)_([0-9a-f]{12})_([A-Za-z0-9_-]{43})$");

    private AdminTokens() {
    }

    public static String instanceTag(UUID instance) {
        return instance.toString().replace("-", "").substring(0, 12).toLowerCase(Locale.ROOT);
    }

    public static String issue(AdminSettings settings, UUID instance) {
        return "nkadm_" + settings.tokenCode() + "_" + instanceTag(instance) + "_" + Tokens.newToken();
    }

    /** O token tem o formato e e DESTE ambiente e DESTA instancia? (so o formato; a sessao e conferida no banco). */
    public static boolean belongsHere(String token, AdminSettings settings, UUID instance) {
        if (token == null || token.length() > 80) {
            return false;
        }
        var m = FORMAT.matcher(token);
        return m.matches() && m.group(1).equals(settings.tokenCode()) && m.group(2).equals(instanceTag(instance))
                && Tokens.isValidFormat(m.group(3));
    }

    public static String hash(String token) {
        return Tokens.sha256Hex(token);
    }
}
