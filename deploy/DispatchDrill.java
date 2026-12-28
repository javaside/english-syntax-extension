package dev.codetui.syntax.ai;

import com.sun.net.httpserver.HttpServer;
import dev.codetui.syntax.Server;
import org.springframework.boot.SpringApplication;
import org.springframework.jdbc.core.JdbcTemplate;
import java.net.*;
import java.net.http.*;
import java.util.*;
import java.util.concurrent.atomic.AtomicInteger;
import static java.nio.charset.StandardCharsets.UTF_8;

/** Compiled only by check.sh; never packaged in the server. */
public final class DispatchDrill {
    public static void main(String[] args) throws Exception {
        var calls = new AtomicInteger();
        var fake = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        fake.createContext("/", exchange -> {
            calls.incrementAndGet();
            try (exchange) {
                String body = new String(exchange.getRequestBody().readAllBytes(), UTF_8);
                if (!exchange.getRequestMethod().equals("POST") || !body.contains("DrillCanary") ||
                        !exchange.getRequestURI().toString().equals("/v1/chat/completions")) {
                    exchange.sendResponseHeaders(400, -1);
                    return;
                }
                byte[] reply = """
                        {"choices":[{"message":{"content":"{}"}}],"usage":{"prompt_tokens":4,
                        "completion_tokens":3,"completion_tokens_details":{"reasoning_tokens":1}}}
                        """.getBytes(UTF_8);
                exchange.getResponseHeaders().set("Content-Type", "application/json");
                exchange.sendResponseHeaders(200, reply.length);
                exchange.getResponseBody().write(reply);
            }
        });
        fake.start();
        var limits = new EnumMap<Job.Task, TaskRules.Limit>(Job.Task.class);
        for (var task : Job.Task.values()) limits.put(task, new TaskRules.Limit(64000, 2000, 100000));
        var rules = new TaskRules(1, 68000, 10, 5000, limits);
        var spring = new SpringApplication(Server.class);
        try (var provider = new CompatibleProvider(fake.getAddress().getPort(), "fixture", rules);
             var client = HttpClient.newBuilder().proxy(HttpClient.Builder.NO_PROXY).build()) {
            spring.addInitializers(ctx -> ctx.getBeanFactory().registerSingleton("fixture", provider));
            try (var app = spring.run("--server.address=127.0.0.1", "--server.port=0",
                    "--quota.limits=10,10,10,2,2,2", "--quota.digest-key=" + Base64.getEncoder().encodeToString(new byte[32]))) {
                var db = app.getBean(JdbcTemplate.class);
                String port = app.getEnvironment().getRequiredProperty("local.server.port");
                var core = HttpRequest.newBuilder(URI.create("http://127.0.0.1:" + port + "/api/v1/ai/core"))
                        .timeout(java.time.Duration.ofSeconds(15)).header("Authorization", "Bearer DrillCanary")
                        .header("Content-Type", "application/json").header("Accept", "application/json")
                        .POST(HttpRequest.BodyPublishers.ofString("""
                                {"contract":1,"templateVersion":21,"payload":{"sentences":[{"sentenceId":"a",
                                "text":"DrillCanary","tokens":[{"id":0,"text":"DrillCanary","start":0,"end":11,
                                "leadingWhitespace":"","punctuation":false}]}]}}
                                """));
                var denied = send(client, core);
                int before = calls.get();
                if (denied.statusCode() != 503 || !denied.body().contains("QUOTA_PAUSED") ||
                        db.queryForObject("select count(*) from quota_request", Integer.class) != 0)
                    throw new AssertionError("missing policy: " + denied.statusCode());
                db.update("insert into quota_policy values (1,100000000,10000000,100,1000000,1000000,1000000,5000,10,1)");
                db.update("insert into quota_active(version) values (1)");
                var allowed = send(client, core);
                if (allowed.statusCode() != 200 || !"{}".equals(Job.JSON.readTree(allowed.body()).path("text").asString()))
                    throw new AssertionError("positive control: " + allowed.statusCode());
                System.out.println("dispatches=" + before + ":" + (calls.get() - before));
            }
        } finally {
            fake.stop(0);
        }
    }

    private static HttpResponse<String> send(HttpClient client, HttpRequest.Builder core) throws Exception {
        return client.send(core.setHeader("Idempotency-Key", UUID.randomUUID().toString()).build(),
                HttpResponse.BodyHandlers.ofString());
    }
}
