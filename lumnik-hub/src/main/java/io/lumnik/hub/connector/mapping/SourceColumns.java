package io.lumnik.hub.connector.mapping;

import com.fasterxml.jackson.databind.JsonNode;
import io.lumnik.hub.connector.mapping.hooks.ColumnEffect;
import io.lumnik.hub.connector.mapping.hooks.HookCatalog;
import io.lumnik.hub.connector.mapping.hooks.HookDescriptor.Tier;
import io.lumnik.hub.connector.mapping.spec.HookInvocation;

import java.util.ArrayList;
import java.util.HashSet;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Set;
import java.util.stream.Stream;

/**
 * What a mapping needs from the source's own columns (#2721): its hooks walked in run order, each one's
 * {@link ColumnEffect} applied, as the validator walks them when the columns are declared. A column a hook reads, and
 * that no hook before it adds, is the source's to bring.
 *
 * @param read    the source columns the mapping reads, in the order it first reads them
 * @param anyOf   lists of columns it reads the first present of: the source brings one of each
 * @param made    the columns it adds: there whatever the source brings
 * @param gone    the columns it renames away or drops: no longer there for a hook after it, whatever the source brings
 * @param opaque  a Kotlin script may have added or removed any column: what the mapping ends with is not known
 */
public record SourceColumns(Set<String> read, List<List<String>> anyOf, Set<String> made, Set<String> gone,
                            boolean opaque) {

  static SourceColumns of(JsonNode mapping, HookCatalog catalog) {
    SourceColumns c = new SourceColumns(new LinkedHashSet<>(), new ArrayList<>(), new HashSet<>(), new HashSet<>(), false);
    if (mapping == null) return c;
    for (Tier tier : Tier.values()) {
      for (HookInvocation hook : HookInvocation.parseList(mapping, tier.name().toLowerCase(Locale.ROOT))) {
        ColumnEffect effect = catalog.columns(tier, hook.name(), hook.params());
        if (effect == null) continue;   // an unknown hook: the run refuses it by name
        c.apply(effect);
        if (effect.unknownAfter()) return new SourceColumns(c.read, c.anyOf, c.made, c.gone, true);
      }
    }
    return c;
  }

  private void apply(ColumnEffect effect) {
    List<ColumnEffect.Step> steps = effect.steps();
    for (int i = 0; i < steps.size(); i++) {
      switch (steps.get(i)) {
        case ColumnEffect.Read(_, String column) -> {
          String renamed = renamedTo(steps, i, column);
          // a rename leaves alone a file that already has the new name: the older files of a folder
          if (fromSource(column) && renamed != null && fromSource(renamed)) anyOf.add(List.of(column, renamed));
          else if (fromSource(column)) read.add(column);
        }
        case ColumnEffect.AnyOf(_, List<String> columns) -> {
          // coalesce fills a column the row may already hold: that column will do as well as its candidates
          // one the mapping dropped before is no candidate; one it made is there whatever the file holds
          List<String> candidates = Stream.concat(columns.stream(), added(effect)).distinct()
              .filter(c -> !gone.contains(c)).toList();
          if (!candidates.isEmpty() && candidates.stream().noneMatch(made::contains)) anyOf.add(candidates);
        }
        case ColumnEffect.Remove(String column) -> {
          made.remove(column);
          gone.add(column);
        }
        case ColumnEffect.Add(String column) -> {
          gone.remove(column);
          made.add(column);
        }
      }
    }
  }

  /** The name a rename gives {@code column}, its read followed by its removal and an addition; null: no rename. */
  private static String renamedTo(List<ColumnEffect.Step> steps, int read, String column) {
    return read + 2 < steps.size() && steps.get(read + 1) instanceof ColumnEffect.Remove(String removed)
        && removed.equals(column) && steps.get(read + 2) instanceof ColumnEffect.Add(String name) ? name : null;
  }

  private static Stream<String> added(ColumnEffect effect) {
    return effect.steps().stream().filter(ColumnEffect.Add.class::isInstance)
        .map(s -> ((ColumnEffect.Add) s).column());
  }

  /** Whether {@code column}, read after the mapping's hooks so far, is the source's own. */
  public boolean fromSource(String column) {
    return !made.contains(column) && !gone.contains(column);
  }
}
