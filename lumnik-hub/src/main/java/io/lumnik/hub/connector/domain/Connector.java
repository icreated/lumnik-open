package io.lumnik.hub.connector.domain;

import java.time.Instant;
import io.lumnik.common.domain.TenantedEntity;
import io.lumnik.hub.connector.api.types.SkipPolicy;
import io.lumnik.hub.connector.api.types.SyncMode;
import io.lumnik.hub.connector.delivery.Expects;
import io.lumnik.hub.connector.persistence.converters.SyncModeConverter;
import jakarta.persistence.*;
import lombok.AccessLevel;
import lombok.Getter;
import lombok.Setter;
import org.hibernate.annotations.JdbcTypeCode;
import org.hibernate.type.SqlTypes;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.UUID;

@Entity
@Table(name = "connector", schema = "connector")
@Getter
@Setter
public class Connector extends TenantedEntity {

  /**
   * Whether this request changed where the connector sends its requests (#2003): an endpoint's credential read back
   * redacted is then not restored, it has to be written again. Never stored.
   */
  @Transient
  private boolean destinationChanged;

  public boolean destinationChanged() { return destinationChanged; }

  public void destinationChanged(boolean changed) { this.destinationChanged = changed; }

  @Id
  @GeneratedValue
  private UUID id;

  @Column(nullable = false, length = 120)
  private String name;

  @Column(name = "type_id", nullable = false, length = 120)
  private String typeId;

  @JdbcTypeCode(SqlTypes.JSON)
  @Column(nullable = false, columnDefinition = "jsonb")
  private Map<String, Object> config = new HashMap<>();

  @Column(name = "credential_id")
  private UUID credentialId;

  @Setter(AccessLevel.NONE)
  @Column(length = 60)
  private String schedule;

  /** When it was given that schedule: a slot already past then is not owed (#2868). */
  @Setter(AccessLevel.NONE)
  @Column(name = "scheduled_since", nullable = false)
  private Instant scheduledSince = Instant.now();

  public void setSchedule(String schedule) {
    if (!Objects.equals(schedule, this.schedule)) scheduledSince = Instant.now();
    this.schedule = schedule;
  }

  /** P10: execution window "HH:MM-HH:MM" (UTC); null = no fence. */
  @Column(name = "run_window", length = 11)
  private String runWindow;

  @Convert(converter = SyncModeConverter.class)
  @Column(name = "sync_mode", nullable = false, length = 20)
  private SyncMode syncMode = new SyncMode.Incremental();

  @JdbcTypeCode(SqlTypes.JSON)
  @Column(name = "skip_policy", nullable = false, columnDefinition = "jsonb")
  private SkipPolicy skipPolicy = new SkipPolicy.SkipUpTo(100);

  @Column(nullable = false)
  private boolean enabled = true;

  /**
   * #2274: moved by every change of what a delivery expectation reads — {@code enabled}, the type, the fingerprint of
   * {@code config.expects} — in the door's own transaction, so the observation (on another datasource) learns of a
   * disable and enable even when the door's prompt reconcile was lost. An identical write moves nothing.
   */
  @Column(name = "delivery_epoch", nullable = false)
  @Setter(AccessLevel.NONE)
  private long deliveryEpoch;

  public void setEnabled(boolean enabled) {
    if (this.enabled != enabled) deliveryEpoch++;
    this.enabled = enabled;
  }

  public void setTypeId(String typeId) {
    if (this.typeId != null && !this.typeId.equals(typeId)) deliveryEpoch++;
    this.typeId = typeId;
  }

  public void setConfig(Map<String, Object> config) {
    Object before = this.config == null ? null : this.config.get("expects");
    Object after = config == null ? null : config.get("expects");
    if (!Objects.equals(Expects.fingerprintOf(before), Expects.fingerprintOf(after))) deliveryEpoch++;
    this.config = config;
  }

  @JdbcTypeCode(SqlTypes.ARRAY)
  @Column(name = "tags", nullable = false, columnDefinition = "text[]")
  private List<String> tags = new ArrayList<>();
}
