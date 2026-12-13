package io.lumnik.hub.lux;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.networknt.schema.JsonSchema;
import com.networknt.schema.JsonSchemaFactory;
import com.networknt.schema.SpecVersion;
import com.networknt.schema.ValidationMessage;
import io.restassured.specification.RequestSpecification;

import java.io.IOException;
import java.io.InputStream;
import java.io.UncheckedIOException;
import java.util.Set;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * Lux's contract as a test reads it (#2336): every answer of the door is checked against
 * {@code lux/lux-v1.schema.json}, the schema the docs transclude.
 */
final class LuxContract {

    static final String SCHEMA = "lux/lux-v1.schema.json";

    private static final ObjectMapper JSON = new ObjectMapper();

    private LuxContract() {}

    /** The schema, read from the classpath. */
    static JsonSchema schema() {
        try (InputStream in = Thread.currentThread().getContextClassLoader().getResourceAsStream(SCHEMA)) {
            assertThat(in).as(SCHEMA + " on the classpath").isNotNull();
            return JsonSchemaFactory.getInstance(SpecVersion.VersionFlag.V7).getSchema(JSON.readTree(in));
        } catch (IOException e) {
            throw new UncheckedIOException(e);
        }
    }

    /** What the schema refuses in {@code answer}; empty when it holds. */
    static Set<ValidationMessage> refusals(JsonNode answer) {
        return schema().validate(answer);
    }

    /** The answer of {@code path}, a {@code 200}, checked against the schema. */
    static JsonNode answer(RequestSpecification as, String path) {
        String body = as.get(path).then().statusCode(200).extract().asString();
        JsonNode answer = read(body);
        assertThat(refusals(answer)).as(body).isEmpty();
        return answer;
    }

    /** The one rule of a {@code /{name}} answer. */
    static JsonNode rule(RequestSpecification as, String name) {
        JsonNode answer = answer(as, "/api/platform/lux/" + name);
        assertThat(answer.path("rules")).hasSize(1);
        return answer.path("rules").get(0);
    }

    static JsonNode read(String json) {
        try {
            return JSON.readTree(json);
        } catch (IOException e) {
            throw new UncheckedIOException(e);
        }
    }
}
