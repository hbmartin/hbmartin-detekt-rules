package me.haroldmartin.detektrules

import org.jetbrains.kotlin.psi.KtAnnotated
import org.jetbrains.kotlin.psi.KtAnnotationEntry
import org.jetbrains.kotlin.psi.KtClassOrObject
import org.jetbrains.kotlin.psi.KtFile
import org.jetbrains.kotlin.psi.KtPsiUtil
import org.jetbrains.kotlin.psi.KtUserType
import org.jetbrains.kotlin.psi.psiUtil.parents

// Match a written annotation without type resolution. Each pattern is a glob over short, nested and qualified names.
internal class AnnotationPatterns(patterns: List<String>) {
    private val patterns = patterns.map { it.toQualifiedNameRegex() }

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
    val written = writtenName()
    val file = containingFile as? KtFile
    if (written == null || file == null) return emptyList()
    val head = written.substringBefore('.')
    val imported = file.importDirectives.filterNot { it.isAllUnder }.firstNotNullOfOrNull { directive ->
        val name = directive.importedFqName?.asString()
        val visibleAs = directive.aliasName?.let(KtPsiUtil::unquoteIdentifier) ?: name?.substringAfterLast('.')
        name.takeIf { visibleAs == head }
    }
    // An import says exactly which annotation this is. Otherwise keep every name it could have, so that a rule
    // never acts on an annotation detekt would accept.
    val qualified = imported?.let { listOf(it + written.removePrefix(head)) } ?: guessedNames(file, written)
    return qualified.flatMap { it.withNestedNames() }
}

// The name as the PSI has it, so without backticks and type arguments.
private fun KtAnnotationEntry.writtenName(): String? =
    generateSequence(typeReference?.typeElement as? KtUserType) { it.qualifier }
        .mapNotNull { it.referencedName }
        .toList()
        .asReversed()
        .joinToString(".")
        .ifEmpty { null }

// A class around the annotation can declare it, as can the file's package and whatever a star import brings in.
private fun KtAnnotationEntry.guessedNames(file: KtFile, written: String): List<String> {
    val classes = parents.filterIsInstance<KtClassOrObject>().mapNotNull { it.fqName?.asString() }
    val starImports = file.importDirectives.filter { it.isAllUnder }.mapNotNull { it.importedFqName?.asString() }
    val packages = listOf(file.packageFqName.asString()).filter { it.isNotEmpty() } + starImports + DEFAULT_IMPORTS
    return listOf(written) + (classes + packages).map { "$it.$written" }
}

// `dagger.Component.Factory` is also `Component.Factory` and `Factory`. Package names start in lower case. The last
// name is the annotation itself, whatever its case.
private fun String.withNestedNames(): List<String> {
    val names = split('.')
    val classes = names.dropLast(1).dropWhile { it.firstOrNull()?.isLowerCase() == true } + names.takeLast(1)
    return classes.indices.map { classes.drop(it).joinToString(".") } + this
}

private val DEFAULT_IMPORTS = listOf("kotlin", "kotlin.annotation", "kotlin.jvm", "java.lang")
