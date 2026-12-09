package dev.braintrust.trace;

import static org.junit.jupiter.api.Assertions.*;

import io.opentelemetry.api.trace.SpanId;
import org.junit.jupiter.api.Test;

public class UuidV7IdGeneratorTest {

    @Test
    void traceIdsAreUuidV7HexCarryingCreationTime() {
        // Braintrust uses the trace ID as root_span_id, so it must be an undashed UUIDv7 that
        // embeds the creation time and still parses as a W3C trace ID.
        long before = System.currentTimeMillis();
        var traceId = UuidV7IdGenerator.INSTANCE.generateTraceId();
        long after = System.currentTimeMillis();

        assertTrue(traceId.matches("[0-9a-f]{12}7[0-9a-f]{3}[89ab][0-9a-f]{15}"), traceId);
        long createdMs = Long.parseLong(traceId.substring(0, 12), 16);
        assertTrue(before <= createdMs && createdMs <= after, traceId);
        assertNotEquals(traceId, UuidV7IdGenerator.INSTANCE.generateTraceId());
        assertTrue(SpanId.isValid(UuidV7IdGenerator.INSTANCE.generateSpanId()));
    }

    @Test
    void rightmost56BitsStayUniform() {
        // OpenTelemetry's ProbabilitySampler reads the rightmost 7 bytes of the trace ID as its
        // randomness, so a 10% threshold must keep about 10% of UUIDv7 trace IDs.
        int total = 20_000;
        long threshold = (1L << 56) / 10;
        int sampled = 0;
        for (int i = 0; i < total; i++) {
            var traceId = UuidV7IdGenerator.INSTANCE.generateTraceId();
            if (Long.parseLong(traceId.substring(18), 16) < threshold) {
                sampled++;
            }
        }
        assertEquals(0.1, (double) sampled / total, 0.02);
    }
}
