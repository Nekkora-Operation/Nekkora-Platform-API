package com.nekkora.platform.web;

import java.util.List;
import java.util.Map;
import java.util.UUID;

import org.springframework.http.CacheControl;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

import com.nekkora.core.web.ApiException;
import com.nekkora.platform.admin.CatalogService;

import jakarta.servlet.http.HttpServletRequest;

/**
 * CATALOGO-SALDO-001, entrega E1 - Catalogo comercial (so leitura) e demandas gratuitas. Sessao da organizacao + CSRF nas escritas
 * (filtros comuns). Nenhuma rota cobra, credita, contrata ou concede licenca. Chave desligada: 404 catalog_unavailable.
 */
@RestController
public class CatalogController {

    /** O formulario da demanda. {@code requestKey}: UUID gerado pelo navegador (repeticao idempotente). */
    public record DemandBody(String requestKey, String offerId, Integer offerVersion, String workspaceId, String title, String description) {
        CatalogService.DemandInput input() {
            return new CatalogService.DemandInput(uuid(requestKey), uuid(offerId), offerVersion, uuid(workspaceId), title, description);
        }
    }

    private final CatalogService service;

    public CatalogController(CatalogService service) {
        this.service = service;
    }

    @GetMapping("/api/v1/o/{org}/catalog/offers")
    public ResponseEntity<Map<String, List<CatalogService.Offer>>> offers(@PathVariable UUID org, HttpServletRequest req) {
        return ResponseEntity.ok().cacheControl(CacheControl.noStore())
                .body(Map.of("items", service.offers(org, SessionFilter.principal(req), SessionFilter.token(req))));
    }

    @GetMapping("/api/v1/o/{org}/catalog/offers/{offer}")
    public ResponseEntity<CatalogService.Offer> offer(@PathVariable UUID org, @PathVariable UUID offer, HttpServletRequest req) {
        return ResponseEntity.ok().cacheControl(CacheControl.noStore()).body(service.offer(org, SessionFilter.principal(req), SessionFilter.token(req), offer));
    }

    @GetMapping("/api/v1/o/{org}/demands/workspaces")
    public ResponseEntity<Map<String, List<CatalogService.WorkspaceOption>>> workspaces(@PathVariable UUID org, HttpServletRequest req) {
        return ResponseEntity.ok().cacheControl(CacheControl.noStore())
                .body(Map.of("items", service.demandWorkspaces(org, SessionFilter.principal(req), SessionFilter.token(req))));
    }

    @PostMapping("/api/v1/o/{org}/demands")
    public ResponseEntity<CatalogService.Demand> request(@PathVariable UUID org, @RequestBody(required = false) DemandBody body, HttpServletRequest req) {
        if (body == null) {
            throw ApiException.invalid("corpo");
        }
        CatalogService.Created c = service.request(org, SessionFilter.principal(req), SessionFilter.token(req), body.input());
        return ResponseEntity.status(c.created() ? HttpStatus.CREATED : HttpStatus.OK).cacheControl(CacheControl.noStore()).body(c.demand());
    }

    @GetMapping("/api/v1/o/{org}/demands")
    public ResponseEntity<Map<String, List<CatalogService.Demand>>> demands(@PathVariable UUID org, @RequestParam(required = false) String state,
                                                                            HttpServletRequest req) {
        boolean openOnly;
        if (state == null || state.equals("all")) {
            openOnly = false;
        } else if (state.equals("open")) {
            openOnly = true;
        } else {
            throw ApiException.invalid("state");
        }
        return ResponseEntity.ok().cacheControl(CacheControl.noStore())
                .body(Map.of("items", service.demands(org, SessionFilter.principal(req), SessionFilter.token(req), openOnly)));
    }

    @GetMapping("/api/v1/o/{org}/demands/by-key/{key}")
    public ResponseEntity<CatalogService.Demand> byKey(@PathVariable UUID org, @PathVariable UUID key, HttpServletRequest req) {
        return ResponseEntity.ok().cacheControl(CacheControl.noStore()).body(service.byKey(org, SessionFilter.principal(req), SessionFilter.token(req), key));
    }

    @GetMapping("/api/v1/o/{org}/demands/{demand}")
    public ResponseEntity<CatalogService.Demand> get(@PathVariable UUID org, @PathVariable UUID demand, HttpServletRequest req) {
        return ResponseEntity.ok().cacheControl(CacheControl.noStore()).body(service.get(org, SessionFilter.principal(req), SessionFilter.token(req), demand));
    }

    @PostMapping("/api/v1/o/{org}/demands/{demand}/cancel")
    public ResponseEntity<CatalogService.Demand> cancel(@PathVariable UUID org, @PathVariable UUID demand, HttpServletRequest req) {
        return ResponseEntity.ok().cacheControl(CacheControl.noStore()).body(service.cancel(org, SessionFilter.principal(req), SessionFilter.token(req), demand));
    }

    private static UUID uuid(String s) {
        if (s == null) {
            return null;
        }
        try {
            return UUID.fromString(s);
        } catch (IllegalArgumentException e) {
            throw ApiException.invalid("identificador");
        }
    }
}
