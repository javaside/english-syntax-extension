package dev.codetui.syntax.identity;

import dev.codetui.syntax.ai.OfficialService;
import dev.codetui.syntax.quota.Admission;
import jakarta.servlet.http.*;
import java.io.IOException;
import java.math.BigDecimal;
import java.nio.file.Path;
import java.security.Principal;
import java.util.Map;
import org.springframework.context.annotation.*;
import org.springframework.core.annotation.Order;
import org.springframework.http.*;
import org.springframework.security.config.annotation.web.builders.HttpSecurity;
import org.springframework.security.web.SecurityFilterChain;
import org.springframework.security.web.csrf.CsrfToken;
import org.springframework.web.bind.annotation.*;

@RestController @Profile("local")
class ManagementApi {
    private static final String API="/api/admin/v1/";
    private static final String FORM=MediaType.APPLICATION_FORM_URLENCODED_VALUE;
    private final LocalManagement management;
    private final LoginController login;
    private final GithubLogin github;
    private final OfficialService official;
    private final Admission admission;
    private final dev.codetui.syntax.ai.ModelDrafts drafts;
    private final PortalFiles files=new PortalFiles(Path.of("").toAbsolutePath());

    ManagementApi(LocalManagement management,LoginController login,GithubLogin github,OfficialService official,Admission admission,
                  dev.codetui.syntax.ai.ModelDrafts drafts) {
        this.drafts=drafts;
        this.management=management;
        this.login=login;
        this.github=github;
        this.official=official;
        this.admission=admission;
    }

    @Bean @Order(4)
    SecurityFilterChain portal(HttpSecurity http) throws Exception {
        return http.securityMatcher("/manage","/manage/**",API+"**")
                .logout(l->l.disable()).requestCache(c->c.disable())
                .exceptionHandling(e->e.accessDeniedHandler((r,s,f)->{
                    // Reject the stale form; only a trusted document navigation gets a fresh GET.
                    if(f instanceof org.springframework.security.web.csrf.CsrfException && "POST".equals(r.getMethod())
                            && (API+"login").equals(r.getRequestURI()) && FORM.equalsIgnoreCase(r.getContentType())
                            && "navigate".equals(r.getHeader("Sec-Fetch-Mode")) && "document".equals(r.getHeader("Sec-Fetch-Dest"))
                            && management.trusted(r)) {
                        s.setStatus(303);
                        s.setHeader("Location","/manage/#login-expired");
                        return;
                    }
                    s.setStatus(403);
                    s.setContentType("application/json");
                    s.getWriter().write("{\"error\":\"REQUEST_DENIED\"}");
                }))
                .authorizeHttpRequests(a->a
                    .requestMatchers(HttpMethod.GET,"/manage","/manage/","/manage/models","/manage/assets/*",API+"session",API+"overview").permitAll()
                    .requestMatchers(HttpMethod.POST,API+"login",API+"verify",API+"lock",API+"logout").permitAll()
                    .requestMatchers(HttpMethod.GET,API+"models").permitAll()
                    .requestMatchers(HttpMethod.POST,API+"models",API+"models/deepseek-flash/rotate").permitAll()
                    .anyRequest().denyAll()).build();
    }

    @GetMapping(API+"models")
    ResponseEntity<?> models(HttpServletRequest r,Principal principal) {
        return modelRequest(r,principal,false);
    }
    @PostMapping(value={API+"models",API+"models/deepseek-flash/rotate"},consumes=FORM)
    ResponseEntity<?> save(HttpServletRequest r,Principal principal) {
        return modelRequest(r,principal,true);
    }
    private ResponseEntity<?> modelRequest(HttpServletRequest r,Principal principal,boolean write) {
        if(!management.trusted(r)) return denied();
        var session=r.getSession();
        synchronized(session) {
            var state=stage(session,principal);
            if(state!=Stage.READY) return ResponseEntity.status(state.status).body(Map.of("stage",state));
            if(!write) return ResponseEntity.ok(drafts.metadata());
            var fields=r.getParameterMap();
            if(!fields.keySet().equals(java.util.Set.of("provider","model","version","apiKey"))
                    || fields.values().stream().anyMatch(values->values.length!=1))
                return ResponseEntity.badRequest().body(Map.of("error","INVALID_MODEL"));
            var result=drafts.save(r.getRequestURI().endsWith("/rotate"),r.getParameter("provider"),
                    r.getParameter("model"),r.getParameter("version"),r.getParameter("apiKey"),"github:"+management.allowed);
            if(result.error()==null) return ResponseEntity.ok(result.data());
            int status=switch(result.error()) {
                case INVALID_MODEL -> 400;
                case VERSION_CONFLICT -> 409;
                case MASTER_UNAVAILABLE -> 503;
            };
            return ResponseEntity.status(status).body(Map.of("error",result.error()));
        }
    }

    @GetMapping({"/manage","/manage/","/manage/models","/manage/assets/{asset}"})
    ResponseEntity<?> portalFile(HttpServletRequest r,@PathVariable(name="asset",required=false) String asset) {
        if(!management.trusted(r)) return denied();
        try {
            var bytes=files.read(asset);
            String type=asset==null ? "text/html;charset=UTF-8" : switch(asset.substring(asset.lastIndexOf('.')+1)) {
                case "js" -> "text/javascript";
                case "css" -> "text/css";
                case "woff2" -> "font/woff2";
                case "svg" -> "image/svg+xml";
                default -> "image/"+asset.substring(asset.lastIndexOf('.')+1);
            };
            return ResponseEntity.ok().header("Content-Security-Policy","default-src 'self'; object-src 'none'; base-uri 'none'; frame-ancestors 'none'")
                    .contentType(MediaType.parseMediaType(type)).body(bytes);
        } catch(IOException absent) {
            return ResponseEntity.status(404).body(Map.of("error","PORTAL_NOT_BUILT"));
        }
    }

    private enum Stage {
        SIGN_IN_REQUIRED(401,"LOGIN"),FORBIDDEN(403,"LOGOUT"),VERIFY_REQUIRED(403,"VERIFY"),READY(200,"OVERVIEW");
        final int status;
        final String next;
        Stage(int status,String next) { this.status=status; this.next=next; }
    }
    private Stage stage(HttpSession session,Principal principal) {
        if(principal==null) return Stage.SIGN_IN_REQUIRED;
        if(!management.authorized(session,principal)) return Stage.FORBIDDEN;
        return management.unlocked(session) ? Stage.READY : Stage.VERIFY_REQUIRED;
    }
    private ResponseEntity<?> denied() {
        return ResponseEntity.status(403).body(Map.of("error","REQUEST_DENIED"));
    }
    @ExceptionHandler(org.springframework.dao.DataAccessException.class)
    ResponseEntity<?> unavailable() {
        return ResponseEntity.status(503).body(Map.of("error","DATABASE_UNAVAILABLE"));
    }
    @GetMapping(API+"session")
    ResponseEntity<?> session(HttpServletRequest r,Principal principal,CsrfToken token) {
        if(!management.trusted(r)) return denied();
        var session=r.getSession();
        synchronized(session) {
            var state=stage(session,principal);
            return ResponseEntity.status(state.status).body(Map.of("stage",state,"csrfToken",token.getToken(),
                    "nextAction",state==Stage.SIGN_IN_REQUIRED && !github.enabled() ? "CONFIGURE_LOGIN" : state.next));
        }
    }
    @PostMapping(value=API+"login",consumes=FORM)
    ResponseEntity<?> login(HttpServletRequest r,HttpServletResponse s,Principal principal) {
        if(!management.trusted(r) || principal!=null) return denied();
        login.begin(r,s,true);
        return s.getStatus()==302 ? null : denied();
    }
    @PostMapping(value=API+"logout",consumes=FORM)
    ResponseEntity<?> logout(HttpServletRequest r,Principal principal) {
        if(!management.trusted(r) || principal==null) return denied();
        var session=r.getSession();
        synchronized(session) { session.invalidate(); }
        return ResponseEntity.ok(Map.of("stage",Stage.SIGN_IN_REQUIRED));
    }
    @PostMapping(value=API+"verify",consumes=FORM)
    ResponseEntity<?> verify(HttpServletRequest r,HttpServletResponse s,Principal principal) {
        if(!management.trusted(r)) return denied();
        var session=r.getSession();
        synchronized(session) {
            if(stage(session,principal)!=Stage.VERIFY_REQUIRED) return denied();
            if(!management.verify(r,s)) return ResponseEntity.status(403).body(Map.of("error","INVALID_CODE"));
            return ResponseEntity.ok(Map.of("stage",Stage.READY));
        }
    }
    @PostMapping(value=API+"lock",consumes=FORM)
    ResponseEntity<?> lock(HttpServletRequest r,Principal principal) {
        if(!management.trusted(r)) return denied();
        var session=r.getSession();
        synchronized(session) {
            if(stage(session,principal)!=Stage.READY) return denied();
            management.lock(session);
            return ResponseEntity.ok(Map.of("stage",Stage.VERIFY_REQUIRED));
        }
    }

    private record Budget(String unit,String used,String reserved,String limit) {}
    private static String yuan(Object amount) {
        return amount==null ? null : BigDecimal.valueOf((Long)amount,6).toPlainString();
    }
    @GetMapping(API+"overview")
    ResponseEntity<?> overview(HttpServletRequest r,Principal principal) {
        if(!management.trusted(r)) return denied();
        var session=r.getSession();
        synchronized(session) {
            var state=stage(session,principal);
            if(state!=Stage.READY) return ResponseEntity.status(state.status).body(Map.of("stage",state));
            var row=management.snapshot();
            String scope=!Boolean.FALSE.equals(row.get("paused")) ? "PAUSED" : row.get("trial_account")==null ? "OPEN" :
                    management.ownTrial(row,principal) ? "TRIAL" : "TRIAL_UNAVAILABLE";
            String policy=row.get("site_limit")==null ? "MISSING" : official.initialized() ? "CONFIGURED" : "INCOMPATIBLE";
            var missing=official.missingSettings();
            boolean model=missing.stream().noneMatch(k->k.startsWith("official."));
            boolean redis=admission.reachable();
            boolean limits=admission.configured(),digest=!missing.contains("quota.digest-key");
            String next=!redis ? "CHECK_REDIS" : !model ? "SET_MODEL" : !digest ? "CHECK_LEDGER" :
                    !limits || !policy.equals("CONFIGURED") ? "SET_POLICY" : "RUN_TEST";
            var checks=Map.of("database","AVAILABLE","redis",redis?"AVAILABLE":"UNAVAILABLE","trial","NOT_RUN",
                    "model",model?"CONFIGURED":drafts.metadata().version()>0?"DRAFT":"MISSING","policy",policy,"limits",limits?"CONFIGURED":"MISSING",
                    "ledger",digest?"CONFIGURED":"MISSING");
            var budget=new Budget("CNY",yuan(row.get("used")),yuan(row.get("reserved")),yuan(row.get("site_limit")));
            return ResponseEntity.ok(Map.of("scope",scope,"checks",checks,"nextAction",next,"budget",budget));
        }
    }
}
