# Lesson 3: Core CPG Enhancements and Semantic Tagger Passes

### Learning Objective

Understand how `atom` augments a freshly built CPG with the data-flow overlay and a chain of semantic tagger passes (SBOM/CDX, PII, trackers, framework routes, sanitizers/validators) that downstream slicing depends on.

### Pre-requisites

- **JDK 23+** and a built `atom`.
- **A target project** (the enhancement runs as part of atom generation).
- **Optional**: a validation config (`chennai.json`) declaring custom validators/sanitizers.

### Conceptual Background

A raw AST has no security semantics. Before slicing can find source→sink flows, the CPG must be enriched with:

1. **Reaching-definition (DDG) edges**, produced by the `OssDataFlow` overlay (the data-flow engine; classic or the low-allocation **Flux** engine). Without these, taint cannot propagate.
2. **Semantic tags**, applied by tagger passes defined in [chen's x2cpg](https://github.com/AppThreat/chen/tree/main/platform/frontends/x2cpg/src/main/scala/io/appthreat/x2cpg/passes/taggers).

Enhancement is orchestrated by [`enhanceCpg`](https://github.com/AppThreat/atom/blob/main/src/main/scala/io/appthreat/atom/Atom.scala). The taggers split into three groups:

**Applied for every language** (when data-flow enhancement is needed):

- [CdxPass](https://github.com/AppThreat/chen/blob/main/platform/frontends/x2cpg/src/main/scala/io/appthreat/x2cpg/passes/taggers/CdxPass.scala) maps SBOM/CDX (`bom.json`) components onto matching calls/identifiers via PURLs.
- `EasyTagsPass` tags common validation/sanitization/auth patterns and, since the crypto taggers widened, the crypto library calls of every language (`crypto`, `crypto-generate`, `crypto-algorithm`; Lesson 10).
- `PhpDependencySinkTagger` turns calls into dependency code that php2atom recorded at the boundary instead of parsing (`vendor/` left out) into reachability sinks, with the package URL the Composer metadata maps them to. A no-op on every other language.
- `SourceIntegrityPass` reports Unicode that hides what the code does: look-alike identifiers, bidirectional controls, hidden characters. Its findings ride on the `sourceIntegrity` array of the usages slice.
- `PythonFrameworkRecognizersPass` recognizes Python web and AI frameworks (`mcp-input`, `ai-model-artifact` among others).
- [ChennaiTagsPass](https://github.com/AppThreat/chen/blob/main/platform/frontends/x2cpg/src/main/scala/io/appthreat/x2cpg/passes/taggers/ChennaiTagsPass.scala) (via `runChennaiTags`) tags framework routes (`framework-route`/`framework-input`/`framework-output`), the npm package calls of JavaScript projects (`library-call`, `http-client`), and the user-declared validators/sanitizers from `--validation-config`.
- `FlowSummaryTagsPass` (Flux engine only) persists per-method flow summaries as `flow-summary` tags, so a later reachables run primes its engine from the atom without recomputing them.

**Applied per language inside the same branch**:

- `PythonTemplateRenderPass` (Python only) bridges a template's interpolation values to renderer calls with `REACHING_DEF` edges.
- The memory-safety overlay runs only for the `memory-safety` command (`needsMemorySafetyOverlay`); every other dataflow-enhanced command skips it, because nothing else reads its tags and on C projects it dominated the run.

**Applied only for JVM frontends** (`java`, `jar`, `jimple`, gated by `applyJvmTaggers`):

- [PiiTagsPass](https://github.com/AppThreat/chen/blob/main/platform/frontends/x2cpg/src/main/scala/io/appthreat/x2cpg/passes/taggers/PiiTagsPass.scala) tags PII/PCI/PHI/secrets by value and name regex.
- [TrackersTagsPass](https://github.com/AppThreat/chen/blob/main/platform/frontends/x2cpg/src/main/scala/io/appthreat/x2cpg/passes/taggers/TrackersTagsPass.scala) tags advertising/analytics SDK calls from `trackers.json`.
- `AndroidServicesTagsPass` tags Android service ingress/egress.

Tags are attached as `TAGGED_BY` edges (via the `newTagNode(...).store()` API in chen), and the reachables engine later treats them as sources, sinks, or sanitizers.

### Real Commands

Generate a Java atom and enhance it with a custom validation config:

```bash
./atom.sh -l java -o app.atom --validation-config chennai.json /path/to/java/project
```

Force regeneration of data-flow dependencies with the Flux engine:

```bash
./atom.sh -l java -o app.atom --with-data-deps /path/to/java/project
```

### Code Example

The real (abbreviated) `enhanceCpg` in [Atom.scala](https://github.com/AppThreat/atom/blob/main/src/main/scala/io/appthreat/atom/Atom.scala):

```scala
private def enhanceCpg(config: AtomConfig, atom: Cpg, reusing: Boolean): Either[String, Unit] =
  config match
    case x: AtomConfig if needsDataFlowEnhancement(x, reusing) =>
        try
          applyDataFlowLayer(x, atom)  // the OssDataFlow overlay: DDG edges
          if x.language.toUpperCase == "PY" then
            new PythonTemplateRenderPass(atom).createAndApply()
          if x.useFluxEngine then
            // per-method flow summaries persisted as `flow-summary` tags (the Flux bundle)
            new FlowSummaryTagsPass(atom, summaries).createAndApply()
          new CdxPass(atom).createAndApply()
          new EasyTagsPass(atom).createAndApply()      // validation, sanitization, crypto, ...
          new PhpDependencySinkTagger(atom).createAndApply()
          new SourceIntegrityPass(atom).createAndApply()  // Unicode look-alikes, bidi controls
          new PythonFrameworkRecognizersPass(atom).createAndApply()
          runChennaiTags(x, atom)
          if needsMemorySafetyOverlay(x) then
            applyMemorySafetyOverlay(atom, x)  // memory-safety command only (atom#397)
          applyJvmTaggers(atom)  // Pii / Trackers / AndroidServices, JVM frontends only
          Right(())
        catch
          case ex: Exception => Left(s"Failed to enhance CPG: ${describeFailure(rootCauseOf(ex))}")
    case _ if reusing =>
        // A reused atom already carries the tags these passes wrote when it was first built.
        // Re-applying them appended a fresh set of TAG nodes on every run, so a reused atom
        // grew without bound. Fresh builds still get tagged in the case below.
        Right(())
    case _ =>
        new EasyTagsPass(atom).createAndApply()
        new PythonFrameworkRecognizersPass(atom).createAndApply()
        applyJvmTaggers(atom)
        Right(())
```

`needsDataFlowEnhancement` returns false when reusing an atom that already has DDG edges, so re-running a slice over an existing atom skips the expensive reaching-definition recompute. The reuse branch applies no tag passes at all: the tags ride in the atom file, and re-applying them would duplicate them on every run.
