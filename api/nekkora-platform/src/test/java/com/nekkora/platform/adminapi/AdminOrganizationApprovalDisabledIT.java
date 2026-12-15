package com.nekkora.platform.adminapi;

import static org.assertj.core.api.Assertions.assertThat;

import java.net.URI;
import java.net.http.HttpRequest;
import java.util.List;
import java.util.UUID;

import org.junit.jupiter.api.Test;

/**
 * NEKKORA-ADMIN-005: com a chave {@code nekkora.admin.aprovacao-organizacoes} DESLIGADA (padrao), as rotas de aprovacao recusam com
 * 409 admin_organization_approval_disabled DEPOIS da permissao, sem aprovar nem registrar nada, e a ficha nao oferece a acao.
 */
class AdminOrganizationApprovalDisabledIT extends AdminTestSupport {

    @Test
    void chaveDesligadaRecusaAsRotasSemGravarEAFichaNaoOfereceAAcao() {
        Org o = newOrganization();
        App a = login(newActiveAdmin(List.of("admin.users.read", "admin.organizations.approve")));
        Res esperado = new Res(409, "{\"error\":\"conflict\",\"reason\":\"admin_organization_approval_disabled\"}");
        Res r = a.send(HttpRequest.newBuilder(URI.create("http://localhost:" + a.basePort
                        + AdminController.ORGANIZATION_APPROVAL.replace("{id}", o.id().toString())))
                .header("Content-Type", "application/json").header(AdminController.OPERATION_HEADER, UUID.randomUUID().toString())
                .POST(HttpRequest.BodyPublishers.ofString("{\"reason\":\"Justificativa suficiente do teste\"}")));
        assertThat(r).isEqualTo(esperado);
        assertThat(a.get(AdminController.ORGANIZATION_APPROVAL_RESULT.replace("{operation}", UUID.randomUUID().toString()))).isEqualTo(esperado);
        assertThat(value("SELECT state FROM ops_activation.organization_states WHERE organization_id = ?", o.id())).isEqualTo("1");
        assertThat(value("SELECT count(*) FROM organization_admin_approvals WHERE organization_id = ?", o.id())).isEqualTo("0");
        assertThat(value("SELECT count(*) FROM admin_events WHERE event_type = 'organizacao_aprovada' AND detail ->> 'organizacao' = ?", o.id().toString()))
                .isEqualTo("0");

        // a ficha mostra a situacao, mas nao oferece a acao nem a capacidade
        UUID pessoa = UUID.randomUUID();
        exec("INSERT INTO identities (identity_id, email, display_name, status) VALUES (?, ?, 'Pessoa Chave Desligada', 1)", pessoa,
                "desligada-" + pessoa.toString().substring(0, 8) + "@cliente.test");
        exec("INSERT INTO identity_users (identity_id, user_id, link_channel) VALUES (?, ?, 'convite')", pessoa, o.adminId());
        Res f = a.send(HttpRequest.newBuilder(URI.create("http://localhost:" + a.basePort + AdminController.USER.replace("{id}", pessoa.toString())))
                .header(AdminController.OPERATION_HEADER, UUID.randomUUID().toString()).GET());
        assertThat(f.status()).as(f.body()).isEqualTo(200);
        assertThat(f.body()).contains("\"organizationApprovalAvailable\":false").contains("\"organizationApprovalCapacity\":null")
                .contains("\"state\":\"awaiting\"");

        // sem permissao, a recusa continua sendo a de permissao (a chave nao revela nada antes)
        App outro = login(newActiveAdmin(List.of("admin.users.read")));
        assertThat(outro.get(AdminController.ORGANIZATION_APPROVAL_RESULT.replace("{operation}", UUID.randomUUID().toString())).status()).isEqualTo(403);
    }
}
