package dev.codetui.syntax.admin;

import jakarta.servlet.http.*;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.context.annotation.*;
import org.springframework.core.annotation.Order;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.http.HttpMethod;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.security.authorization.AuthorizationDecision;
import org.springframework.security.config.annotation.web.builders.HttpSecurity;
import org.springframework.security.crypto.bcrypt.BCryptPasswordEncoder;
import org.springframework.security.web.SecurityFilterChain;
import org.springframework.security.web.context.NullSecurityContextRepository;
import org.springframework.web.server.ResponseStatusException;
import java.nio.charset.StandardCharsets;
import java.security.*;
import java.security.cert.X509Certificate;
import java.time.Duration;
import java.util.HexFormat;
import static org.springframework.http.HttpStatus.FORBIDDEN;

@Configuration(proxyBeanMethods=false)
class AdminSecurity {
    private static final String COOKIE="__Host-admin";
    private static final Duration LIFE=Duration.ofMinutes(10);
    private final SecureRandom random=new SecureRandom();
    private final String peer, fingerprint, hash;
    final String operator;
    private final StringRedisTemplate redis;
    private final JdbcTemplate db;

    AdminSecurity(@Value("${admin.peer:}") String peer,@Value("${admin.operator:}") String operator,
                  @Value("${admin.cert-sha256:}") String fingerprint,@Value("${admin.password-hash:}") String hash,
                  StringRedisTemplate redis,JdbcTemplate db) {
        this.peer=peer;
        this.operator=operator;
        this.fingerprint=fingerprint;
        this.hash=hash;
        this.redis=redis;
        this.db=db;
    }

    @Bean @Order(2)
    SecurityFilterChain management(HttpSecurity http) throws Exception {
        return http.securityMatcher("/admin/login","/admin/logout","/admin/usage","/admin/pause","/admin/policies",
                        "/admin/devices/*/revoke","/admin/accounts/*/disable")
                .securityContext(c->c.securityContextRepository(new NullSecurityContextRepository()))
                .logout(l->l.disable()).requestCache(c->c.disable())
                .exceptionHandling(e->e.authenticationEntryPoint((r,s,x)->s.setStatus(403)))
                .authorizeHttpRequests(a->a
                        .requestMatchers("/admin/login").access((auth,c)->new AuthorizationDecision(trusted(c.getRequest())))
                        .requestMatchers(HttpMethod.GET,"/admin/usage").access((auth,c)->new AuthorizationDecision(valid(c.getRequest())))
                        .requestMatchers(HttpMethod.POST,"/admin/**").access((auth,c)->new AuthorizationDecision(valid(c.getRequest())))
                        .anyRequest().denyAll()).build();
    }

    private static String sha(byte[] bytes) {
        try { return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(bytes)); }
        catch(NoSuchAlgorithmException impossible) { throw new IllegalStateException(impossible); }
    }

    // Only a TLS connector's verified certificate attribute. Never accept forwarded certificate/IP headers.
    private boolean trusted(HttpServletRequest r) {
        if(!r.isSecure() || !operator.matches("[A-Za-z0-9._-]{1,64}") || hash.isBlank() || peer.isBlank()
                || !peer.equals(r.getRemoteAddr()) || r.getHeader("Authorization")!=null || r.getQueryString()!=null
                || !(r.getAttribute("jakarta.servlet.request.X509Certificate") instanceof X509Certificate[] chain)
                || chain.length==0) return false;
        try { return fingerprint.equals(sha(chain[0].getEncoded())); }
        catch(GeneralSecurityException e) { return false; }
    }

    private String key(String token) { return "admin:session:"+sha(token.getBytes(StandardCharsets.US_ASCII)); }
    private String session(HttpServletRequest r) {
        if(r.getCookies()!=null) for(var cookie:r.getCookies())
            if(COOKIE.equals(cookie.getName()) && cookie.getValue().matches("[0-9a-f]{64}")) return key(cookie.getValue());
        return null;
    }
    private boolean valid(HttpServletRequest r) {
        String key=session(r);
        return trusted(r) && key!=null && operator.equals(redis.opsForValue().get(key));
    }

    private void cookie(HttpServletResponse response,String value,int seconds) {
        Cookie cookie=new Cookie(COOKIE,value);
        cookie.setSecure(true);
        cookie.setHttpOnly(true);
        cookie.setPath("/");
        cookie.setAttribute("SameSite","Strict");
        cookie.setMaxAge(seconds);
        response.addCookie(cookie);
    }

    void login(String password,HttpServletRequest request,HttpServletResponse response) {
        String key="admin:attempt:"+operator+":"+(System.currentTimeMillis()/60000);
        Long attempts=redis.opsForValue().increment(key);
        redis.expire(key,Duration.ofMinutes(2));
        if(attempts==null || attempts>5 || password.isBlank() || password.getBytes(StandardCharsets.UTF_8).length>72
                || !new BCryptPasswordEncoder().matches(password,hash)) {
            db.update("insert into security_event(event) values ('DENIED')");
            throw new ResponseStatusException(FORBIDDEN);
        }
        redis.delete(key);
        db.update("insert into security_event(event) values ('LOGIN')");
        String old=session(request);
        if(old!=null) redis.delete(old);
        byte[] bytes=new byte[32];
        random.nextBytes(bytes);
        String token=HexFormat.of().formatHex(bytes);
        redis.opsForValue().set(key(token),operator,LIFE);
        cookie(response,token,(int)LIFE.toSeconds());
    }
    void logout(HttpServletRequest request,HttpServletResponse response) {
        redis.delete(session(request));
        cookie(response,"",0);
        db.update("insert into security_event(event) values ('LOGOUT')");
    }
}
