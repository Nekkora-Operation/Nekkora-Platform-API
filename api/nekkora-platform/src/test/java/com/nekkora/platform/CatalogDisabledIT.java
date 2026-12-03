package com.nekkora.platform;

import static org.assertj.core.api.Assertions.assertThat;

import java.util.UUID;

import org.junit.jupiter.api.Test;

import com.nekkora.core.testsupport.BrowserClient;

import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;

/**
 * CATALOGO-SALDO-001 (E1): com a chave NEKKORA_CATALOGO no padrao (desligada), /me diz catalogAvailable=false e todas as rotas do
 * catalogo e das demandas respondem 404 catalog_unavailable - nada e lido nem gravado.
 */
class CatalogDisabledIT extends PlatformTestBase {

    private static final JsonMapper JSON = JsonMapper.builder().build();

    @Test
    void chaveDesligadaPorPadrao() {
        Org o = newOrganization();
        UUID ws = newWorkspace(o, newClient(o));
        BrowserClient a = browser();
        firstLogin(a, o.id(), new TestUser(o.adminId(), o.adminEmail(), PASSWORD.toCharArray()));
        String base = "/api/v1/o/" + o.id();
        assertThat(JSON.readTree(a.get(base + "/me").body()).get("catalogAvailable").asBoolean()).isFalse();
        UUID any = UUID.randomUUID();
        for (BrowserClient.Response r : new BrowserClient.Response[] {a.get(base + "/catalog/offers"), a.get(base + "/catalog/offers/" + any),
                a.get(base + "/demands/workspaces"), a.get(base + "/demands"), a.get(base + "/demands/" + any), a.get(base + "/demands/by-key/" + any),
                a.post(base + "/demands", "{\"requestKey\":\"" + any + "\",\"offerId\":\"" + any + "\",\"offerVersion\":1,\"workspaceId\":\"" + ws
                        + "\",\"title\":\"Titulo valido\",\"description\":\"Descricao valida com mais de vinte caracteres.\"}"),
                a.post(base + "/demands/" + any + "/cancel", null)}) {
            assertThat(r.status()).as(r.body()).isEqualTo(404);
            JsonNode b = JSON.readTree(r.body());
            assertThat(b.get("reason").asString()).isEqualTo("catalog_unavailable");
        }
    }
}
