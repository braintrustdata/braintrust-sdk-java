package dev.braintrust.agent.dd;

import datadog.trace.api.DDTraceId;
import datadog.trace.api.interceptor.MutableSpan;

/** Extracts IDs through one supported Datadog runtime API shape. */
interface DDSpanAdapter {
    String name();

    Object context(MutableSpan span) throws ReflectiveOperationException;

    DDTraceId traceId(Object context) throws ReflectiveOperationException;

    long spanId(Object context) throws ReflectiveOperationException;

    long parentId(Object context) throws ReflectiveOperationException;
}
