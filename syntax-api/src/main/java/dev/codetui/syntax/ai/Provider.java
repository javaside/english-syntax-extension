package dev.codetui.syntax.ai;

import dev.codetui.syntax.quota.Ledger;
import dev.codetui.syntax.quota.Settlement.Outcome;
import java.util.function.Consumer;

/** Prepare performs no I/O. Each invocation requires a separate committed attempt. */
public interface Provider {
    record Plan(Ledger.Bounds bounds, Attempt attempt) {}
    interface Attempt { Outcome invoke(boolean fallback, Consumer<String> delta); }
    Plan prepare(Job.Task task,String prompt);
}
