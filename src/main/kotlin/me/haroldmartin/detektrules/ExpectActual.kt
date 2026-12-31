package me.haroldmartin.detektrules

import org.jetbrains.kotlin.analysis.api.KaExperimentalApi
import org.jetbrains.kotlin.analysis.api.KaSession
import org.jetbrains.kotlin.analysis.api.projectStructure.KaSourceModule
import org.jetbrains.kotlin.analysis.api.symbols.KaTypeAliasSymbol
import org.jetbrains.kotlin.analysis.api.types.KaClassType
import org.jetbrains.kotlin.analysis.api.types.KaType
import org.jetbrains.kotlin.lexer.KtTokens
import org.jetbrains.kotlin.psi.KtCallableDeclaration
import org.jetbrains.kotlin.psi.KtClassOrObject
import org.jetbrains.kotlin.psi.KtDeclarationContainer
import org.jetbrains.kotlin.psi.KtFile
import org.jetbrains.kotlin.psi.KtModifierListOwner
import org.jetbrains.kotlin.psi.KtNamedDeclaration
import org.jetbrains.kotlin.psi.KtNamedFunction
import org.jetbrains.kotlin.psi.psiUtil.parents
import org.jetbrains.kotlin.psi.psiUtil.parentsWithSelf

// Whether the type is an `actual` class or typealias, or a typealias that leads to one. The aliases are followed one
// at a time: with `actual typealias Handle = Deferred<String>` and `typealias Same = Handle`, the type `Same` names
// neither `Handle` nor any other `actual` declaration once it is expanded in full.
internal fun KaSession.leadsToActual(type: KaType): Boolean {
    val aliases = generateSequence(type.aliasSymbol) { it.expandedType.aliasSymbol }.take(MAX_ALIAS_STEPS)
    return type.expandedSymbol?.isActual == true || aliases.any { it.isActual }
}

// The typealias that the type is written with. A type that was expanded keeps it as its abbreviation, and one inside
// the expansion of another alias is not expanded itself.
private val KaType.aliasSymbol: KaTypeAliasSymbol?
    get() = (abbreviation ?: this as? KaClassType)?.symbol as? KaTypeAliasSymbol

// The `expect` declarations in the analyzed sources that this `actual` one can belong to. `getExpectsForActual` needs
// a module for each source set, while detekt puts all of them in one, where it finds nothing. So they are looked up by
// what an `actual` declaration has to repeat: the names that lead to it, its kind, whether it is an extension, and the
// names of its parameters. Overloads that differ only in types are not told apart.
@OptIn(KaExperimentalApi::class)
internal fun KaSession.expectsFor(actual: KtNamedDeclaration): Sequence<KtNamedDeclaration> {
    val packageName = actual.containingKtFile.packageFqName
    val owners = actual.parents.filterIsInstance<KtClassOrObject>()
    val names = (sequenceOf(actual) + owners).map { it.name }.toList().asReversed()
    return (useSiteModule as? KaSourceModule)?.psiRoots.orEmpty().asSequence()
        .filterIsInstance<KtFile>()
        .filter { it.packageFqName == packageName }
        .flatMap { it.declarationsAt(names) }
        .filter { it.isExpected && it.hasShapeOf(actual) }
}

private fun KtDeclarationContainer.declarationsAt(names: List<String?>): List<KtNamedDeclaration> {
    val named = declarations.filterIsInstance<KtNamedDeclaration>().filter { it.name == names.firstOrNull() }
    val rest = names.drop(1)
    return if (rest.isEmpty()) named else named.filterIsInstance<KtClassOrObject>().flatMap { it.declarationsAt(rest) }
}

// The members of an `expect` class are expected too, without a modifier of their own.
private val KtNamedDeclaration.isExpected: Boolean
    get() = parentsWithSelf.filterIsInstance<KtModifierListOwner>().any { it.hasModifier(KtTokens.EXPECT_KEYWORD) }

private fun KtNamedDeclaration.hasShapeOf(other: KtNamedDeclaration): Boolean =
    isExtension == other.isExtension && parameterNames == other.parameterNames

// Null for a property, which an `actual` class can also declare as a `val` in its constructor.
private val KtNamedDeclaration.parameterNames: List<String?>?
    get() = (this as? KtNamedFunction)?.run { valueParameters.map { it.name } }

private val KtNamedDeclaration.isExtension: Boolean
    get() = (this as? KtCallableDeclaration)?.receiverTypeReference != null

private const val MAX_ALIAS_STEPS = 16
