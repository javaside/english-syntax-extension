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
        session.removeAttribute("profileQuote");
        session.setAttribute("consoleGrant",new Grant(session.getId(),clock.instant().plusSeconds(300)));
        return true;
    }
    void lock(HttpSession session) { session.removeAttribute("consoleGrant"); }

    record Attempt(int ordinal,Instant at,String result,String denied,String tokens,String meter,String yuan,String cached) {}
    record Call(String number,Instant at,String client,String task,String status,String points,String held,
                String site,Boolean trialValid,Integer modelVersion,Long priceVersion,List<Attempt> attempts) {}
    record Page(List<Call> items,String next) {}

    // Page parents first. One statement keeps late reconciliation and user debit in the same snapshot.
    Page requests(int limit,String cursor) {
        var cutoff=java.sql.Timestamp.from(clock.instant().minus(Duration.ofHours(48)));
        return db.query("""
                with page as (
                    select id,created_at,client,task,status,usage,points,micros,trial_valid,model_version,price_version,
                        (extract(epoch from created_at)*1000000)::bigint::text || ':' ||
                        encode(sha256(uuid_send(id)),'hex') as position_key
                    from quota_request where created_at>? and (created_at,sha256(uuid_send(id))) < (?,decode(?,'hex'))
                    order by created_at desc,sha256(uuid_send(id)) desc limit ?
                )
                select p.*,a.ordinal,a.dispatched_at,a.reason,a.outcome,a.fallback_denied,
                    a.input_tokens,a.output_tokens,a.hidden_tokens,a.cached_tokens,a.charged,a.reconciled_at,
                    coalesce(sum(coalesce(a.charged,a.micros)) over(partition by p.id),
                        case when p.status='RESERVED' then p.micros else 0 end) as site
                from page p left join quota_attempt a on a.request_id=p.id
                order by position_key desc,a.ordinal
                """,rs->{
            List<Call> calls=new ArrayList<>();
            String last=null;
            while(rs.next()) {
                String key=rs.getString("position_key");
                if(!key.equals(last)) {
                    if(calls.size()==limit) return new Page(calls,last);
                    last=key;
                    String status=rs.getString("status");
                    boolean open=Set.of("RESERVED","DISPATCHED","FALLBACK").contains(status);
                    calls.add(new Call(rs.getString("id").substring(0,8),rs.getTimestamp("created_at").toInstant(),
                            LocalConsole.label(dev.codetui.syntax.ai.Job.Client.values(),rs.getString("client")),
                            LocalConsole.label(dev.codetui.syntax.ai.Job.Task.values(),rs.getString("task")),
                            open || Set.of("USED","CANCELLED","RELEASED").contains(status)?status:"UNKNOWN",
                            rs.getString("usage"),open?rs.getString("points"):"0",
                            rs.getBigDecimal("site").movePointLeft(6).toPlainString(),rs.getObject("trial_valid",Boolean.class),
                            rs.getObject("model_version",Integer.class),rs.getObject("price_version",Long.class),new ArrayList<>()));
                }
                if(rs.getObject("ordinal")==null) continue;
                String tokens=rs.getObject("input_tokens")==null?null:rs.getString("input_tokens")+" / "+
                        rs.getString("output_tokens")+" / "+rs.getString("hidden_tokens");
                boolean pending=rs.getObject("charged")==null;
                String meter=pending?"HELD":rs.getObject("reconciled_at")==null?"UNKNOWN":"ESTIMATE";
                calls.getLast().attempts.add(new Attempt(rs.getInt("ordinal"),rs.getTimestamp("dispatched_at").toInstant(),
                        LocalConsole.diagnosis(rs.getString("reason"),rs.getString("outcome")),
                        rs.getString("fallback_denied"),tokens,meter,
                        java.math.BigDecimal.valueOf(rs.getLong(pending?"micros":"charged"),6).toPlainString(),rs.getString("cached_tokens")));
            }
            return new Page(calls,null);
        },cutoff,cursor==null?java.sql.Timestamp.from(clock.instant().plusSeconds(1)):
                java.sql.Timestamp.from(Instant.EPOCH.plus(Long.parseLong(cursor.substring(0,16)),java.time.temporal.ChronoUnit.MICROS)),
                cursor==null?"":cursor.substring(17),limit+1);
    }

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
