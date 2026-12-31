package me.haroldmartin.detektrules

import org.jetbrains.kotlin.analysis.api.KaExperimentalApi
import org.jetbrains.kotlin.analysis.api.KaSession
import org.jetbrains.kotlin.analysis.api.projectStructure.KaSourceModule
import org.jetbrains.kotlin.analysis.api.symbols.KaClassLikeSymbol
import org.jetbrains.kotlin.analysis.api.symbols.KaClassSymbol
import org.jetbrains.kotlin.analysis.api.symbols.KaTypeAliasSymbol
import org.jetbrains.kotlin.analysis.api.types.KaClassType
import org.jetbrains.kotlin.analysis.api.types.KaType
import org.jetbrains.kotlin.lexer.KtTokens
import org.jetbrains.kotlin.psi.KtCallableDeclaration
import org.jetbrains.kotlin.psi.KtClassLikeDeclaration
import org.jetbrains.kotlin.psi.KtClassOrObject
import org.jetbrains.kotlin.psi.KtDeclarationContainer
import org.jetbrains.kotlin.psi.KtFile
import org.jetbrains.kotlin.psi.KtModifierListOwner
import org.jetbrains.kotlin.psi.KtNamedDeclaration
import org.jetbrains.kotlin.psi.KtNamedFunction
import org.jetbrains.kotlin.psi.psiUtil.parents
import org.jetbrains.kotlin.psi.psiUtil.parentsWithSelf

// The first `actual` class or typealias that the type leads to.
internal fun KaSession.actualBehind(type: KaType): KaClassLikeSymbol? =
    (aliasTypes(type).map { it.symbol } + listOfNotNull(type.unwrap().expandedSymbol)).firstOrNull { it.isActual }

// The typealiases that the type is written with, with their type arguments. They are followed one at a time: with
// `actual typealias Handle = Deferred<String>` and `typealias Same = Handle`, the type `Same` names neither `Handle`
// nor any other `actual` declaration once it is expanded in full.
internal fun aliasTypes(type: KaType): Sequence<KaClassType> =
    generateSequence(type.aliasType) { (it.symbol as? KaTypeAliasSymbol)?.run { expandedType.aliasType } }
        .take(MAX_ALIAS_STEPS)

// A type that was expanded keeps its typealias as its abbreviation, and one inside the expansion of another alias is
// not expanded itself.
private val KaType.aliasType: KaClassType?
    get() = (abbreviation ?: this as? KaClassType)?.takeIf { it.symbol is KaTypeAliasSymbol }

// The `actual` classes and typealiases that an `expect` class stands for, none for any other class. detekt puts all
// source sets in one module, where a name means whichever declaration comes first in the order of the file paths. With
// `commonMain` before `jvmMain` that is the `expect` class, in the platform's files too.
internal fun KaSession.actualsOf(symbol: KaClassLikeSymbol): Sequence<KaClassLikeSymbol> =
    (symbol.takeIf { it.isExpect }?.psi as? KtClassOrObject)
        ?.let { expect -> actualsFor(expect).map { it.symbol }.filterIsInstance<KaClassLikeSymbol>() }
        .orEmpty()

// The `expect` classes that an `actual` class or typealias belongs to, none for any other one.
internal fun KaSession.expectsOf(symbol: KaClassLikeSymbol): Sequence<KaClassLikeSymbol> =
    (symbol.takeIf { it.isActual }?.psi as? KtNamedDeclaration)
        ?.let { actual -> expectsFor(actual).map { it.symbol }.filterIsInstance<KaClassLikeSymbol>() }
        .orEmpty()

// What a class extends or a typealias stands for, as it is written there. The class's own type would not do: its name
// can lead to the `expect` class instead of the `actual` one, or the other way round.
internal val KaClassLikeSymbol.writtenTypes: List<KaType>
    get() = when (this) {
        is KaClassSymbol -> superTypes
        is KaTypeAliasSymbol -> listOf(expandedType)
    }

// The `expect` declarations in the analyzed sources that this `actual` one can belong to.
internal fun KaSession.expectsFor(actual: KtNamedDeclaration): Sequence<KtNamedDeclaration> =
    counterpartsOf(actual) { it.isExpected }

// The `actual` declarations in the analyzed sources that can belong to this `expect` one.
internal fun KaSession.actualsFor(expect: KtNamedDeclaration): Sequence<KtNamedDeclaration> =
    counterpartsOf(expect) { it.hasModifier(KtTokens.ACTUAL_KEYWORD) }

// `getExpectsForActual` needs a module for each source set, while detekt puts all of them in one, where it finds
// nothing. So the two sides are looked up by what an `actual` declaration has to repeat: the names that lead to it, its
// kind, whether it is an extension, and the names of its parameters. Overloads that differ only in types are told apart
// where both sides write those types alike. An `actual` declaration can also write what a typealias stands for.
@OptIn(KaExperimentalApi::class)
private fun KaSession.counterpartsOf(
    declaration: KtNamedDeclaration,
    isOtherSide: (KtNamedDeclaration) -> Boolean,
): Sequence<KtNamedDeclaration> {
    val packageName = declaration.containingKtFile.packageFqName
    val owners = declaration.parents.filterIsInstance<KtClassOrObject>()
    val names = (sequenceOf(declaration) + owners).map { it.name }.toList().asReversed()
    val candidates = (useSiteModule as? KaSourceModule)?.psiRoots.orEmpty().asSequence()
        .filterIsInstance<KtFile>()
        .filter { it.packageFqName == packageName }
        .flatMap { it.declarationsAt(names) }
        .filter { isOtherSide(it) && it.hasShapeOf(declaration) }
    return candidates.filter { it.writtenInputs == declaration.writtenInputs }.ifEmpty { candidates }
}

private fun KtDeclarationContainer.declarationsAt(names: List<String?>): List<KtNamedDeclaration> {
    val constructed = (this as? KtClassOrObject)?.primaryConstructorParameters.orEmpty().filter { it.hasValOrVar() }
    val named = (declarations.filterIsInstance<KtNamedDeclaration>() + constructed)
        .filter { it.name == names.firstOrNull() }
    val rest = names.drop(1)
    return if (rest.isEmpty()) named else named.filterIsInstance<KtClassOrObject>().flatMap { it.declarationsAt(rest) }
}

// The members of an `expect` class are expected too, without a modifier of their own.
internal val KtNamedDeclaration.isExpected: Boolean
    get() = parentsWithSelf.filterIsInstance<KtModifierListOwner>().any { it.hasModifier(KtTokens.EXPECT_KEYWORD) }

private fun KtNamedDeclaration.hasShapeOf(other: KtNamedDeclaration): Boolean =
    isClassLike == other.isClassLike && isExtension == other.isExtension && parameterNames == other.parameterNames

private val KtNamedDeclaration.isClassLike: Boolean
    get() = this is KtClassLikeDeclaration

// Null for a property, which an `actual` class can also declare as a `val` in its constructor, and for a class.
private val KtNamedDeclaration.parameterNames: List<String?>?
    get() = (this as? KtNamedFunction)?.run { valueParameters.map { it.name } }

private val KtNamedDeclaration.isExtension: Boolean
    get() = (this as? KtCallableDeclaration)?.receiverTypeReference != null

// The types of the receiver and the parameters as they are written.
private val KtNamedDeclaration.writtenInputs: List<String?>
    get() = listOf((this as? KtCallableDeclaration)?.receiverTypeReference?.text) +
        (this as? KtNamedFunction)?.valueParameters.orEmpty().map { it.typeReference?.text }

private const val MAX_ALIAS_STEPS = 16
