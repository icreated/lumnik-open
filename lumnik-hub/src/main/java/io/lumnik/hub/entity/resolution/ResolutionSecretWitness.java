package io.lumnik.hub.entity.resolution;

import io.agroal.api.AgroalDataSource;
import io.lumnik.common.sql.Jdbc;
import io.quarkus.agroal.DataSource;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.inject.Inject;
import org.jboss.logging.Logger;

import java.nio.charset.StandardCharsets;
import java.util.Arrays;

/**
 * Whether the hub runs with the secret its resolved rows were matched with (#2884). Under another one no stored fingerprint
 * compares equal: a pass turns every row an {@code exact:} rule linked ambiguous, a new customer stays cut in two, and the
 * old secret put back afterwards mends neither. So a pass asks first, and resolves nothing.
 *
 * <p>The witness is a fixed text fingerprinted with the secret, one per key id, kept in {@code platform.key_witness} (V174)
 * the first time the hub runs with that id: a hub upgraded with its right secret records it then. A backup of before V174
 * brings none, so the first start on it must have the right secret: nothing stored tells it from another
 * (docs/operations/backup-restore.md gives the way back).
 *
 * <p>The first secret recorded for a key id stays the one, even before any fingerprint is stored: another hub over the same
 * database may have been told it is right, and goes on with it. A new {@code LUMNIK_ENTITY_RESOLUTION_HMAC_KEY_ID} is how an
 * operator says the change is meant.
 */
@ApplicationScoped
public class ResolutionSecretWitness {

  public static final String ENV = "LUMNIK_ENTITY_RESOLUTION_HMAC_SECRET";

  /** What the log, the resolve door and a pass all say. */
  public static final String SENTENCE = ENV + " is not the secret this database resolves customers with, so nothing is resolved: "
      + "put the old secret back, restart the hub, then run lm entity resolve. If it is lost, see "
      + "docs/entities-resolution.md#operating-it";

  private static final Logger LOG = Logger.getLogger(ResolutionSecretWitness.class);
  private static final String TEXT = "lumnik entity resolution witness";

  @Inject FingerprintHmacKey hmacKey;

  @Inject
  @DataSource("admin")
  AgroalDataSource adminDs;

  void require() {
    if (changed()) throw new ResolutionSecretChangedException();
  }

  /** Asked of the database each time: a restore under a hub that runs brings another witness. */
  public boolean changed() {
    byte[] mine = hmacKey.mac(TEXT.getBytes(StandardCharsets.UTF_8));
    String name = "entity-resolution:" + hmacKey.keyId();
    int recorded = Jdbc.update(adminDs, "ResolutionSecretWitness.record",
        "INSERT INTO platform.key_witness (name, witness) VALUES (?, ?) ON CONFLICT (name) DO NOTHING", ps -> {
          ps.setString(1, name);
          ps.setBytes(2, mine);
        });
    if (recorded > 0) LOG.infof("%s of this start is kept as the right one: the hub had no witness of it", ENV);
    byte[] kept = Jdbc.queryOne(adminDs, "ResolutionSecretWitness.read",
        "SELECT witness FROM platform.key_witness WHERE name = ?", ps -> ps.setString(1, name), rs -> rs.getBytes(1)).orElseThrow();
    return !Arrays.equals(mine, kept);
  }
}
