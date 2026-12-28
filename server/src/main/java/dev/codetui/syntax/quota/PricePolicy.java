package dev.codetui.syntax.quota;

import org.springframework.web.server.ResponseStatusException;

import static java.lang.Math.*;
import static java.nio.charset.StandardCharsets.UTF_8;
import static org.springframework.http.HttpStatus.SERVICE_UNAVAILABLE;

/** Rates in microcurrency per million units. Input rate must bound each rendered UTF-8 byte. */
record PricePolicy(long version, long siteLimit, long accountLimit, long chatLimit,
                   long inputRate, long outputRate, long hiddenRate, long outputMax,
                   long hiddenMax, long microsPerPoint) {
    record Cost(long micros, long points) {}

    Cost maximum(String rendered) {
        try {
            long input = charge(rendered.getBytes(UTF_8).length, inputRate);
            long output = charge(outputMax, outputRate);
            long hidden = charge(hiddenMax, hiddenRate);
            long micros = addExact(input, addExact(output, hidden));
            return new Cost(micros, ceilDiv(micros, microsPerPoint));
        } catch (ArithmeticException overflow) {
            throw new ResponseStatusException(SERVICE_UNAVAILABLE, "PRICE_OVERFLOW");
        }
    }

    private static long charge(long units, long rate) {
        return ceilDiv(multiplyExact(units, rate), 1_000_000L);
    }
}
