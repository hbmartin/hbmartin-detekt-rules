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
import java.util.regex.Pattern;
import java.util.stream.IntStream;
import java.util.stream.Stream;
import org.gradle.testkit.runner.GradleRunner;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

/**
 * Runs {@code detektMain} in a throwaway consumer project that applies the built rules jar exactly as users do,
 * with {@code detektPlugins(files(...))}. The default-config test runs without a custom configuration.
 * The custom-config tests supply a YAML configuration enabling both scope options (the historical 1.x
 * hash-set callback fixture is retired; see {@code docs/avoid-mutable-collections-tests.md}).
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
        "AvoidMutableCollections",
        "AvoidEnumValueOf",
        "AvoidMapGetValue",
        "NoCallableReferenceToJavaClass",
        "NoDuplicateKeysInMapOf",
        "NoThrowOnlyOverride"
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
        String fixture = """
            fun forceUnwrap(value: String?): String = value!!
            fun head(values: List<Int>): Int = values.first()
            fun second(values: List<Int>): Int = values[1]
            fun makeMutable(): MutableList<Int> = mutableListOf(1)

            class Box<T>(val value: T)
            val boxes = buildList { add(Box(mutableListOf(2))) }
            val viaLet = boxes.single().value.let(
                @Suppress("detekt.AvoidMutableCollections") { suppressedItem: MutableList<Int> -> suppressedItem }
            ).size
            val viaRun = boxes.single().value.run(
                @Suppress("HbmartinRuleSet:AvoidMutableCollections") fun MutableList<Int>.() = this
            ).size
            val control = boxes.single().value.let { controlItem: MutableList<Int> -> controlItem }.size
            @Suppress("AvoidMutableCollections")
            val accepted = mutableListOf(9)
            val acceptedSize = accepted.also { it.clear() }.size
            class Node(private val next: Node?) {
                val items: List<Int>
                    get() = if (next == null) mutableListOf(8)
                        else (@Suppress("AvoidMutableCollections") (next.items as MutableList<Int>)).also {}.also {}
            }

            enum class Color { RED, GREEN }
            fun parse(name: String): Color = Color.valueOf(name)
            fun port(table: Map<String, Int>, key: String): Int = table.getValue(key)
            val propertyName = Color::javaClass.name
            val ports = mapOf("http" to 80, "http" to 8080)
            interface Store { fun save(text: String) }
            class ReadOnlyStore : Store {
                override fun save(text: String) = throw UnsupportedOperationException(text)
            }
            """;
        write("src/main/kotlin/Fixture.kt", fixture);
        String report = runDetekt();
        for (String rule : EXPECTED_RULES) {
            assertTrue(report.contains("source=\"detekt." + rule + "\""), rule + " not reported in:\n" + report);
        }
        assertTrue(reportsAfter(report, fixture, "fun makeMutable(): "), report);
        assertTrue(
            report.lines().anyMatch(
                line -> line.contains("line=\"7\" column=\"5\"") &&
                    line.contains("source=\"detekt.AvoidMutableCollections\"")
            ),
            report
        );
        assertTrue(reportsAfter(report, fixture, "val viaLet = boxes.single().value."), report);
        assertTrue(reportsAfter(report, fixture, "val viaRun = boxes.single().value."), report);
        assertFalse(reportsParameter(report, fixture, "suppressedItem"), report);
        assertFalse(reportsAfter(report, fixture, "@Suppress(\"HbmartinRuleSet:AvoidMutableCollections\") fun "), report);
        assertFalse(reportsAfter(report, fixture, "val control = boxes.single().value."), report);
        assertTrue(reportsParameter(report, fixture, "controlItem"), report);
        assertFalse(reportsAfter(report, fixture, "val accepted = "), report);
        assertFalse(reportsAfter(report, fixture, "val acceptedSize = accepted."), report);
        assertTrue(reportsAfter(report, fixture, "get() = if (next == null) "), report);
        assertTrue(reportsAfter(report, fixture, "next.items as MutableList<Int>))."), report);
        assertFalse(reportsAfter(report, fixture, "next.items as MutableList<Int>)).also {}."), report);
        assertEquals(7L, findingCount(report, "AvoidMutableCollections"), report);
    }

    @Test
    void detektMainAppliesAvoidMutableCollectionsScopeOptions() throws IOException {
        preparePlugin();
        write("callback-fixture.yml", """
            HbmartinRuleSet:
              AvoidMutableCollections:
                active: true
                allowPrivate: true
                allowLocal: true
                aliases: [MutableSource]
            """);
        String fixture = """
            fun localOnly(): Int {
                val scratch = mutableListOf(1)
                return scratch.size
            }
            fun exposedMutable() = mutableListOf(2)
            fun exposedCallback() = { items: MutableList<Int> -> items.size }
            private val hidden: List<Int> = mutableListOf(3)
            val viaSuppressedCast = (@Suppress("MutableSource") (hidden as MutableList<Int>)).let { it }.size
            val viaUnsuppressedCast = (hidden as MutableList<Int>).let { it }.size
            internal fun handlers() = listOf({ nested: MutableList<Int> -> nested.size })
            public fun erased() = listOf<Any>({ discarded: MutableList<Int> -> discarded.size })
            public fun counted() = listOf({ countedItem: MutableList<Int> -> countedItem.size }).size
            """;
        write("src/main/kotlin/Fixture.kt", fixture);
        String report = runDetekt();
        assertFalse(report.contains("line=\"2\""), "Local mutable list should be allowed:\n" + report);
        assertFalse(report.contains("line=\"7\""), "Private read-only val should be allowed:\n" + report);
        assertTrue(reportsAfter(report, fixture, "fun exposedMutable() = "), report);
        assertTrue(reportsParameter(report, fixture, "items"), report);
        assertTrue(reportsAfter(report, fixture, "MutableList<Int>))."), report);
        assertFalse(reportsAfter(report, fixture, "val viaUnsuppressedCast = (hidden as MutableList<Int>)."), report);
        assertTrue(reportsAfter(report, fixture, "val viaUnsuppressedCast = (hidden as "), report);
        assertTrue(reportsAfter(report, fixture, "internal fun "), report);
        assertFalse(report.contains("line=\"11\""), "Erased callback should be allowed:\n" + report);
        assertFalse(report.contains("line=\"12\""), "Size-only callback should be allowed:\n" + report);
        assertFalse(reportsParameter(report, fixture, "nested"), report);
        assertFalse(reportsParameter(report, fixture, "discarded"), report);
        assertFalse(reportsParameter(report, fixture, "countedItem"), report);
        assertEquals(5L, findingCount(report, "AvoidMutableCollections"), report);
    }

    @Test
    void detektMainMatchesAvoidMutableCollectionsSuppressionsToACustomInstanceId() throws IOException {
        preparePlugin();
        write("callback-fixture.yml", """
            HbmartinRuleSet:
              AvoidMutableCollections:
                active: false
              AvoidMutableCollections/strict:
                active: true
                aliases: [MutableCallback]
              AvoidMutableCollections/inactive:
                active: false
            """);
        String fixture = """
            class Box<T>(val value: T)
            internal val boxes = buildList { add(Box(mutableListOf(2))) }
            val viaStrict = boxes.single().value.let(
                @Suppress("AvoidMutableCollections/strict") { strictItem: MutableList<Int> -> strictItem }
            ).size
            val viaAlias = boxes.single().value.let(
                @Suppress("MutableCallback") { aliasItem: MutableList<Int> -> aliasItem }
            ).size
            val viaDefault = boxes.single().value.let(
                @Suppress("AvoidMutableCollections") { defaultItem: MutableList<Int> -> defaultItem }
            ).size
            val viaInactive = boxes.single().value.let(
                @Suppress("AvoidMutableCollections/inactive") { inactiveItem: MutableList<Int> -> inactiveItem }
            ).size
            val control = boxes.single().value.let { controlItem: MutableList<Int> -> controlItem }.size
            @Suppress("AvoidMutableCollections")
            val plainSuppressed: MutableList<Int> = mutableListOf(3)
            """;
        write("src/main/kotlin/Fixture.kt", fixture);
        String report = runDetekt();
        String strict = "AvoidMutableCollections/strict";
        assertTrue(reportsAfter(report, fixture, "val viaStrict = boxes.single().value.", strict), report);
        assertFalse(reportsParameter(report, fixture, "strictItem", strict), report);
        assertTrue(reportsAfter(report, fixture, "val viaAlias = boxes.single().value.", strict), report);
        assertFalse(reportsParameter(report, fixture, "aliasItem", strict), report);
        assertTrue(reportsParameter(report, fixture, "defaultItem", strict), report);
        assertTrue(reportsParameter(report, fixture, "inactiveItem", strict), report);
        assertTrue(reportsParameter(report, fixture, "controlItem", strict), report);
        assertTrue(reportsAfter(report, fixture, "val plainSuppressed: ", strict), report);
        // Local mutation inside the builder is exempt. The inferred list still exposes Box<MutableList<Int>>.
        assertTrue(reportsAfter(report, fixture, "internal val ", strict), report);
        assertFalse(reportsAfter(report, fixture, "add(Box(", strict), report);
        assertEquals(7L, findingCount(report, strict), report);
        assertEquals(0L, findingCount(report, "AvoidMutableCollections"), report);
    }

    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    void detektMainIgnoresFileSuppressionsForOtherInstances(boolean strictActive) throws IOException {
        preparePlugin();
        write("callback-fixture.yml", """
            HbmartinRuleSet:
              AvoidMutableCollections:
                active: true
              AvoidMutableCollections/strict:
                active: %s
            """.formatted(strictActive));
        String fixture = """
            @file:Suppress("AvoidMutableCollections/strict")

            val cache = mutableListOf(1)
            fun read(): Int {
                cache.also { it.clear() }
                cache.apply { clear() }
                return cache.let { it }.size + cache.subList(0, 0).size
            }
            """;
        write("src/main/kotlin/Fixture.kt", fixture);
        String report = runDetekt();
        assertTrue(reportsAfter(report, fixture, "val cache = "), report);
        assertEquals(1L, findingCount(report, "AvoidMutableCollections"), report);
        assertEquals(0L, findingCount(report, "AvoidMutableCollections/strict"), report);
    }

    @Test
    void detektMainAnalyzesMultipleFilesInParallelWithCrossFileCoverage() throws IOException {
        preparePlugin();
        String declarations = """
            val sharedReadOnly: List<Int> = mutableListOf(1)
            val sharedMutable: MutableList<Int> = mutableListOf(2)
            """;
        String consumer = """
            fun useShared() {
                (sharedReadOnly as @Suppress("AvoidMutableCollections") MutableList<Int>).also { it.clear() }
                sharedMutable.also { it.clear() }
            }
            """;
        write("src/main/kotlin/Declarations.kt", declarations);
        write("src/main/kotlin/Consumer.kt", consumer);
        String buildFile = Files.readString(projectDir.resolve("build.gradle.kts"));
        write(
            "build.gradle.kts",
            buildFile.replace("ignoreFailures = true", "ignoreFailures = true\n    parallel = true")
        );
        String report = runDetekt();
        assertTrue(reportsAfter(report, declarations, "val sharedReadOnly: List<Int> = "), report);
        assertTrue(reportsAfter(report, declarations, "val sharedMutable: "), report);
        assertTrue(
            reportsAfter(
                report,
                consumer,
                "(sharedReadOnly as @Suppress(\"AvoidMutableCollections\") MutableList<Int>)."
            ),
            report
        );
        assertFalse(reportsAfter(report, consumer, "sharedMutable."), report);
        assertEquals(3L, findingCount(report, "AvoidMutableCollections"), report);
    }

    @Test
    void testSourceExclusionsReplaceTheRunnerPolicy() throws IOException {
        preparePlugin();
        write("callback-fixture.yml", """
            HbmartinRuleSet:
              NoRunBlocking/all:
                active: true
                excludes: []
              NoRunBlocking/production:
                active: true
                excludes: ['**/test/**']
              NoRunBlocking/manual:
                active: true
                excludes: ['**/generated/**']
            """);
        String fixture = """
            annotation class RunWith(val runner: kotlin.reflect.KClass<*>)
            class AndroidJUnit4
            class RobolectricTestRunner
            fun runBlocking() = Unit
            fun standalone() = runBlocking()
            class Ordinary { fun setup() = runBlocking() }
            @RunWith(AndroidJUnit4::class)
            class Device { fun android() = runBlocking() }
            @RunWith(RobolectricTestRunner::class)
            class Simulated { fun helper() = runBlocking() }
            """;
        write("src/test/kotlin/Fixture.kt", fixture);
        runGradle("detektTest", "--stacktrace");
        String report = Files.readString(projectDir.resolve("build/reports/detekt/test.xml"));
        assertEquals(2, findingCount(report, "NoRunBlocking"), report);
        assertTrue(reportsAfter(report, fixture, "fun android() = ", "NoRunBlocking"), report);
        assertTrue(reportsAfter(report, fixture, "fun helper() = ", "NoRunBlocking"), report);
        assertEquals(4, findingCount(report, "NoRunBlocking/all"), report);
        assertEquals(4, findingCount(report, "NoRunBlocking/manual"), report);
        assertEquals(0, findingCount(report, "NoRunBlocking/production"), report);
    }

    @Test
    void standaloneConfigurationHonorsCallbackDefaultsAndExplicitOverrides() throws IOException {
        preparePlugin();
        Path buildFile = projectDir.resolve("build.gradle.kts");
        write("build.gradle.kts", Files.readString(buildFile).replace(
            "buildUponDefaultConfig = true", "buildUponDefaultConfig = false"));
        write("callback-fixture.yml", """
            HbmartinRuleSet:
              active: true
              NoCallbacksInFunctions:
                active: true
              NoCallbacksInFunctions/all:
                active: true
                ignoreAnnotated: []
            """);
        write("src/main/kotlin/Fixture.kt", """
            annotation class Composable
            @Composable fun Screen(onClick: () -> Unit) = onClick()
            fun listActions(onClick: () -> Unit) = Screen(onClick)
            """);
        String report = runDetekt();
        assertEquals(1, findingCount(report, "NoCallbacksInFunctions"), report);
        assertEquals(2, findingCount(report, "NoCallbacksInFunctions/all"), report);
    }

    @Test
    void mergedDefaultsDistinguishDisabledRulesAndInstances() throws IOException {
        preparePlugin();
        write("callback-fixture.yml", """
            style:
              OneTopLevelClassOrObjectPerFile:
                active: false
            HbmartinRuleSet:
              NoRunBlocking/inactive:
                active: false
            """);
        write("src/main/kotlin/Fixture.kt", """
            @file:Suppress("OneTopLevelClassOrObjectPerFile", "DEPRECATION", "NoRunBlocking")
            @Suppress("NoRunBlocking/inactive", "Unknown")
            class Example
            """);
        String report = runDetekt();
        assertEquals(2, findingCount(report, "NoInactiveRuleSuppression"), report);
        assertTrue(report.contains("OneTopLevelClassOrObjectPerFile"), report);
        assertTrue(report.contains("NoRunBlocking/inactive"), report);
    }

    @Test
    void autocorrectIsOptInAndProducesCompilableStableBranches() throws IOException {
        preparePlugin();
        String source = "src/main/kotlin/Fixture.kt";
        String original = """
            fun label(x: Int) = when (x) {
                1 -> // nested
                    when (x) {
                        1 ->"one"
                        else -> "other"
                    }
                else ->    "unknown"
            }
            @Suppress("WhenBranchSingleLineOrBraces")
            fun suppressed(x: Int) = when (x) { else ->1 }
            """;
        write(source, original);
        assertEquals(3, findingCount(runDetekt(), "WhenBranchSingleLineOrBraces"));
        assertEquals(original, Files.readString(projectDir.resolve(source)));
        String fixed = """
            fun label(x: Int) = when (x) {
                1 -> { // nested
                    when (x) {
                        1 -> "one"
                        else -> "other"
                    }
                }
                else -> "unknown"
            }
            @Suppress("WhenBranchSingleLineOrBraces")
            fun suppressed(x: Int) = when (x) { else ->1 }
            """;
        runGradle("detektMain", "--auto-correct", "--stacktrace");
        assertEquals(fixed, Files.readString(projectDir.resolve(source)));
        runGradle("detektMain", "--auto-correct", "compileKotlin", "--stacktrace");
        assertEquals(fixed, Files.readString(projectDir.resolve(source)));
    }

    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    void autocorrectPreservesDetektExclusionsAcrossInstances(boolean fullAnalysis) throws IOException {
        preparePlugin();
        write("callback-fixture.yml", """
            HbmartinRuleSet:
              WhenBranchSingleLineOrBraces:
                active: true
                ignoreAnnotated: ['demo.Screen.Skip', 'demo.Marker']
                ignoreFunction: ['`render preview`']
              WhenBranchSingleLineOrBraces/strict:
                active: true
                aliases: ['StrictBranch']
                ignoreAnnotated: ['demo.Screen.Skip', 'demo.Marker']
                ignoreFunction: ['`render preview`']
            """);
        String source = "src/main/kotlin/Fixture.kt";
        String fileSuppression = "src/main/kotlin/FileSuppression.kt";
        String original = """
            package demo
            import other.Skip

            annotation class Marker
            typealias Ui = Marker

            class Screen {
                annotation class Skip
                @Skip fun shadowed(x: Int) = when (x) { else ->1 }
            }

            @Ui fun aliased(x: Int) = when (x) { else ->2 }
            @Suppress("StrictBranch")
            fun suppressed(x: Int) = when (x) { else ->3 }
            fun `render preview`(x: Int) = when (x) { else ->4 }
            fun fixed(x: Int) = when (x) { else ->5 }
            """;
        String suppressedFile = """
            @file:Suppress("WhenBranchSingleLineOrBraces/strict")
            package demo

            fun fileSuppressed(x: Int) = when (x) { else ->6 }
            """;
        write(source, original);
        write(fileSuppression, suppressedFile);
        write("src/main/kotlin/Other.kt", "package other\nannotation class Skip\n");

        String task = fullAnalysis ? "detektMain" : "detekt";
        String reportName = fullAnalysis ? "main" : "detekt";
        String fixed = original.replace("else ->5", "else -> 5");
        for (int run = 0; run < 2; run++) {
            runGradle(task, "--auto-correct", "--rerun-tasks");
            assertEquals(fixed, Files.readString(projectDir.resolve(source)));
            assertEquals(suppressedFile, Files.readString(projectDir.resolve(fileSuppression)));
            String report = Files.readString(projectDir.resolve("build/reports/detekt/" + reportName + ".xml"));
            assertEquals(fullAnalysis ? 2 : 4, findingCount(report, "WhenBranchSingleLineOrBraces"), report);
            assertEquals(fullAnalysis ? 0 : 2, findingCount(report, "WhenBranchSingleLineOrBraces/strict"), report);
            assertTrue(reportsAfter(report, original, "fun suppressed(x: Int) = when (x) { ",
                "WhenBranchSingleLineOrBraces"), report);
            assertTrue(reportsAfter(report, suppressedFile, "fun fileSuppressed(x: Int) = when (x) { ",
                "WhenBranchSingleLineOrBraces"), report);
        }
    }

    private boolean reportsParameter(String report, String fixture, String parameter) {
        return reportsParameter(report, fixture, parameter, "AvoidMutableCollections");
    }

    private boolean reportsParameter(String report, String fixture, String parameter, String ruleId) {
        return reportsAfter(report, fixture, "{ " + parameter + ": ", ruleId);
    }

    private boolean reportsAfter(String report, String fixture, String prefix) {
        return reportsAfter(report, fixture, prefix, "AvoidMutableCollections");
    }

    private boolean reportsAfter(String report, String fixture, String prefix, String ruleId) {
        List<String> lines = fixture.lines().toList();
        int[] matchingLines = IntStream.range(0, lines.size())
            .filter(index -> lines.get(index).contains(prefix))
            .toArray();
        assertEquals(1, matchingLines.length, "Expected one fixture line containing " + prefix);
        int index = matchingLines[0];
        int column = lines.get(index).indexOf(prefix) + prefix.length() + 1;
        // A finding on a multiline expression can put its location and rule ID on different lines in the XML.
        String location = "<error line=\"" + (index + 1) + "\" column=\"" + column + "\"";
        String rule = "source=\"detekt." + ruleId + "\"";
        return Pattern.compile(Pattern.quote(location) + "[^>]*" + Pattern.quote(rule)).matcher(report).find();
    }

    private long findingCount(String report, String ruleId) {
        String rule = "source=\"detekt." + ruleId + "\"";
        return Pattern.compile(Pattern.quote(rule)).matcher(report).results().count();
    }

    private void preparePlugin() throws IOException {
        // Detekt caches plugin class loaders by file path across Gradle TestKit runs.
        Path pluginJar = projectDir.resolve("hbmartin-detekt-rules.jar");
        Files.copy(Path.of(System.getProperty("pluginJar")), pluginJar);
        writeConsumerProject(pluginJar);
    }

    private void runGradle(String... arguments) {
        GradleRunner.create()
            .withProjectDir(projectDir.toFile())
            .withArguments(arguments)
            .build();
    }

    private String runDetekt() throws IOException {
        runGradle("detektMain", "--stacktrace");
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
        // TestKit reuses the daemon while Detekt loads the plugin separately for each fixture.
        write("gradle.properties", """
            org.gradle.configuration-cache=false
            org.gradle.jvmargs=-Xmx512m -XX:MaxMetaspaceSize=1280m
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
