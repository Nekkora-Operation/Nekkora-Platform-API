package com.nekkora.platform.web;

import java.sql.ResultSet;
import java.sql.SQLException;
import java.time.OffsetDateTime;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;

import org.springframework.jdbc.core.simple.JdbcClient;

import com.nekkora.platform.access.WorkspaceAccess;

/**
 * PLATFORM-INICIO-001: resumo das execucoes de um periodo e automacoes da organizacao com a ultima execucao, para o Inicio.
 * As regras de contagem estao em docs/platform-inicio-001/contagem-de-execucoes.md; este e o unico lugar que as aplica.
 *
 * <p><b>O que conta como UMA execucao</b>: um pedido de execucao, nunca uma tentativa. Quatro origens, sem sobreposicao:
 * <ol>
 * <li>{@code executions} (execucao da Platform, manual ou agendada): uma linha. A repeticao ({@code retry_of_execution_id}) e
 * outra linha e outra execucao, porque foi outro pedido.</li>
 * <li>{@code agent_runs} (execucao numa maquina, relatada pelo Agent): uma linha, EXCETO a que aponta para uma execucao da
 * Platform ({@code platform_execution_id}), que ja foi contada em (1).</li>
 * <li>{@code run_requests} (pedido de execucao ao Agent anterior) que NAO virou execucao: uma linha. O pedido que virou execucao
 * (RUN_LINKED) e contado pela execucao dele, em (2).</li>
 * <li>{@code remote_executions} (solicitacao de execucao remota ao Agent Client): uma linha, com o estado da ULTIMA tentativa.
 * Repetir em outra maquina cria tentativa, nao execucao: nao aumenta o total.</li>
 * </ol>
 * Execucoes locais privadas do Agent Client nunca chegam a Platform e nao entram.
 *
 * <p><b>Data</b>: o instante em que a Platform registrou o pedido ({@code created_at}, {@code registered_at},
 * {@code requested_at}), no intervalo semiaberto [from, to). Nunca o relogio da maquina.
 *
 * <p><b>Situacoes</b> (cada execucao cai em exatamente uma; a soma das seis e o total):
 * succeeded (terminou com sucesso), failed (o processo da automacao falhou ou estourou o tempo), in_progress (ainda sem
 * desfecho), cancelled (cancelada por uma pessoa), not_started (recusada, expirada, bloqueada ou que falhou antes de o
 * processo existir: nao e erro da automacao) e unconfirmed (terminou sem que o resultado fosse confirmado: nunca sucesso nem
 * erro).
 *
 * <p>Toda consulta e restrita aos ambientes em que a pessoa tem automation.read, pela condicao compartilhada
 * ({@link WorkspaceAccess#visibleWorkspacesQuery}); a agregacao e feita no banco, sobre TODAS as linhas do periodo.
 */
public final class ExecutionSummaryReads {

    public static final String READ = "automation.read";
    public static final List<String> OUTCOMES = List.of("succeeded", "failed", "in_progress", "cancelled", "not_started", "unconfirmed");
    public static final List<String> SOURCES = List.of("platform", "local_agent", "remote");

    static final String VISIBLE = "(SELECT w.workspace_id FROM public.workspaces w WHERE " + WorkspaceAccess.VISIBLE_WORKSPACE_CONDITION + ")";

    /** executions: 5=FAILED com motivo START_FAILED (2) nao iniciou; 6=CANCELLED com motivo QUEUE_DEADLINE_EXCEEDED (6) nao iniciou. */
    static final String PLATFORM_OUTCOME = """
            CASE WHEN e.status IN (1, 2, 3) THEN 'in_progress' WHEN e.status = 4 THEN 'succeeded'
                 WHEN e.status = 5 AND e.status_reason = 3 THEN 'failed' WHEN e.status = 5 THEN 'not_started'
                 WHEN e.status = 6 AND e.status_reason = 6 THEN 'not_started' ELSE 'cancelled' END""";
    /** agent_runs.supervisor_state: 7=TIMED_OUT e erro; 8=BLOCKED nao iniciou; 9=OUTCOME_UNKNOWN nao confirmado. */
    static final String RUN_OUTCOME = """
            CASE WHEN r.supervisor_state IN (1, 2, 3) THEN 'in_progress' WHEN r.supervisor_state = 4 THEN 'succeeded'
                 WHEN r.supervisor_state IN (5, 7) THEN 'failed' WHEN r.supervisor_state = 6 THEN 'cancelled'
                 WHEN r.supervisor_state = 8 THEN 'not_started' ELSE 'unconfirmed' END""";
    /**
     * agent_runs no acompanhamento e no resumo da automacao: Python externo que terminou com codigo 0 SEM sinal de sucesso
     * (AGT-EXT-001) e "no_error_signaled", nunca sucesso confirmado; os demais estados seguem {@link #RUN_OUTCOME}. O resumo da
     * organizacao (Inicio) continua com {@link #RUN_OUTCOME}, sem essa separacao.
     */
    static final String RUN_OUTCOME_SIGNALED = "CASE WHEN r.supervisor_state = 4 AND r.supervisor_code = 'AGT-EXT-001' THEN 'no_error_signaled' ELSE "
            + RUN_OUTCOME + " END";
    /** run_requests sem execucao: 8=REVOKED cancelado; 4, 5, 7 (e o pedido vencido ainda nao marcado) nao iniciou. */
    static final String REQUEST_OUTCOME = """
            CASE WHEN q.state = 8 THEN 'cancelled' WHEN q.state IN (4, 5, 7) THEN 'not_started'
                 WHEN q.state IN (1, 2) AND q.valid_until <= clock_timestamp() THEN 'not_started' ELSE 'in_progress' END""";
    /** remote_attempts da ULTIMA tentativa: oferta vencida vale EXPIRED (como na leitura); 10=TIMED_OUT e erro; 13 nao confirmado. */
    static final String REMOTE_OUTCOME = """
            CASE WHEN t.state IS NULL THEN 'in_progress'
                 WHEN t.state IN (1, 2) AND t.offer_valid_until <= clock_timestamp() THEN 'not_started'
                 WHEN t.state BETWEEN 1 AND 6 THEN 'in_progress' WHEN t.state = 7 THEN 'succeeded'
                 WHEN t.state IN (8, 10) THEN 'failed' WHEN t.state = 9 THEN 'cancelled'
                 WHEN t.state IN (11, 12) THEN 'not_started' ELSE 'unconfirmed' END""";
    private static final String LAST_ATTEMPT = """
            LEFT JOIN LATERAL (SELECT z.state, z.offer_valid_until FROM public.remote_attempts z
                                WHERE z.organization_id = x.organization_id AND z.remote_execution_id = x.remote_execution_id
                                ORDER BY z.attempt_number DESC LIMIT 1) t ON true""";

    private static final String SUMMARY = """
            SELECT u.source, u.outcome, count(*) AS n FROM (
                SELECT 'platform' AS source, %s AS outcome
                  FROM public.executions e
                 WHERE e.organization_id = :org AND e.workspace_id IN %s AND e.created_at >= :from AND e.created_at < :to
                UNION ALL
                SELECT 'local_agent', %s
                  FROM public.agent_runs r
                 WHERE r.organization_id = :org AND r.workspace_id IN %s AND r.platform_execution_id IS NULL
                   AND r.registered_at >= :from AND r.registered_at < :to
                UNION ALL
                SELECT 'local_agent', %s
                  FROM public.run_requests q
                 WHERE q.organization_id = :org AND q.workspace_id IN %s AND q.state <> 6 AND q.agent_run_id IS NULL
                   AND q.requested_at >= :from AND q.requested_at < :to
                UNION ALL
                SELECT 'remote', %s
                  FROM public.remote_executions x
                  %s
                 WHERE x.organization_id = :org AND x.workspace_id IN %s AND x.requested_at >= :from AND x.requested_at < :to
            ) u GROUP BY u.source, u.outcome
            """.formatted(PLATFORM_OUTCOME, VISIBLE, RUN_OUTCOME, VISIBLE, REQUEST_OUTCOME, VISIBLE, REMOTE_OUTCOME, LAST_ATTEMPT, VISIBLE);

    private final WorkspaceAccess access;

    public ExecutionSummaryReads(WorkspaceAccess access) {
        this.access = access;
    }

    /**
     * Contagem das execucoes pedidas em [from, to) nos ambientes visiveis. Sempre completa: e uma agregacao do banco, nao a soma
     * de uma pagina. {@code total} e a soma das seis situacoes; {@code sources} repete a conta por origem.
     */
    public Map<String, Object> summary(JdbcClient j, UUID org, UUID membership, OffsetDateTime from, OffsetDateTime to) {
        Map<String, Map<String, Long>> bySource = new LinkedHashMap<>();
        for (String s : SOURCES) {
            bySource.put(s, zeros());
        }
        Map<String, Long> all = zeros();
        access.visibleWorkspacesQuery(j, SUMMARY, org, membership, READ).param("org", org).param("from", from).param("to", to).query(rs -> {
            long n = rs.getLong("n");
            bySource.get(rs.getString("source")).merge(rs.getString("outcome"), n, Long::sum);
            all.merge(rs.getString("outcome"), n, Long::sum);
        });
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("from", from);
        m.put("to", to);
        m.putAll(counts(all));
        Map<String, Object> sources = new LinkedHashMap<>();
        m.put("sources", sources);
        sources.put("platform", counts(bySource.get("platform")));
        sources.put("localAgent", counts(bySource.get("local_agent")));
        sources.put("remote", counts(bySource.get("remote")));
        return m;
    }

    private static Map<String, Long> zeros() {
        Map<String, Long> z = new LinkedHashMap<>();
        for (String o : OUTCOMES) {
            z.put(o, 0L);
        }
        return z;
    }

    private static Map<String, Object> counts(Map<String, Long> c) {
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("total", c.values().stream().mapToLong(Long::longValue).sum());
        m.put("succeeded", c.get("succeeded"));
        m.put("failed", c.get("failed"));
        m.put("inProgress", c.get("in_progress"));
        m.put("cancelled", c.get("cancelled"));
        m.put("notStarted", c.get("not_started"));
        m.put("unconfirmed", c.get("unconfirmed"));
        return m;
    }

    // ------------------------------------------------------------------ automacoes da organizacao

    /** A execucao mais recente da automacao, entre as quatro origens, pelas mesmas regras do resumo. */
    private static final String LAST_EXECUTION = """
            LEFT JOIN LATERAL (
                SELECT l.source, l.id, l.outcome, l.requested_at FROM (
                    (SELECT 'platform' AS source, e.execution_id AS id, %s AS outcome, e.created_at AS requested_at
                       FROM public.executions e
                      WHERE e.organization_id = a.organization_id AND e.automation_id = a.automation_id
                      ORDER BY e.created_at DESC LIMIT 1)
                    UNION ALL
                    (SELECT 'local_agent', r.agent_run_id, %s, r.registered_at
                       FROM public.agent_runs r
                      WHERE r.organization_id = a.organization_id AND r.automation_id = a.automation_id AND r.platform_execution_id IS NULL
                      ORDER BY r.registered_at DESC LIMIT 1)
                    UNION ALL
                    (SELECT 'local_agent_request', q.run_request_id, %s, q.requested_at
                       FROM public.run_requests q
                      WHERE q.organization_id = a.organization_id AND q.automation_id = a.automation_id AND q.state <> 6 AND q.agent_run_id IS NULL
                      ORDER BY q.requested_at DESC LIMIT 1)
                    UNION ALL
                    (SELECT 'remote', x.remote_execution_id, %s, x.requested_at
                       FROM public.remote_executions x
                       %s
                      WHERE x.organization_id = a.organization_id AND x.automation_id = a.automation_id
                      ORDER BY x.requested_at DESC LIMIT 1)
                ) l ORDER BY l.requested_at DESC LIMIT 1) le ON true
            """.formatted(PLATFORM_OUTCOME, RUN_OUTCOME, REQUEST_OUTCOME, REMOTE_OUTCOME, LAST_ATTEMPT);

    /**
     * SEGURANCA-001 (CAP-01): a PAGINA (filtro, visibilidade, ordem e LIMIT) e escolhida PRIMEIRO, so com automacoes e ambientes;
     * a ultima versao e a ultima execucao (as LATERAL) so sao calculadas para as linhas da pagina. Antes, as LATERAL rodavam para
     * TODAS as automacoes da organizacao antes do LIMIT: com 1.000 automacoes e 300 mil execucoes, 16,7 s por chamada (e o Inicio
     * chama duas vezes), segurando uma das 10 conexoes do pool; 10 aberturas simultaneas do Inicio esgotavam o pool para todas
     * as organizacoes. Mesma resposta, mesma ordem.
     */
    private static final String PAGE = """
            SELECT a.automation_id, a.organization_id, a.workspace_id, w.name AS workspace_name, a.name, a.description, a.status
              FROM public.automations a
              JOIN public.workspaces w ON w.organization_id = a.organization_id AND w.workspace_id = a.workspace_id
             WHERE a.organization_id = :org""" + " AND " + WorkspaceAccess.VISIBLE_WORKSPACE_CONDITION;

    private static final String DETAILS = """
            SELECT a.automation_id, a.workspace_id, a.workspace_name, a.name, left(a.name, :prefix) AS sort_key, a.description, a.status,
                   lv.automation_version_id AS latest_version_id, lv.version_number AS latest_version_number, lv.published_at AS latest_published_at,
                   le.source AS last_source, le.id AS last_id, le.outcome AS last_outcome, le.requested_at AS last_requested_at
              FROM (:page:) a
              LEFT JOIN LATERAL (SELECT v.automation_version_id, v.version_number, v.published_at
                                   FROM public.automation_versions v
                                  WHERE v.organization_id = a.organization_id AND v.automation_id = a.automation_id AND v.status = 2
                                  ORDER BY v.version_number DESC LIMIT 1) lv ON true
            """ + LAST_EXECUTION + " ORDER BY left(a.name, :prefix) COLLATE \"C\", a.automation_id";

    /**
     * As automacoes dos ambientes visiveis, por nome, cada uma com o ambiente e a ultima execucao (ou nulo). Paginada como a
     * lista por ambiente (L03): le {@code max} linhas a partir de (afterKey, afterId).
     */
    public List<Map<String, Object>> automations(JdbcClient j, UUID org, UUID membership, List<Short> status, String afterKey, UUID afterId, int max) {
        StringBuilder page = new StringBuilder(PAGE);
        if (status != null) {
            page.append(" AND a.status IN (:status)");
        }
        if (afterId != null) {
            page.append(" AND (left(a.name, :prefix) COLLATE \"C\", a.automation_id) > (CAST(:afterKey AS text) COLLATE \"C\", :afterId)");
        }
        page.append(" ORDER BY left(a.name, :prefix) COLLATE \"C\", a.automation_id LIMIT :max");
        String sql = DETAILS.replace("(:page:)", "(" + page + ")");
        JdbcClient.StatementSpec q = access.visibleWorkspacesQuery(j, sql, org, membership, READ).param("org", org)
                .param("prefix", ProductReads.NAME_SORT_PREFIX).param("max", max);
        if (status != null) {
            q = q.param("status", status);
        }
        if (afterId != null) {
            q = q.param("afterKey", afterKey).param("afterId", afterId);
        }
        return q.query((rs, n) -> automation(rs)).list();
    }

    private static Map<String, Object> automation(ResultSet rs) throws SQLException {
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("automationId", rs.getObject("automation_id", UUID.class).toString());
        m.put("workspaceId", rs.getObject("workspace_id", UUID.class).toString());
        m.put("workspaceName", rs.getString("workspace_name"));
        m.put("name", rs.getString("name"));
        m.put("description", rs.getString("description"));
        m.put("status", Labels.label(Labels.Kind.RESOURCE, rs.getInt("status")));
        UUID latest = rs.getObject("latest_version_id", UUID.class);
        if (latest == null) {
            m.put("latestPublishedVersion", null);
        } else {
            Map<String, Object> v = new LinkedHashMap<>();
            v.put("automationVersionId", latest.toString());
            v.put("versionNumber", rs.getInt("latest_version_number"));
            v.put("publishedAt", rs.getObject("latest_published_at", OffsetDateTime.class));
            m.put("latestPublishedVersion", v);
        }
        String source = rs.getString("last_source");
        if (source == null) {
            m.put("lastExecution", null);
        } else {
            Map<String, Object> l = new LinkedHashMap<>();
            // o pedido ao Agent anterior que nao virou execucao nao tem tela de detalhe: sem identificador
            boolean request = source.equals("local_agent_request");
            l.put("source", switch (source) { case "platform" -> "platform"; case "remote" -> "remote"; default -> "localAgent"; });
            l.put("id", request ? null : rs.getObject("last_id", UUID.class).toString());
            l.put("outcome", switch (rs.getString("last_outcome")) {
                case "in_progress" -> "inProgress";
                case "not_started" -> "notStarted";
                default -> rs.getString("last_outcome");
            });
            l.put("requestedAt", rs.getObject("last_requested_at", OffsetDateTime.class));
            m.put("lastExecution", l);
        }
        m.put(ProductReads.SORT_KEY, rs.getString("sort_key"));
        return m;
    }

    // ------------------------------------------------------------------ resumo de UMA automacao (AUTOMACAO-UI-001)

    /**
     * As execucoes de uma automacao, nas quatro origens e com as situacoes do acompanhamento (ActivityReads): a mesma linha que
     * a tela Execucoes mostra. {@code running}: o processo da automacao ja comecou (Platform RUNNING, Agent RUNNING, ultima
     * tentativa remota RUNNING); o resto do que esta em andamento ainda aguarda o inicio (na fila, oferecido, preparando,
     * iniciando, pedido ao Agent ainda sem decisao). {@code attention}: resultado desconhecido ainda nao reconciliado.
     */
    private static final String AUTOMATION_ROWS = """
            SELECT 'platform' AS kind, e.execution_id AS id, e.automation_version_id AS version_id, e.created_at AS requested_at,
                   %s AS outcome, false AS attention, e.status = 3 AS running
              FROM public.executions e
             WHERE e.organization_id = :org AND e.workspace_id = :workspace AND e.automation_id = :automation
            UNION ALL
            SELECT 'local_agent', r.agent_run_id, r.automation_version_id, r.registered_at, %s,
                   r.supervisor_state = 9 AND NOT EXISTS (SELECT 1 FROM public.agent_run_reconciliations c WHERE c.agent_run_id = r.agent_run_id),
                   r.supervisor_state = 3
              FROM public.agent_runs r
             WHERE r.organization_id = :org AND r.workspace_id = :workspace AND r.automation_id = :automation AND r.platform_execution_id IS NULL
            UNION ALL
            SELECT 'local_request', q.run_request_id, q.automation_version_id, q.requested_at, %s, false, false
              FROM public.run_requests q
             WHERE q.organization_id = :org AND q.workspace_id = :workspace AND q.automation_id = :automation AND q.state <> 6 AND q.agent_run_id IS NULL
            UNION ALL
            SELECT 'remote', x.remote_execution_id, x.automation_version_id, x.requested_at, %s,
                   coalesce(t.state = 13 AND NOT EXISTS (SELECT 1 FROM public.remote_attempt_process_reports p
                                                          WHERE p.organization_id = t.organization_id AND p.attempt_id = t.attempt_id
                                                            AND p.kind IN (1, 2)), false),
                   coalesce(t.state = 6, false)
              FROM public.remote_executions x
              LEFT JOIN LATERAL (SELECT z.organization_id, z.attempt_id, z.state, z.offer_valid_until FROM public.remote_attempts z
                                  WHERE z.organization_id = x.organization_id AND z.remote_execution_id = x.remote_execution_id
                                  ORDER BY z.attempt_number DESC LIMIT 1) t ON true
             WHERE x.organization_id = :org AND x.workspace_id = :workspace AND x.automation_id = :automation
            """.formatted(PLATFORM_OUTCOME, RUN_OUTCOME_SIGNALED, REQUEST_OUTCOME, REMOTE_OUTCOME);

    /** Situacoes do periodo no resumo da automacao: as seis do Inicio, com no_error_signaled separado de succeeded. */
    public static final List<String> AUTOMATION_OUTCOMES = List.of("succeeded", "no_error_signaled", "failed", "unconfirmed", "cancelled", "not_started",
            "in_progress");

    private static final String AUTOMATION_COUNTS = """
            SELECT u.outcome, count(*) FILTER (WHERE u.requested_at >= :from AND u.requested_at < :to) AS in_period,
                   count(*) FILTER (WHERE u.outcome = 'in_progress' AND u.running) AS running_now,
                   count(*) FILTER (WHERE u.outcome = 'in_progress') AS in_progress_now
              FROM (%s) u GROUP BY u.outcome
            """.formatted(AUTOMATION_ROWS);

    private static final String AUTOMATION_LAST = """
            SELECT u.kind, u.id, u.version_id, v.version_number, u.requested_at, u.outcome, u.attention
              FROM (%s) u
              LEFT JOIN public.automation_versions v ON v.organization_id = :org AND v.automation_version_id = u.version_id
             ORDER BY u.requested_at DESC, u.id DESC LIMIT 1
            """.formatted(AUTOMATION_ROWS);

    /**
     * Resumo de UMA automacao: as execucoes pedidas em [from, to) por situacao (agregacao no banco sobre todas as linhas), o que
     * esta em andamento AGORA (sem periodo: uma execucao iniciada antes da janela continua contando) e a execucao mais recente
     * de TODO o historico. Mesma regra de acesso da leitura da automacao (automation.read no ambiente dela; 404 sem ela).
     */
    public Map<String, Object> automationSummary(JdbcClient j, UUID org, UUID membership, UUID automation, OffsetDateTime from, OffsetDateTime to) {
        UUID workspace = access.requireAutomation(j, org, membership, automation, READ);
        Map<String, Long> period = new LinkedHashMap<>();
        for (String o : AUTOMATION_OUTCOMES) {
            period.put(o, 0L);
        }
        long[] now = new long[2];
        j.sql(AUTOMATION_COUNTS).param("org", org).param("workspace", workspace).param("automation", automation).param("from", from).param("to", to)
                .query(rs -> {
                    period.merge(rs.getString("outcome"), rs.getLong("in_period"), Long::sum);
                    now[0] += rs.getLong("in_progress_now");
                    now[1] += rs.getLong("running_now");
                });
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("automationId", automation.toString());
        m.put("from", from);
        m.put("to", to);
        Map<String, Object> p = new LinkedHashMap<>();
        p.put("total", period.values().stream().mapToLong(Long::longValue).sum());
        p.put("succeeded", period.get("succeeded"));
        p.put("noErrorSignaled", period.get("no_error_signaled"));
        p.put("failed", period.get("failed"));
        p.put("unconfirmed", period.get("unconfirmed"));
        p.put("cancelled", period.get("cancelled"));
        p.put("notStarted", period.get("not_started"));
        p.put("inProgress", period.get("in_progress"));
        m.put("period", p);
        Map<String, Object> n = new LinkedHashMap<>();
        n.put("total", now[0]);
        n.put("running", now[1]);
        n.put("waiting", now[0] - now[1]);
        m.put("inProgressNow", n);
        m.put("lastExecution", j.sql(AUTOMATION_LAST).param("org", org).param("workspace", workspace).param("automation", automation)
                .query((rs, i) -> lastOfAutomation(rs)).optional().orElse(null));
        return m;
    }

    private static Map<String, Object> lastOfAutomation(ResultSet rs) throws SQLException {
        Map<String, Object> l = new LinkedHashMap<>();
        String kind = rs.getString("kind");
        l.put("kind", kind);
        // o pedido ao Agent anterior que nao virou execucao nao tem tela de detalhe: sem identificador (como no Inicio)
        l.put("id", kind.equals("local_request") ? null : rs.getObject("id", UUID.class).toString());
        l.put("outcome", rs.getString("outcome"));
        l.put("attention", rs.getBoolean("attention"));
        l.put("requestedAt", rs.getObject("requested_at", OffsetDateTime.class));
        UUID version = rs.getObject("version_id", UUID.class);
        l.put("automationVersionId", version == null ? null : version.toString());
        int number = rs.getInt("version_number");
        l.put("versionNumber", rs.wasNull() ? null : number);
        return l;
    }
}
