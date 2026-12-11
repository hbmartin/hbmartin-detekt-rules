package me.haroldmartin.detektrules

import org.jetbrains.kotlin.com.intellij.psi.PsiFile
import org.jetbrains.kotlin.descriptors.ClassConstructorDescriptor
import org.jetbrains.kotlin.descriptors.ClassDescriptor
import org.jetbrains.kotlin.psi.KtClass
import org.jetbrains.kotlin.psi.KtClassLiteralExpression
import org.jetbrains.kotlin.psi.KtElement
import org.jetbrains.kotlin.psi.KtSecondaryConstructor
import org.jetbrains.kotlin.resolve.BindingContext
import org.jetbrains.kotlin.resolve.DescriptorToSourceUtils
import org.jetbrains.kotlin.resolve.calls.model.ResolvedCall
import org.jetbrains.kotlin.types.expressions.DoubleColonLHS

// Code that constructing a local class of this file runs.
internal class LocalClassConstruction(private val bindingContext: BindingContext, private val file: PsiFile) {
    private data class Invocation(val constructor: ClassConstructorDescriptor, val defaults: List<LocalDefault>)

    fun code(call: ResolvedCall<*>): List<KtElement> {
        val constructor = call.resultingDescriptor.original as? ClassConstructorDescriptor
        return constructor?.let { code(it, call.omittedDefaults(file)) }.orEmpty()
    }

    // An unknown caller of a constructor reference may omit any argument with a default.
    fun code(constructor: ClassConstructorDescriptor): List<KtElement> =
        code(constructor.original, constructor.localDefaults(file))

    // Reflection can choose any overload. Its use tells us whether construction is possible at all.
    fun code(literal: KtClassLiteralExpression, reflection: ReflectiveConstruction): List<KtElement> {
        val lhs = literal.receiverExpression?.let { bindingContext[BindingContext.DOUBLE_COLON_LHS, it] }
        val type = (lhs as? DoubleColonLHS.Type)?.type
        val descriptor = type?.run { constructor.declarationDescriptor } as? ClassDescriptor ?: return emptyList()
        val declaration = DescriptorToSourceUtils.descriptorToDeclaration(descriptor) as? KtClass
        val isLocal = declaration?.isLocal == true && declaration.containingFile == file
        return if (isLocal && reflection.mayConstruct(literal)) {
            descriptor.constructors.flatMap(::code).distinct()
        } else {
            emptyList()
        }
    }

    fun isLocal(constructor: ClassConstructorDescriptor): Boolean = localClass(constructor) != null

    private fun localClass(constructor: ClassConstructorDescriptor): KtClass? =
        (DescriptorToSourceUtils.descriptorToDeclaration(constructor.constructedClass) as? KtClass)
            ?.takeIf { it.isLocal && it.containingFile == file }

    // The class stands for its property initializers, init blocks and supertype list. Enter a secondary
    // constructor's arguments as one site, and follow its explicit or implicit delegation separately.
    @Suppress("AvoidMutableCollections")
    private fun code(constructor: ClassConstructorDescriptor, defaults: List<LocalDefault>): List<KtElement> =
        buildSet {
            val visited = mutableSetOf<ClassConstructorDescriptor>()
            val pending = ArrayDeque(listOf(Invocation(constructor, defaults)))
            while (pending.isNotEmpty()) {
                val (current, currentDefaults) = pending.removeLast()
                val declaration = localClass(current)
                if (declaration == null || !visited.add(current)) continue
                add(declaration)
                currentDefaults.mapTo(this) { it.expression }
                val secondary = DescriptorToSourceUtils.descriptorToDeclaration(current) as? KtSecondaryConstructor
                if (secondary != null) {
                    val site = secondary.getDelegationCall()
                    if (site.valueArguments.isNotEmpty()) add(site)
                    secondary.bodyExpression?.let(::add)
                    delegation(current)?.let(pending::addLast)
                }
            }
        }.toList()

    private fun delegation(constructor: ClassConstructorDescriptor): Invocation? {
        val call = bindingContext[BindingContext.CONSTRUCTOR_RESOLVED_DELEGATION_CALL, constructor] ?: return null
        val target = call.resultingDescriptor.original as? ClassConstructorDescriptor
        return target?.let { Invocation(it, call.omittedDefaults(file)) }
    }
}
