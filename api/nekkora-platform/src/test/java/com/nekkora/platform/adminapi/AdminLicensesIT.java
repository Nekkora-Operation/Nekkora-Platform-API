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
 * concorrencia e resposta perdida; falha forcada no meio sem nada parcial; auditoria; nada sensivel no log. Dados sinteticos.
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
}
