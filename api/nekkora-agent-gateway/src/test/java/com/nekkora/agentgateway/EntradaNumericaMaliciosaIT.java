package com.nekkora.agentgateway;

import static org.assertj.core.api.Assertions.assertThat;

import java.util.UUID;

import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.web.server.LocalServerPort;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;

import com.nekkora.core.testsupport.RealDatabase;
import com.nekkora.core.testsupport.RealRedis;

/**
 * SEGURANCA-001 (GHSA-p6pp-m3f8-5c89): pela rota real do gateway, um numero enviado como texto longo ("111...1x", 80 mil
 * caracteres) no relatorio do supervisor e recusado com 400 em menos de 2 s, sem ocupar a thread; o mesmo relatorio com
 * numeros validos continua aceito. Ver EntradaNumericaMaliciosaTest para os tipos da biblioteca.
 */
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT, classes = AgentGatewayApplication.class)
class EntradaNumericaMaliciosaIT {

    static final RealDatabase DB = RealDatabase.shared();
    static final RealRedis REDIS = RealRedis.shared();
    static final String MALICIOSO = "1".repeat(80_000) + "x";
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

    String paired(MachineClient m) throws Exception {
        UUID worker = fx.worker("W-num-" + UUID.randomUUID().toString().substring(0, 4));
        UUID authorization = fx.localRun(worker, fx.authorizeWorker(worker));
        m.pair(fx.pairingCode(worker, "Estacao num", "15 minutes"));
        String ex = "ex-" + UUID.randomUUID().toString().replace("-", "");
        assertThat(m.register(ex, authorization.toString(), AgentFixture.REAL_FINGERPRINT, "{\"state\":\"RUNNING\"}").status()).isEqualTo(201);
        return ex;
    }

    static long ms(long inicio) {
        return (System.nanoTime() - inicio) / 1_000_000;
    }

    @Test
    void numeroComoTextoLongoE400RapidoEOValidoContinuaAceito() throws Exception {
        MachineClient m = new MachineClient(port, "10.71.0.1");
        String ex = paired(m);

        long t = System.nanoTime();
        MachineClient.Response exit = m.supervisor(ex, "{\"state\":\"FAILED\",\"code\":\"AGT-EXE-022\",\"exitCode\":\"" + MALICIOSO + "\"}");
        long msExit = ms(t);
        assertThat(exit.status()).isEqualTo(400);
        assertThat(msExit).as("exitCode malicioso levou %d ms", msExit).isLessThan(2_000);

        t = System.nanoTime();
        MachineClient.Response counts = m.supervisor(ex, "{\"state\":\"FAILED\",\"code\":\"AGT-EXE-022\",\"exitCode\":1,\"counts\":{\"steps\":\""
                + MALICIOSO + "\"}}");
        long msCounts = ms(t);
        assertThat(counts.status()).isEqualTo(400);
        assertThat(msCounts).as("counts malicioso levou %d ms", msCounts).isLessThan(2_000);

        MachineClient.Response valido = m.supervisor(ex, "{\"state\":\"FAILED\",\"code\":\"AGT-EXE-022\",\"exitCode\":1,\"counts\":{\"steps\":3}}");
        assertThat(valido.status()).isEqualTo(200);
        assertThat(valido.body().get("outcome").asString()).isEqualTo("APPLIED");
        assertThat(valido.body().get("state").asString()).isEqualTo("FAILED");
    }
}
