package me.haroldmartin.detektrules;

import static org.junit.jupiter.api.Assertions.assertTrue;

import java.io.File;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Comparator;
import java.util.List;
import java.util.stream.Stream;
import org.gradle.testkit.runner.GradleRunner;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

/**
 * Runs {@code detektMain} in a throwaway consumer project that applies the built rules jar exactly as users do,
 * with {@code detektPlugins(files(...))} and no detekt.yml of its own. This catches what unit tests can't: a
 * broken META-INF/services registration or packaging, a shipped config/config.yml that doesn't activate the rules
 * (third-party rules are inactive unless a config enables them), and typed rules not running end-to-end.
 *
 * <p>Written in Java because the Gradle API on this source set's classpath carries Kotlin metadata newer than
 * the Kotlin version this build is pinned to (detekt 1.23's) can read.
 */
class PluginFunctionalTest {
    private static final List<String> EXPECTED_RULES = List.of(
        "NoNotNullOperator",
        "AvoidFirstOrLastOnList",
        "NoUncheckedIndexing"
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
        // Copy into the per-run directory: detekt caches plugin class loaders by file path, so a reused TestKit
        // daemon could otherwise serve classes from a previously built jar at the same path.
        Path pluginJar = projectDir.resolve("hbmartin-detekt-rules.jar");
        Files.copy(Path.of(System.getProperty("pluginJar")), pluginJar);
        writeConsumerProject(pluginJar);

        GradleRunner.create()
            .withProjectDir(projectDir.toFile())
            .withArguments("detektMain", "--stacktrace")
            .build();

        String report = Files.readString(projectDir.resolve("build/reports/detekt/main.xml"));
        for (String rule : EXPECTED_RULES) {
            assertTrue(report.contains("source=\"detekt." + rule + "\""), rule + " not reported in:\n" + report);
        }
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
                id("io.gitlab.arturbosch.detekt") version "%s"
            }
            dependencies {
                detektPlugins(files("%s"))
            }
            detekt {
                buildUponDefaultConfig = true
                disableDefaultRuleSets = true
                ignoreFailures = true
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
