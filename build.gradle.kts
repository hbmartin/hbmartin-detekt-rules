import org.gradle.api.tasks.testing.logging.TestExceptionFormat
import org.jetbrains.kotlin.gradle.dsl.JvmTarget
import org.jetbrains.kotlin.gradle.dsl.KotlinVersion
import org.jetbrains.kotlin.gradle.plugin.getKotlinPluginVersion
import java.util.Properties

plugins {
    alias(libs.plugins.kotlin.jvm)
    alias(libs.plugins.detekt)
    jacoco
    alias(libs.plugins.versions)
    alias(libs.plugins.maven.publish)
    alias(libs.plugins.dokka)
}

group = "me.haroldmartin.detektrules"
version = "2.0.0-SNAPSHOT"

dependencies {
    compileOnly(libs.detekt.api)

    testImplementation(libs.detekt.api)
    testImplementation(libs.detekt.test)
    testImplementation(libs.detekt.test.junit)
    testImplementation(libs.kotest.assertions.core)
    testImplementation(libs.junit.jupiter)
    testRuntimeOnly(libs.junit.platform.launcher)
    testImplementation(libs.kotlinx.collections.immutable)
    testImplementation(libs.kotlinx.coroutines.core)
    testImplementation(libs.kotlinx.datetime)
    testImplementation(libs.snakeyaml.engine)
    testImplementation(kotlin("reflect"))

    detektPlugins(libs.detekt.rules.ktlint.wrapper)
    detektPlugins(libs.detekt.rules.ruleauthors)
    detektPlugins(project(":"))
}

kotlin {
    jvmToolchain(21)
    compilerOptions {
        // Build with JDK 21 but emit Java 17 bytecode so consumers running Gradle/detekt on JDK 17 can load the rules.
        jvmTarget.set(JvmTarget.JVM_17)
        // The rules run on detekt's own stdlib, so never link against anything newer than the Kotlin it ships.
        apiVersion.set(KotlinVersion.KOTLIN_2_5)
        languageVersion.set(KotlinVersion.KOTLIN_2_5)
    }
}

tasks.withType<JavaCompile>().configureEach {
    options.release.set(17)
}

testing {
    suites {
        // End-to-end check that a real detekt Gradle run loads the built jar (META-INF/services), applies the
        // shipped config/config.yml, and runs typed rules. See src/functionalTest. Written in Java for historical
        // reasons: under detekt 1.23, the Gradle API on its classpath carried Kotlin metadata newer than the
        // build's pinned Kotlin could read.
        register<JvmTestSuite>("functionalTest") {
            useJUnitJupiter(libs.versions.junit)
            dependencies {
                implementation(gradleTestKit())
                runtimeOnly(libs.junit.platform.launcher)
            }
            targets.all {
                testTask.configure {
                    val pluginJar = tasks.jar.flatMap { it.archiveFile }
                    inputs.file(pluginJar)
                    systemProperty("pluginJar", pluginJar.get().asFile.absolutePath)
                    systemProperty("detektVersion", libs.versions.detekt.get())
                    systemProperty("kotlinVersion", getKotlinPluginVersion())
                    systemProperty(
                        "functionalTestProjects",
                        layout.buildDirectory.dir("functional-test-projects").get().asFile.absolutePath,
                    )
                    shouldRunAfter(tasks.test)
                }
            }
        }

        // Lints pinned open-source libraries and apps with the built jar and compares the findings with the recorded
        // ones, so that a change shows what it does to real code. See src/realCodeTest. Slow, so not part of `check`.
        register<JvmTestSuite>("realCodeTest") {
            useJUnitJupiter(libs.versions.junit)
            dependencies {
                runtimeOnly(libs.junit.platform.launcher)
            }
            targets.all {
                testTask.configure {
                    val resources = layout.projectDirectory.dir("src/realCodeTest/resources")
                    val libraries = Properties()
                        .apply { resources.file("libraries.properties").asFile.inputStream().use(::load) }
                        .map { (name, coordinates) -> "$name" to "$coordinates".split(' ') }
                        .toMap()
                    val config = layout.projectDirectory.file("src/main/resources/config/config.yml")
                    val pluginJar = tasks.jar.flatMap { it.archiveFile }
                    val detektCli = configurations.detachedConfiguration(
                        project.dependencies.create("dev.detekt:detekt-cli:${libs.versions.detekt.get()}:all@jar"),
                    )
                    val sources = libraries.mapValues { (_, coordinates) ->
                        val sourcesJar = project.dependencies.create("${coordinates.first()}:sources@jar")
                        configurations.detachedConfiguration(sourcesJar)
                    }
                    val classpaths = libraries.mapValues { (_, coordinates) ->
                        val dependencies = coordinates.map(project.dependencies::create).toTypedArray()
                        configurations.detachedConfiguration(*dependencies).apply {
                            attributes.attribute(Usage.USAGE_ATTRIBUTE, objects.named(Usage.JAVA_RUNTIME))
                        }
                    }
                    inputs.files(config, pluginJar, detektCli, sources.values, classpaths.values)
                    systemProperty("realCode.config", config.asFile.path)
                    systemProperty("realCode.findings", resources.dir("findings").asFile.path)
                    systemProperty("realCode.update", project.hasProperty("update-real-code-findings"))
                    // Providers keep the downloads out of the configuration phase.
                    jvmArgumentProviders.add(
                        CommandLineArgumentProvider {
                            listOf(
                                "-DrealCode.pluginJar=${pluginJar.get().asFile}",
                                "-DrealCode.detektCli=${detektCli.singleFile}",
                            ) + sources.map { (name, jar) -> "-DrealCode.sources.$name=${jar.singleFile}" } +
                                classpaths.map { (name, jars) -> "-DrealCode.classpath.$name=${jars.asPath}" }
                        },
                    )
                    // Print full assertion messages so CI logs list added/missing findings on mismatch.
                    testLogging {
                        exceptionFormat = TestExceptionFormat.FULL
                    }
                    systemProperty("junit.jupiter.execution.parallel.enabled", true)
                    systemProperty("junit.jupiter.execution.parallel.mode.default", "concurrent")
                    systemProperty("junit.jupiter.execution.parallel.config.strategy", "fixed")
                    // Cap concurrent 2 GB detekt JVMs if more libraries are added.
                    systemProperty(
                        "junit.jupiter.execution.parallel.config.fixed.parallelism",
                        libraries.size.coerceIn(1, 3),
                    )
                    shouldRunAfter(tasks.test)
                }
            }
        }
    }
}

tasks.check {
    dependsOn(testing.suites.named("functionalTest"))
}

tasks.withType<Test>().configureEach {
    useJUnitPlatform()
    systemProperty("junit.jupiter.testinstance.lifecycle.default", "per_class")
    systemProperty("junit.jupiter.extensions.autodetection.enabled", true)
    systemProperty("compile-test-snippets", project.hasProperty("compile-test-snippets"))
}

tasks.named<Test>("test") {
    // Detekt's snippet compiler reads JAVA_HOME when it resolves JDK types.
    environment("JAVA_HOME", javaLauncher.get().metadata.installationPath.asFile.absolutePath)
    // One JVM analyzes every test snippet. Gradle's 512 MB default ran out before the suite ended under detekt 1.23.
    maxHeapSize = "2g"
    // Compiling deeply nested snippets can overflow the 1 MB default stack on Linux x64. Use macOS arm64's 2 MB everywhere.
    jvmArgs("-Xss2m")
}

jacoco {
    toolVersion = libs.versions.jacoco.get()
}

tasks.jacocoTestReport {
    dependsOn(tasks.test) // tests are required to run before generating the report
    reports {
        xml.required.set(true)
        csv.required.set(false)
        html.required.set(false)
    }
}

mavenPublishing {
    publishToMavenCentral()
    signAllPublications()
    coordinates("me.haroldmartin", "hbmartin-detekt-rules", version as String)

    pom {
        name.set("Hbmartin's Detekt Rules")
        description.set("A somewhat opinionated ruleset for Detekt, primarily intended to avoid crashes and bugs related to mutability.")
        inceptionYear.set("2023")
        url.set("https://github.com/hbmartin/hbmartin-detekt-rules")
        licenses {
            license {
                name.set("The Apache License, Version 2.0")
                url.set("http://www.apache.org/licenses/LICENSE-2.0.txt")
                distribution.set("http://www.apache.org/licenses/LICENSE-2.0.txt")
            }
        }
        developers {
            developer {
                id.set("hmartin")
                name.set("Harold Martin")
                url.set("https://github.com/hbmartin/")
            }
        }
        scm {
            url.set("https://github.com/hbmartin/hbmartin-detekt-rules/")
            connection.set("scm:git:git://github.com/hbmartin/hbmartin-detekt-rules.git")
            developerConnection.set("scm:git:ssh://git@github.com/hbmartin/hbmartin-detekt-rules.git")
        }
    }
}


detekt {
    allRules = true
}

dokka {
    dokkaPublications.html {
        moduleName.set("Hbmartin's Detekt Rules")
        moduleVersion.set(project.version.toString())
    }
    dokkaSourceSets.main {
        sourceLink {
            localDirectory.set(file("src/main/kotlin"))
            remoteUrl("https://github.com/hbmartin/hbmartin-detekt-rules/tree/main/src/main/kotlin")
            remoteLineSuffix.set("#L")
        }
    }
}

tasks.withType<com.github.benmanes.gradle.versions.updates.DependencyUpdatesTask> {
    checkForGradleUpdate = true
    rejectVersionIf {
        listOf("-rc", "-beta", "-m1", "-m2", "-m3").any { word ->
            candidate.version.contains(word, ignoreCase = true)
        }
    }
}

tasks.register("printVersion") {
    doLast {
        print(version)
    }
}
