package dev.codetui.syntax.identity;

import dev.codetui.syntax.ai.ChromeModel;
import dev.codetui.syntax.ai.Job.Task;
import org.springframework.jdbc.core.JdbcTemplate;
import java.nio.file.*;
import java.util.List;
import static org.junit.jupiter.api.Assertions.*;

/** Opt-in only. Spring must successfully bind the pinned local build port before opening Chromium. */
public final class ChromeLearning {
    public static void main(String[] args) throws Exception {
        var stack = new LocalLoginTest();
        LocalLoginTest.privateDir = Files.createDirectory(Path.of("console"));
        try(var model = new ChromeModel()) {
            stack.transport=model.network();
            stack.browserCallback=true;
            stack.startDependencies();
            stack.app = stack.boot(true,"42",28765,null);
            stack.issue("0123456789abcdef01234567");
            var db = new JdbcTemplate(new org.springframework.jdbc.datasource.DriverManagerDataSource(
                    stack.db.getJdbcUrl(),stack.db.getUsername(),stack.db.getPassword()));
            assertEquals(0,db.queryForObject("select count(*) from model_draft",Integer.class));
            for(int subject : List.of(42,43)) {
                stack.subject = subject;
                var child = new ProcessBuilder("node",args[0],args[1],String.valueOf(subject))
                        .redirectError(ProcessBuilder.Redirect.INHERIT).start();
                try {
                    for(String line; (line=child.inputReader().readLine())!=null;) {
                        System.out.println(line);
                        if (subject==43 && line.equals("M0 stop")) {
                            stack.app.close();
                            child.getOutputStream().close();
                        }
                    }
                    assertEquals(0,child.waitFor());
                } finally { child.destroy(); }
                assertEquals(List.of(Task.CORE,Task.CORE,Task.DETAIL,Task.CHAT),model.calls);
                assertEquals(4,db.queryForObject("select count(*) from quota_request",Integer.class));
                assertEquals(1,db.queryForObject("select count(*) from quota_request where client='ADMIN' and trial_valid",Integer.class));
                assertEquals(4,db.queryForObject("select count(*) from quota_attempt where charged=1800",Integer.class));
                assertEquals(0,db.queryForObject("select count(*) from quota_request where account_id<>(select trial_account from quota_active)",Integer.class));
                System.out.println("M0 subject="+subject+" total dispatches="+model.calls+" charged=4x1800 other=0");
            }
        } finally { stack.stop(); }
    }
}
