package com.nekkora.platform.adminapi;

import java.sql.ResultSet;
import java.sql.SQLException;
import java.time.Instant;
import java.time.OffsetDateTime;
import java.util.Arrays;
import java.util.List;
import java.util.Optional;
import java.util.UUID;

import org.springframework.jdbc.core.simple.JdbcClient;

import com.nekkora.core.db.IdentityTransactions;
import com.nekkora.core.db.IdentityTransactions.Mode;

/**
 * Unico acesso da Platform aos dados administrativos (086): so as funcoes {@code admin_*} que a migration concede a
 * {@code nekkora_platform}; nenhuma tabela. Cada metodo e UMA transacao sem contexto de organizacao ou identidade (a guarda de
 * {@link IdentityTransactions#preAuthentication} recusa contexto vazado). As funcoes reconferem tipo, prazo, ambiente e instancia
 * da sessao e o estado do administrador: o servico nao decide nada disso sozinho.
 */
public final class AdminRepository {

    /** Sessao corrente. kind: 1 ativacao, 3 completa, 4 restrita de recuperacao. */
    public record Current(UUID sessionId, UUID adminId, short kind, String email, String displayName, List<String> permissions,
                          Instant createdAt, Instant expiresAt, Instant idleExpiresAt, Instant stepUpUntil) {
        public boolean full() {
            return kind == 3;
        }
    }

    public record Factor(UUID factorId, UUID adminId, byte[] ciphertext, byte[] nonce, String keyId, Long lastUsedStep) {
    }

    public record LoginRow(UUID adminId, String passwordHash) {
    }

    private final IdentityTransactions tx;

    public AdminRepository(IdentityTransactions tx) {
        this.tx = tx;
    }

    public UUID instanceId() {
        return tx.preAuthentication(Mode.READ_ONLY, j -> j.sql("SELECT public.admin_instance_id()").query(UUID.class).single());
    }

    public Optional<UUID> activationBegin(String email, String codeHash, String tokenHash, String env) {
        return uuid("SELECT public.admin_activation_begin(?, ?, ?, ?)", email, codeHash, tokenHash, env);
    }

    public boolean setPassword(String tokenHash, String env, String passwordHash) {
        return bool("SELECT public.admin_activation_set_password(?, ?, ?)", tokenHash, env, passwordHash);
    }

    public Optional<Current> current(String tokenHash, String env, boolean human) {
        return tx.preAuthentication(Mode.READ_WRITE, j -> j.sql("SELECT * FROM public.admin_session_current(?, ?, ?)")
                .params(tokenHash, env, human).query((rs, n) -> new Current(rs.getObject("session_id", UUID.class),
                        rs.getObject("admin_id", UUID.class), rs.getShort("kind"), rs.getString("email"), rs.getString("display_name"),
                        texts(rs, "permissions"), instant(rs, "created_at"), instant(rs, "expires_at"), instant(rs, "idle_expires_at"),
                        instant(rs, "step_up_until"))).optional());
    }

    /** Fator pendente gravado; devolve o e-mail do administrador (rotulo do autenticador) ou vazio se a sessao nao serve. */
    public Optional<String> enrollBegin(String tokenHash, String env, UUID factor, byte[] ciphertext, byte[] nonce, String keyId) {
        return tx.preAuthentication(Mode.READ_WRITE, j -> j.sql(nonNull("SELECT public.admin_mfa_enroll_begin(?, ?, ?, ?, ?, ?)"))
                .params(tokenHash, env, factor, ciphertext, nonce, keyId).query(String.class).optional());
    }

    public Optional<Factor> factorFor(String tokenHash, String env, boolean pending) {
        return tx.preAuthentication(Mode.READ_WRITE, j -> j.sql("SELECT * FROM public.admin_mfa_factor_for(?, ?, ?)").params(tokenHash, env, pending)
                .query((rs, n) -> new Factor(rs.getObject("factor_id", UUID.class), rs.getObject("admin_id", UUID.class), rs.getBytes("ciphertext"),
                        rs.getBytes("nonce"), rs.getString("key_id"), (Long) rs.getObject("last_used_step"))).optional());
    }

    public boolean enrollConfirm(String tokenHash, String env, UUID factor, long step, List<String> recoveryHashes) {
        return bool("SELECT public.admin_mfa_enroll_confirm(?, ?, ?, ?, string_to_array(?, ','))", tokenHash, env, factor, step,
                String.join(",", recoveryHashes));
    }

    public Optional<LoginRow> loginLookup(String email) {
        return tx.preAuthentication(Mode.READ_ONLY, j -> j.sql("SELECT admin_id, password_hash FROM public.admin_login_lookup(?)").param(email)
                .query((rs, n) -> new LoginRow(rs.getObject(1, UUID.class), rs.getString(2))).optional());
    }

    public Optional<UUID> passwordResult(UUID admin, boolean accepted, String tokenHash, String env) {
        return uuid("SELECT public.admin_login_password_result(?, ?, ?, ?)", admin, accepted, tokenHash, env);
    }

    public Optional<UUID> mfaComplete(String challengeHash, String env, UUID factor, long step, String tokenHash) {
        return uuid("SELECT public.admin_login_mfa_complete(?, ?, ?, ?, ?)", challengeHash, env, factor, step, tokenHash);
    }

    public void mfaFailed(String tokenHash, String env) {
        tx.preAuthentication(Mode.READ_WRITE, j -> j.sql("SELECT 1 FROM (SELECT public.admin_mfa_failed(?, ?)) r").params(tokenHash, env)
                .query(Integer.class).list());
    }

    public Optional<UUID> recoveryCode(String challengeHash, String env, String codeHash, String tokenHash) {
        return uuid("SELECT public.admin_login_recovery_code(?, ?, ?, ?)", challengeHash, env, codeHash, tokenHash);
    }

    public Optional<Instant> stepUp(String tokenHash, String env, UUID factor, long step) {
        return tx.preAuthentication(Mode.READ_WRITE, j -> j.sql(nonNull("SELECT public.admin_step_up(?, ?, ?, ?)"))
                .params(tokenHash, env, factor, step).query(OffsetDateTime.class).optional().map(OffsetDateTime::toInstant));
    }

    public Optional<String> currentPasswordHash(String tokenHash, String env) {
        return tx.preAuthentication(Mode.READ_WRITE, j -> j.sql(nonNull("SELECT public.admin_password_current_hash(?, ?)"))
                .params(tokenHash, env).query(String.class).optional());
    }

    /** {@code ok}, {@code confirmacao} (sem confirmacao recente) ou {@code sessao} (sessao nao serve). */
    public String passwordChange(String tokenHash, String env, String newHash) {
        return tx.preAuthentication(Mode.READ_WRITE, j -> j.sql("SELECT public.admin_password_change(?, ?, ?)").params(tokenHash, env, newHash)
                .query(String.class).single());
    }

    public boolean end(String tokenHash) {
        return bool("SELECT public.admin_session_end(?)", tokenHash);
    }

    public void refused(String tokenHash, String env, String route, String reason) {
        tx.preAuthentication(Mode.READ_WRITE, j -> j.sql("SELECT 1 FROM (SELECT public.admin_access_refused(?, ?, ?, ?)) r")
                .params(tokenHash, env, route, reason).query(Integer.class).list());
    }

    // ------------------------------------------------------------------

    private Optional<UUID> uuid(String sql, Object... params) {
        return tx.preAuthentication(Mode.READ_WRITE, j -> j.sql(nonNull(sql)).params(params).query(UUID.class).optional());
    }

    /** "SELECT f(...)" -> so a linha com valor: funcao que devolve nulo vira Optional vazio. */
    private static String nonNull(String select) {
        return "SELECT v FROM (" + select + " AS v) r WHERE v IS NOT NULL";
    }

    private boolean bool(String sql, Object... params) {
        return tx.preAuthentication(Mode.READ_WRITE, (JdbcClient j) -> j.sql(nonNull(sql)).params(params).query(Boolean.class).optional())
                .orElse(false);
    }

    private static Instant instant(ResultSet rs, String col) throws SQLException {
        OffsetDateTime t = rs.getObject(col, OffsetDateTime.class);
        return t == null ? null : t.toInstant();
    }

    private static List<String> texts(ResultSet rs, String col) throws SQLException {
        java.sql.Array a = rs.getArray(col);
        return a == null ? List.of() : Arrays.asList((String[]) a.getArray());
    }
}
