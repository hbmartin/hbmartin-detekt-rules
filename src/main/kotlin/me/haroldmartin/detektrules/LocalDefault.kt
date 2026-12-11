package me.haroldmartin.detektrules

import org.jetbrains.kotlin.com.intellij.psi.PsiFile
import org.jetbrains.kotlin.descriptors.CallableDescriptor
import org.jetbrains.kotlin.descriptors.ValueParameterDescriptor
import org.jetbrains.kotlin.psi.KtExpression
import org.jetbrains.kotlin.psi.KtParameter
import org.jetbrains.kotlin.resolve.DescriptorToSourceUtils
import org.jetbrains.kotlin.resolve.DescriptorUtils
import org.jetbrains.kotlin.resolve.calls.model.DefaultValueArgument
import org.jetbrains.kotlin.resolve.calls.model.ResolvedCall

internal data class LocalDefault(val owner: CallableDescriptor, val expression: KtExpression)

// At a resolved call, only the defaults of omitted arguments run.
internal fun ResolvedCall<*>.omittedDefaults(file: PsiFile): List<LocalDefault> =
    valueArguments.filterValues { it is DefaultValueArgument }.keys.mapNotNull { it.localDefault(file) }

// Through a function value any parameter with a default may be omitted by the eventual caller.
internal fun CallableDescriptor.localDefaults(file: PsiFile): List<LocalDefault> =
    valueParameters.mapNotNull { it.localDefault(file) }

private fun ValueParameterDescriptor.localDefault(file: PsiFile): LocalDefault? {
    val declaring = original.defaultDeclaration()
    val owner = declaring?.run { containingDeclaration.original }
    val source = declaring?.let(DescriptorToSourceUtils::descriptorToDeclaration) as? KtParameter
    val expression = source?.defaultValue?.takeIf { source.containingFile == file }
    return if (owner != null && expression != null && DescriptorUtils.isLocal(owner)) {
        LocalDefault(owner, expression)
    } else {
        null
    }
}

// A legal override inherits at most one default per parameter, possibly through a different branch than its body.
@Suppress("AvoidMutableCollections")
private fun ValueParameterDescriptor.defaultDeclaration(): ValueParameterDescriptor? {
    val pending = ArrayDeque(listOf(this))
    val visited = mutableSetOf<ValueParameterDescriptor>()
    while (pending.isNotEmpty()) {
        val parameter = pending.removeLast()
        if (!visited.add(parameter)) continue
        if (parameter.declaresDefaultValue()) return parameter
        pending.addAll(parameter.overriddenDescriptors.map { it.original })
    }
    return null
}
