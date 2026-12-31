package dev.codetui.syntax.ai;

import dev.codetui.syntax.Server;
import dev.codetui.syntax.security.DeviceSessionService;
import org.junit.jupiter.api.*;
import org.springframework.boot.SpringApplication;
import org.springframework.context.ConfigurableApplicationContext;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.security.oauth2.core.*;
import org.testcontainers.containers.GenericContainer;
import org.testcontainers.postgresql.PostgreSQLContainer;
import java.net.*;
import java.net.http.*;
import java.time.*;
import java.util.*;
import java.util.concurrent.*;
import static dev.codetui.syntax.ai.Job.*;
import static java.util.UUID.randomUUID;
import static org.junit.jupiter.api.Assertions.*;

@TestInstance(TestInstance.Lifecycle.PER_CLASS)
class GatewayTest {
    final PostgreSQLContainer pg = new PostgreSQLContainer("postgres:17-alpine");
    final GenericContainer<?> redis = new GenericContainer<>("redis:8-alpine").withExposedPorts(6379);
    final FakeProvider fake = new FakeProvider();
    final HttpClient http = HttpClient.newHttpClient();
    ConfigurableApplicationContext app;
    JdbcTemplate db;
    String base, token;
    UUID account;
    final Sentence a = sentence("a"), b = sentence("b");
    Sentence sentence(String id) { return new Sentence(id,"Go",List.of(new Token(0,"Go",0,2,"",false))); }
    String body(Payload payload) {
        return JSON.writeValueAsString(Map.of("contract",1,"templateVersion",21,"payload",payload));
    }
    @BeforeAll void start() { start(fake); }
    TrialFixture transport;
    PublicHttps managed;
    void start(Provider fake) { start(fake,Map.of()); }
    void start(Provider fake,Map<String,Object> properties) {
        pg.start(); redis.start();
        var spring = new SpringApplication(Server.class);
        spring.addInitializers(ctx -> {
            if (properties.containsKey("test.local")) ctx.getEnvironment().setActiveProfiles("local");
            if(managed!=null) ctx.getBeanFactory().registerSingleton("managedLoopback",managed);
            if(transport!=null) ctx.getBeanFactory().registerSingleton("loopback",transport);
            if(fake!=null) ctx.getBeanFactory().registerSingleton("fake",fake);
            ctx.getEnvironment().getPropertySources().addFirst(new org.springframework.core.env.MapPropertySource("fixture",properties));
        });
        app = spring.run("--server.port=0","--server.address=127.0.0.1","--spring.datasource.url="+pg.getJdbcUrl(),
                "--spring.datasource.username="+pg.getUsername(),"--spring.datasource.password="+pg.getPassword(),
                "--spring.data.redis.host="+redis.getHost(),"--spring.data.redis.port="+redis.getMappedPort(6379),
                "--quota.limits=500,500,500,20,20,20","--quota.digest-key="+Base64.getEncoder().encodeToString(new byte[32]));
        base = "http://127.0.0.1:"+app.getEnvironment().getRequiredProperty("local.server.port")+"/api/v1/ai/";
        db = app.getBean(JdbcTemplate.class);
        if(!properties.isEmpty()) return;
        db.update("insert into quota_policy values (1,100000000,10000000,100,1000000,1000000,1000000,5000,10,1)");
        db.update("insert into quota_active(version) values (1)");
    }
    @AfterAll void stop() { http.close(); if(app!=null) app.close(); redis.stop(); pg.stop(); }
    @BeforeEach void setup() {
        account = db.queryForObject("insert into accounts default values returning public_id",UUID.class);
        token = issue();
        fake.calls.clear(); fake.fail = fake.wait = false;
        fake.output = "{\"sentences\":[{\"sentenceId\":\"a\",\"components\":[{}, {\"bad\":\"汉\"}]},{\"sentenceId\":\"b\",\"extra\":\"omitMe\"}]}";
    }
    String issue() {
        String access = randomUUID().toString();
        var now = Instant.now();
        app.getBean(DeviceSessionService.class).issue(account,"chrome",new OAuth2AccessToken(
                OAuth2AccessToken.TokenType.BEARER,access,now,now.plusSeconds(600),Set.of("learning","quota.read")),
                new OAuth2RefreshToken(randomUUID().toString(),now));
        return access;
    }
    HttpRequest request(String route,String data,UUID key,boolean stream) {
        return HttpRequest.newBuilder(URI.create(base+route)).timeout(Duration.ofSeconds(10))
                .header("Authorization","Bearer "+token).header("Idempotency-Key",key.toString())
                .header("Content-Type","application/json").header("Accept",stream?"text/event-stream":"application/json")
                .POST(HttpRequest.BodyPublishers.ofString(data)).build();
    }
    HttpResponse<String> send(HttpRequest req) throws Exception { return http.send(req,HttpResponse.BodyHandlers.ofString()); }
    HttpResponse<String> post(Payload p) throws Exception {
        return send(request(p instanceof Core?"core":"repair",body(p),randomUUID(),false));
    }
    UUID success(HttpResponse<String> response) {
        assertEquals(200,response.statusCode(),response.body());
        var data = JSON.readTree(response.body());
        assertEquals(raw(),data.path("text").stringValue());
        return UUID.fromString(data.get("requestId").asString());
    }
    String raw() { return " \n"+fake.output; }
    Group group(String id,Integer occurrence,String kind) {
        return new Group(id,occurrence,kind,List.of(new Issue("components[1]","invalid role")));
    }
    Repair repair(UUID root,UUID parent,List<Sentence> batch) {
        return new Repair(root,parent,batch,raw(),List.of(group("a",0,"invalid")));
    }
    int callsAfterCoreAndThreeRepairs() throws Exception {
        var both = List.of(a,b);
        UUID root = success(post(new Core(both)));
        var req = request("repair",body(repair(root,root,both)),randomUUID(),false);
        UUID first = success(send(req));
        assertEquals("USED",JSON.readTree(send(req).body()).path("status").asString());
        assertEquals(409,post(repair(root,first,both)).statusCode());
        UUID second = success(post(repair(root,first,List.of(a))));
        assertEquals(409,post(repair(root,second,List.of(a))).statusCode());
        fake.calls.stream().skip(1).forEach(prompt -> {
            assertFalse(prompt.contains("omitMe"));
            assertTrue(prompt.contains("components[1]"));
            assertTrue(prompt.contains("[{},{\"bad\":\"汉\"}]"));
        });
        assertEquals(9L,db.queryForObject("select sum(usage) from quota_request where account_id=?",Long.class,account));
        return fake.calls.size();
    }
    int callsForTamperedOrExpiredChain() throws Exception {
        UUID root = success(post(new Core(List.of(a))));
        int before = fake.calls.size();
        var valid = repair(root,root,List.of(a));
        assertEquals(409,post(new Repair(root,root,List.of(a),raw().trim(),valid.groups())).statusCode());
        assertEquals(409,post(repair(randomUUID(),root,List.of(a))).statusCode());
        assertEquals(409,send(request("repair",body(valid).replace("Go","No"),randomUUID(),false)).statusCode());
        String original = token;
        token = issue();
        assertEquals(409,post(valid).statusCode());
        token = original;
        db.update("update repair_chain set expires_at=now()-interval '1 second' where root_id=?",root);
        assertEquals(409,post(valid).statusCode());
        return fake.calls.size()-before;
    }
    @Test void repairBoundToPreviousOutput() throws Exception {
        assertEquals(3,callsAfterCoreAndThreeRepairs());
        assertEquals(0,callsForTamperedOrExpiredChain());
        assertTrue(cancelReachedProvider());
    }
    boolean cancelReachedProvider() throws Exception {
        fake.cancelled = new CountDownLatch(1); fake.wait = true;
        UUID key = randomUUID();
        var req = request("core",body(new Core(List.of(a))),key,true);
        try(var input = http.send(req,HttpResponse.BodyHandlers.ofInputStream()).body()) {
            assertTrue(input.read()>=0);
        }
        if(!fake.cancelled.await(6,TimeUnit.SECONDS)) return false;
        for(int i=0;i<100;i++) {
            if(db.queryForObject("select status='CANCELLED' and usage=3 from quota_request where idem_key=?",Boolean.class,key)) return true;
            Thread.sleep(20);
        }
        return false;
    }
    @Test void bufferedDisconnectDuringContinuousDeltas() throws Exception {
        fake.cancelled = new CountDownLatch(1);
        fake.continuous = fake.wait = true;
        var key = randomUUID();
        var req = request("core",body(new Core(List.of(a))),key,false);
        try(var input = http.send(req,HttpResponse.BodyHandlers.ofInputStream()).body()) {
            assertEquals(' ',input.read());
        } finally { fake.continuous = false; }
        assertTrue(fake.cancelled.await(3,TimeUnit.SECONDS));
        fake.worker.join(1000);
    }

    @Test void hardDeadlineReleasesBeforeLateSuccess() throws Exception {
        var admission = app.getBean(dev.codetui.syntax.quota.Admission.class);
        var limit = admission.getClass().getDeclaredField("timeoutNanos");
        limit.setAccessible(true);
        long original = limit.getLong(admission);
        fake.cancelled = new CountDownLatch(1);
        fake.release = new CountDownLatch(1);
        fake.wait = true;
        var key = randomUUID();
        var req = request("core",body(new Core(List.of(a))),key,false);
        List<Map<String,Object>> entries;
        String journal = "select * from quota_entry where request_id=(select id from quota_request where idem_key=?) order by id";
        try {
            limit.setLong(admission,Duration.ofSeconds(1).toNanos());
            var response = http.sendAsync(req,HttpResponse.BodyHandlers.ofString());
            assertTrue(fake.cancelled.await(4,TimeUnit.SECONDS));
            var error = JSON.readTree(response.get(2,TimeUnit.SECONDS).body());
            assertEquals("UPSTREAM_ERROR",error.path("code").asString());
            assertEquals("RELEASED",error.path("billing").asString());
            assertEquals(db.queryForObject("select id from quota_request where idem_key=?",UUID.class,key).toString(),error.path("requestId").asString());
            assertTrue(error.path("dispatched").asBoolean());
            assertEquals(5,error.size());
            assertTrue(fake.worker.isAlive());
            assertEquals(0L,app.getBean(org.springframework.data.redis.core.StringRedisTemplate.class)
                    .opsForZSet().size("{ai}:live:account:"+account));
            assertTrue(db.queryForObject("select status='RELEASED' and usage=0 from quota_request where idem_key=?",Boolean.class,key));
            entries = db.queryForList(journal,key);
            assertFalse(entries.isEmpty());
        } finally {
            limit.setLong(admission,original);
            fake.release.countDown();
            if(fake.worker!=null) fake.worker.join(1000);
            fake.release = null;
        }
        assertFalse(fake.worker.isAlive());
        assertEquals(entries,db.queryForList(journal,key));
        assertEquals("RELEASED",JSON.readTree(send(req).body()).path("status").asString());
        assertEquals(1,fake.calls.size());
    }
    @Test void concurrentRepair() throws Exception {
        UUID root = success(post(new Core(List.of(a))));
        String data = body(repair(root,root,List.of(a)));
        var results = java.util.stream.IntStream.range(0,8).mapToObj(i -> http.sendAsync(
                request("repair",data,randomUUID(),false),HttpResponse.BodyHandlers.ofString())).toList();
        assertEquals(List.of(200,409,409,409,409,409,409,409),results.stream().map(f->f.join().statusCode()).sorted().toList());
        assertEquals(2,fake.calls.size());
        assertEquals(0L,db.queryForObject("select sum(reserved) from quota_bucket where owner=?",Long.class,account));
    }
    @Test void malformedAndDuplicates() throws Exception {
        var both = List.of(a,b);
        fake.output = "{\"sentences\":[";
        UUID root = success(post(new Core(both)));
        Group missing = group("b",null,"missing");
        assertEquals(400,post(new Repair(root,root,both,raw(),List.of(missing))).statusCode());
        var full = new Repair(root,root,both,raw(),List.of(missing,group("a",null,"missing")));
        fake.output = "{\"sentences\":[{\"sentenceId\":\"a\"},{\"sentenceId\":\"a\"}]}";
        UUID parent = success(post(full));
        assertEquals(400,post(new Repair(root,parent,both,raw(),List.of(group("a",2,"duplicate")))).statusCode());
        success(post(new Repair(root,parent,both,raw(),List.of(group("a",1,"duplicate"),missing))));
        assertEquals(3,fake.calls.size());
    }
    @Test void streamAndUnknown() throws Exception {
        for(boolean fail:List.of(false,true)) {
            fake.fail = fail;
            UUID key = randomUUID();
            var req = request("core",body(new Core(List.of(a))),key,true);
            String result = send(req).body();
            assertFalse(result.contains("private provider"));
            var events = result.lines().filter(s->s.startsWith("data:")).map(s->JSON.readTree(s.substring(5))).toList();
            assertEquals(fail?List.of("delta","error"):List.of("delta","delta","done"),events.stream().map(e->e.get("type").asString()).toList());
            for(int i=0;i<events.size();i++) {
                assertEquals(i,events.get(i).get("seq").asInt());
                if(i==0) assertEquals(" \n",events.get(i).path("data").path("content").stringValue());
                assertEquals(events.getFirst().get("requestId"),events.get(i).get("requestId"));
            }
            if(fail) {
                assertTrue(events.getLast().get("data").get("dispatched").asBoolean());
                assertFalse(events.getLast().get("data").has("billing"));
            }
            else assertEquals(0,events.getLast().get("data").size());
            var state = JSON.readTree(send(req).body());
            assertEquals(3,state.size()); assertEquals(events.getFirst().get("requestId"),state.get("requestId"));
            assertEquals(409,send(request("core",body(new Core(List.of(b))),key,false)).statusCode());
        }
        assertEquals(2,fake.calls.size());
    }
    @Test void revokedAccessCannotTriggerRefreshOrDispatch() throws Exception {
        var devices = app.getBean(DeviceSessionService.class);
        devices.revoke(account,devices.require(token,"learning").deviceId());
        var denied = post(new Core(List.of(a)));
        assertEquals(403,denied.statusCode());
        assertEquals("ACCESS_REVOKED",JSON.readTree(denied.body()).path("code").asString());
        assertTrue(fake.calls.isEmpty());
    }
    @Test void fallbackRevoked() throws Exception { deniedFallback(true,false); }
    @Test void fallbackBudget() throws Exception { deniedFallback(false,false); }
    @Test void fallbackAfterHeartbeat() throws Exception { deniedFallback(true,true); }
    void deniedFallback(boolean revoke,boolean committed) throws Exception {
        var gate = new CountDownLatch(committed?1:0);
        var key = randomUUID();
        var req = request("core",body(new Core(List.of(a))),key,committed);
        long used = db.queryForObject("select coalesce(sum(used),0) from quota_bucket where kind='SITE'",Long.class);
        fake.beforeReject = ()->{
            try { gate.await(); } catch(InterruptedException e) { throw new CancellationException(); }
            if(revoke) db.update("update devices set revoked=true where account_id=?",account);
            else db.update("update quota_bucket set used=100000000 where kind='SITE'");
        };
        try {
            var response = http.send(req,HttpResponse.BodyHandlers.ofInputStream());
            try(var in = new java.io.BufferedReader(new java.io.InputStreamReader(response.body()))) {
                if(committed) {
                    assertEquals(200,response.statusCode());
                    assertEquals(": alive",in.readLine());
                    gate.countDown();
                } else assertEquals(revoke?403:503,response.statusCode());
                var lines = in.lines().filter(s->!s.isBlank() && !s.startsWith(":")).toList();
                assertEquals(1,lines.size());
                var error = JSON.readTree(committed?lines.getFirst().substring(6):lines.getFirst());
                if(committed) {
                    assertTrue(lines.getFirst().startsWith("data: "));
                    assertEquals("error",error.get("type").asString());
                    assertEquals(0,error.get("seq").asInt());
                    assertEquals(db.queryForObject("select id from quota_request where idem_key=?",UUID.class,key).toString(),error.get("requestId").asString());
                    error = error.get("data");
                }
                assertEquals(revoke?"ACCESS_REVOKED":"QUOTA_PAUSED",error.get("code").asString());
                assertTrue(error.get("dispatched").asBoolean());
                assertEquals("RELEASED",error.path("billing").asString());
                assertEquals(db.queryForObject("select id from quota_request where idem_key=?",UUID.class,key).toString(),error.path("requestId").asString());
                assertEquals(1,fake.calls.size());
                assertEquals(revoke?"ACCESS":"POLICY",db.queryForList("select * from quota_attempt where request_id=(select id from quota_request where idem_key=?)",key).getFirst().get("fallback_denied"));
                assertTrue(db.queryForObject("select status='RELEASED' and usage=0 from quota_request where idem_key=?",Boolean.class,key));
            }
        } finally {
            gate.countDown(); fake.beforeReject=null;
            if(!revoke) db.update("update quota_bucket set used=? where kind='SITE'",used);
        }
    }
    LearningQueue learningQueue() throws Exception {
        var field=Gateway.class.getDeclaredField("queue");
        field.setAccessible(true);
        return (LearningQueue)field.get(app.getBean(Gateway.class));
    }
    @Test void backlogSkipsDirectAdmissionAndDisconnectAfterPreparationCostsNoRate() throws Exception {
        var gateway=app.getBean(Gateway.class);
        var actor=app.getBean(DeviceSessionService.class).require(token,"learning");
        var job=Job.parse(Client.CHROME,"core",body(new Core(List.of(a))));
        var queue=learningQueue();
        var connection=new Gateway.Connection() {
            int beats;
            public void heartbeat() { if(++beats==2) throw new CancellationException(); }
            public void accept(Gateway.Event event) { fail(); }
            public void reject(int status,Gateway.Event event) { fail(); }
        };
        var context=new org.springframework.web.context.request.ServletRequestAttributes(new org.springframework.mock.web.MockHttpServletRequest());
        org.springframework.web.context.request.RequestContextHolder.setRequestAttributes(context);
        try {
            Runnable waiting;
            try(var earlier=queue.join(account,false)) {
                waiting=gateway.start(actor,randomUUID(),job,connection);
                assertNotNull(waiting);
                assertEquals(0,connection.beats);
                assertSame(earlier,queue.next());
            }
            assertThrows(CancellationException.class,waiting::run);
            assertNull(queue.next());
            assertEquals(0L,app.getBean(org.springframework.data.redis.core.StringRedisTemplate.class)
                    .opsForZSet().size("{ai}:rate:account:"+account));
            assertTrue(fake.calls.isEmpty());
        } finally {
            org.springframework.web.context.request.RequestContextHolder.resetRequestAttributes();
            context.requestCompleted();
        }
    }
    @Test void unmeasuredReservationKeepsNullAndQueueTimeCannotBeNegative() {
        var actor=app.getBean(DeviceSessionService.class).require(token,"learning");
        var job=Job.parse(Client.CHROME,"core",body(new Core(List.of(a))));
        var ledger=app.getBean(dev.codetui.syntax.quota.Ledger.class);
        assertThrows(org.springframework.dao.DataIntegrityViolationException.class,
                ()->ledger.reserve(actor,randomUUID(),job,id->{
                    assertNull(db.queryForObject("select queue_ms from quota_request where id=?",Long.class,id));
                    db.update("update quota_request set queue_ms=-1 where id=?",id);
                }));
    }
    @Test void sameKeyWaitersShareOneDispatchAfterSlotRelease() throws Exception {
        var z=app.getBean(org.springframework.data.redis.core.StringRedisTemplate.class).opsForZSet();
        var live="{ai}:live:account:"+account;
        for(int i=0;i<20;i++) z.add(live,"busy"+i,System.currentTimeMillis()+60000);
        var key=randomUUID();
        var req=request("core",body(new Core(List.of(a))),key,false);
        try(var first=http.send(req,HttpResponse.BodyHandlers.ofInputStream()).body();
            var second=http.send(req,HttpResponse.BodyHandlers.ofInputStream()).body()) {
            assertEquals(' ',first.read());
            assertEquals(' ',second.read());
            assertEquals(0,db.queryForObject("select count(*) from quota_request where idem_key=?",Integer.class,key));
            z.removeRange(live,0,-1);
            var one=JSON.readTree(first.readAllBytes());
            var two=JSON.readTree(second.readAllBytes());
            assertEquals(one.get("requestId"),two.get("requestId"));
            assertTrue(one.has("text") && two.has("status") || two.has("text") && one.has("status"));
            assertEquals(1,fake.calls.size());
            assertEquals(3L,db.queryForObject("select sum(usage) from quota_request where idem_key=?",Long.class,key));
            assertTrue(db.queryForObject("select queue_ms from quota_request where idem_key=?",Long.class,key)>0);
        } finally {
            z.removeRange(live,0,-1);
        }
    }
    @Test void queuedDisconnectAndRecheckDoNotReserveOrReplay() throws Exception {
        var z=app.getBean(org.springframework.data.redis.core.StringRedisTemplate.class).opsForZSet();
        var live="{ai}:live:account:"+account;
        var key=randomUUID();
        var req=request("core",body(new Core(List.of(a))),key,true);
        UUID id=success(send(request("core",body(new Core(List.of(a))),key,false)));
        for(int i=0;i<20;i++) z.add(live,"busy"+i,System.currentTimeMillis()+60000);
        try {
            assertEquals(id.toString(),JSON.readTree(send(req).body()).get("requestId").asString());
            assertEquals(0L,db.queryForObject("select queue_ms from quota_request where id=?",Long.class,id));
            try(var in=http.send(request("core",body(new Core(List.of(a))),randomUUID(),true),HttpResponse.BodyHandlers.ofInputStream()).body()) {
                assertEquals(':',in.read());
            }
            var pending=http.send(request("core",body(new Core(List.of(a))),randomUUID(),false),HttpResponse.BodyHandlers.ofInputStream());
            try(var in=pending.body()) {
                assertEquals(' ',in.read());
                db.update("update quota_bucket set used=10000000 where owner=? and kind='ACCOUNT'",account);
                var failure=JSON.readTree(in.readAllBytes());
                assertEquals("QUOTA_EXHAUSTED",failure.get("code").asString());
                assertFalse(failure.get("dispatched").asBoolean());
            }
            assertEquals(429,post(new Core(List.of(a))).statusCode());
            // Closing the HTTP stream does not synchronously remove its server-side ticket.
            var queue=learningQueue();
            for(int i=0;i<150 && queue.hasWaiters();i++) Thread.sleep(20);
            assertFalse(queue.hasWaiters());
            assertEquals(1L,z.size("{ai}:rate:account:"+account));
            assertEquals(1,db.queryForObject("select count(*) from quota_request where account_id=?",Integer.class,account));
            assertEquals(1,fake.calls.size());
        } finally { z.removeRange(live,0,-1); }
    }
    @Test void gates() throws Exception {
        var data = body(new Core(List.of(a)));
        for(String bad:List.of(data.replace("21","20"),data.replace("\"contract\"","\"model\":\"x\",\"contract\""),
                body(new Core(List.of(a,b,sentence("c"),sentence("d"),sentence("e"),sentence("f"),sentence("g")))))) {
            assertEquals(400,send(request("core",bad,randomUUID(),false)).statusCode());
        }
        assertEquals(413,send(request("core","汉".repeat(90000),randomUUID(),false)).statusCode());
        var stale = send(request("core",data.replace("21","20"),randomUUID(),false));
        assertEquals("UNSUPPORTED_TEMPLATE",JSON.readTree(stale.body()).path("code").asString());
        token = "wrong";
        var denied = send(request("core",data,randomUUID(),false));
        assertEquals(401,denied.statusCode());
        assertFalse(JSON.readTree(denied.body()).get("dispatched").asBoolean());
        assertTrue(fake.calls.isEmpty());
    }
}
