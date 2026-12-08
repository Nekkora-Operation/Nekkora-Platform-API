package com.nekkora.platform;

import static org.assertj.core.api.Assertions.assertThat;

import java.sql.Connection;
import java.sql.ResultSet;
import java.sql.Statement;
import java.util.List;
import java.util.UUID;

import org.junit.jupiter.api.Test;

import com.nekkora.core.testsupport.BrowserClient;

import tools.jackson.databind.JsonNode;

/**
 * NEKKORA-ADMIN-004: as licencas criadas pela concessao administrativa (085) sao licencas comuns do modelo atual para a Platform:
 * aparecem como contratadas e livres para o administrador da organizacao, nascem sem vinculo, e o vinculo normal (rota da
 * Platform, com confirmacao reforcada) consome uma. A concessao e feita pela funcao de dominio, como o dono administrativo a chama
 * (a rota administrativa tem os seus proprios testes: AdminLicensesIT). O ENCERRAMENTO pelo Admin (ajuste de 08/12) tem o efeito do
 * ato 3: a Platform mostra a licenca encerrada, o vinculo deixa de consumir, e no modelo por licenca a automacao passa a
 * LICENSE_REQUIRED para trabalho NOVO; o que foi admitido antes do encerramento continua coberto naquele instante. Dados sinteticos.
 */
class AdminGrantedLicensesIT extends ReadRoutesSupport {

    private static String one(String sql) throws Exception {
        try (Connection c = DB.connectAsSuperuser(); Statement st = c.createStatement(); ResultSet rs = st.executeQuery(sql)) {
            return rs.next() ? rs.getString(1) : null;
        }
    }

    private static String admin;

    /** Administrador interno provisionado pelo procedimento operacional (como o migrador) e a concessao pela funcao de dominio. */
    private static String conceder(UUID org, int quantidade) throws Exception {
        String email = "adm-" + UUID.randomUUID().toString().substring(0, 8) + "@admin.nekkora.test";
        DB.asSuperuser("SET ROLE migrador_nekkora", "SELECT public.admin_op_provision('" + email + "', 'Pessoa Admin de teste', "
                + "ARRAY['admin.licenses.read','admin.licenses.write'], '" + (UUID.randomUUID().toString() + UUID.randomUUID()).replace("-", "") + "', 'Executor de teste', 'CH-TESTE-1', "
                + "'Provisionamento sintetico do teste', 'teste')");
        admin = one("SELECT admin_id FROM admin_identities WHERE email = '" + email + "'");
        String op = UUID.randomUUID().toString();
        try (Connection c = DB.connectAsSuperuser(); Statement st = c.createStatement()) {
            st.execute("SET ROLE nekkora_admin_owner");
            st.execute("SELECT public.license_admin_grant('" + admin + "', gen_random_uuid(), 'desenvolvimento', '" + op + "', '" + org + "', "
                    + quantidade + ", 1, 'Concessao sintetica do teste da Platform', 'SUP-900001')");
        }
        return op;
    }

    @Test
    void licencasDoAdminAparecemLivresNaPlatformEOVinculoNormalConsomeUma() throws Exception {
        Org o = newOrganization();
        UUID m = o.adminMembership();
        UUID w = AccessFixtures.namedWorkspace(o.id(), "Financeiro", 1);
        UUID automacao = ProductFixtures.automation(o.id(), w, null, "Conciliacao", m);
        conceder(o.id(), 2);
        BrowserClient admin = admin(o);

        JsonNode s = get(admin, path(o.id(), "licenses/summary", null)).body();
        assertThat(List.of(s.get("contracted").asLong(), s.get("used").asLong(), s.get("available").asLong())).containsExactly(2L, 0L, 2L);
        assertThat(s.get("model").asString()).as("modelo anterior continua anterior").isEqualTo("legacy");
        Got lista = get(admin, path(o.id(), "licenses", null));
        assertOk(lista, "lista");
        JsonNode items = lista.body().get("items");
        assertThat(field(items, "status")).containsExactly("active", "active");
        assertThat(field(items, "number")).containsExactly("1", "2");
        assertThat(items.get(0).get("automation").isNull()).as("nasce sem vinculo").isTrue();

        // vinculo normal pela Platform: confirmacao reforcada e a rota do administrador da organizacao
        assertThat(admin.post("/api/v1/o/" + o.id() + "/auth/mfa/step-up", "{\"code\":\"" + code(o.adminId()) + "\"}").status()).isEqualTo(204);
        String licenca = items.get(0).get("licenseId").asString();
        BrowserClient.Response r = admin.post(path(o.id(), "licenses/" + licenca + "/assignment", null), "{\"automationId\":\"" + automacao + "\"}");
        assertThat(r.status()).as(r.body()).isEqualTo(200);
        s = get(admin, path(o.id(), "licenses/summary", null)).body();
        assertThat(List.of(s.get("contracted").asLong(), s.get("used").asLong(), s.get("available").asLong())).containsExactly(2L, 1L, 1L);
        // a trilha da licenca: ato 1 da operacao administrativa (sem operador da Platform) e ato 4 do administrador da organizacao
        assertThat(one("SELECT string_agg(act || ':' || (admin_grant_id IS NOT NULL) || ':' || (operator_user_id IS NULL), ',' ORDER BY act)"
                + " FROM organization_license_acts WHERE license_id = '" + licenca + "'")).isEqualTo("1:true:true,4:false:true");
    }

    @Test
    void encerramentoPeloAdminRetiraAValidadeSemApagarEAAutomacaoPassaALicencaExigidaParaTrabalhoNovo() throws Exception {
        Org o = newOrganization();
        UUID m = o.adminMembership();
        UUID w = AccessFixtures.namedWorkspace(o.id(), "Financeiro", 1);
        UUID automacao = ProductFixtures.automation(o.id(), w, null, "Conciliacao", m);
        conceder(o.id(), 2);
        BrowserClient adm = admin(o);
        assertThat(adm.post("/api/v1/o/" + o.id() + "/auth/mfa/step-up", "{\"code\":\"" + code(o.adminId()) + "\"}").status()).isEqualTo(204);
        JsonNode items = get(adm, path(o.id(), "licenses", null)).body().get("items");
        String licenca = items.get(0).get("licenseId").asString();
        assertThat(adm.post(path(o.id(), "licenses/" + licenca + "/assignment", null), "{\"automationId\":\"" + automacao + "\"}").status()).isEqualTo(200);
        // fixture declarada: a organizacao passa ao modelo POR LICENCA (ato 6 do operador, como a 063 faz)
        DB.asSuperuser("INSERT INTO organization_license_acts (organization_id, act, operator_user_id, justification) VALUES ('" + o.id()
                + "', 6, '" + o.adminId() + "', 'Fixture: liga a exigencia de licenca')",
                "INSERT INTO organization_license_enforcement (organization_id, model, act_id) SELECT organization_id, 2, act_id"
                        + " FROM organization_license_acts WHERE organization_id = '" + o.id() + "' AND act = 6");
        assertThat(one("SELECT license_state('" + o.id() + "', '" + automacao + "')")).isEqualTo("OK");

        // o encerramento, pela funcao de dominio como o dono administrativo a chama
        try (Connection c = DB.connectAsSuperuser(); Statement st = c.createStatement()) {
            st.execute("SET ROLE nekkora_admin_owner");
            st.execute("SELECT public.license_admin_end('" + admin + "', gen_random_uuid(), 'desenvolvimento', gen_random_uuid(), '" + o.id() + "', '"
                    + licenca + "', 'Encerramento sintetico do teste da Platform', 'SUP-900002')");
        }
        // Platform: a licenca aparece ENCERRADA e sem automacao; a outra continua livre; nada sumiu
        JsonNode s = get(adm, path(o.id(), "licenses/summary", null)).body();
        assertThat(s.get("used").asLong()).isZero();
        assertThat(s.get("available").asLong()).isEqualTo(1);
        Got lista = get(adm, path(o.id(), "licenses", null));
        assertOk(lista, "lista");
        assertThat(field(lista.body().get("items"), "status")).containsExactly("ended", "active");
        assertThat(lista.body().get("items").get(0).get("automation").isNull()).isTrue();
        // trabalho NOVO da automacao: licenca exigida (nao "vencida": o vinculo foi encerrado junto)
        assertThat(one("SELECT license_state('" + o.id() + "', '" + automacao + "')")).isEqualTo("LICENSE_REQUIRED");
        // o que foi admitido ANTES do encerramento continua coberto naquele instante (a conferencia olha o instante do inicio)
        assertThat(one("SELECT license_covered_at('" + o.id() + "', '" + automacao + "', l.ended_at - interval '1 millisecond')::text"
                + " FROM organization_licenses l WHERE l.license_id = '" + licenca + "'")).isEqualTo("true");
        assertThat(one("SELECT license_covered_at('" + o.id() + "', '" + automacao + "', clock_timestamp())::text")).isEqualTo("false");
        // a trilha: concedida (Admin), vinculada (administrador da organizacao), encerrada (Admin, com a automacao de onde saiu)
        assertThat(one("SELECT string_agg(act || ':' || (admin_grant_id IS NOT NULL) || ':' || (admin_end_id IS NOT NULL) || ':'"
                + " || coalesce(from_automation_id::text, '-'), ',' ORDER BY act) FROM organization_license_acts WHERE license_id = '" + licenca + "'"))
                .isEqualTo("1:true:false:-,3:false:true:" + automacao + ",4:false:false:-");
        assertThat(one("SELECT release_reason::text FROM organization_license_assignments WHERE license_id = '" + licenca + "'")).isEqualTo("2");
    }
}
