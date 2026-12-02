package io.lumnik.hub.export.destination;

import io.lumnik.hub.export.destination.s3.S3FileDestinationFactory;
import io.lumnik.hub.export.destination.sftp.SftpFileDestinationFactory;
import org.junit.jupiter.api.Test;

import java.util.HashMap;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * The destination address (#2242, spec §6): where files land, as the factory that builds the destination resolves it.
 * Equivalent forms are one address; the secret references and the host key are not part of it.
 */
class DestinationAddressTest {

    static final FileDestinationFactory SFTP = new SftpFileDestinationFactory(null, null);
    static final FileDestinationFactory S3 = new S3FileDestinationFactory(null, null);

    static Map<String, Object> sftp(Object... kv) {
        Map<String, Object> m = new HashMap<>(Map.of("kind", "sftp", "host", "sftp.example", "port", 22,
            "user", "lumnik", "path", "/inbound/coverage-${generation}.csv", "password_env", "SUPPLIER_A_SFTP",
            "host_key_fingerprint", "SHA256:AAAA"));
        for (int i = 0; i < kv.length; i += 2) {
            if (kv[i + 1] == null) m.remove((String) kv[i]); else m.put((String) kv[i], kv[i + 1]);
        }
        return m;
    }

    static Map<String, Object> s3(Object... kv) {
        Map<String, Object> m = new HashMap<>(Map.of("kind", "s3", "bucket", "supplier-a", "prefix", "customers",
            "region", "eu-west-3", "filename", "coverage-${generation}.csv", "access_key_env", "A",
            "secret_key_env", "B"));
        for (int i = 0; i < kv.length; i += 2) {
            if (kv[i + 1] == null) m.remove((String) kv[i]); else m.put((String) kv[i], kv[i + 1]);
        }
        return m;
    }

    static String sha(FileDestinationFactory f, Map<String, Object> cfg) {
        return FileDestinationRegistry.addressSha256(f, cfg);
    }

    @Test
    void sftpPortAbsentIs22() {
        assertThat(sha(SFTP, sftp("port", null))).isEqualTo(sha(SFTP, sftp()));
    }

    @Test
    void sftpHostCaseFolds() {
        assertThat(sha(SFTP, sftp("host", "SFTP.Example"))).isEqualTo(sha(SFTP, sftp()));
    }

    @Test
    void s3PrefixSlashIsOnePrefix() {
        assertThat(sha(S3, s3("prefix", "customers/"))).isEqualTo(sha(S3, s3()));
    }

    @Test
    void s3RegionDefaultIsTheExplicitDefault() {
        assertThat(sha(S3, s3("region", null))).isEqualTo(sha(S3, s3()));
    }

    @Test
    void s3EndpointTrailingSlashIsOneEndpoint() {
        assertThat(sha(S3, s3("endpoint", "https://s3.partner.test/")))
            .isEqualTo(sha(S3, s3("endpoint", "https://s3.partner.test")));
    }

    @Test
    void s3EndpointSchemeAndHostCaseFoldAndItsDefaultPortIsTheSame() {
        String plain = sha(S3, s3("endpoint", "https://s3.partner.test"));
        assertThat(sha(S3, s3("endpoint", "HTTPS://S3.Partner.Test"))).isEqualTo(plain);
        assertThat(sha(S3, s3("endpoint", "https://s3.partner.test:443"))).isEqualTo(plain);
        assertThat(sha(S3, s3("endpoint", "http://s3.partner.test:80/"))).isEqualTo(sha(S3, s3("endpoint",
            "http://s3.partner.test")));
    }

    @Test
    void anotherS3EndpointPortSchemeOrPathIsAnotherAddress() {
        String plain = sha(S3, s3("endpoint", "https://s3.partner.test"));
        assertThat(sha(S3, s3("endpoint", "https://s3.partner.test:9000"))).isNotEqualTo(plain);
        assertThat(sha(S3, s3("endpoint", "http://s3.partner.test"))).isNotEqualTo(plain);
        assertThat(sha(S3, s3("endpoint", "https://s3.partner.test/gateway"))).isNotEqualTo(plain);
    }

    @Test
    void secretRefsAndHostKeyDoNotCount() {
        assertThat(sha(SFTP, sftp("password_env", "OTHER"))).isEqualTo(sha(SFTP, sftp()));
        assertThat(sha(SFTP, sftp("host_key_fingerprint", "SHA256:BBBB"))).isEqualTo(sha(SFTP, sftp()));
        assertThat(sha(SFTP, sftp("password_env", null, "key_env", "K"))).isEqualTo(sha(SFTP, sftp()));
        assertThat(sha(S3, s3("access_key_env", "C", "secret_key_env", "D"))).isEqualTo(sha(S3, s3()));
    }

    @Test
    void anotherPathBucketHostUserOrPortIsAnotherAddress() {
        String base = sha(SFTP, sftp());
        assertThat(sha(SFTP, sftp("path", "/other/coverage-${generation}.csv"))).isNotEqualTo(base);
        assertThat(sha(SFTP, sftp("host", "sftp.other"))).isNotEqualTo(base);
        assertThat(sha(SFTP, sftp("user", "other"))).isNotEqualTo(base);
        assertThat(sha(SFTP, sftp("port", 2222))).isNotEqualTo(base);
        assertThat(sha(S3, s3("bucket", "other"))).isNotEqualTo(sha(S3, s3()));
        assertThat(sha(S3, s3("region", "eu-west-1"))).isNotEqualTo(sha(S3, s3()));
        assertThat(sha(S3, s3("endpoint", "http://minio.local:9000"))).isNotEqualTo(sha(S3, s3()));
    }

    @Test
    void pathCaseIsKept() {
        assertThat(sha(SFTP, sftp("path", "/In/coverage-${generation}.csv")))
            .isNotEqualTo(sha(SFTP, sftp("path", "/in/coverage-${generation}.csv")));
    }

    @Test
    void anSftpAndAnS3AddressNeverMeet() {
        assertThat(sha(SFTP, sftp())).isNotEqualTo(sha(S3, s3()));
    }
}
