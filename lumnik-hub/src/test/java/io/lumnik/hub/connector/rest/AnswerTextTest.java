package io.lumnik.hub.connector.rest;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.ValueSource;

import java.nio.charset.Charset;
import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;

/** #2871: an answer is read in the encoding it names, wherever it names it, and a letter it would lose is said. */
class AnswerTextTest {

    private static final String XML = "<?xml version=\"1.0\" encoding=\"%s\"?><c>Orléans, 12 €</c>";
    private static final String JSON = "{\"v\":\"Orléans, 12 €\"}";

    private static AnswerText read(String contentType, byte[] body) {
        return AnswerText.of(contentType == null ? Map.of() : Map.of("content-type", List.of(contentType)), body);
    }

    @ParameterizedTest
    @CsvSource(nullValues = "-", value = {
        "windows-1252, windows-1252, -", "windows-1252, windows-1252, text/xml", "ISO-8859-15, iso-8859-15, application/xml",
        "UTF-8, utf-8, -", "UTF-8, utf-8, text/xml;charset=utf-8",
        // the header is wrong and the document is right: the first that reads every byte wins
        "windows-1252, windows-1252, text/xml; charset=utf-8",
        // a name nobody knows is none: the document's own is asked
        "windows-1252, windows-1252, text/xml; charset=latin-nine"})
    void aDocumentIsReadInTheEncodingItsPrologueNames(String written, String named, String contentType) {
        String xml = XML.formatted(named);

        assertThat(read(contentType, xml.getBytes(Charset.forName(written)))).isEqualTo(new AnswerText(xml, null));
    }

    /** RFC 7303: with no mark, the bytes of its first characters say the encoding, and its order, before it can be read there. */
    @ParameterizedTest
    @CsvSource(nullValues = "-", value = {"UTF-16LE, utf-16, -", "UTF-16BE, utf-16, text/xml", "UTF-16LE, UTF-16LE, application/xml",
        "UTF-16BE, UTF-16BE, -", "UTF-16LE, utf-16, text/xml; charset=utf-16"})
    void aDocumentInUtf16WithNoMarkIsReadByItsFirstCharacters(String written, String named, String contentType) {
        String xml = XML.formatted(named);

        assertThat(read(contentType, xml.getBytes(Charset.forName(written)))).isEqualTo(new AnswerText(xml, null));
    }

    /** A .NET service writes its document from a string, and names the string's encoding over bytes that are UTF-8. */
    @ParameterizedTest
    @ValueSource(strings = {"utf-16", "UTF-16LE", "utf-32"})
    void aPrologueThatNamesUtf16OverUtf8BytesIsReadInUtf8(String named) {
        for (String xml : List.of(XML.formatted(named), XML.formatted(named) + " "))   // an even and an odd count of bytes
            assertThat(read("text/xml", xml.getBytes(StandardCharsets.UTF_8))).isEqualTo(new AnswerText(xml, null));
    }

    @ParameterizedTest
    @CsvSource({"windows-1252, application/json; charset=windows-1252", "windows-1252, application/json;charset=\"cp1252\"",
        "UTF-16LE, application/json; charset=utf-16le", "UTF-8, application/json", "UTF-8, application/json; charset=nonsense"})
    void aJsonIsReadInTheEncodingItsHeaderNamesElseInUtf8(String written, String contentType) {
        assertThat(read(contentType, JSON.getBytes(Charset.forName(written)))).isEqualTo(new AnswerText(JSON, null));
    }

    @ParameterizedTest
    @CsvSource({"UTF-8", "UTF-16LE", "UTF-16BE"})
    void aByteOrderMarkNamesTheEncodingAndIsNotRead(String charset) {
        byte[] marked = ("\uFEFF" + JSON).getBytes(Charset.forName(charset));

        assertThat(read("application/json", marked)).isEqualTo(new AnswerText(JSON, null));
        assertThat(read("application/json; charset=iso-8859-1", marked)).isEqualTo(new AnswerText(JSON, null));
    }

    @Test
    void aLetterThatWouldBeLostIsSaidAndTheTextStaysReadable() {
        byte[] latin = "{\"v\":\"Orléans\"}".getBytes(StandardCharsets.ISO_8859_1);

        assertThat(read("application/json", latin)).satisfies(a -> {
            assertThat(a.text()).isEqualTo("{\"v\":\"Orl\uFFFDans\"}");
            assertThat(a.unreadable()).startsWith("the answer is not in UTF-8 and names no encoding");
        });
        assertThat(read("application/json; charset=UTF-8", latin).unreadable())
            .isEqualTo("the answer cannot be read in the encoding it names (utf-8): a letter would be lost");
    }

    /** The replacement character, sent as itself, is a character like another: nothing was lost here. */
    @Test
    void aReplacementCharacterTheSourceSentIsKept() {
        String sent = "{\"v\":\"Orl\uFFFDans\"}" + " ".repeat(20_000);

        assertThat(read(null, sent.getBytes(StandardCharsets.UTF_8))).isEqualTo(new AnswerText(sent, null));
        assertThat(read(null, new byte[0])).isEqualTo(new AnswerText("", null));
    }
}
