package me.haroldmartin.detektrules

import dev.detekt.test.utils.KotlinEnvironmentContainer
import io.kotest.assertions.withClue
import io.kotest.matchers.shouldBe
import java.io.ByteArrayOutputStream
import java.io.File
import java.nio.file.Files
import java.nio.file.Path
import java.util.jar.JarEntry
import java.util.jar.JarOutputStream
import javax.tools.ToolProvider

// Compiles `fixture.<className>` against the environment's classpath and `extraClasspath`, and returns a jar with its classes. Java permits
// recursive star bounds that Kotlin rejects.
internal fun compileJavaFixture(
    env: KotlinEnvironmentContainer,
    directory: Path,
    className: String,
    source: String,
    extraClasspath: List<Path> = emptyList(),
): Path {
    val javaFile = directory.resolve("fixture/$className.java")
    Files.createDirectories(javaFile.parent)
    Files.writeString(javaFile, source)
    val classesDir = Files.createDirectories(directory.resolve("classes-$className"))
    val classpath = (env.jvmClasspathRoots + extraClasspath).joinToString(File.pathSeparator)
    val compiler = checkNotNull(ToolProvider.getSystemJavaCompiler())
    val stderr = ByteArrayOutputStream()
    val args = buildList {
        if (classpath.isNotEmpty()) {
            add("-cp")
            add(classpath)
        }
        add("-d")
        add(classesDir.toString())
        add(javaFile.toString())
    }
    val exitCode = compiler.run(null, null, stderr, *args.toTypedArray())
    withClue(stderr.toString(Charsets.UTF_8)) { exitCode shouldBe 0 }
    val jarPath = directory.resolve("$className.jar")
    JarOutputStream(Files.newOutputStream(jarPath)).use { jar ->
        Files.walk(classesDir).use { stream ->
            stream.filter { Files.isRegularFile(it) }.forEach { classFile ->
                val entryName = classesDir.relativize(classFile).toString().replace('\\', '/')
                jar.putNextEntry(JarEntry(entryName))
                Files.copy(classFile, jar)
                jar.closeEntry()
            }
        }
    }
    return jarPath
}
