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
    private final LocalManagement management;
    private final Clock clock;
    private final JdbcTemplate db;
    private final TransactionTemplate tx;
    private final OfficialService service;
    private final Admission admission;

    LocalConsole(LocalManagement management, Optional<Clock> clock, JdbcTemplate db, TransactionTemplate tx,
                 OfficialService service, Admission admission) {
        this.management=management;
        allowed=management.allowed;
        this.clock=clock.orElseGet(Clock::systemUTC);
        this.db=db;
        this.tx=tx;
        this.service=service;
        this.admission=admission;
    }

    @Bean @Order(3)
    SecurityFilterChain localConsoleSecurity(HttpSecurity http) throws Exception {
        return http.securityMatcher("/console").logout(l->l.disable()).requestCache(c->c.disable())
                .exceptionHandling(e->e.authenticationEntryPoint((r,s,f)->s.setStatus(403))
                        .accessDeniedHandler((r,s,f)->s.setStatus(403)))
                .authorizeHttpRequests(a->a.anyRequest().authenticated()).build();
    }

    boolean listed(String github) { return management.listed(github); }
    boolean localSetup() { return management.localSetup(); }
    boolean bootstrap() { return management.bootstrap(); }

    // Avoid sendError dispatch to the stateless fallback (which would replace 403 with 401).
    @ExceptionHandler(ResponseStatusException.class)
    void deny(HttpServletResponse response) { response.setStatus(403); }

    private static String yuan(long micros) { return BigDecimal.valueOf(micros,6).stripTrailingZeros().toPlainString(); }
    @GetMapping String page(HttpServletRequest r, Principal principal, Model model) {
        HttpSession session=r.getSession();
        synchronized(session) {
            management.operator(r,principal);
            if(!management.unlocked(session)) return "unlock";
            model.addAttribute("notice",session.getAttribute("consoleNotice"));
            session.removeAttribute("consoleNotice");
            var values=management.snapshot();
            model.addAttribute("scope",values.get("trial_account")==null ? "已向所有授权账号开放" :
                    UUID.fromString(principal.getName()).equals(values.get("trial_account")) && allowed.equals(values.get("trial_github"))
                            ? "仅本人试用" : "试用身份已变化，请暂停后重新确认");
            model.addAllAttributes(values);
            long version=(long)values.get("version");
            if(version!=0) model.addAttribute("budget",yuan((long)values.get("site_limit")));
            model.addAttribute("spent",yuan((long)values.get("used")));
            model.addAttribute("held",yuan((long)values.get("reserved")));
            model.addAttribute("missing",service.missingSettings());
            model.addAttribute("compatible",version==0 || service.initialized());
            model.addAttribute("redis",admission.reachable());
            model.addAttribute("attempts",recentAttempts());
            return "console";
        }
    }

    record Dispatch(String time,String source,String number,String result,String units,String cost) {}

    private List<Dispatch> recentAttempts() {
        return db.query("""
                select a.dispatched_at,r.task,r.client,left(r.id::text,8) as request_no,
                       left(a.id::text,8) as attempt_no,a.ordinal,a.reason,a.fallback_denied,
                       a.outcome,a.input_tokens,a.output_tokens,a.hidden_tokens,a.micros,a.charged,a.reconciled_at
                from quota_attempt a join quota_request r on r.id=a.request_id
                where a.dispatched_at>?
                order by a.dispatched_at desc,a.request_id,a.ordinal desc limit 30
                """,(r,i)-> {
            String source=label(dev.codetui.syntax.ai.Job.Client.values(),r.getString("client"))+" · "
                    +label(dev.codetui.syntax.ai.Job.Task.values(),r.getString("task"));
            String number=r.getString("request_no")+"… / "+(r.getInt("ordinal")==1?"首派 ":"降级 ")+r.getString("attempt_no")+"…";
            String result=diagnosis(r.getString("reason"),r.getString("outcome"));
            result+=switch(r.getString("fallback_denied")) {
                case "ACCESS" -> "；降级未派发，请重新授权设备";
                case "POLICY" -> "；降级未派发，请检查预算、暂停状态及试用范围";
                case null, default -> "";
            };
            String units=r.getObject("input_tokens")==null ? "无明细" :
                    r.getLong("input_tokens")+" / "+r.getLong("output_tokens")+" / "+r.getLong("hidden_tokens");
            String cost=r.getTimestamp("reconciled_at")==null || r.getObject("charged")==null
                    ? "费用未知，按上界预留（非实扣） "+yuan(r.getLong("micros")) : "估算 "+yuan(r.getLong("charged"));
            return new Dispatch(r.getTimestamp("dispatched_at").toInstant().toString(),source,number,result,units,cost);
        },java.sql.Timestamp.from(clock.instant().minus(Duration.ofHours(48))));
    }

    private static String label(Enum<?>[] values,String raw) {
        for(var value:values) if(value.name().equals(raw)) return value.name();
        return "未知";
    }

    private static String diagnosis(String reason,String outcome) {
        if(reason==null) return switch(outcome) {
            case null -> "派发中，请刷新";
            case "AWAITING_CALLBACK" -> "等待回调，请刷新";
            case "USED", "UNVERIFIED_USED" -> "供应商已返回";
            case "CANCELLED", "UNVERIFIED_CANCELLED" -> "已取消，请检查客户端连接";
            case "CAPABILITY_REJECTED" -> "流式被拒，请核对降级记录";
            case "NOT_SENT" -> "未发送，请检查服务状态";
            default -> "原因未知，请核对供应商记录";
        };
        return switch(dev.codetui.syntax.quota.Settlement.Reason.valueOf(reason)) {
            case SUCCESS -> "供应商已返回";
            case STREAM_REJECTED -> "流式被拒，请核对降级记录";
            case CANCELLED -> "已取消，请检查客户端连接";
            case NOT_SENT -> "未发送，请检查服务状态";
            case AUTH -> "供应商拒绝授权，请在终端核对密钥和权限";
            case BALANCE -> "余额不足，请核对供应商账户";
            case RATE_LIMIT -> "供应商限流，请稍后重试";
            case REQUEST -> "请求被拒，请核对模型配置和参数";
            case PROVIDER -> "供应商异常，请检查服务状态";
            case TIMEOUT -> "超时，请检查网络或缩短输入";
            case TRANSPORT -> "连接失败，请检查网络";
            case RESPONSE -> "响应异常或中断，请核对供应商记录";
            case MISSING_USAGE -> "缺少用量，请核对供应商账单";
            case LENGTH, OVERFLOW -> "输出超限或编码异常，请缩短输入";
            case FILTER -> "内容被过滤，请检查输入";
            case UNKNOWN -> "结果未知，请核对供应商记录";
        };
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
            String operator=management.operator(r,principal);
            String action=field(r,"action");
            if(action.equals("verify")) {
                if(!management.verify(r,response)) return problem(response,model,403,"口令错误、已用或过期，请重新生成。");
                session.setAttribute("consoleNotice","已验证，5 分钟后自动锁定。");
                return "redirect:/console";
            }
            if(!management.unlocked(session)) return problem(response,model,403,"控制台已锁定，请重新验证。");
            if(action.equals("lock")) {
                management.lock(session);
                return "redirect:/account";
            }
            boolean changed;
            String message;
            try {
                if(!action.equals("pause") && !field(r,"confirm").equals("yes")) throw new IllegalArgumentException();
                switch(action) {
                    case "pause", "trial", "open" -> {
                        boolean stop=action.equals("pause");
                        var mode=stop ? OfficialService.Access.ALL : action.equals("trial") ? OfficialService.Access.TRIAL : OfficialService.Access.OPEN;
                        changed=service.switchAccess(mode,stop?0:number(r,"version"),stop?0:number(r,"epoch"),
                                UUID.fromString(principal.getName()),allowed);
                        message=switch(mode) {
                            case ALL -> "已暂停新派发。";
                            case TRIAL -> "已开启仅本人试用。";
                            case OPEN -> "已向所有授权账号开放付费请求。";
                        };
                    }
                    case "budget" -> {
                        long version=number(r,"version"), points=number(r,"points"), chat=number(r,"chat");
                        String site=field(r,"site");
                        if(!site.matches("(0|[1-9][0-9]{0,8})([.][0-9]{1,6})?")) throw new IllegalArgumentException();
                        long micros=new BigDecimal(site).movePointRight(6).longValueExact();
                        changed=tx.execute(s->{
                            db.execute("lock table quota_active in share row exclusive mode");
                            if(!IdentityService.lockGithub(db,UUID.fromString(principal.getName()),allowed)) return false;
                            return version==0 ? service.initialize(micros,points,chat,operator)
                                    : service.changeBudget(version,micros,points,chat,operator);
                        });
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
