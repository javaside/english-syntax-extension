package dev.codetui.syntax.security;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.sql.Timestamp;
import java.time.*;
import java.util.*;
import org.springframework.http.HttpStatus;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.security.oauth2.core.*;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.web.server.ResponseStatusException;

@Service
public class DeviceSessionService {
    public record Principal(UUID accountId, UUID deviceId) {}
    public record Device(UUID id, String client, Instant created, boolean consentRequired) {}
    // Legacy scopes are JSON arrays. Only explicit platform consent bypasses exact comparison.
    public static final String PLATFORM = "PLATFORM_V1";
    public static final String CONSENT_SQL = "(d.supplier_scope='" + PLATFORM + "' or d.supplier_scope=(select value from supplier_scope))";
    record Rotation(Set<String> scopes, Instant end) {}
    private final JdbcTemplate db;
    private final Clock clock;
    Clock clock() { return clock; }

    DeviceSessionService(JdbcTemplate db, Optional<Clock> clock) {
        this.db = db;
        this.clock = clock.orElseGet(Clock::systemUTC);
    }

    static byte[] digest(String token) {
        try {
            return MessageDigest.getInstance("SHA-256").digest(token.getBytes(StandardCharsets.UTF_8));
        } catch (NoSuchAlgorithmException impossible) { throw new IllegalStateException(impossible); }
    }

    public Principal require(String token, String scope) {
        if (token == null) throw new ResponseStatusException(HttpStatus.UNAUTHORIZED);
        return db.query("""
                select account_id,d.id from devices d join accounts a on a.public_id=d.account_id
                where access_hash=? and ?=any(string_to_array(scopes,' ')) and least(access_end,expires_at)>?
                and not revoked and not disabled and deleted_at is null
                """, (rs, i) -> new Principal(rs.getObject(1, UUID.class), rs.getObject(2, UUID.class)),
                digest(token), scope, Timestamp.from(clock.instant())).stream().findFirst()
                .orElseThrow(() -> new ResponseStatusException(HttpStatus.UNAUTHORIZED));
    }

    public record LearningDevice(Principal actor, String client) {}

    /** Unlike /me, the gateway must distinguish revocation from refreshable expiry. */
    public LearningDevice requireLearningDevice(String token) {
        if (token == null) throw new ResponseStatusException(HttpStatus.UNAUTHORIZED);
        return db.query("""
                select account_id,d.id,client_id,least(access_end,expires_at) access_end,%s consent,
                       revoked or disabled or deleted_at is not null
                       or not ('learning'=any(string_to_array(scopes,' '))) denied
                from devices d join accounts a on a.public_id=d.account_id where access_hash=?
                """.formatted(CONSENT_SQL), (r,i) -> {
            if (r.getBoolean("denied")) throw new ResponseStatusException(HttpStatus.FORBIDDEN,"ACCESS_REVOKED");
            if (!clock.instant().isBefore(r.getTimestamp("access_end").toInstant()))
                throw new ResponseStatusException(HttpStatus.UNAUTHORIZED);
            if (!r.getBoolean("consent")) throw new ResponseStatusException(HttpStatus.FORBIDDEN,"CONSENT_REQUIRED");
            return new LearningDevice(new Principal(r.getObject(1,UUID.class),r.getObject(2,UUID.class)),r.getString(3));
        },digest(token)).stream().findFirst().orElseThrow(() -> new ResponseStatusException(HttpStatus.UNAUTHORIZED));
    }

    public boolean active(UUID account) {
        return Boolean.TRUE.equals(db.queryForObject("""
                select exists(select from accounts where public_id=? and not disabled and deleted_at is null)
                """, Boolean.class, account));
    }

    @Transactional
    public void issue(UUID account, String client, OAuth2AccessToken access, OAuth2RefreshToken refresh) {
        issue(account,client,access,refresh,PLATFORM);
    }

    @Transactional
    public void issue(UUID account,String client,OAuth2AccessToken access,OAuth2RefreshToken refresh,String scope) {
        UUID id = UUID.randomUUID();
        Instant now = clock.instant();
        byte[] hash = digest(refresh.getTokenValue());
        if (db.update("""
                insert into devices(id,account_id,client_id,scopes,created_at,expires_at,access_hash,access_end,refresh_hash,supplier_scope)
                select ?,public_id,?,?,?,?,?,?,?,? from accounts
                where public_id=? and not disabled and deleted_at is null for share
                """, id, client, String.join(" ", access.getScopes()), Timestamp.from(now),
                Timestamp.from(now.plus(Duration.ofDays(30))), digest(access.getTokenValue()),
                Timestamp.from(now.plusSeconds(600)), hash, scope, account) != 1) {
            throw new OAuth2AuthenticationException(OAuth2ErrorCodes.INVALID_GRANT);
        }
        remember(hash, id);
    }

    private void remember(byte[] hash, UUID id) {
        db.update("insert into refresh_history(digest,device_id) values (?,?)", hash, id);
    }

    // History is immutable: a second request waiting on the device row sees the new current hash.
    // Return rejection, never throw an OAuth error inside this transaction: replay must commit revoke.
    @Transactional
    public Rotation rotate(String client, String token, Set<String> requested, String access, String refresh) {
        record Family(UUID id, byte[] current, Set<String> scopes, Instant end) {}
        byte[] hash = digest(token);
        var row = db.query("""
                select d.id,refresh_hash,scopes,expires_at from devices d
                join refresh_history h on h.device_id=d.id join accounts a on a.public_id=d.account_id
                where h.digest=? and client_id=? and not revoked and not disabled and deleted_at is null
                for share of a for update of d
                """, (rs, i) -> new Family(rs.getObject(1, UUID.class), rs.getBytes(2),
                        Set.of(rs.getString(3).split(" ")), rs.getTimestamp(4).toInstant()), hash, client)
                .stream().findFirst().orElse(null);
        Instant now = clock.instant();
        if (row == null || !now.isBefore(row.end)) return null;
        if (!MessageDigest.isEqual(hash, row.current)) {
            db.update("update devices set revoked=true where id=?", row.id);
            return null;
        }
        if (!requested.isEmpty() && !requested.equals(row.scopes)) return null;
        Instant end = now.plusSeconds(600).isBefore(row.end) ? now.plusSeconds(600) : row.end;
        byte[] next = digest(refresh);
        db.update("update devices set access_hash=?,access_end=?,refresh_hash=? where id=?",
                digest(access), Timestamp.from(end), next, row.id);
        remember(next, row.id);
        return new Rotation(row.scopes, end);
    }

    void revokeToken(String client, String token) {
        byte[] hash = digest(token);
        db.update("""
                update devices set revoked=true where client_id=? and
                (access_hash=? or id=(select device_id from refresh_history where digest=?))
                """, client, hash, hash);
    }

    public List<Device> devices(UUID account) {
        return db.query("""
                select id,client_id,created_at,not %s and 'learning'=any(string_to_array(scopes,' '))
                from devices d where account_id=? and not revoked and expires_at>?
                """.formatted(CONSENT_SQL),
                (rs, i) -> new Device(rs.getObject(1, UUID.class), rs.getString(2), rs.getTimestamp(3).toInstant(),rs.getBoolean(4)),
                account, Timestamp.from(clock.instant()));
    }

    public boolean consent(UUID account,UUID device) {
        return db.update("""
                update devices d set supplier_scope=? where account_id=? and id=? and not revoked
                and expires_at>? and 'learning'=any(string_to_array(scopes,' ')) and not %s
                and exists(select from accounts where public_id=d.account_id and not disabled and deleted_at is null)
                """.formatted(CONSENT_SQL),PLATFORM,account,device,Timestamp.from(clock.instant()))==1;
    }

    public void revoke(UUID account, UUID device) {
        db.update("update devices set revoked=true where account_id=? and id=?", account, device);
    }

    @Transactional
    public void delete(UUID account) {
        erase(account, clock.instant());
    }

    @Transactional
    public void erase(UUID account, Instant deletedAt) {
        db.update("""
                insert into deletion_marker values (?,?) on conflict(account_id) do update
                set deleted_at=least(deletion_marker.deleted_at,excluded.deleted_at)
                """,account,Timestamp.from(deletedAt));
        // Serialize against binding, token issuance and rotation before removing the parent.
        db.queryForList("select id from accounts where public_id=? for update",Long.class,account);
        db.update("""
                delete from login_codes where email in (select subject from identities join accounts on accounts.id=account_id
                where public_id=? and provider='email')
                """,account);
        db.update("""
                delete from login_limits using identities i, accounts a where a.id=i.account_id and a.public_id=?
                and i.provider='email' and bucket in ('send:email:'||i.subject,'verify:email:'||i.subject)
                """,account);
        db.update("delete from identities where account_id=(select id from accounts where public_id=?)",account);
        db.update("delete from devices where account_id=?",account);
        db.update("delete from accounts where public_id=?",account);
    }
}
