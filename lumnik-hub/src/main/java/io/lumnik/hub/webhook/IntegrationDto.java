package io.lumnik.hub.webhook;

import com.fasterxml.jackson.annotation.JsonInclude;

import java.time.OffsetDateTime;
import java.util.List;

public record IntegrationDto(
    Long id,
    String name,
    String targetUrl,
    String platform,
    AuthMode authMode,
    List<String> eventTypes,
    boolean enabled,
    boolean hasSecret,
    /** The target did not answer several times in a row: its deliveries wait until then. Absent when it does not rest. */
    @JsonInclude(JsonInclude.Include.NON_NULL) OffsetDateTime restingUntil,
    /** Deliveries not sent yet: the target rests, or fails, or the integration is switched off. */
    long waiting,
    /** Since when the oldest of them waits, and when it is dropped, unsent. Absent when none waits, the second also when they are kept for ever. */
    @JsonInclude(JsonInclude.Include.NON_NULL) OffsetDateTime waitingSince,
    @JsonInclude(JsonInclude.Include.NON_NULL) OffsetDateTime waitingDroppedAt,
    /** What a write says of an event type nothing publishes (#2896); absent when there is nothing to say, and on a read. */
    @JsonInclude(JsonInclude.Include.NON_EMPTY) List<String> warnings
) {
    public static IntegrationDto from(WebhookEndpoint e, WebhookDeliveryRepository.Queue queue) {
        return from(e, queue, List.of());
    }

    public static IntegrationDto from(WebhookEndpoint e, WebhookDeliveryRepository.Queue queue, List<String> warnings) {
        return new IntegrationDto(
            e.getId(),
            e.getName(),
            e.getTargetUrl(),
            e.getPlatform(),
            e.getAuthMode(),
            e.getEventTypes(),
            e.isEnabled(),
            e.getSecretEncrypted() != null,
            e.getRestingUntil() != null && e.getRestingUntil().isAfter(OffsetDateTime.now()) ? e.getRestingUntil() : null,
            queue.waiting(), queue.since(), queue.droppedAt(), warnings
        );
    }
}
