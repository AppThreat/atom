package io.appthreat.atom

import better.files.File
import io.appthreat.atom.dataflows.{DataFlowGraph, OssDataFlow, OssDataFlowOptions}
import io.appthreat.dataflowengineoss.DefaultSemantics
import io.appthreat.dataflowengineoss.queryengine.summaries.FlowSummaryTags
import io.appthreat.dataflowengineoss.semanticsloader.FlowSemantic
import io.appthreat.atom.frontends.{FrontendArgsApplier, RubyGeneratorScript}
import io.appthreat.atom.frontends.clike.C2Atom
import io.appthreat.atom.parsedeps.parseDependencies
import io.appthreat.atom.passes.{PhpDependencySinkTagger, TypeHintPass}
import io.appthreat.atom.slicing.*
import io.appthreat.edg2atom.Edg2Atom
import io.appthreat.c2cpg.parser.ProjectSources
import io.appthreat.c2cpg.{C2Cpg, Config as CConfig}
import io.appthreat.javasrc2cpg.{JavaSrc2Cpg, Config as JavaConfig}
import io.appthreat.jimple2cpg.{Jimple2Cpg, Config as JimpleConfig}
import io.appthreat.jimple2cpg.util.{JdkClassSource, JdkClasses}
import io.appthreat.jssrc2cpg.passes.{
    ConstClosurePass,
    ImportResolverPass,
    JavaScriptInheritanceNamePass,
    JavaScriptTypeRecoveryPass
}
import io.appthreat.jssrc2cpg.{JsSrc2Cpg, Config as JSConfig}
import io.appthreat.php2atom.passes.PhpSetKnownTypesPass
import io.appthreat.php2atom.{Php2Atom, Config as PhpConfig}
import io.appthreat.pysrc2cpg.{
    DynamicTypeHintFullNamePass,
    Py2CpgOnFileSystem,
    PythonAnnotationTypePass,
    PythonCallSiteReturnTypePass,
    PythonPseudoTypeSanityPass,
    PythonInheritanceNamePass,
    PythonTypeHintCallLinker,
    PythonTypeRecoveryPass,
    ImportResolverPass as PyImportResolverPass,
    ImportsPass as PythonImportsPass,
    Py2CpgOnFileSystemConfig as PyConfig,
    PythonTemplateRenderPass
}
import io.appthreat.ruby2atom.{Ruby2Atom, Config as RubyConfig}
import io.appthreat.x2cpg.passes.base.AstLinkerPass
import io.appthreat.x2cpg.parse.{ParseReporter, UnitSettingsReporter}
import io.appthreat.x2cpg.perf.PerfReporter
import io.appthreat.x2cpg.passes.frontend.{XTypeRecovery, XTypeRecoveryConfig}
import io.appthreat.x2cpg.passes.taggers.{
    AllocationStatePass,
    AndroidServicesTagsPass,
    BomFiles,
    CdxPass,
    ChennaiTagsPass,
    EasyTagsPass,
    SourceIntegrityPass,
    ExtentPass,
    GuardPass,
    IntegerWidthPass,
    MemoryApiPass,
    MemorySafetyFindingPass,
    MemorySemanticsPass,
    PiiTagsPass,
    TrackersTagsPass,
    ValueOriginPass
}
import io.appthreat.x2cpg.passes.taggers.python.PythonFrameworkRecognizersPass
import io.shiftleft.codepropertygraph.cpgloading.CpgLoaderConfig
import io.shiftleft.codepropertygraph.generated.{Cpg, Languages}
import io.shiftleft.codepropertygraph.generated.nodes.NewConfigFile
import io.shiftleft.semanticcpg.language.*
import io.shiftleft.semanticcpg.layers.LayerCreatorContext
import overflowdb.BatchedUpdate
import scopt.OptionParser

import java.util.Locale
import java.util.regex.Pattern
import scala.language.postfixOps
import scala.util.{Failure, Success, Try}

object Atom:

  /** The config file that records the state the atom's tags were built from (atom#337). */
  val TagStateFileName = "atom-tag-state.json"

  /** The config file written when a fresh build runs the memory-safety overlay (atom#397). Only the
    * `memory-safety` command reads its tags, so the overlay runs for that command alone and the
    * marker is how a later `memory-safety --reuse-atom` tells an atom that carries the findings
    * tags from one that does not - a graph with no ms-finding tags is indistinguishable from a
    * finding-free program, and silently reporting zero findings would hide the difference.
    */
  val MemorySafetyOverlayFileName = "atom-memory-safety-overlay.json"

  /** The config file that records, as a hash, the BOMs a fresh build tagged the atom with. Its name
    * must not look like a BOM's to chen.
    */
  val BuildBomsFileName = "atom-build-inputs.json"

  /** The tagger's own project-level config, read by ChennaiTagsPass from the atom's config files;
    * its content is part of the tagger input state.
    */
  val TaggerConfigFileName = "chennai.json"

  val DEFAULT_ATOM_OUT_FILE: String = "app.atom"
  val DEFAULT_SLICE_OUT_FILE        = "slices.json"
  val DEFAULT_SLICE_DEPTH           = 7
  val DEFAULT_MAX_DEFS: Int         = 2000
  val FRAMEWORK_INPUT_TAG: String   = "framework-input"
  val FRAMEWORK_OUTPUT_TAG: String  = "framework-output"
  // java, jar and jimple frontends (jimple covers Android apk/dex output)
  val JVM_FRONTENDS: Set[String] =
      Set(Languages.JAVA, Languages.JAVASRC, "JAR", "JIMPLE", "ANDROID", "APK", "DEX")
  val DEFAULT_SOURCE_TAGS: Seq[String] =
      Seq(
        FRAMEWORK_INPUT_TAG,
        "framework-route",
        "cli-source",
        "driver-source",
        "framework",
        "event",
        // sensitive data residing on the device (JVM/Android taggers)
        "sensitive-data",
        "pii",
        // remote content fetched onto the device (download / read response body)
        "service-ingress",
        // MCP tool/resource/prompt arguments are attacker-controlled by construction
        // (tagged by the Python framework recognizers)
        "mcp-input",
        // model repository artefacts brought into the process (hub downloads, from_pretrained
        // loads, chat-template file reads; tagged by the Python framework recognizers)
        "ai-model-artifact"
      )
  val DEFAULT_SINK_TAGS: Seq[String] =
      Seq(
        FRAMEWORK_OUTPUT_TAG,
        "library-call",
        "cloud",
        "rpc",
        "http",
        "http-client",
        "network",
        "file-io",
        "sql",
        "code-execution",
        "shell-exec",
        "ssrf",
        "path-traversal",
        "template-injection",
        "ldap",
        "xxe",
        "reflection",
        "concurrent",
        "serialization",
        "unsafe-deserialization",
        "regex",
        "cron",
        "mail",
        "framework",
        "api",
        "pkg.*",
        // device-data egress sinks (JVM/Android taggers)
        "service-egress",
        // sensitive data reaching a local/on-device AI model is privacy relevant too
        "on-device-ai",
        // AI/LLM semantics (tagged by the Python framework recognizers): prompt injection is data
        // reaching `ai-prompt`; `ai-invoke` marks model/chain invocations
        "ai-prompt",
        "ai-invoke",
        // in-process template/expression rendering (Jinja sandbox environments, the restricted
        // evaluators, chat-template rendering inside the inference libraries)
        "sandbox-render",
        "tracker",
        "adware"
      )
  // path SEGMENTS under the input root, never a substring of one name: an input directory of
  // someone's own called `t_demos` or `openssl_docs` is the whole project, not a docs folder of it
  private val COMMON_IGNORE_DIRS =
      Seq("docs", "example", "samples", "mocks", "Documentation", "demos")
  private val COMMON_IGNORE_REGEX =
      ignoredDirectoriesRegex(COMMON_IGNORE_DIRS).getOrElse(
        ".*(docs|example|samples|mocks|Documentation|demos).*"
      )
  private val JAVA_IGNORE_REGEX = ".*(target|build)/(generated|intermediates|outputs|tmp).*"
  // `vendor/` is Composer's dependency tree, at any depth: dependencies are not project code. The
  // relative path carries the host's separator, and the batch generator searches with the same
  // pattern where the frontend matches it whole, so the directory is anchored by either form.
  private[atom] val PHP_IGNORE_REGEX =
      "(.*(samples|examples|docs).*)|((^|.*[/\\\\])vendor[/\\\\].*)"
  // Directories and RSpec files, never a part of a name: `inspector.rb`, `special_offers.rb` and
  // `vendors_controller.rb` are code of the project. ruby_ast_gen reads the same pattern.
  private[atom] val RUBY_IGNORE_REGEX =
      "((^|.*[/\\\\])(docs|vendor|spec)[/\\\\].*)|(.*_spec\\.rb)"

  private val COMMON_IGNORE_DIRS_ENV = "CHEN_IGNORE_DIRS"
  // Identify directories to ignore for python
  private val defaultPythonIgnoreDirs = Seq(
    "samples",
    "docs",
    "virtualenvs",
    "venv",
    "benchmarks",
    "tutorials"
  )
  private val defaultPythonIgnorePathFragments = Seq("noxfile")
  private val testIgnoreDirs                   = Seq("test", "tests", "mocks")
  private val ignoreTestDirs: Boolean =
      Option(System.getenv("CHEN_IGNORE_TEST_DIRS"))
          .exists(_.trim.equalsIgnoreCase("true"))
  private val pythonIgnoreDirsEnv                   = "CHEN_PYTHON_IGNORE_DIRS"
  private val pythonSpecificIgnoreDirs: Seq[String] = envSpecificIgnoreDirs(pythonIgnoreDirsEnv)
  private val basePythonIgnoreDirs: Seq[String] =
    val pythonBaseIgnoreDirs = pythonSpecificIgnoreDirs match
      case Seq() => defaultPythonIgnoreDirs
      case dirs  => dirs
    (pythonBaseIgnoreDirs ++ commonIgnoreDirs).distinct
  private val pyIgnoreDirs: Seq[String] = appendTestIgnoreDirs(basePythonIgnoreDirs)
  private val pythonIgnorePathFragments: Seq[String] = pythonSpecificIgnoreDirs match
    case Seq() => defaultPythonIgnorePathFragments
    case _     => Seq.empty
  // This regex will be eventually passed to chen
  private val pythonIgnoredFilesRegex: String = combineIgnoredFilesRegex(
    ignoredDirectoriesRegex(pyIgnoreDirs),
    ignoredPathFragmentsRegex(pythonIgnorePathFragments)
  )

  private def parseIgnoreDirs(value: String): Seq[String] =
      value.split(',').map(_.trim).filter(_.nonEmpty).toSeq

  private def commonIgnoreDirs: Seq[String] =
      envSpecificIgnoreDirs(COMMON_IGNORE_DIRS_ENV)

  private def envIgnoreDirs(envVars: String*): Seq[String] =
      (commonIgnoreDirs ++ envSpecificIgnoreDirs(envVars*)).distinct

  private def envSpecificIgnoreDirs(envVars: String*): Seq[String] =
      envVars.flatMap(envVar => Option(System.getenv(envVar)).toSeq.flatMap(parseIgnoreDirs))
          .distinct

  private def appendTestIgnoreDirs(ignoreDirs: Seq[String]): Seq[String] =
      if ignoreTestDirs then (ignoreDirs ++ testIgnoreDirs).distinct
      else ignoreDirs.distinct

  private def ignoredPathFragmentsRegex(ignoreDirs: Seq[String]): Option[String] =
    val escapedPathFragments = ignoreDirs.filter(_.nonEmpty).map(Pattern.quote)
    Option.when(escapedPathFragments.nonEmpty)(s".*(?:${escapedPathFragments.mkString("|")}).*")

  private def ignoredDirectoriesRegex(ignoreDirs: Seq[String]): Option[String] =
    val directoryPatterns = ignoreDirs.map(toDirectoryRegex).filter(_.nonEmpty)
    Option.when(directoryPatterns.nonEmpty) {
        s"(?:^|.*[/\\\\])(?:${directoryPatterns.mkString("|")})(?:[/\\\\].*|$$)"
    }

  private def toDirectoryRegex(ignoreDir: String): String =
      ignoreDir
          .replace('\\', '/')
          .stripPrefix("./")
          .stripPrefix("/")
          .stripSuffix("/")
          .split("/+")
          .filter(_.nonEmpty)
          .map(Pattern.quote)
          .mkString("[/\\\\]")

  private def ignoredFilesRegexFromEnv(envVars: String*): Option[String] =
      ignoredDirectoriesRegex(appendTestIgnoreDirs(envIgnoreDirs(envVars*)))

  private def ignoredFilesRegex(defaultRegex: String, envVars: String*): String =
      combineIgnoredFilesRegex(Some(defaultRegex), ignoredFilesRegexFromEnv(envVars*))

  /** The C/C++ ignore pattern filters out every translation unit a compile database lists: the
    * analysis would see an empty project and say nothing about why. Say it, naming the pattern and
    * the option that replaces it. Each unit is matched as the frontend matches it: its path,
    * resolved against the entry's directory, relative to the input root, matched whole. An
    * `--exclude-regex` of the user's own replaces the default, so there is nothing to explain.
    */
  /** The default C/C++ ignore pattern removing files is normal for a docs folder and silent data
    * loss for an input whose own paths trip it: say how many files it dropped, so a project that
    * analyses empty has a reason to read. One walk of the input with no ignore pattern, filtered
    * with the default; a pattern the user passed needs no explaining.
    */
  private def warnWhenIgnoredFilesAreRemoved(finalConfig: CConfig, config: AtomConfig): Unit =
    val pattern = finalConfig.ignoredFilesRegex.pattern.toString
    if pattern.nonEmpty && !config.frontendArgs.contains("exclude-regex") then
      val unfiltered = finalConfig.copy().withInheritedFields(finalConfig).withIgnoredFilesRegex("")
      val root       = finalConfig.inputPath
      val all        = new ProjectSources(unfiltered).files
      val regex      = pattern.r
      val dropped = all.count(f =>
        val relative = scala.util.Try(
          java.nio.file.Paths.get(root).toAbsolutePath.relativize(
            java.nio.file.Paths.get(f).toAbsolutePath
          ).toString
        ).getOrElse(f)
        regex.matches(relative)
      )
      if dropped > 0 then
        System.err.println(
          s"atom: the C/C++ ignore pattern '$pattern' drops $dropped of ${all.length} source " +
              "and header files under the input. Pass --exclude-regex with a pattern of your " +
              "own to replace it."
        )
  end warnWhenIgnoredFilesAreRemoved

  private def warnWhenIgnoredUnitsAreEverything(config: AtomConfig, pattern: String): Unit =
      if !config.frontendArgs.contains("exclude-regex") then
        for
          dbPath <- config.frontendArgs.get("compile-commands")
          source <- scala.util.Try(better.files.File(dbPath).contentAsString).toOption
          json   <- io.circe.parser.parse(source).toOption
          units  <- json.asArray
        do
          val root = config.inputPath.path.toAbsolutePath.normalize
          val relative = units.flatMap(_.asObject).flatMap { o =>
              for
                file <- o("file").flatMap(_.asString).filter(_.nonEmpty)
                dir = o("directory").flatMap(_.asString).getOrElse(".")
              yield
                val path = java.nio.file.Paths.get(dir).resolve(file).toAbsolutePath.normalize
                if path.startsWith(root) then root.relativize(path).toString else path.toString
          }
          val regex = pattern.r
          if relative.nonEmpty && relative.forall(regex.matches) then
            System.err.println(
              s"atom: every unit in $dbPath is filtered out by the default C/C++ ignore pattern " +
                  s"'$pattern'. Pass --exclude-regex with a pattern of your own to replace it."
            )
  end warnWhenIgnoredUnitsAreEverything

  private def combineIgnoredFilesRegex(regexes: Option[String]*): String =
      regexes.flatten.filter(_.nonEmpty).map(regex => s"(?:$regex)").mkString("|")

  val DEFAULT_EXPORT_DIR: String = "atom-exports"
  // Possible values: graphml, dot
  val DEFAULT_EXPORT_FORMAT: String = "graphml"

  /** Accepted values for the `--cache` flag. Each maps to a `chen.cache.*` JVM system property
    * consumed by the analysis core's cache controller at runtime.
    */
  val CacheModes: Set[String] =
      Set("all", "none", "no-ast", "no-cpg", "no-astgen", "no-summary")

  /** Translates a friendly `--cache <mode>` value into the JVM system properties consumed by the
    * analysis core. These must be set before the frontend runs, so they are applied during option
    * parsing rather than threaded through `frontendArgs`.
    */
  def applyCacheMode(mode: String): Unit = mode match
    case "all"        => // default caching; nothing to disable
    case "none"       => System.setProperty("chen.cache.disabled", "true")
    case "no-ast"     => System.setProperty("chen.cache.disabled.ast", "true")
    case "no-cpg"     => System.setProperty("chen.cache.disabled.cpg", "true")
    case "no-astgen"  => System.setProperty("chen.cache.disabled.astgen", "true")
    case "no-summary" => System.setProperty("chen.cache.disabled.summary", "true")
    case _            =>
  // Possible values: no-delombok, default, types-only, run-delombok
  private val DEFAULT_DELOMBOK_MODE: String =
      sys.env.getOrElse("CHEN_DELOMBOK_MODE", "types-only")
  private val TYPE_PROPAGATION_ITERATIONS = 1
  // Python keeps the base default of 2. Interprocedural type recovery needs at least two
  // rounds (the first only populates the symbol table), and Python was already getting 2 by
  // accident: the recovery pass used to be built from a literal config that discarded the
  // requested count. Measured on the five published packages, dropping to 1 costs ~4 points
  // of ANY and resolves fewer calls, so the accident was the better setting - it is now the
  // stated one.
  private val PYTHON_TYPE_PROPAGATION_ITERATIONS = 2
  private val MAVEN_JAR_PATH: File               = File.home / ".m2" / "repository"
  private val GRADLE_JAR_PATH: File = File.home / ".gradle" / "caches" / "modules-2" / "files-2.1"
  private val SBT_JAR_PATH: File    = File.home / ".ivy2" / "cache"
  private val JAR_INFERENCE_PATHS: Set[String] =
      Set(MAVEN_JAR_PATH.pathAsString, GRADLE_JAR_PATH.pathAsString, SBT_JAR_PATH.pathAsString)

  private def findAndroidJar(dirs: Seq[File]): Option[String] =
      dirs
          .filter(_.isDirectory)
          .flatMap(_.glob("**/android.jar"))
          .map(_.pathAsString)
          .headOption

  private lazy val androidJarPath: Option[String] =
    val envDir    = Option(System.getenv("ANDROID_HOME")).map(File(_))
    val macSdkDir = File.home / "Library" / "Android" / "sdk"
    findAndroidJar(Seq(envDir, Some(macSdkDir)).flatten)
  // Custom include paths for c/c++
  private lazy val C2ATOM_INCLUDE_PATH =
      includePathsFrom(sys.env.getOrElse("CHEN_INCLUDE_PATH", ""))

  /** The include directories listed in a `CHEN_INCLUDE_PATH` value. On Linux and macOS the entries
    * may be separated by `:` or `;`; on Windows only by `;`, since `:` follows a drive letter
    * there. Entries that are not directories are reported and skipped.
    */
  private[atom] def includePathsFrom(
    value: String,
    windows: Boolean = java.io.File.pathSeparatorChar == ';'
  ): Set[String] =
    val entries = value.split(if windows then ";" else "[:;]").map(_.trim).filter(_.nonEmpty)
    val (dirs, missing) = entries.partition(File(_).isDirectory)
    missing.foreach(m =>
        System.err.println(s"CHEN_INCLUDE_PATH: '$m' is not a directory and is ignored")
    )
    dirs.toSet

  private val optionParser: OptionParser[BaseConfig] = new scopt.OptionParser[BaseConfig]("atom"):
    opt[String]('o', "output")
        .text("output filename. Default app.⚛ or app.atom in windows")
        .action((x, c) =>
            c match
              case config: AtomConfig =>
                  config.outputAtomFileGiven = true
                  config.withOutputAtomFile(File(x))
              case _ => c
        )
    opt[String]('s', "slice-outfile")
        .text("export intra-procedural slices as json")
        .action((x, c) =>
            c match
              case config: AtomConfig =>
                  config.outputSliceFileGiven = true
                  config.withOutputSliceFile(File(x))
              case _ => c
        )
    opt[String]('l', "language")
        .text("source language")
        .required()
        .action((x, c) =>
            c match
              case config: AtomConfig => config.withLanguage(x)
              case _                  => c
        )
        .validate(x =>
            if x.isBlank then failure(s"Please specify a language using the --language option.")
            else success
        )
    opt[String]("frontend-args")
        .unbounded()
        .text(
          "Advanced frontend configuration: comma-separated key=value pairs, where a list value keeps its own commas. Repeatable. E.g. --frontend-args defines=DEBUG,NDEBUG,only-ast-cache=true"
        )
        .validate(x => FrontendArgsApplier.parseFrontendArgs(x).map(_ => ()))
        .action((x, c) =>
            c match
              case config: AtomConfig =>
                  config.withFrontendArgs(
                    FrontendArgsApplier.parseFrontendArgs(x).getOrElse(Map.empty)
                  )
              case _ => c
        )
    opt[Unit]("frontend-args-keys")
        .text(
          "Print the supported --frontend-args keys for the selected language (-l) and exit."
        )
        .action((_, c) =>
            c match
              case config: AtomConfig => config.withFrontendArgsKeys(true)
              case _                  => c
        )
    // --- First-class universal frontend flags (populate the same frontendArgs channel) ---
    opt[String]("exclude")
        .text("Comma-separated files/folders to exclude (relative to input or absolute).")
        .action((x, c) =>
            c match
              case config: AtomConfig => config.withFrontendArg("exclude", x)
              case _                  => c
        )
    opt[String]("exclude-regex")
        .text("Regex of file paths to exclude during analysis.")
        .action((x, c) =>
            c match
              case config: AtomConfig => config.withFrontendArg("exclude-regex", x)
              case _                  => c
        )
    opt[Unit]("no-ast-cache")
        .text("Disable the on-disk AST cache for this run (default: enabled).")
        .action((_, c) =>
            c match
              case config: AtomConfig => config.withFrontendArg("enable-ast-cache", "false")
              case _                  => c
        )
    opt[String]("cache-dir")
        .text("Directory for the caches (default: <input>/.chen).")
        .action((x, c) =>
            c match
              case config: AtomConfig => config.withFrontendArg("ast-cache-dir", x)
              case _                  => c
        )
    opt[Unit]("schema-check")
        .text("Enable early schema validation during AST creation.")
        .action((_, c) =>
            c match
              case config: AtomConfig =>
                  config.withFrontendArg("enable-early-schema-checking", "true")
              case _ => c
        )
    opt[Unit]("no-dummy-types")
        .text("Disable placeholder dummy types during type propagation.")
        .action((_, c) =>
            c match
              case config: AtomConfig => config.withFrontendArg("no-dummyTypes", "true")
              case _                  => c
        )
    opt[Int]("type-prop-iterations")
        .text("Maximum iterations of type propagation (applies to supported frontends).")
        .action((x, c) =>
            c match
              case config: AtomConfig => config.withFrontendArg("type-prop-iterations", x.toString)
              case _                  => c
        )
    opt[String]("cache")
        .text(
          "Cache mode: all (default) | none | no-ast | no-cpg | no-astgen | no-summary."
        )
        .action((x, c) =>
            c match
              case config: AtomConfig =>
                  applyCacheMode(x.trim.toLowerCase)
                  c
              case _ => c
        )
        .validate(x =>
          val mode = x.trim.toLowerCase
          if CacheModes.contains(mode) then success
          else failure(s"Unknown cache mode '$x'. Use: ${CacheModes.mkString(", ")}.")
        )
    // Deliberately NOT --profile: that name is the reachability flow-filtering profile. This is
    // the opt-in per-stage timing/allocation report; disabled entirely without it.
    opt[String]("perf-report")
        .text(
          "Opt-in per-stage performance report: pass a file path to have atom append NDJSON " +
              "lines (wall ms, applying-thread CPU ms / allocated MB) for every frontend, pass, " +
              "dataflow and slicing stage. Separate analysis from verification timing with it."
        )
        .action((x, c) =>
          if x.trim.nonEmpty then System.setProperty("chen.perf.report", x.trim)
          c
        )
    // Opt-in per-file parse report (chen#255): what the frontends left out, as one JSON document.
    // Without it nothing is collected and nothing is written.
    opt[String]("parse-report")
        .text(
          "Opt-in per-file parse report: pass a file path to have atom write one JSON document " +
              "naming every file the frontends left out or only partly read, with the outcome " +
              "(unparsed, dropped, partial), the stage and the parser's reason. Separate a broken " +
              "project from a quietly incomplete one with it. Written even when the run fails."
        )
        .action((x, c) =>
          if x.trim.nonEmpty then System.setProperty("chen.parse.report", x.trim)
          c
        )
    // --- Per-language frontend flags (applied only when -l matches) ---
    opt[String]("cpp-standard")
        .text("C/C++ standard, e.g. c++17, c++20. (C/C++ only)")
        .action((x, c) =>
            c match
              case config: AtomConfig => config.withFrontendArg("cpp-standard", x)
              case _                  => c
        )
    opt[String]("define")
        .unbounded()
        .text("Define a preprocessor name. Repeatable. (C/C++ only)")
        .action((x, c) =>
            c match
              case config: AtomConfig => config.withAppendedFrontendArg("defines", x)
              case _                  => c
        )
    opt[Unit]("auto-defines")
        .text(
          "Run a macro census first and define the build-option macros (CONFIG_*, ENABLE_*, template-declared) that hide #if code. Opt-in: it changes what is analysed. (C/C++ only)"
        )
        .action((_, c) =>
            c match
              case config: AtomConfig => config.withFrontendArg("auto-defines", "true")
              case _                  => c
        )
    opt[String]("suggest-defines")
        .valueName("<file>")
        .text(
          "Write the macro census to <file>.json and a reviewable --macro-files header to <file>.h, then exit; with --auto-defines, write it and continue. (C/C++ only)"
        )
        .action((x, c) =>
            c match
              case config: AtomConfig => config.withFrontendArg("macro-census", x)
              case _                  => c
        )
    opt[String]("include-path")
        .unbounded()
        .text("Header include path. Repeatable. (C/C++ only)")
        .action((x, c) =>
            c match
              case config: AtomConfig => config.withAppendedFrontendArg("includes", x)
              case _                  => c
        )
    opt[String]("compile-commands")
        .valueName("<file|dir>")
        .text(
          "Parse the translation units of a JSON compilation database (compile_commands.json, or a directory holding one) with their own flags. (C/C++ only)"
        )
        .action((x, c) =>
            c match
              case config: AtomConfig => config.withFrontendArg("compile-commands", x)
              case _                  => c
        )
    opt[Unit]("compile-commands-only")
        .text("With --compile-commands, parse only the database's translation units. (C/C++ only)")
        .action((_, c) =>
            c match
              case config: AtomConfig => config.withFrontendArg("compile-commands-only", "true")
              case _                  => c
        )
    opt[String]("c-build-contexts")
        .valueName("<first|all>")
        .text(
          "With a compilation database that compiles one file more than once: analyse the first entry's build context (first, the default) or every distinct one (all, a function whose body differs keeps one copy per context). (C/C++ only)"
        )
        .validate(x =>
            if Set("first", "all").contains(x.trim.toLowerCase) then success
            else failure(s"unknown --c-build-contexts `$x`; expected first or all")
        )
        .action((x, c) =>
            c match
              case config: AtomConfig => config.withFrontendArg("c-build-contexts", x)
              case _                  => c
        )
    opt[Unit]("c-isolate")
        .text(
          "Parse each translation unit in a worker process of its own; a unit whose worker exits, hangs or runs out of memory is reported with the reason and retried once in a fresh worker. (C/C++ only)"
        )
        .action((_, c) =>
            c match
              case config: AtomConfig => config.withFrontendArg("c-isolate", "true")
              case _                  => c
        )
    opt[String]("c-frontend")
        .valueName("<cdt|edg|edg-fallback>")
        .text(
          "The C/C++ frontend: cdt (default, the Eclipse CDT parser), edg (the EDG front end, through the edga exporter), or edg-fallback (edg, with cdt for the files edga cannot export). (C/C++ only)"
        )
        .action((x, c) =>
            c match
              case config: AtomConfig => config.withFrontendArg("c-frontend", x)
              case _                  => c
        )
    opt[String]("edga-path")
        .valueName("<file>")
        .text(
          "The edga binary for the edg frontends (default: EDGA_PATH, then the PATH). (C/C++ only)"
        )
        .action((x, c) =>
            c match
              case config: AtomConfig => config.withFrontendArg("edga-path", x)
              case _                  => c
        )
    opt[String]("delombok-mode")
        .text("Delombok strategy: no-delombok|default|types-only|run-delombok. (Java only)")
        .action((x, c) =>
            c match
              case config: AtomConfig => config.withFrontendArg("delombok-mode", x)
              case _                  => c
        )
    opt[String]("jdk-path")
        .text("JDK used to resolve builtin Java types. (Java, JVM bytecode and Scala)")
        .action((x, c) =>
            c match
              case config: AtomConfig => config.withFrontendArg("jdk-path", x)
              case _                  => c
        )
    opt[Unit]("fetch-deps")
        .text("Fetch dependency jars for extra type information. (Java only)")
        .action((_, c) =>
            c match
              case config: AtomConfig => config.withFrontendArg("fetch-dependencies", "true")
              case _                  => c
        )
    opt[Unit]("no-build-tools")
        .text(
          "Never run the project's build tools: no Maven or Gradle dependency fetch and no " +
              "delombok for Java sources, and no scalasem (sbt) for Scala. Overrides --fetch-deps, " +
              "--delombok-mode and the same keys from --frontend-args or a config file."
        )
        .action((_, c) =>
            c match
              case config: AtomConfig => config.withBuildTools(false)
              case _                  => c
        )
    opt[Boolean]("ts-types")
        .text("Resolve types from TypeScript declarations (default: true). (JS/TS only)")
        .action((x, c) =>
            c match
              case config: AtomConfig => config.withFrontendArg("ts-types", x.toString)
              case _                  => c
        )
    opt[Unit]("flow")
        .text("Enable Flow mode. (JS only)")
        .action((_, c) =>
            c match
              case config: AtomConfig => config.withFrontendArg("flow", "true")
              case _                  => c
        )
    opt[String]("venv-dir")
        .text("Virtual-environment directory (default: .venv). (Python only)")
        .action((x, c) =>
            c match
              case config: AtomConfig => config.withFrontendArg("venv-dir", x)
              case _                  => c
        )
    opt[String]("ignore-paths")
        .text("Comma-separated paths to ignore from analysis. (Python only)")
        .action((x, c) =>
            c match
              case config: AtomConfig => config.withFrontendArg("ignore-paths", x)
              case _                  => c
        )
    opt[String]("android-sdk")
        .text(
          "Path to android.jar, a platform directory holding it, or an SDK directory. (Jimple/Android only)"
        )
        .validate(x =>
            resolveAndroidSdk(x) match
              case Left(err) => failure(err)
              case Right(_)  => success
        )
        .action((x, c) =>
            c match
              case config: AtomConfig =>
                  // validated above: the path resolves to an android.jar
                  val jar = resolveAndroidSdk(x) match
                    case Right(resolved) => resolved
                    case Left(_)         => x
                  config.withFrontendArg("android", jar)
              case _ => c
        )
    opt[String]("app-prefix")
        .text(
          "Application package of a bytecode input; repeatable. Replaces the boundary the APK or jar manifest would give, and the jar's package prefixes. (Jimple only)"
        )
        .action((x, c) =>
            c match
              case config: AtomConfig =>
                  config.withAppPrefixes(config.appPrefixes.getOrElse(Nil) :+ x)
              case _ => c
        )
    opt[String]("external-paths")
        .text(
          "Regular expression of vendored input paths (third_party/, a copied single-header library); matched files are parsed as always but their methods and types are marked external, and uses of them from the project become callsites records. The match is relative to the input root, with / as separator, and begins at a path segment (third_party does not match src/not_third_party). A BOM given with --bom-file or --bom-dir marks the directories of its components (cdx:vendored:path) the same way. (Not for bytecode inputs.)"
        )
        .action((x, c) =>
            c match
              case config: AtomConfig =>
                  config.withFrontendArgs(Map("external-paths" -> x))
              case _ => c
        )
    opt[Int]("solver-depth")
        .text("Recursive jar unpacking depth (default: 1). (Jimple/Scala only)")
        .action((x, c) =>
            c match
              case config: AtomConfig => config.withFrontendArg("depth", x.toString)
              case _                  => c
        )
    opt[Unit]("full-resolver")
        .text("Enable whole-program, transitive call resolution. (Jimple/Scala only)")
        .action((_, c) =>
            c match
              case config: AtomConfig => config.withFrontendArg("full-resolver", "true")
              case _                  => c
        )
    opt[String]("php-ini")
        .text("php.ini path for the PHP parser. (PHP only)")
        .action((x, c) =>
            c match
              case config: AtomConfig => config.withFrontendArg("php-ini", x)
              case _                  => c
        )
    opt[Unit]("disable-type-stubs")
        .text("Disable type-stub based type recovery. (Ruby only)")
        .action((_, c) =>
            c match
              case config: AtomConfig => config.withFrontendArg("disable-type-stubs", "true")
              case _                  => c
        )
    opt[Unit]("with-data-deps")
        .text("generate the atom with data-dependencies - defaults to `false`")
        .action((_, c) =>
            c match
              case config: AtomConfig => config.withDataDependencies(true)
              case _                  => c
        )
    opt[Unit]("remove-atom")
        .text("do not persist the atom file - defaults to `false`")
        .action((_, c) =>
            c match
              case config: AtomConfig => config.withRemoveAtom(true)
              case _                  => c
        )
    opt[Unit]('x', "export-atom")
        .text("export the atom file with data-dependencies to graphml - defaults to `false`")
        .action((_, c) =>
            c match
              case config: AtomConfig =>
                  config.withExportAtom(true)
              case _ => c
        )
    opt[Unit]("reuse-atom")
        .text(
          "reuse existing atom file - defaults to `false`. The memory-safety command reuses an " +
              "atom any command built: when the atom carries no memory-safety overlay tags, the " +
              "overlay runs over the loaded graph in memory and the atom file itself is not changed. " +
              "reachables and data-flow build an atom made with other BOMs than those given with " +
              "--bom-file or --bom-dir again from its source, which has to be the input."
        )
        .action((_, c) =>
            c match
              case config: AtomConfig =>
                  config.withReuseAtom(true)
              case _ => c
        )
    opt[String]("export-dir")
        .text(s"export directory. Default: $DEFAULT_EXPORT_DIR")
        .action((x, c) =>
            c match
              case config: AtomConfig => config.withExportDir(x)
              case _                  => c
        )
    opt[String]("export-format")
        .text(s"export format graphml or dot. Default: $DEFAULT_EXPORT_FORMAT")
        .action((x, c) =>
            c match
              case config: AtomConfig => config.withExportFormat(x)
              case _                  => c
        )
    opt[String]("config")
        .text(
          "path to a JSON config file with frontend options and settings for the export and " +
              "algorithms commands. An empty file sets nothing."
        )
        .action((x, c) =>
            c match
              case config: AtomConfig => config.withConfigFile(Option(File(x)))
              case _                  => c
        )
    opt[Unit]("project-config")
        .text(
          "read atom.json, .atom/atom.json or .atom/config.json from the input directory when " +
              "--config is not given. Off by default, since that file comes from the analysed project."
        )
        .action((_, c) =>
            c match
              case config: AtomConfig => config.withProjectConfig(true)
              case _                  => c
        )
    opt[String]("memory-api-config")
        .text(
          "path to a JSON file (memory-apis.json schema) merged over the built-in memory-API " +
              "inventory by API name, declaring in-house wrappers or platform argument roles. " +
              "(C/C++ only)"
        )
        .action((x, c) =>
            c match
              case config: AtomConfig => config.withMemoryApiConfigFile(Option(File(x)))
              case _                  => c
        )
    opt[String]("validation-config")
        .text(
          "path to a JSON file declaring validators/sanitisers (chennai.json schema). Reachable " +
              "flows passing through a declared sanitiser are dropped for its categories."
        )
        .action((x, c) =>
            c match
              case config: AtomConfig => config.withValidationConfigFile(Option(File(x)))
              case _                  => c
        )
    opt[String]("bom-file")
        .text(
          "the project's CycloneDX BOM or VDR, e.g. from cdxgen. Reachables takes package purls " +
              "and component tags from it; without it or --bom-dir, a BOM in the input directory is used."
        )
        .validate(x =>
            if File(x).isRegularFile then success
            else failure(s"The BOM file `$x` passed via `--bom-file` does not exist.")
        )
        .action((x, c) =>
            c match
              case config: AtomConfig => config.withBomFile(Option(File(x)))
              case _                  => c
        )
    opt[String]("bom-dir")
        .text(
          "a directory of CycloneDX BOMs: every *bom*.json, *.cdx.json and *.vdr.json under it is " +
              "used as with --bom-file."
        )
        .validate(x =>
            if File(x).isDirectory then success
            else failure(s"The BOM directory `$x` passed via `--bom-dir` is not a directory.")
        )
        .action((x, c) =>
            c match
              case config: AtomConfig => config.withBomDir(Option(File(x)))
              case _                  => c
        )
    opt[String]("file-filter")
        .text(s"the name of the source file to generate slices from. Uses regex.")
        .action((x, c) => c.withFileFilter(Option(x)))
    opt[String]("method-name-filter")
        .text(s"filters in slices that go through specific methods by names. Uses regex.")
        .action((x, c) => c.withMethodNameFilter(Option(x)))
    opt[String]("method-parameter-filter")
        .text(
          s"filters in slices that go through methods with specific types on the method parameters. Uses regex."
        )
        .action((x, c) => c.withMethodParamTypeFilter(Option(x)))
    opt[String]("method-annotation-filter")
        .text(
          s"filters in slices that go through methods with specific annotations on the methods. Uses regex."
        )
        .action((x, c) => c.withMethodAnnotationFilter(Option(x)))
    opt[Int]("max-num-def")
        .text(
          s"maximum number of definitions in per-method data flow calculation - defaults to $DEFAULT_MAX_DEFS"
        )
        .action((x, c) =>
            c match
              case config: AtomConfig => config.withMaxNumDef(x)
              case _                  => c
        )
        .validate(x =>
            if x <= 0 then failure("`max-num-def` must be an integer larger than 0")
            else success
        )
    opt[Unit]("legacy-dataflow")
        .text(
          "use the classic data-flow engine and disable mini-graph fragment caching. By default " +
              "atom uses the faster, lower-allocation Flux engine with fragment caching enabled."
        )
        .action((_, c) =>
            c match
              case config: AtomConfig =>
                  config.withUseFluxEngine(false).withCacheFragments(false)
              case _ => c
        )
    arg[String]("input")
        .optional()
        .text("source file or directory")
        .action((x, c) => c.withInputPath(File(x)))
        .validate { x =>
            if x == "" then failure("Input path required")
            else if !File(x).exists then
              failure(s"Input path does not exist at `\"$x\"`, exiting.")
            else success
        }
    cmd("parsedeps")
        .text("Extract dependencies from the build file and imports")
        .action((_, *) => AtomParseDepsConfig().withRemoveAtom(true))
    cmd("data-flow")
        .text("Extract backward data-flow slices")
        .action((_, _) => AtomDataFlowConfig().withDataDependencies(true))
        .children(
          opt[Int]("slice-depth")
              .text(
                s"the max depth to traverse the DDG for the data-flow slice - defaults to $DEFAULT_SLICE_DEPTH."
              )
              .action((x, c) =>
                  c match
                    case c: AtomDataFlowConfig =>
                        c.sliceDepth = x
                        c
                    case _ => c
              ),
          opt[String]("sink-filter")
              .text(s"filters on the sink's `code` property. Uses regex.")
              .action((x, c) =>
                  c match
                    case c: AtomDataFlowConfig =>
                        c.sinkPatternFilter = Option(x)
                        c
                    case _ => c
              )
        )
    cmd("usages")
        .text("Extract local variable and parameter usages")
        .action((_, *) => AtomUsagesConfig())
        .children(
          opt[Int]("min-num-calls")
              .text(s"the minimum number of calls required for a usage slice - defaults to 1.")
              .action((x, c) =>
                  c match
                    case c: AtomUsagesConfig =>
                        c.minNumCalls = x
                        c
                    case _ => c
              ),
          opt[Unit]("include-source")
              .text(s"includes method source code in the slices - defaults to false.")
              .action((_, c) =>
                  c match
                    case c: AtomUsagesConfig =>
                        c.includeMethodSource = true
                        c
                    case _ => c
              ),
          opt[Unit]("extract-endpoints")
              .text(
                s"extract http endpoints and convert to openapi format using atom-tools - defaults to false."
              )
              .action((_, c) =>
                  c match
                    case c: AtomUsagesConfig =>
                        c.extractEndpoints = true
                        c
                    case _ => c
              ),
          opt[String]("also-callsites")
              .text(
                "also write the callsites slice to the given path: the atom is built and tagged once for both slices."
              )
              .action((x, c) =>
                  c match
                    case c: AtomUsagesConfig => c.withAlsoCallsites(Option(File(x)))
                    case _                   => c
              )
        )
    cmd("callsites")
        .text(
          "Extract one record per use of an imported module, class or header, for every language atom reads"
        )
        .action((_, *) => AtomCallsitesConfig())
    cmd("reachables")
        .text("Extract reachable data-flow slices based on automated framework tags")
        .action((_, *) => AtomReachablesConfig().withDataDependencies(true))
        .children(
          opt[String]("source-tag")
              .text(s"source tag - defaults to framework-input. Comma-separated values allowed.")
              .action((x, c) =>
                  c match
                    case c: AtomReachablesConfig =>
                        c.sourceTag = x.split("[,|]").map(_.trim).filter(_.nonEmpty).toIndexedSeq
                        c
                    case _ => c
              ),
          opt[String]("sink-tag")
              .text(s"sink tag - defaults to framework-output. Comma-separated values allowed.")
              .action((x, c) =>
                  c match
                    case c: AtomReachablesConfig =>
                        c.sinkTag = x.split("[,|]").map(_.trim).filter(_.nonEmpty).toIndexedSeq
                        c
                    case _ => c
              ),
          opt[Int]("slice-depth")
              .text(
                s"the max depth to traverse the DDG during reverse reachability - defaults to $DEFAULT_SLICE_DEPTH."
              )
              .action((x, c) =>
                  c match
                    case c: AtomReachablesConfig =>
                        c.sliceDepth = x
                        c
                    case _ => c
              ),
          opt[Unit]("include-crypto")
              .text(
                "includes crypto library flows, and writes the TLS settings of the code as records to <slices file without .json>.crypto.json - defaults to false."
              )
              .action((_, c) =>
                  c match
                    case c: AtomReachablesConfig =>
                        c.includeCryptoFlows = true
                        c
                    case _ => c
              ),
          opt[String]("profile")
              .text(
                s"reduce false positives with a flow-filtering profile: ${ReachabilityProfile.names.mkString(", ")}. Defaults to generic (no extra filtering)."
              )
              .action((x, c) =>
                  c match
                    case c: AtomReachablesConfig =>
                        c.profile = x
                        c
                    case _ => c
              )
        )
    cmd("memory-safety")
        .text(
          "Run the memory-safety overlay and write findings (rule, cwe, kind, confidence, flow) as JSON or SARIF. " +
              "With --reuse-atom the overlay runs over the loaded graph when the reused atom carries no overlay tags; " +
              "the atom file itself is not changed."
        )
        .action((_, _) => AtomMemorySafetyConfig().withDataDependencies(true))
        .children(
          opt[String]("min-confidence")
              .text(
                s"drop findings below this confidence: high, medium or low. Defaults to keeping all."
              )
              .action((x, c) =>
                  c match
                    case c: AtomMemorySafetyConfig => c.withMinConfidence(x)
                    case _                         => c
              ),
          opt[String]("format")
              .text("output format: json or sarif (SARIF 2.1.0). Default: json.")
              .action((x, c) =>
                  c match
                    case c: AtomMemorySafetyConfig => c.withFormat(x)
                    case _                         => c
              ),
          opt[Unit]("include-system-headers")
              .text(
                "keep findings located in a file outside the analysed directory, such as a header " +
                    "from a system include directory. They are dropped by default; kept ones print " +
                    "their absolute path."
              )
              .action((_, c) =>
                  c match
                    case c: AtomMemorySafetyConfig => c.withIncludeSystemHeaders(true)
                    case _                         => c
              ),
          opt[String]("memory-api-profiles")
              .text(
                "which declared memory-API library profiles the overlay applies: auto selects " +
                    "per translation unit by the headers it includes, none turns profiles off, " +
                    "or a comma list of profile names forces exactly those. Default: auto. (C/C++ only)"
              )
              .validate(x =>
                val mode = x.trim
                if mode == "auto" || mode == "none" then success
                else if mode.nonEmpty && mode.split(",").forall(_.trim.nonEmpty) then success
                else
                  failure(
                    s"`memory-api-profiles` must be `auto`, `none` or a comma list of profile names."
                  )
              )
              .action((x, c) =>
                  c match
                    case c: AtomMemorySafetyConfig => c.withMemoryApiProfiles(x)
                    case _                         => c
              )
        )
    cmd("export")
        .text("Export the atom to a graph format (dot, graphml, gexf, graphson, neo4jcsv, gnn)")
        .action((_, _) => AtomExportConfig().withDataDependencies(true))
        .children(
          opt[String]("format")
              .text("export format: dot, graphml, gexf, graphson, neo4jcsv or gnn")
              .action((x, c) =>
                  c match
                    case c: AtomExportConfig => c.withExportFormat(x).asInstanceOf[AtomExportConfig]
                    case _                   => c
              ),
          opt[String]("scope")
              .text("export scope: whole or methods. Default: whole")
              .action((x, c) =>
                  c match
                    case c: AtomExportConfig => c.withScope(x)
                    case _                   => c
              ),
          opt[String]("out")
              .text(s"output directory. Default: $DEFAULT_EXPORT_DIR")
              .action((x, c) =>
                  c match
                    case c: AtomExportConfig => c.withExportDir(x).asInstanceOf[AtomExportConfig]
                    case _                   => c
              )
        )
    cmd("algorithms")
        .text("Run a graph algorithm over the atom and write the result as JSON")
        .action((_, _) => AtomAlgorithmsConfig().withDataDependencies(true))
        .children(
          opt[String]("type")
              .text(
                "algorithm: scc, toposort, dominators, paths, centrality, lowest-common-ancestors, dependency-sequencer, union-find, heap-walker, or context-sensitive-paths"
              )
              .action((x, c) =>
                  c match
                    case c: AtomAlgorithmsConfig => c.withAlgoType(x)
                    case _                       => c
              ),
          opt[String]("source")
              .text("source method full-name pattern for the paths algorithm. Uses regex.")
              .action((x, c) =>
                  c match
                    case c: AtomAlgorithmsConfig => c.withSourceSelector(Option(x))
                    case _                       => c
              ),
          opt[String]("target")
              .text("target method full-name pattern for the paths algorithm. Uses regex.")
              .action((x, c) =>
                  c match
                    case c: AtomAlgorithmsConfig => c.withTargetSelector(Option(x))
                    case _                       => c
              ),
          opt[Int]("max-depth")
              .text("maximum path depth for the paths algorithm")
              .action((x, c) =>
                  c match
                    case c: AtomAlgorithmsConfig => c.withMaxDepth(x)
                    case _                       => c
              )
        )
    opt[Unit]("version")
        .text("print the versions of atom, chen, atom-parsetools and parsa, then exit")
        .action((_, c) => c)
    help("help").text("display this help message")

  def main(args: Array[String]): Unit =
    ProcessSupervision.install()
    run(args) match
      case Right(_) =>
      case Left(errMsg) =>
          if errMsg == null then
            println("Unexpected error")
          else if errMsg.nonEmpty && errMsg.contains(
              "storage metadata does not contain version number"
            )
          then
            println(
              "Existing app.atom appears to be corrupted. Please remove and re-run this command."
            )
          else
            println(s"Failure: $errMsg")
          System.exit(1)

  private[atom] def run(args: Array[String]): Either[String, String] =
      if args.contains("--version") then
        ToolVersions.current().lines.foreach(println)
        Right("Displayed versions")
      else
        // one report per run: the collector starts from empty however often this process runs
        ParseReporter.reset()
        UnitSettingsReporter.reset()
        parseReportContext = None
        try
          val result = runParsed(args.toList)
          // a tool inside the scanned input is not reported as the one the run used
          ToolVersions.appendToPerfReport(
            ToolVersions.current(excluded =
                parseReportContext.map(_._2).filter(_.nonEmpty).map(java.nio.file.Paths.get(_)).toSeq
            )
          )
          result
        finally writeParseReport()
  end run

  /** The language and input root of the run being parsed, for the parse report's header. Set once
    * the configuration parsed, kept for the report that is written even after a failed run.
    */
  private var parseReportContext: Option[(String, String)] = None

  /** Write the parse report `--parse-report` asked for, whatever the run returned, then clear the
    * property and the records so a later run in the same process starts clean. A run that fails
    * after the frontend still shows what was lost; a run that failed before any frontend ran writes
    * the same document with no records.
    */
  private def writeParseReport(): Unit =
      Option(System.getProperty("chen.parse.report")).foreach { path =>
        val (language, inputRoot) = parseReportContext.getOrElse(("", ""))
        val records               = ParseReporter.records
        ParseReport.write(
          path,
          ParseReport.document(
            ToolVersions.current().atom,
            language,
            inputRoot,
            records,
            UnitSettingsReporter.records
          )
        ) match
          case Failure(err) =>
              System.err.println(
                s"parse-report: failed to write $path: ${Option(err.getMessage).getOrElse("")}"
              )
          case Success(_) =>
        System.clearProperty("chen.parse.report")
        ParseReporter.reset()
      }
  end writeParseReport

  private def runParsed(parserArgs: List[String]): Either[String, String] =
    parseConfig(parserArgs) match
      case Right(config: AtomConfig) =>
          parseReportContext =
              Some((config.language, config.inputPath.canonicalPath))
          AtomConfigLoader(config) match
            case Right(loaded) =>
                if loaded.frontendArgsKeys then
                  println(FrontendArgsApplier.renderKeys(loaded.language))
                  Right("Displayed frontend-args keys")
                else if isCensusOnly(loaded) then
                  Try(
                    new C2Cpg().writeMacroCensus(
                      c2CpgConfig(loaded, loaded.outputAtomFile.pathAsString)
                    )
                  ).toEither.left.map(e => s"Macro census failed: ${e.getMessage}")
                      .map(_ => "Wrote the macro census")
                else
                  if hasCensusFlags(loaded) && !CensusLanguages.contains(
                      loaded.language.toUpperCase
                    )
                  then
                    println(
                      s"--auto-defines and --suggest-defines apply to C/C++ only; ignored for -l ${loaded.language}"
                    )
                  run(loaded, loaded.language)
            case Left(err) => Left(err)
          end match
      case Right(_)  => Left("Invalid configuration generated")
      case Left(err) => Left(err)
    end match
  end runParsed

  private def run(config: AtomConfig, language: String): Either[String, String] =
    placeDefaultOutputs(config, File.currentWorkingDirectory)
    for
      _ <- givenBoms(config)
      _ <- generateAtom(config, language)
    yield newAtomCreatedString(config)

  /** Moves the outputs the run did not name out of a current directory that cannot be written (a
    * run started inside a read-only source): the slices file and the export directory then go
    * beside the atom named with `-o`.
    */
  private[atom] def placeDefaultOutputs(config: AtomConfig, cwd: File): Unit =
      if config.outputAtomFileGiven && !java.nio.file.Files.isWritable(cwd.path) then
        val beside = config.outputAtomFile.parentOption.getOrElse(cwd)
        if !config.outputSliceFileGiven then
          config.withOutputSliceFile(beside / DEFAULT_SLICE_OUT_FILE)
        if config.exportDir == DEFAULT_EXPORT_DIR then
          config.withExportDir((beside / DEFAULT_EXPORT_DIR).pathAsString)

  /** The BOMs given with `--bom-file` or `--bom-dir`: none when neither was, and an error when both
    * were, the directory holds no BOM, or a given file is not a JSON BOM, which would otherwise be
    * read as a BOM without components.
    */
  private def givenBoms(config: AtomConfig): Either[String, List[File]] =
      (config.bomFile, config.bomDir) match
        case (Some(_), Some(_)) =>
            Left(
              "The arguments `--bom-file`, `--bom-dir` are mutually exclusive. Pass only one of them."
            )
        case (Some(file), None) =>
            if isJsonObject(file) then Right(List(file))
            else
              Left(
                s"`${file.pathAsString}` is not a CycloneDX BOM in JSON. Pass the JSON form of the BOM."
              )
        case (None, Some(dir)) =>
            val boms = dir.listRecursively
                .filter(f => f.isRegularFile && BomFiles.isBom(f.pathAsString))
                .toList
                .sortBy(_.pathAsString)
            val (readable, unreadable) = boms.partition(isJsonObject)
            unreadable.foreach(f =>
                System.err.println(s"Skipping `${f.pathAsString}`: it is not a JSON BOM.")
            )
            if readable.isEmpty then
              Left(
                s"No BOM (*bom*.json, *.cdx.json, *.vdr.json) found under `${dir.pathAsString}`."
              )
            else Right(readable)
        case (None, None) => Right(Nil)

  private def isJsonObject(file: File): Boolean =
      Try(io.circe.parser.parse(file.contentAsString).exists(_.isObject)).getOrElse(false)

  /** Stores the given BOMs in the atom in place of any the project directory held, so the tag
    * passes read exactly these. On a reused atom this reaches the commands that tag again (usages,
    * callsites); for the tags of reachables and data-flow see [[rebuildsForBoms]].
    */
  private def storeBoms(config: AtomConfig, atom: Cpg): Either[String, Unit] =
      givenBoms(config).map { boms =>
          if boms.nonEmpty then
            val diff = new BatchedUpdate.DiffGraphBuilder
            atom.configFile.filter(f => BomFiles.isBom(f.name)).foreach(diff.removeNode)
            boms.zipWithIndex.foreach { (bom, index) =>
                diff.addNode(
                  NewConfigFile().name(bomConfigName(bom, index)).content(bom.contentAsString)
                )
            }
            BatchedUpdate.applyDiff(atom.graph, diff)
      }

  /** The name a given BOM is stored under: its path, unless the tag passes would not take that name
    * for a BOM (another file name, or a path below `node_modules`).
    */
  private def bomConfigName(bom: File, index: Int): String =
      if BomFiles.isBom(bom.pathAsString) then bom.pathAsString
      else s"given-$index/${bom.name.replace("node_modules", "modules")}.cdx.json"

  /** One hash over BOM contents, compared as JSON, so a copy of the same BOM at another path, or
    * formatted differently, is the same BOM.
    */
  private def bomHash(contents: List[String]): String =
    val digest = java.security.MessageDigest.getInstance("SHA-256")
    contents
        .map(c => io.circe.parser.parse(c).fold(_ => c, _.noSpacesSortKeys))
        .sorted
        .foreach(c => digest.update(s"$c\u0000".getBytes(java.nio.charset.StandardCharsets.UTF_8)))
    digest.digest().map(b => f"$b%02x").mkString

  private def bomContents(atom: Cpg): List[String] =
      atom.configFile.filter(f => BomFiles.isBom(f.name)).content.l

  /** Records the BOMs a fresh atom was tagged with. The BOMs among its config files cannot say: a
    * later run that reuses the atom replaces them without tagging everything again.
    */
  private def storeBuildBoms(atom: Cpg): Either[String, Unit] =
    val diff = new BatchedUpdate.DiffGraphBuilder
    atom.configFile.name(Atom.BuildBomsFileName).foreach(diff.removeNode)
    diff.addNode(
      NewConfigFile().name(Atom.BuildBomsFileName).content(bomHash(bomContents(atom)))
    )
    BatchedUpdate.applyDiff(atom.graph, diff)
    Right(())

  /** Whether BOMs were given that are not the ones the atom was built with. An atom from a version
    * that did not record them is compared by the BOMs it holds.
    */
  private def holdsOtherBoms(config: AtomConfig, atom: Cpg): Boolean =
    val boms = givenBoms(config).getOrElse(Nil)
    boms.nonEmpty && {
        val built = atom.configFile.name(Atom.BuildBomsFileName).content.headOption
            .getOrElse(bomHash(bomContents(atom)))
        built != bomHash(boms.map(_.contentAsString))
    }

  /** Whether this run has its reused atom built again because of the BOMs given. Only reachables
    * and data-flow read the purl tags of the atom without tagging it again, and only `--reuse-atom`
    * asks for the atom file to be reused: export and algorithms reuse one unasked, and must not
    * overwrite it. A run that cannot be given what it asked for says so.
    */
  private def rebuildsForBoms(config: AtomConfig, atom: Cpg, outputAtomFile: String): Boolean =
    val slicesTags = config match
      case _: AtomReachablesConfig | _: AtomDataFlowConfig => true
      case _                                               => false
    if !slicesTags || !holdsOtherBoms(config, atom) then false
    else
      def canonical(path: String): Option[String] =
          Option.when(path.nonEmpty && File(path).exists)(File(path).canonicalPath)
      val root = atom.metaData.root.headOption.getOrElse("")
      val reason =
          if !config.reuseAtom then Some("the atom is only rebuilt with --reuse-atom")
          else if canonical(root) != canonical(config.inputPath.pathAsString) then
            Some(
              s"the atom can only be built again from its own source, `$root`, and the input " +
                  s"is `${config.inputPath.pathAsString}`"
            )
          else None
      reason match
        case Some(why) =>
            Console.err.println(
              s"Warning: the BOM given is not used to tag $outputAtomFile, which was built with " +
                  s"another, because $why. The purls are those of the BOM it was built with."
            )
            false
        case None =>
            println(
              s"The BOM given is not the one $outputAtomFile was built with, so the atom is " +
                  "built again."
            )
            true
    end if
  end rebuildsForBoms

  /** `--android-sdk` takes the `android.jar` file; a directory is accepted when it holds one,
    * either directly (a platform directory) or under `platforms/<name>` (an SDK root, whose newest
    * platform is used). Everything else is an error the run can read (atom#328).
    */
  private[atom] def resolveAndroidSdk(path: String): Either[String, String] =
    val f = File(path)
    if !f.exists then Left(s"Path does not exist at `$path`, exiting.")
    else if f.isRegularFile then Right(path)
    else
      val direct = f / "android.jar"
      val platform =
          if (f / "platforms").isDirectory then
            (f / "platforms").list.toList
                .filter(p => p.isDirectory && (p / "android.jar").isRegularFile)
                .sortBy(p => platformOrder(p.name))
                .lastOption
                .map(_ / "android.jar")
          else None
      val candidates = List(Option(direct).filter(_.isRegularFile), platform).flatten
      candidates match
        case jar :: _ => Right(jar.pathAsString)
        case Nil =>
            Left(
              s"`$path` holds no android.jar. Pass the android.jar file, a platform directory that contains one, or an SDK directory with platforms/<name>/android.jar."
            )
  end resolveAndroidSdk

  /** The number after `android-`, so that android-9 sorts below android-35. */
  private def platformOrder(name: String): Int =
      name.stripPrefix("android-").toIntOption.getOrElse(Int.MinValue)

  /** The application boundary of a bytecode input (atom#326), computed once and carried by the atom
    * as a config file, so the runs that reuse the atom read it instead of re-reading the input.
    * `--app-prefix` overrides it for the run without replacing the stored value. Only the runs that
    * write a callsites slice pay for the read; a later callsites run on an atom built without it
    * computes and stores the boundary then.
    */
  private def storeAppBoundary(config: AtomConfig, ag: Cpg): Either[String, Unit] =
    val writesCallsites = config match
      case _: AtomCallsitesConfig => true
      case u: AtomUsagesConfig    => u.alsoCallsites.isDefined
      case _                      => false
    if writesCallsites then
      ag.metaData.language.headOption match
        case Some(lang) if lang == Languages.JAVA =>
            slicing.callsites.JvmAppBoundary.boundaryOf(
              ag,
              slicing.callsites.JvmAppBoundary.inputOf(ag),
              config.appPrefixes
            )
            Right(())
        case _ => Right(())
    else Right(())

  /** Where a C or C++ project's own files live beyond the input root (its compilation database's
    * build directories, where generated headers are written) and the `--external-paths` pattern,
    * stored in the atom so a later `callsites` run on it sees what the build saw.
    */
  private def storeCProjectLayout(config: AtomConfig, ag: Cpg): Either[String, Unit] =
    val isC = ag.metaData.language.headOption.exists(l =>
        l == Languages.NEWC || l == Languages.C || l == "CPP" || l == "C++"
    )
    if isC then
      val root = config.inputPath.path.toAbsolutePath.normalize.toString
      slicing.callsites.CProjectLayout.store(
        ag,
        slicing.callsites.CProjectLayout(
          config.frontendArgs.get("compile-commands")
              .map(db => slicing.callsites.CProjectLayout.buildDirsOf(db, root))
              .getOrElse(Nil),
          config.frontendArgs.getOrElse("external-paths", "")
        )
      )
    Right(())

  /** Vendored code (decision 0001, P5): the `--external-paths` pattern, which the source frontends
    * applied while building, and the directories the BOMs give their components, marked external
    * here because the BOMs only reach the atom after the frontend ran. Both are stored in the atom
    * for a later `callsites` run. Bytecode inputs keep their own application boundary.
    */
  private def storeVendoredCode(config: AtomConfig, ag: Cpg): Either[String, Unit] =
    val bytecode = ag.metaData.language.headOption.contains(Languages.JAVA)
    if !bytecode then
      slicing.callsites.VendoredCode.storeAndMark(
        ag,
        config.frontendArgs.getOrElse("external-paths", "")
      )
    Right(())

  private def newAtomCreatedString(config: AtomConfig): String =
    val absolutePath = config.outputAtomFile.path.toAbsolutePath
    if config.removeAtom then
      config.outputAtomFile.delete(true)
      ""
    else
      s"Atom created successfully at $absolutePath\n"

  private def generateSlice(config: AtomConfig, ag: Cpg, reusing: Boolean): Either[String, String] =
      try
        migrateAtomConfigToSliceConfig(config) match
          case e: AtomExportConfig =>
              PerfReporter.stage("verification.graphExport", "verification")(
                runGraphExport(e, ag)
              )
          case a: AtomAlgorithmsConfig =>
              PerfReporter.stage("verification.graphAlgorithms", "verification")(
                runGraphAlgorithms(a, ag)
              )
          case x: AtomConfig if config.exportAtom =>
              PerfReporter.stage("verification.exportAtom", "verification")(
                exportAtom(config, ag, x)
              )
          case _: DataFlowConfig =>
              PerfReporter.stage("slicing.dataFlow", "slicing")(generateDataFlowSlice(config, ag))
          case u: UsagesConfig =>
              PerfReporter.stage("slicing.usages", "slicing")(generateUsagesSlice(config, ag, u))
          case _: CallsitesConfig =>
              PerfReporter.stage("slicing.callsites", "slicing")(
                generateCallsitesSlice(config, ag)
              )
          case _: ReachablesConfig =>
              PerfReporter.stage("slicing.reachables", "slicing")(
                generateReachablesSlice(config, ag)
              )
          case x: AtomParseDepsConfig =>
              PerfReporter.stage("slicing.parseDeps", "slicing")(
                generateParseDepsSlice(config, ag, x)
              )
          case msConfig: AtomMemorySafetyConfig =>
              PerfReporter.stage("slicing.memorySafety", "slicing")(
                MemorySafetyCommands.runMemorySafety(ag, msConfig, config.outputAtomFile, reusing)
              )
          case _ =>
              Right("No slice generation required")
        end match
      catch
        case err: Throwable =>
            Left(describeFailure(err))

  private def runGraphExport(config: AtomExportConfig, ag: Cpg): Either[String, String] =
      GraphCommands.runExport(ag, config)

  private def runGraphAlgorithms(config: AtomAlgorithmsConfig, ag: Cpg): Either[String, String] =
      GraphCommands.runAlgorithms(ag, config)

  private def exportAtom(
    config: AtomConfig,
    ag: Cpg,
    exportConfig: AtomConfig
  ): Either[String, String] =
    println(s"Exporting the atom to the directory ${exportConfig.exportDir}")
    exportConfig.exportFormat match
      case "graphml" =>
          exportToGraphML(ag, exportConfig.exportDir)
      case _ =>
          exportToDot(ag, exportConfig.exportDir)
    Right("Atom exported successfully")

  private def exportToGraphML(ag: Cpg, exportDir: String): Unit =
      ag.method.internal
          .gml(exportDir)

  private def exportToDot(ag: Cpg, exportDir: String): Unit =
    val methods = ag.method.internal
    methods.dot(exportDir)
    methods.exportAllRepr(exportDir)

  private def generateDataFlowSlice(config: AtomConfig, ag: Cpg): Either[String, String] =
    println("Slicing the atom for data-flow. This might take a while ...")
    val dataFlowSlice = calculateDataFlowSlice(ag, config).collect { case x: DataFlowSlice => x }
    val atomDataFlowSliceJson = dataFlowSlice.map { slice =>
        AtomDataFlowSlice(slice, DataFlowGraph.buildFromSlice(slice).paths).toJson
    }
    saveSlice(config.outputSliceFile, atomDataFlowSliceJson)
    Right("Data-flow slice generated successfully")

  private def calculateDataFlowSlice(cpg: Cpg, config: BaseConfig): Option[ProgramSlice] =
      config match
        case x: AtomDataFlowConfig =>
            val dataFlowConfig = migrateAtomConfigToSliceConfig(x).asInstanceOf[DataFlowConfig]
            new DataFlowSlicing().calculateDataFlowSlice(cpg, dataFlowConfig)
        case _ => None

  private def generateUsagesSlice(
    config: AtomConfig,
    ag: Cpg,
    usagesConfig: UsagesConfig
  ): Either[String, String] =
    println("Slicing the atom for usages. This might take a few minutes ...")
    runChennaiTags(config, ag)
    val slice = calculateUsagesSlice(ag, config)
    slice.foreach { s =>
      val outFile = config.outputSliceFile
      SliceFiles.writeAtomically(outFile)(s.toJsonFile)
      println(s"Slices have been successfully written to ${outFile.pathAsString}")
    }
    // One process, two slices (atom#336): the atom is built and tagged once, and the callsites
    // slice reads the graph the usages slice just did. The output is the separate command's,
    // byte for byte.
    config match
      case u: AtomUsagesConfig if u.alsoCallsites.isDefined =>
          PerfReporter.stage("slicing.callsites", "slicing") {
              val callsitesFile = u.alsoCallsites.get
              val callSites = CallSiteSlicing.calculateCallSitesSlice(
                ag,
                config.appPrefixes,
                config.frontendArgs.get("external-paths")
              )
              SliceFiles.writeAtomically(callsitesFile)(callSites.toJsonFile)
              println(
                s"Call sites have been successfully written to ${callsitesFile.pathAsString}"
              )
          }
      case _ =>
    handleEndpointExtraction(config, usagesConfig)
    Right("Usages slice generated successfully")
  end generateUsagesSlice

  private def calculateUsagesSlice(cpg: Cpg, config: BaseConfig): Option[ProgramSlice] =
      config match
        case x: AtomUsagesConfig =>
            val usagesConfig = migrateAtomConfigToSliceConfig(x).asInstanceOf[UsagesConfig]
            Option(UsageSlicing.calculateUsageSlice(cpg, usagesConfig))
        case _ => None

  private def generateCallsitesSlice(config: AtomConfig, ag: Cpg): Either[String, String] =
    println("Slicing the atom for call sites. This might take a few minutes ...")
    runChennaiTags(config, ag)
    val slice = CallSiteSlicing.calculateCallSitesSlice(
      ag,
      config.appPrefixes,
      config.frontendArgs.get("external-paths")
    )
    SliceFiles.writeAtomically(config.outputSliceFile)(slice.toJsonFile)
    println(s"Call sites have been successfully written to ${config.outputSliceFile.pathAsString}")
    Right("Call sites slice generated successfully")

  private def handleEndpointExtraction(config: AtomConfig, usagesConfig: UsagesConfig): Unit =
      if usagesConfig.extractEndpoints then
        val openapiFileName = sys.env.getOrElse(
          "ATOM_TOOLS_OPENAPI_FILENAME",
          s"${config.language}-openapi.json"
        )
        val openapiFormat = sys.env.getOrElse("ATOM_TOOLS_OPENAPI_FORMAT", "openapi3.1.0")
        // beside the outputs the run named, so nothing lands in the analysed project then
        val workDirFromEnv = sys.env.get("ATOM_TOOLS_WORK_DIR")
        val atomToolsWorkDir =
            workDirFromEnv.getOrElse(scalaSemanticsSliceDir(config).pathAsString)
        // The scalasem report is where handleScalaSemantics wrote it. Only a
        // run that names no output location falls back to a report kept in
        // the atom-tools work directory.
        val semanticsCandidate = File(scalaSemanticsSlicesFile(config))
        val semanticsPath =
            if semanticsCandidate.exists then Some(semanticsCandidate.pathAsString)
            else if hasOutputLocation(config) then None
            else
              File(atomToolsWorkDir)
                  .glob("*semantics.slices.json", includePath = true, maxDepth = 1)
                  .toSeq
                  .headOption
                  .map(_.pathAsString)
        val toolArgs = atomToolsConvertArgs(
          config.outputSliceFile.pathAsString,
          semanticsPath,
          config.language,
          openapiFormat,
          s"$atomToolsWorkDir${java.io.File.separator}$openapiFileName"
        )
        println(("atom-tools" +: toolArgs).mkString(" "))
        HelperCommand.run(
          "atom-tools",
          toolArgs,
          atomToolsWorkDir,
          excluded = config.inputPath.path +: workDirFromEnv.map(File(_).path).toSeq
        ) match
          case Success(_) =>
              println(s"$openapiFileName created successfully.")
          case Failure(exception) =>
              println(
                s"Failed to run atom-tools. Use the atom container image or perform 'pip install atom-tools' and re-run this command. Exception: ${exception.getMessage}"
              )

  /** The arguments of `atom-tools convert`, one element per argument. */
  private[atom] def atomToolsConvertArgs(
    slicesFile: String,
    semanticsFile: Option[String],
    language: String,
    openapiFormat: String,
    outputFile: String
  ): Seq[String] =
      Seq("convert", "-i", slicesFile) ++
          semanticsFile.toSeq.flatMap(path => Seq("-e", path)) ++
          Seq("-t", language, "-f", openapiFormat, "-o", outputFile)

  private def generateReachablesSlice(config: AtomConfig, ag: Cpg): Either[String, String] =
    println("Slicing the atom for reachables. This might take a few minutes ...")
    try
      migrateAtomConfigToSliceConfig(config) match
        case reachablesConfig: ReachablesConfig =>
            val baseOutputPath =
                if config.outputSliceFile.name.endsWith(".json") then
                  config.outputSliceFile.pathAsString.stripSuffix(".json")
                else
                  config.outputSliceFile.pathAsString

            val chunkSize = 1000
            ReachableSlicing.calculateReachableSliceAndPersist(
              ag,
              reachablesConfig,
              baseOutputPath,
              chunkSize
            )
            if reachablesConfig.includeCryptoFlows then writeCryptoRecords(ag, baseOutputPath)
            Right("Reachables slices generated and persisted successfully to multiple files.")
        case _ =>
            Left("Invalid configuration for reachables slicing.")
    catch
      case ex: Exception =>
          Left(s"Failed to generate or persist reachables slices: ${ex.getMessage}")
    end try
  end generateReachablesSlice

  /** The structured crypto records, beside the reachables slices: `<slices stem>.crypto.json`. The
    * file is written whenever the crypto flows are asked for, so an empty list says there is no
    * setting rather than that the run did not look.
    */
  private def writeCryptoRecords(ag: Cpg, baseOutputPath: String): Unit =
      PerfReporter.stage("slicing.crypto-records", "slicing") {
          val target = File(s"$baseOutputPath.crypto.json")
          SliceFiles.writeAtomically(target)(
            _.write(CryptoRecords.toJson(CryptoRecords.collect(ag)))
          )
          println(s"Crypto records have been written to ${target.pathAsString}")
      }

  private def generateParseDepsSlice(
    config: AtomConfig,
    ag: Cpg,
    parseDepsConfig: AtomParseDepsConfig
  ): Either[String, String] =
      parseDependencies(ag).map(_.toJson) match
        case Left(err) =>
            Left(err)
        case Right(slice) =>
            saveSlice(parseDepsConfig.outputSliceFile, Option(slice))
            Right("Parse dependencies slice generated successfully")

  private def saveSlice(outFile: File, programSlice: Option[String]): Unit =
      programSlice.foreach { slice =>
        val target = File(outFile.pathAsString)
        SliceFiles.writeAtomically(target)(_.write(slice))
        val finalOutputPath = target.pathAsString
        println(s"Slices have been successfully written to $finalOutputPath")
      }

  private def migrateAtomConfigToSliceConfig(x: BaseConfig): BaseConfig =
      (x match
        case config: AtomDataFlowConfig =>
            DataFlowConfig(
              config.sinkPatternFilter,
              config.excludeOperatorCalls,
              config.mustEndAtExternalMethod,
              config.sliceDepth
            )
        case config: AtomUsagesConfig =>
            UsagesConfig(
              config.minNumCalls,
              config.excludeOperatorCalls,
              !config.includeMethodSource,
              config.extractEndpoints
            )
        case _: AtomCallsitesConfig =>
            CallsitesConfig()
        case config: AtomReachablesConfig =>
            val profile = ReachabilityProfile.byName(config.profile).getOrElse {
                if config.profile.trim.nonEmpty &&
                  !config.profile.equalsIgnoreCase(ReachabilityProfile.Generic.name)
                then
                  System.err.println(
                    s"Unknown reachables profile '${config.profile}'. Using 'generic'. Available: ${ReachabilityProfile.names.mkString(", ")}"
                  )
                ReachabilityProfile.Generic
            }
            // A profile may restrict sources (e.g. to web-facing inputs), but an explicit
            // --source-tag always wins.
            val effectiveSourceTag =
                profile.sourceTagsOverride match
                  case Some(tags) if config.sourceTag == DEFAULT_SOURCE_TAGS => tags
                  case _                                                     => config.sourceTag
            ReachablesConfig(
              effectiveSourceTag,
              config.sinkTag,
              config.sliceDepth,
              config.includeCryptoFlows,
              // Summaries are part of the Flux bundle (no separate flag): on when Flux is on.
              useSummaries = config.useFluxEngine,
              profile = profile,
              cacheDir = config.frontendArgs.getOrElse("ast-cache-dir", "")
            )
        case _ => x
      ).withInputPath(x.inputPath)
          .withOutputSliceFile(x.outputSliceFile)
          .withFileFilter(x.fileFilter)
          .withMethodNameFilter(x.methodNameFilter)
          .withMethodParamTypeFilter(x.methodParamTypeFilter)
          .withMethodAnnotationFilter(x.methodAnnotationFilter)

  private def loadFromOdb(filename: String): Try[Cpg] =
    val odbConfig = overflowdb.Config.withDefaults().withStorageLocation(filename)
        .withHeapPercentageThreshold(90)
    val config = CpgLoaderConfig().withOverflowConfig(odbConfig).doNotCreateIndexesOnLoad
    try
      Success(io.shiftleft.codepropertygraph.cpgloading.CpgLoader.loadFromOverflowDb(config))
    catch
      case err: Throwable =>
          Failure(err)

  private def generateAtom(config: AtomConfig, language: String): Either[String, String] =
      generateForLanguage(language.toUpperCase(Locale.ROOT), config)

  /** Creates the directory `--cache-dir` names. The caches switch themselves off, without a word,
    * when the parent of their directory does not exist, so a nested path that is new has to be made
    * here. Nothing is made when every cache is off.
    */
  private def createCacheDir(config: AtomConfig): Unit =
    import io.appthreat.x2cpg.passes.frontend.CacheControl
    val cachesOn =
        Seq(CacheControl.Ast, CacheControl.Astgen, CacheControl.Summary)
            .exists(CacheControl.isEnabled)
    config.frontendArgs.get("ast-cache-dir").filter(dir => dir.nonEmpty && cachesOn).foreach {
        dir =>
            Try(java.nio.file.Files.createDirectories(java.nio.file.Paths.get(dir))).failed
                .foreach(e =>
                    System.err.println(
                      s"The cache directory $dir could not be created, so nothing is cached: $e"
                    )
                )
    }

  private def generateForLanguage(language: String, config: AtomConfig): Either[String, String] =
    Option(config.outputAtomFile.parent).foreach(_.createDirectoryIfNotExists(createParents = true))
    Option(config.outputSliceFile.parent).foreach(_.createDirectoryIfNotExists(createParents =
        true
    ))
    val outputAtomFile = config.outputAtomFile.pathAsString
    val onlyAstCache =
        FrontendArgsApplier.bool(config.frontendArgs, "only-ast-cache", default = false)
    // Mini-graph fragment AST caching has its own opt-in (`--cache-fragments`), decoupled from
    // the `--flux` data-flow engine so each improvement can be evaluated independently.
    if config.cacheFragments then
      io.appthreat.x2cpg.passes.frontend.CacheControl.enableFragments()
    // `--no-ast-cache` reaches the C/C++ and Python frontends through their configs, but the
    // JavaScript frontend consults only the global switchboard - its per-file AST fragments and the
    // astgen output were still written to `<input>/.chen`. Turn both kinds off there too.
    if !FrontendArgsApplier.bool(config.frontendArgs, "enable-ast-cache", default = true) then
      io.appthreat.x2cpg.passes.frontend.CacheControl.disable(
        io.appthreat.x2cpg.passes.frontend.CacheControl.Ast
      )
      io.appthreat.x2cpg.passes.frontend.CacheControl.disable(
        io.appthreat.x2cpg.passes.frontend.CacheControl.Astgen
      )
    // Enable the method-flow-summary cache so summaries persist next to the atom and are reused on
    // an unchanged re-run. Summaries are part of the Flux bundle, so this follows `useFluxEngine`.
    // `enable` wins over the property `--cache no-summary` sets, so that choice is read first.
    if config.useFluxEngine && !java.lang.Boolean.getBoolean("chen.cache.disabled.summary") then
      io.appthreat.x2cpg.passes.frontend.CacheControl.enable(
        io.appthreat.x2cpg.passes.frontend.CacheControl.Summary
      )
    createCacheDir(config)

    // Reuse-or-build: load the existing atom when one is present and the command allows it,
    // otherwise build a fresh atom from the input. New graph-level commands (export, algorithms)
    // share this path so they never require a manual pre-build step.
    val reusing = shouldReuseExistingAtom(config, outputAtomFile)
    getOrCreateAtom(language, config, outputAtomFile, reusing) match
      case Success((ag, _)) if reusing && rebuildsForBoms(config, ag, outputAtomFile) =>
          // tags cannot be taken back, so tagging the loaded graph again would keep the old purls
          Try(ag.close())
          createNewAtom(language, config, outputAtomFile) match
            case Failure(exception) => Left(describeFailure(exception))
            case Success(rebuilt) =>
                generateFromAtom(config, rebuilt, reusing = false, onlyAstCache, outputAtomFile)
      case Failure(exception) =>
          // The message first: a frontend failure a script can grep for - the
          // no-source diagnostic lives in the message, and a bare stack trace hides it.
          Left(describeFailure(exception))
      case Success((ag, Some(scratch))) =>
          // a reused memory-safety atom loaded through a scratch copy: the copy absorbs what the
          // session writes on close, and is removed once the run is over, whatever its outcome
          try generateFromAtom(config, ag, reusing, onlyAstCache, outputAtomFile)
          finally
            if !ag.graph.isClosed then Try(ag.close())
            Try(scratch.delete(swallowIOExceptions = true))
      case Success((ag, None)) =>
          generateFromAtom(config, ag, reusing, onlyAstCache, outputAtomFile)
    end match
  end generateForLanguage

  private def generateFromAtom(
    config: AtomConfig,
    ag: Cpg,
    reusing: Boolean,
    onlyAstCache: Boolean,
    outputAtomFile: String
  ): Either[String, String] =
      if onlyAstCache then
        closeCpg(ag)
        Try(File(outputAtomFile).delete(true))
        Right("AST cache generated successfully. Skipped CPG enhancement and slicing.")
      else
        for
          _ <- storeBoms(config, ag)
          _ <- if reusing then Right(()) else storeBuildBoms(ag)
          _ <- storeAppBoundary(config, ag)
          _ <- storeCProjectLayout(config, ag)
          _ <- storeVendoredCode(config, ag)
          _ <- enhanceCpg(config, ag, reusing)
          _ <- generateSlice(config, ag, reusing)
          _ <- PerfReporter.stage("verification.persist", "verification")(closeCpg(ag))
        yield "Atom generation successful"

  /** The atom this run works on, and the scratch copy it was loaded through when there is one. */
  private def getOrCreateAtom(
    language: String,
    config: AtomConfig,
    outputAtomFile: String,
    reusing: Boolean
  ): Try[(Cpg, Option[File])] =
      if reusing then
        config match
          // A reused memory-safety atom is loaded through a copy of the file: this run may run
          // the data-flow layer and the overlay over the loaded graph, and OverflowDb persists a
          // session's changes into the file it was loaded from on close (even an unchanged
          // graph's, so the file could not even be opened to look first). The copy takes those
          // writes, so the atom the user passed stays byte for byte as it was, and a later reuse
          // of the same file simply runs the overlay again. The findings still name the atom the
          // user passed.
          case _: AtomMemorySafetyConfig =>
              loadExistingAtomCopy(outputAtomFile).map((copy, scratch) => copy -> Some(scratch))
          case _ => loadExistingAtom(outputAtomFile).map(_ -> None)
      else createNewAtom(language, config, outputAtomFile).map(_ -> None)

  private def shouldReuseExistingAtom(config: AtomConfig, outputAtomFile: String): Boolean =
      (config.isInstanceOf[AtomUsagesConfig] ||
          config.isInstanceOf[AtomCallsitesConfig] ||
          config.isInstanceOf[AtomExportConfig] ||
          config.isInstanceOf[AtomAlgorithmsConfig] ||
          config.exportAtom || config.reuseAtom) &&
          File(outputAtomFile).exists

  /** The atom file copied to a fresh hidden name beside the original, on the same file system, and
    * loaded from there, so this session's writes never reach the atom on disk. The caller removes
    * the copy when the run ends; a load failure removes it at once and leaves the original
    * untouched.
    */
  private def loadExistingAtomCopy(outputAtomFile: String): Try[(Cpg, File)] =
    val original = File(outputAtomFile)
    Try {
        val copy = File(
          java.nio.file.Files.createTempFile(original.parent.path, s".${original.name}.", ".tmp")
        )
        try original.copyTo(copy, overwrite = true)
        catch
          case e: Throwable =>
              copy.delete(swallowIOExceptions = true)
              throw e
        copy
    }.flatMap { copy =>
        loadFromOdb(copy.pathAsString).map(_ -> copy).recoverWith { case e =>
            copy.delete(swallowIOExceptions = true)
            Failure(e)
        }
    }

  private def loadExistingAtom(outputAtomFile: String): Try[Cpg] =
      try
        loadFromOdb(outputAtomFile)
      catch
        case _: Throwable =>
            println("Removing the existing atom file since it is corrupted.")
            File(outputAtomFile).delete(true)
            Failure(new RuntimeException("Corrupted atom file removed"))

  private def createNewAtom(
    language: String,
    config: AtomConfig,
    outputAtomFile: String
  ): Try[Cpg] =
    val result = language match
      case "H" | "HPP" | "I" =>
          createC2Atom(config, outputAtomFile)
      case Languages.C | Languages.NEWC | "CPP" | "C++" =>
          createC2Cpg(config, outputAtomFile)
      case "JAR" | "JIMPLE" | "ANDROID" | "APK" | "DEX" =>
          createJimple2Cpg(config, outputAtomFile)
      case Languages.JAVA | Languages.JAVASRC =>
          createJavaSrc2Cpg(config, outputAtomFile)
      case "SCALA" | "TASTY" | "SBT" =>
          createScalaCpg(config, outputAtomFile)
      case Languages.JSSRC | Languages.JAVASCRIPT | "JS" | "TS" | "TYPESCRIPT" | "FLOW" =>
          createJsSrc2Cpg(config, outputAtomFile)
      case Languages.PYTHONSRC | Languages.PYTHON | "PY" =>
          createPythonCpg(config, outputAtomFile)
      case Languages.PHP =>
          createPhpCpg(config, outputAtomFile)
      case Languages.RUBYSRC | "RUBY" | "RB" | "JRUBY" =>
          createRubyCpg(config, outputAtomFile)
      case _ =>
          Failure(new RuntimeException(s"No language frontend supported for language '$language'"))

    // Clean up output file if creation failed
    result.recoverWith { case _ =>
        File(outputAtomFile).delete(true)
        result
    }
  end createNewAtom

  private def createC2Atom(config: AtomConfig, outputAtomFile: String): Try[Cpg] =
    val cIgnoreDirEnvVars = Seq("CHEN_C_IGNORE_DIRS")
    warnWhenIgnoredUnitsAreEverything(
      config,
      ignoredFilesRegex(COMMON_IGNORE_REGEX, cIgnoreDirEnvVars*)
    )
    val baseConfig = CConfig(
      includeComments = false,
      logProblems = false,
      includePathsAutoDiscovery = false
    )
        .withLogPreprocessor(false)
        .withInputPath(config.inputPath.pathAsString)
        .withOutputPath(outputAtomFile)
        .withFunctionBodies(false)
        .withIgnoredFilesRegex(ignoredFilesRegex(COMMON_IGNORE_REGEX, cIgnoreDirEnvVars*))
        .withParseInactiveCode(false)
        .withImageLocations(false)
        .withIncludeTrivialExpressions(false)
        .withIncludePaths(C2ATOM_INCLUDE_PATH)
    val finalConfig = FrontendArgsApplier.applyC(baseConfig, config.frontendArgs)
    warnWhenIgnoredFilesAreRemoved(finalConfig, config)
    new C2Atom().createCpg(C2Cpg.withCensusDefines(finalConfig))
  end createC2Atom

  private def createC2Cpg(config: AtomConfig, outputAtomFile: String): Try[Cpg] =
      config.frontendArgs.get("c-frontend").map(_.trim.toLowerCase) match
        case Some(frontend @ ("edg" | "edg-fallback")) =>
            config.frontendArgs.get("edga-path").filter(_.nonEmpty).foreach(p =>
                sys.props("edga.path") = p
            )
            new Edg2Atom(fallbackToCdt = frontend == "edg-fallback")
                .createCpgWithOverlays(c2CpgConfig(config, outputAtomFile))
        case None | Some("cdt") | Some("") =>
            new C2Cpg().createCpgWithOverlays(c2CpgConfig(config, outputAtomFile))
        case Some(other) =>
            scala.util.Failure(
              new IllegalArgumentException(
                s"unknown --c-frontend `$other`; expected cdt, edg or edg-fallback"
              )
            )

  private def c2CpgConfig(config: AtomConfig, outputAtomFile: String): CConfig =
    val cIgnoreDirEnvVars =
        if config.language.equalsIgnoreCase("CPP") || config.language.equalsIgnoreCase("C++") then
          Seq("CHEN_C_IGNORE_DIRS", "CHEN_CPP_IGNORE_DIRS")
        else Seq("CHEN_C_IGNORE_DIRS")
    warnWhenIgnoredUnitsAreEverything(
      config,
      ignoredFilesRegex(COMMON_IGNORE_REGEX, cIgnoreDirEnvVars*)
    )
    val baseConfig = CConfig(
      includeComments = false,
      logProblems = false,
      includePathsAutoDiscovery = true
    )
        .withLogPreprocessor(false)
        .withInputPath(config.inputPath.pathAsString)
        .withOutputPath(outputAtomFile)
        .withFunctionBodies(true)
        .withIgnoredFilesRegex(ignoredFilesRegex(COMMON_IGNORE_REGEX, cIgnoreDirEnvVars*))
        .withParseInactiveCode(false)
        .withImageLocations(false)
        .withIncludeTrivialExpressions(false)
        .withIncludePaths(C2ATOM_INCLUDE_PATH)
    val finalConfig = FrontendArgsApplier.applyC(baseConfig, config.frontendArgs)
    warnWhenIgnoredFilesAreRemoved(finalConfig, config)
    finalConfig
  end c2CpgConfig

  /** `--suggest-defines` without `--auto-defines`: the macro census alone, no atom. */
  /** Every language the C frontends serve, so every one runs the census the same way. */
  private val CensusLanguages = Set("C", "NEWC", "CPP", "C++", "H", "HPP", "I")

  private def hasCensusFlags(config: AtomConfig): Boolean =
      config.frontendArgs.contains("auto-defines") || config.frontendArgs.contains("macro-census")

  /** `--suggest-defines` without `--auto-defines`: the census alone, no atom. Read from the
    * resolved frontend config, so the flags mean exactly what the frontend will see.
    */
  private def isCensusOnly(config: AtomConfig): Boolean =
      hasCensusFlags(config) && CensusLanguages.contains(config.language.toUpperCase) && {
          val c = c2CpgConfig(config, config.outputAtomFile.pathAsString)
          c.macroCensusReport.nonEmpty && !c.autoDefines
      }

  private def createJimple2Cpg(config: AtomConfig, outputAtomFile: String): Try[Cpg] =
    val baseConfig = JimpleConfig(android = androidJarPath, fullResolver = true)
        .withRecurse(true)
        .withDepth(10)
        .withInputPath(config.inputPath.pathAsString)
        .withOutputPath(outputAtomFile)
        .withFullResolver(true)
    val withIgnore = ignoredFilesRegexFromEnv("CHEN_JIMPLE_IGNORE_DIRS") match
      case Some(regex) => baseConfig.withIgnoredFilesRegex(regex)
      case None        => baseConfig
    val finalConfig = FrontendArgsApplier.applyJimple(withIgnore, config.frontendArgs)
    reportJdkClasses(finalConfig)
    new Jimple2Cpg().createCpgWithOverlays(finalConfig)

  /** The JVM bytecode frontends read the JDK classes through jrt:/ on the JVM and from an installed
    * JDK in the native image (#271). Say so on stderr when no JDK was found: the atom is still
    * built, but the JDK types in it are phantom, and atom's log level hides the frontend's own
    * warning.
    */
  private def reportJdkClasses(config: JimpleConfig): Unit =
      JdkClassSource.resolve(config.jdkPath) match
        case missing: JdkClasses.Missing =>
            System.err.println(
              s"atom: no JDK found to resolve the JDK types (${missing.describe}). The atom is " +
                  "built with phantom JDK types. Set JAVA_HOME or pass --jdk-path <JDK home>."
            )
        case _ =>

  private def createJavaSrc2Cpg(config: AtomConfig, outputAtomFile: String): Try[Cpg] =
    val baseConfig = JavaConfig(
      fetchDependencies = true,
      inferenceJarPaths = JAR_INFERENCE_PATHS,
      enableTypeRecovery = true,
      delombokMode = Some(DEFAULT_DELOMBOK_MODE)
    )
        .withInputPath(config.inputPath.pathAsString)
        .withIgnoredFilesRegex(ignoredFilesRegex(JAVA_IGNORE_REGEX, "CHEN_JAVA_IGNORE_DIRS"))
        .withOutputPath(outputAtomFile)
    val finalConfig = javaBuildToolsConfig(
      FrontendArgsApplier.applyJava(baseConfig, config.frontendArgs),
      config.buildTools
    )
    new JavaSrc2Cpg().createCpgWithOverlays(finalConfig)

  /** The Java source frontend runs `mvn dependency:build-classpath` (or Gradle) in the project when
    * it fetches dependencies, and delombok forks `java` with the class path that fetch produced.
    * Without build tools both are off, whatever the frontend arguments asked for.
    */
  private[atom] def javaBuildToolsConfig(config: JavaConfig, buildTools: Boolean): JavaConfig =
      if buildTools then config
      else config.withFetchDependencies(false).withDelombokMode("no-delombok")

  private def createScalaCpg(config: AtomConfig, outputAtomFile: String): Try[Cpg] =
    if config.buildTools then handleScalaSemantics(config)
    else println("scalasem not run: --no-build-tools keeps atom from starting sbt.")
    val baseConfig = JimpleConfig(scalaSdk = Option(System.getProperty("java.class.path")))
        .withInputPath(config.inputPath.pathAsString)
        .withOutputPath(outputAtomFile)
        .withFullResolver(true)
        .withIgnoredFilesRegex(ignoredFilesRegex("$^", "CHEN_SCALA_IGNORE_DIRS"))
        .withOnlyClasses(true)
        .withDepth(1)
        .withRecurse(true)
    val finalConfig = FrontendArgsApplier.applyJimple(baseConfig, config.frontendArgs)
    reportJdkClasses(finalConfig)
    new Jimple2Cpg().createCpgWithOverlays(finalConfig)

  private def handleScalaSemantics(config: AtomConfig): Unit =
    val workDir            = scalaSemanticsWorkDir(config)
    val semanticSlicesFile = scalaSemanticsSlicesFile(config)

    if isScalaSemanticsSliceReusable(semanticSlicesFile, workDir) then
      println(s"Semantic slices file '$semanticSlicesFile' reused.")
    else if !java.nio.file.Files.isWritable(File(workDir).path) then
      println(
        s"scalasem not run: sbt cannot build in $workDir, which cannot be written. Set " +
            "ATOM_SCALASEM_WORK_DIR to a writable copy of the project to have the report."
      )
    else
      HelperCommand.run(
        "scalasem",
        Seq(workDir, semanticSlicesFile),
        workDir,
        excluded = Seq(config.inputPath.path, File(workDir).path)
      ) match
        case Success(_) =>
            if File(semanticSlicesFile).exists then
              println(s"Semantic slices file '$semanticSlicesFile' created successfully.")
            else
              println(s"scalasem $workDir $semanticSlicesFile")
              println("scalasem command did not produce the semantic slices file.")
        case Failure(exception) =>
            println(
              s"Failed to run scalasem. Use the atom container image and re-run this command. Exception: ${exception.getMessage}"
            )
    end if
  end handleScalaSemantics

  private def scalaSemanticsWorkDir(config: BaseConfig): String =
      sys.env.getOrElse("ATOM_SCALASEM_WORK_DIR", config.inputPath.pathAsString)

  /** Where the scalasem report is written. ATOM_SCALASEM_SLICES_FILE wins; a relative value is
    * resolved against the scalasem work directory, where scalasem itself resolves it. Without it
    * the report sits beside the -s slice file, or else beside the -o atom file, and only when the
    * run names neither inside the scanned project, where a build would treat it as a source.
    */
  private[atom] def scalaSemanticsSlicesFile(
    config: BaseConfig,
    envValue: Option[String] = sys.env.get("ATOM_SCALASEM_SLICES_FILE")
  ): String =
      envValue.map(_.trim).filter(_.nonEmpty) match
        case Some(file) =>
            val requested = File(file)
            if java.nio.file.Paths.get(file).isAbsolute then requested.pathAsString
            else (File(scalaSemanticsWorkDir(config)) / file).pathAsString
        case None => (scalaSemanticsSliceDir(config) / "semantics.slices.json").pathAsString

  private def hasOutputLocation(config: BaseConfig): Boolean =
      config match
        case atomConfig: AtomConfig =>
            atomConfig.outputSliceFileGiven || atomConfig.outputAtomFileGiven
        case _ => false

  private def scalaSemanticsSliceDir(config: BaseConfig): File =
      config match
        case atomConfig: AtomConfig =>
            val sliceDir =
                if atomConfig.outputSliceFileGiven then
                  Some(atomConfig.outputSliceFile.parentOption.getOrElse(File(".")))
                else None
            val atomDir =
                if atomConfig.outputAtomFileGiven then
                  Some(atomConfig.outputAtomFile.parentOption.getOrElse(File(".")))
                else None
            sliceDir.orElse(atomDir).getOrElse(atomConfig.inputPath)
        case _ => config.inputPath

  /** With ATOM_SCALASEM_REUSE=true an existing report is reused instead of rerunning scalasem, but
    * only a version 2 report of this same project.
    */
  private[atom] def isScalaSemanticsSliceReusable(
    semanticSlicesFile: String,
    workDir: String,
    enabled: Boolean = sys.env.get("ATOM_SCALASEM_REUSE").contains("true")
  ): Boolean =
    val slice = File(semanticSlicesFile)
    enabled && slice.isRegularFile && Try {
        val meta =
            io.circe.parser.parse(slice.contentAsString).toOption.map(_.hcursor.downField("_meta"))
        val schema = meta.flatMap(_.get[String]("schemaVersion").toOption)
        val path   = meta.flatMap(_.get[String]("projectPath").toOption)
        schema.contains("scalasem/2") && path.exists(p =>
            File(p).path.toAbsolutePath.normalize == File(workDir).path.toAbsolutePath.normalize
        )
    }.getOrElse(false)

  private def createJsSrc2Cpg(config: AtomConfig, outputAtomFile: String): Try[Cpg] =
    val initialConfig = JSConfig()
        .withInputPath(config.inputPath.pathAsString)
        .withOutputPath(outputAtomFile)
        .withFlow(config.language.equalsIgnoreCase("FLOW"))
    val withAstGen = sys.env.get("CHEN_ASTGEN_OUT") match
      case Some(dir) => initialConfig.withAstGenOutDir(dir)
      case None      => initialConfig
    val jsIgnoreDirEnvVars =
        if config.language.equalsIgnoreCase("TS") || config.language.equalsIgnoreCase(
            "TYPESCRIPT"
          ) ||
          config.language.equalsIgnoreCase("FLOW")
        then
          Seq("CHEN_JAVASCRIPT_IGNORE_DIRS", "CHEN_JS_IGNORE_DIRS", "CHEN_TYPESCRIPT_IGNORE_DIRS")
        else Seq("CHEN_JAVASCRIPT_IGNORE_DIRS", "CHEN_JS_IGNORE_DIRS")
    val withIgnore = ignoredFilesRegexFromEnv(jsIgnoreDirEnvVars*) match
      case Some(regex) => withAstGen.withIgnoredFilesRegex(regex)
      case None        => withAstGen
    // The two type-recovery setters go LAST, after every copy-based builder above. They write
    // inherited `TypeRecoveryParserConfig` vars, and a case-class `copy` re-initialises those to
    // their declared defaults - so setting them at the head of the chain, as this did, discarded
    // them, and JS graphs shipped placeholder types despite asking for none.
    val withTypeRecovery = withIgnore
        .withDisableDummyTypes(true)
        .withTypePropagationIterations(TYPE_PROPAGATION_ITERATIONS)
    val finalConfig = FrontendArgsApplier.applyJs(withTypeRecovery, config.frontendArgs)
    new JsSrc2Cpg()
        .createCpgWithOverlays(finalConfig)
        .map { ag =>
          new JavaScriptInheritanceNamePass(ag).createAndApply()
          new ConstClosurePass(ag).createAndApply()
          new ImportResolverPass(ag).createAndApply()
          // Derived from the frontend config for the same reason as the Python path: the
          // default-argument form re-enabled dummy types on every JS graph, silently overriding
          // the `withDisableDummyTypes(true)` above. (`createCpgWithOverlays` has already run
          // this pass once from the config; this second run is pre-existing and left alone.)
          new JavaScriptTypeRecoveryPass(ag, XTypeRecovery.configFor(finalConfig))
              .createAndApply()
          new TypeHintPass(ag).createAndApply()
          ag
        }
  end createJsSrc2Cpg

  private def createPythonCpg(config: AtomConfig, outputAtomFile: String): Try[Cpg] =
    // The type-recovery setters go last - see `createJsSrc2Cpg` for why the order matters.
    val baseConfig = PyConfig()
        .withInputPath(config.inputPath.pathAsString)
        .withOutputPath(outputAtomFile)
        .withDefaultIgnoredFilesRegex(List("\\..*".r))
        .withIgnoredFilesRegex(pythonIgnoredFilesRegex)
        .withDisableDummyTypes(true)
        .withTypePropagationIterations(PYTHON_TYPE_PROPAGATION_ITERATIONS)
    val finalConfig = FrontendArgsApplier.applyPython(baseConfig, config.frontendArgs)
    // Per-pass timing. Passes are applied sequentially here, so each wall-clock
    // span is attributable without double-counting; the frontend's own stages are timed inside
    // createCpgWithOverlays via the same PerfReporter.
    def pythonPass(stageName: String)(applyPass: => Unit): Unit =
        PerfReporter.stage(s"python.$stageName", "analysis")(applyPass)
    new Py2CpgOnFileSystem()
        .createCpgWithOverlays(finalConfig)
        .map { ag =>
          pythonPass("PythonImportsPass")(new PythonImportsPass(ag).createAndApply())
          pythonPass("PyImportResolverPass")(new PyImportResolverPass(ag).createAndApply())
          pythonPass("DynamicTypeHintFullNamePass")(
            new DynamicTypeHintFullNamePass(ag).createAndApply()
          )
          pythonPass("PythonInheritanceNamePass")(
            new PythonInheritanceNamePass(ag).createAndApply()
          )
          pythonPass("PythonAnnotationTypePass")(new PythonAnnotationTypePass(ag).createAndApply())
          // Derive the recovery config from the frontend config rather than restating it:
          // a literal `XTypeRecoveryConfig(...)` here silently discarded both knobs the
          // config above sets, so `--no-dummy-types` and `--type-prop-iterations` were dead
          // for Python and the pass ran the default 2 iterations, not the requested count.
          pythonPass("PythonTypeRecoveryPass")(
            new PythonTypeRecoveryPass(ag, XTypeRecovery.configFor(finalConfig)).createAndApply()
          )
          pythonPass("PythonTypeHintCallLinker")(new PythonTypeHintCallLinker(ag).createAndApply())
          pythonPass("PythonCallSiteReturnTypePass")(
            new PythonCallSiteReturnTypePass(ag).createAndApply()
          )
          pythonPass("PythonPseudoTypeSanityPass")(
            new PythonPseudoTypeSanityPass(
              ag,
              removeDummyTypes = finalConfig.disableDummyTypes
            ).createAndApply()
          )
          pythonPass("AstLinkerPass")(new AstLinkerPass(ag).createAndApply())
          ag
        }
  end createPythonCpg

  private def createPhpCpg(config: AtomConfig, outputAtomFile: String): Try[Cpg] =
    val baseConfig = PhpConfig()
        .withDisableDummyTypes(true)
        .withInputPath(config.inputPath.pathAsString)
        .withOutputPath(outputAtomFile)
        .withDefaultIgnoredFilesRegex(List("\\..*".r))
        .withIgnoredFilesRegex(ignoredFilesRegex(PHP_IGNORE_REGEX, "CHEN_PHP_IGNORE_DIRS"))
    val finalConfig = FrontendArgsApplier.applyPhp(baseConfig, config.frontendArgs)
    new Php2Atom().createCpgWithOverlays(finalConfig).map { ag =>
      new PhpSetKnownTypesPass(ag).createAndApply()
      ag
    }

  private def createRubyCpg(config: AtomConfig, outputAtomFile: String): Try[Cpg] =
    val baseConfig = RubyConfig()
        .withInputPath(config.inputPath.pathAsString)
        .withOutputPath(outputAtomFile)
        .withIgnoredFilesRegex(ignoredFilesRegex(RUBY_IGNORE_REGEX, "CHEN_RUBY_IGNORE_DIRS"))
    val finalConfig = FrontendArgsApplier.applyRuby(baseConfig, config.frontendArgs)
    RubyGeneratorScript.select(config.inputPath.path)
    new Ruby2Atom().createCpgWithOverlays(finalConfig).map { ag =>
        ag
    }

  /** Run the framework/route tagger, feeding it the optional validators/sanitisers config so calls
    * to declared sanitisers are tagged for later flow filtering.
    */
  private def runChennaiTags(config: AtomConfig, atom: Cpg): Unit =
    val externalConfig =
        config.validationConfigFile.filter(_.exists).map(_.contentAsString)
    // Tag once per tagger input state (atom#337): the tags are a function of what the taggers
    // read, so a reused atom whose inputs match the recorded state already carries identical
    // tags and the pass is skipped; any changed input re-tags. The inputs are every file the
    // pass reads: the BOMs and chennai.json it finds among the atom's config files, the
    // validation config given on the command line, and the chen and atom versions the pass's
    // code came from.
    val state   = taggerInputState(atom, externalConfig)
    val marker  = atom.configFile.name(Atom.TagStateFileName).content.headOption
    val matches = marker.flatMap(m => tagStateHashOf(m)).contains(state)
    if matches then
      println(
        "Tagging skipped: the tagger inputs match the state recorded with the atom's tags."
      )
    else
      new ChennaiTagsPass(atom, externalConfig).createAndApply()
      storeTagState(atom, state)

  /** Everything the tagging pass reads, hashed: the BOM and chennai.json contents among the atom's
    * config files, the validation config, and the versions of chen and atom. A canonical string
    * over all of them, so any changed input yields a different hash.
    */
  private def taggerInputState(atom: Cpg, externalConfig: Option[String]): String =
    // Everything the pass reads from the atom's config files: the BOMs (the JS module purl
    // mapping reads them at slice time) and chennai.json, the tagger's own project-level
    // config whose name lives privately in the pass.
    val configFileStates =
        atom.configFile
            .filter(f => BomFiles.isBom(f.name) || f.name == TaggerConfigFileName)
            .toList
            .sortBy(_.name)
            .map(f => s"${f.name}\u0000${f.content}")
    val parts = configFileStates ++ Seq(
      externalConfig.getOrElse(""),
      versionOf(classOf[io.appthreat.x2cpg.passes.taggers.ChennaiTagsPass]),
      versionOf(getClass)
    )
    val digest = java.security.MessageDigest.getInstance("SHA-256")
    parts.foreach(part =>
        digest.update(part.getBytes(java.nio.charset.StandardCharsets.UTF_8))
    )
    digest.digest().map(b => f"$b%02x").mkString
  end taggerInputState

  /** The implementation version of the jar `clazz` was loaded from, which is the version the staged
    * distribution names; empty when the class was not loaded from a manifest jar.
    */
  private def versionOf(clazz: Class[?]): String =
      Option(clazz.getPackage).flatMap(p => Option(p.getImplementationVersion)).getOrElse("")

  private def tagStateHashOf(content: String): Option[String] =
      io.circe.parser
          .parse(content)
          .toOption
          .flatMap(_.hcursor.downField("hash").as[String].toOption)

  private def storeTagState(atom: Cpg, state: String): Unit =
    val diff = new BatchedUpdate.DiffGraphBuilder
    atom.configFile.name(Atom.TagStateFileName).foreach(diff.removeNode)
    diff.addNode(
      NewConfigFile()
          .name(Atom.TagStateFileName)
          .content(ujson.write(ujson.Obj("hash" -> state)))
    )
    BatchedUpdate.applyDiff(atom.graph, diff)

  /** Record in the atom that this build ran the memory-safety overlay, so a later `memory-safety
    * --reuse-atom` can tell the tags are there. The marker is written exactly when the overlay's
    * passes run, which keeps it independent of what the passes happened to tag: a finding-free
    * program carries no ms-finding tags yet must still count as overlaid. Like the tag state, it is
    * a CONFIG_FILE node and serializes with the atom.
    */
  private[atom] def storeMemorySafetyOverlayMarker(atom: Cpg): Unit =
    val diff = new BatchedUpdate.DiffGraphBuilder
    atom.configFile.name(Atom.MemorySafetyOverlayFileName).foreach(diff.removeNode)
    diff.addNode(
      NewConfigFile()
          .name(Atom.MemorySafetyOverlayFileName)
          .content(ujson.write(ujson.Obj("overlay" -> "memory-safety")))
    )
    BatchedUpdate.applyDiff(atom.graph, diff)

  /** The memory-safety overlay's passes over a graph, with the options the run carries: what chen
    * concludes about memory on its own, the memory-API inventory and the profiles the memory-safety
    * command chose, and the fact and finding passes that follow (Extent reads MemoryApi's argument
    * tags, Guard reads Extent's; each pass no-ops on non-C/C++ graphs, so one pipeline serves every
    * language the command accepts).
    *
    * A fresh `memory-safety` build runs these in [[enhanceCpg]] and records the overlay marker
    * after them. A reused atom without the marker runs them in memory over the loaded graph, in
    * [[MemorySafetyCommands.runMemorySafety]], following the CURRENT run's options; the marker is
    * deliberately not written there, because the reused atom's file on disk must stay as it is, so
    * a later reuse of the same file simply runs them again. Both paths share this method, so the
    * two runs apply exactly the same passes.
    */
  private[atom] def applyMemorySafetyOverlay(atom: Cpg, config: AtomConfig): Unit =
    val memoryApiConfig = config.memoryApiConfigFile.filter(_.exists).map(_.contentAsString)
    PerfReporter.stage("taggers.MemorySemanticsPass", "analysis") {
        new MemorySemanticsPass(atom, memoryApiConfig).createAndApply()
    }
    PerfReporter.stage("taggers.MemoryApiPass", "analysis") {
        // The profiles the run follows, as the memory-safety command chose them (`auto` for
        // every other caller): printed with the files that selected each.
        val profilesMode = config match
          case memorySafety: AtomMemorySafetyConfig => memorySafety.memoryApiProfiles
          case _                                    => "auto"
        new MemoryApiPass(
          atom,
          memoryApiConfig,
          profilesMode,
          reportProfiles = config.isInstanceOf[AtomMemorySafetyConfig]
        ).createAndApply()
    }
    PerfReporter.stage("taggers.ExtentPass", "analysis") {
        new ExtentPass(atom).createAndApply()
    }
    PerfReporter.stage("taggers.GuardPass", "analysis") {
        new GuardPass(atom, memoryApiConfig).createAndApply()
    }
    PerfReporter.stage("taggers.ValueOriginPass", "analysis") {
        new ValueOriginPass(atom).createAndApply()
    }
    // Integer width facts - narrowing, sign-changing casts and attacker-influenced arithmetic
    // feeding lengths. Facts only; the integer rules read them.
    PerfReporter.stage("taggers.IntegerWidthPass", "analysis") {
        new IntegerWidthPass(atom).createAndApply()
    }
    // Per-allocation state facts - allocated/freed/maybe-freed/null/
    // escaped at each program point. Facts only; the ALLOC rules read them.
    PerfReporter.stage("taggers.AllocationStatePass", "analysis") {
        new AllocationStatePass(atom).createAndApply()
    }
    PerfReporter.stage("taggers.MemorySafetyFindingPass", "analysis") {
        new MemorySafetyFindingPass(atom, memoryApiConfig).createAndApply()
    }
  end applyMemorySafetyOverlay

  /** The data-flow layer (REACHING_DEF edges and the rest of OssDataFlow) with the run's options. A
    * fresh build that needs data flow runs it in [[enhanceCpg]]; a reused memory-safety atom that
    * was built without it runs it before the overlay, whose rules read those edges.
    */
  private[atom] def applyDataFlowLayer(config: AtomConfig, atom: Cpg): Unit =
      PerfReporter.stage("dataflow.OssDataFlow", "analysis") {
          new OssDataFlow(new OssDataFlowOptions(
            maxNumberOfDefinitions = config.maxNumDef,
            useFluxEngine = config.useFluxEngine,
            extraFlows = dependencySemantics(atom),
            linkCSharedValues = !needsMemorySafetyOverlay(config)
          ))
              .run(new LayerCreatorContext(atom))
      }

  private def enhanceCpg(config: AtomConfig, atom: Cpg, reusing: Boolean): Either[String, Unit] =
      config match
        case x: AtomConfig if needsDataFlowEnhancement(x, reusing) =>
            if x.useFluxEngine then
              println(
                "Generating data-flow dependencies from atom using the Flux engine. Please wait ..."
              )
            else
              println("Generating data-flow dependencies from atom. Please wait ...")
            try
              applyDataFlowLayer(x, atom)
              // t-string renderer bridges - REACHING_DEF edges from a template's
              // interpolation values to a renderer call consuming that template, so `str(t"..")`
              // propagates the interpolations' taint while the direct-consumption boundary holds.
              // Python-only inside the pass; a no-op wherever no renderer consumes a template.
              if x.language.toUpperCase == "PY" || x.language.toUpperCase == "PYTHON" then
                PerfReporter.stage("dataflow.PythonTemplateRenderPass", "analysis")(
                  new PythonTemplateRenderPass(atom).createAndApply()
                )
              // Persist per-method flow summaries as CPG-native `flow-summary`
              // tags so they serialize with the atom and the reachables engine can be primed
              // without recomputation. Part of the Flux bundle.
              if x.useFluxEngine then
                PerfReporter.stage("dataflow.FlowSummaries", "analysis") {
                    val summaries =
                        io.appthreat.dataflowengineoss.queryengine.summaries.FlowSummaryComputer
                            .computeAll(
                              atom,
                              OssDataFlow.withLanguageFlows(DefaultSemantics(), atom)
                            )
                    new io.appthreat.dataflowengineoss.queryengine.summaries.FlowSummaryTagsPass(
                      atom,
                      summaries
                    ).createAndApply()
                }
              PerfReporter.stage("taggers.CdxPass", "analysis") {
                  new CdxPass(atom).createAndApply()
              }
              PerfReporter.stage("taggers.EasyTagsPass", "analysis") {
                  new EasyTagsPass(atom).createAndApply()
              }
              // Calls into dependency code that php2atom recorded at the boundary instead of
              // parsing (`vendor/` left out) become reachables sinks here, with the package URL
              // the Composer metadata maps them to (atom#395). A no-op on every other language.
              PerfReporter.stage("taggers.PhpDependencySinkTagger", "analysis") {
                  new PhpDependencySinkTagger(atom).createAndApply()
              }
              // The JavaScript counterpart (atom#402) is chen's: ChennaiTagsPass, below, tags the
              // calls into the npm packages the project imports as library-call and http-client
              // sinks and layers the SBOM's purls on them (chen#318).
              // Unicode that hides what the code does (look-alike names, bidi controls)
              PerfReporter.stage("taggers.SourceIntegrityPass", "analysis") {
                  new SourceIntegrityPass(atom).createAndApply()
              }
              PerfReporter.stage("taggers.PythonFrameworkRecognizersPass", "analysis") {
                  new PythonFrameworkRecognizersPass(atom).createAndApply()
              }
              PerfReporter.stage("taggers.ChennaiTagsPass", "analysis")(runChennaiTags(x, atom))
              // The memory-safety overlay belongs to the `memory-safety` command alone: nothing
              // else reads its tags, yet on C projects it dominated the whole run (atom#397: the
              // eight stages cost about 8.7 s of brotli's 10 s reachables regression against
              // 3.2.1). Every other dataflow-enhanced command - reachables, data-flow, export,
              // algorithms - now skips it.
              if needsMemorySafetyOverlay(x) then
                applyMemorySafetyOverlay(atom, x)
                storeMemorySafetyOverlayMarker(atom)
              PerfReporter.stage("taggers.JvmTaggers", "analysis")(applyJvmTaggers(atom))
              Right(())
            catch
              case npe: NullPointerException
                  if npe.getMessage != null &&
                      npe.getMessage.contains("AdjacentNodes") =>
                  Left(s"CPG appears to be corrupted with broken references. " +
                      s"Try removing the atom file and regenerating it. Error: ${npe.getMessage}")
              case ex: Exception =>
                  // Report the root cause: parallel passes wrap the real failure as a cause, so
                  // surfacing the deepest message is more useful than the generic wrapper.
                  var rootCause: Throwable = ex
                  while rootCause.getCause != null && rootCause.getCause != rootCause do
                    rootCause = rootCause.getCause
                  // The stack of the root cause follows: without it a failing pass is anonymous.
                  Left(s"Failed to enhance CPG: ${describeFailure(rootCause)}")
            end try
        case _ if reusing =>
            // A reused atom already carries the tags these passes wrote when it was first
            // built. Re-applying them appended a fresh set of TAG nodes on every re-export
            // (+9 TAG nodes per run measured on a 331-node probe), so a reused atom grew
            // without bound. Fresh builds still get tagged in the case below.
            Right(())
        case _ =>
            new EasyTagsPass(atom).createAndApply()
            new PythonFrameworkRecognizersPass(atom).createAndApply()
            applyJvmTaggers(atom)
            Right(())

  /** Flow semantics derived from the `flow-summary` tags that `--frontend-args
    * python-deps=summaries` left on the ingested dependency signatures.
    *
    * The reason this exists: for a callee the engine cannot look inside, its default is permissive
    *   - every argument taints the call's result and every sibling argument. That is a safe
    *     over-approximation and it is why `python-deps=stubs` alone changes almost nothing about
    *     flows: taint already crossed the library boundary, it just crossed it for every library
    *     function alike. The summaries computed from the dependency's real source are the missing
    *     evidence for the other direction, so a library function that provably does not carry its
    *     argument to its result stops manufacturing a flow.
    *
    * Empty for every run that did not ingest dependencies with summaries, which keeps the default
    * pipeline byte-identical.
    */
  private def dependencySemantics(atom: Cpg): List[FlowSemantic] =
    val curated = DefaultSemantics().elements.map(_.methodFullName).toSet
    val derived = FlowSummaryTags.externalSemantics(atom, curated)
    if derived.nonEmpty then
      println(s"Applying ${derived.size} dependency flow semantics derived from library sources.")
    derived

  /** JVM/Android-focused taggers (java, jar, jimple frontends): PII / sensitive data, known
    * trackers & adware SDKs, and device-data egress to internet-facing services. Each pass guards
    * its own scope, but we additionally gate here so the work is skipped for other languages.
    */
  private def applyJvmTaggers(atom: Cpg): Unit =
    val language = atom.metaData.language.headOption.getOrElse("")
    if JVM_FRONTENDS.contains(language) then
      new PiiTagsPass(atom).createAndApply()
      new TrackersTagsPass(atom).createAndApply()
      new AndroidServicesTagsPass(atom).createAndApply()

  private def needsDataFlowEnhancement(config: AtomConfig, reusing: Boolean): Boolean =
      !reusing && (config.dataDeps ||
          config.isInstanceOf[AtomDataFlowConfig] ||
          config.isInstanceOf[AtomReachablesConfig] ||
          config.isInstanceOf[AtomExportConfig] ||
          config.isInstanceOf[AtomAlgorithmsConfig])

  /** The eight memory-safety overlay stages. Deliberately NOT keyed on `dataDeps`: reachables,
    * data-flow, export and algorithms all set it by default, so a `dataDeps` clause would run the
    * overlay for every one of them and bring the atom#397 regression straight back.
    */
  private def needsMemorySafetyOverlay(config: AtomConfig): Boolean =
      config.isInstanceOf[AtomMemorySafetyConfig]

  private def closeCpg(cpg: Cpg): Either[String, Unit] =
      try
        cpg.close()
        Right(())
      catch
        case err: Throwable =>
            Left(describeFailure(err))

  /** A failure as printed after `Failure:`: the exception class and message of the failure and of
    * each of its causes, then the top of the stack. A message may be null or empty (an NPE, or a
    * FileSystemNotFoundException wrapped by a frontend), so the class always comes first.
    */
  private[atom] def describeFailure(err: Throwable, frames: Int = 20): String =
    val chain = Iterator.iterate(err)(_.getCause).takeWhile(_ != null).take(8).toList
        .foldLeft(List.empty[Throwable])((seen, t) =>
            if seen.exists(_ eq t) then seen else seen :+ t
        )
    val headline = chain.map { t =>
        Option(t.getMessage).map(_.trim).filter(_.nonEmpty) match
          case Some(msg) => s"${t.getClass.getName}: $msg"
          case None      => t.getClass.getName
    }
    (headline.head +: headline.tail.map(h => s"Caused by: $h") ++:
        err.getStackTrace.take(frames).map(f => s"  at $f").toList).mkString("\n")

  /** The `--help` text, as printed. */
  private[atom] def usage: String = optionParser.usage

  private[atom] def parseConfig(parserArgs: List[String]): Either[String, BaseConfig] =
      optionParser.parse(
        parserArgs,
        DefaultAtomConfig()
            .withOutputAtomFile(File(DEFAULT_ATOM_OUT_FILE))
            .withOutputSliceFile(File(DEFAULT_SLICE_OUT_FILE))
      ) match
        case Some(config) =>
            Right(config)
        case None =>
            Left("Could not parse command line options")
end Atom
