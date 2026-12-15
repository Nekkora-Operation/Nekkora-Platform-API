package com.nekkora.platform.adminapi;

import static org.assertj.core.api.Assertions.assertThat;

import java.net.URI;
import java.net.http.HttpRequest;
import java.sql.Connection;
import java.sql.SQLException;
import java.sql.Statement;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.springframework.boot.test.system.CapturedOutput;
import org.springframework.boot.test.system.OutputCaptureExtension;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;

import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;

/**
 * NEKKORA-ADMIN-005: APROVACAO de organizacao pelo Nekkora Admin (087), pela API real e o banco real, com a chave
 * {@code nekkora.admin.aprovacao-organizacoes} LIGADA. Confere: a aprovacao valida faz a MESMA transicao da 022 (aguardando ativacao
 * -> ativada) com os limites da configuracao (D1) e autoria = a aprovacao (D2), e nada mais (licencas, papeis, vinculos, automacoes,
 * situacao, bloqueio e modelo iguais); a ficha mostra a situacao de aprovacao separada da situacao administrativa, da conta e do
 * vinculo; permissao propria; confirmacao recente; inelegiveis (suspensa, encerrada, bloqueada, por licenca, ja aprovada,
 * inexistente) sem gastar chamado; repeticao, conflito, resposta perdida; clique duplo e dois administradores ao mesmo tempo; falha
 * forcada no meio sem nada parcial e repeticao depois dela; auditoria; nada sensivel no log; papeis sem acesso direto. Dados sinteticos.
 */
@ExtendWith(OutputCaptureExtension.class)
class AdminOrganizationApprovalIT extends AdminTestSupport {

    private static final JsonMapper JSON = JsonMapper.builder().build();
    private static final String JUST = "Cadastro sintetico conferido pelo suporte para liberar a organizacao";
    private static final List<String> APROVA = List.of("admin.users.read", "admin.organizations.approve");
    private static final String STEP_UP = "{\"error\":\"forbidden\",\"reason\":\"step_up_required\"}";
    private static final String PERMISSION = "{\"error\":\"forbidden\",\"reason\":\"admin_permission_required\"}";
    private static final Res INELEGIVEL = new Res(409, "{\"error\":\"conflict\",\"reason\":\"admin_organization_not_eligible\"}");
    private static final Res JA_APROVADA = new Res(409, "{\"error\":\"conflict\",\"reason\":\"admin_organization_already_approved\"}");
    private static final Res CONFLITO = new Res(409, "{\"error\":\"conflict\",\"reason\":\"admin_organization_approval_operation_conflict\"}");

    @DynamicPropertySource
    static void aprovacao(DynamicPropertyRegistry r) {
        r.add("nekkora.admin.aprovacao-organizacoes.enabled", () -> "true");
    }

    // ------------------------------------------------------------------ apoio

    private static Res aprovar(App a, UUID org, String op, String justificativa) {
        String body = "{\"reason\":" + (justificativa == null ? "null" : "\"" + justificativa + "\"") + "}";
        HttpRequest.Builder b = HttpRequest.newBuilder(URI.create("http://localhost:" + a.basePort
                + AdminController.ORGANIZATION_APPROVAL.replace("{id}", org.toString())))
                .header("Content-Type", "application/json").POST(HttpRequest.BodyPublishers.ofString(body));
        if (op != null) {
            b.header(AdminController.OPERATION_HEADER, op);
        }
        return a.send(b);
    }

    private static Res aprovar(App a, UUID org, String op) {
        return aprovar(a, org, op, JUST);
    }

    private static Res resultado(App a, String op) {
        return a.get(AdminController.ORGANIZATION_APPROVAL_RESULT.replace("{operation}", op));
    }

    private static Res ficha(App a, UUID identity) {
        HttpRequest.Builder b = HttpRequest.newBuilder(URI.create("http://localhost:" + a.basePort + AdminController.USER.replace("{id}", identity.toString())))
                .header(AdminController.OPERATION_HEADER, UUID.randomUUID().toString()).GET();
        return a.send(b);
    }

    private static JsonNode body(Res r) {
        return JSON.readTree(r.body());
    }

    private static long count(String sql, Object... params) {
        return Long.parseLong(value(sql, params));
    }

    /** Pessoa (identidade) ligada a conta do ORG_ADMIN de cada organizacao: a ficha mostra um vinculo por organizacao. */
    private static UUID pessoa(Org... orgs) {
        UUID id = UUID.randomUUID();
        exec("INSERT INTO identities (identity_id, email, display_name, status) VALUES (?, ?, 'Pessoa da Aprovacao', 1)", id,
                "aprovacao-" + id.toString().substring(0, 8) + "@cliente.test");
        exec("UPDATE identities SET email_verified_at = now(), status = 2 WHERE identity_id = ?", id);
        for (Org o : orgs) {
            exec("INSERT INTO identity_users (identity_id, user_id, link_channel) VALUES (?, ?, 'convite')", id, o.adminId());
        }
        return id;
    }

    private static String estado(UUID org) {
        return value("SELECT state || '|' || (activated_at IS NOT NULL) FROM ops_activation.organization_states WHERE organization_id = ?", org);
    }

    private static String limites(UUID org) {
        return value("SELECT string_agg(c || ':' || l.limit_mode || '/' || coalesce(l.limit_value::text, '-'), ' ' ORDER BY c) FROM generate_series(1, 5) c,"
                + " LATERAL get_effective_resource_limit(?, c) l", org);
    }

    private static long aprovacoes(UUID org) {
        return count("SELECT count(*) FROM organization_admin_approvals WHERE organization_id = ?", org);
    }

    private static long eventos(UUID org) {
        return count("SELECT count(*) FROM admin_events WHERE event_type = 'organizacao_aprovada' AND detail ->> 'organizacao' = ?", org.toString());
    }

    private static void nadaGravado(UUID org) {
        assertThat(aprovacoes(org)).isZero();
        assertThat(eventos(org)).isZero();
        assertThat(count("SELECT count(*) FROM organization_resource_limit_revisions WHERE organization_id = ? AND admin_approval_id IS NOT NULL", org)).isZero();
        assertThat(count("SELECT count(*) FROM ops_activation.activation_events WHERE organization_id = ?", org)).isZero();
    }

    /** Tudo o que a aprovacao NAO pode mexer: situacao, bloqueios, modelo, licencas, papeis, vinculos, contas e automacoes. */
    private static String retrato(UUID org) {
        return value("SELECT (SELECT status FROM organizations WHERE organization_id = ?) || '|' ||"
                + " (SELECT count(*) FROM organization_nekkora_holds WHERE organization_id = ? AND lifted_at IS NULL) || '|' ||"
                + " (SELECT coalesce(max(model), 1) FROM organization_license_enforcement WHERE organization_id = ?) || '|' ||"
                + " (SELECT count(*) FROM organization_licenses WHERE organization_id = ?) || '|' ||"
                + " (SELECT coalesce(string_agg(membership_id || ':' || role_id || ':' || status, ',' ORDER BY membership_id, role_id), '') FROM organization_role_assignments WHERE organization_id = ?) || '|' ||"
                + " (SELECT coalesce(string_agg(membership_id || ':' || status, ',' ORDER BY membership_id), '') FROM organization_memberships WHERE organization_id = ?) || '|' ||"
                + " (SELECT coalesce(string_agg(user_id || ':' || status, ',' ORDER BY user_id), '') FROM users WHERE organization_id = ?) || '|' ||"
                + " (SELECT coalesce(string_agg(automation_id || ':' || status, ',' ORDER BY automation_id), '') FROM automations WHERE organization_id = ?) || '|' ||"
                + " (SELECT count(*) FROM local_run_authorizations WHERE organization_id = ?)",
                org, org, org, org, org, org, org, org, org);
    }

    private static long numero(String chamado) {
        return Long.parseLong(chamado.substring(4));
    }

    private static void expirarConfirmacao(UUID admin) {
        exec("UPDATE admin_sessions SET step_up_at = now() - interval '6 minutes' WHERE admin_id = ? AND ended_at IS NULL", admin);
    }

    private static void renovarConfirmacao(UUID admin) {
        exec("UPDATE admin_sessions SET step_up_at = now() WHERE admin_id = ? AND ended_at IS NULL", admin);
    }

    private static void superuser(String... sqls) throws SQLException {
        try (Connection c = DB.connectAsSuperuser(); Statement st = c.createStatement()) {
            for (String s : sqls) {
                st.execute(s);
            }
        }
    }

    /** Fixture declarada: a ativacao feita ANTES pelo operador (022), preparada no banco com os gatilhos desligados so nessa escrita. */
    private static void ativadaPeloOperador(UUID org) {
        DB.asSuperuser("SET session_replication_role = replica",
                "UPDATE ops_activation.organization_states SET state = 2, activated_at = clock_timestamp(), activation_event_id = gen_random_uuid()"
                        + " WHERE organization_id = '" + org + "'",
                "SET session_replication_role = origin");
    }

    private static JsonNode vinculo(JsonNode ficha, UUID org) {
        for (JsonNode l : ficha.path("links")) {
            if (l.path("organizationId").asString().equals(org.toString())) {
                return l;
            }
        }
        throw new AssertionError("vinculo ausente na ficha: " + org);
    }

    // ------------------------------------------------------------------ fluxo

    @Test
    void aprovacaoValidaFazATransicaoDa022ComOsLimitesDaConfiguracaoENadaMais(CapturedOutput out) {
        Org o = newOrganization();
        UUID p = pessoa(o);
        Active adm = newActiveAdmin(APROVA);
        App a = login(adm);
        assertThat(estado(o.id())).isEqualTo("1|false");
        String antes = retrato(o.id());

        // a ficha mostra a situacao de aprovacao separada da situacao, da conta e do vinculo, e oferece a acao com os limites (D1)
        JsonNode f = body(ficha(a, p));
        assertThat(f.path("organizationApprovalAvailable").asBoolean()).isTrue();
        assertThat(f.path("organizationApprovalCapacity").toString())
                .isEqualTo("{\"machines\":50,\"concurrentExecutions\":5,\"pendingExecutions\":50,\"logBytesDailyAlert\":null,\"eventBytesDailyAlert\":null}");
        JsonNode l = vinculo(f, o.id());
        assertThat(l.path("organizationStatus").asString()).isEqualTo("active");
        assertThat(l.path("accountStatus").asString()).isEqualTo("active");
        assertThat(l.path("membershipStatus").asString()).isEqualTo("active");
        assertThat(l.path("organizationApproval").toString()).isEqualTo("{\"state\":\"awaiting\",\"held\":false,\"licenseModel\":\"legacy\","
                + "\"eligible\":true,\"approvedAt\":null,\"approvedBy\":null,\"ticket\":null}");

        String op = UUID.randomUUID().toString();
        Res r = aprovar(a, o.id(), op);
        assertThat(r.status()).as(r.body()).isEqualTo(200);
        JsonNode b = body(r);
        assertThat(b.path("status").asString()).isEqualTo("approved");
        assertThat(b.path("operation").asString()).isEqualTo(op);
        assertThat(b.path("organizationId").asString()).isEqualTo(o.id().toString());
        assertThat(b.path("organizationName").asString()).isEqualTo("Org teste");
        assertThat(b.path("previousState").asString() + ">" + b.path("newState").asString()).isEqualTo("awaiting>approved");
        assertThat(b.path("environment").asString()).isEqualTo("desenvolvimento");
        assertThat(b.path("capacity").toString())
                .isEqualTo("{\"machines\":50,\"concurrentExecutions\":5,\"pendingExecutions\":50,\"logBytesDailyAlert\":null,\"eventBytesDailyAlert\":null}");
        assertThat(b.path("organizationStatus").asString()).isEqualTo("active");
        assertThat(b.path("organizationApproval").path("state").asString()).isEqualTo("approved");
        assertThat(b.path("organizationApproval").path("approvedBy").asString()).isEqualTo("nekkora_admin");
        String chamado = b.path("ticket").asString();
        assertThat(chamado).matches("SUP-[0-9]+");
        assertThat(b.path("organizationApproval").path("ticket").asString()).isEqualTo(chamado);
        String aprovacao = b.path("approval").asString();

        // a transicao da 022, com os limites da configuracao e autoria = a aprovacao (D2), numa transacao
        assertThat(estado(o.id())).isEqualTo("2|true");
        assertThat(limites(o.id())).isEqualTo("1:1/50 2:1/5 3:1/50 4:2/- 5:2/-");
        assertThat(value("SELECT count(*) || '|' || count(*) FILTER (WHERE provisioned_by_user_id IS NULL AND admin_approval_id = ?::uuid)"
                + " FROM organization_resource_limit_revisions WHERE organization_id = ? AND admin_approval_id IS NOT NULL", aprovacao, o.id())).isEqualTo("5|5");
        assertThat(value("SELECT act || '|' || result || '|' || (operator_id IS NULL) || '|' || (responsible_user_id IS NULL) || '|' || (cert_serial IS NULL)"
                + " || '|' || (admin_approval_id = ?::uuid) || '|' || workers_registered || '|' || concurrent_executions || '|' || pending_executions"
                + " || '|' || cardinality(limit_revision_ids) || '|' || (motive = ?) || '|' || (s.activation_event_id = e.event_id)"
                + " FROM ops_activation.activation_events e JOIN ops_activation.organization_states s USING (organization_id) WHERE e.organization_id = ?",
                aprovacao, JUST, o.id())).isEqualTo("3|OK|true|true|true|true|50|5|50|5|true|true");
        assertThat(value("SELECT operation_id || '|' || admin_id || '|' || environment || '|' || organization_status || '|' || activation_before || '|'"
                + " || activation_after || '|' || ticket || '|' || (justification = ?) FROM organization_admin_approvals WHERE organization_id = ?", JUST, o.id()))
                .isEqualTo(op + "|" + adm.id() + "|desenvolvimento|1|1|2|" + chamado + "|true");
        // auditoria administrativa: administrador, sessao, ambiente, organizacao, situacao anterior e posterior, chamado, justificativa, operacao
        assertThat(value("SELECT source || '|' || environment || '|' || (session_id IS NOT NULL) || '|' || ticket || '|' || (reason = ?) || '|'"
                + " || (detail ->> 'organizacao') || '|' || (detail ->> 'operacao') || '|' || (detail ->> 'aprovacao') || '|' || (detail ->> 'anterior')"
                + " || '|' || (detail ->> 'posterior') FROM admin_events WHERE admin_id = ? AND event_type = 'organizacao_aprovada'", JUST, adm.id()))
                .isEqualTo("api|desenvolvimento|true|" + chamado + "|true|" + o.id() + "|" + op + "|" + aprovacao + "|aguardando_aprovacao|aprovada");

        // NADA mais mudou: situacao, bloqueio, modelo, licencas, papeis, vinculos, contas, automacoes, autorizacoes de execucao
        assertThat(retrato(o.id())).isEqualTo(antes);

        // a Platform passa a ver a organizacao ativada (a mesma leitura de /me/organizations e /o/{org}/me), pelo papel dela
        try (Connection c = DB.connectAs("nekkora_platform"); Statement st = c.createStatement();
             java.sql.ResultSet rs = st.executeQuery("SELECT activation_state FROM public.org_activation_states(ARRAY['" + o.id() + "']::uuid[])")) {
            assertThat(rs.next()).isTrue();
            assertThat(rs.getShort(1)).isEqualTo((short) 2);
        } catch (SQLException e) {
            throw new IllegalStateException(e);
        }

        // a ficha atualizada
        JsonNode depois = vinculo(body(ficha(a, p)), o.id()).path("organizationApproval");
        assertThat(depois.path("state").asString() + "|" + depois.path("eligible").asBoolean() + "|" + depois.path("approvedBy").asString() + "|"
                + depois.path("ticket").asString()).isEqualTo("approved|false|nekkora_admin|" + chamado);
        assertThat(depois.path("approvedAt").isNull()).isFalse();

        // nada sensivel no log: nem justificativa nem chamado
        assertThat(out.getAll()).contains("evento=admin.organizacao_aprovada").doesNotContain(JUST).doesNotContain(chamado);
    }

    @Test
    void semPermissaoPropriaNadaEFeitoEAFichaNaoOfereceAAcao() {
        Org o = newOrganization();
        UUID p = pessoa(o);
        App leitor = login(newActiveAdmin(List.of("admin.users.read")));
        JsonNode f = body(ficha(leitor, p));
        assertThat(f.path("organizationApprovalAvailable").asBoolean(true)).isFalse();
        assertThat(f.path("organizationApprovalCapacity").isNull()).isTrue();
        assertThat(vinculo(f, o.id()).path("organizationApproval").path("state").asString()).as("a situacao aparece mesmo sem a permissao").isEqualTo("awaiting");
        assertThat(aprovar(leitor, o.id(), UUID.randomUUID().toString())).isEqualTo(new Res(403, PERMISSION));
        assertThat(resultado(leitor, UUID.randomUUID().toString())).isEqualTo(new Res(403, PERMISSION));
        App licencas = login(newActiveAdmin(List.of("admin.licenses.read", "admin.licenses.write")));
        assertThat(aprovar(licencas, o.id(), UUID.randomUUID().toString())).isEqualTo(new Res(403, PERMISSION));
        nadaGravado(o.id());
        assertThat(estado(o.id())).isEqualTo("1|false");
        // permissao retirada pelo procedimento: vale na hora
        Active adm = newActiveAdmin(APROVA);
        App a = login(adm);
        asMigrator("SELECT public.admin_op_set_permissions(?, ARRAY['admin.users.read'], 'Executor de teste', 'CH-TESTE-9', 'Retirada sintetica do teste', 'teste')",
                adm.id());
        assertThat(aprovar(a, o.id(), UUID.randomUUID().toString())).isEqualTo(new Res(403, PERMISSION));
        nadaGravado(o.id());
    }

    @Test
    void confirmacaoVencidaRecusaSemGastarChamado() {
        Org o1 = newOrganization();
        Org o2 = newOrganization();
        Active adm = newActiveAdmin(APROVA);
        App a = login(adm);
        Res r1 = aprovar(a, o1.id(), UUID.randomUUID().toString());
        assertThat(r1.status()).as(r1.body()).isEqualTo(200);
        long n1 = numero(body(r1).path("ticket").asString());
        expirarConfirmacao(adm.id());
        String op = UUID.randomUUID().toString();
        assertThat(aprovar(a, o2.id(), op)).isEqualTo(new Res(403, STEP_UP));
        nadaGravado(o2.id());
        assertThat(estado(o2.id())).isEqualTo("1|false");
        assertThat(resultado(a, op).status()).as("nada gravado para a operacao").isEqualTo(404);
        // confirmada de novo (o aplicativo pede a confirmacao e repete a MESMA operacao): aprova, com o numero seguinte
        renovarConfirmacao(adm.id());
        Res r2 = aprovar(a, o2.id(), op);
        assertThat(r2.status()).as(r2.body()).isEqualTo(200);
        assertThat(numero(body(r2).path("ticket").asString())).as("a recusa nao gastou numero").isEqualTo(n1 + 1);
    }

    @Test
    void inelegiveisRecusadasSemEfeitoESemGastarChamado() {
        Active adm = newActiveAdmin(APROVA);
        App a = login(adm);
        Org base = newOrganization();
        long n0 = numero(body(aprovar(a, base.id(), UUID.randomUUID().toString())).path("ticket").asString());

        Org suspensa = newOrganization();
        DB.asSuperuser("UPDATE organizations SET status = 2 WHERE organization_id = '" + suspensa.id() + "'");
        Org encerrada = newOrganization();
        DB.asSuperuser("UPDATE organizations SET status = 3 WHERE organization_id = '" + encerrada.id() + "'");
        Org bloqueada = newOrganization();
        DB.asSuperuser("INSERT INTO organization_nekkora_holds (organization_id, reason, registered_by) VALUES ('" + bloqueada.id()
                + "', 'Bloqueio sintetico do teste', 'Teste ADMIN-005')");
        Org porLicenca = newOrganization();
        UUID ato = UUID.randomUUID();
        DB.asSuperuser("INSERT INTO organization_license_acts (act_id, organization_id, act, operator_user_id, justification) VALUES ('" + ato + "', '"
                        + porLicenca.id() + "', 6, '" + porLicenca.adminId() + "', 'modelo por licenca ligado na massa do teste')",
                "INSERT INTO organization_license_enforcement (organization_id, model, act_id) VALUES ('" + porLicenca.id() + "', 2, '" + ato + "')");
        Org peloOperador = newOrganization();
        ativadaPeloOperador(peloOperador.id());

        UUID p = pessoa(suspensa, encerrada, bloqueada, porLicenca, peloOperador);
        JsonNode f = body(ficha(a, p));
        assertThat(vinculo(f, suspensa.id()).path("organizationStatus").asString() + "|" + vinculo(f, suspensa.id()).path("organizationApproval").path("eligible").asBoolean())
                .isEqualTo("suspended|false");
        assertThat(vinculo(f, encerrada.id()).path("organizationStatus").asString()).isEqualTo("closed");
        assertThat(vinculo(f, bloqueada.id()).path("organizationApproval").path("held").asBoolean()).isTrue();
        assertThat(vinculo(f, porLicenca.id()).path("organizationApproval").path("state").asString()).isEqualTo("not_applicable");
        assertThat(vinculo(f, peloOperador.id()).path("organizationApproval").path("state").asString() + "|"
                + vinculo(f, peloOperador.id()).path("organizationApproval").path("approvedBy").asString()).isEqualTo("approved|operator");
        for (Org o : List.of(suspensa, encerrada, bloqueada, porLicenca, peloOperador)) {
            assertThat(vinculo(f, o.id()).path("organizationApproval").path("eligible").asBoolean()).as(o.id().toString()).isFalse();
        }

        String[] antes = {retrato(suspensa.id()), retrato(encerrada.id()), retrato(bloqueada.id()), retrato(porLicenca.id()), retrato(peloOperador.id())};
        assertThat(aprovar(a, suspensa.id(), UUID.randomUUID().toString())).isEqualTo(INELEGIVEL);
        assertThat(aprovar(a, encerrada.id(), UUID.randomUUID().toString())).isEqualTo(INELEGIVEL);
        assertThat(aprovar(a, bloqueada.id(), UUID.randomUUID().toString())).isEqualTo(INELEGIVEL);
        assertThat(aprovar(a, porLicenca.id(), UUID.randomUUID().toString())).isEqualTo(INELEGIVEL);
        assertThat(aprovar(a, peloOperador.id(), UUID.randomUUID().toString())).isEqualTo(JA_APROVADA);
        assertThat(aprovar(a, base.id(), UUID.randomUUID().toString())).as("ja aprovada pelo Admin").isEqualTo(JA_APROVADA);
        assertThat(aprovar(a, UUID.randomUUID(), UUID.randomUUID().toString()).status()).isEqualTo(404);
        int i = 0;
        for (Org o : List.of(suspensa, encerrada, bloqueada, porLicenca, peloOperador)) {
            nadaGravado(o.id());
            assertThat(retrato(o.id())).isEqualTo(antes[i++]);
        }
        assertThat(estado(suspensa.id()) + "," + estado(bloqueada.id()) + "," + estado(porLicenca.id())).isEqualTo("1|false,1|false,1|false");
        assertThat(aprovacoes(base.id())).isEqualTo(1);

        // bloqueio levantado (pelo procedimento): passa a ser elegivel; nenhuma recusa acima gastou numero
        DB.asSuperuser("UPDATE organization_nekkora_holds SET lifted_at = clock_timestamp(), lifted_by = 'Teste ADMIN-005', lift_reason = 'Levantamento sintetico do teste'"
                + " WHERE organization_id = '" + bloqueada.id() + "'");
        Res ok = aprovar(a, bloqueada.id(), UUID.randomUUID().toString());
        assertThat(ok.status()).as(ok.body()).isEqualTo(200);
        assertThat(numero(body(ok).path("ticket").asString())).isEqualTo(n0 + 1);
        // parametros invalidos: 400, nada gravado
        Org outra = newOrganization();
        assertThat(aprovar(a, outra.id(), UUID.randomUUID().toString(), "curta").status()).isEqualTo(400);
        assertThat(aprovar(a, outra.id(), UUID.randomUUID().toString(), null).status()).isEqualTo(400);
        assertThat(aprovar(a, outra.id(), null).status()).isEqualTo(400);
        assertThat(aprovar(a, outra.id(), "nao-e-uuid").status()).isEqualTo(400);
        nadaGravado(outra.id());
    }

    @Test
    void repeticaoDevolveOResultadoGravadoOutrosDadosConflitamERespostaPerdidaERecuperada() {
        Org o = newOrganization();
        Org outra = newOrganization();
        Active adm = newActiveAdmin(APROVA);
        App a = login(adm);
        String op = UUID.randomUUID().toString();
        Res r1 = aprovar(a, o.id(), op);
        assertThat(r1.status()).as(r1.body()).isEqualTo(200);
        JsonNode b1 = body(r1);

        // a resposta "se perdeu": o aplicativo repete a MESMA operacao com os mesmos dados
        Res r2 = aprovar(a, o.id(), op);
        assertThat(r2.status()).isEqualTo(200);
        JsonNode b2 = body(r2);
        assertThat(b2.path("status").asString()).isEqualTo("already_approved");
        for (String f : List.of("ticket", "approval", "event", "registeredAt", "capacity")) {
            assertThat(b2.get(f)).as(f).isEqualTo(b1.get(f));
        }
        // vale mesmo com a confirmacao recente vencida (nada novo acontece)
        expirarConfirmacao(adm.id());
        assertThat(body(aprovar(a, o.id(), op)).path("status").asString()).isEqualTo("already_approved");
        renovarConfirmacao(adm.id());
        assertThat(aprovacoes(o.id())).isEqualTo(1);
        assertThat(eventos(o.id())).isEqualTo(1);

        // a mesma operacao com outros dados: 409, nada gravado
        assertThat(aprovar(a, o.id(), op, JUST + " (outra)")).isEqualTo(CONFLITO);
        assertThat(aprovar(a, outra.id(), op)).isEqualTo(CONFLITO);
        nadaGravado(outra.id());
        assertThat(estado(outra.id())).isEqualTo("1|false");

        // resultado da operacao (resposta perdida): o mesmo, sem aprovar nada
        Res g = resultado(a, op);
        assertThat(g.status()).as(g.body()).isEqualTo(200);
        assertThat(body(g).path("status").asString()).isEqualTo("already_approved");
        assertThat(body(g).path("ticket")).isEqualTo(b1.get("ticket"));
        assertThat(body(g).path("event")).isEqualTo(b1.get("event"));
        // operacao sem aprovacao: 404 (pode ser pedida de novo com a mesma operacao)
        assertThat(resultado(a, UUID.randomUUID().toString()).status()).isEqualTo(404);
        // a operacao de OUTRO administrador nao e visivel
        App outroAdm = login(newActiveAdmin(APROVA));
        assertThat(resultado(outroAdm, op).status()).isEqualTo(404);
        assertThat(aprovacoes(o.id())).isEqualTo(1);
    }

    @Test
    void cliqueDuploComAMesmaOperacaoAprovaUmaVez() throws Exception {
        Org o = newOrganization();
        App a = login(newActiveAdmin(APROVA));
        String op = UUID.randomUUID().toString();
        int n = 8;
        ExecutorService pool = Executors.newFixedThreadPool(n);
        CountDownLatch start = new CountDownLatch(1);
        List<Future<Res>> fs = new ArrayList<>();
        for (int i = 0; i < n; i++) {
            fs.add(pool.submit(() -> {
                start.await();
                return aprovar(a, o.id(), op);
            }));
        }
        start.countDown();
        Set<String> aprovs = new HashSet<>();
        int novos = 0;
        for (Future<Res> f : fs) {
            Res r = f.get(60, TimeUnit.SECONDS);
            assertThat(r.status()).as(r.body()).isEqualTo(200);
            aprovs.add(body(r).path("approval").asString());
            if ("approved".equals(body(r).path("status").asString())) {
                novos++;
            }
        }
        pool.shutdownNow();
        assertThat(aprovs).hasSize(1);
        assertThat(novos).isEqualTo(1);
        assertThat(aprovacoes(o.id())).isEqualTo(1);
        assertThat(eventos(o.id())).isEqualTo(1);
        assertThat(count("SELECT count(*) FROM organization_resource_limit_revisions WHERE organization_id = ? AND admin_approval_id IS NOT NULL", o.id())).isEqualTo(5);
    }

    @Test
    void doisAdministradoresAoMesmoTempoUmAprovaOOutroRecebeJaAprovadaSemGastarChamado() throws Exception {
        Org o = newOrganization();
        int n = 6;
        List<App> apps = new ArrayList<>();
        for (int i = 0; i < n; i++) {
            apps.add(login(newActiveAdmin(APROVA)));
        }
        Org marco = newOrganization();
        long n0 = numero(body(aprovar(apps.get(0), marco.id(), UUID.randomUUID().toString())).path("ticket").asString());
        ExecutorService pool = Executors.newFixedThreadPool(n);
        CountDownLatch start = new CountDownLatch(1);
        List<Future<Res>> fs = new ArrayList<>();
        for (App a : apps) {
            fs.add(pool.submit(() -> {
                start.await();
                return aprovar(a, o.id(), UUID.randomUUID().toString());
            }));
        }
        start.countDown();
        int aprovadas = 0;
        int jaAprovadas = 0;
        String chamado = null;
        for (Future<Res> f : fs) {
            Res r = f.get(60, TimeUnit.SECONDS);
            if (r.status() == 200) {
                aprovadas++;
                chamado = body(r).path("ticket").asString();
            } else {
                assertThat(r).isEqualTo(JA_APROVADA);
                jaAprovadas++;
            }
        }
        pool.shutdownNow();
        assertThat(aprovadas).isEqualTo(1);
        assertThat(jaAprovadas).isEqualTo(n - 1);
        assertThat(aprovacoes(o.id())).isEqualTo(1);
        assertThat(eventos(o.id())).isEqualTo(1);
        assertThat(count("SELECT count(*) FROM ops_activation.activation_events WHERE organization_id = ?", o.id())).isEqualTo(1);
        assertThat(count("SELECT count(*) FROM organization_resource_limit_revisions WHERE organization_id = ? AND admin_approval_id IS NOT NULL", o.id())).isEqualTo(5);
        assertThat(numero(chamado)).as("as recusas concorrentes nao gastaram numero").isEqualTo(n0 + 1);
    }

    @Test
    void falhaForcadaNoMeioNaoDeixaNadaEAMesmaOperacaoPodeSerRepetida() throws Exception {
        Org o = newOrganization();
        Active adm = newActiveAdmin(APROVA);
        App a = login(adm);
        String op = UUID.randomUUID().toString();
        String antes = retrato(o.id());
        String limitesAntes = limites(o.id());
        String fn = "teste_falha_" + o.id().toString().replace("-", "");
        // gatilho TEMPORARIO, so desta organizacao (fixture declarada, como superusuario): a quarta revisao de limite falha
        superuser("CREATE FUNCTION public." + fn + "() RETURNS trigger LANGUAGE plpgsql AS $$ BEGIN IF NEW.resource_code = 4 THEN"
                        + " RAISE EXCEPTION 'falha forcada do teste'; END IF; RETURN NEW; END $$",
                "CREATE TRIGGER " + fn + " BEFORE INSERT ON public.organization_resource_limit_revisions FOR EACH ROW WHEN (NEW.organization_id = '" + o.id()
                        + "') EXECUTE FUNCTION public." + fn + "()");
        try {
            Res r = aprovar(a, o.id(), op);
            assertThat(r.status()).as(r.body()).isEqualTo(500);
            nadaGravado(o.id());
            assertThat(estado(o.id())).isEqualTo("1|false");
            assertThat(limites(o.id())).isEqualTo(limitesAntes);
            assertThat(count("SELECT count(*) FROM ops_activation.open_acts")).as("nenhum ato em curso sobra").isZero();
            assertThat(resultado(a, op).status()).as("sem resultado gravado").isEqualTo(404);
        } finally {
            superuser("DROP TRIGGER " + fn + " ON public.organization_resource_limit_revisions", "DROP FUNCTION public." + fn + "()");
        }
        // sem a falha, a MESMA operacao conclui (nada ficou registrado dela)
        Res r = aprovar(a, o.id(), op);
        assertThat(r.status()).as(r.body()).isEqualTo(200);
        assertThat(body(r).path("status").asString()).isEqualTo("approved");
        assertThat(estado(o.id())).isEqualTo("2|true");
        assertThat(retrato(o.id())).isEqualTo(antes);
    }

    @Test
    void papeisSemAcessoDiretoTabelasSoDeInclusaoEOAtoDoOperadorContinuaExigindoOperador() throws Exception {
        // a Platform nao executa as funcoes de dominio nem le as tabelas novas; o dono administrativo nao usa o schema da ativacao
        for (String f : List.of("public.org_admin_approval_apply(uuid, uuid, text, uuid, uuid, text, text)", "public.org_admin_approval_lock(uuid)",
                "public.org_admin_approval_situation(uuid)", "public.org_admin_approval_capacity()",
                "public.provision_resource_limit_by_approval(uuid, integer, smallint, bigint, uuid)")) {
            assertThat(value("SELECT has_function_privilege('nekkora_platform', ?, 'EXECUTE')", f)).as(f).isEqualTo("f");
        }
        assertThat(value("SELECT has_function_privilege('nekkora_admin_owner', 'public.provision_resource_limit_by_approval(uuid, integer, smallint, bigint, uuid)', 'EXECUTE')"))
                .isEqualTo("f");
        assertThat(value("SELECT has_table_privilege('nekkora_platform', 'public.organization_admin_approvals', 'SELECT,INSERT')")).isEqualTo("f");
        assertThat(value("SELECT has_table_privilege('nekkora_platform', 'public.organization_approval_capacity', 'SELECT,UPDATE')")).isEqualTo("f");
        assertThat(value("SELECT has_schema_privilege('nekkora_admin_owner', 'ops_activation', 'USAGE')")).isEqualTo("f");
        assertThat(value("SELECT has_table_privilege('nekkora_admin_owner', 'public.organization_resource_limit_revisions', 'SELECT,INSERT')")).isEqualTo("f");

        // aprovacao feita; a tabela e so de inclusao (nem o superusuario altera ou apaga)
        Org o = newOrganization();
        Res r = aprovar(login(newActiveAdmin(APROVA)), o.id(), UUID.randomUUID().toString());
        assertThat(r.status()).as(r.body()).isEqualTo(200);
        String aprov = body(r).path("approval").asString();
        for (String sql : List.of("UPDATE organization_admin_approvals SET ticket = 'SUP-1' WHERE approval_id = '" + aprov + "'",
                "DELETE FROM organization_admin_approvals WHERE approval_id = '" + aprov + "'",
                "UPDATE ops_activation.organization_states SET state = 1 WHERE organization_id = '" + o.id() + "'")) {
            try {
                superuser(sql);
                throw new AssertionError("deveria recusar: " + sql);
            } catch (SQLException e) {
                assertThat(e.getSQLState()).isNotNull();
            }
        }
        // o evento do ato 3 exige a aprovacao e proibe operador; os atos 1 e 2 continuam exigindo operador e conta responsavel
        for (String sql : List.of(
                "INSERT INTO ops_activation.activation_events (act, organization_id, result, motive, workers_registered, concurrent_executions,"
                        + " pending_executions, limit_revision_ids) VALUES (3, '" + o.id() + "', 'OK', 'motivo', 1, 1, 1, ARRAY[gen_random_uuid(),"
                        + " gen_random_uuid(), gen_random_uuid(), gen_random_uuid(), gen_random_uuid()])",
                "INSERT INTO ops_activation.activation_events (act, organization_id, result, motive, workers_registered, concurrent_executions,"
                        + " pending_executions, limit_revision_ids, admin_approval_id) VALUES (1, '" + o.id() + "', 'OK', 'motivo', 1, 1, 1,"
                        + " ARRAY[gen_random_uuid(), gen_random_uuid(), gen_random_uuid(), gen_random_uuid(), gen_random_uuid()], '" + aprov + "')")) {
            try {
                superuser(sql);
                throw new AssertionError("deveria recusar: " + sql);
            } catch (SQLException e) {
                assertThat(e.getSQLState()).isEqualTo("23514");
            }
        }
        // a revisao de limite tem exatamente um autor
        try {
            superuser("INSERT INTO organization_resource_limit_revisions (organization_id, resource_code, revision_number, effective_from, limit_mode,"
                    + " limit_value) VALUES ('" + o.id() + "', 1, 99, now(), 1, 1)");
            throw new AssertionError("revisao sem autor deveria ser recusada");
        } catch (SQLException e) {
            assertThat(e.getSQLState()).isEqualTo("23514");
        }
    }
}
