package dev.codetui.syntax.identity;

import java.nio.charset.StandardCharsets;
import java.security.*;
import java.util.Locale;
import javax.crypto.Mac;
import javax.crypto.spec.SecretKeySpec;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Component;
import org.springframework.transaction.support.TransactionTemplate;

@Component
class LoginLimits {
    private final JdbcTemplate db;
    private final TransactionTemplate transactions;
    private final SecureRandom random = new SecureRandom();
    private final String key;
    private final int budget;

    LoginLimits(JdbcTemplate db, TransactionTemplate transactions, @Value("${login.key:}") String key,
                @Value("${login.budget:0}") int budget) {
        this.db = db;
        this.transactions = transactions;
        this.key = key;
        this.budget = budget;
    }

    boolean enabled() { return !key.isBlank() && key.length() >= 32 && budget > 0; }

    // Reserve before delivery, never refund an uncertain send. Lock buckets in a fixed order.
    String issue(String email, String ip, String session) {
        if (!enabled()) return null;
        return transactions.execute(tx -> {
            if (!allow("send", email, ip, Math.min(budget, 10000), 30, 10)) {
                tx.setRollbackOnly();
                return null;
            }
            String code = String.format(Locale.ROOT, "%06d", random.nextInt(1000000));
            int changed = db.update("""
                    insert into login_codes(email, digest) values (?, ?)
                    on conflict(email) do update set digest=excluded.digest, remaining=5, sent_at=excluded.sent_at
                    where login_codes.sent_at <= clock_timestamp() - interval '60 seconds'
                    """, email, digest(session + ":" + email, code));
            if (changed == 0) tx.setRollbackOnly();
            return changed == 1 ? code : null;
        });
    }

    boolean verify(String email, String ip, String code, String session) {
        if (key.isBlank() || key.length() < 32) return false;
        return Boolean.TRUE.equals(transactions.execute(tx -> {
            if (!allow("verify", email, ip, 100000, 150, 50)) {
                tx.setRollbackOnly();
                return false;
            }
            var rows = db.queryForList("""
                    select digest from login_codes where email=? and remaining>0
                    and sent_at > clock_timestamp() - interval '5 minutes' for update
                    """, byte[].class, email);
            if (rows.isEmpty()) return false;
            boolean valid = code.matches("[0-9]{6}") && MessageDigest.isEqual(rows.getFirst(), digest(session + ":" + email, code));
            db.update("update login_codes set remaining=case when ? then 0 else remaining-1 end where email=?", valid, email);
            return valid;
        }));
    }

    private boolean allow(String action, String email, String ip, int site, int source, int address) {
        return take(action, site) && take(action + ":ip:" + ip, source) && take(action + ":email:" + email, address);
    }

    private boolean take(String bucket, int max) {
        return db.update("""
                insert into login_limits as l values (?, (now() at time zone 'UTC')::date, 1)
                on conflict(bucket) do update set day=excluded.day,
                    used=case when l.day < excluded.day then 1 else l.used+1 end
                where l.day < excluded.day or (l.day=excluded.day and l.used < ?)
                """, bucket, max) == 1;
    }

    private byte[] digest(String email, String code) {
        try {
            var mac = Mac.getInstance("HmacSHA256");
            mac.init(new SecretKeySpec(key.getBytes(StandardCharsets.UTF_8), "HmacSHA256"));
            return mac.doFinal((email + ":" + code).getBytes(StandardCharsets.UTF_8));
        } catch (GeneralSecurityException e) {
            throw new IllegalStateException(e);
        }
    }
}
