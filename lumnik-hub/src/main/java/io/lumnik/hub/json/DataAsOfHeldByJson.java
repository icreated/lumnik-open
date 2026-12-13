package io.lumnik.hub.json;

import com.fasterxml.jackson.annotation.JsonInclude;
import com.fasterxml.jackson.annotation.JsonPropertyOrder;
import com.fasterxml.jackson.databind.ObjectMapper;
import io.lumnik.extraction.spi.ask.DataAsOfHeldBy;
import io.quarkus.jackson.ObjectMapperCustomizer;
import jakarta.inject.Singleton;

/**
 * The JSON of {@link DataAsOfHeldBy} on every door (#2400): {@code {"connector", "endpoint"}} or {@code {"metric"}}, in
 * that order, an absent part left out. Declared here because the record lives in the SPI, which carries no serializer.
 */
@Singleton
public class DataAsOfHeldByJson implements ObjectMapperCustomizer {

    @JsonInclude(JsonInclude.Include.NON_NULL)
    @JsonPropertyOrder({"connector", "endpoint", "metric"})
    private interface Shape {}

    @Override
    public void customize(ObjectMapper mapper) {
        mapper.addMixIn(DataAsOfHeldBy.class, Shape.class);
    }
}
