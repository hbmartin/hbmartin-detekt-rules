package me.haroldmartin.detektrules

import com.intellij.psi.PsiElement
import org.jetbrains.kotlin.psi.KtClass
import org.jetbrains.kotlin.psi.KtClassOrObject
import org.jetbrains.kotlin.psi.KtNamedDeclaration
import org.jetbrains.kotlin.psi.KtObjectDeclaration

// Whether an object inherits the member that an import names can depend on that same import, as it does for
// `import com.example.Settings.value as Base` next to `object Settings : Base()`. So a lookup assumes that the object
// inherits the member. This checks each assumption on its own, and repeats the lookup without the wrong ones.
internal class CheckedLookup {
    // A member that an import looks for on an object.
    data class ObjectMember(val owner: KtObjectDeclaration, val name: String) {
        val isCapitalized: Boolean
            get() = name.firstOrNull()?.isUpperCase() == true
    }

    // Whether an object inherits a member, as long as these other assumptions are right. `isDeclared` if a supertype in
    // this file has the member, and not only one in another file might.
    private data class Check(
        val isDeclared: Boolean,
        val isInherited: Boolean,
        val assumptions: Set<ObjectMember>,
        val superclassAssumptions: Set<ObjectMember>,
    )

    tailrec fun resolve(
        segments: List<String>,
        reference: PsiElement,
        wrongAssumptions: Set<ObjectMember> = emptySet(),
    ): KtNamedDeclaration? {
        val lookup = TypeLookup(wrongAssumptions)
        val found = lookup.resolve(segments, reference, EnclosingScope(reference))
        val newlyWrong = checkAll(lookup.assumptions, wrongAssumptions).newlyWrong(wrongAssumptions)
        return if (newlyWrong.isEmpty()) found else resolve(segments, reference, wrongAssumptions + newlyWrong)
    }

    // Checks these assumptions and the ones that their checks make in turn.
    private fun checkAll(
        assumptions: Set<ObjectMember>,
        wrongAssumptions: Set<ObjectMember>,
    ): Map<ObjectMember, Check> = buildMap {
        fun addCheck(member: ObjectMember) {
            if (member in this) return
            val check = check(member, wrongAssumptions)
            put(member, check)
            check.assumptions.forEach(::addCheck)
        }
        assumptions.forEach(::addCheck)
    }

    // The members of a supertype in another file aren't known: a name is taken for one of them unless it's capitalized.
    // Then it's more likely a class in a package with the object's name.
    private fun check(member: ObjectMember, wrongAssumptions: Set<ObjectMember>): Check {
        val lookup = TypeLookup(wrongAssumptions)
        val supertypes = lookup.supertypesOf(member.owner)
        val isDeclared = supertypes.any { it?.declaresCallable(member.name) == true }
        val isGuessed = null in supertypes && !member.isCapitalized
        return Check(
            isDeclared = isDeclared,
            isInherited = isDeclared || isGuessed,
            assumptions = lookup.assumptions,
            superclassAssumptions = lookup.superclassAssumptions,
        )
    }

    // A check can fail just because it relies on another assumption that is wrong. That one has to go first. Where
    // failed checks rely on each other, an assumption that is seen to hide a member goes first. Without one,
    // it's a guess.
    private fun Map<ObjectMember, Check>.newlyWrong(wrongAssumptions: Set<ObjectMember>): List<ObjectMember> {
        val failed = filterValues { !it.isInherited }.mapValues { (member) -> reliedOnBy(member) }
        val independent = failed.keys.filter { member ->
            failed[member].orEmpty().all { it !in failed || member in failed[it].orEmpty() }
        }
        return hidingAssumptions(independent, wrongAssumptions).ifEmpty { likelyWrong(independent, failed.keys) }
    }

    // Only a superclass can bring in a nested type that hides the right one. So an assumption that decides a superclass
    // is likely wrong if a failed check finds its member in this file without it. An assumption that doesn't rely on
    // itself is kept, and so is one that this file confirms, unless rejecting it leaves this file no longer confirming
    // it. Several can hide a type together, and then only one has to be wrong: prefer ones whose object lacks
    // the member then, then capitalized names, then ones that fail their own check, and then root causes not themselves
    // repaired by another candidate. Root causes come last, since two wrong imports can hide a right one's member
    // together. Neither repairs it alone, so it looks like a root cause next to them.
    private fun Map<ObjectMember, Check>.hidingAssumptions(
        independent: List<ObjectMember>,
        wrongAssumptions: Set<ObjectMember>,
    ): List<ObjectMember> {
        val candidates = independent.associateWith { member ->
            get(member)?.superclassAssumptions.orEmpty() - member
        }
        val cyclic = candidates.values.asSequence()
            .flatten()
            .distinct()
            .filter { it in reliedOnBy(it) }
            .toSet()
        val withoutSelf = cyclic.associateWith { assumption ->
            checkWithout(assumption, wrongAssumptions + assumption)
        }
        val eligibleAssumptions = withoutSelf.filter { (assumption, result) ->
            get(assumption)?.isDeclared == false || !result.isDeclared
        }.keys
        val eligible = candidates.mapValues { (_, assumptions) ->
            assumptions.filter { it in eligibleAssumptions }
        }
        val supertypesWithout = eligible.entries.flatMap { (member, assumptions) ->
            assumptions.map { member.owner to it }
        }.distinct().associateWith { (owner, assumption) ->
            TypeLookup(wrongAssumptions + assumption).supertypesOf(owner)
        }
        val repairedBy = eligible.mapValues { (member, assumptions) ->
            assumptions.filter { assumption ->
                supertypesWithout[member.owner to assumption].orEmpty()
                    .any { it?.declaresCallable(member.name) == true }
            }
        }
        val hiding = repairedBy.values.flatten().distinct()
        if (hiding.isEmpty()) return emptyList()
        val likely = hiding.filter { withoutSelf[it]?.isInherited == false }.ifEmpty { hiding }
        val capitalized = likely.filter { it.isCapitalized }.ifEmpty { likely }
        val failed = capitalized.filter { it in independent }.ifEmpty { capitalized }
        return failed.filter { repairedBy[it].orEmpty().none { repair -> repair in failed } }.ifEmpty { failed }
    }

    // Checks `assumption` after rejecting it and any previously passing assumptions that fail as a result.
    private tailrec fun Map<ObjectMember, Check>.checkWithout(
        assumption: ObjectMember,
        rejected: Set<ObjectMember>,
    ): Check {
        val selfCheck = check(assumption, rejected)
        val cascaded = checkAll(assumptions = selfCheck.assumptions, wrongAssumptions = rejected)
            .filter { (member, result) -> !result.isInherited && get(member)?.isInherited == true }
            .keys
        return if (cascaded.isEmpty()) selfCheck else checkWithout(assumption, rejected + cascaded)
    }

    // A capitalized name is the more likely one to be wrong. Among those, one that decides a superclass for another
    // candidate goes first, and rather one that does so directly than one that only a passing check relies on.
    private fun Map<ObjectMember, Check>.likelyWrong(
        independent: List<ObjectMember>,
        failed: Set<ObjectMember>,
    ): List<ObjectMember> {
        val candidates = independent.filter { it.isCapitalized }.ifEmpty { independent }
        val direct = candidates.flatMap { get(it)?.superclassAssumptions.orEmpty() - it }.toSet()
        val deciders = candidates.filter { it in direct }.ifEmpty {
            val indirect = candidates.flatMap { superclassAssumptionsOf(it, failed) - it }.toSet()
            candidates.filter { it in indirect }
        }
        return deciders.ifEmpty { candidates }
    }

    // Assumptions that decide a superclass for this check, directly or through checks that currently pass.
    private fun Map<ObjectMember, Check>.superclassAssumptionsOf(
        member: ObjectMember,
        failed: Set<ObjectMember>,
    ): Set<ObjectMember> = buildSet {
        fun follow(assumption: ObjectMember) {
            if (add(assumption) && assumption !in failed) {
                get(assumption)?.assumptions.orEmpty().forEach(::follow)
            }
        }
        get(member)?.superclassAssumptions.orEmpty().forEach(::follow)
    }

    // Every assumption that this check relies on, directly or through other checks.
    private fun Map<ObjectMember, Check>.reliedOnBy(member: ObjectMember): Set<ObjectMember> = buildSet {
        fun addAssumptionsOf(checked: ObjectMember) {
            get(checked)?.assumptions.orEmpty().forEach { if (add(it)) addAssumptionsOf(it) }
        }
        addAssumptionsOf(member)
    }

    // All classes and interfaces this object extends or implements, with null for any that this file doesn't declare.
    private fun TypeLookup.supertypesOf(owner: KtObjectDeclaration): Set<KtClass?> = buildSet {
        fun addSupertypesOf(type: KtClassOrObject) {
            val scope = EnclosingScope(type).outer() ?: return
            type.superTypeListEntries
                .map { entry -> entry.typeAsUserType?.let { resolveClass(it, scope) } }
                .forEach { supertype -> if (add(supertype) && supertype != null) addSupertypesOf(supertype) }
        }
        addSupertypesOf(owner)
    }
}
