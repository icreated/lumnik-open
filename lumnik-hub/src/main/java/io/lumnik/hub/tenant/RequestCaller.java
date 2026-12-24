package io.lumnik.hub.tenant;

import io.lumnik.common.tenant.Caller;
import jakarta.enterprise.context.RequestScoped;
import jakarta.ws.rs.container.ContainerRequestContext;

import java.util.Optional;

/**
 * The {@link Caller} of this request, claimed once by the filter that authenticates it ({@link TenantContextFilter},
 * or SCIM's in the pro edition). Two readers, one write: the filters after it read the request property
 * ({@link Caller#runFor}, from any module), the doors' interceptor reads this bean ({@link CallerBinding}).
 */
@RequestScoped
public class RequestCaller {

    private Caller caller;

    /** This request runs as {@code caller}: every later filter and the door's method. */
    public void claim(ContainerRequestContext ctx, Caller caller) {
        this.caller = caller;
        ctx.setProperty(Caller.PROPERTY, caller);
    }

    Optional<Caller> get() {
        return Optional.ofNullable(caller);
    }
}
