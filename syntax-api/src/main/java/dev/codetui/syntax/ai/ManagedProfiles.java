package dev.codetui.syntax.ai;

import java.io.IOException;
import java.math.*;
import java.security.*;
import java.util.*;
import javax.crypto.Cipher;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;
import org.springframework.web.server.ResponseStatusException;
import tools.jackson.databind.JsonNode;
import static dev.codetui.syntax.ai.Job.JSON;
import static java.nio.charset.StandardCharsets.UTF_8;
import static org.springframework.http.HttpStatus.*;

/** Append only. A version identifies settings, destination and price as well as credentials. */
@Service
public final class ManagedProfiles {
    private final org.springframework.transaction.support.TransactionTemplate tx;
    static final String MODEL_ID="[A-Za-z0-9][A-Za-z0-9._:/-]{0,159}";
    private static final Set<String> HEADERS=Set.of("openai-organization","openai-project","x-tenant","x-tenant-id",
            "x-project-id","x-organization-id","x-title","x-client-id","x-region");
    private final JdbcTemplate db;
    private final ModelDrafts drafts;
    private final PublicHttps net;
    private final SecureRandom random=new SecureRandom();
    ManagedProfiles(JdbcTemplate db,ModelDrafts drafts,Optional<PublicHttps> transport,
                    org.springframework.transaction.support.TransactionTemplate tx) {
        this.tx=tx;
        this.db=db;
        this.drafts=drafts;
        net=transport.orElseGet(PublicHttps::new);
    }
    public record Price(long version,long inputRate,long cacheRate,long outputRate) {
        private static long charge(long units,long rate) { return Math.ceilDiv(Math.multiplyExact(units,rate),1000000L); }
        public long micros(long input,long output,long cached) {
            check(input>=0 && output>=0 && cached>=0 && cached<=input);
            long weighted=Math.addExact(Math.multiplyExact(input-cached,inputRate),Math.multiplyExact(cached,cacheRate));
            return Math.addExact(Math.ceilDiv(weighted,1000000L),charge(output,outputRate));
        }
    }
    public record Settings(String name,String provider,String model,String baseUrl,int timeoutMs,boolean stream,
                           String thinking,int maxOutput,int concurrency,String currency,String exchangeRate,
                           String inputPrice,String cachePrice,String outputPrice) {
        public Price price(long version) {
            var fx=decimal(exchangeRate);
            check(fx.signum()>0 && fx.compareTo(BigDecimal.valueOf(100))<=0 &&
                    (currency.equals("USD") || currency.equals("CNY") && fx.compareTo(BigDecimal.ONE)==0));
            var in=decimal(inputPrice);
            var cached=decimal(cachePrice);
            var out=decimal(outputPrice);
            check(in.signum()>0 && out.signum()>0 && cached.compareTo(in)<=0);
            return new Price(version,rate(in,fx),rate(cached,fx),rate(out,fx));
        }
        private static BigDecimal decimal(String value) {
            check(value.matches("(0|[1-9][0-9]{0,4})([.][0-9]{1,6})?"));
            return new BigDecimal(value);
        }
        private static long rate(BigDecimal price,BigDecimal fx) {
            return price.multiply(fx).movePointRight(6).setScale(0,RoundingMode.CEILING).longValueExact();
        }
    }
    static final Settings LEGACY=new Settings("DeepSeek Flash","deepseek",OfficialService.MODEL,"https://api.deepseek.com",
            45000,true,"DEEPSEEK_OFF",8192,1,"CNY","1","2","2","8");
    // Check pre-upgrade routes before exposing their paths. Freeze scope and versions in one snapshot.
    public String consentScope() {
        var versions=new ArrayList<Integer>();
        String scope=db.query("select value,version from supplier_scope left join routed_models on true",rs->{
            String value=null;
            while(rs.next()) {
                value=rs.getString(1);
                if(rs.getInt(2)>0) versions.add(rs.getInt(2));
            }
            return value;
        });
        for(int version:versions) {
            var row=selected(version);
            if(row.settings==null) continue;
            var auth=open(row);
            for(var pair:JSON.readTree(scope)) {
                if(!auth.safeFor(pair.get(1).asString()) || auth.contains(pair.get(0).asString())) throw unavailable();
            }
        }
        return scope;
    }
    public static String publicBase(String value) {
        try { return PublicHttps.base(value); }
        catch(IllegalArgumentException invalid) { throw unavailable(); }
    }
    private static final int MIN_SECRET=16;
    record Credentials(String apiKey,Map<String,String> headers) {
        boolean safeFor(String url) {
            return apiKey.length()>=MIN_SECRET && headers.values().stream().allMatch(v->v.length()>=MIN_SECRET)
                    && !contains(url);
        }
        @Override public String toString() { return "[redacted]"; }
        boolean contains(String text) { return text.contains(apiKey) || headers.values().stream().anyMatch(text::contains); }
    }
    public record Profile(int id,int version,long priceVersion,String state,Settings settings,boolean verified,int headerCount) {}
    private record Row(int id,int version,long price,String state,String settings,byte[] nonce,byte[] ciphertext,boolean verified) {
        byte[] aad() { return ("syntax:model:v2:"+id+":"+version+":"+price+":"+state+":"+settings).getBytes(UTF_8); }
        Settings config() { return settings==null?LEGACY:JSON.readValue(settings,Settings.class); }
        Profile view(int count) { return new Profile(id,version,price,state,config(),verified,count); }
    }
    private List<Row> rows(String where,Object... args) {
        return db.query("select d.*,v.model_version is not null as verified from "+where,(r,i)->new Row(
                r.getInt("profile_id"),r.getInt("version"),r.getLong("price_version"),r.getString("state"),r.getString("settings"),
                r.getBytes("nonce"),r.getBytes("ciphertext"),r.getBoolean("verified")),args);
    }
    private static final String JOIN=" d left join model_verified v on d.version=v.model_version ";
    private static ResponseStatusException conflict() { return new ResponseStatusException(CONFLICT,"VERSION_CONFLICT"); }
    private static ResponseStatusException unavailable() { return new ResponseStatusException(SERVICE_UNAVAILABLE,"MASTER_UNAVAILABLE"); }
    private Row current(int id,int version) {
        var list=rows("model_latest"+JOIN+"where profile_id=? and version=? and state<>'DELETED'",id,version);
        if(list.isEmpty()) throw conflict();
        return list.getFirst();
    }
    private Credentials open(Row row) {
        byte[] clear=null;
        try {
            if(row.settings==null) {
                clear=drafts.open(row.version,row.price);
                if(clear==null) throw unavailable();
                return new Credentials(new String(clear,UTF_8),Map.of());
            }
            clear=drafts.crypt(Cipher.DECRYPT_MODE,row.aad(),row.nonce,row.ciphertext);
            return JSON.readValue(clear,Credentials.class);
        } catch(GeneralSecurityException | tools.jackson.core.JacksonException e) { throw unavailable(); }
        finally { if(clear!=null) Arrays.fill(clear,(byte)0); }
    }
    public Object list(boolean digest) {
        boolean writable=digest && drafts.available();
        var entries=new ArrayList<Profile>();
        for(var row:rows("model_latest"+JOIN+"where state<>'DELETED' order by profile_id")) {
            int count=-1;
            if(writable) try { count=open(row).headers.size(); } catch(ResponseStatusException bad) { writable=false; }
            entries.add(row.view(count));
        }
        return Map.of("profiles",entries,"writable",writable);
    }
    /** Billing lookup includes retired versions. Never use this for admission. */
    public Price price(int version) {
        var row=rows("model_draft"+JOIN+"where version=?",version).stream().findFirst().orElseThrow(ManagedProfiles::conflict);
        return row.config().price(row.price);
    }
    public Profile enabled(int id,int version) {
        var row=current(id,version);
        if(!row.state.equals("ENABLED")) throw conflict();
        return row.view(-1);
    }
    CompatibleProvider pinned(int id,int version) {
        return provider(current(id,version));
    }
    // Only the already-selected version may survive a newer draft. A retired lineage cannot.
    private Row selected(int version) {
        return rows("model_draft"+JOIN+"where d.version=? and d.state='ENABLED' and v.model_version is not null "
                +"and exists(select from model_latest l where l.profile_id=d.profile_id and l.state='ENABLED')",version)
                .stream().findFirst().orElseThrow(ManagedProfiles::conflict);
    }
    Profile published(int version) { return selected(version).view(-1); }
    CompatibleProvider serving(int version) { return provider(selected(version)); }
    boolean usable(int version,boolean latest) {
        try {
            var row=selected(version);
            if(latest) current(row.id,version);
            return open(row).safeFor(row.config().baseUrl) && drafts.available();
        } catch(ResponseStatusException unavailable) { return false; }
    }
    private CompatibleProvider provider(Row row) {
        int version=row.version;
        if(!row.state.equals("ENABLED")) throw conflict();
        if(!drafts.available()) throw unavailable();
        if(row.settings==null) return drafts.pinned(version,row.price);
        var s=row.config();
        var auth=open(row);
        if(!auth.safeFor(s.baseUrl)) throw new ResponseStatusException(CONFLICT,"INVALID_MODEL");
        return new CompatibleProvider(s,s.price(row.price),auth,net);
    }
    private static void check(boolean ok) { if(!ok) throw new IllegalArgumentException(); }
    private static String text(JsonNode n,String key) {
        var value=n.path(key);
        check(value.isString() && !value.asString().isBlank() && value.asString().matches("[^\\p{Cc}]{1,1024}"));
        return value.asString();
    }
    private static int number(JsonNode n,String key,int min,int max) {
        var v=n.path(key);
        check(v.isIntegralNumber() && v.canConvertToInt() && v.asInt()>=min && v.asInt()<=max);
        return v.asInt();
    }
    private static Credentials credentials(JsonNode n,Credentials previous) {
        check(previous!=null || n.has("apiKey"));
        String key=n.has("apiKey")?text(n,"apiKey"):previous.apiKey;
        check(key.matches("[!-~]{1,1024}"));
        if(!n.has("headers")) return new Credentials(key,previous==null?Map.of():previous.headers);
        var values=n.get("headers");
        check(values.isObject() && values.size()<=8);
        var headers=new TreeMap<String,String>(String.CASE_INSENSITIVE_ORDER);
        for(String name:values.propertyNames()) {
            String value=text(values,name);
            check(name.matches("[a-zA-Z-]+") && HEADERS.contains(name.toLowerCase(Locale.ROOT))
                    && value.matches("[ -~]+") && value.equals(value.trim()) && headers.put(name,value)==null);
        }
        return new Credentials(key,Map.copyOf(headers));
    }
    private static Settings settings(JsonNode n,String url) {
        String name=text(n,"name"),provider=text(n,"provider"),model=text(n,"model"),thinking=text(n,"thinking");
        check(name.length()<=80 && provider.length()<=64 && model.matches(MODEL_ID) && n.path("stream").isBoolean()
                && Set.of("DEFAULT","NONE","DEEPSEEK_OFF","LOW","MEDIUM","HIGH").contains(thinking));
        return new Settings(name,provider,model,url,number(n,"timeoutMs",1000,120000),n.get("stream").asBoolean(),thinking,
                number(n,"maxOutput",1,8192),number(n,"concurrency",1,64),text(n,"currency"),text(n,"exchangeRate"),
                text(n,"inputPrice"),text(n,"cachePrice"),text(n,"outputPrice"));
    }
    public Object change(byte[] body,String operator) {
        if(!drafts.available()) throw unavailable();
        JsonNode n;
        try { n=JSON.readTree(body); } catch(tools.jackson.core.JacksonException bad) { throw new IllegalArgumentException(); }
        String action=text(n,"action");
        // Network probes must not occupy a JDBC transaction while waiting on the provider.
        return switch(action) {
            case "models","probe" -> apply(n,action,operator);
            default -> tx.execute(status->apply(n,action,operator));
        };
    }
    private Object apply(JsonNode n,String action,String operator) {
        int id=number(n,"id",0,Integer.MAX_VALUE),version=number(n,"version",0,Integer.MAX_VALUE);
        check((id==0)==(version==0));
        // Read high-water mark BEFORE optimistic check. Any intervening append loses the PK race.
        int next=drafts.nextVersion();
        Row old=id==0?null:current(id,version);
        String state=old==null?"ENABLED":old.state;
        Settings s=old==null?null:old.config();
        Credentials auth=old==null?null:open(old);
        int extra=(n.has("apiKey")?1:0)+(n.has("headers")?1:0);
        switch(action) {
            case "models","probe","save" -> {
                boolean save=action.equals("save");
                check(n.size()==(save?17:4)+extra);
                String url=PublicHttps.base(text(n,"baseUrl"));
                boolean same=s!=null && s.baseUrl.equals(url) && (!save || s.provider.equals(text(n,"provider")));
                if(auth!=null && !same && auth.safeFor(s.baseUrl)) check(!auth.contains(url));
                auth=credentials(n,same?auth:null);
                check(auth.safeFor(url));
                if(!save) {
                    try {
                        var ids=net.models(url,auth,s==null?10000:s.timeoutMs);
                        return action.equals("models")?Map.of("models",ids):Map.of("connected",true);
                    } catch(IOException | RuntimeException failed) { throw new ResponseStatusException(BAD_GATEWAY,"UPSTREAM_UNAVAILABLE"); }
                }
                s=settings(n,url);
                check(!auth.contains(s.provider) && !auth.contains(s.name) && !auth.contains(s.model));
            }
            case "enable","disable","delete" -> {
                check(old!=null && n.size()==3);
                state=switch(action) { case "enable" -> "ENABLED"; case "disable" -> "DISABLED"; default -> "DELETED"; };
                if(state.equals(old.state)) throw conflict();
                // Same lock order as publication; recheck after waiting for any in-flight switch.
                db.execute("lock table quota_active in share row exclusive mode");
                if(db.queryForObject("select exists(select from routed_models where profile_id=?)",Boolean.class,id))
                    throw new ResponseStatusException(CONFLICT,"PROFILE_IN_USE");
            }
            default -> throw new IllegalArgumentException();
        }
        // Reserve profile id 1 for legacy installs, even if a managed profile is created first.
        if(id==0) id=Math.addExact(next,1);
        var price=s.price(4000000000L+next);
        byte[] nonce=new byte[12];
        random.nextBytes(nonce);
        var row=new Row(id,next,price.version,state,JSON.writeValueAsString(s),nonce,null,false);
        byte[] clear=JSON.writeValueAsBytes(auth);
        try {
            byte[] sealed=drafts.crypt(Cipher.ENCRYPT_MODE,row.aad(),nonce,clear);
            if(db.update("""
                    insert into model_draft(version,model,price_version,master_id,nonce,ciphertext,operator,profile_id,settings,state)
                    values (?,?,?,?,?,?,?,?,?,?) on conflict(version) do nothing
                    """,next,s.model,row.price,drafts.masterId(),nonce,sealed,operator,id,row.settings,state)==0) throw conflict();
            return row.view(auth.headers.size());
        } catch(GeneralSecurityException e) { throw unavailable(); }
        finally { Arrays.fill(clear,(byte)0); }
    }
}
