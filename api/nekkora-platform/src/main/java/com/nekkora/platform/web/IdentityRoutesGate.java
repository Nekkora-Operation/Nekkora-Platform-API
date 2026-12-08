package com.nekkora.platform.web;

import java.io.IOException;
import java.util.Set;

import jakarta.servlet.FilterChain;
import jakarta.servlet.ServletException;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;

import org.springframework.web.filter.OncePerRequestFilter;

import com.nekkora.core.web.ApiError;
import com.nekkora.core.web.ErrorResponses;

/**
 * Chaves das rotas de identidade, SEPARADAS (revisao do bloco 2): suspender novos cadastros nao pode impedir quem ja tem
 * identidade de entrar ou sair.
 * <ul>
 * <li>{@code nekkora.cadastro.enabled} (DC-17.7): pedido, confirmacao e reenvio do cadastro;</li>
 * <li>{@code nekkora.entrada-geral.enabled}: login, cadastro do primeiro fator, verificacao de MFA, organizacoes da
 * identidade, troca por sessao de organizacao e step-up da sessao de identidade;</li>
 * <li>{@code nekkora.criacao-organizacao.enabled} (contrato P2): criacao de organizacao. Abre so com ela E a entrada
 * geral ligadas (sem entrada geral nao ha sessao de identidade);</li>
 * <li>{@code nekkora.vinculacao.enabled} (contrato P3): as duas etapas da vinculacao de conta antiga. Como a criacao, so
 * abre com a entrada geral tambem ligada. Os bloqueios da entrada local de conta vinculada NAO dependem desta chave: valem
 * para toda conta vinculada, inclusive as do cadastro;</li>
 * <li>{@code nekkora.recuperacao-senha.enabled} (missao 002): pedido e confirmacao da recuperacao de senha da identidade
 * por e-mail. So abre com a entrada geral tambem ligada;</li>
 * <li>{@code nekkora.admin.recuperacao-senha.enabled} (ADMIN-003, D9): recuperacao iniciada pelo suporte. Abre SO a confirmacao
 * do link (com a entrada geral), nunca o pedido publico;</li>
 * <li>{@code nekkora.convites.enabled} (023): aceite de convite pela identidade (as rotas de administracao dos convites, por
 * organizacao, recusam no controller com a mesma regra). So abre com a entrada geral tambem ligada;</li>
 * <li>o LOGOUT de identidade nao tem chave: encerrar sessao nunca depende de configuracao.</li>
 * </ul>
 * Desligada, a rota responde 404 {@code not_found} em qualquer metodo, ANTES da cadeia de seguranca: sem CSRF, sem
 * limitador, sem banco e sem e-mail. Os controllers recebem as mesmas chaves e recusam com 404 tambem (segunda barreira).
 * Ambas desligadas por padrao. Um desligamento completo da identidade, se vier a existir, tera nome e efeito proprios.
 */
public final class IdentityRoutesGate extends OncePerRequestFilter {

    static final Set<String> SIGNUP_ROUTES = Set.of(SignupController.SIGNUP, SignupController.CONFIRM, SignupController.RESEND, SignupController.PREVIEW);
    static final Set<String> ENTRY_ROUTES = Set.of(IdentityAuthController.LOGIN, IdentityAuthController.ENROLL_START,
            IdentityAuthController.ENROLL_CONFIRM, IdentityAuthController.VERIFY, IdentityAuthController.STEP_UP,
            IdentityOrganizationsController.MY_ORGANIZATIONS, IdentityOrganizationsController.ORG_SESSION, IdentityAuthController.ME_SESSION,
            IdentityAuthController.PASSWORD, IdentityAuthController.RECOVERY_CODES, IdentityAuthController.PASSWORD_CONFIRM,
            IdentityAuthController.ACTIVATE_START, IdentityAuthController.ACTIVATE_CONFIRM);
    static final Set<String> CREATION_ROUTES = Set.of(IdentityOrganizationsController.ORGANIZATIONS,
            // 067: tudo o que decorre da criacao (perfil, pedido, desativar e reativar) abre e fecha com a mesma chave
            IdentityOrganizationsController.MY_ORGANIZATION_CREATION, IdentityOrganizationsController.ORGANIZATION_REQUESTS,
            IdentityOrganizationsController.MY_ORGANIZATION_REQUESTS, IdentityOrganizationsController.DEACTIVATIONS,
            IdentityOrganizationsController.REACTIVATIONS);
    static final Set<String> LINK_ROUTES = Set.of(AccountLinkController.START, AccountLinkController.CONFIRM);
    static final Set<String> RECOVERY_ROUTES = Set.of(IdentityAuthController.PASSWORD_RESET_REQUEST);
    /** Confirmacao do link: a chave publica OU a do suporte. */
    static final Set<String> RECOVERY_CONFIRM_ROUTES = Set.of(IdentityAuthController.PASSWORD_RESET_CONFIRM);
    static final Set<String> INVITATION_ROUTES = Set.of(InvitationAcceptController.ACCEPT, InvitationAcceptController.PREVIEW);
    /** Login do aplicativo desktop: so abre com a entrada geral tambem ligada. O encerramento (REVOKE) nao tem chave. */
    static final Set<String> DESKTOP_ROUTES = Set.of(DesktopLoginController.AUTHORIZATIONS, DesktopLoginController.AUTHORIZATION,
            DesktopLoginController.APPROVE, DesktopLoginController.DENY, DesktopLoginController.TOKEN, DesktopLoginController.SESSION);

    private final boolean signupEnabled;
    private final boolean entryEnabled;
    private final boolean creationEnabled;
    private final boolean linkEnabled;
    private final boolean recoveryEnabled;
    private final boolean invitationsEnabled;
    private final boolean desktopEnabled;
    private boolean supportRecoveryEnabled;

    public IdentityRoutesGate(boolean signupEnabled, boolean entryEnabled, boolean creationEnabled, boolean linkEnabled) {
        this(signupEnabled, entryEnabled, creationEnabled, linkEnabled, false);
    }

    public IdentityRoutesGate(boolean signupEnabled, boolean entryEnabled, boolean creationEnabled, boolean linkEnabled, boolean recoveryEnabled) {
        this(signupEnabled, entryEnabled, creationEnabled, linkEnabled, recoveryEnabled, false);
    }

    public IdentityRoutesGate(boolean signupEnabled, boolean entryEnabled, boolean creationEnabled, boolean linkEnabled, boolean recoveryEnabled,
                              boolean invitationsEnabled) {
        this(signupEnabled, entryEnabled, creationEnabled, linkEnabled, recoveryEnabled, invitationsEnabled, false);
    }

    public IdentityRoutesGate(boolean signupEnabled, boolean entryEnabled, boolean creationEnabled, boolean linkEnabled, boolean recoveryEnabled,
                              boolean invitationsEnabled, boolean desktopEnabled) {
        this.desktopEnabled = desktopEnabled;
        this.signupEnabled = signupEnabled;
        this.entryEnabled = entryEnabled;
        this.creationEnabled = creationEnabled;
        this.linkEnabled = linkEnabled;
        this.recoveryEnabled = recoveryEnabled;
        this.invitationsEnabled = invitationsEnabled;
    }

    /** ADMIN-003 (D9): liga a confirmacao do link emitido pelo suporte, sem abrir o pedido publico. */
    public IdentityRoutesGate withSupportRecovery(boolean on) {
        this.supportRecoveryEnabled = on;
        return this;
    }

    @Override
    protected boolean shouldNotFilter(HttpServletRequest req) {
        // URI crua e caminho decodificado: um escape (%73ignup) nao contorna a chave
        return !(closed(req.getRequestURI()) || closed(req.getServletPath()));
    }

    /** Rotas de navegacao do aplicativo (AGENT-CLIENT-NAVEGACAO-001): caminhos com ids, fechados pelo prefixo inteiro. */
    private static boolean desktopNavigation(String path) {
        return path != null && DesktopNavigationController.ROUTES.matcher(path).matches();
    }

    private boolean closed(String path) {
        return (!signupEnabled && SIGNUP_ROUTES.contains(path)) || (!entryEnabled && ENTRY_ROUTES.contains(path))
                || (!(entryEnabled && creationEnabled) && CREATION_ROUTES.contains(path))
                || (!(entryEnabled && linkEnabled) && LINK_ROUTES.contains(path))
                || (!(entryEnabled && recoveryEnabled) && RECOVERY_ROUTES.contains(path))
                || (!(entryEnabled && (recoveryEnabled || supportRecoveryEnabled)) && RECOVERY_CONFIRM_ROUTES.contains(path))
                || (!(entryEnabled && invitationsEnabled) && INVITATION_ROUTES.contains(path))
                || (!(entryEnabled && desktopEnabled) && (DESKTOP_ROUTES.contains(path) || desktopNavigation(path)));
    }

    @Override
    protected void doFilterInternal(HttpServletRequest req, HttpServletResponse res, FilterChain chain) throws ServletException, IOException {
        ErrorResponses.writeError(res, ApiError.NOT_FOUND, null);
    }
}
