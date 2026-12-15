package com.nekkora.agentgateway;

import static org.assertj.core.api.Assertions.assertThat;

import java.io.InputStream;
import java.io.OutputStream;
import java.net.Socket;
import java.nio.charset.StandardCharsets;
import java.util.UUID;

import org.junit.jupiter.api.Test;
import org.springframework.boot.test.web.server.LocalServerPort;

/**
 * SEGURANCA-001 (GW-04): o PUT de arquivo de resultado (ate 20 MiB) so le o corpo DEPOIS da credencial da maquina e da
 * tentativa. Antes, o Spring lia os 20 MiB na resolucao do argumento, sem credencial nenhuma. A prova: o pedido declara 15 MB
 * e so manda 1 KiB; recusado sem ler o corpo, a resposta chega na hora (lendo, o socket do teste estouraria em 10 s).
 */
class CorpoDepoisDaCredencialIT extends RemoteEnabledGatewayIT {

    @LocalServerPort
    int porta;

    @Test
    void semCredencialORecebimentoERecusadoSemLerOCorpo() throws Exception {
        assertThat(statusSemCorpo(null)).startsWith("HTTP/1.1 401");
    }

    @Test
    void credencialDesconhecidaERecusadaSemLerOCorpo() throws Exception {
        String falsa = "nka1." + UUID.randomUUID() + "." + UUID.randomUUID() + "." + "A".repeat(43);
        assertThat(statusSemCorpo(falsa)).startsWith("HTTP/1.1 401");
    }

    private String statusSemCorpo(String bearer) throws Exception {
        try (Socket s = new Socket("localhost", porta)) {
            s.setSoTimeout(10_000);
            StringBuilder h = new StringBuilder("PUT /agent/api/v1/remote/attempts/" + UUID.randomUUID() + "/results/1 HTTP/1.1\r\nHost: localhost\r\n");
            h.append("Content-Type: application/octet-stream\r\nNekkora-Agent-Contract: 1.0\r\nContent-Length: 15000000\r\n");
            // IP de origem proprio (so 2 falhas): nao encosta no bloqueio por IP dos outros testes deste contexto
            h.append("X-Forwarded-For: 10.66.").append((int) (Math.random() * 250)).append('.').append(1 + (int) (Math.random() * 250)).append("\r\n");
            if (bearer != null) {
                h.append("Authorization: Bearer ").append(bearer).append("\r\n");
            }
            h.append("\r\n");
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
