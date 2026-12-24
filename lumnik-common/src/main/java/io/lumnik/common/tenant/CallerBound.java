package io.lumnik.common.tenant;

import jakarta.interceptor.InterceptorBinding;

import java.lang.annotation.ElementType;
import java.lang.annotation.Inherited;
import java.lang.annotation.Retention;
import java.lang.annotation.RetentionPolicy;
import java.lang.annotation.Target;

/**
 * Marks a door: its methods run as the {@link Caller} its request carries, bound by the hub's interceptor before the
 * role gate and the transaction. Every class carrying a {@code @Path} carries it ({@code DoorInventoryTest}), in
 * whichever module, which is why it lives here.
 */
@Inherited
@InterceptorBinding
@Target(ElementType.TYPE)
@Retention(RetentionPolicy.RUNTIME)
public @interface CallerBound {}
