package dev.codetui.syntax.security;

import jakarta.servlet.http.*;
import java.net.URI;
import java.time.*;
import java.util.*;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.context.annotation.*;
import org.springframework.core.annotation.Order;
import org.springframework.security.core.context.SecurityContextHolder;
import org.springframework.security.authentication.AuthenticationProvider;
import org.springframework.security.config.annotation.web.builders.HttpSecurity;
import org.springframework.security.core.Authentication;
import org.springframework.security.crypto.keygen.Base64StringKeyGenerator;
import org.springframework.security.oauth2.core.*;
import org.springframework.security.oauth2.server.authorization.*;
import org.springframework.security.oauth2.server.authorization.authentication.*;
import org.springframework.security.oauth2.server.authorization.client.*;
import org.springframework.security.oauth2.server.authorization.settings.*;
import org.springframework.security.web.SecurityFilterChain;
import org.springframework.security.web.csrf.*;
import org.springframework.security.web.authentication.preauth.AbstractPreAuthenticatedProcessingFilter;
import org.springframework.web.filter.OncePerRequestFilter;

@Configuration(proxyBeanMethods = false)
class OAuthConfig {
    @Bean AuthorizationServerSettings settings() { return AuthorizationServerSettings.builder().build(); }

    @Bean RegisteredClientRepository clients(@Value("${oauth.chrome-id:}") String chromeId) {
        var clients = new ArrayList<RegisteredClient>();
        clients.add(client("idea", "http://127.0.0.1/oauth/callback"));
        if (!chromeId.isEmpty()) {
            if (!chromeId.matches("[a-p]{32}")) throw new IllegalArgumentException("Invalid extension id");
            clients.add(client("chrome", "https://" + chromeId + ".chromiumapp.org/oauth/callback"));
        }
        return new InMemoryRegisteredClientRepository(clients);
    }

    private RegisteredClient client(String id, String callback) {
        return RegisteredClient.withId(id).clientId(id).redirectUri(callback)
                .clientAuthenticationMethod(ClientAuthenticationMethod.NONE)
                .authorizationGrantType(AuthorizationGrantType.AUTHORIZATION_CODE)
                .authorizationGrantType(AuthorizationGrantType.REFRESH_TOKEN)
                .scope("learning").scope("quota.read")
                .clientSettings(ClientSettings.builder().requireProofKey(true).requireAuthorizationConsent(true).build())
                .tokenSettings(TokenSettings.builder().authorizationCodeTimeToLive(Duration.ofSeconds(60))
                        .accessTokenFormat(OAuth2TokenFormat.REFERENCE).accessTokenTimeToLive(Duration.ofMinutes(10))
                        .refreshTokenTimeToLive(Duration.ofDays(30)).reuseRefreshTokens(false).build()).build();
    }

    @Bean @Order(0)
    SecurityFilterChain oauth(HttpSecurity http, RegisteredClientRepository clients, DeviceSessionService devices,
                              TokenStore store) throws Exception {
        var provider = new DeviceProvider(devices, store);
        http.securityMatcher("/oauth2/authorize", "/oauth2/token", "/oauth2/revoke")
                .oauth2AuthorizationServer(server -> server
                        .authorizationConsentService(new OAuth2AuthorizationConsentService() {
                            public void save(OAuth2AuthorizationConsent consent) {}
                            public void remove(OAuth2AuthorizationConsent consent) {}
                            public OAuth2AuthorizationConsent findById(String client, String principal) { return null; }
                        })
                        .authorizationEndpoint(endpoint -> endpoint.consentPage("/consent"))
                        .clientAuthentication(auth -> auth.authenticationConverter(request -> {
                            if (!"/oauth2/revoke".equals(request.getRequestURI()) &&
                                    !"refresh_token".equals(request.getParameter("grant_type"))) return null;
                            String id = request.getParameter("client_id");
                            var client = id == null ? null : clients.findByClientId(id);
                            if (client == null || request.getParameterValues("client_id").length != 1)
                                throw new OAuth2AuthenticationException(OAuth2ErrorCodes.INVALID_CLIENT);
                            return new OAuth2ClientAuthenticationToken(client, ClientAuthenticationMethod.NONE, Marker.PUBLIC);
                        }).authenticationProviders(list -> list.addFirst(provider)))
                        .tokenEndpoint(endpoint -> endpoint.authenticationProviders(list -> {
                            provider.codes = list.stream().filter(OAuth2AuthorizationCodeAuthenticationProvider.class::isInstance)
                                    .findFirst().orElseThrow();
                            list.clear(); // No fallback after failed binding, spent code or replay.
                            list.add(provider);
                        }))
                        .tokenRevocationEndpoint(endpoint -> endpoint.authenticationProviders(list -> {
                            list.clear();
                            list.add(provider);
                        })))
                .logout(l -> l.disable())
                .exceptionHandling(e -> e.authenticationEntryPoint((request, response, failure) -> {
                    if ("GET".equals(request.getMethod()) && request.getRequestURI().equals("/oauth2/authorize")) {
                        request.getSession().setAttribute("resume", "/oauth2/authorize?" + request.getQueryString());
                        response.sendRedirect("/login/page");
                    } else response.setStatus(401);
                }))
                .requestCache(cache -> cache.disable())
                .authorizeHttpRequests(auth -> auth.anyRequest().authenticated());
        // Authorization Server normally exempts its endpoints from CSRF. Consent uses the browser session.
        var csrf = new CsrfFilter(new HttpSessionCsrfTokenRepository());
        csrf.setRequireCsrfProtectionMatcher(r -> r.getRequestURI().equals("/oauth2/authorize") && !"GET".equals(r.getMethod()));
        http.addFilterBefore(csrf, CsrfFilter.class);
        http.addFilterBefore(new OncePerRequestFilter() {
            @Override protected void doFilterInternal(HttpServletRequest req, HttpServletResponse res,
                    jakarta.servlet.FilterChain chain) throws java.io.IOException, jakarta.servlet.ServletException {
                if (!valid(req, clients)) { res.setStatus(400); return; }
                if (req.getRequestURI().equals("/oauth2/authorize")) {
                    var browser = SecurityContextHolder.getContext().getAuthentication();
                    if (browser != null && !devices.active(UUID.fromString(browser.getName()))) {
                        res.setStatus(403);
                        return;
                    }
                }
                chain.doFilter(req, res);
            }
        }, AbstractPreAuthenticatedProcessingFilter.class);
        return http.build();
    }

    private boolean valid(HttpServletRequest r, RegisteredClientRepository clients) {
        boolean authorize = r.getRequestURI().equals("/oauth2/authorize");
        if (r.getParameter("client_secret") != null || r.getHeader("Authorization") != null) return false;
        for (var entry : r.getParameterMap().entrySet()) {
            if (entry.getValue().length != 1 && !(authorize && entry.getKey().equals("scope") && "POST".equals(r.getMethod()))) return false;
        }
        if (!authorize) {
            if (!"POST".equals(r.getMethod()) || r.getQueryString() != null) return false;
            if ("/oauth2/revoke".equals(r.getRequestURI())) return true;
            if (!"/oauth2/token".equals(r.getRequestURI())) return false;
            String grant = r.getParameter("grant_type");
            String proof = r.getParameter("code_verifier");
            return "refresh_token".equals(grant) || ("authorization_code".equals(grant)
                    && proof != null && proof.matches("[A-Za-z0-9._~-]{43,128}"));
        }
        if (r.getParameter("state") == null || r.getParameter("state").isBlank()) return false;
        if ("POST".equals(r.getMethod())) return r.getParameter("response_type") == null;
        String id = r.getParameter("client_id");
        String uri = r.getParameter("redirect_uri");
        String challenge = r.getParameter("code_challenge");
        if (!"GET".equals(r.getMethod()) || id == null || uri == null || clients.findByClientId(id) == null
                || !"S256".equals(r.getParameter("code_challenge_method")) || challenge == null
                || !challenge.matches("[A-Za-z0-9_-]{43}") || r.getParameter("scope") == null
                || r.getParameter("scope").isBlank()) return false;
        if (id.equals("idea")) return uri.matches("http://127\\.0\\.0\\.1:[1-9][0-9]{0,4}/oauth/callback")
                && URI.create(uri).getPort() <= 65535;
        return clients.findByClientId(id).getRedirectUris().contains(uri);
    }

    private enum Marker { PUBLIC }
    private static final class DeviceProvider implements AuthenticationProvider {
        private final DeviceSessionService devices;
        private final TokenStore store;
        private final Base64StringKeyGenerator random = new Base64StringKeyGenerator(Base64.getUrlEncoder().withoutPadding(), 48);
        private AuthenticationProvider codes;
        DeviceProvider(DeviceSessionService devices, TokenStore store) { this.devices = devices; this.store = store; }

        public boolean supports(Class<?> type) {
            return type == OAuth2ClientAuthenticationToken.class || type == OAuth2AuthorizationCodeAuthenticationToken.class
                    || type == OAuth2RefreshTokenAuthenticationToken.class || type == OAuth2TokenRevocationAuthenticationToken.class;
        }
        public Authentication authenticate(Authentication input) {
            if (input instanceof OAuth2ClientAuthenticationToken client) {
                return client.getCredentials() == Marker.PUBLIC ? client : null;
            }
            if (!(input.getPrincipal() instanceof OAuth2ClientAuthenticationToken principal)
                    || !principal.isAuthenticated() || principal.getRegisteredClient() == null
                    || !ClientAuthenticationMethod.NONE.equals(principal.getClientAuthenticationMethod())) {
                throw new OAuth2AuthenticationException(OAuth2ErrorCodes.INVALID_CLIENT);
            }
            var client = principal.getRegisteredClient();
            String id = client.getClientId();
            if (input instanceof OAuth2TokenRevocationAuthenticationToken revoke) {
                devices.revokeToken(id, revoke.getToken());
                return new OAuth2TokenRevocationAuthenticationToken(new OAuth2RefreshToken(revoke.getToken(), Instant.now()), principal);
            }
            Instant now = devices.clock().instant();
            var refresh = new OAuth2RefreshToken(random.generateKey(), now);
            OAuth2AccessToken access;
            if (input instanceof OAuth2AuthorizationCodeAuthenticationToken code) {
                var grant = store.findByToken(code.getCode(), new OAuth2TokenType("code"));
                if (grant == null) throw new OAuth2AuthenticationException(OAuth2ErrorCodes.INVALID_GRANT);
                var result = (OAuth2AccessTokenAuthenticationToken) codes.authenticate(input);
                access = result.getAccessToken();
                devices.issue(UUID.fromString(grant.getPrincipalName()), id, access, refresh,grant.getAttribute("supplierScope"));
            } else {
                var request = (OAuth2RefreshTokenAuthenticationToken) input;
                String value = random.generateKey();
                var rotation = devices.rotate(id, request.getRefreshToken(), request.getScopes(), value, refresh.getTokenValue());
                if (rotation == null) throw new OAuth2AuthenticationException(OAuth2ErrorCodes.INVALID_GRANT);
                access = new OAuth2AccessToken(OAuth2AccessToken.TokenType.BEARER, value, now, rotation.end(), rotation.scopes());
            }
            return new OAuth2AccessTokenAuthenticationToken(client, principal, access, refresh);
        }
    }
}
