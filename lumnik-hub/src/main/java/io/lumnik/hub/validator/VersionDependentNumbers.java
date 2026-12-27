package io.lumnik.hub.validator;

import io.lumnik.hub.manifest.HubYaml;

import java.util.ArrayList;
import java.util.List;

/**
 * What an apply refuses in a manifest's text (#2594, #2615, #2618), as validation errors: each value, alias or merge
 * key the hub today, the hub on Jackson 3 and {@code lm} read apart, at its key, its remedy a recommendation; and a
 * second manifest in the text (#2706). For the
 * doors that answer a {@link ValidationResult}: the connector's apply and the validator, which {@code lm} prints field
 * by field.
 */
public final class VersionDependentNumbers {

    private VersionDependentNumbers() {}

    /** {@code result}, with an error first for each such value, alias or merge key of {@code text}. */
    public static ValidationResult judged(ValidationResult result, String text) {
        HubYaml.VersionDependentValues found = HubYaml.versionDependent(text);
        if (found.named().isEmpty()) return result;
        List<ValidationError> errors = new ArrayList<>();
        for (HubYaml.VersionDependentValue v : found.named()) {
            errors.add(new ValidationError(v.path().isEmpty() ? "$" : v.path(), ValidationError.Severity.ERROR, v.problem(), List.of(v.remedy())));
        }
        if (found.more() > 0) {
            errors.add(new ValidationError("$", ValidationError.Severity.ERROR,
                "and " + found.more() + " more", List.of()));
        }
        errors.addAll(result.errors());
        return new ValidationResult(errors, result.warnings());
    }
}
