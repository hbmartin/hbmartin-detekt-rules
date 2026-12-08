package me.haroldmartin.detektrules

import io.github.detekt.test.utils.compileContentForTest
import io.gitlab.arturbosch.detekt.rules.KotlinCoreEnvironmentTest
import io.gitlab.arturbosch.detekt.test.TestConfig
import io.gitlab.arturbosch.detekt.test.compileAndLintWithContext
import io.gitlab.arturbosch.detekt.test.getContextForPaths
import io.kotest.matchers.shouldBe
import org.jetbrains.kotlin.cli.jvm.compiler.KotlinCoreEnvironment
import org.jetbrains.kotlin.psi.KtParameter
import org.jetbrains.kotlin.psi.KtProperty
import org.jetbrains.kotlin.psi.psiUtil.collectDescendantsOfType
import org.junit.jupiter.api.Test

@KotlinCoreEnvironmentTest
internal class SequenceWindowOriginTest(private val env: KotlinCoreEnvironment) {
    @Test
    fun `capture keeps exact copy positions and their receiver`() {
        val values = collect(
            """
            open class Hooks {
                val handlers = listOf(::first, ::second)
                fun first() = Unit
                fun second() = Unit
                fun inspect(other: Hooks) {
                    val copy = other.handlers.toMutableList()
                    val prefix = other.handlers.toMutableList().asSequence().take(1)
                }
            }
            """,
            "copy",
            "prefix",
        )
        values.getValue("copy").ordered?.map { it.text } shouldBe listOf("::first", "::second")
        values.getValue("prefix").expressions.map { it.text } shouldBe listOf("::first")
        values.getValue("prefix").receiverReads() shouldBe mapOf("::first" to setOf("other.handlers"))
    }

    @Test
    fun `full partial and flattened windows retain each captured receiver`() {
        val values = collect(
            """
            class Hooks {
                val left = listOf(::first)
                val right = listOf(::second)
                val chunks = sequenceOf(::first).chunked(2)
                fun first() = Unit
                fun second() = Unit
                fun inspect(other: Hooks) {
                    val source = other.left.asSequence() + this.right.asSequence()
                    val full = source.chunked(2).toList()
                    val partial = source.chunked(3).toList()
                    val flattened = source.chunked(2).flatten().toList()
                    val flattenedPartial = source.chunked(3).flatten().toList()
                    val reordered = source.shuffled().chunked(2).flatten().toList()
                    val capturedGroup = other.chunks.flatten().toList()
                    val indexed = other.left.asSequence().withIndex().toList()
                    val zipped = other.left.asSequence().zip(sequenceOf(7)).toList()
                }
            }
            """,
            "full",
            "partial",
            "flattened",
            "flattenedPartial",
            "reordered",
            "capturedGroup",
            "indexed",
            "zipped",
        )
        val expected = mapOf("::first" to setOf("other.left"), "::second" to setOf("this.right"))
        listOf("full", "partial", "flattened", "flattenedPartial", "reordered").forEach { name ->
            values.getValue(name).receiverReads() shouldBe expected
        }
        values.getValue("full").nestedExpressions.map { it.text }.toSet() shouldBe expected.keys
        values.getValue("partial").nestedExpressions.map { it.text }.toSet() shouldBe expected.keys
        values.getValue("flattened").expressions.map { it.text }.toSet() shouldBe expected.keys
        values.getValue("flattenedPartial").expressions.map { it.text }.toSet() shouldBe expected.keys
        values.getValue("indexed").nestedExpressions.map { it.text } shouldBe listOf("::first")
        values.getValue("zipped").nestedExpressions.map { it.text }.toSet() shouldBe setOf("::first", "7")
        values.getValue("indexed").receiverReads() shouldBe mapOf("::first" to setOf("other.left"))
        values.getValue("zipped").receiverReads() shouldBe mapOf("::first" to setOf("other.left"))
        values.getValue("capturedGroup").receiverReads() shouldBe mapOf("::first" to setOf("other.chunks"))
    }

    @Test
    fun `same expression keeps direct and captured alternatives in group order`() {
        val values = collect(
            """
            fun callback() = Unit
            val callbacks = sequenceOf(::callback)

            class Hooks {
                val captured = callbacks
                fun inspect(other: Hooks) {
                    val mixed = callbacks + other.captured
                    val exact = mixed.chunked(2).flatten().toList()
                    val buffered = mixed.chunked(3).toList()
                    val widened = mixed.chunked(33).flatten().toList()
                    val bufferedWidened = mixed.chunked(33).toList()
                    val directPrefix = mixed.chunked(2).flatten().take(1).toList()
                    val capturedPrefix = (other.captured + callbacks).chunked(2).flatten().take(1).toList()
                }
            }
            """,
            "exact",
            "buffered",
            "widened",
            "bufferedWidened",
            "directPrefix",
            "capturedPrefix",
        )
        val both = mapOf("::callback" to setOf("other.captured", null))
        listOf("exact", "buffered", "widened", "bufferedWidened").forEach { name ->
            values.getValue(name).receiverReads() shouldBe both
        }
        values.getValue("directPrefix").expressions.map { it.text } shouldBe listOf("::callback")
        values.getValue("directPrefix").receiverReads() shouldBe emptyMap()
        values.getValue("capturedPrefix").receiverReads() shouldBe mapOf("::callback" to setOf("other.captured"))
    }

    @Test
    fun `hook reports follow copy positions and receivers through full and partial windows`() {
        val names = AvoidMutableCollections(TestConfig("allowPrivateAndLocal" to "true"))
            .compileAndLintWithContext(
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
            .mapNotNull { (it.entity.ktElement?.parent as? KtParameter)?.name }
        names shouldBe listOf("firstInCopy", "inheritedSelf")
    }

    private fun collect(source: String, vararg names: String): Map<String, MaterializedSequenceValues> {
        val file = compileContentForTest(source.trimIndent())
        val context = env.getContextForPaths(listOf(file))
        val sources = CallbackSources(context, CallbackSchedules(), hasHookOrigins = true) {
            it.stableInitializer(context)?.let(::listOf)
        }
        val declarations = file.collectDescendantsOfType<KtProperty>().associateBy { it.name }
        return names.associateWith { name ->
            sources.collectionValues(checkNotNull(declarations.getValue(name).initializer))
        }
    }

    private fun MaterializedSequenceValues.receiverReads(): Map<String, Set<String?>> =
        origins.receiverReads.entries.associate { (expression, reads) ->
            expression.text to reads.map { it?.parent?.text }.toSet()
        }
}
