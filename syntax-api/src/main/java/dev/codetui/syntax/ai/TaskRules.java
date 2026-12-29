package dev.codetui.syntax.ai;

import dev.codetui.syntax.quota.Ledger;
import org.springframework.web.server.ResponseStatusException;
import java.util.Map;
import static java.nio.charset.StandardCharsets.UTF_8;
import static org.springframework.http.HttpStatus.CONTENT_TOO_LARGE;

/** One audited model/policy pair. No defaults, including for tasks not yet used. */
record TaskRules(long policyVersion,int context,int hidden,int silenceMillis,Map<Job.Task,Limit> limits) {
    record Limit(int inputBytes,int outputTokens,long maxMicros) {
        Limit {
            if(inputBytes<=0 || outputTokens<=0 || maxMicros<=0) throw new IllegalArgumentException();
        }
    }
    TaskRules {
        limits=Map.copyOf(limits);
        if(policyVersion<=0 || context<=0 || hidden<0 || silenceMillis<=0 || silenceMillis>120000
                || limits.size()!=Job.Task.values().length) throw new IllegalArgumentException();
    }

    Ledger.Bounds check(Job.Task task,String prompt,int wireBytes) {
        Limit limit=limits.get(task);
        // Local fixture guarantees at most one input unit per serialized UTF-8 byte.
        if(wireBytes>limit.inputBytes || (long)wireBytes+limit.outputTokens+hidden>context)
            throw new ResponseStatusException(CONTENT_TOO_LARGE,"INPUT_TOO_LARGE");
        return new Ledger.Bounds(policyVersion,wireBytes-prompt.getBytes(UTF_8).length,
                limit.outputTokens,hidden,limit.maxMicros);
    }
}
