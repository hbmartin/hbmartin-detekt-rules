package me.haroldmartin.detektrules

import org.jetbrains.kotlin.psi.KtFile
import java.nio.file.Path
import kotlin.io.path.exists
import kotlin.io.path.isRegularFile

// Match source sets, not a production package named test. Include Kotlin multiplatform and
// Android variant tests (testDebug and androidTestDebug).
private val TEST_SOURCE_SET = Regex("""test|\w+Test|(?:androidTest|test)[A-Z]\w*""")

// Ignore roots wholly inside a matching package. A root may cross the package boundary, as with `package test`
// directly in `src/test`.
internal fun KtFile.isRunBlockingTestSource(): Boolean {
    val path = (virtualFile?.path ?: name).replace(oldChar = '\\', newChar = '/').split('/').dropLast(1)
    val packagePath = packageFqName.pathSegments().map { it.asString() }
    val packageStart = (path.size - packagePath.size).takeIf {
        packagePath.isNotEmpty() && path.takeLast(packagePath.size) == packagePath
    }
    val roots = sourceRoots(path)
    val nearest = roots.lastOrNull { packageStart == null || it.index < packageStart }?.takeIf { it.isTest }
        ?: return false
    val isOutsidePackage = packageStart != null && nearest.index + 1 < packageStart
    // An earlier language root could contain a package whose directories resemble a test root. A project file from
    // its language directory down to the nearest root's module identifies a nested checkout, even for an earlier
    // custom source set such as `staging`. A project file in the language directory itself shows that the directory
    // is a checkout which is only named like one, as `~/src/work/kotlin` can be.
    val earlierProductionRoots = roots.filter { it.index < nearest.index && !it.isTest && it.hasLanguage }
    return isOutsidePackage || earlierProductionRoots.all { earlier ->
        hasProjectBoundary(path = path, languageDirectory = earlier.index + 2, moduleEnd = nearest.index)
    }
}

private data class SourceRoot(val index: Int, val isTest: Boolean, val hasLanguage: Boolean)

private fun sourceRoots(directories: List<String>): List<SourceRoot> =
    directories.withIndex().mapNotNull { (index, directory) ->
        val sourceSet = directories.getOrNull(index + 1)
        val isTest = sourceSet?.let(TEST_SOURCE_SET::matches) == true
        val isKnown = isTest || sourceSet?.let(PRODUCTION_SOURCE_SET::matches) == true
        val hasLanguage = directories.getOrNull(index + 2) in LANGUAGE_DIRECTORIES
        SourceRoot(index = index, isTest = isTest, hasLanguage = hasLanguage)
            .takeIf { directory == "src" && sourceSet != null && (isKnown || hasLanguage) }
    }

// Looks in every directory from the module of the nearest root up to the earlier root's language directory.
private fun hasProjectBoundary(path: List<String>, languageDirectory: Int, moduleEnd: Int): Boolean {
    val module = Path.of(path.take(moduleEnd).joinToString("/"))
    val count = (moduleEnd - languageDirectory).coerceAtLeast(0)
    return module.isAbsolute && generateSequence(module) { it.parent }.take(count).any { it.isProject() }
}

// `.git` is a directory, or a file in a worktree or a submodule. A build file is a file, so that a package or an
// output directory named `build` is not taken for Bazel's `BUILD` where file names ignore case.
private fun Path.isProject(): Boolean = resolve(".git").exists() || PROJECT_FILES.any { resolve(it).isRegularFile() }

private val PRODUCTION_SOURCE_SET = Regex("""main|\w+Main|debug|release""")
private val LANGUAGE_DIRECTORIES = setOf("kotlin", "java")

// Gradle, Maven, Bazel and Amper.
private val PROJECT_FILES = setOf(
    "build.gradle.kts", "build.gradle", "settings.gradle.kts", "settings.gradle", "pom.xml",
    "BUILD.bazel", "BUILD", "MODULE.bazel", "WORKSPACE.bazel", "WORKSPACE", "module.yaml",
)
