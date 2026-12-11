package me.haroldmartin.detektrules

import org.jetbrains.kotlin.com.intellij.psi.PsiFile
import org.jetbrains.kotlin.descriptors.ValueParameterDescriptor
import org.jetbrains.kotlin.psi.KtExpression
import org.jetbrains.kotlin.psi.KtParameter
import org.jetbrains.kotlin.resolve.DescriptorToSourceUtils
import org.jetbrains.kotlin.resolve.DescriptorUtils
import org.jetbrains.kotlin.resolve.calls.model.DefaultValueArgument
import org.jetbrains.kotlin.resolve.calls.model.ResolvedCall

// The default values a call evaluates for the parameters it leaves out. An override takes its defaults from the member
// that declares them. Only local declarations in the file are returned, because only they can see a local receiver.
internal fun ResolvedCall<*>.omittedDefaults(file: PsiFile): List<KtExpression> =
    valueArguments.filterValues { it is DefaultValueArgument }.keys.mapNotNull { parameter ->
        val declaring = parameter.original.defaultDeclaration()
        val source = declaring?.let(DescriptorToSourceUtils::descriptorToDeclaration) as? KtParameter
        val isLocal = declaring != null && DescriptorUtils.isLocal(declaring.containingDeclaration)
        source?.defaultValue?.takeIf { isLocal && source.containingFile == file }
    }

// The parameter that declares the default an override inherits.
private fun ValueParameterDescriptor.defaultDeclaration(): ValueParameterDescriptor? {
    val chain = generateSequence(this) { current ->
        current.overriddenDescriptors.firstOrNull()?.original.takeUnless { current.declaresDefaultValue() }
    }
    return chain.take(MAX_OVERRIDE_DEPTH).lastOrNull()?.takeIf { it.declaresDefaultValue() }
}

private const val MAX_OVERRIDE_DEPTH = 64
