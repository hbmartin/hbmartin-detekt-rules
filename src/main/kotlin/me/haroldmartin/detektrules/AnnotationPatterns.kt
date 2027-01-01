package me.haroldmartin.detektrules

import com.intellij.psi.PsiElement
import org.jetbrains.kotlin.psi.KtAnnotated
import org.jetbrains.kotlin.psi.KtAnnotationEntry
import org.jetbrains.kotlin.psi.KtClassOrObject
import org.jetbrains.kotlin.psi.KtFile
import org.jetbrains.kotlin.psi.KtPsiUtil
import org.jetbrains.kotlin.psi.KtUserType
import org.jetbrains.kotlin.psi.psiUtil.parents
import org.jetbrains.kotlin.psi.psiUtil.parentsWithSelf

// Matches annotations the way detekt's `ignoreAnnotated` does without type resolution: each pattern is a glob over
// the short, nested or fully qualified name, and imports decide which qualified names a written name can stand for.
// A rule needs this when it has to decide before detekt filters its findings.
internal class AnnotationPatterns(patterns: List<String>) {
    private val patterns = patterns.map { it.toQualifiedNameRegex() }

    // What each pattern asks of the annotation's own name, whatever declares it.
    private val lastNames = patterns.map { it.substringAfterLast('.').toQualifiedNameRegex() }

    // Detekt looks at the reported element and at every annotated element around it, the file included.
    fun covers(element: PsiElement): Boolean =
        patterns.isNotEmpty() && element.parentsWithSelf.filterIsInstance<KtAnnotated>().any(::matches)

    fun matches(annotated: KtAnnotated): Boolean = annotated.annotationEntries.any { entry ->
        entry.possibleNames().any { name -> patterns.any { it.matches(name) } }
    }

    // For a rule that must hold back wherever detekt could exclude. Also true where only type resolution could tell
    // what an annotation is: inside a class with supertypes, a bare name can be an annotation that one of them
    // declares, and nothing in the file gives its qualified name.
    fun mayCover(element: PsiElement): Boolean = covers(element) ||
        element.parentsWithSelf.filterIsInstance<KtAnnotated>().flatMap { it.annotationEntries }.any(::mayBeInherited)

    private fun mayBeInherited(entry: KtAnnotationEntry): Boolean {
        val name = entry.shortName?.asString()
        val owners = entry.parents.filterIsInstance<KtClassOrObject>()
        val hasSupertypes = owners.any { it.superTypeListEntries.isNotEmpty() }
        return name != null && hasSupertypes && lastNames.any { it.matches(name) }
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
