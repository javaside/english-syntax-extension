package dev.codetui.syntax.ai;

import dev.codetui.syntax.quota.Settlement.Outcome;
import java.util.function.Consumer;

/** Synchronous, interruptible, no retries. Emit only normalized text, including buffered responses. */
public interface Provider {
    Outcome invoke(String prompt, Consumer<String> delta);
}
