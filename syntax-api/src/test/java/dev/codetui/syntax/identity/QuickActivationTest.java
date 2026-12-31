package dev.codetui.syntax.identity;

import dev.codetui.syntax.ai.TrialFixture;
import org.junit.jupiter.api.*;
import org.springframework.jdbc.core.JdbcTemplate;
import static org.junit.jupiter.api.Assertions.*;

class QuickActivationTest {
    final LocalLoginTest s=new LocalLoginTest();
    TrialFixture upstream;
    JdbcTemplate db;
    String[] headers;
    static final String CHECK="profiles/quick-check", ENABLE="profiles/activate", FIRST="id=2&version=1", SECOND="id=3&version=2";
    @BeforeEach void start(@org.junit.jupiter.api.io.TempDir java.nio.file.Path dir) throws Exception {
        LocalLoginTest.privateDir=dir;
        upstream=new TrialFixture();
        s.transport=upstream.network(upstream);
        s.startDependencies(); s.app=s.boot(true);
        db=s.app.getBean(JdbcTemplate.class);
        s.subject=43; s.fresh(); s.request(s.begin(),null);
        var csrf=s.stage(403,"FORBIDDEN");
        for(var path:java.util.List.of(CHECK,ENABLE)) assertEquals(403,s.admin(path,FIRST,"Origin",s.base.toString(),"X-CSRF-TOKEN",csrf).statusCode());
        s.subject=42; s.fresh(); s.request(s.begin(),null);
        headers=new String[]{"Origin",s.base.toString(),"X-CSRF-TOKEN",s.stage(200,"READY")};
        assertEquals(200,s.profile(FirstSaveTest.PROFILE,headers).statusCode());
        assertEquals(200,s.profile(FirstSaveTest.PROFILE.replace("First","Second").replace("fixture-a","fixture-b"),headers).statusCode());
    }
    @AfterEach void stop() { s.stop(); upstream.close(); }
    String quote(String target,boolean init,long daily) throws Exception {
        var r=s.admin(CHECK,target,headers);
        assertEquals(200,r.statusCode(),r.body());
        assertFalse(r.body().contains("private-value"));
        var q=s.json.readTree(r.body());
        assertEquals(init,q.get("initialize").asBoolean());
        assertEquals(daily,q.get("siteMicros").asLong());
        assertEquals("https://a.example.org",q.get("baseUrl").asString());
        return "key="+q.get("key").asString()+"&confirmMicros="+q.get("maxMicros")+"&siteMicros="+daily+"&policy="+(init?"INITIALIZE":"KEEP")+"&overrides="+(q.get("overrides").asBoolean()?"KEEP":"NONE")+"&scope="+(q.at("/routes/model").asInt()==0?"TRIAL":"KEEP");
    }
    void confirm(String body,int status) throws Exception {
        var r=s.admin(ENABLE,body,headers);
        assertEquals(status,r.statusCode(),r.body());
    }
    void active(int model,boolean open) {
        assertTrue(db.queryForObject("select not paused and model_version=? and (trial_account is null)=? from quota_active",Boolean.class,model,open));
    }
    @Test void firstAndLiveSwitch() throws Exception {
        var body=quote(FIRST+"&siteMicros=2000000",true,2000000);
        confirm(body.replace("INITIALIZE","KEEP"),400);
        assertEquals(0,db.queryForObject("select count(*) from quota_policy",Integer.class));
        try(var pool=java.util.concurrent.Executors.newVirtualThreadPerTaskExecutor()) {
            String once=body;
            var a=pool.submit(()->s.admin(ENABLE,once,headers));
            var b=pool.submit(()->s.admin(ENABLE,once,headers));
            assertEquals(java.util.Set.of(200,409),java.util.Set.of(a.get().statusCode(),b.get().statusCode()));
        }
        active(1,false); confirm(body,409);
        assertTrue(upstream.firstPassed());
        assertEquals(409,s.admin(CHECK,FIRST,headers).statusCode());
        assertEquals(200,s.admin("scope","scope=OPEN&confirm=OPEN&model=1&version=20261229&epoch=1",headers).statusCode());
        active(1,true);
        upstream.omitUsage();
        body=quote(SECOND,false,2000000);
        confirm(body.replace("scope=KEEP","scope=OPEN"),400);
        confirm(body,502); confirm(body,409); active(1,true);
        assertEquals(2,upstream.calls());
        upstream.restore(()->active(1,true));
        confirm(quote(SECOND,false,2000000),200); active(2,true);
        assertEquals(3,upstream.calls());
        assertEquals(1,db.queryForObject("select count(*) from quota_policy",Integer.class));
        assertEquals(2,db.queryForObject("select count(*) from admin_audit where action='ROUTE'",Integer.class));
        assertEquals(200,s.profile(FirstSaveTest.PROFILE.replace("First","Third").replace("fixture-a","fixture-c"),headers).statusCode());
        db.update("update quota_active set core_model=2,detail_model=1,chat_model=1,correction_model=2");
        assertEquals(200,s.admin("scope","scope=PAUSED",headers).statusCode());
        body=quote("id=4&version=3",false,2000000);
        confirm(body.replace("overrides=KEEP","overrides=CLEAR"),400);
        confirm(body.replace("scope=KEEP","scope=TRIAL"),400);
        upstream.restore(()->{});
        var result=s.admin(ENABLE,body,headers);
        assertEquals("PAUSED",s.json.readTree(result.body()).path("scope").asString());
        assertEquals("OPEN",s.json.readTree(s.admin("quota",null).body()).path("savedScope").asString());
        assertTrue(db.queryForObject("select paused and model_version=3 and core_model=2 and detail_model=1 and chat_model=1 and correction_model=2 from quota_active",Boolean.class));
        assertEquals(4,upstream.calls());
    }
    java.net.http.HttpResponse<String> testModel(String model) throws Exception {
        var check=s.admin("profiles/check",model,headers);
        assertEquals(200,check.statusCode(),check.body());
        var q=s.json.readTree(check.body());
        return s.admin("profiles/trial","key="+q.get("key").asString()+"&confirmMicros="+q.get("maxMicros")+"&text=Birds+fly.",headers);
    }
    @Test void verifiedInAnotherTabRejectsPendingActivationAndNewQuote() throws Exception {
        confirm(quote(FIRST,true,1000000),200);
        var pending=quote(SECOND,false,1000000);
        assertEquals(200,testModel(SECOND).statusCode());
        var activation=s.admin(ENABLE,pending,headers);
        var check=s.admin(CHECK,SECOND,headers);
        assertAll(
                ()->assertEquals(409,activation.statusCode(),activation.body()),
                ()->assertEquals("CHECK_AGAIN",s.json.readTree(activation.body()).path("error").asString()),
                ()->assertEquals(409,check.statusCode(),check.body()),
                ()->assertEquals("CHECK_AGAIN",s.json.readTree(check.body()).path("error").asString()),
                ()->assertEquals(2,upstream.calls()),
                ()->active(1,false));
        assertEquals(200,testModel(SECOND).statusCode());
        assertEquals(3,upstream.calls());
        active(1,false);
    }
    @Test void liveTestThenFreeSwitch() throws Exception {
        confirm(quote(FIRST,true,1000000).replace("TRIAL","OPEN"),200);
        assertEquals(200,testModel(SECOND).statusCode());
        active(1,true);
        assertEquals(409,s.admin("scope","scope=TRIAL&confirm=TRIAL&version=20261229&epoch=1&model=2",headers).statusCode());
        assertEquals(200,s.admin("routes","version=20261229&epoch=1&model=2&core=1&detail=1&chat=1&correction=1&confirm=ROUTE",headers).statusCode());
        active(2,true);
        assertEquals(2,upstream.calls());
        upstream.restore(()->db.update("update quota_active set paused=true"));
        var stale=testModel(FIRST);
        assertEquals(409,stale.statusCode());
        assertTrue(stale.body().contains("TRIAL_CHARGED"),stale.body());
        assertEquals(3,upstream.calls());
    }
    @Test void exactFloorAndLatestFailure() throws Exception {
        assertEquals(200,s.admin("quota","version=0&site=1&points=100&chat=50&limits=60,120,120,4,8,8",headers).statusCode());
        assertEquals("TRIAL",s.json.readTree(s.admin("quota",null).body()).path("savedScope").asString());
        upstream.omitUsage();
        assertEquals(502,testModel(SECOND).statusCode());
        assertEquals("FAILED",s.json.readTree(s.admin("overview",null).body()).at("/checks/trial").asString());
        upstream.restore(()->{});
        assertEquals(200,testModel(SECOND).statusCode());
        assertEquals("VERIFIED",s.json.readTree(s.admin("overview",null).body()).at("/checks/trial").asString());
        long floor=s.app.getBean(dev.codetui.syntax.ai.OfficialService.class).floorMicros();
        String open="scope=OPEN&confirm=OPEN&model=2&version=20261229&epoch=0";
        db.update("update quota_bucket set reserved=1000001-?-used where kind='SITE'",floor);
        assertEquals(409,s.admin("scope",open,headers).statusCode());
        db.update("update quota_bucket set reserved=reserved-1 where kind='SITE'");
        assertEquals(200,s.admin("scope",open,headers).statusCode());
    }
    @Test void staleModelAndRejectedCredentialsNeverSpend() throws Exception {
        assertEquals(403,s.admin(CHECK,FIRST,"Origin","https://example.org","X-CSRF-TOKEN",headers[3]).statusCode());
        assertEquals(403,s.admin(CHECK,FIRST,"Origin",s.base.toString()).statusCode());
        var body=quote(FIRST,true,1000000);
        confirm(body.replace("siteMicros=1000000","siteMicros=1"),400);
        confirm(body.replaceFirst("confirmMicros=[0-9]+","confirmMicros=1"),400);
        confirm(body+"&scope=OPEN",400);
        assertEquals(200,s.profile(FirstSaveTest.PROFILE.replace("\"id\":0,\"version\":0","\"id\":2,\"version\":1").replace("fixture-a","fixture-c"),headers).statusCode());
        confirm(body,409);
        assertEquals(0,db.queryForObject("select count(*) from quota_policy",Integer.class));
        assertEquals(0,upstream.calls());
        body=quote(SECOND,true,1000000);
        upstream.omitUsage();
        confirm(body,502); confirm(body,409);
        assertTrue(db.queryForObject("select paused and model_version is null from quota_active",Boolean.class));
        assertEquals(1,upstream.calls());
    }
    @Test void shortTrialMustLeaveRoomForLearning() throws Exception {
        confirm(quote(FIRST+"&siteMicros=500000",true,500000),200);
        active(1,false);
        assertEquals(1,upstream.calls());
        db.update("update quota_bucket set reserved=500000-micros-used from quota_request where kind='SITE'");
        var r=s.admin(ENABLE,quote(SECOND,false,500000),headers);
        assertEquals(409,r.statusCode(),r.body());
        assertTrue(r.body().contains("CHECK_BUDGET"),r.body());
        assertEquals(1,upstream.calls());
        active(1,false);
    }
    @Test void lastPointPaysForActivationButDoesNotGatePublishing() throws Exception {
        assertEquals(200,s.admin("quota","version=0&site=1&points=1&chat=1&limits=60,120,120,4,8,8",headers).statusCode());
        assertEquals(1,s.json.readTree(s.admin("quota",null).body()).path("minimumPoints").asInt());
        confirm(quote(FIRST,false,1000000),200);
        active(1,false);
        var page=s.request("/account",null).body();
        assertTrue(page.contains("今日剩余 -3 积分"));
        assertTrue(page.contains("不结转") && !page.contains("暂时占用"));
        confirm(quote(SECOND,false,1000000),409);
        db.update("update quota_bucket set used=1 where kind='ACCOUNT'");
        confirm(quote(SECOND,false,1000000),409);
        assertEquals(1,upstream.calls());
        active(1,false);
        s.now=s.now.plus(java.time.Duration.ofDays(1));
        s.fresh(); s.request(s.begin(),null);
        headers=new String[]{"Origin",s.base.toString(),"X-CSRF-TOKEN",s.stage(200,"READY")};
        var resetPage=s.request("/account",null).body();
        assertTrue(resetPage.contains("今日剩余 1 积分") && resetPage.contains("服务可用"));
        assertEquals("0.000000",s.json.readTree(s.admin("quota",null).body()).get("used").asString());
        confirm(quote(SECOND,false,1000000),200);
        active(2,false);
    }
    @Test void concurrentSpendKeepsVerifiedModelForManualActivation() throws Exception {
        upstream.restore(()->db.update("update quota_bucket set used=1000000-reserved where kind='SITE'"));
        var r=s.admin(ENABLE,quote(FIRST,true,1000000),headers);
        assertEquals(409,r.statusCode(),r.body());
        assertTrue(r.body().contains("VERIFIED_NOT_ACTIVATED"),r.body());
        assertTrue(db.queryForObject("select paused and model_version is null from quota_active",Boolean.class));
        assertEquals(1,db.queryForObject("select count(*) from model_verified",Integer.class));
        db.update("update quota_bucket set used=3834 where kind='SITE'");
        assertEquals(200,s.admin("scope","scope=TRIAL&confirm=TRIAL&version=20261229&epoch=0&model=1",headers).statusCode());
        active(1,false);
        assertEquals(1,upstream.calls());
    }
    @Test void existingBudgetAndStop() throws Exception {
        assertEquals(200,s.admin("quota","version=0&site=1.000001&points=900&chat=400&limits=60,120,120,4,8,8",headers).statusCode());
        var body=quote(FIRST,false,1000001);
        db.update("update quota_active set paused=true");
        confirm(body,409); assertEquals(0,upstream.calls());
        db.update("insert into quota_bucket(day,kind,owner,used) values ((now() at time zone 'UTC')::date,'SITE','00000000-0000-0000-0000-000000000000',1234)");
        confirm(quote(FIRST,false,1000001).replace("TRIAL","OPEN"),200); active(1,true);
        assertEquals(1234+3834,db.queryForObject("select sum(used) from quota_bucket where kind='SITE'",Long.class));
        assertEquals(900,db.queryForObject("select account_limit from quota_policy",Integer.class));
        upstream.restore(()->db.update("update quota_active set paused=true,emergency=true"));
        confirm(quote(SECOND,false,1000001),409);
        assertTrue(db.queryForObject("select paused and emergency and model_version=1 from quota_active",Boolean.class));
        assertEquals(409,s.admin(CHECK,SECOND,headers).statusCode());
        assertEquals(2,upstream.calls());
    }
}
