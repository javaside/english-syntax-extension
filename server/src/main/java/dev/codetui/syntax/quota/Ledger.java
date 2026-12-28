package dev.codetui.syntax.quota;

import dev.codetui.syntax.ai.Job;
import dev.codetui.syntax.ai.TemplateCatalog;
import dev.codetui.syntax.security.DeviceSessionService.Principal;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;
import org.springframework.web.server.ResponseStatusException;
import tools.jackson.databind.json.JsonMapper;

import javax.crypto.Mac;
import javax.crypto.spec.SecretKeySpec;
import java.security.GeneralSecurityException;
import java.security.MessageDigest;
import java.sql.Timestamp;
import java.time.*;
import java.util.*;

import static org.springframework.http.HttpStatus.*;
import static org.springframework.transaction.TransactionDefinition.PROPAGATION_REQUIRES_NEW;

@Service
public final class Ledger {
    public record Quota(long remaining, long reserved, Instant resetAt, long policyVersion) {}
    public static final class AlreadySubmitted extends RuntimeException {
        private final UUID requestId;
        private final String status;
        private final long usage;
        private AlreadySubmitted(UUID requestId, String status, long usage) {
            this.requestId = requestId;
            this.status = status;
            this.usage = usage;
        }
        public UUID requestId() { return requestId; }
        public String status() { return status; }
        public long usage() { return usage; }
    }

    private static final UUID SITE = new UUID(0,0);
    private final JdbcTemplate db;
    private final TransactionTemplate tx;
    private final Clock clock;
    private final byte[] secret;
    private final TemplateCatalog catalog = new TemplateCatalog();
    private final JsonMapper json = JsonMapper.builder().build();

    Ledger(JdbcTemplate db, PlatformTransactionManager manager, Optional<Clock> clock,
           @Value("${quota.digest-key:}") String key) {
        this.db = db;
        this.tx = new TransactionTemplate(manager);
        tx.setPropagationBehavior(PROPAGATION_REQUIRES_NEW);
        this.clock = clock.orElseGet(Clock::systemUTC);
        this.secret = Base64.getDecoder().decode(key);
    }

    private LocalDate today() { return LocalDate.ofInstant(clock.instant(), ZoneOffset.UTC); }

    private Optional<PricePolicy> policy() {
        return db.query("""
                select p.* from quota_active a join quota_policy p using(version) for share of a
                """, (r,i) -> new PricePolicy(r.getLong("version"), r.getLong("site_limit"),
                r.getLong("account_limit"), r.getLong("chat_limit"), r.getLong("input_rate"),
                r.getLong("output_rate"), r.getLong("hidden_rate"), r.getLong("output_max"),
                r.getLong("hidden_max"), r.getLong("micros_per_point"))).stream().findFirst();
    }

    private static ResponseStatusException paused() {
        return new ResponseStatusException(SERVICE_UNAVAILABLE, "QUOTA_PAUSED");
    }

    public Quota quota(Principal actor) {
        return tx.execute(s -> {
            var p = policy().orElseThrow(Ledger::paused);
            var day = today();
            var balance = db.query("select used,reserved from quota_bucket where day=? and kind='ACCOUNT' and owner=?",
                    (r,i) -> new Balance(r.getLong(1), r.getLong(2)), day, actor.accountId())
                    .stream().findFirst().orElse(new Balance(0,0));
            return new Quota(balance.remaining(p.accountLimit()), balance.reserved,
                    day.plusDays(1).atStartOfDay(ZoneOffset.UTC).toInstant(), p.version());
        });
    }

    private byte[] digest(Job job) {
        if (secret.length < 32) throw paused();
        try {
            var mac = Mac.getInstance("HmacSHA256");
            mac.init(new SecretKeySpec(secret, "HmacSHA256"));
            return mac.doFinal(json.writeValueAsBytes(List.of(job.client(), job.task(), job.templateVersion(), job.payload())));
        } catch (GeneralSecurityException e) { throw new IllegalStateException(e); }
    }

    private void checkDuplicate(Principal actor, UUID key, Job job, byte[] digest) {
        db.query("select * from quota_request where account_id=? and idem_key=?", (r,i) -> {
            if (!actor.deviceId().equals(r.getObject("device_id")) || !job.task().name().equals(r.getString("task"))
                    || job.templateVersion() != r.getInt("template_version") || !MessageDigest.isEqual(digest,r.getBytes("digest")))
                throw new ResponseStatusException(CONFLICT, "IDEMPOTENCY_CONFLICT");
            return new AlreadySubmitted(r.getObject("id", UUID.class), r.getString("status"), r.getLong("usage"));
        }, actor.accountId(), key).forEach(previous -> { throw previous; });
    }

    public UUID reserve(Principal actor, UUID key, Job job) {
        var hash = digest(job);
        var prompt = catalog.render(job);
        return tx.execute(s -> {
            var active = policy();
            checkDuplicate(actor,key,job,hash);
            var p = active.orElseThrow(Ledger::paused);
            var cost = p.maximum(prompt);
            var day = today();
            var site = lock(day,"SITE",SITE);
            var account = lock(day,"ACCOUNT",actor.accountId());
            boolean chat = job.task() == Job.Task.CHAT;
            var sub = chat ? lock(day,"CHAT",actor.accountId()) : null;
            UUID id = UUID.randomUUID();
            // Unique insert arbitrates even across different UTC bucket locks. Check before limits.
            if (db.update("""
                    insert into quota_request(id,account_id,device_id,idem_key,task,template_version,digest,
                        policy_version,reserved_day,created_at,micros,points) values (?,?,?,?,?,?,?,?,?,?,?,?)
                    on conflict(account_id,idem_key) do nothing
                    """, id,actor.accountId(),actor.deviceId(),key,job.task().name(),job.templateVersion(),hash,
                    p.version(),day,Timestamp.from(clock.instant()),cost.micros(),cost.points()) == 0) {
                checkDuplicate(actor,key,job,hash);
                throw paused();
            }
            if (site.remaining(p.siteLimit()) < cost.micros()) throw paused();
            if (account.remaining(p.accountLimit()) < cost.points() || chat && sub.remaining(p.chatLimit()) < cost.points())
                throw new ResponseStatusException(TOO_MANY_REQUESTS,"QUOTA_EXHAUSTED");
            adjust(id,day,"SITE",SITE,cost.micros());
            adjust(id,day,"ACCOUNT",actor.accountId(),cost.points());
            if (chat) adjust(id,day,"CHAT",actor.accountId(),cost.points());
            return id;
        });
    }

    private record Balance(long used, long reserved) {
        long remaining(long limit) { return Math.max(0, Math.max(0,limit-used)-reserved); }
    }
    private Balance lock(LocalDate day, String kind, UUID owner) {
        db.update("insert into quota_bucket(day,kind,owner) values (?,?,?) on conflict do nothing",day,kind,owner);
        return db.queryForObject("select used,reserved from quota_bucket where day=? and kind=? and owner=? for update",
                (r,i) -> new Balance(r.getLong(1),r.getLong(2)),day,kind,owner);
    }
    private void adjust(UUID id, LocalDate day, String kind, UUID owner, long delta) {
        if (db.update("update quota_bucket set reserved=reserved+? where day=? and kind=? and owner=?",
                delta,day,kind,owner) != 1) throw new IllegalStateException();
        db.update("insert into quota_entry(request_id,day,kind,owner,reserved_delta) values (?,?,?,?,?)",id,day,kind,owner,delta);
    }

    private record Hold(LocalDate day, UUID account, boolean chat, long version, long micros, long points) {}
    public UUID claim(UUID requestId) {
        // Retry from scratch if midnight passes while waiting for any lock.
        Optional<UUID> result;
        do {
            result = tx.execute(s -> {
                var day = today();
                var attempt = dispatch(requestId,day);
                if (!today().equals(day)) { s.setRollbackOnly(); return null; }
                return attempt;
            });
        } while (result == null);
        // A refusal must commit the refund before reporting the error.
        return result.orElseThrow(Ledger::paused);
    }

    private Optional<UUID> dispatch(UUID id, LocalDate day) {
        var active = policy();
        var hold = db.query("select * from quota_request where id=? and status='RESERVED'", (r,i) ->
                new Hold(r.getObject("reserved_day", LocalDate.class),r.getObject("account_id", UUID.class),
                        "CHAT".equals(r.getString("task")),r.getLong("policy_version"),r.getLong("micros"),r.getLong("points")),id)
                .stream().findFirst().orElseThrow(Ledger::claimed);
        if (day.isBefore(hold.day)) lock(day,"SITE",SITE);
        var old = lock(hold.day,"SITE",SITE);
        boolean moved = !day.equals(hold.day);
        var target = moved ? lock(day,"SITE",SITE) : old;
        lock(hold.day,"ACCOUNT",hold.account);
        if (hold.chat) lock(hold.day,"CHAT",hold.account);
        boolean allowed = secret.length >= 32 && active.filter(p -> p.version() == hold.version
                && (!moved || target.remaining(p.siteLimit()) >= hold.micros)).isPresent();
        if (db.update("update quota_request set status=? where id=? and status='RESERVED'",
                allowed ? "DISPATCHED" : "RELEASED",id) != 1) throw claimed();
        if (moved || !allowed) adjust(id,hold.day,"SITE",SITE,-hold.micros);
        if (!allowed) {
            adjust(id,hold.day,"ACCOUNT",hold.account,-hold.points);
            if (hold.chat) adjust(id,hold.day,"CHAT",hold.account,-hold.points);
            return Optional.empty();
        }
        if (moved) adjust(id,day,"SITE",SITE,hold.micros);
        UUID attempt = UUID.randomUUID();
        db.update("insert into quota_attempt(id,request_id,ordinal,dispatched_at,dispatch_day,micros) values (?,?,1,?,?,?)",
                attempt,id,Timestamp.from(clock.instant()),day,hold.micros);
        return Optional.of(attempt);
    }

    private static ResponseStatusException claimed() {
        return new ResponseStatusException(CONFLICT,"NOT_RESERVED");
    }
}
