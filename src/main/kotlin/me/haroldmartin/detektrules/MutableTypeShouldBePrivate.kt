package me.haroldmartin.detektrules

import io.gitlab.arturbosch.detekt.api.CodeSmell
import io.gitlab.arturbosch.detekt.api.Config
import io.gitlab.arturbosch.detekt.api.Debt
import io.gitlab.arturbosch.detekt.api.Entity
import io.gitlab.arturbosch.detekt.api.Issue
import io.gitlab.arturbosch.detekt.api.Rule
import io.gitlab.arturbosch.detekt.api.Severity
import io.gitlab.arturbosch.detekt.api.config
import io.gitlab.arturbosch.detekt.api.internal.Configuration
import io.gitlab.arturbosch.detekt.api.internal.RequiresTypeResolution
import org.jetbrains.kotlin.descriptors.ClassifierDescriptor
import org.jetbrains.kotlin.descriptors.EffectiveVisibility
import org.jetbrains.kotlin.descriptors.VariableDescriptor
import org.jetbrains.kotlin.descriptors.effectiveVisibility
import org.jetbrains.kotlin.lexer.KtTokens
import org.jetbrains.kotlin.psi.KtNamedDeclaration
import org.jetbrains.kotlin.psi.KtParameter
import org.jetbrains.kotlin.psi.KtProperty
import org.jetbrains.kotlin.resolve.BindingContext
import org.jetbrains.kotlin.resolve.descriptorUtil.fqNameSafe
import org.jetbrains.kotlin.types.KotlinType
import org.jetbrains.kotlin.types.getAbbreviation
import org.jetbrains.kotlin.types.typeUtil.supertypes
import org.jetbrains.kotlin.types.upperIfFlexible

/**
 * Reports properties and `val`/`var` constructor parameters that are visible outside their file or
 * class (public, protected, or internal) whose declared or inferred type is a `Mutable*` type, e.g.
 * `MutableStateFlow` or `MutableList`, or a subtype of one, e.g. `ArrayList`. Mutation by consumers
 * can lead to unexpected behavior, so prefer exposing a read-only type instead, e.g. with
 * `_mutableStateFlow.asStateFlow()`. Local variables, private declarations, overrides (report the
 * overridden declaration instead), and members of private or local classes are not reported. Types
 * matching a regex in `allowedTypes` are permitted.
 *
 * <noncompliant>
 * val state = MutableStateFlow(0)
 * class Cart(val items: MutableList<Item>)
 * </noncompliant>
 *
 * <compliant>
 * private val _state = MutableStateFlow(0)
 * val state = _state.asStateFlow()
 * class Cart(val items: List<Item>)
 * </compliant>
 */
@RequiresTypeResolution
class MutableTypeShouldBePrivate(config: Config) : Rule(config) {
    override val issue = Issue(
        id = javaClass.simpleName,
        severity = Severity.Defect,
        description = "Do not expose as public variables Mutable* types, e.g. MutableStateFlow",
        debt = Debt.FIVE_MINS,
    )

    @Configuration(
        "regexes of types that are allowed to be exposed, matched against the simple or fully qualified name of " +
            "the property's type, its typealias, or (for subtypes such as ArrayList) the Mutable* supertype",
    )
    private val allowedTypes: List<Regex> by config(emptyList<String>()) {
        it.map(String::toRegex)
    }

    override fun visitProperty(property: KtProperty) {
        super.visitProperty(property)
        if (!property.isLocal) {
            reportIfExposedMutable(property, bindingContext[BindingContext.VARIABLE, property])
        }
    }

    override fun visitParameter(parameter: KtParameter) {
        super.visitParameter(parameter)
        if (parameter.hasValOrVar()) {
            reportIfExposedMutable(parameter, bindingContext[BindingContext.PRIMARY_CONSTRUCTOR_PARAMETER, parameter])
        }
    }

    private fun reportIfExposedMutable(declaration: KtNamedDeclaration, descriptor: VariableDescriptor?) {
        val type = descriptor
            ?.takeIf { it.isExposed && !declaration.hasModifier(KtTokens.OVERRIDE_KEYWORD) }
            ?.run { type.upperIfFlexible() }
            ?: return
        if (type.isMutable && !isAllowed(type)) {
            report(
                CodeSmell(
                    issue = issue,
                    entity = Entity.from(declaration),
                    message = "${declaration.name ?: "Property"} should be private since it is a mutable type.",
                ),
            )
        }
    }

    private fun isAllowed(type: KotlinType): Boolean =
        type.allowlistNames().any { name -> allowedTypes.any { it.matches(name) } }
}

private val NOT_EXPOSED = setOf(
    EffectiveVisibility.PrivateInClass,
    EffectiveVisibility.PrivateInFile,
    EffectiveVisibility.Local,
    EffectiveVisibility.Unknown,
)

// Effective visibility also accounts for enclosing declarations, e.g. members of a private class.
private val VariableDescriptor.isExposed: Boolean
    get() = effectiveVisibility() !in NOT_EXPOSED

private val KotlinType.classifier: ClassifierDescriptor?
    get() = constructor.declarationDescriptor

private val ClassifierDescriptor.isMutableNamed: Boolean
    get() = name.asString().startsWith("Mutable")

private fun KotlinType.mutableSupertypes(): List<ClassifierDescriptor> =
    supertypes().mapNotNull { it.classifier }.filter { it.isMutableNamed }

private val KotlinType.isMutable: Boolean
    get() = classifier?.isMutableNamed == true || mutableSupertypes().isNotEmpty()

// The type's own class and typealias always count. The Mutable* supertypes only count when the type itself
// isn't Mutable*, so that allowing e.g. `MutableList` also allows `ArrayList`, but allowing
// `MutableSharedFlow` does not allow `MutableStateFlow`.
private fun KotlinType.allowlistNames(): List<String> {
    val own = listOfNotNull(classifier, getAbbreviation()?.classifier)
    val supertypes = if (classifier?.isMutableNamed == true) emptyList() else mutableSupertypes()
    return (own + supertypes).flatMap { listOf(it.name.asString(), it.fqNameSafe.asString()) }
}
