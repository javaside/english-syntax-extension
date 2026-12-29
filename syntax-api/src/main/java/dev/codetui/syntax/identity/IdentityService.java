package dev.codetui.syntax.identity;

import java.util.UUID;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

@Service
public class IdentityService {
    private final JdbcTemplate db;

    IdentityService(JdbcTemplate db) { this.db = db; }

    UUID owner(String provider, String subject) {
        return db.queryForList("""
                select public_id from identities join accounts on accounts.id=account_id
                where provider=? and subject=?
                """, UUID.class, provider, subject).stream().findFirst().orElse(null);
    }

    public static String localGithub(org.springframework.core.env.Environment env) {
        String id=env.getProperty("local-console.github-id","");
        return java.util.Arrays.equals(env.getActiveProfiles(),new String[]{"local"}) && id.matches("[1-9][0-9]{0,19}") ? id : "";
    }

    // Caller holds quota_active first. Match the erasure lock order: account, then binding.
    public static boolean lockGithub(JdbcTemplate db,UUID account,String github) {
        if(github.isEmpty()) return false;
        var ids=db.queryForList("select id from accounts where public_id=? and not disabled and deleted_at is null for share",
                Long.class,account);
        return !ids.isEmpty() && !db.queryForList("""
                select account_id from identities where provider='github' and subject=? and account_id=? for share
                """,Long.class,github,ids.getFirst()).isEmpty();
    }

    // Only called with a verified subject. A racing insert must not leave an orphan account.
    @Transactional
    public UUID resolve(String provider, String subject) {
        UUID existing = owner(provider, subject);
        if (existing != null) return existing;
        UUID created = db.queryForObject("insert into accounts default values returning public_id", UUID.class);
        if (bind(created, provider, subject)) return created;
        db.update("delete from accounts where public_id=?", created);
        return owner(provider, subject);
    }

    boolean bind(UUID account, String provider, String subject) {
        return db.update("""
                insert into identities(account_id,provider,subject)
                select id,?,? from accounts where public_id=? and not disabled and deleted_at is null
                for share on conflict do nothing
                """, provider, subject, account) == 1;
    }
}
