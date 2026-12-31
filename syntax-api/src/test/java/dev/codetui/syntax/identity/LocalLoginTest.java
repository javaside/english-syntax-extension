package dev.codetui.syntax.identity;

import com.sun.net.httpserver.HttpServer;
import dev.codetui.syntax.Server;
import dev.codetui.syntax.ai.Job;
import dev.codetui.syntax.quota.*;
import dev.codetui.syntax.security.DeviceSessionService;
import org.springframework.security.oauth2.core.*;
import org.springframework.web.server.ResponseStatusException;
import java.net.*;
import java.net.http.*;
import java.security.MessageDigest;
import java.time.*;
import java.util.*;
import java.util.concurrent.ConcurrentHashMap;
import java.util.regex.Pattern;
import org.junit.jupiter.api.*;
import org.springframework.boot.SpringApplication;
import org.springframework.context.ConfigurableApplicationContext;
import org.springframework.core.env.MapPropertySource;
import org.testcontainers.postgresql.PostgreSQLContainer;
import tools.jackson.databind.ObjectMapper;
import static java.nio.charset.StandardCharsets.UTF_8;
import static org.junit.jupiter.api.Assertions.*;

@TestInstance(TestInstance.Lifecycle.PER_CLASS)
class LocalLoginTest {
    static final String CALLBACK = "http://127.0.0.1:18765/login/github/callback";
    final PostgreSQLContainer db = new PostgreSQLContainer("postgres:17-alpine");
    final Map<String,String> codes = new ConcurrentHashMap<>();
    final ObjectMapper json = new ObjectMapper();
    HttpServer github;
    ConfigurableApplicationContext app;
    URI base;
    String fake;
    boolean browserCallback;
    HttpClient browser;
    volatile Instant now = Instant.now();
    final org.testcontainers.containers.GenericContainer<?> redis = new org.testcontainers.containers.GenericContainer<>("redis:8-alpine").withExposedPorts(6379);
    @org.junit.jupiter.api.io.TempDir static java.nio.file.Path privateDir;
    volatile int subject = 42;

    String csrf(String page) { return "_csrf=" + enc(field(page,"_csrf")); }
    String generation() throws Exception {
        return json.readTree(admin("session",null).body()).get("grantId").asString();
    }
    private void assertReaderHome(String link) throws Exception {
        var page = request("/",null);
        assertEquals(200,page.statusCode());
        assertTrue(page.body().contains("href=\"" + link + "\""));
        assertFalse(page.body().contains("/manage"));
        assertFalse(page.body().contains("管理后台"));
    }

    @Test void accountLinkWithoutBrowserSessionReturnsAfterLogin() throws Exception {
        var guest=request("/account",null);
        assertEquals(302,guest.statusCode());
        assertEquals("/login/page",guest.headers().firstValue("Location").orElseThrow());
        assertEquals(200,request("/login/page",null).statusCode());
        var signedIn=request(begin(),null);
        assertEquals("/account",signedIn.headers().firstValue("Location").orElseThrow());
        assertEquals(200,request("/account",null).statusCode());
        assertEquals(401,request("/api/v1/quota",null).statusCode());
    }

    @Test void bootstrapIsNotSelfEnrollment() throws Exception {
        URI saved=base;
        try(var first=boot(true,"")) {
            assertReaderHome("/login/page");
            request(begin(),null);
            assertReaderHome("/account");
            var page=request("/account",null).body();
            assertFalse(page.matches("(?s).*(管理后台|首次配置|环境变量|密钥|/manage).*"));
            assertFalse(page.contains("/console"));
            assertEquals(403,request("/console",null).statusCode());
        } finally { base=saved; }
    }

    static final String ADMIN="/api/admin/v1/";
    HttpResponse<String> admin(String endpoint,String body,String... headers) throws Exception {
        var b=HttpRequest.newBuilder(base.resolve(ADMIN+endpoint));
        if(headers.length>0) b.headers(headers);
        if(body!=null) b.header("Content-Type","application/x-www-form-urlencoded").method(endpoint.equals("quota")?"PUT":"POST",HttpRequest.BodyPublishers.ofString(body));
        return browser.send(b.build(),HttpResponse.BodyHandlers.ofString());
    }
    String stage(int status,String stage) throws Exception {
        var r=admin("session",null);
        assertEquals(status,r.statusCode());
        assertTrue(r.headers().firstValue("Content-Type").orElse("").startsWith("application/json"));
        var s=json.readTree(r.body());
        assertEquals(stage,s.path("stage").asString());
        assertFalse(s.has("github") || s.has("account"));
        if(status!=200) {
            assertEquals(status,admin("activity","","Origin",base.toString(),"X-CSRF-TOKEN",s.get("csrfToken").asString()).statusCode());
            assertEquals(status,admin("overview",null).statusCode());
            assertEquals(status,admin("requests",null).statusCode());
            assertEquals(status,admin("quota",null).statusCode());
            assertEquals(status,admin("routes",null).statusCode());
            for(String endpoint:List.of("quota","scope","routes","profiles/check","profiles/trial","models/deepseek-flash/check","models/deepseek-flash/trial"))
                assertEquals(status,admin(endpoint,"scope=PAUSED","Origin",base.toString(),"X-CSRF-TOKEN",s.get("csrfToken").asString()).statusCode());
            assertEquals(status,admin("profiles",null).statusCode());
            assertEquals(status,admin("models",null).statusCode());
            assertEquals(status,admin("models/initialize","confirm=UNUSED-INSTALLATION","Origin",base.toString(),"X-CSRF-TOKEN",s.get("csrfToken").asString()).statusCode());
            assertEquals(status,admin("models",DRAFT,"Origin",base.toString(),"X-CSRF-TOKEN",s.get("csrfToken").asString()).statusCode());
        }
        return s.get("csrfToken").asString();
    }
    static final String DRAFT="provider=deepseek&model=deepseek-flash&version=0&apiKey=sk-test-only-0123456789abcdef";
    static final String ROTATE="models/deepseek-flash/rotate";
    void managedProfiles(String[] headers) throws Exception {
        String data="""
            {"action":"save","id":0,"version":0,"name":"Second","provider":"custom","model":"abc",
             "baseUrl":"https://example.org/v1","apiKey":"private-key-1234","headers":{"X-Tenant":"private-value-12"},
             "timeoutMs":5000,"stream":true,"thinking":"DEFAULT","maxOutput":512,"concurrency":2,
             "currency":"USD","exchangeRate":"7.1","inputPrice":"1","cachePrice":"0.5","outputPrice":"2"}
            """;
        for(String invalid:List.of(data.replace("private-key-1234","a"),data.replace("private-value-12","translation"),
                data.replace("/v1\"","/private-value-12\""),data.replace("/v1\"","/private-key-1234\""))) {
            var rejected=profile(invalid,headers);
            assertEquals(400,rejected.statusCode());
            assertFalse(rejected.body().contains("private"));
        }
        var save=profile(data,headers);
        assertEquals(200,save.statusCode());
        assertFalse(save.body().contains("private"));
        assertEquals(3,json.readTree(save.body()).get("version").asInt());
        assertEquals(4,json.readTree(save.body()).get("id").asInt());
        String edit=data.replace("\"id\":0,\"version\":0","\"id\":4,\"version\":3").replace("\"apiKey\":\"private-key-1234\",\"headers\":{\"X-Tenant\":\"private-value-12\"},","");
        assertEquals(400,profile(edit.replace("example.org","other.org"),headers).statusCode());
        assertEquals(400,profile(data.replace("X-Tenant","X-Forwarded-For"),headers).statusCode());
        assertEquals(400,profile(data.replace("example.org","127.0.0.1"),headers).statusCode());
        assertEquals(200,profile(edit,headers).statusCode());
        assertEquals(409,profile(edit,headers).statusCode());
        var list=admin("profiles",null);
        assertFalse(list.body().contains("private"));
        assertEquals(2,json.readTree(list.body()).path("profiles").size());
        int v=4;
        for(String action:List.of("disable","enable","delete"))
            assertEquals(200,profile("{\"id\":4,\"version\":"+(v++)+",\"action\":\""+action+"\"}",headers).statusCode());
        assertEquals(1,json.readTree(admin("profiles",null).body()).path("profiles").size());
    }
    HttpResponse<String> profile(String body,String[] headers) throws Exception {
        return browser.send(HttpRequest.newBuilder(base.resolve(ADMIN+"profiles")).headers(headers)
                .header("Content-Type","application/json").POST(HttpRequest.BodyPublishers.ofString(body)).build(),HttpResponse.BodyHandlers.ofString());
    }
    @Test void modelDrafts() throws Exception {
        URI saved=base;
        var sql=app.getBean(org.springframework.jdbc.core.JdbcTemplate.class);
        sql.execute("create schema drafts");
        Map<String,Object> settings=Map.of("spring.datasource.hikari.schema","drafts","spring.flyway.default-schema","drafts",
                "models.master-key","ab".repeat(32));
        try(var server=boot(true,"42",0,null,settings)) {
            request(begin(),null);
            String[] headers={"Origin",base.toString(),"X-CSRF-TOKEN",stage(200,"READY")};
            assertEquals(403,admin("models",DRAFT,"Origin",base.toString()).statusCode());
            assertEquals(403,admin("models",DRAFT,"Origin","https://example.org","X-CSRF-TOKEN",headers[3]).statusCode());
            for(String invalid:List.of(DRAFT+"&url=https://example.org",DRAFT+"&version=0",DRAFT.replace("flash","other"),DRAFT+"%0A")) {
                var rejected=admin("models",invalid,headers);
                assertEquals(400,rejected.statusCode());
                assertFalse(rejected.body().contains("test-only"));
            }
            var result=admin("models",DRAFT,headers);
            assertEquals(200,result.statusCode());
            assertFalse(result.body().contains("test-only"));
            assertEquals(409,admin("models",DRAFT,headers).statusCode());
            String next=DRAFT.replace("=0&","=1&").replace("test-only","next-only");
            try(var pool=java.util.concurrent.Executors.newVirtualThreadPerTaskExecutor()) {
                var a=pool.submit(()->admin(ROTATE,next,headers).statusCode());
                var b=pool.submit(()->admin(ROTATE,next,headers).statusCode());
                assertEquals(Set.of(200,409),Set.of(a.get(),b.get()));
            }
            var list=admin("models",null);
            assertEquals(2,json.readTree(list.body()).get("version").asInt());
            assertFalse(json.readTree(list.body()).get("canInitialize").asBoolean());
            assertFalse(list.body().matches("(?s).*(only|cipher|nonce|apiKey|operator).*"));
            assertEquals(2,sql.queryForObject("select count(distinct nonce) from drafts.model_draft where position('only'::bytea in ciphertext)=0",Integer.class));
            assertEquals(0,sql.queryForObject("select count(*) from drafts.quota_attempt",Integer.class));
            managedProfiles(headers);
            assertEquals(2,json.readTree(admin("models",null).body()).get("version").asInt());
            String budget="version=0&site=1.000001&points=900&chat=400&limits=60,120,120,4,8,8";
            for(String bad:List.of(budget+"&points=1",budget.replace("400","901"),budget.replace("1.000001","0.0000001"),budget.replace("60,","0,")))
                assertEquals(400,admin("quota",bad,headers).statusCode());
            try(var pool=java.util.concurrent.Executors.newVirtualThreadPerTaskExecutor()) {
                var a=pool.submit(()->admin("quota",budget,headers).statusCode());
                var b=pool.submit(()->admin("quota",budget,headers).statusCode());
                assertEquals(Set.of(200,409),Set.of(a.get(),b.get()));
            }
            var quota=json.readTree(admin("quota",null).body());
            assertEquals("PAUSED",quota.get("scope").asString());
            assertEquals("1.000001",quota.get("site").asString());
            String routes="version=20261229&epoch=0&model=2&core=0&detail=0&chat=0&correction=0&confirm=ROUTE";
            assertEquals(0,json.readTree(admin("routes",null).body()).at("/routes/model").asInt(-1));
            assertEquals(409,admin("routes",routes,headers).statusCode());
            assertEquals(400,admin("routes",routes+"&core=1",headers).statusCode());
            assertEquals(403,admin("routes",routes,"Origin",base.toString()).statusCode());
            var quote=json.readTree(admin("profiles/check","id=1&version=2",headers).body());
            assertEquals(2,quote.get("model").asInt());
            assertEquals(400,admin("profiles/trial","key="+quote.get("key").asString()+"&confirmMicros=1&text=Birds",headers).statusCode());
            String check="models/deepseek-flash/check", paid="models/deepseek-flash/trial";
            assertEquals(403,admin(check,"","Origin",base.toString()).statusCode());
            assertEquals(403,admin(paid,"","Origin",base.toString(),"X-CSRF-TOKEN",headers[3],"Authorization","Bearer fake").statusCode());
            var offer=json.readTree(admin(check,"",headers).body());
            var form="key="+offer.get("key").asString()+"&text=Birds+fly.&confirmMicros=";
            assertEquals(400,admin(paid,form+"0",headers).statusCode());
            assertEquals(400,admin(paid,form+offer.get("maxMicros")+"&result=true",headers).statusCode());
            assertEquals(400,admin(paid,form+offer.get("maxMicros")+"&text=Again",headers).statusCode());
            assertEquals(0,sql.queryForObject("select count(*) from drafts.quota_attempt",Integer.class));
            String trial="scope=TRIAL&confirm=TRIAL&version=20261229&epoch=0&model=2";
            assertEquals(409,admin("scope",trial,headers).statusCode());
            assertEquals(400,admin("scope",trial.replace("scope=TRIAL","scope=OPEN"),headers).statusCode());
            sql.execute("insert into drafts.quota_bucket values ((now() at time zone 'UTC')::date,'SITE','00000000-0000-0000-0000-000000000000',600000,10000)");
            assertEquals(200,admin("quota",budget.replace("version=0","version=20261229").replace("1.000001","0.5").replace("60,","1,"),headers).statusCode());
            assertEquals("ALL",json.readTree(admin("quota",null).body()).get("pressure").asString());
            assertEquals(200,admin("scope","scope=PAUSED",headers).statusCode());
            assertEquals(200,admin("scope","scope=EMERGENCY",headers).statusCode());
            assertEquals(200,admin("scope","scope=PAUSED",headers).statusCode());
            assertEquals(409,admin(check,"",headers).statusCode());
            assertEquals(409,admin(paid,form+offer.get("maxMicros"),headers).statusCode());
            assertEquals(409,admin(paid,form+offer.get("maxMicros"),headers).statusCode());
            assertEquals(0,sql.queryForObject("select count(*) from drafts.quota_attempt",Integer.class));
            try(var restarted=boot(true,"42",0,null,settings)) {
                assertTrue(sql.queryForObject("select emergency from drafts.quota_active",Boolean.class));
                assertTrue(restarted.getBean(dev.codetui.syntax.quota.Admission.class).configured());
                var vault=restarted.getBean(dev.codetui.syntax.ai.ModelDrafts.class);
                assertTrue(vault.readable(1,20261229));
                assertTrue(vault.readable(2,20261229));
                assertFalse(vault.readable(1,20261230));
                assertFalse(vault.readable(3,20261229));
            }
            var wrong=new HashMap<>(settings);
            wrong.put("models.master-key","cd".repeat(32));
            try(var changed=boot(true,"42",0,null,wrong)) {
                var vault=changed.getBean(dev.codetui.syntax.ai.ModelDrafts.class);
                assertFalse(vault.readable(1,20261229));
                assertFalse(vault.metadata().writable());
            }
        } finally { base=saved; }
    }
    @Test void manageEmpty() throws Exception {
        URI saved=base;
        var sql=app.getBean(org.springframework.jdbc.core.JdbcTemplate.class);
        sql.execute("create schema blank");
        try(var empty=boot(true,"42",0,null,Map.of("spring.datasource.hikari.schema","blank",
                "spring.flyway.default-schema","blank","official.enabled","false","official.api-key","",
                "quota.digest-key","","quota.limits",""))) {
            request(begin(),null);
            stage(200,"READY");
            assertFalse(json.readTree(admin("models",null).body()).get("writable").asBoolean());
            assertFalse(json.readTree(admin("models",null).body()).get("canInitialize").asBoolean());
            String init="models/initialize", confirm="confirm=UNUSED-INSTALLATION";
            String[] headers={"Origin",base.toString(),"X-CSRF-TOKEN",stage(200,"READY")};
            assertEquals(403,admin(init,confirm,"Origin",base.toString()).statusCode());
            assertEquals(403,admin(init,confirm,"Origin","http://localhost:"+base.getPort(),"X-CSRF-TOKEN",headers[3]).statusCode());
            assertEquals(400,admin(init,confirm+"&path=bad",headers).statusCode());
            assertEquals(400,admin(init,"confirm=yes",headers).statusCode());
            assertEquals(409,admin(init,confirm,headers).statusCode());
            assertEquals(503,admin("models",DRAFT,"Origin",base.toString(),"X-CSRF-TOKEN",stage(200,"READY")).statusCode());
            var result=json.readTree(admin("overview",null).body());
            assertEquals("PAUSED",result.get("scope").asString());
            assertEquals("SET_MODEL",result.get("nextAction").asString());
            assertEquals("MISSING",result.at("/checks/model").asString());
            assertEquals("MISSING",result.at("/checks/policy").asString());
            assertEquals("AVAILABLE",result.at("/checks/redis").asString());
            assertTrue(result.at("/budget/limit").isNull());
            assertEquals(0,sql.queryForObject("select count(*) from blank.quota_policy",Integer.class));
            assertEquals(0,sql.queryForObject("select count(*) from blank.quota_attempt",Integer.class));
            sql.execute("alter table blank.quota_bucket rename to offline_bucket");
            assertEquals(503,admin("overview",null).statusCode());
        } finally { base=saved; }
    }
    @Test void manageFiles(@org.junit.jupiter.api.io.TempDir java.nio.file.Path root) throws Exception {
        var assets=java.nio.file.Files.createDirectories(root.resolve("syntax-portal/dist/assets"));
        var source=java.nio.file.Files.writeString(root.resolve("source.js"),"private");
        java.nio.file.Files.writeString(assets.resolveSibling("index.html"),"portal");
        java.nio.file.Files.writeString(assets.resolve("index-Abcdef01.js"),"built");
        java.nio.file.Files.createSymbolicLink(assets.resolve("link-Abcdef01.js"),source);
        java.nio.file.Files.writeString(assets.resolve("index-Abcdef01.js.map"),"private");
        java.nio.file.Files.writeString(assets.resolve("source.js"),"private");
        for(var cwd:List.of(root,java.nio.file.Files.createDirectory(root.resolve("syntax-api")))) {
            var files=new PortalFiles(cwd);
            assertEquals("portal",new String(files.read(null),UTF_8));
            assertEquals("built",new String(files.read("index-Abcdef01.js"),UTF_8));
            for(String name:List.of("link-Abcdef01.js","index-Abcdef01.js.map","source.js","../../../source.js","../index.html"))
                assertThrows(java.io.IOException.class,()->files.read(name));
        }
        assertTrue(request("/manage/../source.js",null).statusCode()>=400);
        assertTrue(request("/manage/assets/test.js.map",null).statusCode()>=400);
    }
    @Test void managementPollsPreserveBindingButCannotRenewRotatedGrant() throws Exception {
        request(begin(),null);
        String first=generation();
        String token=stage(200,"READY");
        assertEquals("/login/page",location(request("/login/bind","_csrf="+enc(token))));
        String callback=begin();
        var poll=admin("session",null);
        assertEquals("/login/page",location(request(callback,null)));
        assertEquals(403,poll.statusCode());
        assertEquals(403,request("/console",null).statusCode());
        String logout=stage(403,"FORBIDDEN");
        assertEquals(200,admin("logout","","Origin",base.toString(),"X-CSRF-TOKEN",logout).statusCode());
        request(begin(),null);
        assertNotEquals(first,generation());
    }

    @Test void manageMatrix() throws Exception {
        String guest=stage(401,"SIGN_IN_REQUIRED");
        String origin=base.toString();
        assertEquals(403,admin("session",null,"Authorization","Bearer learning").statusCode());
        assertEquals(403,admin("login","_csrf="+enc(guest)).statusCode());
        assertEquals(403,admin("login","_csrf=bad","Origin",origin).statusCode());
        assertEquals(403,admin("login","_csrf=bad","Origin",origin+"1","Sec-Fetch-Mode","navigate","Sec-Fetch-Dest","document").statusCode());
        subject=43;
        try {
            String url=location(admin("login","_csrf="+enc(guest),"Origin",origin));
            var callback=URI.create(location(request(url,null)));
            assertEquals("/manage",location(request(callback.getPath()+"?"+callback.getRawQuery(),null)));
            String reader=stage(403,"FORBIDDEN");
            assertEquals(403,admin("scope","scope=PAUSED","Origin",origin,"X-CSRF-TOKEN",reader).statusCode());
            assertEquals(200,admin("logout","","Origin",origin,"X-CSRF-TOKEN",reader).statusCode());
        } finally { subject=42; }
        request(begin(),null);
        String ready=stage(200,"READY");
        String first=generation();
        for(String removed:List.of("verify","lock","unlock"))
            assertEquals(403,admin(removed,"","Origin",origin,"X-CSRF-TOKEN",ready).statusCode());
        assertEquals(403,admin("activity","","Origin",origin,"X-CSRF-TOKEN",ready,"Forwarded","for=example").statusCode());
        assertEquals(403,admin("activity?x=y","","Origin",origin,"X-CSRF-TOKEN",ready).statusCode());
        assertEquals(403,admin("overview",null,"Authorization","Bearer learning").statusCode());
        assertEquals(403,admin("overview",null,"X-Forwarded-Host","example").statusCode());
        assertEquals(403,admin("overview",null,"Origin","https://example.org").statusCode());
        var overview=admin("overview",null);
        assertEquals(200,overview.statusCode());
        assertFalse(overview.body().contains("dummy-secret"));
        assertEquals("NOT_RUN",json.readTree(overview.body()).at("/checks/trial").asString());
        assertEquals("/manage",location(request("/console",null)));
        assertEquals(first,generation());
        assertEquals(200,admin("logout","","Origin",origin,"X-CSRF-TOKEN",ready).statusCode());
        stage(401,"SIGN_IN_REQUIRED");
        assertTrue(request("/console",null).statusCode()>=400);
        stage(401,"SIGN_IN_REQUIRED");
        request(begin(),null);
        assertNotEquals(first,generation());
        now=now.plusSeconds(1799);
        String active=stage(200,"READY");
        String[] headers={"Origin",origin,"X-CSRF-TOKEN",active};
        assertEquals(403,admin("activity","","Origin",origin).statusCode());
        assertEquals(403,admin("activity","","Origin",origin+"1","X-CSRF-TOKEN",active).statusCode());
        assertEquals(403,admin("activity","","Origin",origin,"X-CSRF-TOKEN",ready).statusCode());
        assertEquals(403,admin("activity","time=123",headers).statusCode());
        assertEquals(200,admin("overview",null).statusCode());
        now=now.plusSeconds(1);
        assertEquals(401,admin("activity","",headers).statusCode());
        stage(401,"SIGN_IN_REQUIRED");
        request(begin(),null);
        headers[3]=stage(200,"READY");
        for(int i=0;i<16;i++) {
            now=now.plusSeconds(1799);
            assertEquals(200,admin("activity","",headers).statusCode());
        }
        now=now.plusSeconds(15);
        assertEquals(200,admin("activity","",headers).statusCode());
        now=now.plusSeconds(1);
        String login=stage(401,"SIGN_IN_REQUIRED");
        assertEquals(403,admin("activity","",headers).statusCode());
        stage(401,"SIGN_IN_REQUIRED");
        assertEquals(302,admin("login","_csrf="+enc(login),"Origin",origin).statusCode());
    }

    @Test void accountDisableRevokesManagementOnBothSurfaces() throws Exception {
        request(begin(),null);
        String token=stage(200,"READY");
        var db=app.getBean(org.springframework.jdbc.core.JdbcTemplate.class);
        var id=app.getBean(IdentityService.class).owner("github","42");
        assertEquals(1,db.update("update accounts set disabled=true where public_id=?",id));
        try {
            stage(403,"FORBIDDEN");
            assertEquals(403,request("/console",null).statusCode());
            assertEquals(403,admin("activity","","Origin",base.toString(),"X-CSRF-TOKEN",token).statusCode());
        } finally { db.update("update accounts set disabled=false where public_id=?",id); }
    }

    @Test void operatorSeesManagementOnlyOnAccountPage() throws Exception {
        request(begin(),null);
        var account=request("/account",null).body();
        assertEquals(1,account.split("href=\"/manage\"",-1).length-1);
        assertFalse(account.contains("/console"));
        assertReaderHome("/account");
    }

    @Test void localConsole() throws Exception {
        assertTrue(request("/",null).body().contains("/sample"));
        assertTrue(request("/sample",null).body().contains("<article"));
        assertTrue(request("/console",null).statusCode()>=400);
        subject=43;
        try {
            request(begin(),null);
            assertEquals(403,request("/console?github=42",null).statusCode());
            assertEquals(403,request("/console",null).statusCode());
        } finally { subject=42; }
        request(begin(),null);
        var account=request("/account",null).body();
        assertTrue(account.contains("GitHub 数字 ID：42") && account.contains("尚未开通"));
        var redirect=request("/console",null);
        assertEquals("/manage",location(redirect));
        assertTrue(redirect.body().isBlank());
        assertEquals(403,request("/console?next=https://example.org",null).statusCode());
        String token=csrf(account);
        String setup="&action=budget&site=1.25&points=900&chat=400&version=0&confirm=yes";
        assertEquals(403,request("/console","action=pause").statusCode());
        for(String removed:List.of("verify","lock","unlock"))
            assertEquals(403,request("/console",token+"&action="+removed).statusCode());
        assertTrue(request("/admin/usage",null).statusCode()>=400);
        var foreign=HttpRequest.newBuilder(base.resolve("/console")).header("Origin","http://127.0.0.1:1")
                .header("Content-Type","application/x-www-form-urlencoded").POST(HttpRequest.BodyPublishers.ofString(token+setup));
        assertEquals(403,browser.send(foreign.build(), HttpResponse.BodyHandlers.discarding()).statusCode());
        assertEquals(403,browser.send(HttpRequest.newBuilder(base.resolve("/console"))
                .header("X-Forwarded-For","127.0.0.1").build(), HttpResponse.BodyHandlers.discarding()).statusCode());
        var cookies=((CookieManager)browser.cookieHandler().orElseThrow()).getCookieStore().getCookies();
        String cookie=cookies.stream().filter(c->c.getName().equals("syntax-real-local")).findFirst().orElseThrow().getValue();
        for(String path:List.of("/console",ADMIN+"session",ADMIN+"overview","/manage")) try(var socket=new Socket("127.0.0.1",base.getPort())) {
            socket.setSoTimeout(3000);
            socket.getOutputStream().write(("GET "+path+" HTTP/1.1\r\nHost: forged.invalid:"+base.getPort()
                    +"\r\nCookie: syntax-real-local="+cookie+"\r\nConnection: close\r\n\r\n").getBytes(UTF_8));
            assertTrue(new String(socket.getInputStream().readAllBytes(),UTF_8).startsWith("HTTP/1.1 403"));
        }
        for(String action:List.of("budget","trial","open")) assertEquals(403,request("/console",token+setup.replace("budget",action)).statusCode());
        var sql=app.getBean(org.springframework.jdbc.core.JdbcTemplate.class);
        String[] headers={"Origin",base.toString(),"X-CSRF-TOKEN",stage(200,"READY")};
        assertEquals(200,admin("models",DRAFT,headers).statusCode());
        String budget="version=0&site=1.25&points=900&chat=400&limits=4,4,4,1,1,1";
        assertEquals(200,admin("quota",budget,headers).statusCode());
        assertTrue(sql.queryForObject("select paused from quota_active",Boolean.class));
        assertEquals(1250000,sql.queryForObject("select site_limit from quota_policy",Long.class));
        String trial="scope=TRIAL&confirm=TRIAL&version=20261229&epoch=0&model=1";
        assertEquals(409,admin("scope",trial,headers).statusCode());
        sql.update("insert into model_verified(model_version,price_version) values(1,20261229)");
        assertEquals(200,admin("scope",trial.replace("TRIAL","OPEN"),headers).statusCode());
        assertEquals(200,admin("scope",trial.replace("epoch=0","epoch=1"),headers).statusCode());
        assertEquals(409,admin("scope",trial.replace("TRIAL","OPEN"),headers).statusCode());
        assertTrue(request("/account",null).body().contains("服务可用"));
        var summary=json.readTree(admin("overview",null).body());
        assertEquals("TRIAL",summary.get("scope").asString());
        assertEquals("AVAILABLE",summary.path("availability").asString());
        assertEquals("1.250000",summary.at("/budget/limit").asString());
        assertEquals("CNY",summary.at("/budget/unit").asString());
        assertEquals("SET_SCOPE",summary.get("nextAction").asString());
        var operatorBrowser=browser;
        try {
            fresh(); subject=43; request(begin(),null);
            var reader=request("/account",null).body();
            assertReaderHome("/account");
            assertTrue(reader.contains("当前账号尚未开通学习服务"));
            assertFalse(reader.contains("试用账号") || reader.contains("全站预算"));
            assertFalse(reader.matches("(?s).*(管理入口|终端|密钥|/manage).*"));
            assertFalse(reader.contains("数字 ID：42") || reader.contains("名单"));
            assertFalse(reader.contains("运营者") || reader.contains("real-local") || reader.contains("/console"));
        } finally { subject=42; browser=operatorBrowser; }
        var ledger=app.getBean(Ledger.class);
        var owner=device("42");
        var other=device("43");
        var job=Job.parse(Job.Client.CHROME,"core","""
                {"contract":1,"templateVersion":21,"payload":{"sentences":[{"sentenceId":"s","text":"Go",
                "tokens":[{"id":0,"text":"Go","start":0,"end":2,"leadingWhitespace":"","punctuation":false}]}]}}
                """);
        denied(()->ledger.reserve(other,UUID.randomUUID(),job));
        assertEquals(0,sql.queryForObject("select count(*) from quota_request",Integer.class));
        URI saved=base;
        try(var rotated=boot(true,"43")) {
            var next=rotated.getBean(Ledger.class);
            denied(()->next.reserve(owner,UUID.randomUUID(),job));
            denied(()->next.reserve(other,UUID.randomUUID(),job));
            fresh(); subject=43; request(begin(),null);
            stage(200,"READY");
            assertEquals("TRIAL_UNAVAILABLE",json.readTree(admin("overview",null).body()).get("scope").asString());
            assertEquals("TRIAL",json.readTree(admin("quota",null).body()).get("savedScope").asString());
        } finally { base=saved; subject=42; browser=operatorBrowser; }
        assertEquals(200,admin("quota",budget.replace("version=0","version=20261229"),headers).statusCode());
        assertEquals(owner.accountId(),sql.queryForObject("select trial_account from quota_active",UUID.class));
        assertEquals(owner.accountId(),sql.queryForObject("select target from admin_audit where action='TRIAL'",UUID.class));
        denied(()->ledger.reserve(other,UUID.randomUUID(),job));
        var pending=ledger.reserve(owner,UUID.randomUUID(),job);
        var retry=ledger.reserve(owner,UUID.randomUUID(),job);
        var settlement=app.getBean(Settlement.class);
        settlement.finish(ledger.claim(retry),new Settlement.Outcome(Settlement.Kind.CAPABILITY_REJECTED,
                new Settlement.Usage(1,0,0),false));
        try(var pool=java.util.concurrent.Executors.newVirtualThreadPerTaskExecutor();
            var conn=sql.getDataSource().getConnection(); var statement=conn.createStatement()) {
            conn.setAutoCommit(false);
            statement.executeUpdate("update identities set account_id=(select account_id from identities where subject='43') where subject='42'");
            var reserve=pool.submit(()->denied(()->ledger.reserve(owner,UUID.randomUUID(),job)));
            var claim=pool.submit(()->denied(()->ledger.claim(pending)));
            var fallback=pool.submit(()->denied(()->ledger.claimFallback(retry)));
            long until=System.nanoTime()+5_000_000_000L;
            while(sql.queryForObject("select count(*) from pg_stat_activity where cardinality(pg_blocking_pids(pid))>0",Integer.class)<3)
                assertTrue(System.nanoTime()<until,"all three decisions must wait for the binding transaction");
            conn.commit();
            reserve.get(); claim.get(); fallback.get();
        }
        denied(()->ledger.reserve(other,UUID.randomUUID(),job));
        assertEquals(0,ledger.quota(owner).reserved());
        assertEquals(1,sql.queryForObject("select count(*) from quota_attempt",Integer.class));
        sql.update("update identities set account_id=(select id from accounts where public_id=?) where subject='42'",owner.accountId());
        now=now.plusSeconds(1);
        long policy=sql.queryForObject("select version from quota_active",Long.class);
        var bounds=new Ledger.Bounds(policy,128,128,0,1250000,null,1,20261229L);
        var trace=ledger.reserve(owner,UUID.randomUUID(),job,bounds,id->{});
        sql.update("update quota_request set queue_ms=37 where id=?",trace);
        var first=ledger.claim(trace);
        settlement.finish(first,new Settlement.Outcome(Settlement.Kind.CAPABILITY_REJECTED,null,false));
        now=now.plusMillis(250);
        settlement.finish(ledger.claimFallback(trace),new Settlement.Outcome(Settlement.Kind.CANCELLED,
                new Settlement.Usage(31,2,0),true));
        String shortId=trace.toString().substring(0,8);
        assertFalse(request("/account",null).body().contains(shortId));
        var history=admin("requests",null);
        assertEquals(200,history.statusCode());
        for(String secret:List.of(trace.toString(),first.toString(),owner.accountId().toString(),"dummy-secret","sk-","0123456789abcdef","apiKey"))
            assertFalse(history.body().contains(secret));
        var calls=json.readTree(history.body()).get("items");
        assertEquals(3,calls.size());
        String pendingNumber=pending.toString().substring(0,8);
        var released=calls.get(1).get("number").asString().equals(pendingNumber)?calls.get(1):calls.get(2);
        assertEquals(pendingNumber,released.get("number").asString());
        assertEquals(0,released.get("attempts").size());
        assertTrue(released.get("model").isNull() && released.get("provider").isNull());
        assertTrue(released.get("elapsedMs").isNull());
        assertEquals(403,admin("requests",null,"Authorization","Bearer learning").statusCode());
        assertEquals(400,admin("requests",null,"X-Cursor","bad").statusCode());
        assertEquals(400,admin("requests",null,"X-Limit","51").statusCode());
        var page=admin("requests",null,"X-Limit","1");
        assertEquals(200,page.statusCode());
        for(String secret:List.of(trace.toString(),owner.accountId().toString(),first.toString(),"Go","digest","idem","sk-"))
            assertFalse(page.body().contains(secret));
        var rows=json.readTree(page.body());
        assertEquals(1,rows.get("items").size());
        var latest=rows.at("/items/0");
        assertEquals(shortId,latest.get("number").asString());
        assertTrue(latest.get("userRef").asString().matches("[0-9a-f]{12}"));
        assertEquals(released.get("userRef"),latest.get("userRef"));
        assertEquals("deepseek-flash",latest.get("model").asString());
        assertEquals("deepseek",latest.get("provider").asString());
        assertTrue(released.get("queueMs").isNull());
        assertEquals(37L,latest.get("queueMs").asLong());
        assertEquals(250L,latest.get("elapsedMs").asLong());
        assertEquals("CHROME",latest.get("client").asString());
        assertEquals("CORE",latest.get("task").asString());
        assertEquals(1,latest.at("/attempts/0/ordinal").asInt());
        assertTrue(latest.at("/attempts/0/result").asString().contains("流式被拒"));
        assertEquals(2,latest.at("/attempts/1/ordinal").asInt());
        assertTrue(latest.at("/attempts/1/result").asString().contains("取消"));
        assertEquals("31 / 2 / 0",latest.at("/attempts/1/tokens").asString());
        assertEquals("ESTIMATE",latest.at("/attempts/1/meter").asString());
        assertEquals("1",rows.at("/items/0/points").asString());
        assertEquals(2,rows.at("/items/0/attempts").size());
        assertTrue(rows.at("/items/0").has("modelVersion") && rows.at("/items/0").has("priceVersion"));
        assertEquals("0",rows.at("/items/0/attempts/1/cached").asString());
        assertEquals("UNKNOWN",rows.at("/items/0/attempts/0/meter").asString());
        assertEquals("0.000078",rows.at("/items/0/attempts/1/yuan").asString());
        var older=json.readTree(admin("requests",null,"X-Cursor",rows.get("next").asString()).body());
        assertEquals(2,older.get("items").size());
        var middle=json.readTree(admin("requests",null,"X-Limit","1","X-Cursor",rows.get("next").asString()).body());
        var lastPage=json.readTree(admin("requests",null,"X-Cursor",middle.get("next").asString()).body());
        assertEquals(older.at("/items/1"),lastPage.at("/items/0"));
        assertTrue(lastPage.get("next").isNull());
        assertEquals(1,older.at("/items/0/attempts").size()+older.at("/items/1/attempts").size());
        assertEquals("RELEASED",older.at("/items/1/status").asString());
        assertEquals("RELEASED",older.at("/items/0/status").asString());
        settlement.verifyUsage(first,new Settlement.Usage(5,0,0));
        var corrected=json.readTree(admin("requests",null).body());
        assertEquals("0.000088",corrected.at("/items/0/site").asString());
        assertEquals("1",corrected.at("/items/0/points").asString());
        var verified=corrected.at("/items/0/attempts/0");
        assertTrue(verified.get("result").asString().contains("流式被拒"));
        assertEquals("5 / 0 / 0",verified.get("tokens").asString());
        assertEquals("ESTIMATE",verified.get("meter").asString());
        assertEquals("0.000010",verified.get("yuan").asString());
        sql.update("update quota_attempt set reason=null,input_tokens=null,output_tokens=null,hidden_tokens=null where id=?",first);
        var legacy=json.readTree(admin("requests",null).body()).at("/items/0/attempts/0");
        assertTrue(legacy.get("tokens").isNull());
        assertEquals("原因未知，请核对供应商记录",legacy.get("result").asString());
        assertEquals("ESTIMATE",legacy.get("meter").asString());
        assertEquals("0.000010",legacy.get("yuan").asString());
        sql.update("update quota_attempt set dispatched_at=now()-interval '49 hours' where request_id=?",trace);
        sql.update("update quota_request set created_at=now()-interval '49 hours' where id=?",trace);
        assertFalse(admin("requests",null).body().contains(shortId));
        var stale=ledger.reserve(owner,UUID.randomUUID(),job);
        var oldRetry=ledger.reserve(owner,UUID.randomUUID(),job);
        settlement.finish(ledger.claim(oldRetry),new Settlement.Outcome(Settlement.Kind.CAPABILITY_REJECTED,
                new Settlement.Usage(1,0,0),false));
        assertEquals(403,request("/console",token+"&action=pause").statusCode());
        assertEquals(200,admin("scope","scope=PAUSED",headers).statusCode());
        var paused=json.readTree(admin("quota",null).body());
        String version=paused.get("version").asString();
        String open="scope=OPEN&confirm=OPEN&model=1&version="+version+"&epoch=";
        assertEquals(409,admin("scope",open+"0",headers).statusCode());
        assertEquals(200,admin("scope",open+paused.get("epoch").asString(),headers).statusCode());
        denied(()->ledger.claimFallback(oldRetry));
        assertTrue(request("/account",null).body().contains("服务可用"));
        denied(()->ledger.claim(stale));
        assertEquals("OPEN",json.readTree(admin("quota",null).body()).get("scope").asString());
        String used=json.readTree(admin("quota",null).body()).get("used").asString();
        int attempts=sql.queryForObject("select count(*) from quota_attempt",Integer.class);
        assertEquals(200,admin("quota",budget.replace("900","800").replace("1.25",used).replace("version=0","version="+version),headers).statusCode());
        var lowered=json.readTree(admin("quota",null).body());
        assertEquals("OPEN",lowered.get("scope").asString());
        assertEquals("ALL",lowered.get("pressure").asString());
        assertEquals("SITE_BUDGET",assertThrows(ResponseStatusException.class,
                ()->ledger.reserve(owner,UUID.randomUUID(),job)).getReason());
        assertEquals(attempts,sql.queryForObject("select count(*) from quota_attempt",Integer.class));
        assertEquals(3,sql.queryForObject("select count(*) from quota_policy",Integer.class));
        assertEquals(403,request("/console",token+"&action=pause").statusCode());
        assertEquals(200,admin("scope","scope=PAUSED",headers).statusCode());
        account=request("/account",null).body();
        assertTrue(account.contains("已暂停") && account.contains("800"));
        assertEquals(8,sql.queryForObject("select count(*) from admin_audit where operator='github:42'",Integer.class));
        assertEquals(0,sql.queryForObject("select count(*) from quota_attempt a join quota_request r on r.id=a.request_id where r.account_id=?",Integer.class,other.accountId()));
        assertEquals(200,admin(ROTATE,DRAFT.replace("=0&","=1&"),headers).statusCode());
        var pinned=json.readTree(admin("quota",null).body());
        assertEquals(1,pinned.get("model").asInt());
        assertTrue(pinned.get("verified").asBoolean());
        assertEquals("OPEN",pinned.get("savedScope").asString());
        now=now.plusSeconds(1800);
        assertEquals("/manage",location(request("/console",null)));
        var expired=admin("requests",null);
        assertEquals(401,expired.statusCode());
        assertFalse(expired.body().contains(oldRetry.toString().substring(0,8)));
        assertEquals(403,request("/console",token+setup).statusCode());
        stage(401,"SIGN_IN_REQUIRED");
    }

    void denied(Runnable action) {
        assertEquals("QUOTA_PAUSED",assertThrows(ResponseStatusException.class,action::run).getReason());
    }
    DeviceSessionService.Principal device(String subject) {
        return app.getBean(DeviceSessionService.class).require(chromeToken(subject),"learning");
    }
    String chromeToken(String subject) {
        var sessions=app.getBean(DeviceSessionService.class);
        var token=UUID.randomUUID().toString();
        sessions.issue(app.getBean(IdentityService.class).owner("github",subject),"chrome",
                new OAuth2AccessToken(OAuth2AccessToken.TokenType.BEARER,token,now,now.plusSeconds(600),Set.of("learning")),
                new OAuth2RefreshToken(UUID.randomUUID().toString(),now));
        return token;
    }

    boolean firstSave;
    java.util.function.Consumer<org.springframework.context.support.GenericApplicationContext> customize;
    Object transport; // Test-only ModelDrafts.Transport (package-private in ai).
    ConfigurableApplicationContext boot(boolean configured) {
        return boot(configured,"42");
    }
    ConfigurableApplicationContext boot(boolean configured,String allowed) {
        return boot(configured,allowed,0,null);
    }
    ConfigurableApplicationContext boot(boolean configured,String allowed,int port,dev.codetui.syntax.ai.Provider model) {
        return boot(configured,allowed,port,model,Map.of());
    }
    ConfigurableApplicationContext boot(boolean configured,String allowed,int port,dev.codetui.syntax.ai.Provider model,
                                         Map<String,Object> overrides) {
        var boot = new SpringApplication(Server.class);
        boot.setAdditionalProfiles("local");
        boot.addInitializers(ctx -> {
            if(transport!=null) ctx.getBeanFactory().registerSingleton("loopback",transport);
            if(model!=null) ctx.getBeanFactory().registerSingleton("model",model);
            var props = new HashMap<String,Object>();
            props.put("spring.datasource.url", db.getJdbcUrl());
            props.put("spring.datasource.username", db.getUsername());
            props.put("spring.datasource.password", db.getPassword());
            props.put("login.github.id", configured ? "test" : "");
            props.put("login.github.secret", configured ? "fixture" : "");
            props.put("spring.data.redis.host",redis.getHost());
            props.put("spring.data.redis.port",redis.getMappedPort(6379));
            props.put("local-console.directory",privateDir.toString());
            props.put("local-console.github-id",allowed);
            props.put("quota.digest-key",Base64.getEncoder().encodeToString(new byte[32]));
            props.put("models.master-key",overrides.containsKey("spring.flyway.default-schema")?"":"ab".repeat(32));
            if (configured) {
                props.put("login.github.authorize", fake + "/authorize");
                props.put("login.github.token", fake + "/token");
                props.put("login.github.user", fake + "/user");
            }
            if(firstSave) {
                props.remove("models.master-key");
                props.remove("quota.digest-key");
                customize.accept((org.springframework.context.support.GenericApplicationContext)ctx);
            }
            props.putAll(overrides);
            ctx.getEnvironment().getPropertySources().addFirst(new MapPropertySource("fixture", props));
            ctx.getBeanFactory().registerSingleton("clock", new Clock() {
                public ZoneId getZone() { return ZoneOffset.UTC; }
                public Clock withZone(ZoneId zone) { return Clock.fixed(now, zone); }
                public Instant instant() { return now; }
            });
        });
        var context = boot.run("--server.port="+port, "--server.address=127.0.0.1");
        base = URI.create("http://127.0.0.1:" + context.getEnvironment().getRequiredProperty("local.server.port"));
        return context;
    }

    @BeforeAll void start() throws Exception {
        startDependencies();
        app = boot(true);
    }
    void startDependencies() throws Exception {
        db.start(); redis.start();
        github = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        fake = "http://127.0.0.1:" + github.getAddress().getPort();
        github.createContext("/authorize", req -> {
            var p = params(req.getRequestURI().getRawQuery());
            String code = UUID.randomUUID().toString();
            codes.put(code, p.get("code_challenge"));
            req.getResponseHeaders().set("Location", (browserCallback ? base.resolve("/login/github/callback").toString() : CALLBACK) + "?code=" + code + "&state=" + enc(p.get("state")));
            req.sendResponseHeaders(302, -1);
            req.close();
        });
        github.createContext("/token", req -> {
            var p = params(new String(req.getRequestBody().readAllBytes(), UTF_8));
            String challenge = Base64.getUrlEncoder().withoutPadding().encodeToString(
                    digest(p.getOrDefault("code_verifier", "")));
            boolean ok = challenge.equals(codes.remove(p.get("code"))) && CALLBACK.equals(p.get("redirect_uri"))
                    && "fixture".equals(p.get("client_secret")) && "test".equals(p.get("client_id"))
                    && req.getRequestHeaders().getFirst("Accept").contains("application/json");
            reply(req, ok, "{\"access_token\":\"fixture-token\",\"token_type\":\"bearer\",\"scope\":\"\"}");
        });
        github.createContext("/user", req -> reply(req,
                "Bearer fixture-token".equals(req.getRequestHeaders().getFirst("Authorization")), "{\"id\":"+subject+"}"));
        github.start();
    }

    static byte[] digest(String value) {
        try { return MessageDigest.getInstance("SHA-256").digest(value.getBytes(UTF_8)); }
        catch (Exception e) { throw new AssertionError(e); }
    }
    static void reply(com.sun.net.httpserver.HttpExchange req, boolean ok, String body) throws java.io.IOException {
        req.getResponseHeaders().set("Content-Type", "application/json");
        if (!ok) body = "{\"error\":\"bad_verification_code\"}";
        req.sendResponseHeaders(200, body.length());
        try (var out = req.getResponseBody()) { out.write(body.getBytes(UTF_8)); }
    }
    @AfterAll void stop() {
        if (app != null) app.close();
        if (github != null) github.stop(0);
        db.close(); redis.close();
    }
    @BeforeEach void fresh() { browser = HttpClient.newBuilder().cookieHandler(new CookieManager()).build(); }

    @Test void bootstrapProof() throws Exception {
        try(var pg=new PostgreSQLContainer("postgres:17-alpine").withDatabaseName("syntax_real").withUsername("syntax_real")) {
            pg.start();
            org.flywaydb.core.Flyway.configure().dataSource(pg.getJdbcUrl(),pg.getUsername(),pg.getPassword()).load().migrate();
            pg.copyFileToContainer(org.testcontainers.utility.MountableFile.forClasspathResource("bootstrap-unused-v15.sql"),"/tmp/proof.sql");
            String[] cmd={"psql","-XqAtw","-v","ON_ERROR_STOP=1","-U","syntax_real","-d","syntax_real","-f","/tmp/proof.sql"};
            var occupied=pg.execInContainer("psql","-XqAtw","-v","ON_ERROR_STOP=1","-U","syntax_real","-d","syntax_real",
                    "-c","insert into model_draft(version,model,price_version,master_id,nonce,ciphertext,operator) values(1,'deepseek-flash',20261229,repeat('a',32)::bytea,repeat('b',12)::bytea,'sealed','fixture')",
                    "-f","/tmp/proof.sql");
            assertEquals(0,occupied.getExitCode(),occupied.getStderr());
            assertEquals("",occupied.getStdout());
            // Recreate only this disposable database's schema for the successful first-run case.
            var flyway=org.flywaydb.core.Flyway.configure().cleanDisabled(false).dataSource(pg.getJdbcUrl(),pg.getUsername(),pg.getPassword()).load();
            flyway.clean();
            flyway.migrate();
            var archived=pg.execInContainer("psql","-XqAtw","-v","ON_ERROR_STOP=1","-U","syntax_real","-d","syntax_real",
                    "-c","insert into usage_archive values(current_date,'SITE',0,1,now())","-f","/tmp/proof.sql");
            assertEquals(0,archived.getExitCode(),archived.getStderr());
            assertEquals("",archived.getStdout());
            flyway.clean();
            flyway.migrate();
            var data=new org.springframework.jdbc.datasource.DriverManagerDataSource(pg.getJdbcUrl(),pg.getUsername(),pg.getPassword());
            var jdbc=new org.springframework.jdbc.core.JdbcTemplate(data);
            var cluster=jdbc.queryForObject("select system_identifier from pg_control_system()",String.class);
            var owner=UUID.randomUUID();
            jdbc.update("insert into accounts(public_id) values(?)",owner);
            jdbc.update("insert into identities(provider,subject,account_id) select 'github','42',id from accounts");
            var tx=new org.springframework.transaction.support.TransactionTemplate(new org.springframework.jdbc.datasource.DataSourceTransactionManager(data));
            assertFalse(LocalKeyBootstrap.prove(jdbc,tx,Set.of(),"0",owner,"42",()->true,true));
            assertFalse(LocalKeyBootstrap.prove(jdbc,tx,Set.of(),cluster,owner,"43",()->true,true));
            try(var foreign=data.getConnection()) {
                assertFalse(LocalKeyBootstrap.prove(jdbc,tx,Set.of(),cluster,owner,"42",()->true,true));
            }
            assertFalse(LocalKeyBootstrap.prove(jdbc,tx,Set.of(),cluster,owner,"42",()->false,true));
            assertTrue(LocalKeyBootstrap.prove(jdbc,tx,Set.of(),cluster,owner,"42",()->true,false));
            assertTrue(LocalKeyBootstrap.prove(jdbc,tx,Set.of(),cluster,owner,"42",()->true,true));
            assertFalse(LocalKeyBootstrap.prove(jdbc,tx,Set.of(),cluster,owner,"42",()->true,true));
            assertEquals("",pg.execInContainer(cmd).getStdout());
            flyway.clean();
            flyway.migrate();
            var first=pg.execInContainer(cmd);
            assertEquals(0,first.getExitCode(),first.getStderr());
            assertEquals("EMPTY",first.getStdout().strip());
            assertEquals("",pg.execInContainer(cmd).getStdout());
        }
    }

    @Test void disabled() throws Exception {
        URI saved = base;
        try (var empty = boot(false)) {
            var page = request("/login/page", null).body();
            assertFalse(page.contains("<form"));
            assertTrue(page.contains("未配置"));
            var env = empty.getEnvironment();
            assertEquals("https://github.com/login/oauth/authorize", env.getProperty("login.github.authorize"));
            assertEquals("https://github.com/login/oauth/access_token", env.getProperty("login.github.token"));
            assertEquals("https://api.github.com/user", env.getProperty("login.github.user"));
        } finally { base = saved; }
    }

    @Test void retryThenAccount() throws Exception {
        String first = begin();
        error(first + "&error=access_denied", "取消");
        error(first, "过期");
        error("/login/github/callback?code=bad&state=" + enc(params(URI.create(begin()).getRawQuery()).get("state")), "失败");
        String expired = begin();
        now = now.plusSeconds(301);
        error(expired, "过期");
        assertEquals("/account", location(request(begin(), null)));
        assertTrue(request("/account", null).body().contains("账号与设备"));
    }
    void error(String path, String message) throws Exception {
        var response = request(path, null);
        assertEquals(403, response.statusCode());
        assertTrue(response.body().contains(message) && response.body().contains("重试"));
    }
    @Test void bothPublicClients() throws Exception {
        String idea = grant("idea", "http://127.0.0.1:52123/oauth/callback");
        fresh();
        String chrome = grant("chrome", "https://gncenmibgbfjkolajppdkpehhomdlcna.chromiumapp.org/oauth/callback");
        assertEquals(idea, chrome);
        assertEquals(app.getBean(IdentityService.class).owner("github", "42").toString(), idea);
    }
    String grant(String client, String callback) throws Exception {
        String path = "/oauth2/authorize?client_id=" + client + "&response_type=code&redirect_uri=" + enc(callback)
                + "&scope=learning%20quota.read&state=plugin&code_challenge_method=S256"
                + "&code_challenge=E9Melhoa2OwvFrEMTJguCHaoeK1t8URWbuGJSstw-cM";
        assertEquals("/login/page", URI.create(location(request(path, null))).getPath());
        String pending = begin();
        error(pending.replaceFirst("code=[^&]+", "error=access_denied"), "取消");
        assertEquals(path, location(request(begin(), null)));
        String consent = location(request(path, null));
        String page = request(consent, null).body();
        assertTrue(page.contains("确认设备授权"));
        assertTrue(page.contains("GitHub 数字 ID：42") && page.contains("同意平台处理并授权此设备"));
        assertTrue(page.contains("第三方 AI 服务商处理") && page.contains("服务商可能变更"));
        assertFalse(page.matches("(?is).*(deepseek|供应商|接收地址|baseUrl|api[-_ ]?key).*"));
        String redirect = location(request("/oauth2/authorize", "client_id=" + client + "&scope=learning&scope=quota.read"
                + "&state=" + enc(field(page, "state")) + "&_csrf=" + enc(field(page, "_csrf"))));
        assertTrue(redirect.startsWith(callback + "?"));
        var params = params(URI.create(redirect).getRawQuery());
        assertEquals("plugin", params.get("state"));
        fresh();
        var result = request("/oauth2/token", "grant_type=authorization_code&client_id=" + client + "&redirect_uri="
                + enc(callback) + "&code=" + enc(params.get("code")) + "&code_verifier=dBjftJeZ4CVP-mB92K27uhbUJU1p1r_wW1gFWFOEjXk");
        assertEquals(200, result.statusCode());
        var tokens = json.readTree(result.body());
        assertFalse(tokens.get("refresh_token").asString().isBlank());
        for(String endpoint:List.of("session","overview","requests"))
            assertEquals(403,admin(endpoint,null,"Authorization","Bearer "+tokens.get("access_token").asString()).statusCode());
        var me = browser.send(HttpRequest.newBuilder(base.resolve("/api/v1/me"))
                .header("Authorization", "Bearer " + tokens.get("access_token").asString()).build(), HttpResponse.BodyHandlers.ofString());
        assertEquals(200, me.statusCode());
        return json.readTree(me.body()).get("accountId").asString();
    }
    String begin() throws Exception {
        String page = request("/login/page", null).body();
        assertTrue(page.contains("使用 GitHub 登录"));
        assertFalse(page.contains("/login/email"));
        String url = location(request("/login/github", "_csrf=" + enc(field(page, "_csrf"))));
        assertTrue(url.startsWith(fake + "/authorize?"));
        var p = params(URI.create(url).getRawQuery());
        assertEquals("S256", p.get("code_challenge_method"));
        assertEquals(CALLBACK, p.get("redirect_uri"));
        assertFalse(p.get("state").isBlank());
        assertFalse(url.contains("fixture"));
        String redirect = location(request(url, null));
        assertTrue(redirect.startsWith(CALLBACK + "?"));
        return redirect.substring("http://127.0.0.1:18765".length());
    }
    HttpResponse<String> request(String path, String body) throws Exception {
        URI uri = base.resolve(path);
        assertTrue(uri.toString().startsWith(base + "/") || uri.toString().startsWith(fake + "/"));
        var builder = HttpRequest.newBuilder(uri);
        if(path.equals("/console") && body!=null) builder.header("Origin",base.toString());
        if (body != null) builder.header("Content-Type", "application/x-www-form-urlencoded").POST(HttpRequest.BodyPublishers.ofString(body));
        return browser.send(builder.build(), HttpResponse.BodyHandlers.ofString());
    }
    static String location(HttpResponse<String> response) {
        assertEquals(302, response.statusCode());
        return response.headers().firstValue("Location").orElseThrow();
    }
    static String enc(String value) { return URLEncoder.encode(value, UTF_8); }
    static Map<String,String> params(String query) {
        var result = new HashMap<String,String>();
        for (String item : query.split("&")) {
            var pair = item.split("=", 2);
            result.put(pair[0], URLDecoder.decode(pair[1], UTF_8));
        }
        return result;
    }
    static String field(String page, String name) {
        var matcher = Pattern.compile("name=\"" + name + "\" value=\"([^\"]+)\"").matcher(page);
        assertTrue(matcher.find());
        return matcher.group(1);
    }
}
