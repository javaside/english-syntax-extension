package dev.codetui.syntax.security;

import java.time.*;
import java.util.*;
import java.util.concurrent.ConcurrentHashMap;
import org.springframework.security.oauth2.core.*;
import org.springframework.security.oauth2.server.authorization.*;
import org.springframework.stereotype.Component;

// Transient framework grants only. A restart requires re-authorization, not re-login of issued devices.
@Component
final class TokenStore implements OAuth2AuthorizationService {
    private record Pending(OAuth2Authorization grant, Instant until) {}
    private final Map<String, Pending> grants = new ConcurrentHashMap<>();
    private final Clock clock;
    TokenStore(DeviceSessionService devices) { clock = devices.clock(); }

    private String key(String value) {
        return HexFormat.of().formatHex(DeviceSessionService.digest(value));
    }

    @Override public synchronized void save(OAuth2Authorization grant) {
        Instant now = clock.instant();
        grants.values().removeIf(p -> !now.isBefore(p.until));
        var code = grant.getToken(OAuth2AuthorizationCode.class);
        if (code == null) {
            String state = grant.getAttribute("state");
            if (state == null) throw invalid();
            grants.put(key(state), new Pending(grant, now.plusSeconds(300)));
            return;
        }
        String hash = key(code.getToken().getTokenValue());
        if (code.isInvalidated() || grant.getAccessToken() != null) {
            // Only one successful framework exchange can consume this code.
            if (grants.remove(hash) == null) throw invalid();
            return;
        }
        if (!grants.values().removeIf(p -> p.grant.getId().equals(grant.getId()))) throw invalid();
        grants.put(hash, new Pending(withCode(grant, hash), now.plusSeconds(60)));
    }

    private OAuth2AuthenticationException invalid() {
        return new OAuth2AuthenticationException(OAuth2ErrorCodes.INVALID_GRANT);
    }

    private OAuth2Authorization withCode(OAuth2Authorization grant, String value) {
        var code = grant.getToken(OAuth2AuthorizationCode.class).getToken();
        return OAuth2Authorization.from(grant).token(new OAuth2AuthorizationCode(value,
                code.getIssuedAt(), code.getExpiresAt())).build();
    }

    @Override public void remove(OAuth2Authorization grant) {
        grants.values().removeIf(p -> p.grant.getId().equals(grant.getId()));
    }
    @Override public OAuth2Authorization findById(String id) {
        return grants.values().stream().filter(p -> p.grant.getId().equals(id) && clock.instant().isBefore(p.until))
                .map(Pending::grant).findFirst().orElse(null);
    }
    @Override public OAuth2Authorization findByToken(String token, OAuth2TokenType type) {
        var pending = grants.get(key(token));
        if (pending == null || !clock.instant().isBefore(pending.until)) return null;
        boolean code = pending.grant.getToken(OAuth2AuthorizationCode.class) != null;
        if (type != null && !(code ? "code" : "state").equals(type.getValue())) return null;
        return code ? withCode(pending.grant, token) : pending.grant;
    }
}
