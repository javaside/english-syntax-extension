package dev.codetui.syntax.identity;

import dev.codetui.syntax.ai.Gateway;
import dev.codetui.syntax.quota.Settlement.Reason;
import dev.codetui.syntax.security.DeviceSessionService;
import org.springframework.beans.factory.annotation.Autowired;
import jakarta.servlet.http.*;
import java.security.Principal;
import java.time.*;
import java.util.*;
import org.springframework.context.annotation.Profile;
import org.springframework.core.env.Environment;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;
import org.springframework.web.server.ResponseStatusException;
import static org.springframework.http.HttpStatus.FORBIDDEN;

@Service @Profile("local")
class LocalManagement {
    final String allowed;
    private final boolean local;
    private final Clock clock;
    private final JdbcTemplate db;
    private final IdentityService identities;
    private final DeviceSessionService devices;

    private final Gateway gateway;

    LocalManagement(Environment env,Optional<Clock> clock,JdbcTemplate db,IdentityService identities,DeviceSessionService devices) {
        this(env,clock,db,identities,devices,null);
    }
    @Autowired
    LocalManagement(Environment env,Optional<Clock> clock,JdbcTemplate db,IdentityService identities,DeviceSessionService devices,Gateway gateway) {
        this.gateway=gateway;
        local=Arrays.equals(env.getActiveProfiles(),new String[]{"local"});
        allowed=IdentityService.localGithub(env);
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
        // A rotated login is still authenticated: offer logout, not the anonymous login action.
        return matchingGrant(session)!=null && listed(LoginController.githubId(session,id))
                && id.equals(identities.owner("github",allowed)) && devices.active(id);
    }
    String operator(HttpServletRequest r,Principal principal) {
        if(!trusted(r) || !authorized(r.getSession(),principal)) throw new ResponseStatusException(FORBIDDEN);
        return "github:"+allowed;
    }

    // Only a completed login creates a generation. Reads (including polls) never mint one.
    synchronized void signedIn(HttpSession session,UUID account) {
        session.removeAttribute("consoleGrant");
        session.removeAttribute("trialQuote");
        session.removeAttribute("profileQuote");
        session.removeAttribute("quickOffer");
        session.removeAttribute("consoleNotice");
        if(local && listed(LoginController.githubId(session,account)) && devices.active(account)) {
            Instant now=clock.instant();
            session.setAttribute("consoleGrant",new Grant(session.getId(),UUID.randomUUID(),now,now));
        }
    }
    private record Grant(String session, UUID id, Instant issued, Instant last) {}
    private Grant matchingGrant(HttpSession session) {
        return session.getAttribute("consoleGrant") instanceof Grant g && session.getId().equals(g.session()) ? g : null;
    }
    private Grant active(HttpSession session,Instant now) {
        Grant g=matchingGrant(session);
        if(g==null) return null; // Binding rotates the ID but still needs the session and pending callback.
        if(now.isBefore(g.last().plusSeconds(1800)) && now.isBefore(g.issued().plus(Duration.ofHours(8)))) return g;
        session.invalidate();
        return null;
    }
    synchronized boolean current(HttpSession session) { return active(session,clock.instant())!=null; }
    synchronized UUID grantId(HttpSession session) {
        return ((Grant)session.getAttribute("consoleGrant")).id();
    }
    // Serialize check + update with lock even for different servlet wrappers of the same session.
    synchronized boolean activity(HttpSession session) {
        Instant now=clock.instant();
        Grant g=active(session,now);
        if(g==null) return false;
        session.setAttribute("consoleGrant",new Grant(g.session(),g.id(),g.issued(),now));
        return true;
    }

    enum AttemptOutcome { NOT_SENT, USED, CAPABILITY_REJECTED, CANCELLED, PLATFORM_ERROR, UNKNOWN,
        UNVERIFIED, UNVERIFIED_USED, UNVERIFIED_CANCELLED, AWAITING_CALLBACK }
    private static <T extends Enum<T>> T known(Class<T> type,String value) {
        if(value==null) return null;
        try { return Enum.valueOf(type,value); }
        catch(IllegalArgumentException unknown) { return null; }
    }
    record Attempt(int ordinal,Instant at,String result,String denied,String tokens,String meter,String yuan,String cached,
                   AttemptOutcome outcome,Reason reason) {
        Attempt(int ordinal,Instant at,String result,String denied,String tokens,String meter,String yuan,String cached) {
            this(ordinal,at,result,denied,tokens,meter,yuan,cached,null,null);
        }
    }
    record Incident(String number,Instant at,String task,String result) {}
    record Stats(long users,long calls,long success,long failures,String points,long running,int waiting,List<Incident> recent) {}

    // One terminal classification per request, before pagination or aggregation. A retry supersedes attempt 1.
    private static final String RESULT_JOIN="""
            left join lateral (
                select outcome,reason,fallback_denied from quota_attempt where request_id=r.id order by ordinal desc limit 1
            ) last_attempt on true
            cross join lateral (select case
                when r.status not in ('USED','RELEASED') or outcome in ('CANCELLED','UNVERIFIED_CANCELLED','AWAITING_CALLBACK','NOT_SENT')
                    or reason='CANCELLED' or (outcome is null and reason='NOT_SENT') then null
                when r.client='ADMIN' and r.trial_valid is not null then r.trial_valid
                when fallback_denied is not null then false
                when outcome in ('USED','UNVERIFIED_USED') or reason='SUCCESS' then true
                when outcome in ('PLATFORM_ERROR','CAPABILITY_REJECTED') or reason in ('STREAM_REJECTED','AUTH','BALANCE',
                    'RATE_LIMIT','REQUEST','PROVIDER','TIMEOUT','TRANSPORT','RESPONSE','MISSING_USAGE','LENGTH','FILTER','OVERFLOW') then false
                when r.status='USED' then true
            end as succeeded) result
            """;

    Stats stats() {
        var start=clock.instant().truncatedTo(java.time.temporal.ChronoUnit.DAYS);
        return db.query("""
                with today as (
                    select r.id,r.account_id,r.created_at,r.task,r.usage,succeeded,reason,outcome
                    from quota_request r
                """+RESULT_JOIN+"""
                    where r.client is distinct from 'ADMIN' and r.created_at>=? and r.created_at<?
                ), totals as (
                    select count(distinct account_id) users,count(*) calls,count(*) filter(where succeeded) successes,
                        count(*) filter(where not succeeded) failures,coalesce(sum(usage),0)::text points,
                        (select count(*) from quota_request where client is distinct from 'ADMIN'
                            and status in ('RESERVED','DISPATCHED','FALLBACK')) running from today
                ), recent as (
                    select left(id::text,8) number,created_at,task,reason,outcome,id from today where not succeeded
                    order by created_at desc,id desc limit 5
                ) select * from totals left join recent on true order by created_at desc,id desc
                """,rs->{
            rs.next();
            List<Incident> recent=new ArrayList<>();
            var stats=new Stats(rs.getLong("users"),rs.getLong("calls"),rs.getLong("successes"),rs.getLong("failures"),
                    rs.getString("points"),rs.getLong("running"),gateway==null?0:gateway.waitingCount(),recent);
            do {
                if(rs.getString("number")!=null) recent.add(new Incident(rs.getString("number"),rs.getTimestamp("created_at").toInstant(),
                        LocalConsole.label(dev.codetui.syntax.ai.Job.Task.values(),rs.getString("task")),
                        LocalConsole.diagnosis(rs.getString("reason"),rs.getString("outcome"))));
            } while(rs.next());
            return stats;
        },java.sql.Timestamp.from(start),java.sql.Timestamp.from(start.plus(Duration.ofDays(1))));
    }
    record Call(String number,Instant at,String client,String task,String status,String points,String held,
                String site,Boolean trialValid,Integer modelVersion,Long priceVersion,List<Attempt> attempts,
                String userRef,String model,String provider,Long queueMs,Long elapsedMs) {}
    enum RequestStatus { RESERVED, DISPATCHED, FALLBACK, USED, CANCELLED, RELEASED, FAILED }
    record Page(List<Call> items,String next) {}

    // Page parents first. One statement keeps late reconciliation and user debit in the same snapshot.
    Page requests(int limit,String cursor) {
        return requests(limit,cursor,null,null,null,48);
    }

    Page requests(int limit,String cursor,String search,dev.codetui.syntax.ai.Job.Task task,RequestStatus filter,int hours) {
        if(hours<1 || hours>48) throw new IllegalArgumentException();
        if(search!=null && search.matches("#[a-fA-F0-9]{1,8}")) search=search.substring(1);
        String statusFilter=filter==RequestStatus.FAILED?null:Objects.toString(filter,null);
        var now=clock.instant();
        var cutoff=java.sql.Timestamp.from(now.minus(Duration.ofHours(hours)));
        // Search only the same short identifiers and frozen labels that are returned. Never join live routes.
        return db.query("""
                with visible as (
                    select r.id,left(r.id::text,8) as number,r.created_at,r.client,r.task,r.status,r.usage,r.points,
                        r.micros,r.trial_valid,r.model_version,r.price_version,r.queue_ms,r.settled_at,
                        left(encode(sha256(uuid_send(r.account_id)),'hex'),12) as user_ref,
                        case when d.model ~ '^[A-Za-z0-9][A-Za-z0-9._:/-]{0,159}$' and d.model !~* '((^|[^a-z0-9])sk-|://)'
                            then d.model end as model,
                        case when d.settings is null and d.model='deepseek-flash' then 'deepseek'
                            when length(label.provider) between 1 and 64 and label.provider !~* '((^|[^a-z0-9])sk-|://|[[:cntrl:]@]|bearer )'
                            then label.provider end as provider
                    from quota_request r left join model_draft d on d.version=coalesce(r.model_version,r.trial_model)
                    cross join lateral (select d.settings::jsonb->>'provider' as provider) label
                """+(filter==RequestStatus.FAILED?RESULT_JOIN+" where not succeeded and ":" where ")+"""
                        r.created_at>? and (r.created_at,sha256(uuid_send(r.id))) < (?,decode(?,'hex'))
                        and (?::text is null or r.task=?) and (?::text is null or r.status=?)
                ), page as (
                    select v.*,(extract(epoch from created_at)*1000000)::bigint::text || ':' ||
                        encode(sha256(uuid_send(id)),'hex') as position_key
                    from visible v cross join (select lower(?::text) as term) f
                    where term is null or strpos(number,term)>0 or strpos(user_ref,term)>0
                        or strpos(lower(model),term)>0 or strpos(lower(provider),term)>0
                    order by created_at desc,sha256(uuid_send(id)) desc limit ?
                )
                select p.*,a.ordinal,a.dispatched_at,a.reason,a.outcome,a.fallback_denied,a.micros as attempt_cap,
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
                    var settled=rs.getTimestamp("settled_at");
                    var first=rs.getTimestamp("dispatched_at");
                    Long elapsed=rs.getInt("ordinal")==1 && settled!=null && first!=null && !settled.before(first)
                            ?Duration.between(first.toInstant(),settled.toInstant()).toMillis():null;
                    calls.add(new Call(rs.getString("number"),rs.getTimestamp("created_at").toInstant(),
                            LocalConsole.label(dev.codetui.syntax.ai.Job.Client.values(),rs.getString("client")),
                            LocalConsole.label(dev.codetui.syntax.ai.Job.Task.values(),rs.getString("task")),
                            open || Set.of("USED","CANCELLED","RELEASED").contains(status)?status:"UNKNOWN",
                            rs.getString("usage"),open?rs.getString("points"):"0",
                            rs.getBigDecimal("site").movePointLeft(6).toPlainString(),rs.getObject("trial_valid",Boolean.class),
                            rs.getObject("model_version",Integer.class),rs.getObject("price_version",Long.class),new ArrayList<>(),
                            rs.getString("user_ref"),rs.getString("model"),rs.getString("provider"),
                            rs.getObject("queue_ms",Long.class),elapsed));
                }
                if(rs.getObject("ordinal")==null) continue;
                String tokens=rs.getObject("input_tokens")==null?null:rs.getString("input_tokens")+" / "+
                        rs.getString("output_tokens")+" / "+rs.getString("hidden_tokens");
                boolean pending=rs.getObject("charged")==null;
                String meter=pending?"HELD":rs.getObject("reconciled_at")==null?"UNKNOWN":"ESTIMATE";
                calls.getLast().attempts.add(new Attempt(rs.getInt("ordinal"),rs.getTimestamp("dispatched_at").toInstant(),
                        LocalConsole.diagnosis(rs.getString("reason"),rs.getString("outcome")),
                        rs.getString("fallback_denied"),tokens,meter,
                        java.math.BigDecimal.valueOf(rs.getLong(pending?"attempt_cap":"charged"),6).toPlainString(),rs.getString("cached_tokens"),
                        known(AttemptOutcome.class,rs.getString("outcome")),known(Reason.class,rs.getString("reason"))));
            }
            return new Page(calls,null);
        },cutoff,cursor==null?java.sql.Timestamp.from(now.plusSeconds(1)):
                java.sql.Timestamp.from(Instant.EPOCH.plus(Long.parseLong(cursor.substring(0,16)),java.time.temporal.ChronoUnit.MICROS)),
                cursor==null?"":cursor.substring(17),Objects.toString(task,null),Objects.toString(task,null),
                statusFilter,statusFilter,search,limit+1);
    }

    Map<String,Object> snapshot() {
        return db.queryForMap("""
                select coalesce(version,0) as version, paused, emergency, preload_paused, scope_epoch as epoch, trial_account, trial_github, site_limit, account_limit, chat_limit, windows,
                       coalesce(used,0) as used, coalesce(reserved,0) as reserved,
                       budget_level(coalesce(used,0)::numeric+coalesce(reserved,0),site_limit) as pressure
                from (select 1) anchor left join quota_active on true left join quota_policy using(version)
                left join quota_limits using(version)
                left join quota_bucket on kind='SITE' and owner='00000000-0000-0000-0000-000000000000'
                    and day=?
                """,java.time.LocalDate.ofInstant(clock.instant(),java.time.ZoneOffset.UTC));
    }
}
