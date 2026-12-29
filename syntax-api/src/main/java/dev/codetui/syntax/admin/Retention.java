package dev.codetui.syntax.admin;

import dev.codetui.syntax.security.DeviceSessionService;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Service;
import org.springframework.transaction.support.TransactionTemplate;
import java.sql.Timestamp;
import java.time.*;
import java.util.UUID;

@Service
public class Retention {
    private final JdbcTemplate db;
    private final TransactionTemplate tx;
    private final DeviceSessionService devices;

    Retention(JdbcTemplate db, TransactionTemplate tx, DeviceSessionService devices) {
        this.db=db;
        this.tx=tx;
        this.devices=devices;
    }

    // Offline restore imports the latest deletion journal independently of the older backup.
    public void replay(UUID account, Instant deletedAt) { devices.erase(account,deletedAt); }

    @jakarta.annotation.PostConstruct
    void restore() {
        record Marker(UUID id,Instant deletedAt) {}
        var restored=db.query("""
                select m.account_id,m.deleted_at from deletion_marker m join accounts a on a.public_id=m.account_id
                union select public_id,deleted_at from accounts where deleted_at is not null
                """,(r,i)->new Marker(r.getObject(1,UUID.class),r.getTimestamp(2).toInstant()));
        for(var marker:restored) replay(marker.id,marker.deletedAt);
    }

    @Scheduled(fixedDelay=600000, initialDelay=600000)
    public void sweep() { purge(Instant.now()); }

    public void purge(Instant now) {
        restore();
        tx.executeWithoutResult(s -> {
            var cutoff=now.minus(Duration.ofHours(48));
            var month=Timestamp.from(now.minus(Duration.ofDays(30)));
            var quarter=Timestamp.from(now.minus(Duration.ofDays(90)));
            var time=Timestamp.from(now);
            db.update("delete from login_limits where day < ?",LocalDate.ofInstant(now,ZoneOffset.UTC));
            db.update("delete from login_codes where sent_at<=?",Timestamp.from(now.minusSeconds(300)));
            db.update("delete from security_event where created_at<=?",month);
            db.update("delete from devices where expires_at<=?",time);
            db.update("delete from quota_pause where until_at<=?",Timestamp.from(now.minusSeconds(3600)));
            db.update("delete from repair_chain where expires_at<=?",time);
            db.queryForObject("select set_config('syntax.retention_cutoff',?,true)",String.class,cutoff.toString());
            db.update("""
                    delete from quota_request r where settled_at<=? and status in ('USED','CANCELLED','RELEASED')
                    and not exists(select from quota_attempt where request_id=r.id and reconciled_at is null)
                    and not exists(select from repair_chain where root_id=r.id or parent_id=r.id)
                    """,Timestamp.from(cutoff));
            db.update("""
                    delete from quota_bucket b where day<? and reserved=0 and not exists
                    (select from quota_entry e where (e.day,e.kind,e.owner)=(b.day,b.kind,b.owner))
                    """,LocalDate.ofInstant(cutoff,ZoneOffset.UTC));
            db.update("delete from usage_archive where recorded_at<=?",quarter);
            db.update("delete from admin_audit where created_at<=?",quarter);
            db.update("delete from deletion_marker where deleted_at<=?",month);
        });
    }
}
