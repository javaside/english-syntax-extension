package dev.codetui.syntax.identity;

import java.nio.file.*;
import java.util.*;
import org.junit.jupiter.api.*;
import org.springframework.jdbc.core.JdbcTemplate;
import static org.junit.jupiter.api.Assertions.*;

class FirstSaveTest {
    final LocalLoginTest s=new LocalLoginTest();
    static final String INIT="models/initialize", CONFIRM="confirm=UNUSED-INSTALLATION";
    static final String PROFILE="""
        {"action":"save","id":0,"version":0,"name":"First","provider":"custom","model":"fixture-a",
         "baseUrl":"https://a.example.org","apiKey":"sk-browser-fixture-01234567891","headers":{"X-Tenant":"private-value-12"},
         "timeoutMs":5000,"stream":false,"thinking":"DEFAULT","maxOutput":512,"concurrency":2,
         "currency":"USD","exchangeRate":"7.1","inputPrice":"1","cachePrice":"0.5","outputPrice":"2"}
        """;
    @org.junit.jupiter.api.io.TempDir Path root;
    String[] headers;
    JdbcTemplate sql;
    void login() throws Exception {
        s.fresh(); s.request(s.begin(),null);
        headers=new String[]{"Origin",s.base.toString(),"X-CSRF-TOKEN",s.stage(200,"READY")};
        sql=s.app.getBean(JdbcTemplate.class);
    }
    @BeforeEach void start() throws Exception {
        upstream=new dev.codetui.syntax.ai.TrialFixture();
        s.transport=upstream.network(upstream);
        fixture=new FirstSaveFixture(s,root.toRealPath());
        s.startDependencies(); boot(); login();
    }
    FirstSaveFixture fixture;
    void boot() { fixture.boot(0); }
    @Test void uncertainReceiptNeverPublishesOrReissues() throws Exception {
        fixture.corrupt=true;
        assertEquals(409,s.admin(INIT,CONFIRM,headers).statusCode());
        assertEquals("RESTORE_KEYS",s.json.readTree(s.admin("models",null).body()).path("initialization").asString());
        assertFalse(s.app.getBean(dev.codetui.syntax.quota.Ledger.class).digestReady());
        assertFalse(s.app.getBean(dev.codetui.syntax.ai.ModelDrafts.class).available());
        assertEquals(503,s.profile(PROFILE,headers).statusCode());
        assertEquals(1,sql.queryForObject("select count(*) from local_key_bootstrap",Integer.class));
        assertEquals(409,s.admin(INIT,CONFIRM,headers).statusCode());
    }
    dev.codetui.syntax.ai.TrialFixture upstream;
    @AfterEach void stop() { s.stop(); upstream.close(); }
    @Test void existingFilesAndLostKeysDenyInitialization() throws Exception {
        var file=LocalLoginTest.privateDir.resolve("model-master");
        Files.writeString(file,"invalid");
        s.app.close(); boot(); login();
        assertEquals(409,s.admin(INIT,CONFIRM,headers).statusCode());
        assertEquals("invalid",Files.readString(file));
        Files.delete(file);
        assertEquals(409,s.admin(INIT,CONFIRM,headers).statusCode());
        assertEquals(0,sql.queryForObject("select count(*) from local_key_bootstrap",Integer.class));
    }
    @Test void initializeSaveAndRestart() throws Exception {
        var meta=s.json.readTree(s.admin("models",null).body());
        assertTrue(meta.path("canInitialize").asBoolean());
        assertEquals("CONFIRM_UNUSED",meta.path("initialization").asString());
        assertEquals(400,s.admin(INIT,"confirm=no",headers).statusCode());
        assertEquals(503,s.profile(PROFILE,headers).statusCode());
        try(var pool=java.util.concurrent.Executors.newVirtualThreadPerTaskExecutor()) {
            var a=pool.submit(()->s.admin(INIT,CONFIRM,headers));
            var b=pool.submit(()->s.admin(INIT,CONFIRM,headers));
            assertEquals(Set.of(200,409),Set.of(a.get().statusCode(),b.get().statusCode()));
            assertEquals("{\"restart\":false}",a.get().statusCode()==200?a.get().body():b.get().body());
        }
        assertEquals(200,s.profile(PROFILE,headers).statusCode());
        assertEquals(409,s.admin(INIT,CONFIRM,headers).statusCode());
        s.app.close(); boot(); login();
        var list=s.json.readTree(s.admin("profiles",null).body());
        assertTrue(list.path("writable").asBoolean());
        assertEquals(1,list.at("/profiles/0/headerCount").asInt());
        assertEquals(1,sql.queryForObject("select count(*) from local_key_bootstrap",Integer.class));
        assertEquals(0,sql.queryForObject("select count(*) from quota_attempt",Integer.class));
        assertEquals(200,s.admin("quota","version=0&site=1.000001&points=1&chat=1&limits=60,120,120,4,8,8",headers).statusCode());
        String target="id="+list.at("/profiles/0/id").asInt()+"&version=1";
        var quote=s.json.readTree(s.admin("profiles/check",target,headers).body());
        assertEquals(0,upstream.calls());
        assertEquals(200,s.admin("profiles/trial","key="+quote.get("key").asString()+"&confirmMicros="+quote.get("maxMicros")+"&text=Birds+fly.",headers).statusCode());
        assertTrue(upstream.firstPassed());
    }
}
