# AvoidMutableCollections retired test decisions

The [behavioral spec](avoid-mutable-collections.md) defines the target. This inventory covers the 260 unit tests and one Gradle consumer test that were disabled at [4311a35](https://github.com/hbmartin/hbmartin-detekt-rules/tree/4311a351cfda0a8f9d90778d91a55a7f34029e65). They have since been deleted. Each link below opens the original test at that commit. Each method counts once, even when it contains many snippets. Deleted [K1 fixtures](flow-analysis-restoration.md) are outside this count.

- **Support** the named behavior in the refactor. For mixed tests, keep the specified inputs and controls and replace assertions about runtime behavior. Do not restore a test unchanged unless all of its assertions match the spec.
- **Defer** a bounded precision improvement. Keep the example for later evaluation. Until then, the rule may report another use. Revisit only with a concrete consumer example, an unambiguous source relationship and a work bound.
- **Drop** the historical assertion from the compatibility target. The ordinary type and origin rules still apply to the snippet.

The dividing line is observable in the signature. With `allowPrivate = true` and `allowLocal = true`, two functions returning `Registry<(MutableList<Int>) -> Unit>` both expose a mutable callback input, even if one never registers a callback. A function returning only the registry's size exposes no such input. A check that predicts which parameter was stored tests a different behavior.

## Decisions by suite

| Test suite | Support | Defer | Drop | Total |
| --- | ---: | ---: | ---: | ---: |
| [AvoidMutableCollectionsTest](#avoidmutablecollectionstest) | 12 | 12 | 13 | 37 |
| [CallbackCollectionReviewTest](#callbackcollectionreviewtest) | 0 | 0 | 20 | 20 |
| [CallbackExposureReviewTest](#callbackexposurereviewtest) | 0 | 0 | 20 | 20 |
| [CallbackFlowRegressionTest](#callbackflowregressiontest) | 3 | 0 | 23 | 26 |
| [CallbackPublicationReviewTest](#callbackpublicationreviewtest) | 0 | 0 | 7 | 7 |
| [CallbackRetentionRegressionTest](#callbackretentionregressiontest) | 0 | 0 | 21 | 21 |
| [CallbackScheduleRegressionTest](#callbackscheduleregressiontest) | 0 | 0 | 4 | 4 |
| [ReceiverConstructionFollowupTest](#receiverconstructionfollowuptest) | 4 | 0 | 101 | 105 |
| [SequenceCallbackReviewTest](#sequencecallbackreviewtest) | 2 | 0 | 14 | 16 |
| [SequenceWindowOriginTest](#sequencewindoworigintest) | 0 | 0 | 1 | 1 |
| [SequenceZipPhaseReviewTest](#sequencezipphasereviewtest) | 2 | 0 | 1 | 3 |
| [PluginFunctionalTest](#pluginfunctionaltest) | 0 | 0 | 1 | 1 |
| **Total** | 23 | 12 | 226 | 261 |

## Enabled replacements

Each Support row links to its enabled check. The original fixture stays in the snapshot so its other assertions remain available for review. The smart-cast and generic-read control, [reports uses that only flow analysis could cover again](../src/test/kotlin/me/haroldmartin/detektrules/AvoidMutableCollectionsTest.kt), still requires separate findings for unproven origins. The recursive getter check, [recursive getter keeps the first visible receiver call at every depth and in either order](../src/test/kotlin/me/haroldmartin/detektrules/AvoidMutableCollectionsTest.kt), requires the factory and first eligible forwarding call at depths 1, 2 and 28. Both controls are outside the 261 retired methods.

## Method decisions

The tables identify what to keep or reconsider. Expand the dropped groups to look up individual methods. Links to methods are pinned to the review snapshot.

### AvoidMutableCollectionsTest

Use the method decisions below. A generic argument in a signature is evidence about a type. It does not establish which value a later read returns.

| Decision | Test | Scope of decision |
| --- | --- | --- |
| Support | [reports uses whose scope call can return an unreported collection](https://github.com/hbmartin/hbmartin-detekt-rules/blob/4311a351cfda0a8f9d90778d91a55a7f34029e65/src/test/kotlin/me/haroldmartin/detektrules/AvoidMutableCollectionsTest.kt#L2245) | Keep mixed versus covered branches in run, let and with. Split off Box projection and reassignment history. Check the first eligible call. [Enabled check · all returning branches must be covered for run let and with](../src/test/kotlin/me/haroldmartin/detektrules/AvoidMutableCollectionsContractTest.kt) |
| Support | [classifies mutable smart-cast intersections with anonymous classifiers](https://github.com/hbmartin/hbmartin-detekt-rules/blob/4311a351cfda0a8f9d90778d91a55a7f34029e65/src/test/kotlin/me/haroldmartin/detektrules/AvoidMutableCollectionsTest.kt#L2314) | Keep intersection and subtype classification. Allow a separate use after a smart cast. [Enabled check · intersections and subtypes qualify independently of smart cast origins](../src/test/kotlin/me/haroldmartin/detektrules/CollectionOriginTest.kt) |
| Support | [checks chained generic reads within the file visit budget](https://github.com/hbmartin/hbmartin-detekt-rules/blob/4311a351cfda0a8f9d90778d91a55a7f34029e65/src/test/kotlin/me/haroldmartin/detektrules/AvoidMutableCollectionsTest.kt#L2348) | Keep the 40-level shared graph and 10 s guard. Replace the alternating-depth expectation with bounded, deterministic findings. [Enabled check · shared generic reads stay bounded and identity remains unknown](../src/test/kotlin/me/haroldmartin/detektrules/CollectionOriginTest.kt) |
| Support | [reports the same uses in either order of cyclic generic reads](https://github.com/hbmartin/hbmartin-detekt-rules/blob/4311a351cfda0a8f9d90778d91a55a7f34029e65/src/test/kotlin/me/haroldmartin/detektrules/AvoidMutableCollectionsTest.kt#L2373) | Compare findings by declaration and relative site in both orders. Do not prescribe the 1.x cutoffs. [Enabled check · cyclic generic results agree in both declaration orders](../src/test/kotlin/me/haroldmartin/detektrules/CollectionOriginTest.kt) |
| Support | [reports lambda signatures exposed through calls and containers](https://github.com/hbmartin/hbmartin-detekt-rules/blob/4311a351cfda0a8f9d90778d91a55a7f34029e65/src/test/kotlin/me/haroldmartin/detektrules/AvoidMutableCollectionsTest.kt#L3014) | Keep handlers and pair as positives, hidden and counted as negatives. Assert the two declaration names. [Enabled check · reports the list and pair that expose callback inputs on the function names](../src/test/kotlin/me/haroldmartin/detektrules/AvoidMutableCollectionsContractTest.kt) |
| Support | [reports only mutable parameter slots that actually reach the public result](https://github.com/hbmartin/hbmartin-detekt-rules/blob/4311a351cfda0a8f9d90778d91a55a7f34029e65/src/test/kotlin/me/haroldmartin/detektrules/AvoidMutableCollectionsTest.kt#L3033) | Keep retained slots, including pairs, maps and generic containers. Ignore discarded or erased slots. Check API sites instead of requiring parameter names. [Enabled check · retained and erased slots](../src/test/kotlin/me/haroldmartin/detektrules/CollectionSignatureTest.kt) |
| Support | [reports callbacks a public result exposes through calls the walk cannot follow](https://github.com/hbmartin/hbmartin-detekt-rules/blob/4311a351cfda0a8f9d90778d91a55a7f34029e65/src/test/kotlin/me/haroldmartin/detektrules/AvoidMutableCollectionsTest.kt#L3069) | Keep mapped, memo, firstOf, plus, built and discarded. Exclude counted and hidden. One inferred site suffices for both plus operands. [Enabled check · opaque calls and containers](../src/test/kotlin/me/haroldmartin/detektrules/CollectionSignatureTest.kt) |
| Support | [reports exposed callback slots after forwarding and widening](https://github.com/hbmartin/hbmartin-detekt-rules/blob/4311a351cfda0a8f9d90778d91a55a7f34029e65/src/test/kotlin/me/haroldmartin/detektrules/AvoidMutableCollectionsTest.kt#L3093) | Keep forwarded and widened signature positions. Erasing the only mutable result to Any removes its exposure. [Enabled check · forwarding and widening](../src/test/kotlin/me/haroldmartin/detektrules/CollectionSignatureTest.kt) |
| Support | [reports callbacks a destructured let returns or an apply lambda stores on its receiver](https://github.com/hbmartin/hbmartin-detekt-rules/blob/4311a351cfda0a8f9d90778d91a55a7f34029e65/src/test/kotlin/me/haroldmartin/detektrules/AvoidMutableCollectionsTest.kt#L3123) | Keep destructured results and discarded inputs. For Registry results check the exposed type even without a registration. [Enabled check · destructured and empty registries](../src/test/kotlin/me/haroldmartin/detektrules/CollectionSignatureTest.kt) |
| Support | [reports callbacks a scope block passes on through calls, aliases, and casts](https://github.com/hbmartin/hbmartin-detekt-rules/blob/4311a351cfda0a8f9d90778d91a55a7f34029e65/src/test/kotlin/me/haroldmartin/detektrules/AvoidMutableCollectionsTest.kt#L3162) | Keep the returned types through calls, aliases and casts. Include separate and unused when they expose a mutable callback. Drop the writer list. [Enabled check · registries independent of writes](../src/test/kotlin/me/haroldmartin/detektrules/CollectionSignatureTest.kt) |
| Support | [tracks results and stores in destructured let independently of reads](https://github.com/hbmartin/hbmartin-detekt-rules/blob/4311a351cfda0a8f9d90778d91a55a7f34029e65/src/test/kotlin/me/haroldmartin/detektrules/AvoidMutableCollectionsTest.kt#L3302) | Keep the returned branches and labeled result. A condition or finally read adds no exposure. Ignore the timing of stores. [Enabled check · returned branches and labeled results](../src/test/kotlin/me/haroldmartin/detektrules/CollectionSignatureTest.kt) |
| Support | [checks callback alias chains within the file visit budget](https://github.com/hbmartin/hbmartin-detekt-rules/blob/4311a351cfda0a8f9d90778d91a55a7f34029e65/src/test/kotlin/me/haroldmartin/detektrules/AvoidMutableCollectionsTest.kt#L3545) | Keep the 4,800 aliases and 10 s guard. Check the public callback result without selecting an originating parameter. [Enabled check · callback alias budget](../src/test/kotlin/me/haroldmartin/detektrules/CollectionBudgetTest.kt) |
| Defer | [later uses of an indirect delegate require a reportable source](https://github.com/hbmartin/hbmartin-detekt-rules/blob/4311a351cfda0a8f9d90778d91a55a7f34029e65/src/test/kotlin/me/haroldmartin/detektrules/AvoidMutableCollectionsTest.kt#L1501) | Consider stable aliases of standard Lazy. Check the exposed property now even when the delegate is opaque. |
| Defer | [does not report later uses of a delegate built from a reported value or type](https://github.com/hbmartin/hbmartin-detekt-rules/blob/4311a351cfda0a8f9d90778d91a55a7f34029e65/src/test/kotlin/me/haroldmartin/detektrules/AvoidMutableCollectionsTest.kt#L1527) | Evaluate lazyOf and other resolved standard delegates individually. Never assume a custom getter returns its seed. |
| Defer | [reports delegate uses with unrelated arguments or uncovered branches](https://github.com/hbmartin/hbmartin-detekt-rules/blob/4311a351cfda0a8f9d90778d91a55a7f34029e65/src/test/kotlin/me/haroldmartin/detektrules/AvoidMutableCollectionsTest.kt#L1562) | Revisit finite alternatives of standard delegates. An unrelated argument cannot cover a read today. |
| Defer | [does not report smart-cast or type argument values again](https://github.com/hbmartin/hbmartin-detekt-rules/blob/4311a351cfda0a8f9d90778d91a55a7f34029e65/src/test/kotlin/me/haroldmartin/detektrules/AvoidMutableCollectionsTest.kt#L1608) | Split simple stable guards from Box and Pair reads. Both can produce another warning today. |
| Defer | [reports a smart-cast use when its only type reference is in a private contract](https://github.com/hbmartin/hbmartin-detekt-rules/blob/4311a351cfda0a8f9d90778d91a55a7f34029e65/src/test/kotlin/me/haroldmartin/detektrules/AvoidMutableCollectionsTest.kt#L1649) | Consider local guard deduplication. A private contract alone cannot cover an exposed use. |
| Defer | [does not report a use smart-cast by any reportable check in its declaration](https://github.com/hbmartin/hbmartin-detekt-rules/blob/4311a351cfda0a8f9d90778d91a55a7f34029e65/src/test/kotlin/me/haroldmartin/detektrules/AvoidMutableCollectionsTest.kt#L1670) | Consider a direct stable condition and its guarded expression only. Leave whole-body dominance out. |
| Defer | [reports generic collection uses unless the matching constructor argument reports](https://github.com/hbmartin/hbmartin-detekt-rules/blob/4311a351cfda0a8f9d90778d91a55a7f34029e65/src/test/kotlin/me/haroldmartin/detektrules/AvoidMutableCollectionsTest.kt#L2081) | Consider matching a resolved constructor parameter to a final property. Named arguments must map by symbol. |
| Defer | [does not report generic reads whose source or type argument reports](https://github.com/hbmartin/hbmartin-detekt-rules/blob/4311a351cfda0a8f9d90778d91a55a7f34029e65/src/test/kotlin/me/haroldmartin/detektrules/AvoidMutableCollectionsTest.kt#L2105) | Consider one stable property projection or Pair or Triple component. Keep arbitrary calls opaque. |
| Defer | [requires a matching reported source for generic iteration and pair reads](https://github.com/hbmartin/hbmartin-detekt-rules/blob/4311a351cfda0a8f9d90778d91a55a7f34029e65/src/test/kotlin/me/haroldmartin/detektrules/AvoidMutableCollectionsTest.kt#L2136) | Consider statically known element sources and pair slots. Do not infer an element from an unrelated extension. |
| Defer | [does not report generic reads of elements from a typed iterated collection](https://github.com/hbmartin/hbmartin-detekt-rules/blob/4311a351cfda0a8f9d90778d91a55a7f34029e65/src/test/kotlin/me/haroldmartin/detektrules/AvoidMutableCollectionsTest.kt#L2175) | Consider projecting declared element types into standard iteration without replaying elements. |
| Defer | [uses written map entry types only for standard iteration](https://github.com/hbmartin/hbmartin-detekt-rules/blob/4311a351cfda0a8f9d90778d91a55a7f34029e65/src/test/kotlin/me/haroldmartin/detektrules/AvoidMutableCollectionsTest.kt#L2197) | Require a resolved standard iterator before using a map entry projection. A custom iterator stays opaque. |
| Defer | [does not report generic reads whose argument a reported scope call supplied](https://github.com/hbmartin/hbmartin-detekt-rules/blob/4311a351cfda0a8f9d90778d91a55a7f34029e65/src/test/kotlin/me/haroldmartin/detektrules/AvoidMutableCollectionsTest.kt#L2224) | Consider forwarding a covered call through one verified constructor slot. |
| Drop | [reports smart casts when earlier checks cover a previous value](https://github.com/hbmartin/hbmartin-detekt-rules/blob/4311a351cfda0a8f9d90778d91a55a7f34029e65/src/test/kotlin/me/haroldmartin/detektrules/AvoidMutableCollectionsTest.kt#L1723) | Drop tracking of reaching writes across branches and loops. An old check cannot cover a reassigned value. |
| Drop | [does not report smart casts that a condition guards after reassignment](https://github.com/hbmartin/hbmartin-detekt-rules/blob/4311a351cfda0a8f9d90778d91a55a7f34029e65/src/test/kotlin/me/haroldmartin/detektrules/AvoidMutableCollectionsTest.kt#L1764) | Drop path-specific proofs after assignments and jumps. |
| Drop | [reports mutable uses when control flow can bypass a short-circuit guard](https://github.com/hbmartin/hbmartin-detekt-rules/blob/4311a351cfda0a8f9d90778d91a55a7f34029e65/src/test/kotlin/me/haroldmartin/detektrules/AvoidMutableCollectionsTest.kt#L1842) | Drop short-circuit, exception and cleanup path reconstruction. |
| Drop | [does not report uses after a try that always ran the check](https://github.com/hbmartin/hbmartin-detekt-rules/blob/4311a351cfda0a8f9d90778d91a55a7f34029e65/src/test/kotlin/me/haroldmartin/detektrules/AvoidMutableCollectionsTest.kt#L1879) | Drop proof that a check ran along every try or finally path. |
| Drop | [does not report uses after a safe call whose null result jumps away](https://github.com/hbmartin/hbmartin-detekt-rules/blob/4311a351cfda0a8f9d90778d91a55a7f34029e65/src/test/kotlin/me/haroldmartin/detektrules/AvoidMutableCollectionsTest.kt#L1954) | Drop control-flow proofs through null jumps and Elvis exits. |
| Drop | [does not report smart casts in lambdas unless a write can come between the check and the use](https://github.com/hbmartin/hbmartin-detekt-rules/blob/4311a351cfda0a8f9d90778d91a55a7f34029e65/src/test/kotlin/me/haroldmartin/detektrules/AvoidMutableCollectionsTest.kt#L1990) | Drop write scheduling between a guard and a captured read. |
| Drop | [does not report smart casts after reassigning a reported value](https://github.com/hbmartin/hbmartin-detekt-rules/blob/4311a351cfda0a8f9d90778d91a55a7f34029e65/src/test/kotlin/me/haroldmartin/detektrules/AvoidMutableCollectionsTest.kt#L2037) | Drop reconstruction of assignment history to remove findings. |
| Drop | [reports stores on the exposed receiver without confusing reads or other instances with stores](https://github.com/hbmartin/hbmartin-detekt-rules/blob/4311a351cfda0a8f9d90778d91a55a7f34029e65/src/test/kotlin/me/haroldmartin/detektrules/AvoidMutableCollectionsTest.kt#L3234) | Drop per-instance store tracking through helpers and scope receivers. |
| Drop | [checks scope blocks that invoke function values](https://github.com/hbmartin/hbmartin-detekt-rules/blob/4311a351cfda0a8f9d90778d91a55a7f34029e65/src/test/kotlin/me/haroldmartin/detektrules/AvoidMutableCollectionsTest.kt#L3344) | Drop deciding which function value ran or stored a callback. Check the return type of invokedLet independently. |
| Drop | [reports callbacks a scope block stores from nested code, references, indexes, and objects](https://github.com/hbmartin/hbmartin-detekt-rules/blob/4311a351cfda0a8f9d90778d91a55a7f34029e65/src/test/kotlin/me/haroldmartin/detektrules/AvoidMutableCollectionsTest.kt#L3378) | Drop effect tracking through nested calls, loops, references, objects and indexed writes. |
| Drop | [reports callbacks stored through outer aliases, object qualifiers, and container mutators](https://github.com/hbmartin/hbmartin-detekt-rules/blob/4311a351cfda0a8f9d90778d91a55a7f34029e65/src/test/kotlin/me/haroldmartin/detektrules/AvoidMutableCollectionsTest.kt#L3434) | Drop alias-sensitive tracking of collection and container mutations. |
| Drop | [reports a callback local that a later scope block stores on the result](https://github.com/hbmartin/hbmartin-detekt-rules/blob/4311a351cfda0a8f9d90778d91a55a7f34029e65/src/test/kotlin/me/haroldmartin/detektrules/AvoidMutableCollectionsTest.kt#L3489) | Drop the distinction between storing and printing a callback when both return the same registry type. |
| Drop | [does not treat an elvis fallback or a store on a reassigned receiver as a store on the result](https://github.com/hbmartin/hbmartin-detekt-rules/blob/4311a351cfda0a8f9d90778d91a55a7f34029e65/src/test/kotlin/me/haroldmartin/detektrules/AvoidMutableCollectionsTest.kt#L3513) | Drop identity tracking across reassignment and conditional writes. The exposed registry types agree. |

### CallbackCollectionReviewTest

Drop tracking of collection contents, insertion and removal order, destination writes, runtime equality and callback selection. Preserve ordinary copy versus view behavior in the rule's direct expression tests.

<details>
<summary>Drop (20 methods)</summary>

- [uses contents after helper calls indexed insertions and materialization](https://github.com/hbmartin/hbmartin-detekt-rules/blob/4311a351cfda0a8f9d90778d91a55a7f34029e65/src/test/kotlin/me/haroldmartin/detektrules/CallbackCollectionReviewTest.kt#L16)
- [widens uncertain positions but preserves exact order](https://github.com/hbmartin/hbmartin-detekt-rules/blob/4311a351cfda0a8f9d90778d91a55a7f34029e65/src/test/kotlin/me/haroldmartin/detektrules/CallbackCollectionReviewTest.kt#L94)
- [consumes sequence plusAssign and allows both orders from an opaque sort](https://github.com/hbmartin/hbmartin-detekt-rules/blob/4311a351cfda0a8f9d90778d91a55a7f34029e65/src/test/kotlin/me/haroldmartin/detektrules/CallbackCollectionReviewTest.kt#L153)
- [keeps a materialized copy independent and sees later additions to the stored copy](https://github.com/hbmartin/hbmartin-detekt-rules/blob/4311a351cfda0a8f9d90778d91a55a7f34029e65/src/test/kotlin/me/haroldmartin/detektrules/CallbackCollectionReviewTest.kt#L174)
- [follows collection results aliases views and destination arguments](https://github.com/hbmartin/hbmartin-detekt-rules/blob/4311a351cfda0a8f9d90778d91a55a7f34029e65/src/test/kotlin/me/haroldmartin/detektrules/CallbackCollectionReviewTest.kt#L190)
- [preserves independent copy mutations and follows the caller after publication](https://github.com/hbmartin/hbmartin-detekt-rules/blob/4311a351cfda0a8f9d90778d91a55a7f34029e65/src/test/kotlin/me/haroldmartin/detektrules/CallbackCollectionReviewTest.kt#L249)
- [uses array writes reversals and set uniqueness before take](https://github.com/hbmartin/hbmartin-detekt-rules/blob/4311a351cfda0a8f9d90778d91a55a7f34029e65/src/test/kotlin/me/haroldmartin/detektrules/CallbackCollectionReviewTest.kt#L276)
- [runs eager sequence removals retention and map insertion](https://github.com/hbmartin/hbmartin-detekt-rules/blob/4311a351cfda0a8f9d90778d91a55a7f34029e65/src/test/kotlin/me/haroldmartin/detektrules/CallbackCollectionReviewTest.kt#L303)
- [does not replay an eager sequence concatenation when reading its result](https://github.com/hbmartin/hbmartin-detekt-rules/blob/4311a351cfda0a8f9d90778d91a55a7f34029e65/src/test/kotlin/me/haroldmartin/detektrules/CallbackCollectionReviewTest.kt#L319)
- [reads both eager concatenation operands at the copy site](https://github.com/hbmartin/hbmartin-detekt-rules/blob/4311a351cfda0a8f9d90778d91a55a7f34029e65/src/test/kotlin/me/haroldmartin/detektrules/CallbackCollectionReviewTest.kt#L333)
- [carries view identity through scope receivers and destination calls](https://github.com/hbmartin/hbmartin-detekt-rules/blob/4311a351cfda0a8f9d90778d91a55a7f34029e65/src/test/kotlin/me/haroldmartin/detektrules/CallbackCollectionReviewTest.kt#L358)
- [shares filtered mapped and returned destination values](https://github.com/hbmartin/hbmartin-detekt-rules/blob/4311a351cfda0a8f9d90778d91a55a7f34029e65/src/test/kotlin/me/haroldmartin/detektrules/CallbackCollectionReviewTest.kt#L393)
- [keeps a destination's source callbacks through an unknown mapper](https://github.com/hbmartin/hbmartin-detekt-rules/blob/4311a351cfda0a8f9d90778d91a55a7f34029e65/src/test/kotlin/me/haroldmartin/detektrules/CallbackCollectionReviewTest.kt#L427)
- [retains only the opaque mapper's reachable inputs](https://github.com/hbmartin/hbmartin-detekt-rules/blob/4311a351cfda0a8f9d90778d91a55a7f34029e65/src/test/kotlin/me/haroldmartin/detektrules/CallbackCollectionReviewTest.kt#L452)
- [eager writes retain emitted callbacks and consume observers synchronously](https://github.com/hbmartin/hbmartin-detekt-rules/blob/4311a351cfda0a8f9d90778d91a55a7f34029e65/src/test/kotlin/me/haroldmartin/detektrules/CallbackCollectionReviewTest.kt#L505)
- [does not restore a cleared writer when an unknown element is added](https://github.com/hbmartin/hbmartin-detekt-rules/blob/4311a351cfda0a8f9d90778d91a55a7f34029e65/src/test/kotlin/me/haroldmartin/detektrules/CallbackCollectionReviewTest.kt#L555)
- [keeps callbacks with no recorded origin in call results and destinations](https://github.com/hbmartin/hbmartin-detekt-rules/blob/4311a351cfda0a8f9d90778d91a55a7f34029e65/src/test/kotlin/me/haroldmartin/detektrules/CallbackCollectionReviewTest.kt#L603)
- [keeps unique set positions through destination writes and removal](https://github.com/hbmartin/hbmartin-detekt-rules/blob/4311a351cfda0a8f9d90778d91a55a7f34029e65/src/test/kotlin/me/haroldmartin/detektrules/CallbackCollectionReviewTest.kt#L634)
- [binds mapper inputs from explicit and implicit destination receivers](https://github.com/hbmartin/hbmartin-detekt-rules/blob/4311a351cfda0a8f9d90778d91a55a7f34029e65/src/test/kotlin/me/haroldmartin/detektrules/CallbackCollectionReviewTest.kt#L652)
- [deduplicates destination constants with runtime equality](https://github.com/hbmartin/hbmartin-detekt-rules/blob/4311a351cfda0a8f9d90778d91a55a7f34029e65/src/test/kotlin/me/haroldmartin/detektrules/CallbackCollectionReviewTest.kt#L674)

</details>

### CallbackExposureReviewTest

Drop execution of hooks, inherited overrides, default arguments, references and delegated state. Even the generic substitution cases here assert which implementation runs. Test substitution on the exposed signature directly.

<details>
<summary>Drop (20 methods)</summary>

- [follows stored callable values and delegated state without relying on their wrappers](https://github.com/hbmartin/hbmartin-detekt-rules/blob/4311a351cfda0a8f9d90778d91a55a7f34029e65/src/test/kotlin/me/haroldmartin/detektrules/CallbackExposureReviewTest.kt#L16)
- [follows a protected hook called by an inherited public method](https://github.com/hbmartin/hbmartin-detekt-rules/blob/4311a351cfda0a8f9d90778d91a55a7f34029e65/src/test/kotlin/me/haroldmartin/detektrules/CallbackExposureReviewTest.kt#L87)
- [follows only the effective hook calls of an exposed object](https://github.com/hbmartin/hbmartin-detekt-rules/blob/4311a351cfda0a8f9d90778d91a55a7f34029e65/src/test/kotlin/me/haroldmartin/detektrules/CallbackExposureReviewTest.kt#L106)
- [an empty override hides its inherited protected hook](https://github.com/hbmartin/hbmartin-detekt-rules/blob/4311a351cfda0a8f9d90778d91a55a7f34029e65/src/test/kotlin/me/haroldmartin/detektrules/CallbackExposureReviewTest.kt#L139)
- [follows invoked hook helpers and skips empty traversals and distinct receivers](https://github.com/hbmartin/hbmartin-detekt-rules/blob/4311a351cfda0a8f9d90778d91a55a7f34029e65/src/test/kotlin/me/haroldmartin/detektrules/CallbackExposureReviewTest.kt#L162)
- [follows scheduled receivers and skips callbacks a known callee discards](https://github.com/hbmartin/hbmartin-detekt-rules/blob/4311a351cfda0a8f9d90778d91a55a7f34029e65/src/test/kotlin/me/haroldmartin/detektrules/CallbackExposureReviewTest.kt#L211)
- [honors only defaults used by a callback call](https://github.com/hbmartin/hbmartin-detekt-rules/blob/4311a351cfda0a8f9d90778d91a55a7f34029e65/src/test/kotlin/me/haroldmartin/detektrules/CallbackExposureReviewTest.kt#L253)
- [dispatches property callbacks on the instance that supplied the value](https://github.com/hbmartin/hbmartin-detekt-rules/blob/4311a351cfda0a8f9d90778d91a55a7f34029e65/src/test/kotlin/me/haroldmartin/detektrules/CallbackExposureReviewTest.kt#L289)
- [follows the receiver of property callbacks in other receiver scopes](https://github.com/hbmartin/hbmartin-detekt-rules/blob/4311a351cfda0a8f9d90778d91a55a7f34029e65/src/test/kotlin/me/haroldmartin/detektrules/CallbackExposureReviewTest.kt#L326)
- [runs a member scope helper's block on the helper's own receiver](https://github.com/hbmartin/hbmartin-detekt-rules/blob/4311a351cfda0a8f9d90778d91a55a7f34029e65/src/test/kotlin/me/haroldmartin/detektrules/CallbackExposureReviewTest.kt#L376)
- [compares inherited parameter aliases with substituted types](https://github.com/hbmartin/hbmartin-detekt-rules/blob/4311a351cfda0a8f9d90778d91a55a7f34029e65/src/test/kotlin/me/haroldmartin/detektrules/CallbackExposureReviewTest.kt#L414)
- [substitutes the exposed generic type for unknown callback elements](https://github.com/hbmartin/hbmartin-detekt-rules/blob/4311a351cfda0a8f9d90778d91a55a7f34029e65/src/test/kotlin/me/haroldmartin/detektrules/CallbackExposureReviewTest.kt#L440)
- [follows eager and invoked default values while skipping unused defaults](https://github.com/hbmartin/hbmartin-detekt-rules/blob/4311a351cfda0a8f9d90778d91a55a7f34029e65/src/test/kotlin/me/haroldmartin/detektrules/CallbackExposureReviewTest.kt#L466)
- [resolves an unbound hook reference from its supplied receiver](https://github.com/hbmartin/hbmartin-detekt-rules/blob/4311a351cfda0a8f9d90778d91a55a7f34029e65/src/test/kotlin/me/haroldmartin/detektrules/CallbackExposureReviewTest.kt#L507)
- [resolves an unbound predicate reference from its supplied receiver](https://github.com/hbmartin/hbmartin-detekt-rules/blob/4311a351cfda0a8f9d90778d91a55a7f34029e65/src/test/kotlin/me/haroldmartin/detektrules/CallbackExposureReviewTest.kt#L557)
- [keeps an unbound zip receiver distinct from its value arguments](https://github.com/hbmartin/hbmartin-detekt-rules/blob/4311a351cfda0a8f9d90778d91a55a7f34029e65/src/test/kotlin/me/haroldmartin/detektrules/CallbackExposureReviewTest.kt#L587)
- [checks an unbound fold receiver as its accumulator, not its element](https://github.com/hbmartin/hbmartin-detekt-rules/blob/4311a351cfda0a8f9d90778d91a55a7f34029e65/src/test/kotlin/me/haroldmartin/detektrules/CallbackExposureReviewTest.kt#L639)
- [tracks adapted reference defaults and replaces recursive default aliases](https://github.com/hbmartin/hbmartin-detekt-rules/blob/4311a351cfda0a8f9d90778d91a55a7f34029e65/src/test/kotlin/me/haroldmartin/detektrules/CallbackExposureReviewTest.kt#L693)
- [widens inner class receivers without replacing the enclosing capture](https://github.com/hbmartin/hbmartin-detekt-rules/blob/4311a351cfda0a8f9d90778d91a55a7f34029e65/src/test/kotlin/me/haroldmartin/detektrules/CallbackExposureReviewTest.kt#L737)
- [retains the collection property receiver across element and alias lookups](https://github.com/hbmartin/hbmartin-detekt-rules/blob/4311a351cfda0a8f9d90778d91a55a7f34029e65/src/test/kotlin/me/haroldmartin/detektrules/CallbackExposureReviewTest.kt#L772)

</details>

### CallbackFlowRegressionTest

Drop predictions about which write reaches a callback, getter or loop. A resolved result type can be checked without reconstructing stores, jumps, continuations or invocation order.

| Decision | Test | Scope of decision |
| --- | --- | --- |
| Support | [indexes many callback declarations within the file visit budget](https://github.com/hbmartin/hbmartin-detekt-rules/blob/4311a351cfda0a8f9d90778d91a55a7f34029e65/src/test/kotlin/me/haroldmartin/detektrules/CallbackFlowRegressionTest.kt#L532) | Keep the 2,000 declarations and 10 s guard. Require one exposed result and no local callback reports. [Enabled check · callback declaration budget](../src/test/kotlin/me/haroldmartin/detektrules/CollectionBudgetTest.kt) |
| Support | [distinguishes reference results from inputs that are only consumed](https://github.com/hbmartin/hbmartin-detekt-rules/blob/4311a351cfda0a8f9d90778d91a55a7f34029e65/src/test/kotlin/me/haroldmartin/detektrules/CallbackFlowRegressionTest.kt#L624) | Compare returned input and result types. A callback used only to transform values adds no exposure. A typed lookup can expose a callback regardless of the key. [Enabled check · bound references and consumed inputs](../src/test/kotlin/me/haroldmartin/detektrules/CollectionSignatureTest.kt) |
| Support | [summarizes shared local callees within the file visit budget](https://github.com/hbmartin/hbmartin-detekt-rules/blob/4311a351cfda0a8f9d90778d91a55a7f34029e65/src/test/kotlin/me/haroldmartin/detektrules/CallbackFlowRegressionTest.kt#L829) | Keep the shared helper tree and 5 s guard. Require a stable exposed result without expanding helper invocations. [Enabled check · shared helper budget](../src/test/kotlin/me/haroldmartin/detektrules/CollectionBudgetTest.kt) |

<details>
<summary>Drop (23 methods)</summary>

- [tracks receiver and callback values at their reads](https://github.com/hbmartin/hbmartin-detekt-rules/blob/4311a351cfda0a8f9d90778d91a55a7f34029e65/src/test/kotlin/me/haroldmartin/detektrules/CallbackFlowRegressionTest.kt#L21)
- [finds callback and result aliases through reachable nested stores](https://github.com/hbmartin/hbmartin-detekt-rules/blob/4311a351cfda0a8f9d90778d91a55a7f34029e65/src/test/kotlin/me/haroldmartin/detektrules/CallbackFlowRegressionTest.kt#L87)
- [distinguishes stored values from lookups discarded results and erased slots](https://github.com/hbmartin/hbmartin-detekt-rules/blob/4311a351cfda0a8f9d90778d91a55a7f34029e65/src/test/kotlin/me/haroldmartin/detektrules/CallbackFlowRegressionTest.kt#L152)
- [checks for both direct and earlier jumps into a do while condition](https://github.com/hbmartin/hbmartin-detekt-rules/blob/4311a351cfda0a8f9d90778d91a55a7f34029e65/src/test/kotlin/me/haroldmartin/detektrules/CallbackFlowRegressionTest.kt#L206)
- [checks run before uses in deferred lambdas getters and around local calls](https://github.com/hbmartin/hbmartin-detekt-rules/blob/4311a351cfda0a8f9d90778d91a55a7f34029e65/src/test/kotlin/me/haroldmartin/detektrules/CallbackFlowRegressionTest.kt#L252)
- [tracks callbacks added by compound assignment](https://github.com/hbmartin/hbmartin-detekt-rules/blob/4311a351cfda0a8f9d90778d91a55a7f34029e65/src/test/kotlin/me/haroldmartin/detektrules/CallbackFlowRegressionTest.kt#L297)
- [follows stores inside lambdas that may run](https://github.com/hbmartin/hbmartin-detekt-rules/blob/4311a351cfda0a8f9d90778d91a55a7f34029e65/src/test/kotlin/me/haroldmartin/detektrules/CallbackFlowRegressionTest.kt#L329)
- [resolves reassigned locals read in deferred lambdas and getters](https://github.com/hbmartin/hbmartin-detekt-rules/blob/4311a351cfda0a8f9d90778d91a55a7f34029e65/src/test/kotlin/me/haroldmartin/detektrules/CallbackFlowRegressionTest.kt#L368)
- [links writes through var fields and top level aliases](https://github.com/hbmartin/hbmartin-detekt-rules/blob/4311a351cfda0a8f9d90778d91a55a7f34029e65/src/test/kotlin/me/haroldmartin/detektrules/CallbackFlowRegressionTest.kt#L430)
- [forwards stdlib references and stores](https://github.com/hbmartin/hbmartin-detekt-rules/blob/4311a351cfda0a8f9d90778d91a55a7f34029e65/src/test/kotlin/me/haroldmartin/detektrules/CallbackFlowRegressionTest.kt#L464)
- [tracks only values stored by JDK map mutations](https://github.com/hbmartin/hbmartin-detekt-rules/blob/4311a351cfda0a8f9d90778d91a55a7f34029e65/src/test/kotlin/me/haroldmartin/detektrules/CallbackFlowRegressionTest.kt#L491)
- [runs only consumed nested sequence stages in element order](https://github.com/hbmartin/hbmartin-detekt-rules/blob/4311a351cfda0a8f9d90778d91a55a7f34029e65/src/test/kotlin/me/haroldmartin/detektrules/CallbackFlowRegressionTest.kt#L548)
- [tracks concrete backed open properties and returned values from Java SAM remappers](https://github.com/hbmartin/hbmartin-detekt-rules/blob/4311a351cfda0a8f9d90778d91a55a7f34029e65/src/test/kotlin/me/haroldmartin/detektrules/CallbackFlowRegressionTest.kt#L657)
- [tracks rewritten and incomplete call targets and compound escapes](https://github.com/hbmartin/hbmartin-detekt-rules/blob/4311a351cfda0a8f9d90778d91a55a7f34029e65/src/test/kotlin/me/haroldmartin/detektrules/CallbackFlowRegressionTest.kt#L714)
- [pairs local call continuations and handles recursive functions](https://github.com/hbmartin/hbmartin-detekt-rules/blob/4311a351cfda0a8f9d90778d91a55a7f34029e65/src/test/kotlin/me/haroldmartin/detektrules/CallbackFlowRegressionTest.kt#L791)
- [treats receiver properties with unknown getters as stored](https://github.com/hbmartin/hbmartin-detekt-rules/blob/4311a351cfda0a8f9d90778d91a55a7f34029e65/src/test/kotlin/me/haroldmartin/detektrules/CallbackFlowRegressionTest.kt#L852)
- [escapes lambdas stored by collection calls and concatenation](https://github.com/hbmartin/hbmartin-detekt-rules/blob/4311a351cfda0a8f9d90778d91a55a7f34029e65/src/test/kotlin/me/haroldmartin/detektrules/CallbackFlowRegressionTest.kt#L876)
- [escapes lambdas unwrapped from a result](https://github.com/hbmartin/hbmartin-detekt-rules/blob/4311a351cfda0a8f9d90778d91a55a7f34029e65/src/test/kotlin/me/haroldmartin/detektrules/CallbackFlowRegressionTest.kt#L903)
- [escapes object literal methods](https://github.com/hbmartin/hbmartin-detekt-rules/blob/4311a351cfda0a8f9d90778d91a55a7f34029e65/src/test/kotlin/me/haroldmartin/detektrules/CallbackFlowRegressionTest.kt#L917)
- [runs lambdas queued in local collections when their elements are invoked](https://github.com/hbmartin/hbmartin-detekt-rules/blob/4311a351cfda0a8f9d90778d91a55a7f34029e65/src/test/kotlin/me/haroldmartin/detektrules/CallbackFlowRegressionTest.kt#L935)
- [consumes sequences in any eager call](https://github.com/hbmartin/hbmartin-detekt-rules/blob/4311a351cfda0a8f9d90778d91a55a7f34029e65/src/test/kotlin/me/haroldmartin/detektrules/CallbackFlowRegressionTest.kt#L962)
- [sees writes from lambdas that escaped before the reader](https://github.com/hbmartin/hbmartin-detekt-rules/blob/4311a351cfda0a8f9d90778d91a55a7f34029e65/src/test/kotlin/me/haroldmartin/detektrules/CallbackFlowRegressionTest.kt#L991)
- [keeps possible external call targets and later function values](https://github.com/hbmartin/hbmartin-detekt-rules/blob/4311a351cfda0a8f9d90778d91a55a7f34029e65/src/test/kotlin/me/haroldmartin/detektrules/CallbackFlowRegressionTest.kt#L1016)

</details>

### CallbackPublicationReviewTest

Drop publication timing, saved writers, snapshots and per-element registration effects. The returned registry type is sufficient evidence of its API.

<details>
<summary>Drop (7 methods)</summary>

- [tracks aliases prior writers transitive registrations and literal branches](https://github.com/hbmartin/hbmartin-detekt-rules/blob/4311a351cfda0a8f9d90778d91a55a7f34029e65/src/test/kotlin/me/haroldmartin/detektrules/CallbackPublicationReviewTest.kt#L16)
- [carries registrations through snapshots packaging and detached overwrites](https://github.com/hbmartin/hbmartin-detekt-rules/blob/4311a351cfda0a8f9d90778d91a55a7f34029e65/src/test/kotlin/me/haroldmartin/detektrules/CallbackPublicationReviewTest.kt#L72)
- [specializes registration effects for each emitted element](https://github.com/hbmartin/hbmartin-detekt-rules/blob/4311a351cfda0a8f9d90778d91a55a7f34029e65/src/test/kotlin/me/haroldmartin/detektrules/CallbackPublicationReviewTest.kt#L132)
- [reads slot effects from synchronous helpers](https://github.com/hbmartin/hbmartin-detekt-rules/blob/4311a351cfda0a8f9d90778d91a55a7f34029e65/src/test/kotlin/me/haroldmartin/detektrules/CallbackPublicationReviewTest.kt#L159)
- [binds accumulator stages to the incoming element](https://github.com/hbmartin/hbmartin-detekt-rules/blob/4311a351cfda0a8f9d90778d91a55a7f34029e65/src/test/kotlin/me/haroldmartin/detektrules/CallbackPublicationReviewTest.kt#L188)
- [reports an empty widened append callback after zip installs its writer](https://github.com/hbmartin/hbmartin-detekt-rules/blob/4311a351cfda0a8f9d90778d91a55a7f34029e65/src/test/kotlin/me/haroldmartin/detektrules/CallbackPublicationReviewTest.kt#L224)
- [stops after the first zip result only for predicate-free first terminals](https://github.com/hbmartin/hbmartin-detekt-rules/blob/4311a351cfda0a8f9d90778d91a55a7f34029e65/src/test/kotlin/me/haroldmartin/detektrules/CallbackPublicationReviewTest.kt#L249)

</details>

### CallbackRetentionRegressionTest

Drop retained writer selection, object escape, accessor effects and deferred execution. A registry with the same signature has the same exposure after a callback is cleared.

<details>
<summary>Drop (21 methods)</summary>

- [consumes real sequence inputs and installs callbacks in iteration order](https://github.com/hbmartin/hbmartin-detekt-rules/blob/4311a351cfda0a8f9d90778d91a55a7f34029e65/src/test/kotlin/me/haroldmartin/detektrules/CallbackRetentionRegressionTest.kt#L16)
- [reads only collection elements that reach consumption](https://github.com/hbmartin/hbmartin-detekt-rules/blob/4311a351cfda0a8f9d90778d91a55a7f34029e65/src/test/kotlin/me/haroldmartin/detektrules/CallbackRetentionRegressionTest.kt#L65)
- [uses exposed object methods delegate values and supplier results](https://github.com/hbmartin/hbmartin-detekt-rules/blob/4311a351cfda0a8f9d90778d91a55a7f34029e65/src/test/kotlin/me/haroldmartin/detektrules/CallbackRetentionRegressionTest.kt#L100)
- [joins earlier callback writes only when the registration can run](https://github.com/hbmartin/hbmartin-detekt-rules/blob/4311a351cfda0a8f9d90778d91a55a7f34029e65/src/test/kotlin/me/haroldmartin/detektrules/CallbackRetentionRegressionTest.kt#L141)
- [retains a live writer across many reader registrations](https://github.com/hbmartin/hbmartin-detekt-rules/blob/4311a351cfda0a8f9d90778d91a55a7f34029e65/src/test/kotlin/me/haroldmartin/detektrules/CallbackRetentionRegressionTest.kt#L188)
- [accounts for a getter that invokes a stored function to clear a callback](https://github.com/hbmartin/hbmartin-detekt-rules/blob/4311a351cfda0a8f9d90778d91a55a7f34029e65/src/test/kotlin/me/haroldmartin/detektrules/CallbackRetentionRegressionTest.kt#L203)
- [accounts for a stored function that clears a callback without publishing its receiver](https://github.com/hbmartin/hbmartin-detekt-rules/blob/4311a351cfda0a8f9d90778d91a55a7f34029e65/src/test/kotlin/me/haroldmartin/detektrules/CallbackRetentionRegressionTest.kt#L228)
- [preserves live callbacks through reflection metadata and dormant closures](https://github.com/hbmartin/hbmartin-detekt-rules/blob/4311a351cfda0a8f9d90778d91a55a7f34029e65/src/test/kotlin/me/haroldmartin/detektrules/CallbackRetentionRegressionTest.kt#L259)
- [accounts for invoking a callback returned by a reflective read](https://github.com/hbmartin/hbmartin-detekt-rules/blob/4311a351cfda0a8f9d90778d91a55a7f34029e65/src/test/kotlin/me/haroldmartin/detektrules/CallbackRetentionRegressionTest.kt#L279)
- [accounts for implicit operators and local callback factories that clear the writer](https://github.com/hbmartin/hbmartin-detekt-rules/blob/4311a351cfda0a8f9d90778d91a55a7f34029e65/src/test/kotlin/me/haroldmartin/detektrules/CallbackRetentionRegressionTest.kt#L295)
- [models a local callback's writes only where the flow schedules it](https://github.com/hbmartin/hbmartin-detekt-rules/blob/4311a351cfda0a8f9d90778d91a55a7f34029e65/src/test/kotlin/me/haroldmartin/detektrules/CallbackRetentionRegressionTest.kt#L309)
- [accounts for factory results behind conditionals, casts, and non-function types](https://github.com/hbmartin/hbmartin-detekt-rules/blob/4311a351cfda0a8f9d90778d91a55a7f34029e65/src/test/kotlin/me/haroldmartin/detektrules/CallbackRetentionRegressionTest.kt#L335)
- [follows reflective collection reads, extension getters, and getters with a failing branch](https://github.com/hbmartin/hbmartin-detekt-rules/blob/4311a351cfda0a8f9d90778d91a55a7f34029e65/src/test/kotlin/me/haroldmartin/detektrules/CallbackRetentionRegressionTest.kt#L349)
- [follows selected callbacks through direct and wrapped invocation](https://github.com/hbmartin/hbmartin-detekt-rules/blob/4311a351cfda0a8f9d90778d91a55a7f34029e65/src/test/kotlin/me/haroldmartin/detektrules/CallbackRetentionRegressionTest.kt#L362)
- [scans selected callbacks the flow cannot resolve as unmodeled](https://github.com/hbmartin/hbmartin-detekt-rules/blob/4311a351cfda0a8f9d90778d91a55a7f34029e65/src/test/kotlin/me/haroldmartin/detektrules/CallbackRetentionRegressionTest.kt#L384)
- [keeps modeled writes precise when a callback target is unknown](https://github.com/hbmartin/hbmartin-detekt-rules/blob/4311a351cfda0a8f9d90778d91a55a7f34029e65/src/test/kotlin/me/haroldmartin/detektrules/CallbackRetentionRegressionTest.kt#L412)
- [matches inline suppliers aliases and captured callbacks to their uses](https://github.com/hbmartin/hbmartin-detekt-rules/blob/4311a351cfda0a8f9d90778d91a55a7f34029e65/src/test/kotlin/me/haroldmartin/detektrules/CallbackRetentionRegressionTest.kt#L431)
- [distinguishes passive reads from accessor execution](https://github.com/hbmartin/hbmartin-detekt-rules/blob/4311a351cfda0a8f9d90778d91a55a7f34029e65/src/test/kotlin/me/haroldmartin/detektrules/CallbackRetentionRegressionTest.kt#L465)
- [analyzes a setter that assigns itself through a local map](https://github.com/hbmartin/hbmartin-detekt-rules/blob/4311a351cfda0a8f9d90778d91a55a7f34029e65/src/test/kotlin/me/haroldmartin/detektrules/CallbackRetentionRegressionTest.kt#L498)
- [keeps diagnostics after passive constructor initialization](https://github.com/hbmartin/hbmartin-detekt-rules/blob/4311a351cfda0a8f9d90778d91a55a7f34029e65/src/test/kotlin/me/haroldmartin/detektrules/CallbackRetentionRegressionTest.kt#L525)
- [keeps a live writer with many dormant aliases and observes an invoked alias](https://github.com/hbmartin/hbmartin-detekt-rules/blob/4311a351cfda0a8f9d90778d91a55a7f34029e65/src/test/kotlin/me/haroldmartin/detektrules/CallbackRetentionRegressionTest.kt#L553)

</details>

### CallbackScheduleRegressionTest

Drop scheduling of emissions, invocations and rewrites. Mutable slots still count in the resolved declaration type.

<details>
<summary>Drop (4 methods)</summary>

- [follows sequence emissions and producer boundaries](https://github.com/hbmartin/hbmartin-detekt-rules/blob/4311a351cfda0a8f9d90778d91a55a7f34029e65/src/test/kotlin/me/haroldmartin/detektrules/CallbackScheduleRegressionTest.kt#L18)
- [keeps indirect writes specific to the invocation](https://github.com/hbmartin/hbmartin-detekt-rules/blob/4311a351cfda0a8f9d90778d91a55a7f34029e65/src/test/kotlin/me/haroldmartin/detektrules/CallbackScheduleRegressionTest.kt#L152)
- [does not treat a revisited exact alias as an unknown callback](https://github.com/hbmartin/hbmartin-detekt-rules/blob/4311a351cfda0a8f9d90778d91a55a7f34029e65/src/test/kotlin/me/haroldmartin/detektrules/CallbackScheduleRegressionTest.kt#L198)
- [projects map values and resolves the effective enum entry getter](https://github.com/hbmartin/hbmartin-detekt-rules/blob/4311a351cfda0a8f9d90778d91a55a7f34029e65/src/test/kotlin/me/haroldmartin/detektrules/CallbackScheduleRegressionTest.kt#L223)

</details>

### ReceiverConstructionFollowupTest

Drop runtime reachability of constructors, reflection, delegates, virtual calls, operators, smart casts and JVM checks. Most cases distinguish which callback ran before a field was cleared. Keep the stress and malformed-code cases identified below.

| Decision | Test | Scope of decision |
| --- | --- | --- |
| Support | [checks wide infix predicates within the file visit budget](https://github.com/hbmartin/hbmartin-detekt-rules/blob/4311a351cfda0a8f9d90778d91a55a7f34029e65/src/test/kotlin/me/haroldmartin/detektrules/ReceiverConstructionFollowupTest.kt#L199) | Keep 800 infix declarations and the 10 s guard. Check the registry signature only. [Enabled check · infix predicate budget](../src/test/kotlin/me/haroldmartin/detektrules/CollectionBudgetTest.kt) |
| Support | [checks many scopes of one registry within the file visit budget](https://github.com/hbmartin/hbmartin-detekt-rules/blob/4311a351cfda0a8f9d90778d91a55a7f34029e65/src/test/kotlin/me/haroldmartin/detektrules/ReceiverConstructionFollowupTest.kt#L223) | Keep 40 checks, shared scopes and the 10 s guard. Expect one exposure per check, independent of which writers run. [Enabled check · shared registry budget](../src/test/kotlin/me/haroldmartin/detektrules/CollectionBudgetTest.kt) |
| Support | [follows values returned by a widely allocated escaped owner within the file visit budget](https://github.com/hbmartin/hbmartin-detekt-rules/blob/4311a351cfda0a8f9d90778d91a55a7f34029e65/src/test/kotlin/me/haroldmartin/detektrules/ReceiverConstructionFollowupTest.kt#L251) | Keep the wide allocation and branch fixture with its 5 s guard. No constructor replay. [Enabled check · wide allocation budget](../src/test/kotlin/me/haroldmartin/detektrules/CollectionBudgetTest.kt) |
| Support | [tolerates a delegated property with no delegate expression](https://github.com/hbmartin/hbmartin-detekt-rules/blob/4311a351cfda0a8f9d90778d91a55a7f34029e65/src/test/kotlin/me/haroldmartin/detektrules/ReceiverConstructionFollowupTest.kt#L1268) | Keep the malformed delegate. Require no crash and an independent positive control. Remove the reachability distinction. [Enabled check · a missing delegate expression does not hide a later mutable type](../src/test/kotlin/me/haroldmartin/detektrules/AvoidMutableCollectionsContractTest.kt) |

<details>
<summary>Drop (101 methods)</summary>

- [keeps callbacks published during reflective construction](https://github.com/hbmartin/hbmartin-detekt-rules/blob/4311a351cfda0a8f9d90778d91a55a7f34029e65/src/test/kotlin/me/haroldmartin/detektrules/ReceiverConstructionFollowupTest.kt#L18)
- [only uses constructor handles in reachable predicate code](https://github.com/hbmartin/hbmartin-detekt-rules/blob/4311a351cfda0a8f9d90778d91a55a7f34029e65/src/test/kotlin/me/haroldmartin/detektrules/ReceiverConstructionFollowupTest.kt#L38)
- [requires reachable calls of local operators and infix functions](https://github.com/hbmartin/hbmartin-detekt-rules/blob/4311a351cfda0a8f9d90778d91a55a7f34029e65/src/test/kotlin/me/haroldmartin/detektrules/ReceiverConstructionFollowupTest.kt#L110)
- [requires inner construction rather than just observing or constructing its owner](https://github.com/hbmartin/hbmartin-detekt-rules/blob/4311a351cfda0a8f9d90778d91a55a7f34029e65/src/test/kotlin/me/haroldmartin/detektrules/ReceiverConstructionFollowupTest.kt#L157)
- [keeps anonymous functions dormant until they are called](https://github.com/hbmartin/hbmartin-detekt-rules/blob/4311a351cfda0a8f9d90778d91a55a7f34029e65/src/test/kotlin/me/haroldmartin/detektrules/ReceiverConstructionFollowupTest.kt#L282)
- [reaches members inherited from a local base class](https://github.com/hbmartin/hbmartin-detekt-rules/blob/4311a351cfda0a8f9d90778d91a55a7f34029e65/src/test/kotlin/me/haroldmartin/detektrules/ReceiverConstructionFollowupTest.kt#L291)
- [reaches overrides through their base declarations](https://github.com/hbmartin/hbmartin-detekt-rules/blob/4311a351cfda0a8f9d90778d91a55a7f34029e65/src/test/kotlin/me/haroldmartin/detektrules/ReceiverConstructionFollowupTest.kt#L304)
- [dispatches calls through bounded generic receivers](https://github.com/hbmartin/hbmartin-detekt-rules/blob/4311a351cfda0a8f9d90778d91a55a7f34029e65/src/test/kotlin/me/haroldmartin/detektrules/ReceiverConstructionFollowupTest.kt#L370)
- [uses the selected implementation to dispatch a chained call](https://github.com/hbmartin/hbmartin-detekt-rules/blob/4311a351cfda0a8f9d90778d91a55a7f34029e65/src/test/kotlin/me/haroldmartin/detektrules/ReceiverConstructionFollowupTest.kt#L387)
- [resolves inherited implementations independent of supertype order](https://github.com/hbmartin/hbmartin-detekt-rules/blob/4311a351cfda0a8f9d90778d91a55a7f34029e65/src/test/kotlin/me/haroldmartin/detektrules/ReceiverConstructionFollowupTest.kt#L413)
- [uses the supplied instance for an unbound reference](https://github.com/hbmartin/hbmartin-detekt-rules/blob/4311a351cfda0a8f9d90778d91a55a7f34029e65/src/test/kotlin/me/haroldmartin/detektrules/ReceiverConstructionFollowupTest.kt#L430)
- [treats an owner that publishes itself as escaping](https://github.com/hbmartin/hbmartin-detekt-rules/blob/4311a351cfda0a8f9d90778d91a55a7f34029e65/src/test/kotlin/me/haroldmartin/detektrules/ReceiverConstructionFollowupTest.kt#L456)
- [follows a self field only on the storing receiver](https://github.com/hbmartin/hbmartin-detekt-rules/blob/4311a351cfda0a8f9d90778d91a55a7f34029e65/src/test/kotlin/me/haroldmartin/detektrules/ReceiverConstructionFollowupTest.kt#L503)
- [propagates self returns through wrappers and getter reads](https://github.com/hbmartin/hbmartin-detekt-rules/blob/4311a351cfda0a8f9d90778d91a55a7f34029e65/src/test/kotlin/me/haroldmartin/detektrules/ReceiverConstructionFollowupTest.kt#L535)
- [treats a construction with no visible instance as escaping](https://github.com/hbmartin/hbmartin-detekt-rules/blob/4311a351cfda0a8f9d90778d91a55a7f34029e65/src/test/kotlin/me/haroldmartin/detektrules/ReceiverConstructionFollowupTest.kt#L564)
- [treats non-local accessors and bound references on an owner as escaping](https://github.com/hbmartin/hbmartin-detekt-rules/blob/4311a351cfda0a8f9d90778d91a55a7f34029e65/src/test/kotlin/me/haroldmartin/detektrules/ReceiverConstructionFollowupTest.kt#L577)
- [reaches local operators from convention calls that do not resolve](https://github.com/hbmartin/hbmartin-detekt-rules/blob/4311a351cfda0a8f9d90778d91a55a7f34029e65/src/test/kotlin/me/haroldmartin/detektrules/ReceiverConstructionFollowupTest.kt#L608)
- [falls back only for the failed applicable convention](https://github.com/hbmartin/hbmartin-detekt-rules/blob/4311a351cfda0a8f9d90778d91a55a7f34029e65/src/test/kotlin/me/haroldmartin/detektrules/ReceiverConstructionFollowupTest.kt#L626)
- [includes inherited operators only when indexed binding needs fallback](https://github.com/hbmartin/hbmartin-detekt-rules/blob/4311a351cfda0a8f9d90778d91a55a7f34029e65/src/test/kotlin/me/haroldmartin/detektrules/ReceiverConstructionFollowupTest.kt#L648)
- [guards an unresolved delegated accessor by the operation that uses it](https://github.com/hbmartin/hbmartin-detekt-rules/blob/4311a351cfda0a8f9d90778d91a55a7f34029e65/src/test/kotlin/me/haroldmartin/detektrules/ReceiverConstructionFollowupTest.kt#L679)
- [reaches a delegate operator through a property reference](https://github.com/hbmartin/hbmartin-detekt-rules/blob/4311a351cfda0a8f9d90778d91a55a7f34029e65/src/test/kotlin/me/haroldmartin/detektrules/ReceiverConstructionFollowupTest.kt#L702)
- [selects the delegate operation performed by a mutable property reference](https://github.com/hbmartin/hbmartin-detekt-rules/blob/4311a351cfda0a8f9d90778d91a55a7f34029e65/src/test/kotlin/me/haroldmartin/detektrules/ReceiverConstructionFollowupTest.kt#L713)
- [dispatches default and delegated property accessors on the actual receiver](https://github.com/hbmartin/hbmartin-detekt-rules/blob/4311a351cfda0a8f9d90778d91a55a7f34029e65/src/test/kotlin/me/haroldmartin/detektrules/ReceiverConstructionFollowupTest.kt#L736)
- [uses the invoked accessor and the delegate owner for receiver escape](https://github.com/hbmartin/hbmartin-detekt-rules/blob/4311a351cfda0a8f9d90778d91a55a7f34029e65/src/test/kotlin/me/haroldmartin/detektrules/ReceiverConstructionFollowupTest.kt#L762)
- [keeps all-dormant reflection frontiers dormant when carriers exhaust the budget](https://github.com/hbmartin/hbmartin-detekt-rules/blob/4311a351cfda0a8f9d90778d91a55a7f34029e65/src/test/kotlin/me/haroldmartin/detektrules/ReceiverConstructionFollowupTest.kt#L824)
- [keeps constructor metadata passive in predicates](https://github.com/hbmartin/hbmartin-detekt-rules/blob/4311a351cfda0a8f9d90778d91a55a7f34029e65/src/test/kotlin/me/haroldmartin/detektrules/ReceiverConstructionFollowupTest.kt#L855)
- [result observations and dormant closures do not expose a constructed delegate](https://github.com/hbmartin/hbmartin-detekt-rules/blob/4311a351cfda0a8f9d90778d91a55a7f34029e65/src/test/kotlin/me/haroldmartin/detektrules/ReceiverConstructionFollowupTest.kt#L878)
- [a dormant reflective invocation cannot run a provider](https://github.com/hbmartin/hbmartin-detekt-rules/blob/4311a351cfda0a8f9d90778d91a55a7f34029e65/src/test/kotlin/me/haroldmartin/detektrules/ReceiverConstructionFollowupTest.kt#L928)
- [scans wide delegation sites without spending an entry on each argument](https://github.com/hbmartin/hbmartin-detekt-rules/blob/4311a351cfda0a8f9d90778d91a55a7f34029e65/src/test/kotlin/me/haroldmartin/detektrules/ReceiverConstructionFollowupTest.kt#L948)
- [supplies the receiver of a lambda with receiver](https://github.com/hbmartin/hbmartin-detekt-rules/blob/4311a351cfda0a8f9d90778d91a55a7f34029e65/src/test/kotlin/me/haroldmartin/detektrules/ReceiverConstructionFollowupTest.kt#L956)
- [binds an outer receiver used inside an inner class to the outer instance](https://github.com/hbmartin/hbmartin-detekt-rules/blob/4311a351cfda0a8f9d90778d91a55a7f34029e65/src/test/kotlin/me/haroldmartin/detektrules/ReceiverConstructionFollowupTest.kt#L977)
- [uses the outer instance that built an inner instance](https://github.com/hbmartin/hbmartin-detekt-rules/blob/4311a351cfda0a8f9d90778d91a55a7f34029e65/src/test/kotlin/me/haroldmartin/detektrules/ReceiverConstructionFollowupTest.kt#L995)
- [passes the outer receiver into inner allocations made by a live inner member](https://github.com/hbmartin/hbmartin-detekt-rules/blob/4311a351cfda0a8f9d90778d91a55a7f34029e65/src/test/kotlin/me/haroldmartin/detektrules/ReceiverConstructionFollowupTest.kt#L1015)
- [dispatches on instances forwarded through branches and scope results](https://github.com/hbmartin/hbmartin-detekt-rules/blob/4311a351cfda0a8f9d90778d91a55a7f34029e65/src/test/kotlin/me/haroldmartin/detektrules/ReceiverConstructionFollowupTest.kt#L1033)
- [keeps the implicit receiver of a reference bound to this](https://github.com/hbmartin/hbmartin-detekt-rules/blob/4311a351cfda0a8f9d90778d91a55a7f34029e65/src/test/kotlin/me/haroldmartin/detektrules/ReceiverConstructionFollowupTest.kt#L1051)
- [follows a private self field read inside a member](https://github.com/hbmartin/hbmartin-detekt-rules/blob/4311a351cfda0a8f9d90778d91a55a7f34029e65/src/test/kotlin/me/haroldmartin/detektrules/ReceiverConstructionFollowupTest.kt#L1063)
- [treats an owner returned from a getter or anonymous function as escaping](https://github.com/hbmartin/hbmartin-detekt-rules/blob/4311a351cfda0a8f9d90778d91a55a7f34029e65/src/test/kotlin/me/haroldmartin/detektrules/ReceiverConstructionFollowupTest.kt#L1072)
- [keeps standard delegates from exposing their owner](https://github.com/hbmartin/hbmartin-detekt-rules/blob/4311a351cfda0a8f9d90778d91a55a7f34029e65/src/test/kotlin/me/haroldmartin/detektrules/ReceiverConstructionFollowupTest.kt#L1107)
- [checks the delegate that a provider supplies in place of a standard one](https://github.com/hbmartin/hbmartin-detekt-rules/blob/4311a351cfda0a8f9d90778d91a55a7f34029e65/src/test/kotlin/me/haroldmartin/detektrules/ReceiverConstructionFollowupTest.kt#L1134)
- [keeps comparisons with null passive](https://github.com/hbmartin/hbmartin-detekt-rules/blob/4311a351cfda0a8f9d90778d91a55a7f34029e65/src/test/kotlin/me/haroldmartin/detektrules/ReceiverConstructionFollowupTest.kt#L1178)
- [follows calls that resolve with argument errors](https://github.com/hbmartin/hbmartin-detekt-rules/blob/4311a351cfda0a8f9d90778d91a55a7f34029e65/src/test/kotlin/me/haroldmartin/detektrules/ReceiverConstructionFollowupTest.kt#L1192)
- [treats a receiver bound into an unresolved reference as escaping](https://github.com/hbmartin/hbmartin-detekt-rules/blob/4311a351cfda0a8f9d90778d91a55a7f34029e65/src/test/kotlin/me/haroldmartin/detektrules/ReceiverConstructionFollowupTest.kt#L1209)
- [runs delegated member operators when their owner escapes](https://github.com/hbmartin/hbmartin-detekt-rules/blob/4311a351cfda0a8f9d90778d91a55a7f34029e65/src/test/kotlin/me/haroldmartin/detektrules/ReceiverConstructionFollowupTest.kt#L1219)
- [treats an owner returned through an untracked call as escaping](https://github.com/hbmartin/hbmartin-detekt-rules/blob/4311a351cfda0a8f9d90778d91a55a7f34029e65/src/test/kotlin/me/haroldmartin/detektrules/ReceiverConstructionFollowupTest.kt#L1237)
- [follows values that members of an escaped owner return](https://github.com/hbmartin/hbmartin-detekt-rules/blob/4311a351cfda0a8f9d90778d91a55a7f34029e65/src/test/kotlin/me/haroldmartin/detektrules/ReceiverConstructionFollowupTest.kt#L1278)
- [does not call protected members of an escaped owner from outside](https://github.com/hbmartin/hbmartin-detekt-rules/blob/4311a351cfda0a8f9d90778d91a55a7f34029e65/src/test/kotlin/me/haroldmartin/detektrules/ReceiverConstructionFollowupTest.kt#L1297)
- [follows values returned to untracked callers](https://github.com/hbmartin/hbmartin-detekt-rules/blob/4311a351cfda0a8f9d90778d91a55a7f34029e65/src/test/kotlin/me/haroldmartin/detektrules/ReceiverConstructionFollowupTest.kt#L1320)
- [dispatches member results in lambdas with receivers and unresolved bodies](https://github.com/hbmartin/hbmartin-detekt-rules/blob/4311a351cfda0a8f9d90778d91a55a7f34029e65/src/test/kotlin/me/haroldmartin/detektrules/ReceiverConstructionFollowupTest.kt#L1352)
- [keeps a cast's type when dispatching on it](https://github.com/hbmartin/hbmartin-detekt-rules/blob/4311a351cfda0a8f9d90778d91a55a7f34029e65/src/test/kotlin/me/haroldmartin/detektrules/ReceiverConstructionFollowupTest.kt#L1370)
- [passes on only the operand instances that a cast accepts](https://github.com/hbmartin/hbmartin-detekt-rules/blob/4311a351cfda0a8f9d90778d91a55a7f34029e65/src/test/kotlin/me/haroldmartin/detektrules/ReceiverConstructionFollowupTest.kt#L1384)
- [runs nullable-receiver extension references on a failed safe cast](https://github.com/hbmartin/hbmartin-detekt-rules/blob/4311a351cfda0a8f9d90778d91a55a7f34029e65/src/test/kotlin/me/haroldmartin/detektrules/ReceiverConstructionFollowupTest.kt#L1424)
- [keeps nullable extensions dormant when their receiver throws](https://github.com/hbmartin/hbmartin-detekt-rules/blob/4311a351cfda0a8f9d90778d91a55a7f34029e65/src/test/kotlin/me/haroldmartin/detektrules/ReceiverConstructionFollowupTest.kt#L1448)
- [preserves exposed narrowing with or without an unresolved external superclass](https://github.com/hbmartin/hbmartin-detekt-rules/blob/4311a351cfda0a8f9d90778d91a55a7f34029e65/src/test/kotlin/me/haroldmartin/detektrules/ReceiverConstructionFollowupTest.kt#L1471)
- [keeps an incompatible final target dormant despite incomplete ancestry](https://github.com/hbmartin/hbmartin-detekt-rules/blob/4311a351cfda0a8f9d90778d91a55a7f34029e65/src/test/kotlin/me/haroldmartin/detektrules/ReceiverConstructionFollowupTest.kt#L1491)
- [skips a property reference on a failed safe cast only](https://github.com/hbmartin/hbmartin-detekt-rules/blob/4311a351cfda0a8f9d90778d91a55a7f34029e65/src/test/kotlin/me/haroldmartin/detektrules/ReceiverConstructionFollowupTest.kt#L1506)
- [keeps a null extension receiver out of a nested safe scope](https://github.com/hbmartin/hbmartin-detekt-rules/blob/4311a351cfda0a8f9d90778d91a55a7f34029e65/src/test/kotlin/me/haroldmartin/detektrules/ReceiverConstructionFollowupTest.kt#L1526)
- [skips references only at safe call uses that do not run](https://github.com/hbmartin/hbmartin-detekt-rules/blob/4311a351cfda0a8f9d90778d91a55a7f34029e65/src/test/kotlin/me/haroldmartin/detektrules/ReceiverConstructionFollowupTest.kt#L1547)
- [keeps callbacks dormant when the receiver of an ordinary call throws](https://github.com/hbmartin/hbmartin-detekt-rules/blob/4311a351cfda0a8f9d90778d91a55a7f34029e65/src/test/kotlin/me/haroldmartin/detektrules/ReceiverConstructionFollowupTest.kt#L1576)
- [uses the caller binding when reflection starts inside an already reachable member](https://github.com/hbmartin/hbmartin-detekt-rules/blob/4311a351cfda0a8f9d90778d91a55a7f34029e65/src/test/kotlin/me/haroldmartin/detektrules/ReceiverConstructionFollowupTest.kt#L1602)
- [runs an extension body on a receiver type that only its caller knows](https://github.com/hbmartin/hbmartin-detekt-rules/blob/4311a351cfda0a8f9d90778d91a55a7f34029e65/src/test/kotlin/me/haroldmartin/detektrules/ReceiverConstructionFollowupTest.kt#L1621)
- [runs an extension body on a smart-cast receiver wider than its parameter](https://github.com/hbmartin/hbmartin-detekt-rules/blob/4311a351cfda0a8f9d90778d91a55a7f34029e65/src/test/kotlin/me/haroldmartin/detektrules/ReceiverConstructionFollowupTest.kt#L1654)
- [does not run an extension on a known incompatible receiver](https://github.com/hbmartin/hbmartin-detekt-rules/blob/4311a351cfda0a8f9d90778d91a55a7f34029e65/src/test/kotlin/me/haroldmartin/detektrules/ReceiverConstructionFollowupTest.kt#L1678)
- [keeps the type of a smart-cast extension receiver through a widened alias](https://github.com/hbmartin/hbmartin-detekt-rules/blob/4311a351cfda0a8f9d90778d91a55a7f34029e65/src/test/kotlin/me/haroldmartin/detektrules/ReceiverConstructionFollowupTest.kt#L1709)
- [retains all bounds of an extension receiver through a scope result](https://github.com/hbmartin/hbmartin-detekt-rules/blob/4311a351cfda0a8f9d90778d91a55a7f34029e65/src/test/kotlin/me/haroldmartin/detektrules/ReceiverConstructionFollowupTest.kt#L1751)
- [treats a Java class and the Kotlin type it maps to as one runtime class](https://github.com/hbmartin/hbmartin-detekt-rules/blob/4311a351cfda0a8f9d90778d91a55a7f34029e65/src/test/kotlin/me/haroldmartin/detektrules/ReceiverConstructionFollowupTest.kt#L1778)
- [preserves the Java ancestry of mapped cast operands](https://github.com/hbmartin/hbmartin-detekt-rules/blob/4311a351cfda0a8f9d90778d91a55a7f34029e65/src/test/kotlin/me/haroldmartin/detektrules/ReceiverConstructionFollowupTest.kt#L1792)
- [keeps the JVM interfaces of a Kotlin builtin](https://github.com/hbmartin/hbmartin-detekt-rules/blob/4311a351cfda0a8f9d90778d91a55a7f34029e65/src/test/kotlin/me/haroldmartin/detektrules/ReceiverConstructionFollowupTest.kt#L1814)
- [matches the JDK Serializable to the one K1 gives builtins and arrays](https://github.com/hbmartin/hbmartin-detekt-rules/blob/4311a351cfda0a8f9d90778d91a55a7f34029e65/src/test/kotlin/me/haroldmartin/detektrules/ReceiverConstructionFollowupTest.kt#L1848)
- [keeps the concrete String receiver inside JVM interface extensions](https://github.com/hbmartin/hbmartin-detekt-rules/blob/4311a351cfda0a8f9d90778d91a55a7f34029e65/src/test/kotlin/me/haroldmartin/detektrules/ReceiverConstructionFollowupTest.kt#L1875)
- [sees JVM interfaces inherited by enum values and array components](https://github.com/hbmartin/hbmartin-detekt-rules/blob/4311a351cfda0a8f9d90778d91a55a7f34029e65/src/test/kotlin/me/haroldmartin/detektrules/ReceiverConstructionFollowupTest.kt#L1905)
- [sees the inherited JVM interface of a local List delegate](https://github.com/hbmartin/hbmartin-detekt-rules/blob/4311a351cfda0a8f9d90778d91a55a7f34029e65/src/test/kotlin/me/haroldmartin/detektrules/ReceiverConstructionFollowupTest.kt#L1927)
- [keeps read-only collection classes out of mutable collection casts](https://github.com/hbmartin/hbmartin-detekt-rules/blob/4311a351cfda0a8f9d90778d91a55a7f34029e65/src/test/kotlin/me/haroldmartin/detektrules/ReceiverConstructionFollowupTest.kt#L1952)
- [uses JVM erasure for non-reified collection casts](https://github.com/hbmartin/hbmartin-detekt-rules/blob/4311a351cfda0a8f9d90778d91a55a7f34029e65/src/test/kotlin/me/haroldmartin/detektrules/ReceiverConstructionFollowupTest.kt#L2005)
- [binds mutable collection extensions through JVM collection interfaces](https://github.com/hbmartin/hbmartin-detekt-rules/blob/4311a351cfda0a8f9d90778d91a55a7f34029e65/src/test/kotlin/me/haroldmartin/detektrules/ReceiverConstructionFollowupTest.kt#L2061)
- [checks mutable collection markers wherever Kotlin narrowed the receiver](https://github.com/hbmartin/hbmartin-detekt-rules/blob/4311a351cfda0a8f9d90778d91a55a7f34029e65/src/test/kotlin/me/haroldmartin/detektrules/ReceiverConstructionFollowupTest.kt#L2122)
- [keeps smart-cast bounds of an extension receiver](https://github.com/hbmartin/hbmartin-detekt-rules/blob/4311a351cfda0a8f9d90778d91a55a7f34029e65/src/test/kotlin/me/haroldmartin/detektrules/ReceiverConstructionFollowupTest.kt#L2189)
- [proves mutable collection casts with Kotlin class checks](https://github.com/hbmartin/hbmartin-detekt-rules/blob/4311a351cfda0a8f9d90778d91a55a7f34029e65/src/test/kotlin/me/haroldmartin/detektrules/ReceiverConstructionFollowupTest.kt#L2215)
- [keeps supertype and erased generic callers when an extension receiver is smart cast](https://github.com/hbmartin/hbmartin-detekt-rules/blob/4311a351cfda0a8f9d90778d91a55a7f34029e65/src/test/kotlin/me/haroldmartin/detektrules/ReceiverConstructionFollowupTest.kt#L2248)
- [does not let Java collection interfaces prove mutable supertype casts](https://github.com/hbmartin/hbmartin-detekt-rules/blob/4311a351cfda0a8f9d90778d91a55a7f34029e65/src/test/kotlin/me/haroldmartin/detektrules/ReceiverConstructionFollowupTest.kt#L2355)
- [preserves dispatch receivers, invoke checks, aliases, and guards across smart casts](https://github.com/hbmartin/hbmartin-detekt-rules/blob/4311a351cfda0a8f9d90778d91a55a7f34029e65/src/test/kotlin/me/haroldmartin/detektrules/ReceiverConstructionFollowupTest.kt#L2392)
- [keeps fallbacks after standalone casts to erased type parameters](https://github.com/hbmartin/hbmartin-detekt-rules/blob/4311a351cfda0a8f9d90778d91a55a7f34029e65/src/test/kotlin/me/haroldmartin/detektrules/ReceiverConstructionFollowupTest.kt#L2558)
- [checks the mutable collection marker after an erased external cross cast](https://github.com/hbmartin/hbmartin-detekt-rules/blob/4311a351cfda0a8f9d90778d91a55a7f34029e65/src/test/kotlin/me/haroldmartin/detektrules/ReceiverConstructionFollowupTest.kt#L2592)
- [preserves the original receiver type through external cross casts](https://github.com/hbmartin/hbmartin-detekt-rules/blob/4311a351cfda0a8f9d90778d91a55a7f34029e65/src/test/kotlin/me/haroldmartin/detektrules/ReceiverConstructionFollowupTest.kt#L2617)
- [keeps an external constructor result exact through casts](https://github.com/hbmartin/hbmartin-detekt-rules/blob/4311a351cfda0a8f9d90778d91a55a7f34029e65/src/test/kotlin/me/haroldmartin/detektrules/ReceiverConstructionFollowupTest.kt#L2652)
- [does not run a callback through a cast to a known subclass of an expect allocation](https://github.com/hbmartin/hbmartin-detekt-rules/blob/4311a351cfda0a8f9d90778d91a55a7f34029e65/src/test/kotlin/me/haroldmartin/detektrules/ReceiverConstructionFollowupTest.kt#L2679)
- [keeps cast-backs reachable after casting an unresolved value](https://github.com/hbmartin/hbmartin-detekt-rules/blob/4311a351cfda0a8f9d90778d91a55a7f34029e65/src/test/kotlin/me/haroldmartin/detektrules/ReceiverConstructionFollowupTest.kt#L2691)
- [matches qualified guards and stable when subject aliases](https://github.com/hbmartin/hbmartin-detekt-rules/blob/4311a351cfda0a8f9d90778d91a55a7f34029e65/src/test/kotlin/me/haroldmartin/detektrules/ReceiverConstructionFollowupTest.kt#L2709)
- [matches cast targets to raw Java ancestors](https://github.com/hbmartin/hbmartin-detekt-rules/blob/4311a351cfda0a8f9d90778d91a55a7f34029e65/src/test/kotlin/me/haroldmartin/detektrules/ReceiverConstructionFollowupTest.kt#L2747)
- [retains the type and nullability of an external extension receiver through another extension](https://github.com/hbmartin/hbmartin-detekt-rules/blob/4311a351cfda0a8f9d90778d91a55a7f34029e65/src/test/kotlin/me/haroldmartin/detektrules/ReceiverConstructionFollowupTest.kt#L2775)
- [requires direct callback invocations to produce a receiver](https://github.com/hbmartin/hbmartin-detekt-rules/blob/4311a351cfda0a8f9d90778d91a55a7f34029e65/src/test/kotlin/me/haroldmartin/detektrules/ReceiverConstructionFollowupTest.kt#L2810)
- [honors the runtime types a safe cast can test](https://github.com/hbmartin/hbmartin-detekt-rules/blob/4311a351cfda0a8f9d90778d91a55a7f34029e65/src/test/kotlin/me/haroldmartin/detektrules/ReceiverConstructionFollowupTest.kt#L2859)
- [runs a safe call on an extension receiver of an external subtype](https://github.com/hbmartin/hbmartin-detekt-rules/blob/4311a351cfda0a8f9d90778d91a55a7f34029e65/src/test/kotlin/me/haroldmartin/detektrules/ReceiverConstructionFollowupTest.kt#L2906)
- [dispatches on an extension receiver to the bound instance only](https://github.com/hbmartin/hbmartin-detekt-rules/blob/4311a351cfda0a8f9d90778d91a55a7f34029e65/src/test/kotlin/me/haroldmartin/detektrules/ReceiverConstructionFollowupTest.kt#L2919)
- [falls back from a safe cast that can fail](https://github.com/hbmartin/hbmartin-detekt-rules/blob/4311a351cfda0a8f9d90778d91a55a7f34029e65/src/test/kotlin/me/haroldmartin/detektrules/ReceiverConstructionFollowupTest.kt#L2941)
- [keeps casts with unresolved types undecided](https://github.com/hbmartin/hbmartin-detekt-rules/blob/4311a351cfda0a8f9d90778d91a55a7f34029e65/src/test/kotlin/me/haroldmartin/detektrules/ReceiverConstructionFollowupTest.kt#L2969)
- [binds the lambda of a scope call to the value the call passes it](https://github.com/hbmartin/hbmartin-detekt-rules/blob/4311a351cfda0a8f9d90778d91a55a7f34029e65/src/test/kotlin/me/haroldmartin/detektrules/ReceiverConstructionFollowupTest.kt#L2990)
- [follows the value that a generic external call returns](https://github.com/hbmartin/hbmartin-detekt-rules/blob/4311a351cfda0a8f9d90778d91a55a7f34029e65/src/test/kotlin/me/haroldmartin/detektrules/ReceiverConstructionFollowupTest.kt#L3011)
- [consumes Unit scope results without consuming the discarded value](https://github.com/hbmartin/hbmartin-detekt-rules/blob/4311a351cfda0a8f9d90778d91a55a7f34029e65/src/test/kotlin/me/haroldmartin/detektrules/ReceiverConstructionFollowupTest.kt#L3028)
- [dispatches on a callable reference result at the call that returned it](https://github.com/hbmartin/hbmartin-detekt-rules/blob/4311a351cfda0a8f9d90778d91a55a7f34029e65/src/test/kotlin/me/haroldmartin/detektrules/ReceiverConstructionFollowupTest.kt#L3043)
- [does not run a private delegated setter of an escaped owner](https://github.com/hbmartin/hbmartin-detekt-rules/blob/4311a351cfda0a8f9d90778d91a55a7f34029e65/src/test/kotlin/me/haroldmartin/detektrules/ReceiverConstructionFollowupTest.kt#L3077)
- [an inherited val does not expose an override var setter](https://github.com/hbmartin/hbmartin-detekt-rules/blob/4311a351cfda0a8f9d90778d91a55a7f34029e65/src/test/kotlin/me/haroldmartin/detektrules/ReceiverConstructionFollowupTest.kt#L3097)

</details>

### SequenceCallbackReviewTest

Drop execution of lazy operators, pulls, consumption, sorting and callback retention. Preserve the static lookup and termination cases below.

| Decision | Test | Scope of decision |
| --- | --- | --- |
| Support | [copies only map values into bound lookups](https://github.com/hbmartin/hbmartin-detekt-rules/blob/4311a351cfda0a8f9d90778d91a55a7f34029e65/src/test/kotlin/me/haroldmartin/detektrules/SequenceCallbackReviewTest.kt#L16) | Check both nullable callback result types. Neither result depends on proving which key or value was copied. [Enabled check · nullable map lookups](../src/test/kotlin/me/haroldmartin/detektrules/CollectionSignatureTest.kt) |
| Support | [terminates when a mapper is reassigned from its own materialized output](https://github.com/hbmartin/hbmartin-detekt-rules/blob/4311a351cfda0a8f9d90778d91a55a7f34029e65/src/test/kotlin/me/haroldmartin/detektrules/SequenceCallbackReviewTest.kt#L260) | Keep termination on cyclic mapper types. Check the exposed registry and an independent positive, without replaying the loop. [Enabled check · cyclic mapper termination](../src/test/kotlin/me/haroldmartin/detektrules/CollectionSignatureTest.kt) |

<details>
<summary>Drop (14 methods)</summary>

- [resolves a producer independently of earlier terminals](https://github.com/hbmartin/hbmartin-detekt-rules/blob/4311a351cfda0a8f9d90778d91a55a7f34029e65/src/test/kotlin/me/haroldmartin/detektrules/SequenceCallbackReviewTest.kt#L35)
- [uses function bindings from sequence construction](https://github.com/hbmartin/hbmartin-detekt-rules/blob/4311a351cfda0a8f9d90778d91a55a7f34029e65/src/test/kotlin/me/haroldmartin/detektrules/SequenceCallbackReviewTest.kt#L73)
- [escapes callbacks at the point where the collection is retained](https://github.com/hbmartin/hbmartin-detekt-rules/blob/4311a351cfda0a8f9d90778d91a55a7f34029e65/src/test/kotlin/me/haroldmartin/detektrules/SequenceCallbackReviewTest.kt#L114)
- [preserves aliased inputs for materializing operations](https://github.com/hbmartin/hbmartin-detekt-rules/blob/4311a351cfda0a8f9d90778d91a55a7f34029e65/src/test/kotlin/me/haroldmartin/detektrules/SequenceCallbackReviewTest.kt#L148)
- [preserves mapper identity and drops known null results](https://github.com/hbmartin/hbmartin-detekt-rules/blob/4311a351cfda0a8f9d90778d91a55a7f34029e65/src/test/kotlin/me/haroldmartin/detektrules/SequenceCallbackReviewTest.kt#L168)
- [take limits accepted emissions through filters and nested producers](https://github.com/hbmartin/hbmartin-detekt-rules/blob/4311a351cfda0a8f9d90778d91a55a7f34029e65/src/test/kotlin/me/haroldmartin/detektrules/SequenceCallbackReviewTest.kt#L204)
- [only pulls one output before a loop breaks](https://github.com/hbmartin/hbmartin-detekt-rules/blob/4311a351cfda0a8f9d90778d91a55a7f34029e65/src/test/kotlin/me/haroldmartin/detektrules/SequenceCallbackReviewTest.kt#L280)
- [finds effects from later outputs when a loop can continue](https://github.com/hbmartin/hbmartin-detekt-rules/blob/4311a351cfda0a8f9d90778d91a55a7f34029e65/src/test/kotlin/me/haroldmartin/detektrules/SequenceCallbackReviewTest.kt#L293)
- [uses runtime classifiers for type filtering](https://github.com/hbmartin/hbmartin-detekt-rules/blob/4311a351cfda0a8f9d90778d91a55a7f34029e65/src/test/kotlin/me/haroldmartin/detektrules/SequenceCallbackReviewTest.kt#L308)
- [reads writes between each zip operand pull and transform](https://github.com/hbmartin/hbmartin-detekt-rules/blob/4311a351cfda0a8f9d90778d91a55a7f34029e65/src/test/kotlin/me/haroldmartin/detektrules/SequenceCallbackReviewTest.kt#L336)
- [zip terminals stop at the matching pair and availability does not project a pair](https://github.com/hbmartin/hbmartin-detekt-rules/blob/4311a351cfda0a8f9d90778d91a55a7f34029e65/src/test/kotlin/me/haroldmartin/detektrules/SequenceCallbackReviewTest.kt#L361)
- [preserves receiver facts through sequence transforms and widened zip operands](https://github.com/hbmartin/hbmartin-detekt-rules/blob/4311a351cfda0a8f9d90778d91a55a7f34029e65/src/test/kotlin/me/haroldmartin/detektrules/SequenceCallbackReviewTest.kt#L390)
- [publishes a cleared copy with opaque zip and window results](https://github.com/hbmartin/hbmartin-detekt-rules/blob/4311a351cfda0a8f9d90778d91a55a7f34029e65/src/test/kotlin/me/haroldmartin/detektrules/SequenceCallbackReviewTest.kt#L434)
- [publishing a materialized sequence retains emitted callbacks and leaves observers consumed](https://github.com/hbmartin/hbmartin-detekt-rules/blob/4311a351cfda0a8f9d90778d91a55a7f34029e65/src/test/kotlin/me/haroldmartin/detektrules/SequenceCallbackReviewTest.kt#L463)

</details>

### SequenceWindowOriginTest

Drop selection of callbacks by window position and receiver instance.

**Drop** [hook reports follow copy positions and receivers through full and partial windows](https://github.com/hbmartin/hbmartin-detekt-rules/blob/4311a351cfda0a8f9d90778d91a55a7f34029e65/src/test/kotlin/me/haroldmartin/detektrules/SequenceWindowOriginTest.kt#L16).

### SequenceZipPhaseReviewTest

Drop predictions about zip phases and running reductions. Retain the two large-input workloads only.

| Decision | Test | Scope of decision |
| --- | --- | --- |
| Support | [transfers writes and collection changes through large reordered zip replays](https://github.com/hbmartin/hbmartin-detekt-rules/blob/4311a351cfda0a8f9d90778d91a55a7f34029e65/src/test/kotlin/me/haroldmartin/detektrules/SequenceZipPhaseReviewTest.kt#L42) | Keep the large bounds and 45 s timeout. Check the two public signatures without simulating writes. [Enabled check · large reordered zip](../src/test/kotlin/me/haroldmartin/detektrules/CollectionBudgetTest.kt) |
| Support | [indexes a very large reordered zip with a published callback](https://github.com/hbmartin/hbmartin-detekt-rules/blob/4311a351cfda0a8f9d90778d91a55a7f34029e65/src/test/kotlin/me/haroldmartin/detektrules/SequenceZipPhaseReviewTest.kt#L69) | Keep Int.MAX_VALUE and the 45 s timeout. Both predicates expose the same signature. [Enabled check · published callback zip](../src/test/kotlin/me/haroldmartin/detektrules/CollectionBudgetTest.kt) |

**Drop** [reports callbacks published by a running reduction on a failed zip check](https://github.com/hbmartin/hbmartin-detekt-rules/blob/4311a351cfda0a8f9d90778d91a55a7f34029e65/src/test/kotlin/me/haroldmartin/detektrules/SequenceZipPhaseReviewTest.kt#L17).

### PluginFunctionalTest

Drop JVM hash iteration order and set deduplication as evidence for selecting callback parameters. Keep the existing enabled consumer checks for loading, options and suppressions.

| Decision | Test | Scope of decision |
| --- | --- | --- |
| Drop | [detektMainTracksCallbacksThroughJvmHashSets](https://github.com/hbmartin/hbmartin-detekt-rules/blob/4311a351cfda0a8f9d90778d91a55a7f34029e65/src/functionalTest/java/me/haroldmartin/detektrules/PluginFunctionalTest.java#L201) | Retire the hashInitial, hashNext and duplicateFirst parameter expectations. Replace with a consumer check for a nested inferred callback and a size-only control. |
