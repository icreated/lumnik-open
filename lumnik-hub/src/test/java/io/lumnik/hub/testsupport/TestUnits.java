package io.lumnik.hub.testsupport;

import io.lumnik.common.unit.Lookup;
import io.lumnik.common.unit.UnitCatalogue;
import io.lumnik.common.unit.Vocabulary;

import java.math.BigDecimal;
import java.util.List;

/** A tenant's own units, as a test reads them (#2526): a depot counting in sacks of 25 kg, also written sacs. */
public final class TestUnits {

    public static final Vocabulary DEPOT = new Vocabulary(List.of(Vocabulary.define("sac", List.of("sacs"),
        new BigDecimal("25"), ((Lookup.Known) UnitCatalogue.lookup("kg")).unit())));

    private TestUnits() {}
}
