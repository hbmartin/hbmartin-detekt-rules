package me.haroldmartin.detektrules

import org.jetbrains.kotlin.builtins.KotlinBuiltIns
import org.jetbrains.kotlin.builtins.jvm.JavaToKotlinClassMap
import org.jetbrains.kotlin.descriptors.ClassDescriptor
import org.jetbrains.kotlin.descriptors.ClassKind
import org.jetbrains.kotlin.descriptors.DeclarationDescriptor
import org.jetbrains.kotlin.descriptors.Modality
import org.jetbrains.kotlin.descriptors.NotFoundClasses
import org.jetbrains.kotlin.descriptors.PropertyDescriptor
import org.jetbrains.kotlin.descriptors.TypeParameterDescriptor
import org.jetbrains.kotlin.descriptors.ValueDescriptor
import org.jetbrains.kotlin.descriptors.findClassAcrossModuleDependencies
import org.jetbrains.kotlin.lexer.KtTokens
import org.jetbrains.kotlin.load.java.descriptors.JavaClassDescriptor
import org.jetbrains.kotlin.name.FqName
import org.jetbrains.kotlin.name.Name
import org.jetbrains.kotlin.psi.KtBinaryExpression
import org.jetbrains.kotlin.psi.KtBinaryExpressionWithTypeRHS
import org.jetbrains.kotlin.psi.KtBlockExpression
import org.jetbrains.kotlin.psi.KtBreakExpression
import org.jetbrains.kotlin.psi.KtCallExpression
import org.jetbrains.kotlin.psi.KtClassOrObject
import org.jetbrains.kotlin.psi.KtContinueExpression
import org.jetbrains.kotlin.psi.KtElement
import org.jetbrains.kotlin.psi.KtExpression
import org.jetbrains.kotlin.psi.KtIfExpression
import org.jetbrains.kotlin.psi.KtIsExpression
import org.jetbrains.kotlin.psi.KtNameReferenceExpression
import org.jetbrains.kotlin.psi.KtPrefixExpression
import org.jetbrains.kotlin.psi.KtProperty
import org.jetbrains.kotlin.psi.KtPsiUtil
import org.jetbrains.kotlin.psi.KtQualifiedExpression
import org.jetbrains.kotlin.psi.KtReturnExpression
import org.jetbrains.kotlin.psi.KtThisExpression
import org.jetbrains.kotlin.psi.KtThrowExpression
import org.jetbrains.kotlin.psi.KtWhenConditionIsPattern
import org.jetbrains.kotlin.psi.KtWhenConditionWithExpression
import org.jetbrains.kotlin.psi.KtWhenEntry
import org.jetbrains.kotlin.psi.KtWhenExpression
import org.jetbrains.kotlin.psi.KtWhileExpression
import org.jetbrains.kotlin.psi.psiUtil.isAncestor
import org.jetbrains.kotlin.psi.psiUtil.parents
import org.jetbrains.kotlin.resolve.BindingContext
import org.jetbrains.kotlin.resolve.DescriptorToSourceUtils
import org.jetbrains.kotlin.resolve.calls.model.ResolvedCall
import org.jetbrains.kotlin.resolve.calls.model.VariableAsFunctionResolvedCall
import org.jetbrains.kotlin.resolve.calls.smartcasts.MultipleSmartCasts
import org.jetbrains.kotlin.resolve.calls.util.getResolvedCall
import org.jetbrains.kotlin.resolve.descriptorUtil.builtIns
import org.jetbrains.kotlin.resolve.descriptorUtil.classId
import org.jetbrains.kotlin.resolve.descriptorUtil.fqNameSafe
import org.jetbrains.kotlin.resolve.descriptorUtil.fqNameUnsafe
import org.jetbrains.kotlin.resolve.descriptorUtil.getAllSuperClassifiers
import org.jetbrains.kotlin.resolve.descriptorUtil.getSuperClassNotAny
import org.jetbrains.kotlin.resolve.descriptorUtil.module
import org.jetbrains.kotlin.resolve.scopes.receivers.ImplicitReceiver
import org.jetbrains.kotlin.serialization.deserialization.descriptors.DeserializedClassDescriptor
import org.jetbrains.kotlin.types.IntersectionTypeConstructor
import org.jetbrains.kotlin.types.KotlinType
import org.jetbrains.kotlin.types.TypeUtils
import org.jetbrains.kotlin.types.Variance
import org.jetbrains.kotlin.types.checker.KotlinTypeChecker
import org.jetbrains.kotlin.types.error.ErrorUtils
import org.jetbrains.kotlin.types.isError
import org.jetbrains.kotlin.types.isFlexible
import org.jetbrains.kotlin.types.typeUtil.representativeUpperBound

// The type information needed by a JVM cast is more precise than the class used for member dispatch.
internal class ReceiverCastTypes(private val bindingContext: BindingContext) {
    private val guards = ReceiverTypeGuards(bindingContext)
    private val smartCasts = RecordedTypeChecks(bindingContext)

    fun valueType(expression: KtExpression, origin: KtExpression): KotlinType? {
        val type = bindingContext.getType(expression)
        val smart = bindingContext[BindingContext.SMARTCAST, expression]
        val smartTypes = (smart as? MultipleSmartCasts)?.run { map.values } ?: listOfNotNull(smart?.defaultType)
        if (expression == origin && smartTypes.isEmpty()) return type
        return narrow(type, listOfNotNull(bindingContext.getType(origin)) + smartTypes)
    }

    fun atCast(cast: KtBinaryExpressionWithTypeRHS): List<KotlinType> {
        val operand = KtPsiUtil.safeDeparenthesize(cast.left)
        val origin = KtPsiUtil.safeDeparenthesize(operand.stableOrigin(bindingContext))
        return listOfNotNull(valueType(operand, origin))
    }

    fun checkedTypes(expression: KtExpression): List<KotlinType> =
        (guards.checkedTypes(expression) + smartCasts.explicitChecks(expression)).distinct()

    // The checks of an implicit receiver that reached a call.
    fun implicitChecks(use: KtElement, call: ResolvedCall<*>?, receiver: ImplicitReceiver): List<KotlinType> {
        val guarded = guards.receiverCheckedTypes(use, receiver.declarationDescriptor)
        val recorded = call?.let { smartCasts.implicitChecks(it, receiver) }.orEmpty()
        return (guarded + recorded).distinct()
    }

    fun couldBeNull(types: List<KotlinType>): Boolean =
        types.all { ErrorUtils.containsErrorType(it) || TypeUtils.isNullableType(it) }

    private fun narrow(type: KotlinType?, refinements: Iterable<KotlinType>): KotlinType? =
        refinements.fold(type) { current, refinement ->
            when {
                current == refinement || ErrorUtils.containsErrorType(refinement) -> current
                current == null || ErrorUtils.containsErrorType(current) -> refinement
                KotlinTypeChecker.DEFAULT.isSubtypeOf(refinement, current) -> refinement
                else -> current
            }
        }
}

// K1 smart casts describe the type available at a use. Identity comparisons and assignments can give a value a
// mutable collection type without checking its marker. Only the guards can establish that check.
private class RecordedTypeChecks(private val bindingContext: BindingContext) {
    fun explicitChecks(expression: KtExpression): List<KotlinType> =
        generateSequence(expression) { it.stableInitializer(bindingContext) }
            .take(MAX_ALIAS_STEPS)
            .flatMap { explicitChecksAt(it).asSequence() }
            .distinct()
            .toList()

    private fun explicitChecksAt(expression: KtExpression): List<KotlinType> {
        val casts = bindingContext[BindingContext.SMARTCAST, expression]
            ?: bindingContext[BindingContext.SMARTCAST, KtPsiUtil.safeDeparenthesize(expression)]
            ?: return emptyList()
        val types = (casts as? MultipleSmartCasts)?.run { map.values } ?: listOfNotNull(casts.defaultType)
        return addedTypes(types, declaredType(expression))
    }

    // The type of a smart-cast expression is its narrowed type. Its declaration has the type it had before.
    private fun declaredType(expression: KtExpression): KotlinType? {
        val target = KtPsiUtil.safeDeparenthesize(expression)
        return when (target) {
            is KtThisExpression -> {
                bindingContext[BindingContext.THIS_REFERENCE_TARGET, target.instanceReference]?.type
            }
            is KtBinaryExpressionWithTypeRHS -> {
                target.right?.let { bindingContext[BindingContext.TYPE, it] }
            }
            else -> {
                val selector = (target as? KtQualifiedExpression)?.selectorExpression ?: target
                val resolved = target.getResolvedCall(bindingContext)?.let { call ->
                    val variableCall = (call as? VariableAsFunctionResolvedCall)?.variableCall
                    if (selector is KtCallExpression) call else variableCall ?: call
                }
                resolved?.run { resultingDescriptor.returnType }
                    ?: (target as? KtNameReferenceExpression)?.let {
                        (bindingContext[BindingContext.REFERENCE_TARGET, it] as? ValueDescriptor)?.type
                    }
            }
        }
    }

    fun implicitChecks(call: ResolvedCall<*>, receiver: ImplicitReceiver): List<KotlinType> {
        val target = receiver.original
        val types = call.call.calleeExpression
            ?.let { bindingContext[BindingContext.IMPLICIT_RECEIVER_SMARTCAST, it] }
            ?.run { receiverTypes.filterKeys { it.matchesReceiver(receiver) }.values }
            .orEmpty()
        return addedTypes(types, target.type)
    }

    private fun ImplicitReceiver.matchesReceiver(other: ImplicitReceiver): Boolean = original == other.original ||
        javaClass == other.javaClass && declarationDescriptor.original == other.declarationDescriptor.original

    // A null check narrows only nullability, an erased cast to a type parameter checks nothing, and platform types do
    // not come from Kotlin type checks.
    private fun addedTypes(types: Collection<KotlinType>, declared: KotlinType?): List<KotlinType> {
        val known = declared?.takeUnless { types.isEmpty() || ErrorUtils.containsErrorType(it) } ?: return emptyList()
        return types.asSequence()
            .flatMap { ((it.constructor as? IntersectionTypeConstructor)?.supertypes ?: listOf(it)).asSequence() }
            .filterNot { type ->
                ErrorUtils.containsErrorType(type) ||
                    type.isFlexible() ||
                    type.isMutableCollectionType() ||
                    type.constructor.declarationDescriptor is TypeParameterDescriptor ||
                    KotlinTypeChecker.DEFAULT.isSubtypeOf(known, TypeUtils.makeNullable(type))
            }
            .distinct()
            .toList()
    }
}

// The descriptors that name one value in a type check. An immutable local or parameter is also named by each stable
// variable that initialized it. A receiver is named by the declaration that owns it, as an implicit receiver is.
private class ReceiverSubjects(private val bindingContext: BindingContext) {
    fun aliases(target: KtExpression?): Set<DeclarationDescriptor> = when (target) {
        is KtThisExpression -> setOfNotNull(target.owner())
        is KtNameReferenceExpression -> target.stableAliases()
        else -> emptySet()
    }

    fun subject(expression: KtExpression?): DeclarationDescriptor? =
        when (val target = KtPsiUtil.deparenthesize(expression)) {
            is KtThisExpression -> target.owner()
            is KtNameReferenceExpression -> target.referencedVariable(bindingContext)?.original
            else -> null
        }

    fun matchesWhenSubject(expression: KtWhenExpression, checkedAliases: Set<DeclarationDescriptor>): Boolean {
        val variable = expression.subjectVariable ?: return subject(expression.subjectExpression) in checkedAliases
        val descriptor = bindingContext[BindingContext.VARIABLE, variable]?.original
        return descriptor?.let(checkedAliases::contains) == true ||
            aliases(KtPsiUtil.deparenthesize(variable.initializer)).any(checkedAliases::contains)
    }

    private fun KtNameReferenceExpression.stableAliases(): Set<DeclarationDescriptor> =
        generateSequence<KtExpression>(this) { it.stableInitializer(bindingContext) }
            .take(MAX_ALIAS_STEPS)
            .map { expression ->
                when (val target = KtPsiUtil.deparenthesize(expression)) {
                    is KtNameReferenceExpression -> target.stableVariable()
                    is KtThisExpression -> target.owner()
                    else -> null
                }
            }
            .takeWhile { it != null }
            .filterNotNull()
            .toSet()

    private fun KtNameReferenceExpression.stableVariable(): DeclarationDescriptor? {
        val variable = referencedVariable(bindingContext)?.takeUnless { it.isVar || it is PropertyDescriptor }
            ?: return null
        val declaration = DescriptorToSourceUtils.descriptorToDeclaration(variable)
        return variable.original.takeIf { (declaration as? KtProperty)?.hasDelegate() != true }
    }

    private fun KtThisExpression.owner(): DeclarationDescriptor? = receiverOwner(bindingContext)?.receiverOwner()
}

private class ReceiverTypeGuards(private val bindingContext: BindingContext) {
    private val subjects = ReceiverSubjects(bindingContext)

    // Detekt's binding context can omit smart casts that the compiler did not need to type-check an explicit cast.
    // An immutable local, a parameter, or a receiver retains its type through a containing branch or an exiting guard.
    fun checkedTypes(expression: KtExpression): List<KotlinType> {
        val target = KtPsiUtil.deparenthesize(expression)
        val aliases = subjects.aliases(target)
        return if (target == null || aliases.isEmpty()) emptyList() else checkedTypes(target, aliases)
    }

    // An implicit receiver is the `this` of the declaration that owns it.
    fun receiverCheckedTypes(use: KtElement, owner: DeclarationDescriptor): List<KotlinType> =
        checkedTypes(use, setOf(owner.receiverOwner()))

    private fun checkedTypes(reference: KtElement, aliases: Set<DeclarationDescriptor>): List<KotlinType> =
        reference.parents.flatMap { parent ->
            when (parent) {
                is KtIfExpression -> parent.checkedTypesInBranch(reference, aliases)
                is KtBinaryExpression -> parent.checkedTypesInRightOperand(reference, aliases)
                is KtWhileExpression -> parent.condition?.takeIf {
                    parent.body?.isAncestor(reference, strict = false) == true
                }.checkedTypes(aliases, conditionHolds = true)
                is KtWhenEntry -> parent.checkedEntryTypes(reference, aliases)
                is KtBlockExpression -> parent.statements.asSequence()
                    .takeWhile { it.textRange.endOffset <= reference.textOffset }
                    .flatMap { it.checkedTypesAfterStatement(aliases) }
                else -> emptySequence()
            }
        }.toList()

    private fun KtIfExpression.checkedTypesInBranch(
        reference: KtElement,
        aliases: Set<DeclarationDescriptor>,
    ): Sequence<KotlinType> = when {
        then?.isAncestor(reference, strict = false) == true -> condition.checkedTypes(aliases, conditionHolds = true)
        `else`?.isAncestor(reference, strict = false) == true -> condition.checkedTypes(aliases, conditionHolds = false)
        else -> emptySequence()
    }

    private fun KtExpression.checkedTypesAfterStatement(aliases: Set<DeclarationDescriptor>): Sequence<KotlinType> =
        when (val statement = KtPsiUtil.deparenthesize(this)) {
            is KtIfExpression -> {
                statement.checkedTypesAfterExit(aliases)
            }
            is KtBinaryExpressionWithTypeRHS -> {
                val isHardCast = statement.operationReference.getReferencedNameElementType() == KtTokens.AS_KEYWORD
                sequenceOf(
                    statement.right
                        ?.takeIf { isHardCast && subjects.subject(statement.left) in aliases }
                        ?.let { bindingContext[BindingContext.TYPE, it] }
                        // A standalone erased cast establishes no Kotlin type fact beyond its JVM check.
                        ?.takeUnless { type ->
                            val parameter = type.constructor.declarationDescriptor as? TypeParameterDescriptor
                            parameter?.isReified == false
                        },
                ).filterNotNull()
            }
            else -> {
                statement?.valueCall()?.getResolvedCall(bindingContext)
                    ?.takeIf { it.resultingDescriptor.original.fqNameSafe.asString() in CONDITION_GUARD_CALLS }
                    ?.valueArgumentsByIndex
                    ?.firstOrNull()
                    ?.arguments
                    ?.singleOrNull()
                    ?.getArgumentExpression()
                    .checkedTypes(aliases, conditionHolds = true)
            }
        }

    private fun KtIfExpression.checkedTypesAfterExit(aliases: Set<DeclarationDescriptor>): Sequence<KotlinType> = when {
        then.exitsBlock() -> condition.checkedTypes(aliases, conditionHolds = false)
        `else`.exitsBlock() -> condition.checkedTypes(aliases, conditionHolds = true)
        else -> emptySequence()
    }

    private fun KtBinaryExpression.checkedTypesInRightOperand(
        reference: KtElement,
        aliases: Set<DeclarationDescriptor>,
    ): Sequence<KotlinType> = when {
        right?.isAncestor(reference, strict = false) != true -> emptySequence()
        operationToken == KtTokens.ANDAND -> left.checkedTypes(aliases, conditionHolds = true)
        operationToken == KtTokens.OROR -> left.checkedTypes(aliases, conditionHolds = false)
        else -> emptySequence()
    }

    private fun KtWhenEntry.checkedEntryTypes(
        reference: KtElement,
        aliases: Set<DeclarationDescriptor>,
    ): Sequence<KotlinType> {
        val whenExpression = (parent as? KtWhenExpression)?.takeIf {
            expression?.isAncestor(reference, strict = false) == true
        }
        val condition = conditions.singleOrNull()
        return when {
            whenExpression == null || condition == null -> {
                emptySequence()
            }
            whenExpression.subjectExpression == null && whenExpression.subjectVariable == null -> {
                (condition as? KtWhenConditionWithExpression)?.expression
                    .checkedTypes(aliases, conditionHolds = true)
            }
            condition is KtWhenConditionIsPattern && !condition.isNegated -> {
                sequenceOf(
                    condition.typeReference
                        ?.takeIf { subjects.matchesWhenSubject(whenExpression, aliases) }
                        ?.let { bindingContext[BindingContext.TYPE, it] },
                ).filterNotNull()
            }
            else -> {
                emptySequence()
            }
        }
    }

    private fun KtExpression?.checkedTypes(
        aliases: Set<DeclarationDescriptor>,
        conditionHolds: Boolean,
    ): Sequence<KotlinType> = when (val check = KtPsiUtil.deparenthesize(this)) {
        is KtIsExpression -> {
            sequenceOf(
                check.typeReference
                    ?.takeIf { check.isNegated != conditionHolds && subjects.subject(check.leftHandSide) in aliases }
                    ?.let { bindingContext[BindingContext.TYPE, it] },
            ).filterNotNull()
        }
        is KtPrefixExpression -> {
            check.baseExpression.takeIf { check.operationToken == KtTokens.EXCL }.checkedTypes(aliases, !conditionHolds)
        }
        is KtBinaryExpression -> {
            val requiredOperator = if (conditionHolds) KtTokens.ANDAND else KtTokens.OROR
            if (check.operationToken == requiredOperator) {
                check.left.checkedTypes(aliases, conditionHolds) + check.right.checkedTypes(aliases, conditionHolds)
            } else {
                emptySequence()
            }
        }
        else -> {
            emptySequence()
        }
    }

    private fun KtExpression?.exitsBlock(): Boolean {
        val last = KtPsiUtil.deparenthesize(if (this is KtBlockExpression) statements.lastOrNull() else this)
        return last is KtReturnExpression ||
            last is KtThrowExpression ||
            last is KtBreakExpression ||
            last is KtContinueExpression ||
            last?.let(bindingContext::getType)?.let(KotlinBuiltIns::isNothing) == true
    }
}

private object ReceiverRuntimeTypes {
    fun isNominal(target: KotlinType?): Boolean = target != null &&
        !KotlinBuiltIns.isArray(target) && !target.isReifiedParameter()

    fun guarantees(sources: List<KotlinType>, target: KotlinType?): Boolean {
        val expected = target?.takeUnless(ErrorUtils::containsErrorType) ?: return false
        return sources.asSequence().filterNot(ErrorUtils::containsErrorType).any { actual ->
            when {
                expected.isReifiedParameter() -> actual.constructor == expected.constructor
                KotlinBuiltIns.isArray(expected) -> KotlinBuiltIns.isArray(actual) && arrayAssignable(actual, expected)
                else -> KotlinTypeChecker.DEFAULT.isSubtypeOf(
                    TypeUtils.makeNotNullable(actual),
                    TypeUtils.makeNotNullable(expected),
                )
            }
        }
    }

    private fun KotlinType.isReifiedParameter(): Boolean =
        (constructor.declarationDescriptor as? TypeParameterDescriptor)?.isReified == true

    private fun arrayAssignable(source: KotlinType, target: KotlinType): Boolean {
        val expected = target.arrayComponent()
        val actual = source.arrayComponent()
        return when {
            expected == null -> true
            actual == null -> false
            KotlinBuiltIns.isArray(expected) -> KotlinBuiltIns.isArray(actual) && arrayAssignable(actual, expected)
            else -> componentSubtype(actual, expected)
        }
    }

    private fun componentSubtype(actual: KotlinType, expected: KotlinType): Boolean {
        val expectedClass = expected.runtimeClass()
        val actualClass = actual.runtimeClass()
        return expectedClass != null && actualClass != null &&
            expectedClass.jvmEquivalent() in actualClass.componentAncestry()
    }

    fun KotlinType.runtimeClass(): ClassDescriptor? =
        (constructor.declarationDescriptor as? ClassDescriptor)?.run { original.takeUnless(ErrorUtils::isError) }

    fun KotlinType.arrayComponent(): KotlinType? = arguments.singleOrNull()
        ?.takeUnless { it.isStarProjection || it.projectionKind == Variance.IN_VARIANCE }
        ?.type
}

internal enum class ReceiverTypeCheck {
    KOTLIN,
    JVM,
    ;

    fun key(type: ClassDescriptor): ClassDescriptor = when (this) {
        KOTLIN -> type.runtimeEquivalent()
        JVM -> type.jvmEquivalent()
    }
}

@Suppress("AvoidMutableCollections", "TooManyFunctions")
internal class ReceiverCasts(
    private val context: BindingContext,
    private val castTypes: ReceiverCastTypes,
    private val isLocalClass: (ClassDescriptor) -> Boolean,
    private val exposedReceivers: (List<ClassDescriptor>, ReceiverTypeCheck) -> List<ReceiverCandidate>,
    private val classSupertypes: (ClassDescriptor) -> Set<ClassDescriptor>,
) {
    private val incompleteAncestry = mutableMapOf<ClassDescriptor, Boolean>()
    private val runtimeAncestry = mutableMapOf<ClassDescriptor, Set<ClassDescriptor>>()
    private val jvmAncestry = mutableMapOf<ClassDescriptor, Set<ClassDescriptor>>()

    // Local candidates are exact instances. An external candidate can also stand for an exposed subtype.
    fun resolve(cast: KtBinaryExpressionWithTypeRHS, operands: ReceiverResolution): ReceiverResolution {
        val type = cast.right?.let { context[BindingContext.TYPE, it] } ?: context.getType(cast)
        val isSafe = cast.operationReference.getReferencedNameElementType() == KtTokens.AS_SAFE
        val target = castTarget(type, isSafe)
        val checkedTypes = castTypes.checkedTypes(cast.left)
        val sources = castTypes.atCast(cast) + checkedTypes
        // A type acquired by erasure or a platform call can have a mutable Kotlin type without its JVM marker.
        val provenTypes = if (target.isCollectionMarkerCheck) {
            checkedTypes.filter { it.provesCollectionMarker() }
        } else {
            sources
        }
        val isStaticMatch = guarantees(provenTypes, target)
        val isNullAccepted = isSafe || target.isUnresolved || type?.let(TypeUtils::isNullableType) == true
        val isNullPreserved = isNullAccepted && castTypes.couldBeNull(sources)
        val passthrough = NO_RECEIVER_VALUE.copy(
            nullPaths = operands.nullPaths.takeIf { isNullPreserved }.orEmpty(),
        )
        val isArrayMismatch = (operands.candidates.isNotEmpty() || operands.unknownPaths.isNotEmpty()) &&
            target.type?.let { targetType -> sources.any { arrayComponentsDisjoint(it, targetType) } } == true
        val outcomes = operands.candidates.map { operand ->
            castCandidate(
                operand = operand,
                target = target,
                isArrayMismatch = isArrayMismatch,
                isStaticMatch = isStaticMatch,
            )
        }
        val unknownOutcomes = operands.unknownPaths.map { path ->
            castUnknown(
                path = path,
                target = target,
                isArrayMismatch = isArrayMismatch,
                isStaticMatch = isStaticMatch,
            )
        }
        return (outcomes + unknownOutcomes + passthrough).mergeReceivers()
    }

    private fun arrayComponentsDisjoint(source: KotlinType, target: KotlinType): Boolean = ReceiverRuntimeTypes.run {
        val actual = source.takeIf(KotlinBuiltIns::isArray)?.arrayComponent()
        val expected = target.takeIf(KotlinBuiltIns::isArray)?.arrayComponent()
        when {
            actual == null || expected == null -> {
                false
            }
            KotlinBuiltIns.isArray(actual) && KotlinBuiltIns.isArray(expected) -> {
                arrayComponentsDisjoint(actual, expected)
            }
            else -> {
                val actualClass = actual.runtimeClass()
                val expectedClass = expected.runtimeClass()
                actualClass != null && expectedClass != null &&
                    actualClass.isDisjointFrom(expectedClass, ReceiverTypeCheck.JVM)
            }
        }
    }

    // Binding an extension argument does not test a mutable collection's marker. A Kotlin type check that reached the
    // value did, and it also rules out instances of every other class. An erased check of a type parameter tests
    // nothing.
    fun afterTypeChecks(resolution: ReceiverResolution, types: List<KotlinType>): ReceiverResolution {
        val checks = types.filterNot { it.constructor.declarationDescriptor is TypeParameterDescriptor }
        val bounds = checks.asSequence()
            .flatMap { it.receiverBounds().asSequence() }
            .filterNot(ErrorUtils::isError)
            .map(ClassDescriptor::runtimeEquivalent)
            .distinct()
            .toList()
        if (bounds.isEmpty()) return resolution
        return resolution.copy(
            candidates = resolution.candidates.filterNot { candidate ->
                cannotMeetBounds(candidate, bounds)
            }.map { it.copy(runtimeBounds = it.runtimeBounds.withBounds(bounds)) },
            nullPaths = resolution.nullPaths.takeIf { castTypes.couldBeNull(checks) }.orEmpty(),
            unknownPaths = resolution.unknownPaths.filterNot { path ->
                path.bounds.any { cannotMeetBounds(it, bounds) }
            }.map { it.copy(bounds = it.bounds.withBounds(bounds)) },
        )
    }

    private fun castTarget(type: KotlinType?, isSafe: Boolean): CastTarget {
        val declared = type?.run { constructor.declarationDescriptor } as? TypeParameterDescriptor
        val parameter = declared?.takeUnless { it.isReified }
        val runtimeType = if (parameter == null) type else parameter.erasedUpperBound()
        val allBounds = runtimeType.receiverBounds()
        val targets = allBounds.filterNot(ErrorUtils::isError)
        return CastTarget(
            type = runtimeType,
            bounds = targets,
            isUnresolved = targets.isEmpty() || targets.size != allBounds.size || type?.isError == true,
            isSafe = isSafe,
            check = if (declared == null) ReceiverTypeCheck.KOTLIN else ReceiverTypeCheck.JVM,
            isReified = declared?.isReified == true,
        )
    }

    private data class CastTarget(
        val type: KotlinType?,
        val bounds: List<ClassDescriptor>,
        val isUnresolved: Boolean,
        val isSafe: Boolean,
        val check: ReceiverTypeCheck,
        val isReified: Boolean,
    ) {
        val isNominal: Boolean get() = !isUnresolved && ReceiverRuntimeTypes.isNominal(type)
        val isCollectionMarkerCheck: Boolean get() = check == ReceiverTypeCheck.KOTLIN &&
            type?.isMutableCollectionType() == true

        // A passing check proves every resolved bound. An erased or reified type parameter check proves only the JVM
        // class of each bound, because a reified type argument can be a Java collection interface with no marker.
        val passedBounds: List<ClassDescriptor>
            get() = if (check == ReceiverTypeCheck.JVM) {
                bounds.map(ClassDescriptor::jvmEquivalent)
            } else {
                bounds
            }
    }

    private fun castUnknown(
        path: UnknownReceiverPath,
        target: CastTarget,
        isArrayMismatch: Boolean,
        isStaticMatch: Boolean,
    ): ReceiverResolution {
        val isNominalMismatch = !target.isUnresolved && path.bounds.any {
            cannotMeetBounds(it, target.bounds, check = target.check)
        }
        val isImpossible = isArrayMismatch || isNominalMismatch
        val hasMatchingBounds = target.isNominal && target.bounds.all { bound ->
            path.bounds.establishes(bound, target.check)
        }
        val isGuaranteed = hasMatchingBounds || isStaticMatch
        val isFailurePossible = isImpossible || !isGuaranteed
        // Reified targets are non-nominal because T may narrow further, yet a passing cast proves T's JVM bounds.
        val hasBoundEvidence = target.isReified ||
            target.isNominal && (path.bounds.isNotEmpty() || target.check == ReceiverTypeCheck.JVM)
        val success = if (hasBoundEvidence) {
            path.copy(bounds = path.bounds.withBounds(target.passedBounds))
        } else {
            path
        }
        return NO_RECEIVER_VALUE.copy(
            nullPaths = listOf(path.prerequisites).takeIf { target.isSafe && isFailurePossible }.orEmpty(),
            unknownPaths = listOf(success).takeUnless { isImpossible }.orEmpty(),
        )
    }

    private fun castCandidate(
        operand: ReceiverCandidate,
        target: CastTarget,
        isArrayMismatch: Boolean,
        isStaticMatch: Boolean,
    ): ReceiverResolution {
        val isNominalMatch = target.bounds.all { operand.runtimeBounds.establishes(it, target.check) }
        val failure = listOf(operand.prerequisites).takeIf { target.isSafe }.orEmpty()
        val isNominalMismatch = !isNominalMatch && cannotMeetBounds(
            candidate = operand,
            targets = target.bounds,
            isUnresolved = target.isUnresolved,
            check = target.check,
        )
        if (isNominalMismatch || isArrayMismatch) {
            return NO_RECEIVER_VALUE.copy(nullPaths = failure)
        }
        val isGuaranteed = castIsGuaranteed(
            bounds = operand.runtimeBounds,
            target = target,
            isStaticMatch = isStaticMatch,
            isNominalMatch = isNominalMatch,
        )
        val successBounds = operand.runtimeBounds.withBounds(target.passedBounds)
        val possible = if (isNominalMatch || operand.isDirectAllocation || operand.hasExactType()) {
            listOf(operand.copy(runtimeBounds = successBounds))
        } else {
            narrowedCastReceivers(
                operand = operand,
                target = target,
                successBounds = successBounds,
                isGuaranteed = isGuaranteed,
            )
        }
        return ReceiverResolution(
            possible,
            nullPaths = failure.takeUnless { isGuaranteed }.orEmpty(),
            unknownPaths = listOf(UnknownReceiverPath(operand.prerequisites, successBounds))
                .takeIf { possible.isEmpty() }
                .orEmpty(),
        )
    }

    // An escaped local candidate has to satisfy the operand's bounds. An external candidate can represent an unknown
    // class satisfying both the operand's bounds and the target's runtime check.
    private fun narrowedCastReceivers(
        operand: ReceiverCandidate,
        target: CastTarget,
        successBounds: Set<ClassDescriptor>,
        isGuaranteed: Boolean,
    ): List<ReceiverCandidate> {
        val narrowed = exposedReceivers(target.bounds, target.check)
            .filter { candidate ->
                !candidate.hasExactType() ||
                    !cannotMeetBounds(candidate, operand.runtimeBounds.toList(), check = ReceiverTypeCheck.KOTLIN)
            }
            .map { candidate ->
                candidate.copy(
                    prerequisites = (candidate.prerequisites + operand.prerequisites).distinct(),
                    runtimeBounds = if (candidate.hasExactType()) {
                        candidate.runtimeBounds.withBounds(successBounds.toList())
                    } else {
                        successBounds
                    },
                )
            }
        val hasIncompleteType = target.isUnresolved ||
            operand.runtimeBounds.any { it.hasIncompleteAncestry() }
        return if (hasIncompleteType || isGuaranteed && narrowed.isEmpty()) {
            (narrowed + operand.copy(runtimeBounds = successBounds)).distinct()
        } else {
            narrowed
        }
    }

    private fun castIsGuaranteed(
        bounds: Set<ClassDescriptor>,
        target: CastTarget,
        isStaticMatch: Boolean,
        isNominalMatch: Boolean,
    ): Boolean {
        if (target.isUnresolved) return false
        return isStaticMatch ||
            target.isNominal && (isNominalMatch || bounds.any { it.sealedReceiversMatch(target.bounds, target.check) })
    }

    private fun guarantees(sources: List<KotlinType>, target: CastTarget): Boolean =
        ReceiverRuntimeTypes.guarantees(sources, target.type) ||
            target.check == ReceiverTypeCheck.JVM && target.isNominal && sources.any { source ->
                source.receiverBounds().filterNot(ErrorUtils::isError)
                    .any { meetsBounds(it, target.bounds, target.check) }
            }

    // A Kotlin class or interface inherits the marker of each mutable collection type it has, and an instance of a Java
    // collection class carries no read-only marker. A read-only Kotlin class implements the JDK collection interfaces
    // at runtime, and a reified type parameter can stand for one of them.
    private fun KotlinType.provesCollectionMarker(): Boolean {
        val descriptor = constructor.declarationDescriptor
        return descriptor is ClassDescriptor &&
            !(descriptor is JavaClassDescriptor && descriptor.kind == ClassKind.INTERFACE)
    }

    fun ClassDescriptor.runtimeSupertypes(check: ReceiverTypeCheck): Set<ClassDescriptor> = when (check) {
        ReceiverTypeCheck.KOTLIN -> runtimeAncestry.getOrPut(original) { original.castSupertypes(classSupertypes) }
        ReceiverTypeCheck.JVM -> jvmAncestry.getOrPut(original) {
            runtimeSupertypes(ReceiverTypeCheck.KOTLIN).map(ClassDescriptor::jvmEquivalent).toSet()
        }
    }

    private fun meetsBounds(
        source: ClassDescriptor,
        bounds: Collection<ClassDescriptor>,
        check: ReceiverTypeCheck,
    ): Boolean = source.runtimeSupertypes(check).containsAll(bounds.map(check::key))

    private fun Set<ClassDescriptor>.establishes(bound: ClassDescriptor, check: ReceiverTypeCheck): Boolean {
        val expected = check.key(bound)
        return any { expected in it.runtimeSupertypes(check) }
    }

    private fun Set<ClassDescriptor>.withBounds(bounds: List<ClassDescriptor>): Set<ClassDescriptor> {
        val additional = bounds.filterNot { establishes(it, ReceiverTypeCheck.KOTLIN) }
        return if (additional.isEmpty()) this else this + additional
    }

    // A platform can add subclasses to a common expect sealed class, and a binary sealed class can miss subclasses.
    private fun ClassDescriptor.sealedReceiversMatch(
        bounds: List<ClassDescriptor>,
        check: ReceiverTypeCheck,
    ): Boolean = modality == Modality.SEALED && !isExpect && hasAllSealedSubclasses() &&
        sealedSubclasses.all { subtype ->
            meetsBounds(subtype, bounds, check) || subtype.sealedReceiversMatch(bounds, check)
        }

    private fun ClassDescriptor.hasAllSealedSubclasses(): Boolean {
        val deserialized = original as? DeserializedClassDescriptor
        return sealedSubclasses.isNotEmpty() &&
            (deserialized == null || sealedSubclasses.size == deserialized.classProto.sealedSubclassFqNameCount)
    }

    private fun ReceiverCandidate.hasExactType(): Boolean =
        (isDirectAllocation || isLocalClass(type)) && type.hasKnownRuntimeIdentity()

    fun cannotMeetBounds(
        candidate: ReceiverCandidate,
        targets: List<ClassDescriptor>,
        isUnresolved: Boolean = false,
        check: ReceiverTypeCheck = ReceiverTypeCheck.KOTLIN,
    ): Boolean {
        val isExact = candidate.hasExactType()
        if (!isExact && !candidate.isDirectAllocation) {
            return candidate.runtimeBounds.any { cannotMeetBounds(it, targets, check = check) }
        }
        val unchecked = targets.filterNot { candidate.runtimeBounds.establishes(it, check) }
        // A constructor cannot allocate a known proper subclass, even when its own actual class is a typealias.
        val isExactMismatch = isExact && cannotMeetBounds(
            source = candidate.type,
            targets = unchecked,
            isExact = true,
            isUnresolved = isUnresolved,
            check = check,
        )
        val extraBounds = if (isExact) candidate.runtimeBounds - candidate.type else candidate.runtimeBounds
        return unchecked.any { it.isKnownProperSubclassOf(candidate.type, check) } ||
            isExactMismatch ||
            extraBounds.any { cannotMeetBounds(it, unchecked, check = check) }
    }

    fun cannotMeetBounds(
        source: ClassDescriptor,
        targets: List<ClassDescriptor>,
        isExact: Boolean = false,
        isUnresolved: Boolean = false,
        check: ReceiverTypeCheck = ReceiverTypeCheck.KOTLIN,
    ): Boolean {
        if (ErrorUtils.isError(source)) return false
        val ancestry = source.runtimeSupertypes(check)
        return targets.any { target ->
            when {
                check.key(target) in ancestry -> {
                    false
                }
                isExact && target.hasKnownRuntimeIdentity() -> {
                    val isCompleteExact = !isUnresolved && !source.hasIncompleteAncestry()
                    target.modality == Modality.FINAL || isCompleteExact || source.isDisjointFrom(target, check)
                }
                else -> {
                    source.isDisjointFrom(target, check)
                }
            }
        }
    }

    private fun ClassDescriptor.isKnownProperSubclassOf(source: ClassDescriptor, check: ReceiverTypeCheck): Boolean =
        kind != ClassKind.INTERFACE && hasKnownRuntimeIdentity() && check.key(this) != check.key(source) &&
            check.key(source) in runtimeSupertypes(check)

    private fun ClassDescriptor.isDisjointFrom(other: ClassDescriptor, check: ReceiverTypeCheck): Boolean {
        val left = knownRuntimeBound()
        val right = other.knownRuntimeBound()
        if (left == null || right == null) return false
        val areRelated = check.key(right) in left.runtimeSupertypes(check) ||
            check.key(left) in right.runtimeSupertypes(check)
        val isLeftComplete = !left.hasIncompleteAncestry()
        val isRightComplete = !right.hasIncompleteAncestry()
        val areClasses = left.kind != ClassKind.INTERFACE && right.kind != ClassKind.INTERFACE
        val isDisjoint = isLeftComplete && left.modality == Modality.FINAL ||
            isRightComplete && right.modality == Modality.FINAL ||
            isLeftComplete && isRightComplete && areClasses
        return !areRelated && isDisjoint
    }

    private fun ClassDescriptor.hasKnownRuntimeIdentity(): Boolean =
        !isExpect && original !is NotFoundClasses.MockClassDescriptor && !ErrorUtils.isError(original)

    // An expect class can be an alias, but its actual must still satisfy its declared superclass bounds.
    private tailrec fun ClassDescriptor.knownRuntimeBound(
        visited: Set<ClassDescriptor> = emptySet(),
    ): ClassDescriptor? {
        val current = original
        return when {
            current in visited -> null
            current.hasKnownRuntimeIdentity() -> current
            else -> current.getSuperClassNotAny()?.knownRuntimeBound(visited + current)
        }
    }

    // Whether the runtime class can have supertypes that K1 does not show. K1 drops unresolved source supertypes from
    // the descriptor, but leaves their error types in the source list. A Java or binary supertype missing from the
    // classpath becomes a not-found stand-in with no supertypes of its own. An expect class can have an actual with
    // more supertypes, or be an actual typealias to another class.
    private fun ClassDescriptor.hasIncompleteAncestry(): Boolean = incompleteAncestry.getOrPut(original) {
        classSupertypes(original).any { type ->
            val declaration = DescriptorToSourceUtils.descriptorToDeclaration(type) as? KtClassOrObject
            val hasErrorSupertype = type.typeConstructor.supertypes.any(KotlinType::isError) ||
                declaration?.superTypeListEntries.orEmpty().any { entry ->
                    entry.typeReference?.let { context[BindingContext.TYPE, it] }?.isError == true
                }
            !type.hasKnownRuntimeIdentity() || hasErrorSupertype
        }
    }
}

// The JVM checks the representative upper bound of an erased type parameter, including any chain of type parameters.
internal tailrec fun TypeParameterDescriptor.erasedUpperBound(
    visited: Set<TypeParameterDescriptor> = emptySet(),
): KotlinType? = if (original in visited) {
    null
} else {
    val bound = representativeUpperBound
    val parameter = bound.constructor.declarationDescriptor as? TypeParameterDescriptor
    if (parameter == null) {
        bound
    } else {
        parameter.erasedUpperBound(visited + original)
    }
}

// A Java class and the Kotlin type it maps to are one class at runtime, and each can omit supertypes of the other:
// `kotlin.String` does not declare `java.lang.constant.Constable`, which `java.lang.String` implements. K1 gives the
// JDK collection interfaces mutable supertypes, but the compiler marks a Kotlin class that implements only `List` as
// read-only, and `is MutableCollection` fails for it. A mutable collection type counts only when the class inherits it.
@Suppress("AvoidMutableCollections")
private fun ClassDescriptor.castSupertypes(
    supertypes: (ClassDescriptor) -> Set<ClassDescriptor> = { descriptor ->
        descriptor.getAllSuperClassifiers().filterIsInstance<ClassDescriptor>().map { it.original }.toSet()
    },
): Set<ClassDescriptor> {
    val supertypesOfOriginal = supertypes(original)
    val declared = if (original is JavaClassDescriptor && original.kind == ClassKind.INTERFACE) {
        original.declaredInterfaceSupertypes()
    } else {
        supertypesOfOriginal
    }
    val pending = ArrayDeque(supertypesOfOriginal)
    val visited = mutableSetOf<ClassDescriptor>()
    return buildSet {
        while (pending.isNotEmpty()) {
            val next = pending.removeFirst().original
            val ancestor = next.takeIf { it in declared } ?: next.readOnlyCollection() ?: next
            // Both descriptors can contribute ancestry even when they match the same runtime class.
            if (!visited.add(ancestor)) continue
            val equivalent = ancestor.runtimeEquivalent()
            add(equivalent)
            val counterpart = equivalent.takeIf { it != ancestor } ?: ancestor.jvmClass()
            if (counterpart != null && counterpart !in visited) {
                pending.addAll(supertypes(counterpart))
            }
        }
    }
}

// Java edges to mapped mutable built-ins are synthetic. A Java interface can inherit a marker through a Kotlin edge.
@Suppress("AvoidMutableCollections")
private fun ClassDescriptor.declaredInterfaceSupertypes(): Set<ClassDescriptor> {
    val pending = ArrayDeque(listOf(original))
    return buildSet {
        while (pending.isNotEmpty()) {
            val parent = pending.removeFirst()
            if (!add(parent)) continue
            parent.typeConstructor.supertypes.asSequence()
                .mapNotNull { (it.constructor.declarationDescriptor as? ClassDescriptor)?.original }
                .filter { parent !is JavaClassDescriptor || it.readOnlyCollection() == null }
                .forEach(pending::addLast)
        }
    }
}

// The JDK class that a Kotlin builtin compiles to, such as `java.lang.Integer` for `Int`.
private fun ClassDescriptor.jvmClass(): ClassDescriptor? =
    JavaToKotlinClassMap.mapKotlinToJava(fqNameUnsafe)?.let(module::findClassAcrossModuleDependencies)?.original

// The read-only builtin of a mutable collection type, such as `List` for `MutableList`.
internal fun ClassDescriptor.readOnlyCollection(): ClassDescriptor? =
    JavaToKotlinClassMap.mutableToReadOnly(fqNameUnsafe)?.let { builtIns.getBuiltInClassByFqName(it).original }

private fun KotlinType.isMutableCollectionType(): Boolean =
    (constructor.declarationDescriptor as? ClassDescriptor)?.readOnlyCollection() != null

// A mutable collection and its read-only counterpart compile to the same JVM interface.
internal fun ClassDescriptor.jvmEquivalent(): ClassDescriptor =
    runtimeEquivalent().let { it.readOnlyCollection() ?: it }

private fun ClassDescriptor.componentAncestry(): Set<ClassDescriptor> =
    castSupertypes().map(ClassDescriptor::jvmEquivalent).toSet()

// A Java class that the compiler maps to a Kotlin type, such as `java.lang.Object`, is that type's class at runtime.
internal fun ClassDescriptor.runtimeEquivalent(): ClassDescriptor {
    val fqName = fqNameSafe
    val kotlinId = JavaToKotlinClassMap.mapJavaToKotlin(fqName)
    return kotlinId?.let { builtIns.getBuiltInClassByFqName(it.asSingleFqName()).original }
        ?: jdkClass(fqName)
        ?: original
}

// K1 gives arrays and builtins such as `String` a stand-in `java.io.Serializable`. Only the JDK declares classes in a
// `java` package, so a class there that Java resolution did not load stands for the JDK's class.
private fun ClassDescriptor.jdkClass(fqName: FqName): ClassDescriptor? =
    takeIf { it !is JavaClassDescriptor && fqName.startsWith(JAVA_PACKAGE) }
        ?.classId
        ?.let(module::findClassAcrossModuleDependencies)
        ?.original

private val JAVA_PACKAGE = Name.identifier("java")
private val CONDITION_GUARD_CALLS = setOf("kotlin.require", "kotlin.check")
