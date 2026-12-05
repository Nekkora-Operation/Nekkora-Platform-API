package com.nekkora.platform.adminapi;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.net.URI;
import java.net.http.HttpRequest;
import java.sql.Connection;
import java.sql.Statement;
import java.util.ArrayList;
import java.util.List;
import java.util.UUID;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.springframework.boot.test.system.CapturedOutput;
import org.springframework.boot.test.system.OutputCaptureExtension;

import com.nekkora.core.testsupport.BrowserClient;
import com.nekkora.platform.auth.crypto.Base32;

/**
 * NEKKORA-ADMIN-001, E1: identidade, autenticacao e sessoes administrativas contra a Platform REAL (PostgreSQL 16 e Redis reais,
 * migrations aplicadas no modelo do migrador). Simulado: so o relogio, quando um teste recua datas de uma sessao (declarado).
 */
@ExtendWith(OutputCaptureExtension.class)
class AdminAuthIT extends AdminTestSupport {

    private static final String SESSION_ENDED = "{\"error\":\"unauthenticated\",\"reason\":\"admin_session_ended\"}";

    // ------------------------------------------------------------------ ativacao

    @Test
    void ativacaoCompletaComCodigoDeUsoUnicoESemFuncaoAntesDoFator() {
        Provisioned p = provision(uniqueEmail("ativ"), List.of("admin.metrics.read"));
        App a = new App();

        // codigo errado, e-mail inexistente e codigo fora do formato: a mesma resposta
        Res wrong = a.post(AdminController.ACTIVATION, json("email", p.email(), "activationCode", newActivationCode()));
        Res unknown = a.post(AdminController.ACTIVATION, json("email", uniqueEmail("ninguem"), "activationCode", newActivationCode()));
        Res malformed = a.post(AdminController.ACTIVATION, json("email", p.email(), "activationCode", "123"));
        assertThat(wrong.status()).isEqualTo(401);
        assertThat(unknown).isEqualTo(new Res(401, wrong.body()));
        assertThat(malformed).isEqualTo(new Res(401, wrong.body()));

        Res ok = a.post(AdminController.ACTIVATION, json("email", p.email().toUpperCase(), "activationCode", p.activationCode().toLowerCase()));
        assertThat(ok.status()).isEqualTo(200);
        a.token = ok.field("token");
        assertThat(a.token).startsWith("nkadm_dev_");

        // a sessao de ativacao nao faz nada administrativo, e o fator so vem depois da senha
        assertThat(a.get(AdminController.ME)).isEqualTo(new Res(403, "{\"error\":\"forbidden\",\"reason\":\"admin_mfa_enrollment_required\"}"));
        assertThat(a.post(AdminController.ENROLLMENT, null).status()).isEqualTo(401);
        assertThat(a.post(AdminController.ACTIVATION_PASSWORD, json("password", "curta")).status()).isEqualTo(400);
        assertThat(a.post(AdminController.ACTIVATION_PASSWORD, json("password", ADMIN_PASSWORD)).status()).isEqualTo(204);

        Res e = a.post(AdminController.ENROLLMENT, null);
        assertThat(e.status()).isEqualTo(200);
        assertThat(e.field("otpauthUri")).startsWith("otpauth://totp/Nekkora%20Admin%20%28Desenvolvimento%29%3A").contains("issuer=Nekkora%20Admin");
        byte[] secret = Base32.decode(e.field("secret"));
        assertThat(a.post(AdminController.ENROLLMENT_CONFIRM, json("code", "000000")).status()).isEqualTo(401);
        Res c = a.post(AdminController.ENROLLMENT_CONFIRM, json("code", totp(secret)));
        assertThat(c.status()).isEqualTo(200);
        assertThat(c.list("recoveryCodes")).hasSize(10).allMatch(x -> x.matches("^[A-Z2-7]{4}(-[A-Z2-7]{4}){3}$"));

        // a sessao de ativacao terminou; o codigo de ativacao nao vale de novo; o acesso exige login
        assertThat(a.get(AdminController.ME)).isEqualTo(new Res(401, SESSION_ENDED));
        assertThat(new App().post(AdminController.ACTIVATION, json("email", p.email(), "activationCode", p.activationCode())).status()).isEqualTo(401);
        assertThat(value("SELECT status FROM admin_identities WHERE admin_id = ?", p.id())).isEqualTo("2");
        App full = login(new Active(p.id(), p.email(), secret, c.list("recoveryCodes")));
        assertThat(full.get(AdminController.ME).status()).isEqualTo(200);
    }

    @Test
    void naoExisteCadastroDeAdministradorPelaApiNemPelaPlatform() throws Exception {
        App a = login(newActiveAdmin(ALL));
        for (String path : List.of("/api/admin/v1/admins", "/api/admin/v1/admin", "/api/admin/v1/provision", "/api/admin/v1/auth/signup",
                "/api/admin/v1/permissions", "/api/admin/v1/invitations")) {
            Res r = a.post(path, json("email", uniqueEmail("x"), "permissions", "admin.audit.read"));
            assertThat(r.status()).as(path).isIn(404, 405);
        }
        // o papel da Platform nao executa o procedimento operacional nem le as tabelas administrativas
        try (Connection c = DB.connectAs("nekkora_platform"); Statement st = c.createStatement()) {
            assertThatThrownBy(() -> st.execute("SELECT public.admin_op_provision('x@y.test', 'X', ARRAY['admin.audit.read'], repeat('a', 64), "
                    + "'Executor', 'CH-1', 'Tentativa indevida pela Platform', 'x')")).hasMessageContaining("permission denied");
            assertThatThrownBy(() -> st.execute("SELECT * FROM public.admin_identities")).hasMessageContaining("permission denied");
            assertThatThrownBy(() -> st.execute("SELECT * FROM public.admin_sessions")).hasMessageContaining("permission denied");
        }
    }

    // ------------------------------------------------------------------ login, MFA e sessao

    @Test
    void loginExigeMfaERespondeIgualParaContaInexistente() {
        Active adm = newActiveAdmin(List.of("admin.metrics.read", "admin.audit.read"));
        App a = new App();
        Res wrongPassword = a.post(AdminController.LOGIN, json("email", adm.email(), "password", "Senha#Errada-123"));
        Res unknown = new App().post(AdminController.LOGIN, json("email", uniqueEmail("ninguem"), "password", ADMIN_PASSWORD));
        Res provisionedOnly = new App().post(AdminController.LOGIN, json("email", provision(uniqueEmail("prov"), ALL).email(), "password", ADMIN_PASSWORD));
        assertThat(wrongPassword.status()).isEqualTo(401);
        assertThat(unknown).isEqualTo(wrongPassword);
        assertThat(provisionedOnly).isEqualTo(wrongPassword);

        Res challenge = a.post(AdminController.LOGIN, json("email", adm.email(), "password", ADMIN_PASSWORD));
        assertThat(challenge.status()).isEqualTo(200);
        assertThat(challenge.field("next")).isEqualTo("mfa");
        a.token = challenge.field("token");
        // o desafio nao e sessao: nenhuma rota administrativa, nem a de sessao
        assertThat(a.get(AdminController.ME)).isEqualTo(new Res(401, SESSION_ENDED));
        assertThat(a.get(AdminController.SESSION)).isEqualTo(new Res(401, SESSION_ENDED));
        assertThat(a.post(AdminController.MFA, json("code", "123456")).status()).isEqualTo(401);
        Res done = a.post(AdminController.MFA, json("code", totp(adm.secret())));
        assertThat(done.status()).isEqualTo(200);
        a.token = done.field("token");
        Res me = a.get(AdminController.ME);
        assertThat(me.status()).isEqualTo(200);
        assertThat(me.body()).contains("\"environment\":\"desenvolvimento\"").contains("\"permissions\":[\"admin.audit.read\",\"admin.metrics.read\"]")
                .doesNotContain("password").doesNotContain("secret");
        // o desafio foi consumido
        App replay = new App();
        replay.token = challenge.field("token");
        assertThat(replay.post(AdminController.MFA, json("code", totp(adm.secret()))).status()).isEqualTo(401);
    }

    @Test
    void inatividadeSoContaAcaoHumanaEVenceEm15MinutosEOPrazoEm8Horas() {
        Active adm = newActiveAdmin(List.of("admin.metrics.read"));
        App a = login(adm);
        UUID session = UUID.fromString(value("SELECT session_id FROM admin_sessions WHERE admin_id = ? AND kind = 3 AND ended_at IS NULL", adm.id()));

        // consulta automatica (sem o cabecalho, ou a rota /session) nao renova
        exec("UPDATE admin_sessions SET last_activity_at = clock_timestamp() - interval '10 minutes' WHERE session_id = ?", session);
        a.human = false;
        assertThat(a.get(AdminController.ME).status()).isEqualTo(200);
        a.human = true;
        assertThat(a.get(AdminController.SESSION).status()).isEqualTo(200);
        assertThat(value("SELECT clock_timestamp() - last_activity_at > interval '9 minutes' FROM admin_sessions WHERE session_id = ?", session)).isEqualTo("t");
        // acao humana renova
        assertThat(a.get(AdminController.ME).status()).isEqualTo(200);
        assertThat(value("SELECT clock_timestamp() - last_activity_at < interval '1 minute' FROM admin_sessions WHERE session_id = ?", session)).isEqualTo("t");

        // 15 min sem atividade humana: encerrada, registrada, e o aplicativo volta ao login
        exec("UPDATE admin_sessions SET last_activity_at = clock_timestamp() - interval '15 minutes 1 second' WHERE session_id = ?", session);
        assertThat(a.get(AdminController.SESSION)).isEqualTo(new Res(401, SESSION_ENDED));
        assertThat(value("SELECT end_reason FROM admin_sessions WHERE session_id = ?", session)).isEqualTo("inativa");
        assertThat(value("SELECT count(*) FROM admin_events WHERE session_id = ? AND event_type = 'sessao_expirada'", session)).isEqualTo("1");

        // prazo absoluto de 8 h
        App b = login(adm);
        exec("UPDATE admin_sessions SET expires_at = clock_timestamp() - interval '1 second' WHERE admin_id = ? AND ended_at IS NULL AND kind = 3", adm.id());
        assertThat(b.get(AdminController.ME)).isEqualTo(new Res(401, SESSION_ENDED));
        assertThat(value("SELECT round(extract(epoch FROM expires_at - created_at)) FROM admin_sessions WHERE session_id = ?", session)).isEqualTo("28800");
    }

    @Test
    void umaSessaoCompletaPorAdministradorNesteAmbiente() {
        Active adm = newActiveAdmin(List.of("admin.metrics.read"));
        App first = login(adm);
        App second = login(adm);
        assertThat(first.get(AdminController.ME)).isEqualTo(new Res(401, SESSION_ENDED));
        assertThat(second.get(AdminController.ME).status()).isEqualTo(200);
        assertThat(value("SELECT count(*) FROM admin_sessions WHERE admin_id = ? AND kind = 3 AND ended_at IS NULL", adm.id())).isEqualTo("1");
        // encerrar a propria sessao
        assertThat(second.post(AdminController.LOGOUT, null).status()).isEqualTo(204);
        assertThat(second.get(AdminController.ME)).isEqualTo(new Res(401, SESSION_ENDED));
    }

    @Test
    void administradorDesativadoPerdeASessaoAbertaENaoEntraMais() {
        Active adm = newActiveAdmin(ALL);
        App a = login(adm);
        assertThat(a.get(AdminController.ME).status()).isEqualTo(200);
        deactivate(adm.id());
        assertThat(a.get(AdminController.ME)).isEqualTo(new Res(401, SESSION_ENDED));
        assertThat(value("SELECT end_reason FROM admin_sessions WHERE admin_id = ? AND kind = 3", adm.id())).isEqualTo("administrador_desativado");
        Res again = new App().post(AdminController.LOGIN, json("email", adm.email(), "password", ADMIN_PASSWORD));
        assertThat(again.status()).isEqualTo(401);
        // o mesmo e-mail pode ser provisionado de novo como OUTRA identidade (a desativada fica no historico)
        Provisioned p = provision(adm.email(), List.of("admin.audit.read"));
        assertThat(p.id()).isNotEqualTo(adm.id());
    }

    // ------------------------------------------------------------------ separacao: clientes, ambientes e instancias

    @Test
    void sessaoDeClienteNaoEntraNoAdminETokenAdministrativoNaoEntraNaPlatform() {
        Org org = newOrganization();
        TestUser u = internalUser(org, true, 2);
        BrowserClient browser = browser();
        firstLogin(browser, org.id(), u);
        assertThat(browser.get("/api/v1/o/" + org.id() + "/me").status()).isEqualTo(200);
        // os cookies da Platform no Admin: ignorados
        assertThat(browser.get(AdminController.ME).status()).isEqualTo(401);
        // o valor do cookie de sessao da Platform como Bearer: recusado
        App a = new App();
        a.token = browser.cookies().values().iterator().next();
        assertThat(a.get(AdminController.ME)).isEqualTo(new Res(401, SESSION_ENDED));

        // o token administrativo numa rota da Platform: recusado (a Platform so le cookies)
        App adm = login(newActiveAdmin(ALL));
        Res platform = adm.get("/api/v1/o/" + org.id() + "/me");
        assertThat(platform.status()).isEqualTo(401);
    }

    @Test
    void mesmoEmailDeClienteEOutraIdentidadeComFatorEChavesProprios() {
        Org org = newOrganization();
        TestUser u = internalUser(org, true, 2);
        firstLogin(browser(), org.id(), u);
        Active adm = activate(provision(u.email(), List.of("admin.audit.read")));
        // o segredo do cliente nao serve no Admin, e o do Admin e cifrado com a chave propria (a1), nunca a dos clientes (k1)
        App a = new App();
        a.token = a.post(AdminController.LOGIN, json("email", u.email(), "password", ADMIN_PASSWORD)).field("token");
        assertThat(a.post(AdminController.MFA, json("code", totp(SECRETS.get(u.id())))).status()).isEqualTo(401);
        assertThat(value("SELECT key_id FROM admin_mfa_factors WHERE admin_id = ? AND confirmed_at IS NOT NULL", adm.id())).isEqualTo("a1");
        // a senha do cliente nao entra no Admin
        assertThat(new App().post(AdminController.LOGIN, json("email", u.email(), "password", new String(u.password()))).status()).isEqualTo(401);
        assertThat(login(adm).get(AdminController.ME).status()).isEqualTo(200);
    }

    @Test
    void tokenDeOutroAmbienteOuDeOutraInstanciaERecusado() {
        Active adm = newActiveAdmin(List.of("admin.metrics.read"));
        App a = login(adm);
        String token = a.token;

        // formato de producao (prd) ou de outra instancia: recusado antes de consultar o banco
        for (String forged : List.of(token.replaceFirst("^nkadm_dev_", "nkadm_prd_"), token.replaceFirst("^(nkadm_dev_)[0-9a-f]{12}", "$1000000000000"))) {
            App f = new App();
            f.token = forged;
            assertThat(f.get(AdminController.ME)).isEqualTo(new Res(401, SESSION_ENDED));
        }

        // no banco: a sessao reconfere ambiente e instancia (simulado: a fixture grava outro ambiente/instancia na sessao)
        UUID session = UUID.fromString(value("SELECT session_id FROM admin_sessions WHERE admin_id = ? AND kind = 3 AND ended_at IS NULL", adm.id()));
        exec("UPDATE admin_sessions SET environment = 'producao' WHERE session_id = ?", session);
        assertThat(a.get(AdminController.ME)).isEqualTo(new Res(401, SESSION_ENDED));
        exec("UPDATE admin_sessions SET environment = 'desenvolvimento', instance_id = gen_random_uuid() WHERE session_id = ?", session);
        assertThat(a.get(AdminController.ME)).isEqualTo(new Res(401, SESSION_ENDED));

        // a instancia que a API declara e a do banco
        Res inst = new App().get(AdminController.INSTANCE);
        assertThat(inst.status()).isEqualTo(200);
        assertThat(inst.field("environment")).isEqualTo("desenvolvimento");
        assertThat(inst.field("instance")).isEqualTo(value("SELECT left(replace(instance_id::text, '-', ''), 12) FROM admin_instance"));
        assertThat(token).contains("_" + inst.field("instance") + "_");
    }

    // ------------------------------------------------------------------ codigos de recuperacao, confirmacao recente e senha

    @Test
    void codigoDeRecuperacaoAbreSoACessaoRestritaQueRecadastraOFatorEExigeNovoLogin() {
        Active adm = newActiveAdmin(ALL);
        App old = login(adm);

        App a = new App();
        a.token = a.post(AdminController.LOGIN, json("email", adm.email(), "password", ADMIN_PASSWORD)).field("token");
        assertThat(a.post(AdminController.RECOVERY, json("recoveryCode", "AAAA-BBBB-CCCC-DDDD")).status()).isEqualTo(401);
        Res r = a.post(AdminController.RECOVERY, json("recoveryCode", adm.recoveryCodes().get(0).toLowerCase()));
        assertThat(r.status()).isEqualTo(200);
        assertThat(r.field("next")).isEqualTo("mfa_enrollment");
        a.token = r.field("token");

        // sessao restrita: nada administrativo; as outras sessoes foram encerradas
        assertThat(a.get(AdminController.ME)).isEqualTo(new Res(403, "{\"error\":\"forbidden\",\"reason\":\"admin_mfa_enrollment_required\"}"));
        assertThat(a.post(AdminController.STEP_UP, json("code", totp(adm.secret()))).status()).isEqualTo(403);
        assertThat(a.post(AdminController.PASSWORD, json("currentPassword", ADMIN_PASSWORD, "newPassword", "Outra#Senha-Longa2")).status()).isEqualTo(403);
        assertThat(old.get(AdminController.ME)).isEqualTo(new Res(401, SESSION_ENDED));
        assertThat(value("SELECT count(*) FROM admin_events WHERE admin_id = ? AND event_type = 'acesso_recusado'", adm.id())).isNotEqualTo("0");

        Res e = a.post(AdminController.ENROLLMENT, null);
        byte[] secret = Base32.decode(e.field("secret"));
        Res c = a.post(AdminController.ENROLLMENT_CONFIRM, json("code", totp(secret)));
        assertThat(c.status()).isEqualTo(200);
        List<String> newCodes = c.list("recoveryCodes");
        assertThat(newCodes).hasSize(10).doesNotContainAnyElementsOf(adm.recoveryCodes());
        assertThat(a.get(AdminController.ME)).isEqualTo(new Res(401, SESSION_ENDED));

        // o fator antigo e os codigos antigos nao valem mais; o novo vale, com novo login
        App b = new App();
        b.token = b.post(AdminController.LOGIN, json("email", adm.email(), "password", ADMIN_PASSWORD)).field("token");
        assertThat(b.post(AdminController.MFA, json("code", totp(adm.secret()))).status()).isEqualTo(401);
        assertThat(b.post(AdminController.RECOVERY, json("recoveryCode", adm.recoveryCodes().get(1))).status()).isEqualTo(401);
        assertThat(login(new Active(adm.id(), adm.email(), secret, newCodes)).get(AdminController.ME).status()).isEqualTo(200);
        // o codigo usado nao vale de novo
        assertThat(value("SELECT count(*) FROM admin_recovery_codes WHERE admin_id = ? AND used_at IS NOT NULL", adm.id())).isEqualTo("1");
    }

    @Test
    void trocaDeSenhaExigeConfirmacaoRecenteDe5MinutosEASenhaAtual() {
        Active adm = newActiveAdmin(List.of("admin.audit.read"));
        App a = login(adm);
        exec("UPDATE admin_sessions SET step_up_at = clock_timestamp() - interval '5 minutes 1 second' WHERE admin_id = ? AND kind = 3 AND ended_at IS NULL",
                adm.id());
        String next = "Nova#Senha-Admin3";
        assertThat(a.post(AdminController.PASSWORD, json("currentPassword", ADMIN_PASSWORD, "newPassword", next)))
                .isEqualTo(new Res(403, "{\"error\":\"forbidden\",\"reason\":\"step_up_required\"}"));
        assertThat(a.post(AdminController.STEP_UP, json("code", "000000")).status()).isEqualTo(401);
        Res s = a.post(AdminController.STEP_UP, json("code", totp(adm.secret())));
        assertThat(s.status()).isEqualTo(200);
        assertThat(a.post(AdminController.PASSWORD, json("currentPassword", "Errada#Senha-123", "newPassword", next)).status()).isEqualTo(400);
        assertThat(a.post(AdminController.PASSWORD, json("currentPassword", ADMIN_PASSWORD, "newPassword", "fraca")).status()).isEqualTo(400);
        assertThat(a.post(AdminController.PASSWORD, json("currentPassword", ADMIN_PASSWORD, "newPassword", next)).status()).isEqualTo(204);
        assertThat(new App().post(AdminController.LOGIN, json("email", adm.email(), "password", ADMIN_PASSWORD)).status()).isEqualTo(401);
        assertThat(new App().post(AdminController.LOGIN, json("email", adm.email(), "password", next)).status()).isEqualTo(200);
    }

    // ------------------------------------------------------------------ procedimento de emergencia e limites

    @Test
    void recuperacaoDeEmergenciaFuncionaComUmUnicoAdministradorESemSessaoAberta() {
        Active adm = newActiveAdmin(ALL);
        App a = login(adm);
        String code = resetAccess(adm.id());
        assertThat(a.get(AdminController.ME)).isEqualTo(new Res(401, SESSION_ENDED));
        assertThat(new App().post(AdminController.LOGIN, json("email", adm.email(), "password", ADMIN_PASSWORD)).status()).isEqualTo(401);
        // refaz a ativacao completa com o codigo novo: senha e fator novos; os codigos de recuperacao antigos nao valem
        Active again = activate(new Provisioned(adm.id(), adm.email(), code));
        assertThat(again.recoveryCodes()).doesNotContainAnyElementsOf(adm.recoveryCodes());
        assertThat(login(again).get(AdminController.ME).status()).isEqualTo(200);
        assertThat(value("SELECT count(*) FROM admin_mfa_factors WHERE admin_id = ? AND invalidated_at IS NULL", adm.id())).isEqualTo("1");
        assertThat(value("SELECT executor || '|' || ticket FROM admin_events WHERE admin_id = ? AND event_type = 'acesso_redefinido'", adm.id()))
                .isEqualTo("Executor de teste|CH-TESTE-3");
    }

    @Test
    void limiteDeTentativasNaoRevelaSeAContaExiste() {
        Active adm = newActiveAdmin(List.of("admin.audit.read"));
        String unknown = uniqueEmail("ninguem");
        App ip = new App();
        List<Integer> known = new ArrayList<>();
        List<Integer> missing = new ArrayList<>();
        for (int i = 0; i < 6; i++) {
            known.add(ip.post(AdminController.LOGIN, json("email", adm.email(), "password", "Senha#Errada-123")).status());
            missing.add(ip.post(AdminController.LOGIN, json("email", unknown, "password", "Senha#Errada-123")).status());
        }
        assertThat(known).isEqualTo(missing).containsExactly(401, 401, 401, 401, 401, 429);
        // bloqueado mesmo com a senha certa, ate a janela passar
        assertThat(ip.post(AdminController.LOGIN, json("email", adm.email(), "password", ADMIN_PASSWORD)).status()).isEqualTo(429);
    }

    // ------------------------------------------------------------------ historico e segredos

    @Test
    void historicoSoDeAcrescimoSemSegredosEMesmoSuperusuarioNaoAltera(CapturedOutput output) throws Exception {
        Provisioned p = provision(uniqueEmail("hist"), ALL);
        Active adm = activate(p);
        App a = login(adm);
        a.post(AdminController.STEP_UP, json("code", totp(adm.secret())));
        a.post(AdminController.LOGOUT, null);

        String events = value("SELECT string_agg(event_type || ' ' || source || ' ' || coalesce(executor, '') || ' ' || detail::text, E'\\n' ORDER BY event_id) "
                + "FROM admin_events WHERE admin_id = ?", adm.id());
        assertThat(events).contains("provisionado procedimento Executor de teste", "ativacao_iniciada api", "senha_definida api", "mfa_cadastrado api",
                "ativacao_concluida api", "login_senha_aceita api", "login_concluido api", "confirmacao_recente api", "sessao_encerrada api");
        String logs = output.getAll() + DB.serverLog();
        for (String secret : List.of(ADMIN_PASSWORD, p.activationCode(), p.activationCode().replace("-", ""), Base32.encode(adm.secret()), a.token)) {
            assertThat(events).doesNotContain(secret);
            assertThat(logs).doesNotContain(secret);
        }
        for (String rc : adm.recoveryCodes()) {
            assertThat(events).doesNotContain(rc);
            assertThat(logs).doesNotContain(rc);
        }
        try (Connection c = DB.connectAsSuperuser(); Statement st = c.createStatement()) {
            assertThatThrownBy(() -> st.execute("UPDATE admin_events SET detail = '{}' WHERE admin_id = '" + adm.id() + "'"))
                    .hasMessageContaining("so de acrescimo");
            assertThatThrownBy(() -> st.execute("DELETE FROM admin_events WHERE admin_id = '" + adm.id() + "'")).hasMessageContaining("so de acrescimo");
        }
    }

    @Test
    void cabecalhoAuthorizationDuplicadoNaoAutentica() {
        App a = login(newActiveAdmin(List.of("admin.audit.read")));
        Res r = a.send(HttpRequest.newBuilder(URI.create("http://localhost:" + port + AdminController.ME)).GET().header("Authorization", "Bearer x"));
        assertThat(r).isEqualTo(new Res(401, SESSION_ENDED));
    }
}
