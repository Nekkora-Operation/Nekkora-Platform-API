package com.nekkora.platform.adminapi;

import static org.assertj.core.api.Assertions.assertThat;

import java.util.List;

import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.springframework.boot.builder.SpringApplicationBuilder;
import org.springframework.boot.web.server.context.WebServerApplicationContext;
import org.springframework.context.ConfigurableApplicationContext;

import com.nekkora.core.testsupport.RealRedis;
import com.nekkora.platform.PlatformApplication;

/**
 * NEKKORA-ADMIN-001: separacao entre ambientes com DOIS processos HTTP reais da API administrativa: o do teste (desenvolvimento)
 * e um segundo, iniciado aqui, configurado como {@code producao} (e um laboratorio rotulado producao, NAO a producao real). Os dois
 * usam o mesmo banco de teste de proposito: mesmo com a mesma base, o token de um ambiente nao entra no outro. (Em uso real cada
 * ambiente tem o seu banco e a sua instancia, o que soma a recusa por instancia, coberta em {@link AdminAuthIT}.)
 */
class AdminAmbientesIT extends AdminTestSupport {

    private static ConfigurableApplicationContext production;
    private static int productionPort;

    @BeforeAll
    static void startProductionLabeledApi() {
        java.util.Map<String, Object> props = new java.util.LinkedHashMap<>();
        props.put("server.port", "0");
        props.put("nekkora.database.url", DB.url());
        props.put("nekkora.database.user", "nekkora_platform");
        props.put("nekkora.database.password", DB.password("nekkora_platform"));
        props.put("spring.data.redis.host", RealRedis.shared().host());
        props.put("spring.data.redis.port", RealRedis.shared().port());
        props.put("nekkora.public-origin", ORIGIN);
        props.put("nekkora.trusted-proxies", "127.0.0.1/32,::1/128");
        props.put("nekkora.keys.aes-current", "k1");
        props.put("nekkora.keys.aes-by-id", "k1:" + randomBase64(32));
        props.put("nekkora.keys.hmac-id", "h1");
        props.put("nekkora.keys.hmac", randomBase64(32));
        props.put("nekkora.admin.enabled", "true");
        props.put("nekkora.admin.environment", "producao");
        props.put("nekkora.admin.mfa-key-id", "p1");
        props.put("nekkora.admin.mfa-keys", "p1:" + randomBase64(32));
        production = new SpringApplicationBuilder(PlatformApplication.class)
                .run(props.entrySet().stream().map(e -> "--" + e.getKey() + "=" + e.getValue()).toArray(String[]::new));
        productionPort = ((WebServerApplicationContext) production).getWebServer().getPort();
    }

    @AfterAll
    static void stop() {
        if (production != null) {
            production.close();
        }
    }

    @Test
    void tokenDeDesenvolvimentoNaoEntraNaApiDeProducaoEViceVersa() {
        App prodProbe = new App();
        prodProbe.basePort = productionPort;
        assertThat(prodProbe.get(AdminController.INSTANCE).field("environment")).isEqualTo("producao");

        // sessao de desenvolvimento apresentada a API de producao
        App dev = login(newActiveAdmin(List.of("admin.audit.read")));
        App replay = new App();
        replay.basePort = productionPort;
        replay.token = dev.token;
        assertThat(replay.get(AdminController.ME)).isEqualTo(new Res(401, "{\"error\":\"unauthenticated\",\"reason\":\"admin_session_ended\"}"));
        assertThat(replay.get(AdminController.SESSION).status()).isEqualTo(401);

        // e o contrario: ativacao e sessao emitidas pela API de producao nao valem na de desenvolvimento
        Provisioned p = provision(uniqueEmail("prd"), List.of("admin.audit.read"));
        App prd = new App();
        prd.basePort = productionPort;
        Res r = prd.post(AdminController.ACTIVATION, json("email", p.email(), "activationCode", p.activationCode()));
        assertThat(r.status()).isEqualTo(200);
        assertThat(r.field("token")).startsWith("nkadm_prd_");
        App back = new App();
        back.token = r.field("token");
        assertThat(back.post(AdminController.ACTIVATION_PASSWORD, json("password", ADMIN_PASSWORD)).status()).isEqualTo(401);
        assertThat(value("SELECT environment FROM admin_sessions WHERE admin_id = ? AND kind = 1", p.id())).isEqualTo("producao");

        // o desenvolvimento continua funcionando
        assertThat(dev.get(AdminController.ME).status()).isEqualTo(200);
    }
}
