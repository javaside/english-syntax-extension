package dev.codetui.syntax.quota;

import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.*;
import java.sql.Timestamp;
import java.time.*;
import java.util.*;

@Service
@Transactional(propagation = Propagation.REQUIRES_NEW)
public class Settlement {
    public enum Kind { NOT_SENT, USED, CAPABILITY_REJECTED, CANCELLED, PLATFORM_ERROR, UNKNOWN }
    public record Usage(long input, long output, long hidden, long cached) {
        public Usage(long input,long output,long hidden) { this(input,output,hidden,0); }
        public Usage {
            if (input < 0 || output < 0 || hidden < 0 || cached < 0 || cached > input) throw new IllegalArgumentException();
        }
    }
    /** Only provider-verified units. Null means unknown, never assume zero except NOT_SENT. */
    public enum Reason { SUCCESS, STREAM_REJECTED, CANCELLED, NOT_SENT, AUTH, BALANCE, RATE_LIMIT,
        REQUEST, PROVIDER, TIMEOUT, TRANSPORT, RESPONSE, MISSING_USAGE, LENGTH, FILTER, OVERFLOW, UNKNOWN }
    public record Outcome(Kind kind, Usage usage, boolean emitted, Reason reason) {
        public Outcome(Kind kind, Usage usage, boolean emitted) {
            this(kind,usage,emitted,switch(kind) {
                case USED -> Reason.SUCCESS;
                case CAPABILITY_REJECTED -> Reason.STREAM_REJECTED;
                case CANCELLED -> Reason.CANCELLED;
                case NOT_SENT -> Reason.NOT_SENT;
                case PLATFORM_ERROR -> Reason.RESPONSE;
                case UNKNOWN -> Reason.UNKNOWN;
            });
        }
        public Outcome {
            Objects.requireNonNull(reason);
            Objects.requireNonNull(kind);
            if (kind == Kind.NOT_SENT && (emitted || usage != null)) throw new IllegalArgumentException();
        }
    }
    private record Attempt(UUID id, LocalDate day, int ordinal, String outcome) {}
    private static final UUID SITE = new UUID(0,0);
    private static final System.Logger LOG = System.getLogger(Settlement.class.getName());
    private final JdbcTemplate db;
    private final Ledger ledger;
    private final Clock clock;

    Settlement(JdbcTemplate db, Ledger ledger, Optional<Clock> clock) {
        this.db = db;
        this.ledger = ledger;
        this.clock = clock.orElseGet(Clock::systemUTC);
    }

    public void finish(UUID attemptId, Outcome outcome) {
        finish(attemptId,outcome,false);
    }

    public void verifyUsage(UUID attemptId, Usage usage) {
        finish(attemptId,new Outcome(Kind.UNKNOWN,Objects.requireNonNull(usage),false),true);
    }

    private void finish(UUID attemptId, Outcome outcome, boolean lookup) {
        UUID request = db.queryForObject("select request_id from quota_attempt where id=?",UUID.class,attemptId);
        var h = ledger.hold(request);
        settle(h,attemptId,outcome,clock.instant(),lookup);
    }

    public void abandon(UUID request) {
        var h=ledger.hold(request);
        if(h.status().equals("RESERVED") || h.status().equals("FALLBACK")) release(h);
    }
    private void release(Ledger.Hold h) {
        if(h.status().equals("RESERVED")) ledger.post(h.id(),null,h.day(),"SITE",SITE,-h.micros(),0);
        ledger.complete(h,null,h.day(),"RELEASED",0);
    }
    public void expire(UUID request, Instant now) {
        var h = ledger.hold(request);
        if (now.isBefore(h.deadline())) return;
        switch (h.status()) {
            case "DISPATCHED" -> settle(h,db.queryForObject("""
                    select id from quota_attempt where request_id=? order by ordinal desc limit 1
                    """,UUID.class,request),new Outcome(Kind.UNKNOWN,null,false),now,false);
            case "RESERVED", "FALLBACK" -> release(h);
        }
    }

    // All transitions serialize on the parent request, including callbacks for an older attempt.
    private void settle(Ledger.Hold h, UUID id, Outcome o, Instant now, boolean lookup) {
        var a = db.queryForObject("select * from quota_attempt where id=?",(r,i) -> new Attempt(id,
                r.getObject("dispatch_day",LocalDate.class),r.getInt("ordinal"),r.getString("outcome")),id);
        boolean cancelled = "UNVERIFIED_CANCELLED".equals(a.outcome);
        boolean returned = "UNVERIFIED_USED".equals(a.outcome);
        boolean pending = cancelled || returned || "UNVERIFIED".equals(a.outcome);
        // A billing lookup proves units, not delivery. Preserve the gateway's original evidence.
        if (o.usage != null && (cancelled || returned))
            o = new Outcome(cancelled ? Kind.CANCELLED : Kind.USED,o.usage,o.emitted);
        boolean awaiting = "AWAITING_CALLBACK".equals(a.outcome);
        if (a.outcome != null && !pending && !(awaiting && !lookup)) return;
        boolean expired = !now.isBefore(h.deadline());
        boolean open = h.status().equals("DISPATCHED") && (a.ordinal == 2 || !db.queryForObject(
                "select exists(select from quota_attempt where request_id=? and ordinal=2)",Boolean.class,h.id()));
        var policy = db.queryForObject("select * from quota_policy where version=?",Ledger::price,h.version());
        boolean billable = o.kind == Kind.USED || o.kind == Kind.CANCELLED;
        // A later billing lookup must not replace the original delivery evidence.
        if (!lookup && !pending && (!awaiting || open))
            db.update("update quota_attempt set reason=? where id=?",o.reason.name(),id);
        if (awaiting) {
            // Site already settled; only the gateway can establish user liability.
            if (!open) return;
            long charge = db.queryForObject("select charged from quota_attempt where id=?",Long.class,id);
            boolean debit = billable && !expired;
            db.update("update quota_attempt set outcome=? where id=?",o.kind.name(),id);
            ledger.complete(h,id,a.day,debit ? o.kind.name() : "RELEASED",
                    debit ? Math.ceilDiv(charge,policy.microsPerPoint()) : 0);
            if (o.kind == Kind.UNKNOWN || o.kind == Kind.CANCELLED) interrupt(h.account(),id,now);
            return;
        }
        var u = o.usage;
        var cost = o.kind == Kind.NOT_SENT ? new PricePolicy.Cost(0,0) :
                u == null ? null : ledger.cost(policy,h.model(),h.tariff(),u.input,u.output,u.hidden,u.cached);
        if (cost != null && cost.micros() > h.micros()) {
            LOG.log(System.Logger.Level.ERROR,"Quota upper bound exceeded: {0}",id);
            cost = null;
            if (o.kind != Kind.CANCELLED && o.kind != Kind.USED) o = new Outcome(Kind.UNKNOWN,null,true);
        }
        boolean uncertain = cost == null;
        if (pending && uncertain) {
            if (open && expired) ledger.complete(h,id,a.day,"RELEASED",0);
            return;
        }
        if (!uncertain && u != null)
            db.update("update quota_attempt set input_tokens=?,output_tokens=?,hidden_tokens=?,cached_tokens=? where id=?",
                    u.input,u.output,u.hidden,u.cached,id);
        long charge = uncertain ? h.micros() : cost.micros();
        ledger.post(h.id(),id,a.day,"SITE",SITE,pending ? 0 : -h.micros(),pending ? charge-h.micros() : charge);
        if (lookup && !pending && open && !expired && !uncertain) {
            db.update("update quota_attempt set outcome='AWAITING_CALLBACK',charged=?,reconciled_at=? where id=?",
                    charge,Timestamp.from(now),id);
            return;
        }
        String unresolved = billable ? "UNVERIFIED_" + o.kind.name() : "UNVERIFIED";
        db.update("update quota_attempt set outcome=?,charged=?,reconciled_at=? where id=?",
                uncertain ? unresolved : o.kind.name(),charge,uncertain ? null : Timestamp.from(now),id);
        if (uncertain) LOG.log(System.Logger.Level.WARNING,"Unverified site charge: {0}",id);
        if (!open) return; // late verification can only correct the site's journal
        boolean fallback = !expired && !pending && a.ordinal == 1 && !o.emitted
                && o.kind == Kind.CAPABILITY_REJECTED && (u == null || u.output == 0);
        if (fallback) db.update("update quota_request set status='FALLBACK' where id=?",h.id());
        else if (!uncertain || expired || (!billable && o.kind != Kind.UNKNOWN)) {
            boolean debit = !expired && !uncertain && billable;
            ledger.complete(h,id,a.day,debit ? o.kind.name() : "RELEASED",debit ? cost.points() : 0);
        }
        if (!pending && (o.kind == Kind.UNKNOWN || o.kind == Kind.CANCELLED)) interrupt(h.account(),id,now);
    }

    private void interrupt(UUID account, UUID id, Instant now) {
        db.update("insert into quota_pause values (?,?) on conflict do nothing",account,Timestamp.from(now));
        db.queryForObject("select account_id from quota_pause where account_id=? for update",UUID.class,account);
        db.update("update quota_attempt set interrupted_at=? where id=?",Timestamp.from(now),id);
        if (db.queryForObject("""
                select count(*) from quota_attempt a join quota_request r on a.request_id=r.id
                where r.account_id=? and interrupted_at>?
                """,Long.class,account,Timestamp.from(now.minusSeconds(3600))) >= 3)
            db.update("update quota_pause set until_at=greatest(until_at,?) where account_id=?",
                    Timestamp.from(now.plusSeconds(3600)),account);
    }
}
