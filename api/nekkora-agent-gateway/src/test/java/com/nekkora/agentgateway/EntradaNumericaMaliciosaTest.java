package com.nekkora.agentgateway;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.junit.jupiter.api.Assertions.assertTimeoutPreemptively;

import java.math.BigDecimal;
import java.time.Duration;

import org.junit.jupiter.api.Test;

import com.nekkora.core.web.ApiException;

import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;

/**
 * SEGURANCA-001 (GHSA-p6pp-m3f8-5c89, jackson-core ate 3.1.6): converter em numero um TEXTO longo com cara de numero
 * ("111...1x") custava tempo quadratico. Com 80 mil caracteres, ~30-35 s de CPU por valor no jackson 3.1.5
 * (seguranca-001/deps/prova-jackson). Estes testes fixam o comportamento seguro da versao em uso:
 *   - a recusa (ou o valor padrao) chega rapido para todos os tipos numericos e para JsonNode.asInt/asLong/asDouble;
 *   - entradas validas continuam aceitas, inclusive o numero enviado como texto curto;
 *   - o relatorio do supervisor (entrada do Agent) recusa o texto sem converter.
 * O limite de 2 s por valor e folgado para maquinas lentas da CI e ainda pega a regressao (dezenas de segundos).
 */
class EntradaNumericaMaliciosaTest {

    static final JsonMapper JSON = JsonMapper.builder().build();
    static final String MALICIOSO = "1".repeat(80_000) + "x";
    static final Duration LIMITE = Duration.ofSeconds(2);
    static final Duration TETO = Duration.ofSeconds(20);

    record ComInteger(Integer n) {}
    record ComLong(Long n) {}
    record ComInt(int n) {}
    record ComBigDecimal(BigDecimal n) {}
    record ComDouble(Double n) {}
    record ComFloat(Float n) {}
    record ComNumber(Number n) {}

    static String campo(String valorJson) {
        return "{\"n\":" + valorJson + "}";
    }

    /** Executa com teto preventivo (a regressao nao trava a CI) e confere o limite de tempo de cada valor. */
    static void rapido(String rotulo, Runnable r) {
        long ms = assertTimeoutPreemptively(TETO, () -> {
            long t = System.nanoTime();
            r.run();
            return (System.nanoTime() - t) / 1_000_000;
        }, rotulo);
        assertThat(ms).as("%s levou %d ms", rotulo, ms).isLessThan(LIMITE.toMillis());
    }

    @Test
    void textoNumericoLongoERecusadoRapidoEmTodosOsTipos() {
        String json = campo("\"" + MALICIOSO + "\"");
        for (Class<?> tipo : new Class<?>[] {ComInteger.class, ComLong.class, ComInt.class, ComBigDecimal.class, ComDouble.class,
                ComFloat.class, ComNumber.class}) {
            rapido(tipo.getSimpleName(), () -> assertThatThrownBy(() -> JSON.readValue(json, tipo)).isNotNull());
        }
    }

    @Test
    void conversoesDoJsonNodeSobreTextoLongoSaoRapidas() {
        JsonNode v = JSON.readTree(campo("\"" + MALICIOSO + "\"")).get("n");
        rapido("asInt", () -> assertThat(v.asInt(-1)).isEqualTo(-1));
        rapido("asLong", () -> assertThat(v.asLong(-1L)).isEqualTo(-1L));
        rapido("asDouble", () -> assertThat(v.asDouble(-1d)).isEqualTo(-1d));
        assertThat(v.isIntegralNumber()).isFalse();
    }

    @Test
    void entradasValidasContinuamAceitas() throws Exception {
        assertThat(JSON.readValue(campo("42"), ComInteger.class).n()).isEqualTo(42);
        assertThat(JSON.readValue(campo("\"42\""), ComInteger.class).n()).isEqualTo(42);
        assertThat(JSON.readValue(campo("9007199254740993"), ComLong.class).n()).isEqualTo(9007199254740993L);
        assertThat(JSON.readValue(campo("-7"), ComInt.class).n()).isEqualTo(-7);
        assertThat(JSON.readValue(campo("\"3.50\""), ComBigDecimal.class).n()).isEqualByComparingTo("3.50");
        assertThat(JSON.readValue(campo("1e3"), ComDouble.class).n()).isEqualTo(1000d);
        assertThat(JSON.readValue(campo("2.5"), ComFloat.class).n()).isEqualTo(2.5f);
        assertThat(JSON.readTree(campo("123")).get("n").asLong()).isEqualTo(123L);
        assertThat(JSON.readTree(campo("\"123\"")).get("n").asLong(0L)).isEqualTo(123L);
    }

    @Test
    void relatorioDoSupervisorRecusaTextoNoLugarDeNumeroSemConverter() {
        JsonNode exit = JSON.readTree("{\"state\":\"FAILED\",\"code\":\"AGT-EXE-022\",\"exitCode\":\"" + MALICIOSO + "\"}");
        rapido("exitCode", () -> assertThatThrownBy(() -> SupervisorReport.parse(exit)).isInstanceOf(ApiException.class));
        JsonNode counts = JSON.readTree("{\"state\":\"RUNNING\",\"counts\":{\"steps\":\"" + MALICIOSO + "\"}}");
        rapido("counts", () -> assertThatThrownBy(() -> SupervisorReport.parse(counts)).isInstanceOf(ApiException.class));

        SupervisorReport ok = SupervisorReport.parse(JSON.readTree("{\"state\":\"FAILED\",\"code\":\"AGT-EXE-022\",\"exitCode\":1,\"counts\":{\"steps\":3}}"));
        assertThat(ok.exitCode()).isEqualTo(1);
        assertThat(ok.counts()).containsEntry("steps", 3L);
    }
}
