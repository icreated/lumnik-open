package io.lumnik.hub.connector.rest;

import java.nio.ByteBuffer;
import java.nio.CharBuffer;
import java.nio.charset.Charset;
import java.nio.charset.CharsetDecoder;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Optional;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * An answer's bytes as text (#2871): in the encoding the source names, and in UTF-8 when it names none. It names one by a
 * byte order mark, by the {@code charset} of its Content-Type, or in an XML declaration, asked in that order: the first the
 * bytes really read in. A mark is no part of the text.
 *
 * @param text       always there, a byte no encoding reads replaced: an error page, a login page, is still read
 * @param unreadable why no row may be read off it, a letter being lost for good; null when every byte was read
 */
public record AnswerText(String text, String unreadable) {

    private static final char REPLACED = '\uFFFD';
    /** The byte order marks, each the start of its encoding. */
    private static final Map<Charset, byte[]> MARKS = Map.of(StandardCharsets.UTF_8, new byte[] {(byte) 0xEF, (byte) 0xBB, (byte) 0xBF},
        StandardCharsets.UTF_16BE, new byte[] {(byte) 0xFE, (byte) 0xFF}, StandardCharsets.UTF_16LE, new byte[] {(byte) 0xFF, (byte) 0xFE});
    /** How an XML declaration starts in UTF-16 with no mark: two characters no other encoding writes so, whatever is named. */
    private static final List<Charset> UTF_16 = List.of(StandardCharsets.UTF_16LE, StandardCharsets.UTF_16BE);
    /** Where an XML declaration must stand: at the very start. Its encoding is written in ASCII, whatever it is. */
    private static final int DECLARATION = 256;
    private static final Pattern XML_ENCODING =
        Pattern.compile("^<\\?xml\\s[^>]*?\\bencoding\\s*=\\s*[\"']([A-Za-z][A-Za-z0-9._-]{0,39})[\"']");

    public static AnswerText of(Map<String, List<String>> headers, byte[] bytes) {
        for (Map.Entry<Charset, byte[]> mark : MARKS.entrySet()) {
            if (startsWith(bytes, mark.getValue())) return read(bytes, mark.getValue().length, List.of(mark.getKey()), true);
        }
        for (Charset charset : UTF_16) {
            if (startsWith(bytes, "<?".getBytes(charset))) return read(bytes, 0, List.of(charset), true);
        }
        List<Charset> named = new ArrayList<>();
        RestResponse.header(headers, "Content-Type").flatMap(RestResponse::charsetIn).flatMap(AnswerText::known).ifPresent(named::add);
        Matcher xml = XML_ENCODING.matcher(new String(bytes, 0, Math.min(bytes.length, DECLARATION), StandardCharsets.ISO_8859_1));
        // a declaration these bytes let us read is not in the UTF-16 a .NET service writes there over UTF-8
        if (xml.find()) known(xml.group(1)).filter(AnswerText::writesAsAscii).ifPresent(named::add);
        return named.isEmpty() ? read(bytes, 0, List.of(StandardCharsets.UTF_8), false) : read(bytes, 0, named, true);
    }

    private static boolean startsWith(byte[] bytes, byte[] start) {
        return bytes.length >= start.length && Arrays.equals(bytes, 0, start.length, start, 0, start.length);
    }

    /** The bytes past a mark of {@code from}, in the first of {@code tried} that reads them all; {@code named} by the source. */
    private static AnswerText read(byte[] bytes, int from, List<Charset> tried, boolean named) {
        String first = null;
        for (Charset charset : tried) {
            String text = new String(bytes, from, bytes.length - from, charset);
            if (text.indexOf(REPLACED) < 0 || reads(charset, bytes, from)) return new AnswerText(text, null);
            if (first == null) first = text;
        }
        return new AnswerText(first, named
            ? "the answer cannot be read in the encoding it names (" + tried.getFirst().name().toLowerCase(Locale.ROOT)
                + "): a letter would be lost"
            : "the answer is not in UTF-8 and names no encoding the hub knows: a letter would be lost — the source has to name it,"
                + " as in Content-Type: application/json; charset=windows-1252");
    }

    /** Whether every byte reads in {@code charset}; a text that holds the replacement character itself does. */
    private static boolean reads(Charset charset, byte[] bytes, int from) {
        CharsetDecoder decoder = charset.newDecoder();   // reports a byte it cannot read, where a String replaces it
        ByteBuffer in = ByteBuffer.wrap(bytes, from, bytes.length - from);
        CharBuffer out = CharBuffer.allocate(8192);   // read through, never kept: an answer may weigh tens of megabytes
        while (true) {
            var step = decoder.decode(in, out, true);
            if (step.isError()) return false;
            if (step.isUnderflow()) return true;
            out.clear();
        }
    }

    private static boolean writesAsAscii(Charset charset) {
        return charset.canEncode() && Arrays.equals("<?xml".getBytes(charset), "<?xml".getBytes(StandardCharsets.US_ASCII));
    }

    /** A name this JVM reads; none for any other: UTF-8 is then tried, as for an answer that names nothing. */
    private static Optional<Charset> known(String name) {
        try {
            return Optional.of(Charset.forName(name));
        } catch (IllegalArgumentException unknown) {
            return Optional.empty();
        }
    }
}
