package dev.codetui.syntax.identity;

import com.sun.net.httpserver.HttpServer;
import dev.codetui.syntax.Server;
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
    HttpClient browser;
    volatile Instant now = Instant.now();

    ConfigurableApplicationContext boot(boolean configured) {
        var boot = new SpringApplication(Server.class);
        boot.setAdditionalProfiles("local");
        boot.addInitializers(ctx -> {
            var props = new HashMap<String,Object>();
            props.put("spring.datasource.url", db.getJdbcUrl());
            props.put("spring.datasource.username", db.getUsername());
            props.put("spring.datasource.password", db.getPassword());
            props.put("login.github.id", configured ? "test" : "");
            props.put("login.github.secret", configured ? "fixture" : "");
            if (configured) {
                props.put("login.github.authorize", fake + "/authorize");
                props.put("login.github.token", fake + "/token");
                props.put("login.github.user", fake + "/user");
            }
            ctx.getEnvironment().getPropertySources().addFirst(new MapPropertySource("fixture", props));
            ctx.getBeanFactory().registerSingleton("clock", new Clock() {
                public ZoneId getZone() { return ZoneOffset.UTC; }
                public Clock withZone(ZoneId zone) { return Clock.fixed(now, zone); }
                public Instant instant() { return now; }
            });
        });
        var context = boot.run("--server.port=0", "--server.address=127.0.0.1");
        base = URI.create("http://127.0.0.1:" + context.getEnvironment().getRequiredProperty("local.server.port"));
        return context;
    }

    @BeforeAll void start() throws Exception {
        db.start();
        github = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        fake = "http://127.0.0.1:" + github.getAddress().getPort();
        github.createContext("/authorize", req -> {
            var p = params(req.getRequestURI().getRawQuery());
            String code = UUID.randomUUID().toString();
            codes.put(code, p.get("code_challenge"));
            req.getResponseHeaders().set("Location", CALLBACK + "?code=" + code + "&state=" + enc(p.get("state")));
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
                "Bearer fixture-token".equals(req.getRequestHeaders().getFirst("Authorization")), "{\"id\":42}"));
        github.start();
        app = boot(true);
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
        db.close();
    }
    @BeforeEach void fresh() { browser = HttpClient.newBuilder().cookieHandler(new CookieManager()).build(); }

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
