package dev.braintrust.trace;

import static org.junit.jupiter.api.Assertions.*;

import io.opentelemetry.api.common.Attributes;
import io.opentelemetry.api.trace.SpanId;
import io.opentelemetry.api.trace.SpanKind;
import io.opentelemetry.context.Context;
import io.opentelemetry.sdk.trace.samplers.Sampler;
import io.opentelemetry.sdk.trace.samplers.SamplingDecision;
import java.util.List;
import org.junit.jupiter.api.Test;

public class TimeOrderedIdGeneratorTest {

    @Test
    void traceIdsCarryCreationTimeInUuidV7Prefix() {
        // Braintrust uses the trace ID as root_span_id, so it must start with the creation time,
        // the UUIDv7 version nibble and the [89ab] marker so traces sort by creation time and can
        // be
        // recognized.
        long before = System.currentTimeMillis();
        var traceId = TimeOrderedIdGenerator.INSTANCE.generateTraceId();
        long after = System.currentTimeMillis();

        assertTrue(traceId.matches("[0-9a-f]{12}7[89ab][0-9a-f]{18}"), traceId);
        long createdMs = Long.parseLong(traceId.substring(0, 12), 16);
        assertTrue(before <= createdMs && createdMs <= after, traceId);
        assertNotEquals(traceId, TimeOrderedIdGenerator.INSTANCE.generateTraceId());
        assertTrue(SpanId.isValid(TimeOrderedIdGenerator.INSTANCE.generateSpanId()));
    }

    @Test
    void traceIdRatioSamplerKeepsConfiguredRate() {
        // Sampler.traceIdRatioBased reads the low 64 bits as uniformly random, so fixed bits there
        // would make a 10% sampler drop every trace.
        var sampler = Sampler.traceIdRatioBased(0.1);
        int sampled = 0;
        int total = 20_000;
        for (int i = 0; i < total; i++) {
            var result =
                    sampler.shouldSample(
                            Context.root(),
                            TimeOrderedIdGenerator.INSTANCE.generateTraceId(),
                            "root",
                            SpanKind.INTERNAL,
                            Attributes.empty(),
                            List.of());
            if (result.getDecision() == SamplingDecision.RECORD_AND_SAMPLE) {
                sampled++;
            }
        }
        assertEquals(0.1, (double) sampled / total, 0.02);
    }
}
