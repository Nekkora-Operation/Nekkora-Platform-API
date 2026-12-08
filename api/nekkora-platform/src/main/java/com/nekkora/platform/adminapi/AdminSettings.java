package com.nekkora.platform.adminapi;

import java.util.Arrays;
import java.util.Map;

import com.nekkora.platform.auth.crypto.SecretCipher;

/**
 * Configuracao da API administrativa do Nekkora Admin (NEKKORA-ADMIN-001). DESLIGADA por padrao ({@code NEKKORA_ADMIN}): desligada,
 * todo {@code /api/admin/**} responde 404 antes da seguranca e nenhum bean depende das chaves abaixo. Ligada, a partida EXIGE:
 * <ul>
 * <li>{@code NEKKORA_ADMIN_AMBIENTE} = {@code desenvolvimento} ou {@code producao}: entra no token e em cada sessao; um token de
 * um ambiente nao vale no outro;</li>
 * <li>{@code NEKKORA_ADMIN_MFA_CHAVE_ID} e {@code NEKKORA_ADMIN_MFA_CHAVES}: chaves PROPRIAS do segredo TOTP dos administradores,
 * diferentes das dos clientes (a partida recusa uma chave igual a alguma de {@code NEKKORA_MFA_CHAVES}).</li>
 * </ul>
 * Nesta missao a producao NAO recebe {@code NEKKORA_ADMIN}: o acesso administrativo de producao continua desabilitado.
 */
public record AdminSettings(boolean enabled, String environment, SecretCipher cipher) {

    public static final String DEVELOPMENT = "desenvolvimento";
    public static final String PRODUCTION = "producao";

    public static AdminSettings disabled() {
        return new AdminSettings(false, null, null);
    }

    public static AdminSettings from(boolean enabled, String environment, String keyId, String keys, Map<String, byte[]> clientKeys) {
        if (!enabled) {
            return disabled();
        }
        String env = environment == null ? "" : environment.trim();
        if (!DEVELOPMENT.equals(env) && !PRODUCTION.equals(env)) {
            throw new IllegalStateException("NEKKORA_ADMIN ligada exige NEKKORA_ADMIN_AMBIENTE = desenvolvimento ou producao");
        }
        if (keyId == null || keyId.isBlank() || keys == null || keys.isBlank()) {
            throw new IllegalStateException("NEKKORA_ADMIN ligada exige NEKKORA_ADMIN_MFA_CHAVE_ID e NEKKORA_ADMIN_MFA_CHAVES (chaves proprias do Admin)");
        }
        Map<String, byte[]> own = SecretCipher.parseKeys(keys);
        for (byte[] k : own.values()) {
            for (byte[] c : clientKeys.values()) {
                if (Arrays.equals(k, c)) {
                    throw new IllegalStateException("a chave do MFA administrativo nao pode ser igual a uma chave do MFA dos clientes");
                }
            }
        }
        return new AdminSettings(true, env, new SecretCipher(keyId.trim(), own));
    }

    /** Codigo curto do ambiente no token: um token de desenvolvimento nunca tem o formato aceito em producao. */
    public String tokenCode() {
        return PRODUCTION.equals(environment) ? "prd" : "dev";
    }
}
