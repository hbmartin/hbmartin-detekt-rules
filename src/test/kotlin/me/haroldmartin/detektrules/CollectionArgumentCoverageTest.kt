package me.haroldmartin.detektrules

import dev.detekt.test.TestConfig
import dev.detekt.test.junit.KotlinCoreEnvironmentTest
import dev.detekt.test.lintWithContext
import dev.detekt.test.utils.KotlinAnalysisApiEngine
import dev.detekt.test.utils.KotlinEnvironmentContainer
import io.kotest.assertions.withClue
import io.kotest.matchers.shouldBe
import org.jetbrains.kotlin.config.LanguageVersionSettingsImpl
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import java.nio.file.Path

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
            val rule = AvoidMutableCollections(TestConfig("allowPrivate" to allowLocal, "allowLocal" to allowLocal))
            val findings = rule.lintWithContext(
                env,
                "$declarations\n${code.trimIndent()}",
                allowCompilationErrors = allowCompilationErrors,
            )
            withClue("both allowances=$allowLocal") {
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
            // `Inner.Y` reaches `MutableSet` through `Pair2` and `MutableList` through `OtherPair` at the same path.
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

    // In `Rec<out Pair2<Int, A>, A, Nothing, *>`, `D`'s `B` slot receives outer `A` invariantly, not inner `A`'s
    // projection. Searching `D`'s bounds for inner `A` must not match `B` and fabricate a path that hides `MutableList`.
    @Test
    fun `a recursive projected sibling does not match an outer parameter passed invariantly`() {
        checkExposed(
            """
                interface Rec<A, B, C, D> where C : Box<Rec<out Pair2<Int, A>, A, Nothing, *>>, D : Pair2<A, B>
                typealias AliasRec<X> = Rec<X, Int, *, *>
                val direct = make<Rec<Pair2<MutableSet<Int>, Pair2<$SUPPRESS MutableList<Int>, Int>>, Int, *, *>>()
                val aliased = make<AliasRec<Pair2<MutableSet<Int>, Pair2<$SUPPRESS MutableList<Int>, Int>>>>()
                val covered = make<Rec<Pair2<MutableSet<Int>, Int>, Int, *, *>>()
                val coveredAlias = make<AliasRec<Pair2<MutableSet<Int>, Int>>>()
            """,
            "direct exposes mutable collections at argument 1 → argument 2 → argument 1, " +
                "argument 3 → argument 1 → argument 1 → argument 2 → argument 2 → argument 1, " +
                "argument 3 → argument 1 → argument 2 → argument 2 → argument 1, " +
                "argument 3 → argument 1 → argument 4 → argument 2 → argument 2 → argument 1, " +
                "argument 4 → argument 1 → argument 2 → argument 1",
            "aliased exposes mutable collections at argument 1 → argument 2 → argument 1, " +
                "argument 3 → argument 1 → argument 1 → argument 2 → argument 2 → argument 1, " +
                "argument 3 → argument 1 → argument 2 → argument 2 → argument 1, " +
                "argument 3 → argument 1 → argument 4 → argument 2 → argument 2 → argument 1, " +
                "argument 4 → argument 1 → argument 2 → argument 1",
        )
    }

    // A reported projected argument covers the root of its own upper bound in a sibling star, whether the star has
    // one bound, several bounds, or sits behind a type alias. Suppressed or non-mutable projections still expose it.
    @Test
    fun `projected arguments cover their own mutable bound consistently across stars and aliases`() {
        checkExposed(
            """
                interface One<Z : $SUPPRESS MutableCollection<Int>, Y : Pair2<Z, Int>>
                interface Two<Z : $SUPPRESS MutableCollection<Int>, Y> where Y : Pair2<Z, Int>, Y : OtherPair<Int, Int>
                typealias AliasTwo<T> = Two<T, *>
                val oneOut = make<One<out MutableList<Int>, *>>()
                val twoOut = make<Two<out MutableList<Int>, *>>()
                val aliasOut = make<AliasTwo<out MutableList<Int>>>()
                val oneIn = make<One<in MutableList<Int>, *>>()
                val twoIn = make<Two<in MutableList<Int>, *>>()
                val aliasIn = make<AliasTwo<in MutableList<Int>>>()
                val oneOutLeak = make<One<out $SUPPRESS MutableList<Int>, *>>()
                val twoOutLeak = make<Two<out $SUPPRESS MutableList<Int>, *>>()
                val aliasOutLeak = make<AliasTwo<out $SUPPRESS MutableList<Int>>>()
                val oneInLeak = make<One<in $SUPPRESS MutableList<Int>, *>>()
                val twoInLeak = make<Two<in $SUPPRESS MutableList<Int>, *>>()
                val aliasInLeak = make<AliasTwo<in $SUPPRESS MutableList<Int>>>()
                val oneNothingLeak = make<$SUPPRESS One<out Nothing, *>>()
                val twoNothingLeak = make<$SUPPRESS Two<out Nothing, *>>()
                val aliasNothingLeak = make<$SUPPRESS AliasTwo<out Nothing>>()
            """,
            "oneOutLeak exposes mutable collections at argument 1, argument 2 → argument 1",
            "twoOutLeak exposes mutable collections at argument 1, argument 2 → argument 1",
            "aliasOutLeak exposes mutable collections at argument 1, argument 2 → argument 1",
            "oneInLeak exposes mutable collections at argument 1, argument 2 → argument 1",
            "twoInLeak exposes mutable collections at argument 1, argument 2 → argument 1",
            "aliasInLeak exposes mutable collections at argument 1, argument 2 → argument 1",
            "oneNothingLeak exposes mutable collections at argument 2 → argument 1",
            "twoNothingLeak exposes mutable collections at argument 2 → argument 1",
            "aliasNothingLeak exposes mutable collections at argument 2 → argument 1",
        )
    }

    // Inside `DirtyNode<out Nothing, *>`, the shadowed `A` stands for its own mutable upper bound rather than the
    // covered outer `A`. The F-bound cutoff on `C` must check `C`'s origin bounds under that inner skip scope,
    // dropping coverage of `OtherPair`'s `Box<A>` below the cutoff while leaving `OuterClean` covered.
    @Test
    fun `an F-bound cutoff under a shadowed skipped parameter checks bounds in the inner scope`() {
        checkExposed(
            """
                interface DirtyNode<A : $SUPPRESS MutableCollection<Int>, C : Pair2<Box<A>, C>>
                interface CleanNode<A, C : Pair2<Box<A>, C>>
                interface OuterDirty<A : $SUPPRESS MutableCollection<Int>, B> where
                    B : Pair2<DirtyNode<out Nothing, *>, Int>,
                    B : OtherPair<Pair2<Int, Pair2<Int, Box<A>>>, Int>
                interface OuterClean<A, B> where
                    B : Pair2<CleanNode<out Any, *>, Int>,
                    B : OtherPair<Pair2<Int, Pair2<Int, Box<A>>>, Int>
                val dirty = make<OuterDirty<MutableList<Int>, *>>()
                val clean = make<OuterClean<MutableList<Int>, *>>()
            """,
            "dirty exposes mutable collections at argument 2 → argument 1 → argument 2 → argument 2 → argument 1",
        )
    }

    // `C` and `D` repeat their class with `out A`, so the same type is searched again below itself. The declared bound
    // of `A` is mutable there, and `plain` covers it with the finding on its argument.
    @Test
    fun `a Java class that repeats a projection of its parameter in two stars stays covered`(@TempDir tempDir: Path) {
        checkJavaExposed(
            jar = compileJavaStars(tempDir),
            code = """
                val plain = make<JavaStars.Projected<JavaStars.Muts, *, *>>()
                val leak = make<JavaStars.Projected<$SUPPRESS JavaStars.Muts, *, *>>()
            """,
            "leak exposes mutable collections at argument 1, argument 2 → argument 1 → argument 1, " +
                "argument 2 → argument 1 → argument 3 → argument 1 → argument 1, " +
                "argument 3 → argument 1 → argument 1, " +
                "argument 3 → argument 1 → argument 2 → argument 1 → argument 1",
        )
    }

    // Inside `D`, `Passed` shadows `A` and also passes the outer `A` on as `B`, and its star `C` leads back to the same
    // type. That cutoff hides the suppressed `MutableList` at the path of the reported `MutableSet`, while `C` itself
    // only shadows `A` without forwarding it and must keep `B` covered (including when `C` is projected out alone).
    @Test
    fun `a cutoff in a Java class that passes on its shadowed parameter keeps the outer argument`(
        @TempDir tempDir: Path,
    ) {
        checkJavaExposed(
            jar = compileJavaStars(tempDir),
            code = """
                typealias WithInt<T> = JavaStars.Pair2<Int, T>
                val plain = make<JavaStars.Passed<WithInt<MutableList<Int>>, WithInt<MutableSet<Int>>, *, *>>()
                val leak = make<JavaStars.Passed<WithInt<$SUPPRESS MutableList<Int>>, WithInt<MutableSet<Int>>, *, *>>()
                val cleanThird =
                    make<JavaStars.Passed<WithInt<$SUPPRESS MutableList<Int>>, WithInt<MutableSet<Int>>, *, *>>().getC()
            """,
            "leak exposes mutable collections at argument 1 → argument 2, " +
                "argument 4 → argument 1 → argument 2 → argument 2, " +
                "argument 4 → argument 1 → argument 3 → argument 2 → argument 2, " +
                "argument 4 → argument 1 → argument 3 → argument 1 → argument 2 → argument 2",
        )
    }

    // Wrapping the forwarded parameter (`Box<A>`) must not let the first check poison `alwaysClean` and hide the
    // suppressed list, and a shadowed wildcard without forwarding (`ShadowedOnly`) must keep sibling coverage.
    @Test
    fun `wrapped forwarded parameters and unforwarded shadowed wildcards keep exact coverage`(@TempDir tempDir: Path) {
        checkJavaExposed(
            jar = compileJavaStars(tempDir),
            code = """
                typealias WithInt<T> = JavaStars.Pair2<Int, T>
                val plainBox = make<JavaStars.PassedBox<WithInt<MutableList<Int>>, WithInt<MutableSet<Int>>, *, *>>()
                val boxLeak = make<JavaStars.PassedBox<WithInt<$SUPPRESS MutableList<Int>>, WithInt<MutableSet<Int>>, *, *>>()
                val plainShadow = make<JavaStars.ShadowedOnly<MutableList<Int>, MutableSet<Int>, *>>()
                val shadowLeak = make<JavaStars.ShadowedOnly<$SUPPRESS MutableList<Int>, MutableSet<Int>, *>>()
            """,
            "boxLeak exposes mutable collections at argument 1 → argument 2, " +
                "argument 4 → argument 1 → argument 2 → argument 1 → argument 2, " +
                "argument 4 → argument 1 → argument 3 → argument 1 → argument 2 → argument 1 → argument 2",
            "shadowLeak exposes mutable collections at argument 1, argument 3 → argument 1",
        )
    }

    // Even without a cutoff, a recursive class that shadows `A` while forwarding outer `A` through `B` (directly,
    // alongside an inner occurrence of `A` in the same star, or via a projected sibling) must keep inner and outer
    // readings separate. In `BothDirty` only the outer `A` is reported below `D`, so `bothDirty` is covered with its
    // written argument, although the inner `A` has a mutable bound of its own.
    @Test
    fun `shadowed and forwarded parameters stay separate outside cutoffs and in sibling projections`() {
        checkExposed(
            """
                interface Tri<out X, out Y, out Z>
                interface Quad<out T1, out T2, out T3, out T4>
                interface Quint<out T1, out T2, out T3, out T4, out T5>
                typealias WithInt<T> = Pair2<Int, T>
                interface PassedNoCutoff<A, B, C, D> where
                    C : Pair2<Int, B>,
                    D : Pair2<PassedNoCutoff<out Any?, A, *, Nothing>, Int>,
                    D : OtherPair<Tri<Int, Int, Pair2<Int, B>>, Int>
                interface Both<A, B, C, D> where
                    C : Pair2<A, B>,
                    D : Pair2<Both<out Any?, A, *, Nothing>, Int>,
                    D : OtherPair<Tri<Int, Int, Pair2<B, B>>, Int>
                interface BothDirty<A : $SUPPRESS MutableCollection<Int>, B, C, D> where
                    C : Pair2<Box<A>, Box<B>>,
                    D : Pair2<BothDirty<out Nothing, A, *, Nothing>, Int>,
                    D : OtherPair<Tri<Int, Int, Pair2<Box<A>, Box<A>>>, Int>
                interface ShadowCollide<A, B, E, C, D> where
                    C : Pair2<Box<A>, Box<B>>,
                    D : Pair2<ShadowCollide<out E, A, E, *, Nothing>, Int>,
                    D : OtherPair<Quad<Int, Int, Int, Pair2<Box<A>, Box<A>>>, Int>
                interface MixedForward<A, B, C, D> where
                    C : Pair2<A, Pair2<C, B>>,
                    D : Pair2<MixedForward<out Any?, Pair2<A, $SUPPRESS MutableList<Int>>, *, Nothing>, Int>,
                    D : OtherPair<Tri<Int, Int, Pair2<Int, Pair2<Pair2<Int, B>, Int>>>, Int>
                interface SiblingPassed<A, B, C, D, E> where
                    C : Box<B>,
                    D : Pair2<SiblingPassed<out Any?, A, out Nothing, Nothing, *>, Int>,
                    D : OtherPair<Quint<Int, Int, Int, Int, Box<B>>, Int>,
                    E : Box<C>
                val noCutoffPlain = make<PassedNoCutoff<WithInt<MutableList<Int>>, WithInt<MutableSet<Int>>, *, *>>()
                val noCutoffLeak = make<PassedNoCutoff<WithInt<$SUPPRESS MutableList<Int>>, WithInt<MutableSet<Int>>, *, *>>()
                val bothPlain = make<Both<WithInt<MutableList<Int>>, WithInt<MutableSet<Int>>, *, *>>()
                val bothLeak = make<Both<WithInt<$SUPPRESS MutableList<Int>>, WithInt<MutableSet<Int>>, *, *>>()
                val bothDirty = make<BothDirty<MutableList<Int>, Int, *, *>>()
                val bothDirtyLeak = make<BothDirty<$SUPPRESS MutableList<Int>, Int, *, *>>()
                val shadowCollidePlain = make<ShadowCollide<MutableList<Int>, Int, MutableSet<Int>, *, *>>()
                val shadowCollideLeak = make<ShadowCollide<MutableList<Int>, Int, $SUPPRESS MutableSet<Int>, *, *>>()
                val mixedForward = make<MixedForward<MutableList<Int>, MutableSet<Int>, *, *>>()
                val siblingPlain = make<SiblingPassed<MutableList<Int>, MutableSet<Int>, *, *, *>>()
                val siblingLeak = make<SiblingPassed<$SUPPRESS MutableList<Int>, MutableSet<Int>, *, *, *>>()
            """,
            "noCutoffLeak exposes mutable collections at argument 1 → argument 2, " +
                "argument 4 → argument 1 → argument 2 → argument 2, " +
                "argument 4 → argument 1 → argument 3 → argument 2 → argument 2, " +
                "argument 4 → argument 1 → argument 3 → argument 2 → argument 2",
            "bothLeak exposes mutable collections at argument 1 → argument 2, " +
                "argument 3 → argument 1 → argument 2, " +
                "argument 4 → argument 1 → argument 2 → argument 2, " +
                "argument 4 → argument 1 → argument 3 → argument 2 → argument 2, " +
                "argument 4 → argument 1 → argument 3 → argument 2 → argument 2",
            "bothDirtyLeak exposes mutable collections at argument 1, argument 3 → argument 1 → argument 1, " +
                "argument 4 → argument 1 → argument 2, " +
                "argument 4 → argument 1 → argument 3 → argument 2 → argument 1, " +
                "argument 4 → argument 1 → argument 3 → argument 2 → argument 1",
            "shadowCollideLeak exposes mutable collections at argument 3, " +
                "argument 5 → argument 1 → argument 1, argument 5 → argument 1 → argument 3, " +
                "argument 5 → argument 1 → argument 4 → argument 1 → argument 1",
            "mixedForward exposes mutable collections at " +
                "argument 4 → argument 1 → argument 3 → argument 2 → argument 1 → argument 2",
            "siblingLeak exposes mutable collections at argument 1, " +
                "argument 4 → argument 1 → argument 2, " +
                "argument 4 → argument 1 → argument 5 → argument 1",
        )
    }

    // Re-entering a projected sibling's parameter across multiple star levels (`AliasOut2`, `Chain`) or recurring
    // with an invariant target beside a projected sibling (`Inv2`) must not cycle-cut prematurely in `PathFinder`.
    @Test
    fun `multi-level projected and mixed recursive Java stars stay covered`(@TempDir tempDir: Path) {
        checkJavaExposed(
            jar = compileJavaStars(tempDir),
            code = """
                typealias AliasOut2<X> = JavaStars.Projected2<out X, JavaStars.Tag, *, *>
                val aliasPlain = make<AliasOut2<JavaStars.Muts>>()
                val aliasLeak = make<$SUPPRESS AliasOut2<$SUPPRESS JavaStars.Muts>>()
                val chainPlain = make<JavaStars.Chain<JavaStars.Muts, JavaStars.Tag, *, *, *>>()
                val chainLeak = make<$SUPPRESS JavaStars.Chain<$SUPPRESS JavaStars.Muts, JavaStars.Tag, *, *, *>>()
                val invPlain = make<JavaStars.Inv2<JavaStars.Muts, JavaStars.Tag, *, *>>()
                val invLeak = make<JavaStars.Inv2<$SUPPRESS JavaStars.Muts, JavaStars.Tag, *, *>>()
            """,
            "aliasLeak exposes mutable collections at argument 1, argument 3 → argument 1 → argument 1, " +
                "argument 3 → argument 1 → argument 4 → argument 1 → argument 1, " +
                "argument 4 → argument 1 → argument 1, " +
                "argument 4 → argument 1 → argument 3 → argument 1 → argument 1",
            "chainLeak exposes mutable collections at argument 1, argument 3 → argument 1 → argument 1, " +
                "argument 3 → argument 1 → argument 4 → argument 1 → argument 1, " +
                "argument 3 → argument 1 → argument 4 → argument 1 → argument 5 → argument 1 → argument 1, " +
                "argument 3 → argument 1 → argument 5 → argument 1 → argument 1, " +
                "argument 3 → argument 1 → argument 5 → argument 1 → argument 4 → argument 1 → argument 1, " +
                "argument 4 → argument 1 → argument 1, " +
                "argument 4 → argument 1 → argument 3 → argument 1 → argument 1, " +
                "argument 4 → argument 1 → argument 3 → argument 1 → argument 5 → argument 1 → argument 1, " +
                "argument 4 → argument 1 → argument 5 → argument 1 → argument 1, " +
                "argument 4 → argument 1 → argument 5 → argument 1 → argument 3 → argument 1 → argument 1, " +
                "argument 5 → argument 1 → argument 1, " +
                "argument 5 → argument 1 → argument 3 → argument 1 → argument 1, " +
                "argument 5 → argument 1 → argument 3 → argument 1 → argument 4 → argument 1 → argument 1, " +
                "argument 5 → argument 1 → argument 4 → argument 1 → argument 1, " +
                "argument 5 → argument 1 → argument 4 → argument 1 → argument 3 → argument 1 → argument 1",
            "invLeak exposes mutable collections at argument 1, argument 3 → argument 1 → argument 1, " +
                "argument 3 → argument 1 → argument 4 → argument 1 → argument 1, " +
                "argument 4 → argument 1 → argument 1, " +
                "argument 4 → argument 1 → argument 3 → argument 1 → argument 1",
        )
    }

    // Two classes that repeat each other: `Inner<A, ?>` occurs again with the inner `A` of `Outer`, so it is another
    // type there, although both have the same declared form.
    @Test
    fun `two Java classes that recur through each other stay covered`(@TempDir tempDir: Path) {
        checkJavaExposed(
            jar = compileJavaStars(tempDir),
            code = """
                val plain = make<JavaStars.Outer<JavaStars.Muts, *, *>>()
                val leak = make<JavaStars.Outer<$SUPPRESS JavaStars.Muts, *, *>>()
                val twoPlain = make<JavaStars.TwoOuter<JavaStars.Muts, *, *>>()
                val twoLeak = make<JavaStars.TwoOuter<$SUPPRESS JavaStars.Muts, *, *>>()
            """,
            "leak exposes mutable collections at argument 1, argument 2 → argument 1 → argument 1, " +
                "argument 2 → argument 1 → argument 2 → argument 1 → argument 1, " +
                "argument 2 → argument 1 → argument 2 → argument 1 → argument 3 → argument 1 → argument 1, " +
                "argument 3 → argument 1 → argument 1, " +
                "argument 3 → argument 1 → argument 2 → argument 1 → argument 1, " +
                "argument 3 → argument 1 → argument 2 → argument 1 → argument 2 → argument 1 → argument 1",
            "twoLeak exposes mutable collections at argument 1, argument 2 → argument 1 → argument 1, " +
                "argument 2 → argument 1 → argument 2 → argument 1 → argument 1, " +
                "argument 2 → argument 1 → argument 2 → argument 1 → argument 3 → argument 1 → argument 1, " +
                "argument 2 → argument 1 → argument 2 → argument 1 → argument 3 → argument 1 → argument 3 → argument 1 → argument 1, " +
                "argument 2 → argument 1 → argument 3 → argument 1 → argument 1, " +
                "argument 2 → argument 1 → argument 3 → argument 1 → argument 3 → argument 1 → argument 1, " +
                "argument 2 → argument 1 → argument 3 → argument 1 → argument 3 → argument 1 → argument 2 → argument 1 → argument 1, " +
                "argument 3 → argument 1 → argument 1, " +
                "argument 3 → argument 1 → argument 2 → argument 1 → argument 1, " +
                "argument 3 → argument 1 → argument 2 → argument 1 → argument 2 → argument 1 → argument 1, " +
                "argument 3 → argument 1 → argument 2 → argument 1 → argument 2 → argument 1 → argument 3 → argument 1 → argument 1, " +
                "argument 3 → argument 1 → argument 3 → argument 1 → argument 1, " +
                "argument 3 → argument 1 → argument 3 → argument 1 → argument 2 → argument 1 → argument 1, " +
                "argument 3 → argument 1 → argument 3 → argument 1 → argument 2 → argument 1 → argument 2 → argument 1 → argument 1",
        )
    }

    // In the bounds of `D`, `C` has the outer `A` as `B` beside the inner `A`, whose own bound is mutable. Only the
    // inner one is cut off from the coverage of the written argument.
    @Test
    fun `an argument that is passed on beside a projected parameter with a mutable bound stays covered`(
        @TempDir tempDir: Path,
    ) {
        checkJavaExposed(
            jar = compileJavaStars(tempDir),
            code = """
                val plain = make<JavaStars.Forwarded<JavaStars.Muts, JavaStars.Tag, *, *>>()
                val leak = make<JavaStars.Forwarded<$SUPPRESS JavaStars.Muts, JavaStars.Tag, *, *>>()
                val boundPlain = make<JavaStars.ForwardedBound<JavaStars.Muts, JavaStars.Tag, *, *>>()
                val boundLeak = make<JavaStars.ForwardedBound<$SUPPRESS JavaStars.Muts, JavaStars.Tag, *, *>>()
            """,
            "leak exposes mutable collections at argument 1, argument 3 → argument 2, " +
                "argument 4 → argument 1 → argument 1, argument 4 → argument 1 → argument 2, " +
                "argument 4 → argument 1 → argument 3 → argument 1",
            "boundLeak exposes mutable collections at argument 1, argument 3 → argument 2, " +
                "argument 4 → argument 1 → argument 2, argument 4 → argument 1 → argument 3 → argument 1",
        )
    }

    // Nested sibling stars and nested F-bounded stars inside a sibling-projected star's bound can reach the hidden
    // projected parameter, so per-occurrence cutoffs must still discard another bound's coverage at those paths.
    @Test
    fun `nested F-bounded and sibling stars in a sibling-projected bound do not hide uncovered positions`() {
        checkExposed(
            """
                interface Tri<out T1, out T2, out T3>
                interface NestedSibling<X, S1 : Box<S2>, S2 : Box<X>>
                interface SiblingHost<A, B, C : Pair2<B, NestedSibling<A, *, *>>>
                interface OuterSibling<Y, X, S> where
                    S : SiblingHost<out Y, X, *>,
                    S : Tri<Int, Int, Pair2<Int, Tri<Int, Box<Box<X>>, Int>>>
                interface NestedSelf<X, S : Pair2<X, S>>
                interface SelfInvHost<A, B, C : Pair2<B, NestedSelf<A, *>>>
                interface OuterSelfInv<Y, X, S> where
                    S : SelfInvHost<out Y, X, *>,
                    S : Tri<Int, Int, Pair2<Int, Pair2<Int, Pair2<Int, Pair2<X, Int>>>>>
                interface SelfProjHost<A, B, C : Pair2<B, NestedSelf<out A, *>>>
                interface OuterSelfProj<Y, X, S> where
                    S : SelfProjHost<out Y, X, *>,
                    S : Tri<Int, Int, Pair2<Int, Pair2<Int, Pair2<Int, Pair2<X, Int>>>>>
                val siblingPlain = make<OuterSibling<MutableList<Int>, MutableSet<Int>, *>>()
                val siblingLeak = make<OuterSibling<$SUPPRESS MutableList<Int>, MutableSet<Int>, *>>()
                val selfInvPlain = make<OuterSelfInv<MutableList<Int>, MutableSet<Int>, *>>()
                val selfInvLeak = make<OuterSelfInv<$SUPPRESS MutableList<Int>, MutableSet<Int>, *>>()
                val selfProjPlain = make<OuterSelfProj<MutableList<Int>, MutableSet<Int>, *>>()
                val selfProjLeak = make<OuterSelfProj<$SUPPRESS MutableList<Int>, MutableSet<Int>, *>>()
            """,
            "siblingLeak exposes mutable collections at argument 1, argument 3 → argument 1, " +
                "argument 3 → argument 3 → argument 2 → argument 2 → argument 1 → argument 1",
            "selfInvLeak exposes mutable collections at argument 1, argument 3 → argument 1, " +
                "argument 3 → argument 3 → argument 2 → argument 2 → argument 2 → argument 1",
            "selfProjLeak exposes mutable collections at argument 1, argument 3 → argument 1, " +
                "argument 3 → argument 3 → argument 2 → argument 2 → argument 2 → argument 1",
        )
    }

    // Recursive star bounds that mention `@NotNull Function0<Q>` must not collide with the internal
    // argument marker used to tell substituted root arguments apart from unsubstituted inner parameters.
    @Test
    fun `recursive star bounds mentioning Function0 stay covered`(@TempDir tempDir: Path) {
        checkJavaExposed(
            jar = compileJavaStars(tempDir),
            code = """
                val plain = make<JavaStars.FnOuter<JavaStars.Muts, JavaStars.Tag, *, *>>()
                val leak = make<JavaStars.FnOuter<$SUPPRESS JavaStars.Muts, JavaStars.Tag, *, *>>()
            """,
            "leak exposes mutable collections at argument 1, argument 3 → argument 1 → argument 1, " +
                "argument 3 → argument 1 → argument 3 → argument 1 → argument 1, " +
                "argument 3 → argument 1 → argument 3 → argument 1 → argument 4 → argument 1 → argument 1, " +
                "argument 4 → argument 1 → argument 1, " +
                "argument 4 → argument 1 → argument 3 → argument 1 → argument 1, " +
                "argument 4 → argument 1 → argument 3 → argument 1 → argument 3 → argument 1 → argument 1",
        )
    }

    // A contravariant (`in`) slot has its argument's own coordinate structure, not that of its parameter's upper
    // bounds; nested coverage at a bound coordinate must not suppress cutting off the `in` slot, while root coverage
    // still covers a bound whose only mutable position is at the root. A projected sibling that is written and
    // reported hides nothing, so what is recorded for the slot stays covered, unless that sibling has an `in` slot
    // of its own with a bound that hides something.
    @Test
    fun `contravariant slot with hiding projected sibling or bound is cut off without nested bound coverage`() {
        checkExposed(
            """
                interface Derived<out A, out B>
                interface SubSwapped<out X, out Y> : Derived<Y, X>
                interface Contra<A, B : Derived<A, Any?>>
                interface InBound<U, B : Derived<$SUPPRESS MutableList<Int>, Any?>>
                interface InRootBound<U, B : $SUPPRESS MutableCollection<Int>>
                interface OuterContra<T, X, S> where
                    S : Pair2<T, Int>,
                    S : OtherPair<Pair2<Int, X>, Int>
                val contraClean = make<
                    OuterContra<
                        Contra<out Int, in SubSwapped<MutableList<Int>, Nothing>>,
                        MutableSet<Int>,
                        *,
                    >,
                >()
                val contraCovered = make<
                    OuterContra<
                        Contra<out MutableList<Int>, in SubSwapped<MutableList<Int>, Nothing>>,
                        MutableSet<Int>,
                        *,
                    >,
                >()
                val contraLeak = make<
                    OuterContra<
                        Contra<out $SUPPRESS MutableList<Int>, in SubSwapped<MutableList<Int>, Nothing>>,
                        MutableSet<Int>,
                        *,
                    >,
                >()
                val contraNestedLeak = make<
                    OuterContra<
                        Contra<
                            out InBound<Int, in SubSwapped<MutableList<Int>, Nothing>>,
                            in SubSwapped<MutableList<Int>, Nothing>,
                        >,
                        MutableSet<Int>,
                        *,
                    >,
                >()
                val inBoundLeak = make<
                    OuterContra<
                        InBound<Int, in SubSwapped<MutableList<Int>, Nothing>>,
                        MutableSet<Int>,
                        *,
                    >,
                >()
                val inRootClean = make<
                    OuterContra<InRootBound<Int, in MutableList<Int>>, MutableSet<Int>, *>,
                >()
                val inRootLeak = make<
                    OuterContra<InRootBound<Int, in $SUPPRESS MutableList<Int>>, MutableSet<Int>, *>,
                >()
            """,
            "contraLeak exposes mutable collections at argument 1 → argument 1, " +
                "argument 3 → argument 1 → argument 1, argument 3 → argument 1 → argument 2 → argument 1, " +
                "argument 3 → argument 1 → argument 2",
            "contraNestedLeak exposes mutable collections at " +
                "argument 3 → argument 1 → argument 1 → argument 2 → argument 1, " +
                "argument 3 → argument 1 → argument 2 → argument 1, argument 3 → argument 1 → argument 2",
            "inBoundLeak exposes mutable collections at " +
                "argument 3 → argument 1 → argument 2 → argument 1, argument 3 → argument 1 → argument 2",
            "inRootLeak exposes mutable collections at argument 1 → argument 2, " +
                "argument 3 → argument 1 → argument 2, argument 3 → argument 1 → argument 2",
        )
    }

    // A projected argument that is written and reported is covered wherever its parameter stands for it, also below
    // the recurrence of a sibling star. A suppressed one is hidden there, and so is the bound behind an `in` slot of
    // the argument. Then the recurrence is cut off, which discards the coverage that another bound has at that path.
    @Test
    fun `self-recurring sibling star stays covered with its projected argument`() {
        checkExposed(
            """
                interface Tri<out X, out Y, out Z>
                interface Derived<out A, out B>
                interface SubSwapped<out X, out Y> : Derived<Y, X>
                interface InBound<U, B : Derived<$SUPPRESS MutableList<Int>, Any?>>
                interface RecStar<A, B, C : Pair2<B, Pair2<A, C>>>
                interface OuterRec<T, Y, S> where
                    S : Pair2<T, Int>,
                    S : OtherPair<Tri<Int, Int, Pair2<Int, Pair2<Int, Y>>>, Int>
                val clean = make<
                    OuterRec<RecStar<out Int, MutableList<Int>, *>, MutableSet<Int>, *>,
                >()
                val recurCovered = make<
                    OuterRec<RecStar<out MutableList<Int>, Int, *>, MutableSet<Int>, *>,
                >()
                val recurWithSibling = make<
                    OuterRec<RecStar<out MutableList<Int>, MutableList<Int>, *>, MutableSet<Int>, *>,
                >()
                val recurLeak = make<
                    OuterRec<RecStar<out $SUPPRESS MutableList<Int>, Int, *>, MutableSet<Int>, *>,
                >()
                val recurNestedLeak = make<
                    OuterRec<
                        RecStar<out InBound<Int, in SubSwapped<MutableList<Int>, Nothing>>, Int, *>,
                        MutableSet<Int>,
                        *,
                    >,
                >()
            """,
            "recurLeak exposes mutable collections at argument 1 → argument 1, " +
                "argument 3 → argument 1 → argument 1, " +
                "argument 3 → argument 1 → argument 3 → argument 2 → argument 2",
            "recurNestedLeak exposes mutable collections at " +
                "argument 3 → argument 1 → argument 1 → argument 2 → argument 1, " +
                "argument 3 → argument 1 → argument 3 → argument 2 → argument 2",
        )
    }

    // The search of a star's bounds ends where a star that it has expanded occurs again, which says nothing about the
    // projected argument. The recurrence of the nested star is cut off only where its bounds lead to that argument.
    @Test
    fun `a star met again in the bounds of a nested star does not cut off its recurrence`() {
        checkExposed(
            """
                interface Tri<out X, out Y, out Z>
                interface SelfHost<X, S : Pair2<Box<S>, X>>
                interface CycleStar<A, B, C : Pair2<A, SelfHost<SelfHost<B, *>, *>>>
                interface ReachStar<A, B, C : Pair2<B, SelfHost<SelfHost<A, *>, *>>>
                interface OuterCycle<T, Y, S> where
                    S : Pair2<T, Int>,
                    S : OtherPair<Tri<Int, Int, Pair2<Int, Pair2<Int, Pair2<Pair2<Y, Int>, Int>>>>, Int>
                val cyclePlain = make<
                    OuterCycle<CycleStar<out MutableList<Int>, Int, *>, MutableSet<Int>, *>,
                >()
                val cycleLeak = make<
                    OuterCycle<CycleStar<out $SUPPRESS MutableList<Int>, Int, *>, MutableSet<Int>, *>,
                >()
                val reachLeak = make<
                    OuterCycle<ReachStar<out $SUPPRESS MutableList<Int>, Int, *>, MutableSet<Int>, *>,
                >()
            """,
            "cycleLeak exposes mutable collections at argument 1 → argument 1, " +
                "argument 3 → argument 1 → argument 1",
            "reachLeak exposes mutable collections at argument 1 → argument 1, " +
                "argument 3 → argument 1 → argument 1, " +
                "argument 3 → argument 1 → argument 3 → argument 2 → argument 2 → argument 1 → argument 1",
        )
    }

    // What a projected sibling hides behind its own nested `in` slot counts even when that `in` slot is bare
    // (`in Nothing`) or checked at a direct occurrence of a sibling star; meanwhile a bare `in Nothing` whose sibling
    // is written and reported stays covered without false positives.
    @Test
    fun `nested in-slot bounds inside projected siblings and bare contravariant siblings are tracked consistently`() {
        checkExposed(
            """
                interface Tri<out X, out Y, out Z>
                interface Derived<out A, out B>
                interface SubSwapped<out X, out Y> : Derived<Y, X>
                interface Contra<A, B : Derived<A, Any?>>
                interface InBound<U, B : Derived<$SUPPRESS MutableList<Int>, Any?>>
                interface RecStar<A, B, C : Pair2<B, Pair2<A, C>>>
                interface OuterContra<T, X, S> where
                    S : Pair2<T, Int>,
                    S : OtherPair<Pair2<Int, X>, Int>
                interface OuterRec<T, Y, S> where
                    S : Pair2<T, Int>,
                    S : OtherPair<Tri<Int, Int, Pair2<Int, Pair2<Int, Y>>>, Int>
                interface OuterRecDirect<T, Y, S> where
                    S : Pair2<T, Int>,
                    S : OtherPair<Tri<Int, Int, Pair2<Int, Pair2<Pair2<Int, Pair2<Y, Int>>, Int>>>, Int>
                val contraBareCovered = make<
                    OuterContra<Contra<out MutableList<Int>, in Nothing>, MutableSet<Int>, *>,
                >()
                val contraBareInBoxClean = listOf(
                    make<Box<Contra<out MutableList<Int>, in Nothing>>>(),
                )
                val contraBareNestedLeak = make<
                    OuterContra<
                        Contra<out InBound<Int, in Nothing>, in Nothing>,
                        MutableSet<Int>,
                        *,
                    >,
                >()
                val contraSwappedBareNestedLeak = make<
                    OuterContra<
                        Contra<out InBound<Int, in Nothing>, in SubSwapped<MutableList<Int>, Nothing>>,
                        MutableSet<Int>,
                        *,
                    >,
                >()
                val recurBareNestedLeak = make<
                    OuterRec<RecStar<out InBound<Int, in Nothing>, Int, *>, MutableSet<Int>, *>,
                >()
                val recurDirectNestedLeak = make<
                    OuterRecDirect<
                        RecStar<out InBound<Int, in SubSwapped<MutableList<Int>, Nothing>>, Int, *>,
                        MutableSet<Int>,
                        *,
                    >,
                >()
                val recurPartialLeak = make<
                    OuterRec<
                        RecStar<out Pair2<MutableList<Int>, $SUPPRESS MutableSet<Int>>, Int, *>,
                        MutableSet<Int>,
                        *,
                    >,
                >()
            """,
            "contraBareNestedLeak exposes mutable collections at argument 3 → argument 1 → argument 2",
            "contraSwappedBareNestedLeak exposes mutable collections at " +
                "argument 3 → argument 1 → argument 2 → argument 1, argument 3 → argument 1 → argument 2",
            "recurBareNestedLeak exposes mutable collections at " +
                "argument 3 → argument 1 → argument 3 → argument 2 → argument 2",
            "recurDirectNestedLeak exposes mutable collections at " +
                "argument 3 → argument 1 → argument 1 → argument 2 → argument 1, " +
                "argument 3 → argument 1 → argument 3 → argument 2 → argument 1 → argument 2 → argument 1",
            "recurPartialLeak exposes mutable collections at argument 1 → argument 1 → argument 2, " +
                "argument 3 → argument 1 → argument 1 → argument 2, " +
                "argument 3 → argument 1 → argument 3 → argument 2 → argument 2",
        )
    }

    // An unrelated repeated star in a sibling star's bounds does not emit a cutoff for a projected argument that it
    // never names, so direct occurrences, inner stars, projected siblings, and self-recurrences stay covered.
    @Test
    fun `unrelated repeated stars do not drop coverage of projected siblings`() {
        checkExposed(
            """
                interface Tri<out X, out Y, out Z>
                interface SelfHost<X, S : Pair2<Box<S>, X>>
                interface CycleStar<A, B, C : Pair2<A, SelfHost<SelfHost<B, *>, *>>>
                interface ProjCycle<A, B, C : Pair2<A, SelfHost<out SelfHost<B, *>, *>>>
                interface RecCycle<A, B, C : Pair2<B, Pair2<A, Pair2<C, SelfHost<SelfHost<B, *>, *>>>>>
                interface OuterDirect<T, Y, S> where
                    S : Pair2<T, Int>,
                    S : OtherPair<Tri<Int, Int, Pair2<Y, Int>>, Int>
                interface OuterInnerStar<T, Y, S> where
                    S : Pair2<T, Int>,
                    S : OtherPair<Tri<Int, Int, Pair2<Int, Pair2<Int, Pair2<Int, Pair2<Int, Y>>>>>, Int>
                interface OuterRecCycle<T, Y, S> where
                    S : Pair2<T, Int>,
                    S : OtherPair<Tri<Int, Int, Pair2<Int, Pair2<Int, Pair2<Y, Int>>>>, Int>
                val directCovered = make<
                    OuterDirect<CycleStar<out MutableList<Int>, Int, *>, MutableSet<Int>, *>,
                >()
                val directLeak = make<
                    OuterDirect<CycleStar<out $SUPPRESS MutableList<Int>, Int, *>, MutableSet<Int>, *>,
                >()
                val innerStarCovered = make<
                    OuterInnerStar<CycleStar<out MutableList<Int>, Int, *>, MutableSet<Int>, *>,
                >()
                val innerStarLeak = make<
                    OuterInnerStar<CycleStar<out $SUPPRESS MutableList<Int>, Int, *>, MutableSet<Int>, *>,
                >()
                val projCycleCovered = make<
                    OuterDirect<ProjCycle<out MutableList<Int>, Int, *>, MutableSet<Int>, *>,
                >()
                val recCycleCovered = make<
                    OuterRecCycle<RecCycle<out MutableList<Int>, Int, *>, MutableSet<Int>, *>,
                >()
                val recCycleLeak = make<
                    OuterRecCycle<RecCycle<out $SUPPRESS MutableList<Int>, Int, *>, MutableSet<Int>, *>,
                >()
            """,
            "directLeak exposes mutable collections at argument 1 → argument 1, " +
                "argument 3 → argument 1 → argument 1, argument 3 → argument 1 → argument 3 → argument 1",
            "innerStarLeak exposes mutable collections at argument 1 → argument 1, " +
                "argument 3 → argument 1 → argument 1",
            "recCycleLeak exposes mutable collections at argument 1 → argument 1, " +
                "argument 3 → argument 1 → argument 1, " +
                "argument 3 → argument 1 → argument 3 → argument 2 → argument 2 → argument 1",
        )
    }

    // An unrelated ancestor-type cycle in Java star bounds does not emit a cutoff for a projected argument it never
    // names, while an ancestor cycle that names the argument still cuts off coverage at the cycle site.
    @Test
    fun `unrelated Java ancestor cycles do not drop coverage of projected siblings`(@TempDir tempDir: Path) {
        val jar = compileJavaStars(tempDir)
        checkJavaExposed(
            jar,
            """
                interface OuterType<T, Y, S> where
                    S : JavaStars.Pair2<T, Int>,
                    S : JavaStars.OtherPair<
                        JavaStars.Tri<Int, Int, JavaStars.Pair2<Int, JavaStars.Pair2<Int, JavaStars.Pair2<JavaStars.Box<Y>, Int>>>>,
                        Int,
                    >
                val typeCycleCovered = make<
                    OuterType<JavaStars.TypeCycleStar<out MutableList<Int>, Int, *>, MutableSet<Int>, *>,
                >()
                val typeCycleLeak = make<
                    OuterType<JavaStars.TypeCycleStar<out $SUPPRESS MutableList<Int>, Int, *>, MutableSet<Int>, *>,
                >()
                val typeReachLeak = make<
                    OuterType<JavaStars.TypeReachStar<out $SUPPRESS MutableList<Int>, Int, *>, MutableSet<Int>, *>,
                >()
            """,
            "typeCycleLeak exposes mutable collections at argument 1 → argument 1, " +
                "argument 3 → argument 1 → argument 1",
            "typeReachLeak exposes mutable collections at argument 1 → argument 1, " +
                "argument 3 → argument 1 → argument 1, " +
                "argument 3 → argument 1 → argument 3 → argument 2 → argument 2 → argument 1 → argument 1",
        )
    }

    // Up to MAX_SLOT_CUTOFFS (16) occurrences of a hiding projected sibling are cut off individually (keeping covered
    // siblings outside those coordinates), while 17+ occurrences fall back to cutting off the whole slot.
    @Test
    fun `sibling projection cuts off the whole slot once offsets exceed the per-slot cap`() {
        checkExposed(
            """
                interface Tri<out X, out Y, out Z>
                typealias P2<T> = Pair2<T, T>
                typealias P4<T> = P2<P2<T>>
                typealias P8<T> = P2<P4<T>>
                typealias P16<T> = P2<P8<T>>
                interface Cap16<A, B, C : Pair2<P16<A>, B>>
                interface Cap17<A, B, C : Pair2<Pair2<P16<A>, A>, B>>
                interface OuterCap<T, X, S> where
                    S : Pair2<T, Int>,
                    S : OtherPair<Tri<Int, Int, Pair2<Int, X>>, Int>
                val atCap = make<
                    OuterCap<Cap16<out $SUPPRESS MutableList<Int>, MutableList<Int>, *>, MutableSet<Int>, *>,
                >()
                val overCap = make<
                    OuterCap<Cap17<out $SUPPRESS MutableList<Int>, MutableList<Int>, *>, MutableSet<Int>, *>,
                >()
            """,
            "atCap exposes mutable collections at argument 1 → argument 1, argument 3 → argument 1 → argument 1",
            "overCap exposes mutable collections at argument 1 → argument 1, " +
                "argument 3 → argument 1 → argument 1, " +
                "argument 3 → argument 1 → argument 3 → argument 2, " +
                "argument 3 → argument 1 → argument 3 → argument 2",
        )
    }

    private fun compileJavaStars(directory: Path): Path = compileJavaFixture(
        env = env,
        directory = directory,
        className = "JavaStars",
        source = """
            package fixture;
            import org.jetbrains.annotations.NotNull;
            public final class JavaStars {
                public interface Tag {}
                public interface Box<T> {}
                public interface Pair2<F, S> {}
                public interface OtherPair<F, S> {}
                public interface Tri<X, Y, Z> {}
                public static abstract class Muts extends kotlin.collections.AbstractMutableList<Integer> {}
                public interface Projected<
                    A extends Muts,
                    C extends Box<Projected<? extends A, ?, ?>>,
                    D extends Pair2<Projected<? extends A, ?, ?>, Integer>
                > {}
                public interface Projected2<
                    A extends Muts,
                    Q,
                    C extends Box<Projected2<? extends A, ? extends Q, ?, ?>>,
                    D extends Pair2<Projected2<? extends A, ? extends Q, ?, ?>, Integer>
                > {}
                public interface Chain<
                    A extends Muts,
                    Q,
                    B extends Box<Chain<? extends A, Q, ?, ?, ?>>,
                    C extends Pair2<Chain<? extends A, ? extends Q, ?, ?, ?>, Integer>,
                    D extends Tri<Chain<? extends A, ? extends Q, ?, ?, ?>, Integer, Integer>
                > {}
                public interface Inv2<
                    A extends Muts,
                    Q,
                    C extends Box<Inv2<A, ? extends Q, ?, ?>>,
                    D extends Pair2<Inv2<A, ? extends Q, ?, ?>, Integer>
                > {}
                public interface Outer<
                    A extends Muts,
                    C extends Box<Inner<A, ?>>,
                    D extends Pair2<Inner<A, ?>, Integer>
                > {}
                public interface Inner<A extends Muts, C extends Box<Outer<? extends A, ?, ?>>> {}
                public interface TwoOuter<
                    A extends Muts,
                    C extends Box<TwoInner<A, ?, ?>>,
                    D extends Pair2<TwoInner<A, ?, ?>, Integer>
                > {}
                public interface TwoInner<
                    A extends Muts,
                    C extends Box<TwoOuter<? extends A, ?, ?>>,
                    D extends Pair2<TwoOuter<? extends A, ?, ?>, Integer>
                > {}
                public interface FnOuter<
                    A extends Muts,
                    Q extends @NotNull Object,
                    C extends Box<FnInner<@NotNull A, Q, ?>>,
                    D extends Pair2<FnInner<@NotNull A, kotlin.jvm.functions.@NotNull Function0<Q>, ?>, Integer>
                > {}
                public interface FnInner<
                    A extends Muts,
                    Q extends @NotNull Object,
                    C extends Box<FnOuter<@NotNull A, ? extends Q, ?, ?>>
                > {}
                public interface Forwarded<
                    A extends Muts,
                    B,
                    C extends Pair2<B, A> & OtherPair<Integer, Integer>,
                    D extends Box<Forwarded<? extends A, A, ?, ?>>
                > {}
                public interface ForwardedBound<
                    A extends Muts,
                    B,
                    C extends Pair2<B, A> & OtherPair<Integer, Integer>,
                    D extends Box<ForwardedBound<? extends Muts, A, ?, ?>>
                > {}
                public interface Passed<
                    A,
                    B,
                    C extends Pair2<Passed<? extends Object, B, ?, ?>, B>,
                    D extends Pair2<Passed<? extends Object, A, ?, ?>, Integer>
                        & OtherPair<Tri<Integer, Integer, Pair2<Tri<Integer, B, Integer>, Integer>>, Integer>
                > {
                    C getC();
                }
                public interface PassedBox<
                    A,
                    B,
                    C extends Pair2<PassedBox<? extends Object, B, ?, ?>, Integer>,
                    D extends Pair2<PassedBox<? extends Object, Box<A>, ?, ?>, Integer>
                        & OtherPair<Tri<Integer, Integer, Pair2<Tri<Integer, Box<B>, Integer>, Integer>>, Integer>
                > {}
                public interface ShadowedOnly<
                    A,
                    B,
                    C extends Pair2<A, ShadowedOnly<?, Integer, ?>>
                        & OtherPair<Integer, Tri<Integer, Integer, Box<B>>>
                > {}
                public interface SelfType<X, S extends Pair2<Box<SelfType<X, ?>>, X>> {}
                public interface TypeCycleStar<A, B, C extends Pair2<A, SelfType<B, ?>>> {}
                public interface TypeReachStar<A, B, C extends Pair2<B, SelfType<A, ?>>> {}
            }
        """.trimIndent(),
    )

    private fun checkJavaExposed(jar: Path, code: String, vararg expected: String) {
        val source = """
            import fixture.JavaStars
            fun <T> make(): T = error("unused")
        """.trimIndent() + "\n${code.trimIndent()}"
        val settings = LanguageVersionSettingsImpl.DEFAULT
        listOf(true, false).forEach { allowLocal ->
            val rule = AvoidMutableCollections(TestConfig("allowPrivate" to allowLocal, "allowLocal" to allowLocal))
            val findings = KotlinAnalysisApiEngine().use { engine ->
                val classpath = env.jvmClasspathRoots + listOf(jar)
                val file = engine.compile(source, emptyList(), env.javaSourceRoots, classpath, false, settings)
                rule.visitFile(file, settings)
            }
            withClue("both allowances=$allowLocal") {
                findings.map { it.message }.filter { EXPOSES in it }.map { it.withoutRenderedTypes() } shouldBe
                    expected.toList()
            }
        }
    }

    private companion object {
        const val SUPPRESS = "@Suppress(\"AvoidMutableCollections\")"
        const val EXPOSES = " exposes "

        fun pairs(depth: Int): String =
            if (depth == 0) "MutableList<Int>" else "Pair<${pairs(depth - 1)}, ${pairs(depth - 1)}>"
    }
}
