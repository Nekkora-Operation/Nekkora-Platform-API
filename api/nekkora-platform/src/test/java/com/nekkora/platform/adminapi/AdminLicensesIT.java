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
 * NEKKORA-ADMIN-004: concessao MANUAL de licencas pelo Nekkora Admin (085), pela API real e o banco real, com a chave
 * {@code nekkora.admin.licencas} LIGADA. Confere: 1 e N licencas numa transacao, cada uma ligada a operacao; validade calculada no
 * banco; limites (1-20, 1-12, justificativa); permissoes (leitura e escrita), confirmacao recente; elegibilidade (suspensa,
 * encerrada, bloqueada recusadas; aguardando ativacao e modelo anterior aceitas, sem ativar nada); repeticao, conflito,
 * concorrencia e resposta perdida; falha forcada no meio sem nada parcial; auditoria; nada sensivel no log. Ajuste de 08/12: o
 * resumo (validas, em uso, disponiveis, vencidas, encerradas, futuras) e o ENCERRAMENTO de uma licenca livre ou vinculada (nada
 * apagado, vinculo encerrado, auditoria), recusas (permissao, confirmacao, ja encerrada, outra organizacao), repeticao, conflito,
 * concorrencia e repeticao depois de uma falha. Dados sinteticos.
 */
@ExtendWith(OutputCaptureExtension.class)
class AdminLicensesIT extends AdminTestSupport {

    private static final JsonMapper JSON = JsonMapper.builder().build();
    private static final String JUST = "Cliente sintetico pediu licencas de monitoracao pelo suporte";
    private static final List<String> RW = List.of("admin.licenses.read", "admin.licenses.write");
    private static final String STEP_UP = "{\"error\":\"forbidden\",\"reason\":\"step_up_required\"}";
    private static final String PERMISSION = "{\"error\":\"forbidden\",\"reason\":\"admin_permission_required\"}";

    @DynamicPropertySource
    static void licencas(DynamicPropertyRegistry r) {
        r.add("nekkora.admin.licencas.enabled", () -> "true");
        r.add("nekkora.admin.licencas.encerramento.enabled", () -> "true");
    }

    // ------------------------------------------------------------------ apoio

    private static Res conceder(App a, UUID org, String op, Integer quantidade, Integer meses, String justificativa) {
        String body = "{\"quantity\":" + quantidade + ",\"months\":" + meses + ",\"reason\":"
                + (justificativa == null ? "null" : "\"" + justificativa + "\"") + "}";
        HttpRequest.Builder b = HttpRequest.newBuilder(URI.create("http://localhost:" + a.basePort
                + AdminController.LICENSE_GRANT.replace("{id}", org.toString())))
                .header("Content-Type", "application/json").POST(HttpRequest.BodyPublishers.ofString(body));
        if (op != null) {
            b.header(AdminController.OPERATION_HEADER, op);
        }
        return a.send(b);
    }

    private static Res conceder(App a, UUID org, String op, int quantidade, int meses) {
        return conceder(a, org, op, quantidade, meses, JUST);
    }

    private static JsonNode body(Res r) {
        return JSON.readTree(r.body());
    }

    private static long count(String sql, Object... params) {
        return Long.parseLong(value(sql, params));
    }

    private static long licencas(UUID org) {
        return count("SELECT count(*) FROM organization_licenses WHERE organization_id = ?", org);
    }

    private static long concessoes(UUID org) {
        return count("SELECT count(*) FROM license_admin_grants WHERE organization_id = ?", org);
    }

    private static long eventos(UUID org) {
        return count("SELECT count(*) FROM admin_events WHERE event_type = 'licencas_concedidas' AND detail ->> 'organizacao' = ?", org.toString());
    }

    private static void nadaGravado(UUID org) {
        assertThat(licencas(org)).isZero();
        assertThat(concessoes(org)).isZero();
        assertThat(eventos(org)).isZero();
        assertThat(count("SELECT count(*) FROM organization_license_periods WHERE organization_id = ?", org)).isZero();
        assertThat(count("SELECT count(*) FROM organization_license_acts WHERE organization_id = ?", org)).isZero();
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

    /** SQL declarado como superusuario, em varias instrucoes na mesma conexao (gatilho temporario, papel). */
    private static void superuser(String... sqls) throws SQLException {
        try (Connection c = DB.connectAsSuperuser(); Statement st = c.createStatement()) {
            for (String s : sqls) {
                st.execute(s);
            }
        }
    }

    private static final String JUST_FIM = "Cliente sintetico pediu para encerrar a licenca pelo suporte";

    private static Res encerrar(App a, UUID org, String licenca, String op, String justificativa) {
        String body = "{\"reason\":" + (justificativa == null ? "null" : "\"" + justificativa + "\"") + "}";
        HttpRequest.Builder b = HttpRequest.newBuilder(URI.create("http://localhost:" + a.basePort
                + AdminController.LICENSE_END.replace("{id}", org.toString()).replace("{license}", licenca)))
                .header("Content-Type", "application/json").POST(HttpRequest.BodyPublishers.ofString(body));
        if (op != null) {
            b.header(AdminController.OPERATION_HEADER, op);
        }
        return a.send(b);
    }

    private static Res encerrar(App a, UUID org, String licenca, String op) {
        return encerrar(a, org, licenca, op, JUST_FIM);
    }

    /** Ids das licencas concedidas, pelo numero. */
    private static List<String> idsDe(Res concessao) {
        List<String> ids = new ArrayList<>();
        body(concessao).get("licenses").forEach(l -> ids.add(l.get("id").asString()));
        return ids;
    }

    /** Fixture declarada (superusuario): ambiente, automacao ativa e o vinculo da licenca a ela, como o administrador da organizacao faria. */
    private static UUID vincular(Org o, String licenca, String nome) {
        UUID w = UUID.randomUUID();
        UUID aut = UUID.randomUUID();
        exec("INSERT INTO workspaces (workspace_id, organization_id, client_id, name, status) VALUES (?, ?, NULL, ?, 1)", w, o.id(), "Ambiente " + w);
        exec("INSERT INTO automations (automation_id, organization_id, workspace_id, name, description, status, created_by_membership_id)"
                + " VALUES (?, ?, ?, ?, NULL, 1, ?)", aut, o.id(), w, nome, o.adminMembership());
        exec("INSERT INTO organization_license_assignments (organization_id, license_id, workspace_id, automation_id, assigned_by_membership_id)"
                + " VALUES (?, ?::uuid, ?, ?, ?)", o.id(), licenca, w, aut, o.adminMembership());
        return aut;
    }

    private static JsonNode lista(App a, UUID org) {
        Res l = a.get(AdminController.LICENSE_LIST.replace("{id}", org.toString()));
        assertThat(l.status()).as(l.body()).isEqualTo(200);
        assertThat(body(l).get("endEnabled").asBoolean(false)).as("encerramento ligado nesta suite").isTrue();
        return body(l);
    }

    private static List<Long> resumo(JsonNode lista) {
        JsonNode s = lista.get("summary");
        List<Long> r = new ArrayList<>();
        for (String f : List.of("valid", "inUse", "available", "scheduled", "expired", "ended", "total")) {
            r.add(s.get(f).asLong());
        }
        return r;
    }

    private static long encerradas(UUID org) {
        return count("SELECT count(*) FROM organization_licenses WHERE organization_id = ? AND ended_at IS NOT NULL", org);
    }

    // ------------------------------------------------------------------ fluxo

    @Test
    void concedeNLicencasNumaOperacaoCadaUmaLigadaAOperacaoComAuditoriaENadaSensivelNoLog(CapturedOutput out) {
        Org o = newOrganization();
        Active adm = newActiveAdmin(RW);
        App a = login(adm);
        String op = UUID.randomUUID().toString();

        Res r = conceder(a, o.id(), op, 3, 1);
        assertThat(r.status()).as(r.body()).isEqualTo(200);
        JsonNode b = body(r);
        assertThat(b.get("status").asString()).isEqualTo("granted");
        assertThat(b.get("quantity").asInt()).isEqualTo(3);
        assertThat(b.get("months").asInt()).isEqualTo(1);
        assertThat(b.get("operation").asString()).isEqualTo(op);
        assertThat(b.get("organizationId").asString()).isEqualTo(o.id().toString());
        assertThat(b.get("environment").asString()).isEqualTo("desenvolvimento");
        String chamado = b.get("ticket").asString();
        assertThat(chamado).matches("SUP-[0-9]+");
        List<String> ids = new ArrayList<>();
        List<Long> numeros = new ArrayList<>();
        b.get("licenses").forEach(l -> {
            ids.add(l.get("id").asString());
            numeros.add(l.get("number").asLong());
        });
        assertThat(ids).hasSize(3).doesNotHaveDuplicates();
        assertThat(numeros).containsExactly(1L, 2L, 3L);
        // o fim e o calculado pelo banco: mesmo dia e hora, 1 mes depois, no calendario de Brasilia
        assertThat(value("SELECT (ends_at = license_admin_validity_end(starts_at, 1)) AND starts_at <= now() AND starts_at > now() - interval '1 minute'"
                + " FROM license_admin_grants WHERE operation_id = ?::uuid", op)).isEqualTo("t");
        assertThat(java.time.Instant.parse(b.get("endsAt").asString())).isAfter(java.time.Instant.parse(b.get("startsAt").asString()).plus(java.time.Duration.ofDays(27)));

        // banco: 1 operacao; 3 licencas, 3 periodos de concessao (kind 1) com as datas da operacao, 3 atos 1 ligados a operacao,
        // sem operador da Platform, com a justificativa; nenhuma vinculada
        assertThat(concessoes(o.id())).isEqualTo(1);
        String grant = b.get("grant").asString();
        assertThat(value("SELECT admin_id || '|' || environment || '|' || quantity || '|' || months || '|' || ticket || '|' || justification"
                + " FROM license_admin_grants WHERE grant_id = ?::uuid", grant))
                .isEqualTo(adm.id() + "|desenvolvimento|3|1|" + chamado + "|" + JUST);
        assertThat(licencas(o.id())).isEqualTo(3);
        assertThat(count("SELECT count(*) FROM organization_license_periods p JOIN license_admin_grants g ON g.grant_id = ?::uuid"
                + " WHERE p.organization_id = ? AND p.kind = 1 AND p.period_number = 1 AND p.starts_at = g.starts_at AND p.ends_at = g.ends_at", grant, o.id()))
                .isEqualTo(3);
        assertThat(count("SELECT count(*) FROM organization_license_acts WHERE organization_id = ? AND act = 1 AND admin_grant_id = ?::uuid"
                + " AND operator_user_id IS NULL AND justification = ?", o.id(), grant, JUST)).isEqualTo(3);
        assertThat(count("SELECT count(DISTINCT license_id) FROM organization_license_acts WHERE admin_grant_id = ?::uuid", grant)).isEqualTo(3);
        assertThat(count("SELECT count(*) FROM organization_license_assignments WHERE organization_id = ?", o.id())).isZero();

        // auditoria: administrador, sessao, ambiente, chamado, justificativa, organizacao, operacao, concessao, quantidade e meses
        assertThat(value("SELECT environment || '|' || source || '|' || ticket || '|' || reason || '|' || (session_id IS NOT NULL) || '|'"
                + " || (detail ->> 'organizacao') || '|' || (detail ->> 'operacao') || '|' || (detail ->> 'concessao') || '|' || (detail ->> 'quantidade')"
                + " || '|' || (detail ->> 'meses') FROM admin_events WHERE admin_id = ? AND event_type = 'licencas_concedidas'", adm.id()))
                .isEqualTo("desenvolvimento|api|" + chamado + "|" + JUST + "|true|" + o.id() + "|" + op + "|" + grant + "|3|1");
        assertThat(b.get("event").asLong()).isEqualTo(count("SELECT event_id FROM admin_events WHERE admin_id = ? AND event_type = 'licencas_concedidas'", adm.id()));

        // a lista da organizacao: as 3 vigentes, livres, com a operacao e o chamado de origem
        Res l = a.get(AdminController.LICENSE_LIST.replace("{id}", o.id().toString()));
        assertThat(l.status()).as(l.body()).isEqualTo(200);
        JsonNode lb = body(l);
        assertThat(lb.get("organization").get("licenseModel").asString()).isEqualTo("legacy");
        assertThat(lb.get("total").asLong()).isEqualTo(3);
        lb.get("items").forEach(it -> {
            assertThat(it.get("status").asString()).isEqualTo("active");
            assertThat(it.get("assigned").asBoolean()).isFalse();
            assertThat(it.get("grantOperation").asString()).isEqualTo(op);
            assertThat(it.get("ticket").asString()).isEqualTo(chamado);
        });
        // a busca por identificador mostra os totais
        Res s = a.post(AdminController.LICENSE_ORGANIZATIONS, json("query", o.id().toString()));
        assertThat(s.status()).isEqualTo(200);
        JsonNode item = body(s).get("items").get(0);
        assertThat(item.get("activeLicenses").asLong()).isEqualTo(3);
        assertThat(item.get("status").asString()).isEqualTo("active");
        assertThat(item.get("held").asBoolean()).isFalse();

        // uma licenca por 12 meses: outra operacao, outro chamado (o seguinte), numero 4
        Res r2 = conceder(a, o.id(), UUID.randomUUID().toString(), 1, 12);
        assertThat(r2.status()).as(r2.body()).isEqualTo(200);
        assertThat(numero(body(r2).get("ticket").asString())).isEqualTo(numero(chamado) + 1);
        assertThat(body(r2).get("licenses").get(0).get("number").asLong()).isEqualTo(4);
        assertThat(value("SELECT ends_at = license_admin_validity_end(starts_at, 12) FROM license_admin_grants WHERE grant_id = ?::uuid",
                body(r2).get("grant").asString())).isEqualTo("t");

        // nada sensivel no log: chamado e justificativa
        assertThat(out.getAll()).doesNotContain(chamado).doesNotContain("SUP-").doesNotContain("pediu licencas de monitoracao");
    }

    @Test
    void limitesEParametrosRecusadosSemNadaGravadoEVinteAceitas() {
        Org o = newOrganization();
        App a = login(newActiveAdmin(RW));
        String ok = JUST;
        for (Res r : List.of(conceder(a, o.id(), UUID.randomUUID().toString(), 0, 1, ok), conceder(a, o.id(), UUID.randomUUID().toString(), 21, 1, ok),
                conceder(a, o.id(), UUID.randomUUID().toString(), null, 1, ok), conceder(a, o.id(), UUID.randomUUID().toString(), 1, 0, ok),
                conceder(a, o.id(), UUID.randomUUID().toString(), 1, 13, ok), conceder(a, o.id(), UUID.randomUUID().toString(), 1, null, ok),
                conceder(a, o.id(), UUID.randomUUID().toString(), 1, 1, "curta"), conceder(a, o.id(), UUID.randomUUID().toString(), 1, 1, "x".repeat(501)),
                conceder(a, o.id(), UUID.randomUUID().toString(), 1, 1, null), conceder(a, o.id(), null, 1, 1, ok),
                conceder(a, o.id(), "nao-e-uuid", 1, 1, ok))) {
            assertThat(r.status()).as(r.body()).isEqualTo(400);
        }
        nadaGravado(o.id());
        // organizacao inexistente: 404, nada gravado
        assertThat(conceder(a, UUID.randomUUID(), UUID.randomUUID().toString(), 1, 1).status()).isEqualTo(404);
        assertThat(a.get(AdminController.LICENSE_LIST.replace("{id}", UUID.randomUUID().toString())).status()).isEqualTo(404);
        assertThat(a.get(AdminController.LICENSE_LIST.replace("{id}", "x")).status()).isEqualTo(400);
        // o limite: 20 numa operacao
        Res r = conceder(a, o.id(), UUID.randomUUID().toString(), 20, 1);
        assertThat(r.status()).as(r.body()).isEqualTo(200);
        assertThat(body(r).get("licenses")).hasSize(20);
        assertThat(licencas(o.id())).isEqualTo(20);
    }

    @Test
    void permissoesEConfirmacaoRecenteRecusasNaoGastamChamado() {
        Org o = newOrganization();
        // so leitura: le, nao concede
        App leitor = login(newActiveAdmin(List.of("admin.licenses.read")));
        assertThat(leitor.get(AdminController.LICENSE_LIST.replace("{id}", o.id().toString())).status()).isEqualTo(200);
        assertThat(conceder(leitor, o.id(), UUID.randomUUID().toString(), 1, 1)).isEqualTo(new Res(403, PERMISSION));
        // so escrita (sem leitura): nem le, nem concede
        App escritor = login(newActiveAdmin(List.of("admin.licenses.write")));
        assertThat(escritor.get(AdminController.LICENSE_LIST.replace("{id}", o.id().toString()))).isEqualTo(new Res(403, PERMISSION));
        assertThat(conceder(escritor, o.id(), UUID.randomUUID().toString(), 1, 1)).isEqualTo(new Res(403, PERMISSION));
        assertThat(escritor.get(AdminController.LICENSE_GRANT_RESULT.replace("{operation}", UUID.randomUUID().toString()))).isEqualTo(new Res(403, PERMISSION));
        // outra permissao: nada
        App outro = login(newActiveAdmin(List.of("admin.users.read")));
        assertThat(outro.post(AdminController.LICENSE_ORGANIZATIONS, json("query", ""))).isEqualTo(new Res(403, PERMISSION));
        nadaGravado(o.id());

        // com as duas: sem confirmacao recente, 403 e nada gravado; o numero do chamado nao e gasto
        Active adm = newActiveAdmin(RW);
        App a = login(adm);
        Res r1 = conceder(a, o.id(), UUID.randomUUID().toString(), 1, 1);
        assertThat(r1.status()).as(r1.body()).isEqualTo(200);
        long n1 = numero(body(r1).get("ticket").asString());
        expirarConfirmacao(adm.id());
        assertThat(conceder(a, o.id(), UUID.randomUUID().toString(), 1, 1)).isEqualTo(new Res(403, STEP_UP));
        assertThat(licencas(o.id())).isEqualTo(1);
        renovarConfirmacao(adm.id());
        DB.asSuperuser("UPDATE organizations SET status = 2 WHERE organization_id = '" + o.id() + "'");
        assertThat(conceder(a, o.id(), UUID.randomUUID().toString(), 1, 1).status()).isEqualTo(409);
        DB.asSuperuser("UPDATE organizations SET status = 1 WHERE organization_id = '" + o.id() + "'");
        Res r2 = conceder(a, o.id(), UUID.randomUUID().toString(), 1, 1);
        assertThat(r2.status()).isEqualTo(200);
        assertThat(numero(body(r2).get("ticket").asString())).as("recusas nao gastam numero").isEqualTo(n1 + 1);
    }

    @Test
    void elegibilidadeSuspensaEncerradaBloqueadaRecusadasAguardandoAtivacaoEModeloAnteriorAceitas() {
        App a = login(newActiveAdmin(RW));
        Org suspensa = newOrganization();
        DB.asSuperuser("UPDATE organizations SET status = 2 WHERE organization_id = '" + suspensa.id() + "'");
        assertThat(conceder(a, suspensa.id(), UUID.randomUUID().toString(), 1, 1))
                .isEqualTo(new Res(409, "{\"error\":\"conflict\",\"reason\":\"admin_license_organization_suspended\"}"));
        nadaGravado(suspensa.id());

        Org encerrada = newOrganization();
        DB.asSuperuser("UPDATE organizations SET status = 3 WHERE organization_id = '" + encerrada.id() + "'");
        assertThat(conceder(a, encerrada.id(), UUID.randomUUID().toString(), 1, 1))
                .isEqualTo(new Res(409, "{\"error\":\"conflict\",\"reason\":\"admin_license_organization_closed\"}"));
        nadaGravado(encerrada.id());

        Org bloqueada = newOrganization();
        DB.asSuperuser("INSERT INTO organization_nekkora_holds (organization_id, reason, registered_by) VALUES ('" + bloqueada.id()
                + "', 'Bloqueio sintetico do teste', 'Teste ADMIN-004')");
        assertThat(conceder(a, bloqueada.id(), UUID.randomUUID().toString(), 1, 1))
                .isEqualTo(new Res(409, "{\"error\":\"conflict\",\"reason\":\"admin_license_organization_held\"}"));
        nadaGravado(bloqueada.id());
        Res lista = a.post(AdminController.LICENSE_ORGANIZATIONS, json("query", bloqueada.id().toString()));
        assertThat(body(lista).get("items").get(0).get("held").asBoolean()).isTrue();
        // bloqueio levantado: aceita
        DB.asSuperuser("UPDATE organization_nekkora_holds SET lifted_at = clock_timestamp(), lifted_by = 'Teste ADMIN-004', lift_reason = 'Levantamento sintetico do teste' WHERE organization_id = '"
                + bloqueada.id() + "'");
        assertThat(conceder(a, bloqueada.id(), UUID.randomUUID().toString(), 1, 1).status()).isEqualTo(200);

        // aguardando ativacao (toda organizacao nova nasce assim, gatilho da 022): aceita, e continua aguardando (nada e ativado)
        Org aguardando = newOrganization();
        assertThat(value("SELECT state FROM ops_activation.organization_states WHERE organization_id = ?", aguardando.id())).isEqualTo("1");
        Res r = conceder(a, aguardando.id(), UUID.randomUUID().toString(), 2, 3);
        assertThat(r.status()).as(r.body()).isEqualTo(200);
        assertThat(value("SELECT state || '|' || (activated_at IS NULL) FROM ops_activation.organization_states WHERE organization_id = ?", aguardando.id()))
                .isEqualTo("1|true");
        assertThat(licencas(aguardando.id())).isEqualTo(2);

        // modelo anterior (sem linha em enforcement) continua anterior; modelo por licenca continua por licenca
        assertThat(count("SELECT count(*) FROM organization_license_enforcement WHERE organization_id = ?", aguardando.id())).isZero();
        Org porLicenca = newOrganization();
        UUID ato = UUID.randomUUID();
        DB.asSuperuser("INSERT INTO organization_license_acts (act_id, organization_id, act, operator_user_id, justification) VALUES ('" + ato + "', '"
                        + porLicenca.id() + "', 6, '" + porLicenca.adminId() + "', 'modelo por licenca ligado na massa do teste')",
                "INSERT INTO organization_license_enforcement (organization_id, model, act_id) VALUES ('" + porLicenca.id() + "', 2, '" + ato + "')");
        assertThat(conceder(a, porLicenca.id(), UUID.randomUUID().toString(), 1, 1).status()).isEqualTo(200);
        JsonNode org = body(a.get(AdminController.LICENSE_LIST.replace("{id}", porLicenca.id().toString()))).get("organization");
        assertThat(org.get("licenseModel").asString()).isEqualTo("licensed");
    }

    @Test
    void repetirAMesmaOperacaoNaoConcedeDeNovoOutrosDadosConflitamERespostaPerdidaERecuperada() {
        Org o = newOrganization();
        Org outra = newOrganization();
        Active adm = newActiveAdmin(RW);
        App a = login(adm);
        String op = UUID.randomUUID().toString();
        Res r1 = conceder(a, o.id(), op, 2, 6);
        assertThat(r1.status()).as(r1.body()).isEqualTo(200);
        JsonNode b1 = body(r1);

        // a resposta "se perdeu": o aplicativo repete a MESMA operacao com os mesmos dados
        Res r2 = conceder(a, o.id(), op, 2, 6);
        assertThat(r2.status()).isEqualTo(200);
        JsonNode b2 = body(r2);
        assertThat(b2.get("status").asString()).isEqualTo("already_granted");
        for (String f : List.of("ticket", "grant", "event", "startsAt", "endsAt", "licenses")) {
            assertThat(b2.get(f)).as(f).isEqualTo(b1.get(f));
        }
        assertThat(licencas(o.id())).isEqualTo(2);
        assertThat(eventos(o.id())).isEqualTo(1);
        // a repeticao vale mesmo com a confirmacao recente vencida (nada novo acontece)
        expirarConfirmacao(adm.id());
        assertThat(body(conceder(a, o.id(), op, 2, 6)).get("status").asString()).isEqualTo("already_granted");
        renovarConfirmacao(adm.id());

        // a mesma operacao com outros dados: 409, nada gravado
        String conflito = "{\"error\":\"conflict\",\"reason\":\"admin_license_operation_conflict\"}";
        assertThat(conceder(a, o.id(), op, 3, 6)).isEqualTo(new Res(409, conflito));
        assertThat(conceder(a, o.id(), op, 2, 5)).isEqualTo(new Res(409, conflito));
        assertThat(conceder(a, o.id(), op, 2, 6, JUST + " (outra)")).isEqualTo(new Res(409, conflito));
        assertThat(conceder(a, outra.id(), op, 2, 6)).isEqualTo(new Res(409, conflito));
        assertThat(licencas(o.id())).isEqualTo(2);
        nadaGravado(outra.id());

        // resultado da operacao (resposta perdida): o mesmo, sem conceder
        Res g = a.get(AdminController.LICENSE_GRANT_RESULT.replace("{operation}", op));
        assertThat(g.status()).as(g.body()).isEqualTo(200);
        assertThat(body(g).get("status").asString()).isEqualTo("already_granted");
        assertThat(body(g).get("licenses")).isEqualTo(b1.get("licenses"));
        assertThat(body(g).get("event")).isEqualTo(b1.get("event"));
        // operacao sem concessao: 404 (pode ser pedida de novo com a mesma operacao)
        assertThat(a.get(AdminController.LICENSE_GRANT_RESULT.replace("{operation}", UUID.randomUUID().toString())).status()).isEqualTo(404);
        // a operacao de OUTRO administrador nao e visivel
        App outroAdm = login(newActiveAdmin(RW));
        assertThat(outroAdm.get(AdminController.LICENSE_GRANT_RESULT.replace("{operation}", op)).status()).isEqualTo(404);
        // e a mesma operacao usada por outro administrador e outra concessao (a operacao e por administrador)
        assertThat(conceder(outroAdm, o.id(), op, 1, 1).status()).isEqualTo(200);
        assertThat(licencas(o.id())).isEqualTo(3);
    }

    @Test
    void cliqueDuploEConcorrenciaComAMesmaOperacaoConcedemUmaVez() throws Exception {
        Org o = newOrganization();
        App a = login(newActiveAdmin(RW));
        String op = UUID.randomUUID().toString();
        int n = 8;
        ExecutorService pool = Executors.newFixedThreadPool(n);
        CountDownLatch start = new CountDownLatch(1);
        List<Future<Res>> fs = new ArrayList<>();
        for (int i = 0; i < n; i++) {
            fs.add(pool.submit(() -> {
                start.await();
                return conceder(a, o.id(), op, 4, 1);
            }));
        }
        start.countDown();
        Set<String> grants = new HashSet<>();
        int novos = 0;
        for (Future<Res> f : fs) {
            Res r = f.get(60, TimeUnit.SECONDS);
            assertThat(r.status()).as(r.body()).isEqualTo(200);
            grants.add(body(r).get("grant").asString());
            if ("granted".equals(body(r).get("status").asString())) {
                novos++;
            }
        }
        pool.shutdownNow();
        assertThat(grants).hasSize(1);
        assertThat(novos).isEqualTo(1);
        assertThat(licencas(o.id())).isEqualTo(4);
        assertThat(concessoes(o.id())).isEqualTo(1);
        assertThat(eventos(o.id())).isEqualTo(1);
    }

    @Test
    void falhaForcadaNaTerceiraLicencaNaoDeixaNadaEAMesmaOperacaoPodeSerRepetida() throws Exception {
        Org o = newOrganization();
        Active adm = newActiveAdmin(RW);
        App a = login(adm);
        String op = UUID.randomUUID().toString();
        String fn = "teste_falha_" + o.id().toString().replace("-", "");
        // gatilho TEMPORARIO, so desta organizacao (fixture declarada, como superusuario): a terceira licenca falha
        superuser("CREATE FUNCTION public." + fn + "() RETURNS trigger LANGUAGE plpgsql AS $$ BEGIN IF (SELECT count(*) FROM public.organization_license_acts"
                + " WHERE organization_id = NEW.organization_id) >= 2 THEN RAISE EXCEPTION 'falha forcada do teste'; END IF; RETURN NEW; END $$",
                "CREATE TRIGGER " + fn + " BEFORE INSERT ON public.organization_license_acts FOR EACH ROW WHEN (NEW.organization_id = '" + o.id()
                        + "') EXECUTE FUNCTION public." + fn + "()");
        try {
            Res r = conceder(a, o.id(), op, 5, 1);
            assertThat(r.status()).as(r.body()).isEqualTo(500);
            nadaGravado(o.id());
            assertThat(a.get(AdminController.LICENSE_GRANT_RESULT.replace("{operation}", op)).status()).as("sem resultado gravado").isEqualTo(404);
        } finally {
            superuser("DROP TRIGGER " + fn + " ON public.organization_license_acts", "DROP FUNCTION public." + fn + "()");
        }
        // sem a falha, a MESMA operacao conclui (nada ficou registrado dela)
        Res r = conceder(a, o.id(), op, 5, 1);
        assertThat(r.status()).as(r.body()).isEqualTo(200);
        assertThat(body(r).get("status").asString()).isEqualTo("granted");
        assertThat(licencas(o.id())).isEqualTo(5);
    }

    @Test
    void organizacaoQueMudaNaGravacaoEPapeisSemAcessoDireto() throws Exception {
        // a funcao de dominio reconfere sob a trava: organizacao suspensa entre a conferencia e a gravacao -> 55000, nada gravado
        Org o = newOrganization();
        Active adm = newActiveAdmin(RW);
        DB.asSuperuser("UPDATE organizations SET status = 2 WHERE organization_id = '" + o.id() + "'");
        try (Connection c = DB.connectAsSuperuser(); Statement st = c.createStatement()) {
            st.execute("SET ROLE nekkora_admin_owner");
            try {
                st.execute("SELECT public.license_admin_grant('" + adm.id() + "', gen_random_uuid(), 'desenvolvimento', gen_random_uuid(), '" + o.id()
                        + "', 1, 1, 'Justificativa do teste', 'SUP-999999')");
                throw new AssertionError("deveria recusar");
            } catch (SQLException e) {
                assertThat(e.getSQLState()).isEqualTo("55000");
            }
        }
        nadaGravado(o.id());
        // a Platform nao executa as funcoes de dominio nem escreve nas tabelas novas; o dono administrativo nao le licencas
        assertThat(value("SELECT has_function_privilege('nekkora_platform', 'public.license_admin_grant(uuid, uuid, text, uuid, uuid, integer, integer, text, text)', 'EXECUTE')"))
                .isEqualTo("f");
        assertThat(value("SELECT has_table_privilege('nekkora_platform', 'public.license_admin_grants', 'SELECT,INSERT')")).isEqualTo("f");
        assertThat(value("SELECT has_table_privilege('nekkora_admin_owner', 'public.organization_licenses', 'SELECT,INSERT')")).isEqualTo("f");
        // a tabela de operacoes e so de inclusao (nem o superusuario altera ou apaga)
        Org outra = newOrganization();
        Res r = conceder(login(adm), outra.id(), UUID.randomUUID().toString(), 1, 1);
        assertThat(r.status()).as(r.body()).isEqualTo(200);
        String grant = body(r).get("grant").asString();
        for (String sql : List.of("UPDATE license_admin_grants SET months = 2 WHERE grant_id = '" + grant + "'",
                "DELETE FROM license_admin_grants WHERE grant_id = '" + grant + "'")) {
            try {
                superuser(sql);
                throw new AssertionError("deveria recusar: " + sql);
            } catch (SQLException e) {
                assertThat(e.getSQLState()).isNotNull();
            }
        }
        assertThat(concessoes(outra.id())).isEqualTo(1);
    }

    // ------------------------------------------------------------------ resumo e encerramento (ajuste de 08/12)

    @Test
    void encerraLicencaLivreEVinculadaSemApagarNadaComAutomacaoAfetadaEAuditoria(CapturedOutput out) {
        Org o = newOrganization();
        Active adm = newActiveAdmin(RW);
        App a = login(adm);
        Res c = conceder(a, o.id(), UUID.randomUUID().toString(), 3, 1);
        assertThat(c.status()).as(c.body()).isEqualTo(200);
        List<String> ids = idsDe(c);
        UUID aut = vincular(o, ids.get(1), "Conciliacao sintetica");

        // resumo: 3 validas, 1 em uso (vinculada), 2 disponiveis; a vinculada mostra a automacao
        JsonNode l0 = lista(a, o.id());
        assertThat(resumo(l0)).containsExactly(3L, 1L, 2L, 0L, 0L, 0L, 3L);
        assertThat(l0.get("items").get(1).get("automation").get("name").asString()).isEqualTo("Conciliacao sintetica");
        assertThat(l0.get("items").get(1).get("automation").get("id").asString()).isEqualTo(aut.toString());
        assertThat(l0.get("items").get(1).get("automation").get("status").asString()).isEqualTo("active");
        assertThat(l0.get("items").get(0).get("automation").isNull()).isTrue();

        // licenca LIVRE
        String op1 = UUID.randomUUID().toString();
        Res e1 = encerrar(a, o.id(), ids.get(0), op1);
        assertThat(e1.status()).as(e1.body()).isEqualTo(200);
        JsonNode b1 = body(e1);
        assertThat(b1.get("status").asString()).isEqualTo("ended");
        assertThat(b1.get("licenseId").asString()).isEqualTo(ids.get(0));
        assertThat(b1.get("licenseNumber").asLong()).isEqualTo(1);
        assertThat(b1.get("organizationId").asString()).isEqualTo(o.id().toString());
        assertThat(b1.get("organizationName").asString()).isEqualTo("Org teste");
        assertThat(b1.get("automation").isNull()).isTrue();
        assertThat(b1.get("environment").asString()).isEqualTo("desenvolvimento");
        String t1 = b1.get("ticket").asString();
        assertThat(t1).matches("SUP-[0-9]+");
        assertThat(value("SELECT (ended_at IS NOT NULL)::text FROM organization_licenses WHERE license_id = ?::uuid", ids.get(0))).isEqualTo("true");
        assertThat(value("SELECT admin_id || '|' || environment || '|' || ticket || '|' || justification || '|' || (automation_id IS NULL)"
                + " FROM license_admin_ends WHERE operation_id = ?::uuid", op1)).isEqualTo(adm.id() + "|desenvolvimento|" + t1 + "|" + JUST_FIM + "|true");
        assertThat(count("SELECT count(*) FROM organization_license_acts a JOIN license_admin_ends e ON e.end_id = a.admin_end_id"
                + " WHERE a.license_id = ?::uuid AND a.act = 3 AND a.operator_user_id IS NULL AND a.from_automation_id IS NULL AND a.justification = ?",
                ids.get(0), JUST_FIM)).isEqualTo(1);
        assertThat(value("SELECT environment || '|' || source || '|' || ticket || '|' || reason || '|' || (detail ->> 'organizacao') || '|'"
                + " || (detail ->> 'operacao') || '|' || (detail ->> 'licenca') || '|' || (detail ->> 'numero') || '|' || (detail -> 'automacao')"
                + " FROM admin_events WHERE admin_id = ? AND event_type = 'licenca_encerrada'", adm.id()))
                .isEqualTo("desenvolvimento|api|" + t1 + "|" + JUST_FIM + "|" + o.id() + "|" + op1 + "|" + ids.get(0) + "|1|null");

        // licenca VINCULADA: o vinculo e encerrado junto (motivo 2), a automacao vem no resultado e na auditoria
        String op2 = UUID.randomUUID().toString();
        Res e2 = encerrar(a, o.id(), ids.get(1), op2);
        assertThat(e2.status()).as(e2.body()).isEqualTo(200);
        JsonNode b2 = body(e2);
        assertThat(b2.get("automation").get("id").asString()).isEqualTo(aut.toString());
        assertThat(b2.get("automation").get("name").asString()).isEqualTo("Conciliacao sintetica");
        assertThat(numero(b2.get("ticket").asString())).isEqualTo(numero(t1) + 1);
        assertThat(value("SELECT (released_at IS NOT NULL) || '|' || release_reason FROM organization_license_assignments WHERE license_id = ?::uuid",
                ids.get(1))).isEqualTo("true|2");
        assertThat(value("SELECT from_automation_id::text FROM organization_license_acts WHERE license_id = ?::uuid AND act = 3", ids.get(1)))
                .isEqualTo(aut.toString());
        assertThat(value("SELECT detail ->> 'automacao' FROM admin_events WHERE event_type = 'licenca_encerrada' AND detail ->> 'operacao' = ?", op2))
                .isEqualTo(aut.toString());

        // NADA apagado: licencas, periodos, o vinculo (encerrado) e a trilha ficam
        assertThat(licencas(o.id())).isEqualTo(3);
        assertThat(count("SELECT count(*) FROM organization_license_periods WHERE organization_id = ?", o.id())).isEqualTo(3);
        assertThat(count("SELECT count(*) FROM organization_license_assignments WHERE organization_id = ?", o.id())).isEqualTo(1);
        assertThat(value("SELECT string_agg(act::text, ',' ORDER BY act) FROM organization_license_acts WHERE organization_id = ?", o.id()))
                .isEqualTo("1,1,1,3,3");
        assertThat(value("SELECT automation_id::text FROM license_admin_ends WHERE operation_id = ?::uuid", op2)).isEqualTo(aut.toString());

        // a lista: 1 valida e disponivel, 2 encerradas, com o chamado do encerramento; a automacao nao aparece mais na encerrada
        JsonNode l1 = lista(a, o.id());
        assertThat(resumo(l1)).containsExactly(1L, 0L, 1L, 0L, 0L, 2L, 3L);
        JsonNode i0 = l1.get("items").get(0);
        assertThat(i0.get("status").asString()).isEqualTo("ended");
        assertThat(i0.get("endTicket").asString()).isEqualTo(t1);
        assertThat(i0.get("endedAt").isNull()).isFalse();
        assertThat(l1.get("items").get(1).get("automation").isNull()).isTrue();
        assertThat(l1.get("items").get(2).get("endTicket").isNull()).isTrue();

        // nada sensivel no log
        assertThat(out.getAll()).doesNotContain("SUP-").doesNotContain("encerrar a licenca pelo suporte");
    }

    @Test
    void resumoSeparaVencidasFuturasEEncerradasDasValidas() {
        Org o = newOrganization();
        App a = login(newActiveAdmin(RW));
        List<String> ids = idsDe(conceder(a, o.id(), UUID.randomUUID().toString(), 4, 1));
        // fixture declarada: uma licenca vencida (vinculada, a espera de renovacao), uma futura e uma encerrada
        exec("INSERT INTO organization_licenses (organization_id, license_number) VALUES (?, 1)", o.id());
        String vencida = value("SELECT license_id::text FROM organization_licenses WHERE organization_id = ? AND license_number = 5", o.id());
        exec("INSERT INTO organization_license_periods (organization_id, license_id, period_number, kind, starts_at, ends_at)"
                + " VALUES (?, ?::uuid, 1, 1, now() - interval '2 days', now() + interval '1 second')", o.id(), vencida);
        vincular(o, vencida, "Automacao vencida");
        exec("INSERT INTO organization_licenses (organization_id, license_number) VALUES (?, 1)", o.id());
        String futura = value("SELECT license_id::text FROM organization_licenses WHERE organization_id = ? AND license_number = 6", o.id());
        exec("INSERT INTO organization_license_periods (organization_id, license_id, period_number, kind, starts_at, ends_at)"
                + " VALUES (?, ?::uuid, 1, 1, now() + interval '2 days', now() + interval '30 days')", o.id(), futura);
        assertThat(encerrar(a, o.id(), ids.get(3), UUID.randomUUID().toString()).status()).isEqualTo(200);
        exec("SELECT pg_sleep(1.2)");
        vincular(o, ids.get(0), "Automacao em uso");
        JsonNode l = lista(a, o.id());
        // validas 3 (1 em uso, 2 disponiveis), futura 1, vencida 1, encerrada 1, total 6
        assertThat(resumo(l)).containsExactly(3L, 1L, 2L, 1L, 1L, 1L, 6L);
        assertThat(l.get("summary").get("expiredAssigned").asLong()).isEqualTo(1);
        assertThat(l.get("items").get(4).get("status").asString()).isEqualTo("expired");
        assertThat(l.get("items").get(5).get("status").asString()).isEqualTo("scheduled");
        // a vencida pode ser encerrada (o vinculo que esperava renovacao e encerrado junto); a futura tambem
        assertThat(body(encerrar(a, o.id(), vencida, UUID.randomUUID().toString())).get("automation").get("name").asString()).isEqualTo("Automacao vencida");
        assertThat(encerrar(a, o.id(), futura, UUID.randomUUID().toString()).status()).isEqualTo(200);
        assertThat(resumo(lista(a, o.id()))).containsExactly(3L, 1L, 2L, 0L, 0L, 3L, 6L);
    }

    @Test
    void encerramentoRecusadoPorPermissaoConfirmacaoJaEncerradaOuOutraOrganizacaoSemGastarChamado() {
        Org o = newOrganization();
        Org outra = newOrganization();
        Active adm = newActiveAdmin(RW);
        App a = login(adm);
        List<String> ids = idsDe(conceder(a, o.id(), UUID.randomUUID().toString(), 3, 1));
        String ultimoChamado = value("SELECT max(ticket) FROM license_admin_grants WHERE organization_id = ?", o.id());

        // so leitura de licencas: ve, nao encerra; so consulta de usuarios: nem ve as licencas
        App leitura = login(newActiveAdmin(List.of("admin.licenses.read")));
        assertThat(lista(leitura, o.id()).get("total").asLong()).isEqualTo(3);
        assertThat(encerrar(leitura, o.id(), ids.get(0), UUID.randomUUID().toString())).isEqualTo(new Res(403, PERMISSION));
        App usuarios = login(newActiveAdmin(List.of("admin.users.read")));
        assertThat(usuarios.get(AdminController.LICENSE_LIST.replace("{id}", o.id().toString()))).isEqualTo(new Res(403, PERMISSION));
        assertThat(encerrar(usuarios, o.id(), ids.get(0), UUID.randomUUID().toString())).isEqualTo(new Res(403, PERMISSION));
        // so escrita (sem leitura): recusado
        App soEscrita = login(newActiveAdmin(List.of("admin.licenses.write")));
        assertThat(encerrar(soEscrita, o.id(), ids.get(0), UUID.randomUUID().toString())).isEqualTo(new Res(403, PERMISSION));

        // sem confirmacao recente
        expirarConfirmacao(adm.id());
        assertThat(encerrar(a, o.id(), ids.get(0), UUID.randomUUID().toString())).isEqualTo(new Res(403, STEP_UP));
        renovarConfirmacao(adm.id());
        // parametros: justificativa curta, sem operacao, identificadores invalidos
        assertThat(encerrar(a, o.id(), ids.get(0), UUID.randomUUID().toString(), "curta").status()).isEqualTo(400);
        assertThat(encerrar(a, o.id(), ids.get(0), null).status()).isEqualTo(400);
        assertThat(encerrar(a, o.id(), "nao-e-uuid", UUID.randomUUID().toString()).status()).isEqualTo(400);
        // licenca de OUTRA organizacao e licenca inexistente: 404
        assertThat(encerrar(a, outra.id(), ids.get(0), UUID.randomUUID().toString()).status()).isEqualTo(404);
        assertThat(encerrar(a, o.id(), UUID.randomUUID().toString(), UUID.randomUUID().toString()).status()).isEqualTo(404);
        assertThat(encerradas(o.id())).isZero();
        assertThat(count("SELECT count(*) FROM license_admin_ends WHERE organization_id = ?", o.id())).isZero();
        assertThat(count("SELECT count(*) FROM admin_events WHERE event_type = 'licenca_encerrada' AND detail ->> 'organizacao' = ?", o.id().toString())).isZero();

        // encerrada; um pedido NOVO para a mesma licenca: 409, sem gastar numero
        Res e = encerrar(a, o.id(), ids.get(0), UUID.randomUUID().toString());
        assertThat(e.status()).as(e.body()).isEqualTo(200);
        long t = numero(body(e).get("ticket").asString());
        assertThat(t).isGreaterThan(numero(ultimoChamado));
        String ja = "{\"error\":\"conflict\",\"reason\":\"admin_license_already_ended\"}";
        assertThat(encerrar(a, o.id(), ids.get(0), UUID.randomUUID().toString())).isEqualTo(new Res(409, ja));
        // encerrada por outro caminho (a funcao de dominio, como o operador faria): tambem 409
        try (Connection c = DB.connectAsSuperuser(); Statement st = c.createStatement()) {
            st.execute("SET ROLE nekkora_admin_owner");
            st.execute("SELECT public.license_admin_end('" + adm.id() + "', gen_random_uuid(), 'desenvolvimento', gen_random_uuid(), '" + o.id()
                    + "', '" + ids.get(1) + "', 'Encerramento sintetico por outro caminho', 'SUP-999998')");
        } catch (SQLException ex) {
            throw new IllegalStateException(ex);
        }
        assertThat(encerrar(a, o.id(), ids.get(1), UUID.randomUUID().toString())).isEqualTo(new Res(409, ja));
        // o proximo encerramento usa o numero seguinte: as recusas nao gastaram numero
        Res e3 = encerrar(a, o.id(), ids.get(2), UUID.randomUUID().toString());
        assertThat(numero(body(e3).get("ticket").asString())).isEqualTo(t + 1);
    }

    @Test
    void repeticaoDepoisDeFalhaDeComunicacaoNaoEncerraDeNovoEOutrosDadosConflitam() throws Exception {
        Org o = newOrganization();
        Active adm = newActiveAdmin(RW);
        App a = login(adm);
        List<String> ids = idsDe(conceder(a, o.id(), UUID.randomUUID().toString(), 4, 1));
        UUID aut = vincular(o, ids.get(0), "Automacao sintetica");
        String op = UUID.randomUUID().toString();
        JsonNode b1 = body(encerrar(a, o.id(), ids.get(0), op));
        assertThat(b1.get("status").asString()).isEqualTo("ended");

        // a resposta "se perdeu": o aplicativo repete a MESMA operacao (mesmo com a confirmacao vencida): o resultado gravado
        expirarConfirmacao(adm.id());
        Res r2 = encerrar(a, o.id(), ids.get(0), op);
        assertThat(r2.status()).as(r2.body()).isEqualTo(200);
        JsonNode b2 = body(r2);
        assertThat(b2.get("status").asString()).isEqualTo("already_ended");
        for (String f : List.of("ticket", "end", "event", "endedAt", "automation", "licenseNumber")) {
            assertThat(b2.get(f)).as(f).isEqualTo(b1.get(f));
        }
        renovarConfirmacao(adm.id());
        // a consulta do resultado: o mesmo, sem encerrar nada
        Res g = a.get(AdminController.LICENSE_END_RESULT.replace("{operation}", op));
        assertThat(g.status()).as(g.body()).isEqualTo(200);
        assertThat(body(g).get("status").asString()).isEqualTo("already_ended");
        assertThat(body(g).get("automation").get("id").asString()).isEqualTo(aut.toString());
        assertThat(a.get(AdminController.LICENSE_END_RESULT.replace("{operation}", UUID.randomUUID().toString())).status()).isEqualTo(404);
        assertThat(login(newActiveAdmin(RW)).get(AdminController.LICENSE_END_RESULT.replace("{operation}", op)).status()).isEqualTo(404);
        // a mesma operacao com outros dados: 409, nada feito
        String conflito = "{\"error\":\"conflict\",\"reason\":\"admin_license_operation_conflict\"}";
        assertThat(encerrar(a, o.id(), ids.get(1), op)).isEqualTo(new Res(409, conflito));
        assertThat(encerrar(a, o.id(), ids.get(0), op, JUST_FIM + " (outra)")).isEqualTo(new Res(409, conflito));
        assertThat(encerradas(o.id())).isEqualTo(1);
        assertThat(count("SELECT count(*) FROM admin_events WHERE event_type = 'licenca_encerrada' AND detail ->> 'organizacao' = ?", o.id().toString()))
                .isEqualTo(1);

        // falha no meio da gravacao (gatilho TEMPORARIO so desta organizacao): nada muda; a MESMA operacao conclui depois
        UUID aut2 = vincular(o, ids.get(1), "Automacao da falha");
        String op2 = UUID.randomUUID().toString();
        String fn = "teste_falha_fim_" + o.id().toString().replace("-", "");
        superuser("CREATE FUNCTION public." + fn + "() RETURNS trigger LANGUAGE plpgsql AS $$ BEGIN RAISE EXCEPTION 'falha forcada do teste'; END $$",
                "CREATE TRIGGER " + fn + " BEFORE INSERT ON public.license_admin_ends FOR EACH ROW WHEN (NEW.organization_id = '" + o.id()
                        + "') EXECUTE FUNCTION public." + fn + "()");
        try {
            assertThat(encerrar(a, o.id(), ids.get(1), op2).status()).isEqualTo(500);
            assertThat(value("SELECT (ended_at IS NULL)::text FROM organization_licenses WHERE license_id = ?::uuid", ids.get(1))).isEqualTo("true");
            assertThat(value("SELECT (released_at IS NULL)::text FROM organization_license_assignments WHERE license_id = ?::uuid", ids.get(1)))
                    .isEqualTo("true");
            assertThat(a.get(AdminController.LICENSE_END_RESULT.replace("{operation}", op2)).status()).as("sem resultado gravado").isEqualTo(404);
        } finally {
            superuser("DROP TRIGGER " + fn + " ON public.license_admin_ends", "DROP FUNCTION public." + fn + "()");
        }
        JsonNode b3 = body(encerrar(a, o.id(), ids.get(1), op2));
        assertThat(b3.get("status").asString()).isEqualTo("ended");
        assertThat(b3.get("automation").get("id").asString()).isEqualTo(aut2.toString());

        // clique duplo / concorrencia com a mesma operacao: um encerramento so
        String op3 = UUID.randomUUID().toString();
        int n = 6;
        ExecutorService pool = Executors.newFixedThreadPool(n);
        CountDownLatch start = new CountDownLatch(1);
        List<Future<Res>> fs = new ArrayList<>();
        for (int i = 0; i < n; i++) {
            fs.add(pool.submit(() -> {
                start.await();
                return encerrar(a, o.id(), ids.get(2), op3);
            }));
        }
        start.countDown();
        int novos = 0;
        Set<String> fins = new HashSet<>();
        for (Future<Res> f : fs) {
            Res r = f.get(60, TimeUnit.SECONDS);
            assertThat(r.status()).as(r.body()).isEqualTo(200);
            fins.add(body(r).get("end").asString());
            if ("ended".equals(body(r).get("status").asString())) {
                novos++;
            }
        }
        pool.shutdownNow();
        assertThat(novos).isEqualTo(1);
        assertThat(fins).hasSize(1);
        assertThat(encerradas(o.id())).isEqualTo(3);
        assertThat(count("SELECT count(*) FROM license_admin_ends WHERE organization_id = ?", o.id())).isEqualTo(3);
        // a tabela de encerramentos e so de inclusao
        for (String sql : List.of("UPDATE license_admin_ends SET justification = 'Outra justificativa qualquer' WHERE operation_id = '" + op + "'",
                "DELETE FROM license_admin_ends WHERE operation_id = '" + op + "'")) {
            try {
                superuser(sql);
                throw new AssertionError("deveria recusar: " + sql);
            } catch (SQLException e) {
                assertThat(e.getSQLState()).isNotNull();
            }
        }
    }
}
