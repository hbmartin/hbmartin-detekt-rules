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

detekt {
    buildUponDefaultConfig = true
}
```

The stable `2.0.0` ruleset is planned for the stable detekt 2 release.

Inherit the bundled rules and [configure only your overrides](#configuration). This also inherits detekt's built-in defaults. Upgrading either dependency can enable new checks. The reference below describes this development branch. See [changes since beta.3](#changes-since-beta3) and [upgrading from 1.x](#upgrading-from-1x) before updating an existing configuration.

## Type Resolution

On Kotlin/JVM, run `./gradlew detektMain detektTest` to check production and test sources with their compile classpaths. On Android, include the corresponding variant and test tasks. See [Using Type Resolution](https://detekt.dev/docs/gettingstarted/type-resolution/) for other targets.

The plain `detekt` task skips the following rules because they need the Kotlin Analysis API. AvoidEnumValueOf, AvoidFirstOrLastOnList, AvoidMapGetValue, AvoidMutableCollections, AvoidToIntOrThrowingConversions, MutableTypeShouldBePrivate, NoActivityContextInCallbackFlow, NoCallableReferenceToJavaClass, NoClickableAfterClearSemantics, NoDeferredResultInPublicApi, NoDuplicateKeysInMapOf, NoImplicitOffsetForLocalDateTime, NoMissingRememberKeys, NoThrowOnlyOverride, NoUncheckedIndexing, NoUnobservedMutableStateFlow, and NoUnownedCoroutineScope.

To run both typed checks from `check` on Kotlin/JVM, update its dependencies.

```kotlin
tasks.named("check").configure {
    setDependsOn(
        dependsOn.filterNot { it is TaskProvider<*> && it.name == "detekt" } +
            listOf(tasks.named("detektMain"), tasks.named("detektTest")),
    )
}
```

## Configuration

With `buildUponDefaultConfig = true` the plugin supplies its defaults. For example, to allow private mutable properties while keeping local variable checks, add just this override to the YAML loaded by detekt.

```yaml
HbmartinRuleSet:
  AvoidVarsExceptWithDelegate:
    allowPrivate: true
```

Every rule also supports standard options such as `ignoreAnnotated` and `excludes`. A list you supply replaces the inherited list. If you previously copied the entire configuration, remove entries you want to inherit so old values don't mask updated defaults.

### Explicit rule selection

To opt in rule by rule, set `buildUponDefaultConfig = false` and activate each desired rule in your standalone YAML. For example, the following enables two checks from this plugin.

```yaml
HbmartinRuleSet:
  active: true
  NoCallbacksInFunctions:
    active: true
  NoRunBlocking:
    active: true
```

### Full configuration reference

These are the 27 rules in the [bundled configuration](src/main/resources/config/config.yml). Use this list to look up defaults when writing overrides.

```yaml
HbmartinRuleSet:
  AvoidEnumValueOf:
    active: true
  AvoidFirstOrLastOnList:
    active: true
    # Each accessor needs an *OrNull equivalent.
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
    # Private members and local work can be allowed independently.
    allowPrivate: false
    allowLocal: false
    # Regexes match simple or fully qualified type names.
    allowedTypes:
      - 'SnapshotStateList'
      - 'SnapshotStateMap'
      - 'SnapshotStateSet'
  AvoidToIntOrThrowingConversions:
    active: true
    # Each conversion needs an *OrNull equivalent.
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
    # Private members and local work can be allowed independently.
    allowPrivate: false
    allowLocal: false
    allowedDelegates:
      - 'remember\w*'
      - 'mutableState\w*'
      - 'mutable\w*StateOf'
  DontForceCast:
    active: true
  MutableTypeShouldBePrivate:
    active: true
    # Regexes for mutable type names allowed in public APIs.
    allowedTypes: []
  NoActivityContextInCallbackFlow:
    active: true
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
  NoInactiveRuleSuppression:
    active: true
    # Rule names that an IDE inspection or Android Lint also reads from @Suppress (regexes).
    ignoredNames:
      - 'ClassName'
      - 'FunctionName'
      - 'MayBeConstant'
      - 'MissingSuperCall'
      - 'ObjectLiteralToLambda'
      - 'PackageName'
      - 'PropertyName'
      - 'RedundantExplicitType'
      - 'RedundantSuspendModifier'
      - 'RedundantVisibilityModifier'
      - 'UnusedImport'
      - 'UnusedUnaryOperator'
      - 'UnusedVariable'
      - 'UselessCallOnNotNull'
  NoLateinitVar:
    active: true
    # Annotations that permit a lateinit var, e.g. ['Inject'].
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
  NoUnobservedMutableStateFlow:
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

Finds uses of standard library throwing accessors such as `.first()`, `.last()`, or `.single()` on an `Iterable` (e.g. a `List`, a `Set`, or a map's `keys`/`values`), a `Sequence`, an array, a range, or a `CharSequence` such as a `String`. Safe calls, calls with a predicate, calls on implicit receivers (e.g. inside `with(list) { }` or an extension function), and bound or unbound method references (`list::first`, `List<Int>::first`) are all found. These are dangerous calls since they will throw a `NoSuchElementException` if no matching element is present. Prefer the `*OrNull` variants, e.g. `.firstOrNull()` or `.lastOrNull()`, instead. Same-named functions outside the standard library are not reported. The set of forbidden accessors is configurable via the `methods` option. The defaults also cover `maxOf`, `minOf`, `maxOfWith`, `minOfWith`, `maxWith`, `minWith`, `firstNotNullOf`, `reduceIndexed`, and `reduceRightIndexed`, which throw on an empty receiver or when nothing matches. `random` is left out because it would report `(1..6).random()`; add it to `methods` to forbid it as well.

A call that throws only on an empty receiver (`first()` and `last()` without a predicate, `reduce`, `max`, `min`, and their variants) is not reported when the receiver cannot be empty there:

* a size check that control has to pass first shows an element, as in `if (xs.isNotEmpty()) xs.first()` or an earlier `require(days.isNotEmpty())`. The check follows the rules that [NoUncheckedIndexing](#nouncheckedindexing) describes;
* the receiver is a literal with elements such as `listOf(a, b)` or a non-empty constant string, the result of `split()` or `lines()`, the `entries` of an enum that has some, `ifEmpty { }` with such a default, or a read-only `val` initialized with one of these. A `val` of `ifEmpty { }` on a mutable collection is not trusted, since the result is that collection itself whenever it has elements, unless the collection was made for it, as in `source.toMutableList().ifEmpty { }`, so that nothing else can empty it.

`elementAt(0)` follows the same rules, and `elementAt` with another constant index follows the size checks. `single()`, calls with a predicate, `firstNotNullOf`, calls on implicit receivers, and method references are always reported. [See here](src/test/kotlin/me/haroldmartin/detektrules/AvoidFirstOrLastOnListTest.kt) for triggering and non-triggering examples.

### AvoidGlobalScope

> **Deprecated**, to be removed in 2.0.0. Use detekt's [GlobalCoroutineUsage](https://detekt.dev/docs/rules/coroutines#globalcoroutineusage) instead. See [Overlap with detekt's own rules](#overlap-with-detekts-own-rules).

Finds uses of `GlobalScope`. Coroutines launched in `GlobalScope` are not bound to any lifecycle, so they leak work, are not cancelled on failure, and swallow crashes. Prefer a structured `CoroutineScope`, e.g. `viewModelScope` or `lifecycleScope` on Android. [See here](src/test/kotlin/me/haroldmartin/detektrules/AvoidGlobalScopeTest.kt) for triggering and non-triggering examples.

### AvoidMapGetValue

Finds calls to `Map.getValue(key)`, including calls on implicit receivers and method references such as `map::getValue`. It throws `NoSuchElementException` when the key is missing, prefer `map[key]` and handle the `null` case, or `getOrElse(key) { ... }`. A delegated property read from a map with `by map` is not reported, and neither is a call or a reference such as `counts::getValue` on a map built with `withDefault`, where `getValue` is the only way to read the default.

A call is also not reported when a check that control has to pass first shows that the key is present: `key in map`, `key in map.keys`, or `map.containsKey(key)` as an earlier operand of `&&` or `||`, in an enclosing `if` or `when` branch, or in an earlier statement that leaves the block otherwise, such as `if (key !in map) return`. The check has to name the same map and the same key. The map has to be a parameter, a local `val`, or a final `val` property, read by its bare name, and not a `MutableMap`, which can lose the key after the check (a map from Java counts as read-only unless it is declared as a mutable type). The key has to be a constant, an enum entry, an object, or such a name. [See here](src/test/kotlin/me/haroldmartin/detektrules/AvoidMapGetValueTest.kt) for triggering and non-triggering examples.

### AvoidMutableCollections

Reports definitely mutable collection types, expressions that produce mutable collections, and declarations that alias them. Prefer read-only collections and functional transformations. Run this rule with type resolution, for example with `detektMain`.

* **Scope.** By default the rule checks all scopes. Use `allowPrivate` and `allowLocal` independently to relax the [scope checks](#local-mutable-state). Exposed signatures stay checked. The rule always allows mutation in the lambda bodies of Kotlin's `buildList`, `buildSet`, `buildMap` and kotlinx.collections.immutable's `mutate`. Java platform types must be mutable at both bounds to qualify. Java classes that are only `Iterable` or `Iterator`, such as `java.nio.file.Path` and `java.util.ServiceLoader`, do not qualify, nor do Java `Iterable.iterator()` calls on sources that do not qualify (unless overridden in Kotlin).
* **Allowed types.** A type is not reported when the simple or fully qualified name of its class, of its typealias, or of a `Mutable*` interface that its class implements matches an `allowedTypes` regex. A class that the type extends does not count, and a type parameter is allowed when every mutable bound it has is allowed. So is a value read from a projection such as `Holder<out Buffer>` or `Holder<*>`. `MutableTypeShouldBePrivate` reads its `allowedTypes` the same way, except that it also allows subtypes of any `Mutable*` supertype it flags. The default allows Compose's snapshot collections (`SnapshotStateList`, `SnapshotStateMap` and `SnapshotStateSet`), so `remember { mutableStateListOf<String>() }` passes. A declaration written as `MutableList<String>` is still reported, and so is a mutable type argument inside an allowed type.
* **Java parameters.** A call that builds a collection as the argument of a Java function whose parameter is a mutable type, such as `intent.putStringArrayListExtra(key, ArrayList(names))`, is not reported, since nothing read-only fits there. A Java `List` parameter takes a read-only list, so a mutable argument for one is still reported, and so is a variable that holds the collection first.
* **Signatures.** Both modes check nested type arguments, callback inputs and results, aliases, bounded stars and delegated properties. Written types, initializers, standard `by lazy` expressions and directly returned callbacks take precedence. The declaration name receives one finding listing the remaining positions. With local use allowed, `fun handlers() = listOf({ xs: MutableList<Int> -> xs.size })` reports on `handlers`. Widening the element to `Any` or returning only the size removes that exposure.
* **Repeated uses.** A reported or explicitly accepted binding covers later uses. The rule follows stable reads of local or final `val` declarations in the same file and requires all possible sources to be covered. A view such as `keys` or `subList` shares a source. A copy such as `toMutableList()` creates another. Known forwarding calls include `also`, `let`, `run`, `with`, `use`, `fold` and `withContext`. For an opaque helper, even an inline one, the callback body and the returned collection are checked independently.
* **Suppression.** Suppressing a declaration or its written type accepts the binding. Suppressing only a factory, getter body, callback or cast can move the finding to the first visible use. Suppressing one active rule instance can cause another instance to report an outer use.

The rule does not infer value identity from assignments, overrides, smart casts, generic reads such as `box.value`, iteration or indirect delegates. Each recursive getter can report its own first visible forwarding call. See the [behavioral contract](docs/avoid-mutable-collections.md) and [executable examples](src/test/kotlin/me/haroldmartin/detektrules/AvoidMutableCollectionsContractTest.kt).

**Migration.** Moving `val shared: List<Int> = mutableListOf(1)` to another file can add a finding where code casts `shared` back to a mutable list and calls `also` with the cast suppressed. The declaration exposes only a read-only list to the other file. A declaration typed as `MutableList<Int>` still covers the use across files. Suppressing an inner factory alone can also leave a finding on the name of an exposed container (`"<name> exposes mutable collections at ..."`), and `buildList`/`buildSet`/`buildMap` results that expose nested mutable collections (for example, `val boxes = buildList { add(Box(mutableListOf(2))) }`) now report on the declaration name even though mutation inside the builder lambda remains allowed.

### AvoidToIntOrThrowingConversions

Finds standard library `String` conversions such as `.toInt()` that throw `NumberFormatException` on malformed input, including calls on implicit receivers and method references such as `String::toInt`. Prefer the `*OrNull` variants, e.g. `.toIntOrNull()`, and handle the `null` case. The set of forbidden conversions is configurable via the `methods` option. [See here](src/test/kotlin/me/haroldmartin/detektrules/AvoidToIntOrThrowingConversionsTest.kt) for triggering and non-triggering examples.

### AvoidVarsExceptWithDelegate

Finds `var` properties and local variables. Prefer `val`, an immutable transformation or an approved [delegate](https://kotlinlang.org/docs/delegation.html). Use a flow when something observes changes. The `allowedDelegates` regexes cover `remember { }`, `mutableStateOf` and primitive forms such as `mutableIntStateOf` by default. See [Local mutable state](#local-mutable-state) for the independent `allowPrivate` and `allowLocal` options.

A `var` with only a private setter is still reported. `override var` and `actual var` are not, because this rule runs without type resolution and cannot tell an inherited or `expect` `var` apart from a `val` overridden or actualized as a `var`. `lateinit var`s are left to [NoLateinitVar](#nolateinitvar). [See here](src/test/kotlin/me/haroldmartin/detektrules/AvoidVarsExceptWithDelegateTest.kt) for triggering and non-triggering examples.

### DontForceCast

Finds uses of `as` to force cast. These are likely to lead to crashes, especially in unforeseen circumstances, prefer to safely cast with `as?` instead. When the target is a type parameter that isn't `reified`, as in `value as T`, the type is erased at runtime and `as?` can't check it either. The finding then suggests a `reified` type parameter or `KClass.safeCast`. [See here](src/test/kotlin/me/haroldmartin/detektrules/DontForceCastTest.kt) for triggering and non-triggering examples.

### MutableTypeShouldBePrivate

Finds publicly exposed mutable types e.g. `MutableStateFlow<>`: public, protected, or internal properties, `val`/`var` constructor parameters, and functions whose declared or inferred type or return type is a `Mutable*` type or a subtype of one (e.g. `ArrayList`, when the JDK is on detekt's classpath). Java classes that are only `Iterable` or `Iterator`, such as `java.nio.file.Path`, are not reported. These are likely to lead to bugs, prefer to expose a non-mutable `Flow` (e.g. with `_mutableStateFlow.asStateFlow()`) or other non-mutable type. Locals, private declarations, and members of private classes are exempt, and so is a function that returns one of its own type parameters, such as `fun <C : MutableCollection<T>> copyTo(destination: C): C`, since its caller chooses that type. A factory that returns a new mutable object, such as `fun newQueue(): MutableList<Job>`, is reported like any other function: list its type in `allowedTypes` or suppress the finding where handing out the mutable type is the point. Overrides are reported when they introduce mutable exposure that an inherited declaration does not already account for. An `expect` class counts as mutable when its `actual` class or typealias is, whichever of their files detekt reads first. An `expect` declaration and its `actual` one are reported once. It is the `expect` declaration when its type is mutable in common code, since the `actual` one has to match it. It is the `actual` one, on each platform, when only an `actual` class or typealias makes the type mutable (directly, through a typealias, as a supertype, or as a type-parameter bound), since `expect class Bag` does not show that `actual class Bag` is a `MutableList`. When one detekt run covers the sources of several platforms, a class that is mutable on one of them can count as mutable on all. The `allowedTypes` regexes match simple or fully qualified type names, typealiases, import aliases used in explicit type annotations, `Mutable*` supertypes, and type parameters whose mutable upper bounds are all allowed. [See here](src/test/kotlin/me/haroldmartin/detektrules/MutableTypeShouldBePrivateTest.kt) for triggering and non-triggering examples.

### NoActivityContextInCallbackFlow

A `callbackFlow` can outlive the activity that created it. When registering a broadcast receiver, use the same application context for `registerReceiver` and `unregisterReceiver` in `awaitClose`.

With type resolution, this rule checks for an `Activity` or Compose's `LocalContext.current`, including stable `val` references. A registration is `Context.registerReceiver` or `ContextCompat.registerReceiver(context, ...)`. The rule checks code that can run in the flow, including object initializers, scope functions such as `run { }`, coroutine builders such as `launch`, and callbacks of suspend functions such as `withContext { }`, `withTimeoutOrNull { }` and `collect { }`. A lambda counts as a callback where the function declares a function type for it, so the value that `channel.send { }` passes on does not. If a suspend helper visibly defers a callback into a returned cold Flow, the rule follows that result to see whether it can be collected.

The rule follows Flow operators and local `val` references to collection. It skips a discarded cold Flow, including one shared with `Lazily` or `WhileSubscribed()` when the shared result is dropped. It also skips an inner Flow that is emitted as a value and discarded, as in `flowOf(inner).collect()`. Operations such as `flattenConcat` and `emitAll` can collect the inner Flow. Passing a Flow to an unfamiliar function still counts as possible collection.

The rule follows explicit and implicit receivers through Kotlin's `with`, `run`, `apply`, `let` and `also`. Calls with a `null` receiver only read a sticky broadcast. Deferred members and stored lambdas are outside the check. The rule also checks callers of a private `Context` extension in the same file that registers the receiver. For example, `LocalContext.current.clockChanges()` is reported while `LocalContext.current.applicationContext.clockChanges()` is allowed. Unknown contexts are left alone.

### NoCallableReferenceToJavaClass

Finds `Foo::javaClass` and `foo::javaClass`. These are references to the `javaClass` property rather than classes, so `Foo::javaClass.name` is the string `"javaClass"`. Use `Foo::class.java` for the class, or `foo.javaClass` for an object's class. A reference is not reported where a function or a functional interface is expected, as in `items.map(Any::javaClass)`, and neither is a member that a class declares under the name `javaClass`. The Kotlin 2.5 compiler warns about `::javaClass` itself and says that it becomes an error in language version 2.6, so this rule is for projects that compile with an older Kotlin. [See here](src/test/kotlin/me/haroldmartin/detektrules/NoCallableReferenceToJavaClassTest.kt) for triggering and non-triggering examples.

### NoCallbacksInFunctions

Reports callback parameters, including helpers that only forward them. Consider a named interface for events or a suspend function for an asynchronous result.

`@Composable` functions are exempt by default, even with just `active: true`. An explicit `ignoreAnnotated` list replaces this default. Use `ignoreAnnotated: []` to check composables too, or include `'Composable'` alongside other annotations you want to exempt.

The rule skips suspend functions, suspend function parameters, overrides and `actual` functions. It checks the corresponding `expect` declarations. Receiver lambdas, extension functions and inline functions are allowed by default. Set `allowReceivers`, `allowExtensions` or `allowInline` to `false` to report them.

Nullable callbacks such as `((Int) -> Unit)?` and typealiases declared in the same file (including nested, inherited, companion-object, and explicitly imported or aliased typealiases) are found too. Package-qualified references and typealiases from other files are not, so that the rule works without type resolution. The rule can't see what a superclass or import from another file declares, so a type inherited from another file won't hide a same-file typealias, and an imported non-type from another file can hide one. For the same reason it reads only function parameters: a `fun interface` or a Java interface such as `Runnable`, a constructor parameter, and a property are not reported. [See here](src/test/kotlin/me/haroldmartin/detektrules/NoCallbacksInFunctionsTest.kt) for triggering and non-triggering examples.

### NoClickableAfterClearSemantics

Finds a Compose `clickable`, `combinedClickable`, `selectable`, `toggleable`, or `triStateToggleable` modifier that comes after `clearAndSetSemantics` in the same modifier chain. `clearAndSetSemantics` replaces the semantics of everything after it in the chain, including the click action and role that these modifiers add, so a screen reader or a switch can no longer activate the element even though a tap still works. Put `clearAndSetSemantics` after the click modifier, or set `onClick` in its block, which the rule accepts when the call is a statement of the block itself, is made on the block's own receiver, and has an action that cannot be null. Under a condition the call counts only when every branch makes it and one of them always runs: an `if` with an `else`, or a `when` that has an `else` or whose branches cover every value of a `Boolean`, an enum, or a sealed type (including one from Java, since Kotlin 2.0 throws on an unhandled `null` rather than skipping every branch). An `onClick` whose action can be null sets no action, and it takes none away: since Compose 1.5 an `onClick` keeps the action of an earlier one when its own is null, so `onClick { open() }; onClick(label = "Open", action = null)` leaves an action set. The block must also not be able to return with no action set, as after `if (!enabled) return@clearAndSetSemantics`. A return that follows an `onClick` of its own, as in `if (expanded) { onClick { collapse() }; return@clearAndSetSemantics }`, leaves an action set, and so does one that hands the call back, as in `return@clearAndSetSemantics onClick { collapse() }`. The rule reads one chain of calls: it does not follow a modifier held in a variable or passed to `then(...)`. An `onClick` inside `run { }`, `apply { }`, or a loop may not run, so it is not taken to set the action. One inside `try` counts when every `catch` block sets an action too, and one in a `finally` block always does. [See here](src/test/kotlin/me/haroldmartin/detektrules/NoClickableAfterClearSemanticsTest.kt) for triggering and non-triggering examples.

### NoDeferredResultInPublicApi

Finds public functions, properties, and primary constructor `val`/`var` properties whose declared or inferred type is `Deferred` or holds one, as `List<Deferred<Thing>>` and `() -> Deferred<Thing>` do. Returning a `Deferred` leaks the concurrency implementation to callers and makes crashes hard to trace, prefer a suspend function returning the awaited value. Members of non-public or local classes are not reported, and an override is reported only when it introduces a `Deferred` exposure not already present on an overridden public declaration. An `expect` class counts as a `Deferred` when its `actual` typealias stands for one, whichever of their files detekt reads first. An `expect` declaration and its `actual` one are reported once: the `expect` declaration when it is public and its type mentions `Deferred` in common code, and otherwise the `actual` one, on each platform. When one detekt run covers the sources of several platforms, a typealias for `Deferred` on one of them can count for all. [See here](src/test/kotlin/me/haroldmartin/detektrules/NoDeferredResultInPublicApiTest.kt) for triggering and non-triggering examples.

### NoDuplicateKeysInMapOf

Finds a key that appears more than once in one `mapOf(...)` call. The map keeps only the last value given for a key, so the earlier entries are silently dropped. It checks `mapOf`, `mutableMapOf`, `hashMapOf`, `linkedMapOf`, `sortedMapOf`, and kotlinx.collections.immutable's `persistentMapOf` and `persistentHashMapOf`, with entries written as `key to value`, `key.to(value)`, or `Pair(key, value)`. Two keys are the same when they are constants of the same type and value, the same enum entry or object, or the same parameter, local `val`, or final `val` property read by its bare name. Keys computed some other way, such as by a call, are not compared, and neither are constants of different types such as `1` and `1L`. [See here](src/test/kotlin/me/haroldmartin/detektrules/NoDuplicateKeysInMapOfTest.kt) for triggering and non-triggering examples.

### NoImplicitOffsetForLocalDateTime

Finds code that treats a local date-time as a point in time without saying which offset it has. Where clocks go back, one wall-clock reading names two instants, and where they go forward, some readings never happen, so this code is right all year and wrong around each change. Four shapes are reported:

* **`java.time` zoning.** `localDateTime.atZone(zone)`, `ZonedDateTime.of(..., zone)`, and `ZonedDateTime.ofLocal(local, zone, null)` pick the earlier offset in an overlap and shift the time in a gap. Not reported when the zone is a `ZoneOffset`, when the result goes straight to `withEarlierOffsetAtOverlap()` or `withLaterOffsetAtOverlap()` (which settle overlaps), or for `ofLocal` with a non-null preferred offset and `ofStrict` (which rejects gaps too). A preferred offset that can be null is reported too: `ofLocal` picks for itself whenever it is.
* **kotlinx-datetime.** `localDateTime.toInstant(timeZone)` does the same. kotlinx-datetime 0.9.0 deprecated that overload itself in favor of `toInstant(timeZone, TransitionHandler)`, so on 0.9.0 and later the compiler already warns about it; the rule also covers older versions, where the fix is to upgrade. `UtcOffset` and `FixedOffsetTimeZone` (including `TimeZone.UTC`) are not reported.
* **Elapsed time.** `Duration.between`, a time-based `ChronoUnit` such as `ChronoUnit.MINUTES.between`, and `LocalDateTime.until` with one, on `java.time.LocalDateTime` values, ignore the clock changes between them. The unit has to resolve to a `ChronoUnit` entry (directly, via an import alias, or through a local `val`). Date-based units such as `ChronoUnit.DAYS` count calendar days and are not reported.
* **Order.** A comparison with `<`, `>`, `<=`, `>=`, `compareTo`, `isBefore`, or `isAfter` whose two sides were both just taken from a point in time, with `ZonedDateTime`/`OffsetDateTime`'s `toLocalDateTime()` or `toLocalTime()`, `OffsetTime.toLocalTime()`, `LocalDateTime.ofInstant(...)`, `LocalTime.ofInstant(...)`, or kotlinx-datetime's `Instant.toLocalDateTime(...)`. The conversion dropped the offsets that decide the order.

[See here](src/test/kotlin/me/haroldmartin/detektrules/NoImplicitOffsetForLocalDateTimeTest.kt) for triggering and non-triggering examples.

### NoInactiveRuleSuppression

Reports literal suppressions when the effective configuration disables the named rule or its parent rule set. For example, remove `@file:Suppress("OneTopLevelClassOrObjectPerFile")` if that style rule is disabled. The check covers built-in and plugin rules and distinguishes named instances such as `NoRunBlocking/strict`.

A rule is disabled when its entry does not say `active: true`, in your configuration or in the defaults detekt merges into it, or when its rule set is turned off.

Unknown names, ambiguous matches and aliases such as `DEPRECATION` are left alone. A file exclusion, missing classpath or clean report does not establish that a rule is inactive.

Some detekt rules share their name with an IntelliJ inspection or an Android Lint check, so `@Suppress("UnusedImport")` can still be doing its job for the IDE after the detekt rule is turned off. `ignoredNames` is a list of regexes for such names, and a suppression that matches one is not reported. The default covers `ClassName`, `FunctionName`, `MayBeConstant`, `MissingSuperCall`, `ObjectLiteralToLambda`, `PackageName`, `PropertyName`, `RedundantExplicitType`, `RedundantSuspendModifier`, `RedundantVisibilityModifier`, `UnusedImport`, `UnusedUnaryOperator`, `UnusedVariable` and `UselessCallOnNotNull`. Only detekt reads the prefixed form, so `@Suppress("detekt:UnusedImport")` is still reported. Set `ignoredNames: []` to report every disabled rule.

### NoLateinitVar

> **Deprecated**, to be removed in 2.0.0. Use detekt's [LateinitUsage](https://detekt.dev/docs/rules/potential-bugs#lateinitusage) instead. See [Overlap with detekt's own rules](#overlap-with-detekts-own-rules).

Finds `lateinit var` properties. Accessing a `lateinit` property before initialization crashes with `UninitializedPropertyAccessException`, and `lateinit` forces mutability. Prefer constructor parameters, a nullable `val`, or lazy initialization. Annotations that legitimately require `lateinit`, e.g. `@Inject`, can be permitted with the `allowedAnnotations` option. [See here](src/test/kotlin/me/haroldmartin/detektrules/NoLateinitVarTest.kt) for triggering and non-triggering examples.

### NoMissingRememberKeys

Finds a Compose `remember(keys) { ... }` whose calculation reads a value that can change between compositions and that none of its keys mentions. `remember` runs the calculation again only when a key changes, so the remembered value goes on using the old input. Add the value as a key, or, for a callback that should not restart the calculation, read it through `rememberUpdatedState`. Two kinds of value count:

* **Parameters** of the functions and lambdas around the call, including the names that a lambda destructures its parameter into. Wherever the calculation uses one, it keeps the value that the parameter had when the calculation ran.
* **Local delegated properties** such as `var query by remember { mutableStateOf("") }`, when the calculation itself reads them. A delegated property reads its state on every use, so a lambda or a property getter that the calculation hands out and that runs later, as in `remember(viewModel) { { viewModel.submit(query) } }`, sees the current value and needs no key. That is why a callback read through `rememberUpdatedState` needs none. A lambda runs as part of the calculation when it is invoked where it is written, passed to an ordinary inline function parameter, or called in place by a contract. The rule also recognizes direct invocation in a simple helper body such as `fun run(block: () -> Int) = block()`, array initializers, and eager standard library callbacks such as `joinToString { }` and `Regex.replace`. A selector passed to a comparator factory runs during the calculation when an eager consumer such as `sortedWith(compareBy { … })` uses the comparator there. A getter runs as part of the calculation when the calculation reads its property, as in `object { val text get() = query }.text`, directly or through another getter. Assigning to the property is not a read, and neither is a reference to it such as `shown::text`, unless it is called where it stands, as in `(shown::text).get()`. The constructors and initializers of a class that the calculation declares run as part of it when the calculation makes one itself, extends it with an object or a class, or calls its constructor through a reference: where the reference stands, in a call that it is passed to, or through a local `val` that holds it, as in `val make = ::Shown` with `make()`.

A key mentions a value when the value's name appears anywhere in it, so `remember(user.id) { user.name }` is not reported, and neither is a `remember` without keys. Properties of a class, plain local `val`s, and values read through `this` are not looked at. The rule does not trace lambdas kept in a local `val`, callbacks forwarded between custom helpers, or lazy callbacks to their later invocation, as in `asSequence().filter { }.toList()`. [See here](src/test/kotlin/me/haroldmartin/detektrules/NoMissingRememberKeysTest.kt) for triggering and non-triggering examples.

### NoNotNullOperator

> **Deprecated**, to be removed in 2.0.0. Use detekt's [UnsafeCallOnNullableType](https://detekt.dev/docs/rules/potential-bugs#unsafecallonnullabletype) and [UnnecessaryNotNullOperator](https://detekt.dev/docs/rules/potential-bugs#unnecessarynotnulloperator) instead. See [Overlap with detekt's own rules](#overlap-with-detekts-own-rules).

Finds uses of `!!` to force unwrap. These are likely to lead to crashes, prefer to safely unwrap with `?.` or `?:` instead. Otherwise the Kotlin docs will make fun of you for being an [NPE lover](https://kotlinlang.org/docs/null-safety.html#the-operator). To allow `!!` in tests, use `ignoreAnnotated: ['Test']` or an `excludes` glob on this rule. [See here](src/test/kotlin/me/haroldmartin/detektrules/NoNotNullOperatorTest.kt) for triggering and non-triggering examples.

### NoRunBlocking

`runBlocking` can hang a test or freeze the UI when the coroutine needs the thread it blocks. Prefer `runTest` for coroutine tests and suspend functions with structured concurrency in production. This rule matches the name and unqualified calls through import aliases of `kotlinx.coroutines.runBlocking`.

By default, ordinary test sources such as `src/test`, `src/commonTest` and `src/androidTest` are skipped, including setup methods and standalone helpers. The rule looks for source roots outside the matching package suffix. A root may overlap that suffix when the package starts with its source-set name, as with `package test` directly in `src/test`. Recognized layouts include `src/<source set>/kotlin`, `src/<source set>/java` and common source sets with no language directory. When the package leaves the source root ambiguous, the nearest source root decides unless an earlier production root has a language directory. A Gradle, Maven or Amper build file, a Bazel repository marker such as `MODULE.bazel`, or a `.git` entry identifies a nested checkout and lets the nearer root decide. The rule looks for one from the earlier root's language directory down to the module of the nearer root, so a checkout in a directory such as `~/src/work/kotlin` keeps its tests skipped. Use `excludes` to skip custom test paths. Within those sources the rule still checks classes annotated with `@RunWith(AndroidJUnit4::class)` or `@RunWith(RobolectricTestRunner::class)`, including helper methods inside them.

| `NoRunBlocking` option | Checked code |
| --- | --- |
| `excludes` omitted | Production and Android runner classes in tests |
| `excludes: []` | All analyzed code, including ordinary tests |
| `excludes: ['**/test/**']` | All analyzed code outside `test`. This skips Robolectric classes in `src/test` too. |
| `excludes: ['**/generated/**']` | All analyzed code outside `generated`, including ordinary tests |

An explicit list replaces the built-in test policy. Include test sources in your [detekt tasks](#type-resolution) and remove blanket test exclusions at the task or rule set level. Detekt filters those files before this rule runs.

### NoThrowOnlyOverride

Finds an `override fun`, or a getter or setter of an `override` property, whose whole body is a `throw`, or a call to a function that returns `Nothing` such as `error("unsupported")`. Code written against the supertype expects the member to work, so the failure moves from compile time to run time. Implement the member, or split the supertype so that classes which cannot support it do not have to declare it. Not reported: a body that does anything else, a safe call such as `handler?.fail()`, a call whose lambda returns from the member, non-throwing `Nothing` calls such as `SharedFlow.collect` or `awaitCancellation()`, a member declared to return `Nothing` or overriding one that is, and `TODO()` or `throw NotImplementedError()`, which detekt's `NotImplementedDeclaration` covers. Test doubles often throw from members that a test does not use; detekt's `excludes` option can skip test sources. [See here](src/test/kotlin/me/haroldmartin/detektrules/NoThrowOnlyOverrideTest.kt) for triggering and non-triggering examples.

### NoUncheckedIndexing

Finds reads from a `List`, an array, or a `CharSequence` (e.g. a `String`) at a constant index, e.g. `args[0]` or `name[0]`. These throw `IndexOutOfBoundsException` when the collection is too short, prefer `.getOrNull(index)` or `.firstOrNull()` and handle the `null` case. Indices computed at runtime, `Map` lookups, custom `get` operators, writes, in-bounds indices into a string literal, a `const val`, or a local `val` or a final property with a default getter initialized with a constant string, and index `0` on a receiver that cannot be empty, such as the result of `split()` or `lines()` or a `listOf(a, b)` literal (the receivers that [AvoidFirstOrLastOnList](#avoidfirstorlastonlist) lists), are not reported.

For a standard Kotlin `listOf`, the rule counts guaranteed elements and follows `sorted`, `sortedBy`, `reversed` and `map`. This allows `listOf(a, b).map { it.name }[1]`, `val (low, high) = listOf(a, b).sorted()` and `listOf(a, b).reversed().component2()`. Spreads and named vararg arrays may contribute zero elements. A call such as `filter` can remove elements, so the earlier count no longer applies.

Destructuring a `List` or an array reads constant indices too: `val (a, b) = parts` calls `component1()` and `component2()`, which read indices `0` and `1`. It is reported once, for the highest index that nothing shows to exist, and so is a `componentN()` call written out. `_` reads nothing, and data classes, `Pair`, and `Map.Entry` declare their own `componentN()`, which are not reported.

A read or a destructuring is also not reported when a size check that control has to pass first shows that the index exists:

* an earlier operand of `&&` or `||`, as in `xs.size == 2 && xs[1] > 0` or `xs.isEmpty() || xs[0] > 0`;
* an enclosing `if` or `when` branch, as in `if (xs.size > 1) xs[1]` or `when (args.size) { 2 -> args[1] }`;
* an earlier statement that leaves the block otherwise, as in `if (xs.size < 2) return`, `require(xs.size >= 2)`, or `check(xs.isNotEmpty())`.

The check has to compare `size` or `length` with a constant, or call `isEmpty()`, `isNotEmpty()`, `isBlank()`, or a similar function, on the same parameter, local `val`, or final `val` property, read by its bare name. The receiver has to be an array, a `String`, or a read-only `List`: a `var`, a `MutableList`, or a `StringBuilder` can shrink after the check, so reads from those are still reported. A list from Java counts as read-only unless it is declared as a mutable type. `lastIndex`, `indices`, and the `else` entry of a `when` with a subject are not recognized.

`match.groupValues[0]` is never reported. A higher group is not reported when the match comes straight from `find`, `matchEntire`, or `matchAt` on a `Regex` whose constant pattern has that group, as in `val m = Regex("(\\d+)-(\\d+)").find(text) ?: return` followed by `m.groupValues[2]` or `val (full, first, second) = m.groupValues`. A match from `findAll`, a lambda parameter, a pattern built at run time, or a `Regex` built with `RegexOption.LITERAL` or `RegexOption.COMMENTS` (which change what counts as a group) is still reported.

[See here](src/test/kotlin/me/haroldmartin/detektrules/NoUncheckedIndexingTest.kt) for triggering and non-triggering examples.

### NoUnobservedMutableStateFlow

With type resolution, this rule reports a private `MutableStateFlow` created in its initializer and used only for direct `.value` reads or writes. It requires at least one use. Collecting, exposing or passing the flow elsewhere, or using an atomic operation such as `update` or `compareAndSet`, keeps the flow out of scope.

If no one observes changes, consider an atomic type for shared state. A plain private `var` is an option only when access is confined to one thread and the project's rules allow it.

### NoUnownedCoroutineScope

Finds a coroutine started in a `CoroutineScope(...)` or `MainScope()` that is created on the spot and kept nowhere, as in `CoroutineScope(Dispatchers.IO).launch { ... }`. Nothing holds such a scope, so nothing can cancel the coroutine, just as with `GlobalScope`. Launch from a scope that has an owner, e.g. `viewModelScope`, a scope passed to the constructor, or `coroutineScope { }` in a suspend function, or keep the new scope in a property and cancel it. The rule looks at a scope created as the receiver of `launch` or `async`, or as the scope argument of `launchIn`, `stateIn`, or `shareIn`. A scope that is stored, passed to a constructor, or returned is not reported. Neither is a scope that takes its job from an owner: one made from the `coroutineContext` of another scope or of the running coroutine, or from the `context` of a `Continuation`, as in `CoroutineScope(owner.coroutineContext + Dispatchers.IO)`, or from a `Job` that something holds, including `Job(parent)` and `SupervisorJob(parent)` with a parent that cannot be null and has an owner itself. Adding a new `Job()` or `SupervisorJob()`, or `NonCancellable`, after it replaces that job, so `CoroutineScope(owner.coroutineContext + SupervisorJob())` is reported, and so is `CoroutineScope(owner.coroutineContext).launch(SupervisorJob()) { }`, since `launch` and `async` add their `context` argument last. `CompletableDeferred()` makes a new job as `Job()` does, and `GlobalScope.coroutineContext` is empty, so neither gives an owner. A job that any other call returns counts as one that something holds: the rule does not look into that call. [See here](src/test/kotlin/me/haroldmartin/detektrules/NoUnownedCoroutineScopeTest.kt) for triggering and non-triggering examples.

### NoVarsInConstructor

Finds uses of `var` in a constructor. These are likely to lead to bugs, always use `val` instead. [See here](src/test/kotlin/me/haroldmartin/detektrules/NoVarsInConstructorTest.kt) for triggering and non-triggering examples.

### WhenBranchSingleLineOrBraces

Checks for one space after `->` and a body starting on the same line or enclosed in braces. With autocorrect enabled, the rule fixes spacing and adds braces around any unbraced body that starts on a later line. The expression stays on its own line. Comments and existing braces are preserved.

Autocorrect runs only when you ask detekt for it: pass `--auto-correct` to the Gradle task (`./gradlew detektMain --auto-correct`) or the CLI, or set `autoCorrect = true` in the `detekt { }` Gradle extension. To keep this rule reporting while other rules correct, set `autoCorrect: false` on it. The corrections build on what other rules have already changed in the same run.

Autocorrect protects branches affected by `@Suppress`, `ignoreAnnotated` or `ignoreFunction`. When `ignoreAnnotated` is configured, the rule leaves branches under annotations alone because detekt may resolve those annotations differently. For `ignoreFunction`, it protects every function with the listed name, whatever its owner or parameters. A suppression of any active named instance, including a file annotation or an alias, stops the rewrite for all instances. Detekt filters findings for each instance as usual. If earlier edits make a protected branch impossible to match safely, this rule leaves the pending file text alone.

## Local mutable state

[AvoidVarsExceptWithDelegate](#avoidvarsexceptwithdelegate) and [AvoidMutableCollections](#avoidmutablecollections) each have two independent options. Both default to `false`.

| Option | What `true` allows |
| --- | --- |
| `allowPrivate` | Effectively private declarations, including members of a private class, a local class or an object literal |
| `allowLocal` | Local work in functions, lambdas, accessors and `init` blocks, including temporaries inside private functions |

A member of a local class or an object literal generally counts as private. `AvoidMutableCollections` still checks an override result when it adds a mutable position to the inherited signature, including inside a read-only outer type. A Java `List` result does not count as mutable there, so an override that declares it as `MutableList` is checked. An object literal that implements interfaces and is held in an inferred local variable stays private when uses reach only its own members and the object keeps `this` to itself. Calling a function that one of its own properties holds, as in `acc.size()`, reaches that property. Code in a member's function body is local work. What the object passes to its supertype, as in `object : Base(mutableListOf())`, is not a member: it is private in a private declaration and local work elsewhere. The value of a private declaration is private too, as in `private val cache by lazy { mutableMapOf<String, Int>() }` or `private fun make() = mutableListOf<Int>()`. A `val`, `var` or destructuring declared inside that initializer or expression body is local work, as it is in a block body.

Exposed APIs remain checked. A public property with a private setter is still public. [NoVarsInConstructor](#novarsinconstructor) is a separate rule.

For example, to allow local accumulators while keeping private fields strict, use these overrides with inherited defaults.

```yaml
HbmartinRuleSet:
  AvoidMutableCollections:
    allowLocal: true
  AvoidVarsExceptWithDelegate:
    allowLocal: true
```

For an individual exception, define a property annotation in your project.

```kotlin
@Target(AnnotationTarget.PROPERTY)
annotation class ConfinedToMain

@ConfinedToMain
private var hits = 0
```

```yaml
HbmartinRuleSet:
  AvoidVarsExceptWithDelegate:
    ignoreAnnotated: ['ConfinedToMain']
```

The annotation documents the expected thread. Detekt does not verify which thread accesses the property.

## Overlap with detekt's own rules

Some rules here cover ground that detekt's own rules cover as well. Three are deprecated and will be removed in `2.0.0`. Until then they stay registered and active by default, so nothing changes until you switch.

| This rule set | detekt's rule | What differs |
| --- | --- | --- |
| [AvoidGlobalScope](#avoidglobalscope) (deprecated) | [GlobalCoroutineUsage](https://detekt.dev/docs/rules/coroutines#globalcoroutineusage) | detekt's rule is off by default and reports `GlobalScope.launch` and `GlobalScope.async`. `AvoidGlobalScope` reports every use of the name `GlobalScope`, such as passing it as an argument. |
| [NoLateinitVar](#nolateinitvar) (deprecated) | [LateinitUsage](https://detekt.dev/docs/rules/potential-bugs#lateinitusage) | detekt's rule is off by default. Write `allowedAnnotations: ['Inject']` as detekt's standard `ignoreAnnotated: ['Inject']`. Its `ignoreOnClassesPattern` skips whole classes. |
| [NoNotNullOperator](#nonotnulloperator) (deprecated) | [UnsafeCallOnNullableType](https://detekt.dev/docs/rules/potential-bugs#unsafecallonnullabletype) and [UnnecessaryNotNullOperator](https://detekt.dev/docs/rules/potential-bugs#unnecessarynotnulloperator) | Both are on by default and need [type resolution](#type-resolution). Between them they report `!!` on a nullable type and on a type that is already non-null, but not on a Java platform type. `NoNotNullOperator` needs no type resolution and reports every `!!`. |
| [WhenBranchSingleLineOrBraces](#whenbranchsinglelineorbraces) | [BracesOnWhenStatements](https://detekt.dev/docs/rules/style#bracesonwhenstatements) | Not deprecated: the two check different things. detekt's rule, off by default, applies one brace policy to a whole `when`. This rule looks at each branch: the body starts on the arrow's line after one space, or it is in braces. They agree under detekt's default `multiLine: 'consistent'` and under `'always'`. Under `'necessary'` or `'never'` detekt forbids braces around a single statement, so a body that has to start on the line after the arrow satisfies only one of the two: use one rule or the other. |

To switch, turn the detekt rule on and this one off. `UnsafeCallOnNullableType` and `UnnecessaryNotNullOperator` are already on.

```yaml
coroutines:
  GlobalCoroutineUsage:
    active: true
potential-bugs:
  LateinitUsage:
    active: true
    ignoreAnnotated: ['Inject']
HbmartinRuleSet:
  AvoidGlobalScope:
    active: false
  NoLateinitVar:
    active: false
  NoNotNullOperator:
    active: false
```

[NoUnownedCoroutineScope](#nounownedcoroutinescope) is not deprecated. It finds the scope that replaces `GlobalScope` in name only, `CoroutineScope(Dispatchers.IO).launch { }`, which neither `GlobalCoroutineUsage` nor `AvoidGlobalScope` reports.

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

## Forbidden calls

This rule set has rules for the Kotlin standard library's throwing accessors and conversions, such as [AvoidToIntOrThrowingConversions](#avoidtointorthrowingconversions) for `"1".toInt()`. It has none for their Java counterparts or for other single functions that a project wants to keep out, because detekt's [ForbiddenMethodCall](https://detekt.dev/docs/rules/style#forbiddenmethodcall) does that for any function by its fully qualified name. It is off by default and needs [type resolution](#type-resolution).

```yaml
style:
  ForbiddenMethodCall:
    active: true
    methods:
      - reason: 'Blocks the thread. In a coroutine use `delay`.'
        value: 'java.lang.Thread.sleep'
      - reason: 'Throws NumberFormatException on malformed input. Use `toIntOrNull()`.'
        value: 'java.lang.Integer.parseInt'
      - reason: 'Throws DateTimeParseException on malformed input. Catch it where the text comes in, or parse in one checked helper.'
        value: 'java.time.LocalDate.parse'
      - reason: 'Throws DateTimeException for an unknown zone id. Catch it where the id comes in, or look it up in one checked helper.'
        value: 'java.time.ZoneId.of'
      - reason: 'Throws IllegalArgumentException on malformed input. Catch it where the text comes in, or parse in one checked helper.'
        value: 'java.util.UUID.fromString'
```

A name without parameters covers every overload. To forbid one overload, list its parameter types, as in `java.time.LocalDate.parse(kotlin.CharSequence)`. Setting `methods` replaces detekt's defaults (`print`, `println`, the `BigDecimal` constructors, and `measureTimeMillis`), so copy those from detekt's default configuration if you want to keep them. Where a project wraps one of these calls in a checked helper, suppress the rule on that helper.

## Changes since beta.3

* **Breaking configuration change.** Remove `allowPrivateAndLocal` from each of `AvoidMutableCollections` and `AvoidVarsExceptWithDelegate`. Replace `true` with both `allowPrivate: true` and `allowLocal: true` on that rule. If the old value was `false`, omit both keys to keep the strict defaults.
* [NoRunBlocking](#norunblocking) now skips ordinary test files by default and checks Android runner classes. Set `excludes: []` to check all analyzed tests. Review existing exclusions before upgrading.
* [NoCallbacksInFunctions](#nocallbacksinfunctions) now exempts composables even in standalone configurations. An explicit `ignoreAnnotated` list still takes precedence.
* Three new rules are active with inherited defaults. Review [receiver registrations](#noactivitycontextincallbackflow), [unobserved state flows](#nounobservedmutablestateflow) and [suppressions of disabled rules](#noinactiverulesuppression). The first two need type resolution. The third has an `ignoredNames` option for rule names that an IDE inspection or Android Lint shares with detekt.
* [NoUncheckedIndexing](#nouncheckedindexing) recognizes more safe list accesses. [WhenBranchSingleLineOrBraces](#whenbranchsinglelineorbraces) can now rewrite branches during autocorrect.

## Upgrading from 1.x

To try the beta, first migrate your build to detekt `2.0.0-alpha.8` and the `dev.detekt` Gradle plugin. See the [detekt migration guide](https://detekt.dev/changelog-2.0.0/).

* Use the Maven Central dependency from the [beta instructions](#20-beta).
* Check the [configuration changes](#changes-since-beta3) under `HbmartinRuleSet`. detekt 2 requires YAML booleans such as `active: true`. Use YAML sequences for list options, for example `methods: ['first', 'last']`.
* Regenerate your baselines to pick up the new finding ID format in detekt 2.
* When upgrading `AvoidMutableCollections`, review new name-level findings on inferred results and delegated properties. A nested callback can be exposed even if it is never invoked. A recursive use can report the first visible forwarding call. Baseline locations can change, and nested findings now appear in source order. Review suppressions before regenerating the baseline. Rule IDs are unchanged. See the [compatibility decisions](docs/avoid-mutable-collections-tests.md).
* `NoCallbacksInFunctions` now also reports nullable callbacks, callbacks that take a receiver lambda, and callbacks behind a typealias in the same file. It no longer reports `suspend` functions, parameters with a `suspend` function type, overrides, or `actual` functions, and `allowInline` now defaults to `true`; set `allowInline: false` to keep reporting inline functions.
* `AvoidVarsExceptWithDelegate` no longer reports `lateinit var`s, so keep `NoLateinitVar` or detekt's `LateinitUsage` active to find those. It no longer reports an `override var` or an `actual var` either, and its default `allowedDelegates` gain `'mutable\w*StateOf'` for `mutableIntStateOf` and the other primitive state holders. If you list `allowedDelegates` yourself, add that entry. Its message says "Variable" for a local `var` and "Property" for a member.
* `AvoidFirstOrLastOnList` no longer reports `first()`, `last()`, `reduce`, `max`, `min`, and their variants on a receiver that a size check or the receiver itself shows to have an element. Its default `methods` gain nine more accessors that throw: `maxWith`, `minWith`, `maxOf`, `minOf`, `maxOfWith`, `minOfWith`, `firstNotNullOf`, `reduceIndexed`, and `reduceRightIndexed`. If you list `methods` yourself, add the ones you want.
* `NoUncheckedIndexing` no longer reports a read that a size check shows to be in bounds, as in `if (xs.size > 1) xs[1]`, or a regex group that a constant pattern has. It uses the same list of receivers as `AvoidFirstOrLastOnList` for index `0`, and now also reports destructuring a `List` or an array, as in `val (a, b) = parts`, and `componentN()` calls on them.
* `AvoidMutableCollections` has a new `allowedTypes` option, which by default allows Compose's `SnapshotStateList`, `SnapshotStateMap`, and `SnapshotStateSet`; set `allowedTypes: []` to report those as before. It no longer reports a collection built as the argument of a Java function whose parameter is a mutable type.
* `MutableTypeShouldBePrivate` now also reports functions that return a mutable type and no longer reports an `actual` declaration whose `expect` declaration is reported for its type, and `NoDeferredResultInPublicApi` now also finds a `Deferred` in an inferred type, primary constructor properties, and inside another type, such as `List<Deferred<Thing>>`, while skipping an `actual` declaration whose public `expect` declaration is reported for its type. Expect new findings from both. `NoRunBlocking` now also matches unqualified calls through an import alias of `kotlinx.coroutines.runBlocking`.
* `AvoidGlobalScope`, `NoLateinitVar`, and `NoNotNullOperator` are deprecated in favor of detekt's own rules and will be removed in `2.0.0`. They still run by default. See [Overlap with detekt's own rules](#overlap-with-detekts-own-rules) for the replacements.
* Nine rules are new and active once they are in your configuration: [AvoidEnumValueOf](#avoidenumvalueof), [AvoidMapGetValue](#avoidmapgetvalue), [NoCallableReferenceToJavaClass](#nocallablereferencetojavaclass), [NoClickableAfterClearSemantics](#noclickableafterclearsemantics), [NoDuplicateKeysInMapOf](#noduplicatekeysinmapof), [NoImplicitOffsetForLocalDateTime](#noimplicitoffsetforlocaldatetime), [NoMissingRememberKeys](#nomissingrememberkeys), [NoThrowOnlyOverride](#nothrowonlyoverride), and [NoUnownedCoroutineScope](#nounownedcoroutinescope). All nine need type resolution.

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
