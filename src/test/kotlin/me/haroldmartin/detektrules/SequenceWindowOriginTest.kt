package me.haroldmartin.detektrules

import dev.detekt.test.TestConfig
import dev.detekt.test.junit.KotlinCoreEnvironmentTest
import dev.detekt.test.lintWithContext
import dev.detekt.test.utils.KotlinEnvironmentContainer
import io.kotest.matchers.shouldBe
import org.jetbrains.kotlin.psi.KtParameter
import org.junit.jupiter.api.Disabled
import org.junit.jupiter.api.Test

@Disabled(NEEDS_FLOW_ANALYSIS)
@KotlinCoreEnvironmentTest
internal class SequenceWindowOriginTest(private val env: KotlinEnvironmentContainer) {
    @Test
    fun `hook reports follow copy positions and receivers through full and partial windows`() {
        val names = AvoidMutableCollections(TestConfig("allowPrivateAndLocal" to true))
            .lintWithContext(
                env,
                """
                class HookOwner<T, H>(var handler: T? = null, var exposed: H? = null)

                open class Ordered {
                    val handlers: List<(Unit) -> Unit> = listOf({ first() }, { second() })
                    protected open fun first() {}
                    protected open fun second() {}
                    fun enter() { this.handlers.toMutableList().asSequence().take(1).forEach { it(Unit) } }
                }
                fun ordered() = HookOwner<(MutableList<Int>) -> Unit, Ordered>().apply {
                    exposed = object : Ordered() {
                        override fun first() { handler = { firstInCopy: MutableList<Int> -> firstInCopy.clear() } }
                        override fun second() { handler = { laterInCopy: MutableList<Int> -> laterInCopy.clear() } }
                    }
                }

                open class Hook {
                    val handlers: List<(Unit) -> Unit> = listOf({ perform() })
                    protected open fun perform() {}
                }
                open class Inherited : Hook() {
                    fun enter() { this.handlers.asSequence().chunked(2).flatten().toList().forEach { it(Unit) } }
                }
                fun inherited() = HookOwner<(MutableList<Int>) -> Unit, Inherited>().apply {
                    exposed = object : Inherited() {
                        override fun perform() {
                            handler = { inheritedSelf: MutableList<Int> -> inheritedSelf.clear() }
                        }
                    }
                }

                open class DistinctReceiver {
                    val handlers: List<(Unit) -> Unit> = listOf({ first() }, { second() })
                    val one: List<(Unit) -> Unit> = listOf({ second() })
                    protected open fun first() {}
                    protected open fun second() {}
                    fun enter() {
                        DistinctReceiver().handlers.asSequence().chunked(2).flatten().toList().forEach { it(Unit) }
                        DistinctReceiver().one.asSequence().chunked(2).flatten().toList().forEach { it(Unit) }
                    }
                }
                fun foreign() = HookOwner<(MutableList<Int>) -> Unit, DistinctReceiver>().apply {
                    exposed = object : DistinctReceiver() {
                        override fun first() { handler = { foreignFull: MutableList<Int> -> foreignFull.clear() } }
                        override fun second() {
                            handler = { foreignPartial: MutableList<Int> -> foreignPartial.clear() }
                        }
                    }
                }
                """.trimIndent(),
            )
            .mapNotNull { (it.entity.ktElement.parent as? KtParameter)?.name }
        names shouldBe listOf("firstInCopy", "inheritedSelf")
    }
}
