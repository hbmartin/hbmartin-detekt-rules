package me.haroldmartin.detektrules

import dev.detekt.api.Config
import dev.detekt.test.junit.KotlinCoreEnvironmentTest
import dev.detekt.test.lintWithContext
import dev.detekt.test.utils.KotlinEnvironmentContainer
import io.kotest.matchers.shouldBe
import org.junit.jupiter.api.Test

@KotlinCoreEnvironmentTest
internal class NoCallableReferenceToJavaClassTest(private val env: KotlinEnvironmentContainer) {
    @Test
    fun `reports a reference to javaClass on a class and on an object`() {
        val code = """
        class Foo
        fun probe(foo: Foo) {
            println(Foo::javaClass.name)
            println(foo::javaClass.name)
        }
        """
        val findings = NoCallableReferenceToJavaClass(Config.empty).lintWithContext(env, code)
        findings.map { it.message } shouldBe listOf(
            "`Foo::javaClass` is a reference to the javaClass property. " +
                "Use ::class.java for a class, or .javaClass for an object's class",
            "`foo::javaClass` is a reference to the javaClass property. " +
                "Use ::class.java for a class, or .javaClass for an object's class",
        )
    }

    @Test
    fun `does not report a reference that is used as a function`() {
        NoCallableReferenceToJavaClass(Config.empty).shouldReportMarkedLines(
            env,
            """
            class Foo {
                fun selfName(): String = ::javaClass.name // reported
            }
            fun interface ClassExtractor {
                fun extract(value: Foo): Class<Foo>
            }
            fun describe(toClass: (Foo) -> Class<Foo>, foo: Foo): String = toClass(foo).name
            fun extract(extractor: ClassExtractor, foo: Foo): String = extractor.extract(foo).name
            fun probe(foo: Foo, items: List<Any>) {
                val kept = Foo::javaClass // reported
                println(kept)
                println(items.map(Any::javaClass))
                println(describe(Foo::javaClass, foo))
                println(extract(Foo::javaClass, foo))
                val typed: (Foo) -> Class<Foo> = Foo::javaClass
                println(typed(foo))
                println(java.util.Optional.of(foo).map(Foo::javaClass))
                println(listOf(Foo::javaClass)) // reported
            }
            """,
        )
    }

    @Test
    fun `does not report the class itself or a member named javaClass`() {
        NoCallableReferenceToJavaClass(Config.empty).shouldReportMarkedLines(
            env,
            """
            class Foo
            class Holder {
                val javaClass: String = "mine"
            }
            fun probe(foo: Foo) {
                println(Foo::javaClass.name) // reported
                println(Foo::class.java.name)
                println(foo.javaClass.name)
                println(Holder::javaClass.name)
                println(Foo::toString.name)
            }
            """,
        )
    }
}
