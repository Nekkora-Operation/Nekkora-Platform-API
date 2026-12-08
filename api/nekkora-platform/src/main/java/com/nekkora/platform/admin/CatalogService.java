package com.nekkora.platform.admin;

import java.sql.Array;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.time.OffsetDateTime;
import java.util.Arrays;
import java.util.List;
import java.util.UUID;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.dao.DuplicateKeyException;
import org.springframework.jdbc.core.simple.JdbcClient;

import com.nekkora.core.db.DbErrors;
import com.nekkora.core.web.ApiError;
import com.nekkora.core.web.ApiException;
import com.nekkora.platform.access.WorkspaceAccess;
import com.nekkora.platform.admin.AccessActions.Failure;
import com.nekkora.platform.session.ValidSession;

/**
 * CATALOGO-SALDO-001, entrega E1 (079-081): catalogo comercial (so leitura) e demandas gratuitas.
 *
 * <p>Catalogo: as ofertas cuja versao VIGENTE (a de maior numero) esta publicada. Exige catalog.read (qualquer papel). O conteudo e
 * escrito so pelo procedimento do migrador (D8 = B). Nesta entrega NENHUMA oferta e contratavel: a oferta de contratacao (por
 * exemplo o Monitor) sai com {@code availability = CONTRACTING_NOT_AVAILABLE} e a tela nao oferece botao; a oferta sob orcamento
 * sai com {@code REQUEST_QUOTE} (solicitar demanda).
 *
 * <p>Demandas: solicitacao gratuita de uma oferta sob orcamento, NUM AMBIENTE DE TRABALHO em que a pessoa tem demand.request (D10 =
 * b: ORG_ADMIN em todos, WORKSPACE_ADMIN nos seus). Sem confirmacao de identidade: nao compromete a organizacao, nao gera
 * cobranca, credito, contratacao nem licenca. Idempotente pela {@code requestKey} do navegador (mesma chave e mesmo conteudo: a
 * mesma demanda, 200; outro conteudo: 409). Ver: so as demandas dos ambientes em que a pessoa tem demand.request. Cancelar: quem
 * tem demand.request no ambiente, enquanto nao encerrada. Analisar e encerrar sao da Nekkora, pelo procedimento (o banco recusa
 * a Platform). Chave desligada (nekkora.catalog.enabled): 404 catalog_unavailable em todas as rotas.
 */
public final class CatalogService {

    private static final Logger LOG = LoggerFactory.getLogger(CatalogService.class);

    static final String READ = "catalog.read";
    static final String REQUEST = "demand.request";

    public record Price(String mode, Long amountCents, String currency, String unit) {
    }

    public record Offer(UUID offerId, String code, String kind, int version, String title, String summary, String description,
                        List<String> includes, List<String> requirements, List<String> additionalCosts, Price price, String availability) {
    }

    public record WorkspaceOption(UUID workspaceId, String name) {
    }

    public record Person(UUID membershipId, String displayName) {
    }

    public record OfferRef(UUID offerId, String code, int version, String title) {
    }

    public record Event(String act, OffsetDateTime at, Person actor) {
    }

    public record Demand(UUID demandId, String state, UUID workspaceId, String workspaceName, OfferRef offer, String title, String description,
                         Person requestedBy, Person cancelledBy, String closingNote, OffsetDateTime createdAt, OffsetDateTime updatedAt,
                         OffsetDateTime closedAt, List<Event> events) {
    }

    /** {@code created}: false = a mesma demanda ja existia com esta chave (repeticao depois de resposta perdida). */
    public record Created(Demand demand, boolean created) {
    }

    /** O que o formulario envia. */
    public record DemandInput(UUID requestKey, UUID offerId, Integer offerVersion, UUID workspaceId, String title, String description) {
    }

    private final AccessActions actions;
    private final WorkspaceAccess access;
    private final boolean enabled;

    public CatalogService(AccessActions actions, WorkspaceAccess access, boolean enabled) {
        this.actions = actions;
        this.access = access;
        this.enabled = enabled;
    }

    public boolean enabled() {
        return enabled;
    }

    private void requireEnabled() {
        if (!enabled) {
            throw new ApiException(ApiError.CATALOG_UNAVAILABLE, "catalogo_desligado");
        }
    }

    // ------------------------------------------------------------------ catalogo

    public List<Offer> offers(UUID org, ValidSession actor, String token) {
        requireEnabled();
        return actions.read(org, j -> {
            actions.requireActor(j, org, actor, token);
            requireCatalogRead(j, org, actor);
            return j.sql(OFFER_SQL + " WHERE v.state = 1 ORDER BY o.kind, v.title, o.offer_id").query(CatalogService::offer).list();
        });
    }

    /** Oferta inexistente ou retirada: 404 (a retirada esconde a oferta; as demandas antigas guardam a versao). */
    public Offer offer(UUID org, ValidSession actor, String token, UUID offerId) {
        requireEnabled();
        return actions.read(org, j -> {
            actions.requireActor(j, org, actor, token);
            requireCatalogRead(j, org, actor);
            return j.sql(OFFER_SQL + " WHERE v.state = 1 AND o.offer_id = ?").param(offerId).query(CatalogService::offer).optional()
                    .orElseThrow(() -> new ApiException(ApiError.NOT_FOUND, "oferta"));
        });
    }

    /** catalog.read e de ambiente: vale pelo papel da organizacao ou por qualquer ambiente em que a pessoa tenha o papel. */
    private void requireCatalogRead(JdbcClient j, UUID org, ValidSession actor) {
        boolean byOrganization = access.organizationGrant(j, org, actor.membershipId()).permissions().contains(READ);
        if (byOrganization) {
            return;
        }
        boolean anyWorkspace = access.visibleWorkspacesQuery(j, "SELECT EXISTS (SELECT 1 FROM public.workspaces w WHERE "
                + WorkspaceAccess.VISIBLE_WORKSPACE_CONDITION + ")", org, actor.membershipId(), READ).query(Boolean.class).single();
        if (!anyWorkspace) {
            throw AccessActions.refuse(Failure.PERMISSION, READ);
        }
    }

    // ------------------------------------------------------------------ demandas

    /** Ambientes em que a pessoa pode solicitar (o seletor do formulario). Vazio: a tela nao oferece "Solicitar orcamento". */
    public List<WorkspaceOption> demandWorkspaces(UUID org, ValidSession actor, String token) {
        requireEnabled();
        return actions.read(org, j -> {
            actions.requireActor(j, org, actor, token);
            return access.visibleWorkspacesQuery(j, "SELECT w.workspace_id, w.name FROM public.workspaces w WHERE w.status = 1 AND "
                            + WorkspaceAccess.VISIBLE_WORKSPACE_CONDITION + " ORDER BY lower(w.name), w.workspace_id", org, actor.membershipId(), REQUEST)
                    .query((rs, n) -> new WorkspaceOption(rs.getObject(1, UUID.class), rs.getString(2))).list();
        });
    }

    public Created request(UUID org, ValidSession actor, String token, DemandInput in) {
        requireEnabled();
        DemandInput v = validated(in);
        try {
            return requestOnce(org, actor, token, v);
        } catch (DuplicateKeyException race) {
            // outra requisicao com a mesma chave gravou entre a leitura e a escrita: a releitura decide (mesma demanda ou 409)
            return requestOnce(org, actor, token, v);
        }
    }

    private Created requestOnce(UUID org, ValidSession actor, String token, DemandInput in) {
        return actions.write(org, j -> {
            actions.lockOrganizationAndActor(j, org, actor.userId());
            actions.requireActor(j, org, actor, token);
            access.requireWorkspace(j, org, actor.membershipId(), in.workspaceId(), REQUEST);
            UUID existing = j.sql("SELECT demand_id FROM public.demands WHERE organization_id = ? AND request_key = ?")
                    .param(org).param(in.requestKey()).query(UUID.class).optional().orElse(null);
            if (existing != null) {
                Demand same = demand(j, org, existing, false);
                if (!same.workspaceId().equals(in.workspaceId()) || !same.offer().offerId().equals(in.offerId())
                        || same.offer().version() != in.offerVersion() || !same.title().equals(in.title())
                        || !same.description().equals(in.description())) {
                    throw AccessActions.refuse(Failure.CONFLICT, "chave_da_demanda_com_outro_conteudo");
                }
                return new Created(same, false);
            }
            // a versao vista pela pessoa tem de ser a vigente, publicada e sob orcamento (o gatilho da 080 reconfere)
            Boolean current = j.sql("SELECT v.version_number = ? AND v.state = 1 AND v.kind = 2 FROM public.catalog_offer_versions v "
                            + "WHERE v.offer_id = ? ORDER BY v.version_number DESC LIMIT 1")
                    .param(in.offerVersion()).param(in.offerId()).query(Boolean.class).optional().orElse(false);
            if (!current) {
                throw new ApiException(ApiError.OFFER_UNAVAILABLE, "oferta_mudou_ou_retirada");
            }
            UUID id;
            try {
                id = j.sql("""
                        INSERT INTO public.demands (organization_id, workspace_id, offer_id, offer_version, title, description, request_key, state,
                            requested_by_membership_id) VALUES (?, ?, ?, ?, ?, ?, ?, 1, ?) RETURNING demand_id""")
                        .param(org).param(in.workspaceId()).param(in.offerId()).param(in.offerVersion()).param(in.title()).param(in.description())
                        .param(in.requestKey()).param(actor.membershipId()).query(UUID.class).single();
            } catch (RuntimeException e) {
                if ("23514".equals(DbErrors.sqlState(e))) {
                    // a oferta mudou entre a conferencia e a gravacao
                    throw new ApiException(ApiError.OFFER_UNAVAILABLE, "oferta_mudou_ou_retirada");
                }
                throw e;
            }
            event(j, org, id, 1, actor.membershipId());
            LOG.info("evento=demanda.solicitada demanda={} correlacao={}", id, AccessActions.correlation());
            return new Created(demand(j, org, id, true), true);
        });
    }

    /** Demandas dos ambientes em que a pessoa tem demand.request. {@code openOnly}: so recebidas e em analise. Ate 200, da mais recente. */
    public List<Demand> demands(UUID org, ValidSession actor, String token, boolean openOnly) {
        requireEnabled();
        return actions.read(org, j -> {
            actions.requireActor(j, org, actor, token);
            List<UUID> ids = access.visibleWorkspacesQuery(j, "SELECT d.demand_id FROM public.demands d JOIN public.workspaces w "
                            + "ON w.organization_id = d.organization_id AND w.workspace_id = d.workspace_id WHERE " + WorkspaceAccess.VISIBLE_WORKSPACE_CONDITION
                            + " AND (NOT :open_only OR d.state IN (1, 2)) ORDER BY d.created_at DESC, d.demand_id DESC LIMIT 200",
                    org, actor.membershipId(), REQUEST).param("open_only", openOnly).query(UUID.class).list();
            return ids.stream().map(id -> demand(j, org, id, false)).toList();
        });
    }

    public Demand get(UUID org, ValidSession actor, String token, UUID demand) {
        requireEnabled();
        return actions.read(org, j -> {
            actions.requireActor(j, org, actor, token);
            return visible(j, org, actor, demand, true);
        });
    }

    /** Resultado incerto (resposta perdida): a Web pergunta pela chave antes de tentar de novo. Sem demanda com a chave: 404. */
    public Demand byKey(UUID org, ValidSession actor, String token, UUID requestKey) {
        requireEnabled();
        return actions.read(org, j -> {
            actions.requireActor(j, org, actor, token);
            UUID id = j.sql("SELECT demand_id FROM public.demands WHERE organization_id = ? AND request_key = ?").param(org).param(requestKey)
                    .query(UUID.class).optional().orElse(null);
            if (id == null) {
                throw new ApiException(ApiError.NOT_FOUND, "demanda");
            }
            return visible(j, org, actor, id, true);
        });
    }

    /** Cancelar: demand.request no ambiente da demanda, enquanto recebida ou em analise. Ja cancelada ou encerrada: 409 demand_closed. */
    public Demand cancel(UUID org, ValidSession actor, String token, UUID demand) {
        requireEnabled();
        return actions.write(org, j -> {
            actions.lockOrganizationAndActor(j, org, actor.userId());
            actions.requireActor(j, org, actor, token);
            Short state = j.sql("SELECT state FROM public.demands WHERE organization_id = ? AND demand_id = ? FOR UPDATE").param(org).param(demand)
                    .query(Short.class).optional().orElse(null);
            if (state == null) {
                throw new ApiException(ApiError.NOT_FOUND, "demanda");
            }
            visible(j, org, actor, demand, false);
            if (state == 3 || state == 4) {
                throw new ApiException(ApiError.DEMAND_CLOSED, "demanda_encerrada");
            }
            j.sql("UPDATE public.demands SET state = 3, cancelled_by_membership_id = ? WHERE organization_id = ? AND demand_id = ? AND state IN (1, 2)")
                    .param(actor.membershipId()).param(org).param(demand).update();
            event(j, org, demand, 3, actor.membershipId());
            LOG.info("evento=demanda.cancelada demanda={} correlacao={}", demand, AccessActions.correlation());
            return demand(j, org, demand, true);
        });
    }

    /** Demanda de outra organizacao, inexistente ou de ambiente sem demand.request: o mesmo 404. */
    private Demand visible(JdbcClient j, UUID org, ValidSession actor, UUID id, boolean withEvents) {
        UUID ws = j.sql("SELECT workspace_id FROM public.demands WHERE organization_id = ? AND demand_id = ?").param(org).param(id)
                .query(UUID.class).optional().orElse(null);
        if (ws == null) {
            throw new ApiException(ApiError.NOT_FOUND, "demanda");
        }
        if (!access.hasWorkspacePermission(j, org, actor.membershipId(), ws, REQUEST)) {
            throw new ApiException(ApiError.NOT_FOUND, "demanda");
        }
        return demand(j, org, id, withEvents);
    }

    private static void event(JdbcClient j, UUID org, UUID demand, int act, UUID membership) {
        j.sql("INSERT INTO public.demand_events (organization_id, demand_id, act, actor_membership_id, correlation_id) VALUES (?, ?, ?, ?, ?)")
                .param(org).param(demand).param((short) act).param(membership).param(AccessActions.correlation()).update();
    }

    private static Demand demand(JdbcClient j, UUID org, UUID id, boolean withEvents) {
        Demand d = j.sql("""
                SELECT d.demand_id, d.state, d.workspace_id, w.name, d.offer_id, o.code, d.offer_version, v.title, d.title, d.description,
                       d.requested_by_membership_id, ru.display_name, d.cancelled_by_membership_id, cu.display_name, d.closing_note,
                       d.created_at, d.updated_at, d.closed_at
                  FROM public.demands d
                  JOIN public.workspaces w ON w.organization_id = d.organization_id AND w.workspace_id = d.workspace_id
                  JOIN public.catalog_offers o ON o.offer_id = d.offer_id
                  JOIN public.catalog_offer_versions v ON v.offer_id = d.offer_id AND v.version_number = d.offer_version
                  JOIN public.organization_memberships rm ON rm.organization_id = d.organization_id AND rm.membership_id = d.requested_by_membership_id
                  JOIN public.users ru ON ru.organization_id = rm.organization_id AND ru.user_id = rm.user_id
                  LEFT JOIN public.organization_memberships cm ON cm.organization_id = d.organization_id AND cm.membership_id = d.cancelled_by_membership_id
                  LEFT JOIN public.users cu ON cu.organization_id = cm.organization_id AND cu.user_id = cm.user_id
                 WHERE d.organization_id = ? AND d.demand_id = ?""")
                .param(org).param(id).query((rs, n) -> new Demand(rs.getObject(1, UUID.class), demandState(rs.getShort(2)), rs.getObject(3, UUID.class),
                        rs.getString(4), new OfferRef(rs.getObject(5, UUID.class), rs.getString(6), rs.getInt(7), rs.getString(8)), rs.getString(9),
                        rs.getString(10), new Person(rs.getObject(11, UUID.class), rs.getString(12)),
                        rs.getObject(13, UUID.class) == null ? null : new Person(rs.getObject(13, UUID.class), rs.getString(14)), rs.getString(15),
                        rs.getObject(16, OffsetDateTime.class), rs.getObject(17, OffsetDateTime.class), rs.getObject(18, OffsetDateTime.class), null))
                .single();
        if (!withEvents) {
            return d;
        }
        List<Event> events = j.sql("""
                SELECT e.act, e.at, e.actor_membership_id, u.display_name
                  FROM public.demand_events e
                  LEFT JOIN public.organization_memberships m ON m.organization_id = e.organization_id AND m.membership_id = e.actor_membership_id
                  LEFT JOIN public.users u ON u.organization_id = m.organization_id AND u.user_id = m.user_id
                 WHERE e.organization_id = ? AND e.demand_id = ? ORDER BY e.at, e.event_id""")
                .param(org).param(id).query((rs, n) -> new Event(eventAct(rs.getShort(1)), rs.getObject(2, OffsetDateTime.class),
                        rs.getObject(3, UUID.class) == null ? null : new Person(rs.getObject(3, UUID.class), rs.getString(4)))).list();
        return new Demand(d.demandId(), d.state(), d.workspaceId(), d.workspaceName(), d.offer(), d.title(), d.description(), d.requestedBy(),
                d.cancelledBy(), d.closingNote(), d.createdAt(), d.updatedAt(), d.closedAt(), events);
    }

    // ------------------------------------------------------------------ validacao e mapeamento

    static DemandInput validated(DemandInput in) {
        if (in == null || in.requestKey() == null || in.offerId() == null || in.offerVersion() == null || in.offerVersion() < 1
                || in.workspaceId() == null) {
            throw ApiException.invalid("demanda");
        }
        String title = in.title() == null ? "" : in.title().strip();
        String description = in.description() == null ? "" : in.description().strip();
        if (title.length() < 5 || title.length() > 120 || title.chars().anyMatch(Character::isISOControl)) {
            throw ApiException.invalid("titulo");
        }
        if (description.length() < 20 || description.length() > 4000
                || description.chars().anyMatch(c -> Character.isISOControl(c) && c != '\n' && c != '\r' && c != '\t')) {
            throw ApiException.invalid("descricao");
        }
        return new DemandInput(in.requestKey(), in.offerId(), in.offerVersion(), in.workspaceId(), title, description.replace("\r\n", "\n"));
    }

    private static final String OFFER_SQL = """
            SELECT o.offer_id, o.code, o.kind, v.version_number, v.title, v.summary, v.description, v.includes, v.requirements, v.additional_costs,
                   v.price_mode, v.price_cents, v.currency, v.price_unit
              FROM public.catalog_offers o
              JOIN LATERAL (SELECT x.version_number, x.state, x.title, x.summary, x.description, x.includes, x.requirements, x.additional_costs,
                                   x.price_mode, x.price_cents, x.currency, x.price_unit FROM public.catalog_offer_versions x WHERE x.offer_id = o.offer_id ORDER BY x.version_number DESC LIMIT 1) v ON true""";

    private static Offer offer(ResultSet rs, int n) throws SQLException {
        short kind = rs.getShort(3);
        long cents = rs.getLong(12);
        Long amount = rs.wasNull() ? null : cents;
        String mode = switch (rs.getShort(11)) {
            case 1 -> "FIXED";
            case 2 -> "FROM";
            case 3 -> "ON_QUOTE";
            default -> throw new IllegalStateException("modo de preco fora do catalogo");
        };
        return new Offer(rs.getObject(1, UUID.class), rs.getString(2), kind == 1 ? "CONTRACT" : "QUOTE", rs.getInt(4), rs.getString(5),
                rs.getString(6), rs.getString(7), list(rs.getArray(8)), list(rs.getArray(9)), list(rs.getArray(10)),
                new Price(mode, amount, rs.getString(13).strip(), rs.getString(14)),
                // E1: nenhuma oferta e contratavel; so a solicitacao de orcamento existe (D11; "nao mostrar como disponivel")
                kind == 1 ? "CONTRACTING_NOT_AVAILABLE" : "REQUEST_QUOTE");
    }

    private static List<String> list(Array a) throws SQLException {
        return a == null ? List.of() : Arrays.stream((Object[]) a.getArray()).map(String.class::cast).toList();
    }

    static String demandState(short s) {
        return switch (s) {
            case 1 -> "SUBMITTED";
            case 2 -> "IN_REVIEW";
            case 3 -> "CANCELLED";
            case 4 -> "CLOSED";
            default -> throw new IllegalStateException("situacao de demanda fora do catalogo: " + s);
        };
    }

    static String eventAct(short a) {
        return switch (a) {
            case 1 -> "SUBMITTED";
            case 2 -> "REVIEW_STARTED";
            case 3 -> "CANCELLED";
            case 4 -> "CLOSED";
            default -> throw new IllegalStateException("ato de demanda fora do catalogo: " + a);
        };
    }
}
