package me.haroldmartin.detektrules

import org.jetbrains.kotlin.analysis.api.KaSession
import org.jetbrains.kotlin.analysis.api.symbols.KaCallableSymbol
import org.jetbrains.kotlin.analysis.api.symbols.KaClassSymbol
import org.jetbrains.kotlin.analysis.api.symbols.KaValueParameterSymbol
import org.jetbrains.kotlin.psi.KtCallExpression
import org.jetbrains.kotlin.psi.KtCallableDeclaration
import org.jetbrains.kotlin.psi.KtClassBody
import org.jetbrains.kotlin.psi.KtExpression
import org.jetbrains.kotlin.psi.KtNameReferenceExpression
import org.jetbrains.kotlin.psi.KtObjectDeclaration
import org.jetbrains.kotlin.psi.KtObjectLiteralExpression
import org.jetbrains.kotlin.psi.KtProperty
import org.jetbrains.kotlin.psi.KtQualifiedExpression
import org.jetbrains.kotlin.psi.KtThisExpression
import org.jetbrains.kotlin.psi.psiUtil.collectDescendantsOfType
import java.util.IdentityHashMap

// An override in a local class or an object literal can be reached through its supertype, although nothing can name
// the class. It adds a result there when it returns a mutable collection that no exposed declaration it overrides
// already returns. An inherited mutable result is checked where the supertype declares it.
internal class ExposedOverrideResults(private val types: CollectionTypes) {
    @Suppress("AvoidMutableCollections")
    private val known = IdentityHashMap<KtCallableDeclaration, Boolean>()

    fun adds(member: KtCallableDeclaration): Boolean =
        known.getOrPut(member) { with(types.session) { addsResult(member) } }

    // A flexible Java type such as `(Mutable)List<String!>!` is not a mutable result yet, so that an override which
    // writes `MutableList<String>` adds one.
    private fun KaSession.addsResult(member: KtCallableDeclaration): Boolean {
        val symbol = memberSymbol(member)?.takeIf { types.isMutableCollection(it.returnType) }
        val owner = symbol?.containingDeclaration as? KaClassSymbol
        val inherited = symbol?.allOverriddenSymbols.orEmpty()
            .map { it.fakeOverrideOriginal }
            .filter { isExposedFromDeclaringType(it) }
            .map { inheritedReturnType(owner, it) }
            .toList()
        return inherited.isNotEmpty() && inherited.none(types::isMutableCollection) && !staysWithItsVariable(member)
    }

    // `override val records` in a primary constructor is a parameter that declares a property.
    private fun KaSession.memberSymbol(member: KtCallableDeclaration): KaCallableSymbol? {
        val symbol = member.symbol
        return (symbol as? KaValueParameterSymbol)?.primaryConstructorProperty ?: symbol as? KaCallableSymbol
    }

    // A local variable without a declared type has the object literal's own type. Code can see the object through
    // its supertype only where the variable or the object's `this` is passed on as a value.
    private fun KaSession.staysWithItsVariable(member: KtCallableDeclaration): Boolean {
        val owner = ((member.parent as? KtClassBody)?.parent as? KtObjectDeclaration)?.takeIf { it.isObjectLiteral() }
        val literal = owner?.parent as? KtObjectLiteralExpression
        val variable = (literal?.parent as? KtProperty)?.takeIf {
            it.isLocal && it.typeReference == null && it.initializer == literal
        }
        val uses = variable?.parent?.collectDescendantsOfType<KtNameReferenceExpression> {
            it.getReferencedName() == variable.name && namedVariable(it)?.psi == variable
        }
        return owner != null && uses != null && uses.all { readsMember(it) } && !handsItselfOn(owner)
    }

    // An extension function takes the object as a value, as `publish()` does for `fun Holder.publish()`.
    private fun KaSession.handsItselfOn(owner: KtObjectDeclaration): Boolean {
        val isPassedOn = owner.collectDescendantsOfType<KtThisExpression>().any {
            thisReceiverOwner(it)?.psi == owner && !readsMember(it)
        }
        return isPassedOn || owner.collectDescendantsOfType<KtCallExpression>().any {
            resolvedFunction(it)?.isExtension == true && implicitReceiverOf(it)?.psi == owner
        }
    }

    // `acc.contents()` and `acc.records` reach a member of the object. Anything else can pass the object on.
    private fun KaSession.readsMember(value: KtExpression): Boolean {
        val qualified = (value.parent as? KtQualifiedExpression)?.takeIf { it.receiverExpression == value }
        val member = qualified?.selectorExpression?.let { resolvedCallableOf(it) }
        return member != null && !member.isExtension
    }
}
