package com.nekkora.platform;

import static org.assertj.core.api.Assertions.assertThat;

import java.lang.reflect.Field;
import java.util.UUID;
import java.util.concurrent.Semaphore;

import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;

import com.nekkora.core.testsupport.BrowserClient;
import com.nekkora.core.token.Tokens;
import com.nekkora.platform.auth.crypto.PasswordHasher;

/**
 * SEGURANCA-001 (AU-A3): as confirmacoes por token (cadastro, recuperacao da identidade e recuperacao da conta de
 * organizacao) recusam token desconhecido ANTES de calcular o Argon2. Antes, tokens aleatorios de formato valido, de poucos
 * IPs e abaixo dos limites por IP, ocupavam o semaforo global do Argon2 (4 + fila 8) e o login de todas as pessoas recebia
 * 503 enquanto durasse o envio.
 *
 * <p>O teste ocupa TODAS as vagas do semaforo (como o envio faria) e confere que a recusa do token desconhecido e imediata
 * (400), sem esperar vaga nem receber 503. As vagas voltam no finally (o contexto e compartilhado).
 */
class Argon2DepoisDoTokenIT extends IdentityTestBase {

    private static final String NOVA = "Recuperada#Ident3";

    @DynamicPropertySource
    static void ownContext(DynamicPropertyRegistry r) {
        r.add("nekkora.cadastro.enabled", () -> "true");
        r.add("nekkora.entrada-geral.enabled", () -> "true");
        r.add("nekkora.recuperacao-senha.enabled", () -> "true");
    }

    @Autowired
    PasswordHasher hasher;

    @Test
    void tokenDesconhecidoERecusadoSemEsperarOArgon2() throws Exception {
        Semaphore slots = slots();
        int tomadas = slots.drainPermits();
        assertThat(tomadas).as("vagas do semaforo tomadas pelo teste").isPositive();
        try {
            confereRecusaImediata("/api/v1/signup/confirm",
                    "{\"token\":" + q(Tokens.newToken()) + ",\"password\":" + q(NOVA) + ",\"displayName\":\"Pessoa Teste\"}");
            confereRecusaImediata("/api/v1/auth/password-reset/confirm",
                    "{\"token\":" + q(Tokens.newToken()) + ",\"newPassword\":" + q(NOVA) + "}");
            confereRecusaImediata("/api/v1/o/" + UUID.randomUUID() + "/auth/password-reset/confirm",
                    "{\"token\":" + q(Tokens.newToken()) + ",\"newPassword\":" + q(NOVA) + "}");
        } finally {
            slots.release(tomadas);
        }
    }

    private void confereRecusaImediata(String rota, String corpo) {
        BrowserClient c = client();
        long t0 = System.nanoTime();
        BrowserClient.Response r = c.post(rota, corpo);
        long ms = (System.nanoTime() - t0) / 1_000_000;
        assertThat(r.status()).as(rota + " " + r.body()).isEqualTo(400);
        // o piso de tempo das rotas de identidade e bem menor que a espera do semaforo (wait-ms 2000)
        assertThat(ms).as(rota + " sem esperar vaga do Argon2").isLessThan(1500);
    }

    private Semaphore slots() throws ReflectiveOperationException {
        Field f = PasswordHasher.class.getDeclaredField("slots");
        f.setAccessible(true);
        return (Semaphore) f.get(hasher);
    }
}
