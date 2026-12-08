package com.nekkora.platform.admin;

import java.time.Clock;
import java.time.DayOfWeek;
import java.time.Instant;
import java.time.LocalDate;
import java.time.LocalTime;
import java.time.OffsetDateTime;
import java.time.ZoneId;
import java.time.ZoneOffset;
import java.time.format.DateTimeParseException;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.jdbc.core.simple.JdbcClient;

import com.nekkora.core.license.OrganizationHold;
import com.nekkora.core.web.ApiError;
import com.nekkora.core.web.ApiException;
import com.nekkora.platform.access.WorkspaceAccess;
import com.nekkora.platform.admin.AccessActions.Failure;
import com.nekkora.platform.admin.ScheduleCalendar.Recurrence;
import com.nekkora.platform.admin.ScheduleCalendar.Rule;
import com.nekkora.platform.admin.ScheduleCalendar.Slot;
import com.nekkora.platform.session.ValidSession;

import tools.jackson.databind.json.JsonMapper;
import tools.jackson.databind.node.ObjectNode;

/**
 * AGENDAMENTO-001 - gestao e leitura dos Agendamentos (078). Contrato: docs/agendamento-001/CONTRATO.md.
 *
 * <p>Permissoes (D2): ler = automation_schedule.read no ambiente da automacao; gerenciar = automation_schedule.manage E
 * automation.execute no ambiente (ORG_ADMIN e WORKSPACE_ADMIN; o OPERATOR fica so com a execucao manual). Os seis atos de gestao
 * (criar, editar, pausar, reativar, excluir, assumir a responsabilidade) exigem a confirmacao de identidade da sessao (D4); as
 * ocorrencias automaticas nunca pedem confirmacao.
 *
 * <p>Responsavel: quem criou; so muda pela acao explicita de assumir (editar, pausar ou excluir NAO transferem). Pausa automatica
 * (feita pelo ciclo, {@link ScheduleRunner}) quando ele perde a autorizacao ou quando o Python/aceite salvo muda (D3, D7);
 * restaurar o acesso nao reativa nada.
 */
public class ScheduleService {

    private static final Logger LOG = LoggerFactory.getLogger(ScheduleService.class);
    private static final JsonMapper JSON = JsonMapper.builder().build();
    static final String READ = "automation_schedule.read";
    static final String MANAGE = "automation_schedule.manage";
    static final String EXECUTE = "automation.execute";
    static final List<String> STATES = List.of("ACTIVE", "PAUSED", "ENDED", "DELETED");
    static final List<String> PAUSE_REASONS = List.of("PERSON", "RESPONSIBLE_UNAUTHORIZED", "REVIEW_REQUIRED");
    /** O que impede ESTA ocorrencia, nao o agendamento: a maquina ocupada agora nao impede salvar. */
    private static final Set<String> TRANSIENT = Set.of("MACHINE_BUSY", "MACHINE_UNCONFIRMED", "MACHINE_FINISHING", "MACHINE_OCCUPIED",
            "MACHINE_DISK_PRESSURE");
    static final ZoneId DEFAULT_ZONE = ZoneId.of("America/Sao_Paulo");

    private final AccessActions actions;
    private final WorkspaceAccess access;
    private final RemoteExecutionService remote;
    private final boolean enabled;
    private final int toleranceSeconds;
    private final int offerMinutes;
    private Clock clock = Clock.systemUTC();

    /**
     * {@code toleranceSeconds}: atraso maximo do processamento normal (D5: 60 s); {@code offerMinutes}: ate quanto depois do
     * horario PREVISTO a oferta pode ser buscada pela maquina (D5: 5 min).
     */
    public ScheduleService(AccessActions actions, WorkspaceAccess access, RemoteExecutionService remote, boolean enabled, int toleranceSeconds,
                           int offerMinutes) {
        this.actions = actions;
        this.access = access;
        this.remote = remote;
        this.enabled = enabled;
        this.toleranceSeconds = Math.max(15, Math.min(toleranceSeconds, 600));
        this.offerMinutes = Math.max(1, Math.min(offerMinutes, 60));
    }

    /** Relogio controlado nos testes (nunca o do computador). */
    public ScheduleService clock(Clock c) {
        this.clock = c;
        return this;
    }

    public boolean enabled() {
        return enabled;
    }

    int toleranceSeconds() {
        return toleranceSeconds;
    }

    int offerMinutes() {
        return offerMinutes;
    }

    RemoteExecutionService remote() {
        return remote;
    }

    WorkspaceAccess access() {
        return access;
    }

    Instant now() {
        return clock.instant();
    }

    private void requireEnabled() {
        if (!enabled) {
            throw new ApiException(ApiError.SCHEDULES_UNAVAILABLE, "agendamentos_desligados");
        }
    }

    // ------------------------------------------------------------------ modelos

    /**
     * O que o formulario envia. {@code weekdays}: MONDAY..SUNDAY; {@code time}: HH:MM; {@code timeZone}: IANA; {@code active}:
     * so na criacao (situacao inicial).
     */
    public record Config(String name, UUID automationVersionId, UUID agentId, String environmentMode, String recurrence, String date,
                         List<String> weekdays, String time, String timeZone, Boolean active) {
    }

    /** Um problema da configuracao, no campo do formulario a que ele pertence. */
    public record Problem(String field, String code) {
    }

    /** A proxima ocorrencia: o instante (UTC), o horario local e o fuso em que ele vale. */
    public record Occurrence(OffsetDateTime at, String localDateTime, String timeZone, boolean nonexistentLocalTime) {
    }

    /** As referencias guardadas (D7): o Python escolhido e, no ambiente por execucao, o aceite. Nenhum caminho. */
    public record References(String pythonVersion, boolean pythonCurrent, UUID managedAuthorizationId, Boolean managedCurrent) {
    }

    /**
     * A previa: {@code valid} = pode ser salvo e ativado agora; {@code problems} = o que impede (por campo); {@code warnings} = o
     * que impediria uma ocorrencia AGORA mas nao o agendamento (maquina ocupada); a proxima ocorrencia calculada pela API.
     */
    public record Preview(boolean valid, List<Problem> problems, List<String> warnings, Occurrence nextOccurrence, Integer versionNumber,
                          String agentName, String pythonVersion, int toleranceSeconds, int offerMinutes) {
    }

    public record Responsible(UUID membershipId, String displayName, OffsetDateTime since, boolean authorized) {
    }

    public record Configuration(int revision, String recurrence, String date, List<String> weekdays, String time, String timeZone,
                                UUID automationVersionId, int versionNumber, UUID agentId, String agentName, String environmentMode,
                                String pythonVersion, UUID managedAuthorizationId, OffsetDateTime savedAt, UUID savedByMembershipId,
                                String savedByName) {
    }

    /**
     * Um agendamento. {@code review}: o que mudou desde que a configuracao foi salva (PYTHON_CHANGED, ACCEPTANCE_CHANGED) - o
     * disparo esta impedido ate alguem revisar e salvar.
     */
    public record Schedule(UUID scheduleId, UUID workspaceId, UUID automationId, String name, String state, String pauseReason, String pauseDetail,
                           Responsible responsible, Configuration configuration, Occurrence nextOccurrence, List<String> review,
                           OffsetDateTime createdAt, OffsetDateTime updatedAt, boolean canManage) {
    }

    public record AutomationSchedules(UUID automationId, String automationName, UUID workspaceId, String workspaceName, boolean canManage,
                                      List<String> cannotCreate, List<Schedule> items) {
    }

    /**
     * Uma automacao na pagina Agendamentos. {@code cannotCreate}: por que ainda nao da para criar um agendamento
     * (NO_PUBLISHED_VERSION, NO_ELIGIBLE_MACHINE); vazio = pode (se a pessoa puder gerenciar).
     */
    public record AutomationSummary(UUID automationId, String automationName, UUID workspaceId, String workspaceName, int active, int paused,
                                    Occurrence nextOccurrence, boolean canManage, List<String> cannotCreate) {
    }

    public record ExecutionRef(UUID remoteExecutionId, String state) {
    }

    public record OccurrenceView(UUID occurrenceId, OffsetDateTime scheduledFor, String timeZone, String localDateTime, OffsetDateTime processedAt,
                                 String outcome, String reason, String detail, ExecutionRef execution, int revision, int versionNumber, String agentName,
                                 String environmentMode, UUID responsibleMembershipId) {
    }

    public record OccurrencePage(List<OccurrenceView> items, OffsetDateTime nextBefore) {
    }

    public record Event(UUID eventId, String act, OffsetDateTime at, UUID actorMembershipId, String actorName, int revision, Map<String, Object> details) {
    }

    // ------------------------------------------------------------------ validacao (a previa e a gravacao usam a mesma)

    /** O resultado completo da validacao, para gravar. */
    record Evaluation(List<Problem> problems, List<String> warnings, Rule rule, Slot next, String mode, String pythonEnvironment, String pythonVersion,
                      UUID managedAuthorization, Integer versionNumber, String agentName) {
        boolean valid() {
            return problems.isEmpty();
        }
    }

    Evaluation evaluate(JdbcClient j, UUID org, UUID workspace, UUID automation, Config c, boolean requireFuture) {
        List<Problem> problems = new ArrayList<>();
        List<String> warnings = new ArrayList<>();
        if (c == null) {
            return new Evaluation(List.of(new Problem("body", "REQUIRED")), List.of(), null, null, null, null, null, null, null, null);
        }
        if (c.name() == null || c.name().isBlank()) {
            problems.add(new Problem("name", "REQUIRED"));
        } else if (c.name().strip().length() > 80) {
            problems.add(new Problem("name", "TOO_LONG"));
        }
        Recurrence recurrence = switch (c.recurrence() == null ? "" : c.recurrence()) {
            case "ONCE" -> Recurrence.ONCE;
            case "DAILY" -> Recurrence.DAILY;
            case "WEEKLY" -> Recurrence.WEEKLY;
            default -> null;
        };
        if (recurrence == null) {
            problems.add(new Problem("recurrence", "INVALID"));
        }
        LocalDate date = null;
        if (recurrence == Recurrence.ONCE) {
            if (c.date() == null || c.date().isBlank()) {
                problems.add(new Problem("date", "REQUIRED"));
            } else {
                try {
                    date = LocalDate.parse(c.date());
                } catch (DateTimeParseException e) {
                    problems.add(new Problem("date", "INVALID"));
                }
            }
        }
        int weekdays = 0;
        if (recurrence == Recurrence.WEEKLY) {
            for (String d : c.weekdays() == null ? List.<String>of() : c.weekdays()) {
                try {
                    weekdays |= ScheduleCalendar.bit(DayOfWeek.valueOf(d));
                } catch (IllegalArgumentException | NullPointerException e) {
                    problems.add(new Problem("weekdays", "INVALID"));
                }
            }
            if (weekdays == 0 && problems.stream().noneMatch(p -> p.field().equals("weekdays"))) {
                problems.add(new Problem("weekdays", "REQUIRED"));
            }
        }
        LocalTime time = null;
        if (c.time() == null || !c.time().matches("([01][0-9]|2[0-3]):[0-5][0-9]")) {
            problems.add(new Problem("time", c.time() == null || c.time().isBlank() ? "REQUIRED" : "INVALID"));
        } else {
            time = LocalTime.parse(c.time());
        }
        ZoneId zone = ScheduleCalendar.zone(c.timeZone()).orElse(null);
        if (zone == null) {
            problems.add(new Problem("timeZone", c.timeZone() == null || c.timeZone().isBlank() ? "REQUIRED" : "INVALID"));
        }
        Rule rule = null;
        Slot next = null;
        if (recurrence != null && time != null && zone != null && (recurrence != Recurrence.ONCE || date != null)
                && (recurrence != Recurrence.WEEKLY || weekdays != 0)) {
            rule = new Rule(recurrence, date, recurrence == Recurrence.WEEKLY ? weekdays : 0, time, zone);
            next = ScheduleCalendar.next(rule, now()).orElse(null);
            if (next == null && requireFuture) {
                // "uma vez" no passado: recusado
                problems.add(new Problem(recurrence == Recurrence.ONCE ? "date" : "time", "IN_PAST"));
            }
        }
        String mode = c.environmentMode() == null ? "PREPARED" : c.environmentMode();
        if (!List.of("PREPARED", "MANAGED").contains(mode)) {
            problems.add(new Problem("environmentMode", "INVALID"));
            mode = null;
        } else if (mode.equals("MANAGED") && !remote.managedAvailable()) {
            problems.add(new Problem("environmentMode", "MANAGED_UNAVAILABLE"));
        }
        // a organizacao e o servico (as mesmas condicoes da solicitacao manual; o agendamento nao concede nada)
        if (!remote.remoteEnabled()) {
            problems.add(new Problem("automationVersionId", "REMOTE_EXECUTION_UNAVAILABLE"));
        }
        if (OrganizationHold.held(j, org)) {
            problems.add(new Problem("automationVersionId", "ORGANIZATION_HELD"));
        }
        try {
            com.nekkora.core.license.LicenseGate.requireForNewWork(j, org, automation);
        } catch (ApiException e) {
            problems.add(new Problem("automationVersionId", e.apiError().reason() == null ? "LICENSE_REQUIRED" : e.apiError().reason().toUpperCase(Locale.ROOT)));
        }
        Integer versionNumber = null;
        String agentName = null;
        String pythonEnvironment = null;
        String pythonVersion = null;
        UUID managedAuthorization = null;
        if (c.automationVersionId() == null) {
            problems.add(new Problem("automationVersionId", "REQUIRED"));
        } else {
            versionNumber = j.sql("SELECT version_number FROM public.automation_versions WHERE organization_id = ? AND workspace_id = ? AND automation_id = ? "
                            + "AND automation_version_id = ? AND status = 2").param(org).param(workspace).param(automation).param(c.automationVersionId())
                    .query(Integer.class).optional().orElse(null);
            if (versionNumber == null) {
                problems.add(new Problem("automationVersionId", "NOT_PUBLISHED"));
            }
        }
        if (c.agentId() == null) {
            problems.add(new Problem("agentId", "REQUIRED"));
        } else if (versionNumber != null) {
            RemoteExecutionService.Candidate cand = remote.candidatesIn(j, org, workspace, c.automationVersionId()).stream()
                    .filter(x -> x.agentId().equals(c.agentId())).findFirst().orElse(null);
            if (cand == null) {
                problems.add(new Problem("agentId", "NOT_ELIGIBLE"));
            } else {
                agentName = cand.agentName();
                for (String m : cand.missing()) {
                    if (TRANSIENT.contains(m)) {
                        warnings.add(m);
                    } else {
                        problems.add(new Problem(m.startsWith("PYTHON") ? "python" : m.startsWith("REQUIREMENTS") ? "automationVersionId" : "agentId", m));
                    }
                }
                if (cand.python() != null) {
                    pythonEnvironment = cand.python().environmentId();
                    pythonVersion = cand.python().pythonVersion();
                }
                if ("MANAGED".equals(mode) && remote.managedAvailable()) {
                    managedAuthorization = ManagedEnvironmentService.currentAuthorization(j, org, automation, c.agentId(), c.automationVersionId());
                    if (managedAuthorization == null) {
                        // sem aceite vigente: o agendamento nao aceita nada aqui; a pessoa usa o fluxo do ambiente por execucao
                        problems.add(new Problem("environmentMode", cand.managedEnvironment() != null && "STALE".equals(cand.managedEnvironment().authorized())
                                ? "MANAGED_STALE" : "MANAGED_NOT_AUTHORIZED"));
                    }
                }
            }
        }
        return new Evaluation(List.copyOf(problems), List.copyOf(warnings), rule, next, mode, pythonEnvironment, pythonVersion, managedAuthorization,
                versionNumber, agentName);
    }

    private static Occurrence occurrence(Slot s, ZoneId zone) {
        return s == null ? null : new Occurrence(s.at().atOffset(ZoneOffset.UTC), s.local().toString(), zone.getId(), s.nonexistent());
    }

    // ------------------------------------------------------------------ previa

    public Preview preview(UUID org, ValidSession actor, String token, UUID automation, Config c) {
        requireEnabled();
        return actions.read(org, j -> {
            actions.requireActor(j, org, actor, token);
            UUID workspace = requireManage(j, org, actor, automation);
            Evaluation e = evaluate(j, org, workspace, automation, c, true);
            return new Preview(e.valid(), e.problems(), e.warnings(), e.rule() == null ? null : occurrence(e.next(), e.rule().zone()), e.versionNumber(),
                    e.agentName(), e.pythonVersion(), toleranceSeconds, offerMinutes);
        });
    }

    // ------------------------------------------------------------------ gestao

    public Schedule create(UUID org, ValidSession actor, String token, UUID automation, Config c) {
        requireEnabled();
        return actions.write(org, j -> {
            actions.requireActor(j, org, actor, token);
            UUID workspace = requireManage(j, org, actor, automation);
            actions.requireStepUp(j, actor);
            actions.lockOrganizationAndActor(j, org, actor.userId());
            Evaluation e = evaluate(j, org, workspace, automation, c, true);
            if (!e.valid()) {
                throw new ApiException(ApiError.SCHEDULE_INVALID, "configuracao_invalida");
            }
            boolean active = c.active() == null || c.active();
            UUID id = j.sql("""
                    INSERT INTO public.remote_schedules (organization_id, workspace_id, automation_id, name, state, pause_reason, revision_number,
                        responsible_membership_id, next_occurrence_at, created_by_membership_id)
                    VALUES (?, ?, ?, ?, ?, ?, 1, ?, ?, ?) RETURNING schedule_id
                    """).param(org).param(workspace).param(automation).param(c.name().strip()).param((short) (active ? 1 : 2))
                    .param(active ? null : (Object) (short) 1).param(actor.membershipId()).param(active ? e.next().at().atOffset(ZoneOffset.UTC) : null)
                    .param(actor.membershipId()).query(UUID.class).single();
            insertRevision(j, org, id, 1, workspace, automation, c, e, actor.membershipId());
            event(j, org, id, workspace, automation, 1, actor.membershipId(), 1, summary(c, e, active));
            LOG.info("evento=agendamento.criado agendamento={} correlacao={}", id, AccessActions.correlation());
            return view(j, org, actor.membershipId(), id);
        });
    }

    /** Edita: nova revisao. Afeta so as proximas ocorrencias; a situacao nao muda; o responsavel nao muda (D: responsabilidade). */
    public Schedule update(UUID org, ValidSession actor, String token, UUID scheduleId, Config c, Integer expectedRevision) {
        requireEnabled();
        if (expectedRevision == null) {
            throw ApiException.invalid("revisao_esperada");
        }
        return actions.write(org, j -> {
            actions.requireActor(j, org, actor, token);
            Row s = row(j, org, scheduleId);
            requireManageIn(j, org, actor, s.workspace());
            actions.requireStepUp(j, actor);
            actions.lockOrganizationAndActor(j, org, actor.userId());
            s = lock(j, org, scheduleId);
            if (s.revision() != expectedRevision) {
                throw new ApiException(ApiError.SCHEDULE_CHANGED, "revisao_mudou");
            }
            // pausado pode guardar uma "uma vez" ja passada? Nao: a configuracao salva tem de poder ser ativada depois
            Evaluation e = evaluate(j, org, s.workspace(), s.automation(), c, true);
            if (!e.valid()) {
                throw new ApiException(ApiError.SCHEDULE_INVALID, "configuracao_invalida");
            }
            int rev = s.revision() + 1;
            insertRevision(j, org, scheduleId, rev, s.workspace(), s.automation(), c, e, actor.membershipId());
            // ativo continua ativo, com a proxima ocorrencia da configuracao nova; encerrado/pausado continuam como estao
            j.sql("UPDATE public.remote_schedules SET name = ?, revision_number = ?, next_occurrence_at = CASE WHEN state = 1 THEN ? END "
                            + "WHERE organization_id = ? AND schedule_id = ?").param(c.name().strip()).param(rev).param(e.next().at().atOffset(ZoneOffset.UTC))
                    .param(org).param(scheduleId).update();
            event(j, org, scheduleId, s.workspace(), s.automation(), 2, actor.membershipId(), rev, summary(c, e, null));
            LOG.info("evento=agendamento.editado agendamento={} revisao={} correlacao={}", scheduleId, rev, AccessActions.correlation());
            return view(j, org, actor.membershipId(), scheduleId);
        });
    }

    /** Pausa: nenhuma solicitacao nova depois da confirmacao. A execucao ja solicitada NAO e cancelada (usa o fluxo existente). */
    public Schedule pause(UUID org, ValidSession actor, String token, UUID scheduleId) {
        requireEnabled();
        return actions.write(org, j -> {
            actions.requireActor(j, org, actor, token);
            Row s = row(j, org, scheduleId);
            requireManageIn(j, org, actor, s.workspace());
            actions.requireStepUp(j, actor);
            actions.lockOrganizationAndActor(j, org, actor.userId());
            s = lock(j, org, scheduleId);
            if (s.state() == 1) {
                j.sql("UPDATE public.remote_schedules SET state = 2, pause_reason = 1, pause_detail = NULL, next_occurrence_at = NULL "
                        + "WHERE organization_id = ? AND schedule_id = ?").param(org).param(scheduleId).update();
                event(j, org, scheduleId, s.workspace(), s.automation(), 3, actor.membershipId(), s.revision(), Map.of());
                LOG.info("evento=agendamento.pausado agendamento={} correlacao={}", scheduleId, AccessActions.correlation());
            } else if (s.state() != 2) {
                throw AccessActions.refuse(Failure.CONFLICT, "agendamento_nao_ativo");
            }
            return view(j, org, actor.membershipId(), scheduleId);
        });
    }

    /**
     * Reativa (pausado ou encerrado): a configuracao vigente e conferida de novo, inclusive o responsavel e as referencias do
     * Python/aceite (D7); a proxima ocorrencia e a FUTURA - nada do que passou e recuperado.
     */
    public Schedule resume(UUID org, ValidSession actor, String token, UUID scheduleId) {
        requireEnabled();
        return actions.write(org, j -> {
            actions.requireActor(j, org, actor, token);
            Row s = row(j, org, scheduleId);
            requireManageIn(j, org, actor, s.workspace());
            actions.requireStepUp(j, actor);
            actions.lockOrganizationAndActor(j, org, actor.userId());
            s = lock(j, org, scheduleId);
            if (s.state() == 1) {
                return view(j, org, actor.membershipId(), scheduleId);
            }
            if (s.state() == 4) {
                throw new ApiException(ApiError.NOT_FOUND, "agendamento");
            }
            Config c = configOf(j, org, scheduleId, s.revision(), s.name());
            Evaluation e = evaluate(j, org, s.workspace(), s.automation(), c, true);
            if (!e.valid() || !responsibleAuthorized(j, org, s.responsible(), s.workspace()) || !reviewOf(j, org, scheduleId, s.revision(), e).isEmpty()) {
                throw new ApiException(ApiError.SCHEDULE_NOT_ACTIVATABLE, "nao_pode_ser_ativado");
            }
            j.sql("UPDATE public.remote_schedules SET state = 1, pause_reason = NULL, pause_detail = NULL, next_occurrence_at = ? "
                    + "WHERE organization_id = ? AND schedule_id = ?").param(e.next().at().atOffset(ZoneOffset.UTC)).param(org).param(scheduleId).update();
            event(j, org, scheduleId, s.workspace(), s.automation(), 4, actor.membershipId(), s.revision(), Map.of("nextOccurrenceAt", e.next().at().toString()));
            LOG.info("evento=agendamento.reativado agendamento={} correlacao={}", scheduleId, AccessActions.correlation());
            return view(j, org, actor.membershipId(), scheduleId);
        });
    }

    /** Exclusao logica: nenhuma ocorrencia futura; o historico e a trilha continuam. A execucao ja solicitada nao e cancelada. */
    public void delete(UUID org, ValidSession actor, String token, UUID scheduleId) {
        requireEnabled();
        actions.write(org, j -> {
            actions.requireActor(j, org, actor, token);
            Row s = row(j, org, scheduleId);
            requireManageIn(j, org, actor, s.workspace());
            actions.requireStepUp(j, actor);
            actions.lockOrganizationAndActor(j, org, actor.userId());
            s = lock(j, org, scheduleId);
            j.sql("UPDATE public.remote_schedules SET state = 4, pause_reason = NULL, pause_detail = NULL, next_occurrence_at = NULL, deleted_at = clock_timestamp() "
                    + "WHERE organization_id = ? AND schedule_id = ?").param(org).param(scheduleId).update();
            event(j, org, scheduleId, s.workspace(), s.automation(), 5, actor.membershipId(), s.revision(), Map.of());
            LOG.info("evento=agendamento.excluido agendamento={} correlacao={}", scheduleId, AccessActions.correlation());
            return null;
        });
    }

    /** Assumir a responsabilidade: so por acao explicita, com confirmacao e trilha. Nao muda a situacao (reativar e outra acao). */
    public Schedule takeResponsibility(UUID org, ValidSession actor, String token, UUID scheduleId) {
        requireEnabled();
        return actions.write(org, j -> {
            actions.requireActor(j, org, actor, token);
            Row s = row(j, org, scheduleId);
            requireManageIn(j, org, actor, s.workspace());
            actions.requireStepUp(j, actor);
            actions.lockOrganizationAndActor(j, org, actor.userId());
            s = lock(j, org, scheduleId);
            if (!s.responsible().equals(actor.membershipId())) {
                j.sql("UPDATE public.remote_schedules SET responsible_membership_id = ? WHERE organization_id = ? AND schedule_id = ?")
                        .param(actor.membershipId()).param(org).param(scheduleId).update();
                event(j, org, scheduleId, s.workspace(), s.automation(), 6, actor.membershipId(), s.revision(),
                        Map.of("previousResponsible", s.responsible().toString()));
                LOG.info("evento=agendamento.responsabilidade_assumida agendamento={} correlacao={}", scheduleId, AccessActions.correlation());
            }
            return view(j, org, actor.membershipId(), scheduleId);
        });
    }

    // ------------------------------------------------------------------ leituras

    /** A pagina Agendamentos: as automacoes que a pessoa pode consultar, com a busca por nome e o filtro por ambiente. */
    public List<AutomationSummary> automations(UUID org, ValidSession actor, String token, String query, UUID workspaceFilter) {
        requireEnabled();
        return actions.read(org, j -> {
            actions.requireActor(j, org, actor, token);
            String q = query == null ? "" : query.strip().toLowerCase(Locale.ROOT);
            List<UUID> workspaces = access.visibleWorkspacesQuery(j, "SELECT w.workspace_id FROM public.workspaces w WHERE "
                    + WorkspaceAccess.VISIBLE_WORKSPACE_CONDITION, org, actor.membershipId(), READ).query(UUID.class).list();
            List<AutomationSummary> out = new ArrayList<>();
            for (UUID ws : workspaces) {
                if (workspaceFilter != null && !workspaceFilter.equals(ws)) {
                    continue;
                }
                boolean manage = canManage(j, org, actor.membershipId(), ws);
                boolean machine = eligibleMachine(j, org, ws);
                j.sql("""
                        SELECT a.automation_id, a.name, a.workspace_id, w.name,
                               (SELECT count(*) FROM public.remote_schedules s WHERE s.organization_id = a.organization_id AND s.automation_id = a.automation_id AND s.state = 1),
                               (SELECT count(*) FROM public.remote_schedules s WHERE s.organization_id = a.organization_id AND s.automation_id = a.automation_id AND s.state = 2),
                               n.next_occurrence_at, n.time_zone,
                               EXISTS (SELECT 1 FROM public.automation_versions v WHERE v.organization_id = a.organization_id AND v.automation_id = a.automation_id AND v.status = 2)
                          FROM public.automations a
                          JOIN public.workspaces w ON w.organization_id = a.organization_id AND w.workspace_id = a.workspace_id
                          LEFT JOIN LATERAL (SELECT s.next_occurrence_at, r.time_zone FROM public.remote_schedules s
                                               JOIN public.remote_schedule_revisions r ON r.organization_id = s.organization_id AND r.schedule_id = s.schedule_id
                                                                                      AND r.revision_number = s.revision_number
                                              WHERE s.organization_id = a.organization_id AND s.automation_id = a.automation_id AND s.state = 1
                                              ORDER BY s.next_occurrence_at LIMIT 1) n ON true
                         WHERE a.organization_id = ? AND a.workspace_id = ? AND a.status = 1 AND (? = '' OR position(? IN lower(a.name)) > 0)
                         ORDER BY lower(a.name), a.automation_id
                        """).param(org).param(ws).param(q).param(q).query(rs -> {
                    List<String> cannot = new ArrayList<>();
                    if (!rs.getBoolean(9)) {
                        cannot.add("NO_PUBLISHED_VERSION");
                    }
                    if (!machine) {
                        cannot.add("NO_ELIGIBLE_MACHINE");
                    }
                    OffsetDateTime n = rs.getObject(7, OffsetDateTime.class);
                    out.add(new AutomationSummary(rs.getObject(1, UUID.class), rs.getString(2), rs.getObject(3, UUID.class), rs.getString(4), rs.getInt(5),
                            rs.getInt(6), n == null ? null : at(n, rs.getString(8)), manage, List.copyOf(cannot)));
                });
            }
            out.sort((x, y) -> x.automationName().compareToIgnoreCase(y.automationName()));
            return List.copyOf(out);
        });
    }

    public AutomationSchedules forAutomation(UUID org, ValidSession actor, String token, UUID automation) {
        requireEnabled();
        return actions.read(org, j -> {
            actions.requireActor(j, org, actor, token);
            UUID ws = access.requireAutomation(j, org, actor.membershipId(), automation, READ);
            record Names(String automation, String workspace, boolean published) {
            }
            Names n = j.sql("""
                    SELECT a.name, w.name, EXISTS (SELECT 1 FROM public.automation_versions v WHERE v.organization_id = a.organization_id
                                                     AND v.automation_id = a.automation_id AND v.status = 2)
                      FROM public.automations a JOIN public.workspaces w ON w.organization_id = a.organization_id AND w.workspace_id = a.workspace_id
                     WHERE a.organization_id = ? AND a.automation_id = ?
                    """).param(org).param(automation).query((rs, i) -> new Names(rs.getString(1), rs.getString(2), rs.getBoolean(3))).single();
            List<String> cannot = new ArrayList<>();
            if (!n.published()) {
                cannot.add("NO_PUBLISHED_VERSION");
            }
            if (!eligibleMachine(j, org, ws)) {
                cannot.add("NO_ELIGIBLE_MACHINE");
            }
            List<UUID> ids = j.sql("SELECT schedule_id FROM public.remote_schedules WHERE organization_id = ? AND automation_id = ? AND state <> 4 "
                    + "ORDER BY created_at, schedule_id").param(org).param(automation).query(UUID.class).list();
            List<Schedule> items = new ArrayList<>();
            for (UUID id : ids) {
                items.add(view(j, org, actor.membershipId(), id));
            }
            return new AutomationSchedules(automation, n.automation(), ws, n.workspace(), canManage(j, org, actor.membershipId(), ws), List.copyOf(cannot),
                    List.copyOf(items));
        });
    }

    public Schedule get(UUID org, ValidSession actor, String token, UUID scheduleId) {
        requireEnabled();
        return actions.read(org, j -> {
            actions.requireActor(j, org, actor, token);
            Row s = row(j, org, scheduleId);
            access.requireWorkspace(j, org, actor.membershipId(), s.workspace(), READ);
            if (s.state() == 4) {
                throw new ApiException(ApiError.NOT_FOUND, "agendamento");
            }
            return view(j, org, actor.membershipId(), scheduleId);
        });
    }

    /** Historico paginado (mais recentes primeiro). {@code before}: cursor = scheduledFor da ultima linha da pagina anterior. */
    public OccurrencePage occurrences(UUID org, ValidSession actor, String token, UUID scheduleId, OffsetDateTime before, int limit) {
        requireEnabled();
        return actions.read(org, j -> {
            actions.requireActor(j, org, actor, token);
            Row s = row(j, org, scheduleId);
            access.requireWorkspace(j, org, actor.membershipId(), s.workspace(), READ);
            List<OccurrenceView> items = j.sql("""
                    SELECT o.occurrence_id, o.scheduled_for, r.time_zone, o.processed_at, o.outcome, o.reason, o.detail, o.remote_execution_id,
                           o.revision_number, v.version_number, a.name, r.environment_mode, o.responsible_membership_id
                      FROM public.remote_schedule_occurrences o
                      JOIN public.remote_schedule_revisions r ON r.organization_id = o.organization_id AND r.schedule_id = o.schedule_id
                                                             AND r.revision_number = o.revision_number
                      JOIN public.automation_versions v ON v.organization_id = r.organization_id AND v.automation_version_id = r.automation_version_id
                      JOIN public.agents a ON a.organization_id = r.organization_id AND a.agent_id = r.agent_id
                     WHERE o.organization_id = ? AND o.schedule_id = ? AND (?::timestamptz IS NULL OR o.scheduled_for < ?::timestamptz)
                     ORDER BY o.scheduled_for DESC LIMIT ?
                    """).param(org).param(scheduleId).param(before).param(before).param(limit + 1).query((rs, n) -> {
                UUID x = rs.getObject(8, UUID.class);
                ZoneId zone = ZoneId.of(rs.getString(3));
                OffsetDateTime when = rs.getObject(2, OffsetDateTime.class);
                return new OccurrenceView(rs.getObject(1, UUID.class), when, zone.getId(), when.atZoneSameInstant(zone).toLocalDateTime().toString(),
                        rs.getObject(4, OffsetDateTime.class), rs.getShort(5) == 1 ? "REQUESTED" : "NOT_STARTED", rs.getString(6), rs.getString(7),
                        x == null ? null : new ExecutionRef(x, null), rs.getInt(9), rs.getInt(10), rs.getString(11),
                        rs.getShort(12) == 2 ? "MANAGED" : "PREPARED", rs.getObject(13, UUID.class));
            }).list();
            boolean more = items.size() > limit;
            List<OccurrenceView> page = new ArrayList<>();
            for (OccurrenceView o : items.subList(0, Math.min(limit, items.size()))) {
                // o andamento da execucao: os estados que ja existem (nunca "concluida" so porque a solicitacao foi criada)
                page.add(o.execution() == null ? o : new OccurrenceView(o.occurrenceId(), o.scheduledFor(), o.timeZone(), o.localDateTime(), o.processedAt(),
                        o.outcome(), o.reason(), o.detail(), new ExecutionRef(o.execution().remoteExecutionId(),
                        RemoteExecutionService.read(j, org, o.execution().remoteExecutionId()).state()), o.revision(), o.versionNumber(), o.agentName(),
                        o.environmentMode(), o.responsibleMembershipId()));
            }
            return new OccurrencePage(List.copyOf(page), more ? page.get(page.size() - 1).scheduledFor() : null);
        });
    }

    public List<Event> events(UUID org, ValidSession actor, String token, UUID scheduleId) {
        requireEnabled();
        return actions.read(org, j -> {
            actions.requireActor(j, org, actor, token);
            Row s = row(j, org, scheduleId);
            access.requireWorkspace(j, org, actor.membershipId(), s.workspace(), READ);
            return j.sql("""
                    SELECT e.event_id, e.act, e.at, e.actor_membership_id, u.display_name, e.revision_number, e.details::text
                      FROM public.remote_schedule_events e
                      LEFT JOIN public.organization_memberships m ON m.organization_id = e.organization_id AND m.membership_id = e.actor_membership_id
                      LEFT JOIN public.users u ON u.organization_id = m.organization_id AND u.user_id = m.user_id
                     WHERE e.organization_id = ? AND e.schedule_id = ? ORDER BY e.at DESC, e.event_id LIMIT 200
                    """).param(org).param(scheduleId).query((rs, n) -> new Event(rs.getObject(1, UUID.class), ACTS.get(rs.getShort(2) - 1),
                    rs.getObject(3, OffsetDateTime.class), rs.getObject(4, UUID.class), rs.getString(5), rs.getInt(6),
                    JSON.readValue(rs.getString(7), LinkedHashMap.class))).list();
        });
    }

    static final List<String> ACTS = List.of("CREATED", "EDITED", "PAUSED", "RESUMED", "DELETED", "RESPONSIBILITY_TAKEN", "AUTO_PAUSED", "ENDED");

    // ------------------------------------------------------------------ apoio

    record Row(UUID id, UUID workspace, UUID automation, String name, short state, int revision, UUID responsible, OffsetDateTime next) {
    }

    private static final String ROW_SQL = "SELECT schedule_id, workspace_id, automation_id, name, state, revision_number, responsible_membership_id, "
            + "next_occurrence_at FROM public.remote_schedules WHERE organization_id = ? AND schedule_id = ?";

    private static Row map(java.sql.ResultSet rs) throws java.sql.SQLException {
        return new Row(rs.getObject(1, UUID.class), rs.getObject(2, UUID.class), rs.getObject(3, UUID.class), rs.getString(4), rs.getShort(5), rs.getInt(6),
                rs.getObject(7, UUID.class), rs.getObject(8, OffsetDateTime.class));
    }

    private Row row(JdbcClient j, UUID org, UUID id) {
        return j.sql(ROW_SQL).param(org).param(id).query((rs, n) -> map(rs)).optional()
                .orElseThrow(() -> new ApiException(ApiError.NOT_FOUND, "agendamento"));
    }

    static Row lock(JdbcClient j, UUID org, UUID id) {
        Row r = j.sql(ROW_SQL + " FOR UPDATE").param(org).param(id).query((rs, n) -> map(rs)).optional()
                .orElseThrow(() -> new ApiException(ApiError.NOT_FOUND, "agendamento"));
        if (r.state() == 4) {
            throw new ApiException(ApiError.NOT_FOUND, "agendamento");
        }
        return r;
    }

    private UUID requireManage(JdbcClient j, UUID org, ValidSession actor, UUID automation) {
        UUID ws = access.requireAutomation(j, org, actor.membershipId(), automation, MANAGE);
        access.requireWorkspace(j, org, actor.membershipId(), ws, EXECUTE);
        return ws;
    }

    private void requireManageIn(JdbcClient j, UUID org, ValidSession actor, UUID workspace) {
        access.requireWorkspace(j, org, actor.membershipId(), workspace, MANAGE);
        access.requireWorkspace(j, org, actor.membershipId(), workspace, EXECUTE);
    }

    private boolean canManage(JdbcClient j, UUID org, UUID membership, UUID workspace) {
        return access.hasWorkspacePermission(j, org, membership, workspace, MANAGE) && access.hasWorkspacePermission(j, org, membership, workspace, EXECUTE);
    }

    /** O responsavel continua com a autorizacao: vinculo ativo, as duas permissoes no ambiente (o banco reconfere a execucao). */
    boolean responsibleAuthorized(JdbcClient j, UUID org, UUID responsible, UUID workspace) {
        return canManage(j, org, responsible, workspace);
    }

    private static boolean eligibleMachine(JdbcClient j, UUID org, UUID workspace) {
        return j.sql("""
                SELECT EXISTS (SELECT 1 FROM public.agent_remote_enablements r
                                 JOIN public.agents a ON a.organization_id = r.organization_id AND a.agent_id = r.agent_id AND a.status = 2
                                 JOIN public.worker_agent_assignments wa ON wa.organization_id = a.organization_id AND wa.agent_id = a.agent_id AND wa.status = 1
                                 JOIN public.worker_workspace_assignments x ON x.organization_id = wa.organization_id AND x.worker_id = wa.worker_id
                                                                            AND x.workspace_id = ? AND x.status = 1
                                WHERE r.organization_id = ?)
                """).param(workspace).param(org).query(Boolean.class).single();
    }

    private void insertRevision(JdbcClient j, UUID org, UUID id, int rev, UUID workspace, UUID automation, Config c, Evaluation e, UUID by) {
        j.sql("""
                INSERT INTO public.remote_schedule_revisions (organization_id, schedule_id, revision_number, workspace_id, automation_id, recurrence, local_date,
                    weekdays, local_time, time_zone, automation_version_id, agent_id, environment_mode, python_environment_id, python_version,
                    managed_authorization_id, created_by_membership_id)
                VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?)
                """).param(org).param(id).param(rev).param(workspace).param(automation).param(e.rule().recurrence().code()).param(e.rule().date())
                .param(e.rule().recurrence() == Recurrence.WEEKLY ? (Object) (short) e.rule().weekdays() : null).param(e.rule().time())
                .param(e.rule().zone().getId()).param(c.automationVersionId()).param(c.agentId()).param((short) ("MANAGED".equals(e.mode()) ? 2 : 1))
                .param(e.pythonEnvironment()).param(e.pythonVersion()).param(e.managedAuthorization()).param(by).update();
    }

    static void event(JdbcClient j, UUID org, UUID schedule, UUID workspace, UUID automation, int act, UUID actor, int revision, Map<String, ?> details) {
        j.sql("""
                INSERT INTO public.remote_schedule_events (organization_id, schedule_id, workspace_id, automation_id, act, actor_membership_id, revision_number,
                    details, correlation_id) VALUES (?, ?, ?, ?, ?, ?, ?, ?::jsonb, ?)
                """).param(org).param(schedule).param(workspace).param(automation).param((short) act).param(actor).param(revision)
                .param(JSON.writeValueAsString(details)).param(AccessActions.correlation()).update();
    }

    /** O que ficou na trilha de criar/editar: a configuracao (sem caminhos nem segredos). */
    private static Map<String, Object> summary(Config c, Evaluation e, Boolean active) {
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("name", c.name().strip());
        m.put("recurrence", e.rule().recurrence().name());
        if (e.rule().date() != null) {
            m.put("date", e.rule().date().toString());
        }
        if (e.rule().recurrence() == Recurrence.WEEKLY) {
            m.put("weekdays", e.rule().days().stream().map(Enum::name).toList());
        }
        m.put("time", e.rule().time().toString());
        m.put("timeZone", e.rule().zone().getId());
        m.put("automationVersionId", c.automationVersionId().toString());
        m.put("agentId", c.agentId().toString());
        m.put("environmentMode", e.mode());
        m.put("pythonVersion", e.pythonVersion());
        if (active != null) {
            m.put("active", active);
        }
        return m;
    }

    /** A configuracao vigente como o formulario a enviaria (para reavaliar ao reativar). */
    static Config configOf(JdbcClient j, UUID org, UUID id, int rev, String name) {
        return j.sql("""
                SELECT recurrence, local_date, weekdays, local_time, time_zone, automation_version_id, agent_id, environment_mode
                  FROM public.remote_schedule_revisions WHERE organization_id = ? AND schedule_id = ? AND revision_number = ?
                """).param(org).param(id).param(rev).query((rs, n) -> {
            Recurrence r = Recurrence.of(rs.getShort(1));
            List<String> days = new ArrayList<>();
            if (rs.getObject(3) != null) {
                int mask = rs.getShort(3);
                for (DayOfWeek d : DayOfWeek.values()) {
                    if ((mask & ScheduleCalendar.bit(d)) != 0) {
                        days.add(d.name());
                    }
                }
            }
            return new Config(name, rs.getObject(6, UUID.class), rs.getObject(7, UUID.class), rs.getShort(8) == 2 ? "MANAGED" : "PREPARED", r.name(),
                    rs.getObject(2) == null ? null : rs.getObject(2, LocalDate.class).toString(), r == Recurrence.WEEKLY ? days : null,
                    rs.getObject(4, LocalTime.class).toString().substring(0, 5), rs.getString(5), null);
        }).single();
    }

    /** O que mudou desde que a revisao foi salva (D7): PYTHON_CHANGED, ACCEPTANCE_CHANGED. */
    static List<String> reviewOf(JdbcClient j, UUID org, UUID id, int rev, Evaluation now) {
        record Saved(String env, String python, UUID managed, short mode) {
        }
        Saved s = j.sql("SELECT python_environment_id, python_version, managed_authorization_id, environment_mode FROM public.remote_schedule_revisions "
                        + "WHERE organization_id = ? AND schedule_id = ? AND revision_number = ?").param(org).param(id).param(rev)
                .query((rs, n) -> new Saved(rs.getString(1), rs.getString(2), rs.getObject(3, UUID.class), rs.getShort(4))).single();
        List<String> out = new ArrayList<>();
        if (now.pythonEnvironment() != null && (!now.pythonEnvironment().equals(s.env()) || !now.pythonVersion().equals(s.python()))) {
            out.add("PYTHON_CHANGED");
        }
        if (s.mode() == 2 && now.managedAuthorization() != null && !now.managedAuthorization().equals(s.managed())) {
            out.add("ACCEPTANCE_CHANGED");
        }
        return List.copyOf(out);
    }

    private static Occurrence at(OffsetDateTime when, String zone) {
        ZoneId z = ZoneId.of(zone);
        return new Occurrence(when, when.atZoneSameInstant(z).toLocalDateTime().toString(), z.getId(), false);
    }

    Schedule view(JdbcClient j, UUID org, UUID viewer, UUID id) {
        record Base(Row row, String pauseReason, String pauseDetail, OffsetDateTime since, String responsibleName, OffsetDateTime created, OffsetDateTime updated) {
        }
        Base b = j.sql("""
                SELECT s.schedule_id, s.workspace_id, s.automation_id, s.name, s.state, s.revision_number, s.responsible_membership_id, s.next_occurrence_at,
                       s.pause_reason, s.pause_detail, s.responsible_since, u.display_name, s.created_at, s.updated_at
                  FROM public.remote_schedules s
                  JOIN public.organization_memberships m ON m.organization_id = s.organization_id AND m.membership_id = s.responsible_membership_id
                  JOIN public.users u ON u.organization_id = m.organization_id AND u.user_id = m.user_id
                 WHERE s.organization_id = ? AND s.schedule_id = ?
                """).param(org).param(id).query((rs, n) -> new Base(map(rs), rs.getObject(9) == null ? null : PAUSE_REASONS.get(rs.getShort(9) - 1),
                rs.getString(10), rs.getObject(11, OffsetDateTime.class), rs.getString(12), rs.getObject(13, OffsetDateTime.class),
                rs.getObject(14, OffsetDateTime.class))).single();
        Row s = b.row();
        Configuration cfg = j.sql("""
                SELECT r.revision_number, r.recurrence, r.local_date, r.weekdays, r.local_time, r.time_zone, r.automation_version_id, v.version_number,
                       r.agent_id, a.name, r.environment_mode, r.python_version, r.managed_authorization_id, r.created_at, r.created_by_membership_id, u.display_name
                  FROM public.remote_schedule_revisions r
                  JOIN public.automation_versions v ON v.organization_id = r.organization_id AND v.automation_version_id = r.automation_version_id
                  JOIN public.agents a ON a.organization_id = r.organization_id AND a.agent_id = r.agent_id
                  JOIN public.organization_memberships m ON m.organization_id = r.organization_id AND m.membership_id = r.created_by_membership_id
                  JOIN public.users u ON u.organization_id = m.organization_id AND u.user_id = m.user_id
                 WHERE r.organization_id = ? AND r.schedule_id = ? AND r.revision_number = ?
                """).param(org).param(id).param(s.revision()).query((rs, n) -> {
            Recurrence r = Recurrence.of(rs.getShort(2));
            List<String> days = new ArrayList<>();
            if (rs.getObject(4) != null) {
                for (DayOfWeek d : DayOfWeek.values()) {
                    if ((rs.getShort(4) & ScheduleCalendar.bit(d)) != 0) {
                        days.add(d.name());
                    }
                }
            }
            return new Configuration(rs.getInt(1), r.name(), rs.getObject(3) == null ? null : rs.getObject(3, LocalDate.class).toString(),
                    r == Recurrence.WEEKLY ? List.copyOf(days) : null, rs.getObject(5, LocalTime.class).toString().substring(0, 5), rs.getString(6),
                    rs.getObject(7, UUID.class), rs.getInt(8), rs.getObject(9, UUID.class), rs.getString(10), rs.getShort(11) == 2 ? "MANAGED" : "PREPARED",
                    rs.getString(12), rs.getObject(13, UUID.class), rs.getObject(14, OffsetDateTime.class), rs.getObject(15, UUID.class), rs.getString(16));
        }).single();
        boolean authorized = responsibleAuthorized(j, org, s.responsible(), s.workspace());
        // o que mudou desde o salvamento (so leitura; o disparo confere de novo na hora)
        List<String> review = new ArrayList<>();
        if (s.state() != 4) {
            String nowEnv = j.sql("SELECT environment_id || '|' || python_version FROM public.automation_python_selections "
                            + "WHERE organization_id = ? AND automation_id = ? AND agent_id = ?").param(org).param(s.automation()).param(cfg.agentId())
                    .query(String.class).optional().orElse(null);
            String saved = j.sql("SELECT python_environment_id || '|' || python_version FROM public.remote_schedule_revisions "
                    + "WHERE organization_id = ? AND schedule_id = ? AND revision_number = ?").param(org).param(id).param(s.revision()).query(String.class).single();
            if (!saved.equals(nowEnv)) {
                review.add("PYTHON_CHANGED");
            }
            if ("MANAGED".equals(cfg.environmentMode()) && remote.managedAvailable()) {
                UUID current = ManagedEnvironmentService.currentAuthorization(j, org, s.automation(), cfg.agentId(), cfg.automationVersionId());
                if (!cfg.managedAuthorizationId().equals(current)) {
                    review.add("ACCEPTANCE_CHANGED");
                }
            }
        }
        Occurrence next = s.next() == null ? null : at(s.next(), cfg.timeZone());
        if (next != null) {
            // a lacuna da mudanca de horario: o instante guardado e o do inicio da lacuna, e a ocorrencia sera pulada
            Rule rule = rule(cfg);
            Slot slot = ScheduleCalendar.next(rule, s.next().toInstant().minusSeconds(1)).orElse(null);
            if (slot != null && slot.at().equals(s.next().toInstant())) {
                next = occurrence(slot, rule.zone());
            }
        }
        return new Schedule(s.id(), s.workspace(), s.automation(), s.name(), STATES.get(s.state() - 1), b.pauseReason(), b.pauseDetail(),
                new Responsible(s.responsible(), b.responsibleName(), b.since(), authorized), cfg, next, List.copyOf(review), b.created(), b.updated(),
                canManage(j, org, viewer, s.workspace()));
    }

    static Rule rule(Configuration c) {
        int mask = 0;
        if (c.weekdays() != null) {
            for (String d : c.weekdays()) {
                mask |= ScheduleCalendar.bit(DayOfWeek.valueOf(d));
            }
        }
        Recurrence r = Recurrence.valueOf(c.recurrence());
        return new Rule(r, c.date() == null ? null : LocalDate.parse(c.date()), r == Recurrence.WEEKLY ? mask : 0, LocalTime.parse(c.time()), ZoneId.of(c.timeZone()));
    }

    static Optional<OffsetDateTime> utc(Instant i) {
        return Optional.ofNullable(i).map(x -> x.atOffset(ZoneOffset.UTC));
    }
}
