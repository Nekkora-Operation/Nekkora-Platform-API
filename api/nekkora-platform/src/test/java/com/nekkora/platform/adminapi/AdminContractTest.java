package com.nekkora.platform.adminapi;

import static org.assertj.core.api.Assertions.assertThat;

import java.io.IOException;
import java.io.Reader;
import java.lang.reflect.Method;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Map;
import java.util.Set;
import java.util.TreeSet;

import org.junit.jupiter.api.Test;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PostMapping;
import org.yaml.snakeyaml.Yaml;

/**
 * NEKKORA-ADMIN-001: as rotas do {@link AdminController} sao EXATAMENTE as publicadas em {@code openapi/nekkora-admin-v1.yaml}, e
 * nenhuma delas cadastra administrador ou permissao. As rotas administrativas nao aparecem no contrato da Platform.
 */
class AdminContractTest {

    @SuppressWarnings("unchecked")
    private static Map<String, Object> spec(String file) throws IOException {
        try (Reader r = Files.newBufferedReader(Path.of("../openapi/" + file))) {
            return new Yaml().load(r);
        }
    }

    @Test
    @SuppressWarnings("unchecked")
    void rotasPublicadasSaoAsDoController() throws IOException {
        Set<String> mapped = new TreeSet<>();
        for (Method m : AdminController.class.getDeclaredMethods()) {
            if (m.getAnnotation(PostMapping.class) != null) {
                for (String p : m.getAnnotation(PostMapping.class).value()) {
                    mapped.add("post " + p);
                }
            }
            if (m.getAnnotation(GetMapping.class) != null) {
                for (String p : m.getAnnotation(GetMapping.class).value()) {
                    mapped.add("get " + p);
                }
            }
        }
        Set<String> published = new TreeSet<>();
        for (Map.Entry<String, Object> e : ((Map<String, Object>) spec("nekkora-admin-v1.yaml").get("paths")).entrySet()) {
            for (String verb : ((Map<String, Object>) e.getValue()).keySet()) {
                published.add(verb + " " + e.getKey());
            }
        }
        assertThat(mapped).hasSize(26).isEqualTo(published);
        // nenhuma rota cadastra administrador, convite ou permissao (so o procedimento operacional): segmentos DEPOIS do prefixo
        Set<String> proibidos = Set.of("admin", "admins", "administrators", "users", "provision", "provisioning", "signup", "register",
                "invitation", "invitations", "invite", "permissions", "grants", "roles");
        for (String r : mapped) {
            String resto = r.substring(r.indexOf(AdminController.PREFIX) + AdminController.PREFIX.length());
            assertThat(Set.of(resto.split("/"))).as(r).doesNotContainAnyElementsOf(proibidos);
        }
        assertThat(((Map<String, Object>) spec("nekkora-api-v1.yaml").get("paths")).keySet()).noneMatch(p -> p.startsWith("/api/admin"));
    }

    /** Os motivos de erro da API administrativa estao no contrato administrativo (e nao no da Platform: AccessContractTest). */
    @Test
    @SuppressWarnings("unchecked")
    void motivosDeErroAdministrativosEstaoNoContrato() throws IOException {
        Map<String, Object> error = (Map<String, Object>) ((Map<String, Object>) ((Map<String, Object>) spec("nekkora-admin-v1.yaml")
                .get("components")).get("schemas")).get("Error");
        Map<String, Object> props = (Map<String, Object>) error.get("properties");
        java.util.List<String> reasons = (java.util.List<String>) ((Map<String, Object>) props.get("reason")).get("enum");
        java.util.List<String> codes = (java.util.List<String>) ((Map<String, Object>) props.get("error")).get("enum");
        for (com.nekkora.core.web.ApiError e : Set.of(com.nekkora.core.web.ApiError.ADMIN_SESSION_ENDED,
                com.nekkora.core.web.ApiError.ADMIN_MFA_ENROLLMENT_REQUIRED, com.nekkora.core.web.ApiError.ADMIN_PERMISSION_REQUIRED,
                com.nekkora.core.web.ApiError.STEP_UP_REQUIRED, com.nekkora.core.web.ApiError.ADMIN_RECOVERY_DISABLED,
                com.nekkora.core.web.ApiError.ADMIN_RECOVERY_EMAIL_UNVERIFIED, com.nekkora.core.web.ApiError.ADMIN_RECOVERY_ACCOUNT_INACTIVE,
                com.nekkora.core.web.ApiError.ADMIN_RECOVERY_NO_PASSWORD, com.nekkora.core.web.ApiError.ADMIN_LICENSES_DISABLED, com.nekkora.core.web.ApiError.ADMIN_LICENSE_ORGANIZATION_SUSPENDED,
                com.nekkora.core.web.ApiError.ADMIN_LICENSE_ORGANIZATION_CLOSED, com.nekkora.core.web.ApiError.ADMIN_LICENSE_ORGANIZATION_HELD, com.nekkora.core.web.ApiError.ADMIN_LICENSE_OPERATION_CONFLICT, com.nekkora.core.web.ApiError.ADMIN_LICENSE_ALREADY_ENDED,
                com.nekkora.core.web.ApiError.ADMIN_LICENSE_END_DISABLED,
                // ADMIN-005
                com.nekkora.core.web.ApiError.ADMIN_ORGANIZATION_APPROVAL_DISABLED, com.nekkora.core.web.ApiError.ADMIN_ORGANIZATION_ALREADY_APPROVED,
                com.nekkora.core.web.ApiError.ADMIN_ORGANIZATION_NOT_ELIGIBLE, com.nekkora.core.web.ApiError.ADMIN_ORGANIZATION_APPROVAL_OPERATION_CONFLICT)) {
            assertThat(codes).contains(e.code());
            assertThat(reasons).contains(e.reason());
        }
    }
}
