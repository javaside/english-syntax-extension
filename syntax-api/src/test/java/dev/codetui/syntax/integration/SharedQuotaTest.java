package dev.codetui.syntax.integration;

import dev.codetui.syntax.Server;
import dev.codetui.syntax.ai.Job;
import dev.codetui.syntax.quota.Ledger;
import dev.codetui.syntax.security.DeviceSessionService;
import org.junit.jupiter.api.*;
import org.springframework.boot.SpringApplication;
import org.springframework.context.ConfigurableApplicationContext;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;
import org.springframework.web.context.WebApplicationContext;
import org.springframework.web.util.UriComponentsBuilder;
import org.testcontainers.containers.GenericContainer;
import org.testcontainers.postgresql.PostgreSQLContainer;
import tools.jackson.databind.ObjectMapper;
import java.net.URI;
import java.util.*;
import static org.junit.jupiter.api.Assertions.*;
import static org.springframework.security.test.web.servlet.request.SecurityMockMvcRequestPostProcessors.*;
import static org.springframework.security.test.web.servlet.setup.SecurityMockMvcConfigurers.springSecurity;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.*;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

@TestInstance(TestInstance.Lifecycle.PER_CLASS)
public class SharedQuotaTest {
    final PostgreSQLContainer pg = new PostgreSQLContainer("postgres:17-alpine");
    final GenericContainer<?> redis = new GenericContainer<>("redis:8-alpine").withExposedPorts(6379);
    protected ConfigurableApplicationContext app;
    protected JdbcTemplate db;
    protected MockMvc mvc;
    protected Ledger ledger;
    protected DeviceSessionService devices;
    protected UUID account;
    protected String chrome, idea;
    protected final ObjectMapper json = new ObjectMapper();
    protected final Job job = Job.parse(Job.Client.CHROME,"core","""
            {"contract":1,"templateVersion":21,"payload":{"sentences":[{"sentenceId":"s","text":"Go",
            "tokens":[{"id":0,"text":"Go","start":0,"end":2,"leadingWhitespace":"","punctuation":false}]}]}}
            """);
    protected void configure(SpringApplication boot) {}
    @BeforeAll protected void start() {
        pg.start(); redis.start();
        var boot = new SpringApplication(Server.class);
        configure(boot);
        app = boot.run("--server.port=0","--server.address=127.0.0.1","--oauth.chrome-id="+"a".repeat(32),
                "--spring.datasource.url="+pg.getJdbcUrl(),"--spring.datasource.username="+pg.getUsername(),
                "--spring.datasource.password="+pg.getPassword(),"--spring.data.redis.host="+redis.getHost(),
                "--spring.data.redis.port="+redis.getMappedPort(6379),"--quota.digest-key="+Base64.getEncoder().encodeToString(new byte[32]));
        db = app.getBean(JdbcTemplate.class);
        ledger = app.getBean(Ledger.class);
        devices = app.getBean(DeviceSessionService.class);
        mvc = MockMvcBuilders.webAppContextSetup((WebApplicationContext)app).apply(springSecurity()).build();
        db.update("insert into quota_policy values (1,1000,500,100,1,1000000,1000000,20,9,2)");
        db.update("insert into quota_active(version) values (1)");
    }
    @AfterAll protected void stop() { if(app!=null) app.close(); redis.stop(); pg.stop(); }
    @BeforeEach protected void setup() throws Exception {
        account = db.queryForObject("insert into accounts default values returning public_id",UUID.class);
        chrome = grant("chrome","https://"+"a".repeat(32)+".chromiumapp.org/oauth/callback");
        idea = grant("idea","http://127.0.0.1:51234/oauth/callback");
    }
    String grant(String client,String uri) throws Exception {
        var auth = mvc.perform(get("/oauth2/authorize").with(user(account.toString())).queryParam("client_id",client)
                .queryParam("response_type","code").queryParam("redirect_uri",uri).queryParam("state",UUID.randomUUID().toString())
                .queryParam("scope","learning quota.read").queryParam("code_challenge_method","S256")
                .queryParam("code_challenge","E9Melhoa2OwvFrEMTJguCHaoeK1t8URWbuGJSstw-cM"))
                .andExpect(status().isFound()).andReturn().getResponse();
        var state = UriComponentsBuilder.fromUri(URI.create(auth.getRedirectedUrl())).build().getQueryParams().getFirst("state");
        var consent = mvc.perform(post("/oauth2/authorize").with(user(account.toString())).with(csrf())
                .contentType("application/x-www-form-urlencoded").param("client_id",client).param("scope","learning","quota.read")
                .param("state",java.net.URLDecoder.decode(state,java.nio.charset.StandardCharsets.UTF_8)))
                .andExpect(status().isFound()).andReturn().getResponse();
        var code = UriComponentsBuilder.fromUriString(consent.getRedirectedUrl()).build().getQueryParams().getFirst("code");
        var token = mvc.perform(post("/oauth2/token").contentType("application/x-www-form-urlencoded").param("client_id",client)
                .param("redirect_uri",uri).param("grant_type","authorization_code").param("code",code)
                .param("code_verifier","dBjftJeZ4CVP-mB92K27uhbUJU1p1r_wW1gFWFOEjXk"))
                .andExpect(status().isOk()).andReturn().getResponse();
        return json.readTree(token.getContentAsByteArray()).get("access_token").asString();
    }
    long remaining(String token) throws Exception {
        var response = mvc.perform(get("/api/v1/quota").header("Authorization","Bearer "+token))
                .andExpect(status().isOk()).andReturn().getResponse();
        return json.readTree(response.getContentAsByteArray()).get("remaining").asLong();
    }
    protected UUID reserve() { return ledger.reserve(devices.require(chrome,"learning"),UUID.randomUUID(),job); }
    boolean otherDeviceStillAuthorizedAfterRevoke() throws Exception {
        mvc.perform(post("/account/revoke").with(user(account.toString())).with(csrf())
                .param("deviceId",devices.require(chrome,"learning").deviceId().toString())).andExpect(status().isFound());
        mvc.perform(get("/api/v1/quota").header("Authorization","Bearer "+chrome)).andExpect(status().isUnauthorized());
        return remaining(idea)==498;
    }
    @Test protected void sharedQuota() throws Exception {
        var id=reserve();
        assertEquals(500,remaining(chrome));
        assertEquals(500,remaining(idea));
        var attempt=ledger.claim(id);
        app.getBean(dev.codetui.syntax.quota.Settlement.class).finish(attempt,
                new dev.codetui.syntax.quota.Settlement.Outcome(dev.codetui.syntax.quota.Settlement.Kind.USED,
                        new dev.codetui.syntax.quota.Settlement.Usage(1,2,0,0),true));
        long chromeRemaining=remaining(chrome), ideaRemaining=remaining(idea);
        assertEquals(498,chromeRemaining);
        assertEquals(chromeRemaining, ideaRemaining);
        assertTrue(otherDeviceStillAuthorizedAfterRevoke());
    }
}
