package me.haroldmartin.detektrules

import dev.detekt.api.Config
import dev.detekt.api.Entity
import dev.detekt.api.Finding
import dev.detekt.api.Rule
import org.jetbrains.kotlin.psi.KtClass
import org.jetbrains.kotlin.psi.allConstructors

/**
 * Reports `var` parameters in class constructors since mutable state is likely to lead to bugs.
 * Prefer `val` and create modified copies as needed, e.g. with a data class `copy`.
 *
 * <noncompliant>
 * class Thing(var name: String)
 * </noncompliant>
 *
 * <compliant>
 * class Thing(val name: String)
 * </compliant>
 */
class NoVarsInConstructor(config: Config) :
    Rule(
        config,
        "Do not use `var`s in a class constructor.",
    ) {
    override fun visitClass(klass: KtClass) {
        super.visitClass(klass)
        klass.allConstructors.forEach { constructor ->
            constructor.valueParameters.forEach { parameter ->
                if (parameter.isMutable) {
                    report(
                        Finding(
                            entity = Entity.from(constructor),
                            message = "Disallowed `var` parameter ${parameter.text} in constructor for " +
                                "${klass.nameIdentifier?.text ?: "<no name provided>"}, please make it a val.",
                        ),
                    )
                }
            }
        }
    }
}
