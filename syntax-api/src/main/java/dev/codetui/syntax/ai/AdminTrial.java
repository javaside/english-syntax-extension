package dev.codetui.syntax.ai;

import dev.codetui.syntax.identity.*;
import dev.codetui.syntax.quota.*;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;
import org.springframework.transaction.support.TransactionTemplate;
import org.springframework.web.server.ResponseStatusException;
import java.nio.file.Path;
import java.util.*;
import java.util.concurrent.*;
import java.util.function.BooleanSupplier;
import static dev.codetui.syntax.ai.OfficialService.*;
import static java.nio.charset.StandardCharsets.UTF_8;
import static org.springframework.http.HttpStatus.*;

@Service
public final class AdminTrial {
    public record Quote(UUID key,int id,int model,long price,String policy,String epoch,long maxMicros,
                        @com.fasterxml.jackson.annotation.JsonIgnore boolean live) {}
    private final ManagedProfiles profiles;
    private final OfficialService official;
    private final ModelDrafts drafts;
    private final JdbcTemplate db;
    private final TransactionTemplate tx;
    private final Admission admission;
    private final Ledger ledger;
    private final Settlement settlement;
    private final Semaphore slot=new Semaphore(1);
    private final PortalFiles files=new PortalFiles(Path.of("").toAbsolutePath());
    AdminTrial(ManagedProfiles profiles,OfficialService official,ModelDrafts drafts,JdbcTemplate db,TransactionTemplate tx,
               Admission admission,Ledger ledger,Settlement settlement) {
        this.profiles=profiles;
        this.official=official; this.drafts=drafts; this.db=db; this.tx=tx;
        this.admission=admission; this.ledger=ledger; this.settlement=settlement;
    }
    private static ResponseStatusException stale() { return new ResponseStatusException(CONFLICT,"CHECK_AGAIN"); }
    private static void ready(BooleanSupplier session) {
        if(!session.getAsBoolean()) throw new ResponseStatusException(FORBIDDEN,"EXPIRED");
    }
    public String latestStatus(int model,boolean verified) {
        return latestStatus(db,model,verified);
    }
    // Shared by status display and administrative edits, never by live route admission.
    static String latestStatus(JdbcTemplate db,int model,boolean verified) {
        if(model==0) return "NOT_RUN";
        // Ledger sequence breaks ties when the clock is fixed. Quotes, refused
        // reservations and in-flight attempts have no completed test verdict.
        boolean failed=db.query("""
                select not r.trial_valid from quota_request r
                where r.trial_model=? and r.trial_valid is not null
                order by r.created_at desc,(select min(e.id) from quota_entry e where e.request_id=r.id) desc nulls last
                limit 1
                """,rs->rs.next() && rs.getBoolean(1),model);
        if(failed) return "FAILED";
        // A selected version alone is not a test. Evidence may be inherited,
        // and the original request can age out independently of model_verified.
        return verified && db.queryForObject("""
                select exists(select from model_verified v join model_verified source
                    on source.model_version=coalesce(v.source_version,v.model_version)
                    where v.model_version=? and source.request_id is not null)
                """,Boolean.class,model)?"VERIFIED":"NOT_RUN";
    }
    public Quote check() {
        int model=drafts.metadata().version();
        if(model==0) throw stale();
        return check(1,model);
    }
    public record Quick(UUID key,int id,int version,long price,String provider,String baseUrl,String model,long maxMicros,
                        boolean initialize,long siteMicros,long points,long chat,String limits,String policy,String epoch,
                        Access current,Routes routes,boolean overrides) {}

    public Quick quick(UUID account,int id,int version,Long siteMicros) {
        if(siteMicros!=null && (siteMicros<=0 || siteMicros>999999999999999L)) throw new IllegalArgumentException();
        if(!official.digestReady() || !admission.reachable()) throw new ResponseStatusException(SERVICE_UNAVAILABLE,"CHECK_LEDGER");
        return tx.execute(s->snapshot(UUID.randomUUID(),account,id,version,siteMicros));
    }
    private Quick snapshot(UUID key,UUID account,int id,int version,Long requested) {
        var rows=db.queryForList("""
                select a.*,p.site_limit,p.account_limit,p.chat_limit,l.windows from quota_active a
                join quota_policy p using(version) left join quota_limits l using(version) for share of a
                """);
        if(!official.lockOperator(account)) throw stale();
        var profile=profiles.enabled(id,version);
        // Recheck at activation too: another tab may have verified the quoted version.
        if(profile.verified()) throw stale();
        var settings=profile.settings();
        try(var ignored=profiles.pinned(id,version)) { /* local credentials only */ }
        long maximum=profiles.price(version).micros(MAX_INPUT,settings.maxOutput(),0)*(settings.stream()?2:1);
        var routes=official.routes();
        if(rows.isEmpty()) {
            if(db.queryForObject("select exists(select from quota_policy)",Boolean.class)) throw stale();
            return new Quick(key,id,version,profile.priceVersion(),settings.provider(),settings.baseUrl(),settings.model(),maximum,
                    true,requested==null?1000000L:requested,1000,250,"30,60,120,3,6,8","0","0",Access.PAUSED,routes,false);
        }
        var row=rows.getFirst();
        if((boolean)row.get("emergency")) throw new ResponseStatusException(CONFLICT,"EMERGENCY");
        if(!official.initialized() || !Admission.valid((String)row.get("windows")) || requested!=null && !requested.equals(row.get("site_limit")))
            throw new ResponseStatusException(CONFLICT,"CHECK_BUDGET");
        Access current=(boolean)row.get("paused")?Access.PAUSED:row.get("trial_account")==null?Access.OPEN:Access.TRIAL;
        if(current==Access.TRIAL && !account.equals(row.get("trial_account"))) throw stale();
        return new Quick(key,id,version,profile.priceVersion(),settings.provider(),settings.baseUrl(),settings.model(),maximum,
                false,(long)row.get("site_limit"),(long)row.get("account_limit"),(long)row.get("chat_limit"),(String)row.get("windows"),
                row.get("version").toString(),row.get("scope_epoch").toString(),current,routes,!routes.equals(new Routes(routes.model(),0,0,0,0)));
    }
    public Object activate(UUID account,String github,String ip,Quick offer,Access scope,BooleanSupplier session) {
        if(offer.routes.model()!=0 ? scope!=offer.current : scope!=Access.TRIAL && scope!=Access.OPEN)
            throw new IllegalArgumentException();
        return run(account,ip,null,"Birds fly.",session,offer,scope,github);
    }
    private Quote prepare(UUID account,String github,Quick offer,BooleanSupplier session,
                          ManagedProfiles.Settings settings,String prompt,Ledger.Bounds bounds) {
        return tx.execute(s->{
            db.execute("lock table quota_active in share row exclusive mode");
            var current=snapshot(offer.key,account,offer.id,offer.version,offer.siteMicros);
            if(!offer.equals(current)) throw stale();
            ready(session);
            // Mirror Ledger.reserve's wire-size pricing, not the model's context ceiling.
            long input=prompt.getBytes(UTF_8).length+(long)bounds.envelopeBytes();
            long hold=settings.price(offer.price).micros(input,bounds.output()+bounds.hidden(),0);
            official.requireQuickBudget(account,offer,settings,hold*(settings.stream()?2:1));
            if(offer.initialize && !official.save(0,offer.siteMicros,offer.points,offer.chat,offer.limits,account,github)) throw stale();
            var q=check(offer.id,offer.version);
            if(q.price!=offer.price || q.maxMicros!=offer.maxMicros) throw stale();
            return new Quote(offer.key,q.id,q.model,q.price,q.policy,q.epoch,q.maxMicros,q.live);
        });
    }
    public Quote check(int id,int model) {
        var profile=profiles.enabled(id,model);
        if(!official.initialized() || !official.digestReady() || !admission.reachable()) throw stale();
        try(var ignored=profiles.pinned(id,model)) { /* verify key readability without network */ }
        long maximum=profiles.price(model).micros(MAX_INPUT,profile.settings().maxOutput(),0);
        var quote=db.query("select version,scope_epoch,paused from quota_active join quota_limits using(version) where not emergency",
                rs->rs.next()?new Quote(UUID.randomUUID(),id,model,profile.priceVersion(),rs.getString(1),rs.getString(2),
                        maximum*(profile.settings().stream()?2:1),!rs.getBoolean(3)):null);
        if(quote==null) throw stale();
        return quote;
    }
    // The trusted portal bundle is never selected by the caller. No user data in argv or environment.
    private String worker(String text,Object result) {
        try {
            var pb=new ProcessBuilder("node","--max-old-space-size=48","--input-type=module","-e",new String(files.worker(),UTF_8));
            pb.environment().clear();
            var process=pb.redirectError(ProcessBuilder.Redirect.DISCARD).start();
            try {
                var output=new FutureTask<>(()->{
                    try(var in=process.getOutputStream()) {
                        in.write(Job.JSON.writeValueAsBytes(result==null?Map.of("text",text):Map.of("text",text,"result",result)));
                    }
                    return new String(process.getInputStream().readNBytes(262145),UTF_8);
                });
                Thread.startVirtualThread(output);
                if(!process.waitFor(4,TimeUnit.SECONDS)) throw new TimeoutException();
                if(process.exitValue()!=0) throw new IllegalArgumentException();
                return output.get(1,TimeUnit.SECONDS);
            } finally { process.destroyForcibly(); }
        } catch(java.io.IOException | InterruptedException | ExecutionException | TimeoutException unavailable) {
            throw new ResponseStatusException(SERVICE_UNAVAILABLE,"WORKER");
        }
    }
    public Object run(UUID account,String ip,Quote q,String text,BooleanSupplier session) {
        return run(account,ip,q,text,session,null,null,null);
    }
    private Object run(UUID account,String ip,Quote original,String text,BooleanSupplier session,Quick offer,Access scope,String github) {
        if(!slot.tryAcquire()) throw new ResponseStatusException(CONFLICT,"BUSY");
        try {
            long started=System.nanoTime();
            if(text.length()>800 || text.isBlank()) throw new IllegalArgumentException();
            int profileId=offer==null?original.id:offer.id;
            int model=offer==null?original.model:offer.version;
            var profile=profiles.enabled(profileId,model);
            String body=Job.JSON.readTree(worker(text,null)).get("job").toString();
            var job=Job.parse(Job.Client.ADMIN,"core",body);
            String prompt=new TemplateCatalog().render(job);
            try(var provider=profiles.pinned(profileId,model)) {
                var plan=provider.prepare(job.task(),prompt);
                var b=plan.bounds();
                var q=offer==null?original:prepare(account,github,offer,session,profile.settings(),prompt,b);
                var current=offer==null?check(q.id,q.model):q;
                if(q.model!=current.model || q.price!=current.price || q.maxMicros!=current.maxMicros || !q.policy.equals(current.policy)
                        || !q.epoch.equals(current.epoch)) throw stale();
                try(var lease=admission.acquire(account,job,ip,profile)) {
                if(b.version()!=q.price || b.maxMicros()>q.maxMicros/(profile.settings().stream()?2:1)) throw stale();
                var bounds=b.bind(Long.parseLong(q.policy),Long.parseLong(q.epoch),q.model);
                ready(session);
                UUID id=ledger.trial(account,q.model,q.key,job,bounds,q.live);
                var call=new Gateway.Call(id,event->{});
                UUID attempt=claim(id,session,false);
                var outcome=call.run(lease,plan.attempt(),false);
                settlement.finish(attempt,outcome);
                if(profile.settings().stream() && outcome.kind()==Settlement.Kind.CAPABILITY_REJECTED) {
                    attempt=claim(id,session,true);
                    call=new Gateway.Call(id,event->{});
                    outcome=call.run(lease,plan.attempt(),true);
                    settlement.finish(attempt,outcome);
                }
                if(outcome.kind()!=Settlement.Kind.USED || outcome.usage()==null) {
                    if(outcome.kind()!=Settlement.Kind.NOT_SENT)
                        db.update("update quota_request set trial_valid=false where id=?",id);
                    throw new ResponseStatusException(BAD_GATEWAY,offer==null?"UPSTREAM":"UPSTREAM_"+outcome.reason());
                }
                tools.jackson.databind.JsonNode result;
                int count=0;
                try {
                    var raw=Job.JSON.readTree(call.text.toString());
                    if(provider.containsCredential(raw.toString())) throw stale();
                    var checked=Job.JSON.readTree(worker(text,raw));
                    if(!body.equals(checked.get("job").toString())) throw stale();
                    result=checked.get("validated");
                    for(var part:result.path("sentences")) count+=part.path("components").size();
                    if(count==0) throw stale();
                } catch(RuntimeException invalid) {
                    db.update("update quota_request set trial_valid=false where id=?",id);
                    throw new ResponseStatusException(BAD_GATEWAY,"INVALID_RESULT");
                }
                db.update("update quota_request set trial_valid=true where id=?",id);
                ready(session);
                long cost;
                try { cost=recordEvidence(q,id,account,count,scope,session); }
                catch(ResponseStatusException conflict) {
                    if(conflict.getStatusCode().value()==409 && !"VERIFIED_NOT_ACTIVATED".equals(conflict.getReason()))
                        throw new ResponseStatusException(CONFLICT,"TRIAL_CHARGED");
                    throw conflict;
                }
                if(offer!=null) return Map.of("key",q.key,"micros",cost,"scope",scope,"id",q.id,"version",q.model,"model",offer.model);
                return Map.of("result",result,"usage",outcome.usage(),"micros",cost,"ms",(System.nanoTime()-started)/1000000,"key",q.key);
                }
            }
        } finally { slot.release(); }
    }
    private UUID claim(UUID id,BooleanSupplier session,boolean fallback) {
        try { ready(session); }
        catch(RuntimeException expired) { settlement.abandon(id); throw expired; }
        return fallback ? ledger.claimFallback(id) : ledger.claim(id);
    }
    private long recordEvidence(Quote q,UUID id,UUID account,int count,Access scope,BooleanSupplier session) {
        Long recorded=tx.execute(s->{
            if(scope!=null) db.execute("lock table quota_active in share row exclusive mode");
            String lock=scope==null?" for share":" for update";
            if(db.queryForList("select version from quota_active where version=? and scope_epoch=? and not emergency"+lock,
                    Long.valueOf(q.policy),Long.valueOf(q.epoch)).isEmpty()) throw stale();
            if(!official.lockOperator(account)) throw stale();
            db.execute("lock table model_draft in share mode");
            if(profiles.enabled(q.id,q.model).priceVersion()!=q.price) throw stale();
            Long cost=db.queryForObject("""
                    select sum(a.charged) from quota_request r join quota_attempt a on a.request_id=r.id
                    where r.id=? and r.account_id=? and r.idem_key=? and r.trial_model=? and r.model_version=r.trial_model and r.trial_valid and r.status='USED'
                    and exists(select from quota_attempt ok where ok.request_id=r.id and ok.outcome='USED')
                    and r.price_version=? and r.policy_version=? and r.scope_epoch=?
                    """,Long.class,id,account,q.key,q.model,q.price,Long.valueOf(q.policy),Long.valueOf(q.epoch));
            if(cost==null || cost>q.maxMicros) throw stale();
            db.update("insert into model_verified(model_version,price_version,request_id,component_count) values(?,?,?,?) on conflict do nothing",
                    q.model,q.price,id,count);
            if(scope!=null) {
                boolean activated=official.activateVerified(account,q,scope);
                ready(session);
                if(!activated) return null;
            }
            return cost;
        });
        // Commit verification only on a budget race. Restore budget and use
        // manual routing/access for this version instead of paying to retest.
        if(recorded==null) throw new ResponseStatusException(CONFLICT,"VERIFIED_NOT_ACTIVATED");
        return recorded;
    }
}
