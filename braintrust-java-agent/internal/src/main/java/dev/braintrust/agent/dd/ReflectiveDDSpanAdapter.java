package dev.braintrust.agent.dd;

import datadog.trace.api.DDTraceId;
import datadog.trace.api.interceptor.MutableSpan;
import java.lang.reflect.Method;
import java.lang.reflect.Modifier;
import java.util.Collections;
import java.util.Map;
import java.util.Optional;
import java.util.WeakHashMap;

/** Shared ID extraction for Datadog APIs that expose an AgentSpanContext. */
abstract class ReflectiveDDSpanAdapter implements DDSpanAdapter {
    private final Method contextMethod;
    private final Method getTraceIdMethod;
    private final Method getSpanIdMethod;
    private final Map<Class<?>, Optional<Method>> getParentIdMethods =
            Collections.synchronizedMap(new WeakHashMap<>());

    ReflectiveDDSpanAdapter(
            Class<?> agentSpanClass, Class<?> agentSpanContextClass, String contextAccessor)
            throws ReflectiveOperationException {
        contextMethod = accessor(agentSpanClass, contextAccessor, agentSpanContextClass);
        getTraceIdMethod = accessor(agentSpanContextClass, "getTraceId", DDTraceId.class);
        getSpanIdMethod = accessor(agentSpanContextClass, "getSpanId", long.class);
    }

    private static Method accessor(Class<?> owner, String name, Class<?> returnType)
            throws NoSuchMethodException {
        Method method = owner.getMethod(name);
        if (Modifier.isStatic(method.getModifiers())
                || !returnType.isAssignableFrom(method.getReturnType())) {
            throw new NoSuchMethodException(
                    "Incompatible accessor "
                            + method
                            + "; expected public non-static "
                            + returnType.getTypeName()
                            + " "
                            + owner.getName()
                            + "."
                            + name
                            + "()");
        }
        return method;
    }

    @Override
    public Object context(MutableSpan span) throws ReflectiveOperationException {
        return contextMethod.invoke(span);
    }

    @Override
    public DDTraceId traceId(Object context) throws ReflectiveOperationException {
        return (DDTraceId) getTraceIdMethod.invoke(context);
    }

    @Override
    public long spanId(Object context) throws ReflectiveOperationException {
        return (long) getSpanIdMethod.invoke(context);
    }

    @Override
    public long parentId(Object context) throws ReflectiveOperationException {
        Optional<Method> method = getParentIdMethod(context.getClass());
        return method.isPresent() ? (long) method.get().invoke(context) : 0;
    }

    private Optional<Method> getParentIdMethod(Class<?> agentSpanContextClass) {
        synchronized (getParentIdMethods) {
            Optional<Method> cached = getParentIdMethods.get(agentSpanContextClass);
            if (cached != null) {
                return cached;
            }

            Optional<Method> resolved;
            try {
                resolved = Optional.of(agentSpanContextClass.getMethod("getParentId"));
            } catch (NoSuchMethodException e) {
                resolved = Optional.empty();
            }
            getParentIdMethods.put(agentSpanContextClass, resolved);
            return resolved;
        }
    }
}
