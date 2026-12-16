package me.haroldmartin.detektrules;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.io.File;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Comparator;
import java.util.List;
import java.util.stream.IntStream;
import java.util.stream.Stream;
import org.gradle.testkit.runner.GradleRunner;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Disabled;
import org.junit.jupiter.api.Test;

/**
 * Runs {@code detektMain} in a throwaway consumer project that applies the built rules jar exactly as users do,
 * with {@code detektPlugins(files(...))}. The default-config test runs without a custom configuration.
 * The custom-config tests supply a YAML configuration enabling {@code allowPrivateAndLocal} (the hash-set callback
 * test is currently disabled until K2 flow analysis is restored).
 * These tests catch what unit tests can't: a
 * broken META-INF/services registration or packaging, a shipped config/config.yml that doesn't activate the rules
 * (third-party rules are inactive unless a config enables them), and typed rules not running end-to-end.
 *
 * <p>Written in Java because, under detekt 1.23, the Gradle API on this source set's classpath carried Kotlin
 * metadata newer than the build's Kotlin could read. detekt 2 lifts that limit, but the test stays in Java.
 */
class PluginFunctionalTest {
    private static final List<String> EXPECTED_RULES = List.of(
        "NoNotNullOperator",
        "AvoidFirstOrLastOnList",
        "NoUncheckedIndexing",
        "AvoidMutableCollections"
    );

    private Path projectDir;

    // Each run gets a fresh directory under build/ instead of a JUnit @TempDir: the TestKit daemon outlives the
    // test and detekt keeps the plugin jar's class loader open, so on Windows the directory can't be deleted
    // when the test ends. Leftovers from earlier runs are removed on a best-effort basis (and by `clean`).
    @BeforeEach
    void createProjectDir() throws IOException {
        Path root = Files.createDirectories(Path.of(System.getProperty("functionalTestProjects")));
        deleteQuietly(root);
        projectDir = Files.createTempDirectory(Files.createDirectories(root), "consumer-");
    }

    @Test
    void detektMainLoadsThePluginWithItsDefaultConfigAndReportsFindings() throws IOException {
        preparePlugin();
        String report = runDetekt();
        for (String rule : EXPECTED_RULES) {
            assertTrue(report.contains("source=\"detekt." + rule + "\""), rule + " not reported in:\n" + report);
        }
    }

    @Test
    void detektMainAppliesAvoidMutableCollectionsAllowPrivateAndLocalConfig() throws IOException {
        preparePlugin();
        write("callback-fixture.yml", """
            HbmartinRuleSet:
              AvoidMutableCollections:
                active: true
                allowPrivateAndLocal: true
            """);
        String fixture = """
            fun localOnly(): Int {
                val scratch = mutableListOf(1)
                return scratch.size
            }
            fun exposedMutable() = mutableListOf(2)
            fun exposedCallback() = { items: MutableList<Int> -> items.size }
            """;
        write("src/main/kotlin/Fixture.kt", fixture);
        String report = runDetekt();
        assertFalse(report.contains("line=\"2\""), "Local mutable list should be allowed:\n" + report);
        assertTrue(
            report.lines().anyMatch(
                line -> line.contains("line=\"5\"") && line.contains("source=\"detekt.AvoidMutableCollections\"")
            ),
            "Public inferred mutable return should be reported:\n" + report
        );
        assertTrue(reportsParameter(report, fixture, "items"), report);
    }

    @Test
    @Disabled("Needs flow analysis, which AvoidMutableCollections 2.0 doesn't have yet")
    void detektMainTracksCallbacksThroughJvmHashSets() throws IOException {
        preparePlugin();
        write("callback-fixture.yml", """
            HbmartinRuleSet:
              AvoidMutableCollections:
                active: true
                allowPrivateAndLocal: true
            """);
        String fixture = """
            class Registry<T>(var handler: T? = null)
            fun unordered() = Registry<(MutableList<Int>) -> Unit>().apply {
                var cb: (MutableList<Int>) -> Unit = { hashInitial: MutableList<Int> -> hashInitial.clear() }
                val next: (MutableList<Int>) -> Unit = { hashNext: MutableList<Int> -> hashNext.clear() }
                hashSetOf(2, 1).asSequence()
                    .map { if (it == 2) cb = next; it }
                    .mapTo(mutableListOf<Int>()) { if (it == 1) handler = cb; it }
            }
            fun duplicates() = Registry<(MutableList<Int>) -> Unit>().apply {
                var cb: (MutableList<Int>) -> Unit = { duplicateFirst: MutableList<Int> -> duplicateFirst.clear() }
                val next: (MutableList<Int>) -> Unit = { duplicateSecond: MutableList<Int> -> duplicateSecond.clear() }
                hashSetOf(1, 1).asSequence()
                    .mapTo(mutableListOf<Int>()) { handler = cb; cb = next; it }
            }
            """;
        write("src/main/kotlin/Fixture.kt", fixture);
        String report = runDetekt();
        assertTrue(reportsParameter(report, fixture, "hashInitial"), report);
        assertTrue(reportsParameter(report, fixture, "hashNext"), report);
        assertTrue(reportsParameter(report, fixture, "duplicateFirst"), report);
        assertFalse(reportsParameter(report, fixture, "duplicateSecond"), report);
    }

    private boolean reportsParameter(String report, String fixture, String parameter) {
        String declaration = "{ " + parameter + ": ";
        List<String> lines = fixture.lines().toList();
        int[] matchingLines = IntStream.range(0, lines.size())
            .filter(index -> lines.get(index).contains(declaration))
            .toArray();
        assertEquals(1, matchingLines.length, "Expected one fixture declaration for " + parameter);
        int index = matchingLines[0];
        int column = lines.get(index).indexOf(declaration) + declaration.length() + 1;
        return report.lines().anyMatch(error -> error.contains("line=\"" + (index + 1) + "\"")
            && error.contains("column=\"" + column + "\"")
            && error.contains("source=\"detekt.AvoidMutableCollections\""));
    }

    private void preparePlugin() throws IOException {
        // Detekt caches plugin class loaders by file path across Gradle TestKit runs.
        Path pluginJar = projectDir.resolve("hbmartin-detekt-rules.jar");
        Files.copy(Path.of(System.getProperty("pluginJar")), pluginJar);
        writeConsumerProject(pluginJar);
    }

    private String runDetekt() throws IOException {
        GradleRunner.create()
            .withProjectDir(projectDir.toFile())
            .withArguments("detektMain", "--stacktrace")
            .build();
        return Files.readString(projectDir.resolve("build/reports/detekt/main.xml"));
    }

    private void writeConsumerProject(Path pluginJar) throws IOException {
        write("settings.gradle.kts", """
            pluginManagement {
                repositories {
                    gradlePluginPortal()
                    mavenCentral()
                }
            }
            dependencyResolutionManagement {
                repositories {
                    mavenCentral()
                }
            }
            rootProject.name = "consumer"
            """);
        write("build.gradle.kts", """
            plugins {
                kotlin("jvm") version "%s"
                id("dev.detekt") version "%s"
            }
            dependencies {
                detektPlugins(files("%s"))
            }
            detekt {
                buildUponDefaultConfig = true
                disableDefaultRuleSets = true
                ignoreFailures = true
                val callbackFixture = file("callback-fixture.yml")
                if (callbackFixture.isFile) config.setFrom(callbackFixture)
            }
            """.formatted(
                System.getProperty("kotlinVersion"),
                System.getProperty("detektVersion"),
                pluginJar.toAbsolutePath().toString().replace('\\', '/')
            ));
        write("gradle.properties", "org.gradle.configuration-cache=false\n");
        write("src/main/kotlin/Fixture.kt", """
            fun forceUnwrap(value: String?): String = value!!
            fun head(values: List<Int>): Int = values.first()
            fun second(values: List<Int>): Int = values[1]
            fun makeMutable(): MutableList<Int> = mutableListOf(1)
            """);
    }

    private static void deleteQuietly(Path root) throws IOException {
        try (Stream<Path> paths = Files.walk(root)) {
            paths.sorted(Comparator.reverseOrder())
                .filter(path -> !path.equals(root))
                .map(Path::toFile)
                .forEach(File::delete);
        }
    }

    private void write(String relativePath, String content) throws IOException {
        Path file = projectDir.resolve(relativePath);
        Files.createDirectories(file.getParent());
        Files.writeString(file, content, StandardCharsets.UTF_8);
    }
}
