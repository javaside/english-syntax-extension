package dev.codetui.syntax.ai;

import dev.codetui.syntax.identity.IdentityService;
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

@Service
public final class OfficialService {
    static final String MODEL="deepseek-flash";
    static final long VERSION=20261229, INPUT=2_000_000, OUTPUT=8_000_000, POINT=1000;
    static final int MAX_OUTPUT=8192, MAX_INPUT=131072;
    private static final long LOCAL_BASE=VERSION*1_000_000L;
    private final JdbcTemplate db;
    private final TransactionTemplate tx;
    private final Admission admission;
    private final Ledger ledger;
    private final ModelDrafts drafts;
    private final Provider injected;
    private final boolean fixture,local;
    private final String operator;
    private final int minimumInput=CompatibleProvider.minimumInput(Job.Task.CORE,new TemplateCatalog().coreFloor());

    static TaskRules rules() {
        var limits=new EnumMap<Job.Task,TaskRules.Limit>(Job.Task.class);
        long cap=(MAX_INPUT*INPUT+MAX_OUTPUT*OUTPUT)/1_000_000;
        for(var task:Job.Task.values()) limits.put(task,new TaskRules.Limit(MAX_INPUT,MAX_OUTPUT,cap));
        return new TaskRules(VERSION,MAX_INPUT+MAX_OUTPUT,0,45000,limits);
    }

    OfficialService(Environment env,JdbcTemplate db,PlatformTransactionManager manager,Admission admission,
                    Ledger ledger,Optional<Provider> injected,ModelDrafts drafts) {
        this.db=db;
        this.drafts=drafts;
        operator=IdentityService.localGithub(env);
        local=Arrays.equals(env.getActiveProfiles(),new String[]{"local"});
        tx=new TransactionTemplate(manager);
        this.admission=admission;
        this.ledger=ledger;
        this.injected=injected.orElse(null);
        fixture=this.injected!=null && !(this.injected instanceof CompatibleProvider p && p.isFlash());
    }
    public boolean digestReady() { return ledger.digestReady(); }
    public long floorMicros() { return (minimumInput*INPUT+MAX_OUTPUT*OUTPUT)/1_000_000; }
    public long floorPoints() { return Math.ceilDiv(floorMicros(),POINT); }
    public boolean initialized() { return reviewedVersion()!=0; }
    private long reviewedVersion() {
        long v=db.queryForObject("""
                select coalesce(max(version),0) from quota_active join quota_policy using(version)
                where input_rate=? and output_rate=? and hidden_rate=?
                and output_max=? and hidden_max=0 and micros_per_point=?
                """,Long.class,INPUT,OUTPUT,OUTPUT,MAX_OUTPUT,POINT);
        return v==VERSION || local && v>LOCAL_BASE && v<LOCAL_BASE+1_000_000 ? v : 0;
    }
    private boolean authorized(UUID account,String github) {
        return local && !operator.isEmpty() && operator.equals(github) && IdentityService.lockGithub(db,account,github);
    }
    public boolean save(long expected,long site,long points,long chat,String limits,UUID account,String github) {
        if(site<=0 || points<=0 || chat<=0 || chat>points || !Admission.valid(limits)) throw new IllegalArgumentException();
        return tx.execute(s->{
            db.execute("lock table quota_active in share row exclusive mode");
            if(!authorized(account,github) || drafts.metadata().version()==0) return false;
            return publish(expected,site,points,chat,limits,"github:"+github);
        });
    }
    private boolean publish(long expected,long site,long points,long chat,String limits,String actor) {
        if(expected==0 ? db.queryForObject("select exists(select from quota_active)",Boolean.class) : reviewedVersion()!=expected) return false;
        long next=expected==0 ? VERSION : expected==VERSION ? LOCAL_BASE+1 : expected+1;
        if(next>=LOCAL_BASE+1_000_000) return false;
        if(db.update("""
                insert into quota_policy(version,site_limit,account_limit,chat_limit,input_rate,output_rate,
                    hidden_rate,output_max,hidden_max,micros_per_point) values (?,?,?,?,?,?,?,?,0,?) on conflict do nothing
                """,next,site,points,chat,INPUT,OUTPUT,OUTPUT,MAX_OUTPUT,POINT)!=1) return false;
        db.update("insert into quota_limits values (?,?)",next,limits);
        if(expected==0) db.update("insert into quota_active(version,paused) values (?,true)",next);
        else db.update("update quota_active set version=?",next);
        db.update("insert into admin_audit(operator,action,previous_version,version) values (?,'POLICY',?,?)",actor,expected,next);
        return true;
    }
    public boolean tried(UUID account,int model) {
        return db.queryForObject("select exists(select from admin_audit where action='TRIAL' and target=? and operator=? and model_version=?)",
                Boolean.class,account,"github:"+operator,model);
    }
    public boolean verified(int model) {
        return model>0 && db.queryForObject("select exists(select from model_verified where model_version=? and price_version=?)",
                Boolean.class,model,VERSION) && drafts.readable(model,VERSION);
    }
    public boolean emergency(boolean halt,long epoch,UUID account,String github) {
        return tx.execute(s->{
            var rows=db.queryForList("select version,scope_epoch,emergency from quota_active for update");
            if(rows.isEmpty() || !authorized(account,github)) return false;
            var row=rows.getFirst();
            if(!halt && (!(boolean)row.get("emergency") || epoch!=(long)row.get("scope_epoch"))) return false;
            db.update("update quota_active set paused=true,preload_paused=true,emergency=?",halt);
            db.update("insert into admin_audit(operator,action,target,version) values(?,?,?,?)",
                    "github:"+github,halt?"EMERGENCY":"RESET",account,row.get("version"));
            return true;
        });
    }
    public enum Access { PAUSED, TRIAL, OPEN }
    public boolean switchAccess(Access action,long expected,long epoch,int model,UUID account,String github) {
        boolean stop=action==Access.PAUSED, trial=action==Access.TRIAL;
        if(!stop && (!digestReady() || !admission.reachable())) return false;
        return tx.execute(s->{
            db.execute("lock table quota_active in share row exclusive mode");
            var rows=db.queryForList("select version,paused,scope_epoch from quota_active for update");
            if(!authorized(account,github)) return false;
            if(rows.isEmpty()) return stop;
            var row=rows.getFirst();
            long version=(long)row.get("version");
            if(stop) db.update("update quota_active set paused=true,preload_paused=true");
            else {
                db.execute("lock table model_draft in share mode");
                if(!(boolean)row.get("paused") || version!=expected || (long)row.get("scope_epoch")!=epoch || !initialized()
                        || drafts.metadata().version()!=model || !verified(model) || !admission.configured()) return false;
                if(!trial && !tried(account,model)) return false;
                if(db.update("""
                        update quota_active a set paused=false,preload_paused=false,trial_account=?,trial_github=?,model_version=?
                        from quota_policy p where p.version=a.version and not a.emergency and p.account_limit>=? and p.site_limit>?
                        and p.site_limit> ? + coalesce((select used::numeric+reserved from quota_bucket where kind='SITE'
                            and day=(clock_timestamp() at time zone 'UTC')::date and owner='00000000-0000-0000-0000-000000000000'),0)
                        """,trial?account:null,trial?github:null,model,floorPoints(),floorMicros(),floorMicros())!=1) return false;
            }
            db.update("insert into admin_audit(operator,action,target,version,model_version) values (?,?,?,?,?)",
                    "github:"+github,stop?"ALL":action.name(),account,version,stop?null:model);
            return true;
        });
    }
    private record Active(long version,long epoch,int model) {}
    private Active active() {
        if(!local || !digestReady()) return null;
        long version=reviewedVersion();
        if(version==0) return null;
        return db.query("""
                select scope_epoch,model_version from quota_active join quota_limits using(version)
                join model_verified using(model_version) where version=? and price_version=?
                """,rs->rs.next()?new Active(version,rs.getLong(1),rs.getInt(2)):null,version,VERSION);
    }
    record Upstream(Provider provider,CompatibleProvider owned) implements AutoCloseable {
        public void close() { if(owned!=null) owned.close(); }
    }
    Upstream upstream() {
        if(fixture) return new Upstream(injected,null);
        var a=active();
        if(a==null || !drafts.readable(a.model,VERSION)) throw new ResponseStatusException(SERVICE_UNAVAILABLE,"AI_PAUSED");
        var owned=injected==null ? drafts.pinned(a.model,VERSION) : null;
        Provider source=owned==null ? injected : owned;
        return new Upstream((task,prompt)->{
            var plan=source.prepare(task,prompt);
            var b=plan.bounds();
            if(b.version()!=VERSION) throw new ResponseStatusException(SERVICE_UNAVAILABLE,"AI_PAUSED");
            return new Provider.Plan(new Ledger.Bounds(a.version,b.envelopeBytes(),b.output(),b.hidden(),b.maxMicros(),a.epoch),plan.attempt());
        },owned);
    }
    public Ledger.Quota quota(Principal actor) { return summary(actor.accountId()).quota(); }
    public Ledger.Summary summary(UUID account) {
        var a=fixture ? null : active();
        boolean configured=(fixture || a!=null && drafts.readable(a.model,VERSION)) && admission.configured() && digestReady();
        return ledger.summary(account,configured,configured && admission.reachable(),a==null?0:a.version,fixture?0:minimumInput);
    }
}
