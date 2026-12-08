package com.nekkora.platform.adminapi;

import static org.assertj.core.api.Assertions.assertThat;

import java.net.URI;
import java.net.http.HttpRequest;
import java.util.List;
import java.util.UUID;

import org.junit.jupiter.api.Test;

/**
 * NEKKORA-ADMIN-004: com a chave {@code nekkora.admin.licencas} DESLIGADA (padrao), as rotas de licencas recusam com 409
 * admin_licenses_disabled DEPOIS da permissao, sem conceder nem registrar nada.
 */
class AdminLicensesDisabledIT extends AdminTestSupport {

    @Test
    void chaveDesligadaRecusaTodasAsRotasSemGravar() {
        Org o = newOrganization();
        App a = login(newActiveAdmin(List.of("admin.licenses.read", "admin.licenses.write")));
        Res esperado = new Res(409, "{\"error\":\"conflict\",\"reason\":\"admin_licenses_disabled\"}");
        assertThat(a.post(AdminController.LICENSE_ORGANIZATIONS, json("query", ""))).isEqualTo(esperado);
        assertThat(a.get(AdminController.LICENSE_LIST.replace("{id}", o.id().toString()))).isEqualTo(esperado);
        assertThat(a.get(AdminController.LICENSE_GRANT_RESULT.replace("{operation}", UUID.randomUUID().toString()))).isEqualTo(esperado);
        Res r = a.send(HttpRequest.newBuilder(URI.create("http://localhost:" + a.basePort + AdminController.LICENSE_GRANT.replace("{id}", o.id().toString())))
                .header("Content-Type", "application/json").header(AdminController.OPERATION_HEADER, UUID.randomUUID().toString())
                .POST(HttpRequest.BodyPublishers.ofString("{\"quantity\":1,\"months\":1,\"reason\":\"Justificativa suficiente\"}")));
        assertThat(r).isEqualTo(esperado);
        assertThat(value("SELECT count(*) FROM organization_licenses WHERE organization_id = ?", o.id())).isEqualTo("0");
        assertThat(value("SELECT count(*) FROM license_admin_grants WHERE organization_id = ?", o.id())).isEqualTo("0");
        // sem permissao, a recusa continua sendo a de permissao (a chave nao revela nada antes)
        App outro = login(newActiveAdmin(List.of("admin.users.read")));
        assertThat(outro.post(AdminController.LICENSE_ORGANIZATIONS, json("query", "")).status()).isEqualTo(403);
    }
}
