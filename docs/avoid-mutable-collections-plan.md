# AvoidMutableCollections implementation plan

> **Status:** Stages 1–10 ([#215](https://github.com/hbmartin/hbmartin-detekt-rules/pull/215)–[#224](https://github.com/hbmartin/hbmartin-detekt-rules/pull/224)) have landed on `main`. This document is retained as the historical refactor record.

The [spec](avoid-mutable-collections.md) defines the contract. The [inventory](avoid-mutable-collections-tests.md) records the 261 disabled tests at `4311a35`. Keep that snapshot stable as new tests replace the supported cases.

Before the refactor a call could be considered covered because it would be reported, while the decision to report it depends on coverage. An extra `also` could change the answer for a recursive getter. Separately, the rule missed mutable types in public results when it could not follow a callback to its destination. These need two independent decisions.

1. **What does this declaration expose?** Inspect its resolved signature and associate positions with sites in the source. This requires no prediction about which callbacks run.
2. **Which uses are duplicates?** Collect candidate sites and value relationships once per file. Solve coverage from those facts, then choose sites and emit findings. No coverage query may call back into reporting.

## Review order

| Stage | Pull requests |
| --- | --- |
| Contract and tests | [#215](https://github.com/hbmartin/hbmartin-detekt-rules/pull/215), [#216](https://github.com/hbmartin/hbmartin-detekt-rules/pull/216) |
| Signature inspection | [#217](https://github.com/hbmartin/hbmartin-detekt-rules/pull/217), [#218](https://github.com/hbmartin/hbmartin-detekt-rules/pull/218), [#219](https://github.com/hbmartin/hbmartin-detekt-rules/pull/219) |
| Candidates and value relationships | [#220](https://github.com/hbmartin/hbmartin-detekt-rules/pull/220), [#221](https://github.com/hbmartin/hbmartin-detekt-rules/pull/221) |
| Graph solver and switchover | [#222](https://github.com/hbmartin/hbmartin-detekt-rules/pull/222), [#223](https://github.com/hbmartin/hbmartin-detekt-rules/pull/223) |
| Work limits and consumer verification | [#224](https://github.com/hbmartin/hbmartin-detekt-rules/pull/224) · [Enabled checks](avoid-mutable-collections-tests.md#enabled-replacements) |

## How to land the stack

Each numbered change is a PR against the preceding branch. Review the diff against that parent. Merge bottom up, retargeting the next PR to `main` and checking its diff and CI before merging. If a parent is squashed, transplant only the child's commits onto the new base. Stop at any green PR. Revert a behavior change with its tests and documentation together.

Keep the rule ID, option and default, configuration, Java 17 target and detekt 2 Analysis API. All compiler objects and caches live inside one file visit. Preserve current sites, multiplicity, suppression and messages except for deltas named in a PR. Exercise both option settings. Run focused snippet tests during development and require the existing Ubuntu and Windows checks before merge.

### 1. Publish the contract and decisions

Link the spec, inventory and this plan from the contributor docs. Separate the current beta documentation from the target.

**Accept when** every disabled method has one verified source link and decision, with 23 Support, 12 Defer and 226 Drop. The historical K1 fixtures stay separate. No runtime or test changes.

### 2. Pin existing behavior at the rule boundary

Add an enabled contract suite using real Analysis API snippets. Assert exact sites for exposed versus erased callbacks, covered versus hidden sources, and reversed declaration order. Adapt the incomplete delegate case from `ReceiverConstructionFollowupTest`.

**Accept when** these tests pass against the unchanged rule. Only the malformed fixture opts out of compilation and it still detects an independent positive. Keep the active long recursive chain expectation until PR 9.

### 3. Isolate semantic type inspection

Extract collection classification and matching of written positions against expanded and widened types from `MutableCollectionAnalysis`. Keep PSI traversal, visibility, suppression and report decisions in the caller. Reuse this type component for the inferred signature walk.

**Accept when** the type component has no dependency on flow, reporting or configuration. The enabled suite passes unchanged, including aliases, stars, receiver and context slots, varargs, flexible types and intersections. No new sites.

### 4. Find nested types in inferred function results

Start with exposed functions under `allowPrivate = true` and `allowLocal = true`. Inspect concrete type arguments of inferred container results, including function inputs and outputs. Report once on the name with the offending positions. Leave direct callback and root collection sites intact. Update the README and rule KDoc for this increment.

**Accept when** the inventory's list and pair report exactly `handlers` and `pair`. Private, local, size-only and erased results stay quiet. Multiple mutable positions share one finding. Default-mode sites stay unchanged in this increment.

### 5. Complete signature inspection and site selection

Apply the walker to properties, nonstandard delegates, constructor properties, receivers, context and value parameters, and results in both modes. Include substituted star bounds and aliases. Key visits by semantic type on the current path. Preserve distinct positions for repeated arguments. Subtract positions already reported or accepted at a more specific site before using the declaration name.

**Accept when** direct callbacks, explicit types and standard `lazy` keep their precise sites. An inferred nonstandard delegate exposes its property type without proving identity. Cover the core inventory's six remaining callback signature cases, the reference-result case in `CallbackFlowRegressionTest` and both `SequenceCallbackReviewTest` cases. Widening to `Any` removes the erased position. Empty and populated registries with identical signatures agree.

### 6. Separate candidate sites from coverage

Record type, location, scope and suppression for each candidate during traversal. Distinguish accepted bindings from hidden expressions. Emit in source order after traversal, keeping the old coverage decision behind a single adapter until PR 9.

**Accept when** finding tuples (rule ID, range, message) match the previous PR on enabled fixtures. Rule aliases, multiple instances, file suppression, suppressed casts and hidden initializers retain their different effects. A second file cannot see the first file's facts.

### 7. Describe value relationships once

Replace the independent upward and downward decisions in `CollectionValueFlow` with one description per resolved expression. Derive result owners and possible sources from it. Represent alternatives, receiver views, copies, skipped callbacks, opaque results and paths yielding no collection explicitly.

**Accept when** mixed and fully covered `run`, `let` and `with` cases from the core inventory differ at the first eligible call. Test a view versus a copy, an empty fold, a custom inline helper, a getter versus its backing field, and a same-name builder. Preserve beta expectations for smart casts, generic reads and iteration.

### 8. Prove coverage on a file-local graph

Build a worklist solver independently of detekt. Seed it with reported or accepted bindings. Propagate coverage only after all producing alternatives are proven. Unknown inputs prevent proof. A visible eligible call can cover downstream uses only after its own site is selected. Group recursive dependencies and treat unproven back-references as unknown. Compare against the existing adapter in tests before switching production.

**Accept when** pure graph tests cover diamonds, mixed alternatives, self and mutual cycles, reversed insertion order and hidden sites. A cycle cannot suppress all its own candidates. Count node and edge processing on shared graphs and assert a linear bound for propagation. Production output stays unchanged.

### 9. Switch reporting and remove recursive queries

Use the graph result in the rule. Remove the adapter, `CoverageQueries`, its cache and obsolete recursive paths. Change the active recursive getter test in this PR. Adapt the core intersection, 40-level shared graph and cyclic generic-read cases.

**Accept when** the recursive getter reports the factory and first visible `also` at depths 1, 2 and 28 in both orders. The acyclic control reports only the factory. Repeated runs and cache warm-up agree. Document every other change to enabled expectations individually.

### 10. Verify cost and consumer behavior

Port the remaining eight budget fixtures. Keep the original limits for 4,800 aliases, 2,000 declarations, the shared helper tree, three wide receiver cases and two reordered zip cases. Pair timeouts with work counts. Exercise the packaged rule in TestKit with an exposed callback, erased control, suppressed binding and recursive use. Update migration guidance and reconcile the inventory with replacement test names.

The workload tests compile each complete snippet with error checking before starting the file-visit timer. The 5, 10 and 45 second limits measure the rule's work. Compare classification and expression counts against input size, and require equal counts at small and maximum sequence bounds. The solver tests separately count propagation over shared dependencies. Two default-mode checks also measure builder resolution. Adding non-collection calls inside five nested lambdas must require zero builder lookups. Repeated mutable calls in one builder must share the lookup, and each file visit starts fresh.

**Accept when** all 23 Support rows map to enabled checks. The 12 deferred cases have no new identity guarantees. No runtime simulation from the 226 dropped cases is required. Large numeric bounds including `Int.MAX_VALUE` add no analysis work. The full CI command passes.

```sh
./gradlew assemble test functionalTest detektMain jacocoTestReport dokkaGenerate -Pcompile-test-snippets
```
