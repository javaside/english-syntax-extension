package dev.codetui.syntax.identity;

import jakarta.servlet.http.HttpServletRequest;
import java.net.URI;
import java.net.http.HttpClient;
import java.time.Duration;
import java.util.List;
import org.springframework.core.env.Environment;
import org.springframework.http.client.JdkClientHttpRequestFactory;
import org.springframework.security.oauth2.client.endpoint.*;
import org.springframework.security.oauth2.client.registration.*;
import org.springframework.security.oauth2.client.web.*;
import org.springframework.security.oauth2.core.*;
import org.springframework.security.oauth2.core.endpoint.*;
import org.springframework.stereotype.Component;
import org.springframework.web.client.RestClient;
import tools.jackson.databind.JsonNode;

@Component
class GithubLogin {
    private final ClientRegistration registration;
    private final RestClient users;

    GithubLogin(Environment env) {
        var transport = new JdkClientHttpRequestFactory(HttpClient.newBuilder()
                .connectTimeout(Duration.ofSeconds(5)).followRedirects(HttpClient.Redirect.NEVER).build());
        transport.setReadTimeout(Duration.ofSeconds(10));
        users = RestClient.builder().requestFactory(transport).build();
        var fields = List.of("id", "secret", "authorize", "token", "user", "callback").stream()
                .map(name -> env.getProperty("login.github." + name, "")).toList();
        if (fields.stream().anyMatch(String::isBlank)) {
            registration = null;
            return;
        }
        for (String endpoint : fields.subList(2, 6)) {
            URI uri = URI.create(endpoint);
            if (uri.getHost() == null || uri.getUserInfo() != null || uri.getFragment() != null || uri.getQuery() != null
                    || !("https".equals(uri.getScheme()) || ("http".equals(uri.getScheme()) && "127.0.0.1".equals(uri.getHost()))))
                throw new IllegalArgumentException("Invalid GitHub endpoint");
        }
        registration = ClientRegistration.withRegistrationId("github")
                .clientId(fields.get(0)).clientSecret(fields.get(1))
                .authorizationGrantType(AuthorizationGrantType.AUTHORIZATION_CODE)
                .clientAuthenticationMethod(ClientAuthenticationMethod.CLIENT_SECRET_POST)
                .authorizationUri(fields.get(2)).tokenUri(fields.get(3)).userInfoUri(fields.get(4))
                .redirectUri(fields.get(5)).build();
    }

    boolean enabled() { return registration != null; }

    OAuth2AuthorizationRequest begin(HttpServletRequest request) {
        if (registration == null) return null;
        var resolver = new DefaultOAuth2AuthorizationRequestResolver(
                new InMemoryClientRegistrationRepository(registration), "/login");
        resolver.setAuthorizationRequestCustomizer(OAuth2AuthorizationRequestCustomizers.withPkce());
        return resolver.resolve(request, "github");
    }

    String subject(OAuth2AuthorizationRequest original, String code) {
        var response = OAuth2AuthorizationResponse.success(code).state(original.getState())
                .redirectUri(original.getRedirectUri()).build();
        var grant = new OAuth2AuthorizationCodeGrantRequest(registration, new OAuth2AuthorizationExchange(original, response));
        // No OAuth2AuthorizedClient repository: the token never leaves this exchange.
        var token = new RestClientAuthorizationCodeTokenResponseClient().getTokenResponse(grant).getAccessToken();
        var user = users.get().uri(registration.getProviderDetails().getUserInfoEndpoint().getUri())
                .headers(headers -> headers.setBearerAuth(token.getTokenValue())).retrieve().body(JsonNode.class);
        var id = user.path("id");
        if (!id.isIntegralNumber() || !id.asString().matches("[1-9][0-9]{0,19}")) throw new IllegalArgumentException();
        return id.asString();
    }
}
