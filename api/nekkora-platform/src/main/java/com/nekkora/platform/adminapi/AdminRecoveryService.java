package com.nekkora.platform.adminapi;

import java.time.Duration;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import com.nekkora.core.token.Tokens;
import com.nekkora.core.web.ApiError;
import com.nekkora.core.web.ApiException;
import com.nekkora.core.web.RequestContext;
import com.nekkora.platform.mail.MailIntents;
import com.nekkora.platform.mail.MailSender;

import tools.jackson.databind.JsonNode;

/**
 * Recuperacao de senha de cliente INICIADA PELO SUPORTE (NEKKORA-ADMIN-003, migration 088; decisao D9 de 06/12).
 *
 * <p>O administrador escolhe a pessoa na ficha e informa a justificativa e, se quiser, o chamado (em branco, o banco gera SUP-&lt;n&gt;); precisa de {@code admin.access.password} e de
 * confirmacao recente (5 min). A API gera o token de uso unico (30 min), o banco grava so o HASH sob o lock da identidade (revogando
 * os links vivos) e o e-mail sai NA MESMA transacao, so para o e-mail verificado da pessoa, lido no banco. O administrador nunca ve
 * nem define a senha, o token ou o link. As sessoes do cliente continuam ate ele CONFIRMAR a senha nova (020), e o MFA nao muda.
 *
 * <p><b>Idempotencia:</b> a operacao (cabecalho {@code Nekkora-Admin-Operacao}) identifica o pedido; repetir a mesma operacao
 * devolve o mesmo registro ({@code already_issued}) sem outro token nem outro e-mail. Recusas (pessoa inexistente, pendente, sem
 * e-mail verificado, sem senha cadastrada, suspensa, encerrada; chave desligada; falta de confirmacao recente) nao emitem nada e nao gravam registro.
 * Nunca registra em log o e-mail, o token, o link, o chamado nem a justificativa.
 */
public final class AdminRecoveryService {

    private static final Logger LOG = LoggerFactory.getLogger(AdminRecoveryService.class);
    public static final String PERMISSION = "admin.access.password";
    static final int MAX_TICKET = 64;
    /** Formato dos chamados gerados pela API (sequencia do suporte); digitado pela pessoa, e recusado. */
    static final java.util.regex.Pattern RESERVED_TICKET = java.util.regex.Pattern.compile("(?i)SUP-[0-9]+");
    static final int MIN_REASON = 10;
    static final int MAX_REASON = 500;

    private final AdminAuthService auth;
    private final AdminUsersRepository repo;
    private final MailIntents mail;
    private final Duration validity;
    private final boolean enabled;

    public AdminRecoveryService(AdminAuthService auth, AdminUsersRepository repo, MailIntents mail, Duration validity, boolean enabled) {
        this.auth = auth;
        this.repo = repo;
        this.mail = mail;
        this.validity = validity;
        this.enabled = enabled;
    }

    public Map<String, Object> startPasswordRecovery(String token, String route, String id, String operation, String ticket, String reason) {
        AdminRepository.Current c = auth.requireFull(token, true, route);
        auth.requirePermission(token, c, PERMISSION, route);
        if (!enabled) {
            throw new ApiException(ApiError.ADMIN_RECOVERY_DISABLED, "admin_recuperacao_desligada", null);
        }
        UUID identity = uuid(id, "admin_usuario_identificador");
        UUID op = uuid(operation, "admin_operacao_identificador");
        String t = ticket == null ? "" : ticket.strip();
        String r = reason == null ? "" : reason.strip();
        // chamado em branco: o banco gera SUP-<n> so quando o link e emitido
        if ((!t.isEmpty() && (t.length() < 2 || t.length() > MAX_TICKET)) || t.chars().anyMatch(Character::isISOControl)
                || RESERVED_TICKET.matcher(t).matches()
                || r.length() < MIN_REASON || r.length() > MAX_REASON || r.chars().anyMatch(ch -> Character.isISOControl(ch) && ch != '\n' && ch != '\r' && ch != '\t')) {
            throw ApiException.invalid("admin_recuperacao_parametros");
        }
        String raw = Tokens.newToken();
        String hash = Tokens.sha256Hex(raw);
        JsonNode n;
        try {
            n = repo.passwordRecovery(auth.sessionHashOf(token), auth.settings().environment(), identity, op, t.isEmpty() ? null : t, r, hash,
                    (int) validity.toSeconds(), correlation(), (j, issued) -> mail.record(j, new MailIntents.Intent(
                            MailSender.Kind.PASSWORD_RECOVERY_SUPPORT, null, issued.path("email").asString(), raw, "suporte:" + hash)))
                    .orElseThrow(() -> new ApiException(ApiError.ADMIN_SESSION_ENDED, "admin_sessao", null));
        } catch (AdminUsersRepository.Refused e) {
            if (e.permission()) {
                // a permissao foi retirada entre a conferencia da sessao e o pedido: o banco recusou (segunda barreira)
                auth.requirePermission(token, new AdminRepository.Current(c.sessionId(), c.adminId(), c.kind(), c.email(), c.displayName(),
                        List.of(), c.createdAt(), c.expiresAt(), c.idleExpiresAt(), c.stepUpUntil()), PERMISSION, route);
            }
            throw ApiException.invalid("admin_recuperacao_parametros");
        }
        if (n.has("confirmacao")) {
            throw new ApiException(ApiError.STEP_UP_REQUIRED, "admin_confirmacao_recente", null);
        }
        if (n.has("recusa")) {
            String motivo = n.path("recusa").asString();
            LOG.info("evento=admin.recuperacao_senha_recusada admin={} usuario={} motivo={}", c.adminId(), identity, motivo);
            throw switch (motivo) {
                case "inexistente" -> new ApiException(ApiError.NOT_FOUND, "admin_usuario_inexistente", null);
                case "sem_senha" -> new ApiException(ApiError.ADMIN_RECOVERY_NO_PASSWORD, "admin_recuperacao_sem_senha", null);
                case "pendente", "email_nao_verificado" -> new ApiException(ApiError.ADMIN_RECOVERY_EMAIL_UNVERIFIED, "admin_recuperacao_" + motivo, null);
                default -> new ApiException(ApiError.ADMIN_RECOVERY_ACCOUNT_INACTIVE, "admin_recuperacao_" + motivo, null);
            };
        }
        boolean novo = n.path("novo").asBoolean(false);
        LOG.info("evento=admin.recuperacao_senha_iniciada admin={} usuario={} registro={} novo={}", c.adminId(), identity,
                n.path("evento").asLong(), novo);
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("status", novo ? "issued" : "already_issued");
        out.put("event", n.path("evento").asLong());
        out.put("ticket", n.path("chamado").asString());
        out.put("registeredAt", AdminUsersService.instant(n.path("registradoEm")));
        out.put("expiresAt", novo ? AdminUsersService.instant(n.path("expiresAt")) : null);
        out.put("operation", op.toString());
        return out;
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

    private static UUID correlation() {
        try {
            return UUID.fromString(RequestContext.correlation());
        } catch (IllegalArgumentException | NullPointerException e) {
            return UUID.randomUUID();
        }
    }
}
