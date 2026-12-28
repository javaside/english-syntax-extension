package dev.codetui.syntax.security;

import dev.codetui.syntax.Server;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import org.junit.jupiter.api.Test;
import org.springframework.boot.SpringApplication;
import org.springframework.context.ConfigurableApplicationContext;
import org.springframework.dao.DuplicateKeyException;
import org.springframework.jdbc.core.JdbcTemplate;
import org.testcontainers.postgresql.PostgreSQLContainer;

import static org.junit.jupiter.api.Assertions.*;

class BootstrapTest {
    private final HttpClient client = HttpClient.newHttpClient();
    private URI base;

    @Test
    void anonymousCannotDispatch() throws Exception {
        try (var db = new PostgreSQLContainer("postgres:17-alpine")) {
            db.start();
            try (var app = start(db)) {
                base = URI.create("http://127.0.0.1:" + app.getEnvironment().getRequiredProperty("local.server.port"));
                assertEquals(401, post("/api/v1/ai/core").statusCode());
                assertEquals(200, get("/health/live").statusCode());
                assertEquals("", get("/health/live").body());
                assertEquals(401, get("/api/other").statusCode());
                assertEquals(401, post("/health/live").statusCode());
                assertEquals(401, get("/login").statusCode());
                assertEquals(401, get("/logout").statusCode());
                assertEquals(401, post("/logout").statusCode());
            }
        }
    }

    @Test
    void restartPreservesIdentityAndRejectsDuplicateBinding() {
        try (var db = new PostgreSQLContainer("postgres:17-alpine")) {
            db.start();
            String bind = "insert into identities(account_id, provider, subject) values (?, 'test', 'one')";
            try (var app = start(db)) {
                var jdbc = app.getBean(JdbcTemplate.class);
                jdbc.update("insert into accounts(id) values (1), (2)");
                jdbc.update(bind, 1);
            }
            try (var app = start(db)) {
                var jdbc = app.getBean(JdbcTemplate.class);
                assertThrows(DuplicateKeyException.class, () -> jdbc.update(bind, 2));
                jdbc.update("insert into identities(account_id, provider, subject) values (2, 'other', 'one')");
            }
        }
    }

    @Test
    void conflictingSchemaPreventsStartup() throws Exception {
        try (var db = new PostgreSQLContainer("postgres:17-alpine")) {
            db.start();
            try (var connection = db.createConnection(""); var statement = connection.createStatement()) {
                statement.execute("create table accounts (unexpected text)");
            }
            var failure = assertThrows(org.springframework.beans.BeansException.class, () -> start(db));
            assertInstanceOf(org.flywaydb.core.api.FlywayException.class, failure.getMostSpecificCause());
        }
    }

    private ConfigurableApplicationContext start(PostgreSQLContainer db) {
        return SpringApplication.run(Server.class, "--server.port=0", "--server.address=127.0.0.1",
                "--spring.datasource.url=" + db.getJdbcUrl(), "--spring.datasource.username=" + db.getUsername(),
                "--spring.datasource.password=" + db.getPassword());
    }

    private HttpResponse<String> post(String path) throws Exception {
        return client.send(HttpRequest.newBuilder(base.resolve(path)).POST(HttpRequest.BodyPublishers.noBody()).build(),
                HttpResponse.BodyHandlers.ofString());
    }

    private HttpResponse<String> get(String path) throws Exception {
        return client.send(HttpRequest.newBuilder(base.resolve(path)).build(), HttpResponse.BodyHandlers.ofString());
    }
}
