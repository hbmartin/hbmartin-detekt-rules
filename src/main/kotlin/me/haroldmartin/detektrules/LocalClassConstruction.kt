package me.haroldmartin.detektrules

import org.jetbrains.kotlin.com.intellij.psi.PsiFile
import org.jetbrains.kotlin.descriptors.ClassConstructorDescriptor
import org.jetbrains.kotlin.psi.KtClass
import org.jetbrains.kotlin.psi.KtConstructor
import org.jetbrains.kotlin.psi.KtExpression
import org.jetbrains.kotlin.psi.KtSecondaryConstructor
import org.jetbrains.kotlin.resolve.BindingContext
import org.jetbrains.kotlin.resolve.DescriptorToSourceUtils
import org.jetbrains.kotlin.resolve.calls.model.ResolvedCall

// The code that constructing a local class of this file runs. The class itself stands for its property initializers,
// init blocks and supertype list. The chosen constructor adds the defaults it leaves out, its delegation and its body.
internal class LocalClassConstruction(private val bindingContext: BindingContext, private val file: PsiFile) {
    // Code that constructing through this call runs. Empty unless the call constructs a local class of this file.
    fun code(call: ResolvedCall<*>): List<KtExpression> {
        val constructor = call.resultingDescriptor.original as? ClassConstructorDescriptor
        return constructor?.let { code(it, call.omittedDefaults(file), depth = 0) }.orEmpty()
    }

    // A reference can construct without any of the arguments that have defaults, so all of them may run.
    fun code(constructor: ClassConstructorDescriptor): List<KtExpression> {
        val declaration = DescriptorToSourceUtils.descriptorToDeclaration(constructor.original) as? KtConstructor<*>
        val defaults = declaration?.valueParameters.orEmpty().mapNotNull { it.defaultValue }
        return code(constructor.original, defaults, depth = 0)
    }

    // Whether this constructor builds a local class declared in this file.
    fun isLocal(constructor: ClassConstructorDescriptor): Boolean = localClass(constructor) != null

    private fun localClass(constructor: ClassConstructorDescriptor): KtClass? =
        (DescriptorToSourceUtils.descriptorToDeclaration(constructor.constructedClass) as? KtClass)
            ?.takeIf { it.isLocal && it.containingFile == file }

    // A secondary constructor runs its delegation's arguments and target before its own body.
    private fun code(
        constructor: ClassConstructorDescriptor,
        defaults: List<KtExpression>,
        depth: Int,
    ): List<KtExpression> {
        val declaration = localClass(constructor)
        val secondary = DescriptorToSourceUtils.descriptorToDeclaration(constructor) as? KtSecondaryConstructor
        val delegation = secondary?.run {
            val arguments = getDelegationCall().valueArguments.mapNotNull { it.getArgumentExpression() }
            arguments + delegatedCode(constructor, depth) + listOfNotNull(bodyExpression)
        }
        val code = listOfNotNull(declaration) + defaults + delegation.orEmpty()
        return code.takeIf { declaration != null }.orEmpty().distinct()
    }

    // The constructor a secondary constructor delegates to, explicitly or implicitly, with the defaults it leaves out.
    private fun delegatedCode(constructor: ClassConstructorDescriptor, depth: Int): List<KtExpression> {
        val delegation = bindingContext[BindingContext.CONSTRUCTOR_RESOLVED_DELEGATION_CALL, constructor]
            ?.takeIf { depth < MAX_DELEGATIONS }
        val target = delegation?.run { resultingDescriptor.original } as? ClassConstructorDescriptor
        return if (delegation == null || target == null) {
            emptyList()
        } else {
            code(target, delegation.omittedDefaults(file), depth + 1)
        }
    }
}

private const val MAX_DELEGATIONS = 64
