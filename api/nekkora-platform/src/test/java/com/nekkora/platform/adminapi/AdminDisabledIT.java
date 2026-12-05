package com.nekkora.platform.adminapi;

import static org.assertj.core.api.Assertions.assertThat;

import java.util.List;

import org.junit.jupiter.api.Test;

import com.nekkora.core.testsupport.BrowserClient;
import com.nekkora.platform.PlatformTestBase;

/**
 * NEKKORA-ADMIN-001: com a chave {@code NEKKORA_ADMIN} AUSENTE (o caso da producao nesta missao), toda a API administrativa responde
 * 404, antes da seguranca e sem tocar o banco, inclusive com caminho escapado.
 */
class AdminDisabledIT extends PlatformTestBase {

    @Test
    void desligadaTudo404() {
        BrowserClient b = browser();
        for (String path : List.of("/api/admin/v1/instance", "/api/admin/v1/me", "/api/admin/v1/session", "/api/admin", "/api/%61dmin/v1/instance")) {
            assertThat(b.get(path).status()).as(path).isEqualTo(404);
        }
        for (String path : List.of("/api/admin/v1/auth/login", "/api/admin/v1/auth/activation", "/api/admin/v1/auth/mfa")) {
            BrowserClient.Response r = b.post(path, "{\"email\":\"a@b.test\",\"password\":\"x\"}");
            assertThat(r.status()).as(path).isEqualTo(404);
            assertThat(r.body()).isEqualTo("{\"error\":\"not_found\"}");
        }
    }
}
