package com.nekkora.platform.adminapi;

import static org.assertj.core.api.Assertions.assertThat;

import java.net.URI;
import java.net.http.HttpRequest;
import java.util.List;
import java.util.UUID;

import org.junit.jupiter.api.Test;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;

import com.nekkora.core.testsupport.BrowserClient;

/**
 * NEKKORA-ADMIN-003 (D9): com a chave do suporte DESLIGADA (padrao) e a publica tambem, a rota administrativa recusa sem emitir nada
 * (409 admin_recovery_disabled, depois da permissao) e a confirmacao do link continua fechada (404).
 */
class AdminRecoveryDisabledIT extends AdminTestSupport {

    @DynamicPropertySource
    static void recovery(DynamicPropertyRegistry r) {
        r.add("nekkora.entrada-geral.enabled", () -> "true");
        r.add("nekkora.admin.recuperacao-senha.enabled", () -> "false");
        r.add("nekkora.recuperacao-senha.enabled", () -> "false");
    }

    @Test
    void chaveDoSuporteDesligadaRecusaENaoAbreAConfirmacao() {
        UUID cliente = UUID.randomUUID();
        exec("INSERT INTO identities (identity_id, email, display_name, status) VALUES (?, ?, 'Cliente', 1)", cliente,
                "des-" + UUID.randomUUID().toString().substring(0, 8) + "@cliente.test");
        exec("UPDATE identities SET email_verified_at = now(), status = 2 WHERE identity_id = ?", cliente);
        App a = login(newActiveAdmin(List.of("admin.access.password")));
        Res r = a.send(HttpRequest.newBuilder(URI.create("http://localhost:" + a.basePort
                + AdminController.USER_PASSWORD_RECOVERY.replace("{id}", cliente.toString())))
                .header("Content-Type", "application/json").header(AdminController.OPERATION_HEADER, UUID.randomUUID().toString())
                .POST(HttpRequest.BodyPublishers.ofString("{\"ticket\":\"CH-1\",\"reason\":\"Justificativa suficiente\"}")));
        assertThat(r).isEqualTo(new Res(409, "{\"error\":\"conflict\",\"reason\":\"admin_recovery_disabled\"}"));
        assertThat(value("SELECT count(*) FROM identity_email_tokens WHERE identity_id = ?", cliente)).isEqualTo("0");
        assertThat(testMail.sent.stream().filter(m -> m.kind() == com.nekkora.platform.mail.MailSender.Kind.PASSWORD_RECOVERY_SUPPORT)).isEmpty();

        BrowserClient b = browser();
        fetchPreAuthCsrf(b);
        assertThat(b.post("/api/v1/auth/password-reset/confirm", "{\"token\":\"x\",\"newPassword\":\"y\"}").status()).isEqualTo(404);
    }
}
