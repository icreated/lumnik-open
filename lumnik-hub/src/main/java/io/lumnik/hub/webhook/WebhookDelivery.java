package io.lumnik.hub.webhook;

import jakarta.persistence.*;
import lombok.Getter;
import lombok.NoArgsConstructor;
import lombok.Setter;
import io.lumnik.hub.sql.PgText;
import org.hibernate.annotations.JdbcTypeCode;
import org.hibernate.type.SqlTypes;

import java.time.OffsetDateTime;

import static lombok.AccessLevel.PROTECTED;

@Getter @Setter
@NoArgsConstructor(access = PROTECTED)
@Entity
@Table(schema = "core", name = "webhook_delivery")
public class WebhookDelivery {

    @Id
    @GeneratedValue(strategy = GenerationType.SEQUENCE, generator = "wd_seq")
    @SequenceGenerator(name = "wd_seq", sequenceName = "core.webhook_delivery_id_seq",
                       allocationSize = 1)
    private Long id;

    @Column(name = "tenant_id", nullable = false)
    private Long tenantId;

    @Column(name = "endpoint_id", nullable = false)
    private Long endpointId;

    @Column(name = "event_type", nullable = false, length = 120)
    private String eventType;

    /**
     * The event as PostgreSQL keeps it, its text: every delivery of it — the first, a retry, a replay — sends these
     * bytes, so a number reaches the receiver digit for digit, never through a double (#2213, spec §11).
     */
    @JdbcTypeCode(SqlTypes.JSON)
    @Column(name = "payload", nullable = false, columnDefinition = "jsonb")
    private String payload;

    @Column(name = "http_status")
    private Integer httpStatus;

    @Column(name = "response_body", columnDefinition = "text")
    private String responseBody;

    @Column(name = "error", columnDefinition = "text")
    private String error;

    @Column(name = "duration_ms")
    private Integer durationMs;

    @Column(name = "attempted_at", nullable = false)
    private OffsetDateTime attemptedAt = OffsetDateTime.now();

    @Column(name = "event_id")
    private Long eventId;

    @Column(name = "attempts", nullable = false)
    private int attempts = 1;

    @Column(name = "succeeded", nullable = false)
    private boolean succeeded;

    /** Retry lease (V37): a sweep owns this row until this instant. NULL = unclaimed. */
    @Column(name = "claimed_until")
    private OffsetDateTime claimedUntil;

    // Remote text (the endpoint's answer, or an error built from it): through PgText (#943).
    // Hand-written rather than Lombok's so every write through this entity passes here; no
    // native statement writes these two columns.
    public void setResponseBody(String responseBody) { this.responseBody = PgText.storable(responseBody); }
    public void setError(String error) { this.error = PgText.storable(error); }
}
