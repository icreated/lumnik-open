package io.lumnik.hub.entity;

/**
 * An Entity's formula that cannot be computed honestly (#2300): an operand that is not a number, units that do not
 * hold, an expansion past the SQL limit. Refused at the apply, said in structure under {@code formulas.<name>}; the
 * door answers 400. A duration whose date is no date (#2399) is refused the same way, under {@code durations.<name>}.
 */
public class FormulaRefusedException extends RuntimeException {

    public FormulaRefusedException(String message) {
        super(message);
    }
}
