package dev.codetui.syntax.identity;

import com.sun.net.httpserver.HttpServer;
import dev.codetui.syntax.Server;
import java.net.*;
import java.net.http.*;
import java.time.*;
import java.util.*;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.regex.Pattern;
import org.junit.jupiter.api.*;
import org.springframework.boot.SpringApplication;
import org.springframework.context.ConfigurableApplicationContext;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.mail.SimpleMailMessage;
import org.springframework.mail.javamail.JavaMailSenderImpl;
import org.testcontainers.postgresql.PostgreSQLContainer;
import static org.junit.jupiter.api.Assertions.*;

@TestInstance(TestInstance.Lifecycle.PER_CLASS)
class LoginTest {
    final PostgreSQLContainer db = new PostgreSQLContainer("postgres:17-alpine");
    final HttpClient client = HttpClient.newHttpClient();
    final List<String> messages = Collections.synchronizedList(new ArrayList<>());
    final AtomicInteger exchanges = new AtomicInteger();
    final String email = "a@example.invalid";
    HttpServer github;
    ConfigurableApplicationContext app;
    JdbcTemplate jdbc;
    URI base;
    String cookie;
    volatile Instant now = Instant.now();

    @BeforeAll void start() throws Exception {
        db.start();
        github = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        github.createContext("/", req -> {
            String json;
            if (req.getRequestURI().getPath().equals("/token")) {
                exchanges.incrementAndGet();
                json = "{\"access_token\":\"fake\",\"token_type\":\"bearer\"}";
            } else {
                if (!"Bearer fake".equals(req.getRequestHeaders().getFirst("Authorization"))) {
                    req.sendResponseHeaders(401, -1); req.close(); return;
                }
                json = "{\"id\":42,\"email\":\"a@example.invalid\",\"login\":\"mutable\"}";
            }
            req.getResponseHeaders().set("Content-Type", "application/json");
            req.sendResponseHeaders(200, json.length());
            try (var out = req.getResponseBody()) { out.write(json.getBytes()); }
        });
        github.start();
        String fake = "http://127.0.0.1:" + github.getAddress().getPort();
        var boot = new SpringApplication(Server.class);
        boot.addInitializers(ctx -> ctx.getBeanFactory().registerSingleton("loginClock", new Clock() {
            public ZoneId getZone() { return ZoneOffset.UTC; }
            public Clock withZone(ZoneId zone) { return Clock.fixed(now, zone); }
            public Instant instant() { return now; }
        }));
        boot.addInitializers(ctx -> ctx.getBeanFactory().registerSingleton("fakeMail", new JavaMailSenderImpl() {
            @Override public void send(SimpleMailMessage... mail) { messages.add(mail[0].getText()); }
        }));
        app = boot.run("--server.port=0", "--server.address=127.0.0.1",
                "--spring.datasource.url=" + db.getJdbcUrl(), "--spring.datasource.username=" + db.getUsername(),
                "--spring.datasource.password=" + db.getPassword(), "--login.key=" + UUID.randomUUID(),
                "--login.from=test@example.invalid", "--login.budget=3", "--login.github.id=test",
                "--login.github.secret=" + UUID.randomUUID(), "--login.github.authorize=" + fake + "/authorize",
                "--login.github.token=" + fake + "/token", "--login.github.user=" + fake + "/user",
                "--login.github.callback=" + fake + "/login/github/callback");
        base = URI.create("http://127.0.0.1:" + app.getEnvironment().getRequiredProperty("local.server.port"));
        jdbc = app.getBean(JdbcTemplate.class);
    }

    @Test void bindingWaitsForDeletionAndRechecksAccount() throws Exception {
        var identities = app.getBean(IdentityService.class);
        var devices = app.getBean(dev.codetui.syntax.security.DeviceSessionService.class);
        var account = identities.resolve("test", "original");
        var tx = app.getBean(org.springframework.transaction.support.TransactionTemplate.class);
        try (var pool = java.util.concurrent.Executors.newSingleThreadExecutor()) {
            var binding = tx.execute(status -> {
                devices.delete(account);
                var attempt = pool.submit(() -> identities.bind(account, "test", "late"));
                // Hold the real deletion open until PostgreSQL reports a waiter (or an unsafe insert finishes).
                long deadline = System.nanoTime() + Duration.ofSeconds(5).toNanos();
                while (!attempt.isDone() && !jdbc.queryForObject("""
                        select exists(select from pg_locks where not granted and pg_backend_pid()=any(pg_blocking_pids(pid)))
                        """, Boolean.class)) {
                    assertTrue(System.nanoTime() < deadline, "no binding query reached the lock");
                }
                return attempt;
            });
            assertFalse(binding.get(5, java.util.concurrent.TimeUnit.SECONDS));
        }
        assertNull(identities.owner("test", "late"));
        var fresh = identities.resolve("test", "late");
        assertNotEquals(account, fresh);
        jdbc.update("update accounts set disabled=true where public_id=?", fresh);
        assertFalse(identities.bind(fresh, "test", "disabled"));
    }

    @AfterAll void stop() {
        if (app != null) app.close();
        if (github != null) github.stop(0);
        db.close();
    }

    @BeforeEach void reset() {
        cookie = "";
        messages.clear();
        exchanges.set(0);
        jdbc.execute("truncate accounts cascade");
        jdbc.execute("truncate login_codes, login_limits");
    }

    @Test void oneUseAndNoImplicitLink() throws Exception {
        send(email);
        assertEquals(1, messages.size());
        String code = code();
        String initial = cookie;
        assertTrue(verify(code));
        assertNotEquals(initial, cookie);
        assertFalse(verify(code));
        UUID emailId = account();
        assertEquals(401, request("/api/v1/ai/core", "").statusCode());
        cookie = "";
        assertEquals(302, callback(state()));
        assertNotEquals(emailId, account());
        assertEquals("42", jdbc.queryForObject("select subject from identities where provider='github'", String.class));
        send(email);
        assertEquals(1, messages.size());
        send("b@example.invalid"); send("c@example.invalid");
        assertEquals(3, messages.size());
        send("d@example.invalid");
        assertEquals(3, messages.size());
    }

    @Test void csrfAndState() throws Exception {
        assertEquals(403, request("/login/email/start", "email=" + email).statusCode());
        String state = state();
        assertEquals(403, callback("forged"));
        assertEquals(0, exchanges.get());
        String valid = state();
        assertEquals(302, callback(valid));
        assertEquals(403, callback(valid));
        assertEquals(1, exchanges.get());
        assertEquals(403, request("/login/bind", "").statusCode());
    }

    @Test void bindRequiresBothProofs() throws Exception {
        send(email); assertTrue(verify(code()));
        UUID id = account();
        assertEquals(302, post("bind", ""));
        assertEquals(403, post("github", ""));
        jdbc.update("update login_codes set sent_at=now()-interval '61 seconds'");
        send(email); assertTrue(verify(code()));
        assertEquals(302, callback(state()));
        cookie = "";
        assertEquals(302, callback(state()));
        assertEquals(id, account());
    }

    @Test void expiredBindingRejectsCallbackThenAllowsFreshLogin() throws Exception {
        send(email); assertTrue(verify(code()));
        UUID original = account();
        assertEquals(302, post("bind", ""));
        jdbc.update("update login_codes set sent_at=now()-interval '61 seconds'");
        send(email); assertTrue(verify(code()));
        now = now.plusSeconds(60);
        String pending = state();
        now = now.plusSeconds(240);
        assertEquals(403, callback(pending));
        assertEquals(original, account());
        assertEquals(1, jdbc.queryForObject("select count(*) from identities", Integer.class));
        assertEquals(403, callback(pending));
        assertEquals(302, callback(state()));
        assertNotEquals(original, account());
    }

    @Test void expiredBindingRejectsEmailThenAllowsFreshLogin() throws Exception {
        assertEquals(302, callback(state()));
        UUID original = account();
        assertEquals(302, post("bind", ""));
        assertEquals(302, callback(state()));
        send(email);
        now = now.plusSeconds(301);
        assertEquals(403, post("email/verify", "email=" + email + "&code=" + code()));
        assertEquals(original, account());
        assertEquals(1, jdbc.queryForObject("select count(*) from identities", Integer.class));
        assertFalse(verify(code()));
        jdbc.update("update login_codes set sent_at=now()-interval '61 seconds'");
        send(email); assertTrue(verify(code()));
        assertNotEquals(original, account());
    }

    @Test void cannotStealExistingIdentity() throws Exception {
        send(email); assertTrue(verify(code()));
        cookie = "";
        assertEquals(302, callback(state()));
        assertEquals(302, post("bind", ""));
        assertEquals(302, callback(state()));
        jdbc.update("update login_codes set sent_at=now()-interval '61 seconds'");
        send(email); assertFalse(verify(code()));
        assertEquals(2, jdbc.queryForObject("select count(distinct account_id) from identities", Integer.class));
    }

    @Test void bindingRejectsCodeSentBeforeProof() throws Exception {
        send(email);
        assertEquals(302, callback(state()));
        assertEquals(302, post("bind", ""));
        assertEquals(302, callback(state()));
        assertFalse(verify(code()));
    }

    @Test void concurrentConsumptionAndLimits() throws Exception {
        var limits = app.getBean(LoginLimits.class);
        String code = limits.issue(email, "source", "session");
        assertNotNull(code);
        try (var pool = java.util.concurrent.Executors.newVirtualThreadPerTaskExecutor()) {
            var first = pool.submit(() -> limits.verify(email, "source", code, "session"));
            var second = pool.submit(() -> limits.verify(email, "other", code, "session"));
            assertNotEquals(first.get(), second.get());
        }
        jdbc.update("update login_limits set used=30 where bucket='send:ip:source'");
        assertNull(limits.issue("b@example.invalid", "source", "session"));
        jdbc.update("update login_codes set sent_at=now()-interval '61 seconds'");
        jdbc.update("update login_limits set used=10 where bucket like 'send:email:%'");
        assertNull(limits.issue(email, "other", "session"));
        var tx = app.getBean(org.springframework.transaction.support.TransactionTemplate.class);
        assertNull(new LoginLimits(jdbc, tx, "", 3).issue("c@example.invalid", "other", "session"));
        assertNull(new LoginLimits(jdbc, tx, UUID.randomUUID().toString(), 0).issue("c@example.invalid", "other", "session"));
    }

    @Test void expiryAndAttempts() throws Exception {
        send(email);
        String code = code();
        for (int i = 0; i < 5; i++) assertFalse(verify(code.equals("123456") ? "654321" : "123456"));
        assertFalse(verify(code));
        jdbc.update("update login_codes set sent_at=now()-interval '61 seconds'");
        send(email);
        jdbc.update("update login_codes set sent_at=now()-interval '301 seconds'");
        assertFalse(verify(code()));
    }

    String code() { return match(messages.getLast(), "(\\d{6})"); }
    UUID account() { return UUID.fromString(requestPage().split("data-account=\"")[1].split("\"")[0]); }
    String requestPage() {
        try { return request("/login/page", null).body(); }
        catch (Exception e) { throw new AssertionError(e); }
    }
    void send(String address) throws Exception { post("email/start", "email=" + address); }
    boolean verify(String code) throws Exception { return post("email/verify", "email=" + email + "&code=" + code) == 302; }
    int callback(String state) throws Exception {
        return request("/login/github/callback?code=test&state=" + state, null).statusCode();
    }
    String state() throws Exception {
        var response = request("/login/github", token());
        String url = response.headers().firstValue("location").orElseThrow();
        assertFalse(url.contains("scope="));
        assertTrue(url.contains("code_challenge="));
        return match(url, "state=([^&]+)");
    }
    int post(String path, String body) throws Exception {
        return request("/login/" + path, token() + "&" + body).statusCode();
    }
    String token() { return "_csrf=" + match(requestPage(), "name=\"_csrf\" value=\"([^\"]+)"); }
    String match(String input, String regex) {
        var matcher = Pattern.compile(regex).matcher(input);
        assertTrue(matcher.find(), regex);
        return matcher.group(1);
    }
    HttpResponse<String> request(String path, String body) throws Exception {
        var builder = HttpRequest.newBuilder(base.resolve(path));
        if (!cookie.isEmpty()) builder.header("Cookie", cookie);
        if (body != null) builder.header("Content-Type", "application/x-www-form-urlencoded")
                .POST(HttpRequest.BodyPublishers.ofString(body));
        var response = client.send(builder.build(), HttpResponse.BodyHandlers.ofString());
        response.headers().firstValue("set-cookie").ifPresent(value -> {
            assertTrue(value.contains("Secure") && value.contains("HttpOnly") && value.contains("SameSite=Lax"));
            assertFalse(value.contains("Domain="));
            cookie = value.split(";")[0];
        });
        return response;
    }
}
