package io.lumnik.hub.unit;

import com.fasterxml.jackson.annotation.JsonInclude;

import java.util.LinkedHashMap;
import java.util.Map;

/**
 * A tenant's display as the doors write it (#2522): the locale, the system — absent when none is chosen, every figure
 * then as stored — and each dimension named with its unit's symbol: {@code GET /api/units} and {@code /api/bff/v1/me}.
 */
public record DisplayView(String locale, @JsonInclude(JsonInclude.Include.NON_NULL) String system,
                          Map<String, String> units) {

    public static DisplayView of(UnitsManifest.Display d) {
        Map<String, String> units = new LinkedHashMap<>();
        d.units().forEach((dimension, unit) -> units.put(UnitsManifestParser.key(dimension), unit.symbol()));
        return new DisplayView(d.locale(), d.system() == null ? null : d.system().written(), units);
    }
}
