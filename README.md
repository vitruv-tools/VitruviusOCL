# vitruvocl

A domain-specific language for cross-metamodel OCL constraint evaluation in the Vitruvius framework.

## Overview

vitruvocl implements OCL# semantics for type-safe constraint evaluation across multiple EMF metamodels. It features a three-pass compiler architecture with smart metamodel loading, type checking, and support for cross-metamodel references.

**Key Features:**
- **OCL# Semantics**: Null-safe, everything-is-a-collection value model
- **Cross-Metamodel Constraints**: Reference entities across different metamodels in one expression
- **Type Safety**: Full static type checking before evaluation
- **EMF Integration**: Native support for Ecore metamodels and XMI instances
- **Vitruvius Framework Integration**: First-class VSUM support via `VsumWrapper`
- **Language Server**: LSP-based language server with diagnostics, completion, hover, and signature help
- **VSCode Extension**: Syntax highlighting, real-time error reporting, constraint explorer

Based on: Steinmann, F., Clarisó, R., Gogolla, M. (2025). ["Meet OCL#, a relational object constraint language"](https://link.springer.com/article/10.1007/s10270-025-01286-1).
Uses: [Vitruvius Framework](https://github.com/vitruv-tools)

---

## Quick Start

### VS Code Extension (Recommended)

The extension provides syntax highlighting, real-time diagnostics, code completion, and hover documentation.

1. Navigate to `vitruvocl-vscode-extension/` in the repository.
2. Locate the latest `.vsix` file.
3. In VS Code, open the **Extensions** view (`Ctrl+Shift+X`).
4. Click `···` → **Install from VSIX...** and select the file.

### Java Library (API)

To use vitruvocl in your own Java project, build and install it:

```bash
git clone https://github.com/vitruv-tools/VitruviusOCL.git
cd VitruviusOCL

# Build everything (JARs + VSCode extension) and install the JARs into the local Maven repository
./mvnw clean install
```

Add it to your `pom.xml`:

```xml
<dependency>
    <groupId>tools.vitruv</groupId>
    <artifactId>tools.vitruv.vitruvocl.language</artifactId>
    <version>0.1.0-SNAPSHOT</version>
</dependency>
```

Snapshots are published to the Maven Central snapshot repository (`https://central.sonatype.com/repository/maven-snapshots/`). VitruviusOCL was part of [Vitruv-DSLs](https://github.com/vitruv-tools/Vitruv-DSLs) before; its former coordinates were `tools.vitruv.dsls:vitruvocl-language`. The Java packages (`tools.vitruv.dsls.vitruvocl.*`) are unchanged.

See [Methodologist-Template](https://github.com/vitruv-tools/Methodologist-Template/tree/vitruviusOCL) for complete working examples.

---

## Syntax

vitruvocl extends plain OCL with cross-metamodel support and follows OCL# semantics.

### Key Differences from Standard OCL

| plain OCL                      | vitruvocl               |
|---                             |---                      |
| `->` for collection navigation | `.` for all navigation  |
| `<>` for inequality            | `!=`                    |
| Null concept                   | Empty collection `[]`   |
| 0-based indexing               | 1-based indexing        |

## Type System

Everything-is-a-collection principle from OCL#:

| Notation | Meaning | Example |
|---|---|---|
| `¡T!` | Singleton (exactly 1) | `self.value` (an `EInt`) |
| `[]` | Empty / null | failed lookup |
| `{T}` | Set (unique, unordered) | |
| `[T]` | Sequence (ordered) | |
| `{{T}}` | Bag (non-unique, unordered) | |
| `⟨T⟩` | OrderedSet (unique, ordered) | |
| `?T?` | Optional (0 or 1) | `self.name` (an `EString` with lower bound 0) |

A single-valued feature with lower bound 0 is optional `?T?` when EMF may return `null` for it:
every reference, and every attribute of an object type (`EString`, `EIntegerObject`, `EDate`, …)
without default value. Attributes of a primitive type (`EInt`, `EBoolean`, …), enums and attributes
with a default value always have a value and stay `¡T!`. This also holds for the Ecore metamodel in
linguistic navigation, e.g. `ENamedElement.name` or `EClassifier.instanceClassName` are `?String?`.

Operations pass an empty `?T?` on instead of failing:

- String operations accept `?String?` receivers and arguments; the result is optional (`?R?`) and
  empty when an operand is (`self.name.toUpper()`, `self.name.matches("[A-Z].*")`,
  `self.name.length()`). `characters()` and `tokenize()` give an empty sequence.
- Unary minus and `abs`/`floor`/`round`/… accept `?T?` and keep it.
- `oclAsType`, `oclIsKindOf` and `oclIsTypeOf` keep the receiver's multiplicity: `?T?` gives `?R?`.
- A cast between classes is checked like at runtime: an upcast keeps `¡T!`, a downcast gives `?R?`
  (an element of another subclass is dropped), e.g. `self.oclAsType(SubA)` on an `Item` is
  `?SubA?`. A cast between classes that no class extends both (EMF has multiple inheritance) is a
  type error, as its result would always be empty — also a cast into another metamodel.
- `?Boolean?` is allowed as invariant, pre- or postcondition (an empty result holds), as `if`
  condition (empty takes the `else` branch), with `not` (stays empty), `implies` (empty makes it
  true) and in iterator bodies, where an empty result counts as `false` (`select` drops the
  element, `reject` keeps it, `forAll` fails). `and`/`or`/`xor` with an empty operand are `false`;
  comparisons with an empty operand are `true`.

`Type` is immutable; collection types are created via factory methods (`Type.set(T)`, `Type.sequence(T)`, etc.).


### Constraint Format

```ocl
-- Comments start with double dash
context MetamodelName::ClassName inv invariantName:
  expression
```

The invariant name is optional:

```ocl
context spaceMission::Spacecraft inv:
  self.mass > 0
```

### Constraint Annotations

Annotations appear between the `:` and the constraint body. Each annotation is optional and may appear at most once per constraint.

```ocl
context spaceMission::Spacecraft inv massCheck:
  @severity WARNING
  @message "Spacecraft mass must be positive"
  self.mass > 0
```

**`@severity`** — sets the severity level reported when the constraint is violated.

| Value | Meaning |
|---|---|
| `CRITICAL` | Blocker-level violation |
| `WARNING` | Default if omitted |
| `MAJOR` | Significant issue |
| `MINOR` | Minor issue |
| `INFO` | Informational only |

**`@message`** — custom violation message (string literal). If omitted, a default message is generated.

### Supported Operations

**Collection:**
- query: `includes(v)`, `excludes(v)`, `includesAll(c)`, `excludesAll(c)`, `count(v)`,
  `size()`, `isEmpty()`, `notEmpty()`, `first()`, `last()`, `at(i)` (1-based)
- modification: `including(v)`, `excluding(v)`, `union(c)`, `intersection(c)`,
  `symmetricDifference(c)`, `append(v)`, `prepend(v)`, `insertAt(i, v)`,
  `subSequence(start, end)`, `reverse()`, `flatten()`, `lift()`
- conversion: `asSet()`, `asBag()`, `asSequence()`, `asOrderedSet()`
- aggregation: `sum()`, `avg()`, `min()`, `max()`

**Iterators:** `select(x | cond)`, `reject(x | cond)`, `collect(x | expr)`,
`collectNested(x | expr)`, `forAll(x | cond)`, `exists(x | cond)`, `one(x | cond)`,
`any(x | cond)`, `isUnique(x | expr)`, `sortedBy(x | expr)`,
`iterate(x; acc : Type = init | expr)`, `closure(x | expr)` — every element reachable by
applying `expr` transitively, each once (e.g. `self.closure(i | i.next)`); a source element only
if `expr` reaches it again; an ordered set in depth-first pre-order for ordered sources. `expr`
must yield elements of the source's type — on mirrors start from `Mirror(ecore::EObject)`, e.g.
`self.introspect().eContents().closure(m | m.eContents())`. A closure that reaches more than
1 000 000 elements (system property `vitruvocl.closure.limit`) stops with an error. `closure` is
a keyword, so a feature named `closure` can no longer be navigated directly

**Classifier:** `allInstances()` — all EMF instances of a type (and its subtypes);
`allDirectInstances()` — instances whose class is exactly the type; `allIndirectInstances()` —
instances of proper subtypes

**Arithmetic:** `+`, `-`, `*`, `/`, unary `-` (integer division and remainder: `div(n)`, `mod(n)`)

**Numeric:** `abs()`, `floor()`, `ceil()`, `ceiling()`, `round()`, `div(n)`, `mod(n)`

**Comparison:** `<`, `<=`, `>`, `>=`, `==`, `!=`

**Boolean:** `and`, `or`, `xor`, `not`, `implies`

**String:** `concat(s)`, `length()`, `toUpper()`, `toLower()`,
`substring(start, end)`, `indexOf(s)`, `equalsIgnoreCase(s)`, `toInteger()`, `toReal()`,
`characters()`, `matches(pattern)`, `substituteAll(pattern, replacement)`,
`substituteFirst(pattern, replacement)`, `tokenize(delimiters)`

**Transactions** (in `post` blocks): `self.attr@pre` reads the value before the transaction;
`OCLisNew`, `OCLisModified` and `OCLisDeleted` test what the transaction did to an object
(`OCLisNew(attr => value, ...)` also checks its values)

**Control Flow:**
```ocl
if condition then expr1 else expr2 endif
let x = expr in body
let x = 1, y = 2 in x + y    -- multiple bindings
```

**Type Operations:**
```ocl
oclIsKindOf(pkg::Type)   -- isinstance check
oclIsTypeOf(pkg::Type)   -- exact type check
oclIsIndirectKindOf(pkg::Type)   -- instance of a proper subtype
oclAsType(pkg::Type)     -- cast
```

The type may also be an enumeration, unqualified as in its literals (`Color`, cf. `Color::RED`)
or qualified (`pkg::Color`). An unqualified name that names both a class and an enumeration, or
two enumerations, is an error — qualify it. Every model element is an `ecore::EObject`.

**EMF data types:** `EInt`, `ELong`, `EShort`, `EByte` and `EBigInteger` are `Integer` (64 bits),
`EFloat` is `Float`, `EDouble` and `EBigDecimal` are `Real`, `EBoolean` is `Boolean`, `EString`
and `EChar` are `String`, an `EEnum` is its enumeration type.

### Classes as Values

A qualified class name in value position is its `ecore::EClass`: `pkg::C.name`,
`self.introspect().eClass() == pkg::C`. Only as the receiver of `allInstances()`,
`allDirectInstances()` or `allIndirectInstances()` (and in a correspondence filter `Type = pkg::C`)
it stands for the type.

| Operation | Result | |
|---|---|---|
| `x.oclType()` | the type of `x` | as in plain OCL, see below |
| `c.oclInstances()` | `{ecore::EObject}` | all instances of a (computed) class `c : ecore::EClass` |
| `c.oclSubtypes()` | `{ecore::EClass}` | direct subclasses in all registered metamodels |
| `c.oclAllSubtypes()` | `{ecore::EClass}` | direct and indirect subclasses (not `c` itself) |
| `ecore::EClass.allInstances()` | `⟨ecore::EClass⟩` | all classes of all registered metamodels |

`allInstances()` of an Ecore class (`ecore::EClass`, `ecore::EPackage`, `ecore::EReference`, …)
ranges over the elements of all registered metamodels — for a V-SUM every package of the EMF
package registry, including Ecore itself; for files the loaded metamodels — and so does a
`context ecore::EClass`. Ecore objects inside models are not reached this way. The metamodel
elements are collected once per evaluation run. The registered metamodels do not change while
Reactions run, so incrementally they add no dependency: a model change never re-evaluates a
constraint because of them.

`allInstances()` needs a type name as receiver; for a class computed as a value
(`self.introspect().eClass()`, an iterator over `ecore::EClass.allInstances()`) use
`c.oclInstances()`.

```ocl
context spaceMission::Spacecraft inv:
  spaceMission::Spacecraft.oclSubtypes().isEmpty()     -- no specialized spacecraft classes
```

**`x.oclType()`** is, as in plain OCL, the type of the value: the (runtime) class of an object
(`ecore::EClass`), the `ecore::EEnum` of an enum value, the Ecore data type of a data value
(`EString`, `EInt`, …); for a collection the distinct types of its elements. The result is an
ordinary Ecore object: its properties are available, the reflective operations only on the
meta-level.

```ocl
context spaceMission::Mission inv:
  self.oclType() == spaceMission::Mission
  and self.oclType().ePackage.name == "spaceMission"   -- a property of the EClass
  and self.#eClass().ePackage#.name == "spaceMission"  -- the same on the meta-level
```

**Context lists:** `context {A, B} inv: …` checks one invariant for the instances of unrelated
classes. `self` offers the features that every listed class has with the same type (and
multiplicity); any other feature access is rejected with the differing types.

```ocl
context {spaceMission::Payload, spaceMission::Astronaut} inv namedThing:
  self.name.size() > 0
```

### Linguistic Navigation (Ecore Meta-Level)

`o.introspect()` returns a read-only *mirror* of a model element on the Ecore meta-level, of type
`Mirror(T)`. A mirror offers only side-effect-free `EObject` operations; `m.element()` returns to
the model element. Results that are model elements are again mirrors, so chains stay on the
meta-level; collections are mapped element-wise.

| Operation on a mirror | Result | Notes |
|---|---|---|
| `eClass()` | `ecore::EClass` | an ordinary Ecore object: `.name`, `.eAllAttributes`, … |
| `eContainer()` | `?Mirror(ecore::EObject)?` | empty for a root |
| `eContainingFeature()` | `?ecore::EStructuralFeature?` | empty for a root |
| `eContents()` | `⟨Mirror(ecore::EObject)⟩` | in containment order |
| `eAllContents()` | `⟨Mirror(ecore::EObject)⟩` | pre-order |
| `eGet(f)` | `{{Unknown}}` | `f : ecore::EStructuralFeature`; empty for a foreign feature; the default value for an unset feature |
| `eIsSet(f)` | `Boolean` | whether `f` is set — tells "not set" from "set to the default" |
| `eIsProxy()` | `Boolean` | whether the element is an unresolved proxy |
| `eResource()` | `?String?` | the URI of the model file that holds the element |
| `element()` | `T` | back to the model level |

Writing operations such as `eSet` are rejected. The type of `eGet(f)` depends on the feature and
is only known at runtime, so it must be cast before any type-dependent use; the cast is checked
(values of another type are dropped). If `f` is statically an `ecore::EReference`, `eGet(f)`
yields mirrors and needs no cast.

```ocl
context spaceMission::Payload inv inSpacecraft:
  self.introspect().eContainer().element().forAll(c | c.oclIsKindOf(spaceMission::Spacecraft))

context spaceMission::Spacecraft inv namedLikeItsClass:
  self.introspect().eClass().eAllAttributes.select(a | a.name == "name")
    .forAll(a | self.introspect().eGet(a).oclAsType(String).notEmpty())
```

In `post` blocks, `@pre` may directly follow `introspect()` or a mirror operation, e.g.
`self.introspect().eContainer()@pre`.

**Shorthand `#…#`:** `x.#e1. … .en#` means `x.introspect().e1. … .en`, followed by `element()`
if the chain ends on mirrors. If it ends on an Ecore object or a plain value, the closing `#`
adds nothing. `#…#` cannot be nested; `@pre` goes inside (`self.#eContainer()@pre#`).

```ocl
context spaceMission::Payload inv inSpacecraft:
  self.#eContainer()#.forAll(c | c.oclIsKindOf(spaceMission::Spacecraft))

context spaceMission::Spacecraft inv:
  self.#eClass().name# == "Spacecraft"     -- self.introspect().eClass().name
```

**Incremental evaluation:** a constraint with linguistic navigation is re-evaluated only after a
change it can see, like any other constraint:

| Operation | Re-evaluated after |
|---|---|
| `eContainer()`, `eContainingFeature()`, `eContents()` | a containment change whose parent or child is of the mirrored class |
| `eAllContents()`, `eResource()` | any containment change (also adding or removing a root) |
| `eGet(f)`, `eIsSet(f)` | a change of any feature of an element of the mirrored class (`f` is only known at runtime) |
| `eClass()`, navigation on Ecore objects, `ecore::….allInstances()` | never: the metamodels are fixed while Reactions run |
| `eIsProxy()` | every transaction: proxy resolution is not in the change stream |

Such a change re-evaluates all context instances of the constraint, as the changed element cannot
be traced back to them. `eAllContents()` and `ecore::….allInstances()` are collected once per
evaluation, like `allInstances()`.

### Cross-Metamodel Constraints

Reference types from multiple metamodels in one expression using fully qualified names:

```ocl
context spaceMission::Spacecraft inv:
  satelliteSystem::Satellite.allInstances()
    .collect(sat | sat.massKg)
    .sum() > self.mass
```

### Correspondence Operator (`~`)

The `~` operator checks whether two objects are related by a Vitruvius correspondence. It always refers to `self` on one side and is used inside collection operations:

| Syntax | Meaning |
|---|---|
| `Collection.select(~)` | Elements that correspond to `self` |
| `Collection.reject(~)` | Elements that do NOT correspond to `self` |
| `Collection.exists(~)` | True if any element corresponds to `self` |
| `Collection.select(~, Tag = "x")` | Filter by correspondence tag |
| `Collection.select(~, Type = pkg::Class)` | Filter by type of corresponding object |
| `Collection.select(~, Tag = "x", Type = pkg::Class)` | Combined tag + type filter |

Requires a `correspondence.ecore` metamodel and at least one `.correspondence` XMI file.

```ocl
context family::Member inv:
  self.firstName == "Homer" implies
    persons::Person.allInstances().select(~, Tag = "Husband").notEmpty()
```

---

## Building from Source

### Prerequisites

- Java 21+
- Maven 3.9+ (or the included Maven wrapper `./mvnw`)
- Node.js + npm (for VSCode extension packaging)
- The Vitruvius framework with the constraint SPI (`tools.vitruv.framework.vsum` 4.0.2-SNAPSHOT or newer)

### Full Build

```bash
./mvnw clean package
```

This builds all four modules in order:
1. `vitruvocl-allinstances/` → efficient `allInstances()` computation used by the evaluator
2. `language/` → `language/target/tools.vitruv.vitruvocl.language-<version>.jar`, plus the standalone CLI `…-cli.jar` (compiler + evaluator)
3. `vitruvocl-language-server/` → `vitruvocl-language-server/target/tools.vitruv.vitruvocl.languageserver-<version>-shaded.jar`
4. `vitruvocl-vscode-extension/` → copies both JARs into `lib/`, then runs `vsce package` → `.vsix`

The root POM inherits from `tools.vitruv:parent` like the other Vitruvius repositories. All
artifacts have the group `tools.vitruv` and the prefix `tools.vitruv.vitruvocl`.

### Build without VSCode Extension

```bash
./mvnw clean package -pl vitruvocl-allinstances,language,vitruvocl-language-server
```

### Run Tests

```bash
./mvnw clean test
```

This skips the long-running tests tagged `slow` (e.g. the incremental oracle). To run them too:

```bash
./mvnw clean test -P all-tests
```

Coverage report: `language/target/site/jacoco/index.html`

---

## Adding an Operation

A new built-in operation touches these places; `OperationCoverageTest`, `ReadmeOperationsTest` and
`OclOperationDocsCoverageTest` fail until the wiring is complete:

1. **Grammar** (`language/src/main/antlr4/.../VitruvOCL.g4`): a labeled alternative in the rule of
   its family, e.g. `| 'trim' '(' ')' # trimOp` in `stringOpCS`, and the keyword in the fallback
   alternative `opMissingParens` of `operationCall` (and in `noArgOpWithArgs` if it takes no
   arguments), so that a misuse gets a helpful message. ANTLR generates a default `visitTrimOp`
   that only visits the children. The name becomes a keyword: a metamodel feature called `trim`
   can no longer be navigated by that name.
2. **Type rule:** a one-line `visitTrimOp` in `TypeCheckVisitor` delegating to the family's typing
   class (`StringOperationTyping`, `CollectionOperationTyping`, `NumericOperationTyping`,
   `IteratorOperationTyping`, `MetamodelOperationTyping`, ...), which holds the rule.
3. **Runtime semantics:** a one-line `visitTrimOp` in `EvaluationVisitor` delegating to the
   family's evaluation class (`StringOperationEvaluation`, ...), which holds the implementation.
4. **Catalog:** `add(STRING, "trim")` in `operations/OclOperations.java`; the catalog drives the
   "did you mean" suggestions.
5. **Documentation:** an entry in `OclOperationDocs` of the language server (hover, completion,
   signature help) and the operation in [Supported Operations](#supported-operations) above.

Without steps 2 and 3 the operation would still compile, but silently fall back to the generated
default, which is why `OperationCoverageTest` checks that every operation of the grammar is
declared in both visitors.

---

## Java API

```java
import java.nio.file.Path;
import tools.vitruv.dsls.vitruvocl.api.ConstraintFiles;
import tools.vitruv.dsls.vitruvocl.api.VitruvOclEngine;
import tools.vitruv.dsls.vitruvocl.result.BatchValidationResult;

// Evaluate all constraints of a project (model/src/main/{constraints.ocl,ecore,instances})
Path project = Path.of(".");
BatchValidationResult result =
    VitruvOclEngine.forProject(project).evaluateFile(ConstraintFiles.projectConstraints(project));

System.out.println("Satisfied: " + result.getSatisfiedConstraints().size());
System.out.println("Violated:  " + result.getViolatedConstraints().size());
```

See `tools.vitruv.dsls.vitruvocl.api.VitruvOclEngine` for the full API: engines for a
`ModelAccess`, a Vitruvius virtual model (`forVsum`), files (`forFiles`) or a project
(`forProject`), each evaluating single constraints, lists and `.ocl` files, with or without a
transaction, and opening incremental sessions. A running incremental session takes changed
constraints with `updateConstraints(list)`: only new or edited constraint texts are compiled and
evaluated; unchanged ones keep their compiled form and current violations, removed ones are
dropped.

### Constraints of a Vitruvius VSUM

`VitruvOclConstraintChecker` registers VitruvOCL constraints at a virtual model through the constraint SPI of the Vitruv framework (`tools.vitruv.framework.vsum.constraints`, available from Vitruv 4.0.2):

```java
import tools.vitruv.dsls.vitruvocl.vitruv.VitruvOclConstraintChecker;

VirtualModel vsum = new VirtualModelBuilder()
    // ...
    .withConstraintChecker(VitruvOclConstraintChecker.fromClasspath("constraints/prices.ocl"))
    .buildAndInitialize();

ConstraintValidationReport report = vsum.validateConstraints();
```

- The constraints are loaded with `fromClasspath(...)`, `fromFiles(...)` or `fromString(...)`.
- Every invariant is a constraint with the id `<metamodel>::<Class>::<invariantName>`, e.g. `shop::Item::positivePrice`; unnamed invariants are numbered per context (`shop::Item#1`). Contexts must name their metamodel.
- `@severity` and `@message` become the severity and message of the violations.
- Each constraint reports the metamodels it reads (`ConstraintDescriptor.metamodels()`), derived from the qualified type names of the invariant: the metamodel of the context first, then all others, e.g. `[shop, billing]` for a navigation from `shop::Item` to `billing::Invoice`. Enum literals compared with `==`/`!=` are not counted.
- The checker is an `EditableConstraintChecker` (language `vitruvocl`), so constraints can be created, updated and deleted while the VSUM is running, e.g. via the REST API of the [Vitruv-Server](https://github.com/vitruv-tools/Vitruv-Server). Invalid sources are rejected with diagnostics (line from 1, column from 0).

VSUMs generated by the Methodologist setup service or the [Vitruv-CLI](https://github.com/vitruv-tools/Vitruv-CLI) (`-c` / `-cs`) register their constraints this way.

---

## License

Eclipse Public License 2.0 — see [LICENSE](LICENSE).

See [NOTICE](NOTICE) for third-party dependency licenses.

## Acknowledgments

- Grammar derived from DeepOCL implementation by Ralph Gerbig and Arne Lange (University of Mannheim)
- Based on OCL# semantics by Steinmann, F., Clarisó, R., Gogolla, M.
