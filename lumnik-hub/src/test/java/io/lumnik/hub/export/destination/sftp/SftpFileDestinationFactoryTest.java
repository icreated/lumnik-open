package io.lumnik.hub.export.destination.sftp;

import io.lumnik.hub.connector.exceptions.ConnectorException;
import io.lumnik.hub.connector.exceptions.TransientFailureException;
import io.lumnik.hub.export.destination.FileDestinationException;
import io.lumnik.hub.secret.SecretUnreadableException;
import io.lumnik.hub.testsupport.TestOutbound;
import org.junit.jupiter.api.Test;

import java.net.ConnectException;
import java.util.HashMap;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

class SftpFileDestinationFactoryTest {

    private static Map<String, Object> cfgWithout(String field) {
        Map<String, Object> cfg = new HashMap<>(Map.of(
            "host", "sftp.example.com",
            "user", "partner",
            "path", "/out/x.csv",
            "host_key_fingerprint", "SHA256:abc"));
        cfg.remove(field);
        return cfg;
    }

    @Test
    void a_missing_required_field_is_refused_before_any_connection() {
        var factory = new SftpFileDestinationFactory(null, TestOutbound.ADDRESSES);
        for (String field : new String[] {"host", "user", "path", "host_key_fingerprint"}) {
            assertThatThrownBy(() -> factory.build(cfgWithout(field)))
                .isInstanceOf(FileDestinationException.class)
                .hasMessage("SFTP destination: '" + field + "' is required")
                .extracting(e -> ((FileDestinationException) e).fault())
                .isEqualTo(FileDestinationException.Fault.REFUSED);
        }
    }

    @Test
    void a_blank_path_is_refused() {
        Map<String, Object> cfg = cfgWithout("path");
        cfg.put("path", "  ");
        assertThatThrownBy(() -> new SftpFileDestinationFactory(null, TestOutbound.ADDRESSES).build(cfg))
            .isInstanceOf(FileDestinationException.class)
            .hasMessage("SFTP destination: 'path' is required");
    }

    /** #2258: the integrator reads the kind of failure, never a Java class. */
    @Test
    void an_unreachable_server_reads_the_kind_of_failure_never_a_class() {
        RuntimeException down = new TransientFailureException("connect", new ConnectException("Connection refused"));
        assertThat(SftpFileDestinationFactory.reason(down, "sftp.carrier.example:22", "lumnik"))
            .isEqualTo("SFTP destination: sftp.carrier.example:22 is unreachable (connection failed)");
    }

    /** #2884: the server answers very well: it is the secret that does not read, and no retry reads it. */
    @Test
    void a_secret_the_hubs_key_does_not_read_is_not_an_unreachable_server() {
        RuntimeException unread = new RuntimeException("connect", SecretUnreadableException.credential());
        assertThat(SftpFileDestinationFactory.reason(unread, "sftp.carrier.example:22", "lumnik"))
            .startsWith("SFTP destination: ").contains("cannot be read with this hub's LUMNIK_").doesNotContain("unreachable");
        assertThat(SftpFileDestinationFactory.fault(unread)).isEqualTo(FileDestinationException.Fault.REFUSED);
    }

    @Test
    void a_refused_configuration_names_no_class() {
        assertThat(SftpFileDestinationFactory.reason(new ConnectorException("no such folder"), "sftp.carrier.example:22", "lumnik"))
            .isEqualTo("SFTP destination: sftp.carrier.example:22 refused the configuration");
    }
}
