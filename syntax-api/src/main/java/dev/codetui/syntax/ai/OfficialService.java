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
    private final ManagedProfiles profiles;
    private final Provider injected;
    private final boolean fixture,local;
    private final String operator;
    private final String coreFloor=new TemplateCatalog().coreFloor();

    static TaskRules rules() {
        var limits=new EnumMap<Job.Task,TaskRules.Limit>(Job.Task.class);
        long cap=(MAX_INPUT*INPUT+MAX_OUTPUT*OUTPUT)/1_000_000;
        for(var task:Job.Task.values()) limits.put(task,new TaskRules.Limit(MAX_INPUT,MAX_OUTPUT,cap));
        return new TaskRules(VERSION,MAX_INPUT+MAX_OUTPUT,0,45000,limits);
    }

    OfficialService(Environment env,JdbcTemplate db,PlatformTransactionManager manager,Admission admission,
                    Ledger ledger,Optional<Provider> injected,ManagedProfiles profiles) {
        this.db=db;
        this.profiles=profiles;
        operator=IdentityService.localGithub(env);
        local=Arrays.equals(env.getActiveProfiles(),new String[]{"local"});
        tx=new TransactionTemplate(manager);
        this.admission=admission;
        this.ledger=ledger;
        this.injected=injected.orElse(null);
        fixture=this.injected!=null && !(this.injected instanceof CompatibleProvider p && p.isFlash());
    }
    public boolean digestReady() { return ledger.digestReady(); }
    private long floor(int model) {
        var s=model==0?ManagedProfiles.LEGACY:profiles.published(model).settings();
        return s.price(0).micros(CompatibleProvider.minimumInput(Job.Task.CORE,coreFloor,s),s.maxOutput(),0);
    }
    public long floorMicros() {
        int model=routes().selected(Job.Task.CORE);
        if(model==0) model=candidate();
        return floor(verified(model)?model:0);
    }
    public long floorPoints() { return Math.ceilDiv(floorMicros(),POINT); }
    public int candidate() {
        // The original paused, single-DeepSeek form offers its latest rotation for testing.
        return db.queryForObject("""
                select coalesce((select model_version from quota_active where not paused
                    or exists(select from model_latest where settings is not null and state='ENABLED')),
                    (select max(version) from model_latest where state='ENABLED'),0)
                """,Integer.class);
    }
    public boolean initialized() { return reviewedVersion()!=0; }
    private long reviewedVersion() {
        long v=db.queryForObject("""
                select coalesce(max(version),0) from quota_active join quota_policy using(version)
                where input_rate=? and output_rate=? and hidden_rate=?
                and output_max=? and hidden_max=0 and micros_per_point=?
                """,Long.class,INPUT,OUTPUT,OUTPUT,MAX_OUTPUT,POINT);
        return v==VERSION || local && v>LOCAL_BASE && v<LOCAL_BASE+1_000_000 ? v : 0;
    }
    boolean lockOperator(UUID account) { return authorized(account,operator); }
    private boolean authorized(UUID account,String github) {
        return local && !operator.isEmpty() && operator.equals(github) && IdentityService.lockGithub(db,account,github);
    }
    public boolean save(long expected,long site,long points,long chat,String limits,UUID account,String github) {
        if(site<=0 || points<=0 || chat<=0 || chat>points || !Admission.valid(limits)) throw new IllegalArgumentException();
        return tx.execute(s->{
            db.execute("lock table quota_active in share row exclusive mode");
            if(!authorized(account,github) || candidate()==0) return false;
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
        return tried(account,routes().withModel(model));
    }
    private boolean tried(UUID account,Routes r) {
        return db.queryForObject("""
                select exists(select from admin_audit where action='TRIAL' and target=? and operator=? and model_version=?
                    and (routes=?::jsonb or (routes is null and ?)))
                """,Boolean.class,account,"github:"+operator,r.model,Job.JSON.writeValueAsString(r),r.equals(new Routes(r.model,0,0,0,0)));
    }
    public boolean verified(int model) { return model>0 && profiles.usable(model,false); }

    public record Routes(int model,int core,int detail,int chat,int correction) {
        Routes withModel(int next) { return new Routes(next,core,detail,chat,correction); }
        int selected(Job.Task task) {
            int override=switch(task) {
                case CORE -> core;
                case DETAIL,SENTENCE_DETAILS -> detail;
                case CORRECTION -> correction;
                case CHAT -> chat;
                case REPAIR -> throw new IllegalArgumentException();
            };
            return override==0?model:override;
        }
        List<Integer> slots() { return List.of(model,core,detail,chat,correction); }
    }
    private static Routes read(java.sql.ResultSet r) throws java.sql.SQLException {
        return new Routes(r.getInt("model_version"),r.getInt("core_model"),r.getInt("detail_model"),r.getInt("chat_model"),r.getInt("correction_model"));
    }
    private Routes routes() {
        return db.query("select * from quota_active",rs->rs.next()?read(rs):new Routes(0,0,0,0,0));
    }
    public Object routing() {
        return tx.execute(s->{
            var rows=db.queryForList("select version,scope_epoch from quota_active for share");
            var r=routes();
            return Map.of("version",rows.isEmpty()?"0":rows.getFirst().get("version").toString(),
                    "epoch",rows.isEmpty()?"0":rows.getFirst().get("scope_epoch").toString(),"routes",r,
                    "selected",r.slots().stream().filter(v->v>0).distinct().map(profiles::published).toList());
        });
    }
    private boolean valid(Routes old,Routes next) {
        if(next.model<=0) return false;
        for(int i=0;i<5;i++) {
            int version=next.slots().get(i);
            if(version!=0 && !profiles.usable(version,version!=old.slots().get(i))) return false;
        }
        return true;
    }
    public boolean route(Routes next,long expected,long epoch,UUID account,String github) {
        if(!digestReady()) return false;
        return tx.execute(s->{
            db.execute("lock table quota_active in share row exclusive mode");
            if(expected==0 || reviewedVersion()!=expected || !authorized(account,github)) return false;
            var row=db.queryForMap("select * from quota_active for update");
            if((long)row.get("scope_epoch")!=epoch || (boolean)row.get("emergency")) return false;
            db.execute("lock table model_draft in share mode");
            if(!valid(routes(),next)) return false;
            if(!(boolean)row.get("paused")) {
                if(row.get("trial_account")==null) {
                    if(!tried(account,next)) return false;
                } else if(!account.equals(row.get("trial_account")) || !github.equals(row.get("trial_github"))) return false;
            }
            db.update("""
                    update quota_active set model_version=?,core_model=nullif(?,0),detail_model=nullif(?,0),
                        chat_model=nullif(?,0),correction_model=nullif(?,0)
                    """,next.model,next.core,next.detail,next.chat,next.correction);
            db.update("insert into admin_audit(operator,action,target,version,model_version,routes) values (?,'ROUTE',?,?,?,?::jsonb)",
                    "github:"+github,account,expected,next.model,Job.JSON.writeValueAsString(next));
            return true;
        });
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
                        || !valid(routes(),routes().withModel(model)) || !admission.configured()) return false;
                if(!trial && !tried(account,model)) return false;
                long minimum=floor(routes().withModel(model).selected(Job.Task.CORE));
                if(db.update("""
                        update quota_active a set paused=false,preload_paused=false,trial_account=?,trial_github=?,model_version=?
                        from quota_policy p where p.version=a.version and not a.emergency and p.account_limit>=? and p.site_limit>?
                        and p.site_limit> ? + coalesce((select used::numeric+reserved from quota_bucket where kind='SITE'
                            and day=(clock_timestamp() at time zone 'UTC')::date and owner='00000000-0000-0000-0000-000000000000'),0)
                        """,trial?account:null,trial?github:null,model,Math.ceilDiv(minimum,POINT),minimum,minimum)!=1) return false;
            }
            db.update("insert into admin_audit(operator,action,target,version,model_version,routes) values (?,?,?,?,?,?::jsonb)",
                    "github:"+github,stop?"ALL":action.name(),account,version,stop?null:model,Job.JSON.writeValueAsString(routes()));
            return true;
        });
    }
    private record Active(long version,long epoch,Routes routes) {}
    private Active active() {
        if(!local || !digestReady()) return null;
        long version=reviewedVersion();
        if(version==0) return null;
        return db.query("""
                select a.* from quota_active a join quota_limits using(version)
                where version=? and model_version is not null
                """,rs->rs.next()?new Active(version,rs.getLong("scope_epoch"),read(rs)):null,version);
    }
    record Upstream(Provider provider,CompatibleProvider owned,ManagedProfiles.Profile profile) implements AutoCloseable {
        public void close() { if(owned!=null) owned.close(); }
    }
    Upstream upstream(Job job) {
        if(fixture) return new Upstream(injected,null,null);
        var a=active();
        if(a==null) throw new ResponseStatusException(SERVICE_UNAVAILABLE,"AI_PAUSED");
        var route=job.task()==Job.Task.REPAIR ?
                (job.payload() instanceof Job.CorrectionRepair?Job.Task.CORRECTION:Job.Task.CORE):job.task();
        int model=a.routes.selected(route);
        if(!verified(model)) throw new ResponseStatusException(SERVICE_UNAVAILABLE,"AI_PAUSED");
        var profile=profiles.published(model);
        var owned=injected==null || profile.priceVersion()!=VERSION ? profiles.serving(model) : null;
        Provider source=owned==null ? injected : owned;
        return new Upstream((task,prompt)->{
            var plan=source.prepare(task,prompt);
            var b=plan.bounds();
            if(b.version()!=profile.priceVersion()) throw new ResponseStatusException(SERVICE_UNAVAILABLE,"AI_PAUSED");
            return new Provider.Plan(b.bind(a.version,a.epoch,model),plan.attempt());
        },owned,profile);
    }
    public Ledger.Quota quota(Principal actor) { return summary(actor.accountId(),actor.deviceId()).quota(); }
    public Ledger.Summary summary(UUID account) { return summary(account,null); }
    private Ledger.Summary summary(UUID account,UUID device) {
        var a=fixture ? null : active();
        boolean configured=(fixture || a!=null && valid(a.routes,a.routes)) && admission.configured() && digestReady();
        return ledger.summary(account,device,configured,configured && admission.reachable(),a==null?0:a.version,a==null?0:a.epoch,
                !configured || fixture?0:floor(a.routes.selected(Job.Task.CORE)));
    }
}
