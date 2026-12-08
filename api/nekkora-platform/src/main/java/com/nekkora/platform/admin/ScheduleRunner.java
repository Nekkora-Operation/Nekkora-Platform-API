package com.nekkora.platform.admin;

import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.time.Instant;
import java.time.OffsetDateTime;
import java.time.ZoneOffset;
import java.util.List;
import java.util.Map;
import java.util.UUID;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.dao.DataAccessException;
import org.springframework.jdbc.core.simple.JdbcClient;

import com.nekkora.core.db.DbErrors;
import com.nekkora.core.db.OrgTransactions;
import com.nekkora.core.license.OrganizationHold;
import com.nekkora.core.web.ApiException;
import com.nekkora.platform.admin.ScheduleCalendar.Rule;
import com.nekkora.platform.admin.ScheduleCalendar.Slot;

/**
 * AGENDAMENTO-001 - o ciclo dos agendamentos, no proprio processo da API (como a reconciliacao periodica). Funciona com o
 * navegador fechado: le a fila sem contexto (so identificadores e instantes, 078) e entra em cada organizacao, uma por vez.
 *
 * <p>Por ocorrencia vencida (no maximo {@value #BATCH} agendamentos por rodada; cada um travado com SKIP LOCKED, entao duas
 * instancias nunca tratam o mesmo agendamento ao mesmo tempo):
 * <ol>
 *   <li>horario local inexistente (mudanca de horario): nao iniciada, NONEXISTENT_LOCAL_TIME;</li>
 *   <li>mais que a tolerancia (D5: 60 s) depois do previsto: nao iniciada, MISSED - nada e disparado em atraso, nem depois de uma
 *       parada longa (cada ocorrencia perdida fica registrada; a seguinte e calculada a partir dela);</li>
 *   <li>o responsavel sem autorizacao: nao iniciada e PAUSA AUTOMATICA (D3);</li>
 *   <li>a ocorrencia anterior DESTE agendamento ainda pendente ou executando: nao iniciada, OVERLAP (sem trava da automacao);</li>
 *   <li>senao, a solicitacao pelo caminho da manual ({@link RemoteExecutionService#requestScheduled}), com a oferta valendo ate
 *       o horario previsto + 5 min (D5). Qualquer recusa (bloqueio, licenca, maquina, autorizacao, Python, aceite, capacidade)
 *       vira nao iniciada com o motivo; Python ou aceite diferente do salvo: nao iniciada e PAUSA AUTOMATICA para revisao (D7).</li>
 * </ol>
 * A ocorrencia e a solicitacao sao gravadas na MESMA transacao, e a ocorrencia e unica por (agendamento, instante previsto): um
 * reinicio, uma segunda instancia ou uma repeticao nao criam outra solicitacao. A chave da solicitacao e a propria ocorrencia
 * (derivada do agendamento e do instante), entao mesmo um replay cairia na repeticao idempotente. Garantia real: a Platform nao
 * cria duas solicitacoes para a mesma ocorrencia; nao ha promessa de execucao "exatamente uma vez" na maquina.
 */
public class ScheduleRunner {

    private static final Logger LOG = LoggerFactory.getLogger(ScheduleRunner.class);
    static final int BATCH = 50;
    /** Limite de ocorrencias perdidas registradas por agendamento numa rodada (o resto fica para a proxima rodada). */
    static final int MAX_PER_SCHEDULE = 100;

    private final OrgTransactions tx;
    private final ScheduleService schedules;

    public ScheduleRunner(OrgTransactions tx, ScheduleService schedules) {
        this.tx = tx;
        this.schedules = schedules;
    }

    /** Uma rodada. Devolve quantas ocorrencias foram tratadas. */
    public int cycle() {
        if (!schedules.enabled()) {
            return 0;
        }
        Instant now = schedules.now();
        record Due(UUID schedule, UUID org) {
        }
        List<Due> due = tx.withoutContext(j -> j.sql("SELECT schedule_id, organization_id FROM public.remote_schedule_queue WHERE due_at <= ? "
                        + "ORDER BY due_at, schedule_id LIMIT ?").param(now.atOffset(ZoneOffset.UTC)).param(BATCH)
                .query((rs, n) -> new Due(rs.getObject(1, UUID.class), rs.getObject(2, UUID.class))).list());
        int total = 0;
        for (Due d : due) {
            try {
                total += tx.inOrganization(d.org(), OrgTransactions.Mode.READ_WRITE, j -> process(j, d.org(), d.schedule(), schedules.now()));
            } catch (RuntimeException e) {
                // um agendamento com problema nao para os outros; a ocorrencia continua vencida e e tentada na proxima rodada
                LOG.warn("evento=agendamento.ciclo_falhou agendamento={} erro={}", d.schedule(), e.getClass().getSimpleName());
            }
        }
        return total;
    }

    /** A identidade da ocorrencia: a mesma para o mesmo agendamento e instante (nao depende de quem processa). */
    static UUID occurrenceId(UUID schedule, Instant at) {
        return UUID.nameUUIDFromBytes(("agendamento:" + schedule + ":" + at.toString()).getBytes(StandardCharsets.UTF_8));
    }

    int process(JdbcClient j, UUID org, UUID scheduleId, Instant now) {
        // SKIP LOCKED: outra instancia (ou uma pausa/edicao em andamento) ja esta com ele; fica para a proxima rodada
        ScheduleService.Row s = j.sql("SELECT schedule_id, workspace_id, automation_id, name, state, revision_number, responsible_membership_id, "
                        + "next_occurrence_at FROM public.remote_schedules WHERE organization_id = ? AND schedule_id = ? AND state = 1 "
                        + "AND next_occurrence_at <= ? FOR UPDATE SKIP LOCKED").param(org).param(scheduleId).param(now.atOffset(ZoneOffset.UTC))
                .query((rs, n) -> new ScheduleService.Row(rs.getObject(1, UUID.class), rs.getObject(2, UUID.class), rs.getObject(3, UUID.class),
                        rs.getString(4), rs.getShort(5), rs.getInt(6), rs.getObject(7, UUID.class), rs.getObject(8, OffsetDateTime.class)))
                .optional().orElse(null);
        if (s == null) {
            return 0;
        }
        ScheduleService.Schedule view = schedules.view(j, org, s.responsible(), scheduleId);
        ScheduleService.Configuration cfg = view.configuration();
        Rule rule = ScheduleService.rule(cfg);
        Instant next = s.next().toInstant();
        int handled = 0;
        while (next != null && !next.isAfter(now) && handled < MAX_PER_SCHEDULE) {
            // o instante guardado e o da ocorrencia; o calendario diz se o horario local dela existiu (lacuna da mudanca de horario)
            Slot slot = ScheduleCalendar.next(rule, next.minusSeconds(1)).orElse(null);
            boolean nonexistent = slot != null && slot.at().equals(next) && slot.nonexistent();
            Outcome o = decide(j, org, s, cfg, next, nonexistent, now);
            insert(j, org, s, cfg.revision(), next, o);
            handled++;
            if (o.pause() != null) {
                pauseAutomatically(j, org, s, o);
                return handled;
            }
            next = ScheduleCalendar.next(rule, next).map(Slot::at).orElse(null);
        }
        if (next == null) {
            // "uma vez": tratada (solicitada ou impedida), encerra
            j.sql("UPDATE public.remote_schedules SET state = 3, next_occurrence_at = NULL WHERE organization_id = ? AND schedule_id = ?")
                    .param(org).param(scheduleId).update();
            ScheduleService.event(j, org, scheduleId, s.workspace(), s.automation(), 8, null, s.revision(), Map.of());
        } else {
            j.sql("UPDATE public.remote_schedules SET next_occurrence_at = ? WHERE organization_id = ? AND schedule_id = ?")
                    .param(next.atOffset(ZoneOffset.UTC)).param(org).param(scheduleId).update();
        }
        return handled;
    }

    /** O desfecho de uma ocorrencia. {@code pause}: motivo da pausa automatica (2 ou 3), ou nulo. */
    record Outcome(UUID execution, String reason, String detail, Short pause) {
        static Outcome notStarted(String reason, String detail) {
            return new Outcome(null, reason, detail, null);
        }
    }

    private Outcome decide(JdbcClient j, UUID org, ScheduleService.Row s, ScheduleService.Configuration cfg, Instant at, boolean nonexistent, Instant now) {
        if (nonexistent) {
            return Outcome.notStarted("NONEXISTENT_LOCAL_TIME", null);
        }
        if (Duration.between(at, now).getSeconds() > schedules.toleranceSeconds()) {
            return Outcome.notStarted("MISSED", null);
        }
        if (!schedules.responsibleAuthorized(j, org, s.responsible(), s.workspace())) {
            return new Outcome(null, "RESPONSIBLE_UNAUTHORIZED", null, (short) 2);
        }
        if (OrganizationHold.held(j, org)) {
            // conferido explicitamente tambem aqui (e de novo dentro da solicitacao e pelo banco)
            return Outcome.notStarted("ORGANIZATION_HELD", null);
        }
        boolean previousOpen = j.sql("""
                SELECT EXISTS (SELECT 1 FROM public.remote_schedule_occurrences o
                                 JOIN public.remote_attempts t ON t.organization_id = o.organization_id AND t.remote_execution_id = o.remote_execution_id
                                WHERE o.organization_id = ? AND o.schedule_id = ? AND o.outcome = 1 AND t.state BETWEEN 1 AND 6
                                  AND NOT (t.state IN (1, 2) AND t.offer_valid_until <= clock_timestamp()))
                """).param(org).param(s.id()).query(Boolean.class).single();
        if (previousOpen) {
            return Outcome.notStarted("OVERLAP", null);
        }
        UUID occurrence = occurrenceId(s.id(), at);
        OffsetDateTime offerUntil = at.plus(Duration.ofMinutes(schedules.offerMinutes())).atOffset(ZoneOffset.UTC);
        RemoteExecutionService.Expected expected = new RemoteExecutionService.Expected(
                j.sql("SELECT python_environment_id FROM public.remote_schedule_revisions WHERE organization_id = ? AND schedule_id = ? AND revision_number = ?")
                        .param(org).param(s.id()).param(cfg.revision()).query(String.class).single(),
                cfg.pythonVersion(), cfg.managedAuthorizationId());
        j.sql("SAVEPOINT agendamento_solicitacao").update();
        try {
            UUID x = schedules.remote().requestScheduled(j, org, s.workspace(), cfg.automationVersionId(), cfg.agentId(), occurrence, s.responsible(),
                    "MANAGED".equals(cfg.environmentMode()), offerUntil, expected);
            j.sql("RELEASE SAVEPOINT agendamento_solicitacao").update();
            return new Outcome(x, null, null, null);
        } catch (RemoteExecutionService.ScheduledReferenceChanged changed) {
            j.sql("ROLLBACK TO SAVEPOINT agendamento_solicitacao").update();
            return new Outcome(null, changed.what, null, (short) 3);
        } catch (ApiException e) {
            j.sql("ROLLBACK TO SAVEPOINT agendamento_solicitacao").update();
            // D7: o aceite ou o Python salvos deixaram de valer (revogado, desatualizado, fora da escolha ou do inventario): nada e
            // adotado em silencio - a ocorrencia e impedida e o agendamento pede revisao
            switch (e.apiError()) {
                case MANAGED_ENVIRONMENT_NOT_AUTHORIZED, MANAGED_ENVIRONMENT_CHANGED:
                    return new Outcome(null, "ACCEPTANCE_CHANGED", detail(e.internalReason()), (short) 3);
                case REMOTE_PYTHON_NOT_SELECTED, REMOTE_PYTHON_NOT_IN_INVENTORY:
                    return new Outcome(null, "PYTHON_CHANGED", detail(e.internalReason()), (short) 3);
                default:
                    break;
            }
            String reason = e.apiError().reason() != null ? e.apiError().reason().toUpperCase(java.util.Locale.ROOT) : e.apiError().code().toUpperCase(java.util.Locale.ROOT);
            return Outcome.notStarted(reason, detail(e.internalReason()));
        } catch (AccessActions.Refusal r) {
            j.sql("ROLLBACK TO SAVEPOINT agendamento_solicitacao").update();
            return Outcome.notStarted(r.failure.name(), detail(r.rule));
        } catch (DataAccessException e) {
            // o banco reconferiu e recusou: 42501 = quem pede (o responsavel) nao tem mais a permissao; 23514 = regra (bloqueio, licenca...)
            j.sql("ROLLBACK TO SAVEPOINT agendamento_solicitacao").update();
            String state = DbErrors.sqlState(e);
            if ("42501".equals(state)) {
                return new Outcome(null, "RESPONSIBLE_UNAUTHORIZED", null, (short) 2);
            }
            return Outcome.notStarted(OrganizationHold.held(j, org) ? "ORGANIZATION_HELD" : "CONDITIONS_CHANGED", null);
        }
    }

    private static String detail(String internal) {
        return internal != null && internal.matches("[a-z0-9_]{1,80}") ? internal : null;
    }

    private static void insert(JdbcClient j, UUID org, ScheduleService.Row s, int revision, Instant at, Outcome o) {
        j.sql("""
                INSERT INTO public.remote_schedule_occurrences (occurrence_id, organization_id, schedule_id, revision_number, scheduled_for, outcome, reason,
                    detail, remote_execution_id, responsible_membership_id) VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?)
                """).param(occurrenceId(s.id(), at)).param(org).param(s.id()).param(revision).param(at.atOffset(ZoneOffset.UTC))
                .param((short) (o.execution() != null ? 1 : 2)).param(o.reason()).param(o.detail()).param(o.execution()).param(s.responsible()).update();
        LOG.info("evento=agendamento.ocorrencia agendamento={} previsto={} desfecho={} motivo={}", s.id(), at, o.execution() != null ? "SOLICITADA" : "NAO_INICIADA",
                o.reason());
    }

    private static void pauseAutomatically(JdbcClient j, UUID org, ScheduleService.Row s, Outcome o) {
        j.sql("UPDATE public.remote_schedules SET state = 2, pause_reason = ?, pause_detail = ?, next_occurrence_at = NULL WHERE organization_id = ? AND schedule_id = ?")
                .param(o.pause()).param(o.reason()).param(org).param(s.id()).update();
        ScheduleService.event(j, org, s.id(), s.workspace(), s.automation(), 7, null, s.revision(), Map.of("reason", o.reason()));
        LOG.info("evento=agendamento.pausa_automatica agendamento={} motivo={}", s.id(), o.reason());
    }
}
