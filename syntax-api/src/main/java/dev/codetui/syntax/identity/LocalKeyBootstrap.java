package dev.codetui.syntax.identity;

import com.zaxxer.hikari.HikariDataSource;
import java.io.IOException;
import java.nio.file.*;
import java.sql.*;
import java.util.*;
import java.util.concurrent.TimeUnit;
import java.util.function.BooleanSupplier;
import org.springframework.context.annotation.Profile;
import org.springframework.core.env.Environment;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;
import static java.nio.charset.StandardCharsets.US_ASCII;

/** Local upgrade only. No path, process argument or SQL is supplied by the browser. */
@Service @Profile("local")
final class LocalKeyBootstrap {
    private final Environment env;
    private final JdbcTemplate db;
    private final TransactionTemplate tx;
    private final Path root;
    private static final String JDBC="jdbc:postgresql://127.0.0.1:19766/syntax_real";

    LocalKeyBootstrap(Environment env,JdbcTemplate db,PlatformTransactionManager manager) {
        this.env=env;
        this.db=db;
        tx=new TransactionTemplate(manager);
        tx.setPropagationBehavior(TransactionTemplate.PROPAGATION_REQUIRES_NEW);
        Path cwd=Path.of("").toAbsolutePath();
        root=cwd.endsWith("syntax-api")?cwd.getParent():cwd;
    }

    private boolean standard() throws IOException {
        var dir=Path.of(env.getProperty("local-console.directory",".real-local")).toAbsolutePath().normalize();
        if(!Arrays.equals(env.getActiveProfiles(),new String[]{"local"}) || env.containsProperty("models.master-key")
                || env.containsProperty("quota.digest-key") || !env.getProperty("official.api-key","").isEmpty()
                || !JDBC.equals(env.getProperty("spring.datasource.url")) || !dir.equals(root.resolve(".real-local"))
                || !dir.equals(dir.toRealPath())) return false;
        if(!"classpath:/".equals(env.getProperty("spring.config.location","classpath:/"))
                || !Set.of("","optional:file:.real-local/github.properties",
                    "file:../.real-local/idea.properties,optional:file:../.real-local/github.properties")
                    .contains(env.getProperty("spring.config.additional-location",""))) return false;
        for(String name:List.of("real-local.sh","local-master.py","real-local.yaml")) {
            Path file=root.resolve("deploy").resolve(name);
            if(!file.equals(file.toRealPath()) || !Files.isRegularFile(file)) return false;
        }
        return true;
    }

    private String helper(boolean issue) throws IOException,InterruptedException {
        var builder=issue ? new ProcessBuilder("/usr/bin/python3","-I","deploy/local-master.py","bootstrap","UNUSED-INSTALLATION")
                : new ProcessBuilder("/bin/bash","deploy/real-local.sh","web-proof");
        var vars=builder.environment();
        for(String key:vars.keySet()) {
            String name=key.toUpperCase(Locale.ROOT).replace("_","");
            if(Set.of("MODELSMASTERKEY","QUOTADIGESTKEY","SPRINGAPPLICATIONJSON","SPRINGCONFIGLOCATION",
                    "JAVATOOLOPTIONS","JDKJAVAOPTIONS","JAVAOPTIONS","DOCKERHOST","DOCKERCONTEXT",
                    "DOCKERCONFIG","COMPOSEPROJECTNAME","COMPOSEFILE").contains(name)) throw new IOException();
            if(name.equals("SPRINGCONFIGADDITIONALLOCATION") && !vars.get(key).equals("optional:file:.real-local/github.properties")) throw new IOException();
        }
        vars.clear();
        vars.put("HOME",System.getProperty("user.home"));
        vars.put("PATH","/usr/bin:/bin:/usr/sbin:/sbin:/usr/local/bin:/Applications/Docker.app/Contents/Resources/bin");
        Process child=builder.directory(root.toFile()).redirectError(ProcessBuilder.Redirect.DISCARD).start();
        try {
            try(var out=child.getOutputStream()) { if(issue) out.write("EMPTY\n".getBytes(US_ASCII)); }
            if(!child.waitFor(7,TimeUnit.SECONDS) || child.exitValue()!=0) throw new IOException();
            try(var input=child.getInputStream()) { return new String(input.readNBytes(32),US_ASCII); }
        } finally { if(child.isAlive()) child.destroyForcibly(); }
    }

    synchronized boolean check(UUID account,String github,BooleanSupplier unlocked,boolean issue) {
        try {
            if(!standard() || !(db.getDataSource() instanceof HikariDataSource pool) || !JDBC.equals(pool.getJdbcUrl())) return false;
            String proof=helper(false);
            if(!proof.matches("[0-9]{1,20}\n")) return false;
            // Identify actual pool backends, never exempt another client by application_name or idle state.
            Set<Integer> own=new HashSet<>();
            List<Connection> held=new ArrayList<>();
            try {
                int idle=pool.getHikariPoolMXBean().getIdleConnections();
                for(int i=0;i<idle;i++) {
                    var connection=pool.getConnection();
                    held.add(connection);
                    if(!JDBC.equals(connection.getMetaData().getURL())) return false;
                    try(var statement=connection.createStatement(); var rs=statement.executeQuery("select pg_backend_pid()")) {
                        rs.next(); own.add(rs.getInt(1));
                    }
                }
            } finally { for(var c:held) c.close(); }
            if(!prove(db,tx,own,proof.strip(),account,github,unlocked,issue)) return false;
            // Transaction has committed. A crash or failed exclusive create MUST NOT allow another issuance.
            return !issue || helper(true).isEmpty();
        } catch(InterruptedException interrupted) {
            Thread.currentThread().interrupt(); return false;
        } catch(IOException | SQLException | RuntimeException uncertain) { return false; }
    }

    private static final String TABLES="public.model_draft,public.model_verified,public.quota_active,public.quota_policy,"+
            "public.quota_limits,public.quota_request,public.quota_attempt,public.quota_entry,public.quota_bucket,"+
            "public.usage_archive,public.quota_pause,public.repair_chain,public.admin_audit,public.local_key_bootstrap";

    static boolean prove(JdbcTemplate db,TransactionTemplate tx,Set<Integer> own,String cluster,UUID account,String github,
                         BooleanSupplier unlocked,boolean issue) {
        return Boolean.TRUE.equals(tx.execute(status->{
            db.execute("set local lock_timeout='2s'");
            if(!"public".equals(db.queryForObject("select pg_catalog.current_schema()",String.class))) return false;
            db.execute("set local search_path=pg_catalog,public,pg_temp");
            if(issue) db.execute("lock table "+TABLES+",public.flyway_schema_history in access exclusive mode");
            if(!db.queryForObject("""
                select current_database()='syntax_real' and current_user='syntax_real' and session_user=current_user
                  and (select system_identifier::text from pg_control_system())=?
                  and exists(select from public.flyway_schema_history where version='15' and success)
                  and not exists(select from public.flyway_schema_history where not success or version is null or version::numeric>15)
                """,Boolean.class,cluster)) return false;
            for(String table:TABLES.split(",")) if(db.queryForObject("select exists(select from "+table+")",Boolean.class)) return false;
            if(!IdentityService.lockGithub(db,account,github)) return false;
            var others=db.queryForList("""
                select pid from pg_stat_activity where datname=current_database() and pid<>pg_backend_pid()
                  and backend_type='client backend'
                """,Integer.class);
            if(!own.containsAll(others) || !unlocked.getAsBoolean()) return false;
            return !issue || db.update("insert into public.local_key_bootstrap(singleton) values(true)")==1;
        }));
    }
}
