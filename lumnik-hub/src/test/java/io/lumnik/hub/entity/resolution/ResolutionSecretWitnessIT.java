package io.lumnik.hub.entity.resolution;

import static java.util.concurrent.TimeUnit.SECONDS;
import static org.assertj.core.api.Assertions.assertThat;

import io.agroal.api.AgroalDataSource;
import io.lumnik.common.sql.Jdbc;
import io.lumnik.hub.testsupport.TestThreads;
import io.quarkus.agroal.DataSource;
import io.quarkus.test.junit.QuarkusTest;
import jakarta.inject.Inject;
import java.util.List;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CountDownLatch;
import java.util.stream.Stream;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.RepeatedTest;
import org.junit.jupiter.api.Test;

/**
 * #2884: two hubs over one database. The first secret recorded for a key id is the one, whether or not a fingerprint was
 * stored with it: a hub that was told it is right goes on resolving with it.
 */
@QuarkusTest
class ResolutionSecretWitnessIT {

  private static final String FIRST = "the-secret-of-the-first-hub-0123456789";
  private static final String SECOND = "the-secret-of-the-second-hub-0123456789";

  @Inject @DataSource("admin") AgroalDataSource admin;

  private final String keyId = "two-hubs-" + System.nanoTime();

  @AfterEach
  void forget() {
    Jdbc.update(admin, "ResolutionSecretWitnessIT.forget", "DELETE FROM platform.key_witness WHERE name LIKE ?",
        ps -> ps.setString(1, "entity-resolution:" + keyId + "%"));
  }

  /** A hub of its own over the same database. */
  private ResolutionSecretWitness hub(String keyId, String secret) {
    FingerprintHmacKey key = new FingerprintHmacKey();
    key.keyId = keyId;
    key.secret = secret;
    key.init();
    ResolutionSecretWitness witness = new ResolutionSecretWitness();
    witness.hmacKey = key;
    witness.adminDs = admin;
    return witness;
  }

  @Test
  void the_first_secret_stays_the_one_before_any_fingerprint_is_stored() {
    ResolutionSecretWitness first = hub(keyId, FIRST);
    ResolutionSecretWitness second = hub(keyId, SECOND);
    assertThat(first.changed()).as("the first hub is told it is right").isFalse();
    assertThat(second.changed()).as("the second one, with another secret").isTrue();
    assertThat(second.changed()).as("asked again").isTrue();
    assertThat(hub(keyId, FIRST).changed()).as("the first one, started again").isFalse();
    assertThat(hub(keyId + "-k2", SECOND).changed()).as("a new key id says the change is meant").isFalse();
  }

  /** #2960 review: a restore under a hub that runs brings the witness of another secret. */
  @Test
  void a_hub_told_it_is_right_asks_again() {
    ResolutionSecretWitness running = hub(keyId, FIRST);
    assertThat(running.changed()).isFalse();
    forget();
    assertThat(hub(keyId, SECOND).changed()).as("the restored database's own hub").isFalse();
    assertThat(running.changed()).as("the one that ran meanwhile").isTrue();
  }

  @RepeatedTest(10)
  void of_two_hubs_started_together_one_is_right() throws Exception {
    CountDownLatch together = new CountDownLatch(1);
    List<CompletableFuture<Boolean>> hubs = Stream.of(FIRST, SECOND).map(secret -> hub(keyId, secret))
        .map(hub -> CompletableFuture.supplyAsync(() -> {
          try {
            together.await();
          } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
          }
          return hub.changed();
        }, TestThreads.OWN)).toList();
    together.countDown();
    assertThat(List.of(hubs.get(0).get(10, SECONDS), hubs.get(1).get(10, SECONDS))).containsExactlyInAnyOrder(true, false);
  }
}
