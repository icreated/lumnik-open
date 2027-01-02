package io.lumnik.hub.validator.csv;

import static org.assertj.core.api.Assertions.assertThat;

import com.fasterxml.jackson.databind.ObjectMapper;
import io.lumnik.hub.validator.ValidationError;
import java.util.List;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.ValueSource;

/** #2888: two rows, read twenty-four times, and an archive whose name grew until the store refused it. */
class ArchiveUnderTheSourceTest {

    private static List<ValidationError> judge(String afterProcess, String transport, String beside) throws Exception {
        return ArchiveUnderTheSource.refused(new ObjectMapper().readTree(
            "{\"after_process\":\"" + afterProcess + "\",\"transport\":{" + transport.replace('\'', '"') + "}" + beside.replace('\'', '"') + "}"));
    }

    @ParameterizedTest
    @ValueSource(strings = {
        "",
        "'suffix':'.csv'",
        "'prefix':null,'archive_prefix':null",
        "'prefix':'exports/','archive_prefix':'exports/archive/'",
        "'prefix':'exports/','archive_prefix':'exports/'",
        "'prefix':'exports','archive_prefix':'exports-done/'",
        "'prefix':'exports/ord','archive_prefix':'exports/'",
        "'prefix':'incoming/report.csv','archive_prefix':'incoming/'",   // report.csv.extra is listed too, and its archive
        "'prefix':'incoming/report.csv','suffix':'extra','archive_prefix':'incoming/'",
        "'prefix':'exports/','archive_prefix':'exports/archive/','archive_bucket':'b'"})
    void an_s3_archive_under_the_prefix_read_is_refused(String keys) throws Exception {
        for (String action : List.of("archive", "move")) {
            assertThat(judge(action, "'kind':'s3','bucket':'b'" + (keys.isEmpty() ? "" : "," + keys), ""))
                .extracting(ValidationError::path).containsExactly("spec.transport.archive_prefix");
        }
    }

    /** The last one: the archived name has its date before the extension, so it ends otherwise and is listed no more. */
    @ParameterizedTest
    @ValueSource(strings = {
        "'prefix':'exports/'",
        "'prefix':'exports/','archive_prefix':'exports-done/'",
        "'archive_bucket':'archives'",
        "'prefix':'incoming/report.csv'",
        "'suffix':'-orders.csv'"})
    void an_s3_archive_the_run_does_not_list_passes(String keys) throws Exception {
        assertThat(judge("archive", "'kind':'s3','bucket':'b'," + keys, "")).isEmpty();
    }

    @ParameterizedTest
    @CsvSource(delimiter = '|', value = {
        "/export/*.csv|/export",
        "/export/*.csv|/export/",
        "/export/*.csv|/export//",
        "/export/*.csv|/other/../export/",
        "/archive/*.csv|",
        "/*.csv|/",
        "*.csv|.",
        "export/*|export/"})
    void an_sftp_archive_in_the_folder_read_is_refused(String path, String archive) throws Exception {
        String beside = archive == null ? "" : ",'archive_path':'" + archive + "'";
        assertThat(judge("move", "'kind':'sftp','path':'" + path + "'", beside))
            .extracting(ValidationError::path).containsExactly("spec.archive_path");
        if (archive == null) return;
        assertThat(judge("move", "'kind':'sftp','path':'" + path + "'" + beside, ""))
            .extracting(ValidationError::path).containsExactly("spec.transport.archive_path");
    }

    /** One folder is listed, not those below it; and {@code orders.csv} does not match the name it is archived under. */
    @ParameterizedTest
    @CsvSource(delimiter = '|', value = {
        "/export/*.csv|/archive/",
        "/export/*.csv|/export/archive/",
        "/export/*.csv|",
        "/export/orders.csv|/export/",
        "/export/orders-????.csv|/export/"})
    void an_sftp_archive_the_run_does_not_list_passes(String path, String archive) throws Exception {
        assertThat(judge("archive", "'kind':'sftp','path':'" + path + "'", archive == null ? "" : ",'archive_path':'" + archive + "'")).isEmpty();
    }

    @Test
    void nothing_is_refused_when_nothing_is_archived() throws Exception {
        for (String action : List.of("none", "delete", "nonsense")) assertThat(judge(action, "'kind':'s3','bucket':'b'", "")).isEmpty();
        assertThat(judge("archive", "'kind':'local','path':'in/*.csv'", ",'archive_path':'in/'")).as("refused by its own rule").isEmpty();
        assertThat(judge("archive", "'kind':'sftp'", "")).as("no path: the block's own refusal").isEmpty();
    }
}
