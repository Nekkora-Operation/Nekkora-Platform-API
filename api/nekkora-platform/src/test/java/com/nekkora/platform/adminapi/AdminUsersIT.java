package com.nekkora.platform.adminapi;

import static org.assertj.core.api.Assertions.assertThat;

import java.net.URI;
import java.net.http.HttpRequest;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.util.ArrayList;
import java.util.List;
import java.util.Set;
import java.util.TreeSet;
import java.util.UUID;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.springframework.boot.test.system.CapturedOutput;
import org.springframework.boot.test.system.OutputCaptureExtension;

import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;

/**
 * NEKKORA-ADMIN-002: visao geral (admin.metrics.read), busca e ficha (admin.users.read) dos usuarios da Platform pela API real,
 * com o banco real (083). O banco e compartilhado com as outras classes: os totais sao conferidos por DIFERENCA (antes/depois do
 * cenario sintetico desta classe). Dados sinteticos; nenhum e-mail e enviado.
 */
@ExtendWith(OutputCaptureExtension.class)
class AdminUsersIT extends AdminTestSupport {

    private static final JsonMapper JSON = JsonMapper.builder().build();
    private static final String SESSION_ENDED = "{\"error\":\"unauthenticated\",\"reason\":\"admin_session_ended\"}";
    private static final String PERMISSION = "{\"error\":\"forbidden\",\"reason\":\"admin_permission_required\"}";

    private static JsonNode body(Res r) {
        return JSON.readTree(r.body());
    }

    private static long n(JsonNode j, String f) {
        return j.path(f).asLong();
    }

    /** Identidade sintetica (como a 017 deixa: PENDING; ACTIVE so com o e-mail confirmado). */
    private static UUID identity(String name, String email, int status, String createdAt) {
        UUID id = UUID.randomUUID();
        exec("INSERT INTO identities (identity_id, email, display_name, status, created_at) VALUES (?, ?, ?, 1, ?::timestamptz)", id, email, name,
                createdAt == null ? "now" : createdAt);
        if (status != 1) {
            exec("UPDATE identities SET email_verified_at = now(), status = ? WHERE identity_id = ?", (short) status, id);
        }
        return id;
    }

    private static void link(UUID identity, UUID user) {
        exec("INSERT INTO identity_users (identity_id, user_id, link_channel) VALUES (?, ?, 'convite')", identity, user);
    }

    private static Res detail(App a, UUID id, String operation) {
        HttpRequest.Builder b = HttpRequest.newBuilder(URI.create("http://localhost:" + a.basePort + AdminController.USER.replace("{id}", id.toString()))).GET();
        if (operation != null) {
            b.header(AdminController.OPERATION_HEADER, operation);
        }
        return a.send(b);
    }

    private static Res search(App a, String query, int page, int size) {
        return a.post(AdminController.USERS_SEARCH, "{\"query\":" + (query == null ? "null" : JSON.writeValueAsString(query)) + ",\"page\":" + page
                + ",\"pageSize\":" + size + "}");
    }

    private static long consultas(UUID admin) {
        return Long.parseLong(value("SELECT count(*) FROM admin_events WHERE admin_id = ? AND event_type = 'usuario_consultado'", admin));
    }

    // ------------------------------------------------------------------ indicadores

    @Test
    void pessoaComTresVinculosContaUmaVezAdministradoresNaoEntramEEstadosNaoSeSobrepoem() {
        Active adm = newActiveAdmin(List.of("admin.metrics.read"));
        App a = login(adm);
        JsonNode before = body(a.get(AdminController.METRICS_USERS));

        // cenario: uma pessoa com tres vinculos (ORG_ADMIN, conta interna sem papel, conta de cliente), uma pendente, um administrador
        Org o1 = newOrganization();
        Org o2 = newOrganization();
        Org o3 = newOrganization();
        TestUser interna = internalUser(o2, true, 2);
        TestUser cliente = externalUser(o3, newClient(o3), null);
        UUID pessoa = identity("Pessoa Tres Vinculos", "tres-" + UUID.randomUUID().toString().substring(0, 8) + "@cliente.test", 2, null);
        link(pessoa, o1.adminId());
        link(pessoa, interna.id());
        link(pessoa, cliente.id());
        identity("Pessoa Pendente", "pend-" + UUID.randomUUID().toString().substring(0, 8) + "@cliente.test", 1, null);
        newActiveAdmin(List.of("admin.users.read"));

        Res r = a.get(AdminController.METRICS_USERS);
        assertThat(r.status()).isEqualTo(200);
        JsonNode after = body(r);
        assertThat(n(after, "registered") - n(before, "registered")).isEqualTo(2);
        assertThat(n(after, "active") - n(before, "active")).isEqualTo(1);
        assertThat(n(after, "pending") - n(before, "pending")).isEqualTo(1);
        assertThat(n(after, "suspended") - n(before, "suspended")).isZero();
        assertThat(n(after, "closed") - n(before, "closed")).isZero();
        // contas por organizacao sem identidade: os ORG_ADMIN de o2 e o3 (contas, nao pessoas; nao somam ao total)
        assertThat(n(after, "accountsWithoutIdentity") - n(before, "accountsWithoutIdentity")).isEqualTo(2);
        // particao por estado: a soma bate com o total
        assertThat(n(after, "active") + n(after, "pending") + n(after, "suspended") + n(after, "closed")).isEqualTo(n(after, "registered"));
        // administradores internos nunca sao identidades da Platform
        assertThat(value("SELECT count(*) FROM identities i JOIN admin_identities a ON lower(a.email) = i.email_normalized")).isEqualTo("0");
        assertThat(after.path("computedAt").asString()).isNotBlank();
        Set<String> campos = new TreeSet<>();
        after.propertyNames().forEach(campos::add);
        assertThat(campos).containsExactlyInAnyOrder("registered", "active", "pending", "suspended", "closed", "accountsWithoutIdentity", "computedAt");
    }

    @Test
    void estadoSuspensoEEncerradoSaoContadosAParte() {
        App a = login(newActiveAdmin(List.of("admin.metrics.read")));
        JsonNode before = body(a.get(AdminController.METRICS_USERS));
        identity("Pessoa Suspensa", "susp-" + UUID.randomUUID().toString().substring(0, 8) + "@cliente.test", 3, null);
        identity("Pessoa Encerrada", "enc-" + UUID.randomUUID().toString().substring(0, 8) + "@cliente.test", 4, null);
        JsonNode after = body(a.get(AdminController.METRICS_USERS));
        assertThat(n(after, "registered") - n(before, "registered")).isEqualTo(2);
        assertThat(n(after, "active") - n(before, "active")).isZero();
        assertThat(n(after, "suspended") - n(before, "suspended")).isEqualTo(1);
        assertThat(n(after, "closed") - n(before, "closed")).isEqualTo(1);
    }

    @Test
    void consultaAutomaticaNaoRenovaAtividadeEAHumanaRenova() {
        Active adm = newActiveAdmin(List.of("admin.metrics.read"));
        App a = login(adm);
        exec("UPDATE admin_sessions SET last_activity_at = clock_timestamp() - interval '10 minutes' WHERE admin_id = ? AND kind = 3 AND ended_at IS NULL", adm.id());
        a.human = false;
        assertThat(a.get(AdminController.METRICS_USERS).status()).isEqualTo(200);
        assertThat(value("SELECT clock_timestamp() - last_activity_at > interval '9 minutes' FROM admin_sessions WHERE admin_id = ? AND kind = 3 AND ended_at IS NULL",
                adm.id())).isEqualTo("t");
        a.human = true;
        assertThat(a.get(AdminController.METRICS_USERS).status()).isEqualTo(200);
        assertThat(value("SELECT clock_timestamp() - last_activity_at < interval '1 minute' FROM admin_sessions WHERE admin_id = ? AND kind = 3 AND ended_at IS NULL",
                adm.id())).isEqualTo("t");
    }

    // ------------------------------------------------------------------ busca

    @Test
    void buscaPaginadaComOrdemEstavelEFiltrosNoServidor(CapturedOutput out) {
        App a = login(newActiveAdmin(List.of("admin.users.read")));
        String marca = "Busca" + UUID.randomUUID().toString().substring(0, 6);
        UUID antiga = identity(marca + " Antiga", "antiga-" + UUID.randomUUID().toString().substring(0, 8) + "@cliente.test", 2, "2026-01-01T10:00:00Z");
        UUID empate1 = identity(marca + " Empate", "emp1-" + UUID.randomUUID().toString().substring(0, 8) + "@cliente.test", 1, "2026-02-01T10:00:00Z");
        UUID empate2 = identity(marca + " Empate", "emp2-" + UUID.randomUUID().toString().substring(0, 8) + "@cliente.test", 2, "2026-02-01T10:00:00Z");
        String email = "Unico." + UUID.randomUUID().toString().substring(0, 8) + "@Cliente.test";
        UUID porEmail = identity("Outra Pessoa", email, 2, "2026-03-01T10:00:00Z");

        // ordem: cadastro mais recente primeiro; empate pelo identificador (decrescente)
        List<UUID> esperado = new ArrayList<>(List.of(empate1, empate2));
        esperado.sort((x, y) -> y.toString().compareTo(x.toString()));
        esperado.add(antiga);

        Res p1 = search(a, marca.toUpperCase(), 1, 2);
        assertThat(p1.status()).isEqualTo(200);
        JsonNode j1 = body(p1);
        assertThat(n(j1, "total")).isEqualTo(3);
        assertThat(n(j1, "page")).isEqualTo(1);
        assertThat(n(j1, "pageSize")).isEqualTo(2);
        JsonNode j2 = body(search(a, marca, 2, 2));
        assertThat(n(j2, "total")).isEqualTo(3);
        List<UUID> visto = new ArrayList<>();
        j1.path("items").forEach(i -> visto.add(UUID.fromString(i.path("id").asString())));
        j2.path("items").forEach(i -> visto.add(UUID.fromString(i.path("id").asString())));
        assertThat(visto).containsExactlyElementsOf(esperado);
        // repetir a mesma pagina da a mesma ordem
        assertThat(body(search(a, marca, 1, 2)).path("items").toString()).isEqualTo(j1.path("items").toString());
        // alem do fim: pagina vazia com o total do termo
        JsonNode j3 = body(search(a, marca, 3, 2));
        assertThat(j3.path("items").size()).isZero();
        assertThat(n(j3, "total")).isEqualTo(3);

        // so nome, e-mail, estado e data de cadastro (e o identificador para abrir a ficha)
        JsonNode item = j1.path("items").get(0);
        Set<String> campos = new TreeSet<>();
        item.propertyNames().forEach(campos::add);
        assertThat(campos).containsExactlyInAnyOrder("id", "displayName", "email", "status", "createdAt");
        assertThat(body(search(a, marca + " Antiga", 1, 10)).path("items").get(0).path("status").asString()).isEqualTo("active");

        // por e-mail (trecho, sem diferenciar maiusculas) e por identificador exato
        JsonNode e = body(search(a, email.substring(0, 14).toLowerCase(), 1, 10));
        assertThat(n(e, "total")).isEqualTo(1);
        assertThat(e.path("items").get(0).path("id").asString()).isEqualTo(porEmail.toString());
        JsonNode u = body(search(a, antiga.toString().toUpperCase(), 1, 10));
        assertThat(n(u, "total")).isEqualTo(1);
        assertThat(u.path("items").get(0).path("id").asString()).isEqualTo(antiga.toString());
        // curingas digitados sao literais
        assertThat(n(body(search(a, marca + "%", 1, 10)), "total")).isZero();
        assertThat(n(body(search(a, "_" + marca.substring(1), 1, 10)), "total")).isZero();
        assertThat(n(body(search(a, "sem-resultado-" + UUID.randomUUID(), 1, 10)), "total")).isZero();
        // termo vazio = todos
        assertThat(n(body(search(a, "", 1, 1)), "total")).isGreaterThanOrEqualTo(4);

        // parametros validados na API
        assertThat(search(a, marca, 1, 51).status()).isEqualTo(400);
        assertThat(search(a, marca, 0, 10).status()).isEqualTo(400);
        assertThat(search(a, marca, 1, 0).status()).isEqualTo(400);
        assertThat(search(a, marca, 201, 50).status()).isEqualTo(400);
        assertThat(search(a, "x".repeat(101), 1, 10).status()).isEqualTo(400);
        assertThat(search(a, "a\u0000b", 1, 10).status()).isEqualTo(400);
        assertThat(a.post(AdminController.USERS_SEARCH, null).status()).isEqualTo(200);

        // a busca nao gera evento de consulta e o termo nao vai para o historico nem para o log
        assertThat(value("SELECT count(*) FROM admin_events WHERE detail::text ILIKE ?", "%" + marca + "%")).isEqualTo("0");
        assertThat(out.getAll()).doesNotContainIgnoringCase(marca).doesNotContainIgnoringCase(email);
    }

    private static Res filtrar(App a, String query, int page, int size, String extras) {
        return a.post(AdminController.USERS_SEARCH, "{\"query\":" + JSON.writeValueAsString(query) + ",\"page\":" + page + ",\"pageSize\":" + size
                + (extras.isEmpty() ? "" : "," + extras) + "}");
    }

    private static List<String> nomes(Res r) {
        List<String> l = new ArrayList<>();
        body(r).path("items").forEach(i -> l.add(i.path("displayName").asString()));
        return l;
    }

    @Test
    void filtrosDeSituacaoOrganizacaoEVinculoCombinamComOTermoEPaginam() {
        Active adm = newActiveAdmin(List.of("admin.users.read"));
        App a = login(adm);
        String marca = "Filtro" + UUID.randomUUID().toString().substring(0, 6);
        Org oa = newOrganization();
        Org ob = newOrganization();
        exec("UPDATE organizations SET name = ? WHERE organization_id = ?", marca + " Org A", oa.id());
        exec("UPDATE organizations SET name = ? WHERE organization_id = ?", marca + " Org B", ob.id());
        TestUser xa = internalUser(oa, true, 2);
        TestUser ya = internalUser(oa, true, 2);
        TestUser zb = externalUser(ob, newClient(ob), null);
        TestUser yb = internalUser(ob, true, 2);
        UUID x = identity(marca + " X", "x-" + UUID.randomUUID().toString().substring(0, 8) + "@cliente.test", 2, "2026-03-03T10:00:00Z");
        UUID y = identity(marca + " Y", "y-" + UUID.randomUUID().toString().substring(0, 8) + "@cliente.test", 2, "2026-03-02T10:00:00Z");
        UUID z = identity(marca + " Z", "z-" + UUID.randomUUID().toString().substring(0, 8) + "@cliente.test", 1, "2026-03-01T10:00:00Z");
        identity(marca + " Sem Vinculo", "w-" + UUID.randomUUID().toString().substring(0, 8) + "@cliente.test", 2, "2026-02-01T10:00:00Z");
        link(x, xa.id());
        link(y, ya.id());
        link(y, yb.id());
        link(z, zb.id());
        // Y: vinculo SUSPENSO na A (o cadastro continua ativo) e ativo na B
        exec("UPDATE organization_memberships SET status = 3 WHERE user_id = ?", ya.id());

        assertThat(nomes(filtrar(a, marca, 1, 10, ""))).containsExactly(marca + " X", marca + " Y", marca + " Z", marca + " Sem Vinculo");
        // situacao do cadastro
        assertThat(nomes(filtrar(a, marca, 1, 10, "\"status\":\"pending\""))).containsExactly(marca + " Z");
        assertThat(nomes(filtrar(a, marca, 1, 10, "\"status\":\"active\""))).containsExactly(marca + " X", marca + " Y", marca + " Sem Vinculo");
        // organizacao
        String orgA = "\"organizationId\":\"" + oa.id() + "\"";
        assertThat(nomes(filtrar(a, marca, 1, 10, orgA))).containsExactly(marca + " X", marca + " Y");
        // vinculo na organizacao, separado da situacao do cadastro
        assertThat(nomes(filtrar(a, marca, 1, 10, orgA + ",\"membershipStatus\":\"suspended\""))).containsExactly(marca + " Y");
        assertThat(nomes(filtrar(a, marca, 1, 10, orgA + ",\"membershipStatus\":\"active\""))).containsExactly(marca + " X");
        assertThat(nomes(filtrar(a, marca, 1, 10, "\"organizationId\":\"" + ob.id() + "\",\"membershipStatus\":\"active\"")))
                .containsExactly(marca + " Y", marca + " Z");
        // combinados: termo + situacao + organizacao + vinculo
        assertThat(nomes(filtrar(a, marca + " Y", 1, 10, orgA + ",\"status\":\"active\",\"membershipStatus\":\"suspended\""))).containsExactly(marca + " Y");
        assertThat(n(body(filtrar(a, marca, 1, 10, orgA + ",\"status\":\"pending\"")), "total")).isZero();
        // paginacao com filtros: total do filtro e pagina 2
        JsonNode p2 = body(filtrar(a, marca, 2, 1, orgA));
        assertThat(n(p2, "total")).isEqualTo(2);
        assertThat(p2.path("items").get(0).path("displayName").asString()).isEqualTo(marca + " Y");
        // termo sem filtro de organizacao continua igual com organizacao vazia (null)
        assertThat(n(body(filtrar(a, marca, 1, 10, "\"organizationId\":null,\"status\":null,\"membershipStatus\":null")), "total")).isEqualTo(4);

        // validacao na API
        assertThat(filtrar(a, marca, 1, 10, "\"membershipStatus\":\"active\"").status()).isEqualTo(400);
        assertThat(filtrar(a, marca, 1, 10, "\"status\":\"suspended\"").status()).isEqualTo(400);
        assertThat(filtrar(a, marca, 1, 10, "\"status\":\"qualquer\"").status()).isEqualTo(400);
        assertThat(filtrar(a, marca, 1, 10, "\"organizationId\":\"nao-e-uuid\"").status()).isEqualTo(400);
        assertThat(filtrar(a, marca, 1, 10, orgA + ",\"membershipStatus\":\"x\"").status()).isEqualTo(400);
        // organizacao inexistente: sem resultado (nao revela nada)
        assertThat(n(body(filtrar(a, marca, 1, 10, "\"organizationId\":\"" + UUID.randomUUID() + "\"")), "total")).isZero();

        // lista de organizacoes para o filtro
        Res orgs = a.get(AdminController.ORGANIZATIONS);
        assertThat(orgs.status()).isEqualTo(200);
        JsonNode lo = body(orgs);
        assertThat(lo.path("truncated").asBoolean()).isFalse();
        List<String> achadas = new ArrayList<>();
        lo.path("items").forEach(o -> {
            if (o.path("name").asString().startsWith(marca)) {
                achadas.add(o.path("name").asString() + "|" + o.path("status").asString() + "|" + o.path("id").asString());
                Set<String> c = new TreeSet<>();
                o.propertyNames().forEach(c::add);
                assertThat(c).containsExactlyInAnyOrder("id", "name", "status");
            }
        });
        assertThat(achadas).containsExactly(marca + " Org A|active|" + oa.id(), marca + " Org B|active|" + ob.id());
        assertThat(value("SELECT count(*) FROM admin_events WHERE detail::text ILIKE ?", "%" + marca + "%")).isEqualTo("0");

        // so com admin.users.read
        App m = login(newActiveAdmin(List.of("admin.metrics.read")));
        assertThat(m.get(AdminController.ORGANIZATIONS)).isEqualTo(new Res(403, PERMISSION));
        assertThat(new App().get(AdminController.ORGANIZATIONS)).isEqualTo(new Res(401, SESSION_ENDED));
    }

    // ------------------------------------------------------------------ permissoes

    @Test
    void permissaoDeIndicadoresNaoDaAcessoAUsuariosEViceVersa() {
        UUID alvo = identity("Pessoa Alvo", "alvo-" + UUID.randomUUID().toString().substring(0, 8) + "@cliente.test", 2, null);

        Active soMetricas = newActiveAdmin(List.of("admin.metrics.read"));
        App m = login(soMetricas);
        assertThat(m.get(AdminController.METRICS_USERS).status()).isEqualTo(200);
        assertThat(search(m, "", 1, 10)).isEqualTo(new Res(403, PERMISSION));
        assertThat(detail(m, alvo, UUID.randomUUID().toString())).isEqualTo(new Res(403, PERMISSION));
        assertThat(consultas(soMetricas.id())).isZero();
        assertThat(value("SELECT count(*) FROM admin_events WHERE admin_id = ? AND event_type = 'acesso_recusado'", soMetricas.id())).isEqualTo("2");

        App u = login(newActiveAdmin(List.of("admin.users.read")));
        assertThat(u.get(AdminController.METRICS_USERS)).isEqualTo(new Res(403, PERMISSION));
        assertThat(search(u, "", 1, 10).status()).isEqualTo(200);

        Active nenhuma = newActiveAdmin(List.of("admin.audit.read"));
        App z = login(nenhuma);
        assertThat(z.get(AdminController.METRICS_USERS)).isEqualTo(new Res(403, PERMISSION));
        assertThat(search(z, "", 1, 10)).isEqualTo(new Res(403, PERMISSION));
        assertThat(detail(z, alvo, UUID.randomUUID().toString())).isEqualTo(new Res(403, PERMISSION));
        assertThat(consultas(nenhuma.id())).isZero();

        // sem token, token da Platform ou token invalido: 401 (cookies da Platform sao ignorados)
        App anon = new App();
        assertThat(anon.get(AdminController.METRICS_USERS)).isEqualTo(new Res(401, SESSION_ENDED));
        assertThat(search(anon, "", 1, 10)).isEqualTo(new Res(401, SESSION_ENDED));
        assertThat(detail(anon, alvo, UUID.randomUUID().toString())).isEqualTo(new Res(401, SESSION_ENDED));
        HttpRequest.Builder cookie = HttpRequest.newBuilder(URI.create("http://localhost:" + anon.basePort + AdminController.METRICS_USERS)).GET()
                .header("Cookie", "nekkora_session=qualquer");
        assertThat(anon.send(cookie)).isEqualTo(new Res(401, SESSION_ENDED));
        anon.token = "nkadm_dev_000000000000_" + "A".repeat(43);
        assertThat(anon.get(AdminController.METRICS_USERS)).isEqualTo(new Res(401, SESSION_ENDED));
    }

    @Test
    void permissaoRetiradaValeNaHoraESessaoEncerradaOuVencidaInterrompe() {
        Active adm = newActiveAdmin(List.of("admin.metrics.read", "admin.users.read"));
        App a = login(adm);
        assertThat(search(a, "", 1, 1).status()).isEqualTo(200);
        asMigrator("SELECT public.admin_op_set_permissions(?, string_to_array('admin.metrics.read', ','), 'Executor de teste', 'CH-TESTE-4', "
                + "'Retirada sintetica do teste', 'teste')", adm.id());
        App b = login(adm);
        assertThat(search(b, "", 1, 1)).isEqualTo(new Res(403, PERMISSION));
        assertThat(b.get(AdminController.METRICS_USERS).status()).isEqualTo(200);

        // sessao vencida por inatividade
        exec("UPDATE admin_sessions SET last_activity_at = clock_timestamp() - interval '15 minutes 1 second' WHERE admin_id = ? AND kind = 3 AND ended_at IS NULL",
                adm.id());
        assertThat(b.get(AdminController.METRICS_USERS)).isEqualTo(new Res(401, SESSION_ENDED));

        // sessao encerrada (logout)
        App c = login(newActiveAdmin(List.of("admin.metrics.read", "admin.users.read")));
        assertThat(c.post(AdminController.LOGOUT, null).status()).isEqualTo(204);
        assertThat(c.get(AdminController.METRICS_USERS)).isEqualTo(new Res(401, SESSION_ENDED));
        assertThat(search(c, "", 1, 1)).isEqualTo(new Res(401, SESSION_ENDED));
        assertThat(detail(c, UUID.randomUUID(), UUID.randomUUID().toString())).isEqualTo(new Res(401, SESSION_ENDED));
    }

    /** Segunda barreira: as funcoes reconferem sessao e permissao no banco; a auxiliar de permissao nao e executavel pela Platform. */
    @Test
    void bancoReconfereSessaoEPermissao() throws SQLException {
        try (Connection c = DB.connectAs("nekkora_platform")) {
            try (PreparedStatement ps = c.prepareStatement("SELECT public.admin_user_detail(?, 'desenvolvimento', ?, ?)::text")) {
                ps.setString(1, "0".repeat(64));
                ps.setObject(2, UUID.randomUUID());
                ps.setObject(3, UUID.randomUUID());
                try (ResultSet rs = ps.executeQuery()) {
                    rs.next();
                    assertThat(rs.getString(1)).isEqualTo("{\"sessao\": false}");
                }
            }
            try (PreparedStatement ps = c.prepareStatement("SELECT public.admin_permission_held(gen_random_uuid(), 'admin.users.read')")) {
                ps.executeQuery();
                throw new AssertionError("a Platform nao pode executar admin_permission_held");
            } catch (SQLException e) {
                assertThat(e.getSQLState()).isEqualTo("42501");
            }
        }
        try (Connection c = DB.connectAs("nekkora_platform"); PreparedStatement ps = c.prepareStatement("SELECT count(*) FROM identity_credentials")) {
            ps.executeQuery();
        } catch (SQLException e) {
            assertThat(e.getSQLState()).isEqualTo("42501");
        }
        assertThat(value("SELECT has_table_privilege('nekkora_admin_owner', 'public.identity_credentials', 'SELECT')")).isEqualTo("f");
        assertThat(value("SELECT has_column_privilege('nekkora_admin_owner', 'public.users', 'email', 'SELECT')")).isEqualTo("f");
    }

    // ------------------------------------------------------------------ ficha e auditoria

    @Test
    void fichaComVinculosSemCamposSensiveisEAuditoriaPorAbertura(CapturedOutput out) {
        Active adm = newActiveAdmin(List.of("admin.users.read"));
        App a = login(adm);
        Org o1 = newOrganization();
        Org o2 = newOrganization();
        Org o3 = newOrganization();
        TestUser interna = internalUser(o2, true, 2);
        TestUser cliente = externalUser(o3, newClient(o3), null);
        String email = "ficha-" + UUID.randomUUID().toString().substring(0, 8) + "@cliente.test";
        UUID pessoa = identity("Pessoa da Ficha", email, 2, null);
        link(pessoa, o1.adminId());
        link(pessoa, interna.id());
        link(pessoa, cliente.id());
        exec("INSERT INTO identity_credentials (identity_id, password_hash) VALUES (?, ?)", pessoa, HASHER.generate("Senha#Ficha-Longa1".toCharArray()));
        String hash = value("SELECT password_hash FROM identity_credentials WHERE identity_id = ?", pessoa);
        // vinculo suspenso numa organizacao ativa; outra organizacao suspensa
        exec("UPDATE organization_memberships SET status = 3 WHERE user_id = ?", interna.id());
        exec("UPDATE organizations SET status = 2 WHERE organization_id = ?", o3.id());

        long antes = consultas(adm.id());
        String op = UUID.randomUUID().toString();
        Res r = detail(a, pessoa, op);
        assertThat(r.status()).isEqualTo(200);
        JsonNode f = body(r);
        Set<String> campos = new TreeSet<>();
        f.propertyNames().forEach(campos::add);
        assertThat(campos).containsExactlyInAnyOrder("id", "displayName", "email", "status", "emailVerified", "emailVerifiedAt", "createdAt", "links",
                "operation", "organizationApprovalAvailable", "organizationApprovalCapacity");
        // ADMIN-005: sem a permissao propria (e com a chave desligada nesta suite), a acao nao e oferecida e a capacidade nao vem
        assertThat(f.path("organizationApprovalAvailable").asBoolean(true)).isFalse();
        assertThat(f.path("organizationApprovalCapacity").isNull()).isTrue();
        assertThat(f.path("id").asString()).isEqualTo(pessoa.toString());
        assertThat(f.path("email").asString()).isEqualTo(email);
        assertThat(f.path("status").asString()).isEqualTo("active");
        assertThat(f.path("emailVerified").asBoolean()).isTrue();
        assertThat(f.path("links").size()).isEqualTo(3);
        List<String> vinculos = new ArrayList<>();
        for (JsonNode l : f.path("links")) {
            Set<String> lc = new TreeSet<>();
            l.propertyNames().forEach(lc::add);
            assertThat(lc).containsExactlyInAnyOrder("organizationId", "organizationName", "organizationStatus", "accountType", "accountStatus",
                    "membershipStatus", "roles", "organizationApproval");
            // ADMIN-005: a situacao de aprovacao vem separada da situacao administrativa, da conta e do vinculo (organizacao nova: aguardando)
            assertThat(l.path("organizationApproval").path("state").asString()).isEqualTo("awaiting");
            vinculos.add(l.path("organizationId").asString() + "|" + l.path("organizationStatus").asString() + "|" + l.path("accountType").asString()
                    + "|" + l.path("accountStatus").asString() + "|" + l.path("membershipStatus").asString() + "|" + l.path("roles").toString());
        }
        assertThat(vinculos).containsExactlyInAnyOrder(
                o1.id() + "|active|internal|active|active|[\"ORG_ADMIN\"]",
                o2.id() + "|active|internal|active|suspended|[]",
                o3.id() + "|suspended|client|active|active|[]");
        // nada sensivel
        String texto = r.body().toLowerCase();
        assertThat(texto).doesNotContain(hash.toLowerCase()).doesNotContain("password").doesNotContain("hash").doesNotContain("secret")
                .doesNotContain("token").doesNotContain("recovery").doesNotContain("session").doesNotContain("mfa");

        // auditoria: um evento com administrador, sessao, ambiente, data, usuario e operacao; sem conteudo da ficha
        assertThat(consultas(adm.id())).isEqualTo(antes + 1);
        assertThat(value("SELECT source || '|' || environment || '|' || (session_id IS NOT NULL) || '|' || (occurred_at > now() - interval '1 minute') "
                + "|| '|' || (detail ->> 'usuario') || '|' || (detail ->> 'operacao') FROM admin_events WHERE admin_id = ? AND event_type = 'usuario_consultado' "
                + "AND detail ->> 'operacao' = ?", adm.id(), op))
                .isEqualTo("api|desenvolvimento|true|true|" + pessoa + "|" + op);
        assertThat(value("SELECT count(*) FROM admin_events WHERE detail::text ILIKE ? OR detail::text ILIKE ?", "%" + email + "%", "%Pessoa da Ficha%"))
                .isEqualTo("0");

        // a mesma operacao repetida (nova tentativa) nao duplica; outra abertura gera outro evento
        assertThat(detail(a, pessoa, op).status()).isEqualTo(200);
        assertThat(consultas(adm.id())).isEqualTo(antes + 1);
        assertThat(detail(a, pessoa, UUID.randomUUID().toString()).status()).isEqualTo(200);
        assertThat(consultas(adm.id())).isEqualTo(antes + 2);
        // operacao reaproveitada para outra pessoa: recusada, sem evento
        UUID outra = identity("Outra Ficha", "outra-" + UUID.randomUUID().toString().substring(0, 8) + "@cliente.test", 1, null);
        assertThat(detail(a, outra, op).status()).isEqualTo(400);
        // inexistente: 404 sem evento; sem operacao ou identificador invalido: 400 sem evento
        assertThat(detail(a, UUID.randomUUID(), UUID.randomUUID().toString()).status()).isEqualTo(404);
        assertThat(detail(a, pessoa, null).status()).isEqualTo(400);
        assertThat(detail(a, pessoa, "nao-e-uuid").status()).isEqualTo(400);
        assertThat(a.send(HttpRequest.newBuilder(URI.create("http://localhost:" + a.basePort + AdminController.PREFIX + "/platform-users/abc")).GET()
                .header(AdminController.OPERATION_HEADER, UUID.randomUUID().toString())).status()).isEqualTo(400);
        assertThat(consultas(adm.id())).isEqualTo(antes + 2);

        // pendente: e-mail nao confirmado, sem vinculos
        JsonNode p = body(detail(a, outra, UUID.randomUUID().toString()));
        assertThat(p.path("status").asString()).isEqualTo("pending");
        assertThat(p.path("emailVerified").asBoolean()).isFalse();
        assertThat(p.path("emailVerifiedAt").isNull()).isTrue();
        assertThat(p.path("links").size()).isZero();

        // historico imutavel continua valendo para o evento novo
        assertThat(update("UPDATE admin_events SET detail = '{}'::jsonb WHERE admin_id = '" + adm.id() + "' AND event_type = 'usuario_consultado'"))
                .isNotNull();
        // o conteudo da ficha nao vai para o log
        assertThat(out.getAll()).doesNotContain(email).doesNotContain("Pessoa da Ficha");
    }

    /** SQLSTATE da tentativa de alterar o historico (deve ser recusada). */
    private static String update(String sql) {
        try (Connection c = DB.connectAsSuperuser(); PreparedStatement ps = c.prepareStatement(sql)) {
            ps.execute();
            return null;
        } catch (SQLException e) {
            return e.getSQLState();
        }
    }
}
