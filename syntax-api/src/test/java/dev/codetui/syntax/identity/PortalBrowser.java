package dev.codetui.syntax.identity;

import java.net.*;
import java.nio.file.*;
import java.util.Map;
import static org.junit.jupiter.api.Assertions.assertEquals;

/** Opt-in; fixture control is private stdin/stdout, not an HTTP endpoint. */
public final class PortalBrowser {
    public static void main(String[] args) throws Exception {
        var stack = new LocalLoginTest();
        var first=args.length==2 && args[1].equals("first-save") ?
                new FirstSaveFixture(stack,Files.createTempDirectory(Path.of(""),"first-save-").toRealPath()) : null;
        if(first==null) LocalLoginTest.privateDir = Files.createDirectory(Path.of("console"));
        try(var upstream=new dev.codetui.syntax.ai.TrialFixture();var second=new dev.codetui.syntax.ai.TrialFixture()) {
            stack.transport=upstream.network(second);
            stack.browserCallback=true;
            stack.startDependencies();
            stack.subject = 43;
            boolean restarted=false;
            if(first!=null) { stack.subject=42; first.boot(0); }
            else stack.app = stack.boot(true,"42",0,null,Map.of("official.enabled","false",
                    "models.master-key","ac".repeat(32),"official.api-key","","quota.limits",""));
            var child = new ProcessBuilder("node",args[0],stack.base.toString()).redirectError(ProcessBuilder.Redirect.INHERIT).start();
            try {
                var reader = child.inputReader();
                for (String line; (line=reader.readLine())!=null;) {
                    switch (line) {
                        case "bound" -> assertEquals(true,stack.base.getPort()>0 && stack.base.getPort()!=18765);
                        case "admin" -> stack.subject=42;
                        case "restart" -> {
                            if(first==null || restarted) throw new AssertionError();
                            var sql=stack.app.getBean(org.springframework.jdbc.core.JdbcTemplate.class);
                            assertEquals(1,sql.queryForObject("select count(*) from local_key_bootstrap",Integer.class));
                            assertEquals(1,sql.queryForObject("select count(*) from model_draft",Integer.class));
                            assertEquals(0,sql.queryForObject("select count(*) from quota_attempt",Integer.class));
                            assertEquals(0,upstream.calls()+second.calls());
                            int port=stack.base.getPort();
                            stack.app.close();
                            first.boot(port);
                            restarted=true;
                        }
                        case "chrome" -> {
                            upstream.omitUsage();
                            var body="""
                                    {"contract":1,"templateVersion":21,"payload":{"sentences":[{"sentenceId":"s","text":"Go",
                                    "tokens":[{"id":0,"text":"Go","start":0,"end":2,"leadingWhitespace":"","punctuation":false}]}]}}
                                    """;
                            var request=java.net.http.HttpRequest.newBuilder(stack.base.resolve("/api/v1/ai/core"))
                                    .header("Authorization","Bearer "+stack.chromeToken("42"))
                                    .header("Content-Type","application/json").header("Accept","text/event-stream")
                                    .header("Idempotency-Key",java.util.UUID.randomUUID().toString())
                                    .POST(java.net.http.HttpRequest.BodyPublishers.ofString(body)).build();
                            try(var http=java.net.http.HttpClient.newHttpClient()) {
                                var reply=http.send(request,java.net.http.HttpResponse.BodyHandlers.ofString());
                                assertEquals(true,reply.body().contains("UPSTREAM_ERROR"));
                            }
                        }
                        case "edit" -> stack.now=stack.now.plusSeconds(301);
                        case "idle" -> stack.now=stack.now.plusSeconds(1500);
                        case "expire" -> stack.now=stack.now.plusSeconds(1800);
                        default -> throw new AssertionError("Unexpected browser command");
                    }
                    child.getOutputStream().write(10);
                    child.getOutputStream().flush();
                }
                assertEquals(0,child.waitFor());
                if(first!=null) {
                    assertEquals(true,restarted && upstream.firstPassed());
                    assertEquals(0,second.calls());
                } else {
                    assertEquals(true,upstream.browserPassed());
                    assertEquals(true,second.secondPassed());
                }
            } finally { child.destroyForcibly(); }
        } finally { stack.stop(); }
    }
}
