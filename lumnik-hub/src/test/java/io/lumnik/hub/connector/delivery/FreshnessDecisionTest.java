package io.lumnik.hub.connector.delivery;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.dataformat.yaml.YAMLFactory;
import io.lumnik.hub.connector.delivery.DeliveryReplay.Opened;
import org.junit.jupiter.api.Test;

import java.io.IOException;
import java.time.Instant;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;

/** #2274: what a missed delivery says, in words and in its bounded evidence. */
class FreshnessDecisionTest {

    private static final ObjectMapper JSON = new ObjectMapper();

    private static Expects paris() throws IOException {
        return Expects.of(new ObjectMapper(new YAMLFactory())
            .readTree("{every: day, by: '07:00', zone: Europe/Paris, on: [mon, tue, wed, thu, fri]}"));
    }

    private static Opened opened() {
        RunRef ref = new RunRef(Instant.parse("2026-12-03T06:10:00Z"), new UUID(0, 7));
        RunFact proof = new RunFact(ref, Instant.parse("2026-12-03T06:11:00Z"), "Completed", null, 1);
        return new Opened(Instant.parse("2026-12-03T06:00:00Z"), Instant.parse("2026-12-02T06:00:00Z"), proof);
    }

    @Test
    void the_message_says_the_deadline_and_the_last_file_in_the_expectation_zone() throws IOException {
        assertThat(FreshnessDecision.message(paris(), opened(), Instant.parse("2026-12-02T05:58:00Z")))
            .isEqualTo("the file expected by 07:00 (Europe/Paris) on 2026-12-03 did not come; "
                + "last file: 2026-12-02 06:58");
    }

    @Test
    void no_file_read_yet_is_said() throws IOException {
        assertThat(FreshnessDecision.message(paris(), opened(), null))
            .endsWith("did not come; last file: none read");
    }

    private static Expects parisSaying(String message) throws IOException {
        Expects p = paris();
        return new Expects(p.by(), p.zone(), p.on(), message);
    }

    /** #2361: the expectation's own sentence, over what the judgment knows, in its zone — csv.md's example, verbatim. */
    @Test
    void a_declared_message_is_the_sentence() throws IOException {
        assertThat(FreshnessDecision.message(
                parisSaying("Export des encours attendu à {by} le {day} : non reçu. Dernier fichier lu : {last_file}"),
                opened(), Instant.parse("2026-12-02T05:58:00Z")))
            .isEqualTo("Export des encours attendu à 07:00 le 2026-12-03 : non reçu. "
                + "Dernier fichier lu : 2026-12-02 06:58");
        assertThat(FreshnessDecision.message(parisSaying("{by} ({zone})"), opened(), null))
            .isEqualTo("07:00 (Europe/Paris)");
    }

    /** « none read » is the English sentence's own words: a declared one says nothing there, as a Process's empty value. */
    @Test
    void a_declared_message_says_no_file_read_as_nothing() throws IOException {
        assertThat(FreshnessDecision.message(parisSaying("Non reçu le {day} ({last_file})"), opened(), null))
            .isEqualTo("Non reçu le 2026-12-03 ()");
    }

    @Test
    void the_payload_is_bounded() throws IOException {
        JsonNode p = JSON.readTree(FreshnessDecision.payload(paris(), "erp", "default", opened(), null));

        assertThat(p.fieldNames()).toIterable().containsExactly("message", "connector", "endpoint", "evidence");
        JsonNode ev = p.get("evidence");
        assertThat(ev.fieldNames()).toIterable()
            .containsExactly("expects", "occurrence", "window", "last_file", "proof");
        assertThat(ev.get("expects").get("zone").asText()).isEqualTo("Europe/Paris");
        assertThat(ev.get("expects").get("on")).hasSize(5);
        assertThat(ev.get("occurrence").asText()).isEqualTo("2026-12-03T06:00:00Z");
        assertThat(ev.get("window").get(0).asText()).isEqualTo("2026-12-02T06:00:00Z");
        assertThat(ev.get("last_file").isNull()).isTrue();
        assertThat(ev.get("proof").fieldNames()).toIterable()
            .containsExactly("run", "started", "ended", "files_unchanged");
        assertThat(ev.get("proof").get("files_unchanged").asLong()).isEqualTo(1);
    }
}
