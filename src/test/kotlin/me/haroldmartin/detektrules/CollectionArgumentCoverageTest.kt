package me.haroldmartin.detektrules

import dev.detekt.test.TestConfig
import dev.detekt.test.junit.KotlinCoreEnvironmentTest
import dev.detekt.test.lintWithContext
import dev.detekt.test.utils.KotlinEnvironmentContainer
import io.kotest.assertions.withClue
import io.kotest.matchers.shouldBe
import org.junit.jupiter.api.Test

// A written argument has a finding of its own, so a star or alias that repeats it must not add another one. Every
// snippet also has a suppressed argument, which nothing else reports and which must therefore stay visible.
@KotlinCoreEnvironmentTest
internal class CollectionArgumentCoverageTest(private val env: KotlinEnvironmentContainer) {
    private fun checkExposed(code: String, vararg expected: String, allowCompilationErrors: Boolean = false) {
        val declarations = """
            interface Pair2<out F, out S>
            interface OtherPair<out F, out S>
            interface Repo<out T>
            class Box<out T>
            fun <T> make(): T = error("unused")
        """.trimIndent()
        listOf(true, false).forEach { allowLocal ->
            val rule = AvoidMutableCollections(TestConfig("allowPrivateAndLocal" to allowLocal))
            val findings = rule.lintWithContext(
                env,
                "$declarations\n${code.trimIndent()}",
                allowCompilationErrors = allowCompilationErrors,
            )
            withClue("allowPrivateAndLocal=$allowLocal") {
                findings.map { it.message }.filter { EXPOSES in it }.map { it.withoutRenderedTypes() } shouldBe
                    expected.toList()
            }
        }
    }

    private fun String.withoutRenderedTypes(): String {
        val rendered = Regex("""\s?\([^()]*\)""")
        return generateSequence(this) { text -> text.replace(rendered, "").takeIf { it != text } }.last()
    }

    @Test
    fun `self-referential star bounds keep the coverage of the other bounds`() {
        checkExposed(
            """
                class Tagged<V, E>(val e: E) where E : Repo<V>, E : Comparable<E>
                class Constant<V, E>(val e: E) where E : Enum<E>, E : Repo<V>
                class Link<V, E>(val e: E) where E : Pair2<V, Int>, E : OtherPair<Int, Repo<E>>
                val tagged = make<Tagged<MutableList<Int>, *>>()
                val constant = make<Constant<MutableList<Int>, *>>()
                val twice = make<Tagged<Constant<MutableList<Int>, *>, *>>()
                val link = make<Link<Link<MutableSet<Int>, *>, *>>()
                val tagLeak = make<Tagged<$SUPPRESS MutableList<Int>, *>>()
                val linkLeak = make<Link<Pair2<MutableSet<Int>, $SUPPRESS MutableList<Int>>, *>>()
            """,
            "tagLeak exposes mutable collections at argument 1, argument 2 → argument 1",
            "linkLeak exposes mutable collections at argument 1 → argument 2, " +
                "argument 2 → argument 1 → argument 2",
        )
    }

    // `Comparable<E>` repeats everything that the other bound has below the first argument. The `MutableList` there can
    // share a path with the reported `MutableSet`, so that is listed again.
    @Test
    fun `a self-reference shares the uncovered positions of its star`() {
        checkExposed(
            """
                class Self<V, W, E>(val e: E) where E : Pair2<Repo<V>, W>, E : Comparable<E>
                val covered = make<Self<MutableSet<Int>, Int, *>>()
                val leak = make<Self<MutableSet<Int>, $SUPPRESS MutableList<Int>, *>>()
                val nestedLeak = make<Box<Self<Int, $SUPPRESS MutableList<Int>, *>>>()
            """,
            "leak exposes mutable collections at argument 2, argument 3 → argument 1 → argument 1, " +
                "argument 3 → argument 2",
            "nestedLeak exposes mutable collections at argument 1 → argument 2, " +
                "argument 1 → argument 3 → argument 2",
        )
    }

    // The bounds of `Dirty.E` keep `N` as a parameter. What it hides there has the path of the reported `MutableSet`.
    @Test
    fun `stars that mention each other keep the coverage of the written argument`() {
        checkExposed(
            """
                class Graph<V, N, E>(val e: E) where
                    N : Pair2<V, Int>,
                    E : Pair2<N, Int>,
                    E : OtherPair<Pair2<V, Int>, Int>
                val graph = make<Graph<MutableSet<Int>, *, *>>()
                val graphLeak = make<Graph<$SUPPRESS MutableSet<Int>, *, *>>()
                class Dirty<V, W, N, E>(val e: E) where
                    N : Pair2<Int, W>,
                    E : Pair2<N, Int>,
                    E : OtherPair<Pair2<Int, V>, Int>
                val clean = make<Dirty<MutableSet<Int>, Int, *, *>>()
                val dirtyLeak = make<Dirty<MutableSet<Int>, $SUPPRESS MutableList<Int>, *, *>>()
            """,
            "graphLeak exposes mutable collections at argument 1, argument 2 → argument 1, " +
                "argument 3 → argument 1 → argument 1",
            "dirtyLeak exposes mutable collections at argument 2, argument 3 → argument 2, " +
                "argument 4 → argument 1 → argument 2",
        )
    }

    @Test
    fun `an unbounded star or projection beside a nested star does not cut it off`() {
        checkExposed(
            """
                class Inner<X, Y, Z>(val y: Y) where Y : Pair2<X, Int>, Y : OtherPair<Z, Int>
                class OuterStar<A, B : Pair2<Inner<A, *, *>, Int>>(val b: B)
                class OuterOut<A, B : Pair2<Inner<A, *, out Any>, Int>>(val b: B)
                class OuterInt<A, B : Pair2<Inner<A, *, Int>, Int>>(val b: B)
                val star = make<OuterStar<MutableSet<Int>, *>>()
                val projected = make<OuterOut<MutableSet<Int>, *>>()
                val plain = make<OuterInt<MutableSet<Int>, *>>()
                val starLeak = make<OuterStar<$SUPPRESS MutableSet<Int>, *>>()
            """,
            "starLeak exposes mutable collections at argument 1, " +
                "argument 2 → argument 1 → argument 1, " +
                "argument 2 → argument 1 → argument 2 → argument 1",
        )
    }

    @Test
    fun `aliases of nested stars keep the coverage of their arguments`() {
        checkExposed(
            """
                class Two<X, Y>(val y: Y) where Y : Pair2<X, Int>, Y : OtherPair<Int, Int>
                class Inner<X, Y, Z>(val y: Y) where Y : Pair2<X, Int>, Y : OtherPair<Z, Int>
                typealias Deep<X> = Box<Two<X, *>>
                typealias Both<X, Z> = Box<Inner<X, *, Z>>
                val deep = make<Deep<MutableSet<Int>>>()
                val written = make<Box<Two<MutableSet<Int>, *>>>()
                val both = make<Both<MutableSet<Int>, Int>>()
                val bothLeak = make<Both<Pair2<MutableSet<Int>, Int>, Pair2<$SUPPRESS MutableList<Int>, Int>>>()
            """,
            "bothLeak exposes mutable collections at " +
                "argument 1 → argument 2 → argument 1 → argument 1, " +
                "argument 1 → argument 2 → argument 1 → argument 1, " +
                "argument 1 → argument 3 → argument 1",
        )
    }

    @Test
    fun `partly covered arguments keep the coverage of what is reported`() {
        checkExposed(
            """
                class In<X, Y>(val y: Y) where Y : Pair2<X, Int>, Y : OtherPair<Int, Int>
                class Out<A, B : Box<In<A, *>>>(val b: B)
                class Node<T, S : OtherPair<T, Int>>(val s: S)
                val nested = make<Out<Node<Node<MutableSet<Int>, *>, *>, *>>()
                val partialLeak = make<Out<Pair2<MutableSet<Int>, $SUPPRESS MutableList<Int>>, *>>()
            """,
            "partialLeak exposes mutable collections at argument 1 → argument 2, " +
                "argument 2 → argument 1 → argument 1 → argument 2, " +
                "argument 2 → argument 1 → argument 2 → argument 1 → argument 2",
        )
    }

    @Test
    fun `covered projected arguments hide nothing in a self-referential star`() {
        checkExposed(
            """
                class In<X, Y : Pair2<Int, X>>(val y: Y)
                class Self<A, B>(val b: B) where B : OtherPair<A, In<out A, *>>, B : Comparable<B>
                class Two<A, B>(val b: B) where B : Pair2<A, Int>, B : OtherPair<Box<A>, A>
                val self = make<Two<Self<MutableSet<Int>, *>, *>>()
                val selfLeak = make<Self<$SUPPRESS MutableSet<Int>, *>>()
            """,
            "selfLeak exposes mutable collections at argument 1, argument 2 → argument 1, " +
                "argument 2 → argument 2 → argument 1",
        )
    }

    // `Big` alone has more positions than a finding lists, so what the stars have is recovered from their bounds.
    @Test
    fun `a projected argument beside a star keeps the star's own positions past the cap`() {
        checkExposed(
            """
                $SUPPRESS typealias Big = ${pairs(depth = 6)}
                $SUPPRESS class Inner<X, Y : Pair2<X, MutableList<Int>>>(val y: Y)
                $SUPPRESS class Outer<A, B : Pair2<Inner<out A, *>, Big>>(val b: B)
                $SUPPRESS class Invariant<A, B : Pair2<Inner<A, *>, Big>>(val b: B)
                val projected = make<Outer<String, *>>()
                val invariant = make<Invariant<String, *>>()
                val projectedLeak = make<Pair2<Outer<String, *>, $SUPPRESS MutableList<Int>>>()
            """,
            "projectedLeak exposes mutable collections at argument 2",
        )
    }

    // The compiler rejects a class that expands itself without end, but the rule also runs on incomplete code.
    @Test
    fun `a class that recurs with a star in its own bound keeps the other arguments' coverage`() {
        checkExposed(
            """
                class Rec<A, B, C, D> where C : Box<Rec<*, A, *, *>>, D : Pair2<Int, B>
                val rec = make<Rec<MutableSet<Int>, Int, *, *>>()
                val recLeak = make<Rec<$SUPPRESS MutableSet<Int>, Int, *, *>>()
            """,
            "recLeak exposes mutable collections at argument 1, " +
                "argument 3 → argument 1 → argument 2, " +
                "argument 3 → argument 1 → argument 4 → argument 2",
            allowCompilationErrors = true,
        )
    }

    private companion object {
        const val SUPPRESS = "@Suppress(\"AvoidMutableCollections\")"
        const val EXPOSES = " exposes "

        fun pairs(depth: Int): String =
            if (depth == 0) "MutableList<Int>" else "Pair<${pairs(depth - 1)}, ${pairs(depth - 1)}>"
    }
}
