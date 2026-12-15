package com.nekkora.platform;

import static org.assertj.core.api.Assertions.assertThat;

import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;

import org.junit.jupiter.api.Test;
import com.nekkora.core.testsupport.BrowserClient;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;

/**
 * SEGURANCA-001 (SEG-04): a entrada geral com uma origem abusiva. Parametros do application.yml (4 vagas, 2 por origem,
 * 1 para a origem suspeita, R15 = 20 falhas por origem em 15 min).
 * <ul>
 * <li>pedidos simultaneos da mesma origem acima de 2: 429 imediato, igual com e-mail existente ou nao;</li>
 * <li>a origem com 20 falhas vira suspeita (faixa de 1 vaga), mas quem esta atras do mesmo IP ainda entra com a senha certa
 * (nao ha bloqueio por IP);</li>
 * <li>outra origem nao e afetada.</li>
 * </ul>
 */
class AdmissaoArgon2LoginIT extends IdentityTestBase {

    @DynamicPropertySource
    static void ownContext(DynamicPropertyRegistry r) {
        r.add("nekkora.cadastro.enabled", () -> "true");
        r.add("nekkora.entrada-geral.enabled", () -> "true");
    }

    private BrowserClient de(String ip) {
        BrowserClient b = client();
        b.forwardedIp = ip;
        return b;
    }

    private List<Integer> simultaneos(String ip, List<String> emails) throws Exception {
        ExecutorService pool = Executors.newFixedThreadPool(emails.size());
        try {
            List<BrowserClient> bs = new ArrayList<>();
            for (int i = 0; i < emails.size(); i++) {
                bs.add(de(ip));
            }
            CountDownLatch largada = new CountDownLatch(1);
            List<Future<Integer>> fs = new ArrayList<>();
            for (int i = 0; i < emails.size(); i++) {
                BrowserClient b = bs.get(i);
                String e = emails.get(i);
                fs.add(pool.submit(() -> {
                    largada.await();
                    return login(b, e, "Senha-Errada-Longa-1").status();
                }));
            }
            largada.countDown();
            List<Integer> r = new ArrayList<>();
            for (Future<Integer> f : fs) {
                r.add(f.get());
            }
            return r;
        } finally {
            pool.shutdownNow();
        }
    }

    @Test
    void mesmaOrigemSimultaneaRecebe429ComOuSemContaEOutraOrigemNao() throws Exception {
        String existente = email();
        confirmed(existente, SENHA);
        List<String> emails = new ArrayList<>();
        for (int i = 0; i < 4; i++) {
            emails.add(existente);
            emails.add(email());    // inexistente
        }
        List<Integer> r = simultaneos("2001:db8:aa:1::7", emails);
        assertThat(r).as("so 401 (calculou) ou 429 (excedeu a origem)").allMatch(s -> s == 401 || s == 429);
        assertThat(r).contains(429).contains(401);
        // o /64 e a origem: outro endereco do mesmo /64 disputa o mesmo limite; outra origem entra normalmente
        assertThat(login(de("198.18.70.1"), existente, SENHA).status()).isEqualTo(200);
    }

    @Test
    void origemSuspeitaNaoBloqueiaQuemTemASenhaCertaAtrasDoMesmoIp() throws Exception {
        String legitimo = email();
        confirmed(legitimo, SENHA);
        String ip = "198.18.71.9";
        int r429 = 0;
        for (int i = 0; i < 22; i++) {       // 22 falhas com e-mails inexistentes (R15 = 20); sequenciais: sem 429 por origem
            int s = login(de(ip), email(), "Senha-Errada-Longa-1").status();
            assertThat(s).isIn(401, 429);
            r429 += s == 429 ? 1 : 0;
        }
        assertThat(r429).as("sequencial nao passa de 2 simultaneos").isZero();
        assertThat(login(de(ip), legitimo, SENHA).status()).as("mesmo IP, senha certa: entra (faixa reduzida, sem bloqueio)").isEqualTo(200);
        assertThat(login(de("198.18.71.10"), legitimo, SENHA).status()).isEqualTo(200);
    }
}
