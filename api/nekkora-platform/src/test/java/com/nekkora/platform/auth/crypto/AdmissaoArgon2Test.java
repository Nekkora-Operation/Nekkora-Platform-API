package com.nekkora.platform.auth.crypto;

import static org.assertj.core.api.Assertions.assertThat;

import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.Callable;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;

import com.nekkora.core.web.ApiError;
import com.nekkora.core.web.ApiException;

/**
 * SEGURANCA-001 (SEG-04): admissao ao Argon2 por origem. Parametros reais (64 MiB, t=3): cada calculo leva dezenas a
 * centenas de ms, e as chamadas que saem juntas da barreira se sobrepoem.
 */
class AdmissaoArgon2Test {

    private static final PasswordHasher.Parameters REAIS = new PasswordHasher.Parameters(65536, 3, 1);
    private final ExecutorService pool = Executors.newFixedThreadPool(8);

    @AfterEach
    void fechar() {
        pool.shutdownNow();
    }

    /** Resultado de cada chamada: "ok", ou o reason da ApiException. */
    private List<String> juntos(List<Callable<Void>> chamadas) throws Exception {
        CountDownLatch largada = new CountDownLatch(1);
        List<Future<String>> fs = new ArrayList<>();
        for (Callable<Void> c : chamadas) {
            fs.add(pool.submit(() -> {
                largada.await();
                try {
                    c.call();
                    return "ok";
                } catch (ApiException e) {
                    return e.apiError() + ":" + e.internalReason();
                }
            }));
        }
        largada.countDown();
        List<String> r = new ArrayList<>();
        for (Future<String> f : fs) {
            r.add(f.get());
        }
        return r;
    }

    @Test
    void mesmaOrigemAcimaDoLimiteRecebe429SemFilaEOutrasOrigensPassam() throws Exception {
        PasswordHasher h = new PasswordHasher(REAIS, 4, 8, 5000, 1, 1);
        String hash = h.generate("Senha-Correta-123".toCharArray());
        List<Callable<Void>> cs = new ArrayList<>();
        for (int i = 0; i < 4; i++) {   // mesma origem: 1 calcula, as demais 429 na hora
            cs.add(() -> {
                h.verify("errada".toCharArray(), hash, new PasswordHasher.Admission("203.0.113.7", false));
                return null;
            });
        }
        List<String> r = juntos(cs);
        assertThat(r).contains("ok");
        assertThat(r).contains(ApiError.RATE_LIMITED + ":argon2_por_origem");
        assertThat(h.inFlight("203.0.113.7")).isZero();

        cs.clear();
        for (int i = 0; i < 4; i++) {   // quatro origens diferentes: todas calculam
            String origem = "203.0.113." + (10 + i);
            cs.add(() -> {
                h.verifyDummy("x".toCharArray(), new PasswordHasher.Admission(origem, false));
                return null;
            });
        }
        assertThat(juntos(cs)).containsOnly("ok");
    }

    @Test
    void origemExistenteOuNaoTemOMesmoTratamento() throws Exception {
        // a decisao e da origem: conta existente (verify) e inexistente (verifyDummy) disputam o mesmo limite
        PasswordHasher h = new PasswordHasher(REAIS, 4, 8, 5000, 1, 1);
        String hash = h.generate("Senha-Correta-123".toCharArray());
        PasswordHasher.Admission a = new PasswordHasher.Admission("2001:db8:1:2::/64", false);
        List<Callable<Void>> cs = new ArrayList<>();
        for (int i = 0; i < 3; i++) {
            cs.add(() -> {
                h.verify("errada".toCharArray(), hash, a);
                return null;
            });
            cs.add(() -> {
                h.verifyDummy("errada".toCharArray(), a);
                return null;
            });
        }
        List<String> r = juntos(cs);
        assertThat(r).contains("ok").contains(ApiError.RATE_LIMITED + ":argon2_por_origem");
        assertThat(r).allMatch(s -> s.equals("ok") || s.equals(ApiError.RATE_LIMITED + ":argon2_por_origem"));
    }

    @Test
    void origensSuspeitasDividemUmaVagaEAsDemaisContinuamAtendidas() throws Exception {
        PasswordHasher h = new PasswordHasher(REAIS, 4, 8, 5000, 2, 1);
        List<Callable<Void>> cs = new ArrayList<>();
        for (int i = 0; i < 4; i++) {   // quatro origens suspeitas: uma vaga entre todas
            String origem = "198.51.100." + i;
            cs.add(() -> {
                h.verifyDummy("x".toCharArray(), new PasswordHasher.Admission(origem, true));
                return null;
            });
        }
        for (int i = 0; i < 3; i++) {   // tres origens normais ao mesmo tempo: as 3 vagas restantes
            String origem = "192.0.2." + i;
            cs.add(() -> {
                h.verifyDummy("x".toCharArray(), new PasswordHasher.Admission(origem, false));
                return null;
            });
        }
        List<String> r = juntos(cs);
        assertThat(r.subList(0, 4)).contains("ok").contains(ApiError.RATE_LIMITED + ":argon2_origem_suspeita");
        assertThat(r.subList(4, 7)).containsOnly("ok");
    }

    @Test
    void recusaPorCapacidadeContaComoFalhaDaOrigem() throws Exception {
        // so 1 vaga e fila 0: com 4 pedidos juntos de origens diferentes, quem nao calcula recebe 503 e a recusa e contada
        PasswordHasher h = new PasswordHasher(REAIS, 1, 0, 0, 2, 1);
        java.util.concurrent.atomic.AtomicInteger contadas = new java.util.concurrent.atomic.AtomicInteger();
        List<Callable<Void>> cs = new ArrayList<>();
        for (int i = 0; i < 4; i++) {
            String origem = "203.0.113." + (50 + i);
            cs.add(() -> {
                h.verifyDummy("x".toCharArray(), new PasswordHasher.Admission(origem, false, contadas::incrementAndGet));
                return null;
            });
        }
        List<String> r = juntos(cs);
        long recusas = r.stream().filter(x -> !x.equals("ok")).count();
        assertThat(recusas).isPositive();
        assertThat(contadas.get()).as("cada recusa (503/429) chama o registro de falha da origem").isEqualTo((int) recusas);
    }

    @Test
    void semAdmissaoContinuaComoAntes() {
        PasswordHasher h = new PasswordHasher(REAIS, 4, 8, 2000);
        String hash = h.generate("Senha-Correta-123".toCharArray());
        assertThat(h.verify("Senha-Correta-123".toCharArray(), hash)).isTrue();
        assertThat(h.verify("errada".toCharArray(), hash, PasswordHasher.Admission.NONE)).isFalse();
    }
}
