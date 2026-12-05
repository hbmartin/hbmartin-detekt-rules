# hbmartin-detekt-rules

A third-party detekt rule set (`HbmartinRuleSet`) published to Maven Central as `me.haroldmartin:hbmartin-detekt-rules`.

## Commands

- `./gradlew test` — unit tests. Add `-Pcompile-test-snippets` (as CI does) to also compile every test snippet.
- `./gradlew functionalTest` — TestKit test that runs `detektMain` in a throwaway consumer project against the built jar. Needs network (Gradle Plugin Portal, Maven Central) and takes about a minute.
- `./gradlew detektMain` — lints this repo with detekt `allRules = true`, the ruleauthors set, and these rules themselves. Must report zero issues.
- CI (`.github/workflows/pre-merge.yml`) runs `assemble test functionalTest detektMain jacocoTestReport -Pcompile-test-snippets` on Ubuntu and Windows.

## Version constraints

- detekt 1.23.x is built on Kotlin 2.0.21, so the Kotlin Gradle plugin stays at 2.0.21. Every dependency must have Kotlin metadata readable by it (≤ 2.1). `.github/dependabot.yml` ignores the upgrades known to break this (kotest 6, kotlinx-collections-immutable 0.5, vanniktech publish ≥ 0.36, ben-manes versions ≥ 0.55, Kotlin ≥ 2.1). This is also why `PluginFunctionalTest` is Java: `gradleTestKit()` brings in the Gradle 9 API with Kotlin 2.2+ metadata.
- The build uses a JDK 21 toolchain but emits Java 17 bytecode (`BytecodeTargetTest` guards this) so consumers on JDK 17 can load the rules.
- detekt 1.23.8 cannot run on JDK 25.

## Adding or changing a rule

- One class per file, file named after the rule. KDoc on the class with `<noncompliant>` and `<compliant>` blocks.
- Every option is a `private val x by config(default)` annotated with `@Configuration("...")`.
- Register the rule in `HbmartinRuleSetProvider` (alphabetical) and update the count in `HbmartinRuleSetProviderTest`.
- Add the rule and its options to `src/main/resources/config/config.yml` and to the README's configuration block and rule list. `ConfigDriftTest` fails if the provider, `config.yml`, `@Configuration` properties, and README drift apart. Rules missing from `config.yml` are silently inactive for users.
- Any rule that reads `bindingContext` must be annotated `@RequiresTypeResolution`. Plain `detekt` skips such rules silently; only `detekt*Main` tasks run them. List them in the README's type resolution note.
- Prefer resolved descriptors and fully qualified names over matching source text. `StdlibCalls.kt` has helpers for resolving calls and callable references.

## Self-lint gotchas

The repo runs its own rules on itself, so rule code can't use `!!`, `as` casts (use `as?`), `.first()`/`.last()`, constant indexing like `xs[0]`, mutable collections, or `lateinit`. Also: `//` comments (not KDoc) on private helpers, at most 2 `return`s per function, multi-line `when` branches need braces on every branch, import `getResolvedCall` from `org.jetbrains.kotlin.resolve.calls.util`. Mutable collections are allowed only when they live for a single file visit: a private memo cache (as in `MutableValueFlow`), or the visited or in-progress set of one walk (as in `CallTypeCache` and `ScopeCallbackFlow.reaches`). Put them behind `@Suppress("AvoidMutableCollections")` or inside a `buildSet` builder.

## Test snippets and platform differences

- Tests use `@KotlinCoreEnvironmentTest` with `compileAndLintWithContext(env, code)`. Use `lintWithContext` for snippets that can't compile as a script (e.g. a top-level `typealias`), and wrap `const val`s in an `object`.
- Type resolution in tests can differ by platform and JDK: an unqualified `ArrayList` resolved differently on macOS and Ubuntu (commit `6867971`). CI runs only Ubuntu and Windows, with no macOS job. So avoid `ArrayList`, `HashMap`, and other `java.*` types in snippets (use Kotlin-only fixtures such as a class delegating to `MutableList`). If a test behaves differently locally on macOS, check it on Linux before trusting it.
- An unresolved snippet can make a "does not report" test pass for the wrong reason. Put a positive case in the same snippet as each negative one.
