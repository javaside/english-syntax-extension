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
            // 43's offline check closed Spring. Reuse only this run's disposable DB and Redis.
            assertEquals(1,db.update("update quota_active set trial_account=null,trial_github=null,scope_epoch=scope_epoch+1 where not paused and trial_github='42'"));
            stack.app = stack.boot(true,"42",28765,null);
            queue(args,stack,model,db);
        } finally { stack.stop(); }
    }

    private static void queue(String[] args, LocalLoginTest stack, ChromeModel model, JdbcTemplate db) throws Exception {
        var gateway = stack.app.getBean(dev.codetui.syntax.ai.Gateway.class);
        var steps = List.of("LOGIN_42","LOGIN_43","ARM","HELD_42","WAITING_43","CANCELLED_43","REQUEUED_43","RELEASE","SETTLED").iterator();
        var child = new ProcessBuilder("node",args[0],args[1],"queue")
                .redirectError(ProcessBuilder.Redirect.INHERIT).start();
        try {
            var out = child.outputWriter();
            for(String line; (line=child.inputReader().readLine())!=null;) {
                System.out.println(line);
                if (!line.startsWith("M0Q ")) continue;
                String step = line.substring(4);
                assertEquals(steps.next(),step);
                switch(step) {
                    case "LOGIN_42" -> stack.subject=42;
                    case "LOGIN_43" -> stack.subject=43;
                    case "ARM" -> model.holdNext();
                    case "SETTLED" -> {
                        assertEquals(0,model.waiting(gateway));
                        assertEquals(List.of(Task.CORE,Task.CORE),model.calls.subList(4,model.calls.size()));
                        assertEquals(6,db.queryForObject("select count(*) from quota_attempt",Integer.class));
                        assertEquals(List.of("42","43"),db.queryForList("""
                            select i.subject from quota_attempt a join quota_request r on r.id=a.request_id
                            join accounts u on u.public_id=r.account_id join identities i on i.account_id=u.id
                            where r.scope_epoch=(select scope_epoch from quota_active) and r.client='CHROME'
                              and a.charged=1800 order by i.subject
                            """,String.class));
                        System.out.println("M0Q drained; CORE x2, charged 42=1800 43=1800");
                    }
                    default -> {
                        int expected = switch(step) {
                            case "HELD_42","CANCELLED_43" -> 0;
                            default -> 1;
                        };
                        long deadline=System.nanoTime()+10_000_000_000L;
                        while ((!model.holding() || model.waiting(gateway)!=expected) && System.nanoTime()<deadline)
                            Thread.sleep(20);
                        assertTrue(model.holding(),step);
                        assertEquals(expected,model.waiting(gateway),step);
                        assertEquals(5,model.calls.size());
                        assertEquals(5,db.queryForObject("select count(*) from quota_attempt",Integer.class));
                        System.out.println("M0Q held=42 waiting="+expected+" upstream=1");
                        if (step.equals("RELEASE")) model.release();
                    }
                }
                out.write("OK "+step+"\n");
                out.flush();
            }
            assertEquals(0,child.waitFor());
            assertFalse(steps.hasNext());
        } finally {
            model.release();
            child.destroy();
        }
    }
}
