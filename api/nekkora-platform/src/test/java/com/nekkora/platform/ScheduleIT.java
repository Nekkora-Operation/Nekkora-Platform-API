package com.nekkora.platform;

import static org.assertj.core.api.Assertions.assertThat;

import java.net.URI;
import java.net.http.HttpRequest;
import java.sql.Connection;
import java.sql.SQLException;
import java.sql.Statement;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.OffsetDateTime;
import java.time.ZoneId;
import java.time.ZoneOffset;
import java.time.ZonedDateTime;
import java.time.temporal.ChronoUnit;
import java.util.ArrayList;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.test.context.TestPropertySource;

import com.nekkora.core.db.OrgTransactions;
import com.nekkora.core.remote.ManagedLock;
import com.nekkora.core.testsupport.BrowserClient;
import com.nekkora.platform.admin.ScheduleRunner;
import com.nekkora.platform.admin.ScheduleService;

import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;

/**
 * AGENDAMENTO-001 (078) - Agendamentos pela API real e pelo papel real nekkora_platform, com a execucao remota, o ambiente por
 * execucao e os agendamentos LIGADOS e o ciclo automatico DESLIGADO (cycle-seconds=0): o ciclo e chamado aqui, com o relogio
 * controlado ({@link ScheduleService#clock}) - nunca o do computador. A maquina e simulada por SQL com o papel nekkora_ingestion.
 *
 * <p>Confere: previa e calculo pela API; criacao com confirmacao e responsavel; uma vez = uma unica solicitacao, pelo caminho da
 * manual, com a origem e a oferta valendo ate o previsto + 5 min; duas instancias e reinicio sem duplicar; horario perdido e
 * parada longa sem disparo em atraso; sobreposicao do mesmo agendamento; perda de autorizacao do responsavel -> pausa
 * automatica (restaurar nao reativa; assumir e reativar explicitos); Python/aceite diferentes do salvo -> pausa para revisao;
 * bloqueio da Nekkora e licenca recusam a ocorrencia; permissoes e isolamento entre organizacoes; edicao concorrente; edicao,
 * pausa (inclusive com o agendamento travado por outra operacao) e exclusao com o historico preservado; trilha.
 */
@TestPropertySource(properties = {"nekkora.remote-execution.enabled=true", "nekkora.remote-execution.reconcile-seconds=0",
        "nekkora.resultados.dir=${java.io.tmpdir}/nekkora-platform-it-resultados", "nekkora.managed-environment.enabled=true",
        "nekkora.schedules.enabled=true", "nekkora.schedules.cycle-seconds=0"})
class ScheduleIT extends PlatformTestBase {

    private static final JsonMapper JSON = JsonMapper.builder().build();
    private static final String FINGERPRINT = "5664f1a56556e8137dc6e62c435485469e18501d853a8f51268cb377ce1c0b3d";
    private static final String EXTERNAL = "nekkora-agent/external-python-fingerprint/1";
    private static final String ENV_A = "A".repeat(43);
    private static final String ENV_B = "B".repeat(43);
    private static final ZoneId SP = ZoneId.of("America/Sao_Paulo");

    @Autowired
    OrgTransactions tx;
    @Autowired
    ScheduleService schedules;
    @Autowired
    ScheduleRunner runner;

    @AfterEach
    void relogioReal() {
        schedules.clock(Clock.systemUTC());
    }

    private record Setup(Org org, BrowserClient admin, UUID workspace, UUID automation, UUID version) {
        String o() {
            return "/api/v1/o/" + org.id();
        }

        String schedules() {
            return o() + "/automations/" + automation + "/schedules";
        }
    }

    private record Machine(UUID worker, UUID agent, String name) {
    }

    // ------------------------------------------------------------------ apoio (o mesmo cenario do ManagedEnvironmentIT)

    private UUID publish(Org o, UUID ws, UUID automation) {
        UUID version = UUID.randomUUID();
        String sha = UUID.randomUUID().toString().replace("-", "") + UUID.randomUUID().toString().replace("-", "");
        DB.asSuperuser("INSERT INTO automation_versions (automation_version_id, organization_id, workspace_id, automation_id, status, command_json, created_by_membership_id) "
                        + "VALUES ('" + version + "', '" + o.id() + "', '" + ws + "', '" + automation + "', 1, jsonb_build_object('contract_version',1,'artifact',"
                        + "jsonb_build_object('reference','agendado','sha256','" + "ab".repeat(32) + "'),'agent_package',jsonb_build_object('fingerprint_rule',"
                        + "'" + EXTERNAL + "','fingerprint','" + FINGERPRINT + "'),'runtime','python3.12','entrypoint','main.py',"
                        + "'arguments','[]'::jsonb,'parameters','{}'::jsonb,'secret_bindings','{}'::jsonb), '" + o.adminMembership() + "')",
                "UPDATE automation_versions SET status = 2, published_at = now(), published_by_membership_id = '" + o.adminMembership()
                        + "' WHERE automation_version_id = '" + version + "'",
                "ALTER TABLE automation_artifacts DISABLE TRIGGER USER",
                "INSERT INTO automation_artifacts (organization_id, workspace_id, automation_id, automation_version_id, sha256, size_bytes, package_kind, "
                        + "fingerprint_rule, fingerprint, files_count, manifest_version, storage_key, received_by_membership_id, python_requirement, dependencies, "
                        + "package_name, package_version) VALUES ('" + o.id() + "', '" + ws + "', '" + automation + "', '" + version + "', '" + sha + "', 1234, 2, '"
                        + EXTERNAL + "', '" + FINGERPRINT + "', 3, '1.0.0', '" + sha + "', '" + o.adminMembership() + "', '>=3.12', '[\"nekkora-fixture-a==1.2.3\"]'::jsonb, "
                        + "'agendado', '1.0.0')",
                "ALTER TABLE automation_artifacts ENABLE TRIGGER USER");
        return version;
    }

    private Setup setup() {
        Org o = newOrganization();
        for (int code = 1; code <= 5; code++) {
            DB.asSuperuser("INSERT INTO organization_resource_limit_revisions (organization_id, resource_code, revision_number, effective_from, limit_mode, "
                    + "limit_value, provisioned_by_user_id) VALUES ('" + o.id() + "', " + code + ", 1, now(), 2, NULL, '" + o.adminId() + "')");
        }
        UUID ws = newWorkspace(o, newClient(o));
        UUID automation = UUID.randomUUID();
        DB.asSuperuser("INSERT INTO automations (automation_id, organization_id, workspace_id, name, status, created_by_membership_id) VALUES ('" + automation
                + "', '" + o.id() + "', '" + ws + "', 'Relatorio agendado', 1, '" + o.adminMembership() + "')");
        UUID version = publish(o, ws, automation);
        BrowserClient b = browser();
        firstLogin(b, o.id(), new TestUser(o.adminId(), o.adminEmail(), PASSWORD.toCharArray()));
        Setup s = new Setup(o, b, ws, automation, version);
        stepUp(b, o, o.adminId());
        declare(s);
        return s;
    }

    private void stepUp(BrowserClient b, Org o, UUID user) {
        assertThat(b.post("/api/v1/o/" + o.id() + "/auth/mfa/step-up", "{\"code\":\"" + code(user) + "\"}").status()).isEqualTo(204);
    }

    private BrowserClient.Response put(BrowserClient b, String path, String body) {
        HttpRequest.Builder r = HttpRequest.newBuilder(URI.create("http://localhost:" + port + path));
        return b.send(body == null ? r.PUT(HttpRequest.BodyPublishers.noBody()) : r.PUT(HttpRequest.BodyPublishers.ofString(body)).header("Content-Type", "application/json"));
    }

    private BrowserClient.Response delete(BrowserClient b, String path) {
        return b.send(HttpRequest.newBuilder(URI.create("http://localhost:" + port + path)).DELETE());
    }

    private Machine machine(Setup s, String name) {
        BrowserClient.Response r = s.admin().post(s.o() + "/agent-enrollments",
                "{\"workerName\":\"" + name + "\",\"agentName\":\"Maquina " + name + "\",\"expiresInMinutes\":15,\"remoteExecution\":true}");
        assertThat(r.status()).as(r.body()).isEqualTo(201);
        UUID enrollment = UUID.fromString(r.field("enrollmentId"));
        UUID worker = UUID.fromString(r.field("workerId"));
        String org = s.org().id().toString();
        String agentName = "Maquina " + name;
        String agent = "(SELECT agent_id FROM agents WHERE organization_id = '" + org + "' AND name = '" + agentName + "')";
        String creator = "(SELECT created_by_membership_id FROM agent_enrollments WHERE enrollment_id = '" + enrollment + "')";
        assertThat(as("nekkora_ingestion", s.org().id(),
                "INSERT INTO agents (organization_id, name, agent_version, status) VALUES ('" + org + "', '" + agentName + "', '0.2.0', 2)",
                "INSERT INTO worker_agent_assignments (organization_id, worker_id, agent_id, status, assigned_by_membership_id) SELECT '" + org + "', '" + worker
                        + "', " + agent + ", 1, " + creator,
                "INSERT INTO agent_credentials (organization_id, agent_id, credential_hash, issued_by_membership_id, issued_at, expires_at) SELECT '" + org + "', "
                        + agent + ", encode(sha256('" + agentName + org + "'::bytea), 'hex'), " + creator + ", clock_timestamp(), clock_timestamp() + interval '90 days'",
                "UPDATE agent_enrollments SET consumed_at = clock_timestamp(), consumed_credential_id = (SELECT credential_id FROM agent_credentials WHERE agent_id = "
                        + agent + "), agent_id = " + agent + " WHERE organization_id = '" + org + "' AND enrollment_id = '" + enrollment + "'",
                "INSERT INTO agent_remote_enablements (agent_id, organization_id, worker_id, enrollment_id, enabled_by_membership_id) SELECT " + agent + ", '"
                        + org + "', '" + worker + "', '" + enrollment + "', " + creator)).isEqualTo("OK");
        assertThat(put(s.admin(), s.o() + "/workers/" + worker + "/workspaces/" + s.workspace(), null).status()).isEqualTo(201);
        Machine m = new Machine(worker, UUID.fromString(valueUnchecked("SELECT agent_id FROM agents WHERE organization_id = '" + org + "' AND name = '" + agentName + "'")),
                agentName);
        inventory(s, m, ENV_A);
        assertThat(selectPython(s, m, ENV_A).status()).isEqualTo(200);
        assertThat(as("nekkora_ingestion", s.org().id(),
                "INSERT INTO agent_presence (agent_id, organization_id, contract_version, capabilities, reported_at) VALUES ('" + m.agent() + "', '" + org
                        + "', '1.0', '{REMOTE_RUN_1_0,PY_INVENTORY_1_0,MANAGED_ENV_1_0}'::text[], clock_timestamp())")).isEqualTo("OK");
        BrowserClient.Response a = s.admin().post(s.o() + "/workspaces/" + s.workspace() + "/local-run-authorizations", "{\"workerId\":\"" + m.worker()
                + "\",\"automationVersionId\":\"" + s.version() + "\",\"validUntil\":\"" + OffsetDateTime.now(ZoneOffset.UTC).plusDays(30).withNano(0) + "\"}");
        assertThat(a.status()).as(a.body()).isEqualTo(201);
        return m;
    }

    private static void inventory(Setup s, Machine m, String environment) {
        assertThat(as("nekkora_ingestion", s.org().id(), "INSERT INTO agent_python_environments (agent_id, environment_id, organization_id, python_version, kind, "
                + "observed_at) VALUES ('" + m.agent() + "', '" + environment + "', '" + s.org().id() + "', '3.12.10', 1, clock_timestamp())")).isEqualTo("OK");
    }

    private BrowserClient.Response selectPython(Setup s, Machine m, String environment) {
        return put(s.admin(), s.o() + "/automations/" + s.automation() + "/remote-machines/" + m.agent() + "/python-selection",
                "{\"environmentId\":\"" + environment + "\"}");
    }

    /** Declaracao da versao (077): so as do pacote. */
    private void declare(Setup s) {
        BrowserClient.Response d = put(s.admin(), s.o() + "/automation-versions/" + s.version() + "/runtime-requirements", "{\"items\":[]}");
        assertThat(d.status()).as(d.body()).isEqualTo(201);
    }

    /** Um horario local (Sao Paulo) daqui a {@code minutes} minutos, cheio. */
    private record When(String date, String time, Instant at) {
    }

    private static When inMinutes(int minutes) {
        ZonedDateTime z = ZonedDateTime.now(SP).plusMinutes(minutes).truncatedTo(ChronoUnit.MINUTES);
        return new When(z.toLocalDate().toString(), z.toLocalTime().toString().substring(0, 5), z.toInstant());
    }

    private static String config(String name, UUID version, Machine m, String mode, String recurrence, String date, String weekdays, String time, String zone,
                                 Boolean active, Integer expected) {
        return "{\"name\":\"" + name + "\",\"automationVersionId\":\"" + version + "\",\"agentId\":\"" + m.agent() + "\",\"environmentMode\":\"" + mode
                + "\",\"recurrence\":\"" + recurrence + "\"" + (date == null ? "" : ",\"date\":\"" + date + "\"") + (weekdays == null ? "" : ",\"weekdays\":" + weekdays)
                + ",\"time\":\"" + time + "\",\"timeZone\":\"" + zone + "\"" + (active == null ? "" : ",\"active\":" + active)
                + (expected == null ? "" : ",\"expectedRevision\":" + expected) + "}";
    }

    private JsonNode create(Setup s, Machine m, String recurrence, When w) {
        BrowserClient.Response r = s.admin().post(s.schedules(), config("Agendado " + recurrence, s.version(), m, "PREPARED", recurrence,
                "ONCE".equals(recurrence) ? w.date() : null, "WEEKLY".equals(recurrence) ? "[\"MONDAY\",\"TUESDAY\",\"WEDNESDAY\",\"THURSDAY\",\"FRIDAY\",\"SATURDAY\",\"SUNDAY\"]" : null,
                w.time(), "America/Sao_Paulo", null, null));
        assertThat(r.status()).as(r.body()).isEqualTo(201);
        return JSON.readTree(r.body());
    }

    /** O ciclo, com o relogio da Platform no instante dado. */
    private int cycleAt(Instant at) {
        schedules.clock(Clock.fixed(at, ZoneOffset.UTC));
        return runner.cycle();
    }

    private static List<String> occurrences(UUID schedule) {
        return List.of(valueUnchecked("SELECT coalesce(string_agg(outcome || ':' || coalesce(reason, '-') || ':' || (remote_execution_id IS NOT NULL), ',' "
                + "ORDER BY scheduled_for), '') FROM remote_schedule_occurrences WHERE schedule_id = '" + schedule + "'").split(",")).stream()
                .filter(x -> !x.isEmpty()).toList();
    }

    private static String state(UUID schedule) {
        return valueUnchecked("SELECT state || ':' || coalesce(pause_reason::text, '-') FROM remote_schedules WHERE schedule_id = '" + schedule + "'");
    }

    private static UUID id(JsonNode schedule) {
        return UUID.fromString(schedule.get("scheduleId").asString());
    }

    // ------------------------------------------------------------------ cenarios

    @Test
    void aPreviaValidaPorCampoECalculaAProximaOcorrenciaSemGravar() throws Exception {
        Setup s = setup();
        Machine m = machine(s, "Previa");
        // uma vez no passado, dias da semana sem dias, fuso como deslocamento fixo
        JsonNode p = JSON.readTree(s.admin().post(s.schedules() + "/preview",
                config("x", s.version(), m, "PREPARED", "ONCE", "2020-01-01", null, "08:00", "America/Sao_Paulo", null, null)).body());
        assertThat(p.get("valid").asBoolean()).isFalse();
        assertThat(p.get("problems").toString()).contains("{\"field\":\"date\",\"code\":\"IN_PAST\"}");
        p = JSON.readTree(s.admin().post(s.schedules() + "/preview", config("x", s.version(), m, "PREPARED", "WEEKLY", null, "[]", "08:00", "UTC-3", null, null)).body());
        assertThat(p.get("problems").toString()).contains("\"weekdays\",\"code\":\"REQUIRED\"").contains("\"timeZone\",\"code\":\"INVALID\"");
        // sem aceite do ambiente por execucao: impede, e nada e aceito aqui
        p = JSON.readTree(s.admin().post(s.schedules() + "/preview", config("x", s.version(), m, "MANAGED", "DAILY", null, null, "08:00", "America/Sao_Paulo", null, null)).body());
        assertThat(p.get("problems").toString()).contains("\"environmentMode\",\"code\":\"MANAGED_NOT_AUTHORIZED\"");
        // valida: a proxima ocorrencia e da API, com o fuso e o horario local, e a tolerancia mostrada
        p = JSON.readTree(s.admin().post(s.schedules() + "/preview",
                config("Fechamento", s.version(), m, "PREPARED", "WEEKLY", null, "[\"MONDAY\",\"WEDNESDAY\",\"FRIDAY\"]", "08:30", "America/Sao_Paulo", null, null)).body());
        assertThat(p.get("valid").asBoolean()).as(p.toString()).isTrue();
        assertThat(p.get("nextOccurrence").get("timeZone").asString()).isEqualTo("America/Sao_Paulo");
        assertThat(p.get("nextOccurrence").get("localDateTime").asString()).endsWith("T08:30");
        assertThat(p.get("toleranceSeconds").asInt()).isEqualTo(60);
        assertThat(p.get("offerMinutes").asInt()).isEqualTo(5);
        assertThat(p.get("pythonVersion").asString()).isEqualTo("3.12.10");
        assertThat(value("SELECT count(*) FROM remote_schedules WHERE organization_id = '" + s.org().id() + "'")).isEqualTo("0");
    }

    @Test
    void umaVezGeraUmaUnicaSolicitacaoPeloCaminhoDaManualComAOrigemEAOfertaAteOPrevistoMaisCincoMinutos() throws Exception {
        Setup s = setup();
        Machine m = machine(s, "Uma vez");
        // sem a confirmacao de identidade: nada e criado
        TestUser semConfirmar = internalUser(s.org(), true, 2);
        grantWorkspaceRole(s.org(), semConfirmar, s.workspace(), "WORKSPACE_ADMIN");
        BrowserClient other = browser();
        firstLogin(other, s.org().id(), semConfirmar);
        When w = inMinutes(3);
        BrowserClient.Response semConfirmacao = other.post(s.schedules(), config("x", s.version(), m, "PREPARED", "ONCE", w.date(), null, w.time(), "America/Sao_Paulo", null, null));
        assertThat(semConfirmacao.status()).isEqualTo(403);
        assertThat(semConfirmacao.body()).contains("step_up_required");
        JsonNode created = create(s, m, "ONCE", w);
        UUID sid = id(created);
        assertThat(created.get("state").asString()).isEqualTo("ACTIVE");
        assertThat(created.get("responsible").get("membershipId").asString()).isEqualTo(s.org().adminMembership().toString());
        assertThat(created.get("nextOccurrence").get("at").asString()).isEqualTo(w.at().toString().replace("Z", "Z"));
        // antes do horario: nada
        cycleAt(w.at().minusSeconds(1));
        assertThat(occurrences(sid)).isEmpty();
        // duas instancias ao mesmo tempo, no horario: uma unica solicitacao
        schedules.clock(Clock.fixed(w.at().plusSeconds(5), ZoneOffset.UTC));
        ExecutorService pool = Executors.newFixedThreadPool(2);
        CountDownLatch go = new CountDownLatch(1);
        List<Future<Integer>> f = new ArrayList<>();
        ScheduleRunner second = new ScheduleRunner(tx, schedules);
        for (ScheduleRunner r : List.of(runner, second)) {
            f.add(pool.submit(() -> {
                go.await();
                return r.cycle();
            }));
        }
        go.countDown();
        for (Future<Integer> x : f) {
            x.get();
        }
        pool.shutdown();
        assertThat(occurrences(sid)).containsExactly("1:-:true");
        // "reinicio": um ciclo novo nao duplica
        assertThat(new ScheduleRunner(tx, schedules).cycle()).isZero();
        assertThat(occurrences(sid)).hasSize(1);
        assertThat(state(sid)).isEqualTo("3:-");
        // a solicitacao: a do caminho manual (mesmas tabelas), em nome do responsavel, com a chave = ocorrencia e o prazo fixo
        String x = value("SELECT remote_execution_id FROM remote_schedule_occurrences WHERE schedule_id = '" + sid + "'");
        assertThat(value("SELECT requested_by_membership_id || '|' || (request_key = (SELECT occurrence_id FROM remote_schedule_occurrences WHERE schedule_id = '"
                + sid + "')) FROM remote_executions WHERE remote_execution_id = '" + x + "'")).isEqualTo(s.org().adminMembership() + "|true");
        assertThat(value("SELECT offer_valid_until = '" + w.at().plus(Duration.ofMinutes(5)) + "'::timestamptz FROM remote_attempts WHERE remote_execution_id = '"
                + x + "'")).isEqualTo("t");
        // a origem nas leituras da execucao e na atividade: Agendamento, com o nome
        JsonNode list = JSON.readTree(s.admin().get(s.o() + "/remote-executions").body()).get("items");
        assertThat(list.get(0).get("origin").get("kind").asString()).isEqualTo("SCHEDULE");
        assertThat(list.get(0).get("origin").get("scheduleName").asString()).isEqualTo("Agendado ONCE");
        // o historico: solicitada, com a execucao e o andamento dela (nao "concluida")
        JsonNode h = JSON.readTree(s.admin().get("/api/v1/o/" + s.org().id() + "/schedules/" + sid + "/occurrences").body()).get("items");
        assertThat(h.get(0).get("outcome").asString()).isEqualTo("REQUESTED");
        assertThat(h.get(0).get("execution").get("state").asString()).isEqualTo("QUEUED");
        assertThat(h.get(0).get("versionNumber").asInt()).isEqualTo(1);
        // trilha: criado (pessoa) e encerrado (agendador, sem pessoa)
        JsonNode ev = JSON.readTree(s.admin().get("/api/v1/o/" + s.org().id() + "/schedules/" + sid + "/events").body()).get("items");
        assertThat(ev.toString()).contains("\"act\":\"ENDED\",").contains("\"act\":\"CREATED\"");
        assertThat(ev.get(0).get("act").asString()).isEqualTo("ENDED");
        assertThat(ev.get(0).get("actorMembershipId").isNull()).isTrue();
    }

    @Test
    void horarioPerdidoEParadaLongaNaoDisparamEmAtraso() throws Exception {
        Setup s = setup();
        Machine m = machine(s, "Atraso");
        When w = inMinutes(3);
        UUID once = id(create(s, m, "ONCE", w));
        UUID daily = id(create(s, m, "DAILY", w));
        // dentro da tolerancia de 60 s seria processada; aqui, 2 min depois: horario perdido, nada solicitado
        cycleAt(w.at().plusSeconds(120));
        assertThat(occurrences(once)).containsExactly("2:MISSED:false");
        assertThat(state(once)).isEqualTo("3:-");
        // parada de 3 dias: cada ocorrencia perdida registrada, nenhuma solicitada, a seguinte e a futura
        cycleAt(w.at().plus(Duration.ofDays(3)).plusSeconds(600));
        assertThat(occurrences(daily)).containsExactly("2:MISSED:false", "2:MISSED:false", "2:MISSED:false", "2:MISSED:false");
        assertThat(value("SELECT next_occurrence_at = '" + w.at().plus(Duration.ofDays(4)) + "'::timestamptz FROM remote_schedules WHERE schedule_id = '" + daily + "'"))
                .isEqualTo("t");
        assertThat(value("SELECT count(*) FROM remote_executions WHERE organization_id = '" + s.org().id() + "'")).isEqualTo("0");
    }

    @Test
    void aOcorrenciaAnteriorAindaPendenteImpedeANovaDoMesmoAgendamento() throws Exception {
        Setup s = setup();
        Machine m = machine(s, "Sobreposicao");
        When w = inMinutes(3);
        UUID daily = id(create(s, m, "DAILY", w));
        cycleAt(w.at().plusSeconds(5));
        assertThat(occurrences(daily)).containsExactly("1:-:true");
        // no dia seguinte a tentativa anterior ainda esta na fila (a maquina nao buscou): nao iniciada, sem outra solicitacao
        cycleAt(w.at().plus(Duration.ofDays(1)).plusSeconds(5));
        assertThat(occurrences(daily)).containsExactly("1:-:true", "2:OVERLAP:false");
        assertThat(state(daily)).isEqualTo("1:-");
    }

    @Test
    void responsavelSemAutorizacaoPausaSozinhoERestaurarNaoReativa() throws Exception {
        Setup s = setup();
        Machine m = machine(s, "Responsavel");
        TestUser ana = internalUser(s.org(), true, 2);
        grantWorkspaceRole(s.org(), ana, s.workspace(), "WORKSPACE_ADMIN");
        BrowserClient b = browser();
        firstLogin(b, s.org().id(), ana);
        stepUp(b, s.org(), ana.id());
        When w = inMinutes(3);
        BrowserClient.Response r = b.post(s.schedules(), config("Da Ana", s.version(), m, "PREPARED", "DAILY", null, null, w.time(), "America/Sao_Paulo", null, null));
        assertThat(r.status()).as(r.body()).isEqualTo(201);
        UUID sid = id(JSON.readTree(r.body()));
        // editar (pela administradora) NAO transfere a responsabilidade
        BrowserClient.Response e = put(s.admin(), "/api/v1/o/" + s.org().id() + "/schedules/" + sid,
                config("Da Ana (editado)", s.version(), m, "PREPARED", "DAILY", null, null, w.time(), "America/Sao_Paulo", null, 1));
        assertThat(e.status()).as(e.body()).isEqualTo(200);
        String anaMembership = valueUnchecked("SELECT membership_id FROM organization_memberships WHERE user_id = '" + ana.id() + "'");
        assertThat(JSON.readTree(e.body()).get("responsible").get("membershipId").asString()).isEqualTo(anaMembership);
        // a Ana perde o papel no ambiente: a ocorrencia nao inicia e o agendamento pausa sozinho, com o motivo e a trilha
        revoke(s, anaMembership);
        cycleAt(w.at().plusSeconds(5));
        assertThat(occurrences(sid)).containsExactly("2:RESPONSIBLE_UNAUTHORIZED:false");
        assertThat(state(sid)).isEqualTo("2:2");
        JsonNode g = JSON.readTree(s.admin().get("/api/v1/o/" + s.org().id() + "/schedules/" + sid).body());
        assertThat(g.get("pauseReason").asString()).isEqualTo("RESPONSIBLE_UNAUTHORIZED");
        assertThat(g.get("responsible").get("authorized").asBoolean()).isFalse();
        // reativar sem trocar o responsavel: recusado
        assertThat(s.admin().post("/api/v1/o/" + s.org().id() + "/schedules/" + sid + "/resume", "{}").body()).contains("schedule_not_activatable");
        // restaurar o acesso da Ana NAO reativa sozinho
        grantWorkspaceRole(s.org(), ana, s.workspace(), "WORKSPACE_ADMIN");
        cycleAt(w.at().plus(Duration.ofDays(1)).plusSeconds(5));
        assertThat(state(sid)).isEqualTo("2:2");
        // a administradora assume (acao explicita, com trilha) e reativa: proxima ocorrencia FUTURA, nada recuperado
        revoke(s, anaMembership);
        schedules.clock(Clock.systemUTC());
        assertThat(s.admin().post("/api/v1/o/" + s.org().id() + "/schedules/" + sid + "/take-responsibility", "{}").status()).isEqualTo(200);
        JsonNode back = JSON.readTree(s.admin().post("/api/v1/o/" + s.org().id() + "/schedules/" + sid + "/resume", "{}").body());
        assertThat(back.get("state").asString()).isEqualTo("ACTIVE");
        assertThat(back.get("responsible").get("membershipId").asString()).isEqualTo(s.org().adminMembership().toString());
        assertThat(OffsetDateTime.parse(back.get("nextOccurrence").get("at").asString()).toInstant()).isAfter(Instant.now());
        assertThat(occurrences(sid)).hasSize(1);
        String trilha = s.admin().get("/api/v1/o/" + s.org().id() + "/schedules/" + sid + "/events").body();
        assertThat(trilha).contains("AUTO_PAUSED").contains("RESPONSIBILITY_TAKEN").contains("RESUMED").contains("EDITED");
    }

    @Test
    void pythonDiferenteDoSalvoImpedeEPedeRevisao() throws Exception {
        Setup s = setup();
        Machine m = machine(s, "Python");
        When w = inMinutes(3);
        UUID sid = id(create(s, m, "DAILY", w));
        inventory(s, m, ENV_B);
        assertThat(selectPython(s, m, ENV_B).status()).isEqualTo(200);
        JsonNode g = JSON.readTree(s.admin().get("/api/v1/o/" + s.org().id() + "/schedules/" + sid).body());
        assertThat(g.get("review").toString()).isEqualTo("[\"PYTHON_CHANGED\"]");
        cycleAt(w.at().plusSeconds(5));
        assertThat(occurrences(sid)).containsExactly("2:PYTHON_CHANGED:false");
        assertThat(state(sid)).isEqualTo("2:3");
        schedules.clock(Clock.systemUTC());
        assertThat(s.admin().post("/api/v1/o/" + s.org().id() + "/schedules/" + sid + "/resume", "{}").body()).contains("schedule_not_activatable");
        // revisar = salvar de novo (a revisao nova guarda o Python de agora) e reativar
        When later = inMinutes(10);
        assertThat(put(s.admin(), "/api/v1/o/" + s.org().id() + "/schedules/" + sid,
                config("Revisado", s.version(), m, "PREPARED", "DAILY", null, null, later.time(), "America/Sao_Paulo", null, 1)).status()).isEqualTo(200);
        assertThat(JSON.readTree(s.admin().post("/api/v1/o/" + s.org().id() + "/schedules/" + sid + "/resume", "{}").body()).get("state").asString()).isEqualTo("ACTIVE");
        assertThat(value("SELECT python_environment_id FROM remote_schedule_revisions WHERE schedule_id = '" + sid + "' AND revision_number = 2")).isEqualTo(ENV_B);
    }

    @Test
    void aceiteRevogadoImpedeEPedeRevisao() throws Exception {
        Setup s = setup();
        Machine m = machine(s, "Aceite");
        String env = s.o() + "/automations/" + s.automation() + "/remote-machines/" + m.agent() + "/managed-environment";
        assertThat(s.admin().post(env + "/resolutions", "{\"versionId\":\"" + s.version() + "\"}").status()).isEqualTo(201);
        List<ManagedLock.Item> lock = List.of(new ManagedLock.Item("nekkora-fixture-a", "1.2.3", "a1".repeat(32), "nekkora_fixture_a-1.2.3-py3-none-any.whl"));
        String sha = ManagedLock.sha256(lock);
        assertThat(as("nekkora_ingestion", s.org().id(), "UPDATE managed_environment_resolutions SET outcome = 1, python_version = '3.12.10', pip_version = '25.0.1', "
                + "lock = '[{\"name\":\"nekkora-fixture-a\",\"version\":\"1.2.3\",\"sha256\":\"" + "a1".repeat(32) + "\",\"fileName\":\"nekkora_fixture_a-1.2.3-py3-none-any.whl\"}]'::jsonb, "
                + "lock_sha256 = '" + sha + "' WHERE agent_id = '" + m.agent() + "' AND outcome IS NULL")).isEqualTo("OK");
        String resolution = JSON.readTree(s.admin().get(env + "?versionId=" + s.version()).body()).get("resolution").get("resolutionId").asString();
        BrowserClient.Response a = s.admin().post(env + "/authorizations", "{\"versionId\":\"" + s.version() + "\",\"resolutionId\":\"" + resolution
                + "\",\"lockSha256\":\"" + sha + "\",\"checks\":[],\"acknowledge\":true}");
        assertThat(a.status()).as(a.body()).isEqualTo(201);
        When w = inMinutes(3);
        BrowserClient.Response r = s.admin().post(s.schedules(), config("Gerenciado", s.version(), m, "MANAGED", "DAILY", null, null, w.time(), "America/Sao_Paulo", null, null));
        assertThat(r.status()).as(r.body()).isEqualTo(201);
        UUID sid = id(JSON.readTree(r.body()));
        assertThat(value("SELECT managed_authorization_id IS NOT NULL FROM remote_schedule_revisions WHERE schedule_id = '" + sid + "'")).isEqualTo("t");
        assertThat(delete(s.admin(), env + "/authorizations/current?versionId=" + s.version()).status()).isEqualTo(204);
        cycleAt(w.at().plusSeconds(5));
        assertThat(occurrences(sid)).containsExactly("2:ACCEPTANCE_CHANGED:false");
        assertThat(state(sid)).isEqualTo("2:3");
    }

    /** Fecha uma resolucao do ambiente gerenciado e autoriza (aceite); devolve o id da autorizacao. */
    private String authorizeManaged(Setup s, Machine m, String env, String pin) throws Exception {
        assertThat(s.admin().post(env + "/resolutions", "{\"versionId\":\"" + s.version() + "\"}").status()).isEqualTo(201);
        String file = "nekkora_fixture_a-" + pin + "-py3-none-any.whl";
        String digest = (pin.endsWith("3") ? "a1" : "b2").repeat(32);
        List<ManagedLock.Item> lock = List.of(new ManagedLock.Item("nekkora-fixture-a", pin, digest, file));
        String sha = ManagedLock.sha256(lock);
        assertThat(as("nekkora_ingestion", s.org().id(), "UPDATE managed_environment_resolutions SET outcome = 1, python_version = '3.12.10', pip_version = '25.0.1', "
                + "lock = '[{\"name\":\"nekkora-fixture-a\",\"version\":\"" + pin + "\",\"sha256\":\"" + digest + "\",\"fileName\":\"" + file + "\"}]'::jsonb, "
                + "lock_sha256 = '" + sha + "' WHERE agent_id = '" + m.agent() + "' AND outcome IS NULL")).isEqualTo("OK");
        String resolution = JSON.readTree(s.admin().get(env + "?versionId=" + s.version()).body()).get("resolution").get("resolutionId").asString();
        BrowserClient.Response a = s.admin().post(env + "/authorizations", "{\"versionId\":\"" + s.version() + "\",\"resolutionId\":\"" + resolution
                + "\",\"lockSha256\":\"" + sha + "\",\"checks\":[],\"acknowledge\":true}");
        assertThat(a.status()).as(a.body()).isEqualTo(201);
        return value("SELECT authorization_id::text FROM managed_environment_authorizations WHERE agent_id = '" + m.agent() + "' AND revoked_at IS NULL");
    }

    @Test
    void aceiteSubstituidoPorOutroImpedeEPedeRevisaoSemAdotar() throws Exception {
        Setup s = setup();
        Machine m = machine(s, "Aceite novo");
        String env = s.o() + "/automations/" + s.automation() + "/remote-machines/" + m.agent() + "/managed-environment";
        String primeiro = authorizeManaged(s, m, env, "1.2.3");
        When w = inMinutes(3);
        BrowserClient.Response r = s.admin().post(s.schedules(), config("Gerenciado", s.version(), m, "MANAGED", "DAILY", null, null, w.time(), "America/Sao_Paulo", null, null));
        assertThat(r.status()).as(r.body()).isEqualTo(201);
        UUID sid = id(JSON.readTree(r.body()));
        assertThat(value("SELECT managed_authorization_id::text FROM remote_schedule_revisions WHERE schedule_id = '" + sid + "'")).isEqualTo(primeiro);
        // outra configuracao autorizada passa a valer (novo aceite, outro lock): o agendamento NAO adota a nova
        assertThat(delete(s.admin(), env + "/authorizations/current?versionId=" + s.version()).status()).isEqualTo(204);
        String segundo = authorizeManaged(s, m, env, "1.2.4");
        assertThat(segundo).isNotEqualTo(primeiro);
        JsonNode g = JSON.readTree(s.admin().get("/api/v1/o/" + s.org().id() + "/schedules/" + sid).body());
        assertThat(g.get("review").toString()).isEqualTo("[\"ACCEPTANCE_CHANGED\"]");
        cycleAt(w.at().plusSeconds(5));
        assertThat(occurrences(sid)).containsExactly("2:ACCEPTANCE_CHANGED:false");
        assertThat(state(sid)).isEqualTo("2:3");
        assertThat(value("SELECT count(*) FROM remote_executions WHERE organization_id = '" + s.org().id() + "'")).isEqualTo("0");
        assertThat(value("SELECT managed_authorization_id::text FROM remote_schedule_revisions WHERE schedule_id = '" + sid + "'")).isEqualTo(primeiro);
        schedules.clock(Clock.systemUTC());
        assertThat(s.admin().post("/api/v1/o/" + s.org().id() + "/schedules/" + sid + "/resume", "{}").body()).contains("schedule_not_activatable");
    }

    @Test
    void assumirExigeConfirmacaoDeIdentidadeEPausarNaoTransfere() throws Exception {
        Setup s = setup();
        Machine m = machine(s, "Assumir");
        TestUser ana = internalUser(s.org(), true, 2);
        grantWorkspaceRole(s.org(), ana, s.workspace(), "WORKSPACE_ADMIN");
        BrowserClient b = browser();
        firstLogin(b, s.org().id(), ana);
        stepUp(b, s.org(), ana.id());
        BrowserClient.Response r = b.post(s.schedules(), config("Da Ana", s.version(), m, "PREPARED", "DAILY", null, null, inMinutes(30).time(), "America/Sao_Paulo", null, null));
        assertThat(r.status()).as(r.body()).isEqualTo(201);
        UUID sid = id(JSON.readTree(r.body()));
        String anaMembership = valueUnchecked("SELECT membership_id FROM organization_memberships WHERE user_id = '" + ana.id() + "'");
        String path = "/api/v1/o/" + s.org().id() + "/schedules/" + sid;
        // pausar (por outra pessoa) nao transfere
        assertThat(s.admin().post(path + "/pause", "{}").status()).isEqualTo(200);
        assertThat(valueUnchecked("SELECT responsible_membership_id::text FROM remote_schedules WHERE schedule_id = '" + sid + "'")).isEqualTo(anaMembership);
        // a Bia, administradora do ambiente, sem a confirmacao de identidade: recusado, nada muda
        TestUser bia = internalUser(s.org(), true, 2);
        grantWorkspaceRole(s.org(), bia, s.workspace(), "WORKSPACE_ADMIN");
        BrowserClient bb = browser();
        firstLogin(bb, s.org().id(), bia);
        BrowserClient.Response sem = bb.post(path + "/take-responsibility", "{}");
        assertThat(sem.status()).isEqualTo(403);
        assertThat(sem.body()).contains("step_up_required");
        assertThat(valueUnchecked("SELECT responsible_membership_id::text FROM remote_schedules WHERE schedule_id = '" + sid + "'")).isEqualTo(anaMembership);
        // OPERATOR nao assume (convencao de visibilidade)
        TestUser op = internalUser(s.org(), true, 2);
        grantWorkspaceRole(s.org(), op, s.workspace(), "OPERATOR");
        BrowserClient ob = browser();
        firstLogin(ob, s.org().id(), op);
        stepUp(ob, s.org(), op.id());
        assertThat(ob.post(path + "/take-responsibility", "{}").status()).isEqualTo(404);
        assertThat(JSON.readTree(s.admin().get(path + "/events").body()).get("items").toString()).doesNotContain("RESPONSIBILITY_TAKEN");
        // com a confirmacao: assume, com a trilha (quem, de quem); continua pausado
        stepUp(bb, s.org(), bia.id());
        BrowserClient.Response ok = bb.post(path + "/take-responsibility", "{}");
        assertThat(ok.status()).as(ok.body()).isEqualTo(200);
        String biaMembership = valueUnchecked("SELECT membership_id FROM organization_memberships WHERE user_id = '" + bia.id() + "'");
        assertThat(JSON.readTree(ok.body()).get("responsible").get("membershipId").asString()).isEqualTo(biaMembership);
        assertThat(state(sid)).isEqualTo("2:1");
        JsonNode taken = null;
        for (JsonNode e : JSON.readTree(s.admin().get(path + "/events").body()).get("items")) {
            if ("RESPONSIBILITY_TAKEN".equals(e.get("act").asString())) {
                taken = e;
            }
        }
        assertThat(taken).isNotNull();
        assertThat(taken.get("actorMembershipId").asString()).isEqualTo(biaMembership);
        assertThat(taken.get("details").get("previousResponsible").asString()).isEqualTo(anaMembership);
    }

    @Test
    void bloqueioDaNekkoraELicencaRecusamAOcorrenciaSemPausar() throws Exception {
        Setup s = setup();
        Machine m = machine(s, "Bloqueio");
        When w = inMinutes(3);
        UUID sid = id(create(s, m, "DAILY", w));
        DB.asSuperuser("SET ROLE migrador_nekkora", "INSERT INTO organization_nekkora_holds (organization_id, reason, registered_by) VALUES ('" + s.org().id()
                + "', 'bloqueio do teste de agendamento', 'suporte (teste agendamento)')", "RESET ROLE");
        cycleAt(w.at().plusSeconds(5));
        assertThat(occurrences(sid)).containsExactly("2:ORGANIZATION_HELD:false");
        DB.asSuperuser("SET ROLE migrador_nekkora", "UPDATE organization_nekkora_holds SET lifted_at = clock_timestamp(), lifted_by = 'suporte (teste agendamento)', "
                + "lift_reason = 'resolvido no teste de agendamento' WHERE organization_id = '" + s.org().id() + "' AND lifted_at IS NULL", "RESET ROLE");
        // modelo por licenca sem licenca da automacao: a ocorrencia nao inicia; o agendamento nao concede licenca
        LicenseFixtures.enforce(s.org().id(), s.org().adminId());
        assertThat(value("SELECT count(*) FROM remote_executions WHERE organization_id = '" + s.org().id() + "'")).isEqualTo("0");
        assertThat(state(sid)).isEqualTo("1:-");
        schedules.clock(Clock.fixed(w.at().plus(Duration.ofDays(1)).plusSeconds(5), ZoneOffset.UTC));
        // a segunda ocorrencia so pode ser solicitada ate 24 h depois de criada (regra da 046): aqui so a recusa importa
        runner.cycle();
        assertThat(occurrences(sid)).hasSize(2);
        assertThat(occurrences(sid).get(1)).startsWith("2:LICENSE");
    }

    @Test
    void permissoesEIsolamentoEntreOrganizacoes() throws Exception {
        Setup s = setup();
        Machine m = machine(s, "Permissoes");
        UUID sid = id(create(s, m, "DAILY", inMinutes(30)));
        // OPERATOR executa a mao, mas nao gerencia nem consulta agendamentos
        TestUser op = internalUser(s.org(), true, 2);
        grantWorkspaceRole(s.org(), op, s.workspace(), "OPERATOR");
        BrowserClient b = browser();
        firstLogin(b, s.org().id(), op);
        stepUp(b, s.org(), op.id());
        // sem a permissao no ambiente, a API responde como se o recurso nao existisse (a convencao de visibilidade)
        assertThat(b.post(s.schedules() + "/preview", config("x", s.version(), m, "PREPARED", "DAILY", null, null, "08:00", "America/Sao_Paulo", null, null)).status())
                .isEqualTo(404);
        assertThat(b.get(s.schedules()).status()).isEqualTo(404);
        assertThat(b.post("/api/v1/o/" + s.org().id() + "/schedules/" + sid + "/pause", "{}").status()).isEqualTo(404);
        JsonNode lista = JSON.readTree(b.get("/api/v1/o/" + s.org().id() + "/schedules/automations").body()).get("items");
        assertThat(lista.size()).isZero();
        // outra organizacao nao enxerga o agendamento
        Setup outra = setup();
        assertThat(outra.admin().get("/api/v1/o/" + outra.org().id() + "/schedules/" + sid).status()).isEqualTo(404);
        assertThat(outra.admin().post("/api/v1/o/" + outra.org().id() + "/schedules/" + sid + "/pause", "{}").status()).isEqualTo(404);
        // a administradora: a automacao aparece, com a contagem e a proxima ocorrencia; a busca filtra
        JsonNode mine = JSON.readTree(s.admin().get("/api/v1/o/" + s.org().id() + "/schedules/automations?q=relat").body()).get("items");
        assertThat(mine.size()).isEqualTo(1);
        assertThat(mine.get(0).get("active").asInt()).isEqualTo(1);
        assertThat(mine.get(0).get("nextOccurrence").get("timeZone").asString()).isEqualTo("America/Sao_Paulo");
        assertThat(JSON.readTree(s.admin().get("/api/v1/o/" + s.org().id() + "/schedules/automations?q=nada").body()).get("items").size()).isZero();
    }

    @Test
    void edicaoConcorrentePausaComOAgendamentoTravadoEExclusaoPreservamOHistorico() throws Exception {
        Setup s = setup();
        Machine m = machine(s, "Concorrencia");
        When w = inMinutes(3);
        UUID sid = id(create(s, m, "DAILY", w));
        String path = "/api/v1/o/" + s.org().id() + "/schedules/" + sid;
        // duas edicoes a partir da mesma revisao: a segunda e recusada e nada e gravado
        assertThat(put(s.admin(), path, config("Primeira", s.version(), m, "PREPARED", "DAILY", null, null, w.time(), "America/Sao_Paulo", null, 1)).status())
                .isEqualTo(200);
        BrowserClient.Response stale = put(s.admin(), path, config("Segunda", s.version(), m, "PREPARED", "DAILY", null, null, w.time(), "America/Sao_Paulo", null, 1));
        assertThat(stale.status()).isEqualTo(409);
        assertThat(stale.body()).contains("schedule_changed");
        // o agendamento travado por outra operacao no horario: o ciclo nao espera nem duplica (SKIP LOCKED); depois, a pausa vale
        try (Connection c = DB.connectAs("nekkora_platform")) {
            c.setAutoCommit(false);
            try (Statement st = c.createStatement()) {
                st.execute("SELECT set_config('nekkora.organization_id', '" + s.org().id() + "', true)");
                st.execute("SELECT 1 FROM remote_schedules WHERE schedule_id = '" + sid + "' FOR UPDATE");
                cycleAt(w.at().plusSeconds(5));
                assertThat(occurrences(sid)).isEmpty();
            }
            c.rollback();
        }
        schedules.clock(Clock.systemUTC());
        JsonNode paused = JSON.readTree(s.admin().post(path + "/pause", "{}").body());
        assertThat(paused.get("state").asString()).isEqualTo("PAUSED");
        assertThat(paused.get("pauseReason").asString()).isEqualTo("PERSON");
        cycleAt(w.at().plusSeconds(10));
        assertThat(occurrences(sid)).isEmpty();
        // reativada: a proxima e a futura (a de hoje ja passou do ponto de vista do relogio real? so se ja passou)
        schedules.clock(Clock.systemUTC());
        assertThat(JSON.readTree(s.admin().post(path + "/resume", "{}").body()).get("state").asString()).isEqualTo("ACTIVE");
        cycleAt(w.at().plusSeconds(5));
        assertThat(occurrences(sid)).containsExactly("1:-:true");
        assertThat(value("SELECT revision_number FROM remote_schedule_occurrences WHERE schedule_id = '" + sid + "'")).isEqualTo("2");
        // exclusao: some da lista, o historico e a trilha continuam; a execucao ja solicitada nao e cancelada
        schedules.clock(Clock.systemUTC());
        assertThat(delete(s.admin(), path).status()).isEqualTo(204);
        assertThat(s.admin().get(path).status()).isEqualTo(404);
        assertThat(JSON.readTree(s.admin().get(s.schedules()).body()).get("items").size()).isZero();
        assertThat(JSON.readTree(s.admin().get(path + "/occurrences").body()).get("items").size()).isEqualTo(1);
        assertThat(value("SELECT cancel_requested_at IS NULL FROM remote_executions WHERE remote_execution_id = (SELECT remote_execution_id FROM "
                + "remote_schedule_occurrences WHERE schedule_id = '" + sid + "')")).isEqualTo("t");
        assertThat(s.admin().get(path + "/events").body()).contains("DELETED").contains("PAUSED");
        cycleAt(w.at().plus(Duration.ofDays(1)).plusSeconds(5));
        assertThat(occurrences(sid)).hasSize(1);
    }

    // ------------------------------------------------------------------ banco

    private static void grantWorkspaceRole(Org o, TestUser u, UUID ws, String role) throws Exception {
        String m = value("SELECT membership_id FROM organization_memberships WHERE user_id = '" + u.id() + "'");
        DB.asSuperuser("INSERT INTO workspace_role_assignments (organization_id, workspace_id, membership_id, role_id, scope, status, assigned_by_membership_id) "
                + "SELECT '" + o.id() + "', '" + ws + "', '" + m + "', role_id, 2, 1, '" + o.adminMembership() + "' FROM roles WHERE code = '" + role + "'");
    }

    /** Retira os papeis de ambiente da pessoa (como a tela de Pessoas e acessos faria). */
    private static void revoke(Setup s, String membership) {
        DB.asSuperuser("UPDATE workspace_role_assignments SET status = 2, revoked_at = clock_timestamp(), revoked_by_membership_id = '" + s.org().adminMembership()
                + "' WHERE membership_id = '" + membership + "' AND status = 1");
    }

    private static String as(String role, UUID org, String... sqls) {
        try (Connection c = DB.connectAs(role)) {
            c.setAutoCommit(false);
            try (Statement st = c.createStatement()) {
                st.execute("SELECT set_config('nekkora.organization_id', '" + org + "', true)");
                for (String sql : sqls) {
                    st.execute(sql);
                }
                c.commit();
                return "OK";
            } catch (SQLException e) {
                c.rollback();
                return e.getSQLState();
            }
        } catch (SQLException e) {
            throw new IllegalStateException(e);
        }
    }

    private static String value(String sql) throws Exception {
        try (Connection c = DB.connectAsSuperuser(); Statement st = c.createStatement(); java.sql.ResultSet rs = st.executeQuery(sql)) {
            return rs.next() ? rs.getString(1) : null;
        }
    }

    private static String valueUnchecked(String sql) {
        try {
            return value(sql);
        } catch (Exception e) {
            throw new IllegalStateException(e);
        }
    }
}
