package me.haroldmartin.detektrules

import org.jetbrains.kotlin.analysis.api.KaSession
import org.jetbrains.kotlin.analysis.api.symbols.KaCallableSymbol
import org.jetbrains.kotlin.analysis.api.symbols.KaClassSymbol
import org.jetbrains.kotlin.analysis.api.symbols.KaValueParameterSymbol
import org.jetbrains.kotlin.analysis.api.types.KaType
import org.jetbrains.kotlin.psi.KtArrayAccessExpression
import org.jetbrains.kotlin.psi.KtCallExpression
import org.jetbrains.kotlin.psi.KtCallableDeclaration
import org.jetbrains.kotlin.psi.KtClassBody
import org.jetbrains.kotlin.psi.KtDestructuringDeclarationEntry
import org.jetbrains.kotlin.psi.KtElement
import org.jetbrains.kotlin.psi.KtExpression
import org.jetbrains.kotlin.psi.KtForExpression
import org.jetbrains.kotlin.psi.KtNameReferenceExpression
import org.jetbrains.kotlin.psi.KtObjectDeclaration
import org.jetbrains.kotlin.psi.KtObjectLiteralExpression
import org.jetbrains.kotlin.psi.KtOperationExpression
import org.jetbrains.kotlin.psi.KtProperty
import org.jetbrains.kotlin.psi.KtQualifiedExpression
import org.jetbrains.kotlin.psi.KtSuperTypeCallEntry
import org.jetbrains.kotlin.psi.KtThisExpression
import org.jetbrains.kotlin.psi.KtWhenConditionInRange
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

    private fun KaSession.addsResult(member: KtCallableDeclaration): Boolean {
        val symbol = memberSymbol(member) ?: return false
        val owner = symbol.containingDeclaration as? KaClassSymbol
        val inherited = symbol.allOverriddenSymbols
            .map { it.fakeOverrideOriginal }
            .filter { isExposedFromDeclaringType(it) }
            .map { inheritedReturnType(owner, it) }
            .toList()
        return inherited.isNotEmpty() && addsMutablePosition(symbol.returnType, inherited) &&
            !staysWithItsVariable(member)
    }

    // Compare nested positions in the override's coordinates, including when its outer type is read-only.
    // A flexible Java List is not definitely mutable, so an explicit MutableList can add the root position.
    private fun addsMutablePosition(result: KaType, inherited: List<KaType>): Boolean {
        val mutable = types.uncoveredPositions(result)
        return mutable.isOverflow || mutable.positions.any { position ->
            inherited.none { types.exposesMutable(written = result, exposed = it, path = position) }
        }
    }

    // `override val records` in a primary constructor is a parameter that declares a property.
    private fun KaSession.memberSymbol(member: KtCallableDeclaration): KaCallableSymbol? {
        val symbol = member.symbol
        return (symbol as? KaValueParameterSymbol)?.primaryConstructorProperty ?: symbol as? KaCallableSymbol
    }

    // Only the inferred local binding and the literal's own members can establish confinement. A superclass
    // constructor or an inherited implementation can publish its receiver outside the literal's body.
    private fun KaSession.staysWithItsVariable(member: KtCallableDeclaration): Boolean {
        val owner = (member.parent as? KtClassBody)?.parent as? KtObjectDeclaration
        val literal = owner?.parent as? KtObjectLiteralExpression
        val variable = (literal?.parent as? KtProperty)?.takeIf {
            it.isLocal && it.typeReference == null && it.initializer == literal
        }
        val hasSuperclass = owner?.run { superTypeListEntries.any { it is KtSuperTypeCallEntry } } == true
        if (owner == null || variable == null || hasSuperclass) return false
        return usesOf(variable).all { readsOwnMember(it, owner) } && !handsItselfOn(owner)
    }

    // An inherited member or extension can publish its receiver.
    private fun KaSession.handsItselfOn(owner: KtObjectDeclaration): Boolean {
        val isPassedOn = owner.collectDescendantsOfType<KtThisExpression>().any {
            thisReceiverOwner(it)?.psi == owner && !readsOwnMember(it, owner)
        }
        return isPassedOn || passesItselfAsContext(owner) ||
            owner.collectDescendantsOfType<KtNameReferenceExpression>().any { name ->
                val access = (name.parent as? KtCallExpression)?.takeIf { it.calleeExpression == name } ?: name
                implicitReceiverOf(access)?.psi == owner && !isOwnMember(access, owner)
            }
    }

    // A context argument hands the object to the callee as a value, whatever the receiver of the call is: to a
    // declared function, property or operator, to a function that a variable holds, and to the object's own member.
    // The name of a held function is read before the function is invoked, and either step can take the context.
    private fun KaSession.passesItselfAsContext(owner: KtObjectDeclaration): Boolean =
        owner.collectDescendantsOfType<KtElement> { candidate ->
            candidate is KtCallExpression || candidate is KtNameReferenceExpression ||
                candidate is KtOperationExpression || candidate is KtArrayAccessExpression ||
                candidate is KtDestructuringDeclarationEntry || candidate is KtForExpression ||
                candidate is KtWhenConditionInRange
        }.any { access -> implicitContextOwnersOf(access).any { it.psi == owner } }

    private fun KaSession.readsOwnMember(value: KtExpression, owner: KtObjectDeclaration): Boolean {
        val qualified = (value.parent as? KtQualifiedExpression)?.takeIf { it.receiverExpression == value }
        return qualified?.selectorExpression?.let { isOwnMember(it, owner) } == true
    }

    // `acc.size()` calls the function that the property `size` holds, so the property is the member that is read.
    // A function with a receiver takes the object as a value, as `handOn()` does for `val handOn: Holder.() -> Unit`.
    private fun KaSession.isOwnMember(access: KtExpression, owner: KtObjectDeclaration): Boolean {
        val call = access as? KtCallExpression
        val invoked = (call?.calleeExpression as? KtNameReferenceExpression)?.let { namedVariable(it) }
        val hasReceiver = invoked != null && resolvedFunctionCall(call)?.extensionReceiver != null
        val member = (invoked ?: resolvedCallableOf(access))?.fakeOverrideOriginal
        return member != null && !member.isExtension && !hasReceiver && member.containingDeclaration?.psi == owner
    }
}
