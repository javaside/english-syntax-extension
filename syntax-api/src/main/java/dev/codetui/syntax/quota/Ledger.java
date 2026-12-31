package dev.codetui.syntax.quota;

import dev.codetui.syntax.ai.Job;
import dev.codetui.syntax.identity.IdentityService;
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

import static dev.codetui.syntax.security.DeviceSessionService.CONSENT_SQL;
import static org.springframework.http.HttpStatus.*;
import static org.springframework.transaction.TransactionDefinition.PROPAGATION_REQUIRES_NEW;

@Service
public final class Ledger {
    public enum ServiceStatus { AVAILABLE, NOT_CONFIGURED, PAUSED, EXHAUSTED }
    public record Quota(long remaining, long reserved, Instant resetAt, long policyVersion, ServiceStatus serviceStatus,String limitReason) {}
    public boolean digestReady() { return keys.digestReady(); }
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
    private final dev.codetui.syntax.ai.ModelMaster keys;
    private final String allowed;
    private final dev.codetui.syntax.ai.ManagedProfiles profiles;
    private final TemplateCatalog catalog = new TemplateCatalog();
    private final JsonMapper json = JsonMapper.builder().build();

    Ledger(JdbcTemplate db, PlatformTransactionManager manager, Optional<Clock> clock,
           dev.codetui.syntax.ai.ModelMaster keys, org.springframework.core.env.Environment env,
           dev.codetui.syntax.ai.ManagedProfiles profiles) {
        this.profiles=profiles;
        this.allowed=IdentityService.localGithub(env);
        this.db = db;
        this.tx = new TransactionTemplate(manager);
        tx.setPropagationBehavior(PROPAGATION_REQUIRES_NEW);
        this.clock = clock.orElseGet(Clock::systemUTC);
        this.keys=keys;
    }

    public static byte[] decodeDigestKey(String key,org.springframework.core.env.Environment env) {
        if(key.isEmpty() && !env.containsProperty("quota.digest-key") && Arrays.equals(env.getActiveProfiles(),new String[]{"local"})) {
            return localDigest(env);
        }
        try { return Base64.getDecoder().decode(key); }
        catch(IllegalArgumentException invalid) {
            if(!Arrays.equals(env.getActiveProfiles(),new String[]{"local"})) throw invalid;
            return new byte[0]; // Fail closed via digestReady(), but keep the local console available.
        }
    }

    private static byte[] localDigest(org.springframework.core.env.Environment env) {
        try {
            var root=java.nio.file.Path.of(env.getProperty("local-console.directory",".real-local")).toAbsolutePath().normalize();
            var file=root.resolve("ledger-digest");
            var noFollow=java.nio.file.LinkOption.NOFOLLOW_LINKS;
            if(!root.equals(root.toRealPath()) || !java.nio.file.Files.isRegularFile(file,noFollow)
                    || !Integer.valueOf(1).equals(java.nio.file.Files.getAttribute(file,"unix:nlink",noFollow))) return new byte[0];
            for(var path:List.of(root,file)) {
                if(!java.nio.file.Files.getOwner(path,noFollow).getName().equals(System.getProperty("user.name"))
                        || !java.nio.file.Files.getPosixFilePermissions(path,noFollow).equals(
                        java.nio.file.attribute.PosixFilePermissions.fromString(path==root?"rwx------":"rw-------"))) return new byte[0];
            }
            try(var stream=java.nio.file.Files.newInputStream(file,noFollow)) {
                byte[] bytes=stream.readNBytes(33);
                return bytes.length==32 && !Arrays.equals(bytes,new byte[32]) ? bytes : new byte[0];
            }
        } catch(java.io.IOException | RuntimeException unavailable) { return new byte[0]; }
    }

    private LocalDate today() { return LocalDate.ofInstant(clock.instant(), ZoneOffset.UTC); }

    private record Active(PricePolicy price,long epoch,UUID account,String github,boolean paused) {}
    private Active policy() {
        return db.query("""
                select p.*,a.scope_epoch,a.trial_account,a.trial_github,a.paused
                from quota_active a join quota_policy p using(version) for share of a
                """, (r,i)->new Active(price(r,i),r.getLong("scope_epoch"),r.getObject("trial_account",UUID.class),
                r.getString("trial_github"),r.getBoolean("paused"))).stream().findFirst().orElse(null);
    }

    // Keep both locks through commit. A new owner of the same subject does not inherit the trial.
    private boolean permits(Active active,UUID account) {
        return active.account==null || active.account.equals(account) && allowed.equals(active.github)
                && IdentityService.lockGithub(db,account,allowed);
    }

    static PricePolicy price(java.sql.ResultSet r, int i) throws java.sql.SQLException {
        return new PricePolicy(r.getLong("version"), r.getLong("site_limit"),
                r.getLong("account_limit"), r.getLong("chat_limit"), r.getLong("input_rate"),
                r.getLong("output_rate"), r.getLong("hidden_rate"), r.getLong("output_max"),
                r.getLong("hidden_max"), r.getLong("micros_per_point"));
    }

    private ResponseStatusException gate(UUID account, String task, LocalDate day,boolean trial,long ownHold) {
        String pressure=db.query("""
                select budget_level(coalesce(used::numeric+reserved,0)-?,site_limit) from quota_active join quota_policy using(version)
                left join quota_bucket on day=? and kind='SITE' and owner=?
                where not emergency and paused=? and (? not in ('DETAIL','SENTENCE_DETAILS') or not preload_paused)
                """,rs->rs.next()?rs.getString(1):null,ownHold,day,SITE,trial,task);
        if(pressure==null) return paused();
        if(pressure.equals("ALL") || pressure.equals("PRELOAD") && Set.of("DETAIL","SENTENCE_DETAILS").contains(task))
            return new ResponseStatusException(SERVICE_UNAVAILABLE,"SITE_BUDGET");
        if (db.queryForObject("select exists(select from quota_pause where account_id=? and until_at>?)",
                Boolean.class,account,Timestamp.from(clock.instant())))
            return new ResponseStatusException(TOO_MANY_REQUESTS,"ACCOUNT_PAUSED");
        return null;
    }

    private static ResponseStatusException paused() {
        return new ResponseStatusException(SERVICE_UNAVAILABLE, "QUOTA_PAUSED");
    }

    public Quota quota(Principal actor) {
        return summary(actor.accountId(),actor.deviceId(),false,false,0,0,0).quota();
    }

    public record Summary(Quota quota,long used,long dailyLimit) {}

    public Summary summary(UUID accountId,UUID device,boolean configured,boolean reachable,long expectedVersion,long epoch,long minimumMicros) {
        return tx.execute(s -> {
            var active=policy();
            var p=active==null ? null : active.price;
            var day=today();
            var reset=day.plusDays(1).atStartOfDay(ZoneOffset.UTC).toInstant();
            Boolean consent=device==null ? Boolean.TRUE : consent(accountId,device);
            if(p==null) return new Summary(Boolean.FALSE.equals(consent)
                    ? new Quota(0,0,reset,0,ServiceStatus.PAUSED,"CONSENT_REQUIRED")
                    : new Quota(0,0,reset,0,ServiceStatus.NOT_CONFIGURED,null),0,0);
            var account=balance(day,"ACCOUNT",accountId);
            long remaining=p.accountLimit()-account.used;
            ServiceStatus status;
            String reason=null;
            if(consent==null) status=ServiceStatus.PAUSED;
            else if(!consent) { status=ServiceStatus.PAUSED; reason="CONSENT_REQUIRED"; }
            else if(!permits(active,accountId)) { status=ServiceStatus.PAUSED; reason="SCOPE"; }
            else if(!configured || expectedVersion!=0 && (expectedVersion!=p.version() || epoch!=active.epoch)) status=ServiceStatus.NOT_CONFIGURED;
            else if(!reachable || db.queryForObject("select paused from quota_active",Boolean.class)) status=ServiceStatus.PAUSED;
            else if(db.queryForObject("select exists(select from quota_pause where account_id=? and until_at>?)",
                    Boolean.class,accountId,Timestamp.from(clock.instant()))) {
                status=ServiceStatus.PAUSED;
                reason="COOLDOWN";
            } else {
                // Exact input is checked at reserve time.
                long siteFloor=minimumMicros==0?p.price(0,p.outputMax(),p.hiddenMax()).micros():minimumMicros;
                if(remaining<=0) reason="PERSONAL";
                else if(balance(day,"SITE",SITE).remaining(p.siteLimit())<siteFloor) reason="SITE";
                status=reason==null?ServiceStatus.AVAILABLE:ServiceStatus.EXHAUSTED;
            }
            return new Summary(new Quota(remaining,account.reserved,reset,p.version(),status,reason),account.used,p.accountLimit());
        });
    }

    private Boolean consent(UUID account,UUID device) {
        return db.queryForObject("""
                select (select %s from devices d where id=? and account_id=? and not revoked)
                """.formatted(CONSENT_SQL),Boolean.class,device,account);
    }

    private ResponseStatusException deniedDevice(Boolean consent) {
        return new ResponseStatusException(FORBIDDEN,consent==null ? "ACCESS_REVOKED" : "CONSENT_REQUIRED");
    }

    private Balance balance(LocalDate day,String kind,UUID owner) {
        return db.query("select used,reserved from quota_bucket where day=? and kind=? and owner=?",
                (r,i)->new Balance(r.getLong(1),r.getLong(2)),day,kind,owner)
                .stream().findFirst().orElse(new Balance(0,0));
    }

    private byte[] digest(Job job) {
        if (!digestReady()) throw paused();
        try {
            var mac=keys.mac();
            return mac.doFinal(json.writeValueAsBytes(List.of(job.client(), job.task(), job.templateVersion(), job.payload())));
        } catch (GeneralSecurityException e) { throw new IllegalStateException(e); }
    }

    private record Owner(UUID accountId,UUID deviceId,Integer model,boolean liveTrial) {}
    private void checkDuplicate(Owner actor, UUID key, Job job, byte[] digest) {
        db.query("select * from quota_request where account_id=? and idem_key=?", (r,i) -> {
            if (actor.model!=null || !actor.deviceId().equals(r.getObject("device_id")) || !job.task().name().equals(r.getString("task"))
                    || job.templateVersion() != r.getInt("template_version") || !MessageDigest.isEqual(digest,r.getBytes("digest")))
                throw new ResponseStatusException(CONFLICT, "IDEMPOTENCY_CONFLICT");
            return new AlreadySubmitted(r.getObject("id", UUID.class), r.getString("status"), r.getLong("usage"));
        }, actor.accountId(), key).forEach(previous -> { throw previous; });
    }

    public UUID reserve(Principal actor, UUID key, Job job) {
        return reserve(actor,key,job,id -> {});
    }

    public record Bounds(long version,int envelopeBytes,int output,int hidden,long maxMicros,Long epoch,Integer model,Long tariff) {
        public Bounds(long version,int envelopeBytes,int output,int hidden,long maxMicros,Long epoch) {
            this(version,envelopeBytes,output,hidden,maxMicros,epoch,null,null);
        }
        public Bounds bind(long policy,long generation,int selected) {
            return new Bounds(policy,envelopeBytes,output,hidden,maxMicros,generation,selected,version);
        }
        public Bounds(long version,int envelopeBytes,int output,int hidden,long maxMicros) {
            this(version,envelopeBytes,output,hidden,maxMicros,null);
        }
        public Bounds {
            if(version<=0 || envelopeBytes<0 || output<=0 || hidden<0 || maxMicros<=0) throw paused();
        }
    }

    public UUID reserve(Principal actor, UUID key, Job job, java.util.function.Consumer<UUID> onReserved) {
        return reserve(actor,key,job,null,onReserved);
    }

    /** A repair must consume its parent in the same commit as the new reservation. */
    public UUID reserve(Principal actor, UUID key, Job job, Bounds bounds, java.util.function.Consumer<UUID> onReserved) {
        return reserve(actor,key,job,bounds,null,onReserved);
    }
    public UUID reserve(Principal actor, UUID key, Job job, Bounds bounds, Long queueMs, java.util.function.Consumer<UUID> onReserved) {
        if(job.client()==Job.Client.ADMIN) throw paused();
        return reserve(new Owner(actor.accountId(),actor.deviceId(),null,false),key,job,bounds,queueMs,onReserved);
    }
    public UUID trial(UUID account,int model,UUID key,Job job,Bounds bounds) {
        return trial(account,model,key,job,bounds,false);
    }
    public UUID trial(UUID account,int model,UUID key,Job job,Bounds bounds,boolean liveTrial) {
        if(job.client()!=Job.Client.ADMIN || job.task()!=Job.Task.CORE || bounds.epoch==null) throw paused();
        return reserve(new Owner(account,null,model,liveTrial),key,job,bounds,null,id->{});
    }
    private boolean administrator(UUID account,int model) {
        if(allowed.isEmpty() || !IdentityService.lockGithub(db,account,allowed)) return false;
        db.execute("lock table model_draft in share mode");
        return db.queryForObject("select exists(select from model_latest where version=? and state='ENABLED')",Boolean.class,model);
    }
    PricePolicy.Cost cost(PricePolicy p,Integer model,Long tariff,long in,long out,long hidden,long cached) {
        if(model==null) return p.price(in,out,hidden);
        var price=profiles.price(model);
        if(price.version()!=tariff) throw paused();
        long micros=price.micros(in,Math.addExact(out,hidden),cached);
        return new PricePolicy.Cost(micros,Math.ceilDiv(micros,p.microsPerPoint()));
    }
    private PricePolicy.Cost estimate(Active active,Integer trial,Bounds bounds,String prompt) {
        var p=active.price;
        if(bounds==null) return p.maximum(prompt);
        if(bounds.epoch!=null && bounds.epoch!=active.epoch || bounds.version!=p.version() || bounds.output>p.outputMax() || bounds.hidden>p.hiddenMax()) throw paused();
        long input=prompt.getBytes(java.nio.charset.StandardCharsets.UTF_8).length+(long)bounds.envelopeBytes;
        if(trial!=null && !trial.equals(bounds.model)) throw paused();
        var cost=bounds.model==null ? p.price(input,p.outputMax(),p.hiddenMax()) :
                cost(p,bounds.model,bounds.tariff,input,bounds.output,bounds.hidden,0);
        if(cost.micros()>bounds.maxMicros) throw new ResponseStatusException(CONTENT_TOO_LARGE,"INPUT_TOO_LARGE");
        return cost;
    }

    public void checkSubmission(Principal actor,UUID key,Job job) {
        if(job.client()==Job.Client.ADMIN) throw paused();
        checkDuplicate(new Owner(actor.accountId(),actor.deviceId(),null,false),key,job,digest(job));
    }

    /** Advisory only. No bucket creation, repair consumption or holds across queue waits. */
    public void preflight(Principal actor,Job job,Bounds bounds,String prompt) {
        tx.executeWithoutResult(s->{
            var active=policy();
            var owner=actor.accountId();
            Boolean consent=db.queryForObject("""
                    select (select %s from devices d join accounts a on a.public_id=d.account_id
                    where d.id=? and d.account_id=? and d.client_id=? and not d.revoked and not a.disabled
                    and a.deleted_at is null and 'learning'=any(string_to_array(d.scopes,' '))
                    and least(d.access_end,d.expires_at)>?)
                    """.formatted(CONSENT_SQL),Boolean.class,actor.deviceId(),owner,
                    job.client().name().toLowerCase(Locale.ROOT),Timestamp.from(clock.instant()));
            if(!Boolean.TRUE.equals(consent)) throw deniedDevice(consent);
            if(active==null || !permits(active,owner)) throw paused();
            var day=today();
            var failure=gate(owner,job.task().name(),day,false,0);
            if(failure!=null) throw failure;
            var p=active.price;
            if(balance(day,"SITE",SITE).remaining(p.siteLimit())<estimate(active,null,bounds,prompt).micros())
                throw new ResponseStatusException(SERVICE_UNAVAILABLE,"SITE_BUDGET");
            var personal=personalLimit(balance(day,"ACCOUNT",owner),job.task()==Job.Task.CHAT?balance(day,"CHAT",owner):null,p);
            if(personal!=null) throw personal;
        });
    }

    private UUID reserve(Owner actor,UUID key,Job job,Bounds bounds,Long queueMs,java.util.function.Consumer<UUID> onReserved) {
        var hash = digest(job);
        var prompt = catalog.render(job);
        return tx.execute(s -> {
            var active = policy();
            checkDuplicate(actor,key,job,hash);
            if(actor.model==null) {
                Boolean consent=consent(actor.accountId,actor.deviceId);
                if(!Boolean.TRUE.equals(consent)) throw deniedDevice(consent);
            }
            if(active==null || (actor.model==null ? !permits(active,actor.accountId()) : !administrator(actor.accountId(),actor.model))) throw paused();
            var p = active.price;
            var cost=estimate(active,actor.model,bounds,prompt);
            var day = today();
            var site = lock(day,"SITE",SITE);
            var personal = personalGate(day,actor.accountId(),job.task().name(),p);
            UUID id = UUID.randomUUID();
            // Unique insert arbitrates even across different UTC bucket locks. Check before limits.
            if (db.update("""
                    insert into quota_request(id,account_id,device_id,idem_key,task,template_version,digest,
                        policy_version,reserved_day,created_at,micros,points,client,scope_epoch,trial_model,model_version,price_version,queue_ms)
                        values (?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?)
                    on conflict(account_id,idem_key) do nothing
                    """, id,actor.accountId(),actor.deviceId(),key,job.task().name(),job.templateVersion(),hash,
                    p.version(),day,Timestamp.from(clock.instant()),cost.micros(),0L,job.client().name(),active.epoch,actor.model,
                    bounds==null?null:bounds.model,bounds==null?null:bounds.tariff,queueMs) == 0) {
                checkDuplicate(actor,key,job,hash);
                throw paused();
            }
            var failure = gate(actor.accountId(),job.task().name(),day,actor.model!=null && !actor.liveTrial,0);
            if (failure != null) throw failure;
            if (site.remaining(p.siteLimit()) < cost.micros()) throw new ResponseStatusException(SERVICE_UNAVAILABLE,"SITE_BUDGET");
            if (personal != null) throw personal;
            onReserved.accept(id);
            adjust(id,day,"SITE",SITE,cost.micros());
            return id;
        });
    }

    private ResponseStatusException personalGate(LocalDate day, UUID owner, String task, PricePolicy p) {
        var account = lock(day,"ACCOUNT",owner);
        var chat = task.equals("CHAT") ? lock(day,"CHAT",owner) : null;
        return personalLimit(account,chat,p);
    }
    private ResponseStatusException personalLimit(Balance account,Balance chat,PricePolicy p) {
        if (account.used >= p.accountLimit() || chat != null && chat.used >= p.chatLimit())
            return new ResponseStatusException(TOO_MANY_REQUESTS,"QUOTA_EXHAUSTED");
        return null;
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
        post(id,null,day,kind,owner,delta,0);
    }
    void post(UUID id, UUID attempt, LocalDate day, String kind, UUID owner, long delta, long used) {
        if (db.update("update quota_bucket set reserved=reserved+?,used=used+? where day=? and kind=? and owner=?",
                delta,used,day,kind,owner) != 1) throw new IllegalStateException();
        db.update("insert into quota_entry(request_id,attempt_id,day,kind,owner,reserved_delta,used_delta) values (?,?,?,?,?,?,?)",
                id,attempt,day,kind,owner,delta,used);
    }

    record Hold(UUID id, LocalDate day, UUID account, String task, long version, long micros, long points,
                String status, Instant deadline, long epoch,Integer model,Long tariff) {}
    Hold hold(UUID id) {
        return db.query("select * from quota_request where id=? for update", (r,i) ->
                new Hold(id,r.getObject("reserved_day",LocalDate.class),r.getObject("account_id",UUID.class),
                        r.getString("task"),r.getLong("policy_version"),r.getLong("micros"),r.getLong("points"),
                        r.getString("status"),r.getTimestamp("created_at").toInstant().plusSeconds(900),r.getLong("scope_epoch"),
                        r.getObject("model_version",Integer.class),r.getObject("price_version",Long.class)),id)
                .stream().findFirst().orElseThrow(Ledger::claimed);
    }
    void complete(Hold h, UUID attempt, LocalDate day, String status, long points) {
        // Only pre-upgrade requests have a personal hold. Release it on its original day.
        if (h.points > 0) {
            post(h.id,attempt,h.day,"ACCOUNT",h.account,-h.points,0);
            if (h.task.equals("CHAT")) post(h.id,attempt,h.day,"CHAT",h.account,-h.points,0);
        }
        if (points > 0) {
            // Older dispatchers only created personal buckets for reserved_day.
            if (h.points > 0 && !h.day.equals(day)) {
                lock(day,"ACCOUNT",h.account);
                if (h.task.equals("CHAT")) lock(day,"CHAT",h.account);
            }
            post(h.id,attempt,day,"ACCOUNT",h.account,0,points);
            if (h.task.equals("CHAT")) post(h.id,attempt,day,"CHAT",h.account,0,points);
        }
        db.update("update quota_request set status=?,usage=?,settled_at=? where id=?",status,points,Timestamp.from(clock.instant()),h.id);
    }
    private record Decision(UUID attempt, ResponseStatusException failure) {}
    public UUID claim(UUID id) { return claim(id,false); }
    public UUID claimFallback(UUID id) { return claim(id,true); }
    private UUID claim(UUID requestId, boolean fallback) {
        // Retry from scratch if midnight passes while waiting for any lock.
        Decision result;
        do {
            result = tx.execute(s -> {
                var day = today();
                var attempt = dispatch(requestId,day,fallback);
                if (!today().equals(day)) { s.setRollbackOnly(); return null; }
                return attempt;
            });
        } while (result == null);
        // A refusal must commit the refund before reporting the error.
        if (result.failure != null) throw result.failure;
        return result.attempt;
    }

    private Decision dispatch(UUID id, LocalDate day, boolean fallback) {
        var active = policy();
        var h = hold(id);
        if (!h.status.equals(fallback ? "FALLBACK" : "RESERVED")) throw claimed();
        Integer model=db.queryForObject("select trial_model from quota_request where id=?",Integer.class,id);
        boolean authorized=active!=null && active.epoch==h.epoch &&
                (model==null ? permits(active,h.account) : administrator(h.account,model));
        if(authorized && h.model!=null) {
            authorized=profiles.price(h.model).version()==h.tariff && (model!=null ||
                    db.queryForObject("select exists(select from routed_models where version=?)",Boolean.class,h.model));
        }
        boolean fresh = fallback || !day.equals(h.day);
        if (!fallback && h.day.isBefore(day)) lock(h.day,"SITE",SITE);
        var target = lock(day,"SITE",SITE);
        if (!fallback && h.day.isAfter(day)) lock(h.day,"SITE",SITE);
        var personal = authorized ? personalGate(day,h.account,h.task,active.price) : null;
        // Only same-day first dispatch already holds this amount. Check the full bucket below.
        // V15 advances scope_epoch on every pause/resume. Only a trial reserved live
        // can still match a live generation; regular device dispatch always requires live.
        boolean pausedTrial=model!=null && active!=null && active.paused;
        var failure = gate(h.account,h.task,day,pausedTrial,fresh ? 0 : h.micros);
        if (!digestReady() || !authorized || active.price.version()!=h.version ||
                (fresh ? target.remaining(active.price.siteLimit()) < h.micros : target.used > active.price.siteLimit()-target.reserved))
            failure = paused();
        if (model==null) {
            Boolean consent=db.queryForList("""
                    select %s from quota_request r join accounts a on a.public_id=r.account_id
                    join devices d on d.id=r.device_id and d.account_id=a.public_id
                    where r.id=? and lower(r.client)=d.client_id and not d.revoked and not a.disabled
                    and a.deleted_at is null and 'learning'=any(string_to_array(d.scopes,' '))
                    and least(d.access_end,d.expires_at)>? for share of a,d
                    """.formatted(CONSENT_SQL),Boolean.class,id,Timestamp.from(clock.instant())).stream().findFirst().orElse(null);
            if(Boolean.FALSE.equals(consent) || failure==null && consent==null) failure=deniedDevice(consent);
        }
        if (!clock.instant().isBefore(h.deadline)) failure = paused();
        if (failure == null) failure = personal;
        if (!fallback && (fresh || failure != null)) adjust(id,h.day,"SITE",SITE,-h.micros);
        if (failure != null) {
            if (fallback) db.update("update quota_attempt set fallback_denied=? where request_id=? and ordinal=1",
                    "ACCESS_REVOKED".equals(failure.getReason()) ? "ACCESS" : "POLICY",id);
            complete(h,null,h.day,"RELEASED",0);
            return new Decision(null,failure);
        }
        UUID attempt = UUID.randomUUID();
        db.update("update quota_request set status='DISPATCHED' where id=?",id);
        db.update("insert into quota_attempt(id,request_id,ordinal,dispatched_at,dispatch_day,micros) values (?,?,?,?,?,?)",
                attempt,id,fallback ? 2 : 1,Timestamp.from(clock.instant()),day,h.micros);
        if (fresh) post(id,attempt,day,"SITE",SITE,h.micros,0);
        return new Decision(attempt,null);
    }

    private static ResponseStatusException claimed() {
        return new ResponseStatusException(CONFLICT,"NOT_RESERVED");
    }
}
