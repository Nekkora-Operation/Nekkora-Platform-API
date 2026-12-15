package com.nekkora.platform.adminapi;

import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import com.nekkora.core.web.ApiError;
import com.nekkora.core.web.ApiException;

import tools.jackson.databind.JsonNode;

/**
 * Aprovacao MANUAL de organizacoes pelo Nekkora Admin (NEKKORA-ADMIN-005, migration 087; decisoes D1-D4 de 14/12).
 *
 * <p>Aprovar e a transicao que a Platform ja tem (022): a organizacao do modelo anterior sai de "aguardando ativacao" para "ativada",
 * com a capacidade de execucao da configuracao {@code organization_approval_capacity} (D1) e a autoria registrada na propria
 * aprovacao (D2), tudo numa transacao do banco. Nao concede licenca, nao muda papeis nem vinculos, nao ativa automacoes, nao muda a
 * situacao administrativa, o bloqueio nem o modelo da organizacao, e nao manda mensagem a ninguem. Recusa organizacao suspensa,
 * encerrada, bloqueada pela Nekkora (D3), do modelo por licenca (D4) ou ja aprovada.
 *
 * <p>Exige a permissao propria {@code admin.organizations.approve}, confirmacao recente (5 min) e justificativa; o chamado SUP-&lt;n&gt;
 * e sempre gerado pelo banco, so quando a aprovacao e gravada. Chave PROPRIA ({@code NEKKORA_ADMIN_APROVACAO_ORGANIZACOES}),
 * desligada por padrao.
 *
 * <p><b>Idempotencia e concorrencia:</b> a operacao (cabecalho {@code Nekkora-Admin-Operacao}) identifica o pedido. Repetir a mesma
 * operacao com os mesmos dados devolve o resultado gravado ({@code already_approved}); com outros dados, 409
 * {@code admin_organization_approval_operation_conflict}. Duas aprovacoes da mesma organizacao ao mesmo tempo: a segunda espera a trava
 * da organizacao e recebe 409 {@code admin_organization_already_approved}, sem efeito. Uma resposta perdida e recuperada por
 * {@link #approvalResult}, sem aprovar nada. Nunca registra em log o chamado nem a justificativa.
 */
public final class AdminOrganizationsService {

    private static final Logger LOG = LoggerFactory.getLogger(AdminOrganizationsService.class);
    public static final String APPROVE = "admin.organizations.approve";
    static final int MIN_REASON = 10;
    static final int MAX_REASON = 500;

    private final AdminAuthService auth;
    private final AdminUsersRepository repo;
    private final boolean enabled;

    public AdminOrganizationsService(AdminAuthService auth, AdminUsersRepository repo, boolean enabled) {
        this.auth = auth;
        this.repo = repo;
        this.enabled = enabled;
    }

    /** A aprovacao. Sempre gesto humano (renova a atividade). */
    public Map<String, Object> approve(String token, String route, String id, String operation, String reason) {
        AdminRepository.Current c = auth.requireFull(token, true, route);
        auth.requirePermission(token, c, APPROVE, route);
        requireEnabled();
        UUID org = uuid(id, "admin_organizacao_identificador");
        UUID op = uuid(operation, "admin_operacao_identificador");
        String r = reason == null ? "" : reason.strip();
        if (r.length() < MIN_REASON || r.length() > MAX_REASON
                || r.chars().anyMatch(ch -> Character.isISOControl(ch) && ch != '\n' && ch != '\r' && ch != '\t')) {
            throw ApiException.invalid("admin_aprovacao_parametros");
        }
        JsonNode n;
        try {
            n = guarded(token, c, route, () -> repo.organizationApprove(auth.sessionHashOf(token), env(), org, op, r)
                    .orElseThrow(AdminOrganizationsService::ended));
        } catch (RuntimeException e) {
            if ("55000".equals(AdminUsersRepository.sqlStateOf(e))) {
                // a organizacao deixou de ser elegivel sob a trava (nao deveria acontecer: a conferencia ja e feita travada); nada gravado
                LOG.info("evento=admin.organizacao_aprovacao_recusada admin={} organizacao={} motivo=mudou_durante", c.adminId(), org);
                throw new ApiException(ApiError.CONFLICT, "admin_aprovacao_organizacao_mudou", null);
            }
            throw e;
        }
        if (n.has("confirmacao")) {
            throw new ApiException(ApiError.STEP_UP_REQUIRED, "admin_confirmacao_recente", null);
        }
        if (n.has("conflito")) {
            LOG.info("evento=admin.organizacao_aprovacao_recusada admin={} organizacao={} motivo=operacao_com_outros_dados operacao={}",
                    c.adminId(), org, op);
            throw new ApiException(ApiError.ADMIN_ORGANIZATION_APPROVAL_OPERATION_CONFLICT, "admin_aprovacao_operacao", null);
        }
        if (n.has("recusa")) {
            String motivo = n.path("recusa").asString();
            LOG.info("evento=admin.organizacao_aprovacao_recusada admin={} organizacao={} motivo={}", c.adminId(), org, motivo);
            throw switch (motivo) {
                case "inexistente" -> new ApiException(ApiError.NOT_FOUND, "admin_organizacao_inexistente", null);
                case "ja_aprovada" -> new ApiException(ApiError.ADMIN_ORGANIZATION_ALREADY_APPROVED, "admin_aprovacao_ja_aprovada", null);
                default -> new ApiException(ApiError.ADMIN_ORGANIZATION_NOT_ELIGIBLE, "admin_aprovacao_" + motivo, null);
            };
        }
        boolean novo = n.path("novo").asBoolean(false);
        LOG.info("evento=admin.organizacao_aprovada admin={} organizacao={} operacao={} registro={} novo={}", c.adminId(), org, op,
                n.path("evento").asLong(), novo);
        Map<String, Object> out = result(n);
        out.put("status", novo ? "approved" : "already_approved");
        return reorder(out);
    }

    /** Resultado gravado de uma aprovacao do proprio administrador (resposta perdida). Nao aprova nada. */
    public Map<String, Object> approvalResult(String token, boolean human, String route, String operation) {
        AdminRepository.Current c = auth.requireFull(token, human, route);
        auth.requirePermission(token, c, APPROVE, route);
        requireEnabled();
        UUID op = uuid(operation, "admin_operacao_identificador");
        JsonNode n = guarded(token, c, route, () -> repo.organizationApprovalResult(auth.sessionHashOf(token), env(), op)
                .orElseThrow(AdminOrganizationsService::ended));
        if (!n.path("encontrado").asBoolean(false)) {
            throw new ApiException(ApiError.NOT_FOUND, "admin_aprovacao_operacao_sem_aprovacao", null);
        }
        Map<String, Object> out = result(n);
        out.put("status", "already_approved");
        return reorder(out);
    }

    // ------------------------------------------------------------------

    private static Map<String, Object> result(JsonNode n) {
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("event", n.path("evento").asLong());
        out.put("ticket", n.path("chamado").asString());
        out.put("approval", n.path("aprovacao").asString());
        out.put("operation", n.path("operacao").asString());
        out.put("organizationId", n.path("organizacao").asString());
        out.put("organizationName", n.path("organizacaoNome").asString());
        out.put("previousState", "awaiting");
        out.put("newState", "approved");
        out.put("capacity", AdminUsersService.capacity(n.path("limites")));
        out.put("environment", n.path("ambiente").asString());
        out.put("registeredAt", AdminUsersService.instant(n.path("registradoEm")));
        out.put("organizationApproval", AdminUsersService.approval(n.path("situacao")));
        out.put("organizationStatus", AdminUsersService.organizationStatus(n.path("situacao").path("situacao").asInt()));
        return out;
    }

    private static Map<String, Object> reorder(Map<String, Object> m) {
        Map<String, Object> r = new LinkedHashMap<>();
        r.put("status", m.remove("status"));
        r.putAll(m);
        return r;
    }

    private void requireEnabled() {
        if (!enabled) {
            throw new ApiException(ApiError.ADMIN_ORGANIZATION_APPROVAL_DISABLED, "admin_aprovacao_desligada", null);
        }
    }

    private String env() {
        return auth.settings().environment();
    }

    private <T> T guarded(String token, AdminRepository.Current c, String route, java.util.function.Supplier<T> s) {
        try {
            return s.get();
        } catch (AdminUsersRepository.Refused e) {
            if (e.permission()) {
                // a permissao foi retirada entre a conferencia da sessao e o pedido: o banco recusou (segunda barreira)
                auth.requirePermission(token, new AdminRepository.Current(c.sessionId(), c.adminId(), c.kind(), c.email(), c.displayName(),
                        List.of(), c.createdAt(), c.expiresAt(), c.idleExpiresAt(), c.stepUpUntil()), APPROVE, route);
            }
            throw ApiException.invalid("admin_aprovacao_parametros");
        }
    }

    private static ApiException ended() {
        return new ApiException(ApiError.ADMIN_SESSION_ENDED, "admin_sessao", null);
    }

    private static UUID uuid(String v, String reason) {
        try {
            if (v == null || v.length() != 36) {
                throw new IllegalArgumentException();
            }
            return UUID.fromString(v);
        } catch (IllegalArgumentException e) {
            throw ApiException.invalid(reason);
        }
    }
}
