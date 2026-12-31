package dev.codetui.syntax.quota;

import dev.codetui.syntax.Server;
import dev.codetui.syntax.ai.Job;
import dev.codetui.syntax.ai.TemplateCatalog;
import dev.codetui.syntax.security.DeviceSessionService;
import dev.codetui.syntax.security.DeviceSessionService.Principal;
import org.junit.jupiter.api.*;
import org.springframework.boot.SpringApplication;
import org.springframework.context.ConfigurableApplicationContext;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.security.oauth2.core.*;
import org.springframework.web.server.ResponseStatusException;
import org.testcontainers.postgresql.PostgreSQLContainer;

import java.net.URI;
import java.net.http.*;
import java.time.*;
import java.util.*;
import java.util.concurrent.*;
import java.util.function.IntFunction;
import java.util.stream.IntStream;

import static java.util.UUID.randomUUID;
import static org.junit.jupiter.api.Assertions.*;

@TestInstance(TestInstance.Lifecycle.PER_CLASS)
class LedgerTest {
    private final PostgreSQLContainer pg = new PostgreSQLContainer("postgres:17-alpine");
    private ConfigurableApplicationContext app;
    private JdbcTemplate db;
    private Ledger ledger;
    private Principal chrome, idea;
    private volatile Instant now = Instant.parse("2030-01-01T23:59:59Z");
    private int version;
    private static final String SENTENCE = """
            {"sentenceId":"s","text":"Go","tokens":[{"id":0,"text":"Go","start":0,"end":2,"leadingWhitespace":"","punctuation":false}]}
            """;
    private Job core(String word) {
        return Job.parse(Job.Client.CHROME, "core", "{\"contract\":1,\"templateVersion\":21,\"payload\":{\"sentences\":["
                + SENTENCE.replace("Go", word) + "]}}");
    }
    private Job chat() {
        return Job.parse(Job.Client.CHROME, "chat", """
                {"contract":1,"templateVersion":21,"payload":{"sentence":%s,"history":[],"question":"Why?",
                "core":{"schemaVersion":3,"sentenceId":"s","modelProfileId":"official","components":[
                {"startToken":0,"endToken":0,"role":"PREDICATE","translation":"去"}]}}}
                """.formatted(SENTENCE));
    }

    @BeforeAll void start() {
        pg.start();
        var spring = new SpringApplication(Server.class);
        spring.addInitializers(ctx -> ctx.getBeanFactory().registerSingleton("clock", new Clock() {
            public Instant instant() { return now; }
            public ZoneId getZone() { return ZoneOffset.UTC; }
            public Clock withZone(ZoneId z) { return Clock.fixed(now, z); }
        }));
        app = spring.run("--server.port=0", "--server.address=127.0.0.1", "--spring.datasource.url=" + pg.getJdbcUrl(),
                "--spring.datasource.username=" + pg.getUsername(), "--spring.datasource.password=" + pg.getPassword(),
                "--quota.digest-key=" + Base64.getEncoder().encodeToString(new byte[32]));
        db = app.getBean(JdbcTemplate.class);
        ledger = app.getBean(Ledger.class);
        var id = db.queryForObject("insert into accounts default values returning public_id", UUID.class);
        chrome = new Principal(id, randomUUID());
        idea = new Principal(id, randomUUID());
    }
    @AfterAll void stop() { if (app != null) app.close(); pg.stop(); }
    @BeforeEach void reset() {
        now = now.plus(Duration.ofDays(2)).truncatedTo(java.time.temporal.ChronoUnit.DAYS).plusSeconds(86399);
        db.update("delete from quota_active");
        var sessions = app.getBean(DeviceSessionService.class);
        String token = randomUUID().toString();
        sessions.issue(chrome.accountId(), "chrome", new OAuth2AccessToken(OAuth2AccessToken.TokenType.BEARER,
                token,now,now.plusSeconds(600),Set.of("learning")),new OAuth2RefreshToken(randomUUID().toString(),now));
        chrome = sessions.require(token,"learning");
        String second=randomUUID().toString();
        sessions.issue(chrome.accountId(), "idea", new OAuth2AccessToken(OAuth2AccessToken.TokenType.BEARER,
                second,now,now.plusSeconds(600),Set.of("learning")),new OAuth2RefreshToken(randomUUID().toString(),now));
        idea=sessions.require(second,"learning");
    }
    private void policy(long site, long account, long chat, long input, long output) {
        db.update("insert into quota_policy(version,site_limit,account_limit,chat_limit,input_rate,output_rate,hidden_rate,output_max,hidden_max,micros_per_point) values (?,?,?,?,?,?,1000000,?,9,1)",
                ++version, site, account, chat, input, 1000000, output);
        db.update("insert into quota_active(version) values (?) on conflict(singleton) do update set version=excluded.version", version);
    }
    private long race(int n, IntFunction<Boolean> action) throws Exception {
        try (var pool = Executors.newVirtualThreadPerTaskExecutor()) {
            var ready = new CyclicBarrier(n);
            var results = IntStream.range(0,n).mapToObj(i -> pool.submit(() -> {
                ready.await(10, TimeUnit.SECONDS);
                return action.apply(i);
            })).toList();
            long count = 0;
            for (var result : results) if (result.get(20, TimeUnit.SECONDS)) count++;
            return count;
        }
    }
    private long accepted(int n, int limit, int cost) throws Exception {
        policy(100, limit, 50, 1, cost - 10);
        return race(n, i -> {
            try { return ledger.reserve(i%2 == 0 ? chrome : idea, randomUUID(), core("Go")) != null; }
            catch (ResponseStatusException e) { assertEquals(503, e.getStatusCode().value()); return false; }
        });
    }
    private long reserved() { return ledger.quota(idea).reserved(); }
    private long siteReserved() {
        return db.queryForObject("select reserved from quota_bucket where day=? and kind='SITE'",Long.class,LocalDate.ofInstant(now,ZoneOffset.UTC));
    }
    private void spend(UUID attempt) {
        app.getBean(Settlement.class).finish(attempt,new Settlement.Outcome(Settlement.Kind.USED,new Settlement.Usage(1,3,1),true));
    }
    private Ledger.Quota summary() {
        return ledger.summary(chrome.accountId(),chrome.deviceId(),true,true,0,0,29).quota();
    }
    @Test void positiveBalanceAllowsConcurrentDispatchButZeroStopsQueuedWork() {
        policy(1000,5,5,1,20);
        assertEquals(Ledger.ServiceStatus.AVAILABLE,summary().serviceStatus());
        var first=ledger.claim(ledger.reserve(chrome,randomUUID(),core("Go")));
        var second=ledger.claim(ledger.reserve(chrome,randomUUID(),core("Go")));
        var queued=ledger.reserve(chrome,randomUUID(),core("Go"));
        assertEquals(5,summary().remaining());
        assertEquals(0,reserved());
        spend(first);
        assertEquals(0,summary().remaining());
        denied(429,()->ledger.claim(queued));
        assertEquals(30,siteReserved());
        spend(second); spend(second);
        assertEquals(-5,summary().remaining());
        assertEquals("PERSONAL",summary().limitReason());
        denied(429,()->ledger.reserve(chrome,randomUUID(),core("Go")));
        assertEquals(0,siteReserved());
    }
    @Test void chatRechecksBothDispatchesWithoutBlockingCore() {
        policy(1000,100,1,1,20);
        var queued=ledger.reserve(chrome,randomUUID(),chat());
        var retry=ledger.reserve(chrome,randomUUID(),chat());
        app.getBean(Settlement.class).finish(ledger.claim(retry),new Settlement.Outcome(
                Settlement.Kind.CAPABILITY_REJECTED,new Settlement.Usage(1,0,0),false));
        spend(ledger.claim(ledger.reserve(chrome,randomUUID(),chat())));
        denied(429,()->ledger.claim(queued));
        denied(429,()->ledger.claimFallback(retry));
        denied(429,()->ledger.reserve(idea,randomUUID(),chat()));
        assertEquals(0,siteReserved());
        assertEquals(95,summary().remaining());
        assertNotNull(ledger.reserve(chrome,randomUUID(),core("Go")));
    }
    @Test void dispatchDayControlsBothAdmissionAndDebit() {
        policy(1000,1,1,1,20);
        var sent=ledger.claim(ledger.reserve(chrome,randomUUID(),chat()));
        var pending=ledger.reserve(chrome,randomUUID(),chat());
        var blocked=ledger.reserve(chrome,randomUUID(),chat());
        now=now.plusSeconds(1);
        spend(sent);
        assertEquals(1,summary().remaining());
        spend(ledger.claim(pending));
        assertEquals(-4,summary().remaining());
        denied(429,()->ledger.claim(blocked));
        assertEquals(0,siteReserved());
    }
    @Test void legacyHoldsAreIgnoredForAdmissionAndReleasedExactlyOnce() {
        policy(1000,30,30,1,20);
        var old=ledger.reserve(chrome,randomUUID(),chat());
        db.update("update quota_request set points=30 where id=?",old);
        var day=LocalDate.ofInstant(now,ZoneOffset.UTC);
        for(var kind:List.of("ACCOUNT","CHAT")) ledger.post(old,null,day,kind,chrome.accountId(),30,0);
        assertEquals(30,summary().remaining());
        var current=ledger.reserve(chrome,randomUUID(),chat());
        spend(ledger.claim(current));
        assertEquals(30,reserved());
        var settlement=app.getBean(Settlement.class);
        settlement.abandon(old); settlement.abandon(old);
        assertEquals(0L,db.queryForObject("select sum(reserved) from quota_bucket where day=?",Long.class,day));
        assertEquals(25,summary().remaining());
    }
    private long claimedAfterMidnightWithFullNewDay() throws Exception {
        var ids = db.queryForList("select id from quota_request where reserved_day=?", UUID.class, LocalDate.ofInstant(now, ZoneOffset.UTC));
        assertEquals(3, ids.size());
        now = now.plusSeconds(1);
        db.update("insert into quota_bucket(day,kind,owner,used) values (?,'SITE',?,1000)", LocalDate.ofInstant(now, ZoneOffset.UTC), new UUID(0,0));
        return race(3, i -> {
            try { return ledger.claim(ids.get(i)) != null; }
            catch (ResponseStatusException e) { assertEquals(503, e.getStatusCode().value()); return false; }
        });
    }
    @Test void raceAndMidnight() throws Exception {
        assertEquals(3, accepted(10,100,30));
        assertEquals(90, siteReserved());
        assertEquals(0, reserved());
        assertEquals(100, ledger.quota(chrome).remaining());
        assertEquals(0, claimedAfterMidnightWithFullNewDay());
        var yesterday = LocalDate.ofInstant(now, ZoneOffset.UTC).minusDays(1);
        assertEquals(0L, db.queryForObject("select sum(reserved) from quota_bucket where day=?", Long.class, yesterday));
        assertEquals(0L, db.queryForObject("select sum(reserved_delta) from quota_entry where day=?", Long.class, yesterday));
        assertEquals(3, db.queryForObject("select count(*) from quota_request where reserved_day=? and status='RELEASED'", Integer.class, yesterday));
    }
    @Test void sameKeyAndClaimOnce() throws Exception {
        policy(30,30,30,1,20);
        var key = randomUUID();
        var ids = new ConcurrentLinkedQueue<UUID>();
        assertEquals(1, race(10, i -> {
            try { ids.add(ledger.reserve(chrome,key,core("Go"))); return true; }
            catch (Ledger.AlreadySubmitted e) {
                ids.add(e.requestId()); assertEquals("RESERVED", e.status()); assertEquals(0, e.usage()); return false;
            }
        }));
        assertEquals(1, new HashSet<>(ids).size());
        assertEquals(30, siteReserved());
        denied(409, () -> ledger.reserve(chrome,key,core("No")));
        denied(409, () -> ledger.reserve(idea,key,core("Go")));
        now = now.plusSeconds(1);
        assertEquals(1, race(10, i -> {
            try { return ledger.claim(ids.element()) != null; }
            catch (ResponseStatusException e) { assertEquals(409,e.getStatusCode().value()); return false; }
        }));
        assertEquals("DISPATCHED", assertThrows(Ledger.AlreadySubmitted.class, () -> ledger.reserve(chrome,key,core("Go"))).status());
        assertEquals(0, reserved());
        assertEquals(1, db.queryForObject("select count(*) from quota_attempt where request_id=?", Integer.class, ids.element()));
        assertEquals(List.of(0L,30L), db.queryForList("select sum(reserved_delta) from quota_entry where request_id=? and kind='SITE' group by day order by day", Long.class, ids.element()));
    }
    private void denied(int status, Runnable action) {
        assertEquals(status, assertThrows(ResponseStatusException.class, action::run).getStatusCode().value());
    }
    @Test void sameDayExactHoldCanDispatchOnlyOnce() {
        policy(30,100,30,1,20);
        var id=ledger.reserve(chrome,randomUUID(),core("Go"));
        denied(503, () -> ledger.reserve(chrome,randomUUID(),core("Go")));
        assertNotNull(ledger.claim(id));
        denied(409, () -> ledger.claim(id));
        denied(503, () -> ledger.reserve(chrome,randomUUID(),core("Go")));
    }
    @Test void closedAndExact() {
        denied(503, () -> ledger.reserve(chrome,randomUUID(),core("Go")));
        policy(Long.MAX_VALUE,Long.MAX_VALUE,30,Long.MAX_VALUE,20);
        denied(503, () -> ledger.reserve(chrome,randomUUID(),core("Go")));
        policy(100000,100000,30,1000000,20);
        var job = core("Go");
        var id = ledger.reserve(chrome,randomUUID(),job);
        assertEquals(new TemplateCatalog().render(job).getBytes(java.nio.charset.StandardCharsets.UTF_8).length + 29, siteReserved());
        db.update("delete from quota_active");
        denied(503, () -> ledger.claim(id));
        policy(100000,100000,30,1,20);
        assertEquals(0,reserved());
    }
    @Test void siteIncludesSpentAndJournalIsImmutable() throws Exception {
        policy(100,1000,100,1,20);
        var day = LocalDate.ofInstant(now, ZoneOffset.UTC);
        db.update("insert into quota_bucket(day,kind,owner,used) values (?,'SITE',?,35)",day,new UUID(0,0));
        assertEquals(2, race(10, i -> {
            try { return ledger.reserve(chrome,randomUUID(),core("Go")) != null; }
            catch (ResponseStatusException e) { assertEquals(503,e.getStatusCode().value()); return false; }
        }));
        assertEquals(95L, db.queryForObject("select used+reserved from quota_bucket where day=? and kind='SITE'",Long.class,day));
        assertEquals(60,siteReserved());
        assertThrows(org.springframework.dao.DataAccessException.class, () -> db.update("delete from quota_entry where day=?",day));
        assertEquals(60L, db.queryForObject("select sum(reserved_delta) from quota_entry where day=? and kind='SITE'",Long.class,day));
        var missingKey = new Ledger(db,app.getBean(org.springframework.transaction.PlatformTransactionManager.class),Optional.empty(),
                new dev.codetui.syntax.ai.ModelMaster(new org.springframework.mock.env.MockEnvironment()),app.getEnvironment(),
                app.getBean(dev.codetui.syntax.ai.ManagedProfiles.class));
        denied(503, () -> missingKey.reserve(chrome,randomUUID(),core("Go")));
    }
    @Test void chatAndQuotaEndpoint() throws Exception {
        policy(100,1,1,1,20);
        spend(ledger.claim(ledger.reserve(chrome,randomUUID(),chat())));
        denied(429, () -> ledger.reserve(idea, randomUUID(), chat()));
        var sessions = app.getBean(DeviceSessionService.class);
        sessions.issue(chrome.accountId(), "idea", new OAuth2AccessToken(OAuth2AccessToken.TokenType.BEARER,"test",now,now.plusSeconds(60),Set.of("quota.read")),new OAuth2RefreshToken("refresh",now));
        var client = HttpClient.newHttpClient();
        var request = HttpRequest.newBuilder(URI.create("http://127.0.0.1:"+app.getEnvironment().getProperty("local.server.port")+"/api/v1/quota"));
        assertEquals(401, client.send(request.build(),HttpResponse.BodyHandlers.ofString()).statusCode());
        var response = client.send(request.header("Authorization","Bearer test").build(),HttpResponse.BodyHandlers.ofString());
        assertEquals(200, response.statusCode());
        var json = tools.jackson.databind.json.JsonMapper.builder().build().readTree(response.body());
        assertEquals(-4,json.get("remaining").asLong());
        assertEquals(0,json.get("reserved").asLong());
        assertEquals(version,json.get("policyVersion").asInt());
        assertEquals(now.plusSeconds(1),Instant.parse(json.get("resetAt").asString()));
    }
}
