package dev.codetui.syntax.security;

import java.time.*;
import java.util.*;
import org.springframework.security.oauth2.core.*;
import org.springframework.security.oauth2.server.authorization.*;
import org.springframework.stereotype.Component;

// Transient framework grants only. A restart requires re-authorization, not re-login of issued devices.
@Component
final class TokenStore implements OAuth2AuthorizationService {
    private static final int CAPACITY = 4096;
    private record Pending(String hash, OAuth2Authorization grant, Instant until) {}
    // One monitor protects all three indexes, including the state -> code transition.
    private final Map<String, Pending> byHash = new HashMap<>();
    private final Map<String, Pending> byId = new HashMap<>();
    private final SortedSet<Pending> expiry = new TreeSet<>(Comparator.comparing(Pending::until)
            .thenComparing(Pending::hash));
    private final Clock clock;
    TokenStore(DeviceSessionService devices) { clock = devices.clock(); }

    private String key(String value) {
        return HexFormat.of().formatHex(DeviceSessionService.digest(value));
    }

    private void discard(Pending pending) {
        byHash.remove(pending.hash);
        byId.remove(pending.grant.getId());
        expiry.remove(pending);
    }

    private void add(Pending pending) {
        byHash.put(pending.hash, pending);
        byId.put(pending.grant.getId(), pending);
        expiry.add(pending);
    }

    @Override public synchronized void save(OAuth2Authorization grant) {
        Instant now = clock.instant();
        while (!expiry.isEmpty() && !now.isBefore(expiry.first().until)) discard(expiry.first());
        var previous = byId.get(grant.getId());
        var code = grant.getToken(OAuth2AuthorizationCode.class);
        if (code == null) {
            String state = grant.getAttribute("state");
            if (state == null || previous != null) throw invalid();
            String hash = key(state);
            if (byHash.containsKey(hash)) throw invalid();
            if (byId.size() >= CAPACITY) throw new OAuth2AuthenticationException("temporarily_unavailable");
            var scoped=OAuth2Authorization.from(grant)
                    .attribute("supplierScope",DeviceSessionService.PLATFORM).build();
            add(new Pending(hash, scoped, now.plusSeconds(300)));
            return;
        }
        if (previous == null) throw invalid();
        String hash = key(code.getToken().getTokenValue());
        boolean wasCode = previous.grant.getToken(OAuth2AuthorizationCode.class) != null;
        if (code.isInvalidated() || grant.getAccessToken() != null) {
            if (!wasCode || !previous.hash.equals(hash)) throw invalid();
            discard(previous);
            return;
        }
        if (wasCode || byHash.containsKey(hash)) throw invalid();
        String scope=previous.grant.getAttribute("supplierScope");
        if (scope==null || !previous.grant.getPrincipalName().equals(grant.getPrincipalName())
                || !previous.grant.getRegisteredClientId().equals(grant.getRegisteredClientId())) throw invalid();
        var approved=OAuth2Authorization.from(grant).attribute("supplierScope",scope).build();
        var next = new Pending(hash, withCode(approved, hash), now.plusSeconds(60));
        discard(previous);
        add(next);
    }

    private OAuth2AuthenticationException invalid() {
        return new OAuth2AuthenticationException(OAuth2ErrorCodes.INVALID_GRANT);
    }

    private OAuth2Authorization withCode(OAuth2Authorization grant, String value) {
        var code = grant.getToken(OAuth2AuthorizationCode.class).getToken();
        return OAuth2Authorization.from(grant).token(new OAuth2AuthorizationCode(value,
                code.getIssuedAt(), code.getExpiresAt())).build();
    }

    @Override public synchronized void remove(OAuth2Authorization grant) {
        var pending = byId.get(grant.getId());
        if (pending != null) discard(pending);
    }
    @Override public synchronized OAuth2Authorization findById(String id) {
        var pending = byId.get(id);
        return pending != null && clock.instant().isBefore(pending.until) ? pending.grant : null;
    }
    @Override public synchronized OAuth2Authorization findByToken(String token, OAuth2TokenType type) {
        var pending = byHash.get(key(token));
        if (pending == null || !clock.instant().isBefore(pending.until)) return null;
        boolean code = pending.grant.getToken(OAuth2AuthorizationCode.class) != null;
        if (type != null && !(code ? "code" : "state").equals(type.getValue())) return null;
        return code ? withCode(pending.grant, token) : pending.grant;
    }
}
