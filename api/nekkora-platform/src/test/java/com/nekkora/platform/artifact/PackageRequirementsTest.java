package com.nekkora.platform.artifact;

import static org.assertj.core.api.Assertions.assertThat;

import java.nio.charset.StandardCharsets;
import java.util.LinkedHashMap;
import java.util.Map;

import org.junit.jupiter.api.Test;

import tools.jackson.databind.json.JsonMapper;

/**
 * AMBIENTE-PYTHON-002: o requirements.txt da RAIZ do pacote, lido na conferencia do envio. So o arquivo listado no pacote
 * conta (com o hash conferido pela conferencia); subpastas nao sao procuradas; tamanho e codificacao tem limite; nada e
 * executado.
 */
class PackageRequirementsTest {

    private static final JsonMapper JSON = JsonMapper.builder().build();

    /** Pacote externo valido com {@code extra} acrescentados; {@code listed}: os extras entram no descritor (com hash). */
    private static PackageInspector.Inspection inspect(Map<String, byte[]> extra, boolean listed) throws Exception {
        Map<String, byte[]> files = new LinkedHashMap<>();
        files.put("main.py", "print('ola')".getBytes(StandardCharsets.UTF_8));
        if (listed) {
            files.putAll(extra);
        }
        Map<String, String> hashes = new LinkedHashMap<>();
        files.forEach((k, v) -> hashes.put(k, PackageInspector.fileHash(v)));
        Map<String, Object> d = new LinkedHashMap<>();
        d.put("schema", "nekkora-agent/external-python-package");
        d.put("version", "1.0.0");
        d.put("name", "vetor");
        d.put("packageVersion", "1.0.0");
        d.put("entry", "main.py");
        d.put("python", ">=3.10,<3.14");
        d.put("dependencies", java.util.List.of());
        d.put("files", hashes);
        Map<String, byte[]> zip = new LinkedHashMap<>();
        zip.put("nekkora-external.json", JSON.writeValueAsString(d).getBytes(StandardCharsets.UTF_8));
        zip.putAll(files);
        if (!listed) {
            zip.putAll(extra);
        }
        return PackageInspector.inspect(PackageInspectorTest.zip(zip));
    }

    private static Map<String, byte[]> one(String name, byte[] data) {
        Map<String, byte[]> m = new LinkedHashMap<>();
        m.put(name, data);
        return m;
    }

    @Test
    void arquivoDaRaizListadoELidoComASituacaoDeCadaLinha() throws Exception {
        byte[] text = "requests==2.32.3\n# x\nnumpy>=2\nRequests==2.32.3\n".getBytes(StandardCharsets.UTF_8);
        PackageRequirements r = inspect(one("requirements.txt", text), true).requirementsFile();
        assertThat(r.status()).isEqualTo("FOUND");
        assertThat(r.sha256()).matches("[0-9a-f]{64}");
        assertThat(r.lines()).extracting(l -> l.number() + ":" + l.kind()).containsExactly("1:EXACT", "3:RANGE", "4:DUPLICATE");
        assertThat(r.dependencies()).containsExactly("requests==2.32.3");
        assertThat(r.resolved()).isFalse();
    }

    @Test
    void ausenteForaDaRaizOuForaDaListaDoPacote() throws Exception {
        assertThat(inspect(Map.of(), true).requirementsFile().status()).isEqualTo("ABSENT");
        byte[] text = "requests==2.32.3\n".getBytes(StandardCharsets.UTF_8);
        assertThat(inspect(one("src/requirements.txt", text), true).requirementsFile().status()).as("so a raiz").isEqualTo("ABSENT");
        assertThat(inspect(one("Requirements.TXT", text), true).requirementsFile().status()).as("nome exato").isEqualTo("ABSENT");
        assertThat(inspect(one("requirements.txt", text), false).requirementsFile().status()).as("arquivo ignorado pelo pacote").isEqualTo("ABSENT");
    }

    @Test
    void grandeDemaisNaoUtf8ComBomEMuitasLinhas() throws Exception {
        byte[] big = ("x==1\n" + "#".repeat(PackageRequirements.MAX_BYTES)).getBytes(StandardCharsets.UTF_8);
        PackageRequirements r = inspect(one("requirements.txt", big), true).requirementsFile();
        assertThat(r.status()).isEqualTo("TOO_LARGE");
        assertThat(r.lines()).isEmpty();
        assertThat(inspect(one("requirements.txt", new byte[] {'x', '=', '=', '1', (byte) 0xff}), true).requirementsFile().status()).isEqualTo("UNREADABLE");
        byte[] bom = new byte[] {(byte) 0xEF, (byte) 0xBB, (byte) 0xBF, 'a', '=', '=', '1'};
        PackageRequirements b = inspect(one("requirements.txt", bom), true).requirementsFile();
        assertThat(b.dependencies()).containsExactly("a==1");
        StringBuilder many = new StringBuilder();
        for (int i = 0; i < PackageRequirements.MAX_LINES + 5; i++) {
            many.append("pkg").append(i).append("==1.0\n");
        }
        PackageRequirements m = inspect(one("requirements.txt", many.toString().getBytes(StandardCharsets.UTF_8)), true).requirementsFile();
        assertThat(m.truncated()).isTrue();
        assertThat(m.resolved()).isFalse();
        assertThat(m.lines()).hasSize(PackageRequirements.MAX_LINES);
        assertThat(m.dependencies()).isEmpty();
    }

    @Test
    void pacoteDoStudioRealTambemELido() throws Exception {
        PackageRequirements r = PackageInspector.inspect(PackageInspectorTest.zip(PackageInspectorTest.realFiles())).requirementsFile();
        assertThat(r.status()).isEqualTo("FOUND");
        assertThat(r.dependencies()).containsExactly("nekkora-rpa[excel]==0.3.0");
    }
}
