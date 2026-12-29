package dev.codetui.syntax.ai;

import dev.codetui.syntax.quota.*;
import dev.codetui.syntax.security.DeviceSessionService.Principal;
import org.springframework.core.env.Environment;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;
import org.springframework.web.server.ResponseStatusException;
import java.util.*;
import static org.springframework.http.HttpStatus.SERVICE_UNAVAILABLE;

/** No startup writes or probes. Only the authenticated operator may initialize the immutable policy. */
@Service
public final class OfficialService implements AutoCloseable {
    static final String MODEL="deepseek-flash";
    private static final long VERSION=20261229, INPUT=2_000_000, OUTPUT=8_000_000, POINT=1000;
    private static final int MAX_OUTPUT=8192, MAX_INPUT=131072;
    private final JdbcTemplate db;
    private final TransactionTemplate tx;
    private final Admission admission;
    private final Ledger ledger;
    private final Provider provider;
    private final CompatibleProvider owned;
    private final boolean fixture;
    private final List<String> missing;
    private final int minimumInput;
    private final boolean local;
    private final String localOperator;
    private static final long LOCAL_BASE=VERSION*1_000_000L;

    static TaskRules rules() {
        var limits=new EnumMap<Job.Task,TaskRules.Limit>(Job.Task.class);
        long cap=(MAX_INPUT*INPUT+MAX_OUTPUT*OUTPUT)/1_000_000;
        for(var task:Job.Task.values()) limits.put(task,new TaskRules.Limit(MAX_INPUT,MAX_OUTPUT,cap));
        return new TaskRules(VERSION,MAX_INPUT+MAX_OUTPUT,0,45000,limits);
    }

    OfficialService(Environment env,JdbcTemplate db,PlatformTransactionManager manager,Admission admission,
                    Ledger ledger,Optional<Provider> injected) {
        this.db=db;
        localOperator=dev.codetui.syntax.identity.IdentityService.localGithub(env);
        local=Arrays.equals(env.getActiveProfiles(),new String[]{"local"});
        tx=new TransactionTemplate(manager);
        this.admission=admission;
        this.ledger=ledger;
        fixture=injected.isPresent() && !(injected.get() instanceof CompatibleProvider p && p.isFlash());
        var absent=new ArrayList<String>();
        if(!"true".equals(env.getProperty("official.enabled"))) absent.add("official.enabled");
        if(!MODEL.equals(env.getProperty("official.model"))) absent.add("official.model");
        if(!"peak-2-8".equals(env.getProperty("official.pricing"))) absent.add("official.pricing");
        if(!ledger.digestReady()) absent.add("quota.digest-key");
        if(!admission.configured()) absent.add("quota.limits");
        String key=absent.isEmpty()?env.getProperty("official.api-key",""):"";
        if(absent.isEmpty() ? !key.matches("[A-Za-z0-9._-]{1,512}") : !env.containsProperty("official.api-key"))
            absent.add("official.api-key");
        missing=List.copyOf(absent);
        owned=injected.isEmpty() && missing.isEmpty()?CompatibleProvider.flash(key):null;
        provider=injected.orElse(owned);
        if(provider!=null && !fixture) {
            String empty=new TemplateCatalog().coreFloor();
            minimumInput=empty.getBytes(java.nio.charset.StandardCharsets.UTF_8).length
                    +provider.prepare(Job.Task.CORE,empty).bounds().envelopeBytes();
        } else minimumInput=0;
    }
    @Override public void close() { if(owned!=null) owned.close(); }
    public List<String> missingSettings() { return missing; }

    // Version alone is not enough: an existing installation may use the same number for other prices.
    public boolean initialized() {
        return reviewedVersion()!=0;
    }

    private long reviewedVersion() {
        long v=db.queryForObject("""
                select coalesce(max(version),0) from quota_active join quota_policy using(version)
                where input_rate=? and output_rate=? and hidden_rate=?
                and output_max=? and hidden_max=0 and micros_per_point=?
                """,Long.class,INPUT,OUTPUT,OUTPUT,MAX_OUTPUT,POINT);
        return v==VERSION || local && v>LOCAL_BASE && v<LOCAL_BASE+1_000_000 ? v : 0;
    }

    public enum Access { ALL, TRIAL, OPEN }

    public boolean switchAccess(Access action,long expected,long epoch,UUID account,String github) {
        boolean stop=action==Access.ALL, trial=action==Access.TRIAL;
        if(!local || fixture || !github.equals(localOperator) || github.isEmpty()) return false;
        if(!stop && (!missing.isEmpty() || !admission.reachable())) return false;
        return tx.execute(s->{
            var rows=db.queryForList("select version,paused,scope_epoch from quota_active for update");
            if(rows.isEmpty() || !initialized()) return false;
            var row=rows.getFirst();
            long version=(long)row.get("version");
            if(!stop && (!(boolean)row.get("paused") || version!=expected || (long)row.get("scope_epoch")!=epoch)) return false;
            if(!dev.codetui.syntax.identity.IdentityService.lockGithub(db,account,github)) return false;
            if(stop) db.update("update quota_active set paused=true,preload_paused=true");
            else db.update("update quota_active set paused=false,preload_paused=false,trial_account=?,trial_github=?",
                    trial?account:null,trial?github:null);
            db.update("insert into admin_audit(operator,action,target,version) values (?,?,?,?)",
                    "github:"+github,action.name(),account,version);
            return true;
        });
    }

    public boolean changeBudget(long expected,long site,long points,long chat,String operator) {
        if(!local || fixture || !missing.isEmpty() || !admission.reachable()) throw unavailable();
        if(expected<=0 || site<=0 || points<=0 || chat<=0 || chat>points || operator==null || operator.isBlank())
            throw new IllegalArgumentException();
        return tx.execute(s->{
            db.execute("lock table quota_active in share row exclusive mode");
            long next=expected==VERSION ? LOCAL_BASE+1 : expected+1;
            if(reviewedVersion()!=expected || next>=LOCAL_BASE+1_000_000) return false;
            if(db.update("""
                    insert into quota_policy select ?,?,?,?,input_rate,output_rate,hidden_rate,output_max,hidden_max,micros_per_point
                    from quota_policy where version=? on conflict do nothing
                    """,next,site,points,chat,expected)!=1) return false;
            db.update("update quota_active set version=?",next);
            db.update("insert into admin_audit(operator,action,previous_version,version) values (?,'POLICY',?,?)",operator,expected,next);
            return true;
        });
    }

    public boolean initialize(long siteMicros,long accountPoints,long chatPoints,String operator) {
        if(siteMicros<=0 || accountPoints<=0 || chatPoints<=0 || chatPoints>accountPoints
                || operator==null || operator.isBlank()) throw new IllegalArgumentException();
        if(fixture || !missing.isEmpty() || !admission.reachable()) throw unavailable();
        return tx.execute(s->{
            db.execute("lock table quota_active in share row exclusive mode");
            if(db.queryForObject("select exists(select from quota_active)",Boolean.class)) return false;
            if(db.update("""
                    insert into quota_policy(version,site_limit,account_limit,chat_limit,input_rate,output_rate,
                        hidden_rate,output_max,hidden_max,micros_per_point) values (?,?,?,?,?,?,?,?,0,?) on conflict do nothing
                    """,VERSION,siteMicros,accountPoints,chatPoints,INPUT,OUTPUT,OUTPUT,MAX_OUTPUT,POINT)!=1) return false;
            db.update("insert into quota_active(version,paused) values (?,true)",VERSION);
            db.update("insert into admin_audit(operator,action,previous_version,version) values (?,'POLICY',0,?)",operator,VERSION);
            return true;
        });
    }

    private static ResponseStatusException unavailable() { return new ResponseStatusException(SERVICE_UNAVAILABLE,"AI_PAUSED"); }
    Provider upstream() {
        if(fixture) return provider;
        long version=reviewedVersion();
        if(!missing.isEmpty() || version==0) throw unavailable();
        if(version==VERSION) return provider;
        // Pin the reviewed snapshot; an intervening switch still fails Ledger.reserve/claim.
        return (task,prompt)->{
            var plan=provider.prepare(task,prompt);
            var b=plan.bounds();
            if(b.version()!=VERSION) throw unavailable();
            return new Provider.Plan(new Ledger.Bounds(version,b.envelopeBytes(),b.output(),b.hidden(),b.maxMicros()),plan.attempt());
        };
    }
    public Ledger.Quota quota(Principal actor) { return summary(actor.accountId()).quota(); }
    public Ledger.Summary summary(UUID account) {
        long version=fixture ? 0 : reviewedVersion();
        boolean configured=(fixture || missing.isEmpty() && version!=0) && admission.configured() && ledger.digestReady();
        return ledger.summary(account,configured,configured && admission.reachable(),version,minimumInput);
    }
}
