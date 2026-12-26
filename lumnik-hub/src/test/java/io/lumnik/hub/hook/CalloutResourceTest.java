package io.lumnik.hub.hook;

import jakarta.ws.rs.NotFoundException;
import org.junit.jupiter.api.Test;

import java.util.Map;
import java.util.Optional;

import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

/** #2658: a callout no hook declares is refused in the caller's own words, never by the hub's Java class name. */
class CalloutResourceTest {

    @Test
    void anUnknownCalloutIsNamedAsTheCallerWroteIt() {
        CalloutResource door = new CalloutResource();
        door.registry = mock(HookRegistry.class);
        when(door.registry.findCallout(anyString(), anyString())).thenReturn(Optional.empty());

        assertThatThrownBy(() -> door.callout("crm", "Customer", "email", Map.of()))
            .isInstanceOf(NotFoundException.class)
            .hasMessage("No callout for crm/Customer#email");
    }
}
