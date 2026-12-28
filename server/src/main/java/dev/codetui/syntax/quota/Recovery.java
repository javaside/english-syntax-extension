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

    Recovery(JdbcTemplate db, Settlement settlement, Optional<Clock> clock) {
        this.db = db;
        this.settlement = settlement;
        this.clock = clock.orElseGet(Clock::systemUTC);
    }

    @Scheduled(fixedDelay = 1000)
    public void tick() { reconcile(clock.instant()); }

    public void reconcile(Instant now) {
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
