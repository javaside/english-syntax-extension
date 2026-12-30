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
            var drafts=new ModelDrafts(env,db,Optional.empty());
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
    @Test void rejectMixedDnsAndSpecialRanges() throws Exception {
        var good=InetAddress.getByName("8.8.8.8");
        for(String ip:List.of("127.0.0.1","10.2.1.1","169.254.169.254","100.64.1.1","192.0.2.1","198.19.0.1","203.0.113.1","224.1.2.3","::1","::ffff:10.1.2.3","64:ff9b::1234","2001:db8::1","fc00::1"))
            assertThrows(UnknownHostException.class,()->PublicHttps.pin(new InetAddress[]{good,InetAddress.getByName(ip)}));
        assertEquals(good,PublicHttps.pin(new InetAddress[]{good}));
        for(String url:List.of("http://example.org","https://x:y@example.org","https://a.com:8080","https://example.org/?x","https://example.org/#x","https://example.org/%2e","https://127.1"))
            assertThrows(IllegalArgumentException.class,()->PublicHttps.base(url));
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
