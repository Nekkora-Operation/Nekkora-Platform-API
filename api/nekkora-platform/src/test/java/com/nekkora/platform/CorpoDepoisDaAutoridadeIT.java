package com.nekkora.platform;

import static org.assertj.core.api.Assertions.assertThat;

import java.io.InputStream;
import java.io.OutputStream;
import java.net.Socket;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.UUID;

import org.junit.jupiter.api.Test;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;

import com.nekkora.core.testsupport.BrowserClient;

/**
 * SEGURANCA-001 (UP-01): os dois PUT de pacote (ate 50 MiB) so leem o corpo DEPOIS de conferir sessao, autoridade e alvo.
 * Antes, a Platform lia os 50 MiB para a memoria e so entao respondia 404 a uma versao/automacao inexistente. A prova: o
 * pedido declara 40 MB mas so manda 1 KiB; recusado sem ler o corpo, a resposta chega na hora. Lendo o corpo, o servidor
 * ficaria esperando os bytes que nunca chegam (o socket do teste estoura em 10 s).
 */
class CorpoDepoisDaAutoridadeIT extends PlatformTestBase {

    static final Path STORE;

    static {
        try {
            STORE = Files.createTempDirectory("nekkora-artefatos-seg001");
        } catch (Exception e) {
            throw new IllegalStateException(e);
        }
    }

    @DynamicPropertySource
    static void artifacts(DynamicPropertyRegistry r) {
        r.add("nekkora.artefatos.dir", STORE::toString);
    }

    @Test
    void pacoteParaVersaoInexistenteERecusadoSemLerOCorpo() throws Exception {
        Org org = newOrganization();
        BrowserClient b = browser();
        firstLogin(b, org.id(), new TestUser(org.adminId(), org.adminEmail(), PASSWORD.toCharArray()));
        String status = statusSemCorpo(b, "/api/v1/o/" + org.id() + "/automation-versions/" + UUID.randomUUID() + "/artifact");
        assertThat(status).startsWith("HTTP/1.1 404");
    }

    @Test
    void pacoteDoRascunhoDeAutomacaoInexistenteERecusadoSemLerOCorpo() throws Exception {
        Org org = newOrganization();
        BrowserClient b = browser();
        firstLogin(b, org.id(), new TestUser(org.adminId(), org.adminEmail(), PASSWORD.toCharArray()));
        String status = statusSemCorpo(b, "/api/v1/o/" + org.id() + "/automations/" + UUID.randomUUID() + "/draft/artifact");
        assertThat(status).startsWith("HTTP/1.1 404");
    }

    @Test
    void tamanhoDeclaradoAcimaDoTetoContinuaRecusadoAntesDeTudo() throws Exception {
        Org org = newOrganization();
        BrowserClient b = browser();
        firstLogin(b, org.id(), new TestUser(org.adminId(), org.adminEmail(), PASSWORD.toCharArray()));
        String status = statusSemCorpo(b, "/api/v1/o/" + org.id() + "/automation-versions/" + UUID.randomUUID() + "/artifact", 60L * 1024 * 1024);
        assertThat(status).startsWith("HTTP/1.1 400");
    }

    private String statusSemCorpo(BrowserClient b, String path) throws Exception {
        return statusSemCorpo(b, path, 40_000_000L);
    }

    /** Envia so o cabecalho (com o Content-Length declarado) e 1 KiB; devolve a linha de status, ou falha em 10 s. */
    private String statusSemCorpo(BrowserClient b, String path, long declared) throws Exception {
        try (Socket s = new Socket("localhost", port)) {
            s.setSoTimeout(10_000);
            StringBuilder h = new StringBuilder("PUT " + path + " HTTP/1.1\r\nHost: localhost\r\nContent-Type: application/zip\r\n");
            h.append("Content-Length: ").append(declared).append("\r\n");
            h.append("Origin: ").append(b.origin).append("\r\n");
            h.append("X-CSRF-Token: ").append(b.csrf).append("\r\n");
            h.append("Cookie: ");
            h.append(String.join("; ", b.cookies().entrySet().stream().map(e -> e.getKey() + "=" + e.getValue()).toList())).append("\r\n\r\n");
            OutputStream out = s.getOutputStream();
            out.write(h.toString().getBytes(StandardCharsets.US_ASCII));
            out.write(new byte[1024]);
            out.flush();
            InputStream in = s.getInputStream();
            StringBuilder line = new StringBuilder();
            int c;
            while ((c = in.read()) != -1 && c != '\n') {
                line.append((char) c);
            }
            return line.toString().trim();
        }
    }
}
