package com.nekkora.platform.adminapi;

import java.sql.SQLException;
import java.time.Instant;
import java.time.OffsetDateTime;
import java.util.Optional;
import java.util.UUID;
import java.util.function.BiConsumer;
import java.util.function.Supplier;

import org.springframework.jdbc.core.simple.JdbcClient;

import com.nekkora.core.db.IdentityTransactions;
import com.nekkora.core.db.IdentityTransactions.Mode;

import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;

/**
 * Leitura dos usuarios da Platform para o Nekkora Admin (083): so as funcoes {@code admin_users_metrics}, {@code admin_users_search}
 * e {@code admin_user_detail}, que reconferem DENTRO DO BANCO a sessao completa (instancia, ambiente, prazos) e a permissao do
 * administrador. A Platform nao le nenhuma tabela de cliente aqui; a busca e a ficha chegam montadas pelo banco, so com os campos
 * de suporte.
 *
 * <p>Sessao invalida: vazio (o banco nao lanca erro, para nao desfazer o registro de expiracao). Recusa do banco:
 * {@link Refused} ({@code 42501} sem permissao, {@code 22023} parametro invalido).
 */
public final class AdminUsersRepository {

    private static final JsonMapper JSON = JsonMapper.builder().build();

    public record Metrics(long registered, long active, long pending, long suspended, long closed, long accountsWithoutIdentity,
                          Instant computedAt) {
    }

    /** Recusa do banco (segunda barreira). */
    public static final class Refused extends RuntimeException {
        private static final long serialVersionUID = 1L;
        private final String sqlState;

        Refused(String sqlState, Throwable cause) {
            super("recusado pelo banco (" + sqlState + ")", cause);
            this.sqlState = sqlState;
        }

        public boolean permission() {
            return "42501".equals(sqlState);
        }
    }

    private final IdentityTransactions tx;

    public AdminUsersRepository(IdentityTransactions tx) {
        this.tx = tx;
    }

    public Optional<Metrics> metrics(String tokenHash, String env) {
        return call(() -> tx.preAuthentication(Mode.READ_WRITE, j -> j.sql("SELECT * FROM public.admin_users_metrics(?, ?)").params(tokenHash, env)
                .query((rs, n) -> new Metrics(rs.getLong("registered"), rs.getLong("active"), rs.getLong("pending"), rs.getLong("suspended"),
                        rs.getLong("closed"), rs.getLong("accounts_without_identity"),
                        rs.getObject("computed_at", OffsetDateTime.class).toInstant())).optional()));
    }

    /** Filtros da busca (nulos = sem filtro): situacao do cadastro, organizacao e situacao do vinculo nela. */
    public record Filters(Short status, UUID organization, Short linkStatus) {
        public static final Filters NONE = new Filters(null, null, null);
    }

    /** {@code {"total": n, "items": [...]}}; vazio = sessao invalida. */
    public Optional<JsonNode> search(String tokenHash, String env, String query, int page, int pageSize, Filters f) {
        return json(call(() -> tx.preAuthentication(Mode.READ_WRITE, j -> j.sql(
                "SELECT public.admin_users_search(?, ?, ?, ?, ?, ?::smallint, ?::uuid, ?::smallint)::text")
                .params(tokenHash, env, query, page, pageSize, f.status(), f.organization(), f.linkStatus()).query(String.class).single())));
    }

    /** {@code {"items": [{id, name, status}], "truncated": bool}}; vazio = sessao invalida. */
    public Optional<JsonNode> organizations(String tokenHash, String env) {
        return json(call(() -> tx.preAuthentication(Mode.READ_WRITE, j -> j.sql("SELECT public.admin_organizations_list(?, ?)::text")
                .params(tokenHash, env).query(String.class).single())));
    }

    /** Ficha montada no banco. Vazio = sessao invalida; {@link Detail#found()} falso = usuario inexistente (sem evento). */
    public Optional<Detail> detail(String tokenHash, String env, UUID identity, UUID operation) {
        return json(call(() -> tx.preAuthentication(Mode.READ_WRITE, j -> j.sql("SELECT public.admin_user_detail(?, ?, ?, ?)::text")
                .params(tokenHash, env, identity, operation).query(String.class).single())))
                .map(n -> new Detail(n.path("encontrado").asBoolean(false), n));
    }

    public record Detail(boolean found, JsonNode body) {
    }

    /**
     * Recuperacao de senha pelo suporte (084): {@code admin_password_recovery_start} e, NA MESMA transacao, {@code onIssued} com o
     * resultado quando um token novo foi emitido (a intencao de e-mail). Falha de {@code onIssued} desfaz tudo (token, evento e
     * registro). Vazio = sessao invalida.
     */
    public Optional<JsonNode> passwordRecovery(String tokenHash, String env, UUID identity, UUID operation, String ticket, String reason,
                                               String recoveryHash, int validitySeconds, UUID correlation, BiConsumer<JdbcClient, JsonNode> onIssued) {
        return json(call(() -> tx.preAuthentication(Mode.READ_WRITE, j -> {
            String t = j.sql("SELECT public.admin_password_recovery_start(?, ?, ?, ?, ?, ?, ?, ?, ?)::text")
                    .params(tokenHash, env, identity, operation, ticket, reason, recoveryHash, validitySeconds, correlation)
                    .query(String.class).single();
            JsonNode n = JSON.readTree(t);
            if (n.path("novo").asBoolean(false)) {
                onIssued.accept(j, n);
            }
            return t;
        })));
    }

    // ------------------------------------------------------------------ licencas (ADMIN-004, 085)

    public Optional<JsonNode> licenseOrganizations(String tokenHash, String env, String query) {
        return json(call(() -> tx.preAuthentication(Mode.READ_WRITE, j -> j.sql("SELECT public.admin_license_organizations(?, ?, ?)::text")
                .params(tokenHash, env, query).query(String.class).single())));
    }

    public Optional<JsonNode> licenseList(String tokenHash, String env, UUID organization) {
        return json(call(() -> tx.preAuthentication(Mode.READ_WRITE, j -> j.sql("SELECT public.admin_license_list(?, ?, ?)::text")
                .params(tokenHash, env, organization).query(String.class).single())));
    }

    /**
     * A concessao, numa transacao: {"confirmacao": false}, {"recusa": ...}, {"conflito": true} ou o resultado (novo ou repetido).
     * Vazio = sessao invalida. 55000 (organizacao mudou durante a gravacao) sai como excecao: nada foi gravado.
     */
    public Optional<JsonNode> licenseGrant(String tokenHash, String env, UUID organization, UUID operation, int quantity, int months, String reason) {
        return json(call(() -> tx.preAuthentication(Mode.READ_WRITE, j -> j.sql(
                "SELECT public.admin_license_grant(?, ?, ?, ?, ?, ?, ?, NULL)::text")
                .params(tokenHash, env, organization, operation, quantity, months, reason).query(String.class).single())));
    }

    public Optional<JsonNode> licenseGrantResult(String tokenHash, String env, UUID operation) {
        return json(call(() -> tx.preAuthentication(Mode.READ_WRITE, j -> j.sql("SELECT public.admin_license_grant_result(?, ?, ?)::text")
                .params(tokenHash, env, operation).query(String.class).single())));
    }

    /**
     * O encerramento de uma licenca, numa transacao: {"confirmacao": false}, {"recusa": ...}, {"conflito": true} ou o resultado (novo ou
     * repetido). Vazio = sessao invalida. 55000 (encerrada por outro caminho durante a gravacao) sai como excecao: nada foi gravado.
     */
    public Optional<JsonNode> licenseEnd(String tokenHash, String env, UUID organization, UUID license, UUID operation, String reason) {
        return json(call(() -> tx.preAuthentication(Mode.READ_WRITE, j -> j.sql(
                "SELECT public.admin_license_end(?, ?, ?, ?, ?, ?, NULL)::text")
                .params(tokenHash, env, organization, license, operation, reason).query(String.class).single())));
    }

    public Optional<JsonNode> licenseEndResult(String tokenHash, String env, UUID operation) {
        return json(call(() -> tx.preAuthentication(Mode.READ_WRITE, j -> j.sql("SELECT public.admin_license_end_result(?, ?, ?)::text")
                .params(tokenHash, env, operation).query(String.class).single())));
    }

    // ------------------------------------------------------------------ aprovacao de organizacoes (ADMIN-005, 087)

    /**
     * A aprovacao, numa transacao: {"confirmacao": false}, {"recusa": ...}, {"conflito": true} ou o resultado (novo ou repetido).
     * Vazio = sessao invalida. 55000 (a organizacao deixou de ser elegivel sob a trava) sai como excecao: nada foi gravado.
     */
    public Optional<JsonNode> organizationApprove(String tokenHash, String env, UUID organization, UUID operation, String reason) {
        return json(call(() -> tx.preAuthentication(Mode.READ_WRITE, j -> j.sql("SELECT public.admin_org_approve(?, ?, ?, ?, ?, NULL)::text")
                .params(tokenHash, env, organization, operation, reason).query(String.class).single())));
    }

    public Optional<JsonNode> organizationApprovalResult(String tokenHash, String env, UUID operation) {
        return json(call(() -> tx.preAuthentication(Mode.READ_WRITE, j -> j.sql("SELECT public.admin_org_approval_result(?, ?, ?)::text")
                .params(tokenHash, env, operation).query(String.class).single())));
    }

    static String sqlStateOf(Throwable t) {
        return sqlState(t);
    }

    private static Optional<JsonNode> json(String text) {
        JsonNode n = JSON.readTree(text);
        if (!n.path("sessao").asBoolean(false)) {
            return Optional.empty();
        }
        return Optional.of(n);
    }

    private static <T> T call(Supplier<T> s) {
        try {
            return s.get();
        } catch (RuntimeException e) {
            String state = sqlState(e);
            if ("42501".equals(state) || "22023".equals(state)) {
                throw new Refused(state, e);
            }
            throw e;
        }
    }

    private static String sqlState(Throwable t) {
        for (Throwable c = t; c != null; c = c.getCause()) {
            if (c instanceof SQLException s && s.getSQLState() != null) {
                return s.getSQLState();
            }
        }
        return null;
    }
}
