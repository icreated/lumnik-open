package io.lumnik.hub.security;

import static org.assertj.core.api.Assertions.assertThat;

import io.agroal.api.AgroalDataSource;
import io.lumnik.common.sql.Jdbc;
import io.lumnik.hub.testsupport.TestSecrets;
import io.quarkus.agroal.DataSource;
import io.quarkus.arc.ClientProxy;
import io.quarkus.test.junit.QuarkusTest;
import jakarta.inject.Inject;
import java.time.Duration;
import java.time.InstantSource;
import java.util.List;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

/**
 * #2884: a hub started with another key than the one its secrets were stored with says which. The key is swapped on the
 * live bean and put back after each test.
 */
@QuarkusTest
class StoredKeysIT {

    private static final long T = 98_640L;

    @Inject StoredKeys keys;
    @Inject TestSecrets secrets;
    @Inject @DataSource("admin") AgroalDataSource admin;

    private StoredKeys live;
    private String master;
    private String crypto;

    @BeforeEach
    void seed() {
        live = ClientProxy.unwrap(keys);
        master = live.masterKey;
        crypto = live.cryptoKey;
        secrets.put(T, "STORED_KEYS_PW", "s3cret", List.of());
    }

    @AfterEach
    void restore() {
        live.masterKey = master;
        live.cryptoKey = crypto;
        live.check();
        Jdbc.update(admin, "StoredKeysIT.clean", "DELETE FROM platform.secret WHERE tenant_id IN (?, ?)", ps -> {
            ps.setLong(1, T);
            ps.setLong(2, T + 1);
        });
        Jdbc.update(admin, "StoredKeysIT.clean", "DELETE FROM core.webhook_endpoint WHERE tenant_id = ?", ps -> ps.setLong(1, T));
        Jdbc.update(admin, "StoredKeysIT.clean", "DELETE FROM connector.connector_credential WHERE tenant_id = ?",
            ps -> ps.setLong(1, T));
    }

    private List<String> unread(String key) {
        return live.unread().stream().filter(u -> u.key().equals(key)).flatMap(u -> u.names().stream()).toList();
    }

    @Test
    void theKeyThatStoredThemReadsThem() {
        assertThat(unread("LUMNIK_SECRET_MASTER_KEY")).doesNotContain("STORED_KEYS_PW (tenant " + T + ")");
    }

    @Test
    void anotherMasterKeyIsNamedWithTheSecretsItCannotRead() {
        live.masterKey = "another-master-key-of-a-new-env";
        assertThat(unread("LUMNIK_SECRET_MASTER_KEY")).contains("STORED_KEYS_PW (tenant " + T + ")");
        assertThat(live.check()).contains("LUMNIK_SECRET_MASTER_KEY");
        assertThat(live.wrong().orElseThrow()).as("what the health says").contains("LUMNIK_SECRET_MASTER_KEY");

        live.masterKey = master;
        assertThat(unread("LUMNIK_SECRET_MASTER_KEY")).as("the old key back").doesNotContain("STORED_KEYS_PW (tenant " + T + ")");
    }

    @Test
    void theOtherKeyIsJudgedOnTheCredentialsItStored() {
        Jdbc.update(admin, "StoredKeysIT.credential", "INSERT INTO connector.connector_credential "
            + "(tenant_id, name, kind, ciphertext, iv) VALUES (?, 'stored-keys-erp', 'Basic', public.pgp_sym_encrypt('u:p', ?), ''::bytea)",
            ps -> {
                ps.setLong(1, T);
                ps.setString(2, crypto);
            });
        assertThat(unread("LUMNIK_CRYPTO_SECRET_KEY")).doesNotContain("stored-keys-erp (tenant " + T + ")");
        live.cryptoKey = "another-crypto-key-of-a-new-env";
        assertThat(unread("LUMNIK_CRYPTO_SECRET_KEY")).contains("stored-keys-erp (tenant " + T + ")");
    }

    /** #2960 review: the health said ok for as long as the hub ran, whatever was stored meanwhile. */
    @Test
    void aSecretStoredWithAnotherKeyAfterTheFirstOkIsSaid() {
        StoredKeys mine = onThisTenantAlone();
        secretOfAnotherKey(T + 1, "LEFT_BY_ANOTHER_CLASS");
        assertThat(mine.wrong()).contains(List.of());
        secretOfAnotherKey(T, "STORED_LATER");
        assertThat(mine.wrong()).as("within the minute").contains(List.of());
        mine.clock = InstantSource.offset(InstantSource.system(), Duration.ofSeconds(61));
        assertThat(mine.wrong()).contains(List.of("LUMNIK_SECRET_MASTER_KEY"));
    }

    /** The check over the same database, of the values of this class: another one may leave a secret no key reads. */
    private StoredKeys onThisTenantAlone() {
        StoredKeys mine = new StoredKeys() {
            @Override List<Unread> unread() {
                return super.unread().stream().map(u -> new Unread(u.key(), u.of(), u.names().stream()
                    .filter(name -> name.endsWith("(tenant " + T + ")")).toList())).filter(u -> !u.names().isEmpty()).toList();
            }
        };
        mine.admin = admin;
        mine.resolution = live.resolution;
        mine.masterKey = master;
        mine.cryptoKey = crypto;
        return mine;
    }

    private void secretOfAnotherKey(long tenant, String name) {
        Jdbc.update(admin, "StoredKeysIT.otherKey", "INSERT INTO platform.secret (id, tenant_id, name, value_encrypted) "
            + "VALUES (gen_random_uuid(), ?, ?, public.pgp_sym_encrypt('v', 'the-key-of-another-hub'))", ps -> {
                ps.setLong(1, tenant);
                ps.setString(2, name);
            });
    }

    /** #2960 review: the values of the first page were entered again, one further on was not. */
    @Test
    void aValuePastTheFirstThousandIsReadToo() {
        Jdbc.update(admin, "StoredKeysIT.many", "INSERT INTO platform.secret (id, tenant_id, name, value_encrypted) "
            + "SELECT gen_random_uuid(), ?, 'A_' || lpad(n::text, 5, '0'), public.pgp_sym_encrypt('v', ?) FROM generate_series(1, 1100) n", ps -> {
                ps.setLong(1, T);
                ps.setString(2, master);
            });
        Jdbc.update(admin, "StoredKeysIT.old", "UPDATE platform.secret SET value_encrypted = public.pgp_sym_encrypt('v', 'the-old-one') "
            + "WHERE tenant_id = ? AND name IN ('STORED_KEYS_PW', 'A_00550')", ps -> ps.setLong(1, T));
        assertThat(unread("LUMNIK_SECRET_MASTER_KEY")).contains("STORED_KEYS_PW (tenant " + T + ")", "A_00550 (tenant " + T + ")")
            .doesNotContain("A_00001 (tenant " + T + ")");
    }

    /** The ids of the webhooks are numbers: 986400100 comes after 98640012, not between 98640010 and 98640011. */
    @Test
    void everyWebhookTokenIsRead() {
        for (int id = 98_640_008; id <= 98_640_012; id++) webhook(id, crypto);
        webhook(986_400_100, "the-old-one");
        assertThat(unread("LUMNIK_CRYPTO_SECRET_KEY")).contains("hook-986400100 (tenant " + T + ")")
            .doesNotContain("hook-98640012 (tenant " + T + ")");
        live.cryptoKey = "another-crypto-key-of-a-new-env";
        assertThat(unread("LUMNIK_CRYPTO_SECRET_KEY")).contains("hook-98640009 (tenant " + T + ")", "hook-98640012 (tenant " + T + ")");
    }

    private void webhook(long id, String key) {
        Jdbc.update(admin, "StoredKeysIT.webhook", "INSERT INTO core.webhook_endpoint (id, tenant_id, name, target_url, event_types, secret_encrypted) "
            + "VALUES (?, ?, 'hook-' || ?, 'https://example.com/h', '{}', public.pgp_sym_encrypt('t', ?))", ps -> {
                ps.setLong(1, id);
                ps.setLong(2, T);
                ps.setLong(3, id);
                ps.setString(4, key);
            });
    }

    /** A row marked deleted is no secret of the tenant any more. */
    @Test
    void aDeletedSecretIsNotAsked() {
        Jdbc.update(admin, "StoredKeysIT.delete", "UPDATE platform.secret SET deleted_at = now() WHERE tenant_id = ?",
            ps -> ps.setLong(1, T));
        live.masterKey = "another-master-key-of-a-new-env";
        assertThat(unread("LUMNIK_SECRET_MASTER_KEY")).doesNotContain("STORED_KEYS_PW (tenant " + T + ")");
    }
}
