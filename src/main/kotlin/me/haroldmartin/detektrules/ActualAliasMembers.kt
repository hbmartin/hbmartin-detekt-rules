package me.haroldmartin.detektrules

import org.jetbrains.kotlin.analysis.api.KaExperimentalApi
import org.jetbrains.kotlin.analysis.api.KaSession
import org.jetbrains.kotlin.analysis.api.projectStructure.KaSourceModule
import org.jetbrains.kotlin.analysis.api.symbols.KaClassLikeSymbol
import org.jetbrains.kotlin.analysis.api.symbols.KaClassSymbol
import org.jetbrains.kotlin.analysis.api.symbols.KaTypeAliasSymbol
import org.jetbrains.kotlin.analysis.api.symbols.name
import org.jetbrains.kotlin.psi.KtCallableDeclaration
import org.jetbrains.kotlin.psi.KtNamedDeclaration
import org.jetbrains.kotlin.psi.psiUtil.containingClassOrObject

// The enclosing alias supplies actualization. Its backing class and the nested classifiers need no actual modifier.
private fun KaSession.aliasedOwners(owner: KaClassLikeSymbol): Sequence<KaClassSymbol> =
    actualsOf(owner).mapNotNull { actual ->
        when {
            actual is KaTypeAliasSymbol -> actual.expandedType.expandedSymbol
            actual is KaClassSymbol && !actual.isActual -> actual
            else -> null
        }
    }

internal fun KaSession.nestedActualsThroughAlias(symbol: KaClassLikeSymbol): Sequence<KaClassLikeSymbol> {
    val name = symbol.name
    val owner = symbol.containingDeclaration as? KaClassLikeSymbol
    if (name == null || owner == null) return emptySequence()
    return aliasedOwners(owner).flatMap {
        it.combinedDeclaredMemberScope.classifiers(listOf(name)).filterIsInstance<KaClassLikeSymbol>()
    }
}

// Leave a common member to its backing declaration only if Detekt can visit that source too.
@OptIn(KaExperimentalApi::class)
internal fun KaSession.aliasMembersFor(expect: KtNamedDeclaration): Sequence<KtNamedDeclaration> {
    val declaration = expect as? KtCallableDeclaration
    val owner = declaration?.containingClassOrObject?.let { it.symbol as? KaClassLikeSymbol }
    val name = declaration?.nameAsName
    if (owner == null || name == null) return emptySequence()
    val roots = (useSiteModule as? KaSourceModule)?.psiRoots.orEmpty()
    val inputs = inputTypes(expect)
    return aliasedOwners(owner).flatMap { backing ->
        backing.combinedDeclaredMemberScope.callables(listOf(name)).mapNotNull { it.psi as? KtNamedDeclaration }
    }.filter { member ->
        member.containingKtFile in roots && member.hasShapeOf(expect) &&
            inputsMatch(first = inputs, second = inputTypes(member))
    }
}
