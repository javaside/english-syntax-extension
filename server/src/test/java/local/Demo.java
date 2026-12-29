package local;

import com.sun.net.httpserver.HttpServer;
import dev.codetui.syntax.Server;
import dev.codetui.syntax.ai.Provider;
import org.springframework.boot.ApplicationRunner;
import org.springframework.boot.SpringApplication;
import org.springframework.context.annotation.Bean;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.mail.SimpleMailMessage;
import org.springframework.mail.javamail.JavaMailSenderImpl;
import java.io.IOException;
import java.net.InetSocketAddress;
import java.time.Instant;
import java.util.ArrayDeque;
import static java.nio.charset.StandardCharsets.UTF_8;

// Outside Server's component scan, including during ordinary integration tests.
public class Demo {
    public static void main(String[] args) {
        new SpringApplication(Server.class, Demo.class).run(
                "--spring.config.additional-location=classpath:/local/demo.properties");
    }

    @Bean Provider model() { return new DemoModel(); }

    @Bean ApplicationRunner budget(JdbcTemplate db) {
        return args -> {
            db.update("insert into quota_policy values (1,1000000000,10000,2000,1,1,1,131072,0,2) on conflict do nothing");
            db.update("insert into quota_active(version) values (1) on conflict do nothing");
        };
    }

    @Bean Inbox inbox() throws IOException { return new Inbox(); }

    static final class Inbox extends JavaMailSenderImpl implements AutoCloseable {
        record Letter(Instant expires, String body) {}
        private final ArrayDeque<Letter> messages = new ArrayDeque<>();
        private final HttpServer server = HttpServer.create(new InetSocketAddress(8081), 8);

        Inbox() throws IOException {
            server.createContext("/", exchange -> {
                try (exchange) {
                    var bytes = read().getBytes(UTF_8);
                    exchange.getResponseHeaders().set("Content-Type", "text/plain; charset=utf-8");
                    exchange.getResponseHeaders().set("Cache-Control", "no-store");
                    exchange.sendResponseHeaders(200, bytes.length);
                    exchange.getResponseBody().write(bytes);
                }
            });
            server.start();
        }
        @Override public synchronized void send(SimpleMailMessage message) {
            if (messages.size() == 32) messages.removeLast();
            messages.addFirst(new Letter(Instant.now().plusSeconds(300),message.getTo()[0]+"  "+message.getText()));
        }
        private synchronized String read() {
            var text = new StringBuilder("本地测试收件箱 · 刷新查看最近五分钟的验证码\n");
            messages.removeIf(m -> m.expires().isBefore(Instant.now()));
            messages.forEach(m -> text.append(m.body()).append('\n'));
            return text.toString();
        }
        public void close() { server.stop(0); }
    }
}
