# AvoidMutableCollections

**Behavioral specification for detekt 2.** See the [rule overview](../README.md#avoidmutablecollections) for usage and migration notes and the [test inventory](avoid-mutable-collections-tests.md) for 1.x compatibility decisions.

## 1. What earns a finding

Flag definitely mutable collections where code declares, produces or exposes them. Two declarations can deserve two findings even when they name the same object.

### Scope and type evidence

Match Kotlin's mutable collection, map, entry, iterable and iterator interfaces and their subtypes by resolved type. Include aliases, nullable forms and intersections with a mutable bound. A flexible Java type qualifies only if both bounds are mutable. Java has a single `Iterable` and a single `Iterator`, which Kotlin reads as `MutableIterable` and `MutableIterator` supertypes. A type that only inherits those two from a Java class, such as `java.nio.file.Path` or `java.util.ServiceLoader`, does not qualify. A Kotlin declaration that names one as a direct supertype does. A Java `Iterable.iterator()` call on a source that does not qualify (unless overridden in Kotlin), such as `ServiceLoader.load(type).iterator()`, and inferred `MutableIterator` values whose reachable origins are all such calls do not qualify either. Skip unresolved types and continue checking the file.

- **Default** (`allowPrivate = false` and `allowLocal = false`). Check all scopes.
- **`allowPrivate`** permits effectively private declarations, including members of a private class. A member of a local class or an object literal is effectively private unless it introduces a mutable result on an override that callers can reach through an exposed supertype. An override introduces one when its result has a mutable position that the inherited signatures lack after substituting the supertype arguments. This includes nested positions such as `List<MutableList<Int>>` in an override of `List<List<Int>>`. A flexible Java result such as `List<String>` is not mutable there. Only the result is checked: the receiver, the parameters and a constructor property's default value stay private. The innermost class decides for a member of a nested class. A local variable with an inferred type can keep an object literal private when all uses of the variable reach the literal's own members. Calling a function held in one of its own properties, as in `acc.size()`, reaches that property. A function, property or operator that receives the object as a receiver or a context argument can expose it, including a member of the literal that takes it as context. The literal must also keep `this` within the object. A superclass constructor, inherited member, or extension can receive or publish it. The arguments such a class passes to its supertype are not members: they are private in a private declaration and local work elsewhere. A public property in a private constructor still qualifies for a finding.
- **`allowLocal`** permits local work in function, accessor, lambda and `init` bodies, even inside private functions. Exposed signatures stay checked with either or both options.
- **A private declaration's value** belongs to `allowPrivate`: the expression body of `private fun make() = mutableListOf<Int>()` and the result of `private val cache by lazy { mutableMapOf<String, Int>() }`. A `val`, `var` or destructuring declared inside that expression body or lambda is local work, as it is in a block body.
- **In all configurations**, exempt the lambda bodies of resolved `buildList`, `buildSet`, `buildMap` and immutable collections' `mutate`. Check other arguments and the enclosing API normally.
- **Allowed types** (`allowedTypes`, default `SnapshotStateList`, `SnapshotStateMap`, `SnapshotStateSet`). A type does not qualify when a regex matches the simple or fully qualified name of its class, of its typealias, or of a `Mutable*` interface that its class implements. The interfaces count only when the class is not itself named `Mutable*`: allowing `MutableList` allows a class that implements it, and allowing `MutableCollection` does not allow `MutableList`. A class that the type extends does not count: allowing `Buffer` or `MutableBuffer` does not allow `SharedBuffer : Buffer()` or `SharedBuffer : MutableBuffer()`. A type parameter is allowed when every mutable upper bound is allowed, as `T : SnapshotStateList<String>` is. So is a value read from a projection such as `Holder<out Buffer>` or `Holder<*>`, whose captured type is judged by its bounds in the same way. `MutableTypeShouldBePrivate` reads its `allowedTypes` the same way, except that it also allows subtypes of any `Mutable*` supertype it flags. An allowed type is still walked, so `SnapshotStateList<MutableList<Int>>` reports its argument, and a declaration written as `MutableList<Int>` reports whatever it holds.
- **Java parameters.** Do not report a call that produces a collection as the argument of a function declared in Java whose parameter type qualifies, such as `intent.putStringArrayListExtra(key, ArrayList(names))`. The call can reach the argument through the forwarding that the value flow follows (`apply`, a branch, a lambda result). A Java `List` parameter is flexible and does not qualify, and neither does a generic `T`. A variable that holds the collection first is reported at its initializer.

### API inspection

In all configurations inspect written and inferred signatures, including constructor properties, receivers, context and value parameters, and results. Follow nested type arguments and function inputs and outputs. For a delegated property, inspect its resolved property type. Use substituted bounds for star projections only where they establish mutability. Stop at an unknown type, an unbounded star, a repeated type or a repeated expansion of the same star parameter along one path. Check sibling positions independently.

Use the final signature after substitution and widening. Match occurrences by position. A callback widened to `Any` loses its signature. A read-only `List<MutableSet<Int>>` still exposes its element. Inspect only types in the signature, without searching the fields or method bodies of referenced classes.

### Where to report

| Evidence | Finding location |
| --- | --- |
| Written mutable type, including a cast or nested argument | Each offending type reference |
| Inferred mutable declaration or alias | Initializer, expression body, standard `lazy` delegate or destructured entry |
| Directly returned callback | Retained written type, or the function value for an inferred mutable return |
| Other inferred API exposure | One finding on the declaration name listing the remaining mutable type positions |
| Independent mutable producer | The call that produces the collection |

Prefer the most specific site. A mutable declaration covers its own result producer. A read-only declaration leaves a mutable producer reportable. Count independent arguments and copies separately. Report on the name only for positions without a reported or accepted site on that declaration. Apply this to inferred destructuring entries as well as ordinary properties. A parameter and an inferred result are separate positions. For example, accepting the parameter of `fun f(xs: MutableList<Int>) = listOf(xs)` still leaves the result on `f` visible. Suppressing only a nested factory also leaves its exposed result visible.

---

## 2. When a use deserves another finding

### Follow values within one file

Follow parentheses, labels, casts, block results, branches and Elvis alternatives. For local or final `val` reads, use the getter's actual returns when present. Otherwise use the initializer or standard `by lazy` result. A `var`, an overridable getter or an unrecognized delegate cannot establish the value read. Its own declaration can still cover a use. An accepted read-only iterator is not reported at its declaration, so it covers a use only if every value that a read can return is one too. That excludes an overridable property and a custom getter that supplies another value. Where a read returns the stored value of a `var`, it also excludes a custom setter, a `var` that another file can assign, and one that this file assigns anything else.

A type written on a getter covers its backing field only if a return path can yield that field and the types match. Follow stable local aliases and known forwarding calls. For example, `field.let { val x = it; x }` returns the field and the alias still gets its own check. Returning `field.toMutableList()` leaves the original producer independent.

For an explicit backing field, use its own written type or follow its initializer. A property can expose `List<Int>` while the class uses its stored `MutableList<Int>`. In default mode, a finding on the field type or factory covers a later `also` on that value. With `allowPrivate` enabled, the private field is exempt, so the first uncovered `also` in a public initializer still earns a finding.

Across files, a mutable declaration can cover a use, but an initializer in another file cannot. For example, moving `val shared: List<Int> = mutableListOf(1)` to another file can add a finding on the first visible `also` after a suppressed cast to `MutableList<Int>`. The current file sees only the read-only declaration.

A property accepted as a read-only iterator in another source file is the exception. Its own file shows every value that a read can return, so under the conditions above it also covers uses in other files, such as `other.iter.also { ... }`. Origins are still not traced into another file, so checked declarations inferred from it there, such as `val copy = other.iter` or `fun copy() = other.iter`, and uses through a `var` alias are reported. A compiled library property has no source file and does not cover uses.

Recognize calls by resolved symbol and argument role. `also` and `apply` return their receiver. Views such as `keys` and `subList` share its source. `toMutableList` creates a copy. Follow known callback results such as `let`, `run`, `with`, `use` and `withContext`. Include paths that skip a callback, such as an empty `fold` returning its seed. With opaque helpers, even inline ones, check the callback body and the call result independently.

### Decide coverage independently of visit order

Omit a duplicate call only when its result is accounted for by a declaration or **every possible collection source** is covered. Ignore paths that only throw, exit or return null. A previously reported source or an explicitly accepted binding counts. An unknown origin cannot hide a definitely mutable call. Report the first eligible use along that chain. Ordinary reads and calls returning `Unit` add no finding.

- **Suppressed declaration or written declaration type.** Accept the binding and its subsequent uses. A new alias declaration is a separate decision.
- **Suppressed initializer, getter body, callback or cast.** Hide that site only. A hidden alias still leads to its visible source. A hidden factory can leave an outer use reportable. Match active rule instance IDs and aliases. Let detekt handle file suppression.
- **Recursive reads.** A cycle cannot cover itself. Treat an unproven recursive read as unknown. Keep the first visible forwarding call on each unproven read path, even when more identity calls follow. Mutually recursive getters can each have a first visible call. On malformed cycles with no read boundary, retain the calls in the loop and evaluate downstream uses against those sites.

### Acceptance examples

| Kotlin example | Required outcome |
| --- | --- |
| `val xs: List<Int> = mutableListOf(1)` | Report the factory in default mode. |
| `val ys = xs` where `xs` is declared mutable | Report the alias on `xs` in default mode. |
| `xs.subList(0, 1).also {}` on a covered binding | No new finding. A copy would report. |
| `xs.also {}` after suppressing only a fresh initializer | Report `also` in default mode. Suppressing the declaration instead covers the use. |
| `fun handlers() = listOf({ x: MutableList<Int> -> x.size })` | With local use allowed, report on `handlers`. |
| The same result widened to `Any`, or only its `.size` returned | With local use allowed, no finding. |

### Limits and guarantees

Do not infer value identity from earlier smart casts, generic reads or iteration. Do not simulate assignments, callback scheduling, receiver dispatch, reflection or sequence execution. API inspection still applies. Terminate on cycles and incomplete code. Bound work by distinct source and type relationships, regardless of path count or runtime collection size. Reordering independent declarations, cache warm-up and redundant identity wrappers must preserve findings.

A finding lists at most 64 positions. The record of positions that other findings already cover has a larger limit of its own. Past that limit a covered position may be reported again on its declaration, but an uncovered one must never be hidden. So covered paths may be dropped, while an incomplete list of exclusions discards the coverage it belongs to. The search for positions has a work limit too. A search that reaches it reports the positions it found, or the nearest one if it found none, never that there are none. If all that it found is covered and it still cannot tell whether anything else is, it reports the covered positions again. Where a repeated type or star ends the search above a mutable position, only the coverage from there on is discarded. A star's parameter that recurs in its own bound stands for the same type, so it is covered whenever the star is. A projected argument that recurs in the bound of a star beside it is covered with that argument. What it or its parameter's own bound hides discards the coverage only where that parameter occurs in the star's bound, not that of the other arguments there. A type written in a function value's header fails closed the same way when local uses are allowed. When expanding or following its occurrences hits a limit, it is reported if the exposed type has any mutable position.
