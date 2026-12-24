package io.lumnik.hub;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import io.quarkus.bootstrap.BootstrapConstants;
import io.quarkus.bootstrap.app.ApplicationModelSerializer;
import io.quarkus.bootstrap.model.ApplicationModel;
import io.quarkus.maven.dependency.ResolvedDependency;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;

import java.io.IOException;
import java.io.InputStream;
import java.net.URL;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Properties;
import java.util.Set;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import java.util.stream.Collectors;
import java.util.zip.ZipEntry;
import java.util.zip.ZipFile;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * Every {@code quarkus.*} key the hub's configuration writes is one its Quarkus reads (#2558). Quarkus ignores a key no
 * extension reads, with only a startup warning ("Unrecognized configuration key"), and it judges only the active
 * profile's keys: a {@code %prod.} key it does not read never warns at all, in a build or at a start.
 *
 * <p>Judged here: every key of every profile of every {@code application.properties} on the hub's test classpath (its
 * own, its test resources', those of every module it carries), against the names declared in the
 * {@code META-INF/quarkus-config-doc/quarkus-config-model.json} of every jar of the application model the hub's
 * Quarkus build resolved for its tests: the runtime extensions and their deployment side, where the build-time keys
 * live. That model is the edition: a module the build does not carry brings neither its keys nor its extensions.
 */
class QuarkusKeysTest {

    /**
     * The profiles something activates: Quarkus's three, {@code staging} ({@code docs/dev-setup.md}), {@code otkauth}
     * (the OTK workflows), {@code k8sdev} (the Helm chart). A key under another profile is dead; Quarkus never says.
     */
    private static final Set<String> PROFILES = Set.of("dev", "test", "prod", "staging", "otkauth", "k8sdev");

    /**
     * A key the hub writes for an extension only the Pro edition carries ({@code closed-extensions}), with that
     * extension's artifact: judged where the artifact is in the model, the other edition's where it is not. A key here
     * that is written nowhere, or an artifact the Pro build does not carry, fails.
     */
    private static final Map<String, String> PRO_ONLY = Map.of(
        "quarkus.kafka.devservices.enabled", "io.quarkus:quarkus-kafka-client",
        "quarkus.langchain4j.embedding-model.provider", "io.lumnik:lumnik-llm-langchain",
        "quarkus.langchain4j.ollama.devservices.enabled", "io.lumnik:lumnik-llm-langchain",
        "quarkus.langchain4j.devservices.enabled", "io.lumnik:lumnik-llm-langchain");

    private static final String MODEL = "META-INF/quarkus-config-doc/quarkus-config-model.json";
    private static final Pattern PROFILE = Pattern.compile("^%([^.]+)\\.");
    private static final Pattern PLACEHOLDER = Pattern.compile("\"[^\"]*\"|\\[i]");
    private static final ObjectMapper JSON = new ObjectMapper();

    private static Set<String> carried;
    private static Pattern read;

    @BeforeAll
    static void readTheApplicationModel() throws IOException {
        String path = System.getProperty(BootstrapConstants.SERIALIZED_TEST_APP_MODEL);
        assertThat(path).as("the application model the hub's Quarkus build writes for its tests: run this through "
            + "Maven").isNotNull();
        ApplicationModel model = ApplicationModelSerializer.deserialize(Path.of(path));
        carried = new HashSet<>();
        Set<String> names = new HashSet<>();
        for (ResolvedDependency dependency : model.getDependencies()) {
            carried.add(dependency.getGroupId() + ":" + dependency.getArtifactId());
            for (Path jar : dependency.getResolvedPaths()) collect(jar, names);
        }
        read = Pattern.compile(names.stream().map(QuarkusKeysTest::pattern).collect(Collectors.joining("|")));
    }

    @Test
    void everyQuarkusKeyOfEveryProfileIsOneThisBuildReads() throws IOException {
        List<String> unread = new ArrayList<>();
        Set<String> written = new HashSet<>();
        ClassLoader loader = QuarkusKeysTest.class.getClassLoader();
        for (URL file : Collections.list(loader.getResources("application.properties"))) {
            Properties keys = new Properties();
            try (InputStream in = file.openStream()) {
                keys.load(in);
            }
            for (String key : keys.stringPropertyNames()) {
                written.add(bare(key));
                if (!judged(key)) unread.add(key + "  (" + file + ")");
            }
        }
        PRO_ONLY.keySet().stream().filter(k -> !written.contains(k))
            .forEach(k -> unread.add(k + "  (in PRO_ONLY, but written nowhere: drop it)"));
        if (carried.contains("io.lumnik:lumnik-rag")) {   // the Pro build, whose closed-extensions carries them all
            PRO_ONLY.values().stream().distinct().filter(a -> !carried.contains(a))
                .forEach(a -> unread.add(a + "  (in PRO_ONLY, but the Pro build does not carry it)"));
        }

        assertThat(unread).as("Quarkus ignores these keys, with only a startup warning, and never warns about another "
            + "profile's, nor about a profile nothing activates. Delete or rename each one; one the hub writes for a "
            + "Pro-only extension goes in PRO_ONLY.")
            .isEmpty();
    }

    /** The rule is not blind: a key no extension reads is refused in any profile, a declared one passes in any. */
    @ParameterizedTest(name = "{0} → {1}")
    @CsvSource({
        "quarkus.datasource.devservices.service-name,             false",   // #2558: never a datasource key
        "%prod.quarkus.oidc.client-idd,                           false",   // another profile: Quarkus never says
        "%prdo.quarkus.oidc.client-id,                            false",   // a profile nothing activates
        "'%dev,test.quarkus.log.level',                           true",    // two profiles, both activated
        "quarkus.langchain4j.pgvector.table,                      false",   // an extension the build does not carry
        "quarkus.datasource.\"admin\".jdbc.url,                   true",    // a map's key, quoted
        "%prod.quarkus.oidc.client-id,                            true",
        "quarkus.log.category.\"io.smallrye.config\".level,       true",    // a quoted key holding dots
        "quarkus.datasource.\"readonly\".jdbc.additional-jdbc-properties.prepareThreshold, true",
        "quarkus.hibernate-orm.validate-in-dev-mode,              true",    // build time: the deployment side's
        "quarkus.smallrye-openapi.info-title,                     true",    // ... in a module it brings
        "quarkus.keycloak.devservices.enabled,                    true",    // ... in one not named -deployment
        "lumnik.ai.enabled,                                       true",    // not Quarkus's to judge
    })
    void aKeyPassesWhenItsProfileIsActivatedAndAnExtensionOfThisBuildDeclaresIt(String key, boolean expected) {
        assertThat(judged(key)).isEqualTo(expected);
    }

    /**
     * Whether a key passes: under profiles something activates, and not Quarkus's, or read by this build, or a
     * {@link #PRO_ONLY} key whose extension this build does not carry.
     */
    private static boolean judged(String key) {
        Matcher profile = PROFILE.matcher(key);
        if (profile.find() && !PROFILES.containsAll(Arrays.asList(profile.group(1).split(",")))) return false;
        String bare = bare(key);
        return !bare.startsWith("quarkus.") || read.matcher(bare).matches()
            || PRO_ONLY.containsKey(bare) && !carried.contains(PRO_ONLY.get(bare));
    }

    private static String bare(String key) {
        return PROFILE.matcher(key).replaceFirst("");
    }

    /** The names a jar (or a module's classes directory) declares, each property's other spellings included. */
    private static void collect(Path jar, Set<String> names) throws IOException {
        if (Files.isDirectory(jar)) {
            Path model = jar.resolve(MODEL);
            if (Files.exists(model)) collect(JSON.readTree(model.toFile()).path("configRoots"), names);
        } else if (Files.isRegularFile(jar)) {
            try (ZipFile zip = new ZipFile(jar.toFile())) {
                ZipEntry model = zip.getEntry(MODEL);
                if (model == null) return;
                try (InputStream in = zip.getInputStream(model)) {
                    collect(JSON.readTree(in).path("configRoots"), names);
                }
            }
        }
    }

    private static void collect(JsonNode items, Set<String> names) {
        for (JsonNode item : items) {
            JsonNode path = item.path("path").path("property");
            if (path.isTextual()) names.add(path.asText());
            for (JsonNode other : item.path("additionalPaths")) {
                if (other.path("property").isTextual()) names.add(other.path("property").asText());
            }
            collect(item.path("items"), names);
        }
    }

    /** A declared name as a pattern: a {@code "…"} segment is any one segment (a map's key), {@code [i]} an index. */
    private static String pattern(String name) {
        return Arrays.stream(PLACEHOLDER.splitWithDelimiters(name, 0))
            .map(part -> part.equals("[i]") ? "\\[\\d+]"
                : part.startsWith("\"") ? "(?:\"[^\"]+\"|[^.\"]+)"
                : Pattern.quote(part))
            .collect(Collectors.joining());
    }
}
