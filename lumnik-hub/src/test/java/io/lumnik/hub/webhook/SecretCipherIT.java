package io.lumnik.hub.webhook;

import io.lumnik.common.tenant.TenantContext;
import io.lumnik.hub.secret.SecretUnreadableException;
import io.quarkus.test.junit.QuarkusTest;
import jakarta.inject.Inject;
import jakarta.persistence.EntityManager;
import org.eclipse.microprofile.config.ConfigProvider;
import org.junit.jupiter.api.Test;

import java.util.concurrent.CompletableFuture;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

@QuarkusTest
class SecretCipherIT {

    @Inject SecretCipher cipher;
    @Inject EntityManager em;

    @Test
    void encrypt_then_decrypt_returns_original() {
        TenantContext.runAs(1L, () -> {
            byte[] enc = cipher.encrypt("hello-secret");
            assertThat(enc).isNotNull();
            assertThat(cipher.decrypt(enc)).isEqualTo("hello-secret");
        });
    }

    @Test
    void ciphertext_declares_aes256_in_its_pgp_header() {
        TenantContext.runAs(1L, () -> {
            // The doc (security/rls.md) promises AES-256 for connector/webhook credentials — lock the
            // algorithm to the promise. OpenPGP Symmetric-Key ESK packet: tag octet, one-octet length,
            // version 4, then the symmetric-cipher octet: 7 = AES-128 (pgcrypto's default), 9 = AES-256.
            byte[] enc = cipher.encrypt("algo-probe");
            assertThat(enc[2]).as("SKESK packet version").isEqualTo((byte) 4);
            assertThat(enc[3]).as("cipher algo octet (9 = AES-256, 7 = AES-128)").isEqualTo((byte) 9);
        });
    }

    @Test
    void legacy_aes128_ciphertext_still_decrypts() {
        TenantContext.runAs(1L, () -> {
            // Ciphertexts written before the aes256 switch carry their algo in the PGP header —
            // pgp_sym_decrypt honours it, so old rows must keep decrypting unchanged.
            String key = ConfigProvider.getConfig()
                .getValue("lumnik.crypto.secret-key", String.class);
            byte[] legacy = (byte[]) em.createNativeQuery(
                    "SELECT public.pgp_sym_encrypt(cast(? as text), cast(? as text), 'cipher-algo=aes128')")
                .setParameter(1, "legacy-secret")
                .setParameter(2, key)
                .getSingleResult();
            assertThat(cipher.decrypt(legacy)).isEqualTo("legacy-secret");
        });
    }

    /** #2884: said with the key's name, to a webhook's delivery and to a connector's run alike. */
    @Test
    void a_value_stored_with_another_key_is_said_with_the_keys_name() {
        TenantContext.runAs(1L, () -> {
            byte[] other = (byte[]) em.createNativeQuery(
                    "SELECT public.pgp_sym_encrypt(cast(? as text), cast(? as text), 'cipher-algo=aes256')")
                .setParameter(1, "token")
                .setParameter(2, "the-key-of-the-old-env")
                .getSingleResult();
            assertThatThrownBy(() -> cipher.decrypt(other)).isInstanceOf(SecretUnreadableException.class)
                .hasMessage("a stored password or token cannot be read with this hub's LUMNIK_CRYPTO_SECRET_KEY: put back the key "
                    + "it was stored with, or enter it again");
        });
    }

    @Test
    void encrypt_null_returns_null() {
        TenantContext.runAs(1L, () -> assertThat(cipher.encrypt(null)).isNull());
    }

    @Test
    void decrypt_null_returns_null() {
        TenantContext.runAs(1L, () -> assertThat(cipher.decrypt(null)).isNull());
    }

    /**
     * A delivery outside any transaction and any request (the retry sweep, and since #944 the
     * first delivery) decrypts the endpoint's secret on a bare scheduler-like thread: the cipher
     * must open its own short transaction there rather than fail for want of an EntityManager.
     */
    @Test
    void decrypt_works_on_a_thread_with_no_transaction_and_no_request() throws Exception {
        TenantContext.callAs(1L, () -> {
            byte[] enc = cipher.encrypt("bare-thread-secret");
            CompletableFuture<String> out = new CompletableFuture<>();
            Thread t = new Thread(() -> {
                try { out.complete(cipher.decrypt(enc)); } catch (Throwable e) { out.completeExceptionally(e); }
            });
            t.start();
            t.join();
            assertThat(out.get()).isEqualTo("bare-thread-secret");
            return null;
        });
    }
}
