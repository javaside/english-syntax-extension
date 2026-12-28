package dev.codetui.syntax.ai;

import dev.codetui.syntax.quota.Settlement.*;
import java.util.concurrent.*;
import java.util.function.Consumer;

final class FakeProvider implements Provider {
    final ConcurrentLinkedQueue<String> calls = new ConcurrentLinkedQueue<>();
    volatile Runnable beforeReject;
    volatile String output;
    volatile boolean fail, wait;
    volatile CountDownLatch cancelled;
    volatile boolean continuous;
    volatile CountDownLatch release;
    volatile Thread worker;

    public Plan prepare(Job.Task task,String prompt) {
        return new Plan(new dev.codetui.syntax.quota.Ledger.Bounds(1,0,5000,10,1000000),
                (fallback,delta)->invoke(prompt,delta));
    }

    private Outcome invoke(String prompt, Consumer<String> delta) {
        calls.add(prompt);
        var reject = beforeReject;
        if(reject!=null) {
            reject.run();
            return new Outcome(Kind.CAPABILITY_REJECTED,null,false);
        }
        delta.accept(" \n");
        if (fail) throw new IllegalStateException("private provider detail");
        if (wait) {
            worker = Thread.currentThread();
            try {
                if(continuous) {
                    for(int i=0;i<240;i++) { Thread.sleep(25); delta.accept("x"); }
                } else Thread.sleep(20000);
            }
            catch (InterruptedException stopped) {
                cancelled.countDown();
                var gate = release;
                if(gate!=null) {
                    while(gate.getCount()>0) {
                        try { gate.await(); } catch(InterruptedException ignored) {}
                    }
                    delta.accept("late");
                    return new Outcome(Kind.USED,new Usage(1,2,0),true);
                }
                return new Outcome(Kind.CANCELLED,new Usage(1,2,0),true);
            }
        }
        delta.accept(output);
        return new Outcome(Kind.USED,new Usage(1,2,0),true);
    }
}
