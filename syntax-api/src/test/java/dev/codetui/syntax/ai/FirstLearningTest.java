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

    String status(String expected,long remaining) throws Exception {
        var response=stack.send(HttpRequest.newBuilder(URI.create(stack.base+"../quota").normalize())
                .header("Authorization","Bearer "+stack.token).build());
        assertEquals(200,response.statusCode());
        var data=JSON.readTree(response.body());
        assertEquals(expected,data.path("serviceStatus").stringValue());
        if(expected.equals("EXHAUSTED")) assertEquals(remaining==0?"PERSONAL":"SITE",data.path("limitReason").stringValue());
        assertEquals(remaining,data.get("remaining").asLong());
        assertEquals(0,data.get("reserved").asLong());
        assertTrue(data.has("resetAt") && data.has("policyVersion"));
        return data.path("limitReason").stringValue();
    }
    Job.Repair repair(String response) {
        var result=JSON.readTree(response);
        var id=UUID.fromString(result.get("requestId").asString());
        return new Job.Repair(id,id,List.of(stack.a),result.get("text").asString(),List.of(stack.group("a",null,"missing")));
    }
    @Test void managedRouting() throws Exception {
        try(var first=new TrialFixture();var second=new TrialFixture()) {
            first.mode=second.mode="cached";
            stack.managed=new PublicHttps(uri->URI.create("http://127.0.0.1:"+
                    (uri.getHost().equals("one.example.org")?first:second).server.getAddress().getPort()+uri.getPath()));
            var settings=Map.<String,Object>of("test.local",true,"local-console.github-id","42","models.master-key","ac".repeat(32));
            stack.start(null,settings);
            stack.setup();
            stack.db.update("insert into identities select 'github','42',id from accounts where public_id=?",stack.account);
            var service=stack.app.getBean(OfficialService.class);
            var profiles=stack.app.getBean(ManagedProfiles.class);
            var body=(tools.jackson.databind.node.ObjectNode)JSON.valueToTree(ManagedProfiles.LEGACY);
            body.put("action","save").put("id",0).put("version",0).put("stream",false).put("maxOutput",512).put("cachePrice","1");
            body.putObject("headers").put("X-Tenant","tenant-secret-01");
            for(String name:List.of("one","two")) {
                body.put("baseUrl","https://"+name+".example.org").put("model",name).put("apiKey","test-secret-key-"+name);
                if(name.equals("two")) body.put("inputPrice","3").put("provider","vendor-b");
                profiles.change(JSON.writeValueAsBytes(body),"github:42");
            }
            assertTrue(service.save(0,2000000,10000,500,"60,60,60,4,4,4",stack.account,"42"));
            var trial=stack.app.getBean(AdminTrial.class);
            assertFalse(service.switchAccess(OfficialService.Access.TRIAL,20261229,0,1,stack.account,"42"));
            for(int i=1;i<=2;i++) {
                var quote=trial.check(i+1,i);
                assertEquals(4000000000L+i,quote.price());
                trial.run(stack.account,"127.0.0.1",quote,"Birds fly.",()->true);
            }
            assertTrue(service.switchAccess(OfficialService.Access.TRIAL,20261229,0,1,stack.account,"42"));
            var routes=new OfficialService.Routes(1,0,2,2,2);
            assertTrue(service.route(routes,20261229,1,stack.account,"42"));
            assertFalse(service.route(routes,20261229,1,stack.account,"42"));
            status("AVAILABLE",9997);
            var platform=stack.token;
            stack.token=stack.issue();
            var legacy=stack.app.getBean(dev.codetui.syntax.security.DeviceSessionService.class).require(stack.token,"learning");
            stack.db.update("update devices set supplier_scope='[]' where id=?",legacy.deviceId());
            assertEquals("CONSENT_REQUIRED",status("PAUSED",9997));
            assertEquals("SCOPE",stack.app.getBean(dev.codetui.syntax.quota.Ledger.class)
                    .summary(UUID.randomUUID(),null,true,true,0,0,0).quota().limitReason());
            var denied=stack.post(core());
            assertEquals(403,denied.statusCode());
            assertEquals("CONSENT_REQUIRED",JSON.readTree(denied.body()).get("code").asString());
            stack.db.update("update devices set revoked=true where id=?",legacy.deviceId());
            assertEquals("ACCESS_REVOKED",JSON.readTree(stack.post(core()).body()).get("code").asString());
            assertEquals(0,stack.db.queryForObject("select count(*) from quota_request where client='CHROME'",Integer.class));
            assertEquals(1,first.keys.size());
            stack.token=platform;
            var entered=new java.util.concurrent.CountDownLatch(1);
            var release=new java.util.concurrent.CountDownLatch(1);
            first.hook=()->{
                entered.countDown();
                try { release.await(8,java.util.concurrent.TimeUnit.SECONDS); }
                catch(InterruptedException e) { throw new AssertionError(e); }
            };
            try(var pool=java.util.concurrent.Executors.newVirtualThreadPerTaskExecutor()) {
                var request=pool.submit(()->stack.post(core()));
                assertTrue(entered.await(5,java.util.concurrent.TimeUnit.SECONDS));
                var queued=stack.http.send(stack.request("core",stack.body(core()),UUID.randomUUID(),false),
                        java.net.http.HttpResponse.BodyHandlers.ofInputStream());
                assertEquals(200,queued.statusCode());
                assertEquals(' ',queued.body().read());
                assertEquals(1,stack.db.queryForObject("select count(*) from quota_request where client='CHROME'",Integer.class));
                assertEquals(2,first.keys.size());
                assertTrue(service.route(new OfficialService.Routes(2,0,1,1,1),20261229,2,stack.account,"42"));
                String other;
                try(var input=queued.body()) { other=new String(input.readAllBytes(),UTF_8); }
                assertTrue(JSON.readTree(other).has("text"),other);
                release.countDown();
                var old=request.get();
                assertEquals(200,old.statusCode());
                assertEquals(409,stack.post(repair(old.body())).statusCode());
                assertEquals(200,stack.post(repair(other)).statusCode());
            }
            assertEquals(960,stack.db.queryForObject("select charged from quota_attempt a join quota_request r on r.id=a.request_id where r.client='CHROME' and model_version=1 and r.scope_epoch=2",Long.class));
            assertTrue(service.route(routes,20261229,3,stack.account,"42"));
            body.put("id",3).put("version",2).put("apiKey","replacement-secret").put("inputPrice","10");
            profiles.change(JSON.writeValueAsBytes(body),"github:42");
            for(String action:List.of("disable","delete")) assertThrows(org.springframework.web.server.ResponseStatusException.class,
                    ()->profiles.change(JSON.writeValueAsBytes(Map.of("action",action,"id",3,"version",3)),"github:42"));
            stack.app.close();
            stack.start(null,settings);
            var analysis=new Job.Analysis(3,"a",List.of(new Job.Component(0,0,"PREDICATE","走")),"official");
            var correction=new Job.Correction(stack.a,analysis,"check");
            var range=new Job.Range(0,0);
            for(var entry:Map.of("chat",new Job.Chat(stack.a,analysis,null,List.of(),"why?"),"correction",correction,
                    "detail",new Job.Detail(stack.a,analysis,range),"sentence-details",new Job.SentenceDetails(stack.a,analysis,List.of(range))).entrySet()) {
                var data=stack.body(entry.getValue());
                if(entry.getKey().contains("detail")) data=data.replace("21","10");
                var res=stack.send(stack.request(entry.getKey(),data,UUID.randomUUID(),false));
                assertEquals(200,res.statusCode(),entry.getKey()+res.body());
                if(entry.getKey().equals("correction")) {
                    var result=JSON.readTree(res.body());
                    var id=UUID.fromString(result.get("requestId").asString());
                    assertEquals(200,stack.post(new Job.CorrectionRepair(id,id,correction,result.get("text").asString(),List.of(new Job.Issue("components[0]","bad")))).statusCode());
                }
            }
            assertEquals(Collections.nCopies(2,"Bearer test-secret-key-one"),first.keys);
            assertEquals(Collections.nCopies(8,"Bearer test-secret-key-two"),second.keys);
            assertTrue(second.bodies.stream().allMatch(w->JSON.readTree(w).get("model").asString().equals("two")));
            assertEquals(8,stack.db.queryForObject("select count(*) from quota_attempt a join quota_request r on a.request_id=r.id where r.model_version=2 and r.price_version=4000000002 and a.cached_tokens=200 and charged=1260",Integer.class));
            second.omitUsage();
            var chat=new Job.Chat(stack.a,analysis,null,List.of(),"why?");
            assertEquals(503,stack.send(stack.request("chat",stack.body(chat),UUID.randomUUID(),false)).statusCode());
            var unresolved=stack.db.queryForObject("select id from quota_attempt where reconciled_at is null and charged=micros and charged>0",UUID.class);
            var live=stack.app.getBean(OfficialService.class);
            assertFalse(live.route(new OfficialService.Routes(3,0,0,0,0),20261229,4,stack.account,"42"));
            assertTrue(live.route(new OfficialService.Routes(1,0,0,0,0),20261229,4,stack.account,"42"));
            stack.app.getBean(ManagedProfiles.class).change(JSON.writeValueAsBytes(Map.of("action","delete","id",3,"version",3)),"github:42");
            stack.app.getBean(dev.codetui.syntax.quota.Settlement.class).verifyUsage(unresolved,new dev.codetui.syntax.quota.Settlement.Usage(500,20,0,200));
            assertEquals(1260,stack.db.queryForObject("select charged from quota_attempt where id=?",Long.class,unresolved));
            assertEquals(platform,stack.token);
            first.mode="echo-header";
            var blocked=stack.post(core());
            assertEquals(3,first.keys.size());
            assertTrue(blocked.statusCode()>=500);
            assertFalse(blocked.body().contains("tenant-secret"));
            assertThrows(org.springframework.dao.DataAccessException.class,()->stack.db.update(
                    "update quota_request set model_version=1,price_version=4000000001 where id=(select request_id from quota_attempt where id=?)",unresolved));
        }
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
            assertTrue(service.save(version,1000000,1000,500,"2,2,2,1,1,1",stack.account,"42"));
            status("AVAILABLE",997);
            stack.db.update("update quota_active set paused=true");
            assertFalse(service.save(0,1000000,1000,500,"3,3,3,1,1,1",stack.account,"42"));
            status("PAUSED",997);
            assertEquals(503,stack.post(core()).statusCode());
            stack.db.update("update quota_active set paused=false");
            var limited=stack.http.send(stack.request("core",stack.body(core()),UUID.randomUUID(),true),
                    java.net.http.HttpResponse.BodyHandlers.ofInputStream());
            try(var reader=new java.io.BufferedReader(new java.io.InputStreamReader(limited.body(),UTF_8))) {
                assertEquals(": alive",reader.readLine());
                stack.db.update("update quota_active set paused=true");
                var frames=reader.lines().filter(l->!l.isBlank() && !l.startsWith(":")).toList();
                assertEquals(1,frames.size());
                assertTrue(frames.getFirst().startsWith("data: "));
                var event=JSON.readTree(frames.getFirst().substring(6));
                UUID.fromString(event.get("requestId").asString());
                assertEquals(0,event.get("seq").asInt());
                assertEquals("error",event.get("type").asString());
                assertEquals("QUOTA_PAUSED",event.get("data").get("code").asString());
                assertFalse(event.get("data").get("dispatched").asBoolean());
            } finally { stack.db.update("update quota_active set paused=false"); }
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
