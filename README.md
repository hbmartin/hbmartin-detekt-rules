# Hbmartin's detekt rules

[![Join the chat at #detekt on KotlinLang](https://img.shields.io/badge/%23detekt-slack-red.svg?logo=slack)](https://kotlinlang.slack.com/archives/C88E12QH4)
[![PR Checks](https://github.com/hbmartin/hbmartin-detekt-rules/actions/workflows/pre-merge.yml/badge.svg)](https://github.com/hbmartin/hbmartin-detekt-rules/actions/workflows/pre-merge.yml)
[![Coverage Status](https://coveralls.io/repos/github/hbmartin/hbmartin-detekt-rules/badge.svg?branch=main)](https://coveralls.io/github/hbmartin/hbmartin-detekt-rules?branch=main)
[![CodeFactor](https://www.codefactor.io/repository/github/hbmartin/hbmartin-detekt-rules/badge)](https://www.codefactor.io/repository/github/hbmartin/hbmartin-detekt-rules)
[![Maintainability Rating](https://sonarcloud.io/api/project_badges/measure?project=hbmartin_hbmartin-detekt-rules&metric=sqale_rating)](https://sonarcloud.io/dashboard?id=hbmartin_intellij-build-webhook-notifier)
[![Maven Central Version](https://img.shields.io/maven-central/v/me.haroldmartin/hbmartin-detekt-rules)](https://central.sonatype.com/artifact/me.haroldmartin/hbmartin-detekt-rules)
[![KDoc](https://img.shields.io/badge/KDoc-GitHub%20Pages-blue)](https://hbmartin.github.io/hbmartin-detekt-rules/)


These are my opinions. There are many like them but these are mine. 😄

## Quick Start

The published 1.1.0 ruleset works with detekt 1.23.x. Use the [1.x instructions](https://github.com/hbmartin/hbmartin-detekt-rules/blob/1.1.0/README.md) for that release.

### 2.0 beta

`2.0.0-beta.1` targets detekt `2.0.0-alpha.8` and its `dev.detekt` Gradle plugin. The ruleset is built with JDK 21 and emits Java 17 bytecode.

Add the plugin and ruleset dependency to your `build.gradle.kts`. If you declare dependency repositories in `settings.gradle.kts`, add `mavenCentral()` there.

```kotlin
plugins {
    id("dev.detekt") version "2.0.0-alpha.8"
}

repositories {
    mavenCentral()
}

dependencies {
    detektPlugins("me.haroldmartin:hbmartin-detekt-rules:2.0.0-beta.1")
}
```

The stable `2.0.0` ruleset is planned for the stable detekt 2 release.

Add the [ruleset configuration](#configuration) to your detekt YAML and see [Upgrading from 1.x](#upgrading-from-1x) for migration steps. AvoidFirstOrLastOnList, AvoidMutableCollections, AvoidToIntOrThrowingConversions, MutableTypeShouldBePrivate, NoDeferredResultInPublicApi, and NoUncheckedIndexing need type resolution.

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
  AvoidGlobalScope:
    active: true
  AvoidMutableCollections:
    active: true
    # set true to allow mutable collections in private declarations and local scopes (function, lambda, accessor, and init bodies)
    allowPrivateAndLocal: false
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
    allowedDelegates:
      - 'remember\w*'
      - 'mutableState\w*'
  DontForceCast:
    active: true
  MutableTypeShouldBePrivate:
    active: true
    # regexes of mutable type names allowed to be exposed publicly
    allowedTypes: []
  NoCallbacksInFunctions:
    active: true
    ignoreAnnotated: ['Composable']
    allowExtensions: true
    allowReceivers: true
    allowInline: false
  NoDeferredResultInPublicApi:
    active: true
  NoLateinitVar:
    active: true
    # annotations that permit a lateinit var, e.g. ['Inject']
    allowedAnnotations: []
  NoNotNullOperator:
    active: true
  NoRunBlocking:
    active: true
  NoUncheckedIndexing:
    active: true
  NoVarsInConstructor:
    active: true
  WhenBranchSingleLineOrBraces:
    active: true
```

## Rules

### AvoidFirstOrLastOnList

Finds uses of standard library throwing accessors such as `.first()`, `.last()`, or `.single()` on an `Iterable` (e.g. a `List`, a `Set`, or a map's `keys`/`values`), a `Sequence`, an array, a range, or a `CharSequence` such as a `String`. Safe calls, calls with a predicate, calls on implicit receivers (e.g. inside `with(list) { }` or an extension function), and bound or unbound method references (`list::first`, `List<Int>::first`) are all found. These are dangerous calls since they will throw a `NoSuchElementException` if no matching element is present. Prefer the `*OrNull` variants, e.g. `.firstOrNull()` or `.lastOrNull()`, instead. Same-named functions outside the standard library are not reported. The set of forbidden accessors is configurable via the `methods` option. [See here](src/test/kotlin/me/haroldmartin/detektrules/AvoidFirstOrLastOnListTest.kt) for triggering and non-triggering examples.

### AvoidGlobalScope

Finds uses of `GlobalScope`. Coroutines launched in `GlobalScope` are not bound to any lifecycle, so they leak work, are not cancelled on failure, and swallow crashes. Prefer a structured `CoroutineScope`, e.g. `viewModelScope` or `lifecycleScope` on Android. [See here](src/test/kotlin/me/haroldmartin/detektrules/AvoidGlobalScopeTest.kt) for triggering and non-triggering examples.

### AvoidMutableCollections

Finds declarations of mutable collections e.g. `MutableList<>`. These are highly likely to lead to bugs, prefer to use functional patterns to create new lists modified as needed. Reports mutable declarations individually, including explicit types, expressions that create or return a mutable collection, and untyped declarations that alias one (e.g. `val alias = source`). A later use of a variable whose declaration or written type was reported or suppressed, such as `source.apply { clear() }`, is covered by the declaration. Suppressing only an initializer, getter body, callback, or cast can move the finding to an unsuppressed use if the collection has no other covered source. The rule follows a local or final `val` to its source when it can determine the value read. Assignments and overrides can supply a different collection. For findings that move outside a suppressed expression, the rule matches the IDs of all active `AvoidMutableCollections` instances. With multiple instances active, suppressing one can make another also report the outer call. A value passed through a call that returns it or a view of it (e.g. `also`, `let { it }`, `run { ... }`, `keys`, or `subList()`) is the same collection. A lambda's result counts as the call's result only for standard library and kotlinx.coroutines calls known to return it (e.g. `run`, `with`, `use`, `getOrElse`, `fold`, or `withContext`). With any other call, such as your own inline helper, the collection is reported both inside the lambda and where the call's result is declared. When a `by lazy { ... }` delegate uses Kotlin’s standard `Lazy.getValue`, the rule reports the delegate expression like an initializer. Usages inside the standard library collection builders (`buildList`, `buildSet`, `buildMap`) and kotlinx.collections.immutable's `mutate`, and platform types from Java interop, are not reported. The `allowPrivateAndLocal` option allows mutable collections in private declarations and local scopes (function, lambda, accessor, and `init` bodies), but still reports a non-private function or property whose inferred type exposes a mutable collection, or that returns a lambda or anonymous function with a mutable collection in its signature. Since 2.0 the rule decides from types and the shape of each expression, without flow analysis: it doesn't follow values through smart casts, generic reads such as `box.value`, iteration, or delegates other than `lazy`, so a later use of an already reported collection through one of those is reported again. With `allowPrivateAndLocal`, the rule also checks concrete type arguments of an exposed function's inferred container result. For example, `fun handlers() = listOf({ items: MutableList<Int> -> items.size })` reports once on `handlers` because the list exposes a callback with a mutable input. Returning only the list's size or widening the element to `Any` removes that exposure. The rule can still miss indirectly returned callbacks outside a container, inferred nested property types and non-`lazy` delegates. [See here](src/test/kotlin/me/haroldmartin/detektrules/AvoidMutableCollectionsTest.kt) for triggering and non-triggering examples.

### AvoidToIntOrThrowingConversions

Finds standard library `String` conversions such as `.toInt()` that throw `NumberFormatException` on malformed input, including calls on implicit receivers and method references such as `String::toInt`. Prefer the `*OrNull` variants, e.g. `.toIntOrNull()`, and handle the `null` case. The set of forbidden conversions is configurable via the `methods` option. [See here](src/test/kotlin/me/haroldmartin/detektrules/AvoidToIntOrThrowingConversionsTest.kt) for triggering and non-triggering examples.

### AvoidVarsExceptWithDelegate

Finds uses of mutable `var` fields. These are highly likely to lead to bugs, prefer to use a `Flow` or some reactive type for any mutable state. There is an exception made for `var`s which are implemented with the [delegation pattern](https://kotlinlang.org/docs/delegation.html), which is particularly common when using Compose. [See here](src/test/kotlin/me/haroldmartin/detektrules/AvoidVarsExceptWithDelegateTest.kt) for triggering and non-triggering examples.

### DontForceCast

Finds uses of `as` to force cast. These are likely to lead to crashes, especially in unforeseen circumstances, prefer to safely cast with `as?` instead. [See here](src/test/kotlin/me/haroldmartin/detektrules/DontForceCastTest.kt) for triggering and non-triggering examples.

### MutableTypeShouldBePrivate

Finds publicly exposed mutable types e.g. `MutableStateFlow<>`: public, protected, or internal properties and `val`/`var` constructor parameters whose declared or inferred type is a `Mutable*` type or a subtype of one (e.g. `ArrayList`, when the JDK is on detekt's classpath). These are likely to lead to bugs, prefer to expose a non-mutable `Flow` (e.g. with `_mutableStateFlow.asStateFlow()`) or other non-mutable type. Locals, private declarations, and members of private classes are exempt. Overrides are reported when they introduce mutable exposure that an inherited declaration does not already account for. The `allowedTypes` regexes match simple or fully qualified type names, typealiases, and import aliases used in explicit type annotations. [See here](src/test/kotlin/me/haroldmartin/detektrules/MutableTypeShouldBePrivateTest.kt) for triggering and non-triggering examples.

### NoCallbacksInFunctions
Finds uses of callbacks in functions. This can lead to a mixed concurrency paradigm and are likely to lead to bugs or stalled threads, prefer to use a suspend function instead. Use the `ignoreAnnotated` configuration to allow callbacks in `@Composable` functions. [See here](src/test/kotlin/me/haroldmartin/detektrules/NoCallbacksInFunctionsTest.kt) for triggering and non-triggering examples.

### NoDeferredResultInPublicApi

Finds public functions and properties with an explicitly declared `Deferred` type. Returning a `Deferred` leaks the concurrency implementation to callers and makes crashes hard to trace, prefer a suspend function returning the awaited value. [See here](src/test/kotlin/me/haroldmartin/detektrules/NoDeferredResultInPublicApiTest.kt) for triggering and non-triggering examples.

### NoLateinitVar

Finds `lateinit var` properties. Accessing a `lateinit` property before initialization crashes with `UninitializedPropertyAccessException`, and `lateinit` forces mutability. Prefer constructor parameters, a nullable `val`, or lazy initialization. Annotations that legitimately require `lateinit`, e.g. `@Inject`, can be permitted with the `allowedAnnotations` option. [See here](src/test/kotlin/me/haroldmartin/detektrules/NoLateinitVarTest.kt) for triggering and non-triggering examples.

### NoNotNullOperator

Finds uses of `!!` to force unwrap. These are likely to lead to crashes, prefer to safely unwrap with `?.` or `?:` instead. Otherwise the Kotlin docs will make fun of you for being an [NPE lover](https://kotlinlang.org/docs/null-safety.html#the-operator). To allow `!!` in tests, use `ignoreAnnotated: ['Test']` or an `excludes` glob on this rule. [See here](src/test/kotlin/me/haroldmartin/detektrules/NoNotNullOperatorTest.kt) for triggering and non-triggering examples.

### NoRunBlocking

Finds calls to `runBlocking`, which blocks the current thread until its coroutine finishes and can deadlock or freeze the UI when used on a main thread. Prefer exposing suspend functions and launching coroutines from a structured `CoroutineScope`. [See here](src/test/kotlin/me/haroldmartin/detektrules/NoRunBlockingTest.kt) for triggering and non-triggering examples.

### NoUncheckedIndexing

Finds reads from a `List`, an array, or a `CharSequence` (e.g. a `String`) at a constant index, e.g. `args[0]` or `name[0]`. These throw `IndexOutOfBoundsException` when the collection is too short, prefer `.getOrNull(index)` or `.firstOrNull()` and handle the `null` case. Indices computed at runtime, `Map` lookups, custom `get` operators, writes, in-bounds indices into a string literal, a `const val`, or a local `val` or a final property with a default getter initialized with a constant string, and index `0` on the result of `split()` or `lines()` (which never return an empty list) are not reported. [See here](src/test/kotlin/me/haroldmartin/detektrules/NoUncheckedIndexingTest.kt) for triggering and non-triggering examples.

### NoVarsInConstructor

Finds uses of `var` in a constructor. These are likely to lead to bugs, always use `val` instead. [See here](src/test/kotlin/me/haroldmartin/detektrules/NoVarsInConstructorTest.kt) for triggering and non-triggering examples.

### WhenBranchSingleLineOrBraces

A stylistic rule that require that either a when expression be on a single line or use braces. Either case should have a single space after the arrow. [See here](src/test/kotlin/me/haroldmartin/detektrules/WhenBranchSingleLineOrBracesTest.kt) for triggering and non-triggering examples.

## Upgrading from 1.x

To try the beta, first migrate your build to detekt `2.0.0-alpha.8` and the `dev.detekt` Gradle plugin. See the [detekt migration guide](https://detekt.dev/changelog-2.0.0/).

* Use the Maven Central dependency from the [beta instructions](#20-beta).
* Keep the existing rule IDs and option names under `HbmartinRuleSet`. detekt 2 requires YAML booleans such as `active: true` and `allowPrivateAndLocal: false`. Use YAML sequences for list options, for example `methods: ['first', 'last']`.
* Regenerate your baselines to pick up the new finding ID format in detekt 2.
* Expect changes to `AvoidMutableCollections` findings involving smart casts, generic reads, or iteration. With `allowPrivateAndLocal`, callbacks exposed indirectly through local variables, containers, or registrations can produce fewer findings. See the [current beta behavior](#avoidmutablecollections).

## Contributing

For the `AvoidMutableCollections` refactor, see the [implementation plan](docs/avoid-mutable-collections-plan.md), [behavioral spec](docs/avoid-mutable-collections.md) and [disabled test decisions](docs/avoid-mutable-collections-tests.md).

* Jump in and modify this project! Start by cloning it with `git clone git@github.com:hbmartin/hbmartin-detekt-rules.git`, then open it in IntelliJ and run the tests.
* Read the [detekt documentation](https://detekt.dev/docs/introduction/extensions/) to learn more about how to write rules.
* Each rule class carries KDoc with `<noncompliant>`/`<compliant>` examples — treat that KDoc as the canonical description when updating this README or the default `config.yml`.
* [PRs](https://github.com/hbmartin/hbmartin-detekt-rules/pulls) and [bug reports / feature requests](https://github.com/hbmartin/hbmartin-detekt-rules/issues) are all welcome!
* Checked with detekt, including the ruleauthors set and, of course, [running these rules on itself](build.gradle.kts) 😏
* Treat other people with helpfulness, gratitude, and consideration! See the [JetBrains CoC](https://confluence.jetbrains.com/display/ALL/JetBrains+Open+Source+and+Community+Code+of+Conduct)

## Authors

* [Harold Martin](https://www.linkedin.com/in/harold-martin-98526971/) - harold.martin at gmail
* Significant inspiration from [kure-potlin by neeffect](https://github.com/neeffect/kure-potlin) and [Doist detekt-rules](https://github.com/Doist/detekt-rules)
