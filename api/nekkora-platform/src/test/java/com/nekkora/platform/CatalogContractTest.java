package com.nekkora.platform;

import static org.assertj.core.api.Assertions.assertThat;

import java.io.IOException;
import java.io.Reader;
import java.lang.reflect.Method;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeSet;

import org.junit.jupiter.api.Test;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PostMapping;
import org.yaml.snakeyaml.Yaml;

import com.nekkora.platform.access.PermissionCatalog;
import com.nekkora.platform.web.CatalogController;

/**
 * CATALOGO-SALDO-001 (E1): as rotas do {@link CatalogController} sao EXATAMENTE as publicadas sob /catalog e /demands, e os
 * limites das listas de permissao do contrato acompanham o catalogo da aplicacao. (No laboratorio, o maxItems antigo - 24/14 - fez
 * a Web recusar a resposta de permissoes do ORG_ADMIN, que passou a ter 25: este teste impede a divergencia.)
 */
class CatalogContractTest {

    @SuppressWarnings("unchecked")
    private static Map<String, Object> spec() throws IOException {
        try (Reader r = Files.newBufferedReader(Path.of("../openapi/nekkora-api-v1.yaml"))) {
            return new Yaml().load(r);
        }
    }

    @SuppressWarnings("unchecked")
    private static Map<String, Object> map(Map<String, Object> m, String... keys) {
        Map<String, Object> cur = m;
        for (String k : keys) {
            cur = (Map<String, Object>) cur.get(k);
        }
        return cur;
    }

    @Test
    @SuppressWarnings("unchecked")
    void rotasPublicadasSaoAsDoController() throws IOException {
        Set<String> mapeadas = new TreeSet<>();
        for (Method m : CatalogController.class.getDeclaredMethods()) {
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
        Set<String> publicadas = new TreeSet<>();
        for (Map.Entry<String, Object> e : map(spec(), "paths").entrySet()) {
            if (e.getKey().matches("/api/v1/o/\\{org}/(catalog|demands)(/.*)?")) {
                for (String verb : ((Map<String, Object>) e.getValue()).keySet()) {
                    publicadas.add(verb + " " + e.getKey());
                }
            }
        }
        assertThat(mapeadas).hasSize(8).isEqualTo(publicadas);
    }

    @Test
    @SuppressWarnings("unchecked")
    void limitesDasPermissoesAcompanhamOCatalogo() throws IOException {
        Map<String, Object> schemas = map(spec(), "components", "schemas");
        int todas = PermissionCatalog.permissions().size();
        int deAmbiente = PermissionCatalog.permissions(PermissionCatalog.Scope.WORKSPACE).size();
        Map<String, Object> props = map(schemas, "MyPermissions", "properties");
        assertThat(map(props, "organization", "properties", "permissions").get("maxItems")).isEqualTo(todas);
        assertThat(map(props, "allWorkspaces", "properties", "permissions").get("maxItems")).isEqualTo(deAmbiente);
        assertThat(map(schemas, "WorkspacePermissions", "properties", "permissions").get("maxItems")).isEqualTo(deAmbiente);
        assertThat(new TreeSet<>((List<String>) map(schemas, "WorkspacePermissionCode").get("enum")))
                .isEqualTo(PermissionCatalog.permissions(PermissionCatalog.Scope.WORKSPACE));
        assertThat(new TreeSet<>((List<String>) map(schemas, "OrganizationOnlyPermissionCode").get("enum")))
                .isEqualTo(PermissionCatalog.permissions(PermissionCatalog.Scope.ORGANIZATION));
    }
}
