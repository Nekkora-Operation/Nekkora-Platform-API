package com.nekkora.platform.web;

import java.util.List;
import java.util.Map;
import java.util.UUID;

import org.springframework.http.CacheControl;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.DeleteMapping;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.PutMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

import com.nekkora.core.web.ApiException;
import com.nekkora.platform.admin.ScheduleService;
import com.nekkora.platform.paging.Paging;

import jakarta.servlet.http.HttpServletRequest;

/**
 * AGENDAMENTO-001 - Agendamentos, lado das pessoas. Sessao da organizacao + CSRF nas escritas (filtros comuns). Ler exige
 * automation_schedule.read; previa e gestao exigem automation_schedule.manage e automation.execute no ambiente; os seis atos de
 * gestao exigem a confirmacao de identidade. Chave desligada: 404 schedules_unavailable.
 */
@RestController
public class ScheduleController {

    /** O formulario. {@code active}: so na criacao; {@code expectedRevision}: so na edicao. */
    public record ScheduleBody(String name, String automationVersionId, String agentId, String environmentMode, String recurrence, String date,
                               List<String> weekdays, String time, String timeZone, Boolean active, Integer expectedRevision) {
        ScheduleService.Config config() {
            return new ScheduleService.Config(name, uuid(automationVersionId), uuid(agentId), environmentMode, recurrence, date, weekdays, time, timeZone,
                    active);
        }
    }

    private final ScheduleService service;

    public ScheduleController(ScheduleService service) {
        this.service = service;
    }

    @GetMapping("/api/v1/o/{org}/schedules/automations")
    public ResponseEntity<Map<String, List<ScheduleService.AutomationSummary>>> automations(@PathVariable UUID org, @RequestParam(required = false) String q,
            @RequestParam(required = false) UUID workspaceId, HttpServletRequest req) {
        if (q != null && q.length() > 100) {
            throw ApiException.invalid("busca");
        }
        return ResponseEntity.ok().cacheControl(CacheControl.noStore())
                .body(Map.of("items", service.automations(org, SessionFilter.principal(req), SessionFilter.token(req), q, workspaceId)));
    }

    @GetMapping("/api/v1/o/{org}/automations/{automation}/schedules")
    public ResponseEntity<ScheduleService.AutomationSchedules> forAutomation(@PathVariable UUID org, @PathVariable UUID automation, HttpServletRequest req) {
        return ResponseEntity.ok().cacheControl(CacheControl.noStore())
                .body(service.forAutomation(org, SessionFilter.principal(req), SessionFilter.token(req), automation));
    }

    /** Valida e calcula a proxima ocorrencia, sem gravar nada (a API e a autoridade do calculo). */
    @PostMapping("/api/v1/o/{org}/automations/{automation}/schedules/preview")
    public ResponseEntity<ScheduleService.Preview> preview(@PathVariable UUID org, @PathVariable UUID automation,
                                                           @RequestBody(required = false) ScheduleBody body, HttpServletRequest req) {
        return ResponseEntity.ok().cacheControl(CacheControl.noStore())
                .body(service.preview(org, SessionFilter.principal(req), SessionFilter.token(req), automation, body == null ? null : body.config()));
    }

    @PostMapping("/api/v1/o/{org}/automations/{automation}/schedules")
    public ResponseEntity<ScheduleService.Schedule> create(@PathVariable UUID org, @PathVariable UUID automation,
                                                           @RequestBody(required = false) ScheduleBody body, HttpServletRequest req) {
        if (body == null) {
            throw ApiException.invalid("corpo");
        }
        return ResponseEntity.status(HttpStatus.CREATED).cacheControl(CacheControl.noStore())
                .body(service.create(org, SessionFilter.principal(req), SessionFilter.token(req), automation, body.config()));
    }

    @GetMapping("/api/v1/o/{org}/schedules/{schedule}")
    public ResponseEntity<ScheduleService.Schedule> get(@PathVariable UUID org, @PathVariable UUID schedule, HttpServletRequest req) {
        return ResponseEntity.ok().cacheControl(CacheControl.noStore()).body(service.get(org, SessionFilter.principal(req), SessionFilter.token(req), schedule));
    }

    @PutMapping("/api/v1/o/{org}/schedules/{schedule}")
    public ResponseEntity<ScheduleService.Schedule> update(@PathVariable UUID org, @PathVariable UUID schedule,
                                                           @RequestBody(required = false) ScheduleBody body, HttpServletRequest req) {
        if (body == null) {
            throw ApiException.invalid("corpo");
        }
        return ResponseEntity.ok().cacheControl(CacheControl.noStore()).body(service.update(org, SessionFilter.principal(req), SessionFilter.token(req),
                schedule, body.config(), body.expectedRevision()));
    }

    @PostMapping("/api/v1/o/{org}/schedules/{schedule}/pause")
    public ResponseEntity<ScheduleService.Schedule> pause(@PathVariable UUID org, @PathVariable UUID schedule, HttpServletRequest req) {
        return ResponseEntity.ok().cacheControl(CacheControl.noStore()).body(service.pause(org, SessionFilter.principal(req), SessionFilter.token(req), schedule));
    }

    @PostMapping("/api/v1/o/{org}/schedules/{schedule}/resume")
    public ResponseEntity<ScheduleService.Schedule> resume(@PathVariable UUID org, @PathVariable UUID schedule, HttpServletRequest req) {
        return ResponseEntity.ok().cacheControl(CacheControl.noStore()).body(service.resume(org, SessionFilter.principal(req), SessionFilter.token(req), schedule));
    }

    @PostMapping("/api/v1/o/{org}/schedules/{schedule}/take-responsibility")
    public ResponseEntity<ScheduleService.Schedule> takeResponsibility(@PathVariable UUID org, @PathVariable UUID schedule, HttpServletRequest req) {
        return ResponseEntity.ok().cacheControl(CacheControl.noStore())
                .body(service.takeResponsibility(org, SessionFilter.principal(req), SessionFilter.token(req), schedule));
    }

    @DeleteMapping("/api/v1/o/{org}/schedules/{schedule}")
    public ResponseEntity<Void> delete(@PathVariable UUID org, @PathVariable UUID schedule, HttpServletRequest req) {
        service.delete(org, SessionFilter.principal(req), SessionFilter.token(req), schedule);
        return ResponseEntity.noContent().build();
    }

    @GetMapping("/api/v1/o/{org}/schedules/{schedule}/occurrences")
    public ResponseEntity<ScheduleService.OccurrencePage> occurrences(@PathVariable UUID org, @PathVariable UUID schedule,
            @RequestParam(required = false) String before, @RequestParam(required = false) Integer limit, HttpServletRequest req) {
        java.time.OffsetDateTime b = null;
        if (before != null) {
            try {
                b = java.time.OffsetDateTime.parse(before);
            } catch (java.time.format.DateTimeParseException e) {
                throw ApiException.invalid("cursor");
            }
        }
        return ResponseEntity.ok().cacheControl(CacheControl.noStore())
                .body(service.occurrences(org, SessionFilter.principal(req), SessionFilter.token(req), schedule, b, Paging.limit(limit)));
    }

    @GetMapping("/api/v1/o/{org}/schedules/{schedule}/events")
    public ResponseEntity<Map<String, List<ScheduleService.Event>>> events(@PathVariable UUID org, @PathVariable UUID schedule, HttpServletRequest req) {
        return ResponseEntity.ok().cacheControl(CacheControl.noStore())
                .body(Map.of("items", service.events(org, SessionFilter.principal(req), SessionFilter.token(req), schedule)));
    }

    private static UUID uuid(String s) {
        if (s == null) {
            return null;
        }
        try {
            return UUID.fromString(s);
        } catch (IllegalArgumentException e) {
            throw ApiException.invalid("identificador");
        }
    }
}
