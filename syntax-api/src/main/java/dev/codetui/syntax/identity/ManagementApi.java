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
    private final dev.codetui.syntax.ai.AdminTrial trials;
    private final PortalFiles files=new PortalFiles(Path.of("").toAbsolutePath());

    private final LocalKeyBootstrap bootstrap;
    private final dev.codetui.syntax.ai.ManagedProfiles profiles;
    ManagementApi(dev.codetui.syntax.ai.ManagedProfiles profiles,LocalKeyBootstrap bootstrap,LocalManagement management,LoginController login,GithubLogin github,OfficialService official,Admission admission,
                  dev.codetui.syntax.ai.ModelDrafts drafts,dev.codetui.syntax.ai.AdminTrial trials) {
        this.profiles=profiles;
        this.bootstrap=bootstrap;
        this.trials=trials;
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
                    .requestMatchers(HttpMethod.GET,"/manage","/manage/","/manage/models","/manage/quota","/manage/test","/manage/requests","/manage/assets/*",API+"session",API+"overview").permitAll()
                    .requestMatchers(HttpMethod.POST,API+"login",API+"activity",API+"logout").permitAll()
                    .requestMatchers(HttpMethod.GET,API+"requests",API+"models",API+"quota").permitAll()
                    .requestMatchers(HttpMethod.GET,API+"profiles",API+"routes").permitAll()
                    .requestMatchers(HttpMethod.POST,API+"profiles",API+"profiles/check",API+"profiles/trial",API+"routes").permitAll()
                    .requestMatchers(HttpMethod.POST,API+"profiles/quick-check",API+"profiles/activate").permitAll()
                    .requestMatchers(HttpMethod.PUT,API+"quota").permitAll()
                    .requestMatchers(HttpMethod.POST,API+"scope",API+"models/deepseek-flash/check",API+"models/deepseek-flash/trial").permitAll()
                    .requestMatchers(HttpMethod.POST,API+"models",API+"models/initialize",API+"models/deepseek-flash/rotate").permitAll()
                    .anyRequest().denyAll()).build();
    }

    @PostMapping(value={API+"models/deepseek-flash/check",API+"models/deepseek-flash/trial",API+"profiles/check",API+"profiles/trial"},consumes=FORM)
    ResponseEntity<?> test(HttpServletRequest r,Principal principal) {
        if(!management.trusted(r)) return denied();
        var session=r.getSession();
        try {
            dev.codetui.syntax.ai.AdminTrial.Quote q;
            synchronized(session) {
                var state=stage(session,principal);
                if(state!=Stage.READY) return ResponseEntity.status(state.status).body(Map.of("stage",state));
                var fields=r.getParameterMap();
                boolean managed=r.getRequestURI().startsWith(API+"profiles/");
                require(r.getQueryString()==null && fields.values().stream().allMatch(v->v.length==1));
                String attribute=managed?"profileQuote":"trialQuote";
                if(r.getRequestURI().endsWith("/check")) {
                    require(managed?fields.keySet().equals(java.util.Set.of("id","version")):fields.isEmpty());
                    session.removeAttribute(attribute);
                    q=managed?trials.check(Math.toIntExact(number(r,"id")),Math.toIntExact(number(r,"version"))):trials.check();
                    session.setAttribute(attribute,q);
                    return ResponseEntity.ok(managed?q:Map.of("key",q.key(),"maxMicros",q.maxMicros()));
                }
                require(fields.keySet().equals(java.util.Set.of("key","confirmMicros","text")));
                q=(dev.codetui.syntax.ai.AdminTrial.Quote)session.getAttribute(attribute);
                if(q==null || !q.key().toString().equals(r.getParameter("key"))) return ResponseEntity.status(409).body(Map.of("error","CHECK_AGAIN"));
                require(number(r,"confirmMicros")==q.maxMicros());
                session.removeAttribute(attribute);
            }
            String grant=session.getId();
            return ResponseEntity.ok(trials.run(java.util.UUID.fromString(principal.getName()),r.getRemoteAddr(),q,r.getParameter("text"),()->{
                synchronized(session) { return grant.equals(session.getId()) && stage(session,principal)==Stage.READY; }
            }));
        } catch(org.springframework.web.server.ResponseStatusException failure) {
            return ResponseEntity.status(failure.getStatusCode()).body(Map.of("error",failure.getReason()));
        } catch(IllegalArgumentException | ArithmeticException invalid) {
            return ResponseEntity.badRequest().body(Map.of("error","INVALID_TRIAL"));
        } catch(org.springframework.dao.DuplicateKeyException busy) {
            return ResponseEntity.status(409).body(Map.of("error","BUSY"));
        } catch(IllegalStateException expired) { return denied(); }
    }
    private record Pending(java.util.UUID grant,java.util.UUID account,long issued,dev.codetui.syntax.ai.AdminTrial.Quick offer) {}
    @PostMapping(value={API+"profiles/quick-check",API+"profiles/activate"},consumes=FORM)
    ResponseEntity<?> quick(HttpServletRequest r,Principal principal) {
        if(!management.trusted(r)) return denied();
        var session=r.getSession();
        try {
            Pending pending;
            OfficialService.Access scope;
            synchronized(session) {
                var state=stage(session,principal);
                if(state!=Stage.READY) return ResponseEntity.status(state.status).body(Map.of("stage",state));
                if(!session.getId().equals(r.getRequestedSessionId())) return denied();
                var account=java.util.UUID.fromString(principal.getName());
                var grant=management.grantId(session);
                var fields=r.getParameterMap();
                require(fields.values().stream().allMatch(v->v.length==1));
                if(r.getRequestURI().endsWith("/quick-check")) {
                    session.removeAttribute("quickOffer");
                    boolean custom=fields.containsKey("siteMicros");
                    require(fields.keySet().equals(custom?java.util.Set.of("id","version","siteMicros"):java.util.Set.of("id","version")));
                    var offer=trials.quick(account,Math.toIntExact(number(r,"id")),Math.toIntExact(number(r,"version")),custom?number(r,"siteMicros"):null);
                    session.setAttribute("quickOffer",new Pending(grant,account,System.nanoTime(),offer));
                    return ResponseEntity.ok(offer);
                }
                require(fields.keySet().equals(java.util.Set.of("key","confirmMicros","siteMicros","policy","overrides","scope")));
                pending=(Pending)session.getAttribute("quickOffer");
                if(pending==null || !pending.grant.equals(grant) || !pending.account.equals(account)
                        || System.nanoTime()-pending.issued>=300_000_000_000L || !pending.offer.key().toString().equals(r.getParameter("key")))
                    return ResponseEntity.status(409).body(Map.of("error","CHECK_AGAIN"));
                var q=pending.offer;
                require(number(r,"confirmMicros")==q.maxMicros() && number(r,"siteMicros")==q.siteMicros()
                        && (q.initialize()?"INITIALIZE":"KEEP").equals(r.getParameter("policy"))
                        && (q.overrides()?"KEEP":"NONE").equals(r.getParameter("overrides")));
                if(q.routes().model()!=0) {
                    require("KEEP".equals(r.getParameter("scope")));
                    scope=q.current();
                } else {
                    scope=OfficialService.Access.valueOf(r.getParameter("scope"));
                    require(scope!=OfficialService.Access.PAUSED);
                }
                session.removeAttribute("quickOffer");
            }
            return ResponseEntity.ok(trials.activate(pending.account,management.allowed,r.getRemoteAddr(),pending.offer,scope,
                    ()->stage(session,principal)==Stage.READY && pending.grant.equals(management.grantId(session))));
        } catch(org.springframework.web.server.ResponseStatusException failure) {
            return ResponseEntity.status(failure.getStatusCode()).body(Map.of("error",java.util.Objects.toString(failure.getReason(),"CHECK_AGAIN")));
        } catch(IllegalArgumentException | ArithmeticException invalid) {
            return ResponseEntity.badRequest().body(Map.of("error","INVALID_ACTIVATION"));
        } catch(org.springframework.dao.DuplicateKeyException busy) {
            return ResponseEntity.status(409).body(Map.of("error","BUSY"));
        } catch(IllegalStateException expired) { return denied(); }
    }
    @GetMapping(API+"routes")
    ResponseEntity<?> routes(HttpServletRequest r,Principal principal) { return routes(r,principal,false); }
    @PostMapping(value=API+"routes",consumes=FORM)
    ResponseEntity<?> route(HttpServletRequest r,Principal principal) { return routes(r,principal,true); }
    private ResponseEntity<?> routes(HttpServletRequest r,Principal principal,boolean write) {
        if(!management.trusted(r)) return denied();
        var session=r.getSession();
        synchronized(session) {
            var state=stage(session,principal);
            if(state!=Stage.READY) return ResponseEntity.status(state.status).body(Map.of("stage",state));
            try {
                require(r.getQueryString()==null);
                if(!write) return ResponseEntity.ok(official.routing());
                var fields=r.getParameterMap();
                require(fields.keySet().equals(java.util.Set.of("version","epoch","model","core","detail","chat","correction","confirm"))
                        && fields.values().stream().allMatch(v->v.length==1) && "ROUTE".equals(r.getParameter("confirm")));
                var next=new OfficialService.Routes(Math.toIntExact(number(r,"model")),Math.toIntExact(number(r,"core")),
                        Math.toIntExact(number(r,"detail")),Math.toIntExact(number(r,"chat")),Math.toIntExact(number(r,"correction")));
                require(next.model()>0);
                boolean ok=official.route(next,number(r,"version"),number(r,"epoch"),java.util.UUID.fromString(principal.getName()),management.allowed);
                return ok?ResponseEntity.ok(Map.of("saved",true)):ResponseEntity.status(409).body(Map.of("error","POLICY_CONFLICT"));
            } catch(IllegalArgumentException | ArithmeticException bad) {
                return ResponseEntity.badRequest().body(Map.of("error","INVALID_ROUTE"));
            }
        }
    }
    @GetMapping(API+"profiles")
    ResponseEntity<?> profiles(HttpServletRequest r,Principal principal) {
        if(!management.trusted(r)) return denied();
        var session=r.getSession();
        synchronized(session) {
            var state=stage(session,principal);
            if(state!=Stage.READY) return ResponseEntity.status(state.status).body(Map.of("stage",state));
            return ResponseEntity.ok(profiles.list(official.digestReady()));
        }
    }
    @PostMapping(value=API+"profiles",consumes=MediaType.APPLICATION_JSON_VALUE)
    ResponseEntity<?> profile(HttpServletRequest r,Principal principal) throws IOException {
        if(!management.trusted(r)) return denied();
        var session=r.getSession();
        synchronized(session) {
            var state=stage(session,principal);
            if(state!=Stage.READY) return ResponseEntity.status(state.status).body(Map.of("stage",state));
            if(!official.digestReady()) return ResponseEntity.status(503).body(Map.of("error","MASTER_UNAVAILABLE"));
            byte[] body=r.getInputStream().readNBytes(16385);
            try {
                require(body.length<=16384 && r.getQueryString()==null);
                return ResponseEntity.ok(profiles.change(body,"github:"+management.allowed));
            } catch(org.springframework.web.server.ResponseStatusException failure) {
                return ResponseEntity.status(failure.getStatusCode()).body(Map.of("error",failure.getReason()));
            } catch(IllegalArgumentException invalid) {
                return ResponseEntity.badRequest().body(Map.of("error","INVALID_MODEL"));
            } finally { java.util.Arrays.fill(body,(byte)0); }
        }
    }
    record ModelStatus(@com.fasterxml.jackson.annotation.JsonUnwrapped dev.codetui.syntax.ai.ModelDrafts.Metadata metadata,
                       LocalKeyBootstrap.State initialization) {}
    @GetMapping(API+"models")
    ResponseEntity<?> models(HttpServletRequest r,Principal principal) {
        return modelRequest(r,principal,false);
    }
    @PostMapping(value={API+"models",API+"models/initialize",API+"models/deepseek-flash/rotate"},consumes=FORM)
    ResponseEntity<?> save(HttpServletRequest r,Principal principal) {
        return modelRequest(r,principal,true);
    }
    private ResponseEntity<?> modelRequest(HttpServletRequest r,Principal principal,boolean write) {
        if(!management.trusted(r)) return denied();
        var session=r.getSession();
        synchronized(session) {
            var state=stage(session,principal);
            if(state!=Stage.READY) return ResponseEntity.status(state.status).body(Map.of("stage",state));
            var fields=r.getParameterMap();
            boolean digest=official.digestReady();
            if(!write || (API+"models/initialize").equals(r.getRequestURI())) {
                if(write && (fields.size()!=1 || !java.util.Arrays.equals(fields.get("confirm"),new String[]{"UNUSED-INSTALLATION"})))
                    return ResponseEntity.badRequest().body(Map.of("error","CONFIRM_REQUIRED"));
                var meta=drafts.metadata();
                boolean candidate=!digest && !meta.writable() && meta.version()==0;
                var status=candidate ? bootstrap.check(r.getLocalPort(),java.util.UUID.fromString(principal.getName()),
                        management.allowed,()->stage(session,principal)==Stage.READY,write) :
                        digest && drafts.available() ? LocalKeyBootstrap.State.READY : LocalKeyBootstrap.State.RESTORE_KEYS;
                if(!write) return ResponseEntity.ok(new ModelStatus(meta.permissions(digest,
                        status==LocalKeyBootstrap.State.CONFIRM_UNUSED),status));
                return candidate && status==LocalKeyBootstrap.State.READY ? ResponseEntity.ok(Map.of("restart",false)) :
                        ResponseEntity.status(409).body(Map.of("error","INITIALIZATION_DENIED"));
            }
            if(!digest) return ResponseEntity.status(503).body(Map.of("error","MASTER_UNAVAILABLE"));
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

    @GetMapping({"/manage","/manage/","/manage/models","/manage/quota","/manage/test","/manage/requests","/manage/assets/{asset}"})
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
        SIGN_IN_REQUIRED(401,"LOGIN"),FORBIDDEN(403,"LOGOUT"),READY(200,"OVERVIEW");
        final int status;
        final String next;
        Stage(int status,String next) { this.status=status; this.next=next; }
    }
    private Stage stage(HttpSession session,Principal principal) {
        if(principal==null) return Stage.SIGN_IN_REQUIRED;
        if(!management.authorized(session,principal)) return Stage.FORBIDDEN;
        return management.current(session) ? Stage.READY : Stage.SIGN_IN_REQUIRED;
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
            if(state==Stage.READY) return ResponseEntity.ok(Map.of("stage",state,"csrfToken",token.getToken(),
                    "nextAction",state.next,"grantId",management.grantId(session)));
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
    @PostMapping(value=API+"activity",consumes=FORM)
    ResponseEntity<?> activity(HttpServletRequest r,Principal principal) {
        if(!management.trusted(r) || r.getContentLengthLong()!=0) return denied();
        var session=r.getSession();
        synchronized(session) {
            var state=stage(session,principal);
            if(state!=Stage.READY) return ResponseEntity.status(state.status).body(Map.of("stage",state));
            if(!session.getId().equals(r.getRequestedSessionId()) || !management.activity(session)) return denied();
            return ResponseEntity.ok(Map.of("stage",Stage.READY));
        }
    }

    private static void require(boolean ok) { if(!ok) throw new IllegalArgumentException(); }
    private static long number(HttpServletRequest r,String name) {
        String text=r.getParameter(name);
        require(text.matches("0|[1-9][0-9]{0,18}"));
        return Long.parseLong(text);
    }
    private String scope(Map<String,Object> row,Principal principal) {
        if(Boolean.TRUE.equals(row.get("emergency"))) return "EMERGENCY";
        return !Boolean.FALSE.equals(row.get("paused")) ? "PAUSED" : row.get("trial_account")==null ? "OPEN" :
                management.ownTrial(row,principal) ? "TRIAL" : "TRIAL_UNAVAILABLE";
    }
    private record Quota(String version,String epoch,int model,String scope,OfficialService.Access savedScope,String points,String chat,String site,
                         String limits,String used,String reserved,String pressure,String minimum,long minimumPoints,
                         boolean compatible,boolean verified,boolean tried,boolean digest,boolean redis) {}
    @GetMapping(API+"quota")
    @ResponseBody ResponseEntity<?> quota(HttpServletRequest r,Principal principal) {
        if(!management.trusted(r)) return denied();
        var session=r.getSession();
        synchronized(session) {
            var state=stage(session,principal);
            if(state!=Stage.READY) return ResponseEntity.status(state.status).body(Map.of("stage",state));
            var row=management.snapshot();
            int model=official.candidate();
            boolean empty=row.get("site_limit")==null;
            return ResponseEntity.ok(new Quota(row.get("version").toString(),java.util.Objects.toString(row.get("epoch"),"0"),model,
                    scope(row,principal),official.savedScope(row),java.util.Objects.toString(row.get("account_limit"),""),java.util.Objects.toString(row.get("chat_limit"),""),
                    yuan(row.get("site_limit")),(String)row.get("windows"),yuan(row.get("used")),yuan(row.get("reserved")),
                    empty?"OPEN":(String)row.get("pressure"),yuan(official.floorMicros()),official.floorPoints(),empty || official.initialized(),
                    official.verified(model),official.tried(java.util.UUID.fromString(principal.getName()),model),official.digestReady(),admission.reachable()));
        }
    }
    @PutMapping(value=API+"quota",consumes=FORM)
    ResponseEntity<?> budget(HttpServletRequest r,Principal principal) { return change(r,principal,true); }
    @PostMapping(value=API+"scope",consumes=FORM)
    ResponseEntity<?> access(HttpServletRequest r,Principal principal) { return change(r,principal,false); }
    private ResponseEntity<?> change(HttpServletRequest r,Principal principal,boolean budget) {
        if(!management.trusted(r)) return denied();
        var session=r.getSession();
        synchronized(session) {
            var state=stage(session,principal);
            if(state!=Stage.READY) return ResponseEntity.status(state.status).body(Map.of("stage",state));
            var id=java.util.UUID.fromString(principal.getName());
            var fields=r.getParameterMap();
            boolean ok;
            try {
                require(fields.values().stream().allMatch(v->v.length==1));
                if(budget) {
                    require(fields.keySet().equals(java.util.Set.of("version","points","chat","site","limits")));
                    String site=r.getParameter("site");
                    require(site.matches("(0|[1-9][0-9]{0,8})([.][0-9]{1,6})?"));
                    long points=number(r,"points");
                    require(points<10_000_000_000_000_000L);
                    ok=official.save(number(r,"version"),new BigDecimal(site).movePointRight(6).longValueExact(),points,
                            number(r,"chat"),r.getParameter("limits"),id,management.allowed);
                } else if("EMERGENCY".equals(r.getParameter("scope")) || "RESET".equals(r.getParameter("scope"))) {
                    boolean halt="EMERGENCY".equals(r.getParameter("scope"));
                    require(halt ? fields.size()==1 : fields.keySet().equals(java.util.Set.of("scope","epoch","confirm")) && "RESET".equals(r.getParameter("confirm")));
                    ok=official.emergency(halt,halt?0:number(r,"epoch"),id,management.allowed);
                } else {
                    require(fields.containsKey("scope"));
                    var action=OfficialService.Access.valueOf(r.getParameter("scope"));
                    boolean stop=action==OfficialService.Access.PAUSED;
                    if(stop) require(fields.size()==1);
                    else require(fields.keySet().equals(java.util.Set.of("scope","confirm","version","epoch","model"))
                            && action.name().equals(r.getParameter("confirm")));
                    ok=official.switchAccess(action,stop?0:number(r,"version"),stop?0:number(r,"epoch"),
                            stop?0:Math.toIntExact(number(r,"model")),id,management.allowed);
                }
            } catch(IllegalArgumentException | ArithmeticException invalid) {
                return ResponseEntity.badRequest().body(Map.of("error","INVALID_POLICY"));
            }
            return ok?ResponseEntity.ok(Map.of("saved",true)):ResponseEntity.status(409).body(Map.of("error","POLICY_CONFLICT"));
        }
    }
    private record Budget(String unit,String used,String reserved,String limit) {}
    private static String yuan(Object amount) {
        return amount==null ? null : BigDecimal.valueOf((Long)amount,6).toPlainString();
    }
    private static String singleHeader(HttpServletRequest r,String name) {
        var values=r.getHeaders(name);
        if(!values.hasMoreElements()) return null;
        String value=values.nextElement();
        if(values.hasMoreElements()) throw new IllegalArgumentException();
        return value;
    }

    // encodeURIComponent, not form data: '+' is encoded, malformed UTF-8 must not become replacement characters.
    private static String searchTerm(String raw) throws java.nio.charset.CharacterCodingException {
        if(raw==null) return null;
        if(raw.length()>160*12 || !raw.matches("[a-zA-Z0-9_.!~*'()%-]+")) throw new IllegalArgumentException();
        var bytes=java.nio.ByteBuffer.allocate(raw.length());
        for(int i=0;i<raw.length();i++) {
            char c=raw.charAt(i);
            if(c!='%') bytes.put((byte)c);
            else {
                if(i+2>=raw.length()) throw new IllegalArgumentException();
                bytes.put((byte)java.util.HexFormat.fromHexDigits(raw,i+1,i+3));
                i+=2;
            }
        }
        String term=java.nio.charset.StandardCharsets.UTF_8.newDecoder().decode(bytes.flip()).toString();
        if(term.isBlank() || term.codePointCount(0,term.length())>160 || term.chars().anyMatch(Character::isISOControl))
            throw new IllegalArgumentException();
        return term;
    }

    @GetMapping(API+"requests")
    ResponseEntity<?> requests(HttpServletRequest r,Principal principal) {
        if(!management.trusted(r)) return denied();
        var session=r.getSession();
        synchronized(session) {
            var state=stage(session,principal);
            if(state!=Stage.READY) return ResponseEntity.status(state.status).body(Map.of("stage",state));
            var sizes=java.util.Collections.list(r.getHeaders("X-Limit"));
            var cursors=java.util.Collections.list(r.getHeaders("X-Cursor"));
            if(sizes.size()>1 || cursors.size()>1 || !sizes.isEmpty() && !sizes.getFirst().matches("[1-9]|[1-4][0-9]|50")
                    || !cursors.isEmpty() && !cursors.getFirst().matches("[0-9]{16}:[a-f0-9]{64}"))
                return ResponseEntity.badRequest().body(Map.of("error","INVALID_PAGE"));
            String search;
            dev.codetui.syntax.ai.Job.Task task;
            LocalManagement.RequestStatus status;
            int hours;
            try {
                search=searchTerm(singleHeader(r,"X-Search"));
                String kind=singleHeader(r,"X-Task"),result=singleHeader(r,"X-Status"),since=singleHeader(r,"X-Since");
                task=kind==null?null:dev.codetui.syntax.ai.Job.Task.valueOf(kind);
                status=result==null?null:LocalManagement.RequestStatus.valueOf(result);
                if(since!=null && !since.matches("[1-9]|[1-3][0-9]|4[0-8]")) throw new IllegalArgumentException();
                hours=since==null?48:Integer.parseInt(since);
            } catch(IllegalArgumentException | java.nio.charset.CharacterCodingException invalid) {
                return ResponseEntity.badRequest().body(Map.of("error","INVALID_FILTER"));
            }
            return ResponseEntity.ok(management.requests(sizes.isEmpty()?20:Integer.parseInt(sizes.getFirst()),
                    cursors.isEmpty()?null:cursors.getFirst(),search,task,status,hours));
        }
    }
    @GetMapping(API+"overview")
    ResponseEntity<?> overview(HttpServletRequest r,Principal principal) {
        if(!management.trusted(r)) return denied();
        var session=r.getSession();
        synchronized(session) {
            var state=stage(session,principal);
            if(state!=Stage.READY) return ResponseEntity.status(state.status).body(Map.of("stage",state));
            var row=management.snapshot();
            String scope=scope(row,principal);
            String policy=row.get("site_limit")==null ? "MISSING" : official.initialized() ? "CONFIGURED" : "INCOMPATIBLE";
            int model=official.candidate();
            boolean verified=official.verified(model),redis=admission.reachable();
            boolean limits=row.get("windows")!=null,digest=official.digestReady();
            String next=model==0 ? "SET_MODEL" : !limits || !policy.equals("CONFIGURED") ? "SET_POLICY" :
                    !redis ? "CHECK_REDIS" : !digest ? "CHECK_LEDGER" : verified ? "SET_SCOPE" : "RUN_TEST";
            var checks=Map.of("database","AVAILABLE","redis",redis?"AVAILABLE":"UNAVAILABLE","trial",trials.latestStatus(model,verified),
                    "model",verified?"CONFIGURED":model>0?"DRAFT":"MISSING","policy",policy,"limits",limits?"CONFIGURED":"MISSING",
                    "ledger",digest?"CONFIGURED":"MISSING");
            var budget=new Budget("CNY",yuan(row.get("used")),yuan(row.get("reserved")),yuan(row.get("site_limit")));
            var self=official.summary(java.util.UUID.fromString(principal.getName())).quota();
            String availability=self.limitReason()!=null?self.limitReason():self.serviceStatus().name();
            return ResponseEntity.ok(Map.of("scope",scope,"checks",checks,"nextAction",next,"budget",budget,"availability",availability,
                    "stats",management.stats()));
        }
    }
}
