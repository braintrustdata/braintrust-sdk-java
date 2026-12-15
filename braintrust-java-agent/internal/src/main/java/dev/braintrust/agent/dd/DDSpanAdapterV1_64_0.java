package dev.braintrust.agent.dd;

/** Adapter for AgentSpan.spanContext(), which replaced context() in Datadog 1.64.0. */
final class DDSpanAdapterV1_64_0 extends ReflectiveDDSpanAdapter {
    DDSpanAdapterV1_64_0(Class<?> agentSpanClass, Class<?> agentSpanContextClass)
            throws ReflectiveOperationException {
        super(agentSpanClass, agentSpanContextClass, "spanContext");
    }

    @Override
    public String name() {
        return "1.64.0";
    }
}
