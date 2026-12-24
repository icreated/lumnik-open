package io.lumnik.hub;

import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;

import java.io.IOException;
import java.io.Reader;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Properties;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * The posture {@code application.properties} writes under the names Quarkus 4 reads (#2497). Asserted on the file, not
 * on the resolved config: Quarkus 3's defaults equal most of these values, so a resolved read would stay green when a
 * line is deleted, and go red only on the day the default moves. That Quarkus still reads each name, in every profile,
 * is {@link QuarkusKeysTest}'s check (#2558).
 */
class ConfigPostureTest {

    @ParameterizedTest(name = "{0} = {1}")
    @CsvSource({
        "quarkus.log.console.json.enabled,                             false",
        "%prod.quarkus.log.console.json.enabled,                       true",
        "quarkus.otel.exporter.otlp.traces.protocol,                   grpc",
        "quarkus.otel.traces.sampler,                                  parentbased_always_on",
        "quarkus.otel.metrics.enabled,                                 false",
        "quarkus.otel.logs.enabled,                                    false",
        "quarkus.hibernate-orm.schema-management.strategy,             none",
        "%test.quarkus.datasource.\"admin\".jdbc.metrics.enabled,      true",
        "%test.quarkus.datasource.\"tenancy\".jdbc.metrics.enabled,    true",
    })
    void the_file_writes(String key, String value) throws IOException {
        Properties written = new Properties();
        try (Reader in = Files.newBufferedReader(Path.of("src/main/resources/application.properties"))) {
            written.load(in);
        }
        assertThat(written.getProperty(key)).isEqualTo(value);
    }
}
