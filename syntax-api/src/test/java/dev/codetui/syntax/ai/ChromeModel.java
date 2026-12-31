package dev.codetui.syntax.ai;

import com.sun.net.httpserver.HttpServer;
import java.net.InetSocketAddress;
import java.util.concurrent.CopyOnWriteArrayList;
import static java.nio.charset.StandardCharsets.UTF_8;
import static dev.codetui.syntax.ai.Job.*;

/** Only replace the Flash upstream, not its cost bounds, wire codec or service policy. */
public final class ChromeModel implements AutoCloseable, ModelDrafts.Transport {
    public final CopyOnWriteArrayList<Task> calls = new CopyOnWriteArrayList<>();
    private final HttpServer http;
    private final java.util.concurrent.CountDownLatch release = new java.util.concurrent.CountDownLatch(1);
    private final java.util.concurrent.CountDownLatch held = new java.util.concurrent.CountDownLatch(1);
    private final java.util.concurrent.atomic.AtomicBoolean armed = new java.util.concurrent.atomic.AtomicBoolean();

    public void holdNext() { armed.set(true); }
    public void release() { release.countDown(); }
    public boolean holding() { return held.getCount()==0 && release.getCount()==1; }

    // Read under the queue's own monitor: next() alone misses deferred tickets.
    public int waiting(Gateway gateway) {
        var queue = (LearningQueue) org.springframework.test.util.ReflectionTestUtils.getField(gateway,"queue");
        synchronized(queue) {
            return (int) org.springframework.test.util.ReflectionTestUtils.getField(queue,"size");
        }
    }
    public CompatibleProvider create(String key) {
        if (!"sk-fixture-only-0123456789".equals(key)) throw new AssertionError("Unexpected fixture");
        return CompatibleProvider.flash(http.getAddress().getPort(),key);
    }

    public Object network() {
        return new PublicHttps(uri->{
            if(!"api.deepseek.com".equals(uri.getHost())) throw new AssertionError("Unexpected destination");
            return java.net.URI.create("http://127.0.0.1:"+http.getAddress().getPort()+uri.getPath());
        });
    }
    public ChromeModel() throws Exception {
        http = HttpServer.create(new InetSocketAddress("127.0.0.1",0),0);

        http.createContext("/chat/completions", x -> {
            try(x) {
                var wire = JSON.readTree(x.getRequestBody());
                if (!"Bearer sk-fixture-only-0123456789".equals(x.getRequestHeaders().getFirst("Authorization"))
                        || !"POST".equals(x.getRequestMethod()) || !"/chat/completions".equals(x.getRequestURI().toString())
                        || !"deepseek-flash".equals(wire.path("model").asString(""))
                        || !JSON.createObjectNode().put("type","disabled").equals(wire.path("thinking"))
                        || wire.has("reasoning_effort") || !wire.path("stream").isBoolean() || !wire.path("stream").asBoolean()) {
                    x.sendResponseHeaders(400,-1); return;
                }
                String prompt = wire.at("/messages/0/content").asString();
                Task task = prompt.contains("Numbered sentence requests:") ? Task.CORE :
                        prompt.contains("为什么用 fixed") ? Task.CHAT : Task.DETAIL;
                calls.add(task);
                if (armed.compareAndSet(true,false)) {
                    held.countDown();
                    try {
                        if (!release.await(30,java.util.concurrent.TimeUnit.SECONDS)) {
                            x.sendResponseHeaders(504,-1); return;
                        }
                    } catch (InterruptedException e) { Thread.currentThread().interrupt(); return; }
                }
                // Quick activation uses the fixed verification sentence, never the reader's page.
                if (!(task == Task.CORE && prompt.contains("Birds fly."))
                        && !prompt.contains("The young engineer fixed the broken printer this morning.")) {
                    x.sendResponseHeaders(400,-1); return;
                }
                var answer = new StringBuilder();
                new local.DemoModel().prepare(task,prompt).attempt().invoke(false,answer::append);
                String reply = """
                        data: {"choices":[{"index":0,"delta":{"content":%s},"finish_reason":"stop"}]}

                        data: {"choices":[],"usage":{"prompt_tokens":500,"completion_tokens":100,"total_tokens":600}}

                        data: [DONE]

                        """.formatted(JSON.writeValueAsString(answer.toString()));
                x.getResponseHeaders().set("Content-Type","text/event-stream");
                x.sendResponseHeaders(200,0);
                x.getResponseBody().write(reply.getBytes(UTF_8));
            }
        });
        http.start();
    }
    public void close() { http.stop(0); }
}
