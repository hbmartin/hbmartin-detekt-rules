package me.haroldmartin.detektrules

import dev.detekt.api.Config
import dev.detekt.api.Entity
import dev.detekt.api.Finding
import dev.detekt.api.Rule
import dev.detekt.api.valueOrNull
import org.jetbrains.kotlin.psi.KtAnnotationEntry
import org.jetbrains.kotlin.psi.KtCallExpression
import org.jetbrains.kotlin.psi.KtClassLiteralExpression
import org.jetbrains.kotlin.psi.KtClassOrObject
import org.jetbrains.kotlin.psi.KtFile
import org.jetbrains.kotlin.psi.KtNameReferenceExpression
import org.jetbrains.kotlin.psi.KtTreeVisitorVoid
import org.jetbrains.kotlin.psi.psiUtil.getQualifiedExpressionForSelector
import org.jetbrains.kotlin.psi.psiUtil.parents

/**
 * Reports calls to `runBlocking`, which blocks the current thread until its coroutine finishes and
 * can deadlock or freeze the UI when used on a main thread. Prefer exposing suspend functions and
 * launching coroutines from a structured `CoroutineScope`. This check matches by name and so also
 * flags `runBlocking` helpers from other packages, as well as unqualified calls through an import
 * alias of `kotlinx.coroutines.runBlocking`. In test source sets, only classes using AndroidJUnit4
 * or RobolectricTestRunner are checked by default. An explicit `excludes` list replaces that policy.
 * Use `excludes: []` to include all analyzed files.
 *
 * <noncompliant>
 * fun fetchThing(): Thing = runBlocking { api.getThing() }
 * </noncompliant>
 *
 * <compliant>
 * suspend fun fetchThing(): Thing = api.getThing()
 * </compliant>
 */
class NoRunBlocking(config: Config) :
    Rule(
        config,
        "runBlocking blocks the current thread and can deadlock or freeze the UI. " +
            "Prefer suspend functions and structured concurrency.",
    ) {
    override fun visit(root: KtFile) {
        val aliases = root.runBlockingAliases()
        val isTestSource = root.isTestSource()
        val isRunnerRequired = isTestSource && config.valueOrNull<List<String>>(Config.EXCLUDES_KEY) == null
        val imports = root.importDirectives.mapNotNull { directive ->
            val name = directive.importedFqName?.run { shortName().asString() }
            directive.aliasName?.let { it to name }
        }.toMap()
        root.accept(
            object : KtTreeVisitorVoid() {
                override fun visitCallExpression(expression: KtCallExpression) {
                    super.visitCallExpression(expression)
                    val callee = (expression.calleeExpression as? KtNameReferenceExpression)?.getReferencedName()
                        ?: return
                    val isAliasCall = callee in aliases && expression.getQualifiedExpressionForSelector() == null
                    if (callee != RUN_BLOCKING && !isAliasCall) return
                    if (!isRunnerRequired || expression.hasAndroidRunner(imports)) {
                        report(
                            Finding(
                                entity = Entity.from(expression),
                                message = if (isTestSource) TEST_MESSAGE else PRODUCTION_MESSAGE,
                            ),
                        )
                    }
                }
            },
        )
    }
}

private fun KtCallExpression.hasAndroidRunner(aliases: Map<String, String?>): Boolean =
    parents.filterIsInstance<KtClassOrObject>().any { owner ->
        owner.annotationEntries.any { it.isAndroidRunner(aliases) }
    }

private fun KtAnnotationEntry.isAndroidRunner(aliases: Map<String, String?>): Boolean {
    val annotation = shortName?.asString() ?: return false
    val literal = valueArguments.singleOrNull()?.getArgumentExpression() as? KtClassLiteralExpression
    val runner = literal?.receiverExpression?.text?.substringAfterLast('.')
    val name = aliases[annotation] ?: annotation
    val className = runner?.let { aliases[it] ?: it }
    return name == "RunWith" && className in ANDROID_RUNNERS
}

private val ANDROID_RUNNERS = setOf("AndroidJUnit4", "RobolectricTestRunner")

// Match source sets, not a production package named test. Include Kotlin multiplatform and
// Android variant tests (testDebug and androidTestDebug).
private val TEST_SOURCE_SET = Regex("""test|\w+Test|(?:androidTest|test)[A-Z]\w*""")

// An exact Kotlin package suffix is outside the source root even if it contains another src/<set>/kotlin.
private fun KtFile.isTestSource(): Boolean {
    val path = (virtualFile?.path ?: name).replace(oldChar = '\\', newChar = '/').split('/').dropLast(1)
    val packagePath = packageFqName.pathSegments().map { it.asString() }
    val hasPackageSuffix = packagePath.isNotEmpty() && path.takeLast(packagePath.size) == packagePath
    val directories = if (hasPackageSuffix) path.dropLast(packagePath.size) else path
    val sources = directories.indices.filter { index ->
        val sourceSet = directories.getOrNull(index + 1)
        val isKnown = sourceSet?.let { TEST_SOURCE_SET.matches(it) || PRODUCTION_SOURCE_SET.matches(it) } == true
        val isConventional = directories.getOrNull(index + 2) in LANGUAGE_DIRECTORIES
        directories[index] == "src" && sourceSet != null && (isKnown || isConventional)
    }.map { TEST_SOURCE_SET.matches(directories[it + 1]) }

    // Without a matching package, a second root may be part of either the checkout or the package.
    // Only exempt a file when the recognizable roots agree it is a test.
    return if (hasPackageSuffix) sources.lastOrNull() == true else sources.isNotEmpty() && sources.all { it }
}

private val PRODUCTION_SOURCE_SET = Regex("""main|\w+Main|debug|release""")
private val LANGUAGE_DIRECTORIES = setOf("kotlin", "java")

private const val TEST_MESSAGE =
    "runBlocking can deadlock a test that needs the blocked thread. Prefer runTest for coroutine tests."
private const val PRODUCTION_MESSAGE =
    "runBlocking blocks the calling thread and can deadlock. Use a suspend function and structured concurrency."

// `import kotlinx.coroutines.runBlocking as block` gives the function another name in this file. That name stands for
// it only where it has no receiver: `worker.block()` calls a member of `worker`.
private fun KtFile.runBlockingAliases(): Set<String> = importDirectives
    .filter { it.importedFqName?.asString() == RUN_BLOCKING_FQ_NAME }
    .mapNotNull { it.aliasName }
    .toSet()

private const val RUN_BLOCKING = "runBlocking"

private const val RUN_BLOCKING_FQ_NAME = "kotlinx.coroutines.runBlocking"
