package com.nekkora.platform.web;

import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;

import jakarta.servlet.http.HttpServletRequest;

import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RestController;

import com.nekkora.core.db.OrgTransactions;
import com.nekkora.core.db.OrgTransactions.Mode;
import com.nekkora.core.web.ApiException;
import com.nekkora.platform.admin.AdminService;
import com.nekkora.platform.admin.GrantAdminService;
import com.nekkora.platform.identity.IdentityOrgRepository;
import com.nekkora.platform.session.ValidSession;

/** {@code /me} e rotas internas do primeiro corte (contrato 8.7, §5.3). */
@RestController
public class AccountController {

    private final OrgTransactions tx;
    private final AdminService admin;
    private final GrantAdminService grants;
    private final boolean remoteExecution;
    private final boolean managedEnvironment;
    private final boolean schedules;
    private final boolean catalog;

    public AccountController(OrgTransactions tx, AdminService admin, GrantAdminService grants,
                             @org.springframework.beans.factory.annotation.Value("${nekkora.remote-execution.enabled:false}") boolean remoteExecution,
                             @org.springframework.beans.factory.annotation.Value("${nekkora.managed-environment.enabled:false}") boolean managedEnvironment,
                             @org.springframework.beans.factory.annotation.Value("${nekkora.schedules.enabled:false}") boolean schedules,
                             @org.springframework.beans.factory.annotation.Value("${nekkora.catalog.enabled:false}") boolean catalog) {
        this.tx = tx;
        this.admin = admin;
        this.grants = grants;
        this.remoteExecution = remoteExecution;
        this.managedEnvironment = remoteExecution && managedEnvironment;
        this.schedules = remoteExecution && schedules;
        this.catalog = catalog;
    }

    /**
     * Allowlist: tipo de conta, nome, e-mail, organizacao e o estado de ativacao dela (022: AGUARDANDO_ATIVACAO | ATIVADA, so
     * indicacao; independente da situacao administrativa).
     */
    @GetMapping("/api/v1/o/{org}/me")
    public Map<String, Object> me(@PathVariable UUID org, HttpServletRequest req) {
        ValidSession s = SessionFilter.principal(req);
        return tx.inOrganization(org, Mode.READ_ONLY, j -> {
            Map<String, Object> conta = j.sql("SELECT display_name, email FROM public.users WHERE user_id = ?")
                    .param(s.userId())
                    .query((rs, n) -> Map.<String, Object>of("accountType", s.isInternal() ? "internal" : "external",
                            "displayName", rs.getString("display_name"), "email", rs.getString("email"), "organizationId", org.toString()))
                    .optional().orElseThrow(() -> ApiException.unauthenticated("conta"));
            Map<String, Object> r = new LinkedHashMap<>(conta);
            r.put("organizationActivationState", IdentityOrgRepository.activationStates(j, List.of(org))
                    .getOrDefault(org, IdentityOrgRepository.AGUARDANDO_ATIVACAO));
            // PLATFORM-LICENCIAMENTO-001: no modelo por licenca a capacidade nao depende da ativacao; a tela escolhe o texto por ele
            r.put("organizationLicenseModel", IdentityOrgRepository.licenseModel(j, org));
            // 029: como esta sessao prova a pessoa nas acoes sensiveis (totp | password)
            r.put("stepUpMethod", s.stepUpMethod());
            // RELEASE-2.2: se esta Platform aceita execucao remota (chave nekkora.remote-execution.enabled). So indicacao para a tela
            // nao oferecer o que a API recusaria; quem decide continua sendo cada rota (409 remote_execution_unavailable)
            r.put("remoteExecutionAvailable", remoteExecution);
            // AMBIENTE-PYTHON-001: o ambiente por execucao (NEKKORA_AMBIENTE_GERENCIADO, so com a execucao remota). So indicacao
            r.put("managedEnvironmentAvailable", managedEnvironment);
            // AGENDAMENTO-001: os Agendamentos (NEKKORA_AGENDAMENTOS, so com a execucao remota). So indicacao; cada rota decide (404)
            r.put("schedulesAvailable", schedules);
            // CATALOGO-SALDO-001 (E1): Catalogo e demandas (NEKKORA_CATALOGO). So indicacao; cada rota decide (404 catalog_unavailable)
            r.put("catalogAvailable", catalog);
            // 075 (LICENCIAMENTO-002): organizacao bloqueada pela Nekkora (so o estado; motivo e autor ficam com o suporte)
            r.put("organizationHeldByNekkora", com.nekkora.core.license.OrganizationHold.held(j, org));
            return r;
        });
    }

    @PostMapping("/api/v1/o/{org}/users/{user}/suspend")
    public ResponseEntity<Void> suspend(@PathVariable UUID org, @PathVariable UUID user, HttpServletRequest req) {
        admin.suspend(org, SessionFilter.principal(req), SessionFilter.token(req), user);
        return ResponseEntity.noContent().build();
    }

    @PostMapping("/api/v1/o/{org}/users/{user}/reactivate")
    public ResponseEntity<Void> reactivate(@PathVariable UUID org, @PathVariable UUID user, HttpServletRequest req) {
        admin.reactivate(org, SessionFilter.principal(req), SessionFilter.token(req), user);
        return ResponseEntity.noContent().build();
    }

    /** Corpo do reset administrativo: motivo codificado obrigatorio (016, D5). */
    public record MfaReset(String reason) {
    }

    @PostMapping("/api/v1/o/{org}/users/{user}/mfa/reset")
    public ResponseEntity<Void> resetMfa(@PathVariable UUID org, @PathVariable UUID user, @RequestBody(required = false) MfaReset body,
                                         HttpServletRequest req) {
        AdminService.ResetReason reason = AdminService.ResetReason.parse(body == null ? null : body.reason())
                .orElseThrow(() -> ApiException.invalid("reason"));
        admin.resetMfa(org, SessionFilter.principal(req), SessionFilter.token(req), user, reason);
        return ResponseEntity.noContent().build();
    }

    @PostMapping("/api/v1/o/{org}/client-grants/{grant}/revoke")
    public ResponseEntity<Void> revokeGrant(@PathVariable UUID org, @PathVariable UUID grant, HttpServletRequest req) {
        grants.revoke(org, SessionFilter.principal(req), SessionFilter.token(req), grant);
        return ResponseEntity.noContent().build();
    }
}
