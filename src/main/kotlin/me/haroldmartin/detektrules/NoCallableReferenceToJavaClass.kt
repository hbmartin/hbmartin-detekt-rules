package me.haroldmartin.detektrules

import dev.detekt.api.Config
import dev.detekt.api.Entity
import dev.detekt.api.Finding
import dev.detekt.api.RequiresAnalysisApi
import dev.detekt.api.Rule
import org.jetbrains.kotlin.analysis.api.KaSession
import org.jetbrains.kotlin.analysis.api.types.KaFunctionType
import org.jetbrains.kotlin.psi.KtCallableReferenceExpression

/**
 * Reports `Foo::javaClass` and `foo::javaClass`. These are references to the `javaClass` extension
 * property, not classes, so `Foo::javaClass.name` is the string `"javaClass"` rather than the name
 * of the class. The class is `Foo::class.java`, and an object's class is `foo.javaClass`.
 *
 * A reference is not reported where a function or a Java functional interface is expected, as in
 * `items.map(Any::javaClass)`, since there it is called on each item. A member that a class declares
 * under the name `javaClass` is not reported.
 *
 * The Kotlin 2.5 compiler warns about `::javaClass` itself and says that it becomes an error in
 * language version 2.6, so this rule is for projects that compile with an older Kotlin.
 *
 * <noncompliant>
 * val logger = LoggerFactory.getLogger(Foo::javaClass.name)
 * </noncompliant>
 *
 * <compliant>
 * val logger = LoggerFactory.getLogger(Foo::class.java.name)
 * val classes = items.map(Any::javaClass)
 * </compliant>
 */
class NoCallableReferenceToJavaClass(config: Config) :
    Rule(
        config,
        "`Foo::javaClass` is a reference to the javaClass property, not a class. " +
            "Use Foo::class.java, or foo.javaClass for an object's class.",
    ),
    RequiresAnalysisApi {
    override fun visitCallableReferenceExpression(expression: KtCallableReferenceExpression) {
        super.visitCallableReferenceExpression(expression)
        val isMistaken = analyzeWithSession(expression) {
            resolvedCallable(expression)?.fqNameString == JAVA_CLASS_FQ_NAME && !isUsedAsFunction(expression)
        }
        if (isMistaken) {
            report(
                Finding(
                    entity = Entity.from(expression),
                    message = "`${expression.text}` is a reference to the javaClass property. " +
                        "Use ::class.java for a class, or .javaClass for an object's class",
                ),
            )
        }
    }
}

// Whether the reference stands where a Kotlin function type or a Java functional interface is expected.
private fun KaSession.isUsedAsFunction(reference: KtCallableReferenceExpression): Boolean {
    val expected = reference.expectedType
    return expected is KaFunctionType || expected?.isFunctionalInterface == true
}

private const val JAVA_CLASS_FQ_NAME = "kotlin.jvm.javaClass"
