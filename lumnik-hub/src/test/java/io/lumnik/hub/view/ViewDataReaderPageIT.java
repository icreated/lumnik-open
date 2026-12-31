package io.lumnik.hub.view;

import io.agroal.api.AgroalDataSource;
import io.lumnik.hub.testsupport.LockWaits;
import io.lumnik.hub.testsupport.TestThreads;
import io.quarkus.agroal.DataSource;
import io.quarkus.test.junit.QuarkusTest;
import jakarta.inject.Inject;
import jakarta.transaction.Transactional;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.ValueSource;

import java.sql.Connection;
import java.sql.SQLException;
import java.sql.Statement;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.TimeUnit;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/**
 * Walking a View page by page (#777) against a real Postgres: every row exactly once, in the
 * contract's order, whatever the page size — through duplicated first-column values, NULLs, a
 * non-text first column, and (for a relation with no id, paged by position) rows identical on every shown column.
 */
@QuarkusTest
class ViewDataReaderPageIT {

    @Inject ViewDataReader reader;

    @Inject
    @DataSource("admin")
    AgroalDataSource adminDs;

    private void exec(String sql) {
        try (Connection c = adminDs.getConnection(); Statement st = c.createStatement()) {
            st.execute(sql);
        } catch (Exception e) { throw new RuntimeException(e); }
    }

    private static ResolvedView view(String table, String... colsAndTypes) {
        List<ResolvedView.Column> cols = new ArrayList<>();
        for (int i = 0; i < colsAndTypes.length; i += 2)
            cols.add(new ResolvedView.Column(colsAndTypes[i], colsAndTypes[i], colsAndTypes[i + 1]));
        return new ResolvedView("T", table, cols);
    }

    /** Every page, following {@code next} like a client would; the rows concatenated. */
    private List<Map<String,Object>> walk(ResolvedView rv, List<ViewFilter> filters, boolean hasId, int size) {
        List<Map<String,Object>> all = new ArrayList<>();
        ViewCursor.Boundary after = null;
        for (int guard = 0; guard < 1000; guard++) {
            ViewDataReader.PageResult r = reader.readPage(1L, rv, filters, hasId, new ViewDataReader.Page(size, after));
            assertThat(r.rows().size()).isLessThanOrEqualTo(size);
            all.addAll(r.rows());
            if (!r.hasMore()) {
                assertThat(r.next()).as("no cursor on the last page").isNull();
                return all;
            }
            assertThat(r.rows()).as("a page that has more is full").hasSize(size);
            after = r.next();
        }
        throw new AssertionError("the walk never ended");
    }

    private void seedIdTable() {
        exec("DROP TABLE IF EXISTS connector.t_page_id");
        exec("CREATE TABLE connector.t_page_id (id BIGSERIAL PRIMARY KEY, code text, n int)");
        // 3 distinct codes repeated, 6 NULL codes, a spread of ids; inserted out of order on purpose
        exec("INSERT INTO connector.t_page_id (code, n) SELECT "
           + "CASE WHEN g % 5 = 0 THEN NULL ELSE 'C-' || (g % 3) END, (g * 7) % 11 FROM generate_series(1, 31) g");
    }

    private List<Object> expectedIds(String orderBy) {
        List<Object> ids = new ArrayList<>();
        try (Connection c = adminDs.getConnection(); Statement st = c.createStatement();
             var rs = st.executeQuery("SELECT id FROM connector.t_page_id ORDER BY " + orderBy)) {
            while (rs.next()) ids.add(rs.getLong(1));
        } catch (Exception e) { throw new RuntimeException(e); }
        return ids;
    }

    private static List<Object> col(List<Map<String,Object>> rows, String name) {
        return rows.stream().map(r -> r.get(name)).toList();
    }

    @Transactional
    @Test void idRelation_everyPageSize_servesEveryRowOnceInContractOrder() {
        seedIdTable();
        ResolvedView rv = view("connector.t_page_id", "code", "text", "n", "int4", "id", "bigint");
        List<Object> expected = expectedIds("code NULLS LAST, id");
        for (int size : new int[] {1, 2, 5, 7, 30, 31, 32, 200}) {
            assertThat(col(walk(rv, List.of(), true, size), "id")).as("page size " + size).isEqualTo(expected);
        }
    }

    @Transactional
    @Test void idRelation_nonTextFirstColumn_pagesInItsOwnTypeOrder() {
        seedIdTable();
        ResolvedView rv = view("connector.t_page_id", "n", "int4", "code", "text");
        // numeric order, not text order: 10 after 9
        assertThat(col(walk(rv, List.of(), true, 4), "n")).isEqualTo(
            col(walk(rv, List.of(), true, 1000), "n")).isSortedAccordingTo((a, b) -> ((Integer) a).compareTo((Integer) b));
        assertThat(col(walk(rv, List.of(), true, 4), "n").size()).isEqualTo(31);
    }

    @Transactional
    @Test void idRelation_firstColumnIsTheId_pagesOnIdAlone() {
        seedIdTable();
        ResolvedView rv = view("connector.t_page_id", "id", "bigint", "code", "text");
        assertThat(col(walk(rv, List.of(), true, 6), "id")).isEqualTo(expectedIds("id"));
    }

    @Transactional
    @Test void idRelation_withAFilter_pagesOnlyTheMatchingRows() {
        seedIdTable();
        ResolvedView rv = view("connector.t_page_id", "code", "text", "n", "int4");
        List<ViewFilter> f = List.of(new ViewFilter("code", "=", "C-1"));
        List<Map<String,Object>> rows = walk(rv, f, true, 3);
        assertThat(rows).isNotEmpty().allSatisfy(r -> assertThat(r.get("code")).isEqualTo("C-1"));
        assertThat(rows).hasSize(walk(rv, f, true, 1000).size());
    }

    @Transactional
    @Test void idRelation_aDeletedBoundaryRow_isTheOneRefusal() {
        seedIdTable();
        ResolvedView rv = view("connector.t_page_id", "code", "text");
        ViewDataReader.PageResult first = reader.readPage(1L, rv, List.of(), true, new ViewDataReader.Page(3, null));
        exec("DELETE FROM connector.t_page_id WHERE id = " + first.next().values().get(0));
        assertThatThrownBy(() -> reader.readPage(1L, rv, List.of(), true, new ViewDataReader.Page(3, first.next())))
            .isInstanceOf(IllegalArgumentException.class).hasMessage(ViewCursor.REFUSAL);
    }

    /**
     * #2864: the page starts after the boundary row's first column as it reads now. Moved to the end of the order, it took
     * the start of the next page with it: the rows between were never shown, and the page said it was the last.
     */
    @Transactional
    @ParameterizedTest
    @CsvSource(nullValues = "null", value = {"A,Z", "A,null", "null,A", "null,''", "'',null", "A,'A '"})
    void idRelation_aBoundaryRowWhoseFirstColumnChanged_isTheOneRefusal(String was, String now) {
        seedIdTable();
        exec("UPDATE connector.t_page_id SET code = " + literal(was));
        ResolvedView rv = view("connector.t_page_id", "code", "text");
        ViewDataReader.PageResult first = reader.readPage(1L, rv, List.of(), true, new ViewDataReader.Page(3, null));
        exec("UPDATE connector.t_page_id SET code = " + literal(now) + " WHERE id = " + first.next().values().get(0));
        assertThatThrownBy(() -> reader.readPage(1L, rv, List.of(), true, new ViewDataReader.Page(3, first.next())))
            .isInstanceOf(IllegalArgumentException.class).hasMessage(ViewCursor.REFUSAL);
    }

    /** #2864: only what orders the page counts: another column of the row may change, and any other row. */
    @Transactional
    @Test void idRelation_aBoundaryRowChangedElsewhere_goesOn() {
        seedIdTable();
        ResolvedView rv = view("connector.t_page_id", "n", "int4", "code", "text");
        ViewDataReader.PageResult first = reader.readPage(1L, rv, List.of(), true, new ViewDataReader.Page(3, null));
        exec("UPDATE connector.t_page_id SET code = 'moved' WHERE id = " + first.next().values().get(0));
        assertThat(reader.readPage(1L, rv, List.of(), true, new ViewDataReader.Page(3, first.next())).rows()).hasSize(3);
    }

    /**
     * The page and the check of its boundary read one snapshot (#2937 review). The view waits, its statement begun while the
     * row stands elsewhere; the row comes back before the statement ends. Read apart, the check found it where it was served
     * and let through a page read from the other place: rows skipped, or none at all.
     */
    @Transactional
    @ParameterizedTest
    @CsvSource({"D5, some rows after it", "Z, none"})
    void idRelation_aBoundaryRowThatMovesAndComesBackWhileThePageIsRead_isTheOneRefusal(String elsewhere, String then)
        throws Exception {
        String gate = "view-page-gate";
        exec("DROP VIEW IF EXISTS connector.t_page_gated");
        exec("DROP TABLE IF EXISTS connector.t_page_back");
        exec("CREATE TABLE connector.t_page_back (id BIGSERIAL PRIMARY KEY, code text)");
        exec("INSERT INTO connector.t_page_back (code) VALUES ('A'), ('B'), ('C'), ('D'), ('E')");
        exec("CREATE OR REPLACE FUNCTION connector.page_gate() RETURNS boolean LANGUAGE plpgsql VOLATILE AS $$ BEGIN "
            + "PERFORM pg_catalog.pg_advisory_lock_shared(pg_catalog.hashtextextended('" + gate + "', 0)); "
            + "PERFORM pg_catalog.pg_advisory_unlock_shared(pg_catalog.hashtextextended('" + gate + "', 0)); RETURN true; END $$");
        exec("CREATE VIEW connector.t_page_gated AS SELECT id, code FROM connector.t_page_back WHERE connector.page_gate()");
        ResolvedView rv = view("connector.t_page_gated", "code", "text");
        ViewDataReader.PageResult first = reader.readPage(1L, rv, List.of(), true, new ViewDataReader.Page(2, null));
        assertThat(col(first.rows(), "code")).containsExactly("A", "B");
        exec("UPDATE connector.t_page_back SET code = '" + elsewhere + "' WHERE code = 'B'");
        try (Connection holder = adminDs.getConnection(); Statement st = holder.createStatement()) {
            st.execute("SELECT pg_advisory_lock(hashtextextended('" + gate + "', 0))");
            CompletableFuture<Void> back = CompletableFuture.runAsync(() -> {
                try {
                    LockWaits.awaitAdvisoryWaiters(adminDs, gate, 1);
                    exec("UPDATE connector.t_page_back SET code = 'B' WHERE code = '" + elsewhere + "'");
                } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                } finally {
                    try { st.execute("SELECT pg_advisory_unlock_all()"); } catch (SQLException e) { throw new IllegalStateException(e); }
                }
            }, TestThreads.OWN);
            assertThatThrownBy(() -> reader.readPage(1L, rv, List.of(), true, new ViewDataReader.Page(2, first.next())))
                .isInstanceOf(IllegalArgumentException.class).hasMessage(ViewCursor.REFUSAL);
            back.get(30, TimeUnit.SECONDS);
        }
    }

    /** #2937 review: no name of the view's columns meets one the page gives to its own. */
    @Transactional
    @ParameterizedTest
    @ValueSource(strings = {"_mark", "mark", "v", "c0", "c1", "t", "b", "p", "bc"})
    void idRelation_anyColumnName_pagesInItsOwnOrder(String name) {
        exec("DROP TABLE IF EXISTS connector.t_page_named");
        exec("CREATE TABLE connector.t_page_named (id BIGSERIAL PRIMARY KEY, \"" + name + "\" int, label text)");
        exec("INSERT INTO connector.t_page_named (\"" + name + "\", label) SELECT CASE WHEN g = 7 THEN NULL ELSE g END, 'x' "
            + "FROM generate_series(1, 12) g ORDER BY g DESC");
        List<ViewFilter> kept = List.of(new ViewFilter(name, ">", "1"));
        ResolvedView sorted = view("connector.t_page_named", name, "int4", "label", "text");
        assertThat(col(walk(sorted, List.of(), true, 4), name)).containsExactly(1, 2, 3, 4, 5, 6, 8, 9, 10, 11, 12, null);
        assertThat(col(walk(sorted, kept, true, 4), name)).containsExactly(2, 3, 4, 5, 6, 8, 9, 10, 11, 12);
        ResolvedView shown = view("connector.t_page_named", "label", "text", name, "int4");
        assertThat(col(walk(shown, kept, true, 4), name)).as("shown beside the column that sorts")
            .containsExactly(12, 11, 10, 9, 8, 6, 5, 4, 3, 2);
    }

    private static String literal(String v) {
        return v == null ? "NULL" : "'" + v + "'";
    }

    @Transactional
    @Test void noIdRelation_duplicatesNullsAndIdenticalRows_everyRowOnce() {
        exec("DROP TABLE IF EXISTS connector.t_page_noid");
        exec("CREATE TABLE connector.t_page_noid (a text, b text)");
        // 12 rows identical on both columns, 5 NULL/NULL, 5 with NULL b, and a spread of others
        exec("INSERT INTO connector.t_page_noid SELECT 'X', 'same' FROM generate_series(1, 12)");
        exec("INSERT INTO connector.t_page_noid SELECT NULL, NULL FROM generate_series(1, 5)");
        exec("INSERT INTO connector.t_page_noid SELECT 'X', NULL FROM generate_series(1, 5)");
        exec("INSERT INTO connector.t_page_noid SELECT 'A' || (g % 4), 'b' || (g % 3) FROM generate_series(1, 20) g");
        ResolvedView rv = view("connector.t_page_noid", "a", "text", "b", "text");
        List<Map<String,Object>> expected = walk(rv, List.of(), false, 1000);
        assertThat(expected).hasSize(42);
        List<String> expectedKeys = expected.stream().map(r -> r.get("a") + "|" + r.get("b")).toList();
        for (int size : new int[] {1, 2, 3, 5, 12, 13, 41, 42, 43}) {
            List<String> got = walk(rv, List.of(), false, size).stream().map(r -> r.get("a") + "|" + r.get("b")).toList();
            assertThat(got).as("page size " + size).isEqualTo(expectedKeys);
        }
    }

    @Transactional
    @Test void firstPageOfAnEmptyResult_isEmpty_withoutMore() {
        seedIdTable();
        ResolvedView rv = view("connector.t_page_id", "code", "text");
        ViewDataReader.PageResult r = reader.readPage(1L, rv, List.of(new ViewFilter("code", "=", "nope")), true,
            new ViewDataReader.Page(10, null));
        assertThat(r.rows()).isEmpty();
        assertThat(r.hasMore()).isFalse();
        assertThat(r.next()).isNull();
    }

    @Transactional
    @Test void exactlyOnePageOfRows_saysNoMore() {
        seedIdTable();
        ResolvedView rv = view("connector.t_page_id", "code", "text");
        ViewDataReader.PageResult r = reader.readPage(1L, rv, List.of(), true, new ViewDataReader.Page(31, null));
        assertThat(r.rows()).hasSize(31);
        assertThat(r.hasMore()).as("31 rows in 31: nothing beyond").isFalse();
    }
}
