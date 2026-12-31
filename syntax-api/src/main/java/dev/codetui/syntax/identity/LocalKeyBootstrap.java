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
class LocalKeyBootstrap {
    private final dev.codetui.syntax.ai.ModelMaster keys;
    private boolean spent;
    private final Environment env;
    private final JdbcTemplate db;
    private final TransactionTemplate tx;
    private final Path root;
    private static final String JDBC="jdbc:postgresql://127.0.0.1:19766/syntax_real";

    LocalKeyBootstrap(Environment env,JdbcTemplate db,PlatformTransactionManager manager,dev.codetui.syntax.ai.ModelMaster keys) {
        this.keys=keys;
        this.env=env;
        this.db=db;
        tx=new TransactionTemplate(manager);
        tx.setPropagationBehavior(TransactionTemplate.PROPAGATION_REQUIRES_NEW);
        Path cwd=Path.of("").toAbsolutePath();
        root=cwd.endsWith("syntax-api")?cwd.getParent():cwd;
        spent=!pristine();
    }

    private boolean pristine() {
        try {
            var directory=Path.of(env.getProperty("local-console.directory",".real-local")).toAbsolutePath().normalize();
            return List.of("keys-issued","model-master","ledger-digest").stream()
                    .allMatch(name->Files.notExists(directory.resolve(name),LinkOption.NOFOLLOW_LINKS));
        } catch(RuntimeException uncertain) { return false; }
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

    // run_path retains the issuer's locked directory descriptor until process exit.
    // Return only a receipt over the two files, never their contents.
    private static final String ISSUE="""
        import os, runpy, hashlib
        fd = runpy.run_path('deploy/local-master.py')['fd']
        def read(name, size):
            with os.fdopen(os.open(name, os.O_RDONLY | os.O_NOFOLLOW | os.O_NONBLOCK, dir_fd=fd), 'rb') as f:
                data = f.read(size+1)
                if len(data) != size: raise ValueError()
                return data
        if read('keys-issued',1) != b'1': raise ValueError()
        print(hashlib.sha256(bytes.fromhex(read('model-master',64).decode('ascii'))).hexdigest() +
              hashlib.sha256(read('ledger-digest',32)).hexdigest())
        """;
    Path installation() { return root; }
    String jdbc() { return JDBC; }
    boolean standard(int port) throws IOException { return port==18765 && standard(); }
    String proof() throws IOException,InterruptedException { return helper(false); }
    String issueKeys() throws IOException,InterruptedException { return helper(true); }
    private String helper(boolean issue) throws IOException,InterruptedException {
        var builder=issue ? new ProcessBuilder("/usr/bin/python3","-I","-c",ISSUE,"bootstrap","UNUSED-INSTALLATION")
                : new ProcessBuilder("/bin/bash","deploy/real-local.sh","web-proof");
        var vars=builder.environment();
        validateEnvironment(vars);
        vars.clear();
        vars.put("HOME",System.getProperty("user.home"));
        vars.put("PATH","/usr/bin:/bin:/usr/sbin:/sbin:/usr/local/bin:/Applications/Docker.app/Contents/Resources/bin");
        Process child=builder.directory(installation().toFile()).redirectError(ProcessBuilder.Redirect.DISCARD).start();
        try {
            try(var out=child.getOutputStream()) { if(issue) out.write("EMPTY\n".getBytes(US_ASCII)); }
            if(!child.waitFor(7,TimeUnit.SECONDS) || child.exitValue()!=0) throw new IOException();
            try(var input=child.getInputStream()) { return new String(input.readNBytes(130),US_ASCII); }
        } finally { if(child.isAlive()) child.destroyForcibly(); }
    }
    void validateEnvironment(Map<String,String> vars) throws IOException {
        for(String key:vars.keySet()) {
            String name=key.toUpperCase(Locale.ROOT).replace("_","");
            if(Set.of("MODELSMASTERKEY","QUOTADIGESTKEY","SPRINGAPPLICATIONJSON","SPRINGCONFIGLOCATION",
                    "JAVATOOLOPTIONS","JDKJAVAOPTIONS","JAVAOPTIONS","DOCKERHOST","DOCKERCONTEXT",
                    "DOCKERCONFIG","COMPOSEPROJECTNAME","COMPOSEFILE").contains(name)) throw new IOException();
            if(name.equals("SPRINGCONFIGADDITIONALLOCATION") && !vars.get(key).equals("optional:file:.real-local/github.properties")) throw new IOException();
        }
    }

    enum State { CONFIRM_UNUSED, CHECK_LOCAL_SETUP, CHECK_INSTALLATION, CHECK_DATABASE, RESTORE_KEYS, READY }
    synchronized State check(int port,UUID account,String github,BooleanSupplier stillAuthorized,boolean issue) {
        State denied=State.CHECK_LOCAL_SETUP;
        try {
            if(!pristine()) spent=true;
            if(spent || !keys.empty() || env.containsProperty("models.master-key") || env.containsProperty("quota.digest-key")) return State.RESTORE_KEYS;
            if(!standard(port) || !(db.getDataSource() instanceof HikariDataSource pool) || !jdbc().equals(pool.getJdbcUrl())) return denied;
            denied=State.CHECK_INSTALLATION;
            String proof=proof();
            if(!proof.matches("[0-9]{1,20}\n")) return denied;
            denied=State.CHECK_DATABASE;
            // Identify actual pool backends, never exempt another client by application_name or idle state.
            Set<Integer> own=new HashSet<>();
            List<Connection> held=new ArrayList<>();
            try {
                int idle=pool.getHikariPoolMXBean().getIdleConnections();
                for(int i=0;i<idle;i++) {
                    var connection=pool.getConnection();
                    held.add(connection);
                    if(!jdbc().equals(connection.getMetaData().getURL())) return denied;
                    try(var statement=connection.createStatement(); var rs=statement.executeQuery("select pg_backend_pid()")) {
                        rs.next(); own.add(rs.getInt(1));
                    }
                }
            } finally { for(var c:held) c.close(); }
            if(!prove(db,tx,own,proof.strip(),account,github,stillAuthorized,issue)) return denied;
            if(!issue) return State.CONFIRM_UNUSED;
            // Committed before exclusive creation. Never repeat an uncertain issuance.
            spent=true;
            denied=State.RESTORE_KEYS;
            String receipt=issueKeys();
            return stillAuthorized.getAsBoolean() && keys.activate(installation().resolve(".real-local"),receipt) ? State.READY : denied;
        } catch(InterruptedException interrupted) {
            Thread.currentThread().interrupt(); return denied;
        } catch(IOException | SQLException | RuntimeException uncertain) { return denied; }
    }

    private static final String TABLES="public.model_draft,public.model_verified,public.quota_active,public.quota_policy,"+
            "public.quota_limits,public.quota_request,public.quota_attempt,public.quota_entry,public.quota_bucket,"+
            "public.usage_archive,public.quota_pause,public.repair_chain,public.admin_audit,public.local_key_bootstrap";

    static boolean prove(JdbcTemplate db,TransactionTemplate tx,Set<Integer> own,String cluster,UUID account,String github,
                         BooleanSupplier stillAuthorized,boolean issue) {
        return Boolean.TRUE.equals(tx.execute(status->{
            db.execute("set local lock_timeout='2s'");
            if(!"public".equals(db.queryForObject("select pg_catalog.current_schema()",String.class))) return false;
            db.execute("set local search_path=pg_catalog,public,pg_temp");
            if(issue) db.execute("lock table "+TABLES+",public.flyway_schema_history in access exclusive mode");
            if(!db.queryForObject("""
                select current_database()='syntax_real' and current_user='syntax_real' and session_user=current_user
                  and (select system_identifier::text from pg_control_system())=?
                  and exists(select from public.flyway_schema_history where version='15' and success)
                  and exists(select from public.flyway_schema_history where version='16' and success)
                  and exists(select from public.flyway_schema_history where version='17' and success)
                  and exists(select from public.flyway_schema_history where version='18' and success)
                  and not exists(select from public.flyway_schema_history where not success or version is null or version::numeric>18)
                """,Boolean.class,cluster)) return false;
            for(String table:TABLES.split(",")) if(db.queryForObject("select exists(select from "+table+")",Boolean.class)) return false;
            if(!IdentityService.lockGithub(db,account,github)) return false;
            var others=db.queryForList("""
                select pid from pg_stat_activity where datname=current_database() and pid<>pg_backend_pid()
                  and backend_type='client backend'
                """,Integer.class);
            if(!own.containsAll(others) || !stillAuthorized.getAsBoolean()) return false;
            return !issue || db.update("insert into public.local_key_bootstrap(singleton) values(true)")==1;
        }));
    }
}
