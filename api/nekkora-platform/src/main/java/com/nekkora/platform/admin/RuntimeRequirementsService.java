package com.nekkora.platform.admin;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.time.OffsetDateTime;
import java.util.ArrayList;
import java.util.HexFormat;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.jdbc.core.simple.JdbcClient;

import com.nekkora.platform.session.ValidSession;
import com.nekkora.core.web.ApiError;
import com.nekkora.core.web.ApiException;
import com.nekkora.platform.access.WorkspaceAccess;
import com.nekkora.platform.admin.AccessActions.Failure;
import com.nekkora.platform.artifact.RequirementsText;

import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;
import tools.jackson.databind.node.ArrayNode;
import tools.jackson.databind.node.ObjectNode;

/**
 * Dependencias de execucao DECLARADAS na Platform (PLATFORM-CLIENT-EXECUCAO-REMOTA-001, T01c parte 2; por versao desde a
 * AMBIENTE-PYTHON-002, 077).
 * <ul>
 * <li>a leitura e ESTATICA ({@link RequirementsText}, as mesmas regras do aplicativo): so {@code nome==versao} entra; uma
 * linha que nao se representa e dita por linha e IMPEDE salvar. Nada e instalado, resolvido ou baixado;</li>
 * <li>cada declaracao e uma REVISAO nova (append-only), com quem declarou e o hash da lista. A numeracao e uma por automacao;</li>
 * <li>077: a declaracao e DA VERSAO. A revisao que vale para uma versao e a mais recente dela; sem nenhuma, a mais recente da
 * automacao (as declaracoes antigas, de antes da 077), exatamente como valia antes. Declarar na versao 2 nao muda a versao 1;</li>
 * <li>o EFETIVO de uma versao e o manifesto DESSA versao (fixo) mais os acrescimos da revisao que vale para ela. A mesma
 * biblioteca com versao (ou extras) diferente da do manifesto e CONFLITO; o manifesto nunca e enfraquecido nem substituido.</li>
 * </ul>
 * Declarar nao muda o pacote, nao verifica maquina nenhuma e nao autoriza execucao.
 */
public class RuntimeRequirementsService {

    private static final Logger LOG = LoggerFactory.getLogger(RuntimeRequirementsService.class);
    private static final JsonMapper JSON = JsonMapper.builder().build();
    private static final List<String> SOURCES = List.of("PACKAGE", "FILE", "TEXT", "NONE_CONFIRMED", "COMPOSED");
    /** Origem de uma biblioteca acrescentada na versao. AUTOMATION: trazida da declaracao antiga da automacao. */
    static final List<String> ORIGINS = List.of("PACKAGE_FILE", "IMPORT", "MANUAL", "AUTOMATION");
    static final int MAX_DEPENDENCIES = 200;
    static final int ACT_REQUIREMENTS_DECLARED = 10;

    /** Uma linha lida do texto. {@code problem}: impede salvar ate ser ajustada. */
    public record Line(int number, String text, String kind, boolean problem, String dependency) {
    }

    /** O que a leitura estatica de um texto encontrou. Nada foi gravado. */
    public record Analysis(List<Line> lines, List<String> dependencies, boolean resolved) {
    }

    /** Uma biblioteca acrescentada na Platform, com a origem dela. */
    public record Item(String dependency, String origin) {
    }

    /**
     * A revisao que vale. {@code scope}: VERSION (declarada nesta versao) ou AUTOMATION (declaracao antiga da automacao, valida
     * para as versoes sem declaracao propria). {@code items}: as acrescentadas com a origem (nas antigas, origem AUTOMATION).
     */
    public record Declared(int revision, String source, List<String> dependencies, String contentSha256, OffsetDateTime declaredAt, String scope,
                           UUID automationVersionId, List<Item> items) {
    }

    /** As dependencias do manifesto de uma versao (fixas: mudar exige outro pacote). */
    public record Published(UUID automationVersionId, int versionNumber, List<String> dependencies) {
    }

    /** A mesma biblioteca declarada com versao ou extras diferentes dos do manifesto. O manifesto prevalece. */
    public record Conflict(String name, String published, String declared) {
    }

    /** {@code resolved}: sem conflito. So um efetivo resolvido, com uma declaracao feita, pode ser usado numa execucao remota. */
    public record Effective(List<String> dependencies, List<Conflict> conflicts, boolean resolved) {
    }

    /** {@code declared} nulo: ninguem declarou ainda. {@code published} nulo: a automacao nao tem versao publicada. */
    public record View(UUID automationId, Declared declared, Published published, Effective effective) {
    }

    /** O requirements.txt da raiz do pacote da versao, lido no envio (077). {@code status} NOT_READ: pacote enviado antes da 077. */
    public record PackageFile(String status, String sha256, List<Line> lines, List<String> dependencies, boolean resolved, boolean truncated,
                              List<String> notInList, List<Conflict> conflicts) {
    }

    /** Maquina com aceite do ambiente por execucao (076) desta versao: uma declaracao nova vai pedir aceite de novo. */
    public record AcceptedMachine(UUID agentId, String name) {
    }

    /**
     * A tela "Dependencias Python" de uma versao. {@code packageDependencies}: as do manifesto, fixas. {@code packageFile}: o
     * requirements.txt do pacote (nulo sem pacote). {@code declared}: a revisao que vale para esta versao.
     */
    public record VersionView(UUID automationId, UUID automationVersionId, int versionNumber, String versionStatus, boolean hasPackage,
                              List<String> packageDependencies, PackageFile packageFile, Declared declared, Effective effective,
                              List<AcceptedMachine> acceptedMachines) {
    }

    /**
     * Uma linha da previa. {@code outcome}: ADDED (entra), ALREADY_IN_PACKAGE (igual a uma fixa do pacote: nao gera linha),
     * ALREADY_LISTED (igual a uma ja acrescentada: nao gera linha), CONFLICT_PACKAGE (outra versao de uma fixa: corrija o
     * pacote), CONFLICT_LISTED (outra versao de uma ja acrescentada, ou de outra linha do texto) ou INVALID (a linha nao se
     * representa; {@code kind} diz por que).
     */
    public record PreviewLine(int number, String text, String kind, String dependency, String outcome, String conflictsWith) {
    }

    /** A previa de uma importacao ou inclusao: nada e gravado. {@code items}: a lista final se for confirmada. */
    public record Preview(List<PreviewLine> lines, List<Item> items, boolean resolved) {
    }

    private final AccessActions actions;
    private final WorkspaceAccess access;

    public RuntimeRequirementsService(AccessActions actions, WorkspaceAccess access) {
        this.actions = actions;
        this.access = access;
    }

    // ------------------------------------------------------------------ automacao (rotas antigas)

    /** A ultima versao publicada: o que esta declarado para ela, o manifesto e o efetivo. Exige automation.read. */
    public View get(UUID org, ValidSession actor, String token, UUID automation) {
        return actions.read(org, j -> {
            actions.requireActor(j, org, actor, token);
            access.requireAutomation(j, org, actor.membershipId(), automation, "automation.read");
            return view(j, org, automation);
        });
    }

    /** Le um texto no formato do requirements.txt e diz, por linha, o que e. Nada e gravado. Exige automation.manage. */
    public Analysis analyze(UUID org, ValidSession actor, String token, UUID automation, String text) {
        if (text == null || text.length() > RequirementsText.MAX_CHARS) {
            throw ApiException.invalid("texto");
        }
        return actions.read(org, j -> {
            actions.requireActor(j, org, actor, token);
            access.requireAutomation(j, org, actor.membershipId(), automation, "automation.manage");
            return analysis(RequirementsText.parse(text));
        });
    }

    /**
     * 077: a declaracao da automacao inteira nao e mais aceita (ela mudaria todas as versoes de uma vez). Exige automation.manage
     * e responde 409 runtime_requirements_by_version; nada e gravado. As declaracoes antigas continuam valendo como estao.
     */
    public View declare(UUID org, ValidSession actor, String token, UUID automation, String source, String text, Integer expectedRevision) {
        actions.read(org, j -> {
            actions.requireActor(j, org, actor, token);
            access.requireAutomation(j, org, actor.membershipId(), automation, "automation.manage");
            return null;
        });
        throw new ApiException(ApiError.RUNTIME_REQUIREMENTS_BY_VERSION, "declare_na_versao");
    }

    // ------------------------------------------------------------------ versao (077)

    private record VersionRow(UUID automationId, UUID workspaceId, int number, short status, boolean hasPackage, List<String> manifest,
                              String requirementsFile) {
    }

    private static VersionRow versionRow(JdbcClient j, UUID org, UUID versionId) {
        return j.sql("""
                SELECT v.automation_id, v.workspace_id, v.version_number, v.status, a.artifact_id IS NOT NULL, coalesce(a.dependencies::text, '[]'),
                       a.requirements_file::text
                  FROM public.automation_versions v
                  LEFT JOIN public.automation_artifacts a ON a.organization_id = v.organization_id AND a.automation_version_id = v.automation_version_id
                       AND a.sha256 = (v.command_json -> 'artifact' ->> 'sha256')
                 WHERE v.organization_id = ? AND v.automation_version_id = ?
                """).param(org).param(versionId).query((rs, n) -> new VersionRow(rs.getObject(1, UUID.class), rs.getObject(2, UUID.class), rs.getInt(3),
                rs.getShort(4), rs.getBoolean(5), strings(rs.getString(6)), rs.getString(7))).optional()
                .orElseThrow(() -> AccessActions.refuse(Failure.TARGET_NOT_FOUND, "versao"));
    }

    /** "Dependencias Python" de uma versao (rascunho ou publicada). Exige automation.read no ambiente da automacao. */
    public VersionView getVersion(UUID org, ValidSession actor, String token, UUID versionId) {
        return actions.read(org, j -> {
            actions.requireActor(j, org, actor, token);
            VersionRow v = versionRow(j, org, versionId);
            access.requireAutomation(j, org, actor.membershipId(), v.automationId(), "automation.read");
            return versionView(j, org, versionId, v);
        });
    }

    /**
     * Previa, sem gravar, de acrescentar um texto (requirements.txt importado, ou uma biblioteca digitada) a lista atual
     * {@code current} (o que a pessoa ve na tela, ainda nao salvo). {@code mode} ADD (adicionar a lista) ou REPLACE (substituir
     * as acrescentadas na Platform; as do pacote ficam). {@code origin}: IMPORT, MANUAL ou PACKAGE_FILE (adotar as do requirements.txt do pacote). Exige automation.manage.
     */
    public Preview preview(UUID org, ValidSession actor, String token, UUID versionId, List<Item> current, String text, String mode, String origin) {
        if (text == null || text.length() > RequirementsText.MAX_CHARS || !List.of("ADD", "REPLACE").contains(String.valueOf(mode))
                || !List.of("IMPORT", "MANUAL", "PACKAGE_FILE").contains(String.valueOf(origin))) {
            throw ApiException.invalid("previa");
        }
        List<Item> mine = validItems(current, false);
        return actions.read(org, j -> {
            actions.requireActor(j, org, actor, token);
            VersionRow v = versionRow(j, org, versionId);
            access.requireAutomation(j, org, actor.membershipId(), v.automationId(), "automation.manage");
            return preview(v.manifest(), "REPLACE".equals(mode) ? List.of() : mine, RequirementsText.parse(text), origin);
        });
    }

    /**
     * Declara as bibliotecas acrescentadas desta versao: cria a revisao seguinte, so desta versao (origem COMPOSED). Lista vazia =
     * "so as do pacote". Uma linha que nao se representa, uma repetida com outra versao ou um conflito com uma dependencia fixa do
     * pacote recusam tudo (409 runtime_requirements_unresolved / runtime_requirements_conflict) e nada e gravado. Igual a uma
     * fixa do pacote: nao e gravada de novo. {@code expectedRevision}: a revisao que valia para a versao quando a pessoa viu
     * (nulo = nenhuma); se mudou, 409 runtime_requirements_changed. Exige automation.manage.
     */
    public VersionView declareVersion(UUID org, ValidSession actor, String token, UUID versionId, List<Item> items, Integer expectedRevision) {
        List<Item> asked = validItems(items, true);
        return actions.write(org, j -> {
            actions.requireActor(j, org, actor, token);
            VersionRow v = versionRow(j, org, versionId);
            access.requireAutomation(j, org, actor.membershipId(), v.automationId(), "automation.manage");
            if (v.status() != 1 && v.status() != 2) {
                throw AccessActions.refuse(Failure.CONFLICT, "versao_arquivada");
            }
            actions.lockOrganizationAndActor(j, org, actor.userId());
            // a automacao e a trava da sequencia de revisoes
            j.sql("SELECT 1 FROM public.automations WHERE organization_id = ? AND automation_id = ? FOR UPDATE").param(org).param(v.automationId())
                    .query(Integer.class).single();
            Declared now = declaredFor(j, org, v.automationId(), versionId);
            if ((expectedRevision == null ? 0 : expectedRevision) != (now == null ? 0 : now.revision())) {
                throw new ApiException(ApiError.RUNTIME_REQUIREMENTS_CHANGED, "revisao_mudou");
            }
            List<Item> kept = withoutPackageRepeats(v.manifest(), asked);
            int next = j.sql("SELECT coalesce(max(revision_number), 0) + 1 FROM public.automation_runtime_requirements WHERE organization_id = ? AND automation_id = ?")
                    .param(org).param(v.automationId()).query(Integer.class).single();
            ArrayNode deps = JSON.createArrayNode();
            ArrayNode its = JSON.createArrayNode();
            StringBuilder content = new StringBuilder("COMPOSED");
            for (Item i : kept) {
                deps.add(i.dependency());
                ObjectNode o = its.addObject();
                o.put("dependency", i.dependency());
                o.put("origin", i.origin());
                content.append('\n').append(i.dependency()).append('\t').append(i.origin());
            }
            j.sql("INSERT INTO public.automation_runtime_requirements (automation_id, revision_number, organization_id, workspace_id, source, dependencies, "
                            + "content_sha256, declared_by_membership_id, automation_version_id, items) VALUES (?, ?, ?, ?, 5, ?::jsonb, ?, ?, ?, ?::jsonb)")
                    .param(v.automationId()).param(next).param(org).param(v.workspaceId()).param(deps.toString()).param(sha256(content.toString()))
                    .param(actor.membershipId()).param(versionId).param(its.toString()).update();
            j.sql("INSERT INTO public.automation_admin_events (organization_id, act, actor_membership_id, workspace_id, automation_id, automation_version_id, "
                    + "correlation_id) VALUES (?, ?, ?, ?, ?, ?, ?)").param(org).param((short) ACT_REQUIREMENTS_DECLARED).param(actor.membershipId())
                    .param(v.workspaceId()).param(v.automationId()).param(versionId).param(AccessActions.correlation()).update();
            LOG.info("evento=automacao.dependencias_declaradas automacao={} versao={} revisao={} acrescimos={}", v.automationId(), versionId, next, kept.size());
            return versionView(j, org, versionId, versionRow(j, org, versionId));
        });
    }

    /** Itens bem formados: cada um e UMA dependencia exata, origem conhecida, sem nome repetido. {@code forSave}: conflito vira 409. */
    private static List<Item> validItems(List<Item> items, boolean forSave) {
        if (items == null || items.size() > MAX_DEPENDENCIES) {
            throw ApiException.invalid("itens");
        }
        Map<String, Item> byName = new LinkedHashMap<>();
        for (Item i : items) {
            if (i == null || i.dependency() == null || i.dependency().length() > 200 || !ORIGINS.contains(String.valueOf(i.origin()))) {
                throw ApiException.invalid("itens");
            }
            RequirementsText.Parsed p = RequirementsText.parse(i.dependency());
            if (p.lines().size() != 1 || p.lines().get(0).kind() != RequirementsText.Kind.EXACT) {
                if (forSave) {
                    throw new ApiException(ApiError.RUNTIME_REQUIREMENTS_UNRESOLVED, "item_invalido");
                }
                throw ApiException.invalid("itens");
            }
            String dep = p.dependencies().get(0);
            Item prior = byName.get(RequirementsText.key(dep));
            if (prior != null) {
                if (RequirementsText.sameness(prior.dependency()).equals(RequirementsText.sameness(dep))) {
                    continue; // repetida igual: uma linha so
                }
                throw new ApiException(ApiError.RUNTIME_REQUIREMENTS_CONFLICT, "acrescentadas_em_conflito");
            }
            byName.put(RequirementsText.key(dep), new Item(dep, i.origin()));
        }
        return List.copyOf(byName.values());
    }

    /** Tira as iguais a uma fixa do pacote; uma com outra versao (ou extras) e conflito: corrigir o pacote. */
    private static List<Item> withoutPackageRepeats(List<String> manifest, List<Item> items) {
        Map<String, String> fixed = new LinkedHashMap<>();
        manifest.forEach(d -> fixed.putIfAbsent(RequirementsText.key(d), d));
        List<Item> out = new ArrayList<>();
        for (Item i : items) {
            String f = fixed.get(RequirementsText.key(i.dependency()));
            if (f == null) {
                out.add(i);
            } else if (!RequirementsText.sameness(f).equals(RequirementsText.sameness(i.dependency()))) {
                throw new ApiException(ApiError.RUNTIME_REQUIREMENTS_CONFLICT, "conflito_com_o_pacote");
            }
        }
        return out;
    }

    /** A previa: cada linha do texto contra as fixas do pacote, as ja acrescentadas e as linhas anteriores do proprio texto. */
    static Preview preview(List<String> manifest, List<Item> current, RequirementsText.Parsed parsed, String origin) {
        Map<String, String> fixed = new LinkedHashMap<>();
        manifest.forEach(d -> fixed.putIfAbsent(RequirementsText.key(d), d));
        Map<String, Item> listed = new LinkedHashMap<>();
        current.forEach(i -> listed.putIfAbsent(RequirementsText.key(i.dependency()), i));
        List<Item> out = new ArrayList<>(current);
        List<PreviewLine> lines = new ArrayList<>();
        boolean resolved = true;
        Map<String, String> fromText = new LinkedHashMap<>();
        for (RequirementsText.Line l : parsed.lines()) {
            if (l.kind() == RequirementsText.Kind.DUPLICATE) {
                lines.add(new PreviewLine(l.number(), l.text(), l.kind().name(), null, "ALREADY_LISTED", null));
                continue;
            }
            if (l.kind() != RequirementsText.Kind.EXACT) {
                lines.add(new PreviewLine(l.number(), l.text(), l.kind().name(), null, "INVALID", null));
                resolved = false;
                continue;
            }
            String dep = l.dependency();
            String key = RequirementsText.key(dep);
            String f = fixed.get(key);
            Item prior = listed.get(key);
            String outcome;
            String with = null;
            if (f != null) {
                boolean same = RequirementsText.sameness(f).equals(RequirementsText.sameness(dep));
                outcome = same ? "ALREADY_IN_PACKAGE" : "CONFLICT_PACKAGE";
                with = f;
            } else if (prior != null) {
                boolean same = RequirementsText.sameness(prior.dependency()).equals(RequirementsText.sameness(dep));
                outcome = same ? "ALREADY_LISTED" : "CONFLICT_LISTED";
                with = prior.dependency();
            } else {
                outcome = "ADDED";
                Item it = new Item(dep, origin);
                listed.put(key, it);
                out.add(it);
                fromText.put(key, dep);
            }
            if (outcome.startsWith("CONFLICT")) {
                resolved = false;
            }
            lines.add(new PreviewLine(l.number(), l.text(), l.kind().name(), dep, outcome, with));
        }
        if (out.size() > MAX_DEPENDENCIES) {
            resolved = false;
        }
        return new Preview(List.copyOf(lines), List.copyOf(out), resolved);
    }

    private static VersionView versionView(JdbcClient j, UUID org, UUID versionId, VersionRow v) {
        Declared declared = declaredFor(j, org, v.automationId(), versionId);
        Effective eff = effective(v.manifest(), declared == null ? List.of() : declared.dependencies());
        PackageFile file = !v.hasPackage() ? null : packageFile(v.requirementsFile(), v.manifest(), declared);
        List<AcceptedMachine> accepted = j.sql("""
                SELECT g.agent_id, a.name FROM public.managed_environment_authorizations g
                  JOIN public.agents a ON a.organization_id = g.organization_id AND a.agent_id = g.agent_id
                 WHERE g.organization_id = ? AND g.automation_version_id = ? AND g.revoked_at IS NULL ORDER BY a.name, g.agent_id
                """).param(org).param(versionId).query((rs, n) -> new AcceptedMachine(rs.getObject(1, UUID.class), rs.getString(2))).list();
        String status = switch (v.status()) {
            case 1 -> "DRAFT";
            case 2 -> "PUBLISHED";
            default -> "ARCHIVED";
        };
        return new VersionView(v.automationId(), versionId, v.number(), status, v.hasPackage(), v.manifest(), file, declared, eff, List.copyOf(accepted));
    }

    private static PackageFile packageFile(String json, List<String> manifest, Declared declared) {
        if (json == null) {
            return new PackageFile("NOT_READ", null, List.of(), List.of(), false, false, List.of(), List.of());
        }
        JsonNode n = JSON.readTree(json);
        List<Line> lines = new ArrayList<>();
        n.path("lines").forEach(l -> lines.add(new Line(l.path("number").asInt(), l.path("text").asString(), l.path("kind").asString(),
                RequirementsText.Kind.valueOf(l.path("kind").asString()).problem(), l.path("dependency").isNull() ? null : l.path("dependency").asString(null))));
        List<String> deps = new ArrayList<>();
        n.path("dependencies").forEach(d -> deps.add(d.asString()));
        // o que o arquivo traz e a lista (fixas + acrescentadas) ainda nao tem; e o que contradiz uma fixa do pacote
        Map<String, String> fixed = new LinkedHashMap<>();
        manifest.forEach(d -> fixed.putIfAbsent(RequirementsText.key(d), d));
        Map<String, String> added = new LinkedHashMap<>();
        if (declared != null) {
            declared.dependencies().forEach(d -> added.putIfAbsent(RequirementsText.key(d), d));
        }
        List<String> notInList = new ArrayList<>();
        List<Conflict> conflicts = new ArrayList<>();
        for (String d : deps) {
            String k = RequirementsText.key(d);
            String f = fixed.get(k);
            if (f != null) {
                if (!RequirementsText.sameness(f).equals(RequirementsText.sameness(d))) {
                    conflicts.add(new Conflict(k, f, d));
                }
            } else if (!added.containsKey(k)) {
                notInList.add(d);
            }
        }
        return new PackageFile(n.path("status").asString(), n.path("sha256").isNull() ? null : n.path("sha256").asString(null), List.copyOf(lines),
                List.copyOf(deps), n.path("resolved").asBoolean(), n.path("truncated").asBoolean(), List.copyOf(notInList), List.copyOf(conflicts));
    }

    /** O JSON gravado em automation_artifacts.requirements_file na conferencia do envio (077). */
    public static String packageFileJson(com.nekkora.platform.artifact.PackageRequirements r) {
        if (r == null) {
            return null;
        }
        ObjectNode o = JSON.createObjectNode();
        o.put("status", r.status());
        if (r.sha256() == null) {
            o.putNull("sha256");
        } else {
            o.put("sha256", r.sha256());
        }
        ArrayNode lines = o.putArray("lines");
        for (RequirementsText.Line l : r.lines()) {
            ObjectNode x = lines.addObject();
            x.put("number", l.number());
            x.put("text", l.text());
            x.put("kind", l.kind().name());
            if (l.dependency() == null) {
                x.putNull("dependency");
            } else {
                x.put("dependency", l.dependency());
            }
        }
        ArrayNode deps = o.putArray("dependencies");
        r.dependencies().forEach(deps::add);
        o.put("resolved", r.resolved());
        o.put("truncated", r.truncated());
        return o.toString();
    }

    private static Analysis analysis(RequirementsText.Parsed p) {
        List<Line> lines = new ArrayList<>();
        for (RequirementsText.Line l : p.lines()) {
            lines.add(new Line(l.number(), l.text(), l.kind().name(), l.kind().problem(), l.dependency()));
        }
        return new Analysis(lines, p.dependencies(), p.resolved() && p.dependencies().size() <= MAX_DEPENDENCIES);
    }

    // ------------------------------------------------------------------ o que vale

    /**
     * 077: a revisao que vale para a versao (mesma regra de {@code automation_requirements_revision_for} no banco): a mais
     * recente da propria versao; sem nenhuma, a mais recente da automacao (declaracao antiga). {@code versionId} nulo: so a da
     * automacao.
     */
    static Declared declaredFor(JdbcClient j, UUID org, UUID automation, UUID versionId) {
        return j.sql("""
                SELECT revision_number, source, dependencies::text, content_sha256, declared_at, automation_version_id, items::text
                  FROM public.automation_runtime_requirements
                 WHERE organization_id = ? AND automation_id = ? AND (automation_version_id = ? OR automation_version_id IS NULL)
                 ORDER BY (automation_version_id IS NULL), revision_number DESC LIMIT 1
                """).param(org).param(automation).param(versionId).query((rs, n) -> {
            List<String> deps = strings(rs.getString(3));
            UUID v = rs.getObject(6, UUID.class);
            List<Item> items = new ArrayList<>();
            if (rs.getString(7) != null) {
                JSON.readTree(rs.getString(7)).forEach(i -> items.add(new Item(i.path("dependency").asString(), i.path("origin").asString())));
            } else {
                deps.forEach(d -> items.add(new Item(d, "AUTOMATION")));
            }
            return new Declared(rs.getInt(1), SOURCES.get(rs.getShort(2) - 1), deps, rs.getString(4), rs.getObject(5, OffsetDateTime.class),
                    v == null ? "AUTOMATION" : "VERSION", v, List.copyOf(items));
        }).optional().orElse(null);
    }

    /**
     * AMBIENTE-PYTHON-001 (correcao A1) e 077: a lista efetiva de UMA versao publicada - o manifesto DESSA versao com os acrescimos
     * da revisao que vale para ELA. E a que a solicitacao de execucao remota congela, a que a resolucao do ambiente resolve e a que
     * o aceite fixa.
     */
    static View view(JdbcClient j, UUID org, UUID automation, UUID versionId) {
        Published published = j.sql("SELECT v.automation_version_id, v.version_number, coalesce(a.dependencies::text, '[]') FROM public.automation_versions v "
                        + "LEFT JOIN public.automation_artifacts a ON a.organization_id = v.organization_id AND a.automation_version_id = v.automation_version_id "
                        + "WHERE v.organization_id = ? AND v.automation_id = ? AND v.automation_version_id = ? AND v.status = 2").param(org).param(automation)
                .param(versionId).query((rs, n) -> new Published(rs.getObject(1, UUID.class), rs.getInt(2), strings(rs.getString(3)))).optional().orElse(null);
        Declared declared = declaredFor(j, org, automation, versionId);
        return new View(automation, declared, published, effective(published == null ? List.of() : published.dependencies(),
                declared == null ? List.of() : declared.dependencies()));
    }

    /** A ultima versao publicada: o manifesto dela com os acrescimos da revisao que vale para ela. */
    static View view(JdbcClient j, UUID org, UUID automation) {
        Published published = j.sql("SELECT v.automation_version_id, v.version_number, coalesce(a.dependencies::text, '[]') FROM public.automation_versions v "
                        + "LEFT JOIN public.automation_artifacts a ON a.organization_id = v.organization_id AND a.automation_version_id = v.automation_version_id "
                        + "WHERE v.organization_id = ? AND v.automation_id = ? AND v.status = 2 ORDER BY v.version_number DESC LIMIT 1").param(org).param(automation)
                .query((rs, n) -> new Published(rs.getObject(1, UUID.class), rs.getInt(2), strings(rs.getString(3)))).optional().orElse(null);
        Declared declared = declaredFor(j, org, automation, published == null ? null : published.automationVersionId());
        return new View(automation, declared, published, effective(published == null ? List.of() : published.dependencies(),
                declared == null ? List.of() : declared.dependencies()));
    }

    /** Manifesto primeiro, depois os acrescimos que nao repetem o manifesto. Mesma biblioteca com declaracao diferente: conflito. */
    static Effective effective(List<String> published, List<String> declared) {
        Map<String, String> byName = new LinkedHashMap<>();
        for (String d : published) {
            byName.putIfAbsent(RequirementsText.key(d), d);
        }
        List<String> out = new ArrayList<>(byName.values());
        List<Conflict> conflicts = new ArrayList<>();
        for (String d : declared) {
            String name = RequirementsText.key(d);
            String mine = byName.get(name);
            if (mine == null) {
                byName.put(name, d);
                out.add(d);
            } else if (!RequirementsText.sameness(mine).equals(RequirementsText.sameness(d))) {
                conflicts.add(new Conflict(name, mine, d));
            }
        }
        return new Effective(List.copyOf(out), List.copyOf(conflicts), conflicts.isEmpty());
    }

    private static List<String> strings(String json) {
        List<String> out = new ArrayList<>();
        JsonNode n = JSON.readTree(json);
        if (n != null && n.isArray()) {
            n.forEach(x -> out.add(x.asString()));
        }
        return List.copyOf(out);
    }

    private static String sha256(String text) {
        try {
            return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(text.getBytes(StandardCharsets.UTF_8)));
        } catch (NoSuchAlgorithmException e) {
            throw new IllegalStateException(e);
        }
    }
}
