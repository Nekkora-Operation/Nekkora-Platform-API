package com.nekkora.platform.adminapi;

import static org.assertj.core.api.Assertions.assertThat;

import java.net.URI;
import java.net.http.HttpRequest;
import java.util.List;
import java.util.UUID;

import org.junit.jupiter.api.Test;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;

import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;

/**
 * NEKKORA-ADMIN-004 (producao, decisao da titular em 10/12): concessao LIGADA ({@code nekkora.admin.licencas}) e ENCERRAMENTO
 * DESLIGADO ({@code nekkora.admin.licencas.encerramento}, padrao). A concessao e a consulta funcionam; a lista informa
 * {@code endEnabled=false}; o encerramento e o resultado dele recusam com 409 admin_license_end_disabled depois das permissoes, sem
 * encerrar, sem registrar e sem gastar numero de chamado. Dados sinteticos.
 */
class AdminLicenseEndDisabledIT extends AdminTestSupport {

    private static final JsonMapper JSON = JsonMapper.builder().build();
    private static final List<String> RW = List.of("admin.licenses.read", "admin.licenses.write");
    private static final String DESLIGADO = "{\"error\":\"conflict\",\"reason\":\"admin_license_end_disabled\"}";

    @DynamicPropertySource
    static void licencas(DynamicPropertyRegistry r) {
        r.add("nekkora.admin.licencas.enabled", () -> "true");
    }

    private static Res post(App a, String path, String op, String body) {
        return a.send(HttpRequest.newBuilder(URI.create("http://localhost:" + a.basePort + path))
                .header("Content-Type", "application/json").header(AdminController.OPERATION_HEADER, op)
                .POST(HttpRequest.BodyPublishers.ofString(body)));
    }

    private static Res conceder(App a, UUID org) {
        return post(a, AdminController.LICENSE_GRANT.replace("{id}", org.toString()), UUID.randomUUID().toString(),
                "{\"quantity\":1,\"months\":1,\"reason\":\"Cliente sintetico pediu uma licenca pelo suporte\"}");
    }

    private static long count(String sql, Object... params) {
        return Long.parseLong(value(sql, params));
    }

    @Test
    void concessaoEConsultaFuncionamEEncerramentoRecusaSemGravarNemGastarChamado() {
        Org o = newOrganization();
        App a = login(newActiveAdmin(RW));

        Res g1 = conceder(a, o.id());
        assertThat(g1.status()).as(g1.body()).isEqualTo(200);
        JsonNode b1 = JSON.readTree(g1.body());
        String licenca = b1.get("licenses").get(0).get("id").asString();
        long chamado1 = Long.parseLong(b1.get("ticket").asString().substring(4));

        Res l = a.get(AdminController.LICENSE_LIST.replace("{id}", o.id().toString()));
        assertThat(l.status()).as(l.body()).isEqualTo(200);
        JsonNode lista = JSON.readTree(l.body());
        assertThat(lista.get("endEnabled").asBoolean(true)).isFalse();
        assertThat(lista.get("summary").get("available").asLong()).isEqualTo(1);

        String op = UUID.randomUUID().toString();
        Res e = post(a, AdminController.LICENSE_END.replace("{id}", o.id().toString()).replace("{license}", licenca), op,
                "{\"reason\":\"Cliente sintetico pediu para encerrar a licenca\"}");
        assertThat(e).isEqualTo(new Res(409, DESLIGADO));
        assertThat(a.get(AdminController.LICENSE_END_RESULT.replace("{operation}", op))).isEqualTo(new Res(409, DESLIGADO));

        // nada encerrado nem registrado
        assertThat(count("SELECT count(*) FROM organization_licenses WHERE organization_id = ? AND ended_at IS NOT NULL", o.id())).isZero();
        assertThat(count("SELECT count(*) FROM license_admin_ends WHERE organization_id = ?", o.id())).isZero();
        assertThat(count("SELECT count(*) FROM organization_license_acts WHERE organization_id = ? AND act = 3", o.id())).isZero();
        assertThat(count("SELECT count(*) FROM admin_events WHERE event_type = 'licenca_encerrada' AND detail ->> 'organizacao' = ?",
                o.id().toString())).isZero();

        // o numero do chamado nao foi gasto: a proxima concessao (de qualquer administrador) usa o seguinte
        Res g2 = conceder(a, o.id());
        assertThat(g2.status()).as(g2.body()).isEqualTo(200);
        assertThat(Long.parseLong(JSON.readTree(g2.body()).get("ticket").asString().substring(4))).isEqualTo(chamado1 + 1);

        // sem a permissao de escrita, a recusa continua sendo a de permissao (a chave nao revela nada antes)
        App leitura = login(newActiveAdmin(List.of("admin.licenses.read")));
        Res p = post(leitura, AdminController.LICENSE_END.replace("{id}", o.id().toString()).replace("{license}", licenca),
                UUID.randomUUID().toString(), "{\"reason\":\"Cliente sintetico pediu para encerrar a licenca\"}");
        assertThat(p.status()).isEqualTo(403);
        assertThat(JSON.readTree(leitura.get(AdminController.LICENSE_LIST.replace("{id}", o.id().toString())).body())
                .get("endEnabled").asBoolean(true)).isFalse();
    }
}
