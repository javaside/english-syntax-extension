package dev.codetui.syntax.identity;

import jakarta.servlet.http.*;
import java.security.Principal;
import org.springframework.context.annotation.*;
import org.springframework.core.annotation.Order;
import org.springframework.http.HttpMethod;
import org.springframework.security.config.annotation.web.builders.HttpSecurity;
import org.springframework.security.web.SecurityFilterChain;
import org.springframework.stereotype.Controller;
import org.springframework.web.bind.annotation.*;
import org.springframework.web.server.ResponseStatusException;

@Controller
@Profile("local")
@RequestMapping("/console")
class LocalConsole {
    private final LocalManagement management;

    LocalConsole(LocalManagement management) {
        this.management=management;
    }

    @Bean @Order(3)
    SecurityFilterChain localConsoleSecurity(HttpSecurity http) throws Exception {
        return http.securityMatcher("/console").logout(l->l.disable()).requestCache(c->c.disable())
                .exceptionHandling(e->e.authenticationEntryPoint((r,s,f)->s.setStatus(403))
                        .accessDeniedHandler((r,s,f)->s.setStatus(403)))
                .authorizeHttpRequests(a->a.requestMatchers(HttpMethod.GET,"/console").authenticated()
                        .anyRequest().denyAll()).build();
    }

    boolean operator(HttpServletRequest r,Principal user) {
        return management.trusted(r) && management.authorized(r.getSession(),user);
    }

    // Avoid sendError dispatch to the stateless fallback (which would replace 403 with 401).
    @ExceptionHandler(ResponseStatusException.class)
    void deny(HttpServletResponse response) { response.setStatus(403); }

    @GetMapping void page(HttpServletRequest r, Principal principal, HttpServletResponse response) {
        HttpSession session=r.getSession();
        synchronized(session) {
            management.operator(r,principal);
            management.current(session); // Invalidate expired grants without refreshing activity.
            response.setStatus(HttpServletResponse.SC_FOUND);
            response.setHeader("Location","/manage");
        }
    }

    static String label(Enum<?>[] values,String raw) {
        for(var value:values) if(value.name().equals(raw)) return value.name();
        return "未知";
    }

    static String diagnosis(String reason,String outcome) {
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
            case AUTH -> "供应商拒绝授权，请核对模型密钥和权限";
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
}
