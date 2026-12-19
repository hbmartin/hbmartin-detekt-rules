package me.haroldmartin.detektrules

import dev.detekt.test.utils.compileContentForTest
import io.kotest.assertions.throwables.shouldThrow
import io.kotest.matchers.shouldBe
import org.jetbrains.kotlin.psi.KtDeclaration
import org.junit.jupiter.api.Test

internal class CoverageQueriesTest {
    @Test
    fun `worklist and recursive proofs agree on acyclic forwarding diamonds`() {
        val (a, b, c, d) = compileContentForTest("val a = 1\nval b = a\nval c = a\nval d = b + c").declarations
        for (seed in listOf(true, false)) {
            val graph = mapOf(a to emptyList(), b to listOf(a), c to listOf(a), d to listOf(b, c))
            val cache = CoverageQueries().query<KtDeclaration, Boolean>(onCycle = false)
            fun covered(key: KtDeclaration): Boolean = cache.resolve(key) {
                if (key == a) seed else graph.getValue(key).all(::covered)
            }
            val nodes = graph.mapValues { (key, sources) ->
                val kind = if (key == a && seed) CollectionCoverage.Kind.COVERED else CollectionCoverage.Kind.ALL
                CollectionCoverage.Node(kind, sources)
            }
            CollectionCoverage(nodes).solve().covered shouldBe graph.keys.filter(::covered).toSet()
        }
    }

    @Test
    fun `preserves cycle answers after warming the cache from another entry`() {
        val (a, b, h, x) = compileContentForTest(
            """
            val a = false
            val b = false
            val h = false
            val x = false
            """.trimIndent(),
        ).declarations

        fun answerForX(warmCache: Boolean): Boolean {
            val coverage = CoverageQueries()
            val query = coverage.query<KtDeclaration, Boolean>(onCycle = false)

            fun resolve(key: KtDeclaration): Boolean = query.resolve(key) {
                when (this) {
                    a -> resolve(h) || resolve(b)
                    b -> resolve(a)
                    h -> resolve(x) || resolve(a)
                    x -> !resolve(h)
                    else -> error("Unexpected query key")
                }
            }

            if (warmCache) resolve(b) shouldBe true
            return resolve(x)
        }

        answerForX(warmCache = false) shouldBe true
        answerForX(warmCache = true) shouldBe true
    }

    @Test
    fun `evaluates each shared cycle entry once when sibling frames differ`() {
        val depth = 28
        val keys = compileContentForTest(
            (0..depth).joinToString("\n") { level ->
                """
                val items$level = false
                val left$level = false
                val right$level = false
                """.trimIndent()
            },
        ).declarations.chunked(3)
        val coverage = CoverageQueries()
        val getters = coverage.query<KtDeclaration, Boolean>(onCycle = false)
        val expressions = coverage.query<KtDeclaration, Boolean>(onCycle = false, cacheCompleted = false)
        val evaluations = IntArray(depth + 1)

        fun covered(level: Int): Boolean {
            val (getter, left, right) = keys[level]
            return getters.resolve(getter) {
                evaluations[level] += 1
                evaluations[level] shouldBe 1
                val predecessorsCovered = level == 0 || listOf(left, right).all { branch ->
                    expressions.resolve(branch) { covered(level - 1) }
                }
                predecessorsCovered && !covered(level)
            }
        }

        covered(depth) shouldBe true
        evaluations.toList() shouldBe List(depth + 1) { 1 }
    }

    @Test
    fun `propagates active dependencies from cache hits to enclosing frames`() {
        val keys = compileContentForTest(
            """
            val root = false
            val branch1 = false
            val branch2 = false
            val outer = false
            val mid = false
            """.trimIndent(),
        ).declarations
        val root = keys[0]
        val branch1 = keys[1]
        val branch2 = keys[2]
        val outer = keys[3]
        val mid = keys[4]

        fun run(warmRoot: Boolean): Pair<Boolean, Int> {
            val coverage = CoverageQueries()
            val query = coverage.query<KtDeclaration, Boolean>(onCycle = false)
            var midEvaluations = 0

            fun resolve(key: KtDeclaration): Boolean = query.resolve(key) {
                when (this) {
                    root -> {
                        val first = resolve(branch1)
                        (first && resolve(branch2)) || !first
                    }

                    branch1 -> {
                        resolve(mid)
                    }

                    branch2 -> {
                        resolve(outer)
                    }

                    outer -> {
                        resolve(mid)
                    }

                    mid -> {
                        midEvaluations += 1
                        !resolve(root)
                    }

                    else -> {
                        error("Unexpected query key")
                    }
                }
            }

            if (warmRoot) {
                resolve(root) shouldBe true
                // branch2 -> outer -> mid hits mid's cached entry while root is active.
                midEvaluations shouldBe 1
            }
            return resolve(outer) to midEvaluations
        }

        val (coldAnswer, _) = run(warmRoot = false)
        val (warmAnswer, warmMidEvals) = run(warmRoot = true)
        coldAnswer shouldBe false
        warmAnswer shouldBe false
        warmMidEvals shouldBe 2
    }

    @Test
    fun `avoids single-slot cache thrashing across a shared cyclic hub`() {
        val depth = 20
        val keys = compileContentForTest(
            buildString {
                appendLine("val hub = false")
                for (level in 0..depth) {
                    appendLine("val a$level = false")
                }
            },
        ).declarations
        val hub = keys.first()
        val chain = keys.drop(1)

        val coverage = CoverageQueries()
        val query = coverage.query<KtDeclaration, Boolean>(onCycle = false)
        val chainEvals = IntArray(depth + 1)

        fun resolveChain(key: KtDeclaration): Boolean = query.resolve(key) {
            when (this) {
                hub -> {
                    (0 until depth).all { idx -> resolveChain(chain[idx]) }
                }

                else -> {
                    val level = chain.indexOf(this)
                    chainEvals[level] += 1
                    require(chainEvals[level] <= 2) { "Thrashed at level $level" }
                    if (level == 0) {
                        resolveChain(hub) || true
                    } else {
                        val first = resolveChain(chain[level - 1])
                        val viaHub = resolveChain(hub) || true
                        val second = resolveChain(chain[level - 1])
                        first && viaHub && second
                    }
                }
            }
        }

        resolveChain(chain[depth]) shouldBe true
        chainEvals.max() shouldBe 2
    }

    @Test
    fun `promotes a reused context and evicts the least recently used context`() {
        val keys = compileContentForTest(
            (0..5).joinToString("\n") { "val key$it = $it" },
        ).declarations
        val sharedKey = keys.first()
        val contexts = keys.drop(1)
        val coverage = CoverageQueries()
        val cached = coverage.query<KtDeclaration, Int>(onCycle = -1)
        val uncached = coverage.query<KtDeclaration, Int>(onCycle = 0, cacheCompleted = false)
        var sharedEvaluations = 0

        fun resolveContext(index: Int): Int = uncached.resolve(contexts[index]) {
            2 + cached.resolve(sharedKey) {
                sharedEvaluations += 1
                // Only the active context returns 0. Other contexts return 2 + the shared cutoff of -1.
                contexts.indices.first { resolveContext(it) == 0 }
            }
        }

        val evaluationsAfterEachRead = listOf(0, 1, 2, 3, 0, 4, 0, 1).map { index ->
            resolveContext(index) shouldBe index + 2
            sharedEvaluations
        }
        evaluationsAfterEachRead shouldBe listOf(1, 2, 3, 4, 4, 5, 5, 6)
    }

    @Test
    fun `handles nested cycles with multiple cutoffs, repeated cutoffs, and deep stacks`() {
        val keys = compileContentForTest(
            """
            val outer = false
            val inner = false
            val leaf = false
            val pad1 = false
            val pad2 = false
            val pad3 = false
            """.trimIndent(),
        ).declarations
        val outer = keys[0]
        val inner = keys[1]
        val leaf = keys[2]
        val pad1 = keys[3]
        val pad2 = keys[4]
        val pad3 = keys[5]

        val coverage = CoverageQueries()
        val query = coverage.query<KtDeclaration, Boolean>(onCycle = false)
        var innerEvals = 0

        fun resolve(key: KtDeclaration): Boolean = query.resolve(key) {
            when (this) {
                // Evaluate inner directly, then under a deeper padded stack (active.size > reqInactive.size).
                outer -> {
                    val direct = resolve(inner)
                    (direct && resolve(pad1)) || !direct
                }
                pad1 -> resolve(pad2)
                pad2 -> resolve(pad3)
                pad3 -> resolve(inner)
                // Hit outer cutoff twice (deduplicating cutoff) and hit inner cutoff via leaf (size > 1 removal).
                inner -> {
                    innerEvals += 1
                    !resolve(outer) && !resolve(outer) && resolve(leaf)
                }
                leaf -> !resolve(inner) && !resolve(outer)
                else -> error("Unexpected key")
            }
        }

        resolve(outer) shouldBe true
        innerEvals shouldBe 1
        // Top-level hit on outer's baseCompleted (enclosing == null) and invalidation when outer exits for inner.
        resolve(outer) shouldBe true
        innerEvals shouldBe 1
        resolve(inner) shouldBe false
        innerEvals shouldBe 2
    }

    @Test
    fun `re-evaluates non-caching queries while cutting cycles and propagating dependencies`() {
        val (outer, helper, cyclic) = compileContentForTest(
            """
            val outer = false
            val helper = false
            val cyclic = false
            """.trimIndent(),
        ).declarations
        val coverage = CoverageQueries()
        val caching = coverage.query<KtDeclaration, Boolean>(onCycle = false, cacheCompleted = true)
        val nonCaching = coverage.query<KtDeclaration, Boolean>(onCycle = false, cacheCompleted = false)
        var helperEvals = 0

        fun resolveCaching(key: KtDeclaration): Boolean = caching.resolve(key) {
            when (this) {
                outer -> nonCaching.resolve(helper) {
                    helperEvals += 1
                    !resolveCaching(cyclic)
                }

                cyclic -> {
                    resolveCaching(outer)
                }

                else -> {
                    error("Unexpected key")
                }
            }
        }

        // Repeated calls to a non-caching query re-evaluate even when acyclic.
        var directEvals = 0
        fun directNonCaching(): Boolean = nonCaching.resolve(helper) {
            directEvals += 1
            true
        }
        directNonCaching() shouldBe true
        directNonCaching() shouldBe true
        directEvals shouldBe 2

        // Warm outer first (active = {}): outer -> helper -> !cyclic -> outer (cutoff=false) => cyclic=false => outer=true.
        resolveCaching(outer) shouldBe true
        helperEvals shouldBe 1

        // Now resolve cyclic (active = {cyclic}): outer must miss cache because cyclic is in its requiredInactive.
        resolveCaching(cyclic) shouldBe true
        helperEvals shouldBe 2
    }

    @Test
    fun `isolates distinct queries sharing the same PSI key and caches null values`() {
        val key = compileContentForTest("val shared = 0").declarations.single()
        val coverage = CoverageQueries()
        val nullableQuery = coverage.query<KtDeclaration, String?>(onCycle = "cycle")
        val boolQuery = coverage.query<KtDeclaration, Boolean>(onCycle = false)
        var nullableEvals = 0
        var boolEvals = 0

        val first = nullableQuery.resolve(key) {
            nullableEvals += 1
            // Same PSI element active in nullableQuery must not trigger a cycle in boolQuery.
            val nested = boolQuery.resolve(key) {
                boolEvals += 1
                true
            }
            nested shouldBe true
            null
        }
        val second = nullableQuery.resolve(key) {
            nullableEvals += 1
            "unexpected"
        }

        first shouldBe null
        second shouldBe null
        nullableEvals shouldBe 1
        boolEvals shouldBe 1
    }

    @Test
    fun `restores stack state without caching when evaluation throws`() {
        val (outer, inner) = compileContentForTest(
            """
            val outer = false
            val inner = false
            """.trimIndent(),
        ).declarations
        val coverage = CoverageQueries()
        val query = coverage.query<KtDeclaration, Boolean>(onCycle = false)
        var shouldFail = true
        var innerEvals = 0

        fun resolve(key: KtDeclaration): Boolean = query.resolve(key) {
            when (this) {
                outer -> resolve(inner)
                inner -> {
                    innerEvals += 1
                    check(!shouldFail) { "boom" }
                    true
                }
                else -> error("Unexpected key")
            }
        }

        shouldThrow<IllegalStateException> { resolve(outer) }
        shouldFail = false
        resolve(outer) shouldBe true
        resolve(outer) shouldBe true
        innerEvals shouldBe 2
    }

    @Test
    fun `settles acyclic diamond DAGs without retaining dependency sets`() {
        val depth = 200
        val keys = compileContentForTest(
            (0..depth).joinToString("\n") { "val node$it = false" },
        ).declarations
        val coverage = CoverageQueries()
        val query = coverage.query<KtDeclaration, Boolean>(onCycle = false)
        val evals = IntArray(depth + 1)

        fun resolve(level: Int): Boolean = query.resolve(keys[level]) {
            evals[level] += 1
            level == 0 || (resolve(level - 1) && resolve(level - 1))
        }

        resolve(depth) shouldBe true
        resolve(depth) shouldBe true
        evals.toList() shouldBe List(depth + 1) { 1 }

        val entries = query.readField("entries") as Map<*, *>
        entries.size shouldBe depth + 1
        entries.values.forEach { value ->
            val entry = requireNotNull(value)
            requireNotNull(entry.readField("settled")).readField("value") shouldBe true
            entry.readField("baseCompleted") shouldBe null
            entry.readField("contextual") shouldBe emptyList<Any>()
        }
    }

    private fun Any.readField(name: String): Any? =
        javaClass.getDeclaredField(name).apply { isAccessible = true }.get(this)
}
