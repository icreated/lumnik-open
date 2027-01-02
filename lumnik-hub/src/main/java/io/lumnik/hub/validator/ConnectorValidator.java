package io.lumnik.hub.validator;

import com.fasterxml.jackson.databind.JsonNode;
import io.lumnik.common.unit.Vocabulary;

import java.util.List;
import java.util.function.Supplier;

public interface ConnectorValidator {

    /** Connector kind this validator handles, e.g. "rest-generic". */
    String kind();

    /** Declarative field-level schema, walked by ConfigDefRunner. */
    ConfigDef configDef();

    /** What is wrong with {@code metadata.name}, for a kind that names a table after it. Default = nothing. */
    default List<ValidationError> validateName(String name) {
        return List.of();
    }

    /**
     * Cross-field rules that can't be expressed declaratively. Default = no extra rules. {@code units}: the units of the
     * tenant the connector is applied from, which a hook's parameter naming a unit is read in (#2547 review).
     */
    default List<ValidationError> validateCrossField(JsonNode spec, Supplier<Vocabulary> units) {
        return List.of();
    }
}
