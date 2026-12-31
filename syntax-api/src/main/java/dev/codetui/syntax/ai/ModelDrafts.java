package dev.codetui.syntax.ai;

import java.security.*;
import java.time.Instant;
import java.util.*;
import javax.crypto.*;
import javax.crypto.spec.GCMParameterSpec;
import org.springframework.core.env.Environment;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;
import static dev.codetui.syntax.ai.OfficialService.*;
import static java.nio.charset.StandardCharsets.US_ASCII;

/** One reviewed catalog entry. No selection, dispatch or validation of provider credentials here. */
@Service
public final class ModelDrafts {
    private final JdbcTemplate db;
    private final ModelMaster keys;
    private final SecureRandom random=new SecureRandom();

    interface Transport { CompatibleProvider create(String key); }
    private final Transport transport;
    ModelDrafts(ModelMaster keys,JdbcTemplate db,Optional<Transport> fixture) {
        transport=fixture.orElse(CompatibleProvider::flash);
        this.db=db;
        this.keys=keys;
    }

    public record Metadata(String provider,String model,long priceVersion,long inputRate,long outputRate,
                           int maxInput,int maxOutput,int version,String updatedAt,boolean writable,boolean canInitialize) {
        public Metadata permissions(boolean digest,boolean initialize) {
            return new Metadata(provider,model,priceVersion,inputRate,outputRate,maxInput,maxOutput,version,updatedAt,
                    writable && digest,initialize && !writable && !digest && version==0);
        }
    }
    private Metadata describe(int version,Instant time,boolean writable) {
        return new Metadata("deepseek",MODEL,VERSION,INPUT/1_000_000,OUTPUT/1_000_000,MAX_INPUT,MAX_OUTPUT,
                version,time==null?null:time.toString(),writable,false);
    }
    public Metadata metadata() {
        if(db.queryForObject("select exists(select from model_latest where profile_id=1 and settings is not null)",Boolean.class))
            return describe(0,null,false);
        return db.query("select version,created_at,master_id,price_version from model_latest where settings is null",
                rs->rs.next()?describe(rs.getInt(1),rs.getTimestamp(2).toInstant(),keys.master()!=null &&
                        MessageDigest.isEqual(masterId(),rs.getBytes(3)) && rs.getLong(4)==VERSION):describe(0,null,keys.master()!=null));
    }

    private byte[] crypt(int mode,int version,byte[] nonce,byte[] payload) throws GeneralSecurityException {
        return crypt(mode,("syntax:model:v1:deepseek:"+MODEL+":"+VERSION+":"+version).getBytes(US_ASCII),nonce,payload);
    }
    public boolean available() {
        return keys.master()!=null && db.queryForObject("select not exists(select from model_draft where master_id<>?)",Boolean.class,masterId());
    }
    int nextVersion() { return db.queryForObject("select coalesce(max(version),0)+1 from model_draft",Integer.class); }
    // Caller has compared decrypted credentials and all request settings on the immediate predecessor.
    // Flatten references, preserving the trial timestamp without manufacturing another request.
    void inheritVerification(int previous,int next,long price) {
        int inserted=db.update("""
                insert into model_verified(model_version,price_version,source_version,verified_at)
                select ?,?,coalesce(source_version,model_version),verified_at
                from model_verified where model_version=?
                """,next,price,previous);
        if(inserted!=1) throw new IllegalStateException("MISSING_VERIFICATION");
    }
    byte[] masterId() { return keys.id(); }
    byte[] crypt(int mode,byte[] aad,byte[] nonce,byte[] payload) throws GeneralSecurityException {
        Cipher cipher=Cipher.getInstance("AES/GCM/NoPadding");
        cipher.init(mode,keys.master(),new GCMParameterSpec(128,nonce));
        cipher.updateAAD(aad);
        return cipher.doFinal(payload);
    }

    public enum Failure { INVALID_MODEL, VERSION_CONFLICT, MASTER_UNAVAILABLE }
    public record Result(Metadata data,Failure error) {}
    public Result save(boolean rotate,String provider,String model,String version,String key,String operator) {
        if(!"deepseek".equals(provider) || !MODEL.equals(model) || !version.matches(rotate?"[1-9][0-9]{0,8}":"0")
                || !key.matches("sk-[A-Za-z0-9_-]{16,509}")) return new Result(null,Failure.INVALID_MODEL);
        int next=nextVersion();
        var current=metadata();
        if(!current.writable()) return new Result(null,Failure.MASTER_UNAVAILABLE);
        if(current.version()!=Integer.parseInt(version)) return new Result(null,Failure.VERSION_CONFLICT);
        if(rotate && !readable(current.version(),VERSION)) return new Result(null,Failure.MASTER_UNAVAILABLE);
        if(!available()) return new Result(null,Failure.MASTER_UNAVAILABLE);
        byte[] nonce=new byte[12];
        random.nextBytes(nonce);
        try {
            byte[] sealed=crypt(Cipher.ENCRYPT_MODE,next,nonce,key.getBytes(US_ASCII));
            // Concurrent saves compete for the same PK, including the very first insert.
            return db.query("""
                    insert into model_draft(version,model,price_version,master_id,nonce,ciphertext,operator)
                    values (?,?,?,?,?,?,?) on conflict(version) do nothing returning created_at
                    """,rs->rs.next()?new Result(describe(next,rs.getTimestamp(1).toInstant(),true),null):
                        new Result(null,Failure.VERSION_CONFLICT),next,MODEL,VERSION,masterId(),nonce,sealed,operator);
        } catch(GeneralSecurityException unavailable) { return new Result(null,Failure.MASTER_UNAVAILABLE); }
    }

    byte[] open(int version,long priceVersion) {
        if(keys.master()==null || priceVersion!=VERSION || version<1) return null;
        return db.query("select nonce,ciphertext from model_draft where version=? and price_version=? and model=? and master_id=?",
                rs->{
                    if(!rs.next()) return null;
                    try { return crypt(Cipher.DECRYPT_MODE,version,rs.getBytes(1),rs.getBytes(2)); }
                    catch(GeneralSecurityException invalid) { return null; }
                },version,priceVersion,MODEL,masterId());
    }
    public boolean readable(int version,long priceVersion) {
        var key=open(version,priceVersion);
        if(key==null) return false;
        Arrays.fill(key,(byte)0);
        return true;
    }
    // Package only. Authorized callers must pin both versions and close the provider.
    CompatibleProvider pinned(int version,long priceVersion) {
        var key=open(version,priceVersion);
        if(key==null) throw new IllegalStateException("MODEL_UNAVAILABLE");
        try { return transport.create(new String(key,US_ASCII)); }
        finally { Arrays.fill(key,(byte)0); }
    }
}
