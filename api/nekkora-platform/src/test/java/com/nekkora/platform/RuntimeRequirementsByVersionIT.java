package com.nekkora.platform;

import static org.assertj.core.api.Assertions.assertThat;

import java.net.URI;
import java.net.http.HttpRequest;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.Connection;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;

import org.junit.jupiter.api.Test;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;

import com.nekkora.core.testsupport.BrowserClient;
import com.nekkora.platform.artifact.PackageInspector;
import com.nekkora.platform.artifact.PackageInspectorTest;

import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;

/**
 * AMBIENTE-PYTHON-002 (077) - dependencias Python declaradas POR VERSAO, pela API real e pelo papel real nekkora_platform:
 * o requirements.txt da raiz lido no envio do pacote (sem executar nada), a previa da importacao e da inclusao (lista final,
 * linha a linha, nada gravado), a declaracao da versao com a origem de cada biblioteca, as fixas do pacote que nao mudam, a
 * versao 2 que nao muda a versao 1, a declaracao antiga da automacao preservada, permissoes e guardas do banco. O aceite do
 * ambiente por execucao preservado na outra versao e provado em ManagedEnvironmentIT.
 */
class RuntimeRequirementsByVersionIT extends PlatformTestBase {

    private static final JsonMapper JSON = JsonMapper.builder().build();
    private static final Path STORE;

    static {
        try {
            STORE = Files.createTempDirectory("nekkora-artefatos-amb002");
        } catch (Exception e) {
            throw new IllegalStateException(e);
        }
    }

    @DynamicPropertySource
    static void artifacts(DynamicPropertyRegistry r) {
        r.add("nekkora.artefatos.dir", STORE::toString);
    }

    private record Ctx(Org org, BrowserClient admin, String o, String workspace, String automation) {
        String reqs(String version) {
            return o + "/automation-versions/" + version + "/runtime-requirements";
        }
    }

    private Ctx setup() {
        Org org = newOrganization();
        BrowserClient b = browser();
        firstLogin(b, org.id(), new TestUser(org.adminId(), org.adminEmail(), PASSWORD.toCharArray()));
        String o = "/api/v1/o/" + org.id();
        BrowserClient.Response ws = b.post(o + "/workspaces", json(Map.of("name", "WS dependencias por versao")));
        assertThat(ws.status()).as(ws.body()).isEqualTo(201);
        BrowserClient.Response au = b.post(o + "/workspaces/" + ws.field("workspaceId") + "/automations", json(Map.of("name", "Conciliacao")));
        assertThat(au.status()).as(au.body()).isEqualTo(201);
        return new Ctx(org, b, o, ws.field("workspaceId"), au.field("automationId"));
    }

    private static String json(Object o) {
        return JSON.writeValueAsString(o);
    }

    private static Map<String, String> item(String dependency, String origin) {
        Map<String, String> m = new LinkedHashMap<>();
        m.put("dependency", dependency);
        m.put("origin", origin);
        return m;
    }

    private static String declareBody(List<Map<String, String>> items, Integer expected) {
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("items", items);
        if (expected != null) {
            m.put("expectedRevision", expected);
        }
        return json(m);
    }

    private static String previewBody(List<Map<String, String>> current, String text, String mode, String origin) {
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("current", current);
        m.put("text", text);
        m.put("mode", mode);
        m.put("origin", origin);
        return json(m);
    }

    private BrowserClient.Response put(BrowserClient b, String path, String body) {
        return b.send(HttpRequest.newBuilder(URI.create("http://localhost:" + port + path)).PUT(HttpRequest.BodyPublishers.ofString(body))
                .header("Content-Type", "application/json"));
    }

    private BrowserClient.Response putZip(Ctx c, String query, byte[] zip) {
        String path = c.o() + "/automations/" + c.automation() + "/draft/artifact" + (query == null ? "" : "?" + query);
        return c.admin().send(HttpRequest.newBuilder(URI.create("http://localhost:" + port + path)).PUT(HttpRequest.BodyPublishers.ofByteArray(zip))
                .header("Content-Type", "application/zip"));
    }

    /** Pacote Python externo valido com as dependencias do descritor e, se dado, um requirements.txt na raiz (listado). */
    private static byte[] external(List<String> deps, String requirements, String marker) throws Exception {
        Map<String, byte[]> files = new LinkedHashMap<>();
        files.put("main.py", ("print('" + marker + "')").getBytes(StandardCharsets.UTF_8));
        if (requirements != null) {
            files.put("requirements.txt", requirements.getBytes(StandardCharsets.UTF_8));
        }
        Map<String, String> hashes = new LinkedHashMap<>();
        files.forEach((k, v) -> hashes.put(k, PackageInspector.fileHash(v)));
        Map<String, Object> d = new LinkedHashMap<>();
        d.put("schema", "nekkora-agent/external-python-package");
        d.put("version", "1.0.0");
        d.put("name", "conciliacao");
        d.put("packageVersion", "1.0.0");
        d.put("entry", "main.py");
        d.put("python", ">=3.10,<3.14");
        d.put("dependencies", deps);
        d.put("files", hashes);
        Map<String, byte[]> zip = new LinkedHashMap<>();
        zip.put("nekkora-external.json", json(d).getBytes(StandardCharsets.UTF_8));
        zip.putAll(files);
        return PackageInspectorTest.zip(zip);
    }

    private static String value(String sql) throws Exception {
        try (Connection c = DB.connectAsSuperuser(); Statement st = c.createStatement(); ResultSet rs = st.executeQuery(sql)) {
            return rs.next() ? rs.getString(1) : null;
        }
    }

    private static String asPlatform(UUID org, String... sqls) {
        try (Connection c = DB.connectAs("nekkora_platform")) {
            c.setAutoCommit(false);
            try (Statement st = c.createStatement()) {
                st.execute("SELECT set_config('nekkora.organization_id', '" + org + "', true)");
                for (String sql : sqls) {
                    st.execute(sql);
                }
                c.commit();
                return "OK";
            } catch (SQLException e) {
                c.rollback();
                return e.getSQLState();
            }
        } catch (SQLException e) {
            throw new IllegalStateException(e);
        }
    }

    private static List<String> strings(JsonNode array) {
        List<String> out = new ArrayList<>();
        array.forEach(n -> out.add(n.asString()));
        return out;
    }

    private String publish(Ctx c, String version) throws Exception {
        String sha = value("SELECT command_json->'artifact'->>'sha256' FROM automation_versions WHERE automation_version_id = '" + version + "'");
        String fp = value("SELECT command_json->'agent_package'->>'fingerprint' FROM automation_versions WHERE automation_version_id = '" + version + "'");
        BrowserClient.Response pub = c.admin().post(c.o() + "/automation-versions/" + version + "/publish",
                json(Map.of("expectedArtifactSha256", sha, "expectedPackageFingerprint", fp)));
        assertThat(pub.status()).as(pub.body()).isEqualTo(200);
        return version;
    }

    @Test
    void oRequirementsDoPacoteELidoNoEnvioEAPreviaDizALinhaEOMotivoSemGravar() throws Exception {
        Ctx c = setup();
        // pacote com uma dependencia fixa no descritor e um requirements.txt com linhas de varios tipos
        String req = "# dependencias\nrequests==2.32.3\npython-dateutil==2.9.0.post0\nnumpy>=2\n\nopenpyxl==3.1.5   # planilhas\n";
        BrowserClient.Response up = putZip(c, null, external(List.of("requests==2.32.3"), req, "a"));
        assertThat(up.status()).as(up.body()).isEqualTo(201);
        String v1 = up.field("automationVersionId");
        JsonNode view = JSON.readTree(c.admin().get(c.reqs(v1)).body());
        assertThat(view.get("versionStatus").asString()).isEqualTo("DRAFT");
        assertThat(strings(view.get("packageDependencies"))).containsExactly("requests==2.32.3");
        JsonNode file = view.get("packageFile");
        assertThat(file.get("status").asString()).isEqualTo("FOUND");
        assertThat(file.get("resolved").asBoolean()).isFalse();
        List<String> lines = new ArrayList<>();
        file.get("lines").forEach(l -> lines.add(l.get("number").asInt() + ":" + l.get("kind").asString() + (l.get("problem").asBoolean() ? "!" : "")));
        assertThat(lines).containsExactly("2:EXACT", "3:EXACT", "4:RANGE!", "6:EXACT");
        // o que o arquivo traz e a lista ainda nao tem (a igual a fixa do pacote nao aparece de novo)
        assertThat(strings(file.get("notInList"))).containsExactly("python-dateutil==2.9.0.post0", "openpyxl==3.1.5");
        assertThat(file.get("conflicts").size()).isZero();
        assertThat(view.get("declared").isNull()).isTrue();
        // nada foi declarado nem gravado alem do pacote
        assertThat(value("SELECT count(*) FROM automation_runtime_requirements WHERE automation_id = '" + c.automation() + "'")).isEqualTo("0");
        assertThat(value("SELECT requirements_file->>'status' FROM automation_artifacts WHERE automation_version_id = '" + v1 + "'")).isEqualTo("FOUND");

        // previa da importacao: a linha 4 (faixa) bloqueia; a igual a fixa nao gera linha; nada e gravado
        List<Map<String, String>> current = List.of(item("idna==3.7", "MANUAL"));
        JsonNode p = JSON.readTree(c.admin().post(c.reqs(v1) + "/preview", previewBody(current, req, "ADD", "IMPORT")).body());
        assertThat(p.get("resolved").asBoolean()).isFalse();
        List<String> outcomes = new ArrayList<>();
        p.get("lines").forEach(l -> outcomes.add(l.get("number").asInt() + ":" + l.get("outcome").asString()));
        assertThat(outcomes).containsExactly("2:ALREADY_IN_PACKAGE", "3:ADDED", "4:INVALID", "6:ADDED");
        // sem a linha da faixa: lista final = a atual + as novas, sem repetir
        String fixed = "requests==2.32.3\npython-dateutil==2.9.0.post0\nopenpyxl==3.1.5\nIDNA==3.7\n";
        p = JSON.readTree(c.admin().post(c.reqs(v1) + "/preview", previewBody(current, fixed, "ADD", "IMPORT")).body());
        assertThat(p.get("resolved").asBoolean()).isTrue();
        List<String> finalList = new ArrayList<>();
        p.get("items").forEach(i -> finalList.add(i.get("dependency").asString() + "/" + i.get("origin").asString()));
        assertThat(finalList).containsExactly("idna==3.7/MANUAL", "python-dateutil==2.9.0.post0/IMPORT", "openpyxl==3.1.5/IMPORT");
        // substituir: troca so as acrescentadas na Platform; as do pacote ficam (nao estao em items)
        p = JSON.readTree(c.admin().post(c.reqs(v1) + "/preview", previewBody(current, "six==1.17.0\n", "REPLACE", "IMPORT")).body());
        finalList.clear();
        p.get("items").forEach(i -> finalList.add(i.get("dependency").asString()));
        assertThat(finalList).containsExactly("six==1.17.0");
        // conflitos: com uma fixa do pacote (corrigir o pacote) e com uma ja acrescentada
        p = JSON.readTree(c.admin().post(c.reqs(v1) + "/preview", previewBody(current, "requests==2.31.0\nidna==3.6\n", "ADD", "IMPORT")).body());
        assertThat(p.get("resolved").asBoolean()).isFalse();
        assertThat(p.get("lines").get(0).get("outcome").asString()).isEqualTo("CONFLICT_PACKAGE");
        assertThat(p.get("lines").get(0).get("conflictsWith").asString()).isEqualTo("requests==2.32.3");
        assertThat(p.get("lines").get(1).get("outcome").asString()).isEqualTo("CONFLICT_LISTED");
        // inclusao manual de uma biblioteca: a mesma previa com origem MANUAL
        p = JSON.readTree(c.admin().post(c.reqs(v1) + "/preview", previewBody(current, "Python_Dateutil==2.9.0.post0", "ADD", "MANUAL")).body());
        assertThat(p.get("items").get(1).get("origin").asString()).isEqualTo("MANUAL");
        // adotar as do requirements.txt do pacote: a mesma previa, com a origem do arquivo do pacote
        p = JSON.readTree(c.admin().post(c.reqs(v1) + "/preview", previewBody(current, "openpyxl==3.1.5", "ADD", "PACKAGE_FILE")).body());
        assertThat(p.get("items").get(1).get("origin").asString()).isEqualTo("PACKAGE_FILE");
        assertThat(value("SELECT count(*) FROM automation_runtime_requirements WHERE automation_id = '" + c.automation() + "'")).isEqualTo("0");
        // previas malformadas
        for (String bad : new String[] {"{}", previewBody(current, "x==1", "MERGE", "IMPORT"), previewBody(current, "x==1", "ADD", "AUTOMATION"),
                previewBody(List.of(item("x>=1", "MANUAL")), "y==1", "ADD", "MANUAL")}) {
            assertThat(c.admin().post(c.reqs(v1) + "/preview", bad).status()).as(bad).isEqualTo(400);
        }

        // um pacote sem requirements.txt na raiz (subpastas: PackageRequirementsTest)
        BrowserClient.Response up2 = putZip(c, "expectedDraftVersionId=" + v1 + "&expectedSha256="
                + value("SELECT command_json->'artifact'->>'sha256' FROM automation_versions WHERE automation_version_id = '" + v1 + "'"),
                external(List.of(), null, "b"));
        assertThat(up2.status()).as(up2.body()).isEqualTo(200);
        assertThat(JSON.readTree(c.admin().get(c.reqs(v1)).body()).get("packageFile").get("status").asString()).isEqualTo("ABSENT");
    }

    @Test
    void aDeclaracaoEDaVersaoComAOrigemDeCadaBibliotecaEAVersao2NaoMudaAVersao1() throws Exception {
        Ctx c = setup();
        assertThat(c.admin().post(c.o() + "/auth/mfa/step-up", json(Map.of("code", code(c.org().adminId())))).status()).isEqualTo(204);
        String v1 = putZip(c, null, external(List.of("requests==2.32.3"), "requests==2.32.3\n", "v1")).field("automationVersionId");
        publish(c, v1);

        // declarar a versao 1: a igual a fixa do pacote nao e gravada de novo; a ordem e a origem ficam
        BrowserClient.Response d1 = put(c.admin(), c.reqs(v1), declareBody(List.of(item("idna==3.7", "MANUAL"), item("Requests==2.32.3", "IMPORT"),
                item("six==1.17.0", "PACKAGE_FILE")), null));
        assertThat(d1.status()).as(d1.body()).isEqualTo(201);
        JsonNode decl = JSON.readTree(d1.body()).get("declared");
        assertThat(decl.get("scope").asString()).isEqualTo("VERSION");
        assertThat(decl.get("source").asString()).isEqualTo("COMPOSED");
        assertThat(decl.get("revision").asInt()).isEqualTo(1);
        assertThat(strings(decl.get("dependencies"))).containsExactly("idna==3.7", "six==1.17.0");
        assertThat(decl.get("items").get(1).get("origin").asString()).isEqualTo("PACKAGE_FILE");
        assertThat(strings(JSON.readTree(d1.body()).get("effective").get("dependencies"))).containsExactly("requests==2.32.3", "idna==3.7", "six==1.17.0");
        assertThat(value("SELECT count(*) FROM automation_admin_events WHERE automation_id = '" + c.automation() + "' AND act = 10 AND automation_version_id = '"
                + v1 + "'")).isEqualTo("1");

        // versao 2 (novo rascunho): sem declaracao propria nao herda a da versao 1 (que e so dela)
        String v2 = putZip(c, null, external(List.of("requests==2.32.3"), null, "v2")).field("automationVersionId");
        JsonNode view2 = JSON.readTree(c.admin().get(c.reqs(v2)).body());
        assertThat(view2.get("declared").isNull()).isTrue();
        BrowserClient.Response d2 = put(c.admin(), c.reqs(v2), declareBody(List.of(item("idna==3.8", "MANUAL")), null));
        assertThat(d2.status()).as(d2.body()).isEqualTo(201);
        assertThat(JSON.readTree(d2.body()).get("declared").get("revision").asInt()).as("numeracao unica da automacao").isEqualTo(2);
        // a versao 1 continua exatamente como estava
        JsonNode again1 = JSON.readTree(c.admin().get(c.reqs(v1)).body());
        assertThat(again1.get("declared").get("revision").asInt()).isEqualTo(1);
        assertThat(strings(again1.get("effective").get("dependencies"))).containsExactly("requests==2.32.3", "idna==3.7", "six==1.17.0");
        assertThat(value("SELECT public.automation_requirements_revision_for('" + c.org().id() + "', '" + c.automation() + "', '" + v1 + "')")).isEqualTo("1");
        assertThat(value("SELECT public.automation_requirements_revision_for('" + c.org().id() + "', '" + c.automation() + "', '" + v2 + "')")).isEqualTo("2");

        // a revisao vista: quem viu "nenhuma" ou outra revisao nao sobrescreve
        for (Integer stale : new Integer[] {null, 2}) {
            BrowserClient.Response r = put(c.admin(), c.reqs(v1), declareBody(List.of(), stale));
            assertThat(r.status()).isEqualTo(409);
            assertThat(r.body()).isEqualTo("{\"error\":\"conflict\",\"reason\":\"runtime_requirements_changed\"}");
        }
        // conflito com a fixa do pacote: recusado inteiro (corrigir o pacote); duas acrescentadas em conflito; item invalido
        BrowserClient.Response cp = put(c.admin(), c.reqs(v1), declareBody(List.of(item("requests==2.31.0", "MANUAL")), 1));
        assertThat(cp.body()).isEqualTo("{\"error\":\"conflict\",\"reason\":\"runtime_requirements_conflict\"}");
        assertThat(put(c.admin(), c.reqs(v1), declareBody(List.of(item("a==1", "MANUAL"), item("A==2", "IMPORT")), 1)).body())
                .contains("runtime_requirements_conflict");
        assertThat(put(c.admin(), c.reqs(v1), declareBody(List.of(item("numpy>=2", "MANUAL")), 1)).body()).contains("runtime_requirements_unresolved");
        assertThat(put(c.admin(), c.reqs(v1), declareBody(List.of(item("x==1", "OUTRA")), 1)).status()).isEqualTo(400);
        // repetida igual na lista: uma linha so; lista vazia = so as do pacote
        BrowserClient.Response same = put(c.admin(), c.reqs(v1), declareBody(List.of(item("idna==3.7", "MANUAL"), item("IDNA==3.7", "IMPORT")), 1));
        assertThat(same.status()).as(same.body()).isEqualTo(201);
        assertThat(strings(JSON.readTree(same.body()).get("declared").get("dependencies"))).containsExactly("idna==3.7");
        BrowserClient.Response only = put(c.admin(), c.reqs(v1), declareBody(List.of(), 3));
        assertThat(only.status()).as(only.body()).isEqualTo(201);
        assertThat(strings(JSON.readTree(only.body()).get("effective").get("dependencies"))).containsExactly("requests==2.32.3");
        assertThat(value("SELECT count(*) FROM automation_runtime_requirements WHERE automation_id = '" + c.automation() + "'")).isEqualTo("4");
    }

    @Test
    void aDeclaracaoAntigaDaAutomacaoContinuaValendoEARotaAntigaNaoGravaMais() throws Exception {
        Ctx c = setup();
        assertThat(c.admin().post(c.o() + "/auth/mfa/step-up", json(Map.of("code", code(c.org().adminId())))).status()).isEqualTo(204);
        String v1 = publish(c, putZip(c, null, external(List.of("requests==2.32.3"), null, "v1")).field("automationVersionId"));
        // uma declaracao de antes da 077 (da automacao), como esta no banco
        assertThat(asPlatform(c.org().id(), "INSERT INTO automation_runtime_requirements (automation_id, revision_number, organization_id, workspace_id, source, "
                + "dependencies, content_sha256, declared_by_membership_id) VALUES ('" + c.automation() + "', 1, '" + c.org().id() + "', '" + c.workspace()
                + "', 3, '[\"idna==3.7\"]'::jsonb, repeat('a', 64), '" + c.org().adminMembership() + "')")).isEqualTo("OK");
        JsonNode view = JSON.readTree(c.admin().get(c.reqs(v1)).body());
        assertThat(view.get("declared").get("scope").asString()).isEqualTo("AUTOMATION");
        assertThat(view.get("declared").get("items").get(0).get("origin").asString()).isEqualTo("AUTOMATION");
        assertThat(strings(view.get("effective").get("dependencies"))).containsExactly("requests==2.32.3", "idna==3.7");
        // a rota antiga continua lendo, e ja nao grava (nada e escrito)
        String old = c.o() + "/automations/" + c.automation() + "/runtime-requirements";
        assertThat(JSON.readTree(c.admin().get(old).body()).get("declared").get("revision").asInt()).isEqualTo(1);
        BrowserClient.Response refused = put(c.admin(), old, "{\"source\":\"PACKAGE\",\"expectedRevision\":1}");
        assertThat(refused.body()).isEqualTo("{\"error\":\"conflict\",\"reason\":\"runtime_requirements_by_version\"}");
        assertThat(value("SELECT count(*) FROM automation_runtime_requirements WHERE automation_id = '" + c.automation() + "'")).isEqualTo("1");
        // a versao 2 sem declaracao propria usa a antiga, como antes; ao declarar na versao 2, a 1 continua com a antiga
        String v2 = publish(c, putZip(c, null, external(List.of(), null, "v2")).field("automationVersionId"));
        assertThat(JSON.readTree(c.admin().get(c.reqs(v2)).body()).get("declared").get("revision").asInt()).isEqualTo(1);
        BrowserClient.Response d2 = put(c.admin(), c.reqs(v2), declareBody(List.of(item("idna==3.7", "AUTOMATION"), item("six==1.17.0", "MANUAL")), 1));
        assertThat(d2.status()).as(d2.body()).isEqualTo(201);
        assertThat(JSON.readTree(c.admin().get(c.reqs(v1)).body()).get("declared").get("scope").asString()).isEqualTo("AUTOMATION");
        assertThat(JSON.readTree(c.admin().get(c.reqs(v2)).body()).get("declared").get("scope").asString()).isEqualTo("VERSION");
        // a rota antiga (ultima publicada = v2) mostra a que vale para ela
        assertThat(JSON.readTree(c.admin().get(old).body()).get("declared").get("revision").asInt()).isEqualTo(2);
        // pacote enviado antes da 077: "nao lido"
        DB.asSuperuser("ALTER TABLE automation_artifacts DISABLE TRIGGER USER",
                "UPDATE automation_artifacts SET requirements_file = NULL WHERE automation_version_id = '" + v1 + "'",
                "ALTER TABLE automation_artifacts ENABLE TRIGGER USER");
        assertThat(JSON.readTree(c.admin().get(c.reqs(v1)).body()).get("packageFile").get("status").asString()).isEqualTo("NOT_READ");
    }

    @Test
    void permissoesIsolamentoEGuardasDoBanco() throws Exception {
        Ctx c = setup();
        String v1 = putZip(c, null, external(List.of(), "idna==3.7\n", "v1")).field("automationVersionId");
        assertThat(put(c.admin(), c.reqs(v1), declareBody(List.of(item("idna==3.7", "PACKAGE_FILE")), null)).status()).isEqualTo(201);
        // VIEWER le e nao declara nem pede previa
        TestUser u = internalUser(c.org(), true, 2);
        String m = value("SELECT membership_id FROM organization_memberships WHERE user_id = '" + u.id() + "'");
        DB.asSuperuser("INSERT INTO workspace_role_assignments (organization_id, workspace_id, membership_id, role_id, scope, status, assigned_by_membership_id) "
                + "SELECT '" + c.org().id() + "', '" + c.workspace() + "', '" + m + "', role_id, 2, 1, '" + c.org().adminMembership() + "' FROM roles WHERE code = 'VIEWER'");
        BrowserClient vb = browser();
        firstLogin(vb, c.org().id(), u);
        assertThat(vb.get(c.reqs(v1)).status()).isEqualTo(200);
        assertThat(put(vb, c.reqs(v1), declareBody(List.of(), 1)).status()).isEqualTo(404);
        assertThat(vb.post(c.reqs(v1) + "/preview", previewBody(List.of(), "x==1", "ADD", "MANUAL")).status()).isEqualTo(404);
        // outra organizacao, sem sessao, versao inexistente
        Ctx foreign = setup();
        assertThat(foreign.admin().get(foreign.o() + "/automation-versions/" + v1 + "/runtime-requirements").status()).isEqualTo(404);
        assertThat(browser().get(c.reqs(v1)).status()).isEqualTo(401);
        assertThat(c.admin().get(c.reqs(UUID.randomUUID().toString())).status()).isEqualTo(404);

        // o banco: declaracao da versao so como lista montada (5) com itens; itens iguais a lista; origem conhecida
        String ins = "INSERT INTO automation_runtime_requirements (automation_id, revision_number, organization_id, workspace_id, source, dependencies, "
                + "content_sha256, declared_by_membership_id, automation_version_id, items) VALUES ('" + c.automation() + "', 2, '" + c.org().id() + "', '"
                + c.workspace() + "', %d, '%s'::jsonb, repeat('a', 64), '" + c.org().adminMembership() + "', %s, %s)";
        String v = "'" + v1 + "'";
        assertThat(asPlatform(c.org().id(), ins.formatted(3, "[\"x==1\"]", v, "NULL"))).as("versao com origem antiga").isEqualTo("23514");
        assertThat(asPlatform(c.org().id(), ins.formatted(5, "[\"x==1\"]", "NULL", "'[{\"dependency\":\"x==1\",\"origin\":\"MANUAL\"}]'::jsonb")))
                .as("lista montada sem versao").isEqualTo("23514");
        assertThat(asPlatform(c.org().id(), ins.formatted(5, "[\"x==1\"]", v, "'[{\"dependency\":\"y==1\",\"origin\":\"MANUAL\"}]'::jsonb")))
                .as("itens diferentes da lista").isEqualTo("23514");
        assertThat(asPlatform(c.org().id(), ins.formatted(5, "[\"x==1\"]", v, "'[{\"dependency\":\"x==1\",\"origin\":\"GIT\"}]'::jsonb")))
                .as("origem desconhecida").isEqualTo("23514");
        assertThat(asPlatform(c.org().id(), ins.formatted(5, "[\"x==1\"]", "'" + UUID.randomUUID() + "'", "'[{\"dependency\":\"x==1\",\"origin\":\"MANUAL\"}]'::jsonb")))
                .as("versao de outra automacao").isEqualTo("23503");
        assertThat(asPlatform(c.org().id(), ins.formatted(5, "[\"x==1\"]", v, "'[{\"dependency\":\"x==1\",\"origin\":\"MANUAL\"}]'::jsonb"))).isEqualTo("OK");
        assertThat(asPlatform(c.org().id(), "UPDATE automation_runtime_requirements SET items = NULL WHERE automation_id = '" + c.automation() + "'"))
                .isEqualTo("42501");
        // a maquina nao le declaracoes nem o requirements.txt guardado
        try (Connection con = DB.connectAs("nekkora_ingestion"); Statement st = con.createStatement()) {
            st.execute("SELECT set_config('nekkora.organization_id', '" + c.org().id() + "', false)");
            st.executeQuery("SELECT requirements_file FROM automation_artifacts");
            throw new AssertionError("a ingestao nao deveria ler");
        } catch (SQLException e) {
            assertThat(e.getSQLState()).isEqualTo("42501");
        }
    }
}
