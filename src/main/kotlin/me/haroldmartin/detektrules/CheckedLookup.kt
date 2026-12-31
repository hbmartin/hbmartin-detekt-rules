package me.haroldmartin.detektrules

import com.intellij.psi.PsiElement
import org.jetbrains.kotlin.psi.KtClass
import org.jetbrains.kotlin.psi.KtClassOrObject
import org.jetbrains.kotlin.psi.KtNamedDeclaration
import org.jetbrains.kotlin.psi.KtObjectDeclaration

// Whether an object inherits the member that an import names can depend on that same import, as it does for
// `import com.example.Settings.value as Base` next to `object Settings : Base()`. So a lookup assumes that the object
// inherits the member. This checks each assumption on its own, and repeats the lookup without the wrong ones.
//
// Three shapes are known to be judged wrongly. Each needs several imports that decide each other's supertypes:
// - Whether an import still confirms itself once it is rejected is judged with a lowercase name that became a guess
//   taken as lost, and whether rejecting it uncovers a member with that name taken as kept. An import that is found
//   wrong only through this difference is rejected although no single reading of the file makes it wrong.
// - A name in `CONSTANT_CASE` starts with a capital, so a constant is ranked like a class in a package. Where a
//   lowercase import is the wrong one, a right constant next to it can be rejected in its place.
// - Imports are rejected one at a time and for good. Two wrong ones that hide a right one only together each look
//   right when the other alone is rejected, so the right one goes when its name is capitalized.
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
        val hasSupertypeOutOfSight: Boolean,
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
        val hasSupertypeOutOfSight = null in supertypes
        val isGuessed = hasSupertypeOutOfSight && !member.isCapitalized
        return Check(
            isDeclared = isDeclared,
            isInherited = isDeclared || isGuessed,
            hasSupertypeOutOfSight = hasSupertypeOutOfSight,
            assumptions = lookup.assumptions,
            superclassAssumptions = lookup.superclassAssumptions,
        )
    }

    // A check can fail just because it relies on another assumption that is wrong. That one has to go first. Where
    // failed checks rely on each other, an assumption that is seen to hide a member goes first. Without one,
    // it's a guess. The members in `outOfSight` count as inherited from a supertype in another file.
    private tailrec fun Map<ObjectMember, Check>.newlyWrong(
        wrongAssumptions: Set<ObjectMember>,
        outOfSight: Set<ObjectMember> = emptySet(),
    ): List<ObjectMember> {
        val failed = filterValues { !it.isInherited }.keys - outOfSight
        val independent = independentOf(failed)
        val hiding = hidingAssumptions(independent, wrongAssumptions)
        // An import that this file confirms isn't wrong just because it hides a member that the object can also have
        // from a supertype in another file. Then both can be right. That holds for a lowercase name, which is taken
        // for a member wherever the object has it from. A capitalized one stays a candidate.
        val wrong = hiding.mapValues { (member, assumptions) ->
            assumptions.filterKeys { assumption ->
                val isConfirmed = get(member)?.hasSupertypeOutOfSight == true && get(assumption)?.isDeclared == true
                !isConfirmed || assumption.isCapitalized
            }
        }
        val explained = hiding.keys.filter { wrong[it] != hiding[it] }
        return when {
            wrong.values.any { it.isNotEmpty() } -> likelyHiding(wrong)
            explained.isEmpty() -> likelyWrong(independent, failed)
            else -> newlyWrong(wrongAssumptions, outOfSight + explained)
        }
    }

    // The failed checks that rely on no other failed one, except on those that rely on them in turn.
    private fun Map<ObjectMember, Check>.independentOf(failed: Set<ObjectMember>): List<ObjectMember> {
        val reliedOn = failed.associateWith { reliedOnBy(it) }
        return failed.filter { member ->
            reliedOn[member].orEmpty().all { it !in failed || member in reliedOn[it].orEmpty() }
        }
    }

    // The assumptions that hide each failed member, with their own check once they are rejected. Only a superclass can
    // bring in a nested type that hides the right one. So an assumption that decides a superclass is likely wrong if a
    // failed check finds its member in this file without it. An assumption that doesn't rely on itself is kept, and so
    // is one that this file confirms, unless rejecting it leaves this file no longer confirming it.
    private fun Map<ObjectMember, Check>.hidingAssumptions(
        independent: List<ObjectMember>,
        wrongAssumptions: Set<ObjectMember>,
    ): Map<ObjectMember, Map<ObjectMember, Check>> {
        val candidates = independent.associateWith { member ->
            get(member)?.superclassAssumptions.orEmpty() - member
        }
        val withoutSelf = candidates.values.asSequence()
            .flatten()
            .distinct()
            .filter { it in reliedOnBy(it) }
            .associateWith { checkWithout(it, wrongAssumptions + it, isGuessEnough = false) }
            .filter { (assumption, result) -> get(assumption)?.isDeclared == false || !result.isDeclared }
        return candidates.mapValues { (member, assumptions) ->
            withoutSelf.filterKeys {
                it in assumptions && checkWithout(member, wrongAssumptions + it, isGuessEnough = true).isDeclared
            }
        }
    }

    // Several assumptions can hide a type together, and then only one has to be wrong: prefer ones whose object lacks
    // the member once rejected, then capitalized names, then ones that fail their own check, and then root causes not
    // themselves repaired by another candidate. Root causes come last, since two wrong imports can hide a right one's
    // member together. Neither repairs it alone, so it looks like a root cause next to them.
    private fun likelyHiding(hiding: Map<ObjectMember, Map<ObjectMember, Check>>): List<ObjectMember> {
        val withoutSelf = hiding.values.flatMap { it.entries }.associate { it.toPair() }
        val lacking = withoutSelf.filterValues { !it.isInherited }.ifEmpty { withoutSelf }.keys
        val capitalized = lacking.filter { it.isCapitalized }.ifEmpty { lacking.toList() }
        val failed = capitalized.filter { it in hiding }.ifEmpty { capitalized }
        return failed.filter { hiding[it].orEmpty().keys.none { repair -> repair in lacking } }.ifEmpty { failed }
    }

    // Checks `member` after rejecting these assumptions and the ones that no longer hold as a result. Those can also
    // rely on each other, so the independent ones go first. A lowercase name that this file confirmed can be left as a
    // guess. That is enough to find another member behind it, but not to confirm the import that it relied on. An
    // assumption that only this lookup makes has no check from before, and is lost when its own check fails.
    private tailrec fun Map<ObjectMember, Check>.checkWithout(
        member: ObjectMember,
        rejected: Set<ObjectMember>,
        isGuessEnough: Boolean,
    ): Check {
        val check = check(member, rejected)
        val checks = checkAll(check.assumptions, wrongAssumptions = rejected)
        val lost = checks.filter { (assumption, result) ->
            val before = get(assumption)
            val isNoLongerInherited = before?.isInherited != false && !result.isInherited
            val isLeftAsGuess = before?.isDeclared == true && !result.isDeclared
            if (isGuessEnough) isNoLongerInherited else isNoLongerInherited || isLeftAsGuess
        }.keys
        return if (lost.isEmpty()) {
            check
        } else {
            checkWithout(member, rejected + checks.independentOf(lost), isGuessEnough)
        }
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
