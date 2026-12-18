package io.lumnik.common.unit;

/**
 * Where a unit's zero sits (#2474). {@link #RATIO}: zero means none of it, so a sum means something (kg, L, EUR).
 * {@link #AFFINE}: an absolute scale whose zero is shifted from the base's (°C, °F) — a reading converts with the
 * offset, a difference of two readings without it: a gap of 10 °C is 10 K, not 283.15 K.
 */
public enum Scale { RATIO, AFFINE }
