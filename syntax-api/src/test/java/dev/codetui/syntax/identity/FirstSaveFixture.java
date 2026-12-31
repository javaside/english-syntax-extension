package dev.codetui.syntax.identity;

import java.io.IOException;
import java.nio.file.*;
import java.nio.file.attribute.PosixFilePermissions;
import java.util.Map;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.transaction.PlatformTransactionManager;
import dev.codetui.syntax.ai.ModelMaster;

/** Replace host/Docker discovery only. Keep actual pool inspection, SQL proof and exclusive issuer. */
final class FirstSaveFixture {
    final LocalLoginTest stack;
    boolean corrupt;
    FirstSaveFixture(LocalLoginTest stack,Path root) throws IOException {
        this.stack=stack;
        LocalLoginTest.privateDir=Files.createDirectory(root.resolve(".real-local"),
                PosixFilePermissions.asFileAttribute(PosixFilePermissions.fromString("rwx------")));
        try(var source=getClass().getResourceAsStream("/local-master.py")) {
            Files.copy(source,Files.createDirectory(root.resolve("deploy")).resolve("local-master.py"));
        }
        stack.db.withDatabaseName("syntax_real").withUsername("syntax_real");
        stack.firstSave=true;
        stack.customize=ctx->ctx.registerBean("isolatedBootstrap",LocalKeyBootstrap.class,()->{
            var sql=ctx.getBean(JdbcTemplate.class);
            return new LocalKeyBootstrap(ctx.getEnvironment(),sql,ctx.getBean(PlatformTransactionManager.class),ctx.getBean(ModelMaster.class)) {
                @Override Path installation() { return root; }
                @Override String jdbc() { return stack.db.getJdbcUrl(); }
                @Override boolean standard(int port) { return port!=18765 && port==stack.base.getPort(); }
                @Override String proof() { return sql.queryForObject("select system_identifier from pg_control_system()",String.class)+"\n"; }
                @Override void validateEnvironment(Map<String,String> vars) throws IOException {
                    vars.remove("DOCKER_CONFIG");
                    super.validateEnvironment(vars);
                }
                @Override String issueKeys() throws IOException,InterruptedException {
                    String receipt=super.issueKeys();
                    if(corrupt) Files.writeString(root.resolve(".real-local/model-master"),"ab".repeat(32));
                    return receipt;
                }
            };
        },def->def.setPrimary(true));
    }
    void boot(int port) {
        stack.app=stack.boot(true,"42",port,null,Map.of("spring.datasource.hikari.maximum-pool-size","2","spring.datasource.hikari.minimum-idle","1","official.enabled","false","official.api-key","","quota.limits",""));
    }
}
