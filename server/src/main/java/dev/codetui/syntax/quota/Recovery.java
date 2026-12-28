package dev.codetui.syntax.quota;

import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.scheduling.annotation.*;
import org.springframework.stereotype.Component;
import java.sql.Timestamp;
import java.time.*;
import java.util.*;

@Component
@EnableScheduling
public class Recovery {
    private final JdbcTemplate db;
    private final Settlement settlement;
    private final Clock clock;

    /** Read-only final provider billing records, keyed by our durable attempt ID. Never dispatch. */
    @FunctionalInterface public interface UsageLookup {
        Optional<Settlement.Usage> verified(UUID attemptId);
    }
    private final Optional<UsageLookup> lookup;
    private final java.util.concurrent.atomic.AtomicBoolean polling = new java.util.concurrent.atomic.AtomicBoolean();

    Recovery(JdbcTemplate db, Settlement settlement, Optional<Clock> clock, Optional<UsageLookup> lookup) {
        this.lookup = lookup;
        this.db = db;
        this.settlement = settlement;
        this.clock = clock.orElseGet(Clock::systemUTC);
    }

    @Scheduled(fixedDelay = 1000)
    public void tick() { expire(clock.instant()); }

    // Provider latency must never hold up the one-second release sweep.
    @Scheduled(fixedDelay = 30000)
    public void poll() {
        if (lookup.isPresent() && polling.compareAndSet(false,true)) Thread.startVirtualThread(() -> {
            try { verify(lookup.get(),clock.instant()); }
            finally { polling.set(false); }
        });
    }

    public void reconcile(Instant now) {
        expire(now);
        lookup.ifPresent(provider -> verify(provider,now));
    }

    private void verify(UsageLookup provider, Instant now) {
        var pending = db.queryForList("""
                select id from quota_attempt where outcome like 'UNVERIFIED%'
                or (outcome is null and dispatched_at<=?)
                order by dispatched_at desc
                """,UUID.class,Timestamp.from(now.minus(Admission.HARD_LIMIT)));
        for (var id : pending) {
            try {
                provider.verified(id).ifPresent(units -> settlement.finish(id,
                        new Settlement.Outcome(Settlement.Kind.UNKNOWN,units,false)));
            } catch (RuntimeException failure) {
                System.getLogger(Recovery.class.getName()).log(System.Logger.Level.WARNING,"Usage lookup failed: {0}",id);
            }
        }
    }

    private void expire(Instant now) {
        var due = db.queryForList("""
                select id from quota_request where status in ('RESERVED','FALLBACK','DISPATCHED')
                and created_at<=? order by created_at
                """,UUID.class,Timestamp.from(now.minusSeconds(900)));
        for (var id : due) {
            try { settlement.expire(id,now); }
            catch (RuntimeException failure) {
                System.getLogger(Recovery.class.getName()).log(System.Logger.Level.ERROR,"Recovery failed: {0}",id);
            }
        }
    }
}
