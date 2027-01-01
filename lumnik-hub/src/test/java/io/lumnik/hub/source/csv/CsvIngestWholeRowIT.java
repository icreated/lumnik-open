package io.lumnik.hub.source.csv;

import io.agroal.api.AgroalDataSource;
import io.lumnik.common.sql.Jdbc;
import io.lumnik.common.tenant.TenantContext;
import io.lumnik.hub.api.sources.CsvIngestForm;
import io.lumnik.hub.api.sources.CsvIngestResult;
import io.lumnik.hub.process.RowIdentity;
import io.quarkus.agroal.DataSource;
import io.quarkus.test.junit.QuarkusTest;
import jakarta.inject.Inject;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.Connection;
import java.util.List;

import static io.lumnik.hub.testsupport.EventItSupport.execSql;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/**
 * #2704: a one-shot load guesses no key. A row is known by its whole content, so two different rows both stay, and the
 * summary tells the rows read, the rows written and the rows in the table apart.
 */
@QuarkusTest
class CsvIngestWholeRowIT {

    @Inject CsvIngestService service;
    @Inject @DataSource("admin") AgroalDataSource adminDs;

    @TempDir Path dir;

    private CsvIngestResult ingest(String name, String... lines) throws Exception {
        return ingestIn(null, name, lines);
    }

    private CsvIngestResult ingestIn(String scope, String name, String... lines) throws Exception {
        return ingestFor(1L, scope, name, lines);
    }

    private CsvIngestResult ingestByKey(String name, String key, String... lines) throws Exception {
        Path csv = dir.resolve(name + ".csv");
        Files.writeString(csv, String.join("\n", lines) + "\n");
        CsvIngestForm form = new CsvIngestForm();
        form.file = csv.toFile();
        form.name = name;
        form.scope = "whole";
        form.key = key;
        return TenantContext.callAsSystem(() -> service.execute(form, 1L));
    }

    private CsvIngestResult ingestFor(long tenant, String scope, String name, String... lines) throws Exception {
        Path csv = dir.resolve(name + ".csv");
        Files.writeString(csv, String.join("\n", lines) + "\n");
        CsvIngestForm form = new CsvIngestForm();
        form.file = csv.toFile();
        form.name = name;
        form.scope = scope;
        return TenantContext.callAsSystem(() -> service.execute(form, tenant));
    }

    private List<String> rows(String table, String expression) {
        return Jdbc.query(adminDs, "rows", "SELECT " + expression + " FROM ext." + table + " WHERE tenant_id = 1 ORDER BY 1",
            _ -> {}, rs -> rs.getString(1));
    }

    private static List<Long> counts(CsvIngestResult r) {
        return List.of((long) r.rowsRead(), (long) r.rowsWritten(), r.tableRows());
    }

    private static final String[] ORDERS = {"client,commande,montant", "C1,O1,10", "C1,O2,20", "C2,O3,30", "C1,O4,40"};

    @Test
    void rows_sharing_their_first_cell_all_stay() throws Exception {
        CsvIngestResult first = ingest("whole_orders", ORDERS);

        assertThat(counts(first)).containsExactly(4L, 4L, 4L);
        assertThat(rows("whole_orders", "commande")).containsExactly("O1", "O2", "O3", "O4");
    }

    @Test
    void the_same_file_again_writes_nothing_and_says_the_table_is_full() throws Exception {
        ingest("whole_again", ORDERS);

        CsvIngestResult again = ingest("whole_again", ORDERS);

        assertThat(again.refreshed()).isTrue();
        assertThat(counts(again)).containsExactly(4L, 0L, 4L);
    }

    @Test
    void an_edited_row_stays_beside_its_old_version() throws Exception {
        ingest("whole_edited", ORDERS);

        CsvIngestResult edited = ingest("whole_edited",
            "client,commande,montant", "C1,O1,10", "C1,O2,25", "C2,O3,30", "C1,O4,40");

        assertThat(counts(edited)).containsExactly(4L, 1L, 5L);
        assertThat(rows("whole_edited", "commande || '=' || montant"))
            .containsExactly("O1=10", "O2=20", "O2=25", "O3=30", "O4=40");
    }

    @Test
    void two_identical_rows_are_one_and_the_summary_says_so() throws Exception {
        CsvIngestResult r = ingest("whole_twins", "client,montant", "C1,10", "C1,10", "C2,20");

        assertThat(counts(r)).containsExactly(3L, 2L, 2L);
        assertThat(r.rowsSkipped()).isEqualTo(1);
    }

    @Test
    void an_empty_first_cell_is_a_row_like_any_other() throws Exception {
        CsvIngestResult r = ingest("whole_empty", "client,commande", ",O1", ",O2", "C1,O3");

        assertThat(counts(r)).containsExactly(3L, 3L, 3L);
        assertThat(rows("whole_empty", "coalesce(client, '-') || commande")).containsExactlyInAnyOrder("-O1", "-O2", "C1O3");
    }

    /** {@code id} is a name the hub keeps: the column is not promoted, and still tells two rows apart. */
    @Test
    void a_column_the_hub_does_not_promote_still_tells_two_rows_apart() throws Exception {
        CsvIngestResult r = ingest("whole_id", "id,client", "1,C1", "2,C1");

        assertThat(counts(r)).containsExactly(2L, 2L, 2L);
        assertThat(rows("whole_id", "data->>'id'")).containsExactly("1", "2");
    }

    /** #2872: the table's {@code id} counts the hub's rows; somebody who reads it for the file's reads wrong figures. */
    @Test
    void a_column_the_hub_keeps_for_itself_is_said() throws Exception {
        CsvIngestResult r = ingest("whole_said", "ID,data,client", "1042,x,C1");

        assertThat(r.warnings()).containsExactly(
            "column 'ID' of the file is kept in data only (data->>'ID'): the table's own column id is the hub's. "
                + "Rename it in the file to have a column of it",
            "column 'data' of the file is kept in data only (data->>'data'): the table's own column data is the hub's. "
                + "Rename it in the file to have a column of it");
        assertThat(ingest("whole_unsaid", "no,client", "1042,C1").warnings()).isEmpty();
    }

    /** #2872: PostgreSQL would cut both names to one, and mix January with February. */
    @Test
    void a_name_postgres_would_cut_is_refused_and_one_it_keeps_whole_is_not() throws Exception {
        String longest = "a".repeat(63);
        assertThat(ingest(longest, "no,montant", "1,100").tableName()).isEqualTo("ext." + longest);

        assertThatThrownBy(() -> ingest(longest + "b", "no,montant", "1,7")).isInstanceOf(IllegalArgumentException.class)
            .hasMessage("the table ext." + longest + "b cannot be made: its name has 64 characters and PostgreSQL keeps 63 — "
                + "give the load a shorter one with --name");
        assertThat(rows(longest, "montant::text")).containsExactly("100");
    }

    /** #2872: a load made before under a longer name keeps it: under another, it would lose its key and add its rows again. */
    @Test
    void a_load_made_before_under_a_longer_name_goes_on_by_its_key() throws Exception {
        String kept = "b".repeat(63);
        String before = kept + "_2026";
        ingestByKey(kept, "no", "no,montant", "1,100", "2,200");
        execSql(adminDs, "UPDATE connector.connector_endpoint SET name = '" + before + "', config = jsonb_set(config, "
            + "'{target,table}', '\"ext." + before + "\"') WHERE name = '" + kept + "'");
        execSql(adminDs, "UPDATE connector.connector SET name = '" + before + "' WHERE name = '" + kept + "'");

        CsvIngestResult again = ingest(before, "no,montant", "1,150", "3,300");

        assertThat(again.refreshed()).isTrue();
        assertThat(rows(kept, "no || '=' || montant")).containsExactly("1=150", "2=200", "3=300");
    }

    /** #2872: a DOS export reads as windows-1252, its accents wrong: said, and right once its encoding is given. */
    @Test
    void a_guess_that_may_be_wrong_is_said_and_an_encoding_given_is_read() throws Exception {
        CsvIngestResult guessed = ingestBytes("whole_dos", null);
        assertThat(guessed.warnings()).singleElement().asString()
            .startsWith("the encoding was guessed as windows-1252").contains("--encoding IBM850");

        CsvIngestResult told = ingestBytes("whole_told", "IBM850");
        assertThat(told.warnings()).isEmpty();
        assertThat(rows("whole_told", "nom || ' ' || ville")).containsExactly("Huré Besançon", "Lefèvre Orléans");

        assertThatThrownBy(() -> ingestBytes("whole_unknown", "latin nine")).isInstanceOf(IllegalArgumentException.class)
            .hasMessageStartingWith("the encoding given is not one the hub knows");
    }

    private CsvIngestResult ingestBytes(String name, String encoding) throws Exception {
        Path csv = dir.resolve(name + ".csv");
        Files.write(csv, "no,nom,ville\n1,Huré,Besançon\n2,Lefèvre,Orléans\n".getBytes("IBM850"));
        CsvIngestForm form = new CsvIngestForm();
        form.file = csv.toFile();
        form.name = name;
        form.scope = "whole";
        form.encoding = encoding;
        return TenantContext.callAsSystem(() -> service.execute(form, 1L));
    }

    /** Typed, the two postal codes are one number: known by what the file writes, they are two rows. */
    @Test
    void rows_a_typed_column_reads_alike_are_two_rows() throws Exception {
        CsvIngestResult r = ingest("whole_zeros", "cp,ville", "01000,X", "1000,X");

        assertThat(counts(r)).containsExactly(2L, 2L, 2L);
        assertThat(rows("whole_zeros", "data->>'cp'")).containsExactly("01000", "1000");
    }

    /** A column added with no value changes no row; one that holds values makes each row a new one. */
    @Test
    void an_empty_column_added_to_the_file_changes_no_row() throws Exception {
        ingest("whole_added", "client,montant", "C1,10");

        assertThat(counts(ingest("whole_added", "client,montant,note", "C1,10,"))).containsExactly(1L, 0L, 1L);
        assertThat(counts(ingest("whole_added", "client,montant,note", "C1,10,vip"))).containsExactly(1L, 1L, 2L);
    }

    @Test
    void more_rows_than_a_batch_are_counted_whole() throws Exception {
        String[] lines = new String[1202];
        lines[0] = "client,n";
        for (int i = 1; i <= 1201; i++) lines[i] = "C1," + (i % 1200);

        assertThat(counts(ingest("whole_batches", lines))).containsExactly(1201L, 1200L, 1200L);
    }

    /** A changed content is a new row: a Process over the table is told it has no key. */
    @Test
    void a_process_knows_the_table_has_no_key() throws Exception {
        ingest("whole_process", ORDERS);

        try (Connection c = adminDs.getConnection()) {
            assertThat(RowIdentity.of(c, 1, "ext.whole_process", false)).isEqualTo(RowIdentity.ROW_VERSION);
        }
    }

    @Test
    void a_file_with_no_row_reads_and_writes_none() throws Exception {
        assertThat(counts(ingest("whole_none", "client,montant"))).containsExactly(0L, 0L, 0L);
    }

    // ── a one-shot loaded by an earlier release, keyed by its first column ───────────────────

    /** What an earlier release left: the first column's path on the endpoint, its value as each row's key. */
    private void loadedBefore(String name, String... lines) throws Exception {
        CsvIngestResult r = ingest(name, lines);
        String key = lines[0].split(",")[0];
        execSql(adminDs, "UPDATE connector.connector_endpoint SET config = jsonb_set(config, '{target,unique_key}', "
            + "to_jsonb('$." + key + "'::text)) WHERE id = '" + r.endpointId() + "'");
        execSql(adminDs, "UPDATE ext." + name + " SET external_id = " + key + "::text WHERE tenant_id = 1");
    }

    @Test
    void a_one_shot_loaded_before_keeps_its_key_and_says_what_it_replaced() throws Exception {
        loadedBefore("before_keyed", "client,montant", "C1,10", "C2,20");

        CsvIngestResult r = ingest("before_keyed", "client,montant", "C1,11", "C1,12", "C2,20");

        assertThat(rows("before_keyed", "client || '=' || montant")).containsExactly("C1=12", "C2=20");
        assertThat(r.tableRows()).isEqualTo(2);
        assertThat(r.warnings()).singleElement().asString()
            .contains("1 row of the file").contains("'client'").contains("under another name");
    }

    /** The table holds more rows than the file: the loss is in the file's own repeats, not in the two counts. */
    @Test
    void a_repeat_is_told_even_when_the_table_is_larger_than_the_file() throws Exception {
        loadedBefore("before_large", "client,montant", "C1,10", "C2,20", "C3,30");

        assertThat(ingest("before_large", "client,montant", "C1,11", "C1,12").warnings()).singleElement().asString()
            .contains("1 row of the file replaced another");
    }

    @Test
    void a_one_shot_loaded_before_that_replaced_nothing_says_nothing() throws Exception {
        loadedBefore("before_quiet", "client,montant", "C1,10", "C2,20");

        assertThat(ingest("before_quiet", "client,montant", "C1,11", "C2,20").warnings()).isEmpty();
    }

    @Test
    void a_one_shot_loaded_before_refuses_an_empty_key_before_writing_anything() throws Exception {
        loadedBefore("before_empty", "client,montant", "C1,10");

        assertThatThrownBy(() -> ingest("before_empty", "client,montant", "C1,99", ",20"))
            .isInstanceOf(IllegalArgumentException.class)
            .hasMessageContaining("record 2 of the file").hasMessageContaining("'client'");

        assertThat(rows("before_empty", "client || '=' || montant")).containsExactly("C1=10");
    }

    /** 1.5 and 1.50 are one key once stored: told as the table holds them, not as the file spells them. */
    @Test
    void two_spellings_of_one_decimal_key_are_a_repeat() throws Exception {
        loadedBefore("before_decimal", "ref,label", "1.25,A", "2.5,B");

        assertThat(ingest("before_decimal", "ref,label", "1.5,C", "1.50,D").warnings()).singleElement().asString()
            .contains("1 row of the file replaced another");
        assertThat(rows("before_decimal", "label")).containsExactly("A", "B", "D");
    }

    @Test
    void a_refused_load_leaves_the_one_shot_as_it_was() throws Exception {
        loadedBefore("before_scope", "client,montant", "C1,10");
        String tags = "SELECT tags::text || updated_at FROM connector.connector WHERE name = 'before_scope' AND tenant_id = 1";
        String before = Jdbc.queryOne(adminDs, "tags", tags, _ -> {}, rs -> rs.getString(1)).orElseThrow();

        assertThatThrownBy(() -> ingestIn("finance", "before_scope", "client,montant,extra", ",20,x"))
            .hasMessageContaining("record 1 of the file");

        assertThat(Jdbc.queryOne(adminDs, "tags", tags, _ -> {}, rs -> rs.getString(1))).contains(before);
    }

    /** Past the keys it remembers, silence would say that nothing was replaced: the check says it is incomplete. */
    @Test
    void a_check_that_met_more_keys_than_it_remembers_says_it_is_incomplete() throws Exception {
        loadedBefore("before_capped", "client,montant", "C1,10");
        int before = service.keysHeld(2);
        try {
            assertThat(ingest("before_capped", "client,montant", "C1,1", "C2,2", "C3,3", "C3,4").warnings())
                .as("C3 comes after the two keys held: its repeat is not seen").singleElement().asString()
                .contains("incomplete").contains("more than 2 different values of 'client'").doesNotContain("At least");
            assertThat(rows("before_capped", "client || '=' || montant")).containsExactly("C1=1", "C2=2", "C3=4");

            assertThat(ingest("before_capped", "client,montant", "C1,1", "C1,2", "C2,2", "C3,3", "C3,4").warnings())
                .singleElement().asString().contains("incomplete").contains("At least 1 row of the file replaced another");

            assertThat(ingest("before_capped", "client,montant", "C1,1", "C1,2", "C2,2").warnings())
                .as("exactly the keys it holds: complete").singleElement().asString()
                .startsWith("1 row of the file replaced another").doesNotContain("incomplete");
        } finally {
            service.keysHeld(before);
        }
    }

    /** #2715: 01000 was stored 1000, and an x3001 past the hundredth row was empty without a word. */
    @Test
    void a_code_keeps_its_zeros_and_every_row_of_the_file_types_its_column() throws Exception {
        String[] lines = new String[202];
        lines[0] = "cp,siret,ref,qty";
        for (int i = 1; i < lines.length; i++) lines[i] = (74000 + i) + ",00012345678901," + i + "," + i;
        lines[150] = "01000,00012345678901,x3001,1.5";

        CsvIngestResult r = ingest("codes_whole", lines);

        assertThat(r.promoteColumns()).extracting(c -> c.name() + " " + c.type())
            .containsExactly("cp text", "siret text", "ref text", "qty decimal");
        assertThat(rows("codes_whole", "DISTINCT siret")).containsExactly("00012345678901");
        assertThat(Jdbc.query(adminDs, "row", "SELECT cp || ' ' || ref || ' ' || qty || ' ' || (data->>'cp') "
            + "FROM ext.codes_whole WHERE cp = '01000'", _ -> {}, rs -> rs.getString(1))).containsExactly("01000 x3001 1.5 01000");
        assertThat(r.warnings()).isEmpty();
    }

    /** The table keeps the type of its first load: what the file holds beside it is told, column by column. */
    @Test
    void a_table_loaded_with_a_number_column_says_the_values_it_cannot_hold() throws Exception {
        ingest("codes_typed", "cp,qty,label", "74000,1,a");

        assertThat(ingest("codes_typed", "cp,qty,label", "75000,2,b").warnings()).isEmpty();
        assertThat(ingest("codes_typed", "cp,qty,label", "01000,2.5,7").warnings()).containsExactly(
            "column 'cp' of the table is bigint since its first load, and the file holds other values in it: there, they "
                + "are empty or lose their leading zeros. To keep them, load the file under another name",
            "column 'qty' of the table is bigint since its first load, and the file holds other values in it: there, they "
                + "are empty or lose their leading zeros. To keep them, load the file under another name");
    }

    /** A text in a boolean column was stored false: it is empty there, and told. */
    @Test
    void a_text_in_a_boolean_column_is_empty_never_false() throws Exception {
        ingest("flags_typed", "ref,paid", "A,true", "B,false");

        assertThat(ingest("flags_typed", "ref,paid", "C,oui").warnings()).singleElement().asString()
            .contains("column 'paid' of the table is boolean");
        assertThat(rows("flags_typed", "ref || '=' || coalesce(paid::text, 'empty')")).containsExactly("A=true", "B=false", "C=empty");
    }

    /** An empty column says nothing of its values: a table that holds numbers there loses none. */
    @Test
    void a_file_with_nothing_in_a_typed_column_says_nothing_of_it() throws Exception {
        ingest("blank_typed", "ref,qty", "A,1");

        assertThat(ingest("blank_typed", "ref,qty", "B,").warnings()).isEmpty();
    }

    /** Spellings a number column reads: they are stored, and nothing is told. */
    @Test
    void a_number_column_reads_the_other_spellings_of_a_number() throws Exception {
        ingest("spelt_numbers", "ref,amount", "A,1.5");

        assertThat(ingest("spelt_numbers", "ref,amount", "B,.5", "C,+12.50", "D,5.", "E,1.2E3", "F,1e999999").warnings())
            .singleElement().asString().contains("'amount'");
        assertThat(rows("spelt_numbers", "ref || '=' || coalesce((amount + 0)::text, 'empty')"))
            .containsExactly("A=1.5", "B=0.5", "C=12.50", "D=5", "E=1200", "F=empty");
    }

    /** The table is every tenant's that uses the name: its columns keep their type when one of them starts again. */
    @Test
    void a_first_load_into_a_table_another_tenant_typed_reads_its_types_and_says_so() throws Exception {
        ingestFor(2L, null, "shared_typed", "cp,qty", "74000,1");

        CsvIngestResult r = ingest("shared_typed", "cp,qty", "01000,2");

        assertThat(r.warnings()).singleElement().asString().contains("column 'cp' of the table is bigint");
        assertThat(rows("shared_typed", "cp || ' ' || (data->>'cp')")).containsExactly("1000 01000");
    }

    /** The endpoint kept another type than the table's: another tenant typed it, or typed it again since (#2764 review). */
    private void tableTypedApart(String name, String column, String type) {
        execSql(adminDs, "ALTER TABLE ext." + name + " ALTER COLUMN " + column + " TYPE " + type + " USING " + column + "::" + type);
    }

    private String endpointType(CsvIngestResult r, String column) {
        return Jdbc.queryOne(adminDs, "endpointType", "SELECT p->>'type' FROM connector.connector_endpoint, "
            + "jsonb_array_elements(config->'target'->'promote') p WHERE id = '" + r.endpointId() + "' AND p->>'name' = '"
            + column + "'", _ -> {}, rs -> rs.getString(1)).orElseThrow();
    }

    /** The check read the table's type and the write the endpoint's: 2.5 was empty in a numeric column, without a word. */
    @Test
    void a_load_again_writes_in_the_tables_types_never_the_endpoints() throws Exception {
        CsvIngestResult first = ingest("apart_plain", "ref,qty,code", "A,1,7");
        tableTypedApart("apart_plain", "qty", "numeric");
        tableTypedApart("apart_plain", "code", "text");
        assertThat(endpointType(first, "qty")).as("the endpoint has not followed").isEqualTo("bigint");

        CsvIngestResult r = ingest("apart_plain", "ref,qty,code", "B,2.5,01000");

        assertThat(r.warnings()).isEmpty();
        assertThat(rows("apart_plain", "ref || ' ' || qty || ' ' || code")).containsExactly("A 1 7", "B 2.5 01000");
        assertThat(r.promoteColumns()).extracting(c -> c.name() + " " + c.type())
            .containsExactly("ref text", "qty decimal", "code text");
        assertThat(endpointType(r, "qty")).as("the endpoint follows the table").isEqualTo("decimal");
    }

    /** The other way round: the endpoint's type is the wider one, and the file lacks the column on the second load. */
    @Test
    void a_type_the_endpoint_holds_wider_is_told_and_a_column_the_file_lacks_is_empty() throws Exception {
        ingest("apart_wide", "ref,qty,code", "A,1.0,x");
        tableTypedApart("apart_wide", "qty", "bigint");
        execSql(adminDs, "UPDATE ext.apart_wide SET code = NULL");
        tableTypedApart("apart_wide", "code", "bigint");

        assertThat(ingest("apart_wide", "ref,qty", "B,2.5").warnings()).singleElement().asString()
            .contains("column 'qty' of the table is bigint");
        assertThat(rows("apart_wide", "ref || ' ' || coalesce(qty::text, 'empty')")).containsExactly("A 1", "B empty");
    }

    /** A key is made of the typed value: a one-shot keyed before finds its rows under the type that made them. */
    @Test
    void a_one_shot_keyed_before_keeps_its_keys_when_the_table_is_typed_apart() throws Exception {
        loadedBefore("apart_keyed", "code,qty", "1000,1", "2000,2");
        tableTypedApart("apart_keyed", "code", "text");
        tableTypedApart("apart_keyed", "qty", "numeric");

        CsvIngestResult r = ingest("apart_keyed", "code,qty", "01000,2.5");
        assertThat(rows("apart_keyed", "external_id || ' ' || code || ' ' || qty"))
            .as("replaced under its key, not added").containsExactly("1000 01000 2.5", "2000 2000 2");
        assertThat(r.warnings()).isEmpty();

        ingest("apart_keyed", "code,qty", "01000,3.5");
        assertThat(rows("apart_keyed", "external_id || ' ' || qty")).as("and again").containsExactly("1000 3.5", "2000 2");
    }

    /**
     * A key was made by the conversion of its day: any text but true was the key false, 1e2 the key 1E+2. The rows are
     * found under it; the column, which cannot hold the text, is empty and told.
     */
    @Test
    void a_key_is_made_as_it_was_when_its_rows_were_stored() throws Exception {
        loadedBefore("key_boolean", "active,label", "true,A", "false,B");

        CsvIngestResult r = ingest("key_boolean", "active,label", "oui,C");

        assertThat(rows("key_boolean", "external_id || ' ' || label || ' ' || coalesce(active::text, 'empty')"))
            .as("replaced under its key, not added").containsExactly("false C empty", "true A true");
        assertThat(r.warnings()).singleElement().asString().contains("column 'active' of the table is boolean");

        assertThat(ingest("key_boolean", "active,label", "oui,D", "non,E").warnings())
            .as("the check for replaced rows makes the same keys").anySatisfy(w ->
                assertThat(w).contains("1 row of the file replaced another with the same 'active'"));
        assertThat(rows("key_boolean", "external_id || ' ' || label")).containsExactly("false E", "true A");
    }

    @Test
    void a_decimal_key_too_long_for_its_column_is_made_as_it_was() throws Exception {
        String digits = "1".repeat(45);
        loadedBefore("key_decimal", "code,label", "1.5,A", "2.5,B");
        execSql(adminDs, "UPDATE ext.key_decimal SET external_id = '" + digits + ".5' WHERE label = 'B'");

        ingest("key_decimal", "code,label", "0" + digits + ".5,C");

        assertThat(rows("key_decimal", "external_id || ' ' || label")).containsExactlyInAnyOrder("1.5 A", digits + ".5 C");
    }

    /** Only the key keeps the old reading: beside it, a text is never written false, in the column or in the row. */
    @Test
    void a_boolean_beside_the_key_is_never_false_for_a_text() throws Exception {
        loadedBefore("key_beside", "ref,paid", "A,true");

        ingest("key_beside", "ref,paid", "A,oui");

        assertThat(rows("key_beside", "coalesce(paid::text, 'empty') || ' ' || (data->>'paid')")).containsExactly("empty oui");
    }
}
