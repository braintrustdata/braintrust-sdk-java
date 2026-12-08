package dev.braintrust.trace;

import io.opentelemetry.sdk.trace.IdGenerator;
import java.util.HexFormat;
import java.util.concurrent.ThreadLocalRandom;

/**
 * An {@link IdGenerator} whose trace IDs are RFC 9562 UUIDv7 values written as 32 lowercase hex
 * characters. Braintrust uses the trace ID as the trace's root_span_id, so UUIDv7 makes traces sort
 * by creation time while remaining valid W3C trace IDs. Span IDs stay random.
 */
public final class UuidV7IdGenerator implements IdGenerator {

    public static final UuidV7IdGenerator INSTANCE = new UuidV7IdGenerator();

    private static final IdGenerator RANDOM = IdGenerator.random();
    private static final HexFormat HEX = HexFormat.of();

    private UuidV7IdGenerator() {}

    @Override
    public String generateTraceId() {
        var random = ThreadLocalRandom.current();
        long mostSignificant =
                (System.currentTimeMillis() << 16) | 0x7000L | (random.nextLong() & 0x0FFFL);
        long leastSignificant = (random.nextLong() >>> 2) | 0x8000000000000000L;
        return HEX.toHexDigits(mostSignificant) + HEX.toHexDigits(leastSignificant);
    }

    @Override
    public String generateSpanId() {
        return RANDOM.generateSpanId();
    }
}
