package io.appthreat.atom.slicing

import better.files.File
import io.appthreat.atom.Atom.{DEFAULT_SINK_TAGS, DEFAULT_SOURCE_TAGS, FRAMEWORK_INPUT_TAG}
import io.appthreat.x2cpg.Defines.TemplateArgsTag
import io.appthreat.x2cpg.Defines.TemplateTag
import io.appthreat.dataflowengineoss.DefaultSemantics
import io.appthreat.dataflowengineoss.language.*
import io.appthreat.dataflowengineoss.queryengine.{EngineConfig, EngineContext}
import io.appthreat.dataflowengineoss.queryengine.summaries.{FlowSummaryComputer, FlowSummaryTags}
import io.appthreat.dataflowengineoss.semanticsloader.Semantics
import io.appthreat.x2cpg.passes.taggers.TlsConfigTags
import io.shiftleft.codepropertygraph.Cpg
import io.shiftleft.codepropertygraph.generated.{Languages, Operators}
import io.shiftleft.codepropertygraph.generated.nodes.*
import io.shiftleft.semanticcpg.language.*
import io.shiftleft.semanticcpg.utils.ArgumentBinding

import java.io.{BufferedWriter, FileWriter, File as JFile}
import java.nio.file.Files
import java.util.regex.Pattern
import scala.jdk.CollectionConverters.*
import scala.util.{Try, Using}
import io.circe.generic.auto.*
import io.circe.syntax.*

object ReachableSlicing:

  private val logger = org.slf4j.LoggerFactory.getLogger(getClass)

  // Reassigned per run (see calculateReachableSliceAndPersist) to the semantics scoped to the
  // graph's own language: the neutral defaults plus whatever flowsForLanguage adds for it. The
  // previous language-neutral instance matched every graph against every language's summaries -
  // a C graph against the Java request readers, a Java graph against C's bare `free`.
  implicit var semantics: Semantics = DefaultSemantics.memoised
  // Reassigned per run to carry the method flow summaries computed for this atom (the backward query
  // engine uses them to prune provably empty cross-call work). The reaching-def engine choice (Flux
  // vs classic) is made earlier at enhancement time, not here. Reachable slicing runs one project at
  // a time, so a run-scoped var is safe.
  implicit var context: EngineContext = EngineContext(semantics, EngineConfig())

  private val API_TAG              = "api"
  private val FRAMEWORK_TAG        = "framework"
  private val LIBRARY_CALL_TAG     = "library-call"
  private val CLI_SOURCE_TAG       = "cli-source"
  private val DRIVER_SOURCE_TAG    = "driver-source"
  private val HTTP_TAG             = "http"
  private val EVENT_TAG            = "event"
  private val PARSE_TAG            = "parse"
  private val CRYPTO_GENERATE_TAG  = "crypto-generate"
  private val CRYPTO_ALGORITHM_TAG = "crypto-algorithm"
  private val EXPORTED_TAG         = "exported"
  private val PURL_PREFIX          = "pkg.*"
  // A call that makes a middleware, or a middleware passed by name, where it is registered with an
  // application (written by chen's JavaScript taggers).
  private val MIDDLEWARE_TAG = "framework-middleware"

  // The C default sink categories, fixed and ordered by what the reachables contract wants to
  // catch. All five are written by chen's C tagger (EasyTagsPass.tagCPatterns): `library-call`
  // marks the arguments and parameters of external library calls (the json, glibc, regex, decode,
  // wasm, execution, unicode and utf8 name fragments plus the (cuda|curl_|BIO_).* parameters),
  // `http` the parameters of external HTTP methods ((Pistache|Http|Rest|oatpp|HttpClient|
  // HttpRequest|WebSocketClient|HttpResponse|drogon|chrono|httplib|web)(::|\.).* and
  // (kore_|onion_|coro_).*), `cloud` the (Aws|Azure|google|cloud)(::|\.).* parameters, `rpc` the
  // (RpcServer)(::|\.).* parameters and `device-driver` the (CDevice|CDriver)(::|\.).* parameters.
  // A tag absent from a project's graph matches nothing and costs nothing, so the query below is
  // built unconditionally from this list: its cost and its results stay independent of how many
  // unrelated tag names the frontend writes.
  private val C_DEFAULT_SINK_TAGS =
      Seq(LIBRARY_CALL_TAG, HTTP_TAG, "cloud", "rpc", "device-driver")

  // JVM/Android privacy egress: sensitive data on the device flowing out to known
  // trackers, adware and internet-facing services (cloud, AI/LLM, social, ...), or
  // into a local/on-device AI model (on-device-ai).
  private val SENSITIVE_SOURCE_TAG = "(sensitive-data|pii|phi-.*|pci-.*)"
  private val EGRESS_SINK_TAG      = "(service-egress|on-device-ai|tracker|adware)"

  // JVM/Android remote ingress: content fetched from a remote service onto the device
  // (download / read response body) reaching a device-side sink (file write, code
  // execution, deserialization, reflection, framework output, sql).
  private val INGRESS_SOURCE_TAG = "service-ingress"
  private val INGRESS_SINK_TAG =
      "(file-io|code-execution|reflection|serialization|unsafe-deserialization|sql|framework-output)"

  private val JVM_BASED_LANGUAGES =
      Set(Languages.JAVA, Languages.JAVASRC, "JAR", "JIMPLE", "ANDROID", "APK", "DEX")
  private val DYNAMIC_LANGUAGES =
      Set(
        Languages.JSSRC,
        Languages.JAVASCRIPT,
        Languages.PYTHON,
        Languages.PYTHONSRC,
        Languages.RUBYSRC
      )
  private val C_LANGUAGES =
      Set(Languages.NEWC, Languages.C)
  private val JS_LANGUAGES =
      Set(Languages.JSSRC, Languages.JAVASCRIPT)
  private val PYTHON_LANGUAGES =
      Set(Languages.PYTHON, Languages.PYTHONSRC)

  private val DEFAULT_CHUNK_SIZE = 1000

  def calculateReachableSliceAndPersist(
    atom: Cpg,
    config: ReachablesConfig,
    outputBasePath: String,
    chunkSize: Int = DEFAULT_CHUNK_SIZE
  ): Unit =
    val baseFile = File(outputBasePath)
    Option(baseFile.parent).foreach(_.createDirectoryIfNotExists(createParents = true))
    val language = atom.metaData.language.head
    // Scope the semantics to this graph's language before any query runs, and warm the
    // regex-result cache once, single-threaded.
    semantics = Semantics.fromList(
      DefaultSemantics().elements ++ DefaultSemantics.flowsForLanguage(language)
    )
    semantics.loadRegexSemantics(atom)
    // Build method flow summaries up front when requested, so the backward query engine can prune
    // cross-call tasks that provably carry no taint. Prefer the `flow-summary` tags already embedded
    // in the atom (written during enhancement, so they survive a reused/cached atom); only fall back
    // to computing/loading from the JSON sidecar when the atom carries no tags.
    val summaries =
        if config.useSummaries then
          val tagged = FlowSummaryTags.fromCpg(atom)
          if tagged.nonEmpty then tagged
          else
            val cacheDir =
                if config.cacheDir.nonEmpty then config.cacheDir
                else Option(new JFile(outputBasePath).getAbsoluteFile.getParent).getOrElse(".")
            FlowSummaryComputer.loadOrCompute(atom, cacheDir, semantics)
        else Map.empty
    context = EngineContext(
      semantics,
      EngineConfig(
        useSummaries = config.useSummaries,
        summaries = summaries
      )
    )
    // Materialise the graph's lazily-loaded state once, single-threaded, before
    // the parallel query engine reads it concurrently. The engine solves on a thread pool, and a
    // graph fresh off disk still has lazily-deserialized adjacency: threads racing to force the
    // same adjacency could transiently fail (a dropped task, a dropped source) or silently miss
    // edges - a different handful of lost paths per run and, measured on one fixture, a
    // 2888-2937 reachables spread from concurrency alone. Walking every node's edges here makes
    // the lazy loads happen exactly once, deterministically; the parallel engine then races
    // nothing. The cost is proportional to edges and is logged (debug) rather than asserted
    // here - it was sub-second on a 28k-node graph, which says nothing useful about an atom two
    // orders of magnitude larger, and the log is what an operator chasing slicing time needs.
    warmGraph(atom)
    // The various collectors overlap (e.g. a default-tag flow may also be a privacy flow), so the
    // same path can be produced more than once; the uniqueness filter below (canonical survivor
    // per endpoint group + exact-signature suppression) removes the duplicates order-independently.
    // Calls tagged as sanitisers/validators (by ChennaiTagsPass) and the sink categories each
    // covers. A flow that passes through such a call is dropped for the matching categories.
    val sanitizerCalls = collectSanitizerCalls(atom)
    // Calls whose result is a boolean or a number about their arguments (tagged `predicate`).
    val predicateCalls = atom.call.where(_.tag.nameExact(PREDICATE_TAG)).id.toSet
    // Profile-driven neutraliser barriers (validators, sanitisers, encoders, ORM reads). A flow that
    // passes through any of these node ids is dropped. Empty for the default `generic` profile.
    val neutralizerNodeIds = collectNeutralizerNodeIds(atom, config.profile.neutralizerTags)
    // One pattern matching any tag name this run treats as a source or sink. Rendered paths keep
    // operator calls carrying one of these tags (see createSliceNode): Python lowers sources such
    // as `request.form["n"]` to `<operator>.indexAccess`, so an untagged-operator-only filter
    // would silently unroot exactly those flows.
    val sourceSinkTagPattern = Pattern.compile(
      s"(${(config.sourceTag ++ config.sinkTag).mkString("|")})"
    )
    val sinkTagPattern = Pattern.compile(s"(${config.sinkTag.mkString("|")})")
    // Materialise BEFORE the stateful filters. The collectors and the query
    // engine underneath produce the same SET of paths on a given graph, but their arrival ORDER
    // is not deterministic (the engine's virtual-thread task pool completes in scheduling order,
    // so its result table order varies run to run). A streaming first-wins uniqueness filter
    // then keeps a different representative of each same-endpoint group per run, and the
    // downstream containment dedup absorbs a different number of entries - a measured 2888-2937
    // spread on one fixture from ordering alone. Selecting survivors canonically (minimum
    // id-signature per endpoint group) makes the SET of emitted entries independent of arrival
    // order.
    //
    // What this does NOT do, stated plainly: the emitted ORDER still follows arrival, so an
    // output file is only byte-stable where arrival is. That holds on the small gates
    // (express-sample is byte-identical) and does not on a large python target, where the count
    // is now stable but the entry order need not be. And the canonical choice is not the old
    // choice: java-sec-code keeps its 1195 entries with 2 of them swapped for the other
    // truncation variant of one `XSSFCell -> cell` finding. That is the fix working - the old
    // variant was whichever the scheduler delivered first - but it is a real output change, and
    // a claim of byte-identity there would be false.
    val collectedPaths = collectFlowSlices(atom, config, language)
        .iterator
        .flatten
        // first, so that every check below judges the path that is reported
        .flatMap(path =>
            if JS_LANGUAGES.contains(language) then fromLastSourceVisit(path) else Some(path)
        )
        .filterNot(isLibrarySourcedFlow)
        .filterNot(isSanitized(_, sanitizerCalls, sinkTagPattern))
        .filterNot(passesThroughPredicate(_, predicateCalls))
        .filterNot(passesThroughNeutralizer(_, neutralizerNodeIds))
        .filterNot(isMetaClassAdapterFlow)
        .filterNot(endsAtNonSink(_, language, sinkTagPattern))
        // a crypto flow ends at the operation and needs no sink (atom#438)
        .filterNot(path =>
            JS_LANGUAGES.contains(language) && !isCryptoFlow(path, config) &&
                (isUnsunkFlow(path, sinkTagPattern) || isApiChaining(path, sinkTagPattern))
        )
        .toVector
    val findingPaths =
        if JS_LANGUAGES.contains(language) then
          withoutCoveredStarts(collectedPaths, config, sinkTagPattern)
        else collectedPaths
    // Each path's endpoint key and signature, computed ONCE. Both are O(path length) string
    // builds over every collected path, and the group fold plus the emit filter each need both -
    // deriving them twice doubled that work on the largest inputs, which is where this whole
    // code path is slow to begin with.
    val keyed: Vector[(Option[String], String, Path)] =
        findingPaths.map(path => (endpointKeyOf(path), pathSignatureOf(path), path))
    // The canonical (minimum) signature per endpoint group, computed from the whole materialised
    // collection order-independently - which path of a group survives no longer depends on
    // collector or engine scheduling. A mutable map because this runs over every collected path
    // and an immutable `updated` fold rebuilt the map once per entry.
    val canonicalSurvivor = scala.collection.mutable.HashMap.empty[String, String]
    keyed.foreach { case (keyOpt, sig, _) =>
        keyOpt.foreach { key =>
          val current = canonicalSurvivor.get(key)
          if current.isEmpty || sig < current.get then canonicalSurvivor.update(key, sig)
        }
    }
    // Debug hook (CHEN_SLICE_DEBUG=<dir>): the sorted signature multiset of the collected
    // paths - a fingerprint of the ENGINE's output set, independent of ordering and of every
    // filter below it. Diffing this across runs on one fixed atom answers "does the engine
    // itself vary?" without touching anything else.
    Option(System.getenv("CHEN_SLICE_DEBUG")).filter(_.nonEmpty).foreach { dir =>
      // The directory is created: a debug hook that throws because the operator did not
      // pre-create the path is a diagnostic that costs a whole run to learn.
      val target = better.files.File(dir).createDirectoryIfNotExists(createParents = true)
      (target / "collected-sigs.txt").write(keyed.map(_._2).sorted.mkString("\n"))
    }
    val seenSignatures = scala.collection.mutable.HashSet.empty[String]
    // The rendering of a node depends on the node and the run's tag pattern only, and the same
    // nodes recur across thousands of flows (every flow from one entrypoint shares its source).
    // Rendered once per node: rendering walks tags, the file, the method and the callee each time.
    val renderedNodes = scala.collection.mutable.HashMap.empty[Long, RenderedNode]
    val flowIterator = keyed.iterator
        .filter { case (keyOpt, signature, _) =>
            // Keep the canonical representative of each endpoint group, once. `seenSignatures`
            // still earns its place: two collectors can yield the identical path, and both
            // copies carry the group's surviving signature.
            keyOpt.exists(key => canonicalSurvivor.get(key).contains(signature)) &&
            seenSignatures.add(signature)
        }
        .map { case (_, _, path) =>
            toSlice(path, sourceSinkTagPattern, sinkTagPattern, renderedNodes)
        }
        // Backstop: never emit an entry with no evidence. A path whose every element renders to
        // None (untagged operator calls, bare identifiers) carries a purl attribution at best and
        // no flow at all - consumers that count entries would count it as a real finding.
        .filter(_.flows.nonEmpty)

    // Canonicalise before writing: the collectors query overlapping source/sink sets, so one
    // finding routinely arrives as several entries - the path, a truncation of it (ending at an
    // argument or starting at an intermediate), and the same path again from another collector.
    // Deduplicate on the canonical form (see deduplicateFlows) so each finding is emitted once.
    val canonicalFlows = deduplicateFlows(flowIterator.toVector, sinkTagPattern)

    // Flows that live inside the instances of one template are the same finding
    // seen once per instantiation: one entry, naming every instantiation's
    // arguments.
    val exportedFlows =
        if !config.includeCryptoFlows || !JS_LANGUAGES.contains(language) then Vector.empty
        else
          exportedCryptoPaths(
            atom,
            canonicalFlows,
            path =>
                isLibrarySourcedFlow(path) ||
                    isSanitized(path, sanitizerCalls, sinkTagPattern) ||
                    passesThroughPredicate(path, predicateCalls) ||
                    passesThroughNeutralizer(path, neutralizerNodeIds)
          )
              .map(toSlice(_, sourceSinkTagPattern, sinkTagPattern, renderedNodes))
              .filter(_.flows.nonEmpty)
    val registrations =
        if JS_LANGUAGES.contains(language) then middlewareRegistrations(atom) else Vector.empty
    val groupedFlows = groupInstanceFlows(canonicalFlows, instanceMethodsOf(atom)) ++
        exportedFlows ++ registrations ++ standaloneCryptoFlows(
          atom,
          config,
          canonicalFlows ++ exportedFlows,
          sourceSinkTagPattern,
          renderedNodes
        )

    // Chunks of an earlier run into the same path would otherwise survive next to fewer new ones,
    // and consumers that read `<base>_N.json` until the first gap would pick up stale flows.
    removeChunkFiles(outputBasePath)
    val chunkedIterator = groupedFlows.grouped(chunkSize).zipWithIndex
    var hasFlows        = false

    chunkedIterator.foreach { case (chunk, index) =>
        hasFlows = true
        val fileName =
            if index == 0 then s"$outputBasePath.json" else s"${outputBasePath}_$index.json"
        SliceFiles.writeAtomically(File(fileName))(_.writeText(chunk.asJson.noSpaces))
    }

    if !hasFlows then
      handleEmptySlices(atom, config)
      SliceFiles.writeAtomically(File(s"$outputBasePath.json"))(_.writeText("[]"))
  end calculateReachableSliceAndPersist

  /** One entry for each registration of a package's middleware. An application runs a registered
    * middleware for every request it serves, so the package is reached although no value from
    * outside enters its call. The entry is the registration alone and states no data flow.
    * Registrations without a package URL are left out, and the entries are ordered by location.
    */
  private[slicing] def middlewareRegistrations(atom: Cpg): Vector[ReachableFlows] =
    val tagPattern = Pattern.compile(MIDDLEWARE_TAG)
    val tagged     = atom.tag.nameExact(MIDDLEWARE_TAG)
    (tagged.call.l ++ atom.tag.nameExact(MIDDLEWARE_TAG).identifier.l)
        .flatMap { node =>
          val (rendered, purls) = createSliceNode(node, tagPattern)
          rendered.filter(_ => purls.nonEmpty).map(n => ReachableFlows(List(n), purls))
        }
        .map { entry =>
          val node = entry.flows.head
          val key = (
            node.parentFileName,
            node.lineNumber.map(_.intValue()).getOrElse(0),
            node.columnNumber.map(_.intValue()).getOrElse(0),
            node.code,
            entry.purls.toList.sorted.mkString(" ")
          )
          key -> entry
        }
        .distinctBy(_._1)
        .sortBy(_._1)
        .map(_._2)
        .toVector
  end middlewareRegistrations

  /** Whether a path ends at a cryptographic operation that `--include-crypto` asked about. */
  private def isCryptoFlow(path: Path, config: ReachablesConfig): Boolean =
      config.includeCryptoFlows && path.elements.lastOption.exists {
          case call: Call => call.tag.name.l.contains(CRYPTO_GENERATE_TAG)
          case _          => false
      }

  /** The flows into the crypto operations that no framework input reaches from the parameters of
    * exported functions, which are the entry points of a library. One flow for each operation and
    * parameter, the shortest of those that `isDropped` lets through.
    */
  private def exportedCryptoPaths(
    atom: Cpg,
    flows: Vector[ReachableFlows],
    isDropped: Path => Boolean
  ): Vector[Path] =
    val reachedByInput = flows.iterator
        .filter(_.flows.headOption.exists(_.tags.split(", ").contains(FRAMEWORK_INPUT_TAG)))
        .flatMap(_.flows.iterator.map(_.id))
        .toSet
    val operations = atom.tag.nameExact(CRYPTO_GENERATE_TAG).call
        .filterNot(_.method.isExternal)
        .filterNot(call => reachedByInput.contains(call.id))
        .l
    lazy val parameters = atom.tag.nameExact(EXPORTED_TAG).method.internal.parameter
        .filterNot(_.name == "this")
        .l
    if operations.isEmpty || parameters.isEmpty then Vector.empty
    else
      operations.iterator.reachableByFlows(parameters.iterator).l
          .flatMap(fromLastSourceVisit)
          .filter(_.elements.headOption.exists(_.isInstanceOf[MethodParameterIn]))
          .filterNot(isDropped)
          .groupBy(path => (path.elements.head.id(), path.elements.last.id()))
          .values
          .map(_.minBy(path => (path.elements.size, pathSignatureOf(path))))
          .toVector
          .sortBy(pathSignatureOf)
  end exportedCryptoPaths

  /** A call tagged `crypto-algorithm` states an algorithm the project uses, whether or not the
    * algorithm reaches an operation inside the analysed code: `md5($data)` is both at once
    * (atom#438), and `ALG = SHA1()` kept in a class attribute is handed to code no flow follows
    * (cdxgen#1047). One entry for each such call that is part of no other flow. A call written
    * inside another call that is reported and tagged `crypto-algorithm` itself, such as the
    * `SHA1()` of an unreached `HOTP(key, 6, SHA1())`, is already stated by the outer call's code.
    */
  private def standaloneCryptoFlows(
    atom: Cpg,
    config: ReachablesConfig,
    flows: Vector[ReachableFlows],
    tagPattern: Pattern,
    renderedNodes: scala.collection.mutable.HashMap[Long, RenderedNode]
  ): Vector[ReachableFlows] =
      if !config.includeCryptoFlows then Vector.empty
      else
        val reported = flows.iterator.flatMap(_.flows.iterator.map(_.id)).toSet
        val algorithmCalls = atom.tag.nameExact(CRYPTO_ALGORITHM_TAG).call
            // the same scope as the flows: the project's code, not its dependencies'
            .filterNot(_.method.isExternal)
            .l.distinctBy(_.id)
        // An operator call (`hashlib.sha256` read as a value) is not rendered unless a source or
        // sink tag names it or it is a PHP constant, so it yields no entry and cannot stand for
        // the calls inside it.
        val standalone = algorithmCalls
            .map(call =>
                call -> toSlice(Path(List(call)), tagPattern, tagPattern, renderedNodes)
            )
            .filter { case (call, entry) => entry.flows.nonEmpty && !reported.contains(call.id) }
        val stating = algorithmCalls.iterator.map(_.id)
            .filter(id => reported.contains(id)).toSet ++ standalone.map(_._1.id)
        standalone
            .filterNot { case (call, _) => isWrittenInside(call, stating) }
            .sortBy { case (c, _) =>
                (
                  c.method.filename,
                  c.lineNumber.map(_.intValue).getOrElse(0),
                  c.columnNumber.map(_.intValue).getOrElse(0),
                  c.code
                )
            }
            .map(_._2)
            .toVector

  /** Whether one of the calls around this one, within its method, is among `ids` and shows this
    * call's code in its own.
    */
  private def isWrittenInside(call: Call, ids: Set[Long]): Boolean =
      Iterator
          .iterate(call.astParentOption)(_.flatMap(_.astParentOption))
          .takeWhile(_.exists(!_.isInstanceOf[Method]))
          .flatten
          .exists {
              case outer: Call => ids.contains(outer.id) && outer.code.contains(call.code)
              case _           => false
          }

  /** Delete the numbered chunks (`<base>_1.json`, `<base>_2.json`, ...) written for this base path.
    */
  private[slicing] def removeChunkFiles(outputBasePath: String): Unit =
    val base   = File(outputBasePath)
    val prefix = s"${base.name}_"
    // A run killed between writing a slices file and renaming it into place leaves its hidden
    // temporary file (see SliceFiles.writeAtomically) next to the chunks; it goes with them.
    val tempPrefix = s".${base.name}"
    def isStale(f: File) =
        f.isRegularFile && (
          (f.name.startsWith(prefix) && f.name.endsWith(".json") &&
              f.name.stripPrefix(prefix).stripSuffix(".json").forall(_.isDigit) &&
              f.name.length > prefix.length + ".json".length) ||
              (f.name.startsWith(tempPrefix) && f.name.endsWith(".tmp"))
        )
    // Only the directory's own entries. better-files' `list(filter)` walks the whole tree below
    // it, which reaches unreadable directories (`/tmp/systemd-private-*`) and would delete
    // same-named files in subdirectories. Clean-up is best effort: a directory that cannot be
    // listed does not fail the run.
    Option(base.parent).filter(_.isDirectory).foreach { dir =>
        Try(Using.resource(Files.newDirectoryStream(dir.path)) { entries =>
            entries.asScala.map(File(_)).filter(isStale).toList
        }).getOrElse(Nil).foreach(_.delete(swallowIOExceptions = true))
    }
  end removeChunkFiles

  /** Force every node's in/out edges (and their endpoints) to materialise, single-threaded. See the
    * call site for why this precedes the parallel query engine.
    */
  private def warmGraph(atom: Cpg): Unit =
    val started   = System.nanoTime()
    var nodeCount = 0L
    // Counted, and the count logged. Two reasons, neither cosmetic: the endpoint reads exist
    // ONLY for their side effect (forcing a lazy deserialization), and a result nothing observes
    // is the shape a compiler is entitled to optimise away - accumulating it makes the work
    // load-bearing. And the cost of this walk is proportional to edges, so an operator chasing
    // slicing time on a large atom needs the number rather than an assurance.
    var edgeCount = 0L
    val nodes     = atom.graph.nodes()
    while nodes.hasNext do
      val node = nodes.next()
      nodeCount += 1
      val outE = node.outE()
      while outE.hasNext do
        val e = outE.next()
        if e.inNode() != null then edgeCount += 1
        e.outNode()
      val inE = node.inE()
      while inE.hasNext do
        val e = inE.next()
        if e.outNode() != null then edgeCount += 1
        e.inNode()
    logger.debug(
      s"warmGraph materialised $nodeCount nodes / $edgeCount edge endpoints in " +
          s"${(System.nanoTime() - started) / 1000000L} ms"
    )
  end warmGraph

  private def collectFlowSlices(
    atom: Cpg,
    config: ReachablesConfig,
    language: String
  ): Iterator[Iterator[Path]] =
    val defaultTagsMode =
        config.sourceTag == DEFAULT_SOURCE_TAGS && config.sinkTag == DEFAULT_SINK_TAGS
    val sourceTagRegex = raw"""(${config.sourceTag.mkString("|")})"""
    val sinkTagRegex   = raw"""(${config.sinkTag.mkString("|")})"""

    val basicFlows = Iterator(
      if language == Languages.RUBYSRC then
        collectRubyFlows(atom, sourceTagRegex, sinkTagRegex)
      else collectBasicFlows(atom, sourceTagRegex, sinkTagRegex)
    )

    val defaultFlows = if defaultTagsMode then
      collectDefaultTagFlows(atom, sourceTagRegex).iterator
    else Iterator.empty

    val cryptoFlows = if config.includeCryptoFlows then
      collectCryptoFlows(atom, language).iterator
    else Iterator.empty

    val languageFlows = collectLanguageSpecificFlows(
      atom,
      config,
      language,
      defaultTagsMode,
      sourceTagRegex,
      sinkTagRegex
    )

    val privacyFlows = collectJvmDataPrivacyFlows(atom, language)
    val ingressFlows = collectJvmRemoteIngressFlows(atom, language)

    basicFlows ++ defaultFlows ++ cryptoFlows ++ languageFlows ++ privacyFlows ++ ingressFlows
  end collectFlowSlices

  /** Collects flows where sensitive/PII data on the device reaches a data-egress sink (trackers,
    * adware, or internet-facing service SDKs). Only runs for JVM/Android frontends, where the
    * [[io.appthreat.x2cpg.passes.taggers.PiiTagsPass]], `TrackersTagsPass` and
    * `AndroidServicesTagsPass` produce the relevant tags.
    */
  private def collectJvmDataPrivacyFlows(
    atom: Cpg,
    language: String
  ): Iterator[Iterator[Path]] =
    if !JVM_BASED_LANGUAGES.contains(language) then return Iterator.empty

    def sensitiveLiterals    = atom.tag.name(SENSITIVE_SOURCE_TAG).literal
    def sensitiveIdentifiers = atom.tag.name(SENSITIVE_SOURCE_TAG).identifier
    def sensitiveParameters  = atom.tag.name(SENSITIVE_SOURCE_TAG).parameter

    def fromSensitive(sinks: Traversal[CfgNode]) =
        sinks.reachableByFlows(sensitiveLiterals, sensitiveIdentifiers, sensitiveParameters)

    Iterator(
      fromSensitive(atom.tag.name(EGRESS_SINK_TAG).call),
      fromSensitive(atom.tag.name(EGRESS_SINK_TAG).call.argument.isIdentifier),
      fromSensitive(atom.tag.name(EGRESS_SINK_TAG).call.argument.isLiteral),
      fromSensitive(atom.tag.name(EGRESS_SINK_TAG).parameter)
    )
  end collectJvmDataPrivacyFlows

  /** Collects ingress flows where remote content fetched onto the device (tagged `service-ingress`
    * by the `AndroidServicesTagsPass` on HTTP/cloud data-receiving calls) reaches a device-side
    * sink: file write, code execution, deserialization, reflection, framework output or SQL. This
    * models remote-content -> device flows (download / fetch), the inverse of the device -> egress
    * privacy flows. Only runs for JVM/Android frontends.
    */
  private def collectJvmRemoteIngressFlows(
    atom: Cpg,
    language: String
  ): Iterator[Iterator[Path]] =
    if !JVM_BASED_LANGUAGES.contains(language) then return Iterator.empty

    def ingressSources = atom.tag.name(INGRESS_SOURCE_TAG).call

    def toDeviceSink(sinks: Traversal[CfgNode]) = sinks.reachableByFlows(ingressSources)

    Iterator(
      toDeviceSink(atom.tag.name(INGRESS_SINK_TAG).call),
      toDeviceSink(atom.tag.name(INGRESS_SINK_TAG).call.argument.isIdentifier),
      toDeviceSink(atom.tag.name(INGRESS_SINK_TAG).parameter)
    )

  /** True for a flow whose SOURCE - its first element - lives in library code. A finding must be
    * rooted in the analyzed project: with dependency bodies in the graph (`--frontend-args
    * python-deps=full`), flows sourced inside the library (flask internals tagged framework-input,
    * urllib3 internals tagged http, ...) exist by the thousand and a reachables run that reports
    * them is unreadable - they are facts about the library, not findings about the project.
    * Exploration still traverses library code freely (a project-sourced flow through the library to
    * any sink survives); only reporting is scoped.
    *
    * A no-op wherever dependency code is not in the graph: sources are tagged nodes of the
    * project's own code there, and those methods are internal.
    */
  private def isLibrarySourcedFlow(path: Path): Boolean =
      path.elements.headOption.exists {
          case m: MethodParameterIn => m.method.isExternal
          case e: Expression        => e.method.isExternal
          case m: Method            => m.isExternal
          case _                    => false
      }

  /** The node-id sequence of a path, rendered as a comparable string. Two paths with the same
    * signature traverse the identical route and are interchangeable for every downstream filter and
    * renderer, which is what makes the signature usable both as the exact-duplicate key and as the
    * canonical survivor tie-break.
    */
  private def pathSignatureOf(path: Path): String =
      path.elements.map(_.id()).mkString("-")

  /** The uniqueness group of a path: same first node, same last node, same length. Historically the
    * first-arrived member of each group was kept; survivor selection is now the group's minimum
    * signature, so which member survives no longer depends on collector or engine scheduling. Paths
    * of differing length between the same endpoints are distinct groups and are both retained as
    * distinct flows. `None` for a path with no elements (never kept).
    */
  private def endpointKeyOf(path: Path): Option[String] =
      path.elements.headOption.zip(path.elements.lastOption).map { (head, last) =>
          s"${head.id()}->${last.id()}#${path.elements.size}"
      }

  /** Reduce the collected entries to one entry per finding, on a canonical form rather than by
    * ranking.
    *
    * The engine is queried once per (sink set, source set) combination, and those sets overlap by
    * design, so a single source -> sink finding typically arrives as several entries that differ
    * only in where they were cut: the path to the sink call, the path ending at one of the sink's
    * arguments, the same path truncated earlier in the source (starting at an intermediate instead
    * of the tagged source), and its continuation through the sink's return into the caller.
    *
    * Two steps, both canonical rather than ranked:
    *
    *   1. Terminus normalisation - a flow TERMINATES at its sink. An entry whose last node is not
    *      itself a sink is a continuation variant; it is cut right after the last sink-tagged CALL
    *      it traverses (calls only - never an argument, which would cut one node too early). An
    *      entry whose terminus IS a sink (e.g. data reaching a framework output after passing a sql
    *      call) is a distinct downstream finding and is left whole.
    *
    * 2. Containment dedup - entries are the SAME finding when one's rendered node sequence is a
    * contiguous subsequence of the other's (or equal): they traverse the identical route, just
    * reported at different truncation points. The kept representative is the maximal sequence of
    * each such group - not a ranking between findings, since there is only one route in the group
    * and the maximal form is the only one that shows both the tagged source and the sink. Distinct
    * routes - sequences not contained in one another - are always both kept.
    *
    * Entries with fewer than two rendered nodes, or whose first and last node are the same, are
    * zero-information (source == sink) and dropped outright.
    *
    * Deterministic regardless of collector/iterator order: candidates are processed longest-first
    * with the id-signature as tie-break, and entries with equal signatures render identically.
    */
  private[slicing] def deduplicateFlows(
    entries: Vector[ReachableFlows],
    sinkTagPattern: Pattern
  ): Vector[ReachableFlows] =
    val normalised = entries.flatMap(normaliseTerminus(_, sinkTagPattern))
        .filter { entry =>
            entry.flows.lengthCompare(1) > 0 && entry.flows.head.id != entry.flows.last.id
        }
    if normalised.lengthCompare(2) < 0 then return normalised
    val keep = dedupKeepMask(normalised.map(_.flows.iterator.map(_.id).toArray))
    normalised.indices.filter(keep(_)).map(normalised).toVector

  /** The containment dedup of [[deduplicateFlows]] over node-id sequences (each at least two long):
    * `keep(i)` is false exactly when an earlier-processed kept sequence contains sequence `i` as a
    * contiguous run (equality included).
    *
    * The processing order is that of the canonical `#id1#id2#...#` signature string - longest
    * string first, then lexicographic - so the survivors are those of the string-based formulation,
    * which is what fixes the output as deterministic. The test itself runs on the id arrays: kept
    * sequences are indexed by each adjacent id pair, so a candidate is only compared with the kept
    * sequences in which its own first two ids occur next to each other, at those offsets. Formerly
    * every candidate concatenated the entry lists of its endpoint nodes and ran a `String.contains`
    * over each - with hub nodes in thousands of flows that was a tenth of the whole reachables
    * stage.
    */
  private[slicing] def dedupKeepMask(ids: IndexedSeq[Array[Long]]): Array[Boolean] =
    def signature(seq: Array[Long]): String =
      val sb = new java.lang.StringBuilder(seq.length * 8)
      seq.foreach(id => sb.append('#').append(id))
      sb.append('#').toString
    val signatures = ids.map(signature)
    val order      = ids.indices.sortBy(i => (-signatures(i).length, signatures(i)))

    // (first id, second id) -> (kept sequence, offset of the pair in it)
    val byBigram = scala.collection.mutable.HashMap.empty[
      (Long, Long),
      scala.collection.mutable.ArrayBuffer[Long]
    ]
    def pack(j: Int, offset: Int): Long = (j.toLong << 32) | (offset.toLong & 0xffffffffL)

    def containsAt(container: Array[Long], offset: Int, seq: Array[Long]): Boolean =
      if container.length - offset < seq.length then return false
      var k = 2 // the bigram already matched
      while k < seq.length && container(offset + k) == seq(k) do k += 1
      k == seq.length

    val keep = Array.fill(ids.size)(false)
    order.foreach { i =>
      val seq = ids(i)
      val contained = byBigram.get((seq(0), seq(1))).exists(_.exists { packed =>
          containsAt(ids((packed >>> 32).toInt), packed.toInt, seq)
      })
      if !contained then
        keep(i) = true
        var p = 0
        while p + 1 < seq.length do
          byBigram.getOrElseUpdate(
            (seq(p), seq(p + 1)),
            scala.collection.mutable.ArrayBuffer.empty
          ) +=
              pack(i, p)
          p += 1
    }
    keep
  end dedupKeepMask

  /** A flow terminates at its sink: when an entry's last node is not itself sink-tagged but the
    * path traverses a sink-tagged call, everything after that call is a continuation into the
    * caller and the entry is cut back to the call. Purls accumulated on the cut nodes stay on the
    * entry - package attribution is metadata, not evidence.
    */
  private def normaliseTerminus(
    entry: ReachableFlows,
    sinkTagPattern: Pattern
  ): Option[ReachableFlows] =
    val flows = entry.flows
    def carriesSinkTag(node: SliceNode): Boolean =
        node.tags.split(",").exists((t: String) => sinkTagPattern.matcher(t.trim).matches)
    if carriesSinkTag(flows.last) then Some(entry)
    else
      val cutAt = flows.lastIndexWhere { n => n.label == "CALL" && carriesSinkTag(n) }
      if cutAt <= 0 then Some(entry)
      else Some(entry.copy(flows = flows.take(cutAt + 1)))

  /** What the grouping needs about the methods that are the instances of a template, by METHOD full
    * name: the template's tag value and the position every instance of one template shares, with
    * the arguments this instance was written with (empty when the instance carries none), and the
    * template's tag value alone (what a rendered call names as its callee). `parentOf` names the
    * full name of the method a slice node sits in, by the node's id.
    */
  private[slicing] final case class InstanceMethods(
    byFullName: Map[String, ((String, Int, Int), String)],
    parentOf: Long => Option[String]
  ):
    def templateOfFullName(fullName: String): Option[String] = byFullName.get(fullName).map(_._1._1)

  private def instanceMethodsOf(atom: Cpg): InstanceMethods =
    val byFullName =
        atom.method.l.flatMap { m =>
            m.tag.nameExact(TemplateTag).value.headOption.map { template =>
              val args = m.tag.nameExact(TemplateArgsTag).value.headOption.getOrElse("")
              m.fullName -> (
                (
                  template,
                  m.lineNumber.map(_.toInt).getOrElse(0),
                  m.columnNumber.map(_.toInt).getOrElse(0)
                ),
                args
              )
            }
        }.toMap
    val parentOf = (id: Long) =>
        scala.util.Try(atom.graph.node(id)).toOption.flatMap(Option(_)).collect {
            case node: CfgNode => node.method.fullName
        }
    InstanceMethods(byFullName, parentOf)
  end instanceMethodsOf

  /** The instance group of one entry: every node of the flow sits in the same instance of one
    * template, which the full name of the node's method identifies. A flow that leaves the
    * template's instances, or whose nodes disagree about the instance, has no group and is emitted
    * as it is.
    */
  private def instanceGroupOf(
    entry: ReachableFlows,
    instances: InstanceMethods
  ): Option[((String, Int, Int), String)] =
    val parents = entry.flows.map(n => instances.parentOf(n.id))
    val keys    = parents.map(_.flatMap(instances.byFullName.get))
    if entry.flows.isEmpty || keys.exists(_.isEmpty) || parents.distinct.size != 1 then None
    else keys.head

  /** The rendered flow stripped of what only the instantiation knows: the node ids, the types the
    * arguments wrote, and the parent method's signature. Two entries of one group differ in nothing
    * else, and a call's resolved callee that is itself an instance names its template.
    */
  private final case class FlowShape(
    label: String,
    name: String,
    fullName: String,
    isExternal: Boolean,
    code: String,
    parentMethodName: String,
    parentPackageName: String,
    parentClassName: String,
    parentFileName: String,
    lineNumber: Int,
    columnNumber: Int,
    tags: String
  )

  private def shapeOf(entry: ReachableFlows, instances: InstanceMethods): List[FlowShape] =
      entry.flows.map { n =>
          FlowShape(
            n.label,
            n.name,
            instances.templateOfFullName(n.fullName).getOrElse(n.fullName),
            n.isExternal,
            n.code,
            n.parentMethodName,
            n.parentPackageName,
            n.parentClassName,
            n.parentFileName,
            n.lineNumber.map(_.intValue()).getOrElse(0),
            n.columnNumber.map(_.intValue()).getOrElse(0),
            n.tags
          )
      }

  /** The instances of one template print their shared flows once: the flow every instantiation has
    * is one entry with an `instances` list naming each instance's `template-args`, and a flow only
    * some instances have lists only those. The entry shown is the one whose dash-joined node ids
    * sort first as strings, so the choice does not follow arrival order. A flow outside the
    * instances of a template, or one two instances route differently, is emitted as it is.
    */
  private[slicing] def groupInstanceFlows(
    entries: Vector[ReachableFlows],
    instances: InstanceMethods
  ): Vector[ReachableFlows] =
      if instances.byFullName.isEmpty then entries
      else
        val keyed = entries.map { entry =>
            (instanceGroupOf(entry, instances), shapeOf(entry, instances), entry)
        }
        val membersByGroup = keyed.collect { case (Some(group), shape, entry) =>
            ((group._1, shape), (group._2, entry))
        }.groupMap(_._1)(_._2)
        val emitted = scala.collection.mutable.HashSet.empty[((String, Int, Int), List[FlowShape])]
        keyed.flatMap {
            case (Some(group), shape, _) =>
                if emitted.add((group._1, shape)) then
                  val members        = membersByGroup((group._1, shape))
                  val args           = members.map(_._1).filter(_.nonEmpty).distinct.sorted.toList
                  val representative = members.minBy(_._2.flows.map(_.id).mkString("-"))
                  Vector(representative._2.copy(instances = args))
                else Vector.empty
            case (None, _, entry) => Vector(entry)
        }.toVector
  end groupInstanceFlows

  /** Collects the ids of nodes that act as profile neutraliser barriers: calls carrying any of the
    * profile's tags, calls to methods carrying them, and the parameters/identifiers/returns of such
    * methods. Language-agnostic - it relies purely on tags emitted by the taggers.
    */
  private def collectNeutralizerNodeIds(atom: Cpg, tags: Set[String]): Set[Long] =
      if tags.isEmpty then Set.empty
      else
        val tagRegex      = s"(${tags.mkString("|")})"
        val taggedCalls   = atom.tag.name(tagRegex).call.id.l
        val taggedMethods = atom.tag.name(tagRegex).method
        val callsToTagged = taggedMethods.callIn(using NoResolve).id.l
        val taggedParams  = atom.tag.name(tagRegex).parameter.id.l
        val taggedIdents  = atom.tag.name(tagRegex).identifier.id.l
        (taggedCalls ++ callsToTagged ++ taggedParams ++ taggedIdents).toSet

  /** True if the flow passes through a neutraliser barrier (the node itself, or the call enclosing
    * it). Used to drop flows that are validated/sanitised/encoded, or declassified via an ORM read,
    * under a profile such as `appsec`.
    */
  private def passesThroughNeutralizer(path: Path, neutralizerNodeIds: Set[Long]): Boolean =
      neutralizerNodeIds.nonEmpty &&
          path.elements.exists { element =>
              neutralizerNodeIds.contains(element.id()) ||
              enclosingCallId(element).exists(neutralizerNodeIds.contains)
          }

  /** True if the flow originates in a synthetic `<metaClassAdapter>` method. Such flows duplicate
    * the real method's flow (the frontend emits both), so dropping the adapter variant removes the
    * duplicate while keeping the genuine flow.
    */
  // Builtins, iterator/string/type helpers that are never security sinks but leak into flows via
  // the broad framework-output / dynamic call-in tagging. Matched on the terminal sink's call name,
  // where `endsAtNonSink` says which calls the list applies to.
  private[slicing] val NON_SINK_NAMES = Set(
    "__next__",
    "__iter__",
    "__len__",
    "__getitem__",
    "next",
    "iter",
    "len",
    "isinstance",
    "issubclass",
    "hasattr",
    "strip",
    "lstrip",
    "rstrip",
    "lower",
    "upper",
    "title",
    "capitalize",
    "split",
    "rsplit",
    "splitlines",
    "join",
    "b64encode",
    "hexdigest",
    "repr",
    "print"
  )

  /** True if the flow terminates at a benign non-sink (an iterator/string/type builtin). The sink
    * is the last path element; we check its call name (or the call enclosing it).
    *
    * The names are builtins of other languages. A JavaScript call has one of them as a method of a
    * package or a Node module (`path.join`, `subject.next`), and the `print` of PHP writes to the
    * page as `echo` does. So there the taggers decide: a call they tagged as a sink is kept.
    */
  private def endsAtNonSink(path: Path, language: String, sinkTagPattern: Pattern): Boolean =
      path.elements.lastOption.exists { last =>
        val call = last match
          case c: Call       => Some(c)
          case e: Expression => e.inCall.headOption
          case _             => None
        call.exists(c =>
            NON_SINK_NAMES.contains(c.name) &&
                !(isJudgedByTags(language) && carriesTag(c, sinkTagPattern))
        )
      }

  private def isJudgedByTags(language: String): Boolean =
      JS_LANGUAGES.contains(language) || language == Languages.PHP || language == Languages.RUBYSRC

  private def carriesTag(node: AstNode, tagPattern: Pattern): Boolean =
      node.tag.name.exists(tagPattern.matcher(_).matches)

  /** `this`, a lowering temporary or the object a method is looked up on (`alerts` in
    * `alerts.disconnect()`), which stands for the whole object and not for a value given to a call.
    */
  private def isReceiver(node: AstNode): Boolean =
      node match
        case id: Identifier =>
            id.name == "this" || id.name.startsWith("_tmp_") || id.argumentIndex == 0 ||
            id.inCall.exists(fa => fa.name == Operators.fieldAccess && fa._receiverIn.nonEmpty)
        case p: MethodParameterIn => p.name == "this"
        case _                    => false

  /** JavaScript only: drops a path that starts at something that is no input of its own, when the
    * finding is reported from a later node of it. Such a start is a receiver (`this` in front of
    * `this.model()`), or the object of a member read (`req` in `req.originalUrl`). A path that only
    * carries a whole object into another method as its receiver is covered by any input that
    * reaches the sink call.
    *
    * The covering path has to be reported itself: one that is part of a longer path is folded into
    * that path's entry by [[deduplicateFlows]], which would leave the sink without an entry of its
    * own. A receiver or an object that is the only start of a finding is kept, as is every crypto
    * flow.
    */
  private[slicing] def withoutCoveredStarts(
    paths: Vector[Path],
    config: ReachablesConfig,
    sinkTagPattern: Pattern
  ): Vector[Path] =
    // the sink call a path is reported at: where it ends, the call its end is an argument of, or
    // the last sink call it passes, which normaliseTerminus cuts it back to
    def sinkCallOf(path: Path): Option[Long] =
        path.elements.lastOption.flatMap {
            case c: Call if carriesTag(c, sinkTagPattern) => Some(c.id())
            case e: Expression if e.inCall.exists(carriesTag(_, sinkTagPattern)) =>
                e.inCall.headOption.map(_.id())
            case _ =>
                path.elements.reverseIterator.collectFirst {
                    case c: Call if carriesTag(c, sinkTagPattern) => c.id()
                }
        }
    // A path whose later nodes are all identifiers on the line of its start is rendered as the
    // start alone and then dropped, so it covers nothing
    def isRendered(path: Path): Boolean =
      def line(node: AstNode): Option[Int] = node.lineNumber.map(_.intValue())
      path.elements.drop(1).exists {
          case _: Identifier | _: Literal => false
          case _                          => true
      } || path.elements.exists(line(_) != line(path.elements.head))
    // the whole object handed on as the receiver of another method, which says nothing about what
    // of it arrives
    def carriesObject(path: Path): Boolean =
        isReceiver(path.elements.head) && path.elements.drop(1).exists {
            case p: MethodParameterIn => p.name == "this"
            case _                    => false
        }
    // the later nodes that may start the covering path
    def laterStarts(path: Path): Seq[AstNode] =
        if isReceiver(path.elements.head) then path.elements.drop(1) ++ readsCalledOn(path)
        else memberReadsOfStart(path)

    def isCovered(path: Path, starts: Set[(Long, Long)], sinks: Set[Long]): Boolean =
        !isCryptoFlow(path, config) && sinkCallOf(path).exists { sink =>
            laterStarts(path).exists(node => starts.contains((node.id(), sink))) ||
            (carriesObject(path) && sinks.contains(sink))
        }

    // the starts and sinks of the paths that are reported from an input
    def inputs(candidates: Vector[Path]): (Set[(Long, Long)], Set[Long]) =
      val starts = candidates.flatMap { path =>
          sinkCallOf(path)
              .filter(_ => !isReceiver(path.elements.head) && isRendered(path))
              .map(sink => (path.elements.head.id(), sink))
      }.toSet
      (starts, starts.map(_._2))

    val (allStarts, allSinks) = inputs(paths)
    val (covered, others)     = paths.partition(isCovered(_, allStarts, allSinks))
    if covered.isEmpty then paths
    else
      // only a path that no other path contains has an entry of its own
      val long            = others.filter(_.elements.size > 1)
      val keep            = dedupKeepMask(long.map(_.elements.map(_.id()).toArray))
      val (starts, sinks) = inputs(long.indices.filter(keep(_)).map(long).toVector)
      paths.filterNot(isCovered(_, starts, sinks))
  end withoutCoveredStarts

  /** The member read made on the receiver a path starts at, where the path goes on with what that
    * read gives when called: `this.model` for a path from `this` through `this.model()`. The engine
    * steps from the receiver to the call without passing the read.
    */
  private def readsCalledOn(path: Path): Seq[Call] =
      path.elements.head match
        case receiver: Expression =>
            receiver.inCall.l.filter { read =>
                path.elements.exists {
                    case call: Call => call.receiver.id.l.contains(read.id())
                    case _          => false
                }
            }
        case _ => Nil

  /** The member reads through which a path leaves the variable it starts at: `req.query` and
    * `req.query.id` for a path from `req` that goes on with the value of `req.query.id`. A path
    * that comes back to the variable after a read carries the whole object and leaves through no
    * read.
    */
  private def memberReadsOfStart(path: Path): Seq[Call] =
    def isMemberRead(call: Call): Boolean =
        call.name == Operators.fieldAccess || call.name == Operators.indexAccess
    def variableOf(node: AstNode): Option[(String, Method)] =
        node match
          case id: Identifier       => Some(id.name -> id.method)
          case p: MethodParameterIn => Some(p.name -> p.method)
          case call: Call if isMemberRead(call) =>
              call.argumentOption(1).flatMap(variableOf)
          case _ => None
    path.elements.headOption match
      case Some(head @ (_: Identifier | _: MethodParameterIn)) =>
          val variable = variableOf(head)
          val prefix   = path.elements.drop(1).takeWhile(variableOf(_) == variable)
          if prefix.lastOption.exists(_.isInstanceOf[Call]) then
            prefix.collect { case c: Call => c }
          else Nil
      case _ => Nil

  /** JavaScript only: a flow that is no finding at all.
    *
    * The dynamic-language collectors also query flows whose end is not a sink of their own - into
    * the arguments of input-tagged calls, into calls of sink-tagged methods - and every collector
    * that sinks on `call.argument` includes the call's receiver. Without an SBOM there are no purl
    * tags for such flows to reach, and what remains are paths that end on `this`, on a lowering
    * temporary, or on a node no sink tag is anywhere near. A flow is kept when it ends on a value
    * the sink consumes and some node of it after its source - or the call its last node is an
    * argument of - carries a sink tag.
    */
  private def isUnsunkFlow(path: Path, sinkTagPattern: Pattern): Boolean =
    def isSink(node: AstNode): Boolean = carriesTag(node, sinkTagPattern)
    path.elements.lastOption.forall { last =>
      val enclosingSink = last match
        case e: Expression => e.inCall.exists(isSink)
        case _             => false
      // the source's own tags do not count: a parameter tagged both `framework-input` and `http`
      // reaching a read of itself is no finding
      isReceiver(last) || !(enclosingSink || path.elements.drop(1).exists(isSink))
    }

  /** JavaScript only: a path that comes back to the node it started at - out through a callback's
    * return and into the callback again, or through the other uses of a variable whose read is the
    * source - is the path from that node's last visit; the loop before it says nothing. A path that
    * is nothing but the loop is left with its source alone, and dropped.
    */
  private def fromLastSourceVisit(path: Path): Option[Path] =
      path.elements.headOption match
        case Some(head) =>
            val last = path.elements.lastIndexWhere(_.id() == head.id())
            if last <= 0 then Some(path)
            else Option.when(path.elements.size - last > 1)(Path(path.elements.drop(last)))
        case None => Some(path)

  // The sink tags of a request whose URL a value decides: client-side path traversal or forgery.
  private val REQUEST_SINK_TAGS = Set("http-client", "http", "ssrf")

  /** The tags a slice node is judged by: its own, or - when it carries none of its own - its
    * enclosing call's. An untagged argument of a tagged call (`this` passed to `firstValueFrom`,
    * the identifier a URL field access is printed from) is part of that call's slice identity:
    * `createSliceNode` prints it with the call's tags, so the chaining judgement must read them the
    * same way.
    */
  private def effectiveTags(node: AstNode): Set[String] =
    val own = node.tag.name.toSet
    if own.nonEmpty then own
    else
      node match
        case expr: Expression =>
            // through operator lowering (`first.next`'s call is a fieldAccess): the call the
            // node is shown with, exactly as createSliceNode displays it
            expr.inCall.headOption.map(c => displayedCall(c).tag.name.toSet).getOrElse(own)
        case _ => own

  /** JavaScript only: a flow from data the application received or stored itself - a response, a
    * WebSocket message, Web Storage, all tagged `service-ingress` - into nothing but the URL of
    * another request. An id from one response in the path of the next request is how an API is
    * walked, not a URL the attacker chose. The same data reaching markup or code stays a finding.
    *
    * Judged on effective tags at both ends: the head may be the untagged `this` argument of a
    * producer call (`await firstValueFrom(this.http.get(...))`), and the tail the URL part of a
    * request wrapped in such a call - the tags of the last node, not of the last tagged call on the
    * path, which would be the wrapper's `library-call`.
    */
  private def isApiChaining(path: Path, sinkTagPattern: Pattern): Boolean =
      path.elements.headOption.exists { head =>
        val sourceTags = effectiveTags(head)
        sourceTags.contains(INGRESS_SOURCE_TAG) && !sourceTags.contains(FRAMEWORK_INPUT_TAG)
      } && {
          def requestTags(tags: Set[String]): Set[String] =
              tags.filter(sinkTagPattern.matcher(_).matches).filterNot(_.startsWith("pkg:"))
          // the sink is the last element judged by its effective tags - unless that element is a
          // producer wrapper (`await firstValueFrom(this.http.get(url))` ends on the wrapper,
          // tagged service-ingress): then the request inside it is the sink, and the innermost
          // request sink on the path decides.
          val relevant = path.elements.reverseIterator.map(effectiveTags)
              .dropWhile(tags =>
                  tags.contains(INGRESS_SOURCE_TAG) &&
                      !tags.exists(REQUEST_SINK_TAGS.contains)
              )
              .nextOption()
              .getOrElse(Set.empty)
          val fromRelevant = requestTags(relevant)
          val sinkTags =
              if relevant.filterNot(_.startsWith("pkg:")).exists(sinkTagPattern.matcher(_).matches)
              then fromRelevant
              else requestTags(flowSinkCategories(path, sinkTagPattern))
          sinkTags.nonEmpty && sinkTags.subsetOf(REQUEST_SINK_TAGS)
      }

  private def isMetaClassAdapterFlow(path: Path): Boolean =
      path.elements.headOption.exists { head =>
        val methodName = head match
          case expr: Expression     => expr.method.name
          case p: MethodParameterIn => p.method.name
          case _                    => ""
        methodName.contains("metaClassAdapter")
      }

  /** True when the flow reaches the result of a predicate call, or hops from one of its arguments
    * to another - the engine lets an unknown call's arguments taint each other, so `hasOwn(ALLOWED,
    * dest)` "taints" `ALLOWED`, which a predicate never does.
    */
  private def passesThroughPredicate(path: Path, predicateCalls: Set[Long]): Boolean =
      predicateCalls.nonEmpty && {
          val elements = path.elements
          elements.exists(e => predicateCalls.contains(e.id())) ||
          elements.iterator.sliding(2).exists {
              case Seq(a, b) =>
                  (enclosingCallId(a), enclosingCallId(b)) match
                    case (Some(x), Some(y)) => x == y && predicateCalls.contains(x)
                    case _                  => false
              case _ => false
          }
      }

  private def isList(call: Call): Boolean = call.name == Operators.arrayInitializer

  private val SANITIZER_TAG = "sanitizer"
  // the arguments a sink acts on, where it does not act on all of them
  private val SINK_ARGUMENT_TAG = "sink-argument"
  // A flow through the RESULT of such a call (`allowed.has(x)`, `url.startsWith('/')`) carries a
  // boolean or a number, not the value. Its arguments pass on unchanged, so - unlike a sanitiser -
  // only the call itself on the path neutralises a flow, not an argument of it.
  private val PREDICATE_TAG             = "predicate"
  private val SANITIZER_CATEGORY_PREFIX = "sanitizer-"

  /** Call sites tagged as sanitisers/validators, mapped to the sink categories each one covers (an
    * empty set means it covers every category) - and the reads a guard validated (`next` in
    * `ALLOWED.includes(next) ? next : "/"`, tagged by the JavaScript taggers), which cover every
    * category.
    */
  private def collectSanitizerCalls(atom: Cpg): Map[Long, Set[String]] =
    val calls = atom.call.where(_.tag.name(SANITIZER_TAG)).map { call =>
      val categories = call.tag.name.l.collect {
          case name if name.startsWith(SANITIZER_CATEGORY_PREFIX) =>
              name.stripPrefix(SANITIZER_CATEGORY_PREFIX)
      }.toSet
      call.id() -> categories
    }.toMap
    calls ++ atom.identifier.where(_.tag.name(SANITIZER_TAG)).map(_.id() -> Set.empty[String])

  /** True if the flow passes through a sanitiser whose categories cover the flow's sink. A flow is
    * sanitised when it touches a sanitiser call (or an argument of one) that either covers every
    * category or shares a category with the flow's sink.
    */
  private def isSanitized(
    path: Path,
    sanitizerCalls: Map[Long, Set[String]],
    sinkTagPattern: Pattern
  ): Boolean =
      if sanitizerCalls.isEmpty then false
      else
        val sinkCategories = flowSinkCategories(path, sinkTagPattern)
        def covers(id: Long): Boolean =
            sanitizerCalls.get(id).exists { categories =>
                categories.isEmpty || categories.exists(sinkCategories.contains)
            }
        val elements = path.elements.toIndexedSeq
        elements.indices.exists { i =>
          val element = elements(i)
          covers(element.id()) || enclosingCallIds(element).exists(call =>
              covers(call) && continuesThrough(element, elements.lift(i + 1), call)
          )
        } ||
        // the engine may step from a variable's definition straight to the call using it: the
        // argument that read the variable - a read a guard validated - is not on the path itself
        path.elements.iterator.sliding(2).exists {
            case Seq(from, call: Call) =>
                val variable = from match
                  case id: Identifier       => Some(id.name)
                  case p: MethodParameterIn => Some(p.name)
                  case _                    => None
                variable.exists(name =>
                    call.argument.isIdentifier.nameExact(name).exists(arg => covers(arg.id()))
                )
            case _ => false
        }

  /** Whether a flow that reached an argument of the call `callId` goes on through it: to the call,
    * or to an expression built on its result (`id = Number.parseInt(x)`). A path that only touched
    * the argument on its way elsewhere - `params.ticket_id` read for a parse, then `params` again
    * for another member - carries the value past the sanitiser, not through it. So does one that
    * reaches an expression reading the variable beside the call too, as in `parseInt(id) || id`:
    * the engine does not show which of the two reads it took. The last element of a path has
    * nowhere further to go.
    */
  private def continuesThrough(element: AstNode, next: Option[AstNode], callId: Long): Boolean =
      next match
        case None                        => true
        case Some(n) if n.id() == callId => true
        case Some(n) =>
            n.ast.id(callId).headOption.exists(call => !isReadBeside(element, n, call))

  /** Whether `whole` reads the variable `element` reads outside of its part `call`. */
  private def isReadBeside(element: AstNode, whole: AstNode, call: AstNode): Boolean =
      element match
        case read: Identifier =>
            val inCall = call.ast.isIdentifier.id.toSet
            whole.ast.isIdentifier.nameExact(read.name).exists(id => !inCall.contains(id.id()))
        case _ => false

  private def enclosingCallId(node: AstNode): Option[Long] =
      node match
        case expr: Expression => expr.inCall.headOption.map(_.id())
        case _                => None

  /** The calls a value at `node` is an argument of. In Ruby `h(params[:q].strip)` is written with
    * accesses and calls inside the argument, of which a path may show the innermost one only.
    */
  private def enclosingCallIds(node: AstNode): List[Long] =
      if ArgumentBinding.isRuby(node) then
        node.inAstMinusLeaf.takeWhile(!_.isInstanceOf[Method]).collectAll[Call].id.l
      else enclosingCallId(node).toList

  /** The categories of a flow's sink, taken from the tags on the sink and its enclosing call.
    *
    * The sink is the node the flow is reported at. A path the engine continued past a sink - from
    * `fetch(url)` on to the response it returned - is reported cut back to the last call carrying a
    * sink tag (see `normaliseTerminus`), so that call is the sink here too: judged by the untagged
    * node the path happened to end on, a URL encoder before `fetch` covered nothing.
    */
  private def flowSinkCategories(path: Path, sinkTagPattern: Pattern): Set[String] =
    def carriesSinkTag(node: AstNode): Boolean =
        node.tag.name.exists(sinkTagPattern.matcher(_).matches)
    val elements = path.elements
    val sinkNode =
        elements.lastOption.filter(carriesSinkTag).orElse(
          elements.reverseIterator.collectFirst { case c: Call if carriesSinkTag(c) => c }
        ).orElse(elements.lastOption)
    sinkNode.toList.flatMap { sink =>
      val callTags = sink match
        case expr: Expression => expr.inCall.tag.name.l
        case _                => Nil
      sink.tag.name.l ++ callTags
    }.toSet

  private def collectBasicFlows(
    atom: Cpg,
    sourceTagRegex: String,
    sinkTagRegex: String
  ): Iterator[Path] =
    def sourcesP = atom.tag.name(sourceTagRegex).parameter
    def sourcesI = atom.tag.name(sourceTagRegex).identifier
    def sourcesC = atom.tag.name(sourceTagRegex).call

    def flowsFrom(sinks: Traversal[CfgNode]) = sinks.reachableByFlows(sourcesP, sourcesI, sourcesC)

    Iterator(
      flowsFrom(atom.tag.name(sinkTagRegex).call),
      flowsFrom(atom.tag.name(sinkTagRegex).identifier),
      flowsFrom(atom.tag.name(sinkTagRegex).call.argument.isIdentifier),
      flowsFrom(atom.tag.name(sinkTagRegex).parameter),
      flowsFrom(atom.ret.where(_.tag.name(sinkTagRegex)))
    ).flatten

  /** The sinks of a Ruby program are calls. `self` is an argument of most of them and no value
    * given to them, so identifiers are no sinks of their own: what reaches one as an argument
    * reaches the call. A call that acts on some of its arguments only (`where("name = ?", name)`
    * binds its second one) has them tagged, and a flow has to end at one of these.
    */
  private def collectRubyFlows(
    atom: Cpg,
    sourceTagRegex: String,
    sinkTagRegex: String
  ): Iterator[Path] =
    def flowsFrom(sinks: Iterator[CfgNode]) = sinks.reachableByFlows(
      atom.tag.name(sourceTagRegex).parameter,
      atom.tag.name(sourceTagRegex).identifier,
      atom.tag.name(sourceTagRegex).call,
      // `ARGV` in `App.new(ARGV)`
      atom.typeRef.where(_.tag.name(sourceTagRegex))
    )
    // What the block of `Dir.chdir(dir) { run(ARGV) }` returns, or the body of a method of the
    // project that is named like a sink, is part of the result of the call. The sink does not act
    // on it. The block of a constructor, as in `Tilt::ERBTemplate.new { text }`, makes the object.
    def hasOwnResult(call: Call): Boolean =
        call.name != "initialize" && call.argument.exists(_.isInstanceOf[MethodRef]) ||
            call._callOut.exists { case m: Method => !m.isExternal; case _ => false }
    def actsOn(call: Call): Iterator[Expression] =
      // the statement in `User.exists?(["name = '#{name}'"])` is an element of the list
      val tagged = (call.argument ++ call.argument.isCall.filter(isList).argument)
          .where(_.tag.nameExact(SINK_ARGUMENT_TAG)).l
      if tagged.nonEmpty || !hasOwnResult(call) then tagged.iterator
      else
        call.argument.filterNot(a =>
            a.isInstanceOf[MethodRef] || a.argumentIndex == 0 && a.code == "self"
        )
    val (narrow, whole) = atom.tag.name(sinkTagRegex).call.l.distinct.partition(actsOn(_).nonEmpty)
    val toArguments = flowsFrom(narrow.iterator.flatMap(actsOn)).map { path =>
        path.elements.lastOption match
          case Some(argument: Expression) =>
              val around = argument.inCall.headOption
              Path(path.elements ++ around ++ around.filter(isList).flatMap(_.inCall.headOption))
          case _ => path
    }
    // `eval(gets)`
    val areSources = narrow.iterator.flatMap(call =>
        actsOn(call).where(_.tag.name(sourceTagRegex)).map(source => Path(List(source, call)))
    )
    flowsFrom(whole.iterator) ++ toArguments ++ areSources ++
        flowsFrom(atom.tag.name(sinkTagRegex).parameter) ++
        flowsFrom(atom.ret.where(_.tag.name(sinkTagRegex)))
  end collectRubyFlows

  /** A route's data function (`load`, a loader, a form action - `framework-data`) hands its return
    * value to the page that renders it; only an endpoint's return value is its response.
    */
  private val DATA_FUNCTION_TAG = "framework-data"

  private def collectDefaultTagFlows(atom: Cpg, sourceTagRegex: String): List[Iterator[Path]] =
      List(
        atom.ret
            .where(_.method.tag.name(sourceTagRegex))
            .whereNot(_.method.tag.nameExact(DATA_FUNCTION_TAG))
            .reachableByFlows(
              atom.tag.name(sourceTagRegex).parameter,
              atom.tag.name(sourceTagRegex).identifier,
              atom.tag.name(sourceTagRegex).call
            ),
        atom.tag.name(API_TAG).parameter.reachableByFlows(
          atom.tag.name(API_TAG).parameter,
          atom.tag.name(API_TAG).identifier
        )
      )

  private def collectCryptoFlows(atom: Cpg, language: String): List[Iterator[Path]] =
      if JVM_BASED_LANGUAGES.contains(language) then
        List(atom.tag.name(CRYPTO_GENERATE_TAG).call.reachableByFlows(
          atom.tag.name(CRYPTO_ALGORITHM_TAG).literal
        ))
      else if PYTHON_LANGUAGES.contains(language) then
        List(atom.tag.name(CRYPTO_GENERATE_TAG).call.reachableByFlows(
          atom.tag.name(CRYPTO_ALGORITHM_TAG).call,
          atom.tag.name(CRYPTO_ALGORITHM_TAG).literal
        ))
      else
        List(atom.tag.name(CRYPTO_GENERATE_TAG).call.reachableByFlows(
          atom.tag.name(CRYPTO_ALGORITHM_TAG).literal,
          atom.tag.name(CRYPTO_ALGORITHM_TAG).call,
          atom.tag.name(CRYPTO_ALGORITHM_TAG).identifier
        ))

  private def collectLanguageSpecificFlows(
    atom: Cpg,
    config: ReachablesConfig,
    language: String,
    defaultTagsMode: Boolean,
    sourceTagRegex: String,
    sinkTagRegex: String
  ): Iterator[Iterator[Path]] =
    val dynamic = collectDynamicLanguageFlows(
      atom,
      config,
      language,
      defaultTagsMode,
      sourceTagRegex,
      sinkTagRegex
    )
    val phpRuby = collectPHPRubyFlows(atom, language, sourceTagRegex)
    val ruby    = collectRubySpecificFlows(atom, language, defaultTagsMode, config)
    val cLang   = collectCLanguageFlows(atom, language, defaultTagsMode, config)

    dynamic ++ phpRuby ++ ruby ++ cLang
  end collectLanguageSpecificFlows

  private[slicing] def collectDynamicLanguageFlows(
    atom: Cpg,
    config: ReachablesConfig,
    language: String,
    defaultTagsMode: Boolean,
    sourceTagRegex: String,
    sinkTagRegex: String
  ): Iterator[Iterator[Path]] =
    // Ruby's inputs are calls and parameters that have their own tags, see collectRubyFlows: the
    // arguments of such a call (`self` in `self.params`) hold nothing from outside.
    if !DYNAMIC_LANGUAGES.contains(language) || language == Languages.RUBYSRC then
      return Iterator.empty

    // Traversals are single-use iterators. These three sets feed several queries and the f2 gate,
    // so they are lists.
    val dynCallSource          = atom.tag.name(sourceTagRegex).call.argument.isIdentifier.l
    val dynFrameworkParameter  = atom.tag.name(s"($FRAMEWORK_TAG|$FRAMEWORK_INPUT_TAG)").parameter.l
    val dynSink                = atom.tag.name(sinkTagRegex).call.argument.isIdentifier.l
    val dynCallAllArgSource    = atom.tag.name(sourceTagRegex).call.argument
    val dynFrameworkIdentifier = atom.tag.name(s"($FRAMEWORK_TAG|$FRAMEWORK_INPUT_TAG)").identifier
    val dynSinkMethodCallIn    = atom.tag.name(sinkTagRegex).method.callIn(using NoResolve)
    val flow1 =
        dynSink.iterator.reachableByFlows(dynCallSource.iterator, dynFrameworkParameter.iterator)
    val dynCallInFlows =
        dynSinkMethodCallIn.reachableByFlows(
          dynCallAllArgSource
        )
    val defaultFlows = if defaultTagsMode then
      val f1 =
          atom.tag.name(s"($FRAMEWORK_TAG|$FRAMEWORK_INPUT_TAG)").call.argument.reachableByFlows(
            dynFrameworkParameter.iterator,
            atom.tag.name(sourceTagRegex).parameter
          )
      val f2 = if dynFrameworkParameter.isEmpty then
        Iterator(
          dynSink.iterator.reachableByFlows(dynCallSource.iterator, dynFrameworkIdentifier),
          atom.tag.name(s"($FRAMEWORK_TAG|$FRAMEWORK_INPUT_TAG)").call.argument.isIdentifier.reachableByFlows(
            atom.tag.name(sourceTagRegex).identifier
          )
        )
      else Iterator.empty
      Iterator(f1) ++ f2
    else Iterator.empty

    val pythonFlows = collectPythonSpecificFlows(atom, language, defaultTagsMode, sinkTagRegex)

    Iterator(dynCallInFlows) ++ Iterator(flow1) ++ defaultFlows ++ pythonFlows
  end collectDynamicLanguageFlows

  private def collectPythonSpecificFlows(
    atom: Cpg,
    language: String,
    defaultTagsMode: Boolean,
    sinkTagRegex: String
  ): Iterator[Iterator[Path]] =
      Iterator.empty

  private def collectPHPRubyFlows(
    atom: Cpg,
    language: String,
    sourceTagRegex: String
  ): Iterator[Iterator[Path]] =
      if language == Languages.PHP then
        Iterator(atom.tag.name(s"($FRAMEWORK_TAG|$FRAMEWORK_INPUT_TAG)").parameter.reachableByFlows(
          atom.tag.name(sourceTagRegex).parameter
        ))
      else Iterator.empty

  private def collectRubySpecificFlows(
    atom: Cpg,
    language: String,
    defaultTagsMode: Boolean,
    config: ReachablesConfig
  ): Iterator[Iterator[Path]] =
      if language == Languages.RUBYSRC && defaultTagsMode then
        Iterator(atom.tag.name(PURL_PREFIX).call.argument.reachableByFlows(
          atom.tag.name(PURL_PREFIX).call.method.repeat(_.filename(
            s"((app|config)${Pattern.quote(JFile.separator)})?(routes|controller(s)?|model(s)?|application).*\\.rb.*"
          ))(using _.maxDepth(config.sliceDepth)).parameter
        ))
      else Iterator.empty

  private def collectCLanguageFlows(
    atom: Cpg,
    language: String,
    defaultTagsMode: Boolean,
    config: ReachablesConfig
  ): Iterator[Iterator[Path]] =
    if !C_LANGUAGES.contains(language) then return Iterator.empty

    val basic = collectCBasicFlows(atom).iterator
    val defaults =
        if defaultTagsMode then collectCDefaultFlows(atom, config).iterator else Iterator.empty
    basic ++ defaults

  private def collectCBasicFlows(atom: Cpg): List[Iterator[Path]] =
      List(
        atom.tag.name(LIBRARY_CALL_TAG).call.reachableByFlows(
          atom.tag.name(s"($CLI_SOURCE_TAG|$DRIVER_SOURCE_TAG)").parameter
        ),
        atom.tag.name(HTTP_TAG).parameter.reachableByFlows(
          atom.tag.name(s"($CLI_SOURCE_TAG|$HTTP_TAG)").parameter
        )
      )

  private def collectCDefaultFlows(atom: Cpg, config: ReachablesConfig): List[Iterator[Path]] =
    val sinkFlows = List(atom.tag.name(s"(${C_DEFAULT_SINK_TAGS.mkString("|")})")
        .identifier.reachableByFlows(atom.tag.name(
          s"($EVENT_TAG|$CLI_SOURCE_TAG|$HTTP_TAG|$FRAMEWORK_INPUT_TAG)"
        ).parameter))

    println("Collecting additional slices with Reverse Reachability.")
    val reverseFlows = List(
      atom.tag.name(LIBRARY_CALL_TAG).call.reachableByFlows(
        atom.tag.name(LIBRARY_CALL_TAG).call.method.repeat(_.caller(using NoResolve))(using
        _.maxDepth(config.sliceDepth)).parameter
      ),
      atom.tag.name(s"($LIBRARY_CALL_TAG|$HTTP_TAG)").parameter.reachableByFlows(
        atom.tag.name(s"($LIBRARY_CALL_TAG|$HTTP_TAG)").parameter.method.repeat(_.caller(using
        NoResolve))(using _.maxDepth(config.sliceDepth)).parameter
      ),
      atom.tag.name(LIBRARY_CALL_TAG).method.parameter.reachableByFlows(
        atom.tag.name(FRAMEWORK_INPUT_TAG).parameter
      ),
      atom.tag.name(LIBRARY_CALL_TAG).identifier.inCall.argument.reachableByFlows(
        atom.method.internal.parameter
      )
    )

    sinkFlows ++ reverseFlows
  end collectCDefaultFlows

  private def handleEmptySlices(atom: Cpg, config: ReachablesConfig): Unit =
    println(
      s"No Reachable Flows identified for the given source tags: ${config.sourceTag} and sink tags: ${config.sinkTag}"
    )
    val atomSemanticTags =
        atom.tag.name.filterNot(t => t.startsWith("pkg:") || t.toUpperCase().equals(t)).toSet
    if atomSemanticTags.nonEmpty then
      println(s"List of semantic tags found in the atom file:\n${atomSemanticTags.mkString("\n")}")

  private def resolveTagsAndPurls(
    node: AstNode,
    fallback: Option[AstNode] = None
  ): (String, Set[String]) =
    val nodeTags = node.tag.toList
    val effectiveTags =
        if nodeTags.isEmpty && fallback.isDefined then fallback.get.tag.toList else nodeTags

    val tagStr = if effectiveTags.nonEmpty then
      effectiveTags.map(_.name)
          // TLS settings are reported as crypto records; a consumer of the flows reads any tag
          // naming crypto as an algorithm use
          .filterNot(v => v == TlsConfigTags.TagName || v.toUpperCase == v && v.contains("_"))
          .mkString(", ")
    else ""

    val purls = effectiveTags.map(_.name).filter(_.startsWith("pkg:")).toSet
    (tagStr, purls)

  /** A tag string with the given package URLs appended, in sorted order, where it lacks them. */
  private[slicing] def withPurls(tags: String, purls: Set[String]): String =
    val present = if tags.isEmpty then Set.empty[String] else tags.split(", ").toSet
    val missing = purls.toList.filterNot(present.contains).sorted
    if missing.isEmpty then tags
    else if tags.isEmpty then missing.mkString(", ")
    else (tags :: missing).mkString(", ")

  /** What [[toSlice]] needs of one path element, which is a function of the node alone. */
  private final case class RenderedNode(
    node: Option[SliceNode],
    purls: Set[String],
    fileLoc: String
  )

  private def renderNode(astNode: AstNode, sourceSinkTagPattern: Pattern): RenderedNode =
    val (nodeOpt, nodePurls) = createSliceNode(astNode, sourceSinkTagPattern)
    val fileLoc = s"${astNode.file.name.headOption.getOrElse("")}#${astNode.lineNumber
            .map(_.intValue()).getOrElse(0)}"
    RenderedNode(nodeOpt, nodePurls, fileLoc)

  private def toSlice(
    path: Path,
    sourceSinkTagPattern: Pattern,
    sinkTagPattern: Pattern,
    renderedNodes: scala.collection.mutable.Map[Long, RenderedNode]
  ): ReachableFlows =
    val (sliceNodes, purls, _) =
        path.elements.foldLeft((Vector.empty[SliceNode], Set.empty[String], Set.empty[String])) {
            case ((nodes, accPurls, visited), astNode) =>
                val RenderedNode(nodeOpt, nodePurls, fileLoc) = renderedNodes.getOrElseUpdate(
                  astNode.id(),
                  renderNode(astNode, sourceSinkTagPattern)
                )

                val shouldAdd = nodeOpt.isDefined && (astNode match
                  case _: Literal | _: Identifier =>
                      !visited.contains(fileLoc) || isPhpSinkAtEnd(path, astNode, sinkTagPattern)
                  case _ => true
                )

                val newNodes = if shouldAdd then nodes :+ nodeOpt.get else nodes
                (newNodes, accPurls ++ nodePurls, visited + fileLoc)
        }
    ReachableFlows(flows = sliceNodes.toList, purls = purls)
  end toSlice

  /** Whether `node` is where the path ends and a PHP variable that is a sink itself, as `$f` is in
    * `$f = $_GET["f"]; $f($x);`. It is shown also where the line has been, or the flow would end
    * before its sink.
    */
  private def isPhpSinkAtEnd(path: Path, node: AstNode, sinkTagPattern: Pattern): Boolean =
      node match
        case i: Identifier =>
            path.elements.lastOption.contains(i) && ArgumentBinding.isPhp(i) &&
            carriesTag(i, sinkTagPattern)
        case _ => false

  /** True when the node carries a tag matching the run's source or sink tag patterns. Language
    * neutral: an operator call a tagger deliberately marked is by definition a meaningful flow
    * element, even though operator calls are SSA/lowering plumbing as a class.
    */
  private def carriesSourceOrSinkTag(node: AstNode, sourceSinkTagPattern: Pattern): Boolean =
      node.tag.name.exists(sourceSinkTagPattern.matcher(_).matches)

  /** Whether `call` reads a PHP constant that names a crypto algorithm, as `PASSWORD_DEFAULT` does
    * in `password_hash($p, PASSWORD_DEFAULT)`. It is where a crypto flow starts.
    */
  private def isPhpAlgorithm(call: Call): Boolean =
      ArgumentBinding.isPhp(call) && call.tag.name.exists(_ == CRYPTO_ALGORITHM_TAG)

  /** The call an identifier is shown with: its own call, or - where that is lowering with a
    * synthetic code (a template literal is `<operator>.formatString(...)`) - the nearest call
    * around it written in the source, such as the request the template is the URL of.
    */
  private def displayedCall(call: Call): Call =
    var shown = call
    var depth = 0
    while shown.code.startsWith("<operator") && depth < 8 do
      shown.inCall.headOption match
        case Some(outer) => shown = outer
        case None        => depth = 8
      depth += 1
    if shown.code.startsWith("<operator") then call else shown

  private[slicing] def createSliceNode(
    astNode: AstNode,
    sourceSinkTagPattern: Pattern
  ): (Option[SliceNode], Set[String]) =
    val (tags, purls) = resolveTagsAndPurls(astNode)

    val baseNode = SliceNode(
      astNode.id(),
      astNode.label,
      code = astNode.code,
      parentFileName = astNode.file.name.headOption.getOrElse("").replace("<unknown>", ""),
      lineNumber = astNode.lineNumber,
      columnNumber = astNode.columnNumber,
      tags = tags
    )

    astNode match
      case m: MethodParameterIn =>
          val (finalTags, finalPurls) = resolveTagsAndPurls(m, Some(m.method))
          (
            Some(baseNode.copy(
              name = m.name,
              typeFullName = m.typeFullName,
              parentMethodName = m.method.name,
              parentMethodSignature = m.method.signature,
              parentPackageName = m.method.location.packageName,
              parentClassName = m.method.location.className,
              isExternal = m.method.isExternal,
              tags = finalTags
            )),
            finalPurls
          )

      case r: Return =>
          (
            Some(baseNode.copy(
              name = r.argumentName.getOrElse(""),
              parentMethodName = r.method.name,
              parentMethodSignature = r.method.signature,
              parentPackageName = r.method.location.packageName,
              parentClassName = r.method.location.className
            )),
            purls
          )

      case l: Literal =>
          val (finalTags, finalPurls) = if tags.isEmpty && l.inCall.nonEmpty then
            resolveTagsAndPurls(l, Some(l.inCall.head))
          else (tags, purls)

          (
            Some(baseNode.copy(
              name = l.code.replaceAll("""(['"])""", ""),
              code = l.code.replaceAll("""(['"])""", ""),
              typeFullName = l.typeFullName,
              parentMethodName = l.method.name,
              parentMethodSignature = l.method.signature,
              parentPackageName = l.method.location.packageName,
              parentClassName = l.method.location.className,
              tags = finalTags
            )),
            finalPurls
          )

      case i: Identifier =>
          val (finalTags, finalPurls) = if tags.isEmpty && i.inCall.nonEmpty then
            resolveTagsAndPurls(i, Some(i.inCall.head))
          else (tags, purls)

          if i.inCall.nonEmpty then
            (
              Some(baseNode.copy(
                name = i.name,
                code = displayedCall(i.inCall.head).code,
                parentMethodName = i.method.name,
                parentMethodSignature = i.method.signature,
                parentPackageName = i.method.location.packageName,
                parentClassName = i.method.location.className,
                tags = finalTags
              )),
              finalPurls
            )
          else (None, purls)

      case m: Member =>
          (Some(baseNode.copy(name = m.name, parentMethodName = "<not-in-method>")), purls)

      case c: Call =>
          val isOperatorCall =
              c.code.startsWith("<operator") || c.methodFullName.startsWith("<operator")
          // Operator calls are lowering plumbing and are dropped from rendered paths - UNLESS the
          // taggers marked this one as a source or sink. Python lowers `request.form["n"]` to
          // `<operator>.indexAccess` and tags that call as framework-input; dropping it made every
          // Flask-style flow start at an intermediate node instead of its source.
          if isOperatorCall && !carriesSourceOrSinkTag(c, sourceSinkTagPattern) &&
            !isPhpAlgorithm(c)
          then
            (None, purls)
          else
            val resolvedCallee = c.callee(using NoResolve).headOption
            val externalCallee =
                resolvedCallee.exists(_.isExternal) && !c.methodFullName.startsWith("new ")
            val (finalTags, resolvedPurls) =
                if tags.isEmpty && externalCallee then
                  resolveTagsAndPurls(c, resolvedCallee)
                else (tags, purls)
            // An external library call may carry its package URL on the resolved callee method
            // even when the call site itself already has other tags. Surface it so reachable flows
            // can be tied back to dependency CVEs.
            val calleePurls =
                if externalCallee then
                  resolvedCallee.toList.flatMap(_.tag.name.l).filter(_.startsWith("pkg:")).toSet
                else Set.empty[String]
            val finalPurls = resolvedPurls ++ calleePurls
            // A call a tagger marked keeps its own tags, and the callee's package URLs join its
            // tag string too: without them a tagged call to a library showed no purl while an
            // untagged call to the same library did (atom#385). The callee's other tags are
            // still inherited only by an untagged call.
            val shownTags = withPurls(finalTags, calleePurls)

            val isExternal =
                resolvedCallee.exists(_.isExternal) && !c.methodFullName.startsWith("new ")

            (
              Some(baseNode.copy(
                name = c.name,
                fullName = resolvedCallee.map(_.fullName).getOrElse(""),
                isExternal = isExternal,
                parentMethodName = c.method.name,
                parentMethodSignature = c.method.signature,
                parentPackageName = c.method.location.packageName,
                parentClassName = c.method.location.className,
                tags = shownTags
              )),
              finalPurls
            )
          end if

      case cfg: CfgNode =>
          val (finalTags, finalPurls) = resolveTagsAndPurls(cfg, Some(cfg.method))
          val method                  = cfg.method
          val stmtStr = cfg match
            case _: MethodParameterIn =>
                val paramsPretty =
                    method.parameter.toList.sortBy(_.index).map(_.code).mkString(", ")
                s"${method.name}($paramsPretty)"
            case _ => cfg.statement.repr

          (
            Some(baseNode.copy(
              parentMethodName = method.name,
              code = stmtStr,
              tags = finalTags
            )),
            finalPurls
          )

      case _ => (Some(baseNode), purls)
    end match
  end createSliceNode
end ReachableSlicing
