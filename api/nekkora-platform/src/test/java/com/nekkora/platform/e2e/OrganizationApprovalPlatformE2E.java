package com.nekkora.platform.e2e;

import static org.assertj.core.api.Assertions.assertThat;

import java.io.InputStream;
import java.net.URI;
import java.net.http.HttpClient;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.KeyStore;
import java.security.cert.CertificateFactory;
import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.ResultSet;
import java.sql.Statement;
import java.time.Duration;
import java.time.Instant;
import java.util.UUID;

import javax.net.ssl.SSLContext;
import javax.net.ssl.TrustManagerFactory;

import org.junit.jupiter.api.Assumptions;
import org.junit.jupiter.api.Test;

import com.nekkora.core.testsupport.BrowserClient;
import com.nekkora.platform.auth.crypto.Base32;
import com.nekkora.platform.auth.crypto.PasswordHasher;
import com.nekkora.platform.auth.crypto.Totp;

/**
 * NEKKORA-ADMIN-005: a aprovacao vista PELA PLATFORM, entre processos, no laboratorio (nginx -> Platform), sem tocar no Admin. Uma
 * pessoa SINTETICA (FIXTURE DECLARADA, superusuario do banco do laboratorio: identidade confirmada e uma conta nova, sem papel, com
 * vinculo ativo na organizacao) entra pela Platform com senha (e MFA, quando a pilha o exige) e le a situacao da organizacao em
 * /api/v1/me/organizations e em /api/v1/o/{org}/me. Fora do padrao do surefire: pulado sem E2E_BASE.
 *
 * <p>Duas fases, antes e depois da aprovacao feita no executavel do Admin: a primeira cria a pessoa e guarda o necessario para a
 * segunda num arquivo da pasta de segredos do laboratorio ({@code E2E_APROVACAO_ESTADO}); a segunda o le e o apaga.
 * {@code E2E_APROVACAO_ESPERADO}: AGUARDANDO_ATIVACAO ou ATIVADA. {@code E2E_APROVACAO_ORG}: a organizacao.
 */
class OrganizationApprovalPlatformE2E {

    static final String BASE = System.getenv("E2E_BASE");

    @Test
    void aPlatformMostraASituacaoDaOrganizacao() throws Exception {
        Assumptions.assumeTrue(BASE != null, "E2E_BASE ausente: so no laboratorio da ADMIN-005");
        HttpClient http = cliente();
        UUID org = UUID.fromString(System.getenv("E2E_APROVACAO_ORG"));
        String esperado = System.getenv("E2E_APROVACAO_ESPERADO");
        assertThat(esperado).isIn("AGUARDANDO_ATIVACAO", "ATIVADA");
        Path estado = Path.of(System.getenv("E2E_APROVACAO_ESTADO"));

        String email;
        String senha;
        byte[] fator = null;
        BrowserClient s = new BrowserClient(BASE, http);
        s.origin = BASE;
        s.csrf = s.get("/api/v1/csrf").field("csrfToken");
        if (!Files.exists(estado)) {
            // fase 1: a pessoa sintetica, ligada a conta do ORG_ADMIN da organizacao; primeiro fator pelo desafio
            UUID identidade = UUID.randomUUID();
            UUID conta = UUID.randomUUID();
            email = "aprovacao-" + identidade.toString().substring(0, 8) + "@org.test";
            senha = "Aprov#E2e-" + UUID.randomUUID().toString().substring(0, 12);
            PasswordHasher h = new PasswordHasher(new PasswordHasher.Parameters(65536, 3, 1), 1, 1, 5000);
            sql("INSERT INTO identities (identity_id, email, display_name, status) VALUES ('" + identidade + "', '" + email + "', 'Pessoa da Platform (sintética)', 1)",
                    "UPDATE identities SET email_verified_at = now(), status = 2 WHERE identity_id = '" + identidade + "'",
                    "INSERT INTO identity_credentials (identity_id, password_hash) VALUES ('" + identidade + "', '" + h.generate(senha.toCharArray()) + "')",
                    "BEGIN; SELECT set_config('nekkora.organization_id', '" + org + "', true);"
                            + " INSERT INTO users (user_id, organization_id, account_type, email, email_verified_at, status, display_name) VALUES ('"
                            + conta + "', '" + org + "', 1, '" + email + "', now(), 2, 'Pessoa da Platform (sintética)');"
                            + " INSERT INTO organization_memberships (organization_id, user_id, account_type, status) VALUES ('" + org + "', '" + conta + "', 1, 2);"
                            + " COMMIT",
                    "INSERT INTO identity_users (identity_id, user_id, link_channel) VALUES ('" + identidade + "', '" + conta + "', 'convite')");
            BrowserClient.Response l = s.post("/api/v1/auth/login", "{\"email\":\"" + email + "\",\"password\":\"" + senha + "\"}");
            String st = l.field("status");
            System.out.println("aprovacao-platform entrada=" + st);
            assertThat(st).isIn("mfa_enrollment_required", "authenticated");
            s.csrf = l.field("csrfToken");
            if ("mfa_enrollment_required".equals(st)) {
                String uri = s.post("/api/v1/auth/mfa/enroll/start", null).field("otpauthUri");
                fator = Base32.decode(URI.create(uri).getRawQuery().replaceAll(".*secret=([A-Z2-7]+).*", "$1"));
                BrowserClient.Response c = s.post("/api/v1/auth/mfa/enroll/confirm", "{\"code\":\"" + Totp.code(fator, Totp.step(Instant.now())) + "\"}");
                assertThat(c.status()).as(c.body()).isEqualTo(200);
                s.csrf = c.field("csrfToken");
            }
            Files.writeString(estado, email + "\n" + senha + "\n" + (fator == null ? "-" : Base32.encode(fator)) + "\n" + Totp.step(Instant.now()) + "\n",
                    StandardCharsets.UTF_8);
        } else {
            // fase 2: a mesma pessoa entra de novo (senha + codigo do autenticador)
            String[] e = Files.readString(estado, StandardCharsets.UTF_8).split("\n");
            Files.delete(estado);
            email = e[0];
            senha = e[1];
            BrowserClient.Response l = s.post("/api/v1/auth/login", "{\"email\":\"" + email + "\",\"password\":\"" + senha + "\"}");
            s.csrf = l.field("csrfToken");
            if ("-".equals(e[2])) {
                assertThat(l.field("status")).isEqualTo("authenticated");
            } else {
                assertThat(l.field("status")).isEqualTo("mfa_required");
                fator = Base32.decode(e[2]);
                long passo = Math.max(Totp.step(Instant.now()), Long.parseLong(e[3]) + 1);
                while (passo > Totp.step(Instant.now()) + 1) {
                    Thread.sleep(1000);
                }
                BrowserClient.Response v = s.post("/api/v1/auth/mfa/verify", "{\"code\":\"" + Totp.code(fator, passo) + "\"}");
                assertThat(v.status()).as(v.body()).isEqualTo(200);
                s.csrf = v.field("csrfToken");
            }
        }

        // a lista de organizacoes da pessoa e a sessao da organizacao dizem a mesma situacao
        BrowserClient.Response lista = s.get("/api/v1/me/organizations");
        assertThat(lista.status()).isEqualTo(200);
        assertThat(lista.body()).contains("\"organizationId\":\"" + org + "\"");
        String naLista = lista.body().replaceAll("(?s).*\"organizationId\":\"" + org + "\"[^}]*\"activationState\":\"([A-Z_]+)\".*", "$1");
        BrowserClient o = new BrowserClient(BASE, http);
        o.origin = BASE;
        o.cookies().put("__Host-nekkora_id", s.cookies().get("__Host-nekkora_id"));
        o.csrf = s.csrf;
        BrowserClient.Response sessao = o.post("/api/v1/sessions/organization", "{\"organizationId\":\"" + org + "\"}");
        assertThat(sessao.field("status")).isEqualTo("sessao_criada");
        o.csrf = sessao.field("csrfToken");
        BrowserClient.Response me = o.get("/api/v1/o/" + org + "/me");
        assertThat(me.status()).isEqualTo(200);
        String naOrganizacao = me.field("organizationActivationState");
        String limites = valor("SELECT string_agg(c || ':' || l.limit_mode || '/' || coalesce(l.limit_value::text, '-'), ' ' ORDER BY c) FROM generate_series(1, 5) c,"
                + " LATERAL get_effective_resource_limit('" + org + "', c) l");
        System.out.println("aprovacao-platform org=" + org + " lista=" + naLista + " organizacao=" + naOrganizacao + " limites=" + limites);
        assertThat(naLista).isEqualTo(esperado);
        assertThat(naOrganizacao).isEqualTo(esperado);
        if ("ATIVADA".equals(esperado)) {
            assertThat(limites).as("capacidade da aprovacao (D1)").isEqualTo("1:1/50 2:1/5 3:1/50 4:2/- 5:2/-");
        }
    }

    static HttpClient cliente() throws Exception {
        try (InputStream in = Files.newInputStream(Path.of(System.getenv("E2E_CERT")))) {
            KeyStore ks = KeyStore.getInstance(KeyStore.getDefaultType());
            ks.load(null, null);
            ks.setCertificateEntry("e2e", CertificateFactory.getInstance("X.509").generateCertificate(in));
            TrustManagerFactory tmf = TrustManagerFactory.getInstance(TrustManagerFactory.getDefaultAlgorithm());
            tmf.init(ks);
            SSLContext ssl = SSLContext.getInstance("TLS");
            ssl.init(null, tmf.getTrustManagers(), null);
            return HttpClient.newBuilder().sslContext(ssl).connectTimeout(Duration.ofSeconds(5)).followRedirects(HttpClient.Redirect.NEVER).build();
        }
    }

    static void sql(String... commands) throws Exception {
        try (Connection c = DriverManager.getConnection(System.getenv("E2E_PG_URL"), "nekkora", System.getenv("E2E_PG_SUPER_SENHA"));
             Statement st = c.createStatement()) {
            for (String s : commands) {
                st.execute(s);
            }
        }
    }

    static String valor(String q) throws Exception {
        try (Connection c = DriverManager.getConnection(System.getenv("E2E_PG_URL"), "nekkora", System.getenv("E2E_PG_SUPER_SENHA"));
             Statement st = c.createStatement(); ResultSet rs = st.executeQuery(q)) {
            return rs.next() ? rs.getString(1) : null;
        }
    }
}
