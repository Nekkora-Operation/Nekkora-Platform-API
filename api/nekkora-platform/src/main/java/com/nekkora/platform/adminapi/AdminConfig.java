package com.nekkora.platform.adminapi;

import java.io.IOException;

import jakarta.servlet.FilterChain;
import jakarta.servlet.ServletException;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;

import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.web.servlet.FilterRegistrationBean;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.core.Ordered;
import org.springframework.core.annotation.Order;
import org.springframework.security.config.Customizer;
import org.springframework.security.config.annotation.web.builders.HttpSecurity;
import org.springframework.security.config.http.SessionCreationPolicy;
import org.springframework.security.web.SecurityFilterChain;
import org.springframework.security.web.context.RequestAttributeSecurityContextRepository;
import org.springframework.web.filter.OncePerRequestFilter;

import com.nekkora.core.db.IdentityTransactions;
import com.nekkora.core.web.ApiError;
import com.nekkora.core.web.ErrorResponses;
import com.nekkora.platform.auth.crypto.IdentityHmac;
import com.nekkora.platform.auth.crypto.PasswordHasher;
import com.nekkora.platform.auth.crypto.SecretCipher;
import com.nekkora.platform.config.PlatformProperties;
import com.nekkora.platform.limits.Limits;

/**
 * API administrativa do Nekkora Admin dentro do processo da Platform (sem servidor novo). Cadeia de seguranca PROPRIA para
 * {@code /api/admin/**}, antes da cadeia da Platform: sem cookie, sem sessao HTTP, sem CSRF (nao ha credencial ambiente: so o
 * cabecalho Authorization, que o navegador nao envia sozinho). A autenticacao e a autorizacao sao do servico, a cada requisicao.
 * A cadeia da Platform nunca ve essas rotas, e os filtros de sessao da Platform (que so leem cookies) nunca aceitam o token
 * administrativo.
 */
@Configuration
public class AdminConfig {

    public static final String ROUTES = "/api/admin/**";

    @Bean
    AdminSettings adminSettings(@Value("${nekkora.admin.enabled:false}") boolean enabled, @Value("${nekkora.admin.environment:}") String environment,
                                @Value("${nekkora.admin.mfa-key-id:}") String keyId, @Value("${nekkora.admin.mfa-keys:}") String keys,
                                PlatformProperties p) {
        return AdminSettings.from(enabled, environment, keyId, keys, SecretCipher.parseKeys(p.keys().aesById()));
    }

    @Bean
    AdminAuthService adminAuthService(AdminSettings settings, IdentityTransactions tx, PasswordHasher hasher, IdentityHmac hmac, Limits limits) {
        return new AdminAuthService(settings, new AdminRepository(tx), hasher, hmac, limits);
    }

    /**
     * ADMIN-005: a ficha mostra a situacao de aprovacao de cada organizacao sempre; diz se a acao Aprovar esta disponivel conforme a
     * chave PROPRIA {@code NEKKORA_ADMIN_APROVACAO_ORGANIZACOES} (desligada por padrao) e a permissao do administrador.
     */
    @Bean
    AdminUsersService adminUsersService(AdminAuthService auth, IdentityTransactions tx,
                                        @Value("${nekkora.admin.aprovacao-organizacoes.enabled:false}") boolean approvalEnabled) {
        return new AdminUsersService(auth, new AdminUsersRepository(tx), approvalEnabled);
    }

    /** ADMIN-005: aprovacao de organizacoes, chave PROPRIA ({@code NEKKORA_ADMIN_APROVACAO_ORGANIZACOES}), desligada por padrao. */
    @Bean
    AdminOrganizationsService adminOrganizationsService(AdminAuthService auth, IdentityTransactions tx,
                                                        @Value("${nekkora.admin.aprovacao-organizacoes.enabled:false}") boolean enabled) {
        return new AdminOrganizationsService(auth, new AdminUsersRepository(tx), enabled);
    }

    /** ADMIN-003 (D9): chave PROPRIA, desligada por padrao; o link vale o mesmo prazo da recuperacao publica (30 min). */
    @Bean
    AdminRecoveryService adminRecoveryService(AdminAuthService auth, IdentityTransactions tx, com.nekkora.platform.mail.MailIntents mail,
                                              PlatformProperties p, @Value("${nekkora.admin.recuperacao-senha.enabled:false}") boolean enabled) {
        return new AdminRecoveryService(auth, new AdminUsersRepository(tx), mail, p.session().passwordRecovery(), enabled);
    }

    /**
     * ADMIN-004: concessao manual de licencas, chave PROPRIA ({@code NEKKORA_ADMIN_LICENCAS}), desligada por padrao. O ENCERRAMENTO tem
     * chave PROPRIA ({@code NEKKORA_ADMIN_LICENCAS_ENCERRAMENTO}), tambem desligada por padrao: so vale com as duas ligadas.
     */
    @Bean
    AdminLicensesService adminLicensesService(AdminAuthService auth, IdentityTransactions tx,
                                              @Value("${nekkora.admin.licencas.enabled:false}") boolean enabled,
                                              @Value("${nekkora.admin.licencas.encerramento.enabled:false}") boolean endEnabled) {
        return new AdminLicensesService(auth, new AdminUsersRepository(tx), enabled, endEnabled);
    }

    @Bean
    @Order(1)
    SecurityFilterChain adminSecurityFilterChain(HttpSecurity http) throws Exception {
        http.securityMatcher(ROUTES)
                .securityContext(c -> c.securityContextRepository(new RequestAttributeSecurityContextRepository()))
                .sessionManagement(s -> s.sessionCreationPolicy(SessionCreationPolicy.STATELESS))
                .csrf(c -> c.disable())
                .requestCache(c -> c.disable())
                .logout(l -> l.disable())
                .anonymous(Customizer.withDefaults())
                .headers(h -> h.frameOptions(f -> f.deny()))
                .authorizeHttpRequests(a -> a.anyRequest().permitAll())
                .exceptionHandling(e -> e
                        .authenticationEntryPoint((req, res, ex) -> ErrorResponses.writeError(res, ApiError.ADMIN_SESSION_ENDED, null))
                        .accessDeniedHandler((req, res, ex) -> ErrorResponses.writeError(res, ApiError.FORBIDDEN, null)));
        return http.build();
    }

    /** Chave {@code NEKKORA_ADMIN} desligada: 404 em todo {@code /api/admin/*}, antes da seguranca, sem banco nem limitador. */
    @Bean
    FilterRegistrationBean<AdminRoutesGate> adminRoutesGate(AdminSettings settings) {
        FilterRegistrationBean<AdminRoutesGate> r = new FilterRegistrationBean<>(new AdminRoutesGate(settings.enabled()));
        r.setOrder(Ordered.HIGHEST_PRECEDENCE + 3);
        r.addUrlPatterns("/api/*");
        return r;
    }

    public static final class AdminRoutesGate extends OncePerRequestFilter {
        private final boolean enabled;

        public AdminRoutesGate(boolean enabled) {
            this.enabled = enabled;
        }

        @Override
        protected boolean shouldNotFilter(HttpServletRequest req) {
            // URI crua e caminho decodificado: um escape (%61dmin) nao contorna a chave
            return enabled || !(admin(req.getRequestURI()) || admin(req.getServletPath()));
        }

        private static boolean admin(String path) {
            return path != null && (path.equals("/api/admin") || path.startsWith("/api/admin/"));
        }

        @Override
        protected void doFilterInternal(HttpServletRequest req, HttpServletResponse res, FilterChain chain) throws ServletException, IOException {
            ErrorResponses.writeError(res, ApiError.NOT_FOUND, null);
        }
    }
}
