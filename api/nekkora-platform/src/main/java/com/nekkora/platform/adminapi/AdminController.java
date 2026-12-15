package com.nekkora.platform.adminapi;

import java.time.Instant;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

import jakarta.servlet.http.HttpServletRequest;

import org.springframework.http.CacheControl;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RestController;

import com.nekkora.core.web.ApiError;
import com.nekkora.core.web.ApiException;
import com.nekkora.core.web.RequestContextFilter;

/**
 * Rotas da API administrativa do Nekkora Admin (contrato {@code api/openapi/nekkora-admin-v1.yaml}). So {@code Authorization:
 * Bearer nkadm_...}; cookies da Platform sao ignorados (a cadeia {@code /api/admin/**} nao le cookie nenhum) e o token
 * administrativo nao autentica nenhuma rota da Platform. NAO existe rota de cadastro de administrador nem de permissoes: isso e
 * so o procedimento operacional. A chave {@code NEKKORA_ADMIN} (padrao desligada) fecha tudo com 404 antes daqui; cada rota
 * confere de novo (segunda barreira).
 *
 * <p>Atividade humana (D12): o aplicativo envia {@value #HUMAN_HEADER}{@code : humana} so nas chamadas que respondem a um clique
 * ou tecla. So elas renovam os 15 min de inatividade; {@link #SESSION} nunca renova.
 */
@RestController
public class AdminController {

    public static final String PREFIX = "/api/admin/v1";
    public static final String INSTANCE = PREFIX + "/instance";
    public static final String ACTIVATION = PREFIX + "/auth/activation";
    public static final String ACTIVATION_PASSWORD = PREFIX + "/auth/activation/password";
    public static final String ENROLLMENT = PREFIX + "/auth/mfa/enrollment";
    public static final String ENROLLMENT_CONFIRM = PREFIX + "/auth/mfa/enrollment/confirm";
    public static final String LOGIN = PREFIX + "/auth/login";
    public static final String MFA = PREFIX + "/auth/mfa";
    public static final String RECOVERY = PREFIX + "/auth/mfa/recovery";
    public static final String STEP_UP = PREFIX + "/auth/step-up";
    public static final String LOGOUT = PREFIX + "/auth/logout";
    public static final String ME = PREFIX + "/me";
    public static final String SESSION = PREFIX + "/session";
    public static final String PASSWORD = PREFIX + "/me/password";
    /** NEKKORA-ADMIN-002: indicadores (admin.metrics.read), busca e ficha (admin.users.read) dos usuarios da Platform. */
    public static final String METRICS_USERS = PREFIX + "/metrics/platform-users";
    public static final String USERS_SEARCH = PREFIX + "/platform-users/search";
    public static final String USER = PREFIX + "/platform-users/{id}";
    public static final String ORGANIZATIONS = PREFIX + "/platform-organizations";

    public static final String HUMAN_HEADER = "Nekkora-Admin-Interacao";
    /** Identificador de UMA abertura de ficha feita pela pessoa (auditoria sem duplicar na repeticao da mesma requisicao). */
    public static final String OPERATION_HEADER = "Nekkora-Admin-Operacao";
    public static final String USER_PASSWORD_RECOVERY = PREFIX + "/platform-users/{id}/password-recovery";
    /** ADMIN-004: concessao manual de licencas. */
    public static final String LICENSE_ORGANIZATIONS = PREFIX + "/license-organizations/search";
    public static final String LICENSE_LIST = PREFIX + "/license-organizations/{id}/licenses";
    public static final String LICENSE_GRANT = PREFIX + "/license-organizations/{id}/license-grants";
    public static final String LICENSE_GRANT_RESULT = PREFIX + "/license-grants/{operation}";
    public static final String LICENSE_END = PREFIX + "/license-organizations/{id}/licenses/{license}/end";
    public static final String LICENSE_END_RESULT = PREFIX + "/license-ends/{operation}";
    /** ADMIN-005: aprovacao de organizacao (aguardando ativacao -> ativada) e o resultado gravado (resposta perdida). */
    public static final String ORGANIZATION_APPROVAL = PREFIX + "/platform-organizations/{id}/approval";
    public static final String ORGANIZATION_APPROVAL_RESULT = PREFIX + "/organization-approvals/{operation}";

    /** Justificativa (10 a 500). O chamado e sempre gerado pela API; a capacidade vem da configuracao (D1), nunca do pedido. */
    public record OrganizationApprovalRequest(String reason) {
    }

    /** Quantidade (1 a 20), validade em meses (1 a 12) e justificativa (10 a 500). O chamado e sempre gerado pela API. */
    public record LicenseGrantRequest(Integer quantity, Integer months, String reason) {
    }

    /** Justificativa do encerramento (10 a 500). O chamado e sempre gerado pela API. */
    public record LicenseEndRequest(String reason) {
    }

    /** Busca de organizacoes para a concessao: o termo vai no corpo (nunca na URL). */
    public record LicenseSearchRequest(String query) {
    }

    public record PasswordRecoveryRequest(String ticket, String reason) {
    }

    public record ActivationRequest(String email, String activationCode) {
    }

    public record PasswordRequest(String password) {
    }

    public record CodeRequest(String code) {
    }

    public record RecoveryRequest(String recoveryCode) {
    }

    public record LoginRequest(String email, String password) {
    }

    public record ChangePasswordRequest(String currentPassword, String newPassword) {
    }

    /** Busca por POST: o termo vai no corpo, nunca na URL (que costuma ir para logs de proxy e balanceador). */
    public record SearchRequest(String query, Integer page, Integer pageSize, String status, String organizationId, String membershipStatus) {
    }

    private final AdminAuthService service;
    private final AdminUsersService users;
    private final AdminRecoveryService recoveries;
    private final AdminLicensesService licenses;
    private final AdminOrganizationsService organizations;

    public AdminController(AdminAuthService service, AdminUsersService users, AdminRecoveryService recoveries, AdminLicensesService licenses,
                           AdminOrganizationsService organizations) {
        this.service = service;
        this.users = users;
        this.recoveries = recoveries;
        this.licenses = licenses;
        this.organizations = organizations;
    }

    private void open() {
        if (!service.settings().enabled()) {
            throw new ApiException(ApiError.NOT_FOUND, "admin_desligado", null);
        }
    }

    /** Ambiente e instancia que esta API declara: o aplicativo confere com o ambiente escolhido antes de pedir credenciais. */
    @GetMapping(INSTANCE)
    public ResponseEntity<Map<String, Object>> instance() {
        open();
        Map<String, Object> r = new LinkedHashMap<>();
        r.put("service", "nekkora-admin-api");
        r.put("contract", "nekkora-admin/1");
        r.put("environment", service.settings().environment());
        r.put("instance", AdminTokens.instanceTag(service.instance()));
        return noStore(r);
    }

    @PostMapping(ACTIVATION)
    public ResponseEntity<Map<String, Object>> activation(@RequestBody(required = false) ActivationRequest b, HttpServletRequest req) {
        open();
        AdminAuthService.Issued i = service.activationBegin(b == null ? null : b.email(), b == null ? null : b.activationCode(), ip(req));
        return noStore(issued(i));
    }

    @PostMapping(ACTIVATION_PASSWORD)
    public ResponseEntity<Void> activationPassword(@RequestBody(required = false) PasswordRequest b, HttpServletRequest req) {
        open();
        service.activationPassword(bearer(req), b == null || b.password() == null ? null : b.password().toCharArray());
        return ResponseEntity.noContent().cacheControl(CacheControl.noStore()).build();
    }

    @PostMapping(ENROLLMENT)
    public ResponseEntity<Map<String, Object>> enrollment(HttpServletRequest req) {
        open();
        AdminAuthService.Enrollment e = service.enrollmentStart(bearer(req));
        Map<String, Object> r = new LinkedHashMap<>();
        r.put("otpauthUri", e.otpauthUri());
        r.put("secret", e.secret());
        return noStore(r);
    }

    /** Fator confirmado: os codigos de recuperacao, mostrados UMA vez. A sessao termina; o acesso exige login. */
    @PostMapping(ENROLLMENT_CONFIRM)
    public ResponseEntity<Map<String, Object>> enrollmentConfirm(@RequestBody(required = false) CodeRequest b, HttpServletRequest req) {
        open();
        List<String> codes = service.enrollmentConfirm(bearer(req), b == null ? null : b.code(), ip(req));
        Map<String, Object> r = new LinkedHashMap<>();
        r.put("recoveryCodes", codes);
        r.put("next", "login");
        return noStore(r);
    }

    @PostMapping(LOGIN)
    public ResponseEntity<Map<String, Object>> login(@RequestBody(required = false) LoginRequest b, HttpServletRequest req) {
        open();
        AdminAuthService.Issued i = service.login(b == null ? null : b.email(), b == null || b.password() == null ? null : b.password().toCharArray(),
                ip(req));
        Map<String, Object> r = issued(i);
        r.put("next", "mfa");
        return noStore(r);
    }

    @PostMapping(MFA)
    public ResponseEntity<Map<String, Object>> mfa(@RequestBody(required = false) CodeRequest b, HttpServletRequest req) {
        open();
        return noStore(issued(service.mfa(bearer(req), b == null ? null : b.code(), ip(req))));
    }

    /** Codigo de recuperacao (D5): sessao RESTRITA, que so cadastra outro fator. */
    @PostMapping(RECOVERY)
    public ResponseEntity<Map<String, Object>> recovery(@RequestBody(required = false) RecoveryRequest b, HttpServletRequest req) {
        open();
        Map<String, Object> r = issued(service.recoveryCode(bearer(req), b == null ? null : b.recoveryCode(), ip(req)));
        r.put("next", "mfa_enrollment");
        return noStore(r);
    }

    @PostMapping(STEP_UP)
    public ResponseEntity<Map<String, Object>> stepUp(@RequestBody(required = false) CodeRequest b, HttpServletRequest req) {
        open();
        Instant until = service.stepUp(bearer(req), b == null ? null : b.code(), ip(req));
        return noStore(Map.of("stepUpUntil", until.toString()));
    }

    @PostMapping(LOGOUT)
    public ResponseEntity<Void> logout(HttpServletRequest req) {
        open();
        service.logout(bearerOrNull(req));
        return ResponseEntity.noContent().cacheControl(CacheControl.noStore()).build();
    }

    @GetMapping(ME)
    public ResponseEntity<Map<String, Object>> me(HttpServletRequest req) {
        open();
        AdminRepository.Current c = service.requireFull(bearer(req), human(req), ME);
        Map<String, Object> r = new LinkedHashMap<>();
        r.put("admin", Map.of("id", c.adminId().toString(), "email", c.email(), "displayName", c.displayName()));
        r.put("environment", service.settings().environment());
        r.put("instance", AdminTokens.instanceTag(service.instance()));
        r.put("permissions", c.permissions());
        r.put("session", sessionTimes(c));
        return noStore(r);
    }

    /** Prazos da sessao, para o aplicativo avisar antes do fim. Consulta AUTOMATICA: nunca renova a atividade. */
    @GetMapping(SESSION)
    public ResponseEntity<Map<String, Object>> session(HttpServletRequest req) {
        open();
        return noStore(sessionTimes(service.requireFull(bearer(req), false, SESSION)));
    }

    @PostMapping(PASSWORD)
    public ResponseEntity<Void> changePassword(@RequestBody(required = false) ChangePasswordRequest b, HttpServletRequest req) {
        open();
        service.changePassword(bearer(req), b == null || b.currentPassword() == null ? null : b.currentPassword().toCharArray(),
                b == null || b.newPassword() == null ? null : b.newPassword().toCharArray(), ip(req));
        return ResponseEntity.noContent().cacheControl(CacheControl.noStore()).build();
    }

    // ------------------------------------------------------------------ usuarios da Platform (ADMIN-002)

    /** Totais calculados no banco. Consulta AUTOMATICA (sem o cabecalho humano) nao renova a atividade. */
    @GetMapping(METRICS_USERS)
    public ResponseEntity<Map<String, Object>> metricsUsers(HttpServletRequest req) {
        open();
        return noStore(users.metrics(bearer(req), human(req), METRICS_USERS));
    }

    @PostMapping(USERS_SEARCH)
    public ResponseEntity<Map<String, Object>> searchUsers(@RequestBody(required = false) SearchRequest b, HttpServletRequest req) {
        open();
        return noStore(users.search(bearer(req), human(req), USERS_SEARCH, b == null ? null : b.query(), b == null ? null : b.page(),
                b == null ? null : b.pageSize(), b == null ? null : b.status(), b == null ? null : b.organizationId(),
                b == null ? null : b.membershipStatus()));
    }

    /** Organizacoes para o filtro da busca de usuarios (admin.users.read). */
    @GetMapping(ORGANIZATIONS)
    public ResponseEntity<Map<String, Object>> organizations(HttpServletRequest req) {
        open();
        return noStore(users.organizations(bearer(req), human(req), ORGANIZATIONS));
    }

    @GetMapping(USER)
    public ResponseEntity<Map<String, Object>> user(@PathVariable("id") String id, HttpServletRequest req) {
        open();
        return noStore(users.detail(bearer(req), human(req), USER, id, req.getHeader(OPERATION_HEADER)));
    }

    /**
     * Recuperacao de senha iniciada pelo suporte (ADMIN-003): admin.access.password, confirmacao recente, chamado e justificativa;
     * o link vai so ao e-mail verificado da pessoa. Cabecalho de operacao obrigatorio (repetir nao reenvia).
     */
    @PostMapping(USER_PASSWORD_RECOVERY)
    public ResponseEntity<Map<String, Object>> passwordRecovery(@PathVariable("id") String id, @RequestBody(required = false) PasswordRecoveryRequest b,
                                                                HttpServletRequest req) {
        open();
        return noStore(recoveries.startPasswordRecovery(bearer(req), USER_PASSWORD_RECOVERY, id, req.getHeader(OPERATION_HEADER),
                b == null ? null : b.ticket(), b == null ? null : b.reason()));
    }

    // ------------------------------------------------------------------ licencas (ADMIN-004)

    /** Organizacoes para a concessao (admin.licenses.read): parte do nome ou identificador exato, ate 50. Termo no corpo. */
    @PostMapping(LICENSE_ORGANIZATIONS)
    public ResponseEntity<Map<String, Object>> licenseOrganizations(@RequestBody(required = false) LicenseSearchRequest b, HttpServletRequest req) {
        open();
        return noStore(licenses.organizations(bearer(req), human(req), LICENSE_ORGANIZATIONS, b == null ? null : b.query()));
    }

    /** Licencas da organizacao (admin.licenses.read). */
    @GetMapping(LICENSE_LIST)
    public ResponseEntity<Map<String, Object>> licenseList(@PathVariable("id") String id, HttpServletRequest req) {
        open();
        return noStore(licenses.licenses(bearer(req), human(req), LICENSE_LIST, id));
    }

    /**
     * Concessao manual (admin.licenses.read + admin.licenses.write, confirmacao recente, justificativa; chamado gerado). Cabecalho de
     * operacao obrigatorio: repetir a mesma operacao nao concede de novo.
     */
    @PostMapping(LICENSE_GRANT)
    public ResponseEntity<Map<String, Object>> licenseGrant(@PathVariable("id") String id, @RequestBody(required = false) LicenseGrantRequest b,
                                                            HttpServletRequest req) {
        open();
        return noStore(licenses.grant(bearer(req), LICENSE_GRANT, id, req.getHeader(OPERATION_HEADER), b == null ? null : b.quantity(),
                b == null ? null : b.months(), b == null ? null : b.reason()));
    }

    /** Resultado de uma concessao do proprio administrador (resposta perdida); nao concede nada. */
    @GetMapping(LICENSE_GRANT_RESULT)
    public ResponseEntity<Map<String, Object>> licenseGrantResult(@PathVariable("operation") String operation, HttpServletRequest req) {
        open();
        return noStore(licenses.grantResult(bearer(req), human(req), LICENSE_GRANT_RESULT, operation));
    }

    /**
     * Encerramento de UMA licenca (admin.licenses.read + admin.licenses.write, confirmacao recente, justificativa; chamado gerado). Nada e
     * apagado. Cabecalho de operacao obrigatorio: repetir a mesma operacao nao encerra de novo.
     */
    @PostMapping(LICENSE_END)
    public ResponseEntity<Map<String, Object>> licenseEnd(@PathVariable("id") String id, @PathVariable("license") String license,
                                                          @RequestBody(required = false) LicenseEndRequest b, HttpServletRequest req) {
        open();
        return noStore(licenses.end(bearer(req), LICENSE_END, id, license, req.getHeader(OPERATION_HEADER), b == null ? null : b.reason()));
    }

    /** Resultado de um encerramento do proprio administrador (resposta perdida); nao encerra nada. */
    @GetMapping(LICENSE_END_RESULT)
    public ResponseEntity<Map<String, Object>> licenseEndResult(@PathVariable("operation") String operation, HttpServletRequest req) {
        open();
        return noStore(licenses.endResult(bearer(req), human(req), LICENSE_END_RESULT, operation));
    }

    // ------------------------------------------------------------------ aprovacao de organizacoes (ADMIN-005)

    /**
     * Aprovacao de organizacao (admin.organizations.approve, confirmacao recente, justificativa; chamado gerado). Mesma transicao da
     * 022, com a capacidade da configuracao; nao concede licenca nem muda papeis, automacoes, situacao ou bloqueio. Cabecalho de
     * operacao obrigatorio: repetir a mesma operacao nao aprova de novo.
     */
    @PostMapping(ORGANIZATION_APPROVAL)
    public ResponseEntity<Map<String, Object>> organizationApproval(@PathVariable("id") String id,
                                                                    @RequestBody(required = false) OrganizationApprovalRequest b, HttpServletRequest req) {
        open();
        return noStore(organizations.approve(bearer(req), ORGANIZATION_APPROVAL, id, req.getHeader(OPERATION_HEADER), b == null ? null : b.reason()));
    }

    /** Resultado de uma aprovacao do proprio administrador (resposta perdida); nao aprova nada. */
    @GetMapping(ORGANIZATION_APPROVAL_RESULT)
    public ResponseEntity<Map<String, Object>> organizationApprovalResult(@PathVariable("operation") String operation, HttpServletRequest req) {
        open();
        return noStore(organizations.approvalResult(bearer(req), human(req), ORGANIZATION_APPROVAL_RESULT, operation));
    }

    // ------------------------------------------------------------------

    private static Map<String, Object> sessionTimes(AdminRepository.Current c) {
        Map<String, Object> s = new LinkedHashMap<>();
        s.put("createdAt", c.createdAt().toString());
        s.put("expiresAt", c.expiresAt().toString());
        s.put("idleExpiresAt", c.idleExpiresAt().toString());
        s.put("stepUpUntil", c.stepUpUntil() == null || !Instant.now().isBefore(c.stepUpUntil()) ? null : c.stepUpUntil().toString());
        return s;
    }

    private static Map<String, Object> issued(AdminAuthService.Issued i) {
        Map<String, Object> r = new LinkedHashMap<>();
        r.put("token", i.token());
        r.put("tokenType", "Bearer");
        r.put("expiresIn", i.expiresInSeconds());
        return r;
    }

    static boolean human(HttpServletRequest req) {
        return "humana".equals(req.getHeader(HUMAN_HEADER));
    }

    static String bearerOrNull(HttpServletRequest req) {
        String a = req.getHeader("Authorization");
        // um unico cabecalho Authorization, no esquema Bearer; dois cabecalhos (ambiguidade) = sem token
        if (a == null || !a.startsWith("Bearer ") || countHeaders(req) != 1) {
            return null;
        }
        return a.substring(7).trim();
    }

    private static int countHeaders(HttpServletRequest req) {
        int n = 0;
        for (var e = req.getHeaders("Authorization"); e.hasMoreElements(); e.nextElement()) {
            n++;
        }
        return n;
    }

    private static String bearer(HttpServletRequest req) {
        String t = bearerOrNull(req);
        if (t == null) {
            throw new ApiException(ApiError.ADMIN_SESSION_ENDED, "admin_sem_token", null);
        }
        return t;
    }

    private static String ip(HttpServletRequest req) {
        return RequestContextFilter.ip(req);
    }

    private static <T> ResponseEntity<T> noStore(T body) {
        return ResponseEntity.ok().cacheControl(CacheControl.noStore()).header("Pragma", "no-cache").body(body);
    }
}
