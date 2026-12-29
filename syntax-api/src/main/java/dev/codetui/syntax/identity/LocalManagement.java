package dev.codetui.syntax.identity;

import dev.codetui.syntax.security.DeviceSessionService;
import jakarta.servlet.http.*;
import java.io.IOException;
import java.nio.file.*;
import java.security.*;
import java.time.*;
import java.util.*;
import org.springframework.context.annotation.Profile;
import org.springframework.core.env.Environment;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.security.web.csrf.HttpSessionCsrfTokenRepository;
import org.springframework.stereotype.Service;
import org.springframework.web.server.ResponseStatusException;
import static java.nio.charset.StandardCharsets.US_ASCII;
import static org.springframework.http.HttpStatus.FORBIDDEN;

@Service @Profile("local")
class LocalManagement {
    final String allowed;
    private final boolean local;
    private final Path directory;
    private final Clock clock;
    private final JdbcTemplate db;
    private final IdentityService identities;
    private final DeviceSessionService devices;

    LocalManagement(Environment env,Optional<Clock> clock,JdbcTemplate db,IdentityService identities,DeviceSessionService devices) {
        local=Arrays.equals(env.getActiveProfiles(),new String[]{"local"});
        allowed=IdentityService.localGithub(env);
        directory=Path.of(env.getProperty("local-console.directory",".real-local"));
        this.clock=clock.orElseGet(Clock::systemUTC);
        this.db=db;
        this.identities=identities;
        this.devices=devices;
    }
    boolean listed(String github) { return !allowed.isEmpty() && allowed.equals(github); }
    boolean ownTrial(Map<String,Object> row,Principal principal) {
        return UUID.fromString(principal.getName()).equals(row.get("trial_account")) && allowed.equals(row.get("trial_github"));
    }
    boolean localSetup() { return local; }
    boolean bootstrap() { return local && allowed.isEmpty(); }

    boolean trusted(HttpServletRequest r) {
        String host="127.0.0.1:"+r.getLocalPort();
        var origins=Collections.list(r.getHeaders("Origin"));
        return local && "127.0.0.1".equals(r.getRemoteAddr()) && "127.0.0.1".equals(r.getLocalAddr())
                && List.of(host).equals(Collections.list(r.getHeaders("Host")))
                && r.getQueryString()==null && r.getHeader("Authorization")==null
                && Collections.list(r.getHeaderNames()).stream().map(h->h.toLowerCase(Locale.ROOT))
                    .noneMatch(h->h.startsWith("x-forwarded-") || h.equals("forwarded") || h.equals("x-real-ip")
                        || h.equals("x-github-id") || h.equals("x-user-id") || h.startsWith("x-admin-"))
                && (origins.equals(List.of("http://"+host)) || origins.isEmpty() && "GET".equals(r.getMethod()));
    }
    boolean authorized(HttpSession session,Principal principal) {
        UUID id=UUID.fromString(principal.getName());
        return listed(LoginController.githubId(session,id)) && id.equals(identities.owner("github",allowed)) && devices.active(id);
    }
    String operator(HttpServletRequest r,Principal principal) {
        if(!trusted(r) || !authorized(r.getSession(),principal)) throw new ResponseStatusException(FORBIDDEN);
        return "github:"+allowed;
    }

    // Atomic rename before comparison: even a wrong guess consumes this issuance across sessions.
    private boolean consume(String code) {
        Path claimed=directory.resolve(".used-"+UUID.randomUUID());
        try {
            if(Files.isSymbolicLink(directory)) return false;
            Files.move(directory.resolve("challenge"),claimed,StandardCopyOption.ATOMIC_MOVE);
            try {
                if(!Files.isRegularFile(claimed,LinkOption.NOFOLLOW_LINKS) || Files.size(claimed)>100) return false;
                var parts=Files.readString(claimed,US_ASCII).split(":",-1);
                if(parts.length!=2 || !parts[0].matches("[0-9]{10}") || !parts[1].matches("[a-f0-9]{64}")
                        || !code.matches("[a-f0-9]{24}")) return false;
                long age=clock.instant().getEpochSecond()-Long.parseLong(parts[0]);
                return age>=0 && age<120 && MessageDigest.isEqual(HexFormat.of().parseHex(parts[1]),
                        MessageDigest.getInstance("SHA-256").digest(code.getBytes(US_ASCII)));
            } finally { Files.deleteIfExists(claimed); }
        } catch(IOException | GeneralSecurityException failure) { return false; }
    }
    private record Grant(String session, Instant until) {}
    boolean unlocked(HttpSession session) {
        return session.getAttribute("consoleGrant") instanceof Grant g && session.getId().equals(g.session())
                && clock.instant().isBefore(g.until());
    }
    boolean verify(HttpServletRequest r,HttpServletResponse response) {
        var codes=r.getParameterValues("code");
        if(!consume(codes!=null && codes.length==1 ? codes[0] : "")) return false;
        r.changeSessionId();
        new HttpSessionCsrfTokenRepository().saveToken(null,r,response);
        var session=r.getSession();
        session.removeAttribute("trialQuote");
        session.setAttribute("consoleGrant",new Grant(session.getId(),clock.instant().plusSeconds(300)));
        return true;
    }
    void lock(HttpSession session) { session.removeAttribute("consoleGrant"); }

    Map<String,Object> snapshot() {
        return db.queryForMap("""
                select coalesce(version,0) as version, paused, emergency, preload_paused, scope_epoch as epoch, trial_account, trial_github, site_limit, account_limit, chat_limit, windows,
                       coalesce(used,0) as used, coalesce(reserved,0) as reserved,
                       budget_level(coalesce(used,0)::numeric+coalesce(reserved,0),site_limit) as pressure
                from (select 1) anchor left join quota_active on true left join quota_policy using(version)
                left join quota_limits using(version)
                left join quota_bucket on kind='SITE' and owner='00000000-0000-0000-0000-000000000000'
                    and day=(now() at time zone 'UTC')::date
                """);
    }
}
