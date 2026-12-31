package dev.codetui.syntax.security;

import java.util.UUID;
import java.time.*;
import java.util.concurrent.*;
import dev.codetui.syntax.Server;
import org.junit.jupiter.api.Nested;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.TestInstance;
import org.springframework.boot.SpringApplication;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.mock.web.MockHttpServletResponse;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.web.context.WebApplicationContext;
import org.testcontainers.postgresql.PostgreSQLContainer;
import static org.springframework.security.test.web.servlet.request.SecurityMockMvcRequestPostProcessors.csrf;
import org.junit.jupiter.api.Test;
import org.springframework.context.annotation.Bean;
import org.springframework.mock.web.MockServletContext;
import org.springframework.security.config.annotation.web.builders.HttpSecurity;
import org.springframework.security.config.annotation.web.configuration.EnableWebSecurity;
import org.springframework.security.oauth2.core.AuthorizationGrantType;
import org.springframework.security.oauth2.server.authorization.OAuth2Authorization;
import org.springframework.security.oauth2.server.authorization.OAuth2AuthorizationCode;
import org.springframework.security.oauth2.core.ClientAuthenticationMethod;
import org.springframework.security.oauth2.server.authorization.client.InMemoryRegisteredClientRepository;
import org.springframework.security.oauth2.server.authorization.client.RegisteredClient;
import org.springframework.security.oauth2.server.authorization.client.RegisteredClientRepository;
import org.springframework.security.oauth2.server.authorization.settings.AuthorizationServerSettings;
import org.springframework.security.oauth2.server.authorization.settings.ClientSettings;
import org.springframework.security.oauth2.server.authorization.settings.OAuth2TokenFormat;
import org.springframework.security.oauth2.server.authorization.settings.TokenSettings;
import org.springframework.security.web.SecurityFilterChain;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;
import org.springframework.web.context.support.AnnotationConfigWebApplicationContext;
import org.springframework.web.util.UriComponentsBuilder;
import tools.jackson.databind.ObjectMapper;

import static org.junit.jupiter.api.Assertions.*;
import static org.springframework.security.test.web.servlet.request.SecurityMockMvcRequestPostProcessors.user;
import static org.springframework.security.test.web.servlet.setup.SecurityMockMvcConfigurers.springSecurity;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.*;

class DeviceGrantTest {
    private static final String CALLBACK = "http://127.0.0.1:51234/oauth/callback";
    // RFC 7636 Appendix B
    private static final String VERIFIER = "dBjftJeZ4CVP-mB92K27uhbUJU1p1r_wW1gFWFOEjXk";
    private static final String CHALLENGE = "E9Melhoa2OwvFrEMTJguCHaoeK1t8URWbuGJSstw-cM";

    @Nested @TestInstance(TestInstance.Lifecycle.PER_CLASS)
    class Production {
        static final String CHROME = "https://aaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaa.chromiumapp.org/oauth/callback";
        static final String FORM = "application/x-www-form-urlencoded";
        final PostgreSQLContainer db = new PostgreSQLContainer("postgres:17-alpine");
        final ObjectMapper json = new ObjectMapper();
        volatile Instant now = Instant.now().truncatedTo(java.time.temporal.ChronoUnit.SECONDS);
        org.springframework.context.ConfigurableApplicationContext app;
        JdbcTemplate jdbc;
        MockMvc mvc;
        String account;

        @BeforeAll void start() {
            db.start();
            var boot = new SpringApplication(Server.class);
            boot.addInitializers(ctx -> ctx.getBeanFactory().registerSingleton("clock", new Clock() {
                public ZoneId getZone() { return ZoneOffset.UTC; }
                public Clock withZone(ZoneId zone) { return Clock.fixed(now, zone); }
                public Instant instant() { return now; }
            }));
            app = boot.run("--server.port=0", "--server.address=127.0.0.1", "--oauth.chrome-id=" + "a".repeat(32),
                    "--spring.datasource.url=" + db.getJdbcUrl(), "--spring.datasource.username=" + db.getUsername(),
                    "--spring.datasource.password=" + db.getPassword());
            jdbc = app.getBean(JdbcTemplate.class);
            mvc = MockMvcBuilders.webAppContextSetup((WebApplicationContext) app).apply(springSecurity()).build();
        }
        @AfterAll void close() { if (app != null) app.close(); db.close(); }
        @org.junit.jupiter.api.BeforeEach void createAccount() {
            account = jdbc.queryForObject("insert into accounts default values returning public_id", String.class);
        }

        MockHttpServletResponse authorize(String client, String uri, String state, String method) throws Exception {
            return mvc.perform(get("/oauth2/authorize").with(user(account)).queryParam("client_id", client)
                    .queryParam("response_type", "code").queryParam("redirect_uri", uri).queryParam("state", state)
                    .queryParam("scope", "learning quota.read").queryParam("code_challenge_method", method)
                    .queryParam("code_challenge", CHALLENGE)).andReturn().getResponse();
        }
        String code(String client, String uri, boolean accept) throws Exception {
            String state = UUID.randomUUID().toString();
            var response = authorize(client, uri, state, "S256");
            assertEquals(302, response.getStatus());
            var location = java.net.URI.create(response.getRedirectedUrl());
            assertEquals("/consent", location.getPath());
            var page = mvc.perform(get(location).with(user(account))).andReturn().getResponse();
            assertEquals(200, page.getStatus());
            assertTrue(page.getContentAsString().contains(account));
            assertTrue(page.getContentAsString().contains("_csrf"));
            String pending = java.net.URLDecoder.decode(UriComponentsBuilder.fromUri(location).build()
                    .getQueryParams().getFirst("state"), java.nio.charset.StandardCharsets.UTF_8);
            var form = post("/oauth2/authorize").with(user(account)).contentType(FORM)
                    .param("client_id", client).param("state", pending);
            if (accept) form.param("scope", "learning", "quota.read");
            assertEquals(403, mvc.perform(form).andReturn().getResponse().getStatus());
            var result = mvc.perform(form.with(csrf())).andReturn().getResponse();
            assertEquals(302, result.getStatus(), result.getErrorMessage() + " encoded=" + pending.contains("%"));
            assertTrue(result.getRedirectedUrl().startsWith(uri + "?"));
            var params = UriComponentsBuilder.fromUriString(result.getRedirectedUrl()).build().getQueryParams();
            assertEquals(state, params.getFirst("state"));
            if (accept) assertNotNull(params.getFirst("code"));
            else assertEquals("access_denied", params.getFirst("error"));
            return params.getFirst("code");
        }
        MockHttpServletResponse exchange(String client, String uri, String code, String verifier) throws Exception {
            return mvc.perform(post("/oauth2/token").contentType(FORM).param("client_id", client)
                    .param("grant_type", "authorization_code").param("redirect_uri", uri).param("code", code)
                    .param("code_verifier", verifier)).andReturn().getResponse();
        }
        MockHttpServletResponse refresh(String client, String token) throws Exception {
            return mvc.perform(post("/oauth2/token").contentType(FORM).param("client_id", client)
                    .param("grant_type", "refresh_token").param("refresh_token", token)).andReturn().getResponse();
        }
        record Pair(String access, String refresh) {}
        Pair pair(MockHttpServletResponse result) throws Exception {
            assertEquals(200, result.getStatus());
            var body = json.readTree(result.getContentAsByteArray());
            assertFalse(body.path("refresh_token").asString("").isBlank());
            return new Pair(body.get("access_token").asString(), body.get("refresh_token").asString());
        }
        Pair issue(String client, String uri) throws Exception {
            return pair(exchange(client, uri, code(client, uri, true), VERIFIER));
        }
        String device(Pair pair) throws Exception {
            var me = mvc.perform(get("/api/v1/me").header("Authorization", "Bearer " + pair.access)).andReturn().getResponse();
            if (me.getStatus() == 401) return null;
            assertEquals(200, me.getStatus());
            var actor = json.readTree(me.getContentAsByteArray());
            assertEquals(account, actor.get("accountId").asString());
            return UUID.fromString(actor.get("deviceId").asString()).toString();
        }
        Pair race(Callable<MockHttpServletResponse> task) throws Exception {
            var gate = new CyclicBarrier(2);
            Callable<MockHttpServletResponse> run = () -> { gate.await(); return task.call(); };
            try (var pool = Executors.newFixedThreadPool(2)) {
                var first = pool.submit(run);
                var second = pool.submit(run);
                var results = java.util.List.of(first.get(), second.get());
                assertEquals(1, results.stream().filter(r -> r.getStatus() == 200).count());
                assertEquals(1, results.stream().filter(r -> r.getStatus() == 400).count());
                return pair(results.stream().filter(r -> r.getStatus() == 200).findFirst().orElseThrow());
            }
        }
        @Test void boundedGrantsReclaimEarliestExpiry() {
            var store = new TokenStore(app.getBean(DeviceSessionService.class));
            var client = app.getBean(RegisteredClientRepository.class).findByClientId("idea");
            java.util.function.IntFunction<OAuth2Authorization> state =
                    i -> OAuth2Authorization.withRegisteredClient(client)
                            .principalName(account).authorizationGrantType(AuthorizationGrantType.AUTHORIZATION_CODE)
                            .attribute("state", "pending-" + i).build();
            for (int i = 0; i < 4096; i++) store.save(state.apply(i));
            var extra = state.apply(4096);
            assertThrows(org.springframework.security.oauth2.core.OAuth2AuthenticationException.class, () -> store.save(extra));
            var last = store.findByToken("pending-4095", null);
            assertFalse(last.getAttributes().containsKey("supplierSnapshot"));
            var code = new OAuth2AuthorizationCode("short", now, now.plusSeconds(60));
            var approved = OAuth2Authorization.from(last).attribute("supplierScope","[]").token(code).build();
            store.save(approved);
            assertEquals("PLATFORM_V1",store.findByToken("short",null).<String>getAttribute("supplierScope"));
            assertNull(store.findByToken("pending-4095", null));
            assertThrows(org.springframework.security.oauth2.core.OAuth2AuthenticationException.class, () -> store.save(approved));
            now = now.plusSeconds(59);
            assertNotNull(store.findByToken("short", null));
            assertThrows(org.springframework.security.oauth2.core.OAuth2AuthenticationException.class, () -> store.save(extra));
            now = now.plusSeconds(1);
            store.save(extra);
            assertNull(store.findById(last.getId()));
            assertNull(store.findByToken("short", null));
            now = now.plusSeconds(239);
            assertNotNull(store.findByToken("pending-0", null));
            now = now.plusSeconds(1);
            assertNull(store.findByToken("pending-0", null));
            assertNotNull(store.findById(extra.getId()));
            store.remove(extra);
            assertNull(store.findByToken("pending-4096", null));
        }

        @Test void grantBoundToDevice() throws Exception {
            String code = code("idea", CALLBACK, true);
            Pair idea = race(() -> exchange("idea", CALLBACK, code, VERIFIER));
            Pair chrome = issue("chrome", CHROME);
            String other = device(chrome);
            assertNotNull(other);
            assertNotNull(device(idea));
            assertNotEquals(other, device(idea));
            assertEquals(400, refresh("chrome", idea.refresh).getStatus());
            Pair next = race(() -> refresh("idea", idea.refresh));
            assertNull(device(next));
            assertEquals(400, refresh("idea", next.refresh).getStatus());
            assertEquals(other, device(chrome));
            assertEquals(401, mvc.perform(get("/admin").header("Authorization", "Bearer " + chrome.access))
                    .andReturn().getResponse().getStatus());
            assertEquals(200, mvc.perform(post("/oauth2/revoke").contentType(FORM).param("client_id", "chrome")
                    .param("token", chrome.refresh)).andReturn().getResponse().getStatus());
            assertNull(device(chrome));
        }
        @Test void scopeBindingAndSpentHistory() throws Exception {
            Pair first = issue("idea", CALLBACK);
            String id = device(first);
            assertNotNull(id);
            assertEquals(400, mvc.perform(post("/oauth2/token").contentType(FORM).param("client_id", "idea")
                    .param("grant_type", "refresh_token").param("refresh_token", first.refresh).param("scope", "admin"))
                    .andReturn().getResponse().getStatus());
            mvc.perform(post("/oauth2/revoke").contentType(FORM).param("client_id", "chrome").param("token", first.refresh));
            mvc.perform(post("/account/revoke").with(user(jdbc.queryForObject(
                    "insert into accounts default values returning public_id", String.class))).with(csrf()).param("deviceId", id));
            assertEquals(id, device(first));
            Pair second = pair(refresh("idea", first.refresh));
            assertNull(device(first));
            Pair third = pair(refresh("idea", second.refresh));
            assertEquals(id, device(third));
            assertEquals(400, refresh("idea", first.refresh).getStatus());
            assertNull(device(third));
            assertEquals(400, refresh("idea", third.refresh).getStatus());
            assertTrue(jdbc.queryForObject("select revoked from devices where id=?", Boolean.class, UUID.fromString(id)));
        }
        @Test void anonymousResumeAndRealCsrfForm() throws Exception {
            var initial = mvc.perform(get("/oauth2/authorize").queryParam("response_type", "code")
                    .queryParam("client_id", "idea").queryParam("redirect_uri", CALLBACK)
                    .queryParam("state", UUID.randomUUID().toString()).queryParam("scope", "learning quota.read")
                    .queryParam("code_challenge_method", "S256").queryParam("code_challenge", CHALLENGE)).andReturn();
            assertEquals("/login/page", initial.getResponse().getRedirectedUrl());
            var session = (org.springframework.mock.web.MockHttpSession) initial.getRequest().getSession();
            var resume = java.net.URI.create((String) session.getAttribute("resume"));
            var redirect = mvc.perform(get(resume).session(session).with(user(account))).andReturn().getResponse();
            var page = mvc.perform(get(java.net.URI.create(redirect.getRedirectedUrl())).session(session)).andReturn().getResponse();
            var form = post("/oauth2/authorize").session(session).contentType(FORM);
            var fields = java.util.regex.Pattern.compile("name=\"([^\"]+)\" value=\"([^\"]+)\"")
                    .matcher(page.getContentAsString().split("</form>")[0]);
            while (fields.find()) form.param(fields.group(1), fields.group(2));
            var result = mvc.perform(form).andReturn().getResponse();
            assertEquals(302, result.getStatus());
            assertTrue(result.getRedirectedUrl().startsWith(CALLBACK + "?code="));
        }
        @Test void onlyOwnerCanUpgradeLegacyDeviceOnce() throws Exception {
            var pair=issue("idea",CALLBACK);
            String id=device(pair);
            UUID deviceId=UUID.fromString(id);
            String sql="select supplier_scope from devices where id=?";
            assertEquals("PLATFORM_V1",jdbc.queryForObject(sql,String.class,deviceId));
            var sessions=app.getBean(DeviceSessionService.class);
            jdbc.update("update devices set supplier_scope=(select value from supplier_scope) where id=?",deviceId);
            assertEquals(deviceId,sessions.requireLearningDevice(pair.access).actor().deviceId());
            jdbc.update("update devices set supplier_scope='[]' where id=?",deviceId);
            var rotated=pair(refresh("idea",pair.refresh));
            assertEquals(id,device(rotated));
            var denied=assertThrows(org.springframework.web.server.ResponseStatusException.class,
                    () -> sessions.requireLearningDevice(rotated.access));
            assertEquals(403,denied.getStatusCode().value());
            assertEquals("CONSENT_REQUIRED",denied.getReason());
            var page=mvc.perform(get("/account").with(user(account))).andReturn().getResponse().getContentAsString();
            assertFalse(page.contains("当前供应商范围"));
            var upgrade=page.substring(page.indexOf("/account/consent")).split("</form>")[0];
            assertTrue(upgrade.contains(id) && upgrade.contains("_csrf"));
            assertConsentNotice(upgrade, "同意平台处理此设备的学习内容");
            assertNoProviderDetails(page);
            String other=jdbc.queryForObject("insert into accounts default values returning public_id",String.class);
            var form=post("/account/consent").param("deviceId",id).param("accept","platform");
            assertEquals(403,mvc.perform(form.with(user(account))).andReturn().getResponse().getStatus());
            assertEquals(403,mvc.perform(form.with(user(other)).with(csrf())).andReturn().getResponse().getStatus());
            assertEquals(400,mvc.perform(post("/account/consent").param("deviceId",id).with(user(account)).with(csrf())).andReturn().getResponse().getStatus());
            assertEquals("[]",jdbc.queryForObject(sql,String.class,deviceId));
            assertEquals("/account",mvc.perform(form.with(user(account)).with(csrf())).andReturn().getResponse().getRedirectedUrl());
            assertEquals("PLATFORM_V1",jdbc.queryForObject(sql,String.class,deviceId));
            assertEquals(deviceId,sessions.requireLearningDevice(rotated.access).actor().deviceId());
            assertEquals(403,mvc.perform(form).andReturn().getResponse().getStatus());
            jdbc.update("update devices set expires_at=?,supplier_scope='[]' where id=?",java.sql.Timestamp.from(now),deviceId);
            assertEquals(403,mvc.perform(form).andReturn().getResponse().getStatus());
            assertNull(device(rotated));
            jdbc.update("update devices set revoked=true,expires_at=? where id=?",java.sql.Timestamp.from(now.plusSeconds(600)),deviceId);
            assertEquals(403,mvc.perform(form).andReturn().getResponse().getStatus());
            assertNull(device(rotated));
        }
        private void assertNoProviderDetails(String page) {
            assertFalse(page.matches("(?is).*(deepseek|vendor|example[.]org|https?://|baseUrl|api[-_ ]?key|供应商|接收地址|当前列表|模型配置|全站预算|子额度|试用账号).*"));
            assertTrue(page.contains("第三方 AI 服务商") && page.contains("服务商可能变更"));
        }
        private void assertConsentNotice(String page, String action) {
            assertTrue(page.contains(">"+action+"</button>"));
            String before=page.substring(0,page.indexOf(action));
            for(String text : new String[]{"所选英文","必要上下文","纠正反馈","追问记录","第三方 AI 服务商处理","服务商可能变更","随时撤销"})
                assertTrue(before.contains(text),text);
        }
        @Test void readerPagesExplainProcessingWithoutExposingRoutes() throws Exception {
            String original=jdbc.queryForObject("select pg_get_viewdef('supplier_scope'::regclass)",String.class);
            MockHttpServletResponse response;
            try {
                jdbc.execute("""
                    create or replace view supplier_scope as select
                    '[["<b>vendor</b>","https://example.org/a"],["vendor","https://example.org/b"]]'::text as value
                    """);
                response=authorize("idea",CALLBACK,UUID.randomUUID().toString(),"S256");
                for(String path : new String[]{"/account","/","/sample"}) {
                    var live=mvc.perform(get(path).with(user(account))).andReturn().getResponse();
                    assertEquals(200,live.getStatus());
                    assertNoProviderDetails(live.getContentAsString());
                }
            } finally { jdbc.execute("create or replace view supplier_scope as "+original); }
            var page=mvc.perform(get(java.net.URI.create(response.getRedirectedUrl())).with(user(account)))
                    .andReturn().getResponse().getContentAsString();
            assertNoProviderDetails(page);
            assertConsentNotice(page,"同意平台处理并授权此设备");
            assertTrue(page.contains("使用学习服务") && page.contains("读取本人额度"));
        }
        @Test void consentCannotMisrepresentClientOrScope() throws Exception {
            var response = authorize("idea", CALLBACK, UUID.randomUUID().toString(), "S256");
            var uri = java.net.URI.create(response.getRedirectedUrl().replace("idea", "chrome"));
            assertEquals(400, mvc.perform(get(uri).with(user(account))).andReturn().getResponse().getStatus());
        }
        @Test void deadlinesAndRotation() throws Exception {
            String expired = code("idea", CALLBACK, true);
            now = now.plusSeconds(60);
            assertEquals(400, exchange("idea", CALLBACK, expired, VERIFIER).getStatus());
            Pair first = issue("idea", CALLBACK);
            Instant end = now.plus(Duration.ofDays(30));
            now = now.plusSeconds(599);
            String id = device(first);
            assertNotNull(id);
            now = now.plusSeconds(1);
            assertNull(device(first));
            Pair second = pair(refresh("idea", first.refresh));
            assertNotEquals(first.refresh, second.refresh);
            now = end.minusSeconds(1);
            Pair last = pair(refresh("idea", second.refresh));
            assertEquals(id, device(last));
            now = end;
            assertNull(device(last));
            assertEquals(400, refresh("idea", last.refresh).getStatus());
        }
        @Test void redirectsPkceAndCancel() throws Exception {
            for (String uri : java.util.List.of(CALLBACK + "?evil", CALLBACK + "/", CALLBACK.replace("51234", "65536"),
                    CALLBACK.replace("127.0.0.1", "localhost"), CHROME + "/", CHROME.replace('a', 'b'))) {
                assertEquals(400, authorize(uri.startsWith("https") ? "chrome" : "idea", uri, "state", "S256").getStatus());
            }
            assertEquals(400, authorize("idea", CALLBACK, "state", "plain").getStatus());
            assertNull(code("idea", CALLBACK, false));
            String code = code("idea", CALLBACK, true);
            assertTrue(exchange("idea", CALLBACK, code, "a".repeat(43)).getStatus() >= 400);
            assertEquals(400, exchange("idea", CALLBACK.replace("51234", "51235"), code, VERIFIER).getStatus());
        }
        @Test void unsupportedGrantsAndMissingProofAreRejected() throws Exception {
            var unsupported = mvc.perform(post("/oauth2/token").contentType(FORM).param("client_id", "idea")
                    .param("grant_type", "client_credentials")).andReturn().getResponse();
            assertTrue(unsupported.getStatus() == 400 || unsupported.getStatus() == 401);
            String code = code("idea", CALLBACK, true);
            var missing = mvc.perform(post("/oauth2/token").with(user(account)).contentType(FORM).param("client_id", "idea")
                    .param("grant_type", "authorization_code").param("code", code).param("redirect_uri", CALLBACK))
                    .andReturn().getResponse();
            assertTrue(missing.getStatus() == 400 || missing.getStatus() == 401);
        }
        @Test void disabledCannotAuthorizeAndCodeCannotCrossClients() throws Exception {
            String code = code("idea", CALLBACK, true);
            assertTrue(exchange("chrome", CHROME, code, VERIFIER).getStatus() >= 400);
            jdbc.update("update accounts set disabled=true where public_id=?", UUID.fromString(account));
            assertEquals(403, authorize("idea", CALLBACK, UUID.randomUUID().toString(), "S256").getStatus());
        }
        @Test void noProductionConsoleEvenWithBrowserSession() throws Exception {
            assertFalse(app.containsBean("localConsole"));
            assertEquals(403,mvc.perform(get("/console").with(user(account))).andReturn().getResponse().getStatus());
            assertEquals(403,mvc.perform(post("/console").with(user(account)).with(csrf())
                    .param("action","open")).andReturn().getResponse().getStatus());
        }
        @Test void browserAndStatus() throws Exception {
            Pair first = issue("idea", CALLBACK);
            String id = device(first);
            var page = mvc.perform(get("/account").with(user(account))).andReturn().getResponse();
            assertTrue(page.getContentAsString().contains(id));
            var revoke = post("/account/revoke").with(user(account)).param("deviceId", id);
            assertEquals(403, mvc.perform(revoke).andReturn().getResponse().getStatus());
            assertNotNull(device(first));
            assertEquals(302, mvc.perform(revoke.with(csrf())).andReturn().getResponse().getStatus());
            assertNull(device(first));
            assertEquals(400, refresh("idea", first.refresh).getStatus());
            Pair active = issue("chrome", CHROME);
            String pending = code("idea", CALLBACK, true);
            var sessions = app.getBean(DeviceSessionService.class);
            assertEquals(UUID.fromString(account), sessions.require(active.access, "quota.read").accountId());
            assertThrows(org.springframework.web.server.ResponseStatusException.class, () -> sessions.require(active.access, "admin"));
            jdbc.update("update accounts set disabled=true where public_id=?", UUID.fromString(account));
            assertNull(device(active));
            assertEquals(400, refresh("chrome", active.refresh).getStatus());
            assertEquals(400, exchange("idea", CALLBACK, pending, VERIFIER).getStatus());
            jdbc.update("update accounts set disabled=false where public_id=?", UUID.fromString(account));
            var identities = app.getBean(dev.codetui.syntax.identity.IdentityService.class);
            jdbc.update("insert into identities select 'test','deleting',id from accounts where public_id=?", UUID.fromString(account));
            assertEquals(403, mvc.perform(post("/account/delete").with(user(account))).andReturn().getResponse().getStatus());
            assertEquals(302, mvc.perform(post("/account/delete").with(user(account)).with(csrf())).andReturn().getResponse().getStatus());
            assertNotEquals(UUID.fromString(account), identities.resolve("test", "deleting"));
            assertNull(device(active));
            assertEquals(400, refresh("chrome", active.refresh).getStatus());
        }
    }

    @EnableWebSecurity
    static class Probe {
        @Bean
        SecurityFilterChain endpoints(HttpSecurity http) throws Exception {
            return http.oauth2AuthorizationServer(server -> http.securityMatcher(server.getEndpointsMatcher()))
                    .authorizeHttpRequests(auth -> auth.anyRequest().authenticated()).build();
        }

        @Bean
        AuthorizationServerSettings settings() {
            return AuthorizationServerSettings.builder().build();
        }

        @Bean
        RegisteredClientRepository clients() {
            return new InMemoryRegisteredClientRepository(RegisteredClient.withId("probe").clientId("idea")
                    .clientAuthenticationMethod(ClientAuthenticationMethod.NONE)
                    .authorizationGrantType(AuthorizationGrantType.AUTHORIZATION_CODE)
                    .authorizationGrantType(AuthorizationGrantType.REFRESH_TOKEN)
                    .redirectUri(CALLBACK).scope("learning").scope("quota.read")
                    .clientSettings(ClientSettings.builder().requireProofKey(true).build())
                    .tokenSettings(TokenSettings.builder().accessTokenFormat(OAuth2TokenFormat.REFERENCE)
                            .reuseRefreshTokens(false).build()).build());
        }
    }

    @Test
    void defaultPublicPkceExchangeOmitsRefreshTokenDespiteRefreshGrant() throws Exception {
        try (var context = new AnnotationConfigWebApplicationContext()) {
            context.setServletContext(new MockServletContext());
            context.register(Probe.class);
            context.refresh();
            var mvc = MockMvcBuilders.webAppContextSetup(context).apply(springSecurity()).build();
            String state = UUID.randomUUID().toString();
            var authorization = mvc.perform(get("/oauth2/authorize").with(user("learner"))
                    .queryParam("response_type", "code").queryParam("client_id", "idea")
                    .queryParam("redirect_uri", CALLBACK).queryParam("scope", "learning quota.read")
                    .queryParam("state", state).queryParam("code_challenge_method", "S256")
                    .queryParam("code_challenge", CHALLENGE))
                    .andReturn().getResponse();
            assertEquals(302, authorization.getStatus());
            var query = UriComponentsBuilder.fromUriString(authorization.getRedirectedUrl()).build().getQueryParams();
            assertEquals(state, query.getFirst("state"));
            assertNotNull(query.getFirst("code"));
            var exchange = mvc.perform(post("/oauth2/token").contentType("application/x-www-form-urlencoded")
                    .param("grant_type", "authorization_code").param("client_id", "idea")
                    .param("redirect_uri", CALLBACK).param("code", query.getFirst("code"))
                    .param("code_verifier", VERIFIER)).andReturn().getResponse();
            assertEquals(200, exchange.getStatus());
            var tokens = new ObjectMapper().readTree(exchange.getContentAsByteArray());
            assertFalse(tokens.path("access_token").asString("").isBlank());
            assertFalse(tokens.has("refresh_token"));
        }
    }
}
