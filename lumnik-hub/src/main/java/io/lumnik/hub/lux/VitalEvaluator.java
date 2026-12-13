package io.lumnik.hub.lux;

import io.lumnik.hub.lux.VitalManifest.Direction;

import java.math.BigDecimal;

/** Reads a vital's value against its thresholds (#2336). A value equal to a threshold stays in the better state. */
public final class VitalEvaluator {

    private VitalEvaluator() {
    }

    /** The business verdict of {@code value}: a state and the reason code that gave it, never the value itself. */
    public static BusinessVerdict business(VitalManifest vital, Object value) {
        if (value == null) {
            return new BusinessVerdict(BusinessState.UNKNOWN, ReasonCodes.VALUE_UNKNOWN);
        }
        if (!(value instanceof Number number)) {
            return new BusinessVerdict(BusinessState.UNKNOWN, ReasonCodes.EVALUATION_ERROR);
        }
        BigDecimal v;
        try {
            v = new BigDecimal(number.toString());
        } catch (NumberFormatException e) { // NaN or an infinity
            return new BusinessVerdict(BusinessState.UNKNOWN, ReasonCodes.EVALUATION_ERROR);
        }
        // Compare in the "worse" direction: sign flips for BELOW so one rule serves both.
        int sign = vital.direction() == Direction.ABOVE ? 1 : -1;
        if (v.compareTo(vital.critical()) * sign > 0) {
            return new BusinessVerdict(BusinessState.CRITICAL, ReasonCodes.RULE_CRITICAL);
        }
        if (v.compareTo(vital.watch()) * sign > 0) {
            return new BusinessVerdict(BusinessState.WATCH, ReasonCodes.RULE_WATCH);
        }
        return new BusinessVerdict(BusinessState.HEALTHY, ReasonCodes.RULE_HEALTHY);
    }
}
