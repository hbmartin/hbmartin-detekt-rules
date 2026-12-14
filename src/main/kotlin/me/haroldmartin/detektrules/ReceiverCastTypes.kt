package me.haroldmartin.detektrules

import org.jetbrains.kotlin.builtins.KotlinBuiltIns
import org.jetbrains.kotlin.builtins.jvm.JavaToKotlinClassMap
import org.jetbrains.kotlin.descriptors.ClassDescriptor
import org.jetbrains.kotlin.descriptors.ClassKind
import org.jetbrains.kotlin.descriptors.DeclarationDescriptor
import org.jetbrains.kotlin.descriptors.Modality
import org.jetbrains.kotlin.descriptors.TypeParameterDescriptor
import org.jetbrains.kotlin.descriptors.ValueParameterDescriptor
import org.jetbrains.kotlin.descriptors.findClassAcrossModuleDependencies
import org.jetbrains.kotlin.lexer.KtTokens
import org.jetbrains.kotlin.load.java.descriptors.JavaClassDescriptor
import org.jetbrains.kotlin.name.FqName
import org.jetbrains.kotlin.name.Name
import org.jetbrains.kotlin.psi.KtBinaryExpressionWithTypeRHS
import org.jetbrains.kotlin.psi.KtBlockExpression
import org.jetbrains.kotlin.psi.KtClassOrObject
import org.jetbrains.kotlin.psi.KtExpression
import org.jetbrains.kotlin.psi.KtIfExpression
import org.jetbrains.kotlin.psi.KtIsExpression
import org.jetbrains.kotlin.psi.KtNameReferenceExpression
import org.jetbrains.kotlin.psi.KtProperty
import org.jetbrains.kotlin.psi.KtPsiUtil
import org.jetbrains.kotlin.psi.KtReturnExpression
import org.jetbrains.kotlin.psi.KtThrowExpression
import org.jetbrains.kotlin.psi.psiUtil.isAncestor
import org.jetbrains.kotlin.psi.psiUtil.parents
import org.jetbrains.kotlin.resolve.BindingContext
import org.jetbrains.kotlin.resolve.DescriptorToSourceUtils
import org.jetbrains.kotlin.resolve.descriptorUtil.builtIns
import org.jetbrains.kotlin.resolve.descriptorUtil.classId
import org.jetbrains.kotlin.resolve.descriptorUtil.fqNameSafe
import org.jetbrains.kotlin.resolve.descriptorUtil.fqNameUnsafe
import org.jetbrains.kotlin.resolve.descriptorUtil.getAllSuperClassifiers
import org.jetbrains.kotlin.resolve.descriptorUtil.module
import org.jetbrains.kotlin.types.KotlinType
import org.jetbrains.kotlin.types.TypeUtils
import org.jetbrains.kotlin.types.Variance
import org.jetbrains.kotlin.types.checker.KotlinTypeChecker
import org.jetbrains.kotlin.types.error.ErrorUtils
import org.jetbrains.kotlin.types.isError

// The type information needed by a JVM cast is more precise than the class used for member dispatch.
internal class ReceiverCastTypes(private val bindingContext: BindingContext) {
    fun valueType(expression: KtExpression, origin: KtExpression): KotlinType? {
        val type = bindingContext.getType(expression)
        val smart = bindingContext[BindingContext.SMARTCAST, expression]?.defaultType
        if (expression == origin && smart == null) return type
        return narrow(type, listOfNotNull(bindingContext.getType(origin), smart))
    }

    fun atCast(cast: KtBinaryExpressionWithTypeRHS): List<KotlinType> {
        val operand = KtPsiUtil.safeDeparenthesize(cast.left)
        val origin = KtPsiUtil.safeDeparenthesize(operand.stableOrigin(bindingContext))
        val declared = listOfNotNull(valueType(operand, origin))
        val reference = operand as? KtNameReferenceExpression ?: return declared
        return declared + reference.checkedTypes()
    }

    fun couldBeNull(types: List<KotlinType>): Boolean =
        types.all { ErrorUtils.containsErrorType(it) || TypeUtils.isNullableType(it) }

    // Detekt's binding context can omit smart casts that the compiler did not need to type-check an explicit cast.
    // An immutable local or parameter retains its type through a containing branch or an exiting guard.
    private fun KtNameReferenceExpression.checkedTypes(): List<KotlinType> {
        val variable = referencedVariable(bindingContext)?.takeUnless { it.isVar } ?: return emptyList()
        val property = DescriptorToSourceUtils.descriptorToDeclaration(variable) as? KtProperty
        val isStableLocal = property?.isLocal == true && !property.hasDelegate()
        return if (variable is ValueParameterDescriptor || isStableLocal) {
            checkedTypes(this, variable.original)
        } else {
            emptyList()
        }
    }

    private fun checkedTypes(reference: KtNameReferenceExpression, variable: DeclarationDescriptor): List<KotlinType> =
        reference.parents.flatMap { parent ->
            when (parent) {
                is KtIfExpression -> sequenceOf(parent.checkedTypeInBranch(reference, variable)).filterNotNull()
                is KtBlockExpression -> parent.statements.asSequence()
                    .takeWhile { it.textRange.endOffset <= reference.textOffset }
                    .filterIsInstance<KtIfExpression>()
                    .mapNotNull { it.checkedTypeAfterExit(variable) }
                else -> emptySequence()
            }
        }.toList()

    private fun KtIfExpression.checkedTypeInBranch(
        reference: KtNameReferenceExpression,
        variable: DeclarationDescriptor,
    ): KotlinType? = when {
        then?.isAncestor(reference) == true -> checkedType(variable, conditionHolds = true)
        `else`?.isAncestor(reference) == true -> checkedType(variable, conditionHolds = false)
        else -> null
    }

    private fun KtIfExpression.checkedTypeAfterExit(variable: DeclarationDescriptor): KotlinType? = when {
        then.exitsBlock() -> checkedType(variable, conditionHolds = false)
        `else`.exitsBlock() -> checkedType(variable, conditionHolds = true)
        else -> null
    }

    private fun KtIfExpression.checkedType(variable: DeclarationDescriptor, conditionHolds: Boolean): KotlinType? {
        val check = KtPsiUtil.deparenthesize(condition) as? KtIsExpression ?: return null
        val name = KtPsiUtil.deparenthesize(check.leftHandSide) as? KtNameReferenceExpression
        val checked = name?.referencedVariable(bindingContext)?.original
        return check.typeReference?.takeIf { check.isNegated != conditionHolds && checked == variable }
            ?.let { bindingContext[BindingContext.TYPE, it] }
    }

    private fun KtExpression?.exitsBlock(): Boolean {
        val last = if (this is KtBlockExpression) statements.lastOrNull() else this
        return last is KtReturnExpression || last is KtThrowExpression
    }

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
            expectedClass.componentClass() in actualClass.componentAncestry()
    }

    fun arrayComponentsDisjoint(sources: List<KotlinType>, target: KotlinType?): Boolean =
        target != null && sources.any { arrayComponentsDisjoint(it, target) }

    private fun arrayComponentsDisjoint(source: KotlinType, target: KotlinType): Boolean {
        val actual = source.takeIf(KotlinBuiltIns::isArray)?.arrayComponent()
        val expected = target.takeIf(KotlinBuiltIns::isArray)?.arrayComponent()
        if (actual == null || expected == null) return false
        return if (KotlinBuiltIns.isArray(actual) && KotlinBuiltIns.isArray(expected)) {
            arrayComponentsDisjoint(actual, expected)
        } else {
            disjointComponentClasses(actual, expected)
        }
    }

    private fun disjointComponentClasses(actual: KotlinType, expected: KotlinType): Boolean {
        val left = actual.runtimeClass()
        val right = expected.runtimeClass()
        if (left == null || right == null) return false
        val areRelated = left.componentClass() in right.componentAncestry() ||
            right.componentClass() in left.componentAncestry()
        val areBothClasses = left.kind != ClassKind.INTERFACE && right.kind != ClassKind.INTERFACE
        val isEitherFinal = left.modality == Modality.FINAL || right.modality == Modality.FINAL
        return !areRelated && (isEitherFinal || areBothClasses)
    }

    private fun KotlinType.runtimeClass(): ClassDescriptor? =
        (constructor.declarationDescriptor as? ClassDescriptor)?.takeUnless(ErrorUtils::isError)

    private fun KotlinType.arrayComponent(): KotlinType? = arguments.singleOrNull()
        ?.takeUnless { it.isStarProjection || it.projectionKind == Variance.IN_VARIANCE }
        ?.type
}

@Suppress("AvoidMutableCollections")
internal class ReceiverCasts(
    private val context: BindingContext,
    private val castTypes: ReceiverCastTypes,
    private val isLocalClass: (ClassDescriptor) -> Boolean,
    private val exposedReceivers: (List<ClassDescriptor>) -> List<ReceiverCandidate>,
    private val classSupertypes: (ClassDescriptor) -> Set<ClassDescriptor>,
) {
    private val unresolvedAncestry = mutableMapOf<ClassDescriptor, Boolean>()
    private val runtimeAncestry = mutableMapOf<ClassDescriptor, Set<ClassDescriptor>>()

    // Local candidates are exact instances. An external candidate can also stand for an exposed subtype.
    fun resolve(cast: KtBinaryExpressionWithTypeRHS, operands: ReceiverResolution): ReceiverResolution {
        val type = cast.right?.let { context[BindingContext.TYPE, it] } ?: context.getType(cast)
        val allBounds = type.receiverBounds()
        val targets = allBounds.filterNot(ErrorUtils::isError)
        val isUnresolved = targets.isEmpty() || targets.size != allBounds.size || type?.isError == true
        val sources = castTypes.atCast(cast)
        val isSafe = cast.operationReference.getReferencedNameElementType() == KtTokens.AS_SAFE
        val target = CastTarget(type = type, bounds = targets, isUnresolved = isUnresolved, isSafe = isSafe)
        val isNullAccepted = isSafe || isUnresolved || type?.let(TypeUtils::isNullableType) == true
        val isNullPreserved = isNullAccepted && castTypes.couldBeNull(sources)
        val passthrough = NO_RECEIVER_VALUE.copy(
            nullPaths = operands.nullPaths.takeIf { isNullPreserved }.orEmpty(),
        )
        val outcomes = operands.candidates.map { operand ->
            castCandidate(operand, target, sources)
        }
        val isStaticMatch = operands.unknownPaths.isNotEmpty() && ReceiverRuntimeTypes.guarantees(sources, type)
        val unknownOutcomes = operands.unknownPaths.map { castUnknown(it, target, isStaticMatch) }
        return (outcomes + unknownOutcomes + passthrough).mergeReceivers()
    }

    private data class CastTarget(
        val type: KotlinType?,
        val bounds: List<ClassDescriptor>,
        val isUnresolved: Boolean,
        val isSafe: Boolean,
    )

    private fun castUnknown(
        path: UnknownReceiverPath,
        target: CastTarget,
        isStaticMatch: Boolean,
    ): ReceiverResolution {
        val isImpossible = !target.isUnresolved && path.bounds.any { cannotMeetBounds(it, target.bounds) }
        val isNominal = !target.isUnresolved && ReceiverRuntimeTypes.isNominal(target.type)
        val hasMatchingBounds = isNominal && target.bounds.all { bound ->
            path.bounds.any { bound.runtimeEquivalent() in it.runtimeSupertypes() }
        }
        val isFailurePossible = isImpossible || !isStaticMatch && !hasMatchingBounds
        val success = if (isNominal && path.bounds.isNotEmpty()) {
            path.copy(bounds = path.bounds + target.bounds)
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
        sources: List<KotlinType>,
    ): ReceiverResolution {
        val source = operand.type
        val supertypes = source.runtimeSupertypes()
        val isExact = isLocalClass(source)
        val hasIncompleteAncestry = source.hasUnresolvedSupertype(classSupertypes(source))
        val isNominalMatch = target.bounds.all { it.runtimeEquivalent() in supertypes }
        val failure = listOf(operand.prerequisites).takeIf { target.isSafe }.orEmpty()
        val isNominalMismatch = !isNominalMatch && cannotMeetBounds(
            source = source,
            targets = target.bounds,
            isExact = isExact,
            isUnresolved = target.isUnresolved,
        )
        if (isNominalMismatch || ReceiverRuntimeTypes.arrayComponentsDisjoint(sources, target.type)) {
            return NO_RECEIVER_VALUE.copy(nullPaths = failure)
        }
        val isGuaranteed = castIsGuaranteed(
            operand = source,
            target = target,
            sources = sources,
            isNominalMatch = isNominalMatch,
        )
        val possible = if (isNominalMatch || isExact) {
            listOf(operand)
        } else {
            narrowedCastReceivers(
                operand = operand,
                source = source,
                targets = target.bounds,
                hasIncompleteType = target.isUnresolved || hasIncompleteAncestry,
                isGuaranteed = isGuaranteed,
            )
        }
        return ReceiverResolution(
            possible,
            nullPaths = failure.takeUnless { isGuaranteed }.orEmpty(),
            unknownPaths = listOf(UnknownReceiverPath(operand.prerequisites)).takeIf { possible.isEmpty() }.orEmpty(),
        )
    }

    private fun narrowedCastReceivers(
        operand: ReceiverCandidate,
        source: ClassDescriptor,
        targets: List<ClassDescriptor>,
        hasIncompleteType: Boolean,
        isGuaranteed: Boolean,
    ): List<ReceiverCandidate> {
        val sourceClass = source.runtimeEquivalent()
        val narrowed = exposedReceivers(targets).filter { sourceClass in it.type.runtimeSupertypes() }
            .map { it.copy(prerequisites = (it.prerequisites + operand.prerequisites).distinct()) }
        return if (hasIncompleteType || isGuaranteed && narrowed.isEmpty()) {
            (narrowed + operand).distinct()
        } else {
            narrowed
        }
    }

    private fun castIsGuaranteed(
        operand: ClassDescriptor,
        target: CastTarget,
        sources: List<KotlinType>,
        isNominalMatch: Boolean,
    ): Boolean {
        if (target.isUnresolved) return false
        val isRuntimeMatch = ReceiverRuntimeTypes.guarantees(sources, target.type)
        val isNominal = ReceiverRuntimeTypes.isNominal(target.type)
        return isRuntimeMatch || isNominal && (isNominalMatch || operand.sealedReceiversMatch(target.bounds))
    }

    fun ClassDescriptor.runtimeSupertypes(): Set<ClassDescriptor> =
        runtimeAncestry.getOrPut(original) { original.castSupertypes(classSupertypes) }

    private fun ClassDescriptor.sealedReceiversMatch(bounds: List<ClassDescriptor>): Boolean =
        modality == Modality.SEALED && sealedSubclasses.isNotEmpty() && sealedSubclasses.all { subtype ->
            val parents = subtype.runtimeSupertypes()
            bounds.all { it.runtimeEquivalent() in parents } || subtype.sealedReceiversMatch(bounds)
        }

    fun cannotMeetBounds(
        source: ClassDescriptor,
        targets: List<ClassDescriptor>,
        isExact: Boolean = false,
        isUnresolved: Boolean = false,
    ): Boolean {
        val ancestry = source.runtimeSupertypes()
        val hasIncompleteAncestry = source.hasUnresolvedSupertype(classSupertypes(source))
        return targets.any { target ->
            target.runtimeEquivalent() !in ancestry && if (isExact) {
                !hasIncompleteAncestry && !isUnresolved || target.modality == Modality.FINAL
            } else {
                !hasIncompleteAncestry && source.isDisjointFrom(target)
            }
        }
    }

    private fun ClassDescriptor.isDisjointFrom(other: ClassDescriptor): Boolean {
        if (other.runtimeEquivalent() in runtimeSupertypes() || runtimeEquivalent() in other.runtimeSupertypes()) {
            return false
        }
        return modality == Modality.FINAL ||
            !other.hasUnresolvedSupertype(classSupertypes(other)) &&
            (other.modality == Modality.FINAL || kind != ClassKind.INTERFACE && other.kind != ClassKind.INTERFACE)
    }

    // K1 drops unresolved supertypes from the descriptor, but leaves their error types in the source list.
    private fun ClassDescriptor.hasUnresolvedSupertype(supertypes: Set<ClassDescriptor>): Boolean =
        unresolvedAncestry.getOrPut(this) {
            supertypes.any { type ->
                val declaration = DescriptorToSourceUtils.descriptorToDeclaration(type) as? KtClassOrObject
                declaration?.superTypeListEntries.orEmpty().any { entry ->
                    entry.typeReference?.let { context[BindingContext.TYPE, it] }?.isError == true
                }
            }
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
    val declared = supertypes(original)
    val pending = ArrayDeque(declared)
    val visited = mutableSetOf<ClassDescriptor>()
    return buildSet {
        while (pending.isNotEmpty()) {
            val ancestor = pending.removeFirst().original.readOnlyUnlessIn(declared)
            // Both descriptors can contribute ancestry even when they match the same runtime class.
            if (!visited.add(ancestor)) continue
            val equivalent = ancestor.runtimeEquivalent()
            add(equivalent)
            val counterpart = if (equivalent != ancestor) equivalent else ancestor.jvmClass()
            if (counterpart != null && counterpart !in visited) {
                pending.addAll(supertypes(counterpart))
            }
        }
    }
}

// The JDK class that a Kotlin builtin compiles to, such as `java.lang.Integer` for `Int`.
private fun ClassDescriptor.jvmClass(): ClassDescriptor? =
    JavaToKotlinClassMap.mapKotlinToJava(fqNameUnsafe)?.let(module::findClassAcrossModuleDependencies)?.original

// A mutable collection type that a class does not inherit itself is the read-only type in its runtime ancestry.
private fun ClassDescriptor.readOnlyUnlessIn(declared: Set<ClassDescriptor>): ClassDescriptor =
    takeIf { it in declared } ?: readOnlyCollection() ?: this

// The read-only builtin of a mutable collection type, such as `List` for `MutableList`.
private fun ClassDescriptor.readOnlyCollection(): ClassDescriptor? =
    JavaToKotlinClassMap.mutableToReadOnly(fqNameUnsafe)?.let { builtIns.getBuiltInClassByFqName(it).original }

// A JVM array checks only its component class, and a mutable collection type compiles to the same JDK interface as its
// read-only type.
private fun ClassDescriptor.componentClass(): ClassDescriptor =
    runtimeEquivalent().let { it.readOnlyCollection() ?: it }

private fun ClassDescriptor.componentAncestry(): Set<ClassDescriptor> =
    castSupertypes().map { it.componentClass() }.toSet()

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
