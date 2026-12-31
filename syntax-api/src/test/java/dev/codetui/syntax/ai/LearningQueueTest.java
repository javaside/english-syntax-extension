package dev.codetui.syntax.ai;

import org.junit.jupiter.api.Test;
import org.springframework.web.server.ResponseStatusException;
import java.time.Duration;
import java.util.UUID;
import java.util.concurrent.CancellationException;
import static org.junit.jupiter.api.Assertions.*;

class LearningQueueTest {
    final UUID a=UUID.randomUUID(), b=UUID.randomUUID();
    @Test void rotateOnGrantNotOnBlockedModelAndBoundInteractiveBurst() {
        var q=new LearningQueue(10,8,Duration.ofSeconds(5));
        var low=q.join(a,false);
        var blocked=q.join(a,true);
        var first=q.join(a,true);
        var third=q.join(a,true);
        var fourth=q.join(a,true);
        var second=q.join(b,true);
        assertSame(blocked,q.next());
        blocked.retry();
        for(var expected:java.util.List.of(first,second,third,low,fourth)) {
            assertSame(expected,q.next());
            expected.granted();
        }
        q.released();
        assertSame(blocked,q.next());
        assertEquals(1,q.waitingCount());
        blocked.close();
        assertEquals(0,q.waitingCount());
        assertNull(q.next());
    }
    @Test void slowPreparationDoesNotBlockAnotherModelOrLetSameModelCutIn() {
        var q=new LearningQueue(10,8,Duration.ofSeconds(5));
        try(var slow=q.join(a,false,1); var sibling=q.join(b,false,1); var other=q.join(b,false,2)) {
            slow.await(()->{});
            assertSame(other,q.next());
            other.await(()->{});
            assertTrue(other.tryProbe());
            assertFalse(slow.tryProbe());
            other.granted();
            assertSame(slow,q.next());
            slow.await(()->{});
            assertTrue(slow.tryProbe());
            slow.granted();
            assertSame(sibling,q.next());
        }
    }
    @Test void fullTimeoutAndCancelledProbeLeaveNoTicket() {
        var q=new LearningQueue(2,1,Duration.ofSeconds(5));
        try(var one=q.join(a,false); var two=q.join(b,false)) {
            busy(()->q.join(a,true));
            busy(()->q.join(UUID.randomUUID(),true));
            assertThrows(CancellationException.class,()->one.await(()->{ throw new CancellationException(); }));
        }
        assertNull(q.next());
        var expired=new LearningQueue(1,1,Duration.ZERO);
        try(var t=expired.join(a,false)) { busy(()->t.await(()->fail("expired"))); }
        assertNull(expired.next());
    }
    void busy(Runnable action) {
        var error=assertThrows(ResponseStatusException.class,action::run);
        assertEquals(503,error.getStatusCode().value());
        assertEquals("QUEUE_BUSY",error.getReason());
    }
}
