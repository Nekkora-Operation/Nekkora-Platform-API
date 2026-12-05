package com.nekkora.platform.adminapi;

import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.security.SecureRandom;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.Statement;
import java.time.Duration;
import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;

import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;

import com.nekkora.core.testsupport.BrowserClient;
import com.nekkora.core.token.Tokens;
import com.nekkora.platform.PlatformTestBase;
import com.nekkora.platform.auth.crypto.Base32;
import com.nekkora.platform.auth.crypto.Totp;

/**
 * Base dos testes da API administrativa (NEKKORA-ADMIN-001): a Platform real com {@code NEKKORA_ADMIN} ligada no ambiente
 * {@code desenvolvimento} e chaves de MFA administrativo PROPRIAS e aleatorias. O provisionamento usa o caminho REAL do
 * procedimento operacional: as funcoes {@code admin_op_*} chamadas como o migrador ({@code SET ROLE migrador_nekkora}), nunca
 * escrita direta nas tabelas. Dados sinteticos; nenhum e-mail e enviado.
 */
public abstract class AdminTestSupport extends PlatformTestBase {

    protected static final String ADMIN_PASSWORD = "Admin#Teste-Longa1";
    protected static final List<String> ALL = List.of("admin.metrics.read", "admin.users.read", "admin.licenses.read", "admin.licenses.write",
            "admin.access.password", "admin.access.mfa", "admin.audit.read");
    private static final SecureRandom RANDOM = new SecureRandom();
    private static final HttpClient HTTP = HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(5)).followRedirects(HttpClient.Redirect.NEVER).build();
    /** Ultimo passo TOTP usado por segredo (o anti-reuso recusaria o mesmo passo). */
    private static final Map<String, Long> LAST = new ConcurrentHashMap<>();

    @DynamicPropertySource
    static void adminProperties(DynamicPropertyRegistry r) {
        r.add("nekkora.admin.enabled", () -> "true");
        r.add("nekkora.admin.environment", () -> "desenvolvimento");
        r.add("nekkora.admin.mfa-key-id", () -> "a1");
        r.add("nekkora.admin.mfa-keys", () -> "a1:" + randomBase64(32));
    }

    // ------------------------------------------------------------------ cliente HTTP do aplicativo

    public record Res(int status, String body) {
        public String field(String name) {
            return new BrowserClient.Response(status, body, null).field(name);
        }

        public List<String> list(String name) {
            return new BrowserClient.Response(status, body, null).listField(name);
        }
    }

    /** Cliente do aplicativo: Bearer, IP proprio atras do proxy confiavel, sem cookie. */
    protected final class App {
        final String ip = "10." + RANDOM.nextInt(250) + "." + RANDOM.nextInt(250) + "." + (1 + RANDOM.nextInt(250));
        String token;
        boolean human = true;
        int basePort = port;

        Res get(String path) {
            return send(HttpRequest.newBuilder(URI.create("http://localhost:" + basePort + path)).GET());
        }

        Res post(String path, String json) {
            return send(HttpRequest.newBuilder(URI.create("http://localhost:" + basePort + path)).header("Content-Type", "application/json")
                    .POST(json == null ? HttpRequest.BodyPublishers.noBody() : HttpRequest.BodyPublishers.ofString(json)));
        }

        Res send(HttpRequest.Builder b) {
            b.header("X-Forwarded-For", ip).timeout(Duration.ofSeconds(30));
            if (token != null) {
                b.header("Authorization", "Bearer " + token);
            }
            if (human) {
                b.header(AdminController.HUMAN_HEADER, "humana");
            }
            try {
                HttpResponse<String> r = HTTP.send(b.build(), HttpResponse.BodyHandlers.ofString());
                return new Res(r.statusCode(), r.body());
            } catch (Exception e) {
                throw new IllegalStateException(e);
            }
        }
    }

    // ------------------------------------------------------------------ procedimento operacional (como o migrador)

    public record Provisioned(UUID id, String email, String activationCode) {
    }

    /** Administrador ativo de ponta a ponta: provisionado, ativado (senha + fator) e com os codigos de recuperacao. */
    public record Active(UUID id, String email, byte[] secret, List<String> recoveryCodes) {
    }

    protected static String newActivationCode() {
        String a = "ABCDEFGHIJKLMNOPQRSTUVWXYZ234567";
        StringBuilder s = new StringBuilder();
        for (int i = 0; i < 20; i++) {
            if (i > 0 && i % 5 == 0) {
                s.append('-');
            }
            s.append(a.charAt(RANDOM.nextInt(32)));
        }
        return s.toString();
    }

    protected static String activationHash(String code) {
        return Tokens.sha256Hex(code.replace("-", ""));
    }

    protected static String uniqueEmail(String prefix) {
        return prefix + "-" + UUID.randomUUID().toString().substring(0, 8) + "@admin.nekkora.test";
    }

    protected static Provisioned provision(String email, List<String> permissions) {
        String code = newActivationCode();
        UUID id = asMigrator("SELECT public.admin_op_provision(?, 'Pessoa Admin de teste', string_to_array(?, ','), ?, 'Executor de teste', "
                + "'CH-TESTE-1', 'Provisionamento sintetico do teste', 'teste')", email, String.join(",", permissions), activationHash(code));
        return new Provisioned(id, email, code);
    }

    protected static void deactivate(UUID admin) {
        asMigrator("SELECT public.admin_op_deactivate(?, 'Executor de teste', 'CH-TESTE-2', 'Desativacao sintetica do teste', 'teste')", admin);
    }

    protected static String resetAccess(UUID admin) {
        String code = newActivationCode();
        asMigrator("SELECT public.admin_op_reset_access(?, ?, 'Executor de teste', 'CH-TESTE-3', 'Recuperacao de emergencia sintetica', 'teste')",
                admin, activationHash(code));
        return code;
    }

    @SuppressWarnings("unchecked")
    protected static <T> T asMigrator(String sql, Object... params) {
        try (Connection c = DB.connectAsSuperuser()) {
            try (Statement st = c.createStatement()) {
                st.execute("SET ROLE migrador_nekkora");
            }
            try (PreparedStatement ps = c.prepareStatement(sql)) {
                for (int i = 0; i < params.length; i++) {
                    ps.setObject(i + 1, params[i]);
                }
                try (ResultSet rs = ps.executeQuery()) {
                    return rs.next() ? (T) rs.getObject(1) : null;
                }
            }
        } catch (java.sql.SQLException e) {
            throw new IllegalStateException("procedimento falhou (sqlstate " + e.getSQLState() + "): " + e.getMessage(), e);
        }
    }

    /** Leitura de verificacao como superusuario (DECLARADA: conferencia, nao caminho do produto). */
    protected static String value(String sql, Object... params) {
        try (Connection c = DB.connectAsSuperuser(); PreparedStatement ps = c.prepareStatement(sql)) {
            for (int i = 0; i < params.length; i++) {
                ps.setObject(i + 1, params[i]);
            }
            try (ResultSet rs = ps.executeQuery()) {
                return rs.next() ? rs.getString(1) : null;
            }
        } catch (java.sql.SQLException e) {
            throw new IllegalStateException("verificacao falhou (sqlstate " + e.getSQLState() + ")", e);
        }
    }

    /** Ajuste de relogio da fixture (DECLARADO): simula a passagem do tempo numa sessao. */
    protected static void exec(String sql, Object... params) {
        try (Connection c = DB.connectAsSuperuser(); PreparedStatement ps = c.prepareStatement(sql)) {
            for (int i = 0; i < params.length; i++) {
                ps.setObject(i + 1, params[i]);
            }
            ps.execute();
        } catch (java.sql.SQLException e) {
            throw new IllegalStateException("fixture falhou (sqlstate " + e.getSQLState() + "): " + e.getMessage(), e);
        }
    }

    // ------------------------------------------------------------------ fluxos pelo aplicativo

    protected static String json(String... kv) {
        StringBuilder s = new StringBuilder("{");
        for (int i = 0; i < kv.length; i += 2) {
            if (i > 0) {
                s.append(',');
            }
            s.append('"').append(kv[i]).append("\":\"").append(kv[i + 1].replace("\\", "\\\\").replace("\"", "\\\"")).append('"');
        }
        return s.append('}').toString();
    }

    protected static String secretOf(Res enrollment) {
        return enrollment.field("secret");
    }

    /** Proximo codigo ainda nao usado para o segredo (espera o proximo passo de 30 s se preciso). */
    protected static String totp(byte[] secret) {
        String k = Base32.encode(secret);
        while (true) {
            Instant now = Instant.now();
            long current = Totp.step(now);
            long earliest = now.getEpochSecond() % 30 < 25 ? current - 1 : current;
            long candidate = Math.max(earliest, LAST.getOrDefault(k, Long.MIN_VALUE) + 1);
            if (candidate <= current + 1) {
                LAST.put(k, candidate);
                return Totp.code(secret, candidate);
            }
            pause(1000);
        }
    }

    protected Active activate(Provisioned p) {
        App a = new App();
        Res r = a.post(AdminController.ACTIVATION, json("email", p.email(), "activationCode", p.activationCode()));
        enforce(r.status() == 200, "ativacao: " + r);
        a.token = r.field("token");
        enforce(a.post(AdminController.ACTIVATION_PASSWORD, json("password", ADMIN_PASSWORD)).status() == 204, "senha da ativacao");
        Res e = a.post(AdminController.ENROLLMENT, null);
        enforce(e.status() == 200, "cadastro do fator: " + e);
        byte[] secret = Base32.decode(secretOf(e));
        Res c = a.post(AdminController.ENROLLMENT_CONFIRM, json("code", totp(secret)));
        enforce(c.status() == 200, "confirmacao do fator: " + c);
        return new Active(p.id(), p.email(), secret, c.list("recoveryCodes"));
    }

    protected Active newActiveAdmin(List<String> permissions) {
        return activate(provision(uniqueEmail("adm"), permissions));
    }

    /** Login completo (senha + TOTP) num cliente novo; devolve o cliente com o token da sessao completa. */
    protected App login(Active adm) {
        App a = new App();
        Res r = a.post(AdminController.LOGIN, json("email", adm.email(), "password", ADMIN_PASSWORD));
        enforce(r.status() == 200, "login: " + r);
        a.token = r.field("token");
        Res m = a.post(AdminController.MFA, json("code", totp(adm.secret())));
        enforce(m.status() == 200, "mfa: " + m);
        a.token = m.field("token");
        return a;
    }
}
