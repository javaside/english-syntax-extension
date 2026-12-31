package dev.codetui.syntax.ai;

import com.sun.net.httpserver.HttpServer;
import java.net.*;
import java.util.*;
import java.util.concurrent.atomic.AtomicInteger;
import static org.junit.jupiter.api.Assertions.*;
import org.junit.jupiter.api.Test;
import static java.nio.charset.StandardCharsets.UTF_8;
import static dev.codetui.syntax.ai.ManagedProfiles.*;

class ManagedTest {
    @Test void upgradeAndRotate() throws Exception {
        try(var pg=new org.testcontainers.postgresql.PostgreSQLContainer("postgres:17-alpine")) {
            pg.start();
            var data=new org.springframework.jdbc.datasource.DriverManagerDataSource(pg.getJdbcUrl(),pg.getUsername(),pg.getPassword());
            var db=new org.springframework.jdbc.core.JdbcTemplate(data);
            org.flywaydb.core.Flyway.configure().dataSource(data).target("13").load().migrate();
            var env=new org.springframework.core.env.StandardEnvironment();
            env.getPropertySources().addFirst(new org.springframework.core.env.MapPropertySource("test",Map.of(
                    "models.master-key","ab".repeat(32),"quota.digest-key","cd".repeat(32))));
            var drafts=new ModelDrafts(new ModelMaster(env),db,Optional.empty());
            byte[] nonce=new byte[12];
            byte[] cipher=drafts.crypt(javax.crypto.Cipher.ENCRYPT_MODE,"syntax:model:v1:deepseek:deepseek-flash:20261229:1".getBytes(UTF_8),nonce,"old-secret-12345".getBytes(UTF_8));
            db.update("insert into model_draft(version,model,price_version,master_id,nonce,ciphertext,operator) values(1,'deepseek-flash',20261229,?,?,?,'test')",drafts.masterId(),nonce,cipher);
            org.flywaydb.core.Flyway.configure().dataSource(data).load().migrate();
            assertTrue(drafts.readable(1,20261229));
            var profiles=new ManagedProfiles(db,drafts,Optional.empty(),new org.springframework.transaction.support.TransactionTemplate(
                    new org.springframework.jdbc.datasource.DataSourceTransactionManager(data)));
            var edit=Job.JSON.readTree(Job.JSON.writeValueAsBytes(LEGACY)).deepCopy();
            var body=(tools.jackson.databind.node.ObjectNode)edit;
            body.put("action","save").put("id",1).put("version",1).put("inputPrice","3");
            for(String value:List.of("a","translation","x".repeat(15))) {
                body.putObject("headers").put("X-Tenant",value);
                assertThrows(IllegalArgumentException.class,()->profiles.change(Job.JSON.writeValueAsBytes(body),"test"));
                body.remove("headers");
                body.put("apiKey",value);
                assertThrows(IllegalArgumentException.class,()->profiles.change(Job.JSON.writeValueAsBytes(body),"test"));
                body.remove("apiKey");
            }
            body.putObject("headers").put("X-Tenant","tenant-secret-01").put("X-Project-Id","project-secret-1");
            profiles.change(Job.JSON.writeValueAsBytes(body),"test");
            try(var p=profiles.pinned(1,2)) {
                assertTrue(p.containsCredential("old-secret-12345"));
                assertTrue(p.containsCredential("project-secret-1"));
            }
            body.remove("headers");
            body.put("version",2).put("baseUrl","https://example.org/v1").put("apiKey","new-secret-12345");
            profiles.change(Job.JSON.writeValueAsBytes(body),"test");
            assertThrows(org.springframework.web.server.ResponseStatusException.class,()->profiles.pinned(1,2));
            try(var p=profiles.pinned(1,3)) {
                assertFalse(p.containsCredential("old-secret-12345 tenant-secret project-secret-1"));
                assertTrue(p.containsCredential("new-secret-12345"));
            }
            // A V14 short header must remain editable, never usable even when omitted on write.
            String saved=db.queryForObject("select settings from model_draft where version=3",String.class);
            byte[] aad=("syntax:model:v2:1:4:4000000004:ENABLED:"+saved).getBytes(UTF_8);
            byte[] iv=new byte[12];
            new java.security.SecureRandom().nextBytes(iv);
            var legacy=new Credentials("new-secret-12345",Map.of("X-Tenant","a"));
            byte[] sealed=drafts.crypt(javax.crypto.Cipher.ENCRYPT_MODE,aad,iv,Job.JSON.writeValueAsBytes(legacy));
            db.update("insert into model_draft(version,model,price_version,master_id,nonce,ciphertext,operator,profile_id,settings,state) values(4,?,4000000004,?,?,?,'test',1,?,'ENABLED')",LEGACY.model(),drafts.masterId(),iv,sealed,saved);
            assertThrows(org.springframework.web.server.ResponseStatusException.class,()->profiles.pinned(1,4));
            body.put("version",4);
            body.remove("apiKey");
            assertThrows(IllegalArgumentException.class,()->profiles.change(Job.JSON.writeValueAsBytes(body),"test"));
            body.putObject("headers");
            profiles.change(Job.JSON.writeValueAsBytes(body),"test");
            try(var p=profiles.pinned(1,5)) { assertTrue(p.containsCredential("new-secret-12345")); }
            assertEquals(2000000,profiles.price(1).inputRate());
            assertEquals(3000000,profiles.price(2).inputRate());
            assertEquals(0,db.queryForObject("select count(*) from model_draft where position('secret'::bytea in ciphertext)>0 or settings like '%secret%'",Integer.class));
        }
    }
    @Test void onlyAdministrativeEditsCarryOriginalEvidence() {
        try(var pg=new org.testcontainers.postgresql.PostgreSQLContainer("postgres:17-alpine")) {
            pg.start();
            var data=new org.springframework.jdbc.datasource.DriverManagerDataSource(pg.getJdbcUrl(),pg.getUsername(),pg.getPassword());
            var db=new org.springframework.jdbc.core.JdbcTemplate(data);
            org.flywaydb.core.Flyway.configure().dataSource(data).target("17").load().migrate();
            var env=new org.springframework.core.env.StandardEnvironment();
            env.getPropertySources().addFirst(new org.springframework.core.env.MapPropertySource("test",Map.of(
                    "models.master-key","ab".repeat(32),"quota.digest-key","cd".repeat(32))));
            var drafts=new ModelDrafts(new ModelMaster(env),db,Optional.empty());
            var profiles=new ManagedProfiles(db,drafts,Optional.empty(),new org.springframework.transaction.support.TransactionTemplate(
                    new org.springframework.jdbc.datasource.DataSourceTransactionManager(data)));
            assertNull(drafts.save(false,"deepseek",LEGACY.model(),"0","sk-1234567890123456","test").error());
            UUID request=UUID.randomUUID();
            db.update("insert into model_verified(model_version,price_version,request_id,component_count) values(1,20261229,?,2)",request);
            var original=db.queryForMap("select request_id,component_count,verified_at,price_version from model_verified");
            org.flywaydb.core.Flyway.configure().dataSource(data).load().migrate();
            var body=(tools.jackson.databind.node.ObjectNode)Job.JSON.readTree(Job.JSON.writeValueAsBytes(LEGACY));
            body.put("action","save").put("id",1).put("version",1).put("name","renamed").put("concurrency",5);
            assertTrue(((Profile)profiles.change(Job.JSON.writeValueAsBytes(body),"test")).verified());
            body.put("version",2).put("currency","USD").put("exchangeRate","7").put("inputPrice","4").put("cachePrice","1").put("outputPrice","6");
            var priced=(Profile)profiles.change(Job.JSON.writeValueAsBytes(body),"test");
            assertTrue(priced.verified());
            assertTrue(profiles.usable(3,true));
            assertEquals(priced.priceVersion(),profiles.published(3).priceVersion());
            assertEquals(new Price(4000000003L,28000000,7000000,42000000),profiles.price(3));
            assertEquals(2000000,profiles.price(2).inputRate());
            assertEquals(original,db.queryForMap("select request_id,component_count,verified_at,price_version from model_verified where model_version=1"));
            assertEquals(2,db.queryForObject("""
                    select count(*) from model_verified v join model_verified src on src.model_version=v.source_version
                    where src.request_id=? and v.request_id is null and v.component_count is null and v.verified_at=src.verified_at
                    """,Integer.class,request));
            assertThrows(org.springframework.dao.DataAccessException.class,()->db.update("delete from model_verified where model_version=2"));
            body.put("version",3).put("apiKey","sk-1234567890123456");
            var changes=List.of(body.deepCopy().put("model","different"),body.deepCopy().put("provider","custom"),
                    body.deepCopy().put("baseUrl","https://example.org"),body.deepCopy().put("apiKey","sk-6543210987654321"),
                    body.deepCopy().put("thinking","NONE"),body.deepCopy().put("stream",false),
                    body.deepCopy().put("timeoutMs",2000),body.deepCopy().put("maxOutput",512),body.deepCopy());
            changes.getLast().putObject("headers").put("X-Tenant","tenant-secret-01");
            for(var changed:changes) {
                // Roll back each branch so every edit starts from the same verified version.
                new org.springframework.transaction.support.TransactionTemplate(new org.springframework.jdbc.datasource.DataSourceTransactionManager(data))
                        .executeWithoutResult(status->{
                            var result=(Profile)profiles.change(Job.JSON.writeValueAsBytes(changed),"test");
                            assertFalse(result.verified());
                            assertFalse(profiles.usable(result.version(),true));
                            assertFalse(((Profile)profiles.change(Job.JSON.writeValueAsBytes(body.deepCopy().put("version",4)),"test")).verified());
                            status.setRollbackOnly();
                        });
            }
            assertEquals(3,drafts.nextVersion()-1);

            // Version 3 points straight to the original request, but its own retest failed.
            db.update("insert into quota_policy values(1,100,100,10,1,1,1,1,0,1)");
            db.update("""
                    insert into quota_request(id,account_id,idem_key,task,template_version,digest,policy_version,
                        reserved_day,created_at,micros,points,status,client,trial_model,trial_valid)
                    values(gen_random_uuid(),gen_random_uuid(),gen_random_uuid(),'CORE',1,'',1,
                        current_date,now(),1,1,'USED','ADMIN',3,false)
                    """);
            var renamed=(Profile)profiles.change(Job.JSON.writeValueAsBytes(body.put("name","after failure")),"test");
            assertFalse(renamed.verified());
            assertFalse(profiles.enabled(1,4).verified());
            assertTrue(profiles.usable(3,false));
            assertFalse(((Profile)profiles.change(Job.JSON.writeValueAsBytes(body.put("version",4).put("inputPrice","5")),"test")).verified());
            assertEquals(3,db.queryForObject("select count(*) from model_verified",Integer.class));
            // A legacy selection without an original trial request is not evidence either.
            db.update("insert into model_verified(model_version,price_version) values(5,4000000005)");
            assertFalse(((Profile)profiles.change(Job.JSON.writeValueAsBytes(body.put("version",5).put("inputPrice","6")),"test")).verified());
            assertEquals(1,db.queryForObject("select count(*) from quota_request",Integer.class));
        }
    }
    @Test void rejectMixedDnsAndSpecialRanges() throws Exception {
        var good=InetAddress.getByName("8.8.8.8");
        for(String ip:List.of("127.0.0.1","10.2.1.1","169.254.169.254","100.64.1.1","192.0.2.1","198.19.0.1","203.0.113.1","224.1.2.3","::1","::ffff:10.1.2.3","64:ff9b::1234","2001:db8::1","fc00::1"))
            assertThrows(UnknownHostException.class,()->PublicHttps.pin(new InetAddress[]{good,InetAddress.getByName(ip)}));
        assertEquals(good,PublicHttps.pin(new InetAddress[]{good}));
        for(String url:List.of("http://example.org","https://x:y@example.org","https://a.com:8080","https://example.org/?x","https://example.org/#x","https://example.org/%2e","https://127.1"))
            assertThrows(IllegalArgumentException.class,()->PublicHttps.base(url));
    }
    @Test void completeEventsBeforeHttpTrailer() throws Exception {
        var server=HttpServer.create(new InetSocketAddress("127.0.0.1",0),0);
        var release=new java.util.concurrent.CountDownLatch(1);
        server.createContext("/v1/chat/completions",x->{
            try(x) {
                x.getRequestBody().readAllBytes();
                x.getResponseHeaders().set("Content-Type","text/event-stream");
                x.sendResponseHeaders(200,0);
                var out=x.getResponseBody();
                out.write("""
                        data: {"choices":[{"delta":{"content":"ok"}}]}

                        data: {"choices":[{"delta":{},"finish_reason":"stop"}]}

                        data: {"choices":[],"usage":{"prompt_tokens":3485,"completion_tokens":861}}

                        data: [DONE]

                        """.getBytes(UTF_8));
                out.flush();
                try { release.await(8,java.util.concurrent.TimeUnit.SECONDS); }
                catch(InterruptedException e) { Thread.currentThread().interrupt(); }
            }
        });
        server.start();
        var net=new PublicHttps(uri->URI.create("http://127.0.0.1:"+server.getAddress().getPort()+uri.getPath()));
        var s=new Settings("test","test","abc","https://example.org/v1",3000,true,"DEFAULT",2048,2,"USD","7.1","1","0.5","2");
        try(var provider=new CompatibleProvider(s,s.price(4000000001L),new Credentials("fake-secret",Map.of()),net)) {
            var text=new StringBuilder();
            var result=provider.prepare(Job.Task.CORE,"hello".repeat(800)).attempt().invoke(false,text::append);
            assertEquals("ok",text.toString());
            assertNotNull(result.usage());
            assertEquals(dev.codetui.syntax.quota.Settlement.Kind.USED,result.kind(),result.reason().name());
        } finally { release.countDown(); server.stop(0); }
    }
    @Test void outputBudgetFollowsHostNotDisplayName() throws Exception {
        var server=HttpServer.create(new InetSocketAddress("127.0.0.1",0),0);
        var requests=new java.util.concurrent.LinkedBlockingQueue<tools.jackson.databind.JsonNode>();
        server.createContext("/v1/chat/completions",x->{
            try(x) {
                var body=Job.JSON.readTree(x.getRequestBody());
                requests.add(body);
                boolean stream=body.path("stream").asBoolean();
                String result=stream?"""
                        data: {"choices":[{"delta":{"role":"assistant","content":""},"finish_reason":null}],"usage":null}

                        data: {"choices":[{"delta":{"content":"ok"},"finish_reason":null}],"usage":null}

                        data: {"choices":[{"delta":{},"finish_reason":"stop"}],"usage":null}

                        data: {"choices":[],"usage":{"prompt_tokens":4,"completion_tokens":3,"total_tokens":7,"prompt_tokens_details":{"cached_tokens":2},"completion_tokens_details":{"reasoning_tokens":2}}}

                        data: [DONE]

                        """:"""
                        {"choices":[{"message":{"content":"ok"},"finish_reason":"stop"}],"usage":{"prompt_tokens":4,"completion_tokens":3,"prompt_tokens_details":{"cached_tokens":2}}}
                        """;
                x.getResponseHeaders().set("Content-Type",stream?"text/event-stream":"application/json");
                x.sendResponseHeaders(200,0);
                x.getResponseBody().write(result.getBytes(UTF_8));
            }
        });
        server.start();
        try {
            var net=new PublicHttps(uri->URI.create("http://127.0.0.1:"+server.getAddress().getPort()+uri.getPath()));
            for(boolean official:List.of(false,true)) {
                String base=official?"https://API.OpenAI.com/v1/":"https://api.openai.com.example.org/v1";
                String label=official?"custom":"OpenAI";
                var s=new Settings(label,label,"abc",base,10000,true,"DEFAULT",768,2,"USD","7.1","1","0.5","2");
                try(var provider=new CompatibleProvider(s,s.price(4000000001L),new Credentials("fake-secret",Map.of()),net)) {
                    var plan=provider.prepare(Job.Task.CHAT,"hello");
                    for(boolean fallback:List.of(false,true)) {
                        var text=new StringBuilder();
                        var outcome=plan.attempt().invoke(fallback,text::append);
                        assertEquals(dev.codetui.syntax.quota.Settlement.Kind.USED,outcome.kind());
                        assertEquals("ok",text.toString());
                        assertEquals(new dev.codetui.syntax.quota.Settlement.Usage(4,3,0,2),outcome.usage());
                        var wire=requests.remove();
                        assertEquals(!fallback,wire.path("stream").asBoolean());
                        if(!fallback) assertTrue(wire.at("/stream_options/include_usage").asBoolean());
                        assertEquals(768,wire.path(official?"max_completion_tokens":"max_tokens").asInt());
                        assertFalse(wire.has(official?"max_tokens":"max_completion_tokens"));
                    }
                }
            }
        } finally { server.stop(0); }
    }
    @Test void catalogAndCompletions() throws Exception {
        var server=HttpServer.create(new InetSocketAddress("127.0.0.1",0),0);
        var calls=new AtomicInteger();
        server.createContext("/v1/",x->{
            try(x) {
                int n=calls.incrementAndGet();
                assertEquals("Bearer fake-secret",x.getRequestHeaders().getFirst("Authorization"));
                assertEquals("tenant-secret",x.getRequestHeaders().getFirst("X-Tenant"));
                var body=new String(x.getRequestBody().readAllBytes(),UTF_8);
                String result="{\"data\":[{\"id\":\"abc\"},{\"id\":\"fake-secret\"},{\"id\":\"tenant-secret\"}]}";
                if(n<=2) {
                    assertEquals("GET",x.getRequestMethod());
                    assertEquals("/v1/models",x.getRequestURI().getPath());
                } else {
                    assertEquals("/v1/chat/completions",x.getRequestURI().getPath());
                    assertTrue(body.contains("\"model\":\"abc\""));
                    assertTrue(body.contains("\"stream\":"+(n==3)));
                    result="{\"choices\":[{\"message\":{\"content\":\"ok\"},\"finish_reason\":\"stop\"}],\"usage\":{\"prompt_tokens\":4,\"completion_tokens\":1,\"prompt_tokens_details\":{\"cached_tokens\":2}}}";
                    if(n==3) result="data: "+result.replace("message","delta")+"\n\ndata: [DONE]\n\n";
                }
                if(n==5) result="data: {\"choices\":[{\"delta\":{\"content\":\"fake-\"}}]}\n\ndata: "+result.replace("message","delta").replace("\"ok\"","\"secret\"")+"\n\ndata: [DONE]\n\n";
                x.getResponseHeaders().set("Content-Type",n==3 || n==5?"text/event-stream":"application/json");
                if(n==2) x.getResponseHeaders().set("Location","/v1/models");
                x.sendResponseHeaders(n==2?302:200,0);
                x.getResponseBody().write(result.getBytes(UTF_8));
            }
        });
        server.start();
        try {
            var auth=new Credentials("fake-secret",Map.of("X-Tenant","tenant-secret"));
            var net=new PublicHttps((uri)->URI.create("http://127.0.0.1:"+server.getAddress().getPort()+uri.getPath()));
            assertThrows(Exception.class,()->new PublicHttps().models("https://127.0.0.1",auth,1000));
            assertEquals(0,calls.get());
            String base="https://example.org/v1";
            assertEquals(List.of("abc"),net.models(base,auth,2000));
            assertThrows(java.io.IOException.class,()->net.models(base,auth,2000));
            assertEquals(2,calls.get());
            for(boolean stream:List.of(true,false,false)) {
                var s=new Settings("name","custom","abc",base,2000,stream,"DEFAULT",512,2,"USD","7.1","1","0.5","2");
                var p=s.price(4000000001L);
                assertEquals(22,p.micros(4,0,2)); // ceil(2*7.1 + 2*3.55)
                assertEquals(29,p.micros(4,0,0));
                try(var provider=new CompatibleProvider(s,p,auth,net)) {
                    var text=new StringBuilder();
                    var outcome=provider.prepare(Job.Task.CHAT,"hello").attempt().invoke(false,text::append);
                    if(calls.get()==5) {
                        assertTrue(text.isEmpty());
                        assertEquals(dev.codetui.syntax.quota.Settlement.Kind.PLATFORM_ERROR,outcome.kind());
                    } else assertEquals("ok",text.toString(),outcome.toString());
                    assertEquals(2,outcome.usage().cached());
                }
            }
        } finally { server.stop(0); }
    }
}
