package com.nekkora.platform.adminapi;

import java.util.ArrayList;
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
 * Concessao MANUAL de licencas de monitoracao pelo Nekkora Admin (NEKKORA-ADMIN-004, migration 085; decisoes D1-D5 de 08/12).
 *
 * <p>A licenca e a do modelo atual (061): cada uma permite a execucao e a monitoracao de UMA automacao depois de vinculada pelo
 * administrador da organizacao na Platform. A concessao e manual e nao gera cobranca; nao vincula, nao ativa nada. De 1 a 20 por
 * operacao, validade de 1 a 12 meses a partir da concessao (o banco calcula o fim, no calendario de Brasilia). Ler exige
 * {@code admin.licenses.read}; conceder exige tambem {@code admin.licenses.write}, confirmacao recente (5 min) e justificativa; o
 * chamado SUP-&lt;n&gt; e sempre gerado pelo banco.
 *
 * <p><b>Idempotencia:</b> a operacao (cabecalho {@code Nekkora-Admin-Operacao}) identifica o pedido. Repetir a mesma operacao com os
 * mesmos dados devolve o resultado gravado ({@code already_granted}) sem conceder de novo; com outros dados, 409
 * {@code admin_license_operation_conflict}. Uma resposta perdida e recuperada por {@link #grantResult}, sem conceder nada.
 * Nunca registra em log o chamado nem a justificativa.
 */
public final class AdminLicensesService {

    private static final Logger LOG = LoggerFactory.getLogger(AdminLicensesService.class);
    public static final String READ = "admin.licenses.read";
    public static final String WRITE = "admin.licenses.write";
    static final int MAX_QUANTITY = 20;
    static final int MAX_MONTHS = 12;
    static final int MIN_REASON = 10;
    static final int MAX_REASON = 500;

    private final AdminAuthService auth;
    private final AdminUsersRepository repo;
    private final boolean enabled;
    /**
     * Encerramento pelo Admin (ajuste da ADMIN-004), chave PROPRIA e desligada por padrao. Desligado, o encerramento e o resultado
     * gravado dele recusam com 409 admin_license_end_disabled DEPOIS das permissoes e ANTES de qualquer leitura ou gravacao, e a lista
     * informa {@code endEnabled=false} para o aplicativo nao oferecer a acao. Motivo (decisao da titular, 10/12): o encerramento nao
     * corta autorizacoes ja entregues as maquinas nem pedidos ja enfileirados (lacunas E2 do licenciamento, admin-004/PROPOSTA.md 5.3).
     */
    private final boolean endEnabled;

    public AdminLicensesService(AdminAuthService auth, AdminUsersRepository repo, boolean enabled, boolean endEnabled) {
        this.auth = auth;
        this.repo = repo;
        this.enabled = enabled;
        this.endEnabled = enabled && endEnabled;
    }

    /** Organizacoes por parte do nome ou identificador exato (ate 50), com situacao, bloqueio, modelo e totais. */
    public Map<String, Object> organizations(String token, boolean human, String route, String query) {
        AdminRepository.Current c = auth.requireFull(token, human, route);
        auth.requirePermission(token, c, READ, route);
        requireEnabled();
        String q = query == null ? "" : query.strip();
        if (q.length() > 100) {
            throw ApiException.invalid("admin_licencas_busca");
        }
        JsonNode n = guarded(token, c, route, READ, () -> repo.licenseOrganizations(auth.sessionHashOf(token), env(), q).orElseThrow(AdminLicensesService::ended));
        List<Map<String, Object>> items = new ArrayList<>();
        for (JsonNode o : n.path("items")) {
            Map<String, Object> it = organization(o);
            it.put("activeLicenses", o.path("vigentes").asLong());
            it.put("totalLicenses", o.path("total").asLong());
            items.add(it);
        }
        Map<String, Object> r = new LinkedHashMap<>();
        r.put("items", items);
        return r;
    }

    /** As licencas da organizacao (ate 500), com a mesma regra de situacao da Platform e a operacao administrativa de origem. */
    public Map<String, Object> licenses(String token, boolean human, String route, String id) {
        AdminRepository.Current c = auth.requireFull(token, human, route);
        auth.requirePermission(token, c, READ, route);
        requireEnabled();
        UUID org = uuid(id, "admin_organizacao_identificador");
        JsonNode n = guarded(token, c, route, READ, () -> repo.licenseList(auth.sessionHashOf(token), env(), org).orElseThrow(AdminLicensesService::ended));
        if (!n.path("organizacao").path("existe").asBoolean(false)) {
            throw new ApiException(ApiError.NOT_FOUND, "admin_organizacao_inexistente", null);
        }
        List<Map<String, Object>> items = new ArrayList<>();
        for (JsonNode l : n.path("items")) {
            Map<String, Object> it = new LinkedHashMap<>();
            it.put("id", l.path("id").asString());
            it.put("number", l.path("numero").asLong());
            it.put("status", l.path("situacao").asString());
            it.put("startsAt", AdminUsersService.instant(l.path("inicio")));
            it.put("endsAt", AdminUsersService.instant(l.path("fim")));
            it.put("assigned", l.path("vinculada").asBoolean(false));
            it.put("grantOperation", text(l.path("operacao")));
            it.put("ticket", text(l.path("chamado")));
            it.put("endedAt", AdminUsersService.instant(l.path("encerradaEm")));
            it.put("endTicket", text(l.path("chamadoEncerramento")));
            it.put("automation", automation(l.path("automacao")));
            items.add(it);
        }
        JsonNode s = n.path("resumo");
        Map<String, Object> summary = new LinkedHashMap<>();
        summary.put("valid", s.path("validas").asLong());
        summary.put("inUse", s.path("emUso").asLong());
        summary.put("available", s.path("disponiveis").asLong());
        summary.put("scheduled", s.path("futuras").asLong());
        summary.put("expired", s.path("vencidas").asLong());
        summary.put("expiredAssigned", s.path("vencidasVinculadas").asLong());
        summary.put("ended", s.path("encerradas").asLong());
        summary.put("total", s.path("total").asLong());
        Map<String, Object> r = new LinkedHashMap<>();
        r.put("organization", organization(n.path("organizacao")));
        r.put("summary", summary);
        r.put("items", items);
        r.put("total", n.path("total").asLong());
        r.put("truncated", n.path("truncated").asBoolean(false));
        r.put("asOf", AdminUsersService.instant(n.path("em")));
        r.put("endEnabled", endEnabled);
        return r;
    }

    /**
     * Encerramento de UMA licenca (ajuste da ADMIN-004). Mesmo efeito do ato 3 do operador (063): a licenca deixa de ser vigente e o
     * vinculo aberto dela e encerrado; nada e apagado. Nao interrompe execucao em andamento: so o trabalho NOVO passa a ser recusado
     * pelas conferencias que ja existem (064), nas organizacoes do modelo por licenca. Sempre gesto humano.
     */
    public Map<String, Object> end(String token, String route, String id, String license, String operation, String reason) {
        AdminRepository.Current c = auth.requireFull(token, true, route);
        auth.requirePermission(token, c, READ, route);
        auth.requirePermission(token, c, WRITE, route);
        requireEnabled();
        requireEndEnabled();
        UUID org = uuid(id, "admin_organizacao_identificador");
        UUID lic = uuid(license, "admin_licenca_identificador");
        UUID op = uuid(operation, "admin_operacao_identificador");
        String r = reason == null ? "" : reason.strip();
        if (r.length() < MIN_REASON || r.length() > MAX_REASON
                || r.chars().anyMatch(ch -> Character.isISOControl(ch) && ch != '\n' && ch != '\r' && ch != '\t')) {
            throw ApiException.invalid("admin_licencas_parametros");
        }
        JsonNode n;
        try {
            n = guarded(token, c, route, WRITE, () -> repo.licenseEnd(auth.sessionHashOf(token), env(), org, lic, op, r)
                    .orElseThrow(AdminLicensesService::ended));
        } catch (RuntimeException e) {
            if ("55000".equals(AdminUsersRepository.sqlStateOf(e))) {
                // encerrada por outro caminho entre a conferencia e a gravacao: nada foi gravado
                LOG.info("evento=admin.licenca_encerramento_recusado admin={} organizacao={} licenca={} motivo=mudou_durante", c.adminId(), org, lic);
                throw new ApiException(ApiError.ADMIN_LICENSE_ALREADY_ENDED, "admin_licenca_ja_encerrada", null);
            }
            throw e;
        }
        if (n.has("confirmacao")) {
            throw new ApiException(ApiError.STEP_UP_REQUIRED, "admin_confirmacao_recente", null);
        }
        if (n.has("conflito")) {
            LOG.info("evento=admin.licenca_encerramento_recusado admin={} organizacao={} licenca={} motivo=operacao_com_outros_dados operacao={}",
                    c.adminId(), org, lic, op);
            throw new ApiException(ApiError.ADMIN_LICENSE_OPERATION_CONFLICT, "admin_licencas_operacao", null);
        }
        if (n.has("recusa")) {
            String motivo = n.path("recusa").asString();
            LOG.info("evento=admin.licenca_encerramento_recusado admin={} organizacao={} licenca={} motivo={}", c.adminId(), org, lic, motivo);
            throw switch (motivo) {
                case "inexistente" -> new ApiException(ApiError.NOT_FOUND, "admin_licenca_inexistente", null);
                case "ja_encerrada" -> new ApiException(ApiError.ADMIN_LICENSE_ALREADY_ENDED, "admin_licenca_ja_encerrada", null);
                default -> new ApiException(ApiError.CONFLICT, "admin_licenca_" + motivo, null);
            };
        }
        boolean novo = n.path("novo").asBoolean(false);
        LOG.info("evento=admin.licenca_encerrada admin={} organizacao={} licenca={} operacao={} vinculada={} registro={} novo={}", c.adminId(), org,
                lic, op, !n.path("automacao").isNull() && !n.path("automacao").isMissingNode(), n.path("evento").asLong(), novo);
        Map<String, Object> out = endResultMap(n);
        out.put("status", novo ? "ended" : "already_ended");
        return reorder(out);
    }

    /** Resultado gravado de um encerramento do proprio administrador (resposta perdida). Nao encerra nada. */
    public Map<String, Object> endResult(String token, boolean human, String route, String operation) {
        AdminRepository.Current c = auth.requireFull(token, human, route);
        auth.requirePermission(token, c, READ, route);
        auth.requirePermission(token, c, WRITE, route);
        requireEnabled();
        requireEndEnabled();
        UUID op = uuid(operation, "admin_operacao_identificador");
        JsonNode n = guarded(token, c, route, WRITE, () -> repo.licenseEndResult(auth.sessionHashOf(token), env(), op).orElseThrow(AdminLicensesService::ended));
        if (!n.path("encontrado").asBoolean(false)) {
            throw new ApiException(ApiError.NOT_FOUND, "admin_licenca_operacao_sem_encerramento", null);
        }
        Map<String, Object> out = endResultMap(n);
        out.put("status", "already_ended");
        return reorder(out);
    }

    private static Map<String, Object> endResultMap(JsonNode n) {
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("event", n.path("evento").asLong());
        out.put("ticket", n.path("chamado").asString());
        out.put("end", n.path("encerramento").asString());
        out.put("operation", n.path("operacao").asString());
        out.put("organizationId", n.path("organizacao").asString());
        out.put("organizationName", n.path("organizacaoNome").asString());
        out.put("licenseId", n.path("licenca").asString());
        out.put("licenseNumber", n.path("numero").asLong());
        out.put("endedAt", AdminUsersService.instant(n.path("encerradaEm")));
        out.put("automation", automation(n.path("automacao")));
        out.put("environment", n.path("ambiente").asString());
        out.put("registeredAt", AdminUsersService.instant(n.path("registradoEm")));
        return out;
    }

    /** A automacao do vinculo (id, nome e, quando conhecida, situacao) ou nulo. */
    private static Map<String, Object> automation(JsonNode a) {
        if (a == null || a.isNull() || a.isMissingNode()) {
            return null;
        }
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("id", a.path("id").asString());
        m.put("name", a.path("nome").asString());
        if (a.has("situacao")) {
            m.put("status", switch (a.path("situacao").asInt()) {
                case 1 -> "active";
                case 2 -> "suspended";
                case 3 -> "archived";
                default -> "unknown";
            });
        }
        return m;
    }

    /** A concessao. Sempre gesto humano (renova a atividade). */
    public Map<String, Object> grant(String token, String route, String id, String operation, Integer quantity, Integer months, String reason) {
        AdminRepository.Current c = auth.requireFull(token, true, route);
        auth.requirePermission(token, c, READ, route);
        auth.requirePermission(token, c, WRITE, route);
        requireEnabled();
        UUID org = uuid(id, "admin_organizacao_identificador");
        UUID op = uuid(operation, "admin_operacao_identificador");
        String r = reason == null ? "" : reason.strip();
        if (quantity == null || quantity < 1 || quantity > MAX_QUANTITY || months == null || months < 1 || months > MAX_MONTHS
                || r.length() < MIN_REASON || r.length() > MAX_REASON
                || r.chars().anyMatch(ch -> Character.isISOControl(ch) && ch != '\n' && ch != '\r' && ch != '\t')) {
            throw ApiException.invalid("admin_licencas_parametros");
        }
        JsonNode n;
        try {
            n = guarded(token, c, route, WRITE, () -> repo.licenseGrant(auth.sessionHashOf(token), env(), org, op, quantity, months, r)
                    .orElseThrow(AdminLicensesService::ended));
        } catch (RuntimeException e) {
            if ("55000".equals(AdminUsersRepository.sqlStateOf(e))) {
                // a organizacao mudou entre a conferencia e a gravacao (suspensa, encerrada ou bloqueada): nada foi gravado
                LOG.info("evento=admin.licencas_recusadas admin={} organizacao={} motivo=mudou_durante", c.adminId(), org);
                throw new ApiException(ApiError.CONFLICT, "admin_licencas_organizacao_mudou", null);
            }
            throw e;
        }
        if (n.has("confirmacao")) {
            throw new ApiException(ApiError.STEP_UP_REQUIRED, "admin_confirmacao_recente", null);
        }
        if (n.has("conflito")) {
            LOG.info("evento=admin.licencas_recusadas admin={} organizacao={} motivo=operacao_com_outros_dados operacao={}", c.adminId(), org, op);
            throw new ApiException(ApiError.ADMIN_LICENSE_OPERATION_CONFLICT, "admin_licencas_operacao", null);
        }
        if (n.has("recusa")) {
            String motivo = n.path("recusa").asString();
            LOG.info("evento=admin.licencas_recusadas admin={} organizacao={} motivo={}", c.adminId(), org, motivo);
            throw switch (motivo) {
                case "inexistente" -> new ApiException(ApiError.NOT_FOUND, "admin_organizacao_inexistente", null);
                case "suspensa" -> new ApiException(ApiError.ADMIN_LICENSE_ORGANIZATION_SUSPENDED, "admin_licencas_suspensa", null);
                case "encerrada" -> new ApiException(ApiError.ADMIN_LICENSE_ORGANIZATION_CLOSED, "admin_licencas_encerrada", null);
                case "bloqueada" -> new ApiException(ApiError.ADMIN_LICENSE_ORGANIZATION_HELD, "admin_licencas_bloqueada", null);
                default -> new ApiException(ApiError.CONFLICT, "admin_licencas_" + motivo, null);
            };
        }
        boolean novo = n.path("novo").asBoolean(false);
        LOG.info("evento=admin.licencas_concedidas admin={} organizacao={} operacao={} quantidade={} meses={} registro={} novo={}", c.adminId(),
                org, op, quantity, months, n.path("evento").asLong(), novo);
        Map<String, Object> out = result(n);
        out.put("status", novo ? "granted" : "already_granted");
        return reorder(out);
    }

    /** Resultado gravado de uma operacao do proprio administrador (resposta perdida). Nao concede nada. */
    public Map<String, Object> grantResult(String token, boolean human, String route, String operation) {
        AdminRepository.Current c = auth.requireFull(token, human, route);
        auth.requirePermission(token, c, READ, route);
        auth.requirePermission(token, c, WRITE, route);
        requireEnabled();
        UUID op = uuid(operation, "admin_operacao_identificador");
        JsonNode n = guarded(token, c, route, WRITE, () -> repo.licenseGrantResult(auth.sessionHashOf(token), env(), op).orElseThrow(AdminLicensesService::ended));
        if (!n.path("encontrado").asBoolean(false)) {
            throw new ApiException(ApiError.NOT_FOUND, "admin_licencas_operacao_sem_concessao", null);
        }
        Map<String, Object> out = result(n);
        out.put("status", "already_granted");
        return reorder(out);
    }

    // ------------------------------------------------------------------

    private static Map<String, Object> result(JsonNode n) {
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("event", n.path("evento").asLong());
        out.put("ticket", n.path("chamado").asString());
        out.put("grant", n.path("concessao").asString());
        out.put("operation", n.path("operacao").asString());
        out.put("organizationId", n.path("organizacao").asString());
        out.put("organizationName", n.path("organizacaoNome").asString());
        out.put("quantity", n.path("quantidade").asInt());
        out.put("months", n.path("meses").asInt());
        out.put("startsAt", AdminUsersService.instant(n.path("inicio")));
        out.put("endsAt", AdminUsersService.instant(n.path("fim")));
        out.put("environment", n.path("ambiente").asString());
        out.put("registeredAt", AdminUsersService.instant(n.path("registradoEm")));
        List<Map<String, Object>> licenses = new ArrayList<>();
        for (JsonNode l : n.path("licencas")) {
            Map<String, Object> it = new LinkedHashMap<>();
            it.put("id", l.path("id").asString());
            it.put("number", l.path("numero").asLong());
            licenses.add(it);
        }
        out.put("licenses", licenses);
        return out;
    }

    private static Map<String, Object> reorder(Map<String, Object> m) {
        Map<String, Object> r = new LinkedHashMap<>();
        r.put("status", m.remove("status"));
        r.putAll(m);
        return r;
    }

    private static Map<String, Object> organization(JsonNode o) {
        Map<String, Object> it = new LinkedHashMap<>();
        it.put("id", o.path("id").asString());
        it.put("name", o.path("nome").asString());
        it.put("status", AdminUsersService.organizationStatus(o.path("situacao").asInt()));
        it.put("held", o.path("bloqueada").asBoolean(false));
        it.put("licenseModel", o.path("modelo").asInt() == 2 ? "licensed" : "legacy");
        return it;
    }

    private static String text(JsonNode n) {
        return n == null || n.isNull() || n.isMissingNode() ? null : n.asString();
    }

    private void requireEnabled() {
        if (!enabled) {
            throw new ApiException(ApiError.ADMIN_LICENSES_DISABLED, "admin_licencas_desligada", null);
        }
    }

    private void requireEndEnabled() {
        if (!endEnabled) {
            throw new ApiException(ApiError.ADMIN_LICENSE_END_DISABLED, "admin_licencas_encerramento_desligado", null);
        }
    }

    private String env() {
        return auth.settings().environment();
    }

    private <T> T guarded(String token, AdminRepository.Current c, String route, String permission, java.util.function.Supplier<T> s) {
        try {
            return s.get();
        } catch (AdminUsersRepository.Refused e) {
            if (e.permission()) {
                // a permissao foi retirada entre a conferencia da sessao e o pedido: o banco recusou (segunda barreira)
                auth.requirePermission(token, new AdminRepository.Current(c.sessionId(), c.adminId(), c.kind(), c.email(), c.displayName(),
                        List.of(), c.createdAt(), c.expiresAt(), c.idleExpiresAt(), c.stepUpUntil()), permission, route);
            }
            throw ApiException.invalid("admin_licencas_parametros");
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
