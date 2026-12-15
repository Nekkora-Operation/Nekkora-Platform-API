package com.nekkora.platform;

import static org.assertj.core.api.Assertions.assertThat;

import java.io.IOException;
import java.io.Reader;
import java.lang.reflect.Method;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Map;
import java.util.Set;
import java.util.TreeSet;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

import org.junit.jupiter.api.Test;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PostMapping;
import org.yaml.snakeyaml.Yaml;

import com.nekkora.platform.web.AccessAdminController;
import com.nekkora.platform.web.InvitationAcceptController;

/**
 * Contrato publicado das rotas de acesso (023): as rotas mapeadas por {@link AccessAdminController} e
 * {@link InvitationAcceptController} (metodo + caminho) sao EXATAMENTE as publicadas no OpenAPI, com os codigos que os
 * testes HTTP exercitam e a seguranca do contexto; toda referencia {@code #/components/...} do arquivo resolve.
 */
class AccessContractTest {

    @SuppressWarnings("unchecked")
    private static Map<String, Object> spec() throws IOException {
        try (Reader r = Files.newBufferedReader(Path.of("../openapi/nekkora-api-v1.yaml"))) {
            return new Yaml().load(r);
        }
    }

    @Test
    @SuppressWarnings("unchecked")
    void rotasDeAcessoSaoAsPublicadasComOsCodigosEASeguranca() throws IOException {
        Set<String> mapeadas = new TreeSet<>();
        for (Class<?> c : new Class<?>[] { AccessAdminController.class, InvitationAcceptController.class }) {
            for (Method m : c.getDeclaredMethods()) {
                if (m.getAnnotation(PostMapping.class) != null) {
                    for (String p : m.getAnnotation(PostMapping.class).value()) {
                        mapeadas.add("post " + p);
                    }
                }
                if (m.getAnnotation(GetMapping.class) != null) {
                    for (String p : m.getAnnotation(GetMapping.class).value()) {
                        mapeadas.add("get " + p);
                    }
                }
            }
        }
        Map<String, Object> paths = (Map<String, Object>) spec().get("paths");
        Set<String> publicadas = new TreeSet<>();
        for (Map.Entry<String, Object> e : paths.entrySet()) {
            boolean acesso = e.getKey().equals(InvitationAcceptController.ACCEPT) || e.getKey().equals(InvitationAcceptController.PREVIEW) || e.getKey().matches("/api/v1/o/\\{org}/(invitations|role-assignments).*")
                    || e.getKey().matches("/api/v1/o/\\{org}/users/\\{user}/(roles|membership/revoke)")
                    || e.getKey().matches("/api/v1/o/\\{org}/client-grants(/\\{grant}/(approve|renew|renew/approve|review))?");
            if (!acesso) {
                continue;
            }
            for (String method : ((Map<String, Object>) e.getValue()).keySet()) {
                if (!(e.getKey().equals("/api/v1/o/{org}/client-grants") && method.equals("get"))) {   // a lista e da GAP-03
                    publicadas.add(method + " " + e.getKey());
                }
            }
        }
        assertThat(mapeadas).as("rotas dos controllers = rotas publicadas").isEqualTo(publicadas).hasSize(16);   // 071: + a previa do convite (primeiro acesso)

        Map<String, Set<String>> exercitados = Map.ofEntries(
                Map.entry("post /api/v1/o/{org}/invitations", Set.of("201", "400", "403", "404", "409")),
                Map.entry("post /api/v1/o/{org}/invitations/{invitation}/resend", Set.of("201", "409")),
                Map.entry("post /api/v1/o/{org}/invitations/{invitation}/revoke", Set.of("204", "404", "409")),
                Map.entry("post /api/v1/invitations/accept", Set.of("200", "404", "409")),
                Map.entry("post /api/v1/o/{org}/users/{user}/roles", Set.of("200", "403", "404")),
                Map.entry("post /api/v1/o/{org}/role-assignments/{assignment}/replace", Set.of("200", "400")),
                Map.entry("post /api/v1/o/{org}/users/{user}/membership/revoke", Set.of("204", "403")),
                Map.entry("post /api/v1/o/{org}/client-grants", Set.of("201", "400", "404", "409")),
                Map.entry("post /api/v1/o/{org}/client-grants/{grant}/approve", Set.of("200", "403", "409")),
                Map.entry("post /api/v1/o/{org}/client-grants/{grant}/renew", Set.of("202", "400", "409")),
                Map.entry("post /api/v1/o/{org}/client-grants/{grant}/renew/approve", Set.of("200", "403", "409")),
                Map.entry("post /api/v1/o/{org}/client-grants/{grant}/review", Set.of("200", "409")));
        for (Map.Entry<String, Set<String>> e : exercitados.entrySet()) {
            String[] mp = e.getKey().split(" ", 2);
            Map<String, Object> o = (Map<String, Object>) ((Map<String, Object>) paths.get(mp[1])).get(mp[0]);
            assertThat(((Map<String, Object>) o.get("responses")).keySet()).as(e.getKey()).containsAll(e.getValue()).contains("429", "503");
            String security = o.get("security").toString();
            if (mp[1].equals(InvitationAcceptController.ACCEPT)) {
                assertThat(security).as("aceite: sessao de identidade e CSRF").contains("identitySessionCookie").contains("csrfHeader");
            } else {
                assertThat(security).as(e.getKey() + ": sessao de organizacao e CSRF").contains("sessionCookie").contains("csrfHeader");
            }
        }
    }

    @Test
    @SuppressWarnings("unchecked")
    void todaReferenciaDoArquivoResolveEOsCodigosDeErroNovosEstaoNoEsquema() throws IOException {
        Map<String, Object> spec = spec();
        Map<String, Object> components = (Map<String, Object>) spec.get("components");
        String texto = Files.readString(Path.of("../openapi/nekkora-api-v1.yaml"));
        Matcher m = Pattern.compile("#/components/(\\w+)/(\\w+)").matcher(texto);
        Set<String> faltando = new TreeSet<>();
        while (m.find()) {
            Map<String, Object> grupo = (Map<String, Object>) components.get(m.group(1));
            if (grupo == null || !grupo.containsKey(m.group(2))) {
                faltando.add(m.group());
            }
        }
        assertThat(faltando).as("referencias sem destino").isEmpty();
        Map<String, Object> error = (Map<String, Object>) ((Map<String, Object>) components.get("schemas")).get("Error");
        String codigos = error.get("properties").toString();
        // motivos do canal do Agent (T06, T13 e execucao remota T01a) sao publicados no contrato da maquina (GatewayContractTest), nao neste
        Set<com.nekkora.core.web.ApiError> soDaMaquina = Set.of(com.nekkora.core.web.ApiError.PAIRING_CODE_FOR_ROTATION,
                com.nekkora.core.web.ApiError.ROTATION_CODE_FOR_PAIRING, com.nekkora.core.web.ApiError.LINK_ENDED_BY_MACHINE,
                com.nekkora.core.web.ApiError.LINK_ENDED_BY_ADMINISTRATION,
                // PLATFORM-CLIENT-EXECUCAO-REMOTA-001 T01a: recusas do resgate e do recebimento, so no canal da maquina
                com.nekkora.core.web.ApiError.REMOTE_CODE_WITHOUT_ENABLEMENT, com.nekkora.core.web.ApiError.CODE_NOT_FOR_REMOTE_EXECUTION,
                com.nekkora.core.web.ApiError.REMOTE_EXECUTION_NOT_ENABLED, com.nekkora.core.web.ApiError.CREDENTIAL_RENEWAL_NOT_DUE,
                // T02: o token ou a epoca da atribuicao e a transicao de estado sao do canal da maquina
                com.nekkora.core.web.ApiError.REMOTE_ATTEMPT_STALE, com.nekkora.core.web.ApiError.REMOTE_ATTEMPT_TRANSITION,
                // T03: o pacote da tentativa, baixado so pela maquina
                com.nekkora.core.web.ApiError.REMOTE_PACKAGE_UNAVAILABLE,
                // T03b: o envio de resultados e so da maquina (a leitura pelas pessoas usa remote_result_unavailable, publicado)
                com.nekkora.core.web.ApiError.REMOTE_RESULT_CONFLICT, com.nekkora.core.web.ApiError.REMOTE_RESULT_LIMIT,
                // T05: os registros sao enviados so pelo canal da maquina
                com.nekkora.core.web.ApiError.REMOTE_LOG_CONFLICT, com.nekkora.core.web.ApiError.REMOTE_LOG_LIMIT,
                // AMBIENTE-PYTHON-001: a resposta da resolucao e o relatorio do preparo sao so do canal da maquina
                com.nekkora.core.web.ApiError.MANAGED_ENVIRONMENT_RESOLUTION_CLOSED, com.nekkora.core.web.ApiError.MANAGED_ENVIRONMENT_REPORT_CONFLICT);
        // NEKKORA-ADMIN-001: motivos da API administrativa, publicados no contrato administrativo (nekkora-admin-v1.yaml, AdminContractTest)
        Set<com.nekkora.core.web.ApiError> soDoAdministrativo = Set.of(com.nekkora.core.web.ApiError.ADMIN_SESSION_ENDED,
                com.nekkora.core.web.ApiError.ADMIN_MFA_ENROLLMENT_REQUIRED, com.nekkora.core.web.ApiError.ADMIN_PERMISSION_REQUIRED,
                // ADMIN-003: publicados no contrato administrativo (nekkora-admin-v1.yaml)
                com.nekkora.core.web.ApiError.ADMIN_RECOVERY_DISABLED, com.nekkora.core.web.ApiError.ADMIN_RECOVERY_EMAIL_UNVERIFIED,
                com.nekkora.core.web.ApiError.ADMIN_RECOVERY_ACCOUNT_INACTIVE, com.nekkora.core.web.ApiError.ADMIN_RECOVERY_NO_PASSWORD,
                // ADMIN-004
                com.nekkora.core.web.ApiError.ADMIN_LICENSES_DISABLED, com.nekkora.core.web.ApiError.ADMIN_LICENSE_ORGANIZATION_SUSPENDED,
                com.nekkora.core.web.ApiError.ADMIN_LICENSE_ORGANIZATION_CLOSED, com.nekkora.core.web.ApiError.ADMIN_LICENSE_ORGANIZATION_HELD, com.nekkora.core.web.ApiError.ADMIN_LICENSE_OPERATION_CONFLICT, com.nekkora.core.web.ApiError.ADMIN_LICENSE_ALREADY_ENDED,
                com.nekkora.core.web.ApiError.ADMIN_LICENSE_END_DISABLED,
                // ADMIN-005
                com.nekkora.core.web.ApiError.ADMIN_ORGANIZATION_APPROVAL_DISABLED, com.nekkora.core.web.ApiError.ADMIN_ORGANIZATION_ALREADY_APPROVED,
                com.nekkora.core.web.ApiError.ADMIN_ORGANIZATION_NOT_ELIGIBLE, com.nekkora.core.web.ApiError.ADMIN_ORGANIZATION_APPROVAL_OPERATION_CONFLICT);
        for (com.nekkora.core.web.ApiError e : com.nekkora.core.web.ApiError.values()) {
            assertThat(codigos).as("codigo de erro publicado: " + e.code()).contains(e.code());
            if (e.reason() != null && !soDaMaquina.contains(e) && !soDoAdministrativo.contains(e)) {
                assertThat(codigos).as("motivo de erro publicado: " + e.reason()).contains(e.reason());
            }
        }
    }
}
