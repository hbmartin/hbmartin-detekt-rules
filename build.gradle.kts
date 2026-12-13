import org.jetbrains.kotlin.gradle.plugin.getKotlinPluginVersion

plugins {
    kotlin("jvm") version "2.0.21"
    alias(libs.plugins.detekt)
    jacoco
    id("com.github.ben-manes.versions") version "0.54.0"
    id("com.vanniktech.maven.publish") version "0.35.0"
    id("org.jetbrains.dokka") version "2.2.0"
}

group = "me.haroldmartin.detektrules"
version = "1.1.0"

dependencies {
    compileOnly(libs.detekt.api)

    testImplementation(libs.detekt.test)
    testImplementation(libs.kotest.assertions.core)
    testImplementation(libs.junit.jupiter)
    testRuntimeOnly(libs.junit.platform.launcher)
    testImplementation(libs.kotlinx.collections.immutable)
    testImplementation(libs.kotlinx.coroutines.core)
    testImplementation(libs.snakeyaml.engine)

    detektPlugins(libs.detekt.formatting)
    detektPlugins(libs.detekt.ruleauthors)
    detektPlugins(project(":"))
}

kotlin {
    jvmToolchain(21)
    // Build with JDK 21 but emit Java 17 bytecode so consumers running Gradle/detekt on JDK 17 can load the rules.
    compilerOptions {
        jvmTarget.set(org.jetbrains.kotlin.gradle.dsl.JvmTarget.JVM_17)
    }
}

tasks.withType<JavaCompile>().configureEach {
    options.release.set(17)
}

testing {
    suites {
        // End-to-end check that a real detekt Gradle run loads the built jar (META-INF/services), applies the
        // shipped config/config.yml, and runs typed rules. See src/functionalTest. Written in Java because the
        // Gradle API on its classpath carries Kotlin metadata newer than this build's pinned Kotlin can read.
        register<JvmTestSuite>("functionalTest") {
            useJUnitJupiter(libs.versions.junit.asProvider())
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
    }
}

tasks.check {
    dependsOn(testing.suites.named("functionalTest"))
}

tasks.withType<Test>().configureEach {
    useJUnitPlatform()
    systemProperty("junit.jupiter.testinstance.lifecycle.default", "per_class")
    systemProperty("compile-test-snippets", project.hasProperty("compile-test-snippets"))
}

tasks.named<Test>("test") {
    // Detekt's snippet compiler reads JAVA_HOME when it resolves JDK types.
    environment("JAVA_HOME", javaLauncher.get().metadata.installationPath.asFile.absolutePath)
    // One JVM compiles every test snippet, and the script engine keeps what it compiled. Gradle's 512 MB default
    // runs out before the suite ends.
    maxHeapSize = "2g"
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
        listOf("-RC", "-Beta", "-M1", "-M2").any { word ->
            candidate.version.contains(word)
        }
    }
}

tasks.register("printVersion") {
    doLast {
        print(version)
    }
}
