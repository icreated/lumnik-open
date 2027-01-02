package io.lumnik.hub.validator;

import com.fasterxml.jackson.databind.JsonNode;
import io.lumnik.common.unit.Vocabulary;
import io.lumnik.hub.validator.ValidationError.Severity;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.enterprise.inject.Instance;
import jakarta.inject.Inject;

import java.util.*;
import java.util.function.Supplier;

@ApplicationScoped
public class ConnectorValidationService {

    @Inject Instance<ConnectorValidator> validators;

    /** {@link #validate(JsonNode, Supplier)} with the catalogue's units alone: a manifest judged for no tenant. */
    public ValidationResult validate(JsonNode manifest) {
        return validate(manifest, () -> Vocabulary.CATALOGUE);
    }

    /**
     * {@code manifest}'s errors and warnings; {@code units}, the tenant's it is applied from, read only when a hook's
     * parameter names a unit (#2547 review): what its runs read its cells in.
     */
    public ValidationResult validate(JsonNode manifest, Supplier<Vocabulary> units) {
        List<ValidationError> envelopeErrs = EnvelopeValidator.validate(manifest);
        envelopeErrs.addAll(ScopesValidator.errors(manifest));
        if (!envelopeErrs.isEmpty()) {
            return new ValidationResult(envelopeErrs, List.of());
        }

        String kind = manifest.path("metadata").path("connector_type").asText();
        ConnectorValidator v = findValidator(kind);
        if (v == null) {
            return new ValidationResult(
                List.of(new ValidationError("metadata.connector_type", Severity.ERROR,
                    "unknown connector type: " + kind,
                    List.of("Available types: " + String.join(", ", availableKinds())))),
                List.of());
        }

        JsonNode spec = manifest.path("spec");
        List<ValidationError> all = new ArrayList<>();
        all.addAll(v.validateName(manifest.path("metadata").path("name").asText()));
        all.addAll(ConfigDefRunner.run(v.configDef(), spec, "spec"));
        // Deliberately the RAW spec, and #552 is the measurement that says why: stripping its nulls
        // here — the one-place fix this door was the obvious home for — broke `rename: {id: null}`
        // and `map-columns` with it. A manifest carries nulls of two kinds. A DECLARATION written
        // empty means absent; a null inside a user-supplied MAP is a value, and "rename id to
        // nothing" is a typo those rules exist to refuse. No reading of the document tells the two
        // apart, so the rules that want "absent" ask for it by name (JsonNodes.absent / nonBlank).
        all.addAll(v.validateCrossField(spec, units));
        all.addAll(expectsOnFilesOnly(v, spec));
        all.addAll(ScopesValidator.warnings(manifest));

        List<ValidationError> errors = new ArrayList<>();
        List<ValidationError> warnings = new ArrayList<>();
        // One mistake, one line: a rest-generic default is checked in every endpoint that inherits it, and by the
        // defaults' own declaration (#1481).
        for (ValidationError e : new LinkedHashSet<>(all)) {
            (e.severity() == Severity.ERROR ? errors : warnings).add(e);
        }
        // A cross-field rule that refuses an undeclared key already speaks of it: the closed sweep's
        // "unknown key" for the same path would report it a second time.
        Set<String> refused = new HashSet<>();
        errors.forEach(e -> refused.add(e.path()));
        warnings.removeIf(w -> ConfigDefRunner.UNKNOWN_KEY.equals(w.message()) && refused.contains(w.path()));
        return new ValidationResult(errors, warnings);
    }

    /**
     * #2274: a delivery is expected of a file connector only. Its coverage is the source's own clock (the newest file read
     * to its end); a queried source's is when lumnik asked, which would make the expectation an assurance lumnik cannot
     * give. Said here, once for every kind whose validator does not declare it, rather than as each closed ConfigDef's
     * generic unknown key.
     */
    private static List<ValidationError> expectsOnFilesOnly(ConnectorValidator v, JsonNode spec) {
        if (!spec.has("expects") || v.configDef().declares("expects")) return List.of();
        return List.of(new ValidationError("spec.expects", Severity.ERROR,
            "a delivery can be expected of a file connector only — the coverage of a queried source is when lumnik "
                + "asked, not when the source produced (#2274)",
            List.of("Remove spec.expects, or read the source's export as a csv-file connector")));
    }

    public Optional<ConfigDef> configDefFor(String kind) {
        var v = findValidator(kind);
        return v == null ? Optional.empty() : Optional.of(v.configDef());
    }

    public List<String> availableKinds() {
        List<String> kinds = new ArrayList<>();
        validators.forEach(v -> kinds.add(v.kind()));
        Collections.sort(kinds);
        return kinds;
    }

    private ConnectorValidator findValidator(String kind) {
        for (ConnectorValidator v : validators) {
            if (v.kind().equals(kind)) return v;
        }
        return null;
    }
}
