package me.haroldmartin.detektrules

import dev.detekt.api.Config
import dev.detekt.api.Finding
import dev.detekt.test.TestConfig
import dev.detekt.test.lint
import dev.detekt.test.utils.compileContentForTest
import io.kotest.matchers.collections.shouldHaveSize
import io.kotest.matchers.shouldBe
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.assertTimeoutPreemptively
import java.time.Duration

internal class NoCallbacksInFunctionsTest {
    @Test
    fun `allows composables without a packaged config unless the annotation list is overridden`() {
        val code = """
            annotation class Composable
            @Composable fun Screen(click: () -> Unit) = Unit
            fun actions(click: () -> Unit) = click
        """
        NoCallbacksInFunctions(Config.empty).lint(code).map { it.callbackSignature() } shouldBe
            listOf("actions should not have callbacks: () -> Unit")
        NoCallbacksInFunctions(TestConfig("ignoreAnnotated" to emptyList<String>())).lint(code) shouldHaveSize 2
    }

    @Test
    fun `the built-in composable exemption follows import aliases`() {
        val code = """
            package androidx.compose.runtime

            import androidx.compose.runtime.Composable as Ui
            import androidx.compose.runtime.Marker as Composable

            annotation class Composable
            annotation class Marker
            @Ui fun Screen(click: () -> Unit) = Unit
            @Composable fun marked(click: () -> Unit) = click
        """
        NoCallbacksInFunctions(Config.empty).lint(code).map { it.callbackSignature() } shouldBe
            listOf("marked should not have callbacks: () -> Unit")
    }

    @Test
    fun `does not report functions with no callbacks`() {
        val code = """
        fun thisIsFine(s: String) {
            println(s)
        }
        fun thisIsAlsoFine() {
            println("o hai")
        }
        """
        val findings = NoCallbacksInFunctions(Config.empty).lint(code)
        findings shouldHaveSize 0
    }

    @Test
    fun `reports function with single callback`() {
        val code = """
        fun doSomething(callback1: (Float) -> Unit) {
            callback1(1f)
        }
        """
        val findings = NoCallbacksInFunctions(Config.empty).lint(code)
        findings shouldHaveSize 1
    }

    @Test
    fun `reports function with multiple callbacks`() {
        val code = """
        private fun doSomethingElse(
            parameter: List<Int>,
            callback4: (Boolean) -> Unit,
            anotherCallback5: (Any) -> Unit,
            anotherParameter: List<Int>,
        ) {
            callback4(true)
        }
        """
        val findings = NoCallbacksInFunctions(Config.empty).lint(code)
        findings shouldHaveSize 1
    }

    @Test
    fun `does not report extension function`() {
        val code = """
private fun <T> List<T>.visitEach(function: (T) -> Unit) {
    for (i in 0 until size) {
        function(get(i))
    }
}
        """
        val findings = NoCallbacksInFunctions(Config.empty).lint(code)
        findings shouldHaveSize 0
    }

    @Test
    fun `does not report receiver function`() {
        val code = """
fun mydsl(function: String.() -> Unit) {
}
        """
        val findings = NoCallbacksInFunctions(Config.empty).lint(code)
        findings shouldHaveSize 0
    }

    @Test
    fun `does report extension function if disallowed`() {
        val code = """
private fun <T> List<T>.visitEach(function: (T) -> Unit) {
    for (i in 0 until size) {
        function(get(i))
    }
}
        """
        val findings = NoCallbacksInFunctions(TestConfig("allowExtensions" to false)).lint(code)
        findings shouldHaveSize 1
    }

    @Test
    fun `does report receiver function if disallowed`() {
        val code = """
fun mydsl(function: String.() -> Unit) {
}
        """
        val findings = NoCallbacksInFunctions(TestConfig("allowReceivers" to false)).lint(code)
        findings shouldHaveSize 1
    }

    @Test
    fun `does report inline function if not allowed`() {
        val code = """
inline fun myinline(function: () -> Unit) {
}
        """
        val findings = NoCallbacksInFunctions(TestConfig("allowInline" to false)).lint(code)
        findings shouldHaveSize 1
    }

    @Test
    fun `does not report inline function by default`() {
        val code = """
inline fun myinline(function: () -> Unit) {
}
        """
        val findings = NoCallbacksInFunctions(Config.empty).lint(code)
        findings shouldHaveSize 0
    }

    @Test
    fun `reports non inline callback when only inline callbacks are allowed`() {
        val code = """
        fun notInline(function: () -> Unit) {
            function()
        }
        """
        val findings = NoCallbacksInFunctions(Config.empty).lint(code)
        findings shouldHaveSize 1
    }

    @Test
    fun `does not report suspend function types or the parameters of suspend functions`() {
        val code = """
        typealias Block = suspend () -> Int
        typealias Done = () -> Unit
        fun plain(block: suspend () -> Int) = block
        fun nullable(block: (suspend () -> Int)?) = block
        fun aliased(block: Block) = block
        fun nullableAlias(block: Block?) = block
        suspend fun suspending(done: () -> Unit) = done()
        suspend fun suspendingAlias(done: Done) = done()
        fun takesSuspend(callback: (suspend () -> Int) -> Unit) = callback
        fun returnsSuspend(callback: () -> suspend () -> Int) = callback
        fun mixed(block: suspend () -> Int, done: () -> Unit) = done()
        fun aliasedCallback(done: Done) = done()
        """
        val findings = NoCallbacksInFunctions(Config.empty).lint(code)
        findings.map { it.callbackSignature() } shouldBe listOf(
            "takesSuspend should not have callbacks: (suspend () -> Int) -> Unit",
            "returnsSuspend should not have callbacks: () -> suspend () -> Int",
            "mixed should not have callbacks: () -> Unit",
            "aliasedCallback should not have callbacks: Done",
        )
    }

    @Test
    fun `reports a callback where it is declared and not on its overrides`() {
        val code = """
        interface Loader {
            fun load(done: (Int) -> Unit)
        }
        abstract class Base {
            abstract fun run(done: () -> Unit)
            open fun stop(done: () -> Unit) = done()
        }
        class Impl : Base(), Loader {
            override fun load(done: (Int) -> Unit) = done(1)
            override fun run(done: () -> Unit) = done()
            override fun stop(done: () -> Unit) = done()
            fun own(done: () -> Unit) = done()
        }
        """
        val findings = NoCallbacksInFunctions(Config.empty).lint(code)
        findings.map { it.message.substringBefore(" should") } shouldBe listOf("load", "run", "stop", "own")
        findings.map { it.entity.location.source.line } shouldBe listOf(3, 6, 7, 13)
    }

    @Test
    fun `reports a callback on an expect function and not on the actual one that has to match it`() {
        val code = """
        expect fun fetch(done: (Int) -> Unit)

        actual fun fetch(done: (Int) -> Unit) = done(1)

        expect class Loader {
            fun load(done: (Int) -> Unit)
        }

        actual class Loader {
            actual fun load(done: (Int) -> Unit) = done(1)

            fun reload(done: (Int) -> Unit) = done(2)
        }
        """
        // Not compiled, since an expect declaration and its actual one belong to different source sets.
        val findings = NoCallbacksInFunctions(Config.empty).lint(compileContentForTest(code))
        findings.map { it.message.substringBefore(" should") } shouldBe listOf("fetch", "load", "reload")
        findings.map { it.entity.location.source.line } shouldBe listOf(2, 7, 13)
    }

    @Test
    fun `reports nullable callbacks`() {
        val code = """
        fun nullable(callback: ((Int) -> Unit)?) = callback?.invoke(1)
        fun withDefault(callback: (() -> Unit)? = null) = callback?.invoke()
        fun notACallback(name: String?) = name
        """
        val findings = NoCallbacksInFunctions(Config.empty).lint(code)
        findings.map { it.callbackSignature() } shouldBe listOf(
            "nullable should not have callbacks: ((Int) -> Unit)?",
            "withDefault should not have callbacks: (() -> Unit)?",
        )
    }

    @Test
    fun `reports callbacks that take a receiver lambda`() {
        val code = """
        fun nested(callback: (String.() -> Unit) -> Unit) = callback { }
        fun receiver(block: String.() -> Unit) = "".block()
        fun nullableReceiver(block: (String.() -> Unit)?) = block?.invoke("")
        """
        val findings = NoCallbacksInFunctions(Config.empty).lint(code)
        findings.map { it.callbackSignature() } shouldBe listOf("nested should not have callbacks: (String.() -> Unit) -> Unit")
    }

    @Test
    fun `reports callbacks behind a typealias in the same file`() {
        val code = """
        typealias Done = () -> Unit
        typealias MaybeDone = Done?
        typealias Handler<T> = (T) -> Unit
        typealias Block = String.() -> Unit
        typealias Name = String

        fun aliased(callback: Done) = callback()
        fun chained(callback: MaybeDone) = callback?.invoke()
        fun generic(callback: Handler<Int>) = callback(1)
        fun receiver(block: Block) = "".block()
        fun notACallback(name: Name) = name

        class Screen {
            typealias Tapped = () -> Unit
            fun nested(callback: Tapped) = callback()
        }
        """
        val findings = NoCallbacksInFunctions(Config.empty).lint(code)
        findings.map { it.callbackSignature() } shouldBe listOf(
            "aliased should not have callbacks: Done",
            "chained should not have callbacks: MaybeDone",
            "generic should not have callbacks: Handler<Int>",
            "nested should not have callbacks: Tapped",
        )
    }

    @Test
    fun `does not follow a typealias hidden by a type parameter or nested class`() {
        val code = """
        typealias Handler = () -> Unit

        fun aliased(handler: Handler) = handler()
        fun <Handler> typeParameter(handler: Handler) = handler

        class Generic<Handler> {
            fun classTypeParameter(handler: Handler) = handler
        }

        class Outer {
            class Handler
            fun nestedClass(handler: Handler) = handler
        }
        """
        val findings = NoCallbacksInFunctions(Config.empty).lint(code)
        findings.map { it.callbackSignature() } shouldBe listOf("aliased should not have callbacks: Handler")
    }

    @Test
    fun `reports qualified nested and companion-object typealiases in the same file`() {
        val code = """
        object Ui {
            class Screen {
                typealias Tapped = () -> Unit
            }
        }

        class Tasks {
            companion object {
                typealias Done = () -> Unit
            }

            fun insideOwner(done: Done) = done()
        }

        class NamedTasks {
            companion object Helpers {
                typealias Done = () -> Unit
            }
        }

        fun qualifiedNested(onTap: Ui.Screen.Tapped) = onTap()
        fun qualifiedCompanion(done: Tasks.Companion.Done) = done()
        fun qualifiedNamedCompanion(done: NamedTasks.Helpers.Done) = done()
        """
        val findings = NoCallbacksInFunctions(Config.empty).lint(code)
        findings.map { it.callbackSignature() } shouldBe listOf(
            "insideOwner should not have callbacks: Done",
            "qualifiedNested should not have callbacks: Ui.Screen.Tapped",
            "qualifiedCompanion should not have callbacks: Tasks.Companion.Done",
            "qualifiedNamedCompanion should not have callbacks: NamedTasks.Helpers.Done",
        )
    }

    @Test
    fun `respects nested class, companion, and local class scoping for typealiases`() {
        val code = """
        typealias Handler = () -> Unit

        class Outer<Handler> {
            class Nested {
                fun inNested(handler: Handler) = handler()
            }

            companion object {
                fun inCompanion(handler: Handler) = handler()
            }

            inner class Inner {
                fun inInner(handler: Handler) = handler
            }
        }

        class WithCompanionShadow {
            companion object {
                class Handler
            }

            fun shadowedByCompanion(handler: Handler) = handler
        }

        class WithTypeAliasShadow {
            typealias Handler = String

            fun shadowedByAlias(handler: Handler) = handler
        }

        fun localShadowing() {
            fun beforeLocal(handler: Handler) = handler()
            class Handler
            fun afterLocal(handler: Handler) = handler
        }
        """
        val findings = NoCallbacksInFunctions(Config.empty).lint(code)
        findings.map { it.callbackSignature() } shouldBe listOf(
            "inNested should not have callbacks: Handler",
            "inCompanion should not have callbacks: Handler",
            "beforeLocal should not have callbacks: Handler",
        )
    }

    @Test
    fun `prefers a class's own type parameter over its nested typealias`() {
        val code = """
        class Generic<Handler> {
            typealias Handler = () -> Unit
            fun typeParameter(handler: Handler): Handler = handler
        }

        class Plain {
            typealias Handler = () -> Unit
            fun nestedAlias(handler: Handler) = handler()
        }

        // Compiles only if Handler is the type parameter inside Generic.
        val name: String = Generic<String>().typeParameter("name")
        """
        val findings = NoCallbacksInFunctions(Config.empty).lint(code)
        findings.map { it.callbackSignature() } shouldBe listOf("nestedAlias should not have callbacks: Handler")
    }

    @Test
    fun `looks past nearer declarations that can't resolve the whole qualified name`() {
        val code = """
        object Screen {
            typealias Tapped = () -> Unit
        }

        class Host {
            class Screen
            fun pastNestedClass(callback: Screen.Tapped) = callback()
        }

        class HostWithCompanion {
            class Screen
            companion object {
                object Screen {
                    typealias Tapped = (Int) -> Unit
                }
            }
            fun pastNestedClassToCompanion(callback: Screen.Tapped) = callback(1)
        }

        class NearerMatch {
            object Screen {
                typealias Tapped = String
            }
            fun nearerAlias(name: Screen.Tapped) = name.length
        }

        fun <Screen> pastTypeParameter(callback: Screen.Tapped) = callback()
        """
        val findings = NoCallbacksInFunctions(Config.empty).lint(code)
        findings.map { it.callbackSignature() } shouldBe listOf(
            "pastNestedClass should not have callbacks: Screen.Tapped",
            "pastNestedClassToCompanion should not have callbacks: Screen.Tapped",
            "pastTypeParameter should not have callbacks: Screen.Tapped",
        )
    }

    @Test
    fun `looks past a private nested type that a qualified name can't see`() {
        val code = """
        object Screen {
            class Tapped {
                val id = 1
            }
            typealias Clicked = () -> Unit
        }

        class Outer {
            object Screen {
                private typealias Tapped = () -> Unit
                private class Clicked
                private fun insideOwner(callback: Screen.Tapped) = callback()
            }

            class Host {
                class Screen
                fun pastPrivateAlias(tapped: Screen.Tapped) = tapped.id
                fun pastPrivateClass(callback: Screen.Clicked) = callback()
            }
        }

        class Tasks {
            companion object {
                private typealias Done = () -> Unit
            }

            private fun aroundCompanion(done: Tasks.Companion.Done) = done()
        }
        """
        val findings = NoCallbacksInFunctions(Config.empty).lint(code)
        findings.map { it.callbackSignature() } shouldBe listOf(
            "insideOwner should not have callbacks: Screen.Tapped",
            "pastPrivateClass should not have callbacks: Screen.Clicked",
            "aroundCompanion should not have callbacks: Tasks.Companion.Done",
        )
    }

    @Test
    fun `looks past a protected nested type that a qualified name can't see`() {
        val code = """
        object Screen {
            class Tapped {
                val id = 1
            }
            typealias Clicked = () -> Unit
        }

        class Outer {
            open class Screen {
                protected typealias Tapped = () -> Unit
                protected class Clicked

                fun insideOwner(callback: Screen.Tapped) = callback()

                class Nested {
                    fun insideOwnerNested(callback: Screen.Tapped) = callback()
                }

                companion object {
                    fun insideOwnerCompanion(callback: Screen.Tapped) = callback()
                }
            }

            class Host {
                fun pastProtectedAlias(tapped: Screen.Tapped) = tapped.id
                fun pastProtectedClass(callback: Screen.Clicked) = callback()
            }

            open class Sub : Screen() {
                fun insideSub(callback: Screen.Tapped) = callback()

                class Nested {
                    fun insideSubNested(callback: Screen.Tapped) = callback()
                }

                companion object {
                    fun insideSubCompanion(callback: Screen.Tapped) = callback()
                }
            }

            class GrandSub : Sub() {
                fun insideGrandSub(callback: Screen.Tapped) = callback()
            }
        }
        """
        val findings = NoCallbacksInFunctions(Config.empty).lint(code)
        findings.map { it.callbackSignature() } shouldBe listOf(
            "insideOwner should not have callbacks: Screen.Tapped",
            "insideOwnerNested should not have callbacks: Screen.Tapped",
            "insideOwnerCompanion should not have callbacks: Screen.Tapped",
            "pastProtectedClass should not have callbacks: Screen.Clicked",
            "insideSub should not have callbacks: Screen.Tapped",
            "insideSubNested should not have callbacks: Screen.Tapped",
            "insideSubCompanion should not have callbacks: Screen.Tapped",
            "insideGrandSub should not have callbacks: Screen.Tapped",
        )
    }

    @Test
    fun `does not let an enum entry hide a callback typealias`() {
        val code = """
        typealias Done = () -> Unit

        enum class Status {
            Done;

            fun fromFile(callback: Done) = callback()
        }

        enum class WithCompanion {
            Done;

            companion object {
                typealias Done = () -> Unit
            }

            fun fromCompanion(callback: Done) = callback()
        }
        """
        val findings = NoCallbacksInFunctions(Config.empty).lint(code)
        findings.map { it.callbackSignature() } shouldBe listOf(
            "fromFile should not have callbacks: Done",
            "fromCompanion should not have callbacks: Done",
        )
    }

    @Test
    fun `finds the types that a class inherits before the file's typealiases`() {
        val code = """
        typealias Tapped = () -> Unit
        typealias BaseAlias = Base

        object Screen {
            typealias Tapped = () -> Unit
        }

        interface Contract {
            class Tapped
        }

        open class Base {
            open class Row {
                class Tapped(val row: Int)
            }

            object Screen {
                class Tapped(val screen: Int)
            }

            class Tapped(val base: Int)
            typealias Done = () -> Unit
        }

        open class Middle : Base()

        open class Hidden {
            private class Tapped
        }

        class Direct : Base() {
            fun inherited(tapped: Tapped) = tapped.base
            fun inheritedAlias(done: Done) = done()

            class Nested {
                fun fromOuterSuperclass(tapped: Tapped) = tapped.base
            }

            class Cell : Row() {
                fun fromInheritedSuperclass(tapped: Tapped) = tapped.row
            }
        }

        class Indirect : Middle() {
            fun fromGrandparent(tapped: Tapped) = tapped.base
        }

        class Aliased : BaseAlias() {
            fun fromAliasedSuperclass(tapped: Tapped) = tapped.base
        }

        class SecondaryConstructor : Contract, Base {
            constructor() : super()

            fun fromSuperclassWithoutCall(tapped: Tapped) = tapped.base
        }

        class Qualified : Base() {
            class Screen
            fun pastNestedClass(tapped: Screen.Tapped) = tapped.screen
        }

        val literal = object : Base() {
            fun inLiteral(tapped: Tapped) = tapped.base
        }

        class FromInterface : Contract {
            fun notInheritedFromInterface(tapped: Tapped) = tapped()
        }

        class FromPrivate : Hidden() {
            fun notInheritedFromPrivate(tapped: Tapped) = tapped()
        }

        class FromElsewhere : Exception() {
            fun superclassInAnotherFile(tapped: Tapped) = tapped()
        }
        """
        val findings = NoCallbacksInFunctions(Config.empty).lint(code)
        findings.map { it.callbackSignature() } shouldBe listOf(
            "inheritedAlias should not have callbacks: Done",
            "notInheritedFromInterface should not have callbacks: Tapped",
            "notInheritedFromPrivate should not have callbacks: Tapped",
            "superclassInAnotherFile should not have callbacks: Tapped",
        )
    }

    @Test
    fun `does not follow a typealias hidden by an import from another file`() {
        val code = """
        import kotlin.collections.List as Handler
        import kotlin.collections.Map as Screen

        typealias Handler<T> = (T) -> Unit
        typealias Done = () -> Unit

        object Screen {
            typealias Entry<K, V> = (K) -> V
        }

        fun imported(handler: Handler<String>) = handler.size
        fun importedQualifier(entry: Screen.Entry<String, Int>) = entry.key
        fun notImported(done: Done) = done()

        class Host {
            class Screen
            fun pastNestedClass(entry: Screen.Entry<String, Int>) = entry.key
        }
        """
        val findings = NoCallbacksInFunctions(Config.empty).lint(code)
        findings.map { it.callbackSignature() } shouldBe listOf("notImported should not have callbacks: Done")
    }

    @Test
    fun `follows imports of types in the same file`() {
        val code = """
        package com.example

        import com.example.Base.ProtectedDone as SubDone
        import com.example.Done
        import com.example.Handler as Callback
        import com.example.Ui.Clicked
        import com.example.Ui.Tapped

        typealias Done = () -> Unit
        typealias Handler = () -> Unit
        typealias Tapped = () -> Unit

        object Ui {
            typealias Clicked = () -> Unit
            class Tapped(val id: Int)
        }

        open class Base {
            protected typealias ProtectedDone = () -> Unit
        }

        class Sub : Base() {
            fun importedProtected(done: SubDone) = done()
        }

        fun redundantImport(done: Done) = done()
        fun importAlias(callback: Callback) = callback()
        fun nestedAlias(clicked: Clicked) = clicked()
        fun nestedClass(tapped: Tapped) = tapped.id
        """
        val findings = NoCallbacksInFunctions(Config.empty).lint(code)
        findings.map { it.callbackSignature() } shouldBe listOf(
            "importedProtected should not have callbacks: SubDone",
            "redundantImport should not have callbacks: Done",
            "importAlias should not have callbacks: Callback",
            "nestedAlias should not have callbacks: Clicked",
        )
    }

    @Test
    fun `finds the types that an expect class inherits`() {
        val code = """
        package com.example

        import com.example.Callback as Handler

        typealias Callback = () -> Unit
        typealias Tapped = () -> Unit

        interface Contract {
            class Handler
        }

        expect open class Base {
            class Handler
            class Tapped
            typealias Done = () -> Unit
        }

        expect class Child : Contract, Base {
            fun inherited(tapped: Tapped)
            fun inheritedOverImport(handler: Handler)
            fun inheritedAlias(done: Done)
        }

        expect class Scope {
            open class InnerBase {
                class Handler
            }

            class NestedChild : InnerBase {
                fun nestedInherited(handler: Handler)
            }

            class FromInterface : Contract {
                fun notInheritedFromInterface(handler: Handler)
            }
        }

        expect class Other {
            fun notInherited(tapped: Tapped)
        }
        """
        // Expect declarations compile only in a multiplatform project.
        val findings = NoCallbacksInFunctions(Config.empty).lint(compileContentForTest(code))
        findings.map { it.callbackSignature() } shouldBe listOf(
            "inheritedAlias should not have callbacks: Done",
            "notInheritedFromInterface should not have callbacks: Handler",
            "notInherited should not have callbacks: Tapped",
        )
    }

    @Test
    fun `does not take an interface from another file for a superclass`() {
        val code = """
        import me.haroldmartin.detektrules.ParentInAnotherFile

        typealias Done = () -> Unit

        open class Contract {
            class Done
        }

        open class Base

        open class Host : ParentInAnotherFile() {
            class BeforeSuperclass : Contract, Base() {
                fun beforeSuperclass(done: Done) = done()
            }

            class WithoutSuperclass : Contract {
                fun withoutSuperclass(done: Done) = done()
            }

            class WithBothConstructors(val id: Int) : Contract {
                constructor() : this(0)

                fun withBothConstructors(done: Done) = done()
            }
        }

        class Inheriting : Contract() {
            fun inherited(done: Done) = done
        }
        """
        val findings = NoCallbacksInFunctions(Config.empty).lint(code)
        findings.map { it.callbackSignature() } shouldBe listOf(
            "beforeSuperclass should not have callbacks: Done",
            "withoutSuperclass should not have callbacks: Done",
            "withBothConstructors should not have callbacks: Done",
        )
    }

    @Test
    fun `stops at circular superclasses and typealiases`() {
        val code = """
        typealias Tapped = () -> Unit
        typealias First = Second
        typealias Second = First

        open class A : B()
        open class B : A()
        class Self : Self()
        class Aliased : First()
        open class Outer : Other.Nested() {
            open class Nested : Missing()
        }
        open class Other : Outer.Nested() {
            open class Nested : Missing() {
                fun nested(tapped: Tapped) = tapped()
            }
        }

        class Host : A() {
            fun host(tapped: Tapped) = tapped()
        }
        """
        val findings = NoCallbacksInFunctions(Config.empty).lint(compileContentForTest(code))
        findings.map { it.callbackSignature() } shouldBe listOf(
            "nested should not have callbacks: Tapped",
            "host should not have callbacks: Tapped",
        )
    }

    @Test
    fun `stops at a class that extends its own nested class behind a protected import`() {
        val code = """
        package com.example

        import com.example.Base.Missing
        import com.example.Base.Row

        typealias Row = () -> Unit

        open class Base {
            protected open class Missing
            protected class Row
        }

        open class Outer : Outer.Nested() {
            open class Nested : Missing()

            fun circular(row: Row) = row()
        }

        fun outsideAnyClass(row: Row) = row()
        """
        val findings = NoCallbacksInFunctions(Config.empty).lint(compileContentForTest(code))
        findings.map { it.callbackSignature() } shouldBe listOf("outsideAnyClass should not have callbacks: Row")
    }

    @Test
    fun `respects companion objects, private middle classes, and imports alongside inheritance`() {
        val code = """
        import kotlin.collections.List as Done

        typealias Tapped = () -> Unit

        open class GrandBase {
            class Tapped(val grand: Int)
        }

        open class Middle : GrandBase() {
            private class Tapped(val mid: Int)
        }

        open class WithCompanion {
            companion object {
                class Tapped(val baseCompanion: Int)
            }
        }

        open class Base {
            class Tapped(val base: Int)
            typealias Done = () -> Unit
        }

        class FromGrandBase : Middle() {
            fun pastPrivateMiddle(tapped: Tapped) = tapped.grand
        }

        class FromSuperCompanion : WithCompanion() {
            fun notInheritedFromSuperCompanion(tapped: Tapped) = tapped()
        }

        class OwnCompanionOverridesInheritedClass : Base() {
            companion object {
                typealias Tapped = () -> Unit
            }

            fun companionAliasWins(tapped: Tapped) = tapped()
        }

        class OwnCompanionOverridesInheritedAlias : Base() {
            companion object {
                class Done(val ownCompanion: Int)
            }

            fun companionClassWins(done: Done) = done.ownCompanion
        }

        interface SuperContract {
            class Tapped
        }

        interface SubContract : SuperContract {
            fun notInheritedFromSuperInterface(tapped: Tapped) = tapped()
        }

        class InheritedBeatsExternalImport : Base() {
            fun inheritedAliasWins(done: Done) = done()
        }
        """
        val findings = NoCallbacksInFunctions(Config.empty).lint(code)
        findings.map { it.callbackSignature() } shouldBe listOf(
            "notInheritedFromSuperCompanion should not have callbacks: Tapped",
            "companionAliasWins should not have callbacks: Tapped",
            "notInheritedFromSuperInterface should not have callbacks: Tapped",
            "inheritedAliasWins should not have callbacks: Done",
        )
    }

    @Test
    fun `handles same-file non-type, private, protected, companion, and qualifier imports`() {
        val code = """
        package com.example

        import com.example.Base.ProtectedClass
        import com.example.NamedTasks.Helpers.NamedCompanionDone
        import com.example.Status.Done
        import com.example.Status.Dual
        import com.example.Tasks.Companion.CompanionDone
        import com.example.Ui as RenamedUi
        import com.example.Ui.PrivateClass
        import com.example.Ui.PrivateDone as OwnerDone
        import com.example.Ui.value as PropHandler
        import com.example.helper as FunHandler
        import kotlin.collections.List as Dual

        typealias Done = () -> Unit
        typealias Dual<T> = (T) -> Unit
        typealias FunHandler = () -> Unit
        typealias PropHandler = () -> Unit
        typealias PrivateClass = () -> Unit
        typealias ProtectedClass = () -> Unit

        fun helper() = Unit

        enum class Status { Done, Dual }

        object Ui {
            const val value = 1
            typealias Clicked = () -> Unit
            private typealias PrivateDone = () -> Unit
            private class PrivateClass(val id: Int)

            private fun privateImportInsideOwner(done: OwnerDone) = done()
        }

        class Tasks {
            companion object {
                typealias CompanionDone = () -> Unit
            }
        }

        class NamedTasks {
            companion object Helpers {
                typealias NamedCompanionDone = () -> Unit
            }
        }

        open class Base {
            protected class ProtectedClass(val id: Int)
        }

        class Sub : Base() {
            protected fun protectedImportInsideSub(item: ProtectedClass) = item.id
        }

        fun enumEntryImport(done: Done) = done()
        fun externalBeatsEnumEntryImport(dual: Dual<String>) = dual.size
        fun topLevelFunImportMayNamePackageClass(handler: FunHandler) = handler()
        fun memberPropImport(handler: PropHandler) = handler()
        fun privateImportOutsideOwner(handler: PrivateClass) = handler()
        fun protectedImportOutsideSub(handler: ProtectedClass) = handler()
        fun importAliasQualifier(clicked: RenamedUi.Clicked) = clicked()
        fun companionImport(done: CompanionDone) = done()
        fun namedCompanionImport(done: NamedCompanionDone) = done()
        val useEnumValues = listOf(Done, Dual)
        """
        val findings = NoCallbacksInFunctions(Config.empty).lint(code)
        findings.map { it.callbackSignature() } shouldBe listOf(
            "privateImportInsideOwner should not have callbacks: OwnerDone",
            "enumEntryImport should not have callbacks: Done",
            "memberPropImport should not have callbacks: PropHandler",
            "privateImportOutsideOwner should not have callbacks: PrivateClass",
            "protectedImportOutsideSub should not have callbacks: ProtectedClass",
            "importAliasQualifier should not have callbacks: RenamedUi.Clicked",
            "companionImport should not have callbacks: CompanionDone",
            "namedCompanionImport should not have callbacks: NamedCompanionDone",
        )
    }

    @Test
    fun `does not take a class from another file of the package for a same-file function`() {
        val code = """
        package me.haroldmartin.detektrules

        import me.haroldmartin.detektrules.ImportedStatus.Done
        import me.haroldmartin.detektrules.ParentInAnotherFile as Parent

        typealias Done = () -> Unit
        typealias Parent = () -> Unit

        enum class ImportedStatus { Done }

        fun ParentInAnotherFile(marker: Unit) = marker

        fun classInAnotherFileOfThePackage(parent: Parent = Parent()) = parent
        fun enumEntryImport(done: Done) = done()
        val useImports = listOf(Done, Parent(Unit))
        """
        val findings = NoCallbacksInFunctions(Config.empty).lint(code)
        findings.map { it.callbackSignature() } shouldBe listOf("enumEntryImport should not have callbacks: Done")
    }

    @Test
    fun `does not take a class from a package for the member of a same-file type`() {
        val code = """
        package me.haroldmartin

        import me.haroldmartin.Settings.value as Value
        import me.haroldmartin.detektrules.ParentInAnotherFile as Parent

        typealias Parent = () -> Unit
        typealias Value = () -> Unit

        interface Marker

        object detektrules : Marker

        object Settings {
            const val value = 1
        }

        fun classInPackageNamedLikeAType(parent: Parent = Parent()) = parent
        fun memberPropertyImport(value: Value) = value()
        val useImports = listOf(Value, detektrules)
        """
        val findings = NoCallbacksInFunctions(Config.empty).lint(code)
        findings.map { it.callbackSignature() } shouldBe listOf("memberPropertyImport should not have callbacks: Value")
    }

    @Test
    fun `does not take a subpackage class for a member of an object with an out-of-sight supertype or private base member`() {
        val code = """
        package me.haroldmartin

        import me.haroldmartin.Limits.MAX as Max
        import me.haroldmartin.ReversedLimits.MAX as ReversedMax
        import me.haroldmartin.Settings.value as Value
        import me.haroldmartin.TransitiveLimits.MAX as TransitiveMax
        import me.haroldmartin.detektrules.ParentInAnotherFile as Parent

        typealias Max = () -> Unit
        typealias Parent = () -> Unit
        typealias ReversedMax = () -> Unit
        typealias TransitiveMax = () -> Unit
        typealias Value = () -> Unit

        open class Bounds {
            val MAX = 1
        }

        open class TransitiveBounds : Comparable<Int>, Bounds() {
            override fun compareTo(other: Int): Int = 0
        }

        open class PrivateBase(private val ParentInAnotherFile: Int = 0) {
            fun keepPrivateUsed() = ParentInAnotherFile
        }

        object Limits : Bounds(), Comparable<Int> {
            override fun compareTo(other: Int): Int = 0
        }

        object ReversedLimits : Comparable<Int>, Bounds() {
            override fun compareTo(other: Int): Int = 0
        }

        object TransitiveLimits : TransitiveBounds()

        object detektrules : PrivateBase(), Comparable<Int> {
            override fun compareTo(other: Int): Int = 0
        }

        object Settings {
            const val value = 1
        }

        fun classInPackageNamedLikeAType(parent: Parent = Parent()) = parent
        fun capitalizedMemberImport(max: Max) = max()
        fun reversedSupertypeOrder(max: ReversedMax) = max()
        fun transitiveMixedSupertypes(max: TransitiveMax) = max()
        fun memberPropertyImport(value: Value) = value()
        val useImports = listOf(Max, ReversedMax, TransitiveMax, Value, detektrules)
        """
        val findings = NoCallbacksInFunctions(Config.empty).lint(code)
        findings.map { it.callbackSignature() } shouldBe listOf(
            "capitalizedMemberImport should not have callbacks: Max",
            "reversedSupertypeOrder should not have callbacks: ReversedMax",
            "transitiveMixedSupertypes should not have callbacks: TransitiveMax",
            "memberPropertyImport should not have callbacks: Value",
        )
    }

    @Test
    fun `does not let an unverified import cycle poison a subpackage-shadowing object's supertypes`() {
        val code = """
        package me.haroldmartin

        import me.haroldmartin.Settings.value as Value
        import me.haroldmartin.detektrules.AvoidGlobalScope as Scope
        import me.haroldmartin.detektrules.ParentInAnotherFile as Defaults

        typealias Scope = () -> Unit
        typealias Value = () -> Unit

        open class Defaults {
            val AvoidGlobalScope = 1
            typealias Contract = () -> Unit
        }

        object detektrules : Defaults() {
            fun inside(contract: Contract): me.haroldmartin.detektrules.ParentInAnotherFile.Contract = contract
        }

        object Settings {
            const val value = 1
        }

        fun shadowedScope(scope: Scope) = scope
        fun shadowedContract(contract: Defaults.Contract) = contract
        fun memberPropertyImport(value: Value) = value()
        val checkSupertype: me.haroldmartin.detektrules.ParentInAnotherFile = detektrules
        val useImports = listOf(Value, checkSupertype)
        """
        val findings = NoCallbacksInFunctions(Config.empty).lint(code)
        findings.map { it.callbackSignature() } shouldBe listOf("memberPropertyImport should not have callbacks: Value")
    }

    @Test
    fun `does not poison shared superclasses behind an unverified subpackage import cycle`() {
        val code = """
        package me.haroldmartin

        import me.haroldmartin.Other.declaredOnMid as MidMember
        import me.haroldmartin.detektrules.AvoidGlobalScope as Scope
        import me.haroldmartin.detektrules.ParentInAnotherFile as Defaults

        typealias MidMember = () -> Unit
        typealias Scope = () -> Unit

        open class Defaults {
            val AvoidGlobalScope = 1
            typealias Contract = () -> Unit
        }

        open class SharedMid : Defaults() {
            val declaredOnMid = 1
        }

        object detektrules : SharedMid() {
            fun inside(contract: Contract): me.haroldmartin.detektrules.ParentInAnotherFile.Contract = contract
        }

        object Other : SharedMid()

        fun shadowedScope(scope: Scope) = scope
        fun shadowedContract(contract: Defaults.Contract) = contract
        fun inheritedFromMid(member: MidMember) = member()
        val checkSupertype: me.haroldmartin.detektrules.ParentInAnotherFile = detektrules
        val useImports = listOf(MidMember, checkSupertype, Other)
        """
        val findings = NoCallbacksInFunctions(Config.empty).lint(code)
        findings.map { it.callbackSignature() } shouldBe listOf(
            "inheritedFromMid should not have callbacks: MidMember",
        )
    }

    @Test
    fun `finds a typealias behind the import of a member that an object inherits`() {
        val code = """
        package com.example

        import com.example.Labelled.label as Label
        import com.example.NamedTasks.Helpers.inherited as NamedCompanionInherited
        import com.example.Settings.inherited as Inherited
        import com.example.Settings.primaryProp as PrimaryProp
        import com.example.Tasks.Companion.inherited as CompanionInherited

        typealias CompanionInherited = () -> Unit
        typealias Inherited = () -> Unit
        typealias Label = () -> Unit
        typealias NamedCompanionInherited = () -> Unit
        typealias PrimaryProp = () -> Unit

        interface RootLabel {
            val label: String get() = ""
        }

        interface HasLabel : RootLabel

        open class Defaults(val primaryProp: Int = 0) {
            val inherited = 1
        }

        object Labelled : HasLabel

        object Settings : Defaults()

        class Tasks {
            companion object : Defaults()
        }

        class NamedTasks {
            companion object Helpers : Defaults()
        }

        fun superclassMemberImport(inherited: Inherited) = inherited()
        fun primaryPropMemberImport(prop: PrimaryProp) = prop()
        fun interfaceMemberImport(label: Label) = label()
        fun companionMemberImport(inherited: CompanionInherited) = inherited()
        fun namedCompanionMemberImport(inherited: NamedCompanionInherited) = inherited()
        val useImports = listOf(Inherited, PrimaryProp, Label, CompanionInherited, NamedCompanionInherited)
        """
        val findings = NoCallbacksInFunctions(Config.empty).lint(code)
        findings.map { it.callbackSignature() } shouldBe listOf(
            "superclassMemberImport should not have callbacks: Inherited",
            "primaryPropMemberImport should not have callbacks: PrimaryProp",
            "interfaceMemberImport should not have callbacks: Label",
            "companionMemberImport should not have callbacks: CompanionInherited",
            "namedCompanionMemberImport should not have callbacks: NamedCompanionInherited",
        )
    }

    @Test
    fun `finds a typealias behind the import of a member from a package-qualified or out-of-sight supertype`() {
        val code = """
        package com.example

        import com.example.Delayed.value as Value
        import com.example.Direct.message as Message
        import com.example.Qualified.inherited as Inherited
        import com.example.QualifiedAlias.inherited as AliasedInherited
        import com.example.Transitive.cause as Cause

        typealias AliasedInherited = () -> Unit
        typealias Cause = () -> Unit
        typealias DefaultsAlias = Defaults
        typealias Inherited = () -> Unit
        typealias Message = () -> Unit
        typealias Value = () -> Unit

        open class Defaults {
            val inherited = 1
        }

        open class Failure : Throwable()

        object Delayed : Lazy<Int> by lazy({ 1 })

        object Direct : Throwable()

        object Qualified : com.example.Defaults()

        object QualifiedAlias : com.example.DefaultsAlias()

        object Transitive : Failure()

        fun superclassInAnotherFile(message: Message) = message()
        fun transitiveSuperclassInAnotherFile(cause: Cause) = cause()
        fun interfaceInAnotherFile(value: Value) = value()
        fun packageQualifiedSuperclass(inherited: Inherited) = inherited()
        fun packageQualifiedAliasedSuperclass(inherited: AliasedInherited) = inherited()
        val useImports = listOf(AliasedInherited, Cause, Inherited, Message, Value)
        """
        val findings = NoCallbacksInFunctions(Config.empty).lint(code)
        findings.map { it.callbackSignature() } shouldBe listOf(
            "superclassInAnotherFile should not have callbacks: Message",
            "transitiveSuperclassInAnotherFile should not have callbacks: Cause",
            "interfaceInAnotherFile should not have callbacks: Value",
            "packageQualifiedSuperclass should not have callbacks: Inherited",
            "packageQualifiedAliasedSuperclass should not have callbacks: AliasedInherited",
        )
    }

    @Test
    fun `finds a typealias behind the import of a member that every object inherits`() {
        val code = """
        package com.example

        import com.example.Plain.equals as Same
        import com.example.Settings.hashCode as Hash
        import com.example.Settings.toString as Render
        import com.example.Tasks.Companion.toString as CompanionRender

        typealias CompanionRender = () -> Unit
        typealias Hash = () -> Unit
        typealias Render = () -> Unit
        typealias Same = () -> Unit

        interface Marker

        object Plain

        object Settings : Marker

        class Tasks {
            companion object
        }

        fun hashImport(hash: Hash) = hash()
        fun renderImport(render: Render) = render()
        fun sameImport(same: Same) = same()
        fun companionRenderImport(render: CompanionRender) = render()
        val useImports = listOf(Hash(), Render(), Same(null), CompanionRender())
        """
        val findings = NoCallbacksInFunctions(Config.empty).lint(code)
        findings.map { it.callbackSignature() } shouldBe listOf(
            "hashImport should not have callbacks: Hash",
            "renderImport should not have callbacks: Render",
            "sameImport should not have callbacks: Same",
            "companionRenderImport should not have callbacks: CompanionRender",
        )
    }

    @Test
    fun `finds a superclass whose name is also the import of a member inherited from it`() {
        val code = """
        package com.example

        import com.example.Chain.rootProp as Root
        import com.example.Chain.rootProp as RootProp
        import com.example.First.firstProp as SecondBase
        import com.example.Limits.MAX as Bounds
        import com.example.Limits.MAX as Max
        import com.example.Second.secondProp as FirstBase
        import com.example.Settings.primaryProp as Defaults
        import com.example.Settings.primaryProp as PrimaryProp
        import com.example.SharedFirst.SHARED_MAX as SharedRoot
        import com.example.SharedSecond.SHARED_MAX as SharedMax
        import com.example.SharedSecond.sharedProp as SharedProp

        typealias Max = () -> Unit
        typealias PrimaryProp = () -> Unit
        typealias RootProp = () -> Unit
        typealias SharedMax = () -> Unit
        typealias SharedProp = () -> Unit

        open class Bounds {
            val MAX = 1
            typealias Done = () -> Unit
        }

        open class Defaults(val primaryProp: Int) {
            typealias Done = () -> Unit
        }

        open class Root(val rootProp: Int) {
            typealias Leaf = () -> Unit
        }

        open class Middle : Root(0)

        open class SharedRoot(val sharedProp: Int) {
            val SHARED_MAX = 1
            typealias SharedDone = () -> Unit
        }

        open class SharedMid : SharedRoot(0)

        open class FirstBase(val firstProp: Int) {
            typealias FirstDone = () -> Unit
        }

        open class SecondBase(val secondProp: Int) {
            typealias SecondDone = () -> Unit
        }

        object Limits : Bounds()

        object Settings : Defaults(0) {
            fun inheritedInsideObject(done: Done) = done()
        }

        object Chain : Middle()

        object SharedFirst : SharedMid()

        object SharedSecond : SharedMid()

        object First : FirstBase(0)

        object Second : SecondBase(0)

        fun memberImport(prop: PrimaryProp) = prop()
        fun capitalizedMemberImport(max: Max) = max()
        fun nestedInSuperclass(done: Defaults.Done) = done()
        fun nestedInCapitalizedSuperclass(done: Bounds.Done) = done()
        fun transitiveMemberImport(prop: RootProp) = prop()
        fun nestedInTransitiveRoot(leaf: Root.Leaf) = leaf()
        fun sharedSuperclassCapitalizedImport(max: SharedMax) = max()
        fun sharedSuperclassMemberImport(prop: SharedProp) = prop()
        fun nestedInSharedSuperclass(done: SharedRoot.SharedDone) = done()
        fun mutualFirst(done: FirstBase.FirstDone) = done()
        fun mutualSecond(done: SecondBase.SecondDone) = done()
        val useImports = listOf(
            Bounds,
            Defaults,
            Max,
            PrimaryProp,
            Root,
            RootProp,
            SharedRoot,
            SharedMax,
            SharedProp,
            FirstBase,
            SecondBase,
        )
        """
        val findings = NoCallbacksInFunctions(Config.empty).lint(code)
        findings.map { it.callbackSignature() } shouldBe listOf(
            "inheritedInsideObject should not have callbacks: Done",
            "memberImport should not have callbacks: PrimaryProp",
            "capitalizedMemberImport should not have callbacks: Max",
            "nestedInSuperclass should not have callbacks: Defaults.Done",
            "nestedInCapitalizedSuperclass should not have callbacks: Bounds.Done",
            "transitiveMemberImport should not have callbacks: RootProp",
            "nestedInTransitiveRoot should not have callbacks: Root.Leaf",
            "sharedSuperclassCapitalizedImport should not have callbacks: SharedMax",
            "sharedSuperclassMemberImport should not have callbacks: SharedProp",
            "nestedInSharedSuperclass should not have callbacks: SharedRoot.SharedDone",
            "mutualFirst should not have callbacks: FirstBase.FirstDone",
            "mutualSecond should not have callbacks: SecondBase.SecondDone",
        )
    }

    @Test
    fun `finds callbacks across overlapping interfaces with mutually imported supertype names`() {
        val code = """
        package com.example

        import com.example.Consumer.callbackMarker as Callback
        import com.example.Consumer.middleMark as Middle
        import com.example.Provider.leafMark as Leaf
        import com.example.Provider.rootMark as Root

        typealias Callback = () -> Unit

        interface Root {
            val rootMark: Int get() = 1
        }

        interface Middle : Root {
            val leafMark: Int get() = 1
            val callbackMarker: Int get() = 1
        }

        interface Leaf : Middle {
            val middleMark: Int get() = 1
        }

        object Provider : Leaf

        object Consumer : Middle, Leaf

        fun overlappingInterfaces(callback: Callback) = callback()
        val useImports = listOf(Callback, Leaf, Middle, Root)
        """
        val findings = NoCallbacksInFunctions(Config.empty).lint(code)
        findings.map { it.callbackSignature() } shouldBe listOf(
            "overlappingInterfaces should not have callbacks: Callback",
        )
    }

    @Test
    fun `verifies assumptions discovered during verification before accepting a speculative supertype`() {
        val code = """
        package com.example

        import com.example.Peer.MiddleMarker as Middle
        import com.example.Provider.MissingTagged as Tagged
        import com.example.Provider.CandidateMarker as Candidate
        import com.example.Target.MissingRoot as Root
        import com.example.Target.Result
        import com.example.Ui.value as Value

        typealias Result = () -> Unit
        typealias Value = () -> Unit

        interface Root

        interface Candidate {
            val Result: Int get() = 1
        }

        interface Middle : Root {
            val CandidateMarker: Int get() = 1
        }

        interface Tagged {
            val MiddleMarker: Int get() = 1
        }

        object Target : Candidate

        object Provider : Middle

        object Peer : Tagged, Root

        object Ui {
            const val value = 1
        }

        fun externalResult(result: Result) = result()
        fun normal(value: Value) = value()
        """
        val findings = NoCallbacksInFunctions(Config.empty).lint(compileContentForTest(code))
        findings.map { it.callbackSignature() } shouldBe listOf("normal should not have callbacks: Value")
    }

    @Test
    fun `does not judge a protected import where a superclass is out of sight`() {
        val code = """
        package com.example

        import com.example.Base.ProtectedMiddle.Deep
        import com.example.Base.Row
        import com.example.Base.Secret
        import com.example.Final.Locked
        import me.haroldmartin.detektrules.ParentInAnotherFile

        typealias Deep = () -> Unit
        typealias Locked = () -> Unit
        typealias Row = () -> Unit
        typealias Secret = () -> Unit

        interface Marker

        open class Other

        open class Base {
            private class Secret
            protected class Row(val id: Int)
            protected open class ProtectedMiddle {
                class Deep(val id: Int)
            }
        }

        class Final {
            protected class Locked
        }

        class PackageQualified : com.example.Base() {
            private fun packageQualifiedSuperclass(row: Row) = row.id
        }

        class PackageQualifiedOtherPackage : me.haroldmartin.detektrules.ParentInAnotherFile() {
            fun externalPackageQualifiedSuperclass(row: Row) = row()
        }

        class PackageQualifiedUnrelated : com.example.Other() {
            fun samePackageQualifiedUnrelatedSuperclass(row: Row) = row()
        }

        open class InAnotherFile : ParentInAnotherFile() {
            fun superclassInAnotherFile(row: Row) = row()
            fun protectedMiddleInAnotherFile(deep: Deep) = deep()
            fun privateInOutOfSightSubclass(secret: Secret) = secret()
            fun protectedInFinalClass(locked: Locked) = locked()

            class Nested {
                fun insideSuperclassInAnotherFile(row: Row) = row()
            }
        }

        class TransitiveLeaf : InAnotherFile() {
            fun transitiveSuperclassInAnotherFile(row: Row) = row()
        }

        class Uncalled : ParentInAnotherFile {
            constructor() : super()

            fun uncalledSuperclassInAnotherFile(row: Row) = row()
        }

        class UncalledInterface : Marker {
            constructor()

            fun uncalledInterface(row: Row) = row()
        }

        class UncalledAfterPrimary(val id: Int) : ParentInAnotherFile.Contract {
            constructor() : this(0)

            fun uncalledAfterPrimaryConstructor(row: Row) = row()
        }

        class Delegating(
            delegate: ParentInAnotherFile.Contract,
        ) : ParentInAnotherFile.Contract by delegate {
            constructor() : this(object : ParentInAnotherFile.Contract {})

            fun delegatedInterface(row: Row) = row()
        }

        enum class Kind : ParentInAnotherFile.Contract {
            A;

            constructor()

            fun enumWithSecondaryConstructor(row: Row) = row()
        }

        class Unrelated : Other(), Marker {
            fun unrelatedSuperclass(row: Row) = row()
        }

        interface Contract : ParentInAnotherFile.Contract {
            fun insideInterface(row: Row) = row()
        }

        fun outsideAnyClass(row: Row) = row()
        fun deepOutsideAnyClass(deep: Deep) = deep()
        """
        val findings = NoCallbacksInFunctions(Config.empty).lint(code)
        findings.map { it.callbackSignature() } shouldBe listOf(
            "samePackageQualifiedUnrelatedSuperclass should not have callbacks: Row",
            "privateInOutOfSightSubclass should not have callbacks: Secret",
            "protectedInFinalClass should not have callbacks: Locked",
            "uncalledInterface should not have callbacks: Row",
            "uncalledAfterPrimaryConstructor should not have callbacks: Row",
            "delegatedInterface should not have callbacks: Row",
            "enumWithSecondaryConstructor should not have callbacks: Row",
            "unrelatedSuperclass should not have callbacks: Row",
            "insideInterface should not have callbacks: Row",
            "outsideAnyClass should not have callbacks: Row",
            "deepOutsideAnyClass should not have callbacks: Deep",
        )
    }

    @Test
    fun `stops at circular object supertype behind a same-file member import`() {
        val code = """
        package com.example

        import com.example.O.Foo
        import com.example.PureCircular.declared as Declared
        import com.example.PureCircular.missing as Missing
        import com.example.SelfAlias.Bar
        import com.example.Ui.value as Value

        typealias Bar = () -> Unit
        typealias Declared = () -> Unit
        typealias Foo = () -> Unit
        typealias Missing = () -> Unit
        typealias Value = () -> Unit

        interface A : B
        interface B : A {
            val declared: Int get() = 1
        }

        object O : A, Foo

        object PureCircular : A

        object SelfAlias : Bar

        object Ui {
            const val value = 1
        }

        fun circularObject(foo: Foo) = foo()
        fun circularDeclaredMember(declared: Declared) = declared()
        fun circularMissingMember(missing: Missing) = missing()
        fun selfAliasObject(bar: Bar) = bar()
        fun normal(value: Value) = value()
        """
        val findings = NoCallbacksInFunctions(Config.empty).lint(compileContentForTest(code))
        findings.map { it.callbackSignature() } shouldBe listOf(
            "circularDeclaredMember should not have callbacks: Declared",
            "normal should not have callbacks: Value",
        )
    }

    @Test
    fun `caches unknown object supertypes across chained member imports without exponential work`() {
        val depth = 25
        val imports = (2..depth).flatMap { index ->
            listOf(
                "import com.example.O$index.X as A$index",
                "import com.example.O$index.Y as B$index",
            )
        }
        val interfaces = (2..depth).flatMap { index ->
            listOf("interface A$index", "interface B$index")
        }
        val objects = (1 until depth).map { index ->
            val next = index + 1
            "object O$index : A$next, B$next, Comparable<Int> { override fun compareTo(other: Int) = 0 }"
        } + "object O$depth : Comparable<Int> { override fun compareTo(other: Int) = 0 }"
        val code = buildString {
            appendLine("package com.example")
            appendLine("import com.example.O1.X as Trigger")
            appendLine("import com.example.Ui.value as Value")
            imports.forEach(::appendLine)
            appendLine("typealias Trigger = () -> Unit")
            appendLine("typealias Value = () -> Unit")
            interfaces.forEach(::appendLine)
            objects.forEach(::appendLine)
            appendLine("object Ui { const val value = 1 }")
            appendLine("fun chained(trigger: Trigger) = trigger()")
            appendLine("fun normal(value: Value) = value()")
        }
        val findings = assertTimeoutPreemptively(Duration.ofSeconds(30)) {
            NoCallbacksInFunctions(Config.empty).lint(compileContentForTest(code))
        }
        findings.map { it.callbackSignature() } shouldBe listOf("normal should not have callbacks: Value")
    }

    @Test
    fun `follows a cycle of member imports without exponential work`() {
        val depth = 25
        val code = buildString {
            appendLine("package com.example")
            (1..depth).forEach { index ->
                appendLine("import com.example.O$index.x as A$index")
                appendLine("import com.example.O$index.y as B$index")
            }
            appendLine("import com.example.O1.x as Trigger")
            appendLine("typealias Trigger = () -> Unit")
            (1..depth).forEach { index ->
                val next = index % depth + 1
                appendLine("interface A$index { val x: Int get() = $index }")
                appendLine("interface B$index { val y: Int get() = $index }")
                appendLine("object O$index : A$next, B$next")
            }
            appendLine("fun chained(trigger: Trigger) = trigger()")
            appendLine("val useImports = listOf(Trigger, ${(1..depth).joinToString { "A$it, B$it" }})")
        }
        val findings = assertTimeoutPreemptively(Duration.ofSeconds(30)) {
            NoCallbacksInFunctions(Config.empty).lint(code)
        }
        findings.map { it.callbackSignature() } shouldBe listOf("chained should not have callbacks: Trigger")
    }

    @Test
    fun `finds a member of a deeply nested object with superclasses around it without exponential work`() {
        val depth = 25
        val path = (0..depth).joinToString(".") { "L$it" }
        val code = buildString {
            appendLine("package com.example")
            appendLine("import com.example.$path.inherited as Value")
            appendLine("typealias Value = () -> Unit")
            appendLine("open class Base { val inherited = 1 }")
            repeat(depth + 1) { appendLine("object L$it : Base() {") }
            appendLine("}".repeat(depth + 1))
            appendLine("fun nested(value: Value) = value()")
            appendLine("val useImport = Value")
        }
        val findings = assertTimeoutPreemptively(Duration.ofSeconds(30)) {
            NoCallbacksInFunctions(Config.empty).lint(code)
        }
        findings.map { it.callbackSignature() } shouldBe listOf("nested should not have callbacks: Value")
    }

    @Test
    fun `finds a superclass behind the import of a member of an object that shares an ancestor with another`() {
        val code = """
        package com.example

        import com.example.Chain.rootProp as Root
        import com.example.Other.rootProp as RootProp
        import com.example.Other.rootProp as Top

        typealias RootProp = () -> Unit
        typealias Row = () -> Unit

        open class Root(val rootProp: Int)

        open class Middle : Root(0)

        open class Top {
            class Row(val id: Int)
        }

        object Chain : Middle()

        object Other : Middle()

        class Sub : Top() {
            fun classInSuperclass(row: Row) = row.id
        }

        fun sharedAncestor(prop: RootProp) = prop()
        fun outsideSubclass(row: Row) = row()
        val useImports = listOf(Root, RootProp, Top)
        """
        val findings = NoCallbacksInFunctions(Config.empty).lint(code)
        findings.map { it.callbackSignature() } shouldBe listOf(
            "sharedAncestor should not have callbacks: RootProp",
            "outsideSubclass should not have callbacks: Row",
        )
    }

    @Test
    fun `finds a superclass behind the import of a member of an object nested in its subclass`() {
        val code = """
        package com.example

        import com.example.Outer.Settings.prop as Base
        import com.example.Outer.Settings.prop as Prop

        typealias Prop = () -> Unit
        typealias Row = () -> Unit

        open class Base {
            class Row(val id: Int)
            open class Nested(val prop: Int)
        }

        class Outer : Base() {
            object Settings : Nested(0)

            fun classInSuperclass(row: Row) = row.id
            fun insideSubclass(prop: Prop) = prop()
        }

        fun outsideSubclass(prop: Prop) = prop()
        val useImports = listOf(Base, Prop)
        """
        val findings = NoCallbacksInFunctions(Config.empty).lint(code)
        findings.map { it.callbackSignature() } shouldBe listOf(
            "insideSubclass should not have callbacks: Prop",
            "outsideSubclass should not have callbacks: Prop",
        )
    }

    @Test
    fun `finds the same typealias from every scope when imports that depend on each other name unseen classes`() {
        val code = """
        package com.example

        import com.example.Container.Settings.value as Value
        import com.example.Other.message as Message
        import com.example.Other.message as UnseenMessage
        import com.example.Shadow.MarkerType as ImportedMarker
        import com.example.Shadow.ParentType as ImportedParent
        import com.example.Unseen.ClassInPackage as Imported

        typealias Message = () -> Unit
        typealias Value = () -> Unit

        open class ImportedMarker : ImportedParent() {
            open class Parent
        }

        open class ImportedParent {
            val MarkerType = 1
        }

        open class Parent {
            val value = 1
        }

        object Shadow : ImportedMarker()

        class Container : ImportedMarker() {
            object Settings : Parent()
        }

        class Host : ImportedParent() {
            fun insideSubclass(value: Value) = value()
        }

        open class Imported

        open class UnseenMessage

        object Other : Imported()

        object Unseen : UnseenMessage()

        class UnseenHost : Imported() {
            fun insideUnseenSubclass(message: Message) = message()
        }

        fun outsideSubclass(value: Value) = value()
        fun outsideUnseenSubclass(message: Message) = message()
        """
        val findings = NoCallbacksInFunctions(Config.empty).lint(compileContentForTest(code))
        findings.map { it.callbackSignature() } shouldBe listOf(
            "insideSubclass should not have callbacks: Value",
            "insideUnseenSubclass should not have callbacks: Message",
            "outsideSubclass should not have callbacks: Value",
            "outsideUnseenSubclass should not have callbacks: Message",
        )
    }

    @Test
    fun `finds a member of a type that a superclass out of sight does not hide`() {
        val code = """
        package com.example

        import com.example.Inner.FROM_SUP as First
        import com.example.Inner.FROM_FIRST as Second
        import com.example.Provider.InSubpackage as Base
        import com.example.Provider.VALUE as Value

        typealias Value = () -> Unit

        interface First {
            val FROM_FIRST: Int get() = 1
        }

        interface Second {
            val VALUE: Int get() = 1
        }

        open class Base {
            open class Sup
        }

        open class Sup {
            val FROM_SUP = 1
        }

        object Outer : Base() {
            open class Middle : Sup()
        }

        object Inner : First, Outer.Middle()

        object Provider : Second

        fun behindHiddenType(value: Value) = value()
        """
        // Not compiled, since the class that Base names is in another file.
        val findings = NoCallbacksInFunctions(Config.empty).lint(compileContentForTest(code))
        findings.map { it.callbackSignature() } shouldBe listOf("behindHiddenType should not have callbacks: Value")
    }

    @Test
    fun `rejects a capitalized import before a lowercase superclass member in a mutual cycle`() {
        val code = """
        package com.example

        import com.example.ObjA.lower as Base
        import com.example.ObjB.InSubpackage as Unrelated
        import com.example.ObjB.VALUE as Value

        typealias Value = () -> Unit
        typealias Row = () -> Unit

        interface Unrelated

        open class Base {
            class Row(val id: Int)
            open class Holder {
                val VALUE = 1
            }
        }

        object ObjA : Unrelated

        object Outer : Base() {
            open class Sub : Holder()
        }

        object ObjB : Outer.Sub()

        class Consumer : Base() {
            fun usesBaseRow(row: Row) = row.id
        }

        fun needsCallback(value: Value) = value()
        """
        // Not compiled, since the interface that Unrelated names is in another file.
        val findings = NoCallbacksInFunctions(Config.empty).lint(compileContentForTest(code))
        findings.map { it.callbackSignature() } shouldBe listOf("needsCallback should not have callbacks: Value")
    }

    @Test
    fun `ignores superclass assumptions of passing checks when breaking a failed import cycle`() {
        val code = """
        package com.example

        import com.example.Inner.FROM_SUP as First
        import com.example.Helper.FROM_FIRST as Second
        import com.example.Provider.InSubpackage as Base
        import com.example.Provider.VALUE as Value

        typealias Value = () -> Unit

        open class First {
            open class Carried {
                val FROM_FIRST = 1
            }
        }

        interface Second {
            val VALUE: Int get() = 1
        }

        open class Base {
            open class Sup
        }

        open class Sup {
            val FROM_SUP = 1
        }

        object Outer : Base() {
            open class Middle : Sup()
        }

        object Inner : Outer.Middle()

        object Carrier : First() {
            open class Sub : Carried()
        }

        object Helper : Carrier.Sub()

        object Provider : Second

        fun behindHiddenType(value: Value) = value()
        """
        // Not compiled, since the class that Base names is in another file.
        val findings = NoCallbacksInFunctions(Config.empty).lint(compileContentForTest(code))
        findings.map { it.callbackSignature() } shouldBe listOf("behindHiddenType should not have callbacks: Value")
    }

    @Test
    fun `rejects a failed assumption that indirectly decides a superclass through a passing check`() {
        val code = """
        package com.example

        import com.example.Inner.FROM_SUP as First
        import com.example.Inner.FROM_FIRST as Second
        import com.example.Bridge.FROM_ROOT as Base
        import com.example.Provider.InSubpackage as Root
        import com.example.Provider.VALUE as Value

        typealias Value = () -> Unit

        interface First {
            val FROM_FIRST: Int get() = 1
        }

        interface Second {
            val VALUE: Int get() = 1
        }

        interface Root {
            val FROM_ROOT: Int get() = 1
        }

        open class Base {
            open class Sup
        }

        open class Sup {
            val FROM_SUP = 1
        }

        object Bridge : Root

        object Outer : Base() {
            open class Middle : Sup()
        }

        object Inner : First, Outer.Middle()

        object Provider : Second

        fun behindBridgedSuperclass(value: Value) = value()
        """
        // Not compiled, since the type that Root names is in another file.
        val findings = NoCallbacksInFunctions(Config.empty).lint(compileContentForTest(code))
        findings.map { it.callbackSignature() } shouldBe listOf("behindBridgedSuperclass should not have callbacks: Value")
    }

    @Test
    fun `does not treat an interface supertype entry on a secondary-constructor class as a superclass assumption`() {
        val code = """
        package com.example

        import com.example.Inner.FROM_SUP as First
        import com.example.Inner.FROM_FIRST as Second
        import com.example.Holder.Provider.InSubpackage as Base
        import com.example.Holder.Provider.VALUE as Value

        typealias Value = () -> Unit

        interface First {
            val FROM_FIRST: Int get() = 1
        }

        interface Second {
            val VALUE: Int get() = 1
        }

        open class Base {
            open class Sup
        }

        open class Sup {
            val FROM_SUP = 1
        }

        object Outer : Base() {
            open class Middle : Sup()
        }

        object Inner : First, Outer.Middle()

        open class Holder : First {
            constructor()
            object Provider : Second
        }

        fun behindDiscardedInterface(value: Value) = value()
        """
        // Not compiled, since the class that Base names is in another file.
        val findings = NoCallbacksInFunctions(Config.empty).lint(compileContentForTest(code))
        findings.map { it.callbackSignature() } shouldBe listOf("behindDiscardedInterface should not have callbacks: Value")
    }

    @Test
    fun `keeps a right import that only a passing check behind the wrong one relies on`() {
        val code = """
        package com.example

        import com.example.Inner.FROM_SUP as First
        import com.example.Provider.InSubpackage as Base
        import com.example.Bridge.FROM_FIRST as Extra
        import com.example.Provider.VALUE as Value

        typealias Value = () -> Unit

        interface First {
            val FROM_FIRST: Int get() = 1
        }

        open class Extra {
            open class Carried {
                val VALUE = 1
            }
        }

        open class Base {
            open class Sup
        }

        open class Sup {
            val FROM_SUP = 1
        }

        object Bridge : First

        object Outer : Base() {
            open class Middle : Sup()
        }

        object Inner : Outer.Middle()

        object Carrier : Extra() {
            open class Sub : Carried()
        }

        object Provider : Carrier.Sub()

        fun behindPassingCheck(value: Value) = value()
        """
        // Not compiled, since the class that Base names is in another file.
        val findings = NoCallbacksInFunctions(Config.empty).lint(compileContentForTest(code))
        findings.map { it.callbackSignature() } shouldBe listOf("behindPassingCheck should not have callbacks: Value")
    }

    @Test
    fun `keeps a right import that a passing check relies on when two superclasses hide its type`() {
        val code = """
        package com.example

        import com.example.Inner.FROM_SUP as First
        import com.example.Provider.InSubpackage as Base
        import com.example.Provider.OtherInSubpackage as OuterBase
        import com.example.Bridge.FROM_FIRST as Extra
        import com.example.Provider.VALUE as Value

        typealias Value = () -> Unit

        interface First {
            val FROM_FIRST: Int get() = 1
        }

        open class Extra {
            open class Carried {
                val VALUE = 1
            }
        }

        open class Base {
            open class Sup
        }

        open class OuterBase {
            open class Sup
        }

        open class Sup {
            val FROM_SUP = 1
        }

        object Bridge : First

        object Outer : OuterBase() {
            object Nested : Base() {
                open class Middle : Sup()
            }
        }

        object Inner : Outer.Nested.Middle()

        object Carrier : Extra() {
            open class Sub : Carried()
        }

        object Provider : Carrier.Sub()

        fun behindTwoHiddenTypes(value: Value) = value()
        """
        // Not compiled, since the classes that Base and OuterBase name are in another file.
        val findings = NoCallbacksInFunctions(Config.empty).lint(compileContentForTest(code))
        findings.map { it.callbackSignature() } shouldBe listOf("behindTwoHiddenTypes should not have callbacks: Value")
    }

    @Test
    fun `rejects a lowercase import whose superclass hides the type behind a capitalized one`() {
        val code = """
        package com.example

        import com.example.Inner.FROM_SUP as First
        import com.example.Provider.inSubpackage as Base
        import com.example.Provider.VALUE as Value

        typealias Value = () -> Unit

        interface First {
            val VALUE: Int get() = 1
        }

        open class Base {
            open class Sup
        }

        open class Sup {
            val FROM_SUP = 1
        }

        object Outer : Base() {
            open class Middle : Sup()
        }

        object Inner : Outer.Middle()

        object Provider : First

        fun behindLowercaseClass(value: Value) = value()
        """
        // Not compiled, since the class that Base names is in another file.
        val findings = NoCallbacksInFunctions(Config.empty).lint(compileContentForTest(code))
        findings.map { it.callbackSignature() } shouldBe listOf("behindLowercaseClass should not have callbacks: Value")
    }

    @Test
    fun `rejects a lowercase import that hides a type even where a supertype out of sight could have it`() {
        val code = """
        package com.example

        import com.example.Inner.FROM_SUP as First
        import com.example.Inner.inSubpackage as Base
        import com.example.Provider.InSubpackage as Extra
        import com.example.Provider.VALUE as Value

        typealias Value = () -> Unit

        open class First {
            val VALUE = 1
        }

        open class Base {
            open class Sup
        }

        interface Extra {
            val FROM_SUP: Int get() = 1
        }

        open class Sup {
            val FROM_SUP = 1
        }

        object Outer : Base() {
            open class Middle : Sup()
        }

        object Inner : Extra, Outer.Middle()

        object Provider : First()

        fun behindGuessedMember(value: Value) = value()
        """
        // Not compiled, since the types that Base and Extra name are in another file.
        val findings = NoCallbacksInFunctions(Config.empty).lint(compileContentForTest(code))
        findings.map { it.callbackSignature() } shouldBe listOf("behindGuessedMember should not have callbacks: Value")
    }

    @Test
    fun `keeps a valid lowercase superclass import when an ancestor import hides a type`() {
        val code = """
        package com.example

        import com.example.Inner.FROM_SUP as First
        import com.example.Failure.message as SubBase
        import com.example.Provider.InSubpackage as GrandBase
        import com.example.Provider.VALUE as Value

        typealias Value = () -> Unit

        object Failure : Throwable()

        interface First

        open class SubBase : GrandBase() {
            val VALUE = 1
        }

        open class GrandBase {
            open class Sup
        }

        open class Sup {
            val FROM_SUP = 1
        }

        object Outer : SubBase() {
            open class Middle : Sup()
        }

        object Inner : Outer.Middle()

        object Provider : SubBase(), First

        fun behindChainedSuperclass(value: Value) = value()
        """
        // Not compiled, since the class that GrandBase names is in another file.
        val findings = NoCallbacksInFunctions(Config.empty).lint(compileContentForTest(code))
        findings.map { it.callbackSignature() } shouldBe listOf("behindChainedSuperclass should not have callbacks: Value")
    }

    @Test
    fun `keeps a failed superclass import that is repaired when the root hiding import is rejected`() {
        val code = """
        package com.example

        import com.example.Inner.FROM_SUP as First
        import com.example.Inner2.FROM_SUP2 as Good
        import com.example.Provider.InSubpackage as Wrong
        import com.example.Provider.VALUE as Value

        typealias Value = () -> Unit

        interface First

        open class Good : Wrong() {
            val VALUE = 1
        }

        open class Wrong {
            open class Sup
            open class Sup2
        }

        open class Sup {
            val FROM_SUP = 1
        }

        open class Sup2 {
            val FROM_SUP2 = 1
        }

        object Outer : Good() {
            open class Middle : Sup()
        }

        object Inner : Outer.Middle()

        object Outer2 : Wrong() {
            open class Middle2 : Sup2()
        }

        object Inner2 : Outer2.Middle2()

        object Provider : Good(), First

        fun behindChainedFailedSuperclass(value: Value) = value()
        """
        // Not compiled, since the class that Wrong names is in another file.
        val findings = NoCallbacksInFunctions(Config.empty).lint(compileContentForTest(code))
        findings.map { it.callbackSignature() } shouldBe listOf("behindChainedFailedSuperclass should not have callbacks: Value")
    }

    @Test
    fun `rejects only the capitalized import when two superclasses mutually hide each other's members`() {
        val code = """
        package com.example

        import com.example.InnerA.fromSupA as BaseB
        import com.example.InnerB.InSubpackageB as BaseA
        import com.example.Provider.VALUE as Value

        typealias Value = () -> Unit

        open class BaseA {
            open class SupA
        }

        open class SupA {
            val fromSupA = 1
        }

        object OuterA : BaseA() {
            open class MiddleA : SupA()
        }

        object InnerA : OuterA.MiddleA()

        open class BaseB {
            open class SupB

            val VALUE = 1
        }

        open class SupB {
            fun InSubpackageB() = Unit
        }

        object OuterB : BaseB() {
            open class MiddleB : SupB()
        }

        object InnerB : OuterB.MiddleB()

        object Provider : BaseB()

        fun behindMutuallyHidingSuperclasses(value: Value) = value()
        """
        // Not compiled, since the class that BaseA names is in another file.
        val findings = NoCallbacksInFunctions(Config.empty).lint(compileContentForTest(code))
        findings.map { it.callbackSignature() } shouldBe listOf("behindMutuallyHidingSuperclasses should not have callbacks: Value")
    }

    @Test
    fun `rejects a wrong capitalized import before a right one that only two wrong superclasses hide together`() {
        val code = """
        package com.example

        import com.example.InnerA.fromSupA as BaseB
        import com.example.InnerB.InSubpackageB as BaseA
        import com.example.InnerC.FROM_SUP_C as First
        import com.example.Provider.OtherInSubpackage as OtherBaseA
        import com.example.Provider.VALUE as Value

        typealias Value = () -> Unit

        interface First

        open class OtherBaseA {
            open class SupA
        }

        open class BaseA {
            open class SupA
            open class SupC
        }

        open class SupA {
            val fromSupA = 1
        }

        object OuterA : OtherBaseA() {
            object Nested : BaseA() {
                open class MiddleA : SupA()
            }
        }

        object InnerA : OuterA.Nested.MiddleA()

        open class BaseB {
            open class SupB

            val VALUE = 1
        }

        open class SupB {
            fun InSubpackageB() = Unit
        }

        object OuterB : BaseB() {
            open class MiddleB : SupB()
        }

        object InnerB : OuterB.MiddleB(), First

        open class SupC {
            val FROM_SUP_C = 1
        }

        object OuterC : BaseA() {
            open class MiddleC : SupC()
        }

        object InnerC : OuterC.MiddleC()

        object Provider : BaseB()

        fun behindTwoWrongSuperclasses(value: Value) = value()
        """
        // Not compiled, since the classes that BaseA and OtherBaseA name are in another file.
        val findings = NoCallbacksInFunctions(Config.empty).lint(compileContentForTest(code))
        findings.map { it.callbackSignature() } shouldBe listOf("behindTwoWrongSuperclasses should not have callbacks: Value")
    }

    @Test
    fun `finds the class in a superclass that two wrong superclasses hide together`() {
        val code = """
        package com.example

        import com.example.InnerA.fromSupA as BaseB
        import com.example.InnerB.InSubpackageB as BaseA
        import com.example.InnerC.FROM_SUP_C as First
        import com.example.Provider.OtherInSubpackage as OtherBaseA

        typealias Row = () -> Unit

        interface First

        open class OtherBaseA {
            open class SupA
        }

        open class BaseA {
            open class SupA
            open class SupC
        }

        open class SupA {
            val fromSupA = 1
        }

        object OuterA : OtherBaseA() {
            object Nested : BaseA() {
                open class MiddleA : SupA()
            }
        }

        object InnerA : OuterA.Nested.MiddleA()

        open class BaseB {
            open class SupB
            class Row(val id: Int)
        }

        open class SupB {
            fun InSubpackageB() = Unit
        }

        object OuterB : BaseB() {
            open class MiddleB : SupB()
        }

        object InnerB : OuterB.MiddleB(), First

        open class SupC {
            val FROM_SUP_C = 1
        }

        object OuterC : BaseA() {
            open class MiddleC : SupC()
        }

        object InnerC : OuterC.MiddleC()

        object Provider : BaseB()

        class Consumer : BaseB() {
            fun classInSuperclass(row: Row) = row.id
        }

        fun outsideSubclass(row: Row) = row()
        """
        // Not compiled, since the classes that BaseA and OtherBaseA name are in another file.
        val findings = NoCallbacksInFunctions(Config.empty).lint(compileContentForTest(code))
        findings.map { it.callbackSignature() } shouldBe listOf("outsideSubclass should not have callbacks: Row")
    }

    @Test
    fun `keeps a passing lowercase import that its superclass confirms over a failed capitalized one`() {
        val code = """
        package com.example

        import com.example.InnerA.fromSupA as BaseB
        import com.example.InnerB.InSubpackageB as BaseA
        import com.example.InnerC.FROM_SUP_C as First
        import com.example.Provider.VALUE as Value

        typealias Value = () -> Unit

        interface First

        open class BaseA {
            open class SupC
        }

        open class SupA

        open class BaseB {
            open class SupA {
                val fromSupA = 1
            }

            open class SupB

            val VALUE = 1
        }

        object OuterA : BaseB() {
            open class MiddleA : SupA()
        }

        object InnerA : OuterA.MiddleA()

        open class SupB {
            fun InSubpackageB() = Unit
        }

        object OuterB : BaseB() {
            open class MiddleB : SupB()
        }

        object InnerB : OuterB.MiddleB(), First

        open class SupC {
            val FROM_SUP_C = 1
        }

        object OuterC : BaseA() {
            open class MiddleC : SupC()
        }

        object InnerC : OuterC.MiddleC()

        object Provider : BaseB(), First

        fun behindConfirmedSuperclass(value: Value) = value()
        """
        // Not compiled, since the class that BaseA names is in another file.
        val findings = NoCallbacksInFunctions(Config.empty).lint(compileContentForTest(code))
        findings.map { it.callbackSignature() } shouldBe listOf("behindConfirmedSuperclass should not have callbacks: Value")
    }

    @Test
    fun `keeps a passing capitalized import that its superclass confirms over a failed one`() {
        val code = """
        package com.example

        import com.example.Inner.FROM_SUP as First
        import com.example.Provider.InSubpackage as Wrong
        import com.example.Provider.VALUE as Value
        import com.example.Settings.VALUE as Base

        typealias Value = () -> Unit

        interface First

        open class Base : Wrong() {
            val VALUE = 1
        }

        open class Wrong {
            open class Sup
        }

        open class Sup {
            val FROM_SUP = 1
        }

        object Settings : Base()

        object Outer : Base() {
            open class Middle : Sup()
        }

        object Inner : Outer.Middle()

        object Provider : Base(), First

        fun behindConfirmedCapitalized(value: Value) = value()
        """
        // Not compiled, since the class that Wrong names is in another file.
        val findings = NoCallbacksInFunctions(Config.empty).lint(compileContentForTest(code))
        findings.map { it.callbackSignature() } shouldBe listOf("behindConfirmedCapitalized should not have callbacks: Value")
    }

    @Test
    fun `rejects a capitalized import that only its own superclass confirms before a failed lowercase one`() {
        val code = """
        package com.example

        import com.example.InnerA.fromSupA as BaseB
        import com.example.InnerC.FROM_SUP_C as First
        import com.example.Provider.VALUE as Value
        import com.example.Settings.InSubpackage as BaseA

        typealias Value = () -> Unit

        interface First

        open class BaseA {
            open class SupA
            open class SupC

            val InSubpackage = 1
        }

        object Settings : BaseA()

        open class SupA {
            val fromSupA = 1
        }

        object OuterA : BaseA() {
            open class MiddleA : SupA()
        }

        object InnerA : OuterA.MiddleA(), First

        open class BaseB : BaseA() {
            val VALUE = 1
        }

        open class SupC {
            val FROM_SUP_C = 1
        }

        object OuterC : BaseB() {
            open class MiddleC : SupC()
        }

        object InnerC : OuterC.MiddleC()

        object Provider : BaseB()

        fun behindFailedLowercase(value: Value) = value()
        """
        // Not compiled, since the class that BaseA names is in another file.
        val findings = NoCallbacksInFunctions(Config.empty).lint(compileContentForTest(code))
        findings.map { it.callbackSignature() } shouldBe listOf("behindFailedLowercase should not have callbacks: Value")
    }

    @Test
    fun `keeps a failed import repaired by a passing candidate when another failed candidate is a root`() {
        val code = """
        package com.example

        import com.example.InnerA.FROM_SUP_A as GoodA
        import com.example.InnerF.FROM_SUP_F as First
        import com.example.Provider.InSubpackageB as WrongB
        import com.example.Provider.VALUE as Value
        import com.example.SettingsP.InSubpackageP as WrongP

        typealias Row = () -> Unit
        typealias Value = () -> Unit

        interface First

        open class WrongB {
            open class SupF
        }

        open class WrongP : WrongB() {
            open class SupA
            val InSubpackageP = 1
        }

        open class GoodA : WrongB() {
            class Row(val id: Int)
            val VALUE = 1
        }

        open class SupA {
            val FROM_SUP_A = 1
        }

        open class SupF {
            val FROM_SUP_F = 1
        }

        object SettingsP : WrongP()

        object OuterA : WrongP() {
            open class MiddleA : SupA()
        }

        object InnerA : OuterA.MiddleA()

        object OuterF : GoodA() {
            open class MiddleF : SupF()
        }

        object InnerF : OuterF.MiddleF()

        object Provider : GoodA(), First

        class Consumer : GoodA() {
            fun classInSuperclass(row: Row) = row.id
        }

        fun behindPassingHiderAndFailedRoot(value: Value) = value()
        """
        // Not compiled, since the classes that WrongB and WrongP name are in another file.
        val findings = NoCallbacksInFunctions(Config.empty).lint(compileContentForTest(code))
        findings.map { it.callbackSignature() } shouldBe listOf("behindPassingHiderAndFailedRoot should not have callbacks: Value")
    }

    @Test
    fun `keeps a failed import repaired by a lowercase candidate when another failed candidate is a root`() {
        val code = """
        package com.example

        import com.example.HolderL.inSubpackageL as WrongL
        import com.example.InnerA.FROM_SUP_A as GoodA
        import com.example.InnerF.FROM_SUP_F as First
        import com.example.Provider.InSubpackageB as WrongB
        import com.example.Provider.VALUE as Value

        typealias Row = () -> Unit
        typealias Value = () -> Unit

        interface First

        open class WrongB {
            open class SupF
        }

        open class WrongL {
            open class SupA
        }

        open class GoodA : WrongB() {
            class Row(val id: Int)
            val VALUE = 1
        }

        open class SupA {
            val FROM_SUP_A = 1
        }

        open class SupF {
            val FROM_SUP_F = 1
        }

        object HolderL : First

        object OuterA : WrongL() {
            open class MiddleA : SupA()
        }

        object InnerA : OuterA.MiddleA()

        object OuterF : GoodA() {
            open class MiddleF : SupF()
        }

        object InnerF : OuterF.MiddleF()

        object Provider : GoodA(), First

        class Consumer : GoodA() {
            fun classInSuperclass(row: Row) = row.id
        }

        fun behindLowercaseHiderAndFailedRoot(value: Value) = value()
        """
        // Not compiled, since the classes that WrongB and WrongL name are in another file.
        val findings = NoCallbacksInFunctions(Config.empty).lint(compileContentForTest(code))
        findings.map { it.callbackSignature() } shouldBe listOf("behindLowercaseHiderAndFailedRoot should not have callbacks: Value")
    }

    @Test
    fun `rejects mutually hiding capitalized superclasses without dropping an unrelated failed import`() {
        val code = """
        package com.example

        import com.example.InnerA.InSubpackageA as BaseB
        import com.example.InnerB.InSubpackageB as BaseA
        import com.example.InnerC.FROM_SUP_C as Good
        import com.example.Provider.TAG as Tag

        typealias Row = () -> Unit

        interface Tag

        open class BaseA {
            open class SupA
            open class SupC
            class Row(val id: Int)
        }

        open class SupA {
            val InSubpackageA = 1
        }

        object OuterA : BaseA() {
            open class MiddleA : SupA()
        }

        object InnerA : OuterA.MiddleA()

        open class BaseB {
            open class SupB
        }

        open class SupB {
            fun InSubpackageB() = Unit
        }

        object OuterB : BaseB() {
            open class MiddleB : SupB()
        }

        object InnerB : OuterB.MiddleB(), Tag

        open class SupC {
            val FROM_SUP_C = 1
        }

        object OuterC : BaseA() {
            open class MiddleC : SupC()
        }

        object InnerC : OuterC.MiddleC()

        open class Good {
            class Row(val id: Int)
            val TAG = 1
        }

        object Provider : Good()

        class ExternalConsumer : BaseA() {
            fun inExternalSubclass(row: Row) = row()
        }

        class GoodConsumer : Good() {
            fun classInSuperclass(row: Row) = row.id
        }
        """
        // Not compiled, since the classes that BaseA and BaseB name are in another file.
        val findings = NoCallbacksInFunctions(Config.empty).lint(compileContentForTest(code))
        findings.map { it.callbackSignature() } shouldBe listOf("inExternalSubclass should not have callbacks: Row")
    }

    @Test
    fun `keeps a passing capitalized import that repairs a failed capitalized one`() {
        val code = """
        package com.example

        import com.example.InnerA.FROM_SUP_A as BaseB
        import com.example.InnerB.InSubpackageB as BaseA
        import com.example.InnerC.FROM_SUP_C as First
        import com.example.Provider.VALUE as Value

        typealias Value = () -> Unit

        interface First

        open class BaseA {
            open class SupC
        }

        open class SupA

        open class BaseB {
            open class SupA {
                val FROM_SUP_A = 1
            }

            open class SupB

            val VALUE = 1
        }

        object OuterA : BaseB() {
            open class MiddleA : SupA()
        }

        object InnerA : OuterA.MiddleA()

        open class SupB {
            fun InSubpackageB() = Unit
        }

        object OuterB : BaseB() {
            open class MiddleB : SupB()
        }

        object InnerB : OuterB.MiddleB(), First

        open class SupC {
            val FROM_SUP_C = 1
        }

        object OuterC : BaseA() {
            open class MiddleC : SupC()
        }

        object InnerC : OuterC.MiddleC()

        object Provider : BaseB(), First

        fun behindConfirmedCapitalizedRepairer(value: Value) = value()
        """
        // Not compiled, since the class that BaseA names is in another file.
        val findings = NoCallbacksInFunctions(Config.empty).lint(compileContentForTest(code))
        findings.map { it.callbackSignature() } shouldBe listOf("behindConfirmedCapitalizedRepairer should not have callbacks: Value")
    }

    @Test
    fun `keeps a right import that hides a type only together with the wrong one`() {
        val code = """
        package com.example

        import com.example.Failure.message as Good
        import com.example.Inner.FROM_SUP as First
        import com.example.Provider.InSubpackage as Base
        import com.example.Provider.VALUE as Value

        typealias Value = () -> Unit
        typealias Base = Good

        interface First

        open class Good {
            val VALUE = 1

            open class Sup
        }

        open class Sup {
            val FROM_SUP = 1
        }

        object Failure : Throwable()

        object Outer : Base() {
            open class Middle : Sup()
        }

        object Inner : Outer.Middle()

        object Provider : Good(), First

        fun behindSharedHiding(value: Value) = value()
        """
        // Not compiled, since the class that Base names is in another file.
        val findings = NoCallbacksInFunctions(Config.empty).lint(compileContentForTest(code))
        findings.map { it.callbackSignature() } shouldBe listOf("behindSharedHiding should not have callbacks: Value")
    }

    @Test
    fun `keeps a lowercase import that relies on no other import when its superclass hides a type`() {
        val code = """
        package com.example

        import com.example.Failure.message as Base
        import com.example.Screen.Loading as Loading

        typealias Handler = () -> Unit
        typealias Loading = () -> Unit

        open class Base {
            open class State
        }

        open class State {
            val Loading = 1
        }

        object Failure : Throwable()

        object Outer : Base() {
            open class Middle : State()
        }

        object Screen : Outer.Middle()

        fun classInAnotherFile(loading: Loading) = loading.start()
        fun callback(handler: Handler) = handler()
        """
        // Not compiled, since the class that Loading names is in another file.
        val findings = NoCallbacksInFunctions(Config.empty).lint(compileContentForTest(code))
        findings.map { it.callbackSignature() } shouldBe listOf("callback should not have callbacks: Handler")
    }

    @Test
    fun `rejects a wrong import that only its own superclass confirms`() {
        val code = """
        package com.example

        import com.example.Inner.FROM_SUP as Root
        import com.example.Inner.InSubpackage as Base
        import com.example.Settings.value as Mid

        typealias Row = () -> Unit

        open class Root {
            open class Sup {
                val InSubpackage = 1
            }
        }

        open class Mid : Root() {
            class Row(val id: Int)
        }

        open class Base : Mid()

        open class Sup {
            val FROM_SUP = 1
        }

        object Outer : Base() {
            open class Middle : Sup()
        }

        object Inner : Outer.Middle()

        object Settings : Base()

        class Consumer : Mid() {
            fun classInSuperclass(row: Row) = row.id
        }

        fun outsideSubclass(row: Row) = row()
        """
        // Not compiled, since the class that Base names is in another file.
        val findings = NoCallbacksInFunctions(Config.empty).lint(compileContentForTest(code))
        findings.map { it.callbackSignature() } shouldBe listOf("outsideSubclass should not have callbacks: Row")
    }

    @Test
    fun `keeps a member import that a self-confirming lowercase import hides where a supertype out of sight could have it`() {
        val code = """
        package com.example

        import com.example.Inner.FROM_SUP as First
        import com.example.Inner.inSubpackage as Base
        import com.example.Provider.InSubpackage as Extra
        import com.example.Provider.VALUE as Value

        typealias Value = () -> Unit

        open class First {
            val VALUE = 1
        }

        open class Base {
            open class Sup {
                val inSubpackage = 1
            }
        }

        interface Extra {
            val FROM_SUP: Int get() = 1
        }

        open class Sup {
            val FROM_SUP = 1
        }

        object Outer : Base() {
            open class Middle : Sup()
        }

        object Inner : Extra, Outer.Middle()

        object Provider : First()

        fun behindSelfConfirmedGuessedMember(value: Value) = value()
        """
        // Not compiled, since the types that Base and Extra name are in another file.
        val findings = NoCallbacksInFunctions(Config.empty).lint(compileContentForTest(code))
        findings.map { it.callbackSignature() } shouldBe listOf(
            "behindSelfConfirmedGuessedMember should not have callbacks: Value",
        )
    }

    @Test
    fun `rejects wrong imports that only confirm each other in a cycle`() {
        val code = """
        package com.example

        import com.example.Inner.FROM_SUP as Root
        import com.example.O1.InSubpackage as Base
        import com.example.O2.AlsoSub as Helper
        import com.example.Settings.value as Mid

        typealias Row = () -> Unit

        open class Root {
            open class Sup
        }

        open class Mid : Root() {
            class Row(val id: Int)
            val AlsoSub = 1
        }

        open class Base : Mid()

        open class Helper {
            val InSubpackage = 1
        }

        open class Sup {
            val FROM_SUP = 1
        }

        object O1 : Helper()

        object O2 : Base()

        object Outer : Base() {
            open class Middle : Sup()
        }

        object Inner : Outer.Middle()

        object Settings : Base()

        class Consumer : Mid() {
            fun classInSuperclass(row: Row) = row.id
        }

        fun outsideSubclass(row: Row) = row()
        """
        // Not compiled, since the classes that Base and Helper name are in another file.
        val findings = NoCallbacksInFunctions(Config.empty).lint(compileContentForTest(code))
        findings.map { it.callbackSignature() } shouldBe listOf("outsideSubclass should not have callbacks: Row")
    }

    @Test
    fun `prefers rejecting a lowercase self-confirming import over one whose object still inherits it`() {
        val code = """
        package com.example

        import com.example.Inner.FROM_SUP as Root
        import com.example.Inner.inSubpackage as Base
        import com.example.Settings.value as Mid

        typealias Row = () -> Unit

        open class Root {
            open class Sup {
                val inSubpackage = 1
            }
        }

        open class Mid : Root() {
            class Row(val id: Int)
        }

        open class Base : Mid()

        open class Sup {
            val FROM_SUP = 1
        }

        object Outer : Base() {
            open class Middle : Sup()
        }

        object Inner : Outer.Middle()

        object Settings : Base()

        class Consumer : Mid() {
            fun classInSuperclass(row: Row) = row.id
        }

        fun outsideSubclass(row: Row) = row()
        """
        // Not compiled, since the class that Base names is in another file.
        val findings = NoCallbacksInFunctions(Config.empty).lint(compileContentForTest(code))
        findings.map { it.callbackSignature() } shouldBe listOf("outsideSubclass should not have callbacks: Row")
    }

    @Test
    fun `keeps a self-confirming lowercase import where a supertype out of sight could have the hidden member`() {
        val code = """
        package com.example

        import com.example.Inner.FROM_SUP as Root
        import com.example.Inner.value as Base
        import com.other.Extra

        typealias Row = () -> Unit

        typealias Item = () -> Unit

        open class Root {
            class Item(val id: Int)
        }

        open class Base : Root() {
            class Row(val id: Int)

            open class Sup {
                val value = 1
            }
        }

        open class Sup {
            val FROM_SUP = 1
        }

        object Outer : Base() {
            open class Middle : Sup()
        }

        object Inner : Extra, Outer.Middle()

        class Consumer : Base() {
            fun classInSuperclass(row: Row) = row.id
        }

        class RootConsumer : Root() {
            fun classInRoot(item: Item) = item.id
        }

        fun outsideSubclass(row: Row) = row()
        """
        // Not compiled, since the interface Extra is in another file.
        val findings = NoCallbacksInFunctions(Config.empty).lint(compileContentForTest(code))
        findings.map { it.callbackSignature() } shouldBe listOf("outsideSubclass should not have callbacks: Row")
    }

    @Test
    fun `keeps a confirmed lowercase import whose object has the member through an enclosing object`() {
        val code = """
        package com.example

        import com.example.Inner.FROM_SUP as Root
        import com.example.O2.value as Base
        import com.other.Extra

        typealias Row = () -> Unit

        open class Root

        open class Base : Root() {
            class Row(val id: Int)

            open class Sup {
                val value = 1
            }
        }

        open class Sup {
            val FROM_SUP = 1
        }

        object O2 : Outer.Middle()

        object Outer : Base() {
            open class Middle : Sup()
        }

        object Inner : Extra, Outer.Middle()

        class Consumer : Base() {
            fun classInSuperclass(row: Row) = row.id
        }

        fun outsideSubclass(row: Row) = row()
        """
        // Not compiled, since the interface Extra is in another file.
        val findings = NoCallbacksInFunctions(Config.empty).lint(compileContentForTest(code))
        findings.map { it.callbackSignature() } shouldBe listOf("outsideSubclass should not have callbacks: Row")
    }

    @Test
    fun `does not take an import that only a later lookup reaches as one that holds`() {
        val code = """
        package com.example

        import com.example.BadObj.InSubpackage as FakeParent
        import com.example.Inner.FROM_SUP as Root
        import com.example.O1.FROM_BASE as Base

        typealias Row = () -> Unit

        open class Root

        open class Base : Root() {
            class Row(val id: Int)
            open class Sup
            val FROM_BASE = 1
        }

        open class FakeParent {
            val FROM_SUP = 1
        }

        open class Sup : FakeParent()

        object BadObj

        object O1 : Base()

        object Outer : Base() {
            open class Middle : Sup()
        }

        object Inner : Outer.Middle()

        class Consumer : Base() {
            fun classInSuperclass(row: Row) = row.id
        }

        fun outsideSubclass(row: Row) = row()
        """
        // Not compiled, since the class that FakeParent names is in another file.
        val findings = NoCallbacksInFunctions(Config.empty).lint(compileContentForTest(code))
        findings.map { it.callbackSignature() } shouldBe listOf("outsideSubclass should not have callbacks: Row")
    }

    @Test
    fun `keeps a lowercase import over a capitalized one that it confirms in a cycle`() {
        val code = """
        package com.example

        import com.example.Inner.FROM_SUP as Root
        import com.example.O1.InSubpackage as Base
        import com.example.Settings.value as Mid

        typealias Row = () -> Unit

        open class Root {
            open class Sup
        }

        open class Mid : Root() {
            class Row(val id: Int)
            val InSubpackage = 1
        }

        open class Base : Mid() {
            val value = 1
        }

        open class Sup {
            val FROM_SUP = 1
        }

        object O1 : Mid()

        object Outer : Base() {
            open class Middle : Sup()
        }

        object Inner : Outer.Middle()

        object Settings : Base()

        class Consumer : Mid() {
            fun classInSuperclass(row: Row) = row.id
        }

        fun outsideSubclass(row: Row) = row()
        """
        // Not compiled, since the class that Base names is in another file.
        val findings = NoCallbacksInFunctions(Config.empty).lint(compileContentForTest(code))
        findings.map { it.callbackSignature() } shouldBe listOf("outsideSubclass should not have callbacks: Row")
    }

    @Test
    fun `rejects a wrong import that only a lowercase one confirms in a cycle`() {
        val code = """
        package com.example

        import com.example.Inner.FROM_SUP as Root
        import com.example.O1.InSubpackage as Base
        import com.example.O2.alsoSub as Helper
        import com.example.Settings.value as Mid

        typealias Row = () -> Unit

        open class Root {
            open class Sup
        }

        open class Mid : Root() {
            class Row(val id: Int)
            val alsoSub = 1
        }

        open class Base : Mid()

        open class Helper {
            val InSubpackage = 1
        }

        open class Sup {
            val FROM_SUP = 1
        }

        object O1 : Helper()

        object O2 : Base()

        object Outer : Base() {
            open class Middle : Sup()
        }

        object Inner : Outer.Middle()

        object Settings : Base()

        class Consumer : Mid() {
            fun classInSuperclass(row: Row) = row.id
        }

        fun outsideSubclass(row: Row) = row()
        """
        // Not compiled, since the classes that Base and Helper name are in another file.
        val findings = NoCallbacksInFunctions(Config.empty).lint(compileContentForTest(code))
        findings.map { it.callbackSignature() } shouldBe listOf("outsideSubclass should not have callbacks: Row")
    }

    @Test
    fun `keeps an import that this file confirms once another import that relies on it is rejected`() {
        val code = """
        package com.example

        import com.example.Inner.FROM_SUP as Root
        import com.example.O1.FROM_HELPER as Base
        import com.example.O2.FROM_PART as Helper
        import com.example.O3.FROM_BASE as Hider

        typealias Row = () -> Unit

        open class Root {
            open class Sup
        }

        open class Base : Root() {
            class Row(val id: Int)
            val FROM_PART = 1
            val FROM_BASE = 1
        }

        open class Helper {
            val FROM_HELPER = 1
        }

        open class Hider {
            open class Part : Base()
        }

        open class Part {
            val FROM_PART = 1
        }

        open class Sup {
            val FROM_SUP = 1
        }

        object O1 : Helper()

        object O2 : Holder.MiddlePart()

        object O3 : Base()

        object Holder : Hider() {
            open class MiddlePart : Part()
        }

        object Outer : Base() {
            open class Middle : Sup()
        }

        object Inner : Outer.Middle()

        class Consumer : Base() {
            fun classInSuperclass(row: Row) = row.id
        }

        fun outsideSubclass(row: Row) = row()
        """
        // Not compiled, since the class that Root names is in another file.
        val findings = NoCallbacksInFunctions(Config.empty).lint(compileContentForTest(code))
        findings.map { it.callbackSignature() } shouldBe listOf("outsideSubclass should not have callbacks: Row")
    }

    @Test
    fun `keeps an import when the member that it hides needs another import that relies on it`() {
        val code = """
        package com.example

        import com.example.Inner.FROM_SUP as Root
        import com.example.O1.ALSO_FROM_SUP as Base
        import com.example.O2.FROM_BASE as Sup

        typealias Row = () -> Unit

        open class Root

        open class Base : Root() {
            class Row(val id: Int)
            open class Sup
            val FROM_BASE = 1
        }

        open class Sup {
            val FROM_SUP = 1
            val ALSO_FROM_SUP = 1
        }

        object O1 : Sup()

        object O2 : Base()

        object Outer : Base() {
            open class Middle : Sup()
        }

        object Inner : Outer.Middle()

        class Consumer : Base() {
            fun classInSuperclass(row: Row) = row.id
        }

        fun outsideSubclass(row: Row) = row()
        """
        // Not compiled, since the class that Root names is in another file.
        val findings = NoCallbacksInFunctions(Config.empty).lint(compileContentForTest(code))
        findings.map { it.callbackSignature() } shouldBe listOf("outsideSubclass should not have callbacks: Row")
    }

    @Test
    fun `rejects a wrong import that hides a member behind a lowercase import from a supertype out of sight`() {
        val code = """
        package com.example

        import com.example.Inner.FROM_SUP as Root
        import com.example.O1.InSubpackage as Base
        import com.example.O2.value as Sup

        typealias Row = () -> Unit

        open class Root : Sup() {
            class Row(val id: Int)
        }

        open class Base {
            val value = 1

            open class Sup {
                val InSubpackage = 1
            }
        }

        open class Sup {
            val FROM_SUP = 1
        }

        object O1 : Outer.Middle()

        object O2 : Base()

        object Outer : Base() {
            open class Middle : Sup()
        }

        object Inner : Outer.Middle()

        class Consumer : Root() {
            fun classInSuperclass(row: Row) = row.id
        }

        fun outsideSubclass(row: Row) = row()
        """
        // Not compiled, since the class that Base names is in another file.
        val findings = NoCallbacksInFunctions(Config.empty).lint(compileContentForTest(code))
        findings.map { it.callbackSignature() } shouldBe listOf("outsideSubclass should not have callbacks: Row")
    }

    @Test
    fun `finds a superclass behind the import of a member from a supertype out of sight`() {
        val code = """
        package com.example

        import com.example.Failure.message as Base

        typealias Row = () -> Unit

        open class Base {
            class Row(val id: Int)
        }

        object Failure : Throwable()

        class Sub : Base() {
            fun classInSuperclass(row: Row) = row.id
        }

        fun outsideSubclass(row: Row) = row()
        val useImport = Base
        """
        val findings = NoCallbacksInFunctions(Config.empty).lint(code)
        findings.map { it.callbackSignature() } shouldBe listOf("outsideSubclass should not have callbacks: Row")
    }

    @Test
    fun `reports callbacks behind a typealias in a script`() {
        val code = """
        import kotlin.collections.List as Imported
        import kotlin.collections.Map as Screen
        import Status.Done
        import Ui.Tapped as Tap

        typealias Done = () -> Unit
        typealias Handler = () -> Unit
        typealias Imported<T> = (T) -> Unit
        typealias Name = String

        enum class Status { Done }

        object Screen {
            typealias Entry<K, V> = (K) -> V
        }

        fun aliased(handler: Handler) = handler()
        fun declaredLater(onTap: Ui.Tapped) = onTap()
        fun importedFromScript(onTap: Tap) = onTap()
        fun importedEnumEntry(done: Done) = done()
        fun hiddenByImport(items: Imported<String>) = items.size
        fun hiddenQualifier(entry: Screen.Entry<String, Int>) = entry.key
        fun notACallback(name: Name) = name
        fun <Handler> typeParameter(handler: Handler) = handler

        fun localShadowing() {
            fun beforeLocal(handler: Handler) = handler()
            class Handler
            fun afterLocal(handler: Handler) = handler
        }

        object Ui {
            typealias Tapped = () -> Unit
        }
        """
        val script = compileContentForTest(code, "dummy.kts")
        val findings = NoCallbacksInFunctions(Config.empty).lint(script)
        findings.map { it.callbackSignature() } shouldBe listOf(
            "aliased should not have callbacks: Handler",
            "declaredLater should not have callbacks: Ui.Tapped",
            "importedFromScript should not have callbacks: Tap",
            "importedEnumEntry should not have callbacks: Done",
            "beforeLocal should not have callbacks: Handler",
        )
    }

    @Test
    fun `reports receiver callbacks when disallowed and callbacks returning receiver lambdas`() {
        val code = """
        typealias Block = String.() -> Unit

        fun returnsReceiver(callback: () -> (String.() -> Unit)) = callback()
        fun nullableReceiver(block: (String.() -> Unit)?) = block?.invoke("")
        fun aliasedReceiver(block: Block) = "".block()
        """
        NoCallbacksInFunctions(Config.empty).lint(code).map { it.callbackSignature() } shouldBe listOf(
            "returnsReceiver should not have callbacks: () -> (String.() -> Unit)",
        )
        NoCallbacksInFunctions(TestConfig("allowReceivers" to false)).lint(code).map { it.callbackSignature() } shouldBe listOf(
            "returnsReceiver should not have callbacks: () -> (String.() -> Unit)",
            "nullableReceiver should not have callbacks: (String.() -> Unit)?",
            "aliasedReceiver should not have callbacks: Block",
        )
    }
}

private fun Finding.callbackSignature(): String {
    val advice = ". Callbacks can obscure when work finishes. " +
        "Use a suspend function for an asynchronous result or a named interface for events."
    message.endsWith(advice) shouldBe true
    return message.removeSuffix(advice)
}
