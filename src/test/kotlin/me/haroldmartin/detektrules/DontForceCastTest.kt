package me.haroldmartin.detektrules

import dev.detekt.api.Config
import dev.detekt.test.lint
import io.kotest.matchers.collections.shouldHaveSize
import io.kotest.matchers.shouldBe
import org.junit.jupiter.api.Test

internal class DontForceCastTest {
    @Test
    fun `reports unsafe casting`() {
        val code = """
        val y = 1
        val shouldError: String = y as String
        val shouldNotError: String? = y as? String
        """
        val findings = DontForceCast(Config.empty).lint(code)
        findings shouldHaveSize 1
    }

    @Test
    fun `reports unsafe casting for sealed classes`() {
        val code = """
        sealed class LoadingState<T : Any> {
            class Loading<T : Any> : LoadingState<T>()
            data class Success<T : Any>(val payload: T) : LoadingState<T>()
            data class ErrorOnLoad<T : Any>(val error: String) : LoadingState<T>()
        }

        fun shouldError(state: LoadingState<Int>): Unit {
            val isLoading = state is LoadingState.Loading<*>
            val payload = if (!isLoading) {
                (state as LoadingState.Success<Int>).payload
            } else {
                null
            }
            println(payload)
        }
        """
        val findings = DontForceCast(Config.empty).lint(code)
        findings shouldHaveSize 1
    }

    @Test
    fun `explains that as doesn't check an erased type parameter`() {
        val code = """
        class Box<T>(private val value: Any?) {
            val objectReader = object {
                fun read(): T = value as T
            }

            fun get(): T = value as T
            fun getOrNull(): T? = value as T?
            fun getNotNull(): T & Any = value as (T & Any)
            inner class Reader {
                fun read(): T = value as T
            }
        }

        fun <R> convert(value: Any?): R {
            val reader = object {
                fun read(): R = value as R
            }
            return reader.read()
        }

        val <E> List<E>.head: E
            get() = get(0) as E
        """
        val messages = DontForceCast(Config.empty).lint(code).map { it.message }
        messages shouldBe listOf(
            erasedMessage(cast = "value as T", typeParameter = "T"),
            erasedMessage(cast = "value as T", typeParameter = "T"),
            erasedMessage(cast = "value as T?", typeParameter = "T"),
            erasedMessage(cast = "value as (T & Any)", typeParameter = "T"),
            erasedMessage(cast = "value as T", typeParameter = "T"),
            erasedMessage(cast = "value as R", typeParameter = "R"),
            erasedMessage(cast = "get(0) as E", typeParameter = "E"),
        )
    }

    @Test
    fun `suggests a safe cast when target is not a bare erased type parameter`() {
        val code = """
        class T

        class Outer<T>(val item: T) {
            class Nested {
                fun read(value: Any): Any = value as T
            }

            companion object {
                fun read(value: Any): Any = value as T
            }
        }

        inline fun <reified R> convert(value: Any): R = value as R
        fun <E> elements(value: Any): List<E> = value as List<E>
        """
        val messages = DontForceCast(Config.empty).lint(code).map { it.message }
        messages shouldBe listOf("value as T", "value as T", "value as R", "value as List<E>").map(::unsafeMessage)
    }

    @Test
    fun `does not treat shadowed type parameters as erased`() {
        val code = """
        class Holder<T> {
            inner class Inner {
                typealias T = String
                fun shadowedByAlias(value: Any): Any = value as T
            }
        }

        fun <T> localShadowing(value: Any): Any {
            class T {
                fun selfCast(other: Any): T = other as T
            }
            val local = value as T
            return local.selfCast(local)
        }
        """
        val messages = DontForceCast(Config.empty).lint(code).map { it.message }
        messages shouldBe listOf("value as T", "other as T", "value as T").map(::unsafeMessage)
    }

    @Test
    fun `suggests a safe cast when an inner class inherits a class with the type parameter's name`() {
        val code = """
        open class Base {
            class T(val id: Int)
        }

        open class ProtectedBase {
            protected class T(val id: Int)
        }

        class Outer<T> {
            inner class Inheriting : Base() {
                fun read(value: Any): Int = (value as T).id
            }

            inner class InheritingProtected : ProtectedBase() {
                fun read(value: Any): Int = (value as T).id
            }

            inner class Plain {
                fun read(value: Any?): T = value as T
            }
        }
        """
        val messages = DontForceCast(Config.empty).lint(code).map { it.message }
        messages shouldBe listOf(
            unsafeMessage("value as T"),
            unsafeMessage("value as T"),
            erasedMessage(cast = "value as T", typeParameter = "T"),
        )
    }

    @Test
    fun `respects own type parameters, nested boundaries, and local subclasses with inheritance`() {
        val code = """
        open class Base {
            class T(val id: Int)
        }

        class Outer<T> : Base() {
            fun ownTypeParameter(value: Any?): T = value as T

            inner class Inner {
                fun outerTypeParameter(value: Any?): T = value as T
            }

            class Nested {
                fun inheritedFromOuterBase(value: Any): Int = (value as T).id
            }
        }

        fun <T> localAndAnonymous(value: Any): Int {
            class Local : Base() {
                fun read(): Int = (value as T).id
            }

            val anonymous = object : Base() {
                fun read(): Int = (value as T).id
            }

            return Local().read() + anonymous.read()
        }

        // Compiles only if T is Outer's type parameter in Outer and Inner.
        val own: String = Outer<String>().ownTypeParameter("x")
        val inner: String = Outer<String>().Inner().outerTypeParameter("x")
        """
        val messages = DontForceCast(Config.empty).lint(code).map { it.message }
        messages shouldBe listOf(
            erasedMessage(cast = "value as T", typeParameter = "T"),
            erasedMessage(cast = "value as T", typeParameter = "T"),
            unsafeMessage("value as T"),
            unsafeMessage("value as T"),
            unsafeMessage("value as T"),
        )
    }

    @Test
    fun `treats a type parameter as erased when a class in its scope has the same name`() {
        val code = """
        class WithNested<T> {
            class T
            fun read(value: Any?): T = value as T
        }

        class WithCompanion<T> {
            companion object {
                class T
            }
            fun read(value: Any?): T = value as T
        }

        class Outer<T> {
            inner class T {
                fun read(value: Any?): T = value as T
            }

            val reader = this.T()
        }

        class OuterWithNonInner<T> {
            class T {
                fun read(value: Any?): T = value as T
            }
        }

        class NotGeneric {
            class T {
                fun read(value: Any?): T = value as T
            }
        }

        // Each compiles only if T is the type parameter.
        val nested: String = WithNested<String>().read("x")
        val companion: String = WithCompanion<String>().read("x")
        val inner: String = Outer<String>().reader.read("x")
        val nonInner: OuterWithNonInner.T = OuterWithNonInner.T().read(OuterWithNonInner.T())
        """
        val messages = DontForceCast(Config.empty).lint(code).map { it.message }
        messages shouldBe listOf(
            erasedMessage(cast = "value as T", typeParameter = "T"),
            erasedMessage(cast = "value as T", typeParameter = "T"),
            erasedMessage(cast = "value as T", typeParameter = "T"),
            unsafeMessage("value as T"),
            unsafeMessage("value as T"),
        )
    }

    @Test
    fun `resolves superclass behind inherited member import without letting an out-of-sight supertype shadow a subpackage`() {
        val cycleCode = """
        package com.example

        import com.example.Settings.primaryProp as Base

        open class Base(val primaryProp: Int) {
            class T(val id: Int)
        }

        object Settings : Base(0)

        class Outer<T> {
            inner class Sub : Base(0) {
                fun read(value: Any): Int = (value as T).id
            }
        }

        val useImport = Base
        """
        DontForceCast(Config.empty).lint(cycleCode).map { it.message } shouldBe listOf(
            unsafeMessage("value as T"),
        )

        val subpackageCode = """
        package me.haroldmartin

        import me.haroldmartin.detektrules.ParentInAnotherFile as Base

        open class Base {
            class T(val id: Int)
        }

        object detektrules : Comparable<Any> {
            override fun compareTo(other: Any): Int = 0
        }

        class Outer<T> {
            inner class Sub : Base() {
                fun read(value: Any?): T = value as T
            }
        }

        val erasedCheck: String = Outer<String>().Sub().read("x")
        val useObject = detektrules
        """
        DontForceCast(Config.empty).lint(subpackageCode).map { it.message } shouldBe listOf(
            erasedMessage(cast = "value as T", typeParameter = "T"),
        )
    }

    @Test
    fun `finds a superclass behind the import of a member that an object inherits from an indirect or unseen supertype`() {
        val code = """
        package com.example

        import com.example.Chain.rootProp as Root
        import com.example.Failure.message as Unseen
        import com.example.Other.rootProp as Shared
        import com.example.Outer.Settings.prop as Enclosing

        open class Root(val rootProp: Int)

        open class Middle : Root(0)

        open class Shared {
            class T(val id: Int)
        }

        open class Unseen {
            class T(val id: Int)
        }

        open class Enclosing {
            class T(val id: Int)
            open class Nested(val prop: Int)
        }

        object Chain : Middle()

        object Other : Middle()

        object Failure : Throwable()

        class Outer<T> : Enclosing() {
            object Settings : Nested(0)

            inner class SharedAncestor : Shared() {
                fun read(shared: Any): Int = (shared as T).id
            }

            inner class UnseenSupertype : Unseen() {
                fun read(unseen: Any): Int = (unseen as T).id
            }

            inner class NestedObject : Enclosing() {
                fun read(nested: Any): Int = (nested as T).id
            }
        }

        class Erased<T> {
            fun read(value: Any?): T = value as T
        }

        val useImports = listOf(Root, Unseen, Shared, Enclosing)
        """
        DontForceCast(Config.empty).lint(code).map { it.message } shouldBe listOf(
            unsafeMessage("shared as T"),
            unsafeMessage("unseen as T"),
            unsafeMessage("nested as T"),
            erasedMessage(cast = "value as T", typeParameter = "T"),
        )
    }
}

private fun unsafeMessage(cast: String) = "`$cast` is an unsafe cast that can fail at runtime. Use as? and handle null with ?: or an explicit check."

private fun erasedMessage(cast: String, typeParameter: String) =
    "`$cast` is an unchecked cast: $typeParameter is erased at runtime, so as? can't check it either. " +
        "Use a reified type parameter or KClass.safeCast instead."
