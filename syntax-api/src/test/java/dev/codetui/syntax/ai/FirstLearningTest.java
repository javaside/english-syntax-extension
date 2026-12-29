package dev.codetui.syntax.ai;

import com.sun.net.httpserver.HttpServer;
import org.junit.jupiter.api.*;
import java.net.*;
import java.net.http.HttpRequest;
import java.util.*;
import java.util.concurrent.CopyOnWriteArrayList;
import static java.nio.charset.StandardCharsets.UTF_8;
import static org.junit.jupiter.api.Assertions.*;
import static dev.codetui.syntax.ai.Job.JSON;

class FirstLearningTest {
    final GatewayTest stack=new GatewayTest();
    @AfterEach void stop() { stack.stop(); }

    void status(String expected,long remaining) throws Exception {
        var response=stack.send(HttpRequest.newBuilder(URI.create(stack.base+"../quota").normalize())
                .header("Authorization","Bearer "+stack.token).build());
        assertEquals(200,response.statusCode());
        var data=JSON.readTree(response.body());
        assertEquals(expected,data.path("serviceStatus").stringValue());
        if(expected.equals("EXHAUSTED")) assertEquals(remaining==0?"PERSONAL":"SITE",data.path("limitReason").stringValue());
        assertEquals(remaining,data.get("remaining").asLong());
        assertEquals(0,data.get("reserved").asLong());
        assertTrue(data.has("resetAt") && data.has("policyVersion"));
    }
    @Test void paidTrialAndPinnedClient() throws Exception {
        try(var http=new TrialFixture()) {
            stack.transport=http;
            var settings=Map.<String,Object>of("test.local",true,"local-console.github-id","42","models.master-key","ac".repeat(32));
            stack.start(null,settings);
            stack.setup();
            stack.db.update("insert into identities select 'github','42',id from accounts where public_id=?",stack.account);
            var drafts=stack.app.getBean(ModelDrafts.class);
            var service=stack.app.getBean(OfficialService.class);
            var trials=stack.app.getBean(AdminTrial.class);
            String key="sk-fixture-0123456789abcdef";
            drafts.save(false,"deepseek","deepseek-flash","0",key,"github:42");
            assertTrue(service.save(0,2000000,1000,500,"60,60,60,4,4,4",stack.account,"42"));
            var quote=trials.check();
            java.util.function.Consumer<AdminTrial.Quote> send=q->trials.run(stack.account,"127.0.0.1",q,"Birds fly.",()->true);
            stack.db.update("insert into quota_bucket values ((now() at time zone 'UTC')::date,'SITE','00000000-0000-0000-0000-000000000000',1999999,0)");
            assertEquals("SITE_BUDGET",assertThrows(org.springframework.web.server.ResponseStatusException.class,()->send.accept(quote)).getReason());
            assertEquals(0,http.keys.size());
            stack.db.update("update quota_bucket set used=0");
            var auth=new java.util.concurrent.atomic.AtomicInteger();
            assertThrows(org.springframework.web.server.ResponseStatusException.class,()->trials.run(stack.account,"127.0.0.1",trials.check(),"Birds fly.",()->auth.incrementAndGet()==1));
            assertEquals(0,stack.db.queryForObject("select sum(reserved) from quota_bucket",Integer.class));
            for(String mode:List.of("bad","gap","cut")) {
                http.mode=mode;
                assertThrows(org.springframework.web.server.ResponseStatusException.class,()->send.accept(trials.check()));
                assertFalse(service.verified(1));
            }
            assertEquals(3,http.keys.size());
            assertEquals(2,stack.db.queryForObject("select count(*) from quota_request where trial_valid=false and status='USED'",Integer.class));
            http.mode="fallback";
            http.hook=()->stack.db.update("update quota_active set emergency=true,paused=true");
            assertThrows(org.springframework.web.server.ResponseStatusException.class,()->send.accept(quote));
            assertEquals(4,http.keys.size());
            assertThrows(org.springframework.web.server.ResponseStatusException.class,trials::check);
            assertFalse(service.verified(1));
            http.hook=()->{};
            stack.db.update("update quota_active set emergency=false,paused=true");
            var latest=trials.check();
            var entered=new java.util.concurrent.CountDownLatch(1);
            var release=new java.util.concurrent.CountDownLatch(1);
            http.hook=()->{
                entered.countDown();
                try { release.await(5,java.util.concurrent.TimeUnit.SECONDS); }
                catch(InterruptedException e) { throw new AssertionError(e); }
            };
            try(var pool=java.util.concurrent.Executors.newVirtualThreadPerTaskExecutor()) {
                var running=pool.submit(()->send.accept(latest));
                assertTrue(entered.await(5,java.util.concurrent.TimeUnit.SECONDS));
                assertEquals("BUSY",assertThrows(org.springframework.web.server.ResponseStatusException.class,()->send.accept(trials.check())).getReason());
                release.countDown();
                running.get();
            }
            assertThrows(org.springframework.web.server.ResponseStatusException.class,()->send.accept(latest));
            assertEquals(6,http.keys.size());
            assertEquals(2,stack.db.queryForObject("select component_count from model_verified join quota_request on request_id=id where device_id is null and status='USED'",Integer.class));
            assertTrue(service.verified(1));
            assertEquals(503,stack.post(core()).statusCode());
            assertTrue(service.switchAccess(OfficialService.Access.TRIAL,20261229,Long.parseLong(latest.epoch()),1,stack.account,"42"));
            drafts.save(true,"deepseek","deepseek-flash","1",key+"2","github:42");
            assertFalse(service.verified(2));
            http.mode="ok";
            stack.app.close();
            stack.start(null,settings);
            assertTrue(stack.app.getBean(OfficialService.class).verified(1));
            assertEquals(200,stack.post(core()).statusCode());
            assertEquals(7,http.keys.size());
            assertEquals(Set.of("Bearer "+key),new HashSet<>(http.keys));
            assertFalse(http.bodies.getLast().contains("Birds fly."));
        }
    }
    @Test void flashLifecycle() throws Exception {
        var calls=new CopyOnWriteArrayList<String>();
        var server=HttpServer.create(new InetSocketAddress("127.0.0.1",0),0);
        server.createContext("/chat/completions",x->{
            try(x) {
                calls.add(new String(x.getRequestBody().readAllBytes(),UTF_8));
                if(!"Bearer dummy".equals(x.getRequestHeaders().getFirst("Authorization"))) {
                    x.sendResponseHeaders(401,-1); return;
                }
                String reply="""
                        data: {"choices":[{"index":0,"delta":{"role":"assistant","reasoning_content":"secret"}}],"usage":null}

                        data: {"choices":[{"index":0,"delta":{"content":"{\\"sentences\\":"}}]}

                        data: {"choices":[{"index":0,"delta":{"content":"[]}"},"finish_reason":"stop"}]}

                        data: {"choices":[],"usage":{"prompt_tokens":500,"completion_tokens":4,"total_tokens":504,"prompt_cache_hit_tokens":100,"prompt_cache_miss_tokens":400,"completion_tokens_details":{"reasoning_tokens":1}}}

                        data: [DONE]

                        """;
                boolean buffered=calls.size()==2;
                if(buffered) reply="""
                        {"choices":[{"message":{"content":"{}","reasoning_content":null},"finish_reason":"stop"}],"usage":{"prompt_tokens":1,"completion_tokens":2,"total_tokens":3}}
                        """;
                x.getResponseHeaders().set("Content-Type",buffered?"application/json":"text/event-stream");
                x.sendResponseHeaders(200,0);
                x.getResponseBody().write(reply.getBytes(UTF_8));
            }
        });
        server.start();
        try(var provider=CompatibleProvider.flash(server.getAddress().getPort(),"dummy")) {
            stack.start(provider,Map.of("test.local",true,"local-console.github-id","42","models.master-key","ac".repeat(32)));
            stack.setup();
            var service=stack.app.getBean(OfficialService.class);
            status("NOT_CONFIGURED",0);
            assertEquals(503,stack.post(core()).statusCode());
            stack.db.update("insert into identities select 'github','42',id from accounts where public_id=?",stack.account);
            stack.app.getBean(ModelDrafts.class).save(false,"deepseek","deepseek-flash","0","sk-fixture-0123456789abcdef","github:42");
            assertTrue(service.save(0,1000000,1000,500,"8,8,8,1,1,1",stack.account,"42"));
            status("NOT_CONFIGURED",1000);
            assertEquals(503,stack.post(core()).statusCode());
            assertEquals(0,calls.size());
            stack.db.update("insert into model_verified(model_version,price_version) values(1,20261229)");
            assertTrue(service.switchAccess(OfficialService.Access.TRIAL,20261229,0,1,stack.account,"42"));
            status("AVAILABLE",1000);
            var result=stack.post(core());
            assertEquals("{\"sentences\":[]}",JSON.readTree(result.body()).path("text").stringValue(),result.body());
            var wire=JSON.readTree(calls.getFirst());
            assertEquals("deepseek-flash",wire.get("model").asString());
            assertEquals("disabled",wire.at("/thinking/type").asString());
            assertTrue(wire.at("/stream_options/include_usage").asBoolean());
            assertEquals(1032,stack.db.queryForObject("select charged from quota_attempt",Long.class));
            assertEquals(2L*(calls.getFirst().getBytes(UTF_8).length+1024)+8L*8192,
                    stack.db.queryForObject("select micros from quota_request",Long.class));
            status("AVAILABLE",998);
            assertTrue(service.save(20261229,1000000,1100,400,"8,8,8,1,1,1",stack.account,"42"));
            assertFalse(service.save(20261229,2000000,1400,400,"8,8,8,1,1,1",stack.account,"42"));
            status("AVAILABLE",1098);
            assertEquals(200,stack.post(core()).statusCode());
            assertEquals(2,stack.db.queryForObject("select count(distinct policy_version) from quota_request",Integer.class));
            long version=stack.db.queryForObject("select version from quota_active",Long.class);
            assertTrue(service.save(version,1000000,1000,500,"3,3,3,1,1,1",stack.account,"42"));
            status("AVAILABLE",997);
            stack.db.update("update quota_active set paused=true");
            assertFalse(service.save(0,1000000,1000,500,"3,3,3,1,1,1",stack.account,"42"));
            status("PAUSED",997);
            assertEquals(503,stack.post(core()).statusCode());
            stack.db.update("update quota_active set paused=false");
            assertEquals(429,stack.post(core()).statusCode());
            stack.db.update("update quota_bucket set used=930000 where kind='SITE'");
            status("EXHAUSTED",997); // cannot reserve even the core template with no sentences
            stack.db.update("update quota_bucket set used=1050 where kind='SITE'");
            stack.db.update("update quota_bucket set used=1000 where kind='ACCOUNT'");
            status("EXHAUSTED",0);
            assertEquals(2,calls.size());
        } finally { server.stop(0); }
    }
    Job.Core core() { return new Job.Core(List.of(stack.a)); }

    @Test void trialBlocksOtherBearerBeforeDispatch() throws Exception {
        stack.start(stack.fake,Map.of("test.local",true,"local-console.github-id","42"));
        stack.setup();
        var owner=stack.account;
        var token=stack.token;
        stack.db.update("insert into identities select 'github','42',id from accounts where public_id=?",owner);
        stack.db.update("insert into quota_policy values (1,100000000,10000000,100,1000000,1000000,1000000,5000,10,1)");
        stack.db.update("insert into quota_active(version,trial_account,trial_github) values (1,?,'42')",owner);
        stack.setup();
        status("PAUSED",10000000);
        var denied=stack.post(core());
        assertEquals(503,denied.statusCode());
        assertFalse(denied.body().contains("github") || denied.body().contains("trial"));
        assertEquals(0,stack.fake.calls.size());
        assertEquals(0,stack.db.queryForObject("select count(*) from quota_request",Integer.class));
        stack.token=token;
        status("AVAILABLE",10000000);
        stack.success(stack.post(core()));
        assertEquals(1,stack.fake.calls.size());
    }

    @Test void disabledFlashCannotUseAnOpenPolicy() throws Exception {
        var calls=new java.util.concurrent.atomic.AtomicInteger();
        var server=HttpServer.create(new InetSocketAddress("127.0.0.1",0),0);
        server.createContext("/",x->{ try(x) { calls.incrementAndGet(); x.sendResponseHeaders(500,-1); } });
        server.start();
        try(var provider=CompatibleProvider.flash(server.getAddress().getPort(),"dummy")) {
            stack.start(provider,Map.of("official.enabled","false","official.api-key","dummy",
                    "official.model","deepseek-flash","official.pricing","peak-2-8"));
            stack.setup();
            stack.db.update("insert into quota_policy values (20261229,1000000,1000,500,2000000,8000000,8000000,8192,0,1000)");
            stack.db.update("insert into quota_active(version) values (20261229)");
            var service=stack.app.getBean(OfficialService.class);
            assertTrue(service.initialized());
            assertFalse(service.verified(1));
            status("NOT_CONFIGURED",1000);
            assertEquals(503,stack.post(core()).statusCode());
            assertEquals(0,calls.get());
        } finally { server.stop(0); }
    }

    @Test void noPolicyIsNotAnAuthenticationFailure() throws Exception {
        stack.start(null,Map.of("official.enabled","false"));
        stack.setup();
        status("NOT_CONFIGURED",0);
        assertEquals(503,stack.post(core()).statusCode());
        assertEquals(0,stack.db.queryForObject("select count(*) from quota_attempt",Integer.class));
    }
}
