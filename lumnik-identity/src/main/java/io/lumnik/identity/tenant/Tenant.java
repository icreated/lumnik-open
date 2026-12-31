package io.lumnik.identity.tenant;

import io.lumnik.common.audit.Auditable;
import io.lumnik.common.domain.AuditedEntity;
import jakarta.persistence.*;
import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.Size;
import java.time.Instant;
import lombok.Getter;
import lombok.NoArgsConstructor;
import lombok.Setter;

import static lombok.AccessLevel.PROTECTED;

// archivedAt: a pause and a resumption read as what they did, not as an empty UPDATE
@Auditable(fields = {"code", "name", "archivedAt"})
@Getter
@NoArgsConstructor(access = PROTECTED)
@Entity
@Table(schema = "identity", name = "tenant", uniqueConstraints = {
    @UniqueConstraint(name = "uq_tenant_code", columnNames = "code")
})
public class Tenant extends AuditedEntity {

    /**
     * The advisory lock a tenant's creation takes exclusively, to its commit; a deployment-wide write takes it shared
     * while it counts the tenants and writes (#1991). So no write is allowed by a count a creation makes stale.
     */
    public static final String CREATION_LOCK = "identity.tenant:creation";

    /** The tenant the shipped realm's hubadmin claims (V17): the hub's own, which operates the others. */
    public static final long HUBADMIN = 11;

    @Id
    @GeneratedValue(strategy = GenerationType.SEQUENCE, generator = "tenant_seq")
    @SequenceGenerator(name = "tenant_seq", sequenceName = "identity.tenant_id_seq", allocationSize = 1)
    @Column(name = "id")
    private Long id;

    @Setter
    @NotBlank
    @Size(max = 40)
    @Column(name = "code", nullable = false, length = 40)
    private String code;

    @Setter
    @NotBlank
    @Size(max = 60)
    @Column(name = "name", nullable = false, length = 60)
    private String name;

    @Setter
    @Size(max = 255)
    @Column(name = "description", length = 255)
    private String description;

    /** When the tenant last came back from a pause; {@code null} when it never was in one (#2869). */
    @Column(name = "resumed_at")
    private Instant resumedAt;

    public Tenant(String code, String name) {
        this.code = code.strip();
        this.name = name.strip();
    }

    /**
     * Pauses the tenant (#2869): the hub refuses its callers from the next request on and starts none of its work. Its data,
     * its configuration and what waits are kept. One already paused stays paused since the first time.
     */
    public void pause() {
        if (isActive()) archive();
    }

    /** Ends the pause: what waited leaves, counted from now. */
    public void resume() {
        if (isActive()) return;
        unarchive();
        resumedAt = Instant.now();
    }
}
