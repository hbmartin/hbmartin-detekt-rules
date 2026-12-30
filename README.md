# Hbmartin's detekt rules

[![Join the chat at #detekt on KotlinLang](https://img.shields.io/badge/%23detekt-slack-red.svg?logo=slack)](https://kotlinlang.slack.com/archives/C88E12QH4)
[![PR Checks](https://github.com/hbmartin/hbmartin-detekt-rules/actions/workflows/pre-merge.yml/badge.svg)](https://github.com/hbmartin/hbmartin-detekt-rules/actions/workflows/pre-merge.yml)
[![Coverage Status](https://coveralls.io/repos/github/hbmartin/hbmartin-detekt-rules/badge.svg?branch=main)](https://coveralls.io/github/hbmartin/hbmartin-detekt-rules?branch=main)
[![CodeFactor](https://www.codefactor.io/repository/github/hbmartin/hbmartin-detekt-rules/badge)](https://www.codefactor.io/repository/github/hbmartin/hbmartin-detekt-rules)
[![Maintainability Rating](https://sonarcloud.io/api/project_badges/measure?project=hbmartin_hbmartin-detekt-rules&metric=sqale_rating)](https://sonarcloud.io/dashboard?id=hbmartin_hbmartin-detekt-rules)
[![Maven Central Version](https://img.shields.io/maven-central/v/me.haroldmartin/hbmartin-detekt-rules)](https://central.sonatype.com/artifact/me.haroldmartin/hbmartin-detekt-rules)
[![KDoc](https://img.shields.io/badge/KDoc-GitHub%20Pages-blue)](https://hbmartin.github.io/hbmartin-detekt-rules/)


These are my opinions. There are many like them but these are mine. 😄

## Quick Start

The published 1.1.0 ruleset works with detekt 1.23.x. Use the [1.x instructions](https://github.com/hbmartin/hbmartin-detekt-rules/blob/1.1.0/README.md) for that release.

### 2.0 beta

`2.0.0-beta.3` targets detekt `2.0.0-alpha.8` and its `dev.detekt` Gradle plugin. The ruleset is built with JDK 21 and emits Java 17 bytecode.

Add the plugin and ruleset dependency to your `build.gradle.kts`. If you declare dependency repositories in `settings.gradle.kts`, add `mavenCentral()` there.

```kotlin
plugins {
    id("dev.detekt") version "2.0.0-alpha.8"
}

repositories {
    mavenCentral()
}

dependencies {
    detektPlugins("me.haroldmartin:hbmartin-detekt-rules:2.0.0-beta.3")
}
```

The stable `2.0.0` ruleset is planned for the stable detekt 2 release.

Add the [ruleset configuration](#configuration) to your detekt YAML and see [Upgrading from 1.x](#upgrading-from-1x) for migration steps. AvoidEnumValueOf, AvoidFirstOrLastOnList, AvoidMapGetValue, AvoidMutableCollections, AvoidToIntOrThrowingConversions, MutableTypeShouldBePrivate, NoCallableReferenceToJavaClass, NoClickableAfterClearSemantics, NoDeferredResultInPublicApi, NoDuplicateKeysInMapOf, NoImplicitOffsetForLocalDateTime, NoMissingRememberKeys, NoThrowOnlyOverride, NoUncheckedIndexing, and NoUnownedCoroutineScope need type resolution.

## Type Resolution

Some of these rules need the Kotlin Analysis API with your project's compile classpath, which detekt provides when running a `detekt*Main` task such as `detektMain`. The plain `detekt` task runs without it and silently skips those rules. For more details (including instructions for multiplatform) see [Using Type Resolution](https://detekt.dev/docs/gettingstarted/type-resolution/) in the detekt docs.

If you rely on the `check` task to run detekt, you can replace the default detekt check with a typed check using a configuration like:

```kotlin
tasks.named("check").configure {
     this.setDependsOn(
         this.dependsOn.filterNot {
             it is TaskProvider<*> && it.name == "detekt"
         } + tasks.named("detektMain"),
     )
 }
```



## Configuration

Add below to your `detekt.yml` and modify to suit your needs. In addition to the rule-specific options shown, every rule supports detekt's standard options such as `ignoreAnnotated` and `excludes` — e.g. `ignoreAnnotated: ['Test']` on `NoNotNullOperator` allows `!!` in annotated test functions.

```yaml
HbmartinRuleSet:
  AvoidEnumValueOf:
    active: true
  AvoidFirstOrLastOnList:
    active: true
    # accessors to forbid; each must have an *OrNull equivalent
    methods:
      - 'first'
      - 'last'
      - 'single'
      - 'elementAt'
      - 'reduce'
      - 'reduceRight'
      - 'max'
      - 'min'
      - 'maxBy'
      - 'minBy'
      - 'maxWith'
      - 'minWith'
      - 'maxOf'
      - 'minOf'
      - 'maxOfWith'
      - 'minOfWith'
      - 'firstNotNullOf'
      - 'reduceIndexed'
      - 'reduceRightIndexed'
  AvoidGlobalScope:
    active: true
  AvoidMapGetValue:
    active: true
  AvoidMutableCollections:
    active: true
    # set true to allow mutable collections in private declarations and local scopes (function, lambda, accessor, and init bodies)
    allowPrivateAndLocal: false
    # regexes of type names that are not reported, matched against the simple or fully qualified name
    allowedTypes:
      - 'SnapshotStateList'
      - 'SnapshotStateMap'
      - 'SnapshotStateSet'
  AvoidToIntOrThrowingConversions:
    active: true
    # String conversions to forbid; each must have an *OrNull equivalent
    methods:
      - 'toInt'
      - 'toLong'
      - 'toShort'
      - 'toByte'
      - 'toDouble'
      - 'toFloat'
      - 'toUInt'
      - 'toULong'
      - 'toUShort'
      - 'toUByte'
      - 'toBigDecimal'
      - 'toBigInteger'
      - 'toBooleanStrict'
  AvoidVarsExceptWithDelegate:
    active: true
    # set true to allow vars in private declarations and local scopes (function, lambda, accessor, and init bodies)
    allowPrivateAndLocal: false
    allowedDelegates:
      - 'remember\w*'
      - 'mutableState\w*'
      - 'mutable\w*StateOf'
  DontForceCast:
    active: true
  MutableTypeShouldBePrivate:
    active: true
    # regexes of mutable type names allowed to be exposed publicly
    allowedTypes: []
  NoCallableReferenceToJavaClass:
    active: true
  NoCallbacksInFunctions:
    active: true
    ignoreAnnotated: ['Composable']
    allowExtensions: true
    allowReceivers: true
    allowInline: true
  NoClickableAfterClearSemantics:
    active: true
  NoDeferredResultInPublicApi:
    active: true
  NoDuplicateKeysInMapOf:
    active: true
  NoImplicitOffsetForLocalDateTime:
    active: true
  NoLateinitVar:
    active: true
    # annotations that permit a lateinit var, e.g. ['Inject']
    allowedAnnotations: []
  NoMissingRememberKeys:
    active: true
  NoNotNullOperator:
    active: true
  NoRunBlocking:
    active: true
  NoThrowOnlyOverride:
    active: true
  NoUncheckedIndexing:
    active: true
  NoUnownedCoroutineScope:
    active: true
  NoVarsInConstructor:
    active: true
  WhenBranchSingleLineOrBraces:
    active: true
```

## Rules

### AvoidEnumValueOf

Finds an enum entry being looked up by name with `valueOf`, which throws `IllegalArgumentException` when no entry has that name: `Color.valueOf(name)` on Kotlin and Java enums, `enumValueOf<Color>(name)`, `java.lang.Enum.valueOf(type, name)`, and callable references such as `names.map(Color::valueOf)`. The name usually comes from outside the program, so prefer `Color.entries.firstOrNull { it.name == name }` and handle the missing case. Other functions named `valueOf`, such as `BigInteger.valueOf` or an overload that a Java enum declares for a number, are not reported. [See here](src/test/kotlin/me/haroldmartin/detektrules/AvoidEnumValueOfTest.kt) for triggering and non-triggering examples.

### AvoidFirstOrLastOnList

Finds uses of standard library throwing accessors such as `.first()`, `.last()`, or `.single()` on an `Iterable` (e.g. a `List`, a `Set`, or a map's `keys`/`values`), a `Sequence`, an array, a range, or a `CharSequence` such as a `String`. Safe calls, calls with a predicate, calls on implicit receivers (e.g. inside `with(list) { }` or an extension function), and bound or unbound method references (`list::first`, `List<Int>::first`) are all found. These are dangerous calls since they will throw a `NoSuchElementException` if no matching element is present. Prefer the `*OrNull` variants, e.g. `.firstOrNull()` or `.lastOrNull()`, instead. Same-named functions outside the standard library are not reported. The set of forbidden accessors is configurable via the `methods` option. The defaults also cover `maxOf`, `minOf`, `maxOfWith`, `minOfWith`, `maxWith`, `minWith`, `firstNotNullOf`, `reduceIndexed`, and `reduceRightIndexed`, which throw on an empty receiver or when nothing matches. `random` is left out because it would report `(1..6).random()`; add it to `methods` to forbid it as well. [See here](src/test/kotlin/me/haroldmartin/detektrules/AvoidFirstOrLastOnListTest.kt) for triggering and non-triggering examples.

### AvoidGlobalScope

> **Deprecated**, to be removed in 2.0.0. Use detekt's [GlobalCoroutineUsage](https://detekt.dev/docs/rules/coroutines#globalcoroutineusage) instead. See [Overlap with detekt's own rules](#overlap-with-detekts-own-rules).

Finds uses of `GlobalScope`. Coroutines launched in `GlobalScope` are not bound to any lifecycle, so they leak work, are not cancelled on failure, and swallow crashes. Prefer a structured `CoroutineScope`, e.g. `viewModelScope` or `lifecycleScope` on Android. [See here](src/test/kotlin/me/haroldmartin/detektrules/AvoidGlobalScopeTest.kt) for triggering and non-triggering examples.

### AvoidMapGetValue

Finds calls to `Map.getValue(key)`, including calls on implicit receivers and method references such as `map::getValue`. It throws `NoSuchElementException` when the key is missing, prefer `map[key]` and handle the `null` case, or `getOrElse(key) { ... }`. A delegated property read from a map with `by map` is not reported, and neither is a call or a reference such as `counts::getValue` on a map built with `withDefault`, where `getValue` is the only way to read the default.

A call is also not reported when a check that control has to pass first shows that the key is present: `key in map`, `key in map.keys`, or `map.containsKey(key)` as an earlier operand of `&&` or `||`, in an enclosing `if` or `when` branch, or in an earlier statement that leaves the block otherwise, such as `if (key !in map) return`. The check has to name the same map and the same key. The map has to be a parameter, a local `val`, or a final `val` property, read by its bare name, and not a `MutableMap`, which can lose the key after the check (a map from Java counts as read-only unless it is declared as a mutable type). The key has to be a constant, an enum entry, an object, or such a name. [See here](src/test/kotlin/me/haroldmartin/detektrules/AvoidMapGetValueTest.kt) for triggering and non-triggering examples.

### AvoidMutableCollections

Reports definitely mutable collection types, expressions that produce mutable collections, and declarations that alias them. Prefer read-only collections and functional transformations. Run this rule with type resolution, for example with `detektMain`.

* **Scope.** By default the rule checks all scopes. Set `allowPrivateAndLocal: true` to allow private declarations and local work while checking exposed signatures. Both modes allow mutation in the lambda bodies of Kotlin's `buildList`, `buildSet`, `buildMap` and kotlinx.collections.immutable's `mutate`. Java platform types must be mutable at both bounds to qualify. Java classes that are only `Iterable` or `Iterator`, such as `java.nio.file.Path` and `java.util.ServiceLoader`, do not qualify, nor do Java `Iterable.iterator()` calls on sources that do not qualify (unless overridden in Kotlin).
* **Allowed types.** A type is not reported when the simple or fully qualified name of its class, of its typealias, or of a `Mutable*` interface that its class implements matches an `allowedTypes` regex, as in `MutableTypeShouldBePrivate`. The default allows Compose's snapshot collections (`SnapshotStateList`, `SnapshotStateMap` and `SnapshotStateSet`), so `remember { mutableStateListOf<String>() }` passes. A declaration written as `MutableList<String>` is still reported, and so is a mutable type argument inside an allowed type.
* **Java parameters.** A call that builds a collection as the argument of a Java function whose parameter is a mutable type, such as `intent.putStringArrayListExtra(key, ArrayList(names))`, is not reported, since nothing read-only fits there. A Java `List` parameter takes a read-only list, so a mutable argument for one is still reported, and so is a variable that holds the collection first.
* **Signatures.** Both modes check nested type arguments, callback inputs and results, aliases, bounded stars and delegated properties. Written types, initializers, standard `by lazy` expressions and directly returned callbacks take precedence. The declaration name receives one finding listing the remaining positions. With local use allowed, `fun handlers() = listOf({ xs: MutableList<Int> -> xs.size })` reports on `handlers`. Widening the element to `Any` or returning only the size removes that exposure.
* **Repeated uses.** A reported or explicitly accepted binding covers later uses. The rule follows stable reads of local or final `val` declarations in the same file and requires all possible sources to be covered. A view such as `keys` or `subList` shares a source. A copy such as `toMutableList()` creates another. Known forwarding calls include `also`, `let`, `run`, `with`, `use`, `fold` and `withContext`. For an opaque helper, even an inline one, the callback body and the returned collection are checked independently.
* **Suppression.** Suppressing a declaration or its written type accepts the binding. Suppressing only a factory, getter body, callback or cast can move the finding to the first visible use. Suppressing one active rule instance can cause another instance to report an outer use.

The rule does not infer value identity from assignments, overrides, smart casts, generic reads such as `box.value`, iteration or indirect delegates. Each recursive getter can report its own first visible forwarding call. See the [behavioral contract](docs/avoid-mutable-collections.md) and [executable examples](src/test/kotlin/me/haroldmartin/detektrules/AvoidMutableCollectionsContractTest.kt).

**Migration.** Moving `val shared: List<Int> = mutableListOf(1)` to another file can add a finding where code casts `shared` back to a mutable list and calls `also` with the cast suppressed. The declaration exposes only a read-only list to the other file. A declaration typed as `MutableList<Int>` still covers the use across files. Suppressing an inner factory alone can also leave a finding on the name of an exposed container (`"<name> exposes mutable collections at ..."`), and `buildList`/`buildSet`/`buildMap` results that expose nested mutable collections (for example, `val boxes = buildList { add(Box(mutableListOf(2))) }`) now report on the declaration name even though mutation inside the builder lambda remains allowed.

### AvoidToIntOrThrowingConversions

Finds standard library `String` conversions such as `.toInt()` that throw `NumberFormatException` on malformed input, including calls on implicit receivers and method references such as `String::toInt`. Prefer the `*OrNull` variants, e.g. `.toIntOrNull()`, and handle the `null` case. The set of forbidden conversions is configurable via the `methods` option. [See here](src/test/kotlin/me/haroldmartin/detektrules/AvoidToIntOrThrowingConversionsTest.kt) for triggering and non-triggering examples.

### AvoidVarsExceptWithDelegate

Finds uses of mutable `var` fields. These are highly likely to lead to bugs, prefer to use a `Flow` or some reactive type for any mutable state. There is an exception made for `var`s which are implemented with the [delegation pattern](https://kotlinlang.org/docs/delegation.html), which is particularly common when using Compose. Set `allowPrivateAndLocal: true` to also allow private and local `var`s. A `var` with only a private setter is still reported. So is an `override var` in an object literal that is the value of a non-private property or a delegation target. `lateinit var`s are left to [NoLateinitVar](#nolateinitvar). [See here](src/test/kotlin/me/haroldmartin/detektrules/AvoidVarsExceptWithDelegateTest.kt) for triggering and non-triggering examples.

### DontForceCast

Finds uses of `as` to force cast. These are likely to lead to crashes, especially in unforeseen circumstances, prefer to safely cast with `as?` instead. When the target is a type parameter that isn't `reified`, as in `value as T`, the type is erased at runtime and `as?` can't check it either. The finding then suggests a `reified` type parameter or `KClass.safeCast`. [See here](src/test/kotlin/me/haroldmartin/detektrules/DontForceCastTest.kt) for triggering and non-triggering examples.

### MutableTypeShouldBePrivate

Finds publicly exposed mutable types e.g. `MutableStateFlow<>`: public, protected, or internal properties, `val`/`var` constructor parameters, and functions whose declared or inferred type or return type is a `Mutable*` type or a subtype of one (e.g. `ArrayList`, when the JDK is on detekt's classpath). Java classes that are only `Iterable` or `Iterator`, such as `java.nio.file.Path`, are not reported. These are likely to lead to bugs, prefer to expose a non-mutable `Flow` (e.g. with `_mutableStateFlow.asStateFlow()`) or other non-mutable type. Locals, private declarations, and members of private classes are exempt, and so is a function that returns one of its own type parameters, such as `fun <C : MutableCollection<T>> copyTo(destination: C): C`, since its caller chooses that type. A factory that returns a new mutable object, such as `fun newQueue(): MutableList<Job>`, is reported like any other function: list its type in `allowedTypes` or suppress the finding where handing out the mutable type is the point. Overrides are reported when they introduce mutable exposure that an inherited declaration does not already account for. The `allowedTypes` regexes match simple or fully qualified type names, typealiases, and import aliases used in explicit type annotations. [See here](src/test/kotlin/me/haroldmartin/detektrules/MutableTypeShouldBePrivateTest.kt) for triggering and non-triggering examples.

### NoCallableReferenceToJavaClass

Finds `Foo::javaClass` and `foo::javaClass`. These are references to the `javaClass` property rather than classes, so `Foo::javaClass.name` is the string `"javaClass"`. Use `Foo::class.java` for the class, or `foo.javaClass` for an object's class. A reference is not reported where a function or a functional interface is expected, as in `items.map(Any::javaClass)`, and neither is a member that a class declares under the name `javaClass`. The Kotlin 2.5 compiler warns about `::javaClass` itself and says that it becomes an error in language version 2.6, so this rule is for projects that compile with an older Kotlin. [See here](src/test/kotlin/me/haroldmartin/detektrules/NoCallableReferenceToJavaClassTest.kt) for triggering and non-triggering examples.

### NoCallbacksInFunctions
Finds uses of callbacks in functions. This can lead to a mixed concurrency paradigm and are likely to lead to bugs or stalled threads, prefer to use a suspend function instead. Nullable callbacks such as `((Int) -> Unit)?` and typealiases declared in the same file (including nested, inherited, companion-object, and explicitly imported or aliased typealiases) are found too. Package-qualified references and typealiases from other files are not. The rule can't see what a superclass or import from another file declares, so a type inherited from another file won't hide a same-file typealias, and an imported non-type from another file can hide one. Use the `ignoreAnnotated` configuration to allow callbacks in `@Composable` functions. [See here](src/test/kotlin/me/haroldmartin/detektrules/NoCallbacksInFunctionsTest.kt) for triggering and non-triggering examples.

### NoClickableAfterClearSemantics

Finds a Compose `clickable`, `combinedClickable`, `selectable`, `toggleable`, or `triStateToggleable` modifier that comes after `clearAndSetSemantics` in the same modifier chain. `clearAndSetSemantics` replaces the semantics of everything after it in the chain, including the click action and role that these modifiers add, so a screen reader or a switch can no longer activate the element even though a tap still works. Put `clearAndSetSemantics` after the click modifier, or set `onClick` in its block. The rule reads one chain of calls: it does not follow a modifier held in a variable or passed to `then(...)`. [See here](src/test/kotlin/me/haroldmartin/detektrules/NoClickableAfterClearSemanticsTest.kt) for triggering and non-triggering examples.

### NoDeferredResultInPublicApi

Finds public functions and properties whose declared or inferred type is a `Deferred` or holds one, as `List<Deferred<Thing>>` and `() -> Deferred<Thing>` do. Returning a `Deferred` leaks the concurrency implementation to callers and makes crashes hard to trace, prefer a suspend function returning the awaited value. [See here](src/test/kotlin/me/haroldmartin/detektrules/NoDeferredResultInPublicApiTest.kt) for triggering and non-triggering examples.

### NoDuplicateKeysInMapOf

Finds a key that appears more than once in one `mapOf(...)` call. The map keeps only the last value given for a key, so the earlier entries are silently dropped. It checks `mapOf`, `mutableMapOf`, `hashMapOf`, `linkedMapOf`, `sortedMapOf`, and kotlinx.collections.immutable's `persistentMapOf` and `persistentHashMapOf`, with entries written as `key to value`, `key.to(value)`, or `Pair(key, value)`. Two keys are the same when they are constants of the same type and value, the same enum entry or object, or the same parameter, local `val`, or final `val` property read by its bare name. Keys computed some other way, such as by a call, are not compared, and neither are constants of different types such as `1` and `1L`. [See here](src/test/kotlin/me/haroldmartin/detektrules/NoDuplicateKeysInMapOfTest.kt) for triggering and non-triggering examples.

### NoImplicitOffsetForLocalDateTime

Finds code that treats a local date-time as a point in time without saying which offset it has. Where clocks go back, one wall-clock reading names two instants, and where they go forward, some readings never happen, so this code is right all year and wrong around each change. Four shapes are reported:

* **`java.time` zoning.** `localDateTime.atZone(zone)`, `ZonedDateTime.of(..., zone)`, and `ZonedDateTime.ofLocal(local, zone, null)` pick the earlier offset in an overlap and shift the time in a gap. Not reported when the zone is a `ZoneOffset`, when the result goes straight to `withEarlierOffsetAtOverlap()` or `withLaterOffsetAtOverlap()`, or for `ofLocal` with a preferred offset and `ofStrict`.
* **kotlinx-datetime.** `localDateTime.toInstant(timeZone)` does the same. kotlinx-datetime 0.9.0 deprecated that overload itself in favor of `toInstant(timeZone, TransitionHandler)`, so on 0.9.0 and later the compiler already warns about it; the rule also covers older versions, where the fix is to upgrade. The `UtcOffset` and `FixedOffsetTimeZone` overloads are not reported.
* **Elapsed time.** `Duration.between`, a time-based `ChronoUnit` such as `ChronoUnit.MINUTES.between`, and `LocalDateTime.until` with one, on two `java.time.LocalDateTime` values, ignore the clock changes between them. Date-based units such as `ChronoUnit.DAYS` count calendar days and are not reported.
* **Order.** A comparison with `<`, `>`, `<=`, `>=`, `compareTo`, `isBefore`, or `isAfter` whose two sides were both just taken from a point in time, with `ZonedDateTime.toLocalDateTime()` or `toLocalTime()`, `LocalDateTime.ofInstant(...)`, or kotlinx-datetime's `Instant.toLocalDateTime(...)`. The conversion dropped the offsets that decide the order.

[See here](src/test/kotlin/me/haroldmartin/detektrules/NoImplicitOffsetForLocalDateTimeTest.kt) for triggering and non-triggering examples.

### NoLateinitVar

> **Deprecated**, to be removed in 2.0.0. Use detekt's [LateinitUsage](https://detekt.dev/docs/rules/potential-bugs#lateinitusage) instead. See [Overlap with detekt's own rules](#overlap-with-detekts-own-rules).

Finds `lateinit var` properties. Accessing a `lateinit` property before initialization crashes with `UninitializedPropertyAccessException`, and `lateinit` forces mutability. Prefer constructor parameters, a nullable `val`, or lazy initialization. Annotations that legitimately require `lateinit`, e.g. `@Inject`, can be permitted with the `allowedAnnotations` option. [See here](src/test/kotlin/me/haroldmartin/detektrules/NoLateinitVarTest.kt) for triggering and non-triggering examples.

### NoMissingRememberKeys

Finds a Compose `remember(keys) { ... }` whose calculation reads a value that can change between compositions and that none of its keys mentions. `remember` runs the calculation again only when a key changes, so the remembered value goes on using the old input. Add the value as a key, or, for a callback that should not restart the calculation, read it through `rememberUpdatedState`. The values that count are the parameters of the functions and lambdas around the call, and local delegated properties such as `var query by remember { mutableStateOf("") }`. A key mentions a value when the value's name appears anywhere in it, so `remember(user.id) { user.name }` is not reported, and neither is a `remember` without keys. Properties of a class, plain local `val`s, and values read through `this` are not looked at. [See here](src/test/kotlin/me/haroldmartin/detektrules/NoMissingRememberKeysTest.kt) for triggering and non-triggering examples.

### NoNotNullOperator

> **Deprecated**, to be removed in 2.0.0. Use detekt's [UnsafeCallOnNullableType](https://detekt.dev/docs/rules/potential-bugs#unsafecallonnullabletype) and [UnnecessaryNotNullOperator](https://detekt.dev/docs/rules/potential-bugs#unnecessarynotnulloperator) instead. See [Overlap with detekt's own rules](#overlap-with-detekts-own-rules).

Finds uses of `!!` to force unwrap. These are likely to lead to crashes, prefer to safely unwrap with `?.` or `?:` instead. Otherwise the Kotlin docs will make fun of you for being an [NPE lover](https://kotlinlang.org/docs/null-safety.html#the-operator). To allow `!!` in tests, use `ignoreAnnotated: ['Test']` or an `excludes` glob on this rule. [See here](src/test/kotlin/me/haroldmartin/detektrules/NoNotNullOperatorTest.kt) for triggering and non-triggering examples.

### NoRunBlocking

Finds calls to `runBlocking`, which blocks the current thread until its coroutine finishes and can deadlock or freeze the UI when used on a main thread. Prefer exposing suspend functions and launching coroutines from a structured `CoroutineScope`. The rule matches the name, including an import alias of `kotlinx.coroutines.runBlocking`, and needs no type resolution. [See here](src/test/kotlin/me/haroldmartin/detektrules/NoRunBlockingTest.kt) for triggering and non-triggering examples.

### NoThrowOnlyOverride

Finds an `override fun`, or a getter or setter of an `override` property, whose whole body is a `throw`, or a call to a function that returns `Nothing` such as `error("unsupported")`. Code written against the supertype expects the member to work, so the failure moves from compile time to run time. Implement the member, or split the supertype so that classes which cannot support it do not have to declare it. Not reported: a body that does anything else, a safe call such as `handler?.fail()`, a call whose lambda returns from the member, non-throwing `Nothing` calls such as `SharedFlow.collect` or `awaitCancellation()`, a member declared to return `Nothing` or overriding one that is, and `TODO()` or `throw NotImplementedError()`, which detekt's `NotImplementedDeclaration` covers. Test doubles often throw from members that a test does not use; detekt's `excludes` option can skip test sources. [See here](src/test/kotlin/me/haroldmartin/detektrules/NoThrowOnlyOverrideTest.kt) for triggering and non-triggering examples.

### NoUncheckedIndexing

Finds reads from a `List`, an array, or a `CharSequence` (e.g. a `String`) at a constant index, e.g. `args[0]` or `name[0]`. These throw `IndexOutOfBoundsException` when the collection is too short, prefer `.getOrNull(index)` or `.firstOrNull()` and handle the `null` case. Indices computed at runtime, `Map` lookups, custom `get` operators, writes, in-bounds indices into a string literal, a `const val`, or a local `val` or a final property with a default getter initialized with a constant string, and index `0` on the result of `split()` or `lines()` (which never return an empty list) are not reported.

A read is also not reported when a size check that control has to pass first shows that the index exists:

* an earlier operand of `&&` or `||`, as in `xs.size == 2 && xs[1] > 0` or `xs.isEmpty() || xs[0] > 0`;
* an enclosing `if` or `when` branch, as in `if (xs.size > 1) xs[1]` or `when (args.size) { 2 -> args[1] }`;
* an earlier statement that leaves the block otherwise, as in `if (xs.size < 2) return`, `require(xs.size >= 2)`, or `check(xs.isNotEmpty())`.

The check has to compare `size` or `length` with a constant, or call `isEmpty()`, `isNotEmpty()`, `isBlank()`, or a similar function, on the same parameter, local `val`, or final `val` property, read by its bare name. The receiver has to be an array, a `String`, or a read-only `List`: a `var`, a `MutableList`, or a `StringBuilder` can shrink after the check, so reads from those are still reported. A list from Java counts as read-only unless it is declared as a mutable type. `lastIndex`, `indices`, and the `else` entry of a `when` with a subject are not recognized.

`match.groupValues[0]` is never reported. A higher group is not reported when the match comes straight from `find`, `matchEntire`, or `matchAt` on a `Regex` whose constant pattern has that group, as in `val m = Regex("(\\d+)-(\\d+)").find(text) ?: return` followed by `m.groupValues[2]`. A match from `findAll`, a lambda parameter, a pattern built at run time, or a `Regex` built with `RegexOption.LITERAL` or `RegexOption.COMMENTS` (which change what counts as a group) is still reported.

[See here](src/test/kotlin/me/haroldmartin/detektrules/NoUncheckedIndexingTest.kt) for triggering and non-triggering examples.

### NoUnownedCoroutineScope

Finds a coroutine started in a `CoroutineScope(...)` or `MainScope()` that is created on the spot and kept nowhere, as in `CoroutineScope(Dispatchers.IO).launch { ... }`. Nothing holds such a scope, so nothing can cancel the coroutine, just as with `GlobalScope`. Launch from a scope that has an owner, e.g. `viewModelScope`, a scope passed to the constructor, or `coroutineScope { }` in a suspend function, or keep the new scope in a property and cancel it. The rule looks at a scope created as the receiver of `launch` or `async`, or as the scope argument of `launchIn`, `stateIn`, or `shareIn`. A scope that is stored, passed to a constructor, or returned is not reported. [See here](src/test/kotlin/me/haroldmartin/detektrules/NoUnownedCoroutineScopeTest.kt) for triggering and non-triggering examples.

### NoVarsInConstructor

Finds uses of `var` in a constructor. These are likely to lead to bugs, always use `val` instead. [See here](src/test/kotlin/me/haroldmartin/detektrules/NoVarsInConstructorTest.kt) for triggering and non-triggering examples.

### WhenBranchSingleLineOrBraces

A stylistic rule that require that either a when expression be on a single line or use braces. Either case should have a single space after the arrow. [See here](src/test/kotlin/me/haroldmartin/detektrules/WhenBranchSingleLineOrBracesTest.kt) for triggering and non-triggering examples.

## Named arguments

This rule set has no rule for named arguments, because detekt's own rules cover them. Both are off by default and need [type resolution](#type-resolution):

* [UnnamedParameterUse](https://detekt.dev/docs/rules/potential-bugs#unnamedparameteruse) finds a call that passes adjacent unnamed arguments whose types can stand in for each other, such as `resize(480, 640)` for `fun resize(height: Int, width: Int)`. Swapping those arguments still compiles.
* [NamedArguments](https://detekt.dev/docs/rules/complexity#namedarguments) finds a call with more than `allowedArguments` arguments (3 by default) that are not all named.

```yaml
potential-bugs:
  UnnamedParameterUse:
    active: true
complexity:
  NamedArguments:
    active: true
```

## Upgrading from 1.x

To try the beta, first migrate your build to detekt `2.0.0-alpha.8` and the `dev.detekt` Gradle plugin. See the [detekt migration guide](https://detekt.dev/changelog-2.0.0/).

* Use the Maven Central dependency from the [beta instructions](#20-beta).
* Keep the existing rule IDs and option names under `HbmartinRuleSet`. detekt 2 requires YAML booleans such as `active: true` and `allowPrivateAndLocal: false`. Use YAML sequences for list options, for example `methods: ['first', 'last']`.
* Regenerate your baselines to pick up the new finding ID format in detekt 2.
* When upgrading `AvoidMutableCollections`, review new name-level findings on inferred results and delegated properties. A nested callback can be exposed even if it is never invoked. A recursive use can report the first visible forwarding call. Baseline locations can change, and nested findings now appear in source order. Review suppressions before regenerating the baseline. Rule IDs and option defaults are unchanged. See the [compatibility decisions](docs/avoid-mutable-collections-tests.md).
* `NoCallbacksInFunctions` now also reports nullable callbacks, callbacks that take a receiver lambda, and callbacks behind a typealias in the same file. `AvoidVarsExceptWithDelegate` no longer reports `lateinit var`s, so keep `NoLateinitVar` active to find those.

## Contributing

For the `AvoidMutableCollections` refactor, see the [implementation plan](docs/avoid-mutable-collections-plan.md), [behavioral spec](docs/avoid-mutable-collections.md) and [retired test decisions](docs/avoid-mutable-collections-tests.md).

* Jump in and modify this project! Start by cloning it with `git clone git@github.com:hbmartin/hbmartin-detekt-rules.git`, then open it in IntelliJ and run the tests.
* Read the [detekt documentation](https://detekt.dev/docs/introduction/extensions/) to learn more about how to write rules.
* `./gradlew realCodeTest` lints a few open-source libraries and apps and compares the findings with the [recorded ones](src/realCodeTest/resources/findings). If your change is meant to alter them, run it again with `-Pupdate-real-code-findings` and include the diff in your PR.
* Each rule class carries KDoc with `<noncompliant>`/`<compliant>` examples — treat that KDoc as the canonical description when updating this README or the default `config.yml`.
* [PRs](https://github.com/hbmartin/hbmartin-detekt-rules/pulls) and [bug reports / feature requests](https://github.com/hbmartin/hbmartin-detekt-rules/issues) are all welcome!
* Checked with detekt, including the ruleauthors set and, of course, [running these rules on itself](build.gradle.kts) 😏
* Treat other people with helpfulness, gratitude, and consideration! See the [JetBrains CoC](https://confluence.jetbrains.com/display/ALL/JetBrains+Open+Source+and+Community+Code+of+Conduct)

## Authors

* [Harold Martin](https://www.linkedin.com/in/harold-martin-98526971/) - harold.martin at gmail
* Significant inspiration from [kure-potlin by neeffect](https://github.com/neeffect/kure-potlin) and [Doist detekt-rules](https://github.com/Doist/detekt-rules)
