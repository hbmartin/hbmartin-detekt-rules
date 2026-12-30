# hbmartin-detekt-rules

A third-party detekt rule set (`HbmartinRuleSet`) published to Maven Central as `me.haroldmartin:hbmartin-detekt-rules`.

## Commands

- `./gradlew test` — unit tests. Add `-Pcompile-test-snippets` (as CI does) to also compile every test snippet.
- `./gradlew functionalTest` — TestKit test that runs `detektMain` in a throwaway consumer project against the built jar. Needs network (Gradle Plugin Portal, Maven Central) and takes about a minute.
- `./gradlew realCodeTest` — runs the detekt CLI with the built jar over the open-source libraries and apps pinned in `src/realCodeTest/resources/libraries.properties` and compares the findings with the recorded ones in `findings/`. Takes about a minute. When a change is meant to alter findings, add `-Pupdate-real-code-findings`, then read the diff as the author of that code would before committing it.
- `./gradlew detektMain` — lints this repo with detekt `allRules = true`, the ruleauthors set, and these rules themselves. Must report zero issues. A running Gradle daemon keeps the previously built rules loaded, so after changing or adding a rule run `./gradlew --stop` first, or the lint uses the old rules.
- CI (`.github/workflows/pre-merge.yml`) runs `assemble test functionalTest detektMain jacocoTestReport dokkaGenerate -Pcompile-test-snippets` on Ubuntu and Windows, and `realCodeTest` in a separate Ubuntu job.

## Version constraints

- `main` targets detekt 2 (`dev.detekt`, currently 2.0.0-alpha.8), which is built on Kotlin 2.5.0. The rules run on detekt's own compiler and stdlib, so the Kotlin Gradle plugin stays on detekt's Kotlin, and `apiVersion`/`languageVersion` are pinned to 2.5. `.github/dependabot.yml` caps Kotlin below the next feature release (`>= 2.5.20`); raise it with each detekt upgrade.
- detekt 2 has no K1 compiler on its classpath: no `BindingContext`, descriptors, or pseudocode CFG. Rules use the Kotlin Analysis API. The 1.x line (detekt 1.23, K1, AvoidMutableCollections' flow analysis) is preserved at the `1.1.0` tag / pre-v2 commit `f4e02fa3`.
- The build uses a JDK 21 toolchain but emits Java 17 bytecode (`BytecodeTargetTest` guards this) so consumers on JDK 17 can load the rules.
- `PluginFunctionalTest` is Java for historical reasons: under detekt 1.23 the Gradle TestKit API's Kotlin metadata was too new for the build's Kotlin.

## Adding or changing a rule

- Before writing a new rule, check that detekt doesn't already ship one for it. `config/detekt/detekt.yml` lists every detekt rule with its options, since the self-lint runs with `allRules = true`. Where a detekt rule covers most of the idea, recommend it in the README instead, as the "Named arguments" section does for `UnnamedParameterUse` and `NamedArguments`.
- One class per file, file named after the rule. KDoc on the class with `<noncompliant>` and `<compliant>` blocks.
- Every option is a `private val x by config(default)` annotated with `@Configuration("...")`.
- Register the rule in `HbmartinRuleSetProvider` (alphabetical) and update the count in `HbmartinRuleSetProviderTest`.
- Add the rule and its options to `src/main/resources/config/config.yml`, to the `HbmartinRuleSet` section of `config/detekt/detekt.yml` (the self-lint runs only the rules listed there), and to the README's configuration block and rule list. `ConfigDriftTest` fails if the provider, `config.yml`, `@Configuration` properties, and README drift apart. Rules missing from `config.yml` are silently inactive for users.
- Any rule that resolves symbols or types must implement `RequiresAnalysisApi` and do that work inside `analyzeWithSession(element) { ... }` (`StdlibCalls.kt`), which bridges the Analysis API's context-parameter `analyze` to the `KaSession` extension helpers. Plain `detekt` skips such rules silently; only `detekt*Main` tasks run them. List them in the README's type resolution note.
- Prefer resolved symbols and fully qualified names over matching source text. `StdlibCalls.kt` has `KaSession` helpers for resolving calls and callable references. Use stable Analysis API calls where they exist, and opt in to `KaExperimentalApi` per file only where needed (e.g. `KtCallableReferenceExpression.resolveSymbol()`). `KaFunctionCall.argumentMapping` and `partiallyAppliedSymbol` are deprecated at error level: use `valueArgumentMapping`, `.symbol`, `dispatchReceiver`, and `extensionReceiver`.

## Self-lint gotchas

The repo runs its own rules on itself, so rule code can't use `!!`, `as` casts (use `as?`), `.first()`/`.last()`, constant indexing like `xs[0]` without a size check, `Map.getValue` without a `key in map` check, `Enum.valueOf`, mutable collections, or `lateinit`. Also: `//` comments (not KDoc) on private helpers, at most 2 `return`s per function, multi-line `when` branches need braces on every branch, and ktlint's `BlankLineBetweenWhenConditions` wants blank lines between the conditions of a `when` with any multi-line branch (`./gradlew detektMain --auto-correct` fixes formatting). Mutable collections are allowed only when they live for a single file visit: a private memo cache (as in `CollectionValueFlow`), or the visited or in-progress set of one walk (as in `CallTypeCache`). Put them behind `@Suppress("AvoidMutableCollections")` or inside a `buildSet` builder.

## Test snippets and platform differences

- Rules that implement `RequiresAnalysisApi` are tested with `@KotlinCoreEnvironmentTest` (from `dev.detekt.test.junit`) and `lintWithContext(env, code)`; PSI-only rules use `lint(code)`. Both compile the snippet as a regular `dummy.kt` file under `-Pcompile-test-snippets`, not as a script, so put statements inside a function.
- Rules about Compose are tested against stand-in declarations in `ComposeStubs.kt`, declared in Compose's own packages so that snippets resolve to the real fully qualified names. Pass them to `lintWithContext` as extra files, which are compiled but not linted. `realCodeTest` checks the names against real Compose.
- `lintWithContext` closes its analysis session on return. `SharedPsiApplication` (auto-registered for every test class) keeps the IntelliJ application alive so findings' PSI (`entity.ktElement.text`) stays readable.
- For AvoidMutableCollections, use `docs/avoid-mutable-collections.md` as the target contract. `docs/avoid-mutable-collections-tests.md` lists the retired 1.x tests, why each one went, and where to find it in the history. The older K1 fixtures in `docs/flow-analysis-restoration.md` are historical references.
- Type resolution in tests can differ by platform and JDK: an unqualified `ArrayList` resolved differently on macOS and Ubuntu (commit `6867971`). CI runs only Ubuntu and Windows, with no macOS job. So avoid `ArrayList`, `HashMap`, and other `java.*` types in snippets (use Kotlin-only fixtures such as a class delegating to `MutableList`). If a test behaves differently locally on macOS, check it on Linux before trusting it.
- An unresolved snippet can make a "does not report" test pass for the wrong reason. Put a positive case in the same snippet as each negative one.
