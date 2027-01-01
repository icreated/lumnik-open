package io.lumnik.hub.security;

import io.agroal.api.AgroalDataSource;
import io.lumnik.common.sql.Jdbc;
import io.lumnik.hub.entity.resolution.ResolutionSecretWitness;
import io.lumnik.hub.secret.SecretUnreadableException;
import io.quarkus.agroal.DataSource;
import io.quarkus.runtime.StartupEvent;
import jakarta.annotation.Priority;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.enterprise.event.Observes;
import jakarta.inject.Inject;
import java.time.Duration;
import java.time.Instant;
import java.time.InstantSource;
import java.util.ArrayList;
import java.util.List;
import java.util.Optional;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.FutureTask;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import java.util.stream.Collectors;
import java.util.stream.Stream;
import org.eclipse.microprofile.config.inject.ConfigProperty;
import org.jboss.logging.Logger;

/**
 * Says at startup, and in {@code /api/platform/health}, which key is not the one the hub's data was stored with (#2884): a
 * hub restored with a new {@code .env}, most often.
 *
 * <p>What was encrypted is its own witness: each stored value is read with the key in use, and those it does not read are
 * named, so entering them again is enough to be right again. The secret that fingerprints the resolved customers has its own
 * ({@link ResolutionSecretWitness}). The hub starts all the same: the rest of it serves, and a lost key is a reason to enter
 * the secrets again, not to stay down.
 */
@ApplicationScoped
public class StoredKeys {

    private static final Logger LOG = Logger.getLogger(StoredKeys.class);

    /** As many values as one statement decrypts, which is slow on purpose; the check reads them all, page after page. */
    private static final int PAGE = 1000;
    private static final int NAMED = 5;
    /** How long a verdict stands, ok or not: a monitor asks for the health every few seconds. */
    private static final Duration KEPT = Duration.ofMinutes(1);
    /**
     * How old a verdict may be that serves while the values are read again, when that outlasts {@link #PATIENCE}: a monitor
     * that asks every five minutes still gets one, and an older one says nothing of today's.
     */
    private static final Duration SERVED = Duration.ofMinutes(10);
    /** How long a caller waits for the check that runs: longer than a few secrets take, shorter than a probe waits. */
    private static final Duration PATIENCE = Duration.ofSeconds(1);

    /** A column a key encrypts, and the type of its table's id. */
    private record Store(String table, String column, String id) {}

    private static final Store SECRETS = new Store("platform.secret", "value_encrypted", "uuid");
    private static final Store CREDENTIALS = new Store("connector.connector_credential", "ciphertext", "uuid");
    private static final Store WEBHOOKS = new Store("core.webhook_endpoint", "secret_encrypted", "bigint");

    @Inject
    @DataSource("admin")
    AgroalDataSource admin;

    @Inject ResolutionSecretWitness resolution;

    @ConfigProperty(name = "lumnik.secret.master-key")
    String masterKey;

    @ConfigProperty(name = "lumnik.crypto.secret-key")
    String cryptoKey;

    InstantSource clock = InstantSource.system();

    /** What was found last, and when; null until every value was read once. */
    private volatile Verdict last;
    /** The check that runs; null when none does. */
    private FutureTask<Void> running;

    /** {@code wrong}: the keys that are not the right ones; empty when that could not be asked. */
    private record Verdict(Optional<List<String>> wrong, Instant at) {
        /**
         * A key does not change while the hub runs, but the values do: entered again, or stored with another key by another
         * hub or a restore.
         */
        boolean isYoungerThan(Duration age, Instant now) {
            return at.plus(age).isAfter(now);
        }
    }

    /** The values {@code key} does not read, of the {@code of} asked in the tables that hold them. */
    record Unread(String key, int of, List<String> names) {}

    private record Stored(String id, String name) {}

    /** After the migrations, and on a thread of its own: it holds no start. */
    void onStart(@Observes @Priority(100) StartupEvent ev) {
        running();
    }

    /**
     * The keys that are not the right ones, by their environment names; empty when that could not be asked, or while the
     * values are read and no recent verdict is there.
     */
    public Optional<List<String>> wrong() {
        Verdict verdict = last;
        if (verdict != null && verdict.isYoungerThan(KEPT, clock.instant())) return verdict.wrong();
        try {
            running().get(PATIENCE.toMillis(), TimeUnit.MILLISECONDS);
        } catch (TimeoutException stillReading) {
            LOG.debug("the stored values are still read");
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        } catch (ExecutionException e) {
            throw new IllegalStateException(e);   // an Error: the check says the rest itself
        }
        verdict = last;
        return verdict != null && verdict.isYoungerThan(SERVED, clock.instant()) ? verdict.wrong() : Optional.empty();
    }

    /** One check at a time, on a thread of its own: whoever asks meanwhile takes its answer. */
    private synchronized FutureTask<Void> running() {
        if (running == null || running.isDone()) {
            running = new FutureTask<>(() -> {
                try {
                    check();
                } catch (RuntimeException e) {
                    LOG.warn("the keys the hub was started with could not be checked", e);
                    last = new Verdict(Optional.empty(), clock.instant());
                }
            }, null);
            Thread.ofVirtual().name("stored-keys").start(running);
        }
        return running;
    }

    List<String> check() {
        List<String> before = last == null ? List.of() : last.wrong().orElse(List.of());
        List<String> now = new ArrayList<>();
        for (Unread unread : unread()) {
            now.add(unread.key());
            if (before.contains(unread.key())) continue;   // once per key, not once per question
            LOG.errorf("%s is not the key %d of the %d values it protects were stored with: %s. Put the old key back, or enter "
                    + "them again. See docs/operations/backup-restore.md#started-with-other-keys", unread.key(), unread.names().size(),
                unread.of(), unread.names().stream().limit(NAMED).collect(Collectors.joining(", "))
                    + (unread.names().size() > NAMED ? ", …" : ""));
        }
        if (resolution.changed()) {
            now.add(ResolutionSecretWitness.ENV);
            if (!before.contains(ResolutionSecretWitness.ENV)) LOG.error(ResolutionSecretWitness.SENTENCE);
        }
        last = new Verdict(Optional.of(List.copyOf(now)), clock.instant());
        return now;
    }

    /** Per key that does not read everything it protects: what it does not read. */
    List<Unread> unread() {
        return Stream.of(ask("LUMNIK_SECRET_MASTER_KEY", masterKey, SECRETS),
            ask("LUMNIK_CRYPTO_SECRET_KEY", cryptoKey, CREDENTIALS, WEBHOOKS)).filter(u -> !u.names().isEmpty()).toList();
    }

    private Unread ask(String key, String value, Store... stores) {
        int of = 0;
        List<String> names = new ArrayList<>();
        for (Store store : stores) {
            for (List<Stored> page = page(store, null); !page.isEmpty(); page = page.size() < PAGE ? List.of() : page(store, page.getLast())) {
                of += page.size();
                if (readsAll(page, value, store)) continue;
                page.stream().filter(s -> !reads(s.id(), value, store)).map(Stored::name).forEach(names::add);
            }
        }
        return new Unread(key, of, names.stream().sorted().toList());
    }

    /**
     * The values stored after {@code last} in the order of their ids, {@code s.id}: a bare {@code id} would be the text the
     * statement gives, and 10 is before 9 there. The first ones when {@code last} is null.
     */
    private List<Stored> page(Store store, Stored last) {
        return Jdbc.query(admin, "StoredKeys.stored", "SELECT s.id::text, name || ' (tenant ' || tenant_id || ')' " + kept(store)
                + (last == null ? "" : " AND s.id > ?::" + store.id()) + " ORDER BY s.id LIMIT " + PAGE,
            ps -> {
                if (last != null) ps.setString(1, last.id());
            }, rs -> new Stored(rs.getString(1), rs.getString(2)));
    }

    private static String kept(Store store) {
        return "FROM " + store.table() + " s WHERE deleted_at IS NULL AND " + store.column() + " IS NOT NULL";
    }

    /** The common case, in one statement: the right key. */
    private boolean readsAll(List<Stored> page, String key, Store store) {
        return decrypts("SELECT count(public.pgp_sym_decrypt(" + store.column() + ", ?)) " + kept(store)
            + " AND s.id BETWEEN ?::" + store.id() + " AND ?::" + store.id(), ps -> {
                ps.setString(1, key);
                ps.setString(2, page.getFirst().id());
                ps.setString(3, page.getLast().id());
            });
    }

    private boolean reads(String id, String key, Store store) {
        return decrypts("SELECT count(public.pgp_sym_decrypt(" + store.column() + ", ?)) FROM " + store.table() + " WHERE id = ?::"
            + store.id(), ps -> {
                ps.setString(1, key);
                ps.setString(2, id);
            });
    }

    private boolean decrypts(String sql, Jdbc.Binder binder) {
        try {
            Jdbc.queryOne(admin, "StoredKeys.decrypts", sql, binder, rs -> rs.getLong(1));
            return true;
        } catch (RuntimeException e) {
            if (SecretUnreadableException.causedBy(e)) return false;
            throw e;
        }
    }
}
