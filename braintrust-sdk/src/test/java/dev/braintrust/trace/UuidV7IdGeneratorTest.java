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
}
