package dev.braintrust.agent.dd;

import java.util.ArrayList;
import java.util.List;
import java.util.StringJoiner;

/** Selects a fully initialized adapter by runtime capabilities, not version numbers. */
final class DDCompatibility {
    @FunctionalInterface
    interface AdapterFactory {
        DDSpanAdapter create(Class<?> agentSpanClass, Class<?> agentSpanContextClass)
                throws ReflectiveOperationException;
    }

    record Candidate(String name, AdapterFactory factory) {}

    private static final List<Candidate> CANDIDATES =
            List.of(
                    new Candidate("1.64.0", DDSpanAdapterV1_64_0::new),
                    new Candidate("1.58.0", DDSpanAdapterV1_58_0::new));

    private DDCompatibility() {}

    static DDSpanAdapter resolve() throws ReflectiveOperationException {
        try {
            return resolve(
                    Class.forName(
                            "datadog.trace.bootstrap.instrumentation.api.AgentSpan", false, null),
                    Class.forName(
                            "datadog.trace.bootstrap.instrumentation.api.AgentSpanContext",
                            false,
                            null));
        } catch (ClassNotFoundException | SecurityException | LinkageError e) {
            throw new ReflectiveOperationException(
                    "Cannot load Datadog bootstrap span API: " + e, e);
        }
    }

    static DDSpanAdapter resolve(Class<?> agentSpanClass, Class<?> agentSpanContextClass)
            throws ReflectiveOperationException {
        StringJoiner diagnostics = new StringJoiner("; ");
        List<Throwable> failures = new ArrayList<>();
        for (Candidate candidate : CANDIDATES) {
            try {
                return candidate.factory().create(agentSpanClass, agentSpanContextClass);
            } catch (ReflectiveOperationException | SecurityException | LinkageError e) {
                diagnostics.add(candidate.name() + ": " + e);
                failures.add(e);
            }
        }
        ReflectiveOperationException failure =
                new ReflectiveOperationException(
                        "No compatible Datadog span adapter: " + diagnostics);
        failures.forEach(failure::addSuppressed);
        throw failure;
    }
}
