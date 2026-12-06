package com.nekkora.platform.adminapi;

import static org.assertj.core.api.Assertions.assertThat;

import java.net.URI;
import java.net.http.HttpRequest;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.util.List;
import java.util.UUID;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.springframework.boot.test.system.CapturedOutput;
import org.springframework.boot.test.system.OutputCaptureExtension;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;

import com.nekkora.core.testsupport.BrowserClient;
import com.nekkora.core.token.Tokens;
import com.nekkora.platform.mail.MailSender;

/**
 * NEKKORA-ADMIN-003: recuperacao de senha de cliente INICIADA PELO SUPORTE (088), pela API real e o banco real, com a chave do
 * suporte LIGADA e o "esqueci a senha" publico DESLIGADO (D9): o link emitido pelo suporte funciona e o pedido publico continua
 * fechado. Confere permissao, confirmacao recente, chamado, justificativa, auditoria, idempotencia por operacao (falha de rede nao
 * reenvia), link vencido, reutilizacao, pessoa sem e-mail verificado e as sessoes do cliente mantidas ate a confirmacao.
 */
@ExtendWith(OutputCaptureExtension.class)
class AdminRecoveryIT extends AdminTestSupport {

    private static final String CONFIRM = "/api/v1/auth/password-reset/confirm";
    private static final String REQUEST = "/api/v1/auth/password-reset/request";
    private static final String SENHA = "Senha#Cliente-Antiga1";
    private static final String NOVA = "Senha#Cliente-Nova22";
    private static final String STEP_UP = "{\"error\":\"forbidden\",\"reason\":\"step_up_required\"}";
    private static final String PERMISSION = "{\"error\":\"forbidden\",\"reason\":\"admin_permission_required\"}";

    @DynamicPropertySource
    static void recovery(DynamicPropertyRegistry r) {
        r.add("nekkora.entrada-geral.enabled", () -> "true");
        r.add("nekkora.admin.recuperacao-senha.enabled", () -> "true");
        r.add("nekkora.recuperacao-senha.enabled", () -> "false");
    }

    // ------------------------------------------------------------------ apoio

    /** Identidade ACTIVE com e-mail verificado e senha, criada direto no banco (o cadastro esta desligado neste contexto). */
    private static UUID clienteAtivo(String email) {
        UUID id = UUID.randomUUID();
        exec("INSERT INTO identities (identity_id, email, display_name, status) VALUES (?, ?, 'Cliente Sintetico', 1)", id, email);
        exec("UPDATE identities SET email_verified_at = now(), status = 2 WHERE identity_id = ?", id);
        exec("INSERT INTO identity_credentials (identity_id, password_hash) VALUES (?, ?)", id, HASHER.generate(SENHA.toCharArray()));
        return id;
    }

    private static String emailCliente() {
        return "cli-" + UUID.randomUUID().toString().substring(0, 10) + "@cliente.test";
    }

    private BrowserClient clienteLogado(String email) {
        BrowserClient b = browser();
        fetchPreAuthCsrf(b);
        BrowserClient.Response r = b.post("/api/v1/auth/login", "{\"email\":\"" + email + "\",\"password\":\"" + SENHA + "\"}");
        assertThat(r.field("status")).as(r.body()).isEqualTo("authenticated");
        b.csrf = r.field("csrfToken");
        assertThat(b.get("/api/v1/me/session").status()).isEqualTo(200);
        return b;
    }

    private static Res iniciar(App a, UUID usuario, String operacao, String chamado, String justificativa) {
        HttpRequest.Builder b = HttpRequest.newBuilder(URI.create("http://localhost:" + a.basePort
                + AdminController.USER_PASSWORD_RECOVERY.replace("{id}", usuario.toString())))
                .header("Content-Type", "application/json")
                .POST(HttpRequest.BodyPublishers.ofString("{\"ticket\":" + (chamado == null ? "null" : "\"" + chamado + "\"") + ",\"reason\":"
                        + (justificativa == null ? "null" : "\"" + justificativa + "\"") + "}"));
        if (operacao != null) {
            b.header(AdminController.OPERATION_HEADER, operacao);
        }
        return a.send(b);
    }

    private static Res iniciar(App a, UUID usuario, String operacao) {
        return iniciar(a, usuario, operacao, "CH-2026-0042", "Cliente pediu ajuda pelo canal de suporte com o e-mail cadastrado");
    }

    private List<com.nekkora.platform.PlatformTestBase.SentMessage> mails(String email) {
        return testMail.sent.stream().filter(m -> email.equalsIgnoreCase(m.recipient())).toList();
    }

    private long linksDoSuporte(String email) {
        return mails(email).stream().filter(m -> m.kind() == MailSender.Kind.PASSWORD_RECOVERY_SUPPORT).count();
    }

    private static long tokens(UUID identity) {
        return Long.parseLong(value("SELECT count(*) FROM identity_email_tokens WHERE identity_id = ? AND purpose = 2", identity));
    }

    private static long registros(UUID admin) {
        return Long.parseLong(value("SELECT count(*) FROM admin_events WHERE admin_id = ? AND event_type = 'recuperacao_senha_iniciada'", admin));
    }

    private BrowserClient.Response confirmar(String token, String senha) {
        BrowserClient b = browser();
        fetchPreAuthCsrf(b);
        return b.post(CONFIRM, "{\"token\":\"" + token + "\",\"newPassword\":\"" + senha + "\"}");
    }

    private static void semTriggers(String sql, Object... params) throws Exception {
        try (Connection c = DB.connectAsSuperuser()) {
            c.setAutoCommit(false);
            try (PreparedStatement ps = c.prepareStatement("SET LOCAL session_replication_role = replica")) {
                ps.execute();
            }
            try (PreparedStatement ps = c.prepareStatement(sql)) {
                for (int i = 0; i < params.length; i++) {
                    ps.setObject(i + 1, params[i]);
                }
                ps.execute();
            }
            c.commit();
        }
    }

    // ------------------------------------------------------------------ fluxo

    @Test
    void linkSoParaOEmailVerificadoSessoesContinuamAteAConfirmacaoComAPublicaDesligada(CapturedOutput out) throws Exception {
        String email = emailCliente();
        UUID cliente = clienteAtivo(email);
        BrowserClient sessao = clienteLogado(email);
        Active adm = newActiveAdmin(List.of("admin.users.read", "admin.access.password"));
        App a = login(adm);
        String op = UUID.randomUUID().toString();

        Res r = iniciar(a, cliente, op);
        assertThat(r.status()).as(r.body()).isEqualTo(200);
        assertThat(r.field("status")).isEqualTo("issued");
        assertThat(r.body()).doesNotContain(email).doesNotContain("token").doesNotContain("link");
        // um e-mail, so para o endereco verificado, com o token cujo HASH esta no banco (proposito 2, 30 min)
        assertThat(linksDoSuporte(email)).isEqualTo(1);
        String token = mails(email).stream().filter(m -> m.kind() == MailSender.Kind.PASSWORD_RECOVERY_SUPPORT).findFirst().orElseThrow().token();
        assertThat(value("SELECT count(*) FROM identity_email_tokens WHERE identity_id = ? AND purpose = 2 AND token_hash = ? AND target_email = ?"
                + " AND expires_at BETWEEN created_at + interval '29 minutes' AND created_at + interval '31 minutes' AND consumed_at IS NULL", cliente,
                Tokens.sha256Hex(token), email)).isEqualTo("1");
        assertThat(value("SELECT count(*) FROM identity_events WHERE identity_id = ? AND event_type = 24", cliente)).isEqualTo("1");
        // auditoria: administrador, sessao, ambiente, chamado, justificativa, usuario e operacao; nada do e-mail nem do token
        assertThat(value("SELECT environment || '|' || source || '|' || ticket || '|' || (session_id IS NOT NULL) || '|' || (detail ->> 'usuario') || '|'"
                + " || (detail ->> 'operacao') FROM admin_events WHERE admin_id = ? AND event_type = 'recuperacao_senha_iniciada'", adm.id()))
                .isEqualTo("desenvolvimento|api|CH-2026-0042|true|" + cliente + "|" + op);
        assertThat(value("SELECT reason FROM admin_events WHERE admin_id = ? AND event_type = 'recuperacao_senha_iniciada'", adm.id()))
                .isEqualTo("Cliente pediu ajuda pelo canal de suporte com o e-mail cadastrado");
        assertThat(value("SELECT count(*) FROM admin_events WHERE detail::text ILIKE ? OR detail::text ILIKE ?", "%" + email + "%", "%" + token + "%"))
                .isEqualTo("0");

        // iniciar NAO interrompe o acesso atual (D9): a sessao do cliente continua, a senha antiga continua valendo
        assertThat(sessao.get("/api/v1/me/session").status()).isEqualTo(200);
        // o "esqueci a senha" publico continua fechado; o link do suporte funciona
        BrowserClient pub = browser();
        fetchPreAuthCsrf(pub);
        assertThat(pub.post(REQUEST, "{\"email\":\"" + email + "\"}").status()).isEqualTo(404);
        BrowserClient.Response c = confirmar(token, NOVA);
        assertThat(c.status()).as(c.body()).isEqualTo(204);
        // na confirmacao: sessoes encerradas, aviso de senha alterada, senha nova vale
        assertThat(sessao.get("/api/v1/me/session").status()).isEqualTo(401);
        assertThat(value("SELECT count(*) FROM identity_sessions WHERE identity_id = ? AND revoked_at IS NULL", cliente)).isEqualTo("0");
        assertThat(mails(email).stream().filter(m -> m.kind() == MailSender.Kind.NOTICE_PASSWORD_CHANGED).count()).isEqualTo(1);
        // reutilizacao recusada
        assertThat(confirmar(token, "Senha#Outra-Tentativa3").status()).as("uso unico").isEqualTo(400);

        // nada sensivel no log: token, e-mail, chamado, justificativa
        assertThat(out.getAll()).doesNotContain(token).doesNotContain(email).doesNotContain("CH-2026-0042")
                .doesNotContain("canal de suporte com o e-mail");
    }

    @Test
    void repetirAMesmaOperacaoNaoReenviaEOutraPessoaERecusada() {
        String email = emailCliente();
        UUID cliente = clienteAtivo(email);
        Active adm = newActiveAdmin(List.of("admin.access.password"));
        App a = login(adm);
        String op = UUID.randomUUID().toString();

        Res r1 = iniciar(a, cliente, op);
        assertThat(r1.status()).as(r1.body()).isEqualTo(200);
        String evento = r1.field("event");
        // a resposta "se perdeu": o aplicativo repete com a MESMA operacao
        Res r2 = iniciar(a, cliente, op);
        assertThat(r2.status()).isEqualTo(200);
        assertThat(r2.field("status")).isEqualTo("already_issued");
        assertThat(r2.field("event")).isEqualTo(evento);
        assertThat(r2.field("ticket")).isEqualTo("CH-2026-0042");
        assertThat(linksDoSuporte(email)).as("sem envio duplicado").isEqualTo(1);
        assertThat(tokens(cliente)).isEqualTo(1);
        assertThat(registros(adm.id())).isEqualTo(1);
        // a repeticao vale mesmo com a confirmacao recente vencida (nada novo acontece)
        exec("UPDATE admin_sessions SET step_up_at = now() - interval '10 minutes' WHERE admin_id = ? AND ended_at IS NULL", adm.id());
        assertThat(iniciar(a, cliente, op).field("status")).isEqualTo("already_issued");
        exec("UPDATE admin_sessions SET step_up_at = now() WHERE admin_id = ? AND ended_at IS NULL", adm.id());

        // a mesma operacao para outra pessoa: recusada, nada emitido
        String outro = emailCliente();
        UUID cliente2 = clienteAtivo(outro);
        assertThat(iniciar(a, cliente2, op).status()).isEqualTo(400);
        assertThat(tokens(cliente2)).isZero();
        assertThat(linksDoSuporte(outro)).isZero();

        // um pedido NOVO (outra operacao) emite outro link e revoga o anterior
        Res r3 = iniciar(a, cliente, UUID.randomUUID().toString());
        assertThat(r3.field("status")).isEqualTo("issued");
        assertThat(linksDoSuporte(email)).isEqualTo(2);
        assertThat(value("SELECT count(*) FROM identity_email_tokens WHERE identity_id = ? AND purpose = 2 AND revoked_at IS NULL AND consumed_at IS NULL",
                cliente)).isEqualTo("1");
        String primeiro = mails(email).get(0).token();
        assertThat(confirmar(primeiro, NOVA).status()).as("link anterior revogado").isEqualTo(400);
    }

    @Test
    void chamadoEmBrancoGeraSupSequencialSoQuandoOLinkEEmitido(CapturedOutput out) {
        String email = emailCliente();
        UUID cliente = clienteAtivo(email);
        Active adm = newActiveAdmin(List.of("admin.access.password"));
        App a = login(adm);
        String just = "Cliente pediu ajuda pelo canal de suporte com o e-mail cadastrado";

        String op1 = UUID.randomUUID().toString();
        Res r1 = iniciar(a, cliente, op1, null, just);
        assertThat(r1.status()).as(r1.body()).isEqualTo(200);
        String t1 = r1.field("ticket");
        assertThat(t1).matches("SUP-[0-9]+");
        long n1 = Long.parseLong(t1.substring(4));
        assertThat(value("SELECT ticket FROM admin_events WHERE event_type = 'recuperacao_senha_iniciada' AND detail ->> 'operacao' = ?", op1)).isEqualTo(t1);

        // repeticao da mesma operacao: o mesmo chamado, nenhum numero novo
        Res r2 = iniciar(a, cliente, op1, null, just);
        assertThat(r2.field("status")).isEqualTo("already_issued");
        assertThat(r2.field("ticket")).isEqualTo(t1);

        // recusas nao gastam numero: pessoa pendente, sem confirmacao recente, chamado reservado
        UUID p = UUID.randomUUID();
        exec("INSERT INTO identities (identity_id, email, display_name, status) VALUES (?, ?, 'Cadastro Pendente', 1)", p, emailCliente());
        assertThat(iniciar(a, p, UUID.randomUUID().toString(), null, just).status()).isEqualTo(409);
        exec("UPDATE admin_sessions SET step_up_at = now() - interval '6 minutes' WHERE admin_id = ? AND ended_at IS NULL", adm.id());
        assertThat(iniciar(a, cliente, UUID.randomUUID().toString(), "  ", just)).isEqualTo(new Res(403, STEP_UP));
        exec("UPDATE admin_sessions SET step_up_at = now() WHERE admin_id = ? AND ended_at IS NULL", adm.id());

        // chamado informado: vale o texto e nao gasta numero
        Res rm = iniciar(a, cliente, UUID.randomUUID().toString(), "EXT-4471", just);
        assertThat(rm.field("ticket")).isEqualTo("EXT-4471");

        // o proximo gerado e o seguinte da sequencia (em branco = so espacos tambem gera)
        Res r3 = iniciar(a, cliente, UUID.randomUUID().toString(), "  ", just);
        assertThat(r3.status()).as(r3.body()).isEqualTo(200);
        assertThat(r3.field("ticket")).isEqualTo("SUP-" + (n1 + 1));
        assertThat(out.getAll()).doesNotContain(t1).doesNotContain("SUP-" + (n1 + 1)).doesNotContain("EXT-4471");
    }

    @Test
    void linkVencidoERecusadoSemTrocarASenha() throws Exception {
        String email = emailCliente();
        UUID cliente = clienteAtivo(email);
        App a = login(newActiveAdmin(List.of("admin.access.password")));
        assertThat(iniciar(a, cliente, UUID.randomUUID().toString()).status()).isEqualTo(200);
        String token = mails(email).get(0).token();
        String hashAntes = value("SELECT password_hash FROM identity_credentials WHERE identity_id = ?", cliente);
        semTriggers("UPDATE identity_email_tokens SET created_at = created_at - interval '1 hour', expires_at = expires_at - interval '1 hour'"
                + " WHERE token_hash = ?", Tokens.sha256Hex(token));
        assertThat(confirmar(token, NOVA).status()).as("vencido").isEqualTo(400);
        assertThat(value("SELECT password_hash FROM identity_credentials WHERE identity_id = ?", cliente)).isEqualTo(hashAntes);
        assertThat(value("SELECT count(*) FROM identity_email_tokens WHERE token_hash = ? AND consumed_at IS NULL", Tokens.sha256Hex(token))).isEqualTo("1");
    }

    @Test
    void semEmailVerificadoSuspensaOuInexistenteNaoEmiteNemRegistra() {
        Active adm = newActiveAdmin(List.of("admin.access.password"));
        App a = login(adm);
        String pendente = emailCliente();
        UUID p = UUID.randomUUID();
        exec("INSERT INTO identities (identity_id, email, display_name, status) VALUES (?, ?, 'Cadastro Pendente', 1)", p, pendente);
        Res r = iniciar(a, p, UUID.randomUUID().toString());
        assertThat(r.status()).isEqualTo(409);
        assertThat(r.body()).isEqualTo("{\"error\":\"conflict\",\"reason\":\"admin_recovery_email_unverified\"}");

        String suspensa = emailCliente();
        UUID s = clienteAtivo(suspensa);
        exec("UPDATE identities SET status = 3 WHERE identity_id = ?", s);
        Res rs = iniciar(a, s, UUID.randomUUID().toString());
        assertThat(rs.status()).isEqualTo(409);
        assertThat(rs.body()).isEqualTo("{\"error\":\"conflict\",\"reason\":\"admin_recovery_account_inactive\"}");

        // ativa e verificada, mas SEM senha cadastrada: a confirmacao (020) recusaria sempre -> nao envia
        String semSenha = emailCliente();
        UUID ss = UUID.randomUUID();
        exec("INSERT INTO identities (identity_id, email, display_name, status) VALUES (?, ?, 'Sem Senha', 1)", ss, semSenha);
        exec("UPDATE identities SET email_verified_at = now(), status = 2 WHERE identity_id = ?", ss);
        Res rss = iniciar(a, ss, UUID.randomUUID().toString());
        assertThat(rss.status()).isEqualTo(409);
        assertThat(rss.body()).isEqualTo("{\"error\":\"conflict\",\"reason\":\"admin_recovery_no_password\"}");

        assertThat(iniciar(a, UUID.randomUUID(), UUID.randomUUID().toString()).status()).isEqualTo(404);
        assertThat(tokens(p) + tokens(s) + tokens(ss)).isZero();
        assertThat(linksDoSuporte(pendente) + linksDoSuporte(suspensa) + linksDoSuporte(semSenha)).isZero();
        assertThat(registros(adm.id())).isZero();
    }

    @Test
    void permissaoConfirmacaoRecenteEParametros() {
        String email = emailCliente();
        UUID cliente = clienteAtivo(email);
        // so consulta: recusado (403) e registrado como acesso recusado
        Active consulta = newActiveAdmin(List.of("admin.users.read", "admin.metrics.read"));
        App c = login(consulta);
        assertThat(iniciar(c, cliente, UUID.randomUUID().toString())).isEqualTo(new Res(403, PERMISSION));
        assertThat(value("SELECT count(*) FROM admin_events WHERE admin_id = ? AND event_type = 'acesso_recusado'", consulta.id())).isEqualTo("1");

        Active adm = newActiveAdmin(List.of("admin.access.password"));
        App a = login(adm);
        // confirmacao recente vencida: 403 step_up_required, nada emitido
        exec("UPDATE admin_sessions SET step_up_at = now() - interval '6 minutes' WHERE admin_id = ? AND ended_at IS NULL", adm.id());
        assertThat(iniciar(a, cliente, UUID.randomUUID().toString())).isEqualTo(new Res(403, STEP_UP));
        assertThat(tokens(cliente)).isZero();
        exec("UPDATE admin_sessions SET step_up_at = now() WHERE admin_id = ? AND ended_at IS NULL", adm.id());

        // justificativa e operacao obrigatorias; chamado informado validado; SUP-<numero> e reservado a sequencia
        assertThat(iniciar(a, cliente, null).status()).isEqualTo(400);
        assertThat(iniciar(a, cliente, "nao-e-uuid").status()).isEqualTo(400);
        assertThat(iniciar(a, cliente, UUID.randomUUID().toString(), null, null).status()).isEqualTo(400);
        assertThat(iniciar(a, cliente, UUID.randomUUID().toString(), "SUP-12", "Justificativa suficiente").status()).isEqualTo(400);
        assertThat(iniciar(a, cliente, UUID.randomUUID().toString(), "sup-7", "Justificativa suficiente").status()).isEqualTo(400);
        assertThat(iniciar(a, cliente, UUID.randomUUID().toString(), "C", "Justificativa suficiente").status()).isEqualTo(400);
        assertThat(iniciar(a, cliente, UUID.randomUUID().toString(), "CH-1", "curta").status()).isEqualTo(400);
        assertThat(iniciar(a, cliente, UUID.randomUUID().toString(), "x".repeat(65), "Justificativa suficiente").status()).isEqualTo(400);
        assertThat(iniciar(a, cliente, UUID.randomUUID().toString(), "CH-1", "j".repeat(501)).status()).isEqualTo(400);
        assertThat(tokens(cliente)).isZero();
        assertThat(registros(adm.id())).isZero();
        // sem sessao administrativa
        assertThat(iniciar(new App(), cliente, UUID.randomUUID().toString()).status()).isEqualTo(401);
    }
}
