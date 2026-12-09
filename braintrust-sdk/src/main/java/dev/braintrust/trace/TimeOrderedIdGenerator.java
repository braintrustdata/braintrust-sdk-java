package dev.braintrust.trace;

import io.opentelemetry.sdk.trace.IdGenerator;
import java.util.HexFormat;
import java.util.concurrent.ThreadLocalRandom;

/**
 * An {@link IdGenerator} whose trace IDs sort by creation time. Braintrust uses the trace ID as the
 * trace's root_span_id.
 *
 * <p>The high 64 bits follow the UUIDv7 layout: a 48-bit Unix millisecond timestamp, the version
 * nibble 7, the marker bits {@code 10} and 10 random bits, so the hex form matches {@code
 * ^[0-9a-f]{12}7[89ab]}. The low 64 bits are fully random. They deliberately omit the UUID variant
 * bits, because {@code Sampler.traceIdRatioBased} and W3C Trace Context read the low 64 bits as
 * uniformly random. Span IDs stay random.
 */
public final class TimeOrderedIdGenerator implements IdGenerator {

    public static final TimeOrderedIdGenerator INSTANCE = new TimeOrderedIdGenerator();

    private static final IdGenerator RANDOM = IdGenerator.random();
    private static final HexFormat HEX = HexFormat.of();

    private TimeOrderedIdGenerator() {}

    @Override
    public String generateTraceId() {
        var random = ThreadLocalRandom.current();
        long mostSignificant =
                (System.currentTimeMillis() << 16) | 0x7800L | (random.nextLong() & 0x03FFL);
        long leastSignificant;
        do {
            leastSignificant = random.nextLong();
        } while (leastSignificant == 0);
        return HEX.toHexDigits(mostSignificant) + HEX.toHexDigits(leastSignificant);
    }

    @Override
    public String generateSpanId() {
        return RANDOM.generateSpanId();
    }
}
