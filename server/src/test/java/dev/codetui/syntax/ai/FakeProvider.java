package dev.codetui.syntax.ai;

import dev.codetui.syntax.quota.Settlement.*;
import java.util.concurrent.*;
import java.util.function.Consumer;

final class FakeProvider implements Provider {
    final ConcurrentLinkedQueue<String> calls = new ConcurrentLinkedQueue<>();
    volatile String output;
    volatile boolean fail, wait;
    volatile CountDownLatch cancelled;

    public Outcome invoke(String prompt, Consumer<String> delta) {
        calls.add(prompt);
        delta.accept(" \n");
        if (fail) throw new IllegalStateException("private provider detail");
        if (wait) {
            try { Thread.sleep(20000); }
            catch (InterruptedException stopped) {
                cancelled.countDown();
                return new Outcome(Kind.CANCELLED,new Usage(1,2,0),true);
            }
        }
        delta.accept(output);
        return new Outcome(Kind.USED,new Usage(1,2,0),true);
    }
}
