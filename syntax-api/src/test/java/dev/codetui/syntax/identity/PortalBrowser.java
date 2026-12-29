package dev.codetui.syntax.identity;

import java.net.*;
import java.nio.file.*;
import java.util.Map;
import static org.junit.jupiter.api.Assertions.assertEquals;

/** Opt-in; fixture control is private stdin/stdout, not an HTTP endpoint. */
public final class PortalBrowser {
    public static void main(String[] args) throws Exception {
        try (var probe = new ServerSocket()) {
            probe.bind(new InetSocketAddress("127.0.0.1",18765));
        }
        var stack = new LocalLoginTest();
        LocalLoginTest.privateDir = Files.createDirectory(Path.of("console"));
        try(var upstream=new dev.codetui.syntax.ai.TrialFixture()) {
            stack.transport=upstream;
            stack.startDependencies();
            stack.subject = 43;
            stack.app = stack.boot(true,"42",18765,null,Map.of("official.enabled","false",
                    "models.master-key","ac".repeat(32),"official.api-key","","quota.limits",""));
            var child = new ProcessBuilder("node",args[0]).redirectError(ProcessBuilder.Redirect.INHERIT).start();
            try {
                var reader = child.inputReader();
                for (String line; (line=reader.readLine())!=null;) {
                    switch (line) {
                        case "bound" -> assertEquals(18765,stack.base.getPort());
                        case "admin" -> stack.subject=42;
                        case "issue" -> stack.issue("0123456789abcdef01234567");
                        case "expire" -> stack.now=stack.now.plusSeconds(300);
                        default -> throw new AssertionError("Unexpected browser command");
                    }
                    child.getOutputStream().write(10);
                    child.getOutputStream().flush();
                }
                assertEquals(0,child.waitFor());
                assertEquals(true,upstream.browserPassed());
            } finally { child.destroyForcibly(); }
        } finally { stack.stop(); }
    }
}
