package com.nekkora.platform.artifact;

import java.nio.ByteBuffer;
import java.nio.charset.CharacterCodingException;
import java.nio.charset.CodingErrorAction;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.HexFormat;
import java.util.List;
import java.util.Map;
import java.util.Set;

/**
 * AMBIENTE-PYTHON-002: o {@code requirements.txt} da RAIZ de um pacote enviado, lido ESTATICAMENTE na conferencia do envio
 * ({@link PackageInspector}), com as regras de {@link RequirementsText}. So conta o arquivo que faz parte do pacote (listado no
 * manifesto ou no descritor, com o hash conferido); subpastas nao sao procuradas. Nada e executado, instalado ou buscado.
 *
 * <p>O resultado e informativo: a lista que vale para a versao continua sendo a do manifesto (fixa) mais o que for declarado na
 * Platform. A tela mostra o que foi achado para a pessoa conferir e adotar.
 *
 * @param status FOUND, ABSENT (nao ha o arquivo na raiz do pacote), TOO_LARGE (acima de {@link #MAX_BYTES}) ou UNREADABLE (nao e
 *               texto UTF-8)
 * @param sha256 SHA-256 dos bytes do arquivo (so em FOUND, TOO_LARGE e UNREADABLE)
 * @param lines as linhas com conteudo e a situacao de cada uma (so em FOUND; no maximo {@link #MAX_LINES})
 * @param dependencies as dependencias exatas, sem repeticao, na ordem (so em FOUND)
 * @param resolved nenhuma linha com problema e no maximo 200 dependencias (so em FOUND)
 * @param truncated havia mais de {@link #MAX_LINES} linhas com conteudo: as excedentes nao foram guardadas e o arquivo conta como
 *                  nao resolvido
 */
public record PackageRequirements(String status, String sha256, List<RequirementsText.Line> lines, List<String> dependencies, boolean resolved,
                                  boolean truncated) {

    public static final String FILE = "requirements.txt";
    /** O mesmo teto do aplicativo (1 MiB) seria grande para guardar; o texto lido pela Platform tem ate 256 KiB. */
    public static final int MAX_BYTES = 256 * 1024;
    public static final int MAX_LINES = 400;
    static final int MAX_DEPENDENCIES = 200;

    public static PackageRequirements absent() {
        return new PackageRequirements("ABSENT", null, List.of(), List.of(), false, false);
    }

    /** Le o arquivo da raiz, se ele for um dos arquivos declarados do pacote. {@code files}: caminhos relativos a raiz do pacote. */
    public static PackageRequirements read(Map<String, byte[]> files, Set<String> declared) {
        byte[] data = declared.contains(FILE) ? files.get(FILE) : null;
        if (data == null) {
            return absent();
        }
        String sha = sha256(data);
        if (data.length > MAX_BYTES) {
            return new PackageRequirements("TOO_LARGE", sha, List.of(), List.of(), false, false);
        }
        String text;
        try {
            text = StandardCharsets.UTF_8.newDecoder().onMalformedInput(CodingErrorAction.REPORT).onUnmappableCharacter(CodingErrorAction.REPORT)
                    .decode(ByteBuffer.wrap(data)).toString();
        } catch (CharacterCodingException e) {
            return new PackageRequirements("UNREADABLE", sha, List.of(), List.of(), false, false);
        }
        if (!text.isEmpty() && text.charAt(0) == 0xFEFF) {
            text = text.substring(1);
        }
        RequirementsText.Parsed p = RequirementsText.parse(text);
        boolean truncated = p.lines().size() > MAX_LINES;
        List<RequirementsText.Line> lines = truncated ? p.lines().subList(0, MAX_LINES) : p.lines();
        boolean resolved = !truncated && p.resolved() && p.dependencies().size() <= MAX_DEPENDENCIES;
        return new PackageRequirements("FOUND", sha, List.copyOf(lines), truncated ? List.of() : p.dependencies(), resolved, truncated);
    }

    private static String sha256(byte[] data) {
        try {
            return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(data));
        } catch (NoSuchAlgorithmException e) {
            throw new IllegalStateException(e);
        }
    }
}
