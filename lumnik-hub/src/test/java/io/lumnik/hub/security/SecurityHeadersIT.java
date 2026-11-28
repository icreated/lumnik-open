package io.lumnik.hub.security;

import io.quarkus.test.junit.QuarkusTest;
import io.restassured.response.Response;
import org.junit.jupiter.api.Test;

import static io.restassured.RestAssured.given;
import static org.assertj.core.api.Assertions.assertThat;

/**
 * #1994: the hub sends its own security headers, so every packaging carries them. The PWA keeps its tokens in
 * sessionStorage: a script injection would be a token theft with no second line, so /app/ answers with a CSP that
 * runs only the hub's own scripts and cannot be framed.
 */
@QuarkusTest
class SecurityHeadersIT {

    @Test
    void everyAnswerForbidsSniffingAndKeepsItsReferrerHome() {
        for (Response r : new Response[] {given().get("/app/"), given().get("/api/bff/v1/me")}) {
            assertThat(r.header("X-Content-Type-Options")).isEqualTo("nosniff");
            assertThat(r.header("Referrer-Policy")).isEqualTo("same-origin");
        }
    }

    /**
     * #2137: no page may ask for a device it never uses, another site that opens the PWA keeps no handle on its
     * window, and no other site embeds an answer. No Cross-Origin-Embedder-Policy: the map tiles come from the host
     * the operator chose, which sends no CORP header.
     */
    @Test
    void everyAnswerKeepsDevicesWindowAndEmbeddingToTheHub() {
        for (Response r : new Response[] {given().get("/app/"), given().get("/app/src/config.mjs"),
            given().get("/api/bff/v1/me")}) {
            assertThat(r.header("Permissions-Policy"))
                .isEqualTo("camera=(), microphone=(), geolocation=(), payment=(), usb=()");
            assertThat(r.header("Cross-Origin-Opener-Policy")).isEqualTo("same-origin");
            assertThat(r.header("Cross-Origin-Resource-Policy")).isEqualTo("same-origin");
            assertThat(r.header("Cross-Origin-Embedder-Policy")).isNull();
        }
    }

    @Test
    void thePwaRunsOnlyTheHubsScriptsAndNoOtherSiteFramesIt() {
        String csp = given().get("/app/").then().statusCode(200).extract().header("Content-Security-Policy");
        assertThat(csp).isNotNull()
            .contains("default-src 'self'", "script-src 'self'", "frame-ancestors 'self'", "object-src 'none'",
                "connect-src 'self' http://localhost:" + PwaContentSecurityPolicy.KEYCLOAK_PORT + ";")
            .doesNotContain("*", "unsafe-inline", "unsafe-eval");
        assertThat(given().get("/api/bff/v1/me").header("Content-Security-Policy")).as("the API serves no page").isNull();
        assertThat(given().get("/app/src/config.mjs").header("Content-Security-Policy")).isEqualTo(csp);
    }

    /**
     * #2059: the page carries the policy, so a browser asks again on every load instead of keeping it a day. #2197: so
     * does every shell file. Their names carry no version: a day-long immutable copy reached a new service worker's
     * install and a visitor without one, and a file the worker does not list (the map's vendored Leaflet) at all.
     */
    @Test
    void everyPwaFileIsRevalidatedOnEveryLoad() {
        for (String file : new String[] {"/app/", "/app/index.html", "/app/src/config.mjs", "/app/sw.js",
                                         "/app/vendor/leaflet.mjs"}) {
            assertThat(given().get(file).then().statusCode(200).extract().header("Cache-Control"))
                .as(file).isEqualTo("no-cache");
        }
    }

    /** #2197: revalidating an unchanged file costs a 304, not the file. */
    @Test
    void anUnchangedPwaFileAnswersNotModified() {
        String lastModified = given().get("/app/src/config.mjs").then().statusCode(200).extract().header("Last-Modified");
        assertThat(lastModified).isNotNull();
        given().header("If-Modified-Since", lastModified).get("/app/src/config.mjs").then().statusCode(304);
    }
}
