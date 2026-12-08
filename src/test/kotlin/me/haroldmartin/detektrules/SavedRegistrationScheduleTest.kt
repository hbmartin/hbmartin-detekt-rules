package me.haroldmartin.detektrules

import io.github.detekt.test.utils.compileContentForTest
import io.gitlab.arturbosch.detekt.rules.KotlinCoreEnvironmentTest
import io.gitlab.arturbosch.detekt.test.getContextForPaths
import io.kotest.assertions.assertSoftly
import io.kotest.matchers.shouldBe
import org.jetbrains.kotlin.cli.jvm.compiler.KotlinCoreEnvironment
import org.jetbrains.kotlin.config.languageVersionSettings
import org.jetbrains.kotlin.psi.KtCallExpression
import org.jetbrains.kotlin.psi.KtNameReferenceExpression
import org.jetbrains.kotlin.psi.KtParameter
import org.jetbrains.kotlin.psi.psiUtil.collectDescendantsOfType
import org.junit.jupiter.api.Test

@KotlinCoreEnvironmentTest
internal class SavedRegistrationScheduleTest(private val env: KotlinCoreEnvironment) {
    @Test
    fun `executes the saved reader with only its current registry writer`() {
        val code = """
            class Registry(var writer: (Int) -> Unit = {}) {
                var action: (Int) -> Unit = { defaultAction -> println(defaultAction) }
            }
            val useWriter: Registry.() -> Unit = { writer(0) }
            fun configure() {
                Registry().apply {
                    writer = { action = { first -> println(first) } }
                    apply(useWriter)
                    action(0)
                }
                Registry().apply {
                    writer = { action = { second -> println(second) } }
                    apply(useWriter)
                    action(0)
                }
            }
        """.trimIndent()
        val file = compileContentForTest(code)
        val context = env.getContextForPaths(listOf(file))
        val flow = LocalControlFlow(context, env.configuration.languageVersionSettings)
        val actions = file.collectDescendantsOfType<KtCallExpression>()
            .mapNotNull { it.calleeExpression as? KtNameReferenceExpression }
            .filter { it.text == "action" }
        val parameters = actions.map { action ->
            val values = checkNotNull(flow.registrationRead(action))
            values.hasUnknown shouldBe false
            values.values.flatMap { value ->
                value.collectDescendantsOfType<KtParameter>().mapNotNull { it.name }
            }.toSet()
        }
        parameters shouldBe listOf(setOf("first"), setOf("second"))
    }

    @Test
    fun `public aliases leave aggregate saved reads open`() {
        assertSavedAliases(
            declarations = """
                private val direct: Registry.() -> Unit = { writer(1) }
                val directExport = direct
                private val transitive: Registry.() -> Unit = { writer(2) }
                private val intermediate = (transitive)
                internal val indirectExport = intermediate
                private val hidden: Registry.() -> Unit = { writer(3) }
                private val hiddenAlias = hidden
                fun configure() = Registry().apply {
                    writer = { known -> println(known) }
                    apply(direct)
                    apply(transitive)
                    apply(hidden)
                }
            """.trimIndent(),
            expected = mapOf(
                "writer(1)" to AliasExpectation("apply(direct)", "known", hasUnknown = true),
                "writer(2)" to AliasExpectation("apply(transitive)", "known", hasUnknown = true),
                "writer(3)" to AliasExpectation("apply(hidden)", "known", hasUnknown = false),
            ),
        )
    }

    @Test
    fun `qualified aliases can expose a block from a private owner`() {
        assertSavedAliases(
            declarations = """
                private object Exported {
                    private val block: Registry.() -> Unit = { writer(1) }
                    val alias = block
                    fun configure() = Registry().apply {
                        writer = { exportedWriter -> println(exportedWriter) }
                        apply(alias)
                    }
                }
                val publicAlias = Exported.alias

                private object Hidden {
                    private val block: Registry.() -> Unit = { writer(2) }
                    val alias = block
                    fun configure() = Registry().apply {
                        writer = { hiddenWriter -> println(hiddenWriter) }
                        apply(block)
                    }
                }
            """.trimIndent(),
            expected = mapOf(
                "writer(1)" to AliasExpectation("apply(alias)", "exportedWriter", hasUnknown = true),
                "writer(2)" to AliasExpectation("apply(block)", "hiddenWriter", hasUnknown = false),
            ),
        )
    }

    @Test
    fun `any use of a saved block other than a recognized run leaves its reads open`() {
        assertSavedAliases(
            declarations = """
                private val invoked: Registry.() -> Unit = { writer(1) }
                fun leakInvoke(r: Registry) = r.invoked()
                private val passed: Registry.() -> Unit = { writer(2) }
                fun leakWith(r: Registry) = with(r, passed)
                private val viaGetter: Registry.() -> Unit = { writer(3) }
                val getterExport: Registry.() -> Unit get() = viaGetter
                private val viaVar: Registry.() -> Unit = { writer(4) }
                private var middle = viaVar
                val varExport = middle
                private val viaLazy: Registry.() -> Unit = { writer(5) }
                val lazyExport by lazy { viaLazy }
                private val viaFunction: Registry.() -> Unit = { writer(6) }
                fun functionExport() = viaFunction
                private val viaDefault: Registry.() -> Unit = { writer(7) }
                class Holder(val block: Registry.() -> Unit = viaDefault)
                private val closed: Registry.() -> Unit = { writer(8) }
                private val closedAlias = (closed)
                fun configure() = Registry().apply {
                    writer = { known -> println(known) }
                    apply(invoked)
                    apply(passed)
                    apply(viaGetter)
                    apply(viaVar)
                    apply(viaLazy)
                    apply(viaFunction)
                    apply(viaDefault)
                    apply(closedAlias)
                }
            """.trimIndent(),
            expected = mapOf(
                "writer(1)" to AliasExpectation("apply(invoked)", "known", hasUnknown = true),
                "writer(2)" to AliasExpectation("apply(passed)", "known", hasUnknown = true),
                "writer(3)" to AliasExpectation("apply(viaGetter)", "known", hasUnknown = true),
                "writer(4)" to AliasExpectation("apply(viaVar)", "known", hasUnknown = true),
                "writer(5)" to AliasExpectation("apply(viaLazy)", "known", hasUnknown = true),
                "writer(6)" to AliasExpectation("apply(viaFunction)", "known", hasUnknown = true),
                "writer(7)" to AliasExpectation("apply(viaDefault)", "known", hasUnknown = true),
                "writer(8)" to AliasExpectation("apply(closedAlias)", "known", hasUnknown = false),
            ),
        )
    }

    @Test
    fun `judges a saved block by its effective visibility`() {
        assertSavedAliases(
            declarations = """
                private object Owner {
                    val member: Registry.() -> Unit = { writer(1) }
                    fun configure() = Registry().apply {
                        writer = { ownerWriter -> println(ownerWriter) }
                        apply(member)
                    }
                }
                object Shared {
                    val shared: Registry.() -> Unit = { writer(2) }
                    fun configure() = Registry().apply {
                        writer = { sharedWriter -> println(sharedWriter) }
                        apply(shared)
                    }
                }
            """.trimIndent(),
            expected = mapOf(
                "writer(1)" to AliasExpectation("apply(member)", "ownerWriter", hasUnknown = false),
                "writer(2)" to AliasExpectation("apply(shared)", "sharedWriter", hasUnknown = true),
            ),
        )
    }

    private data class AliasExpectation(val call: String, val writer: String, val hasUnknown: Boolean)

    private fun assertSavedAliases(declarations: String, expected: Map<String, AliasExpectation>) {
        val file = compileContentForTest("class Registry(var writer: (Int) -> Unit = {})\n" + declarations)
        val context = env.getContextForPaths(listOf(file))
        val flow = LocalControlFlow(context, env.configuration.languageVersionSettings)
        val calls = file.collectDescendantsOfType<KtCallExpression>()
        val sources = CallbackSources(
            bindingContext = context,
            schedules = CallbackSchedules(),
            definitions = { flow.registrationRead(it)?.values },
            hasUnknownDefinition = { flow.registrationRead(it)?.hasUnknown == true },
        )
        assertSoftly {
            expected.forEach { (reader, expectedCall) ->
            val (selectedCall, writer, hasUnknown) = expectedCall
            val read = checkNotNull(calls.single { it.text == reader }.calleeExpression as? KtNameReferenceExpression)
            val aggregate = checkNotNull(flow.registrationRead(read))
            aggregate.hasUnknown shouldBe hasUnknown
            aggregate.values.single().collectDescendantsOfType<KtParameter>().single().name shouldBe writer
            sources.targets(read).hasUnknown shouldBe hasUnknown

            val selected = checkNotNull(flow.registrationRead(read, calls.single { it.text == selectedCall }))
            selected.hasUnknown shouldBe false
            selected.values shouldBe aggregate.values
            }
        }
    }
}
