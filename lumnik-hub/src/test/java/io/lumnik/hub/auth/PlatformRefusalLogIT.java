package io.lumnik.hub.auth;

import io.lumnik.hub.security.RefusalLog;
import io.lumnik.hub.testsupport.LogProbe;
import io.lumnik.identity.Require;
import io.quarkus.oidc.runtime.OidcProvider;
import io.quarkus.test.common.http.TestHTTPResource;
import io.quarkus.test.junit.QuarkusTest;
import io.quarkus.test.junit.TestProfile;
import org.junit.jupiter.api.Test;

import java.io.IOException;
import java.io.UncheckedIOException;
import java.net.Socket;
import java.net.URL;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.List;
import java.util.Set;

import static org.assertj.core.api.Assertions.assertThat;

/** #2732: each refusal of {@code /api/platform/*} leaves one line that says who tried what, and never the token. */
@QuarkusTest
@TestProfile(NoBypassOidcProfile.class)
class PlatformRefusalLogIT {

    @TestHTTPResource("/")
    URL hub;

    /** What the refusal of one call left, its status checked. The target goes as written: a client would refuse some. */
    private List<String> lines(String target, String token, int status) {
        return LogProbe.warnings(RefusalLog.class, () -> assertThat(status(target, token)).isEqualTo(status));
    }

    private int status(String target, String token) {
        try (Socket socket = new Socket(hub.getHost(), hub.getPort())) {
            socket.getOutputStream().write(("GET " + target + " HTTP/1.1\r\nHost: hub\r\nConnection: close\r\n"
                + (token == null ? "" : "Authorization: Bearer " + token + "\r\n") + "\r\n").getBytes(StandardCharsets.US_ASCII));
            String answer = new String(socket.getInputStream().readAllBytes(), StandardCharsets.UTF_8);
            return Integer.parseInt(answer.split(" ")[1]);
        } catch (IOException e) {
            throw new UncheckedIOException(e);
        }
    }

    @Test
    void aCallerWithoutTheRoleLeavesALineThatNamesItAndTheDoor() {
        assertThat(lines("/api/platform/secrets?name=PAYROLL", NoBypassOidcProfile.token(Set.of("lm_user"), null), 403))
            .containsExactly("Platform API refused: GET /api/platform/secrets status=403 user=1 actual=[lm_user] "
                + "required=lm_integrator");
    }

    @Test
    void aCallerWithoutATokenLeavesOneToo() {
        assertThat(lines("/api/platform/connectors?q=x", null, 401)).containsExactly(
            "Platform API refused: GET /api/platform/connectors status=401 user=- actual=[] required=lm_integrator");
        assertThat(lines("/api/views", null, 401)).as("and at a door that is not the platform's")
            .containsExactly("JWT auth rejected: missing or invalid tenant_id claim");
    }

    /** Refused before any door reads it, by the OIDC layer, whose own line is not written: whatever address it came with. */
    @Test
    void aTokenTheHubDoesNotTakeLeavesOneWithoutTheToken() {
        String expired = NoBypassOidcProfile.token(Set.of("lm_integrator"), null, 1L, Duration.ofHours(-1));
        String forged = NoBypassOidcProfile.token(Set.of("lm_integrator"), null).replaceAll("\\.[^.]+$", ".AAAA");

        assertThat(lines("/api/platform/connectors?token=x", expired, 401))
            .containsExactly("JWT auth rejected: GET /api/platform/connectors status=401 expired token");
        assertThat(lines("/api/bff/v1/me", forged, 401))
            .containsExactly("JWT auth rejected: GET /api/bff/v1/me status=401 invalid token");
        assertThat(LogProbe.warnings(OidcProvider.class, () -> status("/api/views", forged))).as("one line, not two").isEmpty();
        assertThat(lines("/api/platform/" + "a".repeat(3_000), forged, 401)).singleElement().asString().hasSizeLessThan(300);
    }

    /** A target the server takes for no address is a 400 before any gate; one it takes is refused with its line. */
    @Test
    void noTargetIsRefusedWithoutItsLine() {
        String forged = NoBypassOidcProfile.token(Set.of("lm_integrator"), null).replaceAll("\\.[^.]+$", ".AAAA");
        for (String odd : List.of("|", "{", "^", "[", "]", "\\", "\"", "<", "`", "%zz", "%", "#x", "?", "%00", ";"))
            for (String token : new String[] {null, forged}) {
                int[] status = {0};
                List<String> lines = LogProbe.warnings(RefusalLog.class,
                    () -> status[0] = status("/api/platform/secrets?q=" + odd, token));
                if (status[0] != 400) assertThat(status[0] + " " + lines).as(odd)
                    .startsWith("401 [").contains("GET /api/platform/secrets status=401");
            }
    }

    @Test
    void aLineBreakInAPathStaysOnItsLine() {
        assertThat(lines("/api/platform/connectors/x%0AWARN%20forged", null, 401)).singleElement().asString()
            .contains("/api/platform/connectors/x%0AWARN%20forged").doesNotContain("\n");
    }

    @Test
    void aCallerThePlatformLetsInLeavesNone() {
        assertThat(lines("/api/platform/connectors", NoBypassOidcProfile.token(Set.of("lm_integrator"), null), 200)).isEmpty();
    }

    /** An admin of one tenant at another's address, the doors that refuse by themselves. */
    @Test
    void anotherTenantsAddressLeavesALine() {
        String admin = NoBypassOidcProfile.token(Set.of("lm_admin", "lm_integrator"), null, 2L);

        assertThat(LogProbe.warnings(Require.class, () -> assertThat(status("/api/tenants/1/users", admin)).isEqualTo(403)))
            .containsExactly("Access denied: tenant not granted, tenant=2, asked=1");
    }
}
