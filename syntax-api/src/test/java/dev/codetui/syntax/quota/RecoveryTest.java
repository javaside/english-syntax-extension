package dev.codetui.syntax.quota;

import dev.codetui.syntax.Server;
import dev.codetui.syntax.ai.Job;
import dev.codetui.syntax.security.DeviceSessionService;
import dev.codetui.syntax.security.DeviceSessionService.Principal;
import org.junit.jupiter.api.*;
import org.springframework.boot.SpringApplication;
import org.springframework.context.ConfigurableApplicationContext;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.security.oauth2.core.*;
import org.springframework.web.server.ResponseStatusException;
import org.testcontainers.containers.GenericContainer;
import org.testcontainers.postgresql.PostgreSQLContainer;
import java.time.*;
import java.util.*;
import java.util.concurrent.*;
import java.util.concurrent.atomic.AtomicInteger;
import static java.util.UUID.randomUUID;
import static org.junit.jupiter.api.Assertions.*;
import static dev.codetui.syntax.quota.Settlement.*;

@TestInstance(TestInstance.Lifecycle.PER_CLASS)
class RecoveryTest {
    final PostgreSQLContainer pg = new PostgreSQLContainer("postgres:17-alpine");
    final GenericContainer<?> redis = new GenericContainer<>("redis:8-alpine").withExposedPorts(6379);
    ConfigurableApplicationContext app;
    JdbcTemplate db;
    Ledger ledger;
    Admission admission;
    Settlement settlement;
    Principal actor;
    volatile Instant now = Instant.parse("2032-01-01T00:00:00Z");
    final Job job = Job.parse(Job.Client.CHROME,"core","""
            {"contract":1,"templateVersion":21,"payload":{"sentences":[{"sentenceId":"s","text":"Go",
            "tokens":[{"id":0,"text":"Go","start":0,"end":2,"leadingWhitespace":"","punctuation":false}]}]}}
            """);
    final Outcome used = new Outcome(Kind.USED, new Usage(1,3,1), true);
    final Outcome rejected = new Outcome(Kind.CAPABILITY_REJECTED, new Usage(1,0,0), false);
    final long maxCost = 30;
    int version;
    @BeforeAll void start() { pg.start(); redis.start(); boot(); }
    void boot() {
        var spring = new SpringApplication(Server.class);
        spring.addInitializers(ctx -> ctx.getBeanFactory().registerSingleton("clock", new Clock() {
            public Instant instant() { return now; }
            public ZoneId getZone() { return ZoneOffset.UTC; }
            public Clock withZone(ZoneId zone) { return Clock.fixed(now,zone); }
        }));
        app = spring.run("--server.port=0","--server.address=127.0.0.1","--spring.datasource.url="+pg.getJdbcUrl(),
                "--spring.datasource.username="+pg.getUsername(),"--spring.datasource.password="+pg.getPassword(),
                "--spring.data.redis.host="+redis.getHost(),"--spring.data.redis.port="+redis.getMappedPort(6379),
                "--spring.data.redis.timeout=500ms","--quota.limits=2,4,100,1,2,10",
                "--quota.digest-key="+Base64.getEncoder().encodeToString(new byte[32]));
        db = app.getBean(JdbcTemplate.class);
        ledger = app.getBean(Ledger.class);
        admission = app.getBean(Admission.class);
        settlement = app.getBean(Settlement.class);
    }
    @AfterAll void stop() { if(app!=null) app.close(); redis.stop(); pg.stop(); }
    Principal device() {
        var account = db.queryForObject("insert into accounts default values returning public_id",UUID.class);
        var sessions = app.getBean(DeviceSessionService.class);
        String token = randomUUID().toString();
        sessions.issue(account,"chrome",new OAuth2AccessToken(OAuth2AccessToken.TokenType.BEARER,token,now,now.plusSeconds(600),Set.of("learning")),new OAuth2RefreshToken(randomUUID().toString(),now));
        return sessions.require(token,"learning");
    }
    @BeforeEach void setup() {
        now = now.plus(Duration.ofDays(2));
        actor = device();
        db.update("insert into quota_policy values (?,1000,500,100,1,1000000,1000000,20,9,2)",++version);
        db.update("insert into quota_active(version) values (?) on conflict(singleton) do update set version=excluded.version",version);
    }
    UUID reserve() { return ledger.reserve(actor, randomUUID(), job); }
    long siteCharged() {
        return db.queryForObject("select used from quota_bucket where kind='SITE' and day=?",Long.class,LocalDate.ofInstant(now,ZoneOffset.UTC));
    }
    void denied(int code,Runnable r) { assertEquals(code,assertThrows(ResponseStatusException.class,r::run).getStatusCode().value()); }
    void recover() { app.getBean(Recovery.class).reconcile(now); }
    @Test void crashAfterClaim() {
        var key = randomUUID();
        var calls = new AtomicInteger();
        var request = ledger.reserve(actor,key,job);
        var attempt = ledger.claim(request);
        calls.incrementAndGet(); // fake provider received the committed attempt; no finish
        app.close(); boot();
        assertThrows(Ledger.AlreadySubmitted.class,()->ledger.reserve(actor,key,job));
        denied(409,()->{ ledger.claim(request); calls.incrementAndGet(); });
        now = now.plusSeconds(900); recover(); recover();
        assertEquals(1,calls.get());
        assertEquals(1,db.queryForObject("select count(*) from quota_attempt where request_id=?",Integer.class,request));
        assertEquals(0,ledger.quota(actor).reserved());
        assertEquals(maxCost,siteCharged());
        settlement.finish(attempt,used);
        assertEquals(500,ledger.quota(actor).remaining());
        assertEquals(5,siteCharged());
        now = now.plus(Duration.ofHours(48)); recover();
        assertThrows(Ledger.AlreadySubmitted.class,()->ledger.reserve(actor,key,job));
    }
    @Test void fallbackAndDuplicateSettlement() throws Exception {
        var req = reserve(); var first = ledger.claim(req);
        denied(409,()->ledger.claimFallback(req));
        settlement.finish(first,rejected);
        assertEquals(1,siteCharged()); assertEquals(0,ledger.quota(actor).reserved());
        try(var pool = Executors.newVirtualThreadPerTaskExecutor()) {
            var gate = new CyclicBarrier(8);
            List<Future<?>> results = new ArrayList<>();
            for(int i=0;i<8;i++) results.add(pool.submit(()->{
                gate.await(10,TimeUnit.SECONDS);
                try { ledger.claimFallback(req); } catch(ResponseStatusException e) { assertEquals(409,e.getStatusCode().value()); }
                return null;
            }));
            for(var f:results) f.get();
            var ids = db.queryForList("select id from quota_attempt where request_id=? order by ordinal",UUID.class,req);
            assertEquals(2,ids.size());
            for(int i=0;i<8;i++) results.add(pool.submit(()->settlement.finish(ids.getLast(),used)));
            for(var f:results) f.get();
        }
        assertEquals(1,db.queryForObject("select count(*) from quota_entry where request_id=? and kind='ACCOUNT' and used_delta>0",Integer.class,req));
        assertEquals(497,ledger.quota(actor).remaining()); assertEquals(6,siteCharged());
    }
    @Test void legacyConsentCheckedAtReserveAndBothDispatches() {
        db.update("update devices set supplier_scope=(select value from supplier_scope) where id=?",actor.deviceId());
        var pending=reserve();
        var retry=reserve();
        settlement.finish(ledger.claim(retry),rejected);
        db.update("update devices set supplier_scope='[]' where id=?",actor.deviceId());
        assertEquals("CONSENT_REQUIRED",assertThrows(ResponseStatusException.class,this::reserve).getReason());
        assertEquals("CONSENT_REQUIRED",assertThrows(ResponseStatusException.class,()->ledger.claim(pending)).getReason());
        assertEquals("CONSENT_REQUIRED",assertThrows(ResponseStatusException.class,()->ledger.claimFallback(retry)).getReason());
        assertEquals(0,ledger.quota(actor).reserved());
        assertEquals(1,siteCharged());
    }
    @Test void stopRevokeAndIndependentBudget() {
        var req = reserve(); settlement.finish(ledger.claim(req),rejected);
        db.update("update quota_bucket set used=980 where kind='SITE' and day=?",LocalDate.ofInstant(now,ZoneOffset.UTC));
        denied(503,()->ledger.claimFallback(req));
        db.update("update quota_bucket set used=1 where kind='SITE' and day=?",LocalDate.ofInstant(now,ZoneOffset.UTC));
        var revoked = reserve(); var stopped = reserve();
        db.update("update devices set revoked=true where id=?",actor.deviceId());
        denied(403,()->ledger.claim(revoked));
        db.update("delete from quota_active"); denied(503,()->ledger.claim(stopped));
        assertEquals(0,db.queryForObject("select sum(reserved) from quota_bucket where day=?",Long.class,LocalDate.ofInstant(now,ZoneOffset.UTC)));
    }
    @Test void cancellationAndPlatformError() {
        settlement.finish(ledger.claim(reserve()),new Outcome(Kind.CANCELLED,used.usage(),true));
        var req = reserve();
        settlement.finish(ledger.claim(req),new Outcome(Kind.CAPABILITY_REJECTED,used.usage(),true));
        denied(409,()->ledger.claimFallback(req));
        settlement.finish(ledger.claim(reserve()),new Outcome(Kind.NOT_SENT,null,false));
        reserve(); now=now.plusSeconds(900); recover();
        assertEquals(497,ledger.quota(actor).remaining()); assertEquals(10,siteCharged());
    }
    @Test void cancelledUsageVerifiedBeforeDeadline() {
        var id = ledger.claim(reserve());
        settlement.finish(id,new Outcome(Kind.CANCELLED,null,true));
        assertEquals(0,ledger.quota(actor).reserved());
        assertEquals(maxCost,siteCharged());
        now=now.plusSeconds(899);
        var reads = new AtomicInteger();
        var recovery = new Recovery(db,settlement,Optional.empty(),Optional.of(attempt -> {
            if (!id.equals(attempt)) return Optional.empty();
            reads.incrementAndGet();
            return Optional.of(used.usage());
        }));
        recovery.reconcile(now); recovery.reconcile(now);
        assertEquals(1,reads.get());
        assertEquals(497,ledger.quota(actor).remaining());
        assertEquals(0,ledger.quota(actor).reserved());
        assertEquals(5,siteCharged());
    }
    @Test void lookupBeforeCancellationDebitsOnce() {
        var req=reserve(); var id=ledger.claim(req);
        var failure=ledger.claim(reserve());
        var late=ledger.claim(reserve());
        var ids=Set.of(id,failure,late);
        var recovery=new Recovery(db,settlement,Optional.empty(),Optional.of(a ->
                ids.contains(a) ? Optional.of(used.usage()) : Optional.empty()));
        now=now.plusSeconds(850);
        recovery.reconcile(now); recovery.reconcile(now);
        assertEquals(15,siteCharged());
        now=now.plusSeconds(49);
        var cancel=new Outcome(Kind.CANCELLED,null,true);
        settlement.finish(id,cancel); settlement.finish(id,cancel);
        settlement.finish(failure,new Outcome(Kind.PLATFORM_ERROR,null,true));
        settlement.finish(failure,cancel);
        assertEquals(1,db.queryForObject("select count(*) from quota_entry where request_id=? and kind='ACCOUNT' and used_delta=3",Integer.class,req));
        assertEquals(0,ledger.quota(actor).reserved());
        now=now.plusSeconds(1);
        settlement.finish(late,cancel); recovery.reconcile(now);
        assertEquals(0,ledger.quota(actor).reserved());
        assertEquals(497,ledger.quota(actor).remaining());
        assertEquals(15,siteCharged());
    }
    @Test void staleClaimIsCheckedWithoutAssumingDelivery() {
        var request=reserve(); var id=ledger.claim(request);
        var calls=new AtomicInteger();
        var recovery=new Recovery(db,settlement,Optional.empty(),Optional.of(a -> {
            if (!a.equals(id)) return Optional.empty();
            calls.incrementAndGet();
            return Optional.of(used.usage());
        }));
        recovery.reconcile(now);
        assertEquals(0,calls.get());
        now=now.plusSeconds(850);
        recovery.reconcile(now);
        assertEquals(1,calls.get());
        assertEquals(5,siteCharged());
        assertEquals(0,ledger.quota(actor).reserved());
        assertEquals(500,ledger.quota(actor).remaining()+ledger.quota(actor).reserved());
        denied(409,()->ledger.claim(request));
        now=now.plusSeconds(50); recovery.reconcile(now);
        assertEquals(500,ledger.quota(actor).remaining());
        assertEquals(5,siteCharged());
    }
    @Test void lookupFailureAndLateVerificationNeverRedispatchOrDebit() {
        var req=reserve(); var id=ledger.claim(req);
        var cancelled=ledger.claim(reserve());
        settlement.finish(cancelled,new Outcome(Kind.CANCELLED,null,false));
        now=now.plusSeconds(900);
        new Recovery(db,settlement,Optional.empty(),Optional.of(a -> { throw new IllegalStateException(); })).reconcile(now);
        assertEquals(0,ledger.quota(actor).reserved());
        assertEquals(2*maxCost,siteCharged());
        new Recovery(db,settlement,Optional.empty(),Optional.of(a ->
                a.equals(id)||a.equals(cancelled) ? Optional.of(used.usage()) : Optional.empty())).reconcile(now);
        assertEquals(10,siteCharged());
        assertEquals(500,ledger.quota(actor).remaining());
        denied(409,()->ledger.claim(req));
        denied(409,()->ledger.claimFallback(req));
    }
    @Test @Timeout(5) void leaseDeadlineCancelsAndRejectsFurtherDispatch() throws Exception {
        var shortLease = new Admission(app.getBean(org.springframework.data.redis.core.StringRedisTemplate.class),
                "10,10,100,1,2,10",Duration.ofSeconds(1));
        var cancelled = new CountDownLatch(1);
        try(var lease=shortLease.check(actor,job,"192.0.2.33")) {
            lease.guard(cancelled::countDown);
            cancelled.await();
            denied(503,()->lease.guard(()->fail("expired")));
        }
    }
    @Test void interruptionsPauseAccount() {
        var pending = reserve();
        for(int i=0;i<3;i++) {
            var req=reserve(); settlement.finish(ledger.claim(req),new Outcome(Kind.UNKNOWN,null,true));
            denied(409,()->ledger.claimFallback(req));
        }
        denied(429,()->ledger.claim(pending)); denied(429,this::reserve);
        now=now.plusSeconds(900); recover();
        assertEquals(90,siteCharged()); assertEquals(500,ledger.quota(actor).remaining());
    }
    @Test void concurrentAndRateLimits() {
        String ip="192.0.2.1";
        try(var a=admission.check(actor,job,ip); var b=admission.check(device(),job,ip)) {
            denied(429,()->admission.check(actor,job,"192.0.2.2"));
            denied(429,()->admission.check(device(),job,ip));
        }
        admission.check(actor,job,ip).close();
        denied(429,()->admission.check(actor,job,"192.0.2.3"));
        admission.check(device(),job,ip).close();
        denied(429,()->admission.check(device(),job,ip));
    }
    @Test void lateFirstCostCannotConsumeFallbackHold() {
        var req=reserve(); var first=ledger.claim(req);
        settlement.finish(first,new Outcome(Kind.CAPABILITY_REJECTED,null,false));
        var second=ledger.claimFallback(req);
        settlement.finish(first,rejected);
        assertEquals(0,ledger.quota(actor).reserved());
        settlement.finish(second,used);
        assertEquals(497,ledger.quota(actor).remaining());
        assertEquals(6,siteCharged());
    }
    @Test void knownPlatformCostOnlyOnce() {
        var attempt=ledger.claim(reserve());
        var failure=new Outcome(Kind.UNKNOWN,used.usage(),true);
        settlement.finish(attempt,failure); settlement.finish(attempt,failure);
        assertEquals(5,siteCharged());
        assertEquals(500,ledger.quota(actor).remaining());
    }
    @Test @Timeout(10) void scheduledRecoveryWithoutCaller() throws Exception {
        var req=reserve(); ledger.claim(req);
        now=now.plusSeconds(900);
        while (!"RELEASED".equals(db.queryForObject("select status from quota_request where id=?",String.class,req))) Thread.sleep(50);
        assertEquals(maxCost,siteCharged());
    }
    @Test void globalLimitAndMissingConfiguration() {
        var template=app.getBean(org.springframework.data.redis.core.StringRedisTemplate.class);
        denied(503,()->new Admission(template,"").check(actor,job,"192.0.2.7"));
        var single=new Admission(template,"10,10,100,10,10,1");
        try(var ignored=single.check(actor,job,"192.0.2.7")) {
            denied(429,()->single.check(device(),job,"192.0.2.8"));
        }
        denied(429,()->new Admission(template,"10,10,1,10,10,10").check(device(),job,"192.0.2.8"));
    }
    @Test void redisFailure() throws Exception {
        try(var broken=new GenericContainer<>("redis:8-alpine").withExposedPorts(6379)) {
            broken.start();
            var host=broken.getHost();
            var port=broken.getMappedPort(6379);
            broken.stop();
            var factory = new org.springframework.data.redis.connection.lettuce.LettuceConnectionFactory(host,port);
            factory.afterPropertiesSet();
            try {
                var unavailable = new Admission(new org.springframework.data.redis.core.StringRedisTemplate(factory),"2,4,100,1,2,10");
                denied(503,()->unavailable.check(actor,job,"192.0.2.9"));
            } finally { factory.destroy(); }
        }
    }
}
