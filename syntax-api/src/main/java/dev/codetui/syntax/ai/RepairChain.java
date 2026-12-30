package dev.codetui.syntax.ai;

import dev.codetui.syntax.security.DeviceSessionService.Principal;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Service;
import org.springframework.web.server.ResponseStatusException;
import javax.crypto.Mac;
import javax.crypto.spec.SecretKeySpec;
import java.security.GeneralSecurityException;
import java.sql.Timestamp;
import java.time.Clock;
import java.util.*;
import static java.nio.charset.StandardCharsets.UTF_8;
import static org.springframework.http.HttpStatus.*;

@Service
final class RepairChain {
    private final JdbcTemplate db;
    private final Clock clock;
    private final byte[] secret;

    RepairChain(JdbcTemplate db, Optional<Clock> clock, @Value("${quota.digest-key:}") String key,
                org.springframework.core.env.Environment env) {
        this.db = db;
        this.clock = clock.orElseGet(Clock::systemUTC);
        secret = dev.codetui.syntax.quota.Ledger.decodeDigestKey(key,env);
    }

    private byte[] sign(String purpose, UUID parent, byte[] bytes) {
        try {
            var mac = Mac.getInstance("HmacSHA256");
            mac.init(new SecretKeySpec(secret,"HmacSHA256"));
            mac.update(("repair:"+purpose+":"+parent+":").getBytes(UTF_8));
            return mac.doFinal(bytes);
        } catch (GeneralSecurityException impossible) { throw new IllegalStateException(impossible); }
    }

    private byte[] sentences(UUID id,List<Job.Sentence> batch) {
        // Fixed-length digests in input order bind token metadata as well as IDs and text.
        var result = java.nio.ByteBuffer.allocate(32*batch.size());
        for(var s:batch) result.put(sign("sentence",id,Job.JSON.writeValueAsBytes(s)));
        return result.array();
    }

    // Called within Ledger.reserve, after idempotency arbitration, before commit.
    void reserve(Principal actor,Job job,UUID id) {
        var payload = job.payload();
        byte[] root = switch(payload) {
            case Job.Core core -> sentences(id,core.sentences());
            case Job.Correction c -> sign("correction",id,Job.JSON.writeValueAsBytes(c));
            default -> null;
        };
        if(root!=null) {
            db.update("""
                    insert into repair_chain(root_id,parent_id,round_no,expires_at,sentences)
                    select id,id,0,created_at+interval '15 minutes',? from quota_request where id=?
                    """,root,id);
            return;
        }
        // Never forward an old model's raw output into another model after a hot switch.
        UUID original=payload instanceof Job.CorrectionRepair c ? c.originalRequestId() :
                payload instanceof Job.Repair p ? p.originalRequestId() : null;
        if(original!=null && !db.queryForObject("""
                select exists(select from quota_request root join quota_request child
                    on child.model_version is not distinct from root.model_version
                    where root.id=? and child.id=? and root.account_id=? and root.device_id=?)
                """,Boolean.class,original,id,actor.accountId(),actor.deviceId()))
            throw new ResponseStatusException(CONFLICT,"INVALID_REPAIR");
        if(payload instanceof Job.CorrectionRepair c) {
            UUID parent = c.originalRequestId(); // Job requires previous == original
            int claimed = db.update("""
                    update repair_chain c set parent_id=?,round_no=1,output_digest=null
                    from quota_request r where c.root_id=? and r.id=c.root_id and r.task='CORRECTION'
                    and r.account_id=? and r.device_id=? and r.client=? and r.template_version=?
                    and c.parent_id=c.root_id and c.round_no=0 and c.sentences=? and c.output_digest=? and c.expires_at>?
                    """,id,parent,actor.accountId(),actor.deviceId(),job.client().name(),job.templateVersion(),
                    sign("correction",parent,Job.JSON.writeValueAsBytes(c.correction())),sign("output",parent,c.raw().getBytes(UTF_8)),now());
            if(claimed!=1) throw new ResponseStatusException(CONFLICT,"INVALID_REPAIR");
            return;
        }
        if(!(payload instanceof Job.Repair p)) return;
        var failed = p.groups().stream().map(Job.Group::sentenceId).toList();
        var next = p.sentences().stream().filter(s->failed.contains(s.sentenceId())).toList();
        var parent = p.previousRequestId();
        int claimed = db.update("""
                update repair_chain c set parent_id=?,round_no=round_no+1,sentences=?,output_digest=null
                from quota_request r where c.root_id=? and r.id=c.root_id and r.task='CORE'
                and r.account_id=? and r.device_id=? and r.client=? and r.template_version=?
                and c.parent_id=? and c.round_no<2 and c.sentences=? and c.output_digest=? and c.expires_at>?
                """,id,sentences(id,next),p.originalRequestId(),actor.accountId(),actor.deviceId(),job.client().name(),
                job.templateVersion(),parent,sentences(parent,p.sentences()),sign("output",parent,p.raw().getBytes(UTF_8)),now());
        if(claimed!=1) throw new ResponseStatusException(CONFLICT,"INVALID_REPAIR");
    }

    void returned(UUID id,String text) {
        db.update("update repair_chain set output_digest=? where parent_id=? and round_no<2 and expires_at>?",
                sign("output",id,text.getBytes(UTF_8)),id,now());
    }

    private Timestamp now() { return Timestamp.from(clock.instant()); }
    @Scheduled(fixedDelay=60000)
    void purge() { db.update("delete from repair_chain where expires_at<=?",now()); }
}
