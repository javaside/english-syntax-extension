package dev.codetui.syntax;

import java.util.Map;
import org.springframework.boot.SpringApplication;
import org.springframework.boot.autoconfigure.SpringBootApplication;
import org.springframework.boot.security.autoconfigure.UserDetailsServiceAutoConfiguration;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RestController;

@SpringBootApplication(exclude = UserDetailsServiceAutoConfiguration.class)
@RestController
public class Server {
    public static void main(String[] args) {
        var app = new SpringApplication(Server.class);
        app.setDefaultProperties(Map.of(
                "spring.mvc.log-request-details", false,
                "logging.level.org.springframework.web", "INFO"));
        app.run(args);
    }

    @GetMapping("/health/live")
    void live() {}
}
