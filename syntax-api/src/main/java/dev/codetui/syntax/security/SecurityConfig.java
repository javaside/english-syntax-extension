package dev.codetui.syntax.security;

import jakarta.servlet.http.HttpServletResponse;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.http.HttpMethod;
import org.springframework.security.config.annotation.web.builders.HttpSecurity;
import org.springframework.security.config.http.SessionCreationPolicy;
import org.springframework.security.web.SecurityFilterChain;

@Configuration(proxyBeanMethods = false)
public class SecurityConfig {
    @Bean
    @org.springframework.core.annotation.Order(1)
    SecurityFilterChain browser(HttpSecurity http) throws Exception {
        return http.securityMatcher("/", "/sample", "/site.css", "/login/page", "/login/email/start", "/login/email/verify",
                        "/login/github", "/login/github/callback", "/login/bind", "/consent", "/account", "/account/*")
                .logout(logout -> logout.disable())
                .exceptionHandling(errors -> errors
                        .authenticationEntryPoint((request, response, failure) -> {
                            if ("GET".equals(request.getMethod()) && "/account".equals(request.getRequestURI())) {
                                // The extension opens this page without its device token.
                                response.setStatus(HttpServletResponse.SC_FOUND);
                                response.setHeader("Location", "/login/page");
                            } else response.setStatus(HttpServletResponse.SC_FORBIDDEN);
                        })
                        .accessDeniedHandler((request, response, failure) ->
                                response.setStatus(HttpServletResponse.SC_FORBIDDEN)))
                .authorizeHttpRequests(routes -> routes
                        .requestMatchers(HttpMethod.GET, "/", "/sample", "/site.css", "/login/page", "/login/github/callback").permitAll()
                        .requestMatchers(HttpMethod.POST, "/login/email/start", "/login/email/verify", "/login/github").permitAll()
                        .requestMatchers(HttpMethod.GET, "/account", "/consent").authenticated()
                        .requestMatchers(HttpMethod.POST, "/login/bind", "/account/consent", "/account/revoke", "/account/delete", "/account/logout").authenticated()
                        .anyRequest().denyAll())
                .build();
    }

    @Bean
    SecurityFilterChain securityFilterChain(HttpSecurity http) throws Exception {
        // Stateless fallback never accepts browser sessions.
        return http.csrf(csrf -> csrf.disable())
                .logout(logout -> logout.disable())
                .sessionManagement(session -> session.sessionCreationPolicy(SessionCreationPolicy.STATELESS))
                .exceptionHandling(errors -> errors.authenticationEntryPoint((request, response, failure) ->
                        response.setStatus(HttpServletResponse.SC_UNAUTHORIZED)))
                .authorizeHttpRequests(routes -> routes
                        .requestMatchers(HttpMethod.POST, "/api/v1/ai/core", "/api/v1/ai/repair",
                                "/api/v1/ai/detail", "/api/v1/ai/sentence-details", "/api/v1/ai/correction", "/api/v1/ai/chat").permitAll()
                        .requestMatchers(HttpMethod.GET, "/health/live", "/api/v1/me", "/api/v1/quota").permitAll()
                        .anyRequest().denyAll())
                .build();
    }
}
