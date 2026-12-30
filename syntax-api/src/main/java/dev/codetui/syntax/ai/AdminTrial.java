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
    public record Quote(UUID key,int id,int model,long price,String policy,String epoch,long maxMicros) {}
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
    public Quote check() {
        int model=drafts.metadata().version();
        if(model==0) throw stale();
        return check(1,model);
    }
    public Quote check(int id,int model) {
        var profile=profiles.enabled(id,model);
        if(!official.initialized() || !official.digestReady() || !admission.reachable()) throw stale();
        try(var ignored=profiles.pinned(id,model)) { /* verify key readability without network */ }
        long maximum=profiles.price(model).micros(MAX_INPUT,profile.settings().maxOutput(),0);
        var quote=db.query("select version,scope_epoch from quota_active join quota_limits using(version) where paused and not emergency",
                rs->rs.next()?new Quote(UUID.randomUUID(),id,model,profile.priceVersion(),rs.getString(1),rs.getString(2),
                        maximum*(profile.settings().stream()?2:1)):null);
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
        if(!slot.tryAcquire()) throw new ResponseStatusException(CONFLICT,"BUSY");
        try {
            long started=System.nanoTime();
            if(text.length()>800 || text.isBlank()) throw new IllegalArgumentException();
            var current=check(q.id,q.model);
            if(q.model!=current.model || q.price!=current.price || q.maxMicros!=current.maxMicros || !q.policy.equals(current.policy)
                    || !q.epoch.equals(current.epoch)) throw stale();
            String body=Job.JSON.readTree(worker(text,null)).get("job").toString();
            var job=Job.parse(Job.Client.ADMIN,"core",body);
            var profile=profiles.enabled(q.id,q.model);
            try(var lease=admission.acquire(account,job,ip,profile); var provider=profiles.pinned(q.id,q.model)) {
                var plan=provider.prepare(job.task(),new TemplateCatalog().render(job));
                var b=plan.bounds();
                if(b.version()!=q.price || b.maxMicros()>q.maxMicros/(profile.settings().stream()?2:1)) throw stale();
                var bounds=b.bind(Long.parseLong(q.policy),Long.parseLong(q.epoch),q.model);
                ready(session);
                UUID id=ledger.trial(account,q.model,q.key,job,bounds);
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
                if(outcome.kind()!=Settlement.Kind.USED || outcome.usage()==null) throw new ResponseStatusException(BAD_GATEWAY,"UPSTREAM");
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
                long cost=recordEvidence(q,id,account,count);
                return Map.of("result",result,"usage",outcome.usage(),"micros",cost,"ms",(System.nanoTime()-started)/1000000,"key",q.key);
            }
        } finally { slot.release(); }
    }
    private UUID claim(UUID id,BooleanSupplier session,boolean fallback) {
        try { ready(session); }
        catch(RuntimeException expired) { settlement.abandon(id); throw expired; }
        return fallback ? ledger.claimFallback(id) : ledger.claim(id);
    }
    private long recordEvidence(Quote q,UUID id,UUID account,int count) {
        return tx.execute(s->{
            if(db.queryForList("select version from quota_active where version=? and scope_epoch=? and paused and not emergency for share",
                    Long.valueOf(q.policy),Long.valueOf(q.epoch)).isEmpty()) throw stale();
            if(!official.lockOperator(account)) throw stale();
            db.execute("lock table model_draft in share mode");
            if(profiles.enabled(q.id,q.model).priceVersion()!=q.price) throw stale();
            Long cost=db.queryForObject("""
                    select sum(a.charged) from quota_request r join quota_attempt a on a.request_id=r.id
                    where r.id=? and r.account_id=? and r.idem_key=? and r.trial_model=? and r.model_version=r.trial_model and r.trial_valid and r.status='USED'
                    and exists(select from quota_attempt ok where ok.request_id=r.id and ok.outcome='USED')
                    """,Long.class,id,account,q.key,q.model);
            if(cost==null || cost>q.maxMicros) throw stale();
            db.update("insert into model_verified(model_version,price_version,request_id,component_count) values(?,?,?,?) on conflict do nothing",
                    q.model,q.price,id,count);
            return cost;
        });
    }
}
