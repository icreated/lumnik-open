package io.lumnik.hub.tenant;

import io.lumnik.common.tenant.Caller;
import io.lumnik.common.tenant.CallerBound;
import io.quarkus.arc.Arc;
import jakarta.annotation.Priority;
import jakarta.inject.Inject;
import jakarta.interceptor.AroundInvoke;
import jakarta.interceptor.Interceptor;
import jakarta.interceptor.InvocationContext;

import java.util.Optional;

/**
 * {@link CallerBound}: a door's method runs as the {@link Caller} its request carries, bound around it and put back
 * after it, an exception included. First of the hub's interceptors ({@code PLATFORM_BEFORE}): the deployment-wide
 * check ({@code + 100}), the transaction ({@code + 200}) and the role gate ({@code APPLICATION + 100}) all run as the
 * caller, as they did when the request's thread carried it.
 *
 * <p>A call no filter claimed (no request, or a request that authenticated nobody) runs as the thread stands: a test
 * that binds a tenant itself and calls a door directly keeps it.
 */
@CallerBound
@Interceptor
@Priority(Interceptor.Priority.PLATFORM_BEFORE)
public class CallerBinding {

    @Inject RequestCaller requestCaller;

    @AroundInvoke
    Object bind(InvocationContext ctx) throws Exception {
        Optional<Caller> caller = Arc.container().requestContext().isActive() ? requestCaller.get() : Optional.empty();
        return caller.isPresent() ? caller.get().call(ctx::proceed) : ctx.proceed();
    }
}
