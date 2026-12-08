package com.nekkora.platform.adminapi;

import java.net.URLEncoder;
import java.nio.charset.StandardCharsets;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.Optional;
import java.util.OptionalLong;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicReference;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import com.nekkora.core.token.Tokens;
import com.nekkora.core.web.ApiError;
import com.nekkora.core.web.ApiException;
import com.nekkora.platform.auth.PasswordPolicy;
import com.nekkora.platform.auth.crypto.Base32;
import com.nekkora.platform.auth.crypto.IdentityHmac;
import com.nekkora.platform.auth.crypto.PasswordHasher;
import com.nekkora.platform.auth.crypto.RecoveryCodes;
import com.nekkora.platform.auth.crypto.SecretCipher;
import com.nekkora.platform.auth.crypto.Totp;
import com.nekkora.platform.limits.Limits;

/**
 * Autenticacao do Nekkora Admin (NEKKORA-ADMIN-001, E1). Reaproveita as pecas ja validadas da Platform (Argon2id do
 * {@link PasswordHasher}, TOTP da {@link Totp}, codigos de {@link RecoveryCodes}, politica de senha e limitador), mas com
 * identidade, chaves, sessoes e historico PROPRIOS (082). Nada aqui le ou escreve dados dos clientes.
 *
 * <p>Fluxos:
 * <ol>
 * <li><b>ativacao</b> (administrador provisionado pelo procedimento operacional): e-mail + codigo de ativacao -> sessao de
 * ativacao -> senha -> fator TOTP -> codigos de recuperacao. A sessao termina e o acesso exige login;</li>
 * <li><b>login</b>: e-mail + senha -> desafio (5 min) -> codigo TOTP -> sessao completa (8 h; 15 min sem atividade humana);</li>
 * <li><b>codigo de recuperacao</b> (D5): no desafio, em vez do TOTP -> sessao RESTRITA, que so cadastra outro fator; ao
 * concluir, a sessao termina e o acesso exige login com a senha e o fator novo;</li>
 * <li><b>confirmacao recente</b>: TOTP na sessao completa, vale 5 min (troca de senha; atos sensiveis das etapas seguintes).</li>
 * </ol>
 * Senha, codigo, segredo e token nunca vao para log. Argon2 nunca roda dentro de transacao.
 */
public final class AdminAuthService {

    private static final Logger LOG = LoggerFactory.getLogger(AdminAuthService.class);

    public record Issued(String token, long expiresInSeconds) {
    }

    public record Enrollment(String otpauthUri, String secret) {
    }

    private final AdminSettings settings;
    private final AdminRepository repo;
    private final PasswordHasher hasher;
    private final IdentityHmac hmac;
    private final Limits limits;
    private final AtomicReference<UUID> instance = new AtomicReference<>();

    public AdminAuthService(AdminSettings settings, AdminRepository repo, PasswordHasher hasher, IdentityHmac hmac, Limits limits) {
        this.settings = settings;
        this.repo = repo;
        this.hasher = hasher;
        this.hmac = hmac;
        this.limits = limits;
    }

    public AdminSettings settings() {
        return settings;
    }

    /** Identificador desta instancia (lido do banco uma vez). */
    public UUID instance() {
        UUID i = instance.get();
        if (i == null) {
            i = repo.instanceId();
            instance.set(i);
        }
        return i;
    }

    // ------------------------------------------------------------------ ativacao

    public Issued activationBegin(String email, String code, String ip) {
        limits.adminRoutes(ip);
        String person = hmac.admin(email);
        limits.adminBeforeAuthentication(person, ip);
        String normalized = normalizeActivation(code);
        Optional<String> token = Optional.empty();
        if (normalized != null && email != null && email.length() <= 254) {
            String t = AdminTokens.issue(settings, instance());
            if (repo.activationBegin(email, Tokens.sha256Hex(normalized), AdminTokens.hash(t), settings.environment()).isPresent()) {
                token = Optional.of(t);
            }
        }
        if (token.isEmpty()) {
            limits.adminFailure(person, ip);
            throw new ApiException(ApiError.UNAUTHENTICATED, "admin_ativacao_nao_aceita", null);
        }
        limits.adminSuccess(person, ip);
        LOG.info("evento=admin.ativacao_iniciada ambiente={}", settings.environment());
        return new Issued(token.get(), 30 * 60);
    }

    public void activationPassword(String token, char[] password) {
        String h = sessionHash(token);
        PasswordPolicy.enforce(password);
        String hash = hasher.generate(password);
        if (!repo.setPassword(h, settings.environment(), hash)) {
            throw new ApiException(ApiError.ADMIN_SESSION_ENDED, "admin_sessao_de_ativacao", null);
        }
    }

    // ------------------------------------------------------------------ cadastro do fator (ativacao ou sessao restrita)

    public Enrollment enrollmentStart(String token) {
        String h = sessionHash(token);
        AdminRepository.Current c = repo.current(h, settings.environment(), true)
                .orElseThrow(() -> new ApiException(ApiError.ADMIN_SESSION_ENDED, "admin_sessao", null));
        if (c.full()) {
            // a sessao completa nao troca o proprio fator: so a sessao restrita (codigo de recuperacao) ou o procedimento
            throw new ApiException(ApiError.FORBIDDEN, "admin_fator_so_na_recuperacao", null);
        }
        byte[] secret = Totp.newSecret();
        UUID factor = UUID.randomUUID();
        SecretCipher.Encrypted e = settings.cipher().encryptForAdmin(secret, instance(), c.adminId(), factor);
        String email = repo.enrollBegin(h, settings.environment(), factor, e.ciphertext(), e.nonce(), e.keyId())
                .orElseThrow(() -> new ApiException(ApiError.ADMIN_SESSION_ENDED, "admin_cadastro_do_fator", null));
        String b32 = Base32.encode(secret);
        return new Enrollment(otpauthUri(b32, email), b32);
    }

    public List<String> enrollmentConfirm(String token, String code, String ip) {
        limits.adminRoutes(ip);
        String h = sessionHash(token);
        AdminRepository.Factor f = repo.factorFor(h, settings.environment(), true)
                .orElseThrow(() -> new ApiException(ApiError.ADMIN_SESSION_ENDED, "admin_sem_fator_pendente", null));
        String person = "id:" + f.adminId();
        limits.adminBeforeAuthentication(person, ip);
        OptionalLong step = verify(f, code);
        if (step.isEmpty()) {
            repo.mfaFailed(h, settings.environment());
            limits.adminFailure(person, ip);
            throw new ApiException(ApiError.UNAUTHENTICATED, "admin_codigo", null);
        }
        List<String> codes = RecoveryCodes.generate();
        List<String> hashes = new ArrayList<>(codes.size());
        for (String c : codes) {
            hashes.add(RecoveryCodes.hash(RecoveryCodes.normalize(c)));
        }
        if (!repo.enrollConfirm(h, settings.environment(), f.factorId(), step.getAsLong(), hashes)) {
            throw new ApiException(ApiError.ADMIN_SESSION_ENDED, "admin_confirmacao_do_fator", null);
        }
        limits.adminSuccess(person, ip);
        LOG.info("evento=admin.fator_cadastrado admin={} ambiente={}", f.adminId(), settings.environment());
        return codes;
    }

    // ------------------------------------------------------------------ login

    public Issued login(String email, char[] password, String ip) {
        limits.adminRoutes(ip);
        String person = hmac.admin(email);
        limits.adminBeforeAuthentication(person, ip);
        if (email == null || email.length() > 254 || password == null || password.length > PasswordHasher.MAX_BYTES_LOGIN) {
            limits.adminFailure(person, ip);
            throw new ApiException(ApiError.UNAUTHENTICATED, "admin_login", null);
        }
        Optional<AdminRepository.LoginRow> row = repo.loginLookup(email);
        boolean ok;
        if (row.isPresent()) {
            ok = hasher.verify(password, row.get().passwordHash());
        } else {
            hasher.verifyDummy(password);
            ok = false;
        }
        String t = AdminTokens.issue(settings, instance());
        Optional<UUID> challenge = row.isPresent() ? repo.passwordResult(row.get().adminId(), ok, AdminTokens.hash(t), settings.environment())
                : Optional.empty();
        if (!ok || challenge.isEmpty()) {
            limits.adminFailure(person, ip);
            throw new ApiException(ApiError.UNAUTHENTICATED, "admin_login", null);
        }
        limits.adminSuccess(person, ip);
        return new Issued(t, 5 * 60);
    }

    public Issued mfa(String challengeToken, String code, String ip) {
        limits.adminRoutes(ip);
        String h = sessionHash(challengeToken);
        AdminRepository.Factor f = repo.factorFor(h, settings.environment(), false)
                .orElseThrow(() -> new ApiException(ApiError.ADMIN_SESSION_ENDED, "admin_desafio", null));
        String person = "id:" + f.adminId();
        limits.adminBeforeAuthentication(person, ip);
        OptionalLong step = verify(f, code);
        String t = AdminTokens.issue(settings, instance());
        Optional<UUID> session = step.isPresent() ? repo.mfaComplete(h, settings.environment(), f.factorId(), step.getAsLong(), AdminTokens.hash(t))
                : Optional.empty();
        if (session.isEmpty()) {
            if (step.isEmpty()) {
                repo.mfaFailed(h, settings.environment());
            }
            limits.adminFailure(person, ip);
            throw new ApiException(ApiError.UNAUTHENTICATED, "admin_codigo", null);
        }
        limits.adminSuccess(person, ip);
        LOG.info("evento=admin.login_concluido admin={} ambiente={}", f.adminId(), settings.environment());
        return new Issued(t, 8 * 3600);
    }

    public Issued recoveryCode(String challengeToken, String recoveryCode, String ip) {
        limits.adminRoutes(ip);
        String h = sessionHash(challengeToken);
        AdminRepository.Factor f = repo.factorFor(h, settings.environment(), false)
                .orElseThrow(() -> new ApiException(ApiError.ADMIN_SESSION_ENDED, "admin_desafio", null));
        String person = "id:" + f.adminId();
        limits.adminBeforeAuthentication(person, ip);
        String normalized = RecoveryCodes.normalize(recoveryCode);
        String t = AdminTokens.issue(settings, instance());
        Optional<UUID> session = normalized == null ? Optional.empty()
                : repo.recoveryCode(h, settings.environment(), RecoveryCodes.hash(normalized), AdminTokens.hash(t));
        if (session.isEmpty()) {
            if (normalized == null) {
                repo.mfaFailed(h, settings.environment());
            }
            limits.adminFailure(person, ip);
            throw new ApiException(ApiError.UNAUTHENTICATED, "admin_codigo_de_recuperacao", null);
        }
        limits.adminSuccess(person, ip);
        LOG.info("evento=admin.codigo_de_recuperacao admin={} ambiente={}", f.adminId(), settings.environment());
        return new Issued(t, 30 * 60);
    }

    // ------------------------------------------------------------------ sessao completa

    /**
     * Sessao COMPLETA da requisicao. {@code human}: a chamada e acao da pessoa (cabecalho do aplicativo) e renova a atividade;
     * consultas automaticas nao renovam. Ausente/vencida/de outro ambiente ou instancia: 401; ativacao ou restrita: 403.
     */
    public AdminRepository.Current requireFull(String token, boolean human, String route) {
        String h = sessionHash(token);
        AdminRepository.Current c = repo.current(h, settings.environment(), human)
                .orElseThrow(() -> new ApiException(ApiError.ADMIN_SESSION_ENDED, "admin_sessao", null));
        if (!c.full()) {
            repo.refused(h, settings.environment(), route, "cadastro_do_fator_pendente");
            throw new ApiException(ApiError.ADMIN_MFA_ENROLLMENT_REQUIRED, "admin_sessao_restrita", null);
        }
        return c;
    }

    /** Recusa por permissao (matriz D4): registra e responde 403. Usada pelas rotas das etapas seguintes. */
    public void requirePermission(String token, AdminRepository.Current c, String permission, String route) {
        if (!c.permissions().contains(permission)) {
            repo.refused(sessionHash(token), settings.environment(), route, "sem_permissao:" + permission);
            throw new ApiException(ApiError.ADMIN_PERMISSION_REQUIRED, "admin_permissao", null);
        }
    }

    public Instant stepUp(String token, String code, String ip) {
        limits.adminRoutes(ip);
        String h = sessionHash(token);
        AdminRepository.Current c = requireFull(token, true, "/auth/step-up");
        AdminRepository.Factor f = repo.factorFor(h, settings.environment(), false)
                .orElseThrow(() -> new ApiException(ApiError.ADMIN_SESSION_ENDED, "admin_sessao", null));
        String person = "id:" + c.adminId();
        limits.adminBeforeAuthentication(person, ip);
        OptionalLong step = verify(f, code);
        Optional<Instant> until = step.isPresent() ? repo.stepUp(h, settings.environment(), f.factorId(), step.getAsLong()) : Optional.empty();
        if (until.isEmpty()) {
            if (step.isEmpty()) {
                repo.mfaFailed(h, settings.environment());
            }
            limits.adminFailure(person, ip);
            throw new ApiException(ApiError.UNAUTHENTICATED, "admin_codigo", null);
        }
        limits.adminSuccess(person, ip);
        return until.get();
    }

    public void changePassword(String token, char[] current, char[] next, String ip) {
        String h = sessionHash(token);
        AdminRepository.Current c = requireFull(token, true, "/me/password");
        if (c.stepUpUntil() == null || !Instant.now().isBefore(c.stepUpUntil())) {
            throw new ApiException(ApiError.STEP_UP_REQUIRED, "admin_confirmacao_recente", null);
        }
        PasswordPolicy.enforce(next);
        String person = "id:" + c.adminId();
        limits.adminBeforeAuthentication(person, ip);
        String stored = repo.currentPasswordHash(h, settings.environment())
                .orElseThrow(() -> new ApiException(ApiError.ADMIN_SESSION_ENDED, "admin_sessao", null));
        if (current == null || current.length > PasswordHasher.MAX_BYTES_LOGIN || !hasher.verify(current, stored)) {
            limits.adminFailure(person, ip);
            throw ApiException.invalid("senha_atual");
        }
        String hash = hasher.generate(next);
        switch (repo.passwordChange(h, settings.environment(), hash)) {
            case "ok" -> LOG.info("evento=admin.senha_trocada admin={} ambiente={}", c.adminId(), settings.environment());
            case "confirmacao" -> throw new ApiException(ApiError.STEP_UP_REQUIRED, "admin_confirmacao_recente", null);
            default -> throw new ApiException(ApiError.ADMIN_SESSION_ENDED, "admin_sessao", null);
        }
    }

    /** Encerrar nunca depende de prazo, limitador ou permissao. */
    public void logout(String token) {
        if (token != null && AdminTokens.belongsHere(token, settings, instance())) {
            repo.end(AdminTokens.hash(token));
        }
    }

    // ------------------------------------------------------------------

    /** Hash do token, so se ele for DESTE ambiente e DESTA instancia; senao 401 sem consultar o banco. */
    /** Hash do token, so se ele for DESTE ambiente e DESTA instancia (consultas do {@link AdminUsersService}). */
    String sessionHashOf(String token) {
        return sessionHash(token);
    }

    private String sessionHash(String token) {
        if (!AdminTokens.belongsHere(token, settings, instance())) {
            throw new ApiException(ApiError.ADMIN_SESSION_ENDED, "admin_token_de_outro_destino", null);
        }
        return AdminTokens.hash(token);
    }

    private OptionalLong verify(AdminRepository.Factor f, String code) {
        byte[] secret = settings.cipher().decryptForAdmin(new SecretCipher.Encrypted(f.ciphertext(), f.nonce(), f.keyId()), instance(), f.adminId(),
                f.factorId());
        try {
            OptionalLong step = Totp.verify(secret, code, Instant.now());
            if (step.isPresent() && f.lastUsedStep() != null && step.getAsLong() <= f.lastUsedStep()) {
                return OptionalLong.empty();
            }
            return step;
        } finally {
            java.util.Arrays.fill(secret, (byte) 0);
        }
    }

    private String otpauthUri(String secretBase32, String email) {
        String issuer = "Nekkora Admin";
        String env = AdminSettings.PRODUCTION.equals(settings.environment()) ? "Producao" : "Desenvolvimento";
        String label = enc(issuer + " (" + env + "):" + email);
        return "otpauth://totp/" + label + "?secret=" + secretBase32 + "&issuer=" + enc(issuer + " (" + env + ")")
                + "&algorithm=SHA1&digits=6&period=30";
    }

    private static String enc(String s) {
        return URLEncoder.encode(s, StandardCharsets.UTF_8).replace("+", "%20");
    }

    /** Codigo de ativacao: 20 caracteres base32 (100 bits), com ou sem hifens e espacos; null se fora do formato. */
    static String normalizeActivation(String code) {
        if (code == null || code.length() > 64) {
            return null;
        }
        String n = code.replace("-", "").replace(" ", "").toUpperCase(Locale.ROOT);
        return n.matches("^[A-Z2-7]{20}$") ? n : null;
    }
}
