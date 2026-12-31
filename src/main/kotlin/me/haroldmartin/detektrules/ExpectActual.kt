package me.haroldmartin.detektrules

import org.jetbrains.kotlin.analysis.api.KaExperimentalApi
import org.jetbrains.kotlin.analysis.api.KaSession
import org.jetbrains.kotlin.analysis.api.projectStructure.KaSourceModule
import org.jetbrains.kotlin.analysis.api.renderer.types.impl.KaTypeRendererForSource
import org.jetbrains.kotlin.analysis.api.symbols.KaCallableSymbol
import org.jetbrains.kotlin.analysis.api.symbols.KaClassLikeSymbol
import org.jetbrains.kotlin.analysis.api.symbols.KaClassSymbol
import org.jetbrains.kotlin.analysis.api.symbols.KaFunctionSymbol
import org.jetbrains.kotlin.analysis.api.symbols.KaTypeAliasSymbol
import org.jetbrains.kotlin.analysis.api.symbols.name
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
import org.jetbrains.kotlin.types.Variance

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
        ?.let { expect ->
            val direct = actualsFor(expect).map { it.symbol }.filterIsInstance<KaClassLikeSymbol>()
            (direct + nestedActualsThroughAlias(symbol)).distinct()
        }
        .orEmpty()

// The enclosing alias supplies the actualization, so nested classifiers in its backing class need no modifier.
private fun KaSession.nestedActualsThroughAlias(symbol: KaClassLikeSymbol): Sequence<KaClassLikeSymbol> {
    val name = symbol.name
    val owner = symbol.containingDeclaration as? KaClassLikeSymbol
    if (name == null || owner == null) return emptySequence()
    return actualsOf(owner).mapNotNull { actual ->
        when {
            actual is KaTypeAliasSymbol -> actual.expandedType.expandedSymbol
            actual is KaClassSymbol && !actual.isActual -> actual
            else -> null
        }
    }.flatMap { it.combinedDeclaredMemberScope.classifiers(listOf(name)).filterIsInstance<KaClassLikeSymbol>() }
}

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
internal fun KaSession.expectsFor(
    actual: KtNamedDeclaration,
    allowShapeFallback: Boolean = true,
): Sequence<KtNamedDeclaration> = counterpartsOf(actual, allowShapeFallback) { it.isExpected }

// The `actual` declarations in the analyzed sources that can belong to this `expect` one.
internal fun KaSession.actualsFor(expect: KtNamedDeclaration): Sequence<KtNamedDeclaration> =
    counterpartsOf(expect) { it.hasModifier(KtTokens.ACTUAL_KEYWORD) }

// `getExpectsForActual` needs a module for each source set, while detekt puts all of them in one, where it finds
// nothing. So the two sides are looked up by what an `actual` declaration has to repeat: the names that lead to it, its
// kind, whether it is an extension, and the names of its parameters. Overloads that differ only in types are told apart
// by what those types resolve to. Where none agrees, as when only the `actual` declaration names the class that an
// `expect` one stands for, all of them count.
@OptIn(KaExperimentalApi::class)
private fun KaSession.counterpartsOf(
    declaration: KtNamedDeclaration,
    allowShapeFallback: Boolean = true,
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
    val inputs = inputTypes(declaration)
    val matching = candidates.filter { inputTypes(it) == inputs }
    return if (allowShapeFallback) matching.ifEmpty { candidates } else matching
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

// Keep context parameters separate from value parameters and the extension receiver. Compare rendered types because
// `T` in an `expect` declaration and in its `actual` one are different type parameters.
private data class CallableInputs(val context: List<String>, val receiver: String?, val parameters: List<String>)

@OptIn(KaExperimentalApi::class)
private fun KaSession.inputTypes(declaration: KtNamedDeclaration): CallableInputs {
    val render: (KaType) -> String = {
        it.fullyExpandedType.render(KaTypeRendererForSource.WITH_QUALIFIED_NAMES, Variance.INVARIANT)
    }
    val symbol = declaration.symbol as? KaCallableSymbol
    return CallableInputs(
        context = symbol?.contextParameters.orEmpty().map { render(it.returnType) },
        receiver = symbol?.receiverParameter?.run { render(returnType) },
        parameters = (symbol as? KaFunctionSymbol)?.valueParameters.orEmpty().map { render(it.returnType) },
    )
}

private const val MAX_ALIAS_STEPS = 16
