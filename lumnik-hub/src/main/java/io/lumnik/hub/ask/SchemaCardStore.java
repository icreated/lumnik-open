package io.lumnik.hub.ask;

import com.fasterxml.jackson.annotation.JsonInclude;
import com.fasterxml.jackson.core.JacksonException;
import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.ObjectMapper;
import io.agroal.api.AgroalDataSource;
import io.lumnik.common.json.Mappers;
import io.lumnik.common.sql.Jdbc;
import io.lumnik.extraction.spi.ask.NoSchemaException;
import io.lumnik.extraction.spi.ask.SchemaCard;
import io.lumnik.hub.entity.EntityViewCompiler;
import io.lumnik.hub.json.JsonFailures;
import io.lumnik.hub.metric.MetricCompiler;
import io.quarkus.agroal.DataSource;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.inject.Inject;

import java.util.List;
import java.util.Optional;

/** Persists/loads SchemaCard JSONB in connector.schema_card via the admin datasource. */
@ApplicationScoped
public class SchemaCardStore {

    /**
     * Reading ignores a property it does not know (#2315): a later hub's new field on a card must not make this one's
     * reads fail. (It cannot help a hub older than this one, whose mapper is fixed.)
     */
    private static final ObjectMapper M = Mappers.tolerant().addMixIn(SchemaCard.Table.class, StoredTable.class)
        .addMixIn(SchemaCard.Composed.class, StoredComposed.class).build();

    /**
     * A card table as stored (#2150): {@code oneRow}, {@code measures}, {@code distributions} (#2161), {@code across} (#2187),
     * {@code joined} (#2288), {@code composed} (#2300) and {@code durations} (#2399) are written only when they say something, so a
     * table that is not a metric is stored as it was before them, and Jackson reads it back with the defaults. On this
     * mapper, not the SPI, which carries no dependency.
     */
    private interface StoredTable {
        @JsonInclude(JsonInclude.Include.NON_DEFAULT) boolean oneRow();
        @JsonInclude(JsonInclude.Include.NON_EMPTY) List<String> measures();
        @JsonInclude(JsonInclude.Include.NON_EMPTY) List<SchemaCard.Distribution> distributions();
        @JsonInclude(JsonInclude.Include.NON_EMPTY) List<String> across();
        @JsonInclude(JsonInclude.Include.NON_EMPTY) List<SchemaCard.Joined> joined();
        @JsonInclude(JsonInclude.Include.NON_EMPTY) List<SchemaCard.Composed> composed();
        @JsonInclude(JsonInclude.Include.NON_EMPTY) List<SchemaCard.Duration> durations();
    }

    /** {@code formula} (#2315) is written only when a manifest gave one: a metric's periods and older cards say nothing. */
    private interface StoredComposed {
        @JsonInclude(JsonInclude.Include.NON_NULL) String formula();
    }

    @Inject
    @DataSource("admin")
    AgroalDataSource adminDs;

    public void save(long tenantId, String sourceType, SchemaCard card) {
        String sql = "INSERT INTO connector.schema_card " +
            "(tenant_id, scope, source_type, card, discovered) VALUES (?, ?, ?, ?::jsonb, true) " +
            "ON CONFLICT (tenant_id, scope) DO UPDATE SET " +
            "  source_type = EXCLUDED.source_type, card = EXCLUDED.card, " +
            "  discovered = true, updated_at = now()";
        Jdbc.update(adminDs, "SchemaCardStore.save", sql, ps -> {
            ps.setLong(1, tenantId);
            ps.setString(2, card.scope());
            ps.setString(3, sourceType);
            ps.setString(4, M.writeValueAsString(card));
        });
    }

    /**
     * The card as it is stored, for a door that serves it (#2150): one serialiser, so a table that is no metric says
     * nothing of one.
     */
    public static String json(SchemaCard card) {
        try {
            return M.writeValueAsString(card);
        } catch (JsonProcessingException e) {
            throw new IllegalStateException("a schema card did not serialize", e);
        }
    }

    /** The scope has nothing left to describe: no card, rather than one naming nothing (#1188). */
    public void delete(long tenantId, String scope) {
        Jdbc.update(adminDs, "SchemaCardStore.delete",
            "DELETE FROM connector.schema_card WHERE tenant_id = ? AND scope = ?", ps -> {
                ps.setLong(1, tenantId);
                ps.setString(2, scope);
            });
    }

    public Optional<SchemaCard> load(long tenantId, String scope) {
        String sql = "SELECT card::text FROM connector.schema_card " +
                     "WHERE tenant_id = ? AND scope = ?";
        return Jdbc.queryOne(adminDs, "SchemaCardStore.load", sql, ps -> {
            ps.setLong(1, tenantId);
            ps.setString(2, scope);
        }, rs -> rs.getString(1)).map(json -> readCard(scope, json));
    }

    /**
     * Is this table advertised by some OTHER scope's card? Asked of the stored JSON directly —
     * a containment test on {@code card->'tables'} — because the answer is one row or none and
     * deserializing every card of the tenant to find out would be a page of work for a boolean.
     *
     * <p>It exists for the apply doors: a scope-bound integrator may legitimately declare over a
     * table no card knows yet (declaring before ingesting is a supported order of operations), but
     * never over one that belongs to a scope they do not hold. Callers must first check their OWN
     * card — a table may appear in several scopes, and this answers about the others only.
     */
    public Optional<String> findOtherScopeAdvertising(long tenantId, String scope, String table) {
        String sql = "SELECT scope FROM connector.schema_card "
                   + "WHERE tenant_id = ? AND scope <> ? "
                   + "  AND card -> 'tables' @> jsonb_build_array(jsonb_build_object('name', ?::text)) "
                   + "ORDER BY scope LIMIT 1";
        return Jdbc.queryOne(adminDs, "SchemaCardStore.findOtherScopeAdvertising", sql, ps -> {
            ps.setLong(1, tenantId);
            ps.setString(2, scope);
            ps.setString(3, table);
        }, rs -> rs.getString(1));
    }

    /** One stored card's address: whose it is and which scope it describes. */
    public record Held(long tenantId, String scope) {}

    /**
     * Every card, in EVERY tenant, that lists one of these tables or describes one of these scopes, and each of
     * {@code cards} that is stored (one tenant's card of one scope: a metric's owner's, #2150). Across tenants on
     * purpose: an entity is shared by every tenant, so a re-apply or a delete changes the cards of tenants that never
     * applied it. It reads addresses only; each rebuild that follows runs as the card's own tenant. A table is asked
     * of the stored JSON by containment, as {@link #findOtherScopeAdvertising} asks it, one test per table.
     */
    public List<Held> cardsListingAnyOrIn(List<String> tables, List<String> scopes, List<Held> cards) {
        String sql = "SELECT tenant_id, scope FROM connector.schema_card "
                   + "WHERE scope = ANY(?) "
                   + "   OR (tenant_id, scope) IN (SELECT h.t, h.s FROM unnest(?::bigint[], ?::text[]) AS h(t, s)) "
                   + "   OR card -> 'tables' @> ANY (SELECT jsonb_build_array(jsonb_build_object('name', t)) "
                   + "                               FROM unnest(?::text[]) AS t) "
                   + "ORDER BY tenant_id, scope";
        return Jdbc.query(adminDs, "SchemaCardStore.cardsListingAnyOrIn", sql, ps -> {
            ps.setArray(1, ps.getConnection().createArrayOf("text", scopes.toArray()));
            ps.setArray(2, ps.getConnection().createArrayOf("bigint", cards.stream().map(Held::tenantId).toArray()));
            ps.setArray(3, ps.getConnection().createArrayOf("text", cards.stream().map(Held::scope).toArray()));
            ps.setArray(4, ps.getConnection().createArrayOf("text", tables.toArray()));
        }, rs -> new Held(rs.getLong(1), rs.getString(2)));
    }

    /**
     * Every card, in every tenant, with a {@code composed} entry on an Entity's view that carries no {@code formula}
     * (#2315): a card stored before the formula was kept on it. A metric's own entries (its periods) have none by design
     * and are not asked: the table's kind is its name's prefix. Addresses only, as {@link #cardsListingAnyOrIn}.
     */
    public List<Held> cardsWithoutAFormula() {
        return cardsWithout("SchemaCardStore.cardsWithoutAFormula", missing("composed", "formula"), EntityViewCompiler.VIEW_PREFIX);
    }

    /**
     * #2509: the cards stored before a column kept its unit — an Entity's or a metric's column without the key, which
     * every card written since carries (null when it declares none); rebuilt once by {@link StaleCardSweep}. A card of
     * connector tables alone has no unit to gain: never rebuilt for it.
     */
    public List<Held> cardsWithoutAUnit() {
        return cardsWithout("SchemaCardStore.cardsWithoutAUnit", missing("columns", "unit"), EntityViewCompiler.VIEW_PREFIX,
            MetricCompiler.VIEW_PREFIX);
    }

    /**
     * #2882: the cards stored before a table kept the columns that name one of its rows, an Entity's or a metric's: every
     * card written since carries the list (empty when it has none). As {@link #cardsWithoutAUnit} otherwise.
     */
    public List<Held> cardsWithoutAKey() {
        return cardsWithout("SchemaCardStore.cardsWithoutAKey", "tb -> 'key' IS NULL", EntityViewCompiler.VIEW_PREFIX,
            MetricCompiler.VIEW_PREFIX);
    }

    /** One of the table's {@code array} entries has no {@code key}. A key written null is there, saying nothing. */
    private static String missing(String array, String key) {
        return "EXISTS (SELECT 1 FROM jsonb_array_elements(COALESCE(tb -> '" + array + "', '[]'::jsonb)) x WHERE x -> '" + key
            + "' IS NULL)";
    }

    /** The cards with a table {@code tb} named from one of {@code prefixes} that is {@code missing}: this class's own SQL. */
    private List<Held> cardsWithout(String name, String missing, String... prefixes) {
        String sql = "SELECT c.tenant_id, c.scope FROM connector.schema_card c "
                   + "WHERE EXISTS (SELECT 1 FROM jsonb_array_elements(c.card -> 'tables') tb "
                   + "              WHERE EXISTS (SELECT 1 FROM unnest(?::text[]) p WHERE starts_with(tb ->> 'name', p)) "
                   + "                AND " + missing + ") "
                   + "ORDER BY c.tenant_id, c.scope";
        return Jdbc.query(adminDs, name, sql, ps -> Jdbc.textArray(ps, 1, List.of(prefixes)),
            rs -> new Held(rs.getLong(1), rs.getString(2)));
    }

    /**
     * Deserialize OUTSIDE {@link Jdbc#queryOne}, on purpose: that helper catches {@code Exception} and
     * rethrows a plain {@code RuntimeException}, so a typed refusal raised inside its row mapper would
     * be wrapped away and reach the door as an anonymous 500 — the very outcome this exists to avoid.
     *
     * <p>This is the only unvalidated entry for a card: a row edited by hand, or written by an older
     * shape, can carry a name no builder could produce, and every reader of a card dereferences that
     * name. {@code SchemaCard} refuses such a name at construction, which is where Jackson lands, and
     * the refusal becomes the same typed exception every door renders as a 409 (NoSchemaExceptionMapper, #2669).
     */
    static SchemaCard readCard(String scope, String json) {
        try {
            return M.readValue(json, SchemaCard.class);
        } catch (JacksonException e) {
            throw NoSchemaException.unusable(scope, JsonFailures.words(e), e);   // #2670
        }
    }
}
