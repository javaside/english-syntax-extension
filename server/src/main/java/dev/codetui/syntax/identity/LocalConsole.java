package dev.codetui.syntax.identity;

import dev.codetui.syntax.ai.OfficialService;
import dev.codetui.syntax.quota.Admission;
import dev.codetui.syntax.security.DeviceSessionService;
import jakarta.servlet.http.*;
import java.io.IOException;
import java.math.BigDecimal;
import java.nio.file.*;
import java.security.*;
import java.time.*;
import java.util.*;
import org.springframework.context.annotation.*;
import org.springframework.core.annotation.Order;
import org.springframework.core.env.Environment;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.security.config.annotation.web.builders.HttpSecurity;
import org.springframework.security.web.SecurityFilterChain;
import org.springframework.security.web.csrf.HttpSessionCsrfTokenRepository;
import org.springframework.stereotype.Controller;
import org.springframework.transaction.support.TransactionTemplate;
import org.springframework.ui.Model;
import org.springframework.web.bind.annotation.*;
import org.springframework.web.server.ResponseStatusException;
import static java.nio.charset.StandardCharsets.US_ASCII;
import static org.springframework.http.HttpStatus.*;

@Controller
@Profile("local")
@RequestMapping("/console")
class LocalConsole {
    private final String allowed;
    private final Path directory;
    private final Clock clock;
    private final JdbcTemplate db;
    private final TransactionTemplate tx;
    private final IdentityService identities;
    private final DeviceSessionService devices;
    private final OfficialService service;
    private final Admission admission;

    LocalConsole(Environment env, Optional<Clock> clock, JdbcTemplate db, TransactionTemplate tx,
                 IdentityService identities, DeviceSessionService devices, OfficialService service, Admission admission) {
        allowed=Arrays.equals(env.getActiveProfiles(),new String[]{"local"}) ? env.getProperty("local-console.github-id","") : "";
        directory=Path.of(env.getProperty("local-console.directory",".real-local"));
        this.clock=clock.orElseGet(Clock::systemUTC);
        this.db=db;
        this.tx=tx;
        this.identities=identities;
        this.devices=devices;
        this.service=service;
        this.admission=admission;
    }

    @Bean @Order(3)
    SecurityFilterChain localManagement(HttpSecurity http) throws Exception {
        return http.securityMatcher("/console").logout(l->l.disable()).requestCache(c->c.disable())
                .exceptionHandling(e->e.authenticationEntryPoint((r,s,f)->s.setStatus(403))
                        .accessDeniedHandler((r,s,f)->s.setStatus(403)))
                .authorizeHttpRequests(a->a.anyRequest().authenticated()).build();
    }

    boolean listed(String github) { return allowed.matches("[1-9][0-9]{0,19}") && allowed.equals(github); }

    // Avoid sendError dispatch to the stateless fallback (which would replace 403 with 401).
    @ExceptionHandler(ResponseStatusException.class)
    void deny(HttpServletResponse response) { response.setStatus(403); }

    private String operator(HttpServletRequest r, Principal principal) {
        String host="127.0.0.1:"+r.getLocalPort();
        var session=r.getSession();
        UUID id=UUID.fromString(principal.getName());
        if (!"127.0.0.1".equals(r.getRemoteAddr()) || !"127.0.0.1".equals(r.getLocalAddr())
                || !host.equals(r.getHeader("Host")) || r.getQueryString()!=null || r.getHeader("Authorization")!=null
                || Collections.list(r.getHeaderNames()).stream().map(h->h.toLowerCase(Locale.ROOT))
                        .anyMatch(h->h.startsWith("x-forwarded-") || h.equals("forwarded"))
                || "POST".equals(r.getMethod()) && !("http://"+host).equals(r.getHeader("Origin"))
                || !listed(LoginController.githubId(session,id)) || !id.equals(identities.owner("github",allowed))
                || !devices.active(id)) throw new ResponseStatusException(FORBIDDEN);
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
    private boolean unlocked(HttpSession session) {
        return session.getAttribute("consoleGrant") instanceof Grant g && session.getId().equals(g.session())
                && clock.instant().isBefore(g.until());
    }

    private static String yuan(long micros) { return BigDecimal.valueOf(micros,6).stripTrailingZeros().toPlainString(); }
    @GetMapping String page(HttpServletRequest r, Principal principal, Model model) {
        HttpSession session=r.getSession();
        synchronized(session) {
            operator(r,principal);
            if(!unlocked(session)) return "unlock";
            model.addAttribute("notice",session.getAttribute("consoleNotice"));
            session.removeAttribute("consoleNotice");
            var values=db.queryForMap("""
                    select coalesce(version,0) as version, paused, preload_paused, site_limit, account_limit, chat_limit,
                           coalesce(used,0) as used, coalesce(reserved,0) as reserved,
                           budget_level(coalesce(used,0)::numeric+coalesce(reserved,0),site_limit) as pressure
                    from (select 1) anchor left join quota_active on true left join quota_policy using(version)
                    left join quota_bucket on kind='SITE' and owner='00000000-0000-0000-0000-000000000000'
                        and day=(now() at time zone 'UTC')::date
                    """);
            model.addAllAttributes(values);
            long version=(long)values.get("version");
            if(version!=0) model.addAttribute("budget",yuan((long)values.get("site_limit")));
            model.addAttribute("spent",yuan((long)values.get("used")));
            model.addAttribute("held",yuan((long)values.get("reserved")));
            model.addAttribute("missing",service.missingSettings());
            model.addAttribute("compatible",version==0 || service.initialized());
            model.addAttribute("redis",admission.reachable());
            return "console";
        }
    }

    private boolean pause(boolean stop,long expected,String operator) {
        if(!stop && (!service.missingSettings().isEmpty() || !admission.reachable())) return false;
        return tx.execute(s->{
            var version=db.queryForList("select version from quota_active for update",Long.class);
            if(version.isEmpty() || !service.initialized()) return false;
            if(!stop && version.getFirst()!=expected) return false;
            db.update("update quota_active set paused=?,preload_paused=?",stop,stop);
            db.update("insert into admin_audit(operator,action,version) values (?,?,?)",operator,stop?"ALL":"OPEN",version.getFirst());
            return true;
        });
    }

    private static String field(HttpServletRequest r,String name) {
        var values=r.getParameterValues(name);
        return values!=null && values.length==1 ? values[0] : "";
    }
    private static long number(HttpServletRequest r,String name) {
        String text=field(r,name);
        if(!text.matches("0|[1-9][0-9]{0,15}")) throw new IllegalArgumentException();
        return Long.parseLong(text);
    }
    @PostMapping(consumes="application/x-www-form-urlencoded")
    String act(HttpServletRequest r,HttpServletResponse response,Principal principal,Model model) {
        HttpSession session=r.getSession();
        synchronized(session) {
            String operator=operator(r,principal);
            String action=field(r,"action");
            if(action.equals("verify")) {
                if(!consume(field(r,"code"))) return problem(response,model,403,"口令错误、已用或过期，请重新生成。");
                r.changeSessionId();
                new HttpSessionCsrfTokenRepository().saveToken(null,r,response);
                session.setAttribute("consoleGrant",new Grant(session.getId(),clock.instant().plusSeconds(300)));
                session.setAttribute("consoleNotice","已验证，5 分钟后自动锁定。");
                return "redirect:/console";
            }
            if(!unlocked(session)) return problem(response,model,403,"控制台已锁定，请重新验证。");
            if(action.equals("lock")) {
                session.removeAttribute("consoleGrant");
                return "redirect:/account";
            }
            boolean changed;
            String message;
            try {
                if(!action.equals("pause") && !field(r,"confirm").equals("yes")) throw new IllegalArgumentException();
                switch(action) {
                    case "pause" -> { changed=pause(true,0,operator); message="已暂停新派发。"; }
                    case "open" -> { changed=pause(false,number(r,"version"),operator); message="已允许付费请求，仍受预算和限流约束。"; }
                    case "budget" -> {
                        long version=number(r,"version"), points=number(r,"points"), chat=number(r,"chat");
                        String site=field(r,"site");
                        if(!site.matches("(0|[1-9][0-9]{0,8})([.][0-9]{1,6})?")) throw new IllegalArgumentException();
                        long micros=new BigDecimal(site).movePointRight(6).longValueExact();
                        changed=version==0 ? service.initialize(micros,points,chat,operator)
                                : service.changeBudget(version,micros,points,chat,operator);
                        message=version==0 ? "已创建预算，仍为暂停。核对后再启用。" : "日上限已调整，今日用量和启停状态未变。";
                    }
                    default -> throw new IllegalArgumentException();
                }
            } catch(IllegalArgumentException invalid) {
                return problem(response,model,400,"请确认风险并填写正数。金额最多 9 位整数、6 位小数；积分最多 16 位整数，追问不超过总积分。");
            } catch(ResponseStatusException unavailable) {
                return problem(response,model,503,"配置不完整或 Redis 不可达，未保存。请检查配置并重试。");
            }
            if(!changed) return problem(response,model,409,"未更改。请刷新核对配置、Redis 和预算版本；策略冲突时请检查是否使用独立本机库。");
            session.setAttribute("consoleNotice",message);
            return "redirect:/console";
        }
    }
    private String problem(HttpServletResponse response,Model model,int status,String reason) {
        response.setStatus(status);
        model.addAttribute("problem",reason);
        return "unlock";
    }
}
