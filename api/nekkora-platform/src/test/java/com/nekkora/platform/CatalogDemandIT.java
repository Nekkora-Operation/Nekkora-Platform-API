package com.nekkora.platform;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.sql.Connection;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;
import java.util.ArrayList;
import java.util.List;
import java.util.UUID;

import org.junit.jupiter.api.Test;
import org.springframework.test.context.TestPropertySource;

import com.nekkora.core.testsupport.BrowserClient;

import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;

/**
 * CATALOGO-SALDO-001, entrega E1 (079-081) - catalogo comercial e demandas gratuitas pela API real e pelo papel real
 * nekkora_platform, com a chave NEKKORA_CATALOGO ligada. As ofertas sao publicadas como o procedimento faz (SET ROLE
 * migrador_nekkora, sem elevacao).
 *
 * <p>Confere: catalogo so de leitura (a Platform nao escreve nem le a trilha do procedimento); versao vigente e retirada; nenhuma
 * oferta contratavel (CONTRACTING_NOT_AVAILABLE); catalog.read em todos os papeis; demand.request so de ORG_ADMIN e WORKSPACE_ADMIN e
 * so no ambiente administrado (D10 = b); idempotencia pela chave (mesma demanda; outro conteudo 409; consulta pela chave); versao
 * desatualizada ou oferta de contratacao 409 offer_unavailable; validacao; visibilidade por ambiente e entre organizacoes;
 * cancelar (uma vez); a Platform nao analisa nem encerra (so o procedimento); bloqueio da Nekkora; nenhuma coluna ou tabela
 * financeira tocada.
 */
@TestPropertySource(properties = {"nekkora.catalog.enabled=true"})
class CatalogDemandIT extends PlatformTestBase {

    private static final JsonMapper JSON = JsonMapper.builder().build();

    private record Offers(UUID monitor, UUID piloto, String monitorCode, String pilotoCode) {
    }

    // ------------------------------------------------------------------ apoio

    /** Publica como o procedimento (catalogo.sh): migrador comum, sem elevacao. */
    private static void asMigrator(String... sqls) {
        String[] all = new String[sqls.length + 2];
        all[0] = "SET ROLE migrador_nekkora";
        System.arraycopy(sqls, 0, all, 1, sqls.length);
        all[all.length - 1] = "RESET ROLE";
        DB.asSuperuser(all);
    }

    private static String trail() {
        return "'Titular (teste)', 'CS-E1-TESTE', 'publicacao do teste de integracao da E1'";
    }

    private static Offers publishOffers() {
        String suffix = UUID.randomUUID().toString().substring(0, 8);
        UUID monitor = UUID.randomUUID();
        UUID piloto = UUID.randomUUID();
        asMigrator("INSERT INTO catalog_offers (offer_id, code, kind) VALUES ('" + monitor + "', 'monitor-" + suffix + "', 1)",
                "INSERT INTO catalog_offer_versions (offer_id, version_number, kind, state, title, summary, description, includes, requirements, "
                        + "additional_costs, price_mode, price_cents, price_unit, authorized_by, ticket, reason) VALUES ('" + monitor + "', 1, 1, 1, "
                        + "'Nekkora Monitor', 'Monitoracao das automacoes em producao.', 'Acompanhamento das execucoes e alertas.', "
                        + "ARRAY['Painel de execucoes','Alertas de falha'], ARRAY['Automacao publicada'], ARRAY['Hospedagem nao inclusa'], 1, 7500, "
                        + "'por automacao por mes', " + trail() + ")",
                "INSERT INTO catalog_offers (offer_id, code, kind) VALUES ('" + piloto + "', 'ai-piloto-" + suffix + "', 2)",
                "INSERT INTO catalog_offer_versions (offer_id, version_number, kind, state, title, summary, description, includes, price_mode, "
                        + "price_cents, price_unit, authorized_by, ticket, reason) VALUES ('" + piloto + "', 1, 2, 1, 'Nekkora AI Piloto', "
                        + "'Desenvolvimento de uma automacao sob orcamento.', 'Levantamento, desenvolvimento e entrega de uma automacao.', "
                        + "ARRAY['Levantamento do processo','Entrega da automacao'], 2, 10000, 'por automacao', " + trail() + ")");
        return new Offers(monitor, piloto, "monitor-" + suffix, "ai-piloto-" + suffix);
    }

    private static void newVersion(UUID offer, int version, int state) {
        asMigrator("INSERT INTO catalog_offer_versions (offer_id, version_number, kind, state, title, summary, description, includes, price_mode, "
                + "price_cents, price_unit, authorized_by, ticket, reason) VALUES ('" + offer + "', " + version + ", 2, " + state + ", "
                + "'Nekkora AI Piloto', 'Desenvolvimento de uma automacao sob orcamento.', 'Nova descricao da versao " + version + ".', "
                + "ARRAY['Levantamento do processo'], 2, 12000, 'por automacao', " + trail() + ")");
    }

    private BrowserClient login(Org o, TestUser u) {
        BrowserClient n = browser();
        firstLogin(n, o.id(), u);
        return n;
    }

    private BrowserClient admin(Org o) {
        return login(o, new TestUser(o.adminId(), o.adminEmail(), PASSWORD.toCharArray()));
    }

    private TestUser member(Org o, UUID workspace, String role) {
        TestUser u = internalUser(o, true, 2);
        AccessFixtures.assignWorkspaceRole(o.id(), AccessFixtures.membershipOf(o.id(), u.id()), workspace, role, o.adminMembership());
        return u;
    }

    private static JsonNode json(BrowserClient.Response r) {
        return JSON.readTree(r.body());
    }

    private static JsonNode byCode(JsonNode items, String code) {
        for (JsonNode i : items) {
            if (i.get("code").asString().equals(code)) {
                return i;
            }
        }
        return null;
    }

    private static String demandBody(UUID key, UUID offer, int version, UUID workspace, String title, String description) {
        return "{\"requestKey\":\"" + key + "\",\"offerId\":\"" + offer + "\",\"offerVersion\":" + version + ",\"workspaceId\":\"" + workspace
                + "\",\"title\":\"" + title + "\",\"description\":\"" + description + "\"}";
    }

    private static final String DESC = "Automatizar a conciliacao das notas fiscais recebidas por e-mail.";

    private static void assertError(BrowserClient.Response r, int status, String error, String reason) {
        assertThat(r.status()).as(r.body()).isEqualTo(status);
        JsonNode b = JSON.readTree(r.body());
        assertThat(b.get("error").asString()).isEqualTo(error);
        if (reason != null) {
            assertThat(b.get("reason").asString()).isEqualTo(reason);
        }
    }

    private static String one(String sql) throws SQLException {
        try (Connection c = DB.connectAsSuperuser(); Statement st = c.createStatement(); ResultSet rs = st.executeQuery(sql)) {
            return rs.next() ? rs.getString(1) : null;
        }
    }

    // ------------------------------------------------------------------ catalogo

    @Test
    void catalogoSoLeituraComVersaoVigenteRetiradaENenhumaOfertaContratavel() throws Exception {
        Offers of = publishOffers();
        Org o = newOrganization();
        UUID ws = newWorkspace(o, newClient(o));
        BrowserClient a = admin(o);
        String base = "/api/v1/o/" + o.id();

        assertThat(json(a.get(base + "/me")).get("catalogAvailable").asBoolean()).isTrue();

        JsonNode items = json(a.get(base + "/catalog/offers")).get("items");
        JsonNode monitor = byCode(items, of.monitorCode());
        JsonNode piloto = byCode(items, of.pilotoCode());
        assertThat(monitor.get("kind").asString()).isEqualTo("CONTRACT");
        assertThat(monitor.get("availability").asString()).as("E1: nenhuma oferta contratavel").isEqualTo("CONTRACTING_NOT_AVAILABLE");
        assertThat(monitor.get("price").get("mode").asString()).isEqualTo("FIXED");
        assertThat(monitor.get("price").get("amountCents").asLong()).as("centavos inteiros").isEqualTo(7500L);
        assertThat(monitor.get("price").get("currency").asString()).isEqualTo("BRL");
        assertThat(monitor.get("price").get("unit").asString()).isEqualTo("por automacao por mes");
        assertThat(monitor.get("additionalCosts").get(0).asString()).isEqualTo("Hospedagem nao inclusa");
        assertThat(monitor.has("authorizedBy") || monitor.has("ticket") || monitor.has("reason")).as("trilha do procedimento nao exposta").isFalse();
        assertThat(piloto.get("availability").asString()).isEqualTo("REQUEST_QUOTE");
        assertThat(piloto.get("price").get("mode").asString()).isEqualTo("FROM");
        assertThat(piloto.get("version").asInt()).isEqualTo(1);

        // versao nova: a vigente e a de maior numero
        newVersion(of.piloto(), 2, 1);
        JsonNode v2 = json(a.get(base + "/catalog/offers/" + of.piloto()));
        assertThat(v2.get("version").asInt()).isEqualTo(2);
        assertThat(v2.get("price").get("amountCents").asLong()).isEqualTo(12000L);

        // retirada (versao nova RETIRADA): some da listagem e do detalhe
        newVersion(of.piloto(), 3, 2);
        assertThat(byCode(json(a.get(base + "/catalog/offers")).get("items"), of.pilotoCode())).isNull();
        assertError(a.get(base + "/catalog/offers/" + of.piloto()), 404, "not_found", null);

        // catalog.read em todos os papeis de ambiente; sem papel: 403
        for (String role : List.of("WORKSPACE_ADMIN", "OPERATOR", "VIEWER")) {
            BrowserClient m = login(o, member(o, ws, role));
            assertThat(byCode(json(m.get(base + "/catalog/offers")).get("items"), of.monitorCode())).as(role).isNotNull();
        }
        BrowserClient semPapel = login(o, internalUser(o, true, 2));
        assertThat(semPapel.get(base + "/catalog/offers").status()).isEqualTo(403);

        // a Platform nao escreve no catalogo nem le a trilha do procedimento
        try (Connection c = DB.connectAs("nekkora_platform"); Statement st = c.createStatement()) {
            assertThatThrownBy(() -> st.execute("INSERT INTO catalog_offers (code, kind) VALUES ('invasao-x', 1)")).isInstanceOf(SQLException.class);
            assertThatThrownBy(() -> st.execute("SELECT authorized_by FROM catalog_offer_versions LIMIT 1")).isInstanceOf(SQLException.class);
        }
        // versoes imutaveis, ate para o migrador
        assertThatThrownBy(() -> asMigrator("UPDATE catalog_offer_versions SET price_cents = 1 WHERE offer_id = '" + of.monitor() + "'"))
                .isInstanceOf(RuntimeException.class);
        // fora da sequencia e "sob orcamento" com valor: recusados
        assertThatThrownBy(() -> newVersion(of.piloto(), 9, 1)).isInstanceOf(RuntimeException.class);
        assertThatThrownBy(() -> asMigrator("INSERT INTO catalog_offer_versions (offer_id, version_number, kind, state, title, summary, description, "
                + "includes, price_mode, price_cents, authorized_by, ticket, reason) VALUES ('" + of.piloto() + "', 4, 2, 1, 'Piloto', "
                + "'Resumo valido aqui.', 'Descricao valida.', ARRAY['Item valido'], 3, 100, " + trail() + ")")).isInstanceOf(RuntimeException.class);
    }

    // ------------------------------------------------------------------ demandas

    @Test
    void demandaNoAmbienteAdministradoIdempotenteECancelavel() throws Exception {
        Offers of = publishOffers();
        Org o = newOrganization();
        UUID w1 = newWorkspace(o, newClient(o));
        UUID w2 = newWorkspace(o, newClient(o));
        String base = "/api/v1/o/" + o.id();
        BrowserClient a = admin(o);
        BrowserClient wsAdmin = login(o, member(o, w1, "WORKSPACE_ADMIN"));
        BrowserClient wsAdmin2 = login(o, member(o, w2, "WORKSPACE_ADMIN"));
        BrowserClient operador = login(o, member(o, w1, "OPERATOR"));
        BrowserClient leitor = login(o, member(o, w1, "VIEWER"));

        // ambientes oferecidos: ORG_ADMIN todos; WORKSPACE_ADMIN so o seu; OPERATOR e VIEWER nenhum
        assertThat(json(a.get(base + "/demands/workspaces")).get("items").size()).isEqualTo(2);
        JsonNode meus = json(wsAdmin.get(base + "/demands/workspaces")).get("items");
        assertThat(meus.size()).isEqualTo(1);
        assertThat(meus.get(0).get("workspaceId").asString()).isEqualTo(w1.toString());
        assertThat(json(operador.get(base + "/demands/workspaces")).get("items").size()).isZero();
        assertThat(json(leitor.get(base + "/demands/workspaces")).get("items").size()).isZero();

        // solicitar no proprio ambiente: 201, recebida, sem confirmacao de identidade
        UUID key = UUID.randomUUID();
        BrowserClient.Response r = wsAdmin.post(base + "/demands", demandBody(key, of.piloto(), 1, w1, "Conciliacao de notas", DESC));
        assertThat(r.status()).as(r.body()).isEqualTo(201);
        JsonNode d = json(r);
        String demand = d.get("demandId").asString();
        assertThat(d.get("state").asString()).isEqualTo("SUBMITTED");
        assertThat(d.get("offer").get("version").asInt()).isEqualTo(1);
        assertThat(d.get("workspaceId").asString()).isEqualTo(w1.toString());
        assertThat(d.get("events").get(0).get("act").asString()).isEqualTo("SUBMITTED");

        // repeticao (resposta perdida): mesma chave e conteudo -> a mesma demanda (200); outro conteudo -> 409
        BrowserClient.Response again = wsAdmin.post(base + "/demands", demandBody(key, of.piloto(), 1, w1, "Conciliacao de notas", DESC));
        assertThat(again.status()).isEqualTo(200);
        assertThat(json(again).get("demandId").asString()).isEqualTo(demand);
        assertError(wsAdmin.post(base + "/demands", demandBody(key, of.piloto(), 1, w1, "Outro titulo aqui", DESC)), 409, "conflict", null);
        assertThat(json(wsAdmin.get(base + "/demands/by-key/" + key)).get("demandId").asString()).isEqualTo(demand);
        assertError(wsAdmin.get(base + "/demands/by-key/" + UUID.randomUUID()), 404, "not_found", null);
        assertThat(one("SELECT count(*) FROM demands WHERE organization_id = '" + o.id() + "'")).isEqualTo("1");

        // fora do escopo: outro ambiente (404, como inexistente); OPERATOR e VIEWER (404)
        assertError(wsAdmin.post(base + "/demands", demandBody(UUID.randomUUID(), of.piloto(), 1, w2, "Pedido no outro ambiente", DESC)), 404,
                "not_found", null);
        assertError(operador.post(base + "/demands", demandBody(UUID.randomUUID(), of.piloto(), 1, w1, "Pedido do operador", DESC)), 404, "not_found", null);
        assertError(leitor.post(base + "/demands", demandBody(UUID.randomUUID(), of.piloto(), 1, w1, "Pedido do leitor", DESC)), 404, "not_found", null);

        // oferta de contratacao nao aceita demanda; validacao
        assertError(a.post(base + "/demands", demandBody(UUID.randomUUID(), of.monitor(), 1, w1, "Quero o Monitor", DESC)), 409, "conflict",
                "offer_unavailable");
        assertError(a.post(base + "/demands", demandBody(UUID.randomUUID(), of.piloto(), 1, w1, "Curt", DESC)), 400, "invalid_request", null);
        assertError(a.post(base + "/demands", demandBody(UUID.randomUUID(), of.piloto(), 1, w1, "Titulo valido", "curta demais")), 400,
                "invalid_request", null);

        // visibilidade: ORG_ADMIN ve todas; o WORKSPACE_ADMIN do outro ambiente nao ve (404); OPERATOR nao ve nada
        assertThat(json(a.get(base + "/demands")).get("items").size()).isEqualTo(1);
        assertThat(json(a.get(base + "/demands")).get("items").get(0).get("events").isNull()).as("listagem sem trilha").isTrue();
        assertThat(json(wsAdmin2.get(base + "/demands")).get("items").size()).isZero();
        assertError(wsAdmin2.get(base + "/demands/" + demand), 404, "not_found", null);
        assertError(wsAdmin2.post(base + "/demands/" + demand + "/cancel", null), 404, "not_found", null);
        assertThat(json(operador.get(base + "/demands")).get("items").size()).isZero();

        // outra organizacao: 404
        Org outra = newOrganization();
        BrowserClient b = admin(outra);
        assertThat(b.get("/api/v1/o/" + outra.id() + "/demands/" + demand).status()).isEqualTo(404);

        // a versao vista mudou: 409 offer_unavailable, nada gravado; com a vigente, aceita
        newVersion(of.piloto(), 2, 1);
        assertError(a.post(base + "/demands", demandBody(UUID.randomUUID(), of.piloto(), 1, w2, "Pedido da versao antiga", DESC)), 409, "conflict",
                "offer_unavailable");
        BrowserClient.Response v2 = a.post(base + "/demands", demandBody(UUID.randomUUID(), of.piloto(), 2, w2, "Pedido da versao nova", DESC));
        assertThat(v2.status()).isEqualTo(201);
        // a demanda antiga guarda a versao vista
        assertThat(json(a.get(base + "/demands/" + demand)).get("offer").get("version").asInt()).isEqualTo(1);

        // cancelar: uma vez
        BrowserClient.Response c = wsAdmin.post(base + "/demands/" + demand + "/cancel", null);
        assertThat(c.status()).as(c.body()).isEqualTo(200);
        assertThat(json(c).get("state").asString()).isEqualTo("CANCELLED");
        assertThat(json(c).get("closedAt").isNull()).isFalse();
        assertError(wsAdmin.post(base + "/demands/" + demand + "/cancel", null), 409, "conflict", "demand_closed");
        assertThat(json(a.get(base + "/demands?state=open")).get("items").size()).isEqualTo(1);

        // nenhuma tabela financeira existe nem foi criada (E2/E3 nao autorizadas)
        assertThat(one("SELECT count(*) FROM pg_tables WHERE schemaname = 'public' AND tablename IN ('charges', 'payments', 'wallets', "
                + "'wallet_entries', 'contracts', 'quotes')")).isEqualTo("0");
    }

    @Test
    void soOProcedimentoAnalisaEEncerraEABloqueioRecusaDemandaNova() throws Exception {
        Offers of = publishOffers();
        Org o = newOrganization();
        UUID ws = newWorkspace(o, newClient(o));
        String base = "/api/v1/o/" + o.id();
        BrowserClient a = admin(o);
        String demand = json(a.post(base + "/demands", demandBody(UUID.randomUUID(), of.piloto(), 1, ws, "Relatorio diario", DESC))).get("demandId").asString();

        // a Platform nao passa a "em analise" nem encerra
        try (Connection c = DB.connectAs("nekkora_platform"); Statement st = c.createStatement()) {
            st.execute("BEGIN");
            st.execute("SELECT set_config('nekkora.organization_id', '" + o.id() + "', true)");
            assertThatThrownBy(() -> st.execute("UPDATE demands SET state = 2 WHERE demand_id = '" + demand + "'")).isInstanceOf(SQLException.class);
            st.execute("ROLLBACK");
            st.execute("BEGIN");
            st.execute("SELECT set_config('nekkora.organization_id', '" + o.id() + "', true)");
            assertThatThrownBy(() -> st.execute("INSERT INTO demand_events (organization_id, demand_id, act, authorized_by, ticket, correlation_id) "
                    + "VALUES ('" + o.id() + "', '" + demand + "', 2, 'x platform', 'CS-1', gen_random_uuid())")).isInstanceOf(SQLException.class);
            st.execute("ROLLBACK");
        }

        // o procedimento (migrador): em analise, depois encerrada com a nota mostrada a organizacao
        asMigrator("UPDATE demands SET state = 2 WHERE demand_id = '" + demand + "'",
                "INSERT INTO demand_events (organization_id, demand_id, act, authorized_by, ticket, correlation_id) VALUES ('" + o.id() + "', '" + demand
                        + "', 2, 'Atendimento (teste)', 'CS-E1-1', gen_random_uuid())");
        assertThat(json(a.get(base + "/demands/" + demand)).get("state").asString()).isEqualTo("IN_REVIEW");
        asMigrator("UPDATE demands SET state = 4, closing_note = 'Orcamento enviado pelo atendimento.' WHERE demand_id = '" + demand + "'",
                "INSERT INTO demand_events (organization_id, demand_id, act, authorized_by, ticket, correlation_id) VALUES ('" + o.id() + "', '" + demand
                        + "', 4, 'Atendimento (teste)', 'CS-E1-1', gen_random_uuid())");
        JsonNode d = json(a.get(base + "/demands/" + demand));
        assertThat(d.get("state").asString()).isEqualTo("CLOSED");
        assertThat(d.get("closingNote").asString()).isEqualTo("Orcamento enviado pelo atendimento.");
        List<String> acts = new ArrayList<>();
        for (JsonNode e : d.get("events")) {
            acts.add(e.get("act").asString());
        }
        assertThat(acts).containsExactly("SUBMITTED", "REVIEW_STARTED", "CLOSED");
        assertThat(d.get("events").get(1).get("actor").isNull()).as("ato da Nekkora sem pessoa da organizacao").isTrue();
        assertThat(d.toString()).as("trilha do procedimento nao exposta").doesNotContain("CS-E1-1").doesNotContain("Atendimento (teste)");
        // ato repetido sem mudanca de situacao nao entra na trilha (achado do laboratorio: encerrar duas vezes)
        assertThatThrownBy(() -> asMigrator("INSERT INTO demand_events (organization_id, demand_id, act, authorized_by, ticket, correlation_id) VALUES ('"
                + o.id() + "', '" + demand + "', 4, 'Atendimento (teste)', 'CS-E1-2', gen_random_uuid())")).isInstanceOf(RuntimeException.class);
        // o migrador nao cancela (ato da organizacao) e nada reabre
        assertThatThrownBy(() -> asMigrator("UPDATE demands SET state = 2 WHERE demand_id = '" + demand + "'")).isInstanceOf(RuntimeException.class);
        assertError(a.post(base + "/demands/" + demand + "/cancel", null), 409, "conflict", "demand_closed");

        // bloqueio da Nekkora: demanda nova recusada; cancelar continua aceito
        String aberta = json(a.post(base + "/demands", demandBody(UUID.randomUUID(), of.piloto(), 1, ws, "Outra necessidade", DESC))).get("demandId").asString();
        asMigrator("INSERT INTO organization_nekkora_holds (organization_id, reason, registered_by) VALUES ('" + o.id()
                + "', 'bloqueio do teste da E1 por irregularidade', 'suporte (teste E1)')");
        assertError(a.post(base + "/demands", demandBody(UUID.randomUUID(), of.piloto(), 1, ws, "Pedido bloqueado", DESC)), 403, "forbidden",
                "organization_held");
        assertThat(a.post(base + "/demands/" + aberta + "/cancel", null).status()).isEqualTo(200);
    }
}
