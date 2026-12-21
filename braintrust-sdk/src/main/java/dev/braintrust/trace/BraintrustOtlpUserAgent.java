package dev.braintrust.trace;

import dev.braintrust.BraintrustUserAgent;
import io.opentelemetry.exporter.otlp.internal.OtlpUserAgent;

final class BraintrustOtlpUserAgent {
    // The exporter builder replaces its default for the same header name. Keep both
    // product tokens in one User-Agent value.
    static final String VALUE = OtlpUserAgent.getUserAgent() + " " + BraintrustUserAgent.PRODUCT;

    private BraintrustOtlpUserAgent() {}
}
