package me.haroldmartin.detektrules

import dev.detekt.api.Config
import dev.detekt.api.Entity
import dev.detekt.api.Finding
import dev.detekt.api.RequiresAnalysisApi
import dev.detekt.api.Rule
import org.jetbrains.kotlin.analysis.api.KaSession
import org.jetbrains.kotlin.psi.KtExpression
import org.jetbrains.kotlin.psi.KtFile
import org.jetbrains.kotlin.psi.KtNameReferenceExpression
import org.jetbrains.kotlin.psi.KtProperty
import org.jetbrains.kotlin.psi.KtQualifiedExpression
import org.jetbrains.kotlin.psi.psiUtil.collectDescendantsOfType
import org.jetbrains.kotlin.psi.psiUtil.isPrivate

/**
 * Reports a private `MutableStateFlow` that is created here and used only for `value` reads and
 * writes. Passing the flow elsewhere, exposing a read-only view or using atomic updates leaves it
 * alone. A plain variable is appropriate only when the state is confined to one thread.
 *
 * <noncompliant>
 * private val lastStart = MutableStateFlow(0)
 * fun record(start: Int) { lastStart.value = start }
 * </noncompliant>
 *
 * <compliant>
 * private val lastStart = MutableStateFlow(0)
 * val starts = lastStart.asStateFlow()
 * </compliant>
 */
class NoUnobservedMutableStateFlow(config: Config) :
    Rule(config, "A state flow used only for its value suggests that other code observes changes."),
    RequiresAnalysisApi {
    override fun visit(root: KtFile) {
        analyzeWithSession(root) { valueOnlyFlows(root) }.forEach { property ->
            report(
                Finding(
                    entity = Entity.atName(property),
                    message = "`${property.name.orEmpty()}` only uses .value. If no one observes changes, " +
                        "use an atomic for shared state or a permitted private var for thread-confined state.",
                ),
            )
        }
    }
}

// A flow received from a caller may already have observers. Restrict the proof to private storage
// whose initializer creates a fresh flow, and account for reads by symbol rather than spelling.
private fun KaSession.valueOnlyFlows(file: KtFile): List<KtProperty> {
    val candidates = file.collectDescendantsOfType<KtProperty> { property ->
        property.isPrivate() && property.getter == null && property.initializer?.valueCall()?.let { call ->
            resolvedFunction(call)?.fqNameString == "kotlinx.coroutines.flow.MutableStateFlow"
        } == true
    }
    if (candidates.isEmpty()) return emptyList()
    val names = candidates.mapNotNull { it.name }.toSet()
    val uses = file.collectDescendantsOfType<KtNameReferenceExpression> { it.getReferencedName() in names }
        .groupBy { namedVariable(it)?.psi }
    return candidates.filter { property ->
        val references = uses[property].orEmpty()
        references.isNotEmpty() && references.all { it.readsOrWritesValue() }
    }
}

private fun KtNameReferenceExpression.readsOrWritesValue(): Boolean {
    val receiver = generateSequence<KtExpression>(this) { it.outerValueWrapper() }
        .lastOrNull()
    val access = receiver?.parent as? KtQualifiedExpression
    val selector = access?.selectorExpression as? KtNameReferenceExpression
    return access?.receiverExpression == receiver && selector?.getReferencedName() == "value"
}
