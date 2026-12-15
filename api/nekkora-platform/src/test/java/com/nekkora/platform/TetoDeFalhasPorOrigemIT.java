package com.nekkora.platform;

import static org.assertj.core.api.Assertions.assertThat;

import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;

import com.nekkora.core.testsupport.BrowserClient;
import com.nekkora.platform.auth.crypto.IdentityHmac;
import com.nekkora.platform.auth.crypto.PasswordHasher;
import com.nekkora.platform.limits.Limits;

/**
 * SEGURANCA-001 (SEG-13): uma origem que erra a senha em MUITAS contas diferentes (uma tentativa por conta, o que nao aciona os
 * limites por conta) para no teto R15b. Teto reduzido a 8 aqui (producao: 100) para o teste ser curto. Outra origem nao e afetada,
 * e a resposta e a mesma para e-mail existente ou nao.
 */
class TetoDeFalhasPorOrigemIT extends IdentityTestBase {

    @DynamicPropertySource
    static void ownContext(DynamicPropertyRegistry r) {
        r.add("nekkora.cadastro.enabled", () -> "true");
        r.add("nekkora.entrada-geral.enabled", () -> "true");
        r.add("nekkora.limits.r15-failures", () -> "4");
        r.add("nekkora.limits.r15-block", () -> "8");
    }

    @Autowired
    Limits limits;

    @Autowired
    IdentityHmac hmac;

    private BrowserClient de(String ip) {
        BrowserClient b = client();
        b.forwardedIp = ip;
        return b;
    }

    @Test
    void tentativaEspalhadaParaNoTetoDaOrigem() throws Exception {
        String existente = email();
        confirmed(existente, SENHA);
        String ip = "198.18.72.3";
        for (int i = 0; i < 8; i++) {
            assertThat(login(de(ip), email(), "Senha-Errada-Longa-1").status()).isEqualTo(401);
        }
        BrowserClient.Response inexistente = login(de(ip), email(), "Senha-Errada-Longa-1");
        BrowserClient.Response comConta = login(de(ip), existente, SENHA);
        assertThat(inexistente.status()).isEqualTo(429);
        assertThat(comConta.status()).as("no teto, nem a senha certa passa pela origem (decidido antes de procurar a conta)").isEqualTo(429);
        assertThat(comConta.body()).isEqualTo(inexistente.body());
        assertThat(login(de("198.18.72.4"), existente, SENHA).status()).as("outra origem").isEqualTo(200);
    }

    @Test
    void quemJaEntrouDaOrigemContinuaEntrandoNoTeto() throws Exception {
        // R3-01: escritorio atras do mesmo IP; a colega ja entrou daqui antes do vizinho abusar
        String colega = email();
        String nova = email();
        confirmed(colega, SENHA);
        confirmed(nova, SENHA);
        String ip = "198.18.72.9";
        assertThat(login(de(ip), colega, SENHA).status()).isEqualTo(200);
        for (int i = 0; i < 8; i++) {
            assertThat(login(de(ip), email(), "Senha-Errada-Longa-1").status()).isEqualTo(401);
        }
        assertThat(login(de(ip), email(), "Senha-Errada-Longa-1").status()).as("desconhecida no teto").isEqualTo(429);
        assertThat(login(de(ip), nova, SENHA).status()).as("conta que nunca entrou desta origem").isEqualTo(429);
        assertThat(login(de(ip), colega, SENHA).status()).as("ja entrou desta origem: continua entrando").isEqualTo(200);
        // a conhecida nao cai na faixa reduzida nem soma falha a origem quando recusada por capacidade (vitima de ataque nao vira
        // suspeita por receber 503); a desconhecida, sim
        PasswordHasher.Admission conhecida = limits.passwordAdmission(ip, hmac.global(colega));
        assertThat(conhecida.suspect()).isFalse();
        assertThat(conhecida.onRejected()).isNull();
        String ip2 = "198.18.72.10";
        for (int i = 0; i < 5; i++) {
            assertThat(login(de(ip2), email(), "Senha-Errada-Longa-1").status()).isEqualTo(401);
        }
        PasswordHasher.Admission desconhecida = limits.passwordAdmission(ip2, hmac.global(email()));
        assertThat(desconhecida.suspect()).as("origem com falhas >= r15-failures").isTrue();
        assertThat(desconhecida.onRejected()).isNotNull();
        BrowserClient.Response errada = login(de(ip), colega, "Senha-Errada-Longa-1");
        assertThat(errada.status()).as("senha errada da conhecida: 401 comum, sem revelar nada").isEqualTo(401);
    }
}
