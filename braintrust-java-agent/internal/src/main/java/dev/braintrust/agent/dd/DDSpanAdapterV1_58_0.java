package dev.braintrust.agent.dd;

/** Adapter for the AgentSpan.context() API shape, supported starting with Datadog 1.58.0. */
final class DDSpanAdapterV1_58_0 extends ReflectiveDDSpanAdapter {
    DDSpanAdapterV1_58_0(Class<?> agentSpanClass, Class<?> agentSpanContextClass)
            throws ReflectiveOperationException {
        super(agentSpanClass, agentSpanContextClass, "context");
    }

    @Override
    public String name() {
        return "1.58.0";
    }
}
