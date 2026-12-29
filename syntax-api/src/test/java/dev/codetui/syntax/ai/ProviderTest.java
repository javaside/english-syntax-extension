package dev.codetui.syntax.ai;

import com.sun.net.httpserver.HttpServer;
import org.junit.jupiter.api.*;
import ch.qos.logback.core.read.ListAppender;
import ch.qos.logback.classic.spi.ILoggingEvent;
import ch.qos.logback.classic.Logger;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.node.ObjectNode;
import java.net.*;
import java.net.http.HttpResponse;
import java.nio.file.*;
import java.util.*;
import java.util.concurrent.*;
import static dev.codetui.syntax.ai.Job.JSON;
import static java.nio.charset.StandardCharsets.UTF_8;
import static org.junit.jupiter.api.Assertions.*;

@TestInstance(TestInstance.Lifecycle.PER_CLASS)
class ProviderTest {
    final ListAppender<ILoggingEvent> logs=new ListAppender<>();
    Logger root() { return (Logger)org.slf4j.LoggerFactory.getLogger("ROOT"); }
    @AfterEach void detach() { root().detachAppender(logs); logs.stop(); }
    final GatewayTest stack = new GatewayTest();
    final List<String> calls = new CopyOnWriteArrayList<>();
    final Queue<String> scripts = new ConcurrentLinkedQueue<>();
    final String usage = "\"usage\":{\"prompt_tokens\":4,\"completion_tokens\":3,\"completion_tokens_details\":{\"reasoning_tokens\":1}}";
    final String ok = "{\"choices\":[{\"message\":{\"content\":\"{}\"}}],"+usage+"}";
    final String reject = "{\"error\":{\"code\":\"unsupported_parameter\",\"param\":\"stream\"}}";
    HttpServer server;
    CompatibleProvider provider;
    final ExecutorService workers=Executors.newVirtualThreadPerTaskExecutor();
    JsonNode vectors;
    @BeforeAll void start() throws Exception {
        vectors=JSON.readTree(Files.readString(Path.of("../shared-fixtures/official-ai-v1.json"))).get("vectors");
        server=HttpServer.create(new InetSocketAddress("127.0.0.1",0),0);
        server.setExecutor(workers);
        server.createContext("/",x->{
            try(x) {
                calls.add(new String(x.getRequestBody().readAllBytes(),UTF_8));
                if(!"Bearer private-key".equals(x.getRequestHeaders().getFirst("Authorization")) || !Set.of("/v1/chat/completions","/chat/completions").contains(x.getRequestURI().toString())) {
                    x.sendResponseHeaders(401,-1); return;
                }
                String data=Objects.requireNonNullElse(scripts.poll(),ok);
                if(data.equals("balance")) { x.sendResponseHeaders(402,-1); return; }
                if(data.equals("redirect")) {
                    x.getResponseHeaders().set("Location","/leak"); x.sendResponseHeaders(307,-1); return;
                }
                boolean stream=data.startsWith("data:");
                x.getResponseHeaders().set("Content-Type",stream?"text/event-stream":"application/json");
                x.sendResponseHeaders(data.equals(reject)?400:200,0);
                for(String chunk:data.split("<pause>")) {
                    x.getResponseBody().write(chunk.getBytes(UTF_8)); x.getResponseBody().flush();
                    if(data.contains("<pause>")) try { Thread.sleep(180); } catch(InterruptedException ignored) { return; }
                }
            }
        });
        server.start();
        provider=new CompatibleProvider(server.getAddress().getPort(),"private-key",rules(2,45000));
        stack.start(provider);
        stack.db.update("insert into quota_policy values (2,100000000,10000000,1000000,1000000,1000000,1000000,5000,10,1)");
    }
    TaskRules rules(int version,int cost) {
        var limits=new EnumMap<Job.Task,TaskRules.Limit>(Job.Task.class);
        for(var task:Job.Task.values()) limits.put(task,new TaskRules.Limit(64000,2000,cost));
        return new TaskRules(version,68000,10,350,limits);
    }
    @AfterAll void stop() { server.stop(0); workers.close(); provider.close(); stack.stop(); }
    @Test void wireAndCostLimitsBeforeDispatch() throws Exception {
        var repair=request("correction-repair");
        for(int size:List.of(41000,65000)) {
            ((ObjectNode)repair.get("payload")).put("raw","x".repeat(size));
            assertEquals(413,post("repair",repair).statusCode());
        }
        assertTrue(calls.isEmpty());
        assertEquals(0,stack.db.queryForObject("select count(*) from quota_request where account_id=?",Integer.class,stack.account));
    }
    @BeforeEach void setup() {
        stack.setup(); calls.clear(); scripts.clear();
        stack.db.update("update quota_active set version=2");
    }
    JsonNode vector(String name) {
        for(var v:vectors) if(name.equals(v.get("name").asString())) return v;
        throw new AssertionError();
    }
    ObjectNode request(String name) { return (ObjectNode)vector(name).get("request").deepCopy(); }
    HttpResponse<String> post(String route,ObjectNode body) throws Exception {
        return stack.send(stack.request(route,body.toString(),UUID.randomUUID(),false));
    }
    int callsAfterCorrectionAndTwoRepairs() throws Exception {
        var root=post("correction",request("correction"));
        assertEquals(200,root.statusCode());
        var id=JSON.readTree(root.body()).get("requestId").asString();
        var repair=request("correction-repair");
        var p=(ObjectNode)repair.get("payload");
        p.put("previousRequestId",id).put("originalRequestId",id);
        var tampered=repair.deepCopy();
        ((ObjectNode)tampered.at("/payload/correction")).put("feedback","changed");
        assertEquals(409,post("repair",tampered).statusCode());
        assertEquals(200,post("repair",repair).statusCode());
        assertEquals(409,post("repair",repair).statusCode());
        return calls.size();
    }
    int callsForForeignUrl() throws Exception {
        int before=calls.size();
        var body=request("detail");
        ((ObjectNode)body.get("payload")).put("url","https://invalid.invalid");
        assertEquals(400,post("detail",body).statusCode());
        return calls.size()-before;
    }
    int exhaustedChatStatus() throws Exception {
        stack.db.update("insert into quota_bucket(day,kind,owner,used) values (?, 'CHAT', ?,1000000)",
                java.time.LocalDate.now(java.time.ZoneOffset.UTC),stack.account);
        return post("chat",request("chat")).statusCode();
    }
    @Test void failureEvidenceIsInternalOnly() throws Exception {
        scripts.add("balance");
        var req=stack.request("chat",request("chat").toString(),UUID.randomUUID(),false);
        var body=stack.send(req).body();
        assertTrue(body.contains("UPSTREAM_ERROR") && !body.contains("BALANCE"));
        assertEquals(200,stack.send(req).statusCode());
        assertEquals(1,calls.size());
        var attempts=stack.db.queryForList("select a.* from quota_attempt a join quota_request r on r.id=a.request_id where account_id=?",stack.account);
        assertEquals(1,attempts.size());
        assertEquals("BALANCE",attempts.getFirst().get("reason"));
        assertNull(attempts.getFirst().get("reconciled_at"));
    }
    @Test void truncatedAfterVerifiedUsageChargesOnlySite() throws Exception {
        scripts.add("data: {\"choices\":[{\"delta\":{\"content\":\"hello\"}}],"+usage+"}\n\n");
        var r=post("chat",request("chat"));
        assertTrue(r.body().contains("UPSTREAM_ERROR"));
        assertTrue(stack.db.queryForObject("select usage=0 and charged=7 from quota_request r join quota_attempt a on a.request_id=r.id where account_id=?",Boolean.class,stack.account));
    }
    @Test void boundedOperations() throws Exception {
        assertEquals(2,callsAfterCorrectionAndTwoRepairs());
        assertEquals(0,callsForForeignUrl());
        assertEquals(429,exhaustedChatStatus());
        assertEquals(2,calls.size());
        for(String task:List.of("detail","sentence-details")) {
            var r=post(task,request(task)); assertEquals("{}",JSON.readTree(r.body()).get("text").asString());
            var wire=JSON.readTree(calls.getLast());
            assertEquals(vector(task).get("expected"),wire.at("/messages/0/content"));
            assertEquals("user",wire.at("/messages/0/role").asString());
            assertEquals("none",wire.get("reasoning_effort").asString());
            assertEquals("local-fixture",wire.get("model").asString());
            assertEquals(2000,wire.get("max_tokens").asInt());
            assertEquals(calls.getLast().getBytes(UTF_8).length+5010,stack.db.queryForObject("select micros from quota_request where id=?",Long.class,UUID.fromString(JSON.readTree(r.body()).get("requestId").asString())));
        }
        assertEquals(28,stack.db.queryForObject("select sum(usage) from quota_request where account_id=?",Long.class,stack.account));
    }
    @Test void payloadBoundaries() throws Exception {
        var chat=request("chat");
        var context=(ObjectNode)chat.at("/payload/surroundings");
        var caps=Map.of("before",1200,"current",4000,"after",800);
        caps.forEach((k,n)->context.put(k,"x".repeat(n)));
        assertEquals(200,post("chat",chat).statusCode());
        assertEquals(7,stack.db.queryForObject("select used from quota_bucket where owner=? and kind='CHAT'",Long.class,stack.account));
        calls.clear();
        for(var e:caps.entrySet()) {
            context.put(e.getKey(),"x".repeat(e.getValue()+1));
            assertEquals(400,post("chat",chat).statusCode());
            context.put(e.getKey(),"x".repeat(e.getValue()));
        }
        ((ObjectNode)chat.at("/payload/history/0")).put("role","system");
        assertEquals(400,post("chat",chat).statusCode());
        var detail=request("detail");
        ((ObjectNode)detail.at("/payload/focus")).put("endToken",9999);
        assertEquals(400,post("detail",detail).statusCode());
        assertEquals(400,stack.send(stack.request("chat","[".repeat(20)+"]".repeat(20),UUID.randomUUID(),false)).statusCode());
        var c=request("correction");
        ((ObjectNode)c.get("payload")).put("feedback","x".repeat(2001));
        assertEquals(400,post("correction",c).statusCode());
        assertTrue(calls.isEmpty());
        ((ObjectNode)c.get("payload")).put("feedback","x".repeat(2000));
        assertEquals(200,post("correction",c).statusCode());
    }
    @Test void fallbackOnlyOnce() throws Exception {
        scripts.add(reject);
        scripts.add(ok.replace("\"choices\"","\"id\":\"private-provider-id\",\"choices\""));
        var response=post("detail",request("detail"));
        var attempts=stack.db.queryForList("""
                select a.* from quota_attempt a join quota_request r on r.id=a.request_id
                where account_id=? order by ordinal
                """,stack.account);
        assertEquals(2,attempts.size());
        assertEquals("STREAM_REJECTED",attempts.getFirst().get("reason"));
        assertNull(attempts.getFirst().get("reconciled_at"));
        assertNull(attempts.getFirst().get("input_tokens"));
        assertEquals("SUCCESS",attempts.getLast().get("reason"));
        assertEquals(4L,attempts.getLast().get("input_tokens"));
        assertEquals(2L,attempts.getLast().get("output_tokens"));
        assertEquals(1L,attempts.getLast().get("hidden_tokens"));
        assertFalse(attempts.toString().contains("private-"));
        assertEquals(2,calls.size());
        assertFalse(JSON.readTree(calls.getLast()).get("stream").asBoolean());
        assertEquals("{}",JSON.readTree(response.body()).get("text").asString());
        assertEquals(7,stack.db.queryForObject("select usage from quota_request where account_id=?",Long.class,stack.account));
        assertEquals(2,stack.db.queryForObject("select count(*) from quota_attempt a join quota_request r on r.id=a.request_id where account_id=?",Integer.class,stack.account));
        scripts.addAll(List.of(reject,reject));
        assertTrue(post("detail",request("detail")).body().contains("UPSTREAM_ERROR"));
        assertEquals(4,calls.size());
    }
    @Test void streamTimeoutAndRedaction() throws Exception {
        logs.start(); root().addAppender(logs);
        String frame="data: {\"choices\":[{\"delta\":{\"content\":\"汉\"}}]}\n\n";
        String end="data: {\"choices\":[],"+usage+"}\n\ndata: [DONE]\n\n";
        scripts.add((frame+"<pause>").repeat(3)+end);
        var result=stack.send(stack.request("detail",request("detail").toString(),UUID.randomUUID(),true));
        assertTrue(result.body().contains("\"type\":\"done\""),result.body());
        assertEquals(3,result.body().split("汉",-1).length-1);
        for(String bad:List.of(frame+"<pause>: x\n\n<pause>: y\n\n<pause>"+end,frame,"redirect","private-body",ok.replace("\"completion_tokens\":3","\"completion_tokens\":99999"))) {
            scripts.add(bad);
            var r=post("detail",request("detail"));
            assertTrue(r.body().contains("UPSTREAM_ERROR"),r.body());
            assertFalse(r.body().contains("private"));
        }
        assertEquals(6,calls.size());
        assertFalse(logs.list.isEmpty());
        for(var event:logs.list) assertFalse(event.getFormattedMessage().contains("private-"));
    }
    @Test void flashStreamFinalUsage() {
        try(var flash=CompatibleProvider.flash(server.getAddress().getPort(),"private-key")) {
            var plan=flash.prepare(Job.Task.CHAT,"question");
            String start="""
                    data: {"choices":[{"delta":{"role":"assistant","content":null},"finish_reason":null}],"usage":null}

                    data: {"choices":[{"delta":{"content":"Hello","reasoning_content":null},"finish_reason":null}],"usage":null}

                    """;
            String stop="data: {\"choices\":[{\"delta\":{\"content\":\"\"},\"finish_reason\":\"stop\"}]";
            String units="\"usage\":{\"prompt_tokens\":7,\"completion_tokens\":11,\"total_tokens\":18,\"prompt_cache_hit_tokens\":0,\"prompt_cache_miss_tokens\":7";
            String done="}\n\ndata: [DONE]\n\n";
            String sample=start+stop+","+units+"}"+done;
            String split=start+stop.replace("{\"content\":\"\"}","{}")+",\"usage\":null}\n\ndata: {\"choices\":[],"+units+"}"+done;
            for(String stream:List.of(sample,split,sample.replace(units,units+",\"completion_tokens_details\":{\"reasoning_tokens\":null}"))) {
                scripts.add(stream);
                var text=new StringBuilder();
                var result=plan.attempt().invoke(false,text::append);
                assertEquals(dev.codetui.syntax.quota.Settlement.Kind.USED,result.kind());
                assertEquals(new dev.codetui.syntax.quota.Settlement.Usage(7,11,0),result.usage());
                assertEquals("Hello",text.toString());
            }
            for(String stream:List.of(sample,split)) {
                scripts.add(stream.replace("stop","length"));
                var result=plan.attempt().invoke(false,t->{});
                assertEquals(dev.codetui.syntax.quota.Settlement.Kind.PLATFORM_ERROR,result.kind());
                assertEquals(new dev.codetui.syntax.quota.Settlement.Usage(7,11,0),result.usage());
            }
            for(String invalid:List.of(start+stop+done,sample.replace("\"stop\"","null"),sample.replace("18","19"),
                    sample.replace("11","999999").replace("18","1000006"),sample.replace("data: [DONE]",""))) {
                scripts.add(invalid);
                assertEquals(dev.codetui.syntax.quota.Settlement.Kind.PLATFORM_ERROR,plan.attempt().invoke(false,t->{}).kind());
            }
        }
    }
    @Test void flashRejectsIncompleteOrInconsistentEvidence() {
        try(var flash=CompatibleProvider.flash(server.getAddress().getPort(),"private-key")) {
            var plan=flash.prepare(Job.Task.CHAT,"question");
            String complete=ok.replace("\"message\"","\"finish_reason\":\"stop\",\"message\"").replace("\"prompt_tokens\":4","\"total_tokens\":7,\"prompt_tokens\":4");
            for(String invalid:List.of(ok,complete.replace("stop","length"),complete.replace("tokens\":7","tokens\":9"),
                    complete.replace("reasoning_tokens\":1","reasoning_tokens\":9"),complete.replace("\"{}\"","[]"))) {
                scripts.add(invalid);
                assertEquals(dev.codetui.syntax.quota.Settlement.Kind.PLATFORM_ERROR,plan.attempt().invoke(true,t->{}).kind());
            }
            scripts.add(complete);
            assertEquals(dev.codetui.syntax.quota.Settlement.Kind.USED,plan.attempt().invoke(true,t->{}).kind());
            var wire=JSON.readTree(calls.getLast());
            assertFalse(wire.has("response_format") || wire.has("stream_options") || wire.get("stream").asBoolean());
        }
    }
    @Test void missingOrWrongPolicy() throws Exception {
        assertThrows(IllegalArgumentException.class,()->new TaskRules(1,100,10,10,Map.of()));
        assertThrows(IllegalArgumentException.class,()->rules(1,0));
        stack.db.update("update quota_active set version=1");
        assertEquals(503,post("chat",request("chat")).statusCode());
        assertTrue(calls.isEmpty());
    }
}
