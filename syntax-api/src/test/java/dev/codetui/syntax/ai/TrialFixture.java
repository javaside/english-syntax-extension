package dev.codetui.syntax.ai;

import com.sun.net.httpserver.HttpServer;
import java.net.*;
import java.util.*;
import java.util.concurrent.CopyOnWriteArrayList;
import static java.nio.charset.StandardCharsets.UTF_8;

public final class TrialFixture implements AutoCloseable, ModelDrafts.Transport {
    final HttpServer server;
    final List<String> keys=new CopyOnWriteArrayList<>(), bodies=new CopyOnWriteArrayList<>();
    volatile String mode="ok";
    volatile Runnable hook=()->{};
    public TrialFixture() throws Exception {
        server=HttpServer.create(new InetSocketAddress("127.0.0.1",0),0);
        server.createContext("/chat/completions",x->{
            try(x) {
                keys.add(x.getRequestHeaders().getFirst("Authorization"));
                var body=new String(x.getRequestBody().readAllBytes(),UTF_8);
                bodies.add(body);
                hook.run();
                if(mode.equals("cut")) {
                    x.getResponseHeaders().set("Content-Type","text/event-stream");
                    x.sendResponseHeaders(200,0);
                    x.getResponseBody().write("data: {".getBytes(UTF_8)); return;
                }
                boolean reject=mode.equals("fallback") && Job.JSON.readTree(body).path("stream").asBoolean();
                String content="""
                        {"sentences":[{"sentenceId":"s0","components":[{"startToken":0,"endToken":0,"role":"SUBJECT","translation":"鸟类"},{"startToken":1,"endToken":1,"role":"PREDICATE","translation":"飞翔"}]}]}
                        """;
                if(mode.equals("bad")) content=content.replace("飞翔","fly");
                if(mode.equals("gap")) content=content.replace("\"endToken\":1","\"endToken\":9");
                String response=reject?"""
                        {"error":{"code":"unsupported_parameter","param":"stream"}}
                        """:"""
                        {"choices":[{"message":{"content":%s},"finish_reason":"stop"}],"usage":{"prompt_tokens":500,"completion_tokens":20,"total_tokens":520}}
                        """.formatted(Job.JSON.writeValueAsString(content));
                if(mode.equals("cached")) response=response.replace("\"total_tokens\":520","\"total_tokens\":520,\"prompt_tokens_details\":{\"cached_tokens\":200}");
                if(mode.equals("no-usage")) response=response.substring(0,response.indexOf(",\"usage\""))+"}";
                x.getResponseHeaders().set("Content-Type","application/json");
                x.sendResponseHeaders(reject?400:200,0);
                x.getResponseBody().write(response.getBytes(UTF_8));
            }
        });
        server.start();
    }
    public CompatibleProvider create(String key) { return CompatibleProvider.flash(server.getAddress().getPort(),key); }
    public void close() { server.stop(0); }
    public void omitUsage() { mode="no-usage"; }
    public boolean browserPassed() {
        return keys.equals(Collections.nCopies(2,"Bearer sk-browser-fixture-01234567891"))
                && bodies.getFirst().contains("Birds fly.") && !bodies.getLast().contains("Birds fly.");
    }
}
