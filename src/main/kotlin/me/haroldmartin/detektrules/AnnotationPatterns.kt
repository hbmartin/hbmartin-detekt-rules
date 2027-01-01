package me.haroldmartin.detektrules

import com.intellij.psi.PsiElement
import org.jetbrains.kotlin.psi.KtAnnotated
import org.jetbrains.kotlin.psi.KtAnnotationEntry
import org.jetbrains.kotlin.psi.KtFile
import org.jetbrains.kotlin.psi.psiUtil.parentsWithSelf

// Matches annotations the way detekt's `ignoreAnnotated` does without type resolution: each pattern is a glob over
// the short, nested or fully qualified name, and imports decide which qualified names a written name can stand for.
// A rule needs this when it has to decide before detekt filters its findings.
internal class AnnotationPatterns(patterns: List<String>) {
    private val patterns = patterns.map { it.toQualifiedNameRegex() }

    // Detekt looks at the reported element and at every annotated element around it, the file included.
    fun covers(element: PsiElement): Boolean =
        patterns.isNotEmpty() && element.parentsWithSelf.filterIsInstance<KtAnnotated>().any(::matches)

    fun matches(annotated: KtAnnotated): Boolean = annotated.annotationEntries.any { entry ->
        entry.possibleNames().any { name -> patterns.any { it.matches(name) } }
    }
}

// The same conversion as detekt's `fullyQualifiedNameGlobToRegex`: `*` and `?` stay within one name segment, and
// `**` spans packages.
private fun String.toQualifiedNameRegex(): Regex = replace(oldValue = ".", newValue = """\.""")
    .replace(oldValue = "**", newValue = "//")
    .replace(oldValue = "*", newValue = "[^.]*")
    .replace(oldValue = "?", newValue = "[^.]")
    .replace(oldValue = "//", newValue = """.*(?=\.)""")
    .toRegex()

private fun KtAnnotationEntry.possibleNames(): List<String> {
    val written = typeReference?.text
    val file = containingFile as? KtFile
    if (written == null || file == null) return emptyList()
    val head = written.substringBefore('.')
    val imported = file.importDirectives.filterNot { it.isAllUnder }.firstNotNullOfOrNull { directive ->
        val name = directive.importedFqName?.asString()
        val visibleAs = directive.aliasName ?: name?.substringAfterLast('.')
        name.takeIf { visibleAs == head }
    }
    // An import says exactly which annotation this is. Otherwise keep every name it could have, so that a rule
    // never acts on an annotation detekt would accept.
    val qualified = imported?.let { listOf(it + written.removePrefix(head)) } ?: file.guessedNames(written)
    return qualified.flatMap { it.withNestedNames() }
}

private fun KtFile.guessedNames(written: String): List<String> {
    val starImports = importDirectives.filter { it.isAllUnder }.mapNotNull { it.importedFqName?.asString() }
    val packages = listOf(packageFqName.asString()).filter { it.isNotEmpty() } + starImports + DEFAULT_IMPORTS
    return listOf(written) + packages.map { "$it.$written" }
}

// `dagger.Component.Factory` is also `Component.Factory` and `Factory`. Package names start in lower case.
private fun String.withNestedNames(): List<String> {
    val segments = split('.').dropWhile { it.firstOrNull()?.isLowerCase() == true }
    return segments.indices.map { segments.drop(it).joinToString(".") } + this
}

private val DEFAULT_IMPORTS = listOf("kotlin", "kotlin.annotation", "kotlin.jvm", "java.lang")
