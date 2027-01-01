package me.haroldmartin.detektrules

import org.jetbrains.kotlin.psi.KtFile
import java.nio.file.Path
import kotlin.io.path.exists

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
    // An earlier language root could contain a package whose directories resemble a test root. A project marker
    // between the two roots identifies a nested checkout, even for an earlier custom source set such as `staging`.
    val earlierProductionRoots = roots.filter { it.index < nearest.index && !it.isTest && it.hasLanguage }
    return isOutsidePackage || earlierProductionRoots.all { earlier ->
        hasProjectBoundary(path = path, outerRootEnd = earlier.index + 3, moduleEnd = nearest.index)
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

private fun hasProjectBoundary(path: List<String>, outerRootEnd: Int, moduleEnd: Int): Boolean {
    val count = moduleEnd - outerRootEnd
    if (count <= 0) return false
    val module = Path.of(path.take(moduleEnd).joinToString("/"))
    return module.isAbsolute && generateSequence(module) { it.parent }.take(count).any { directory ->
        PROJECT_MARKERS.any { directory.resolve(it).exists() }
    }
}

private val PRODUCTION_SOURCE_SET = Regex("""main|\w+Main|debug|release""")
private val LANGUAGE_DIRECTORIES = setOf("kotlin", "java")
private val PROJECT_MARKERS =
    setOf("build.gradle.kts", "build.gradle", "settings.gradle.kts", "settings.gradle", "pom.xml", ".git")
