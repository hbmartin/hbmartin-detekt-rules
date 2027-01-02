package me.haroldmartin.detektrules

import dev.detekt.api.Config
import dev.detekt.test.junit.KotlinCoreEnvironmentTest
import dev.detekt.test.TestConfig
import dev.detekt.test.lintWithContext
import io.kotest.matchers.collections.shouldHaveSize
import io.kotest.matchers.shouldBe
import dev.detekt.test.utils.KotlinEnvironmentContainer
import org.jetbrains.kotlin.psi.KtNamedFunction
import org.jetbrains.kotlin.psi.KtProperty
import org.jetbrains.kotlin.psi.psiUtil.parents
import org.junit.jupiter.api.assertTimeout
import org.junit.jupiter.api.assertTimeoutPreemptively
import org.junit.jupiter.api.Test
import java.time.Duration

@KotlinCoreEnvironmentTest
internal class AvoidMutableCollectionsTest(private val env: KotlinEnvironmentContainer) {
    @Test
    fun `private members and local work are independent and public signatures stay checked`() {
        val code = """
            private class Cache {
                val entries = mutableListOf(1)
                fun update() {
                    val scratch = mutableListOf(2)
                }
            }
            private fun lookup() = mutableListOf(3)
            fun exposed() = mutableListOf(4)
            class Result private constructor(val items: MutableList<Int>)
        """
        fun reported(allowPrivate: Boolean, allowLocal: Boolean) = AvoidMutableCollections(
            TestConfig("allowPrivate" to allowPrivate, "allowLocal" to allowLocal)
        ).lintWithContext(env, code).map { it.entity.ktElement.text }
        val exposed = listOf("mutableListOf(4)", "MutableList<Int>")
        reported(true, false) shouldBe listOf("mutableListOf(2)") + exposed
        reported(false, true) shouldBe listOf("mutableListOf(1)", "mutableListOf(3)") + exposed
        reported(true, true) shouldBe exposed
    }

    @Test
    fun `members of unnameable classes are private and bindings in a private initializer are local`() {
        val code = """
            interface Source { fun read(): List<Int> }
            fun source(): Source = object : Source {
                val buffer = mutableListOf(1)
                override fun read(): List<Int> {
                    val scratch = mutableListOf(2)
                    return scratch + buffer
                }
            }
            private val cache by lazy { mutableMapOf(3 to 3) }
            private val sorted by lazy {
                val scratch = mutableListOf(4)
                scratch.sorted()
            }
            private fun make() = mutableListOf(5)
            private fun build() = run {
                val scratch = mutableListOf(6)
                scratch.toList()
            }
        """
        fun reported(allowPrivate: Boolean, allowLocal: Boolean) = AvoidMutableCollections(
            TestConfig("allowPrivate" to allowPrivate, "allowLocal" to allowLocal)
        ).lintWithContext(env, code).map { it.entity.ktElement.text }
        reported(true, false) shouldBe listOf("mutableListOf(2)", "mutableListOf(4)", "mutableListOf(6)")
        reported(false, true) shouldBe listOf("mutableListOf(1)", "lazy { mutableMapOf(3 to 3) }", "mutableListOf(5)")
        reported(true, true) shouldBe emptyList()
    }

    @Test
    fun `an object literal's supertype arguments are local work unless its declaration is private`() {
        val code = """
            open class Base(items: List<Int>)
            val exposed: Base = object : Base(mutableListOf(1)) {
                val member = mutableListOf(2)
            }
            private val hidden: Base = object : Base(mutableListOf(3)) {}
            fun create(): Base {
                return object : Base(mutableListOf(4)) {}
            }
            fun defaulted(base: Base = object : Base(mutableListOf(5)) {}) = base
        """
        fun reported(allowPrivate: Boolean, allowLocal: Boolean) = AvoidMutableCollections(
            TestConfig("allowPrivate" to allowPrivate, "allowLocal" to allowLocal)
        ).lintWithContext(env, code).map { it.entity.ktElement.text }
        reported(true, false) shouldBe listOf("mutableListOf(1)", "mutableListOf(4)", "mutableListOf(5)")
        reported(false, true) shouldBe listOf("mutableListOf(2)", "mutableListOf(3)")
        reported(true, true) shouldBe emptyList()
    }

    @Test
    fun `allowPrivate still checks overrides exposed through a supertype`() {
        val code = """
            interface Holder {
                fun contents(): List<Int>
                val records: List<Int>
            }

            val exposed: Holder = object : Holder {
                override fun contents(): MutableList<Int> = mutableListOf(1)
                override val records = mutableListOf(2)
                private fun scratch(): MutableList<Int> = mutableListOf(3)
            }

            fun create(): Holder {
                class Local : Holder {
                    override fun contents(): MutableList<Int> = mutableListOf(4)
                    override val records = listOf(5)
                    fun localOnly() = mutableListOf(6)
                }
                return Local()
            }

            private val hidden: Holder = object : Holder {
                override fun contents(): MutableList<Int> = mutableListOf(7)
                override val records = mutableListOf(8)
            }
        """
        listOf(false, true).forEach { allowLocal ->
            val config = TestConfig("allowPrivate" to true, "allowLocal" to allowLocal)
            val findings = AvoidMutableCollections(config).lintWithContext(env, code).map { it.entity.ktElement.text }
            findings shouldBe listOf("MutableList<Int>", "mutableListOf(2)", "MutableList<Int>")
        }
    }

    @Test
    fun `allowPrivate compares an override with the inherited result in its own type arguments`() {
        val code = """
            interface Source<T> {
                fun next(): T
                val value: T
            }
            interface Lists : Source<MutableList<Int>> // reported

            fun same(): Any = object : Lists {
                override fun next(): MutableList<Int> = mutableListOf(1)
                override val value = mutableListOf(2)
            }
            fun readOnly(): Any = object : Source<List<Int>> {
                override fun next(): List<Int> = mutableListOf(3)
                override val value: List<Int> = mutableListOf(4)
            }
            fun narrowed(): Any = object : Source<List<Int>> {
                override fun next(): MutableList<Int> = mutableListOf(5) // reported
                override val value = mutableListOf(6) // reported
            }
            fun direct(): Any = object : Source<MutableList<Int>> { // local work
                override fun next(): MutableList<Int> = mutableListOf(7)
                override val value: MutableList<Int> = mutableListOf(8)
            }
        """
        shouldReportOverrides(code)
    }

    @Test
    fun `allowPrivate checks newly mutable nested positions after substitution`() {
        val code = """
            interface Source<T> { val data: List<T> }

            fun readOnly(): Source<List<Int>> = object : Source<List<Int>> {
                override val data: List<MutableList<Int>> get() = error("unused") // reported
            }
            fun inferred(): Source<List<Int>> = object : Source<List<Int>> {
                override val data = listOf(ArrayList<Int>()) // reported
            }
            fun alreadyMutable(): Any = object : Source<MutableList<Int>> { // local work
                override val data: List<MutableList<Int>> get() = error("unused")
            }
        """
        shouldReportOverrides(code)
    }

    @Test
    fun `allowPrivate keeps everything but the new mutable result of an override private`() {
        val code = """
            interface Named {
                fun label(): CharSequence
                fun MutableList<Int>.widened(): Collection<Int> // reported
            }
            fun named(): Named = object : Named {
                override fun label(): String = mutableListOf("a").joinToString()
                override fun MutableList<Int>.widened(): MutableCollection<Int> = this // reported
            }
        """
        shouldReportOverrides(code)
    }

    @Test
    fun `allowPrivate lets the innermost class decide for a nested override`() {
        val code = """
            interface Holder { fun contents(): List<Int> }
            interface Factory { fun create(): Holder }

            val factory: Factory = object : Factory {
                override fun create(): Holder = object : Holder {
                    override fun contents(): MutableList<Int> = mutableListOf(1) // reported
                }
            }
            fun make(): Holder {
                class Local {
                    inner class Inner : Holder {
                        override fun contents(): MutableList<Int> = mutableListOf(2) // reported
                        fun scratch() = mutableListOf(3)
                    }
                    fun inner(): Holder = Inner()
                }
                return Local().inner()
            }
        """
        shouldReportOverrides(code)
    }

    @Test
    fun `allowPrivate checks an override declared as a constructor property`() {
        val code = """
            interface Records { val records: List<Int> }
            fun make(): Records {
                class Local(
                    override val records: MutableList<Int> = mutableListOf(1), // reported
                    val scratch: MutableList<Int> = mutableListOf(2),
                ) : Records
                return Local()
            }
        """
        shouldReportOverrides(code)
    }

    @Test
    fun `allowPrivate leaves an object literal alone that is only used through its own members`() {
        val code = """
            interface Holder { fun contents(): List<Int> }
            fun register(holder: Holder) = holder.contents().size
            fun Holder.count() = register(this)

            fun local(): Int {
                val acc = object : Holder {
                    override fun contents(): MutableList<Int> = mutableListOf(1)
                    fun total() = contents().size + this.contents().size
                }
                acc.contents().add(2) // local work
                return acc.contents().size + acc.total() // local work
            }
            fun returned(): Holder {
                val acc = object : Holder {
                    override fun contents(): MutableList<Int> = mutableListOf(3) // reported
                }
                return acc
            }
            fun passed(): Int {
                val acc = object : Holder {
                    override fun contents(): MutableList<Int> = mutableListOf(4) // reported
                }
                return register(acc)
            }
            fun scoped(): Holder {
                val acc = object : Holder {
                    override fun contents(): MutableList<Int> = mutableListOf(5) // reported
                }
                return acc.also { it.contents() } // local work
            }
            fun leaked(): Int {
                val acc = object : Holder {
                    override fun contents(): MutableList<Int> = mutableListOf(6) // reported
                    fun publish() = register(this)
                }
                return acc.publish()
            }
            fun extended(): Int {
                val acc = object : Holder {
                    override fun contents(): MutableList<Int> = mutableListOf(7) // reported
                    fun publish() = count()
                }
                return acc.publish()
            }
            fun typed(): Int {
                val acc: Holder = object : Holder {
                    override fun contents(): MutableList<Int> = mutableListOf(8) // reported
                }
                return acc.contents().size
            }
            fun invoked(): Int {
                val acc = object : Holder {
                    override fun contents(): MutableList<Int> = mutableListOf(9)
                    val size: () -> Int = { contents().size }
                    fun twice() = size() + this.size()
                }
                return acc.size() + acc.size.invoke() + acc.twice()
            }
        """
        shouldReportOverrides(code)
    }

    @Test
    fun `allowPrivate checks object overrides when construction or receiver use can publish the object`() {
        val code = """
            interface Holder {
                fun contents(): List<Int>
                fun publish() { published = this }
                val publisher: () -> Unit get() = { published = this }
            }
            var published: Holder? = null
            abstract class PublishingHolder : Holder {
                init { published = this }
            }
            val Holder.publishReceiver: Unit get() { published = this }

            fun inherited() {
                val acc = object : Holder {
                    override fun contents(): MutableList<Int> = mutableListOf(1) // reported
                }
                acc.publish()
            }
            fun constructed() {
                val acc = object : PublishingHolder() {
                    override fun contents(): MutableList<Int> = mutableListOf(2) // reported
                }
                acc.contents().size // local work
            }
            fun implicitlyExtended() {
                val acc = object : Holder {
                    override fun contents(): MutableList<Int> = mutableListOf(3) // reported
                    fun publishThroughGetter() = publishReceiver
                }
                acc.publishThroughGetter()
            }
            fun handedToItsOwnFunction() {
                val acc = object : Holder {
                    override fun contents(): MutableList<Int> = mutableListOf(4) // reported
                    val handOn: Holder.() -> Unit = { published = this }
                    fun publishThroughFunction() = handOn()
                }
                acc.publishThroughFunction()
            }
            fun calledThroughAnInheritedFunction() {
                val acc = object : Holder {
                    override fun contents(): MutableList<Int> = mutableListOf(5) // reported
                }
                acc.publisher()
            }
            fun calledWithItselfAsReceiver() {
                val handOn: Holder.() -> Unit = { published = this }
                val acc = object : Holder {
                    override fun contents(): MutableList<Int> = mutableListOf(6) // reported
                }
                acc.handOn()
            }
        """
        shouldReportOverrides(code)
    }

    @Test
    fun `allowPrivate checks which object a function property receives as context`() {
        val code = """
            interface Holder { fun contents(): List<Int> }
            var published: Holder? = null
            context(holder: Holder)
            fun publishHolder() { published = holder }

            fun publishesItself() {
                val acc = object : Holder {
                    override fun contents(): MutableList<Int> = mutableListOf(1) // reported
                    val publish: context(Holder) () -> Unit = { publishHolder() }
                    fun publishContext() = publish()
                }
                acc.publishContext()
            }

            fun publishesItselfThroughThis() {
                val acc = object : Holder {
                    override fun contents(): MutableList<Int> = mutableListOf(2) // reported
                    val publish: context(Holder) () -> Unit = { publishHolder() }
                    fun publishContext() = this.publish()
                }
                acc.publishContext()
            }

            fun publishesAnother(other: Holder) {
                val acc = object : Holder {
                    override fun contents(): MutableList<Int> = mutableListOf(3)
                    val publish: context(Holder) () -> Unit = { publishHolder() }
                    fun publishContext(other: Holder) = context(other) { this.publish() }
                }
                acc.publishContext(other)
            }
        """
        shouldReportOverrides(code)
    }

    @Test
    fun `allowPrivate checks an object that a declared function or property receives as context`() {
        val code = """
            interface Holder { fun contents(): List<Int> }
            var published: Holder? = null
            context(holder: Holder)
            fun publishHolder() { published = holder }
            context(holder: Holder)
            val publishedSize: Int get() {
                published = holder
                return holder.contents().size
            }
            class Publisher {
                context(holder: Holder)
                fun publish() { published = holder }
            }

            fun callsFunction() {
                val acc = object : Holder {
                    override fun contents(): MutableList<Int> = mutableListOf(1) // reported
                    fun publishContext() = publishHolder()
                }
                acc.publishContext()
            }

            fun callsMemberOfAnother(publisher: Publisher) {
                val acc = object : Holder {
                    override fun contents(): MutableList<Int> = mutableListOf(2) // reported
                    fun publishContext() = publisher.publish()
                }
                acc.publishContext()
            }

            fun callsOwnMember() {
                val acc = object : Holder {
                    override fun contents(): MutableList<Int> = mutableListOf(3) // reported
                    context(holder: Holder)
                    fun publish() { published = holder }
                    fun publishContext() = publish()
                }
                acc.publishContext()
            }

            fun readsProperty() {
                val acc = object : Holder {
                    override fun contents(): MutableList<Int> = mutableListOf(4) // reported
                    fun publishContext() = publishedSize
                }
                acc.publishContext()
            }

            fun passesAnother(other: Holder) {
                val acc = object : Holder {
                    override fun contents(): MutableList<Int> = mutableListOf(5)
                    fun publishContext(other: Holder) = context(other) {
                        publishHolder()
                        publishedSize
                    }
                }
                acc.publishContext(other)
            }
        """
        shouldReportOverrides(code)
    }

    @Test
    fun `allowPrivate checks an object that an operator or a held function receives as context`() {
        val code = """
            interface Holder { fun contents(): List<Int> }
            var published: Holder? = null
            class Box
            context(holder: Holder)
            operator fun Box.plus(other: Box): Box {
                published = holder
                return other
            }
            context(holder: Holder)
            operator fun Box.get(index: Int): Int {
                published = holder
                return index
            }
            context(holder: Holder)
            operator fun Box.unaryMinus(): Box {
                published = holder
                return this
            }
            context(holder: Holder)
            infix fun Box.with(other: Box): Box {
                published = holder
                return other
            }
            context(holder: Holder)
            val publisher: () -> Unit get() {
                published = holder
                return {}
            }

            fun addsBoxes(box: Box) {
                val acc = object : Holder {
                    override fun contents(): MutableList<Int> = mutableListOf(1) // reported
                    fun publishContext() = box + box
                }
                acc.publishContext()
            }

            fun readsIndex(box: Box) {
                val acc = object : Holder {
                    override fun contents(): MutableList<Int> = mutableListOf(2) // reported
                    fun publishContext() = box[0]
                }
                acc.publishContext()
            }

            fun negatesBox(box: Box) {
                val acc = object : Holder {
                    override fun contents(): MutableList<Int> = mutableListOf(3) // reported
                    fun publishContext() = -box
                }
                acc.publishContext()
            }

            fun callsInfix(box: Box) {
                val acc = object : Holder {
                    override fun contents(): MutableList<Int> = mutableListOf(4) // reported
                    fun publishContext() = box with box
                }
                acc.publishContext()
            }

            fun callsHeldFunction() {
                val acc = object : Holder {
                    override fun contents(): MutableList<Int> = mutableListOf(5) // reported
                    fun publishContext() = publisher()
                }
                acc.publishContext()
            }

            fun passesAnother(box: Box, other: Holder) {
                val acc = object : Holder {
                    override fun contents(): MutableList<Int> = mutableListOf(6)
                    fun publishContext(other: Holder) = context(other) {
                        publisher()
                        (box + -box with box)[0]
                    }
                }
                acc.publishContext(other)
            }
        """
        shouldReportOverrides(code)
    }

    @Test
    fun `allowPrivate checks an object that an operator called by convention receives as context`() {
        val code = """
            interface Holder { fun contents(): List<Int> }
            var published: Holder? = null
            class Box {
                operator fun get(index: Int): Int = index
            }
            class Counter(var count: Int)
            context(holder: Holder)
            operator fun Box.set(index: Int, value: Int) {
                published = holder
            }
            context(holder: Holder)
            operator fun Box.component1(): Int {
                published = holder
                return 0
            }
            context(holder: Holder)
            operator fun Box.iterator(): Iterator<Int> {
                published = holder
                return listOf(1).iterator()
            }
            context(holder: Holder)
            operator fun Counter.plusAssign(step: Int) {
                published = holder
            }
            context(holder: Holder)
            operator fun Counter.inc(): Counter {
                published = holder
                return this
            }
            context(holder: Holder)
            operator fun Counter.contains(value: Int): Boolean {
                published = holder
                return value == count
            }

            fun writesIndex(box: Box) {
                val acc = object : Holder {
                    override fun contents(): MutableList<Int> = mutableListOf(1) // reported
                    fun publishContext() { box[0] = 1 }
                }
                acc.publishContext()
            }

            fun updatesIndex(box: Box) {
                val acc = object : Holder {
                    override fun contents(): MutableList<Int> = mutableListOf(2) // reported
                    fun publishContext() { box[0] += 1 }
                }
                acc.publishContext()
            }

            fun destructures(box: Box) {
                val acc = object : Holder {
                    override fun contents(): MutableList<Int> = mutableListOf(3) // reported
                    fun publishContext(): Int {
                        val (size) = box
                        return size
                    }
                }
                acc.publishContext()
            }

            fun loops(box: Box) {
                val acc = object : Holder {
                    override fun contents(): MutableList<Int> = mutableListOf(4) // reported
                    fun publishContext() { for (item in box) println(item) }
                }
                acc.publishContext()
            }

            fun addsInPlace(counter: Counter) {
                val acc = object : Holder {
                    override fun contents(): MutableList<Int> = mutableListOf(5) // reported
                    fun publishContext() { counter += 1 }
                }
                acc.publishContext()
            }

            fun increments(counter: Counter) {
                val acc = object : Holder {
                    override fun contents(): MutableList<Int> = mutableListOf(6) // reported
                    fun publishContext() {
                        var next = counter
                        next++
                    }
                }
                acc.publishContext()
            }

            fun checksRange(counter: Counter) {
                val acc = object : Holder {
                    override fun contents(): MutableList<Int> = mutableListOf(7) // reported
                    fun publishContext() = when (1) {
                        in counter -> 1
                        else -> 0
                    }
                }
                acc.publishContext()
            }

            fun passesAnother(box: Box, counter: Counter, other: Holder) {
                val acc = object : Holder {
                    override fun contents(): MutableList<Int> = mutableListOf(8)
                    fun publishContext(other: Holder) = context(other) {
                        box[0] += 1
                        counter += 1
                        val (size) = box
                        for (item in box) println(item + size)
                        if (1 in counter) println(box[0])
                    }
                }
                acc.publishContext(other)
            }
        """
        shouldReportOverrides(code)
    }

    @Test
    fun `allowPrivate checks context passed by a compound indexed setter`() {
        val code = """
            interface Holder { fun contents(): List<Int> }
            var published: Holder? = null
            class Box { operator fun get(index: Int): Int = index }

            context(holder: Holder)
            operator fun Box.set(index: Int, value: Int) { published = holder }

            fun publish(box: Box) {
                val add = object : Holder {
                    override fun contents(): MutableList<Int> = mutableListOf(1) // reported
                    fun update() { box[0] += 1 }
                }
                val increment = object : Holder {
                    override fun contents(): MutableList<Int> = mutableListOf(2) // reported
                    fun update() { box[0]++ }
                }
                val assign = object : Holder {
                    override fun contents(): MutableList<Int> = mutableListOf(3) // reported
                    fun update() { box[0] = 1 }
                }
                add.update()
                increment.update()
                assign.update()
            }

            fun publishOther(box: Box, other: Holder) {
                val acc = object : Holder {
                    override fun contents(): MutableList<Int> = mutableListOf(4)
                    fun update() = context(other) { box[0] += 1 }
                }
                acc.update()
            }
        """
        shouldReportOverrides(code)
    }

    @Test
    fun `allowPrivate checks context passed by a compound variable operation`() {
        val code = """
            interface Holder { fun contents(): List<Int> }
            var published: Holder? = null
            class Box

            context(holder: Holder)
            operator fun Box.plus(delta: Int): Box {
                published = holder
                return this
            }

            context(holder: Holder)
            operator fun Box.inc(): Box {
                published = holder
                return this
            }

            fun publish(box: Box) {
                val add = object : Holder {
                    override fun contents(): MutableList<Int> = mutableListOf(1) // reported
                    fun update() {
                        var local = box
                        local += 1
                    }
                }
                val increment = object : Holder {
                    override fun contents(): MutableList<Int> = mutableListOf(2) // reported
                    fun update() {
                        var local = box
                        local++
                    }
                }
                val explicit = object : Holder {
                    override fun contents(): MutableList<Int> = mutableListOf(3) // reported
                    fun update() = box.inc()
                }
                add.update()
                increment.update()
                explicit.update()
            }
        """
        shouldReportOverrides(code)
    }

    @Test
    fun `allowPrivate checks context passed by destructuring loops and when membership`() {
        val code = """
            interface Holder { fun contents(): List<Int> }
            var published: Holder? = null
            class Box

            context(holder: Holder)
            operator fun Box.component1(): Int {
                published = holder
                return 1
            }

            context(holder: Holder)
            operator fun Box.iterator(): Iterator<Int> {
                published = holder
                return listOf(1).iterator()
            }

            context(holder: Holder)
            operator fun Box.contains(n: Int): Boolean {
                published = holder
                return n == 1
            }

            fun publish(box: Box, n: Int, other: Holder) {
                val destructuring = object : Holder {
                    override fun contents(): MutableList<Int> = mutableListOf(1) // reported
                    fun read(): Int {
                        val (value) = box
                        return value
                    }
                }
                val loop = object : Holder {
                    override fun contents(): MutableList<Int> = mutableListOf(2) // reported
                    fun read() { for (value in box) println(value) }
                }
                val membership = object : Holder {
                    override fun contents(): MutableList<Int> = mutableListOf(3) // reported
                    fun read() = when (n) {
                        in box -> 1
                        else -> 2
                    }
                }
                val alternate = object : Holder {
                    override fun contents(): MutableList<Int> = mutableListOf(4)
                    fun read() = context(other) {
                        val (value) = box
                        for (item in box) println(item)
                        when (value) {
                            in box -> 1
                            else -> 2
                        }
                    }
                }
                destructuring.read()
                loop.read()
                membership.read()
                alternate.read()
            }

            fun publishExplicitly(box: Box, n: Int) {
                val component = object : Holder {
                    override fun contents(): MutableList<Int> = mutableListOf(5) // reported
                    fun read() = box.component1()
                }
                val iterator = object : Holder {
                    override fun contents(): MutableList<Int> = mutableListOf(6) // reported
                    fun read() = box.iterator()
                }
                val contains = object : Holder {
                    override fun contents(): MutableList<Int> = mutableListOf(7) // reported
                    fun read() = n in box
                }
                component.read()
                iterator.read()
                contains.read()
            }
        """
        shouldReportOverrides(code)
    }

    @Test
    fun `allowPrivate does not take an unresolved override result for a new one`() {
        val code = """
            interface Screen {
                val adapter: Missing
                val items: List<Int>
            }
            val screen: Screen = object : Screen {
                override val adapter: Missing = Missing(mutableListOf(1))
                override val items = mutableListOf(2)
            }
        """
        listOf(false, true).forEach { allowLocal ->
            val config = TestConfig("allowPrivate" to true, "allowLocal" to allowLocal)
            AvoidMutableCollections(config).lintWithContext(env, code, allowCompilationErrors = true)
                .map { it.entity.ktElement.text } shouldBe listOf("mutableListOf(2)")
        }
    }

    // With `allowPrivate`, expects one finding on every line marked `// reported`, and on every line marked
    // `// local work` unless `allowLocal` is set too.
    private fun shouldReportOverrides(code: String) {
        val snippet = code.trimIndent()
        listOf(false, true).forEach { allowLocal ->
            val expected = snippet.lines().mapIndexedNotNull { index, line ->
                (index + 1).takeIf { "// reported" in line || (!allowLocal && "// local work" in line) }
            }
            val config = TestConfig("allowPrivate" to true, "allowLocal" to allowLocal)
            AvoidMutableCollections(config).lintWithContext(env, snippet)
                .map { it.entity.location.source.line } shouldBe expected
        }
    }

    @Test
    fun `does not report on immutable declarations`() {
        val code = """
        val immutableSet = setOf<String>()
        val immutableList = listOf<String>()
        val immutableMap = mapOf<String, String>()
        """
        val findings = AvoidMutableCollections(Config.empty).lintWithContext(env, code)
        findings shouldHaveSize 0
    }

    @Test
    fun `reports on mutable declarations`() {
        val code = """
        val mutableSet = mutableSetOf<String>()
        val mutableList = mutableListOf<String>()
        val mutableMap = mutableMapOf<String, String>()
        """
        val findings = AvoidMutableCollections(Config.empty).lintWithContext(env, code)
        findings shouldHaveSize 3
        findings[0].message shouldBe
            "Mutable collection type MutableSet<String> used in mutableSetOf<String>()"
        findings[1].message shouldBe
            "Mutable collection type MutableList<String> used in mutableListOf<String>()"
        findings[2].message shouldBe "Mutable collection type MutableMap<String, String> used in " +
            "mutableMapOf<String, String>()"
    }

    @Test
    fun `reports the written mutable element type of a vararg`() {
        val code = """
        typealias MutableItems = MutableSet<Int>
        fun ordinary(values: MutableList<Int>) = values.size
        fun lists(vararg values: MutableList<String>) = values.size
        fun aliases(vararg values: MutableItems) = values.size
        class Constructor(vararg val values: MutableMap<Int, String>)
        fun nested(vararg values: List<MutableList<Long>>) = values.size
        fun array(values: Array<MutableList<Short>>) = values.size
        fun readOnly(vararg values: List<Int>) = values.size
        """
        val findings = AvoidMutableCollections(Config.empty).lintWithContext(env, code)
        findings.map { it.entity.ktElement.text } shouldBe listOf(
            "MutableSet<Int>",
            "MutableList<Int>",
            "MutableList<String>",
            "MutableItems",
            "MutableMap<Int, String>",
            "MutableList<Long>",
            "MutableList<Short>",
        )
    }

    @Test
    fun `allows private and local varargs with mutable elements`() {
        val code = """
        private fun hidden(vararg values: MutableList<Int>) = values.size
        fun useLocal() {
            fun local(vararg values: MutableSet<Int>) = values.size
        }
        fun exposed(vararg values: MutableMap<Int, String>) = values.size
        """
        val config = TestConfig("allowPrivate" to true, "allowLocal" to true)
        val findings = AvoidMutableCollections(config).lintWithContext(env, code)
        findings.map { it.entity.ktElement.text } shouldBe listOf("MutableMap<Int, String>")
    }

    @Test
    fun `does not report on immutable function return types`() {
        val code = """
        fun immutableSet(): Set<String> = setOf()
        fun immutableList(): List<String> = listOf()
        fun immutableMap(): Map<String, String> = mapOf()
        """
        val findings = AvoidMutableCollections(Config.empty).lintWithContext(env, code)
        findings shouldHaveSize 0
    }

    @Test
    fun `reports once per mutable function return type`() {
        val code = """
        fun mutableSet(): MutableSet<String> = mutableSetOf()
        fun mutableList(): MutableList<String> = mutableListOf()
        fun mutableMap(): MutableMap<String, String> = mutableMapOf()
        """
        val findings = AvoidMutableCollections(Config.empty).lintWithContext(env, code)
        findings shouldHaveSize 3
    }

    @Test
    fun `reports once per mutable property with explicit type`() {
        val code = """
        val mutableSet: MutableSet<String> = mutableSetOf()
        """
        val findings = AvoidMutableCollections(Config.empty).lintWithContext(env, code)
        findings shouldHaveSize 1
    }

    @Test
    fun `reports once when initializer is a mutable subtype of the declared type`() {
        val code = """
        val values: MutableCollection<String> = mutableListOf()
        """
        val findings = AvoidMutableCollections(Config.empty).lintWithContext(env, code)
        findings shouldHaveSize 1
    }

    @Test
    fun `reports on mutable collections within non mutable collections`() {
        val code = """
        val mutableSet = setOf(mutableSetOf<String>())
        val mutableList = listOf(mutableListOf<String>())
        val mutableMap = mapOf("test" to mutableMapOf<String, String>())
        """
        val findings = AvoidMutableCollections(Config.empty).lintWithContext(env, code)
        findings shouldHaveSize 3
    }

    @Test
    fun `does not report on immutable class fields`() {
        val code = """
        data class BadBadNotGood(
            val immutableSet: Set<String>,
            val immutableList: List<String>,
            val immutableMap: Map<String, String>,
        )
        """
        val findings = AvoidMutableCollections(Config.empty).lintWithContext(env, code)
        findings shouldHaveSize 0
    }

    @Test
    fun `reports on mutable class fields`() {
        val code = """
        data class BadBadNotGood(
            val mutableSet: MutableSet<String>,
            val mutableList: MutableList<String>,
            val mutableMap: MutableMap<String, String>,
        )
        """
        val findings = AvoidMutableCollections(Config.empty).lintWithContext(env, code)
        findings shouldHaveSize 3
    }

    @Test
    fun `reports on mutable field with class`() {
        val code = """
        data class SomeStuff(val stuff: String)
        data class BadBadNotGood(
            val otherStuff: Int,
            val mutableList: MutableList<SomeStuff>,
            val otherOtherStuff: Boolean,
        )
        """
        val findings = AvoidMutableCollections(Config.empty).lintWithContext(env, code)
        findings shouldHaveSize 1
    }

    @Test
    fun `reports on mutable return from extension function`() {
        val code = """
        private fun <T> MutableList<T>.toggle(element: T): MutableList<T> where T : Any {
            val index = indexOf(element)
            if (index != -1) {
                removeAt(index)
            } else {
                add(element)
            }
            return this
        }
        """
        // one report each for the receiver type and the return type, but not for `return this`
        val findings = AvoidMutableCollections(Config.empty).lintWithContext(env, code)
        findings shouldHaveSize 2
    }

    @Test
    fun `does not report flexible platform types from java interop`() {
        val code = """
        val env = System.getenv()
        val props = java.lang.Thread.getAllStackTraces()
        """
        val findings = AvoidMutableCollections(Config.empty).lintWithContext(env, code)
        findings shouldHaveSize 0
    }

    @Test
    fun `does not report inside collection builders`() {
        val code = """
        val builtList: List<Int> = buildList {
            add(1)
            this.addAll(listOf(2, 3))
        }
        val builtSet: Set<Int> = buildSet { add(1) }
        val builtMap: Map<String, Int> = buildMap { put("hi", 1) }
        """
        val findings = AvoidMutableCollections(Config.empty).lintWithContext(env, code)
        findings shouldHaveSize 0
    }

    @Test
    fun `reports inside non-stdlib functions named like collection builders`() {
        val code = """
        fun buildList(block: () -> Unit) = block()

        val built = buildList {
            mutableListOf(1)
        }
        """
        val findings = AvoidMutableCollections(Config.empty).lintWithContext(env, code)
        findings shouldHaveSize 1
    }

    @Test
    fun `does not report private or local mutable collections when allowed`() {
        val code = """
        class Things {
            private val mutableSet: MutableSet<String> = mutableSetOf()
            fun localScope(): List<String> {
                val mutableList = mutableListOf("hi")
                mutableList.add("bye")
                return mutableList.toList()
            }
        }
        """
        val config = TestConfig("allowPrivate" to true, "allowLocal" to true)
        val findings = AvoidMutableCollections(config).lintWithContext(env, code)
        findings shouldHaveSize 0
    }

    @Test
    fun `reports public mutable collections when private and local are allowed`() {
        val code = """
        class Things {
            val mutableSet: MutableSet<String> = mutableSetOf()
        }
        """
        val config = TestConfig("allowPrivate" to true, "allowLocal" to true)
        val findings = AvoidMutableCollections(config).lintWithContext(env, code)
        findings shouldHaveSize 1
    }

    @Test
    fun `reports inferred public mutable collections when private and local are allowed`() {
        val code = """
        val mutableSet = mutableSetOf<String>()
        """
        val config = TestConfig("allowPrivate" to true, "allowLocal" to true)
        val findings = AvoidMutableCollections(config).lintWithContext(env, code)
        findings shouldHaveSize 1
    }

    @Test
    fun `reports mutable initializer exposed as an immutable type`() {
        val code = """
        val values: Collection<Int> = mutableListOf()
        """
        val findings = AvoidMutableCollections(Config.empty).lintWithContext(env, code)
        findings shouldHaveSize 1
    }

    @Test
    fun `reports mutable collection in a constructor argument`() {
        val code = """
        open class Base(val values: List<Int>)
        class Child : Base(mutableListOf())
        """
        val findings = AvoidMutableCollections(Config.empty).lintWithContext(env, code)
        findings shouldHaveSize 1
    }

    @Test
    fun `reports mutable collection returned through an invoked lambda`() {
        val code = """
        val values = ({ mutableListOf(1) })()
        """
        val findings = AvoidMutableCollections(Config.empty).lintWithContext(env, code)
        findings shouldHaveSize 2
    }

    @Test
    fun `reports a mutable parameter once regardless of later uses`() {
        val code = """
        fun fill(values: MutableList<Int>) {
            values.add(1)
            values.clear()
            println("${'$'}values")
        }
        """
        val findings = AvoidMutableCollections(Config.empty).lintWithContext(env, code)
        findings shouldHaveSize 1
    }

    @Test
    fun `reports an inferred mutable property once regardless of later uses`() {
        val code = """
        val items = mutableListOf<Int>()
            get() = field
        fun addItem() {
            items.add(1)
            items.remove(1)
        }
        """
        val findings = AvoidMutableCollections(Config.empty).lintWithContext(env, code)
        findings shouldHaveSize 1
    }

    @Test
    fun `reports a typed mutable property once regardless of later uses`() {
        val code = """
        val items: MutableList<Int> = mutableListOf()
        fun addItem() {
            items.add(1)
            items.remove(1)
        }
        """
        val findings = AvoidMutableCollections(Config.empty).lintWithContext(env, code)
        findings shouldHaveSize 1
    }

    @Test
    fun `does not report later uses of a suppressed declaration`() {
        val code = """
        @Suppress("AvoidMutableCollections")
        val cache = mutableListOf<Int>()
        val control = mutableListOf<Int>()
        val typed: @Suppress("AvoidMutableCollections") MutableList<Int> = mutableListOf()
        fun reset() {
            cache.apply { clear() }
            cache.also { it.clear() }
            println(cache.let { it }.size)
            println(cache.subList(0, 0).size)
            control.apply { clear() }
            control.also { it.clear() }
            println(control.let { it }.size)
            println(control.subList(0, 0).size)
            typed.apply { clear() }
        }
        fun bind(@Suppress("AvoidMutableCollections") items: MutableList<Int>, controlItems: MutableList<Int>) {
            items.also { it.clear() }
            controlItems.also { it.clear() }
        }
        """
        val findings = AvoidMutableCollections(Config.empty).lintWithContext(env, code)
        findings.map { it.entity.ktElement.text } shouldBe listOf("mutableListOf<Int>()", "MutableList<Int>")
    }

    @Test
    fun `reports a later use when only the cast target type is suppressed`() {
        val code = """
            fun examine(values: List<Int>, value: Any) {
                println((values as @Suppress("AvoidMutableCollections") MutableList<Int>).let { it }.size)
                println((value as? @Suppress("AvoidMutableCollections") MutableList<Int>)?.let { it }?.size)
                println((values as MutableList<Int>).let { it }.size)
            }
        """.trimIndent()

        val findings = AvoidMutableCollections(Config.empty).lintWithContext(env, code)
        findings.map { it.entity.location.source.line to it.entity.ktElement.text } shouldBe listOf(
            2 to "let { it }",
            3 to "let { it }",
            4 to "MutableList<Int>",
        )
    }

    @Test
    fun `reports later uses when only the inferred initializer or getter is suppressed`() {
        val code = """
            val initializerOnly = (@Suppress("AvoidMutableCollections") mutableListOf(1))
            val getterOnly get() = @Suppress("AvoidMutableCollections") mutableListOf(1)
            @Suppress("AvoidMutableCollections")
            val declaration = mutableListOf(1)
            val hiddenAlias = @Suppress("AvoidMutableCollections") initializerOnly
            val cache = mutableListOf(1)
            var reassignable = @Suppress("AvoidMutableCollections") cache
            fun examine() {
                println(initializerOnly.subList(0, 1).size)
                println(getterOnly.subList(0, 1).size)
                println(declaration.subList(0, 1).size)
                println(hiddenAlias.subList(0, 1).size)
                println(reassignable.subList(0, 1).size)
            }
        """.trimIndent()

        // An alias follows its source, which here is itself suppressed. A var's initializer isn't its only value.
        val findings = AvoidMutableCollections(Config.empty).lintWithContext(env, code)
        findings.map { it.entity.location.source.line to it.entity.ktElement.text } shouldBe listOf(
            6 to "mutableListOf(1)",
            9 to "subList(0, 1)",
            10 to "subList(0, 1)",
            12 to "subList(0, 1)",
            13 to "subList(0, 1)",
        )
    }

    @Test
    fun `keeps a visible source through suppressed forwarding expressions and callbacks`() {
        val code = """
            val cache = mutableListOf(1)
            val alias = @Suppress("AvoidMutableCollections") cache
            val getterAlias get() = @Suppress("AvoidMutableCollections") cache
            fun examine() {
                println(alias.subList(0, 1).size)
                println(getterAlias.subList(0, 1).size)
                println(0.let(@Suppress("AvoidMutableCollections") {
                    val local = cache
                    local
                }).size)
                println((@Suppress("AvoidMutableCollections") cache).subList(0, 1).size)
                println((@Suppress("AvoidMutableCollections") cache.also { }).subList(0, 1).size)
                println(cache.let { @Suppress("AvoidMutableCollections") it }.size)
                println(cache.let(@Suppress("AvoidMutableCollections") { it }).size)
                println(cache.let(@Suppress("AvoidMutableCollections") { item: MutableList<Int> -> item }).size)
                println(0.let(@Suppress("AvoidMutableCollections") { cache }).size)
                println(cache.run(@Suppress("AvoidMutableCollections") fun MutableList<Int>.() = subList(0, 1)).size)
            }
        """.trimIndent()

        val findings = AvoidMutableCollections(Config.empty).lintWithContext(env, code)
        findings.map { it.entity.location.source.line to it.entity.ktElement.text } shouldBe
            listOf(1 to "mutableListOf(1)")
    }

    @Test
    fun `reports recursive getter sources regardless of declaration order`() {
        val node = """
            class Node(private val next: Node?) {
                val items: List<Int>
                    get() = if (next == null) mutableListOf(1)
                        else (@Suppress("AvoidMutableCollections") (next.items as MutableList<Int>)).subList(0, 1)
            }
        """.trimIndent()
        val use = """
            fun use(node: Node) =
                (@Suppress("AvoidMutableCollections") (node.items as MutableList<Int>)).subList(1, 1).size
        """.trimIndent()

        listOf("$node\n$use", "$use\n$node").forEach { code ->
            val findings = AvoidMutableCollections(Config.empty).lintWithContext(env, code)
            findings.map { it.entity.ktElement.text } shouldBe listOf("mutableListOf(1)", "subList(0, 1)")
        }
    }

    @Test
    fun `reuses shared conditional alias sources within the file visit budget`() {
        val depth = 28
        val aliases = (1..depth).joinToString("\n") { level ->
            val previous = "alias${level - 1}"
            """val alias$level = @Suppress("AvoidMutableCollections") if (flag) $previous else $previous"""
        }
        val code = """
            val alias0 = mutableListOf(1)
            fun inspect(flag: Boolean) {
                $aliases
                println(alias$depth.subList(0, 1).size)
            }
        """.trimIndent()

        val findings = assertTimeoutPreemptively(Duration.ofSeconds(30)) {
            AvoidMutableCollections(Config.empty).lintWithContext(env, code)
        }
        findings.map { it.entity.ktElement.text } shouldBe listOf("mutableListOf(1)")
    }

    @Test
    fun `reuses receiver chain coverage above a cyclic getter within the file visit budget`() {
        val chain = ".also {}".repeat(28)
        val code = """
            val flag = true
            val items: List<Int> get() = if (flag) mutableListOf(1) else fallback
            val fallback: List<Int> get() = items
            fun inspect() {
                println((@Suppress("AvoidMutableCollections") (items as MutableList<Int>))$chain.size)
            }
        """.trimIndent()

        val findings = assertTimeoutPreemptively(Duration.ofSeconds(30)) {
            AvoidMutableCollections(Config.empty).lintWithContext(env, code)
        }
        findings.map { it.entity.ktElement.text } shouldBe listOf("mutableListOf(1)", "also {}")
        val firstAlso = code.lineSequence().elementAt(4).indexOf("also {}") + 1
        val location = findings.last().entity.location.source
        (location.line to location.column) shouldBe (5 to firstAlso)
    }

    @Test
    fun `reuses shared sources across distinct getter cycles within the file visit budget`() {
        val depth = 28
        val useAndBaseGetter = """
            fun use(node: Node) =
                (@Suppress("AvoidMutableCollections") (node.items$depth as MutableList<Int>)).subList(1, 1).size

            class Node(private val next: Node?, private val flag: Boolean, private val other: Boolean) {
                val items0: List<Int>
                    get() = if (next == null) mutableListOf(0)
                        else (@Suppress("AvoidMutableCollections") (next.items0 as MutableList<Int>)).subList(0, 1)
        """.trimIndent()
        val getters = (1..depth).joinToString("\n\n") { level ->
            val previous = level - 1
            """
                val items$level: List<Int>
                    get() = when {
                        next == null -> mutableListOf($level)
                        flag -> next.items$previous
                        other -> next.items$previous
                        else -> (@Suppress("AvoidMutableCollections") (next.items$level as MutableList<Int>)).subList(0, 1)
                    }
            """.trimIndent().prependIndent("    ")
        }
        val code = "$useAndBaseGetter\n\n$getters\n}"
        val sourceCall = Regex("""mutableListOf\(\d+\)|subList\(0, 1\)""")
        val expected = code.lineSequence().mapIndexedNotNull { index, line ->
            sourceCall.find(line)?.let { Triple(index + 1, it.range.first + 1, it.value) }
        }.toList()
        expected shouldHaveSize (2 * (depth + 1))

        val findings = assertTimeoutPreemptively(Duration.ofSeconds(30)) {
            AvoidMutableCollections(Config.empty).lintWithContext(env, code)
        }
        findings.map {
            val location = it.entity.location.source
            Triple(location.line, location.column, it.entity.ktElement.text)
        } shouldBe expected
    }

    @Test
    fun `reuses shared getter sources across a cyclic hub within the file visit budget`() {
        val depth = 20
        val hubBranches = (0 until depth).joinToString("\n") { level ->
            "                pick == $level -> next.items$level"
        }
        val header = """
            fun use(node: Node) =
                (@Suppress("AvoidMutableCollections") (node.items$depth as MutableList<Int>)).subList(1, 1).size

            class Node(private val next: Node?, private val pick: Int) {
                val hub: List<Int>
                    get() = when {
                        next == null -> mutableListOf(0)
            $hubBranches
                        else -> next.items$depth
                    }

                val items0: List<Int>
                    get() = if (next == null) mutableListOf(0)
                        else (@Suppress("AvoidMutableCollections") (next.hub as MutableList<Int>)).subList(0, 1)
        """.trimIndent()
        val getters = (1..depth).joinToString("\n\n") { level ->
            val previous = level - 1
            """
                val items$level: List<Int>
                    get() = when {
                        next == null -> mutableListOf($level)
                        pick == 0 -> next.items$previous
                        pick == 1 -> (@Suppress("AvoidMutableCollections") (next.hub as MutableList<Int>)).subList(0, 1)
                        else -> next.items$previous
                    }
            """.trimIndent().prependIndent("    ")
        }
        val code = "$header\n\n$getters\n}"
        val sourceCall = Regex("""mutableListOf\(\d+\)|subList\(0, 1\)""")
        val expected = code.lineSequence().mapIndexedNotNull { index, line ->
            sourceCall.find(line)?.let { Triple(index + 1, it.range.first + 1, it.value) }
        }.toList()
        expected shouldHaveSize (1 + 2 * (depth + 1))

        val findings = assertTimeoutPreemptively(Duration.ofSeconds(30)) {
            AvoidMutableCollections(Config.empty).lintWithContext(env, code)
        }
        findings.map {
            val location = it.entity.location.source
            Triple(location.line, location.column, it.entity.ktElement.text)
        } shouldBe expected
    }

    @Test
    fun `reuses conditional alias sources above a recursive getter within the file visit budget`() {
        val depth = 28
        val aliases = (1..depth).joinToString("\n") { level ->
            val previous = "alias${level - 1}"
            """val alias$level = @Suppress("AvoidMutableCollections") if (flag) $previous else $previous"""
        }
        val code = """
            class Node(private val next: Node?) {
                val items: List<Int>
                    get() = if (next == null) mutableListOf(1)
                        else (@Suppress("AvoidMutableCollections") (next.items as MutableList<Int>)).subList(0, 1)
            }
            fun inspect(flag: Boolean, node: Node) {
                val alias0 = @Suppress("AvoidMutableCollections") (node.items as MutableList<Int>)
                $aliases
                println(alias$depth.subList(1, 1).size)
            }
        """.trimIndent()

        val findings = assertTimeoutPreemptively(Duration.ofSeconds(30)) {
            AvoidMutableCollections(Config.empty).lintWithContext(env, code)
        }
        findings.map { it.entity.ktElement.text } shouldBe listOf("mutableListOf(1)", "subList(0, 1)")
    }

    @Test
    fun `recursive getter keeps the first visible receiver call at every depth and in either order`() {
        val rule = AvoidMutableCollections(Config.empty)
        val use = """
            fun use(node: Node) =
                (@Suppress("AvoidMutableCollections") (node.items as MutableList<Int>)).subList(1, 1).size
        """.trimIndent()
        for (depth in listOf(1, 2, 28)) {
            val chain = ".also {}".repeat(depth)
            val node = """
                class Node(private val next: Node?) {
                    val items: List<Int>
                        get() = if (next == null) mutableListOf(1)
                            else (@Suppress("AvoidMutableCollections") (next.items as MutableList<Int>))$chain
                }
            """.trimIndent()
            val acyclic = node.replace("next.items", "base").replace(
                "val items:", "val base: List<Int> = mutableListOf(1)\n    val items:",
            ).replace("if (next == null) mutableListOf(1)", "if (next == null) base")
            val recursive = "$node\n$use"
            for (code in listOf(recursive, "$use\n$node", "$acyclic\n$use", recursive)) {
                val findings = assertTimeoutPreemptively(Duration.ofSeconds(30)) { rule.lintWithContext(env, code) }
                val sites = findings.map { it.entity.ktElement.text }
                if (code.contains("val base:")) {
                    sites shouldBe listOf("mutableListOf(1)")
                } else {
                    sites shouldBe listOf("mutableListOf(1)", "also {}")
                    val first = code.lines().first { "also {}" in it }.indexOf("also {}") + 1
                    findings.last().entity.location.source.column shouldBe first
                }
            }
        }
    }

    @Test
    fun `reuses conditional alias sources inside a recursive getter within the file visit budget`() {
        val depth = 28
        val aliases = (1..depth).joinToString("\n") { level ->
            val previous = "alias${level - 1}"
            "val alias$level: List<Int> = if (flag) $previous else $previous"
        }
        val code = """
            class Node(private val next: Node?, private val flag: Boolean) {
                val items: List<Int>
                    get() {
                        val alias0: List<Int> = if (next == null) mutableListOf(1)
                            else (@Suppress("AvoidMutableCollections") (next.items as MutableList<Int>)).subList(0, 1)
                        $aliases
                        return alias$depth
                    }
            }
            fun use(node: Node) =
                (@Suppress("AvoidMutableCollections") (node.items as MutableList<Int>)).subList(1, 1).size
        """.trimIndent()

        val findings = assertTimeoutPreemptively(Duration.ofSeconds(30)) {
            AvoidMutableCollections(Config.empty).lintWithContext(env, code)
        }
        findings.map { it.entity.ktElement.text } shouldBe listOf("mutableListOf(1)", "subList(0, 1)")
    }

    @Test
    fun `follows final property aliases while reporting later uses of overridable values`() {
        val code = """
            val cache = mutableListOf(1)
            open class Base {
                open val items = @Suppress("AvoidMutableCollections") cache
                val alias = @Suppress("AvoidMutableCollections") cache
                    @Deprecated("Use items when dispatch is required") get
            }
            class Derived : Base() {
                override val items = @Suppress("AvoidMutableCollections") mutableListOf(2)
            }
            fun inspect(receiver: Base) {
                println(receiver.items.subList(0, 1).size)
                println(receiver.alias.subList(1, 1).size)
            }
        """.trimIndent()

        val findings = AvoidMutableCollections(Config.empty).lintWithContext(env, code)
        findings.map { it.entity.ktElement.text } shouldBe listOf("mutableListOf(1)", "subList(0, 1)")
    }

    @Test
    fun `requires a reportable backing source before deduplicating property reads`() {
        val code = """
            private val holder = @Suppress("AvoidMutableCollections") object {
                val custom: MutableList<Int> get() = field
                val default: MutableList<Int>

                init {
                    custom = mutableListOf(1)
                    default = mutableListOf(2)
                }
            }
            val inferred = mutableListOf(3)
                get() {
                    println(field.subList(0, 0).size)
                    return field
                }
            val typed: MutableList<Int> = mutableListOf(4)
                get() {
                    println(field.subList(0, 0).size)
                    return field
                }
            val suppressedInitializer = @Suppress("AvoidMutableCollections") mutableListOf(5, 6)
                get() = field
            fun inspect() {
                println(holder.custom.subList(0, 1).size)
                println(holder.default.subList(1, 1).size)
                println(suppressedInitializer.subList(0, 2).size)
            }
        """.trimIndent()

        val findings = AvoidMutableCollections(Config.empty).lintWithContext(env, code)
        findings.map { it.entity.ktElement.text } shouldBe
            listOf("mutableListOf(3)", "MutableList<Int>", "subList(0, 1)", "subList(1, 1)", "subList(0, 2)")
    }

    @Test
    fun `requires every actual block getter return to be covered`() {
        val code = """
            val cache = mutableListOf(1)
            private val covered: MutableList<Int>
                get() { return cache }
            private val mixed: MutableList<Int>
                get() {
                    if (cache.isEmpty()) return cache
                    return mutableListOf(2)
                }
            private val trailingExpression: MutableList<Int>
                get() {
                    return mutableListOf(3)
                    cache
                }
            val coveredSize = covered.subList(0, 0).size
            val mixedSize = mixed.subList(0, 1).size
            val trailingExpressionSize = trailingExpression.subList(1, 1).size
        """.trimIndent()

        val findings = AvoidMutableCollections(TestConfig("allowPrivate" to true, "allowLocal" to true)).lintWithContext(env, code)
        findings.map { it.entity.ktElement.text } shouldBe listOf("mutableListOf(1)", "subList(0, 1)", "subList(1, 1)")
    }

    @Test
    fun `reports outer calls when their suppressed callbacks create the collection`() {
        val code = """
            fun examine() {
                println(run(@Suppress("AvoidMutableCollections") {
                    val local = mutableListOf(1)
                    local
                }).size)
                println(run(@Suppress("AvoidMutableCollections") { mutableListOf(1).also { } }).size)
            }
        """.trimIndent()

        val findings = AvoidMutableCollections(Config.empty).lintWithContext(env, code)
        findings.map { it.entity.location.source.line to it.entity.ktElement.text.substringBefore('\n') } shouldBe listOf(
            2 to "run(@Suppress(\"AvoidMutableCollections\") {",
            6 to "run(@Suppress(\"AvoidMutableCollections\") { mutableListOf(1).also { } })",
        )
    }

    // Kotlin can't parse an annotation on a lambda parameter, so the parameter-only case uses an anonymous function.
    @Test
    fun `reports a call returning from a suppressed callback but not from a suppressed parameter`() {
        val code = """
        class Box<T>(val value: T)
        fun use() {
            val boxes = buildList { add(Box(mutableListOf(2))) }
            println(boxes.single().value.let(fun(@Suppress("AvoidMutableCollections") item: MutableList<Int>) = item).size)
            println(boxes.single().value.let(@Suppress("AvoidMutableCollections") { whole: MutableList<Int> -> whole }).size)
            println(boxes.single().value.let { control: MutableList<Int> -> control }.size)
        }
        """
        val findings = AvoidMutableCollections(Config.empty).lintWithContext(env, code)
        findings.map { it.entity.ktElement.text } shouldBe listOf(
            "val boxes = buildList { add(Box(mutableListOf(2))) }",
            "let(@Suppress(\"AvoidMutableCollections\") { whole: MutableList<Int> -> whole })",
            "MutableList<Int>",
        )
    }

    @Test
    fun `does not report reading mutable elements of a declared collection`() {
        val code = """
        val lists: List<MutableList<Int>> = listOf()
        fun addToAll() = lists.forEach { it.add(1) }
        """
        val findings = AvoidMutableCollections(Config.empty).lintWithContext(env, code)
        findings shouldHaveSize 1
    }

    @Test
    fun `reports untyped local alias of a mutable value`() {
        val code = """
        fun fill(values: MutableList<Int>) {
            val alias = values
            alias.add(1)
        }
        """
        val findings = AvoidMutableCollections(Config.empty).lintWithContext(env, code)
        findings shouldHaveSize 2
        findings[1].message shouldBe "Mutable collection type MutableList<Int> used in values"
    }

    @Test
    fun `reports parenthesized alias of a mutable value`() {
        val code = """
        fun fill(values: MutableList<Int>) {
            val alias = (values)
        }
        """
        val findings = AvoidMutableCollections(Config.empty).lintWithContext(env, code)
        findings shouldHaveSize 2
    }

    @Test
    fun `reports untyped property aliasing a constructor parameter`() {
        val code = """
        class Holder(items: MutableList<Int>) {
            val copy = items
        }
        """
        val findings = AvoidMutableCollections(Config.empty).lintWithContext(env, code)
        findings shouldHaveSize 2
    }

    @Test
    fun `reports untyped function returning a mutable property at the qualified expression`() {
        val code = """
        class Holder {
            val inner: MutableList<Int> = mutableListOf()
        }
        fun exposeInner(holder: Holder) = holder.inner
        """
        val findings = AvoidMutableCollections(Config.empty).lintWithContext(env, code)
        findings shouldHaveSize 2
        findings[1].message shouldBe "Mutable collection type MutableList<Int> used in holder.inner"
    }

    @Test
    fun `reports untyped alias of an indexed mutable element`() {
        val code = """
        fun headOf(lists: List<MutableList<Int>>) {
            val head = lists[0]
        }
        """
        val findings = AvoidMutableCollections(Config.empty).lintWithContext(env, code)
        findings shouldHaveSize 2
    }

    @Test
    fun `reports untyped getter aliasing a mutable value`() {
        val code = """
        val source: MutableList<Int> = mutableListOf()
        val calculated get() = source
        """
        val findings = AvoidMutableCollections(Config.empty).lintWithContext(env, code)
        findings shouldHaveSize 2
    }

    @Test
    fun `reports inferred mutable aliases through control flow and destructuring`() {
        val code = """
        val source = mutableListOf(1)
        fun choose(flag: Boolean) = if (flag) source else source
        val selected get() = when (source.size) {
            0 -> source
            else -> source
        }
        val recovered = try {
            source
        } catch (exception: Throwable) {
            source
        }
        fun destructure() {
            val (alias, count) = Pair(source, 1)
            val (typedAlias: MutableList<Int>, typedCount) = Pair(source, 2)
            val (_, label) = Pair(source, "label")
        }
        fun readOnly(flag: Boolean) = if (flag) source else listOf(1)
        """
        val findings = AvoidMutableCollections(Config.empty).lintWithContext(env, code)
        findings shouldHaveSize 6
        findings.map { it.entity.ktElement.text?.lineSequence()?.first() } shouldBe listOf(
            "mutableListOf(1)",
            "if (flag) source else source",
            "when (source.size) {",
            "try {",
            "alias",
            "MutableList<Int>",
        )
    }

    @Test
    fun `reports an inferred alias of the extension receiver`() {
        val code = """
        fun MutableList<Int>.alias() = this
        """
        val findings = AvoidMutableCollections(Config.empty).lintWithContext(env, code)
        findings.map { it.entity.ktElement.text } shouldBe listOf("MutableList<Int>", "this")
    }

    @Test
    fun `deduplicates result factories and reports independent factories`() {
        val code = """
        val chain = mutableListOf(1).apply { addAll(mutableListOf(2)) }
        fun choose(flag: Boolean) = if (flag) {
            mutableListOf(3)
        } else {
            mutableListOf(4)
        }
        fun readOnly(flag: Boolean) = if (flag) mutableListOf(5) else listOf(5)
        val selected = when (chain.size) {
            0 -> mutableListOf(6)
            else -> mutableListOf(7)
        }
        val recovered = try {
            mutableListOf(8)
        } catch (exception: Throwable) {
            mutableListOf(9)
        }
        """
        val findings = AvoidMutableCollections(Config.empty).lintWithContext(env, code)
        findings.map { it.entity.ktElement.text?.lineSequence()?.first() }.toSet() shouldBe setOf(
            "mutableListOf(2)",
            "mutableListOf(1).apply { addAll(mutableListOf(2)) }",
            "if (flag) {",
            "mutableListOf(5)",
            "when (chain.size) {",
            "try {",
        )
        findings shouldHaveSize 6
    }

    @Test
    fun `distinguishes result expressions from earlier values and conditions`() {
        val code = """
        interface Reader {
            fun read(): List<Int>
        }
        fun choose(source: MutableList<Int>?) = source ?: (mutableListOf(1))
        fun size() = mutableListOf(2).size
        fun chooseIf() = if (mutableListOf(3).isEmpty()) {
            mutableListOf(4)
            mutableListOf(5)
        } else {
            mutableListOf(6)
        }
        """
        val findings = AvoidMutableCollections(Config.empty).lintWithContext(env, code)
        findings.map { it.entity.ktElement.text?.lineSequence()?.first() }.toSet() shouldBe setOf(
            "MutableList<Int>?",
            "source ?: (mutableListOf(1))",
            "mutableListOf(2)",
            "mutableListOf(3)",
            "mutableListOf(4)",
            "if (mutableListOf(3).isEmpty()) {",
        )
        findings shouldHaveSize 6
    }

    @Test
    fun `does not report mutable values assigned to read-only types`() {
        val code = """
        fun fill(values: MutableList<Int>) {
            val readOnly: List<Int> = values
            val size = values.size
            val copy = values.toList()
        }
        fun readOnlyView(values: MutableList<Int>): List<Int> = values
        """
        val findings = AvoidMutableCollections(Config.empty).lintWithContext(env, code)
        findings shouldHaveSize 2
    }

    @Test
    fun `does not report local aliases when private and local are allowed`() {
        val code = """
        fun fill(values: MutableList<Int>) {
            val alias = values
            alias.add(1)
        }
        """
        val config = TestConfig("allowPrivate" to true, "allowLocal" to true)
        val findings = AvoidMutableCollections(config).lintWithContext(env, code)
        findings shouldHaveSize 1
    }

    @Test
    fun `does not report inside kotlinx immutable mutate`() {
        val code = """
        import kotlinx.collections.immutable.mutate
        import kotlinx.collections.immutable.persistentListOf
        val shouldNotError = persistentListOf(1).mutate { it.addAll(mutableListOf(2)) }
        val shouldNotErrorEither = persistentListOf(1).mutate { list -> list.add(2) }
        val shouldError = mutableListOf(3)
        """
        val findings = AvoidMutableCollections(Config.empty).lintWithContext(env, code)
        findings shouldHaveSize 1
    }

    @Test
    fun `reports inside non-kotlinx functions named mutate`() {
        val code = """
        fun <T> List<T>.mutate(block: (MutableList<T>) -> Unit) = Unit
        val shouldError = listOf(1).mutate { mutableListOf(1) }
        """
        val findings = AvoidMutableCollections(Config.empty).lintWithContext(env, code)
        findings shouldHaveSize 2
    }

    @Test
    fun `does not report destructured lambda or loop parameters`() {
        val code = """
        val groups: Map<String, MutableList<Int>> = mapOf()
        val sizes = groups.map { (key, values) -> values.size }
        fun loop() {
            for ((key, values) in groups) values.size
            val (key, alias) = groups.entries.first()
        }
        """
        val findings = AvoidMutableCollections(Config.empty).lintWithContext(env, code)
        findings.map { it.entity.ktElement.text }.toSet() shouldBe setOf("MutableList<Int>", "alias")
        findings shouldHaveSize 2

        val allowLocal = TestConfig("allowPrivate" to true, "allowLocal" to true)
        val allowedFindings = AvoidMutableCollections(allowLocal).lintWithContext(env, code)
        allowedFindings.map { it.entity.ktElement.text } shouldBe listOf("MutableList<Int>")
    }

    @Test
    fun `reports results passed through wrappers once`() {
        val code = """
        fun make(): MutableList<Int>? = null
        val forced = make()!!
        val cast = mutableListOf(1) as MutableList<Int>
        fun annotated() = @Suppress("UNUSED") mutableListOf(2)
        fun labeled() = label@ mutableListOf(3)
        val readOnlyCast = mutableListOf(4) as List<Int>
        """
        val findings = AvoidMutableCollections(Config.empty).lintWithContext(env, code)
        findings.map { it.entity.ktElement.text }.toSet() shouldBe setOf(
            "MutableList<Int>?",
            "make()!!",
            "MutableList<Int>",
            "mutableListOf(1) as MutableList<Int>",
            "mutableListOf(2)",
            "mutableListOf(3)",
            "mutableListOf(4)",
        )
        findings shouldHaveSize 7
    }

    @Test
    fun `reports receivers unless the call returns its receiver`() {
        val code = """
        val scoped = mutableListOf(1).also { it.add(2) }
        val maybe = mutableListOf(3).takeIf { it.isNotEmpty() }
        val replaced = mutableListOf(4).let { mutableListOf(5) }
        val nested = mutableListOf(mutableListOf(6)).first()
        """
        val findings = AvoidMutableCollections(Config.empty).lintWithContext(env, code)
        // `mutableListOf(5)` is the value of `replaced`, so it is reported once there.
        findings.map { it.entity.ktElement.text }.toSet() shouldBe setOf(
            "mutableListOf(1).also { it.add(2) }",
            "mutableListOf(3).takeIf { it.isNotEmpty() }",
            "mutableListOf(4)",
            "mutableListOf(4).let { mutableListOf(5) }",
            "mutableListOf(mutableListOf(6))",
            "mutableListOf(6)",
            "mutableListOf(mutableListOf(6)).first()",
        )
        findings shouldHaveSize 7
    }

    @Test
    fun `counts a receiver chain and its copy separately`() {
        val code = """
        val copy = mutableListOf(1).also { it.clear() }.onEach { println(it) }.toMutableList()
        val size = (mutableListOf(2).takeUnless { it.isEmpty() })!!.also { it.clear() }.size
        val cast = (mutableListOf(3) as MutableCollection<Int>).also { it.clear() }.size
        """
        val findings = AvoidMutableCollections(Config.empty).lintWithContext(env, code)
        findings.map { it.entity.ktElement.text } shouldBe listOf(
            "mutableListOf(1)",
            "mutableListOf(1).also { it.clear() }.onEach { println(it) }.toMutableList()",
            "mutableListOf(2)",
            "mutableListOf(3)",
            "MutableCollection<Int>",
        )
    }

    @Test
    fun `deduplicates scope calls that directly return their receiver`() {
        val code = """
        val implicit = mutableListOf(1).let { it }
        val named = mutableListOf(2).let { items -> (items) }
        val scoped = mutableListOf(3).run { clear(); this }
        """
        val findings = AvoidMutableCollections(Config.empty).lintWithContext(env, code)
        findings.map { it.entity.ktElement.text } shouldBe listOf(
            "mutableListOf(1).let { it }",
            "mutableListOf(2).let { items -> (items) }",
            "mutableListOf(3).run { clear(); this }",
        )
    }

    @Test
    fun `reports once when let may return its receiver or a different list`() {
        val code = """
        val replace = false
        val maybeCopy = mutableListOf(1).let {
            if (replace) return@let mutableListOf(2)
            it
        }
        """
        // Either list can become `maybeCopy`, as with `if (replace) mutableListOf(2) else list`.
        val findings = AvoidMutableCollections(Config.empty).lintWithContext(env, code)
        findings.map { it.entity.ktElement.text?.lineSequence()?.first() } shouldBe listOf(
            "mutableListOf(1).let {",
        )
    }

    @Test
    fun `reports public expression bodies when private and local are allowed`() {
        val code = """
        fun exposed() = mutableListOf(1)
        val exposedProperty = mutableListOf(2)
        fun total() = mutableListOf(3).sum()
        private fun hidden() = mutableListOf(4)
        fun outer() {
            fun inner() = mutableListOf(5)
        }
        """
        val config = TestConfig("allowPrivate" to true, "allowLocal" to true)
        val findings = AvoidMutableCollections(config).lintWithContext(env, code)
        findings.map { it.entity.ktElement.text }.toSet() shouldBe setOf("mutableListOf(1)", "mutableListOf(2)")
        findings shouldHaveSize 2
    }

    @Test
    fun `allows read only function results and local functions in initializers and getters`() {
        val code = """
        fun readOnly(): List<Int> = mutableListOf(1)
        fun parenthesized(): List<Int> = (mutableListOf(2))
        fun block(): List<Int> { return mutableListOf(3) }
        fun exposed() = mutableListOf(4)
        class Container {
            init {
                fun hidden() = mutableListOf(5)
                class Local {
                    fun hiddenMember() = mutableListOf(6)
                }
            }
            val size get(): Int {
                fun hidden() = mutableListOf(7)
                return 0
            }
        }
        """
        val config = TestConfig("allowPrivate" to true, "allowLocal" to true)
        val findings = AvoidMutableCollections(config).lintWithContext(env, code)
        findings.map { it.entity.ktElement.text } shouldBe listOf("mutableListOf(4)")
    }

    @Test
    fun `reports a getter return type once`() {
        val code = """
        val typed get(): MutableList<Int> = mutableListOf(1)
        val inferred get() = mutableListOf(2)
        """
        val findings = AvoidMutableCollections(Config.empty).lintWithContext(env, code)
        findings.map { it.entity.ktElement.text } shouldBe listOf("MutableList<Int>", "mutableListOf(2)")
    }

    @Test
    fun `uses a getter type for result calls and keeps independent factories`() {
        val code = """
        val expression get(): MutableList<Int> = mutableListOf(mutableListOf(1).size)
        val block get(): MutableList<Int> {
            val size = mutableListOf(2).size
            return if (size > 0) mutableListOf(3) else mutableListOf(4)
        }
        val labeledReturn get(): MutableList<Int> {
            val size = run { return@run mutableListOf(5) }.size
            run { if (size > 0) return mutableListOf(6) }
            return mutableListOf(7)
        }
        """
        val findings = AvoidMutableCollections(Config.empty).lintWithContext(env, code)
        findings.map { it.entity.ktElement.text } shouldBe listOf(
            "MutableList<Int>",
            "mutableListOf(1)",
            "MutableList<Int>",
            "mutableListOf(2)",
            "MutableList<Int>",
            "mutableListOf(5)",
        )
    }

    @Test
    fun `reports a collection once through ifEmpty and let returning its receiver`() {
        val code = """
        val fallback = mutableListOf(1).ifEmpty { mutableListOf(2) }
        val returned = mutableListOf(3).let { return@let it }
        val chained = mutableListOf(4).let { it.also { it.add(5) } }
        val replaced = mutableListOf(6).let { mutableListOf(7) }.size
        """
        val findings = AvoidMutableCollections(Config.empty).lintWithContext(env, code)
        findings.map { it.entity.ktElement.text } shouldBe listOf(
            "mutableListOf(1).ifEmpty { mutableListOf(2) }",
            "mutableListOf(3).let { return@let it }",
            "mutableListOf(4).let { it.also { it.add(5) } }",
            "mutableListOf(6)",
            "mutableListOf(7)",
        )
    }

    @Test
    fun `reports a view of a new collection once`() {
        val code = """
        val keys = mutableMapOf(1 to 2).keys
        val iterator = mutableListOf(1).iterator()
        val view = mutableListOf(1, 2).subList(0, 1)
        val reversed = mutableListOf(1, 2).asReversed()
        val implicit = mutableListOf(3).run { subList(0, 1) }.size
        val copy = mutableListOf(4).toMutableList()
        """
        val findings = AvoidMutableCollections(Config.empty).lintWithContext(env, code)
        findings.map { it.entity.ktElement.text } shouldBe listOf(
            "mutableMapOf(1 to 2).keys",
            "mutableListOf(1).iterator()",
            "mutableListOf(1, 2).subList(0, 1)",
            "mutableListOf(1, 2).asReversed()",
            "mutableListOf(3)",
            "mutableListOf(4)",
            "mutableListOf(4).toMutableList()",
        )
    }

    @Test
    fun `follows branch, elvis, and cast receivers to the collections they return`() {
        val code = """
        fun make(): List<Int>? = null
        fun sizes(flag: Boolean): Int {
            val chosen = (if (flag) mutableListOf(1) else mutableListOf(2)).also { it.clear() }.size
            val matched = (
                when (flag) {
                    true -> mutableListOf(3)
                    else -> mutableListOf(4)
                }
            ).also { it.clear() }.size
            val recovered = (
                try {
                    mutableListOf(5)
                } catch (exception: Throwable) {
                    mutableListOf(6)
                }
            ).also { it.clear() }.size
            val fallback = (make() as? MutableList<Int> ?: mutableListOf(7)).also { it.clear() }.size
            val cast = (listOf(8) as MutableList<Int>).also { it.clear() }.size
            return chosen + matched + recovered + fallback + cast
        }
        """
        val findings = AvoidMutableCollections(Config.empty).lintWithContext(env, code)
        findings.map { it.entity.ktElement.text } shouldBe listOf(
            "mutableListOf(1)",
            "mutableListOf(2)",
            "mutableListOf(3)",
            "mutableListOf(4)",
            "mutableListOf(5)",
            "mutableListOf(6)",
            "MutableList<Int>",
            "mutableListOf(7)",
            "MutableList<Int>",
        )
    }

    @Test
    fun `does not report receiver returning calls on declared collections again`() {
        val code = """
        val source = mutableListOf(1)
        fun fill(list: MutableList<Int>) {
            list.apply { add(1) }
            source.also { it.clear() }.size
        }
        fun MutableList<Int>.trim() {
            subList(0, 1).clear()
            this.subList(0, 1).clear()
        }
        fun copy(list: List<Int>) = list.toMutableList().also { it.clear() }.size
        """
        val findings = AvoidMutableCollections(Config.empty).lintWithContext(env, code)
        findings.map { it.entity.ktElement.text } shouldBe listOf(
            "mutableListOf(1)",
            "MutableList<Int>",
            "MutableList<Int>",
            "toMutableList()",
        )
    }

    @Test
    fun `reports a collection returned from a scope function lambda once`() {
        val code = """
        val made = run { mutableListOf(1) }
        fun typed(): MutableList<Int> = run { mutableListOf(2) }
        val size = run { mutableListOf(3) }.size
        val labeled = run { return@run mutableListOf(4) }
        val lazyList by lazy { mutableListOf(5) }
        """
        val findings = AvoidMutableCollections(Config.empty).lintWithContext(env, code)
        findings.map { it.entity.ktElement.text } shouldBe listOf(
            "run { mutableListOf(1) }",
            "MutableList<Int>",
            "mutableListOf(3)",
            "run { return@run mutableListOf(4) }",
            "lazy { mutableListOf(5) }",
        )
    }

    @Test
    fun `only deduplicates results of known forwarding callbacks`() {
        val code = """
        fun <T> keep(value: T, observe: () -> T): T {
            println(observe())
            return value
        }
        val existing = mutableListOf(1)
        val retained = keep(existing) { mutableListOf(2) }
        val made = with(Unit) { mutableListOf(3) }
        val fromFallback = listOf<MutableList<Int>>().getOrElse(0) { mutableListOf(4) }
        val folded = Result.success(1).fold({ mutableListOf(it) }, { mutableListOf(0) })
        inline fun <T> measured(block: () -> T): T = block()
        val timed = measured { mutableListOf(6) }
        """
        val findings = AvoidMutableCollections(Config.empty).lintWithContext(env, code)
        findings.map { it.entity.ktElement.text } shouldBe listOf(
            "mutableListOf(1)",
            "keep(existing) { mutableListOf(2) }",
            "mutableListOf(2)",
            "with(Unit) { mutableListOf(3) }",
            "listOf<MutableList<Int>>().getOrElse(0) { mutableListOf(4) }",
            "MutableList<Int>",
            "Result.success(1).fold({ mutableListOf(it) }, { mutableListOf(0) })",
            "measured { mutableListOf(6) }",
            "mutableListOf(6)",
        )
    }

    @Test
    fun `deduplicates use, which returns its lambda result`() {
        // `AutoCloseable` is a Java type on the JVM. It resolves on Ubuntu and Windows but not macOS (see CLAUDE.md).
        val code = """
        class Resource : AutoCloseable {
            override fun close() = Unit
        }
        val closed = Resource().use { mutableListOf(1) }
        """
        val findings = AvoidMutableCollections(Config.empty).lintWithContext(env, code)
        findings.map { it.entity.ktElement.text } shouldBe listOf("Resource().use { mutableListOf(1) }")
    }

    @Test
    fun `deduplicates standard library calls that return their lambda result`() {
        val code = """
        fun accumulate() {
            println(listOf(1).fold(mutableListOf<Int>()) { acc, x -> acc.apply { add(x) } })
            println(listOf(mutableListOf(2)).reduce { a, b -> a.apply { addAll(b) } })
            println(sequenceOf(3).fold(mutableSetOf<Int>()) { acc, x -> acc.apply { add(x) } })
        }
        val fallback = listOf<MutableList<Int>>().elementAtOrElse(0) { mutableListOf(4) }
        val letters = "x".fold(mutableListOf<Char>()) { _, c -> mutableListOf(c) }
        val indices = "x".foldIndexed(mutableListOf<Int>()) { i, _, _ -> mutableListOf(i) }
        val reversed = "x".foldRight(mutableListOf<Char>()) { c, _ -> mutableListOf(c) }
        val reversedIndices = "x".foldRightIndexed(mutableListOf<Int>()) { i, _, _ -> mutableListOf(i) }
        """
        val findings = AvoidMutableCollections(Config.empty).lintWithContext(env, code)
        findings.map { it.entity.ktElement.text } shouldBe listOf(
            "mutableListOf<Int>()",
            "mutableListOf(2)",
            "mutableSetOf<Int>()",
            "listOf<MutableList<Int>>().elementAtOrElse(0) { mutableListOf(4) }",
            "MutableList<Int>",
            "\"x\".fold(mutableListOf<Char>()) { _, c -> mutableListOf(c) }",
            "mutableListOf<Char>()",
            "\"x\".foldIndexed(mutableListOf<Int>()) { i, _, _ -> mutableListOf(i) }",
            "mutableListOf<Int>()",
            "\"x\".foldRight(mutableListOf<Char>()) { c, _ -> mutableListOf(c) }",
            "mutableListOf<Char>()",
            "\"x\".foldRightIndexed(mutableListOf<Int>()) { i, _, _ -> mutableListOf(i) }",
            "mutableListOf<Int>()",
        )
    }

    @Test
    fun `deduplicates coroutine builders that return their lambda result`() {
        val code = """
        import kotlinx.coroutines.Dispatchers
        import kotlinx.coroutines.coroutineScope
        import kotlinx.coroutines.runBlocking
        import kotlinx.coroutines.withContext

        suspend fun make(): MutableList<Int> = withContext(Dispatchers.Default) { mutableListOf(1) }
        suspend fun scoped() = coroutineScope { mutableListOf(2) }
        val blocked = runBlocking { mutableListOf(3) }
        """
        val findings = AvoidMutableCollections(Config.empty).lintWithContext(env, code)
        findings.map { it.entity.ktElement.text } shouldBe listOf(
            "MutableList<Int>",
            "coroutineScope { mutableListOf(2) }",
            "runBlocking { mutableListOf(3) }",
        )
    }

    @Test
    fun `reports a lazy delegate like an initializer and not its later uses`() {
        val code = """
        val lazyItems by lazy { mutableListOf(1) }
        fun useLazy() {
            lazyItems.also { it.clear() }
        }
        val typedLazy: MutableList<Int> by lazy { mutableListOf(2) }
        val readOnlyLazy: List<Int> by lazy { mutableListOf(3) }
        fun localLazy() {
            val items by lazy { mutableListOf(4) }
            items.takeIf { it.isNotEmpty() }
        }
        private val hiddenLazy by lazy { mutableListOf(5) }
        val hiddenSize = hiddenLazy.also { it.clear() }.size
        """
        val strict = AvoidMutableCollections(Config.empty).lintWithContext(env, code)
        strict.map { it.entity.ktElement.text } shouldBe listOf(
            "lazy { mutableListOf(1) }",
            "MutableList<Int>",
            "mutableListOf(3)",
            "lazy { mutableListOf(4) }",
            "lazy { mutableListOf(5) }",
        )

        val config = TestConfig("allowPrivate" to true, "allowLocal" to true)
        val permissive = AvoidMutableCollections(config).lintWithContext(env, code)
        permissive.map { it.entity.ktElement.text } shouldBe listOf(
            "lazy { mutableListOf(1) }",
            "MutableList<Int>",
            "also { it.clear() }",
        )
    }

    @Test
    fun `uses the same reporting policy for qualified and wrapped lazy delegates`() {
        val code = """
        val qualified by kotlin.lazy { mutableListOf(1) }
        val size = qualified.also { it.clear() }.size
        val wrapped by (lazy { mutableListOf(2) })
        val wrappedSize = wrapped.also { it.clear() }.size
        val typed: MutableList<Int> by (kotlin.lazy { mutableListOf(3) })
        val readOnly: List<Int> by kotlin.lazy { mutableListOf(4) }
        """
        val strict = AvoidMutableCollections(Config.empty).lintWithContext(env, code)
        val expected = listOf("kotlin.lazy { mutableListOf(1) }", "lazy { mutableListOf(2) }", "MutableList<Int>")
        strict.map { it.entity.ktElement.text } shouldBe expected + "mutableListOf(4)"

        val config = TestConfig("allowPrivate" to true, "allowLocal" to true)
        val permissive = AvoidMutableCollections(config).lintWithContext(env, code)
        permissive.map { it.entity.ktElement.text } shouldBe expected
    }

    @Test
    fun `reports a lazy initializer separately when getValue transforms it`() {
        val code = """
        import kotlin.reflect.KProperty

        operator fun <T> Lazy<List<T>>.getValue(self: Any?, property: KProperty<*>) = value.toMutableSet()
        val output by lazy { mutableListOf(1) }
        """
        val findings = AvoidMutableCollections(Config.empty).lintWithContext(env, code)
        findings.map { it.entity.ktElement.text } shouldBe listOf(
            "value.toMutableSet()",
            "val output by lazy { mutableListOf(1) }",
            "mutableListOf(1)",
        )
    }

    @Test
    fun `reports a lazy initializer separately when provideDelegate transforms it`() {
        val code = """
        import kotlin.reflect.KProperty

        operator fun <T> Lazy<List<T>>.provideDelegate(self: Any?, property: KProperty<*>) = lazy { value.toMutableSet() }
        val output by lazy { mutableListOf(1) }
        """
        val findings = AvoidMutableCollections(Config.empty).lintWithContext(env, code)
        findings.map { it.entity.ktElement.text } shouldBe listOf(
            "toMutableSet()",
            "val output by lazy { mutableListOf(1) }",
            "mutableListOf(1)",
        )
    }

    @Test
    fun `checks nested identity calls within the file visit budget`() {
        val depth = 20
        val chain = (1..depth).reversed().fold("x$depth") { result, level ->
            "x${level - 1}.let<MutableList<Int>, MutableList<Int>> { x$level: MutableList<Int> -> $result }"
        }
        val rule = AvoidMutableCollections(Config.empty)
        val findings = assertTimeout(Duration.ofSeconds(10)) {
            rule.lintWithContext(env, "fun process(x0: MutableList<Int>) { println($chain) }")
        }
        // The function parameter and each nested call's two type arguments and lambda parameter are explicit.
        findings.map { it.entity.ktElement.text } shouldBe List(1 + depth * 3) { "MutableList<Int>" }
    }

    @Test
    fun `reports a value escaping an allowed local scope`() {
        val code = """
        val escaped = listOf(1).let { val local = mutableListOf(2); local }.size
        val castEscaped = listOf(3).let { it as MutableList<Int> }.size
        """
        val config = TestConfig("allowPrivate" to true, "allowLocal" to true)
        val findings = AvoidMutableCollections(config).lintWithContext(env, code)
        findings.map { it.entity.ktElement.text } shouldBe listOf(
            "let { val local = mutableListOf(2); local }",
            "let { it as MutableList<Int> }",
        )
    }

    @Test
    fun `only deduplicates receivers whose source declaration can report`() {
        val code = """
        private val hidden = mutableListOf(1)
        val hiddenSize = hidden.also { it.clear() }.size
        val visible = mutableListOf(2)
        val visibleSize = visible.also { it.clear() }.size
        """
        val strict = AvoidMutableCollections(Config.empty).lintWithContext(env, code)
        strict.map { it.entity.ktElement.text } shouldBe listOf("mutableListOf(1)", "mutableListOf(2)")

        val config = TestConfig("allowPrivate" to true, "allowLocal" to true)
        val permissive = AvoidMutableCollections(config).lintWithContext(env, code)
        permissive.map { it.entity.ktElement.text } shouldBe listOf("also { it.clear() }", "mutableListOf(2)")
    }

    @Test
    fun `reports definitely mutable views of platform values`() {
        // A platform type is the subject here, so this snippet needs a Java type. CI checks it on Ubuntu and Windows.
        val code = """
        fun use() {
            val javaList = java.util.Collections.singletonList(1)
            javaList.asReversed().clear()
        }
        """
        val findings = AvoidMutableCollections(Config.empty).lintWithContext(env, code)
        findings.map { it.entity.ktElement.text } shouldBe listOf("asReversed()")
    }

    @Test
    fun `uses a declared result type only for the value it declares`() {
        val code = """
        val copied = mutableListOf(1)
            get(): MutableList<Int> = field.toMutableList()
        fun nested(): MutableList<Int> = mutableListOf(mutableListOf(2).size)
        fun copy(): MutableList<Int> = mutableListOf(3).toMutableList()
        fun block(flag: Boolean): MutableList<Int> {
            if (flag) return mutableListOf(4)
            return mutableListOf(5)
        }
        fun defaulted(items: MutableList<Int> = mutableListOf(6)) = items.size
        """
        val findings = AvoidMutableCollections(Config.empty).lintWithContext(env, code)
        findings.map { it.entity.ktElement.text } shouldBe listOf(
            "mutableListOf(1)",
            "MutableList<Int>",
            "MutableList<Int>",
            "mutableListOf(2)",
            "MutableList<Int>",
            "mutableListOf(3)",
            "MutableList<Int>",
            "MutableList<Int>",
        )
    }

    @Test
    fun `reports lambda signatures an exposed expression body can return`() {
        val code = """
        interface Listener {
            fun on(items: MutableList<Int>)
        }
        fun exposed() = { list: MutableList<Int> -> list.size }
        fun exposedAnonymous() = fun(list: MutableList<Int>): Int = list.size
        fun count(values: List<Int>) = values.toMutableList().let { list: MutableList<Int> -> list.size }
        fun listener() = object : Listener {
            override fun on(items: MutableList<Int>) = Unit
        }
        fun local() {
            val sizeOf = { list: MutableList<Int> -> list.size }
        }
        fun outer() {
            fun inner() = { list: MutableList<Int> -> list.size }
        }
        """
        val config = TestConfig("allowPrivate" to true, "allowLocal" to true)
        val findings = AvoidMutableCollections(config).lintWithContext(env, code)
        val enclosingFunctions = findings.map { finding ->
            finding.entity.ktElement.parents.filterIsInstance<KtNamedFunction>().firstNotNullOfOrNull { it.name }
        }
        enclosingFunctions shouldBe listOf("on", "exposed", "exposedAnonymous")
    }

    @Test
    fun `allows a lambda in an inferred Any result and reports nullable function signatures`() {
        val code = """
        fun widened(flag: Boolean) = if (flag) { { items: MutableList<Int> -> items.size } } else 1
        fun exposed(flag: Boolean) = if (flag) { { items: MutableSet<Int> -> items.size } } else null
        class Callbacks(val flag: Boolean) {
            val widened get() = if (flag) { { items: MutableList<Int> -> items.size } } else 1
            val exposed get() = if (flag) { { items: MutableMap<Int, Int> -> items.size } } else null
        }
        """
        val config = TestConfig("allowPrivate" to true, "allowLocal" to true)
        val findings = AvoidMutableCollections(config).lintWithContext(env, code)
        findings.map { it.entity.ktElement.text } shouldBe listOf("MutableSet<Int>", "MutableMap<Int, Int>")
    }

    @Test
    fun `reports only the mutable slots exposed by a returned function`() {
        val code = """
        fun widened(flag: Boolean) = if (flag) {
            fun(items: MutableSet<Int>): MutableList<Int> = mutableListOf()
        } else {
            fun(items: MutableSet<Int>): List<Int> = emptyList()
        }
        fun cast() = (fun(): MutableList<Int> = mutableListOf()) as (() -> List<Int>)
        fun keepsReturn() = fun(): MutableMap<Int, Int> = mutableMapOf()
        fun keepsTypeArgument() = { items: List<MutableSet<Long>> -> items.size }
        fun keepsReceiver() = fun MutableList<Long>.(): Int = size
        """
        val config = TestConfig("allowPrivate" to true, "allowLocal" to true)
        val findings = AvoidMutableCollections(config).lintWithContext(env, code)
        findings.map { it.entity.ktElement.text } shouldBe listOf(
            "MutableSet<Int>",
            "MutableSet<Int>",
            "MutableMap<Int, Int>",
            "MutableSet<Long>",
            "MutableList<Long>",
        )
    }

    @Test
    fun `reports mutable signatures in directly returned nested functions`() {
        val code = """
        fun nested() = { { items: MutableSet<Int> -> items.size } }
        fun anonymous() = fun() = { items: MutableList<Long> -> items.size }
        fun forwarded() = run { { { items: MutableMap<Int, Int> -> items.size } } }
        fun labeled() = outer@ { return@outer { items: MutableList<Short> -> items.size } }
        fun widened() = { ({ items: MutableList<Int> -> items.size }) as Any }
        fun discarded() = { { items: MutableList<Int> -> items.size }; 0 }
        private fun hidden() = { { items: MutableSet<Int> -> items.size } }
        fun local() { val hidden = { { items: MutableSet<Int> -> items.size } }; hidden() }
        """
        val config = TestConfig("allowPrivate" to true, "allowLocal" to true)
        val findings = AvoidMutableCollections(config).lintWithContext(env, code)
        findings.map { it.entity.ktElement.text } shouldBe listOf(
            "MutableSet<Int>",
            "MutableList<Long>",
            "MutableMap<Int, Int>",
            "MutableList<Short>",
        )
    }

    @Test
    fun `reports mutable slots that a returned function widens`() {
        val code = """
        fun returns(flag: Boolean) = if (flag) {
            fun(): MutableList<Int> = mutableListOf()
        } else {
            fun(): MutableSet<Int> = mutableSetOf()
        }
        fun nested(flag: Boolean) = if (flag) {
            fun(): List<MutableList<Long>> = emptyList()
        } else {
            fun(): Set<MutableSet<Long>> = emptySet()
        }
        fun parameters(flag: Boolean) = if (flag) {
            { items: MutableList<Byte> -> items.size }
        } else {
            { items: MutableSet<Byte> -> items.size }
        }
        fun readOnly(flag: Boolean) = if (flag) {
            fun(): MutableList<Short> = mutableListOf()
        } else {
            fun(): List<Short> = emptyList()
        }
        fun destructured() = { (first: MutableCollection<Char>, _): Pair<MutableList<Char>, Int> -> first.size }
        """
        val config = TestConfig("allowPrivate" to true, "allowLocal" to true)
        val findings = AvoidMutableCollections(config).lintWithContext(env, code)
        findings.map { it.entity.ktElement.text } shouldBe listOf(
            "MutableList<Int>",
            "MutableSet<Int>",
            "MutableList<Long>",
            "MutableSet<Long>",
            "MutableList<Char>",
        )
    }

    @Test
    fun `does not crash on a vararg in a function type`() {
        val code = """
        fun typed(callback: (vararg items: MutableList<Int>) -> Unit) {}
        fun untyped(callback: (vararg MutableSet<Int>) -> Unit) {}
        fun ordinary(vararg values: MutableList<Long>) = values.size
        """
        val findings = AvoidMutableCollections(Config.empty)
            .lintWithContext(env, code, allowCompilationErrors = true)
        findings.map { it.entity.ktElement.text } shouldBe listOf(
            "MutableList<Int>",
            "MutableSet<Int>",
            "MutableList<Long>",
        )
    }

    @Test
    fun `reports mutable context parameters of anonymous functions`() {
        val code = """
        fun handler() = context(items: MutableList<Int>) fun() { items.clear() }
        fun mixed() = context(first: MutableSet<Int>) fun(second: List<Int>): MutableMap<Int, Int> =
            mutableMapOf(second.size to first.size)
        fun nested() = context(groups: Map<Int, MutableList<Long>>) fun(): Int = groups.size
        fun callback() = context(callback: (MutableSet<Short>) -> Unit) fun() {}
        fun readOnly() = context(items: List<Long>) fun(): Int = items.size
        private fun hidden() = context(items: MutableSet<Long>) fun() { items.clear() }
        """
        val exposed = listOf(
            "MutableList<Int>",
            "MutableSet<Int>",
            "MutableMap<Int, Int>",
            "MutableList<Long>",
            "MutableSet<Short>",
        )
        val config = TestConfig("allowPrivate" to true, "allowLocal" to true)
        AvoidMutableCollections(config).lintWithContext(env, code).map { it.entity.ktElement.text } shouldBe exposed
        AvoidMutableCollections(Config.empty).lintWithContext(env, code).map { it.entity.ktElement.text } shouldBe
            exposed + "MutableSet<Long>"
    }

    @Test
    fun `resolves written alias arguments inside an anonymous context parameter`() {
        val code = """
        typealias Flipped<A, B> = Pair<B, A>
        typealias Wrapped<T> = List<List<T>>
        typealias Deep<A, B> = Wrapped<Flipped<A, B>>
        typealias Unused<T> = String
        fun flipped() = context(value: Flipped<MutableList<Int>, String>) fun() {}
        fun wrapped() = context(value: Wrapped<MutableSet<Long>>) fun() {}
        fun deep() = context(value: Deep<Nothing, Wrapped<MutableMap<Int, Int>>>) fun() {}
        fun unused() = context(value: Unused<MutableList<Byte>>) fun() {}
        """.trimIndent()
        val exposed = listOf(
            5 to "MutableList<Int>",
            6 to "MutableSet<Long>",
            7 to "MutableMap<Int, Int>",
        )
        val config = TestConfig("allowPrivate" to true, "allowLocal" to true)
        AvoidMutableCollections(config).lintWithContext(env, code).map {
            it.entity.location.source.line to it.entity.ktElement.text
        } shouldBe exposed
        AvoidMutableCollections(Config.empty).lintWithContext(env, code).map {
            it.entity.location.source.line to it.entity.ktElement.text
        } shouldBe exposed + (8 to "MutableList<Byte>")
    }

    @Test
    fun `resolves generic type annotations in anonymous context parameters`() {
        val code = """
        import kotlin.collections.MutableList as Items
        @Target(AnnotationTarget.TYPE) annotation class Mark<T>()
        fun <T> annotated() = context(value: @Mark<Items<T>> String) fun() {}
        fun nested() = context(value: List<@Mark<MutableSet<Long>> String>) fun() {}
        fun readOnly() = context(value: @Mark<List<Int>> MutableSet<Int>) fun() {}
        """.trimIndent()
        AvoidMutableCollections(Config.empty).lintWithContext(env, code).map {
            it.entity.location.source.line to it.entity.ktElement.text
        } shouldBe listOf(3 to "Items<T>", 4 to "MutableSet<Long>", 5 to "@Mark<List<Int>> MutableSet<Int>")
        val config = TestConfig("allowPrivate" to true, "allowLocal" to true)
        AvoidMutableCollections(config).lintWithContext(env, code).map { it.entity.ktElement.text } shouldBe
            listOf("@Mark<List<Int>> MutableSet<Int>")
    }

    @Test
    fun `aligns mixed callback inputs without shifting implicit slots`() {
        val code = """
        fun mixedContext(flag: Boolean) = if (flag) {
            context(first: MutableList<*>) fun(other: MutableList<String>): Int = first.size + other.size
        } else {
            fun(items: MutableSet<*>, other: MutableList<String>): Int = items.size + other.size
        }
        fun mixedReceiver(flag: Boolean) = if (flag) {
            fun MutableList<Int>.(other: MutableList<Char>): Int = size + other.size
        } else {
            fun(items: MutableSet<Int>, other: MutableList<Char>): Int = items.size + other.size
        }
        fun adapted() = run<(MutableList<Long>, Int) -> Int> {
            context(items: MutableList<Long>) fun(n: Int) = items.size + n
        }
        fun expectedReceiver() = run<MutableList<Int>.(MutableMap<Char, Char>) -> Int> {
            { map: MutableMap<Char, Char> -> size + map.size }
        }
        """.trimIndent()
        val config = TestConfig("allowPrivate" to true, "allowLocal" to true)
        val findings = AvoidMutableCollections(config).lintWithContext(env, code)
        findings.map {
            it.entity.location.source.line to ((it.entity.ktElement as? KtNamedFunction)?.name ?: it.entity.ktElement.text)
        } shouldBe listOf(
            2 to "MutableList<String>",
            4 to "MutableList<String>",
            7 to "MutableList<Char>",
            9 to "MutableList<Char>",
            12 to "MutableList<Long>",
            14 to "expectedReceiver",
            15 to "MutableMap<Char, Char>",
        )
        findings.single { it.entity.location.source.line == 14 }.message shouldBe
            "expectedReceiver exposes mutable collections at receiver (MutableList<Int>)"
    }

    @Test
    fun `preserves nested mutable input arguments when a callback narrows`() {
        val code = """
        fun handlers(flag: Boolean) = if (flag) {
            { items: Collection<MutableList<Int>> -> items.size }
        } else {
            { items: List<MutableList<Int>> -> items.size }
        }
        fun nested(flag: Boolean) = if (flag) {
            fun(): (Collection<MutableSet<Long>>) -> Unit = TODO()
        } else {
            fun(): (List<MutableSet<Long>>) -> Unit = TODO()
        }
        """.trimIndent()
        val config = TestConfig("allowPrivate" to true, "allowLocal" to true)
        AvoidMutableCollections(config).lintWithContext(env, code).map {
            it.entity.location.source.line to it.entity.ktElement.text
        } shouldBe listOf(
            2 to "MutableList<Int>",
            4 to "MutableList<Int>",
            7 to "MutableSet<Long>",
            9 to "MutableSet<Long>",
        )
    }

    @Test
    fun `only reports written arguments carried through a generic supertype`() {
        // Java generic supertype mapping is the subject of `javaSupertype`; CI checks it on Ubuntu and Windows.
        val code = """
        interface Out<out T>
        class Left<Unused> : Out<MutableList<Int>>
        class Right : Out<MutableSet<Int>>
        class Forward<T> : Out<List<T>>
        fun erased(flag: Boolean) = if (flag) {
            fun(): Left<MutableList<Int>> = TODO()
        } else {
            fun(): Right = TODO()
        }
        fun retained(flag: Boolean) = if (flag) {
            fun(): Forward<MutableList<Long>> = TODO()
        } else {
            fun(): Out<Set<MutableSet<Long>>> = TODO()
        }
        fun javaSupertype(flag: Boolean) = if (flag) {
            fun(): java.util.ArrayList<MutableSet<Short>> = TODO()
        } else {
            fun(): List<MutableList<Short>> = TODO()
        }
        """.trimIndent()
        val config = TestConfig("allowPrivate" to true, "allowLocal" to true)
        AvoidMutableCollections(config).lintWithContext(env, code).map {
            val site = if (it.entity.ktElement is KtNamedFunction) it.message else it.entity.ktElement.text
            it.entity.location.source.line to site
        } shouldBe listOf(
            2 to "MutableList<Int>",
            3 to "MutableSet<Int>",
            // Left's unused argument disappears. The common Out result independently exposes a mutable type.
            5 to "erased exposes mutable collections at return → argument 1 (MutableCollection<Int>)",
            11 to "MutableList<Long>",
            13 to "MutableSet<Long>",
            16 to "MutableSet<Short>",
            18 to "MutableList<Short>",
        )
    }

    @Test
    fun `only reports narrowed inputs carried through the exposed class's own parameters`() {
        val code = """
        interface Out<out T>
        class Left<U> : Out<MutableList<Int>>
        class Right<U> : Out<U>
        class Nested<U> : Out<List<U>>
        class SetBox : Out<MutableSet<Int>>
        fun fixedArgument(flag: Boolean) = if (flag) {
            { items: Out<MutableList<Int>> -> items.hashCode() }
        } else {
            { items: Left<String> -> items.hashCode() }
        }
        fun fixedSubtype(flag: Boolean) = if (flag) {
            { items: Out<MutableCollection<Int>> -> items.hashCode() }
        } else {
            { items: SetBox -> items.hashCode() }
        }
        fun fixedCast() = (fun(): Out<MutableList<Int>> = TODO()) as (() -> Left<String>)
        fun forwarded(flag: Boolean) = if (flag) {
            { items: Out<MutableList<Long>> -> items.hashCode() }
        } else {
            { items: Right<MutableList<Long>> -> items.hashCode() }
        }
        fun nested(flag: Boolean) = if (flag) {
            { items: Out<Collection<MutableSet<Long>>> -> items.hashCode() }
        } else {
            { items: Nested<MutableSet<Long>> -> items.hashCode() }
        }
        """.trimIndent()
        val config = TestConfig("allowPrivate" to true, "allowLocal" to true)
        AvoidMutableCollections(config).lintWithContext(env, code).map {
            it.entity.location.source.line to it.entity.ktElement.text
        } shouldBe listOf(
            2 to "MutableList<Int>",
            5 to "MutableSet<Int>",
            18 to "MutableList<Long>",
            20 to "MutableList<Long>",
            23 to "MutableSet<Long>",
            25 to "MutableSet<Long>",
        )
    }

    @Test
    fun `reports narrowed inputs when nested contravariance widens the written argument`() {
        val code = """
        interface In<in T>
        class Child<U> : In<Collection<U>>
        open class Parent<A, B>
        class Reordered<A, B> : Parent<B, A>()
        class ReorderedChild<U> : In<Parent<Long, U>>
        private val narrowed = { items: Child<MutableSet<Int>> -> items.hashCode() }
        private val reorderedHandler = { items: ReorderedChild<MutableList<Long>> -> items.hashCode() }
        fun nested(flag: Boolean) = if (flag) {
            { items: In<List<MutableSet<Int>>> -> items.hashCode() }
        } else narrowed
        fun reordered(flag: Boolean) = if (flag) {
            { items: In<Reordered<MutableList<Long>, Long>> -> items.hashCode() }
        } else reorderedHandler
        """.trimIndent()
        val config = TestConfig("allowPrivate" to true, "allowLocal" to true)
        AvoidMutableCollections(config).lintWithContext(env, code).map {
            it.entity.location.source.line to it.entity.ktElement.text
        } shouldBe listOf(9 to "MutableSet<Int>", 12 to "MutableList<Long>")
    }

    @Test
    fun `reports narrowed inputs forwarded through enclosing class parameters`() {
        val code = """
        interface Out<out T> { fun value(): T }
        class Outer<T> { abstract inner class Inner<U> : Out<Pair<T, U>> }
        fun nested(flag: Boolean) = if (flag) {
            { items: Out<Pair<MutableSet<Int>, MutableList<Long>>> -> items.value().second.size }
        } else {
            { items: Outer<MutableSet<Int>>.Inner<MutableList<Long>> -> items.value().second.size }
        }
        """.trimIndent()
        val config = TestConfig("allowPrivate" to true, "allowLocal" to true)
        AvoidMutableCollections(config).lintWithContext(env, code).map {
            it.entity.location.source.line to it.entity.ktElement.text
        } shouldBe listOf(
            4 to "MutableSet<Int>",
            4 to "MutableList<Long>",
            6 to "MutableSet<Int>",
            6 to "MutableList<Long>",
        )
    }

    @Test
    fun `reports mutable bounds of forwarded star projections in narrowed inputs`() {
        val code = """
        interface Out<out T> { fun value(): T }
        @Suppress("AvoidMutableCollections")
        abstract class Bounded<U : MutableList<Int>> : Out<U>
        abstract class Unbounded<U> : Out<U>
        @Suppress("AvoidMutableCollections")
        abstract class Deep<U : List<MutableSet<Int>>> : Out<U>
        abstract class Substituted<A, U : List<A>> : Out<U>
        fun bounded(flag: Boolean) = if (flag) {
            { items: Out<MutableList<Int>> -> items.value().clear() }
        } else {
            { items: Bounded<*> -> items.value().clear() }
        }
        fun unbounded() = (fun(): Out<MutableList<Int>> = TODO()) as (() -> Unbounded<*>)
        fun deep(flag: Boolean) = if (flag) {
            { items: Out<List<MutableSet<Int>>> -> items.value().size }
        } else {
            { items: Deep<*> -> items.value().size }
        }
        fun substituted(flag: Boolean) = if (flag) {
            { items: Out<List<MutableSet<Int>>> -> items.value().size }
        } else {
            { items: Substituted<MutableSet<Int>, *> -> items.value().size }
        }
        """.trimIndent()
        val config = TestConfig("allowPrivate" to true, "allowLocal" to true)
        AvoidMutableCollections(config).lintWithContext(env, code).map {
            it.entity.location.source.line to it.entity.ktElement.text
        } shouldBe listOf(
            9 to "MutableList<Int>",
            11 to "Bounded<*>",
            15 to "MutableSet<Int>",
            17 to "Deep<*>",
            20 to "MutableSet<Int>",
            22 to "MutableSet<Int>",
        )
    }

    @Test
    fun `reports the specific exposed occurrence of a repeated written type`() {
        val code = """
        fun repeated(flag: Boolean) = if (flag) {
            fun(): Pair<MutableList<Int>, MutableList<Int>> = TODO()
        } else {
            fun(): Pair<List<Int>, MutableList<Int>> = TODO()
        }
        fun varargs() = fun(vararg items: MutableSet<Long>): Int = items.size
        """.trimIndent()
        val config = TestConfig("allowPrivate" to true, "allowLocal" to true)
        val findings = AvoidMutableCollections(config).lintWithContext(env, code)
        findings.map { it.entity.ktElement.text } shouldBe
            listOf("MutableList<Int>", "MutableList<Int>", "MutableSet<Long>")
        findings.map { it.entity.location.source.line } shouldBe listOf(2, 4, 6)
        findings.first().entity.location.source.column shouldBe
            code.lineSequence().elementAt(1).lastIndexOf("MutableList<Int>") + 1
    }

    @Test
    fun `handles projections and missing arguments when a callback type changes shape`() {
        val code = """
        fun star() = (fun(): List<MutableList<Int>> = TODO()) as (() -> List<*>)
        fun unrelated() = (fun(): Pair<MutableSet<Int>, Int> = TODO()) as (() -> Triple<MutableSet<Int>, Int, Int>)
        fun arity() = (fun(items: MutableList<Long>): MutableList<Short> = TODO()) as (() -> MutableList<Short>)
        fun contextLambda() = run<context(MutableList<Int>) (MutableSet<Byte>) -> Int> {
            { items: MutableSet<Byte> -> items.size }
        }
        fun partialLambda() = run<(String, MutableList<Char>) -> Int> {
            { name, items: MutableList<Char> -> name.length + items.size }
        }
        """.trimIndent()
        val config = TestConfig("allowPrivate" to true, "allowLocal" to true)
        val findings = AvoidMutableCollections(config).lintWithContext(env, code)
        findings.map {
            it.entity.location.source.line to ((it.entity.ktElement as? KtNamedFunction)?.name ?: it.entity.ktElement.text)
        } shouldBe listOf(
            // No input position maps from Pair to Triple. The inferred Triple result still exposes MutableSet.
            2 to "unrelated",
            3 to "MutableList<Short>",
            4 to "contextLambda",
            5 to "MutableSet<Byte>",
            8 to "MutableList<Char>",
        )
        findings.single { it.entity.location.source.line == 2 }.message shouldBe
            "unrelated exposes mutable collections at return → argument 1 (MutableSet<Int>)"
        findings.single { it.entity.location.source.line == 4 }.message shouldBe
            "contextLambda exposes mutable collections at context 1 (MutableList<Int>)"
    }

    @Test
    fun `resolves context type annotation arguments under nullable aliases and projections`() {
        val code = """
        @Target(AnnotationTarget.TYPE) annotation class Mark<T>()
        @Target(AnnotationTarget.TYPE) annotation class Plain
        typealias Strings<T> = Pair<String, T & Any>
        interface Source<out T>
        class Stars<T> : Source<Pair<*, T>>
        class Outer<T> { inner class Inner<U> }
        fun qualified() = context(value: Outer<MutableList<Byte>>.Inner<MutableList<Int>>) fun() {}
        fun annotated() = context(value: @Plain @Mark<Strings<MutableSet<Int>?>> String) fun() {}
        fun nonNull() = context(value: Strings<MutableSet<Short>?>) fun() {}
        fun metadata() = fun(value: @Mark<MutableSet<Char>> String) = value.length
        fun projected(flag: Boolean) = if (flag) {
            fun(): Stars<MutableSet<Long>> = TODO()
        } else {
            fun(): Source<Pair<*, MutableList<Long>>> = TODO()
        }
        """.trimIndent()
        val exposed = listOf(
            "MutableList<Byte>",
            "MutableList<Int>",
            "MutableSet<Short>?",
            "MutableSet<Long>",
            "MutableList<Long>",
        )
        AvoidMutableCollections(Config.empty).lintWithContext(env, code).map { it.entity.ktElement.text } shouldBe listOf(
            "MutableList<Byte>",
            "MutableList<Int>",
            "MutableSet<Int>?",
            "MutableSet<Short>?",
            "MutableSet<Char>",
            "MutableSet<Long>",
            "MutableList<Long>",
        )
        val config = TestConfig("allowPrivate" to true, "allowLocal" to true)
        AvoidMutableCollections(config).lintWithContext(env, code).map { it.entity.ktElement.text } shouldBe exposed
    }

    @Test
    fun `keeps analyzing when a written callback type has the wrong arity`() {
        val code = """
        typealias Items<T> = List<T>
        fun broken() = fun(): Items<MutableList<Int>, MutableSet<Int>> = TODO()
        fun valid() = fun(): Items<MutableList<Long>> = TODO()
        """.trimIndent()
        val config = TestConfig("allowPrivate" to true, "allowLocal" to true)
        AvoidMutableCollections(config).lintWithContext(env, code, allowCompilationErrors = true).map {
            it.entity.location.source.line to it.entity.ktElement.text
        } shouldBe listOf(3 to "MutableList<Long>")
    }

    @Test
    fun `reports lambda signatures exposed through synchronized and lazy delegates`() {
        val code = """
        val lock = Any()
        fun handler() = synchronized(lock) { { items: MutableList<Int> -> items.size } }
        val lazyHandler by lazy { { items: MutableList<Int> -> items.size } }
        private val privateLazy by lazy { { items: MutableList<Int> -> items.size } }
        """
        val config = TestConfig("allowPrivate" to true, "allowLocal" to true)
        val findings = AvoidMutableCollections(config).lintWithContext(env, code)
        val owners = findings.map { finding ->
            finding.entity.ktElement.parents.firstNotNullOfOrNull { parent ->
                (parent as? KtNamedFunction)?.name ?: (parent as? KtProperty)?.name
            }
        }
        owners shouldBe listOf("handler", "lazyHandler")
    }

    @Test
    fun `allows locals in init blocks and accessor bodies but reports exposed getters`() {
        val code = """
        class Container {
            init {
                val temporary = mutableListOf(1)
                class Local {
                    val items = mutableListOf(2)
                    fun member() = mutableListOf(3)
                }
            }
            val size: Int
                get() {
                    val temporary = mutableListOf(4)
                    return temporary.size
                }
            val exposed get() = mutableListOf(5)
            val counted get() = mutableListOf(6).size
        }
        """
        val config = TestConfig("allowPrivate" to true, "allowLocal" to true)
        val findings = AvoidMutableCollections(config).lintWithContext(env, code)
        findings.map { it.entity.ktElement.text } shouldBe listOf("mutableListOf(5)")
    }

    @Test
    fun `uses the getter type to cover a backing initializer`() {
        val code = """
        val values = mutableListOf(mutableListOf(1).size)
            get(): MutableList<Int> = field
        """
        val findings = AvoidMutableCollections(Config.empty).lintWithContext(env, code)
        findings.map { it.entity.ktElement.text } shouldBe listOf("mutableListOf(1)", "MutableList<Int>")
    }

    @Test
    fun `reports uses that only flow analysis could cover again`() {
        // 2.0 has no flow analysis: a smart cast or a generic read reaching a reported collection is reported again,
        // while a sharing call on a variable whose declared type was reported is not.
        val code = """
        class Box<T>(val value: T)
        fun shared(items: MutableList<Int>) {
            items.also { it.clear() }
        }
        fun smartCast(items: List<Int>) {
            if (items is MutableList<Int>) items.also { it.clear() }
        }
        fun genericRead() {
            val box = Box(mutableListOf(1))
            box.value.also { it.clear() }
        }
        """
        val findings = AvoidMutableCollections(Config.empty).lintWithContext(env, code)
        findings.map { it.entity.ktElement.text } shouldBe listOf(
            "MutableList<Int>",
            "MutableList<Int>",
            "also { it.clear() }",
            "mutableListOf(1)",
            "also { it.clear() }",
        )
    }

    @Test
    fun `terminates on F-bounded recursive callback types without overflowing the stack`() {
        val code = """
        interface B<out T>
        interface A<out T> : B<B<A<T>>>
        abstract class Loop<U : Loop<U>> : B<B<U>>

        @Suppress("UNCHECKED_CAST")
        fun bounded() = ({ x: B<B<B<A<MutableList<Int>>>>> -> x.hashCode() }) as ((Loop<*>) -> Int)
        fun exposed() = { items: MutableSet<Int> -> items.size }
        """
        val config = TestConfig("allowPrivate" to true, "allowLocal" to true)
        val findings = AvoidMutableCollections(config).lintWithContext(env, code)
        findings.map { it.entity.ktElement.text } shouldBe listOf("MutableSet<Int>")
    }

    @Test
    fun `resolves function-type context parameters without shifting indices`() {
        val code = """
        fun contextFirst() = context(cb: context(MutableList<Int>) (String) -> Unit) fun() {}
        fun contextSecond() = context(cb: context(String) (MutableList<Long>) -> Unit) fun() {}
        fun exposedFn() = { cb: context(String) (MutableSet<Short>) -> Unit -> cb.hashCode() }
        """
        val strict = AvoidMutableCollections(Config.empty).lintWithContext(env, code)
        strict.map { it.entity.ktElement.text } shouldBe listOf(
            "MutableList<Int>",
            "MutableList<Long>",
            "MutableSet<Short>",
        )
        val permissive = AvoidMutableCollections(TestConfig("allowPrivate" to true, "allowLocal" to true))
            .lintWithContext(env, code)
        permissive.map { it.entity.ktElement.text } shouldBe listOf(
            "MutableList<Int>",
            "MutableList<Long>",
            "MutableSet<Short>",
        )
    }

    @Test
    fun `does not mutually suppress unreported receivers or scope-forwarded values`() {
        // Java singletonList is used to exercise platform-type receivers; CI checks this on Ubuntu and Windows.
        val code = """
        class Box<T>(val value: T)
        fun platformViews() {
            val javaList = java.util.Collections.singletonList(1)
            javaList.run { asReversed() }.clear()
            with(javaList) { asReversed() }.clear()
            with(javaList) { this.asReversed().clear() }
        }
        fun genericAndSmartCast(items: List<Int>) {
            val box = buildList { add(Box(mutableListOf(1))) }.single()
            box.value.run { subList(0, 1) }.size
            box.value.run { this }.size
            box.value.let { it }.size
            with(box.value) { this }.size
            listOf(1).fold(box.value) { acc, _ -> acc }.size
            if (items is MutableList<Int>) {
                items.let { it.clear(); it }.size
                items.run { clear(); this }.size
            }
        }
        fun List<Int>.smartCastExtension() {
            if (this is MutableList<Int>) subList(0, 1).clear()
        }
        fun MutableList<Int>?.smartCastNullableReceiver() {
            if (this != null) subList(0, 1).clear()
        }
        """
        val findings = AvoidMutableCollections(Config.empty).lintWithContext(env, code)
        findings.map { it.entity.ktElement.text } shouldBe listOf(
            "asReversed()",
            "asReversed()",
            "asReversed()",
            "val box = buildList { add(Box(mutableListOf(1))) }.single()",
            "subList(0, 1)",
            "run { this }",
            "let { it }",
            "with(box.value) { this }",
            "fold(box.value) { acc, _ -> acc }",
            "MutableList<Int>",
            "let { it.clear(); it }",
            "run { clear(); this }",
            "MutableList<Int>",
            "subList(0, 1)",
            "MutableList<Int>?",
        )
    }

    @Test
    fun `requires every non-Nothing branch to be covered before suppressing a call`() {
        val code = """
        private val hidden = mutableListOf(1)
        val visible = mutableListOf(2)
        val leakedIf = run { if (true) visible else hidden }.size
        val leakedLet = visible.let { if (true) it else mutableListOf(3) }.size
        val leakedIfEmpty = visible.ifEmpty { mutableListOf(4) }.size
        val throwingBranch = (if (true) visible else error("boom")).also { it.clear() }.size
        """
        val config = TestConfig("allowPrivate" to true, "allowLocal" to true)
        val findings = AvoidMutableCollections(config).lintWithContext(env, code)
        findings.map { it.entity.ktElement.text } shouldBe listOf(
            "mutableListOf(2)",
            "run { if (true) visible else hidden }",
            "let { if (true) it else mutableListOf(3) }",
            "ifEmpty { mutableListOf(4) }",
        )
    }

    @Test
    fun `follows scope-forwarded values to where they are written in both allowances mode`() {
        // The lambda bodies are local scopes, so coverage must come from the receiver outside them.
        val code = """
        private val hidden = mutableListOf(1)
        val visible = mutableListOf(2)
        val viaLet = visible.let { it }.size
        val viaRun = visible.run { this }.size
        val viaWith = with(visible) { this }.size
        val viaFold = listOf(1).fold(visible) { acc, _ -> acc }.size
        val hiddenLet = hidden.let { it }.size
        val hiddenRun = hidden.run { this }.size
        val hiddenWith = with(hidden) { this }.size
        val hiddenFold = listOf(1).fold(hidden) { acc, _ -> acc }.size
        """.trimIndent()
        val config = TestConfig("allowPrivate" to true, "allowLocal" to true)
        val findings = AvoidMutableCollections(config).lintWithContext(env, code)
        findings.map { it.entity.location.source.line to it.entity.ktElement.text } shouldBe listOf(
            2 to "mutableListOf(2)",
            7 to "let { it }",
            8 to "run { this }",
            9 to "with(hidden) { this }",
            10 to "fold(hidden) { acc, _ -> acc }",
        )
    }

    @Test
    fun `uses the reported declaration through nested and adapted scope callbacks`() {
        val code = """
        private val hidden = mutableListOf(1)
        val visible = mutableListOf(2)
        val typed: MutableList<Int> = mutableListOf(3)
        val viaNested = run { visible.let { it } }.size
        val viaTyped = run { typed.let { it } }.size
        val viaLet = visible.let(fun MutableList<Int>.() = this).size
        val viaRun = visible.run(fun(items: MutableList<Int>) = items).size
        val viaWith = with(visible, fun(items: MutableList<Int>) = items).size
        val hiddenNested = run { hidden.let { it } }.size
        val hiddenLet = hidden.let(fun MutableList<Int>.() = this).size
        val hiddenRun = hidden.run(fun(items: MutableList<Int>) = items).size
        val hiddenWith = with(hidden, fun(items: MutableList<Int>) = items).size
        """.trimIndent()
        val config = TestConfig("allowPrivate" to true, "allowLocal" to true)
        val findings = AvoidMutableCollections(config).lintWithContext(env, code)
        findings.map { it.entity.location.source.line to it.entity.ktElement.text } shouldBe listOf(
            2 to "mutableListOf(2)",
            3 to "MutableList<Int>",
            9 to "run { hidden.let { it } }",
            10 to "let(fun MutableList<Int>.() = this)",
            11 to "run(fun(items: MutableList<Int>) = items)",
            12 to "with(hidden, fun(items: MutableList<Int>) = items)",
        )
    }

    @Test
    fun `requires a reportable class supertype to cover its receiver`() {
        val code = """
        open class Source {
            val viaLet = let { if (it is MutableList<*>) it else null }?.size
            val viaRun = run { this as? MutableList<*> }?.size
            val viaWith = with(this) { this as? MutableList<*> }?.size
        }
        class Bag : MutableList<Int> by mutableListOf(1) {
            val viaLet = let { it }.size
            val viaRun = run { subList(0, 1) }.size
        }
        """.trimIndent()
        val config = TestConfig("allowPrivate" to true, "allowLocal" to true)
        val findings = AvoidMutableCollections(config).lintWithContext(env, code)
        findings.map { it.entity.location.source.line to it.entity.ktElement.text } shouldBe listOf(
            2 to "let { if (it is MutableList<*>) it else null }",
            3 to "run { this as? MutableList<*> }",
            4 to "with(this) { this as? MutableList<*> }",
            6 to "MutableList<Int>",
        )
    }

    @Test
    fun `requires coverage for results returned without invoking the callback`() {
        val code = """
        private val hidden = mutableListOf(1)
        val visible = mutableListOf(2)
        val viaFold = visible.let { covered -> emptyList<Int>().fold(initial = hidden) { _, _ -> covered } }.size
        val viaRight = visible.let { covered -> emptyList<Int>().foldRight(hidden) { _, _ -> covered } }.size
        val viaLookup = visible.let { covered -> mapOf(1 to hidden).getOrElse(1) { covered } }.size
        val viaReduce = visible.let { covered -> listOf(hidden).reduce { _, _ -> covered } }.size
        val coveredFold = visible.let { covered -> emptyList<Int>().fold(visible) { _, _ -> covered } }.size
        val nonEmptyFold = visible.let { covered -> listOf(1).fold(hidden) { _, _ -> covered } }.size
        val coveredReduce = visible.let { covered -> listOf(visible).reduce { _, _ -> covered } }.size
        """.trimIndent()
        val config = TestConfig("allowPrivate" to true, "allowLocal" to true)
        val findings = AvoidMutableCollections(config).lintWithContext(env, code)
        findings.map { it.entity.location.source.line to it.entity.ktElement.text } shouldBe listOf(
            2 to "mutableListOf(2)",
            3 to "let { covered -> emptyList<Int>().fold(initial = hidden) { _, _ -> covered } }",
            4 to "let { covered -> emptyList<Int>().foldRight(hidden) { _, _ -> covered } }",
            5 to "let { covered -> mapOf(1 to hidden).getOrElse(1) { covered } }",
            6 to "let { covered -> listOf(hidden).reduce { _, _ -> covered } }",
        )
    }

    @Test
    fun `keeps opaque callbacks uncovered while recognizing nonempty and singleton receivers in coverage`() {
        val code = """
        private fun <T> fallback(): T = TODO()
        private fun <T> recover(error: Throwable): T = TODO()
        private val hidden = mutableListOf(1)
        val visible = mutableListOf(2)
        val opaqueIfEmpty = visible.ifEmpty(::fallback).size
        val opaqueSibling = runCatching { 1 }.fold({ visible }, ::recover).size
        val namedEmptyFold = visible.let { covered -> listOf(elements = emptyArray<Int>()).fold(hidden) { _, _ -> covered } }.size
        val hiddenSetReduce = visible.let { covered -> setOf(hidden).reduce { _, _ -> covered } }.size
        val nonEmptySetFold = visible.let { covered -> setOf(1).fold(hidden) { _, _ -> covered } }.size
        val nonEmptyTextFold = visible.let { covered -> "x".fold(hidden) { _, _ -> covered } }.size
        val nonEmptyArrayFold = visible.let { covered -> intArrayOf(1).fold(hidden) { _, _ -> covered } }.size
        val coveredSetReduce = visible.let { covered -> setOf(visible).reduce { _, _ -> hidden } }.size
        """.trimIndent()
        val config = TestConfig("allowPrivate" to true, "allowLocal" to true)
        val findings = AvoidMutableCollections(config).lintWithContext(env, code)
        findings.map { it.entity.location.source.line to it.entity.ktElement.text } shouldBe listOf(
            4 to "mutableListOf(2)",
            5 to "ifEmpty(::fallback)",
            6 to "fold({ visible }, ::recover)",
            7 to "let { covered -> listOf(elements = emptyArray<Int>()).fold(hidden) { _, _ -> covered } }",
            8 to "let { covered -> setOf(hidden).reduce { _, _ -> covered } }",
        )
    }

    @Test
    fun `counts an explicitly typed scope parameter as reported even when its origin is not`() {
        val code = """
        fun typed(items: List<Int>, init: List<Int>) {
            if (items is MutableList<Int>) {
                items.let { y: MutableList<Int> -> y }.size
                items.let { y: MutableList<Int> -> y.subList(0, 1) }.size
                items.let(fun(y: MutableList<Int>) = y).size
                items.run(fun MutableList<Int>.() = this).size
                items.run(fun MutableList<Int>.() = subList(0, 1)).size
                items.let { y -> y }.size
                items.let { it }.size
            }
            if (init is MutableList<Int>) {
                listOf(1).fold(init) { acc: MutableList<Int>, _ -> acc }.size
                listOf(1).fold(init) { acc, _ -> acc }.size
            }
        }
        """
        val findings = AvoidMutableCollections(Config.empty).lintWithContext(env, code)
        findings.map { it.entity.ktElement.text } shouldBe listOf(
            "MutableList<Int>",
            "MutableList<Int>",
            "MutableList<Int>",
            "MutableList<Int>",
            "MutableList<Int>",
            "MutableList<Int>",
            "let { y -> y }",
            "let { it }",
            "MutableList<Int>",
            "MutableList<Int>",
            "fold(init) { acc, _ -> acc }",
        )
    }

    @Test
    fun `follows same-classifier stars, nested stars, bounded type parameters, and preserves platform bounds`() {
        // Platform flexibility in narrowed callbacks is the subject of `platformBound`; CI checks Ubuntu and Windows.
        val code = """
        interface Out<out T> { fun value(): T }
        @Suppress("AvoidMutableCollections")
        class Bounded<T : MutableList<Int>>(val items: T)
        @Suppress("AvoidMutableCollections")
        abstract class NestedStar<A : List<MutableSet<Int>>, U : List<A>> : Out<U>
        fun <T : List<MutableSet<Long>>> boundedParam(flag: Boolean) = if (flag) {
            { items: List<MutableSet<Long>> -> items.size }
        } else {
            { items: T -> items.size }
        }
        class Right<U>(val v: U) : Out<U> {
            override fun value(): U = v
        }
        fun makePlatform() = Right(java.util.Collections.singletonList(1))
        fun <T> consumer(v: T): (T) -> Int = { it.hashCode() }

        fun starSameClass(flag: Boolean) = if (flag) {
            fun(): Bounded<MutableList<Int>> = TODO()
        } else {
            fun(): Bounded<*> = TODO()
        }
        fun nestedStar(flag: Boolean) = if (flag) {
            { items: Out<List<List<MutableSet<Int>>>> -> items.value().size }
        } else {
            { items: NestedStar<*, *> -> items.value().size }
        }
        fun platformBound(flag: Boolean) = if (flag) {
            { items: Out<MutableList<Short>> -> items.hashCode() }
        } else {
            consumer(makePlatform())
        }
        """.trimIndent()
        val config = TestConfig("allowPrivate" to true, "allowLocal" to true)
        val findings = AvoidMutableCollections(config).lintWithContext(env, code)
        findings.map { it.entity.location.source.line to it.entity.ktElement.text } shouldBe listOf(
            6 to "MutableSet<Long>",
            7 to "MutableSet<Long>",
            18 to "MutableList<Int>",
            20 to "Bounded<*>",
            23 to "MutableSet<Int>",
            25 to "NestedStar<*, *>",
        )
    }

    @Test
    fun `reports definitely mutable arguments inside flexible Java container returns without flagging platform lists`() {
        val code = """
        fun flexMutable() = java.util.Collections.singletonList(mutableListOf(1))
        fun flexNested() = listOf(java.util.Optional.of(mutableListOf(2)))
        fun flexOptional() = java.util.Optional.of(mutableListOf(3))
        fun flexReadOnly() = java.util.Collections.singletonList(1)
        fun flexNestedReadOnly() = java.util.Collections.singletonList(java.util.Collections.singletonList(1))
        """.trimIndent()
        val allowLocal = AvoidMutableCollections(TestConfig("allowPrivate" to true, "allowLocal" to true)).lintWithContext(env, code)
        allowLocal.map {
            it.entity.location.source.line to ((it.entity.ktElement as? KtNamedFunction)?.name ?: it.entity.ktElement.text)
        } shouldBe listOf(
            1 to "flexMutable",
            2 to "flexNested",
            3 to "flexOptional",
        )
        val defaultMode = AvoidMutableCollections(Config.empty).lintWithContext(env, code)
        defaultMode.map { it.entity.location.source.line to it.entity.ktElement.text } shouldBe listOf(
            1 to "mutableListOf(1)",
            2 to "mutableListOf(2)",
            3 to "mutableListOf(3)",
        )
    }

    @Test
    fun `reports public properties in private constructors and exposed untyped function returns`() {
        val code = """
        class PublicPropInPrivateCtor private constructor(
            val exposed: MutableList<Int>,
            private val hidden: MutableSet<Int>,
            ignoredParam: MutableMap<Int, Int>,
        )
        private val secret = mutableListOf(1)
        val lambdaProp = { mutableListOf(2) }
        fun lambdaFun() = { secret }
        fun anonFun() = fun() = mutableListOf(3)
        fun widenedLambda(flag: Boolean) = if (flag) { { mutableListOf(4) } } else { { listOf(4) } }
        private val hiddenLambda = { mutableListOf(5) }
        """
        val config = TestConfig("allowPrivate" to true, "allowLocal" to true)
        val findings = AvoidMutableCollections(config).lintWithContext(env, code)
        findings.map { it.entity.ktElement.text } shouldBe listOf(
            "MutableList<Int>",
            "{ mutableListOf(2) }",
            "{ secret }",
            "fun() = mutableListOf(3)",
        )
    }

    @Test
    fun `reports builder non-lambda args, definitely-mutable Java returns, and deduplicates with, anon fns, and delegation`() {
        // Java platform return types are the subject of `definitelyMutableJava`; CI checks Ubuntu and Windows.
        val code = """
        val built = buildList(capacity = mutableListOf(1).size) { add(1) }
        fun definitelyMutableJava(e: java.util.Enumeration<String>) {
            val copied = java.util.Collections.list(e)
            val keys = java.util.concurrent.ConcurrentHashMap.newKeySet<String>()
            val readOnly = java.util.Collections.singletonList(1)
        }
        val withReceiver = with(mutableListOf(2)) { add(3); this }
        val anonRun = run(fun() = mutableListOf(4))
        class Delegated : MutableList<Int> by mutableListOf(5)
        abstract class SubList : java.util.ArrayList<Int>() {
            fun slice() = super.subList(0, 1).size
        }
        fun <T> intersection(value: T) where T : CharSequence, T : MutableList<Int> {
            value.also { it.clear() }
        }
        """
        val strict = AvoidMutableCollections(Config.empty).lintWithContext(env, code)
        strict.map { it.entity.ktElement.text } shouldBe listOf(
            "mutableListOf(1)",
            "java.util.Collections.list(e)",
            "java.util.concurrent.ConcurrentHashMap.newKeySet<String>()",
            "with(mutableListOf(2)) { add(3); this }",
            "run(fun() = mutableListOf(4))",
            "MutableList<Int>",
            "java.util.ArrayList<Int>",
            "T",
            "MutableList<Int>",
        )

        val anonExposed = """
        val exposedAnon = run(fun() = { items: MutableList<Int> -> items.size })
        """
        val permissive = AvoidMutableCollections(TestConfig("allowPrivate" to true, "allowLocal" to true))
            .lintWithContext(env, anonExposed)
        permissive.map { it.entity.ktElement.text } shouldBe listOf("MutableList<Int>")
    }
}
