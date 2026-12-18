package io.lumnik.common.unit;

import java.math.BigDecimal;
import java.math.MathContext;

/**
 * One conversion, in one form and only one (#2474): {@code y = (x × numerator + offsetNumerator) / denominator}.
 * The factors are exact rationals, since a decimal cannot hold them all — °F to K is ×5/9, a psi is
 * 4.4482216152605 N / 0.00064516 m², a division by 127² that never ends. A unit's conversion to its dimension's base is
 * one of these; so is any conversion between two units, which {@link #to} composes without leaving the form. The one
 * division comes last, rounded to 34 significant digits ({@link MathContext#DECIMAL128}); no {@code double} anywhere.
 */
public record Conversion(BigDecimal numerator, BigDecimal offsetNumerator, BigDecimal denominator) {

    /** The base unit's: {@code (x × 1 + 0) / 1}. */
    public static final Conversion IDENTITY = new Conversion(BigDecimal.ONE, BigDecimal.ZERO, BigDecimal.ONE);

    public Conversion {
        if (numerator.signum() == 0 || denominator.signum() == 0)
            throw new IllegalArgumentException("a conversion's numerator and denominator are never zero");
    }

    /** {@code x} converted: the product and the offset exact, the one division last. */
    public BigDecimal apply(BigDecimal x) {
        return x.multiply(numerator).add(offsetNumerator).divide(denominator, MathContext.DECIMAL128);
    }

    /**
     * From this conversion's unit to {@code target}'s, both being conversions to one base: {@code a → base → b}, in the
     * same form. With {@code base = (a·nA + oA) / dA} and {@code base = (b·nB + oB) / dB},
     * {@code b = (a·nA·dB + oA·dB − oB·dA) / (dA·nB)}.
     */
    public Conversion to(Conversion target) {
        return new Conversion(numerator.multiply(target.denominator),
            offsetNumerator.multiply(target.denominator).subtract(target.offsetNumerator.multiply(denominator)),
            denominator.multiply(target.numerator));
    }
}
