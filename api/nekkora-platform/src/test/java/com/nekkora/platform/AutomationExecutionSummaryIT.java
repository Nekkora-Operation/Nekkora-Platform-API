package com.nekkora.platform;

import static com.nekkora.platform.ExecutionSummaryIT.FP;
import static com.nekkora.platform.ExecutionSummaryIT.attempt;
import static com.nekkora.platform.ExecutionSummaryIT.executions;
import static com.nekkora.platform.ExecutionSummaryIT.grantWorkspaceRole;
import static com.nekkora.platform.ExecutionSummaryIT.mass;
import static com.nekkora.platform.ExecutionSummaryIT.one;
import static com.nekkora.platform.ExecutionSummaryIT.remote;
import static com.nekkora.platform.ExecutionSummaryIT.request;
import static org.assertj.core.api.Assertions.assertThat;

import java.time.Instant;
import java.time.OffsetDateTime;
import java.util.List;
import java.util.UUID;

import org.junit.jupiter.api.Test;

import com.nekkora.core.testsupport.BrowserClient;

import tools.jackson.databind.JsonNode;

/**
 * AUTOMACAO-UI-001 - resumo das execucoes de UMA automacao (pagina da automacao), pela API real e pelo papel real
 * nekkora_platform: periodo por situacao (sucesso confirmado separado de "terminou sem erro sinalizado"), em andamento AGORA sem
 * periodo (iniciada antes da janela continua contando; quem ja executa separado de quem aguarda o inicio) e a execucao mais
 * recente de todo o historico. Massa sintetica como em {@link ExecutionSummaryIT} (gravada direto no banco, ja no estado final).
 */
class AutomationExecutionSummaryIT extends ReadRoutesSupport {

    private static final String MARCO = "from=2026-03-01T00:00:00Z&to=2026-04-01T00:00:00Z";

    /**
     * Execucao relatada pelo Agent anterior, com o codigo do supervisor (AGT-EXT-001 = codigo 0 sem sinal de sucesso). Sem versao:
     * Python externo monitorado (source_kind 3, sem pacote); com versao: pacote Python externo (source_kind 2).
     */
    private static String run(UUID org, UUID ws, UUID a, UUID v, int state, String code, String at) {
        return "INSERT INTO agent_runs (organization_id, workspace_id, automation_id, automation_version_id, authorization_id, agent_id, "
                + "worker_id, worker_agent_assignment_id, agent_execution_id, package_fingerprint, authorization_state_at_registration, supervisor_state, "
                + "supervisor_code, source_kind, registered_at) VALUES ('" + org + "', '" + ws + "', '" + a + "', " + (v == null ? "NULL" : "'" + v + "'") + ", gen_random_uuid(), gen_random_uuid(), "
                + "gen_random_uuid(), gen_random_uuid(), 'ex-' || replace(gen_random_uuid()::text, '-', ''), " + (v == null ? "NULL" : FP) + ", 1, " + state + ", "
                + (code == null ? "NULL" : "'" + code + "'") + ", " + (v == null ? 3 : 2) + ", TIMESTAMPTZ '" + at + "')";
    }

    private static void assertPeriod(JsonNode s, String what, long total, long succeeded, long noErrorSignaled, long failed, long unconfirmed, long cancelled,
                                     long notStarted, long inProgress) {
        JsonNode p = s.get("period");
        assertThat(keys(p)).containsExactly("total", "succeeded", "noErrorSignaled", "failed", "unconfirmed", "cancelled", "notStarted", "inProgress");
        assertThat(List.of(p.get("total").asLong(), p.get("succeeded").asLong(), p.get("noErrorSignaled").asLong(), p.get("failed").asLong(),
                p.get("unconfirmed").asLong(), p.get("cancelled").asLong(), p.get("notStarted").asLong(), p.get("inProgress").asLong()))
                .as(what + " [total, succeeded, noErrorSignaled, failed, unconfirmed, cancelled, notStarted, inProgress]")
                .containsExactly(total, succeeded, noErrorSignaled, failed, unconfirmed, cancelled, notStarted, inProgress);
        assertThat(succeeded + noErrorSignaled + failed + unconfirmed + cancelled + notStarted + inProgress).as(what + ": a soma das situacoes e o total")
                .isEqualTo(total);
    }

    private static void assertNow(JsonNode s, String what, long total, long running, long waiting) {
        JsonNode n = s.get("inProgressNow");
        assertThat(List.of(n.get("total").asLong(), n.get("running").asLong(), n.get("waiting").asLong())).as(what + " [total, running, waiting]")
                .containsExactly(total, running, waiting);
    }

    private static String summary(UUID org, UUID automation, String query) {
        return path(org, "automations/" + automation + "/execution-summary", query);
    }

    @Test
    void resumoDaAutomacaoContaSoElaComAsSituacoesDoAcompanhamento() throws Exception {
        Org o = newOrganization();
        ProductFixtures.unlimited(o.id(), o.adminId());
        UUID m = o.adminMembership();
        UUID w1 = AccessFixtures.namedWorkspace(o.id(), "Financeiro", 1);
        UUID w2 = AccessFixtures.namedWorkspace(o.id(), "Fiscal", 1);
        UUID a = ProductFixtures.automation(o.id(), w1, null, "Conciliacao bancaria", m);
        UUID v1 = ProductFixtures.version(o.id(), w1, a, true, m);
        UUID other = ProductFixtures.automation(o.id(), w1, null, "Outra do mesmo ambiente", m);
        UUID vo = ProductFixtures.version(o.id(), w1, other, true, m);
        UUID fiscal = ProductFixtures.automation(o.id(), w2, null, "Apuracao mensal", m);
        UUID vf = ProductFixtures.version(o.id(), w2, fiscal, true, m);
        UUID empty = ProductFixtures.automation(o.id(), w1, null, "Sem execucoes", m);

        UUID r1 = UUID.randomUUID(), r2 = UUID.randomUUID(), r3 = UUID.randomUUID(), latest = UUID.randomUUID(), otherRemote = UUID.randomUUID();
        mass(
                // ---- Platform, em marco: 120 sucessos (mais que a pagina maxima de 100 das listas)
                executions(o.id(), w1, a, v1, m, 120, 4, "1", "2026-03-02T08:00:00Z", null),
                executions(o.id(), w1, a, v1, m, 2, 5, "3", "2026-03-05T08:00:00Z", null), // falha do processo
                executions(o.id(), w1, a, v1, m, 1, 5, "2", "2026-03-06T08:00:00Z", null), // falhou antes de o processo existir: nao iniciou
                executions(o.id(), w1, a, v1, m, 1, 6, "6", "2026-03-06T09:00:00Z", null), // prazo da fila vencido: nao iniciou
                executions(o.id(), w1, a, v1, m, 1, 6, "4", "2026-03-07T08:00:00Z", null), // cancelada por uma pessoa
                executions(o.id(), w1, a, v1, m, 1, 1, "NULL", "2026-03-08T08:00:00Z", null), // na fila: em andamento, aguardando o inicio
                // pedida ANTES da janela e executando agora: fora do periodo, dentro de "em andamento agora"
                executions(o.id(), w1, a, v1, m, 1, 3, "NULL", "2026-02-15T08:00:00Z", null),
                // historico fora da janela
                executions(o.id(), w1, a, v1, m, 1, 4, "1", "2026-01-10T08:00:00Z", null),

                // ---- Agent anterior, em marco: sucesso confirmado, codigo 0 sem sinal, desconhecido sem reconciliacao, tempo estourado
                run(o.id(), w1, a, v1, 4, null, "2026-03-10T08:00:00Z"),
                run(o.id(), w1, a, null, 4, "AGT-EXT-001", "2026-03-10T09:00:00Z"),
                run(o.id(), w1, a, v1, 9, null, "2026-03-10T10:00:00Z"),
                run(o.id(), w1, a, v1, 7, null, "2026-03-10T11:00:00Z"),
                // pedido ao Agent anterior que expirou: nao iniciou
                request(o.id(), w1, a, v1, m, 7, "2026-03-11T10:00:00Z", "TIMESTAMPTZ '2026-03-11T11:00:00Z'", ", expired_at", ", TIMESTAMPTZ '2026-03-11T11:00:00Z'"),

                // ---- execucao remota (Agent Client), em marco
                remote(r1, o.id(), w1, a, v1, m, "2026-03-15T08:00:00Z"), // terminou sem resultado confirmado
                attempt(o.id(), r1, 1, m, 13, "2026-03-15T08:00:00Z", "TIMESTAMPTZ '2026-03-15T08:15:00Z'"),
                remote(r2, o.id(), w1, a, v1, m, "2026-03-16T08:00:00Z"), // executando agora
                attempt(o.id(), r2, 1, m, 6, "2026-03-16T08:00:00Z", "TIMESTAMPTZ '2026-03-16T08:15:00Z'"),
                remote(r3, o.id(), w1, a, v1, m, "2026-03-17T08:00:00Z"), // oferecida e nunca recebida: a oferta venceu (expirada)
                attempt(o.id(), r3, 1, m, 2, "2026-03-17T08:00:00Z", "TIMESTAMPTZ '2026-03-17T08:15:00Z'"),
                // a mais recente de todo o historico: depois da janela, com sucesso
                remote(latest, o.id(), w1, a, v1, m, "2026-04-10T08:00:00Z"),
                attempt(o.id(), latest, 1, m, 7, "2026-04-10T08:00:00Z", "TIMESTAMPTZ '2026-04-10T08:15:00Z'"),

                // ---- outras automacoes (mesmo ambiente e outro ambiente): nunca entram na conta desta
                executions(o.id(), w1, other, vo, m, 5, 4, "1", "2026-03-03T08:00:00Z", null),
                executions(o.id(), w1, other, vo, m, 1, 3, "NULL", "2026-03-03T09:00:00Z", null),
                remote(otherRemote, o.id(), w1, other, vo, m, "2026-05-01T08:00:00Z"),
                executions(o.id(), w2, fiscal, vf, m, 3, 4, "1", "2026-03-04T08:00:00Z", null));

        BrowserClient admin = admin(o);
        Got g = get(admin, summary(o.id(), a, MARCO));
        assertOk(g, "resumo da automacao");
        JsonNode s = g.body();
        assertThat(keys(s)).containsExactly("automationId", "from", "to", "period", "inProgressNow", "lastExecution");
        assertThat(s.get("automationId").asString()).isEqualTo(a.toString());
        assertThat(OffsetDateTime.parse(s.get("from").asString()).toInstant()).isEqualTo(Instant.parse("2026-03-01T00:00:00Z"));
        assertThat(OffsetDateTime.parse(s.get("to").asString()).toInstant()).isEqualTo(Instant.parse("2026-04-01T00:00:00Z"));
        // Platform 126 (120 + 2 erros + 2 nao iniciadas + 1 cancelada + 1 na fila); Agent 4; pedido 1; remota 3 = 134
        assertPeriod(s, "marco", 134, 121, 1, 3, 2, 1, 4, 2);
        // na fila (aguarda o inicio) + executando desde antes da janela + remota executando; desconhecido nao e "em andamento"
        assertNow(s, "agora", 3, 2, 1);

        JsonNode last = s.get("lastExecution");
        assertThat(keys(last)).containsExactly("kind", "id", "outcome", "attention", "requestedAt", "automationVersionId", "versionNumber");
        assertThat(last.get("kind").asString()).isEqualTo("remote");
        assertThat(last.get("id").asString()).isEqualTo(latest.toString());
        assertThat(last.get("outcome").asString()).isEqualTo("succeeded");
        assertThat(last.get("attention").asBoolean()).isFalse();
        assertThat(OffsetDateTime.parse(last.get("requestedAt").asString()).toInstant()).isEqualTo(Instant.parse("2026-04-10T08:00:00Z"));
        assertThat(last.get("automationVersionId").asString()).isEqualTo(v1.toString());
        assertThat(last.get("versionNumber").asInt()).isEqualTo(1);

        // historico fora da janela: periodo zerado, "agora" e a ultima execucao continuam
        JsonNode old = get(admin, summary(o.id(), a, "from=2025-01-01T00:00:00Z&to=2025-02-01T00:00:00Z")).body();
        assertPeriod(old, "janela sem nada", 0, 0, 0, 0, 0, 0, 0, 0);
        assertNow(old, "agora, janela sem nada", 3, 2, 1);
        assertThat(old.get("lastExecution").get("id").asString()).isEqualTo(latest.toString());
        // fim exclusivo e fuso: o mesmo instante em -03:00 da a mesma conta
        assertPeriod(get(admin, summary(o.id(), a, "from=2026-02-28T21:00:00-03:00&to=2026-03-31T21:00:00-03:00")).body(), "em -03:00", 134, 121, 1, 3, 2, 1,
                4, 2);
        assertPeriod(get(admin, summary(o.id(), a, "from=2026-01-10T08:00:00Z&to=2026-01-10T08:00:01Z")).body(), "inicio inclusivo", 1, 1, 0, 0, 0, 0, 0, 0);
        assertPeriod(get(admin, summary(o.id(), a, "from=2026-01-10T07:00:00Z&to=2026-01-10T08:00:00Z")).body(), "fim exclusivo", 0, 0, 0, 0, 0, 0, 0, 0);

        // a ultima execucao e da automacao, nao do ambiente: a outra automacao tem uma mais recente (maio) que nao aparece aqui
        JsonNode o2 = get(admin, summary(o.id(), other, MARCO)).body();
        assertPeriod(o2, "outra automacao", 6, 5, 0, 0, 0, 0, 0, 1);
        assertNow(o2, "outra automacao agora", 2, 1, 1);
        assertThat(o2.get("lastExecution").get("id").asString()).isEqualTo(otherRemote.toString());

        // automacao sem execucoes: zeros e ultima execucao nula, nada inventado
        JsonNode e = get(admin, summary(o.id(), empty, MARCO)).body();
        assertPeriod(e, "sem execucoes", 0, 0, 0, 0, 0, 0, 0, 0);
        assertNow(e, "sem execucoes agora", 0, 0, 0);
        assertThat(e.get("lastExecution").isNull()).isTrue();

        // o pedido ao Agent anterior que nao virou execucao: sem identificador (sem tela de detalhe); versao do pedido
        UUID onlyRequest = ProductFixtures.automation(o.id(), w1, null, "So um pedido", m);
        UUID vr = ProductFixtures.version(o.id(), w1, onlyRequest, true, m);
        mass(request(o.id(), w1, onlyRequest, vr, m, 7, "2026-03-20T10:00:00Z", "TIMESTAMPTZ '2026-03-20T11:00:00Z'", ", expired_at",
                ", TIMESTAMPTZ '2026-03-20T11:00:00Z'"));
        JsonNode rq = get(admin, summary(o.id(), onlyRequest, MARCO)).body().get("lastExecution");
        assertThat(rq.get("kind").asString()).isEqualTo("local_request");
        assertThat(rq.get("id").isNull()).isTrue();
        assertThat(rq.get("outcome").asString()).isEqualTo("not_started");
        assertThat(rq.get("versionNumber").asInt()).isEqualTo(1);

        // a ultima do Agent anterior sem versao (Python externo monitorado) e com codigo 0 sem sinal: versao nula, nunca sucesso
        UUID monitored = ProductFixtures.automation(o.id(), w1, null, "Monitorada", m);
        mass(run(o.id(), w1, monitored, null, 4, "AGT-EXT-001", "2026-03-21T10:00:00Z"), run(o.id(), w1, monitored, null, 9, null, "2026-03-22T10:00:00Z"));
        JsonNode mon = get(admin, summary(o.id(), monitored, MARCO)).body();
        assertPeriod(mon, "monitorada", 2, 0, 1, 0, 1, 0, 0, 0);
        assertThat(mon.get("lastExecution").get("outcome").asString()).isEqualTo("unconfirmed");
        assertThat(mon.get("lastExecution").get("attention").asBoolean()).as("desconhecido sem reconciliacao pede atencao").isTrue();
        assertThat(mon.get("lastExecution").get("automationVersionId").isNull()).isTrue();
        assertThat(mon.get("lastExecution").get("versionNumber").isNull()).isTrue();

        // ler nao grava nada (a oferta vencida conta como expirada sem ser alterada)
        assertThat(one("SELECT state FROM remote_attempts WHERE remote_execution_id = '" + r3 + "'")).isEqualTo("2");

        // a resposta e a do contrato: o Inicio continua igual (sem a separacao de no_error_signaled, que ele nao tem)
        JsonNode home = get(admin, path(o.id(), "execution-summary", MARCO)).body();
        assertThat(keys(home)).containsExactly("from", "to", "total", "succeeded", "failed", "inProgress", "cancelled", "notStarted", "unconfirmed", "sources");

        // ---- pedidos invalidos
        assertError(get(admin, summary(o.id(), a, null)), 400, "invalid_request");
        assertError(get(admin, summary(o.id(), a, "from=2026-03-01T00:00:00Z")), 400, "invalid_request");
        assertError(get(admin, summary(o.id(), a, "from=2026-04-01T00:00:00Z&to=2026-03-01T00:00:00Z")), 400, "invalid_request");
        assertError(get(admin, summary(o.id(), a, "from=2025-01-01T00:00:00Z&to=2026-03-01T00:00:00Z")), 400, "invalid_request");
        assertError(get(admin, summary(o.id(), a, "from=2026-03-01T00:00:00&to=2026-04-01T00:00:00")), 400, "invalid_request");
        assertError(get(admin, path(o.id(), "automations/nao-e-uuid/execution-summary", MARCO)), 400, "invalid_request");
        assertError(get(admin, summary(o.id(), UUID.randomUUID(), MARCO)), 404, "not_found");

        // ---- permissoes: quem so le o Fiscal nao le a automacao do Financeiro (404, sem numeros); le a do Fiscal
        TestUser person = internalUser(o, true, 2);
        grantWorkspaceRole(o, person, w2, "VIEWER");
        BrowserClient viewer = login(o, person);
        assertError(get(viewer, summary(o.id(), a, MARCO)), 404, "not_found");
        assertPeriod(get(viewer, summary(o.id(), fiscal, MARCO)).body(), "fiscal pelo leitor", 3, 3, 0, 0, 0, 0, 0, 0);
        // pessoa sem ambiente nenhum: 404
        BrowserClient nobody = login(o, internalUser(o, true, 2));
        assertError(get(nobody, summary(o.id(), a, MARCO)), 404, "not_found");
        // conta externa: rota interna
        UUID client = newClient(o);
        BrowserClient external = login(o, externalUser(o, client, newWorkspace(o, client)));
        assertThat(get(external, summary(o.id(), a, MARCO)).status()).isEqualTo(403);
        // outra organizacao: a sessao dela nao le esta, nem pela rota da propria organizacao com o identificador daqui
        Org foreignOrg = newOrganization();
        BrowserClient foreign = admin(foreignOrg);
        assertThat(get(foreign, summary(o.id(), a, MARCO)).status()).as("a sessao de outra organizacao nao le").isIn(401, 403, 404);
        assertError(get(foreign, summary(foreignOrg.id(), a, MARCO)), 404, "not_found");
        assertThat(browser().get(summary(o.id(), a, MARCO)).status()).isEqualTo(401);
    }
}
