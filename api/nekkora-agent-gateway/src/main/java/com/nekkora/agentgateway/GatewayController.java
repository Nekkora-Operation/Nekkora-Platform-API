package com.nekkora.agentgateway;

import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;

import jakarta.servlet.http.HttpServletRequest;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.http.CacheControl;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.PutMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

import com.nekkora.core.ratelimit.RedisLimiter;
import com.nekkora.core.web.ApiError;
import com.nekkora.core.web.ApiException;
import com.nekkora.core.web.ClientIpResolver;
import com.nekkora.core.web.RequestContext;
import com.nekkora.core.web.RequestContextFilter;

import tools.jackson.core.StreamReadConstraints;
import tools.jackson.core.StreamReadFeature;
import tools.jackson.core.json.JsonFactory;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;

/**
 * Rotas da maquina ({@code /agent/api/v1}, contrato Platform-Agent 1.0). Sem cookie, sessao nem CSRF: so a credencial de
 * maquina no {@code Authorization}. Toda chamada declara a versao do contrato ({@code Nekkora-Agent-Contract}, maior 1).
 * Corpo JSON estrito: chave duplicada e profundidade acima de 8 sao recusadas antes de qualquer acesso ao banco.
 */
@RestController
public class GatewayController {

    private static final Logger LOG = LoggerFactory.getLogger(GatewayController.class);
    static final String CONTRACT_HEADER = "Nekkora-Agent-Contract";
    static final Duration FAILURE_WINDOW = Duration.ofHours(1);

    static final JsonMapper STRICT = JsonMapper.builder(JsonFactory.builder()
                    .streamReadConstraints(StreamReadConstraints.builder().maxNestingDepth(8).build())
                    .enable(StreamReadFeature.STRICT_DUPLICATE_DETECTION).build())
            .build();

    private final GatewayService service;
    private final MachineCatalog catalog;
    private final RemoteDelivery delivery;
    private final EventIngestion ingestion;
    private final RedisLimiter limiter;
    private final GatewayProperties.Limits limits;

    public GatewayController(GatewayService service, MachineCatalog catalog, RemoteDelivery delivery, EventIngestion ingestion, RedisLimiter limiter,
                             GatewayProperties properties) {
        this.delivery = delivery;
        this.service = service;
        this.catalog = catalog;
        this.ingestion = ingestion;
        this.limiter = limiter;
        this.limits = properties.limits();
    }

    // ------------------------------------------------------------------ resgate (pareamento e rotacao)

    /** PLATFORM-AGENT-V2-002, T06: intencao declarada pelo Agent (pair | rotate); ausente = Agent anterior (comportamento antigo). */
    static final String INTENT_HEADER = "Nekkora-Agent-Intent";

    @PostMapping("/agent/api/v1/enrollments/redeem")
    public ResponseEntity<GatewayService.Redeemed> redeem(@RequestBody(required = false) String body, HttpServletRequest req) {
        requireContract(req);
        String ip = RequestContextFilter.ip(req);
        guardFailures(ip);
        JsonNode n = parse(body);
        MachineToken code = MachineToken.parse(text(n, "code"), MachineToken.ENROLLMENT).orElse(null);
        if (code == null) {
            failure(ip, "codigo_formato");
        }
        JsonNode versions = n.get("contractVersions");
        if (versions == null || !versions.isArray() || versions.size() > 8 || !acceptsMajorOne(versions)) {
            throw new ApiException(ApiError.UNSUPPORTED_CONTRACT, "versoes");
        }
        Optional<MachineToken> current = MachineToken.bearer(req.getHeader("Authorization"));
        GatewayService.Intent intent = GatewayService.Intent.of(req.getHeader(INTENT_HEADER));
        try {
            GatewayService.Redeemed r = service.redeem(code, text(n, "credentialSecret"), text(n, "agentVersion"), current, intent);
            return ResponseEntity.ok().cacheControl(CacheControl.noStore()).body(r);
        } catch (ApiException e) {
            if (e.apiError() == ApiError.UNAUTHENTICATED) {
                failure(ip, e.internalReason());
            }
            throw e;
        }
    }

    // ------------------------------------------------------------------ desvinculo pela maquina (PLATFORM-AGENT-V2-004, T13)

    /**
     * A maquina encerra o PROPRIO vinculo. Autoridade so da credencial; o corpo nao escolhe alvo. 200 = encerrado por esta
     * operacao (inclusive na repeticao); 409 com motivo = ja encerrado de outro modo; 401 = sem prova (nao e conclusao).
     */
    @PostMapping("/agent/api/v1/link/unlink")
    public ResponseEntity<GatewayService.Unlinked> unlink(@RequestBody(required = false) String body, HttpServletRequest req) {
        MachineToken t = machine(req);
        JsonNode n = parse(body);
        UUID operation = uuid(text(n, "operationId"));
        UUID agent = uuid(text(n, "agentId"));
        JsonNode l = n.get("launchedRunRequests");
        if (l == null || !l.isArray() || l.size() > GatewayService.MAX_LAUNCHED) {
            throw ApiException.invalid("pedidos_iniciados");
        }
        List<UUID> launched = new ArrayList<>(l.size());
        for (JsonNode x : l) {
            launched.add(uuid(x.isString() ? x.asString() : null));
        }
        GatewayService.Unlinked r = authenticated(req, () -> service.unlink(t, operation, agent, launched));
        return ResponseEntity.ok().cacheControl(CacheControl.noStore()).body(r);
    }

    // ------------------------------------------------------------------ presenca e autorizacoes

    @PostMapping("/agent/api/v1/heartbeat")
    public GatewayService.Presence heartbeat(@RequestBody(required = false) String body, HttpServletRequest req) {
        MachineToken t = machine(req);
        JsonNode n = parse(body);
        List<String> caps = new ArrayList<>();
        JsonNode c = n.get("capabilities");
        if (c == null || !c.isArray() || c.size() > GatewayService.MAX_CAPABILITIES) {
            throw ApiException.invalid("capacidades");
        }
        c.forEach(x -> caps.add(x.isString() ? x.asString() : "?"));
        GatewayService.RemoteSignals signals = remoteSignals(n.get("remote"));
        return authenticated(req, () -> service.heartbeat(t, text(n, "agentVersion"), text(n, "contractVersion"), caps, signals));
    }

    /** {@code remote} do batimento: ausente = sem sinais; presente = objeto com {@code busy} e {@code diskPressure} booleanos. */
    private static GatewayService.RemoteSignals remoteSignals(JsonNode remote) {
        if (remote == null || remote.isNull()) {
            return GatewayService.RemoteSignals.NONE;
        }
        JsonNode busy = remote.get("busy");
        JsonNode disk = remote.get("diskPressure");
        if (!remote.isObject() || busy == null || !busy.isBoolean() || disk == null || !disk.isBoolean()) {
            throw ApiException.invalid("sinais_remotos");
        }
        return new GatewayService.RemoteSignals(busy.asBoolean(), disk.asBoolean());
    }

    // ------------------------------------------------------------------ execucao remota (PLATFORM-CLIENT-EXECUCAO-REMOTA-001, T01a)

    /** A maquina pausa ou retoma o recebimento de novos trabalhos remotos. Corpo: {@code {"receiving": "ENABLED" | "PAUSED"}}. */
    @PostMapping("/agent/api/v1/remote/receiving")
    public ResponseEntity<GatewayService.Receiving> receiving(@RequestBody(required = false) String body, HttpServletRequest req) {
        MachineToken t = machine(req);
        JsonNode n = parse(body);
        GatewayService.Receiving r = authenticated(req, () -> service.setReceiving(t, text(n, "receiving")));
        return ResponseEntity.ok().cacheControl(CacheControl.noStore()).body(r);
    }

    /**
     * T01b: a maquina habilitada troca a propria credencial. Corpo: {@code {"credentialSecret": "<segredo novo>"}}. A
     * credencial do cabecalho e a ATUAL (ou, so na repeticao da mesma troca, a que esta troca revogou).
     */
    @PostMapping("/agent/api/v1/remote/credential/renew")
    public ResponseEntity<GatewayService.Renewed> renewCredential(@RequestBody(required = false) String body, HttpServletRequest req) {
        MachineToken t = machine(req);
        JsonNode n = parse(body);
        GatewayService.Renewed r = authenticated(req, () -> service.renewCredential(t, text(n, "credentialSecret")));
        return ResponseEntity.ok().cacheControl(CacheControl.noStore()).body(r);
    }

    // ------------------------------------------------------------------ entrega da tentativa (T02)

    /** O que ha para esta maquina: no maximo uma tentativa a receber, ou o aviso de cancelamento da que ela ja recebeu. */
    @GetMapping("/agent/api/v1/remote/next")
    public ResponseEntity<RemoteDelivery.Next> remoteNext(HttpServletRequest req) {
        MachineToken t = machine(req);
        return ResponseEntity.ok().cacheControl(CacheControl.noStore()).body(authenticated(req, () -> delivery.next(t)));
    }

    /** 054: o pedido de verificacao de dependencias pendente desta maquina, para quando ela nao esta perguntando por trabalho. */
    @GetMapping("/agent/api/v1/remote/dependency-checks/pending")
    public ResponseEntity<RemoteDelivery.PendingCheck> remotePendingCheck(HttpServletRequest req) {
        MachineToken t = machine(req);
        return ResponseEntity.ok().cacheControl(CacheControl.noStore()).body(authenticated(req, () -> delivery.pendingCheck(t)));
    }

    /** 054: a maquina responde a verificacao. Corpo: {@code {"outcome", "missing": [...]}} ({@code missing} so com MISSING). */
    @PostMapping("/agent/api/v1/remote/dependency-checks/{check}/answer")
    public ResponseEntity<RemoteDelivery.CheckAnswer> remoteAnswerCheck(@PathVariable String check, @RequestBody(required = false) String body,
                                                                        HttpServletRequest req) {
        MachineToken t = machine(req);
        UUID id = uuid(check);
        JsonNode n = parse(body);
        List<String> missing = null;
        if (n != null && n.has("missing") && !n.get("missing").isNull()) {
            if (!n.get("missing").isArray()) {
                throw ApiException.invalid("verificacao");
            }
            missing = new java.util.ArrayList<>();
            for (JsonNode x : n.get("missing")) {
                if (!x.isString()) {
                    throw ApiException.invalid("verificacao");
                }
                missing.add(x.asString());
            }
        }
        List<String> items = missing;
        RemoteDelivery.CheckAnswer a = authenticated(req, () -> delivery.answerCheck(t, id, text(n, "outcome"), items));
        return ResponseEntity.ok().cacheControl(CacheControl.noStore()).body(a);
    }

    /** A maquina confirma o recebimento. Corpo: {@code {"token", "epoch"}}. */
    @PostMapping("/agent/api/v1/remote/attempts/{attempt}/ack")
    public ResponseEntity<RemoteDelivery.Status> remoteAck(@PathVariable String attempt, @RequestBody(required = false) String body, HttpServletRequest req) {
        MachineToken t = machine(req);
        UUID id = uuid(attempt);
        JsonNode n = parse(body);
        RemoteDelivery.Status s = authenticated(req, () -> delivery.ack(t, id, text(n, "token"), integer(n, "epoch")));
        return ResponseEntity.ok().cacheControl(CacheControl.noStore()).body(s);
    }

    /** A maquina informa o estado e renova o prazo. Corpo: {@code {"token", "epoch", "state", "refusalReason"?, "exitCode"?}}. */
    /** O que a maquina diz dos processos da tentativa: ABSENT, ACTIVE ou UNCERTAIN; nulo quando nao diz (aplicativo antigo). */
    private static String processTree(JsonNode n) {
        if (n == null) {
            return null;
        }
        String t = n.path("processTree").isTextual() ? n.path("processTree").asText() : null;
        if (t != null && !java.util.Set.of("ABSENT", "ACTIVE", "UNCERTAIN").contains(t)) {
            throw com.nekkora.core.web.ApiException.invalid("processTree");
        }
        return t != null ? t : n.path("processAbsent").asBoolean(false) ? "ABSENT" : null;
    }

    @PostMapping("/agent/api/v1/remote/attempts/{attempt}/state")
    public ResponseEntity<RemoteDelivery.Status> remoteState(@PathVariable String attempt, @RequestBody(required = false) String body,
                                                             HttpServletRequest req) {
        MachineToken t = machine(req);
        UUID id = uuid(attempt);
        JsonNode n = parse(body);
        RemoteDelivery.Status s = authenticated(req, () -> delivery.state(t, id, text(n, "token"), integer(n, "epoch"), text(n, "state"),
                text(n, "refusalReason"), integer(n, "exitCode"), processTree(n)));
        return ResponseEntity.ok().cacheControl(CacheControl.noStore()).body(s);
    }

    /** O token e a epoca da atribuicao num GET: em cabecalhos, nunca na URL. */
    static final String ATTEMPT_TOKEN_HEADER = "Nekkora-Attempt-Token";
    static final String ATTEMPT_EPOCH_HEADER = "Nekkora-Attempt-Epoch";

    static final String RESULT_NAME_HEADER = "Nekkora-Result-Name";
    static final String RESULT_SHA_HEADER = "Nekkora-Result-Sha256";

    private static Integer epochHeader(HttpServletRequest req) {
        try {
            return req.getHeader(ATTEMPT_EPOCH_HEADER) == null ? null : Integer.valueOf(req.getHeader(ATTEMPT_EPOCH_HEADER));
        } catch (NumberFormatException e) {
            throw ApiException.invalid("epoca");
        }
    }

    /** T03b: um arquivo de resultado da tentativa. O nome vai no cabecalho, em UTF-8 com escape de URL; os bytes, no corpo. */
    @org.springframework.web.bind.annotation.PutMapping("/agent/api/v1/remote/attempts/{attempt}/results/{number}")
    public ResponseEntity<RemoteDelivery.StoredResult> remoteResult(@PathVariable String attempt, @PathVariable String number,
                                                                    HttpServletRequest req) {
        MachineToken t = machine(req);
        UUID id = uuid(attempt);
        int n;
        String name;
        try {
            n = Integer.parseInt(number);
            name = req.getHeader(RESULT_NAME_HEADER) == null ? null
                    : java.net.URLDecoder.decode(req.getHeader(RESULT_NAME_HEADER).replace("+", "%2B"), java.nio.charset.StandardCharsets.UTF_8);
        } catch (IllegalArgumentException e) {
            throw ApiException.invalid("resultado");
        }
        Integer epoch = epochHeader(req);
        // SEGURANCA-001 (GW-04): credencial, tentativa, token e epoca ANTES do corpo; antes o Spring lia os 20 MiB na resolucao
        // do argumento, mesmo sem credencial (e mesmo com o IP ja bloqueado por falhas)
        authenticated(req, () -> {
            delivery.preauthorizeResult(t, id, req.getHeader(ATTEMPT_TOKEN_HEADER), epoch);
            return null;
        });
        byte[] data = resultBody(req);
        RemoteDelivery.StoredResult r = authenticated(req, () -> delivery.storeResult(t, id, req.getHeader(ATTEMPT_TOKEN_HEADER), epoch, n, name,
                req.getHeader(RESULT_SHA_HEADER), data));
        return ResponseEntity.ok().cacheControl(CacheControl.noStore()).body(r);
    }

    /** T03b: fecha o envio de resultados. Corpo: {@code {"token", "epoch", "sent", "skippedByLimit"}}. */
    @PostMapping("/agent/api/v1/remote/attempts/{attempt}/results/complete")
    public ResponseEntity<RemoteDelivery.ResultsClosure> remoteResultsComplete(@PathVariable String attempt, @RequestBody(required = false) String body,
                                                                               HttpServletRequest req) {
        MachineToken t = machine(req);
        UUID id = uuid(attempt);
        JsonNode n = parse(body);
        RemoteDelivery.ResultsClosure c = authenticated(req, () -> delivery.closeResults(t, id, text(n, "token"), integer(n, "epoch"), integer(n, "sent"),
                integer(n, "skippedByLimit")));
        return ResponseEntity.ok().cacheControl(CacheControl.noStore()).body(c);
    }

    /**
     * T05: um lote de linhas da saida do processo. Corpo: {@code {"token", "epoch", "lines": [{"sequence", "capturedAt",
     * "channel", "truncated", "message"}]}}.
     */
    @PostMapping("/agent/api/v1/remote/attempts/{attempt}/logs")
    public ResponseEntity<RemoteDelivery.LogsAccepted> remoteLogs(@PathVariable String attempt, @RequestBody(required = false) String body,
                                                                  HttpServletRequest req) {
        MachineToken t = machine(req);
        UUID id = uuid(attempt);
        JsonNode n = parse(body);
        JsonNode array = n.get("lines");
        if (array == null || !array.isArray() || array.size() > RemoteDelivery.MAX_LOG_BATCH_LINES) {
            throw ApiException.invalid("lote");
        }
        java.util.List<RemoteDelivery.LogLine> lines = new java.util.ArrayList<>();
        for (JsonNode l : array) {
            Integer sequence = l.isObject() ? integer(l, "sequence") : null;
            JsonNode truncated = l.isObject() ? l.get("truncated") : null;
            if (sequence == null || (truncated != null && !truncated.isBoolean())) {
                throw ApiException.invalid("linha");
            }
            lines.add(new RemoteDelivery.LogLine(sequence, text(l, "capturedAt"), text(l, "channel"), truncated != null && truncated.asBoolean(),
                    text(l, "message")));
        }
        RemoteDelivery.LogsAccepted r = authenticated(req, () -> delivery.storeLogs(t, id, text(n, "token"), integer(n, "epoch"), lines));
        return ResponseEntity.ok().cacheControl(CacheControl.noStore()).body(r);
    }

    /** T05: fecha o envio dos registros. Corpo: {@code {"token", "epoch", "lines", "droppedLines"}}. */
    @PostMapping("/agent/api/v1/remote/attempts/{attempt}/logs/complete")
    public ResponseEntity<RemoteDelivery.LogsClosure> remoteLogsComplete(@PathVariable String attempt, @RequestBody(required = false) String body,
                                                                         HttpServletRequest req) {
        MachineToken t = machine(req);
        UUID id = uuid(attempt);
        JsonNode n = parse(body);
        JsonNode dropped = n.get("droppedLines");
        if (dropped == null || !dropped.isIntegralNumber() || !dropped.canConvertToLong()) {
            throw ApiException.invalid("droppedLines");
        }
        RemoteDelivery.LogsClosure c = authenticated(req, () -> delivery.closeLogs(t, id, text(n, "token"), integer(n, "epoch"), integer(n, "lines"),
                dropped.asLong()));
        return ResponseEntity.ok().cacheControl(CacheControl.noStore()).body(c);
    }

    /**
     * A maquina avisa que removeu, pelo prazo de guarda local, registros ou resultados nao confirmados. Corpo:
     * {@code {"token", "epoch", "kind": "LOGS" | "RESULTS", "localCount"}}.
     */
    @PostMapping("/agent/api/v1/remote/attempts/{attempt}/retention-loss")
    public ResponseEntity<RemoteDelivery.RetentionLoss> remoteRetentionLoss(@PathVariable String attempt, @RequestBody(required = false) String body,
                                                                            HttpServletRequest req) {
        MachineToken t = machine(req);
        UUID id = uuid(attempt);
        JsonNode n = parse(body);
        RemoteDelivery.RetentionLoss r = authenticated(req, () -> delivery.reportRetentionLoss(t, id, text(n, "token"), integer(n, "epoch"), text(n, "kind"),
                integer(n, "localCount")));
        return ResponseEntity.ok().cacheControl(CacheControl.noStore()).body(r);
    }

    /** T03: o pacote da versao fixada na tentativa, so para a maquina que a recebeu e so antes do inicio. */
    @GetMapping("/agent/api/v1/remote/attempts/{attempt}/package")
    public ResponseEntity<byte[]> remotePackage(@PathVariable String attempt, HttpServletRequest req) {
        MachineToken t = machine(req);
        UUID id = uuid(attempt);
        Integer epoch;
        try {
            epoch = req.getHeader(ATTEMPT_EPOCH_HEADER) == null ? null : Integer.valueOf(req.getHeader(ATTEMPT_EPOCH_HEADER));
        } catch (NumberFormatException e) {
            throw ApiException.invalid("epoca");
        }
        RemoteDelivery.Pack p = authenticated(req, () -> delivery.pack(t, id, req.getHeader(ATTEMPT_TOKEN_HEADER), epoch));
        return ResponseEntity.ok().cacheControl(CacheControl.noStore()).contentType(org.springframework.http.MediaType.parseMediaType("application/zip"))
                .header("Nekkora-Package-Sha256", p.sha256()).body(p.bytes());
    }

    // ------------------------------------------------------------------ AMBIENTE-PYTHON-001 (076): ambiente por execucao

    /**
     * A maquina responde a resolucao da lista completa. Corpo: {@code {"outcome", "pythonVersion"?, "pipVersion"?, "lock": [{name,
     * version, sha256, fileName}]?, "failure": {requirement?, phase, summary?}?}}. Campos alem desses recusam o pedido.
     */
    @PostMapping("/agent/api/v1/remote/environment-resolutions/{resolution}/answer")
    public ResponseEntity<RemoteDelivery.ResolutionAnswer> remoteAnswerResolution(@PathVariable String resolution, @RequestBody(required = false) String body,
                                                                                  HttpServletRequest req) {
        MachineToken t = machine(req);
        UUID id = uuid(resolution);
        JsonNode n = parse(body);
        only(n, java.util.Set.of("outcome", "pythonVersion", "pipVersion", "lock", "failure"));
        List<com.nekkora.core.remote.ManagedLock.Item> lock = null;
        JsonNode l = n.get("lock");
        if (l != null && !l.isNull()) {
            if (!l.isArray() || l.size() > com.nekkora.core.remote.ManagedLock.MAX_ITEMS) {
                throw ApiException.invalid("lock");
            }
            lock = new ArrayList<>();
            for (JsonNode x : l) {
                if (!x.isObject()) {
                    throw ApiException.invalid("lock");
                }
                only(x, java.util.Set.of("name", "version", "sha256", "fileName"));
                lock.add(new com.nekkora.core.remote.ManagedLock.Item(text(x, "name"), text(x, "version"), text(x, "sha256"), text(x, "fileName")));
            }
        }
        List<com.nekkora.core.remote.ManagedLock.Item> items = lock;
        RemoteDelivery.Failure failure = failure(n.get("failure"));
        RemoteDelivery.ResolutionAnswer a = authenticated(req, () -> delivery.answerResolution(t, id, text(n, "outcome"), text(n, "pythonVersion"),
                text(n, "pipVersion"), items, failure));
        return ResponseEntity.ok().cacheControl(CacheControl.noStore()).body(a);
    }

    /** A etapa do preparo. Corpo: {@code {"token", "epoch", "stage": "ENV_CREATING" | "DEPS_INSTALLING"}}. */
    @PostMapping("/agent/api/v1/remote/attempts/{attempt}/stage")
    public ResponseEntity<RemoteDelivery.Status> remoteStage(@PathVariable String attempt, @RequestBody(required = false) String body, HttpServletRequest req) {
        MachineToken t = machine(req);
        UUID id = uuid(attempt);
        JsonNode n = parse(body);
        RemoteDelivery.Status s = authenticated(req, () -> delivery.stage(t, id, text(n, "token"), integer(n, "epoch"), text(n, "stage")));
        return ResponseEntity.ok().cacheControl(CacheControl.noStore()).body(s);
    }

    /**
     * O relatorio do preparo. Corpo: {@code {"token", "epoch", "outcome", "pythonVersion"?, "pipVersion"?, "installed": [{name, version,
     * sha256}], "failure"?, "createMs"?, "installMs"?, "log"?}}.
     */
    @PutMapping("/agent/api/v1/remote/attempts/{attempt}/environment-report")
    public ResponseEntity<RemoteDelivery.EnvironmentReport> remoteEnvironmentReport(@PathVariable String attempt, @RequestBody(required = false) String body,
                                                                                    HttpServletRequest req) {
        MachineToken t = machine(req);
        UUID id = uuid(attempt);
        JsonNode n = parse(body);
        only(n, java.util.Set.of("token", "epoch", "outcome", "pythonVersion", "pipVersion", "installed", "failure", "createMs", "installMs", "log"));
        JsonNode in = n.get("installed");
        if (in == null || !in.isArray() || in.size() > com.nekkora.core.remote.ManagedLock.MAX_ITEMS) {
            throw ApiException.invalid("installed");
        }
        List<RemoteDelivery.InstalledItem> installed = new ArrayList<>();
        for (JsonNode x : in) {
            if (!x.isObject()) {
                throw ApiException.invalid("installed");
            }
            only(x, java.util.Set.of("name", "version", "sha256"));
            installed.add(new RemoteDelivery.InstalledItem(text(x, "name"), text(x, "version"), text(x, "sha256")));
        }
        RemoteDelivery.Failure failure = failure(n.get("failure"));
        RemoteDelivery.EnvironmentReport r = authenticated(req, () -> delivery.environmentReport(t, id, text(n, "token"), integer(n, "epoch"),
                text(n, "outcome"), text(n, "pythonVersion"), text(n, "pipVersion"), installed, failure, integer(n, "createMs"), integer(n, "installMs"),
                text(n, "log")));
        return ResponseEntity.ok().cacheControl(CacheControl.noStore()).body(r);
    }

    private static RemoteDelivery.Failure failure(JsonNode f) {
        if (f == null || f.isNull()) {
            return null;
        }
        if (!f.isObject()) {
            throw ApiException.invalid("falha");
        }
        only(f, java.util.Set.of("requirement", "phase", "summary"));
        return new RemoteDelivery.Failure(text(f, "requirement"), text(f, "phase"), text(f, "summary"));
    }

    /** Campos alem dos previstos recusam o pedido: nenhum caminho, URL ou dado da maquina entra por um campo nao combinado. */
    private static void only(JsonNode n, java.util.Set<String> allowed) {
        if (n == null || !n.isObject()) {
            throw ApiException.invalid("corpo");
        }
        for (String name : n.propertyNames()) {
            if (!allowed.contains(name)) {
                throw ApiException.invalid(name);
            }
        }
    }

    private static Integer integer(JsonNode n, String field) {
        JsonNode v = n.get(field);
        if (v == null || v.isNull()) {
            return null;
        }
        if (!v.isIntegralNumber() || !v.canConvertToInt()) {
            throw ApiException.invalid(field);
        }
        return v.intValue();
    }

    /**
     * T01c: a maquina habilitada publica o retrato do Python que tem. Corpo: {@code {"environments": [{environmentId,
     * pythonVersion, kind, observedAt}]}}, no maximo 32; campos alem desses recusam o pedido (nenhum caminho entra).
     */
    @PutMapping("/agent/api/v1/remote/python-environments")
    public ResponseEntity<GatewayService.InventoryPublished> publishPythonInventory(@RequestBody(required = false) String body, HttpServletRequest req) {
        MachineToken t = machine(req);
        JsonNode n = parse(body);
        JsonNode list = n.get("environments");
        if (list == null || !list.isArray() || list.size() > GatewayService.MAX_ENVIRONMENTS || n.size() != 1) {
            throw ApiException.invalid("ambientes");
        }
        List<GatewayService.PythonEnvironment> environments = new ArrayList<>(list.size());
        for (JsonNode e : list) {
            if (!e.isObject() || e.size() != 4) {
                throw ApiException.invalid("ambiente");
            }
            java.time.OffsetDateTime observed;
            try {
                observed = java.time.OffsetDateTime.parse(String.valueOf(text(e, "observedAt")));
            } catch (java.time.DateTimeException x) {
                throw ApiException.invalid("observacao");
            }
            environments.add(new GatewayService.PythonEnvironment(text(e, "environmentId"), text(e, "pythonVersion"), text(e, "kind"), observed));
        }
        GatewayService.InventoryPublished r = authenticated(req, () -> service.publishPythonInventory(t, environments, this::inventoryQuota));
        return ResponseEntity.ok().cacheControl(CacheControl.noStore()).body(r);
    }

    /** Publicacoes do inventario por maquina: 6 por minuto (balde; Retry-After). */
    private void inventoryQuota(MachineAuth.Machine m) {
        long wait = limiter.consume("agent:inventario:" + m.agentId(), 6, 6 / 60.0);
        if (wait > 0) {
            throw new ApiException(ApiError.RATE_LIMITED, "inventario_por_maquina", Math.max(1, (wait + 999) / 1000));
        }
    }

    @GetMapping("/agent/api/v1/authorizations")
    public Map<String, List<GatewayService.Authorization>> authorizations(HttpServletRequest req) {
        MachineToken t = machine(req);
        return Map.of("items", authenticated(req, () -> service.authorizations(t)));
    }

    // ------------------------------------------------------------------ catalogo da maquina (PLATFORM-AGENT-CATALOGO-001, T01)

    /**
     * Metadados do subconjunto autorizado ao Worker da maquina (036). So leitura; nao concede nada. {@code limit} 1..100
     * (padrao 50); {@code cursor} opaco, preso ao vinculo, nunca permissao. Sem cache (no-store).
     */
    @GetMapping("/agent/api/v1/catalog")
    public ResponseEntity<MachineCatalog.Page> catalog(@RequestParam(name = "limit", required = false) String limit,
                                                       @RequestParam(name = "cursor", required = false) String cursor, HttpServletRequest req) {
        MachineToken t = machine(req);
        Integer n = null;
        if (limit != null) {
            if (!limit.matches("[0-9]{1,3}")) {
                throw ApiException.invalid("limite");
            }
            n = Integer.valueOf(limit);
        }
        Integer size = n;
        MachineCatalog.Page p = authenticated(req, () -> catalog.page(t, size, cursor, this::catalogQuota));
        return ResponseEntity.ok().cacheControl(CacheControl.noStore()).body(p);
    }

    /** Consulta direta de uma automacao: 404 se nao e visivel a esta maquina agora (mesmo corpo para inexistente ou de outra organizacao). */
    @GetMapping("/agent/api/v1/catalog/automations/{automationId}")
    public ResponseEntity<MachineCatalog.Single> catalogAutomation(@PathVariable String automationId, HttpServletRequest req) {
        MachineToken t = machine(req);
        UUID id = uuid(automationId);
        MachineCatalog.Single s = authenticated(req, () -> catalog.one(t, id, this::catalogQuota));
        return ResponseEntity.ok().cacheControl(CacheControl.noStore()).body(s);
    }

    /** Cota de leituras do catalogo por Agent (balde; Retry-After). Nao muda nenhum limite existente. */
    private void catalogQuota(MachineAuth.Machine m) {
        int perMinute = limits.catalogReadsPerMinute();
        long wait = limiter.consume("agent:catalogo:" + m.agentId(), perMinute, perMinute / 60.0);
        if (wait > 0) {
            throw new ApiException(ApiError.RATE_LIMITED, "catalogo_por_maquina", Math.max(1, (wait + 999) / 1000));
        }
    }

    // ------------------------------------------------------------------ registro, supervisor e eventos

    @PostMapping("/agent/api/v1/runs")
    public ResponseEntity<GatewayService.Registered> register(@RequestBody(required = false) String body, HttpServletRequest req) {
        MachineToken t = machine(req);
        JsonNode n = parse(body);
        UUID authorization = uuid(text(n, "authorizationId"));
        String request = text(n, "runRequestId");
        UUID runRequest = request == null ? null : uuid(request);
        SupervisorReport report = SupervisorReport.parse(n.get("supervisor"));
        GatewayService.Registered r = authenticated(req, () -> service.register(t, text(n, "agentExecutionId"), authorization,
                text(n, "packageFingerprint"), runRequest, report));
        return ResponseEntity.status(r.created() ? HttpStatus.CREATED : HttpStatus.OK).body(r);
    }

    // ------------------------------------------------------------------ pedido de execucao (030)

    @GetMapping("/agent/api/v1/run-requests")
    public ResponseEntity<Map<String, List<GatewayService.PendingRequest>>> runRequests(HttpServletRequest req) {
        MachineToken t = machine(req);
        return ResponseEntity.ok().cacheControl(CacheControl.noStore()).body(Map.of("items", authenticated(req, () -> service.runRequests(t))));
    }

    @PostMapping("/agent/api/v1/run-requests/{runRequestId}/decision")
    public ResponseEntity<GatewayService.DecisionResult> decide(@PathVariable String runRequestId, @RequestBody(required = false) String body,
                                                                HttpServletRequest req) {
        MachineToken t = machine(req);
        UUID id = uuid(runRequestId);
        JsonNode n = parse(body);
        GatewayService.DecisionResult r = authenticated(req, () -> service.decide(t, id, text(n, "decision"), text(n, "reason"),
                text(n, "agentExecutionId")));
        // EXPIRED, REVOKED e CONFLICT: nada foi decidido agora; o corpo diz o estado (como o CONFLICT do supervisor)
        boolean ok = "APPLIED".equals(r.outcome()) || "UNCHANGED".equals(r.outcome());
        return ResponseEntity.status(ok ? HttpStatus.OK : HttpStatus.CONFLICT).body(r);
    }

    @PostMapping("/agent/api/v1/runs/{agentExecutionId}/supervisor")
    public ResponseEntity<GatewayService.Reported> supervisor(@PathVariable String agentExecutionId, @RequestBody(required = false) String body,
                                                              HttpServletRequest req) {
        MachineToken t = machine(req);
        SupervisorReport report = SupervisorReport.parse(parse(body));
        GatewayService.Reported r = authenticated(req, () -> service.report(t, agentExecutionId, report));
        // CONFLICT ja foi registrado (commit): o estado nao mudou e a resposta diz isso
        return ResponseEntity.status("CONFLICT".equals(r.outcome()) ? HttpStatus.CONFLICT : HttpStatus.OK).body(r);
    }

    @PostMapping("/agent/api/v1/runs/{agentExecutionId}/events")
    public EventIngestion.Ack events(@PathVariable String agentExecutionId, @RequestBody(required = false) String body, HttpServletRequest req) {
        MachineToken t = machine(req);
        if (agentExecutionId == null || !GatewayService.EXECUTION.matcher(agentExecutionId).matches()) {
            throw ApiException.invalid("execucao");
        }
        JsonNode n = parse(body);
        JsonNode events = n.get("events");
        JsonNode missing = n.get("declaredMissing");
        if (events == null || !events.isArray() || events.size() > EventIngestion.MAX_EVENTS
                || missing != null && (!missing.isArray() || missing.size() > EventIngestion.MAX_MISSING_RANGES)) {
            throw ApiException.invalid("lote");
        }
        List<ObsEnvelope.Result> items = new ArrayList<>(events.size());
        events.forEach(e -> items.add(ObsEnvelope.validate(e, agentExecutionId)));
        List<EventIngestion.Range> ranges = new ArrayList<>();
        if (missing != null) {
            for (JsonNode r : missing) {
                if (!r.isObject() || r.size() != 2 || !r.path("from").isIntegralNumber() || !r.path("to").isIntegralNumber()) {
                    throw ApiException.invalid("ausencia");
                }
                ranges.add(new EventIngestion.Range(r.get("from").asLong(), r.get("to").asLong()));
            }
        }
        return authenticated(req, () -> ingestion.ingest(t, agentExecutionId, items, ranges, m -> {
            long wait = limiter.consume("agent:lotes:" + m.organization(), limits.batchesPerMinute(), limits.batchesPerMinute() / 60.0);
            if (wait > 0) {
                throw new ApiException(ApiError.RATE_LIMITED, "lotes_por_organizacao", Math.max(1, (wait + 999) / 1000));
            }
        }));
    }

    // ------------------------------------------------------------------ apoio

    /** Corpo do arquivo de resultado, lido so depois da credencial; nunca mais que o teto mais um bloco na memoria. */
    private static byte[] resultBody(HttpServletRequest req) {
        long declared = req.getContentLengthLong();
        if (declared > RemoteDelivery.MAX_RESULT_BYTES) {
            throw ApiException.invalid("resultado");
        }
        try (java.io.InputStream in = req.getInputStream()) {
            java.io.ByteArrayOutputStream out = new java.io.ByteArrayOutputStream((int) Math.max(0, Math.min(declared, 1 << 20)));
            byte[] buf = new byte[64 * 1024];
            long total = 0;
            int r;
            while ((r = in.read(buf)) > 0) {
                total += r;
                if (total > RemoteDelivery.MAX_RESULT_BYTES) {
                    throw ApiException.invalid("resultado");
                }
                out.write(buf, 0, r);
            }
            return out.toByteArray();
        } catch (java.io.IOException e) {
            throw ApiException.invalid("corpo");
        }
    }

    private MachineToken machine(HttpServletRequest req) {
        requireContract(req);
        String ip = RequestContextFilter.ip(req);
        MachineToken t = MachineToken.bearer(req.getHeader("Authorization")).orElse(null);
        guardFailures(ip, t);
        if (t == null) {
            failure(ip, "credencial_formato");
        }
        req.setAttribute(TOKEN_ATTR, t);
        return t;
    }

    /** Executa o ato; um 401 (credencial recusada no banco) conta como falha do IP de origem. */
    private <T> T authenticated(HttpServletRequest req, java.util.function.Supplier<T> act) {
        MachineToken t = req.getAttribute(TOKEN_ATTR) instanceof MachineToken m ? m : null;
        try {
            T r = act.get();
            if (t != null) {
                // SEGURANCA-001 (SEG-08): credencial que acabou de autenticar continua passando mesmo com o IP sob bloqueio
                limiter.notBefore(OK_PREFIX + t.id(), FAILURE_WINDOW, FAILURE_WINDOW);   // marcador simples, renovado a cada sucesso
            }
            return r;
        } catch (ApiException e) {
            if (e.apiError() == ApiError.UNAUTHENTICATED) {
                if (t != null) {
                    limiter.recordFailure(CREDENTIAL_FAILURES_PREFIX + t.id(), FAILURE_WINDOW);
                }
                failure(RequestContextFilter.ip(req), e.internalReason());
            }
            throw e;
        }
    }

    private void guardFailures(String ip) {
        guardFailures(ip, null);
    }

    static final String TOKEN_ATTR = "nekkora.agent.credencial";
    private static final String OK_PREFIX = "agent:ok:";
    private static final String CREDENTIAL_FAILURES_PREFIX = "agent:falhas:cred:";

    /**
     * SEGURANCA-001 (SEG-08): o bloqueio por IP (falhas de credencial e de codigo de pareamento na janela) NAO derruba as maquinas
     * legitimas que estao atras do mesmo IP. Passa quem apresenta uma credencial que AUTENTICOU com sucesso na ultima janela e
     * que nao acumulou falhas proprias; a credencial continua sendo conferida inteira logo depois. As demais (formato invalido,
     * credencial desconhecida ou nunca autenticada, codigos de pareamento): 429 como antes, sem consulta ao banco.
     */
    private void guardFailures(String ip, MachineToken t) {
        if (limiter.count("agent:falhas:" + ClientIpResolver.rateKey(ip), FAILURE_WINDOW) < limits.redeemFailuresPerHour()) {
            return;
        }
        if (t != null && MachineToken.CREDENTIAL.equals(t.prefix()) && limiter.remainingMs(OK_PREFIX + t.id()) > 0
                && limiter.count(CREDENTIAL_FAILURES_PREFIX + t.id(), FAILURE_WINDOW) < limits.redeemFailuresPerHour()) {
            return;
        }
        throw new ApiException(ApiError.RATE_LIMITED, "falhas_por_ip", FAILURE_WINDOW.toSeconds());
    }

    private void failure(String ip, String reason) {
        limiter.recordFailure("agent:falhas:" + ClientIpResolver.rateKey(ip), FAILURE_WINDOW);
        LOG.info("evento=agente.autenticacao_recusada motivo={} correlacao={}", reason, RequestContext.correlation());
        throw ApiException.unauthenticated(reason);
    }

    static void requireContract(HttpServletRequest req) {
        String v = req.getHeader(CONTRACT_HEADER);
        if (v == null || !v.matches("1\\.[0-9]{1,3}")) {
            throw new ApiException(ApiError.UNSUPPORTED_CONTRACT, "cabecalho");
        }
    }

    static boolean acceptsMajorOne(JsonNode versions) {
        for (JsonNode v : versions) {
            if (v.isString() && v.asString().matches("1\\.[0-9]{1,3}")) {
                return true;
            }
        }
        return false;
    }

    static JsonNode parse(String body) {
        if (body == null || body.isBlank()) {
            throw ApiException.invalid("corpo");
        }
        try {
            JsonNode n = STRICT.readTree(body);
            if (n == null || !n.isObject()) {
                throw ApiException.invalid("corpo");
            }
            return n;
        } catch (ApiException e) {
            throw e;
        } catch (RuntimeException e) {
            throw ApiException.invalid("json");
        }
    }

    static String text(JsonNode n, String field) {
        JsonNode v = n.get(field);
        return v != null && v.isString() ? v.asString() : null;
    }

    static UUID uuid(String s) {
        if (s == null || !s.matches("[0-9a-f]{8}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{12}")) {
            throw ApiException.invalid("uuid");
        }
        return UUID.fromString(s);
    }
}
