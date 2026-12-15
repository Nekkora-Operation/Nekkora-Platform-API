package com.nekkora.agentgateway;

import static org.assertj.core.api.Assertions.assertThat;

import java.util.UUID;

import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.web.server.LocalServerPort;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;

import com.nekkora.core.testsupport.RealDatabase;
import com.nekkora.core.testsupport.RealRedis;

/**
 * SEGURANCA-001 (SEG-08): depois de 20 credenciais invalidas vindas de um IP, as maquinas LEGITIMAS atras do mesmo IP (NAT do
 * cliente) continuam funcionando; o resto do IP continua recebendo 429 sem consulta ao banco.
 */
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT, classes = AgentGatewayApplication.class)
class CredencialValidaComIpBloqueadoIT {

    static final RealDatabase DB = RealDatabase.shared();
    static final RealRedis REDIS = RealRedis.exclusive();
    static AgentFixture fx;

    @LocalServerPort
    int port;

    @DynamicPropertySource
    static void configureProperties(DynamicPropertyRegistry r) {
        r.add("nekkora.database.url", DB::url);
        r.add("nekkora.database.user", () -> "nekkora_ingestion");
        r.add("nekkora.database.password", () -> DB.password("nekkora_ingestion"));
        r.add("spring.data.redis.host", REDIS::host);
        r.add("spring.data.redis.port", REDIS::port);
        r.add("nekkora.trusted-proxies", () -> "127.0.0.1/32,::1/128");
    }

    @BeforeAll
    static void fixture() {
        fx = new AgentFixture(DB);
    }

    @AfterAll
    static void down() {
        REDIS.shutDown();
    }

    /** 43 caracteres base64url, como um segredo verdadeiro (mas aleatorio). */
    private static String segredo() {
        byte[] b = new byte[32];
        new java.security.SecureRandom().nextBytes(b);
        return java.util.Base64.getUrlEncoder().withoutPadding().encodeToString(b);
    }

    private MachineClient pareada(String ip) throws Exception {
        MachineClient m = new MachineClient(port, ip);
        UUID worker = fx.worker("W-nat-" + UUID.randomUUID().toString().substring(0, 4));
        m.pair(fx.pairingCode(worker, "Estacao nat", "15 minutes"));
        return m;
    }

    @Test
    void maquinaLegitimaAtrasDoMesmoIpContinuaAposOBloqueio() throws Exception {
        String ip = "10.71.0.9";
        MachineClient legitima = pareada(ip);
        assertThat(legitima.heartbeat().status()).as("autentica antes do ataque").isEqualTo(200);
        MachineClient nova = pareada(ip);   // pareada, mas ainda sem nenhuma autenticacao antes do bloqueio

        MachineClient atacante = new MachineClient(port, ip);
        int r429 = 0;
        for (int i = 0; i < 24; i++) {
            atacante.credential = "nka1." + UUID.randomUUID() + "." + UUID.randomUUID() + "." + segredo();
            int s = atacante.heartbeat().status();
            assertThat(s).isIn(401, 429);
            r429 += s == 429 ? 1 : 0;
        }
        assertThat(r429).as("o IP ficou bloqueado").isGreaterThan(0);

        assertThat(legitima.heartbeat().status()).as("credencial que ja autenticou: passa, conferida inteira").isEqualTo(200);
        assertThat(legitima.authorizations().status()).isEqualTo(200);
        assertThat(nova.heartbeat().status()).as("credencial nunca autenticada: o bloqueio do IP vale").isEqualTo(429);

        // R3-02: o vizinho que sabe o id da credencial legitima manda segredos errados: sempre 401 (nunca passa), e a maquina
        // legitima NAO fica bloqueada por isso
        MachineClient falsa = new MachineClient(port, ip);
        String[] p = legitima.credential.split("\\.");
        for (int i = 0; i < 24; i++) {
            falsa.credential = p[0] + "." + p[1] + "." + p[2] + "." + segredo();
            assertThat(falsa.heartbeat().status()).as("segredo errado com o id certo").isEqualTo(401);
        }
        assertThat(legitima.heartbeat().status()).as("a legitima continua passando").isEqualTo(200);

        // outro IP: nada muda
        assertThat(pareada("10.71.0.10").heartbeat().status()).isEqualTo(200);
    }
}
