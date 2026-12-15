package com.nekkora.platform.adminapi;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;

import com.nekkora.core.web.ApiError;
import com.nekkora.core.web.ApiException;

import tools.jackson.databind.JsonNode;

/**
 * Visao geral e consulta de usuarios da Platform (NEKKORA-ADMIN-002). Cada rota exige sessao COMPLETA e a permissao da matriz D4
 * ({@code admin.metrics.read} para os indicadores; {@code admin.users.read} para busca e ficha), sem confirmacao recente. A
 * permissao e conferida aqui (recusa registrada) e de novo no banco. Ter os indicadores nao da acesso a lista nem as fichas.
 *
 * <p>O que sai: so os campos de suporte (montados no banco). Nunca senha/hash, segredo ou codigos de MFA, tokens, sessoes,
 * documentos, automacoes, arquivos ou registros de execucao. O termo buscado nao e registrado em lugar nenhum.
 */
public final class AdminUsersService {

    public static final String METRICS_PERMISSION = "admin.metrics.read";
    public static final String USERS_PERMISSION = "admin.users.read";
    public static final int MAX_PAGE_SIZE = 50;
    public static final int DEFAULT_PAGE_SIZE = 25;
    public static final int MAX_QUERY = 100;
    public static final int MAX_POSITION = 10_000;

    private final AdminAuthService auth;
    private final AdminUsersRepository repo;
    /** ADMIN-005: chave da aprovacao de organizacoes; so decide se a ficha oferece a acao (a situacao aparece sempre). */
    private final boolean approvalEnabled;

    public AdminUsersService(AdminAuthService auth, AdminUsersRepository repo) {
        this(auth, repo, false);
    }

    public AdminUsersService(AdminAuthService auth, AdminUsersRepository repo, boolean approvalEnabled) {
        this.auth = auth;
        this.repo = repo;
        this.approvalEnabled = approvalEnabled;
    }

    public Map<String, Object> metrics(String token, boolean human, String route) {
        AdminRepository.Current c = auth.requireFull(token, human, route);
        auth.requirePermission(token, c, METRICS_PERMISSION, route);
        AdminUsersRepository.Metrics m = guarded(token, c, METRICS_PERMISSION, route,
                () -> repo.metrics(auth.sessionHashOf(token), env()).orElseThrow(AdminUsersService::ended));
        Map<String, Object> r = new LinkedHashMap<>();
        r.put("registered", m.registered());
        r.put("active", m.active());
        r.put("pending", m.pending());
        r.put("suspended", m.suspended());
        r.put("closed", m.closed());
        r.put("accountsWithoutIdentity", m.accountsWithoutIdentity());
        r.put("computedAt", m.computedAt().toString());
        return r;
    }

    /**
     * Busca com filtros opcionais que combinam com o termo: {@code status} (situacao do cadastro: active ou pending),
     * {@code organizationId} e {@code membershipStatus} (situacao do vinculo naquela organizacao: active, pending, suspended ou
     * revoked; so com organizationId).
     */
    public Map<String, Object> search(String token, boolean human, String route, String query, Integer page, Integer pageSize,
                                      String status, String organizationId, String membershipStatus) {
        AdminRepository.Current c = auth.requireFull(token, human, route);
        auth.requirePermission(token, c, USERS_PERMISSION, route);
        String q = query == null ? "" : query.strip();
        int p = page == null ? 1 : page;
        int size = pageSize == null ? DEFAULT_PAGE_SIZE : pageSize;
        if (q.length() > MAX_QUERY || p < 1 || size < 1 || size > MAX_PAGE_SIZE || (long) p * size > MAX_POSITION || q.chars().anyMatch(Character::isISOControl)) {
            throw ApiException.invalid("admin_busca_parametros");
        }
        Short st = status == null ? null : switch (status) {
            case "active" -> (short) 2;
            case "pending" -> (short) 1;
            default -> throw ApiException.invalid("admin_busca_situacao");
        };
        UUID org = organizationId == null ? null : uuid(organizationId, "admin_busca_organizacao");
        Short link = membershipStatus == null ? null : switch (membershipStatus) {
            case "pending" -> (short) 1;
            case "active" -> (short) 2;
            case "suspended" -> (short) 3;
            case "revoked" -> (short) 4;
            default -> throw ApiException.invalid("admin_busca_vinculo");
        };
        if (link != null && org == null) {
            throw ApiException.invalid("admin_busca_vinculo_sem_organizacao");
        }
        AdminUsersRepository.Filters f = new AdminUsersRepository.Filters(st, org, link);
        JsonNode n = guarded(token, c, USERS_PERMISSION, route,
                () -> repo.search(auth.sessionHashOf(token), env(), q, p, size, f).orElseThrow(AdminUsersService::ended));
        List<Map<String, Object>> items = new ArrayList<>();
        for (JsonNode i : n.path("items")) {
            Map<String, Object> it = new LinkedHashMap<>();
            it.put("id", i.path("id").asString());
            it.put("displayName", i.path("displayName").asString());
            it.put("email", i.path("email").asString());
            it.put("status", identityStatus(i.path("status").asInt()));
            it.put("createdAt", AdminUsersService.instant(i.path("createdAt")));
            items.add(it);
        }
        Map<String, Object> r = new LinkedHashMap<>();
        r.put("items", items);
        r.put("page", p);
        r.put("pageSize", size);
        r.put("total", n.path("total").asLong());
        return r;
    }

    /** Organizacoes para o filtro da busca (nome e situacao), por nome; no maximo 1.000. */
    public Map<String, Object> organizations(String token, boolean human, String route) {
        AdminRepository.Current c = auth.requireFull(token, human, route);
        auth.requirePermission(token, c, USERS_PERMISSION, route);
        JsonNode n = guarded(token, c, USERS_PERMISSION, route,
                () -> repo.organizations(auth.sessionHashOf(token), env()).orElseThrow(AdminUsersService::ended));
        List<Map<String, Object>> items = new ArrayList<>();
        for (JsonNode o : n.path("items")) {
            Map<String, Object> it = new LinkedHashMap<>();
            it.put("id", o.path("id").asString());
            it.put("name", o.path("name").asString());
            it.put("status", organizationStatus(o.path("status").asInt()));
            items.add(it);
        }
        Map<String, Object> r = new LinkedHashMap<>();
        r.put("items", items);
        r.put("truncated", n.path("truncated").asBoolean(false));
        return r;
    }

    /** {@code operation}: identificador desta abertura, gerado pelo aplicativo (a repeticao da mesma requisicao nao duplica a auditoria). */
    public Map<String, Object> detail(String token, boolean human, String route, String id, String operation) {
        AdminRepository.Current c = auth.requireFull(token, human, route);
        auth.requirePermission(token, c, USERS_PERMISSION, route);
        UUID identity = uuid(id, "admin_usuario_identificador");
        UUID op = uuid(operation, "admin_operacao_identificador");
        AdminUsersRepository.Detail d = guarded(token, c, USERS_PERMISSION, route,
                () -> repo.detail(auth.sessionHashOf(token), env(), identity, op).orElseThrow(AdminUsersService::ended));
        if (!d.found()) {
            throw new ApiException(ApiError.NOT_FOUND, "admin_usuario_inexistente", null);
        }
        JsonNode b = d.body();
        Map<String, Object> r = new LinkedHashMap<>();
        r.put("id", b.path("id").asString());
        r.put("displayName", b.path("displayName").asString());
        r.put("email", b.path("email").asString());
        r.put("status", identityStatus(b.path("status").asInt()));
        r.put("emailVerified", !b.path("emailVerifiedAt").isNull() && !b.path("emailVerifiedAt").isMissingNode());
        r.put("emailVerifiedAt", AdminUsersService.instant(b.path("emailVerifiedAt")));
        r.put("createdAt", AdminUsersService.instant(b.path("createdAt")));
        List<Map<String, Object>> links = new ArrayList<>();
        for (JsonNode l : b.path("links")) {
            Map<String, Object> it = new LinkedHashMap<>();
            it.put("organizationId", l.path("organizationId").asString());
            it.put("organizationName", l.path("organizationName").asString());
            it.put("organizationStatus", organizationStatus(l.path("organizationStatus").asInt()));
            it.put("accountType", l.path("accountType").asInt() == 1 ? "internal" : "client");
            it.put("accountStatus", identityStatus(l.path("accountStatus").asInt()));
            it.put("membershipStatus", l.path("membershipStatus").isNull() || l.path("membershipStatus").isMissingNode() ? null
                    : membershipStatus(l.path("membershipStatus").asInt()));
            List<String> roles = new ArrayList<>();
            for (JsonNode role : l.path("roles")) {
                roles.add(role.asString());
            }
            it.put("roles", roles);
            it.put("organizationApproval", approval(l.path("approval")));
            links.add(it);
        }
        r.put("links", links);
        r.put("operation", op.toString());
        // ADMIN-005: a acao Aprovar so e oferecida com a chave ligada E a permissao propria (a API reconfere tudo ao aprovar)
        boolean available = approvalEnabled && b.path("canApproveOrganizations").asBoolean(false);
        r.put("organizationApprovalAvailable", available);
        // a capacidade que a aprovacao aplicaria (D1), para o dialogo mostrar antes da confirmacao; so quando a acao esta disponivel
        r.put("organizationApprovalCapacity", available ? capacity(b.path("approvalCapacity")) : null);
        return r;
    }

    /** ADMIN-005: limites de capacidade (configuracao da aprovacao ou os gravados nela); alerta nulo = sem limiar. */
    static Map<String, Object> capacity(JsonNode l) {
        if (l == null || l.isNull() || l.isMissingNode()) {
            return null;
        }
        Map<String, Object> cap = new LinkedHashMap<>();
        cap.put("machines", l.path("maquinas").asLong());
        cap.put("concurrentExecutions", l.path("simultaneas").asLong());
        cap.put("pendingExecutions", l.path("pendentes").asLong());
        cap.put("logBytesDailyAlert", l.path("alertaRegistros").isNull() || l.path("alertaRegistros").isMissingNode() ? null : l.path("alertaRegistros").asLong());
        cap.put("eventBytesDailyAlert", l.path("alertaEventos").isNull() || l.path("alertaEventos").isMissingNode() ? null : l.path("alertaEventos").asLong());
        return cap;
    }

    /**
     * ADMIN-005: situacao de aprovacao de uma organizacao, separada da situacao administrativa ({@code organizationStatus}), da conta
     * e do vinculo da pessoa. {@code state}: {@code awaiting} (aguardando aprovacao = AGUARDANDO_ATIVACAO da 022), {@code approved}
     * (ATIVADA), {@code not_applicable} (modelo por licenca: nao ha aprovacao) ou {@code unknown} (sem estado). {@code eligible}: a
     * organizacao pode ser aprovada agora (ativa, sem bloqueio, modelo anterior, aguardando).
     */
    static Map<String, Object> approval(JsonNode a) {
        Map<String, Object> m = new LinkedHashMap<>();
        boolean licensed = a.path("modelo").asInt(1) == 2;
        JsonNode st = a.path("ativacao");
        m.put("state", licensed ? "not_applicable"
                : st.isNull() || st.isMissingNode() ? "unknown" : st.asInt() == 2 ? "approved" : st.asInt() == 1 ? "awaiting" : "unknown");
        m.put("held", a.path("bloqueada").asBoolean(false));
        m.put("licenseModel", licensed ? "licensed" : "legacy");
        m.put("eligible", a.path("elegivel").asBoolean(false));
        m.put("approvedAt", instant(a.path("ativadaEm")));
        JsonNode origem = a.path("origemAtivacao");
        m.put("approvedBy", origem.isNull() || origem.isMissingNode() ? null : switch (origem.asString()) {
            case "nekkora_admin" -> "nekkora_admin";
            case "operador" -> "operator";
            default -> "previous";
        });
        JsonNode t = a.path("chamado");
        m.put("ticket", t.isNull() || t.isMissingNode() ? null : t.asString());
        return m;
    }

    // ------------------------------------------------------------------

    private String env() {
        return auth.settings().environment();
    }

    private <T> T guarded(String token, AdminRepository.Current c, String permission, String route, java.util.function.Supplier<T> s) {
        try {
            return s.get();
        } catch (AdminUsersRepository.Refused e) {
            if (e.permission()) {
                // a permissao foi retirada entre a conferencia da sessao e a consulta: o banco recusou (segunda barreira)
                auth.requirePermission(token, new AdminRepository.Current(c.sessionId(), c.adminId(), c.kind(), c.email(), c.displayName(),
                        List.of(), c.createdAt(), c.expiresAt(), c.idleExpiresAt(), c.stepUpUntil()), permission, route);
            }
            throw ApiException.invalid("admin_parametros");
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

    static String instant(JsonNode n) {
        if (n == null || n.isNull() || n.isMissingNode()) {
            return null;
        }
        return java.time.OffsetDateTime.parse(n.asString()).toInstant().toString();
    }

    /** identities.status / users.status (017/002). */
    static String identityStatus(int s) {
        return switch (s) {
            case 1 -> "pending";
            case 2 -> "active";
            case 3 -> "suspended";
            case 4 -> "closed";
            default -> "unknown";
        };
    }

    /** organizations.status (001). */
    static String organizationStatus(int s) {
        return switch (s) {
            case 1 -> "active";
            case 2 -> "suspended";
            case 3 -> "closed";
            default -> "unknown";
        };
    }

    /** organization_memberships / client_memberships.status (002). */
    static String membershipStatus(int s) {
        return switch (s) {
            case 1 -> "pending";
            case 2 -> "active";
            case 3 -> "suspended";
            case 4 -> "revoked";
            default -> "unknown";
        };
    }
}
