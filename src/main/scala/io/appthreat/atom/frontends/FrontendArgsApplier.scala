package io.appthreat.atom.frontends

import io.appthreat.c2cpg.Config as CConfig
import io.appthreat.javasrc2cpg.Config as JavaConfig
import io.appthreat.jimple2cpg.Config as JimpleConfig
import io.appthreat.jssrc2cpg.Config as JSConfig
import io.appthreat.php2atom.Config as PhpConfig
import io.appthreat.pysrc2cpg.Py2CpgOnFileSystemConfig as PyConfig
import io.appthreat.ruby2atom.Config as RubyConfig
import io.appthreat.x2cpg.{PythonDepsMode, ValidationMode, X2CpgConfig}
import io.appthreat.x2cpg.passes.frontend.TypeRecoveryParserConfig

import java.nio.file.Paths
import scala.util.Try

/** Bridges the flat `frontendArgs` map (key=value pairs supplied via `--frontend-args` or the
  * first-class CLI flags) and the strongly-typed per-frontend `Config` builders exposed by the
  * analysis core.
  *
  * Each frontend is constructed in-process, so every `applyX` simply walks the relevant keys and
  * invokes the matching `withX(...)` builder. Keys that are absent from the map leave the existing
  * configuration untouched, which keeps the surface forward-compatible: a key added here does not
  * break a configuration file authored against an older release.
  *
  * Precedence for any single key is: explicit value (CLI) over file over built-in default. Because
  * the file layer feeds the same map, the applier never has to know where a value originated.
  */
object FrontendArgsApplier:

  /** Reads a comma-separated value as a trimmed, de-duplicated set of non-empty entries. */
  def csv(args: Map[String, String], key: String): Set[String] =
      args.get(key).map(_.split(",").map(_.trim).filter(_.nonEmpty).toSet).getOrElse(Set.empty)

  /** Reads a boolean, falling back to `default` when the key is absent or unparseable. */
  def bool(args: Map[String, String], key: String, default: Boolean): Boolean =
      args.get(key).map(v => Try(v.toBoolean).getOrElse(default)).getOrElse(default)

  /** Reads an integer, falling back to `default` when the key is absent or unparseable. */
  def int(args: Map[String, String], key: String, default: Int): Int =
      args.get(key).map(v => Try(v.toInt).getOrElse(default)).getOrElse(default)

  /** Reads a string, falling back to `default` when the key is absent. */
  def str(args: Map[String, String], key: String, default: String): String =
      args.getOrElse(key, default)

  /** Reads a non-empty optional string. Useful for `Option[String]` config fields where an empty
    * value should not overwrite an existing `None`.
    */
  def strOpt(args: Map[String, String], key: String): Option[String] =
      args.get(key).map(_.trim).filter(_.nonEmpty)

  /** The engine that writes astgen's type maps: `native` or `ts6` (case does not matter). Any other
    * value is reported on stderr and ignored, so that astgen keeps its own default; nothing here
    * changes a default.
    */
  def astgenTypes(
    args: Map[String, String],
    warn: String => Unit = m => System.err.println(m)
  ): Option[String] =
      strOpt(args, "astgen-types").map(_.toLowerCase).flatMap { v =>
          if Set("native", "ts6").contains(v) then Some(v)
          else
            warn(s"atom: astgen-types=$v is not one of native, ts6 and is ignored")
            None
      }

  /** Applies the keys shared by every frontend (the `X2CpgConfig` surface): path/file exclusions
    * and early schema validation. These mutate the config in place because the underlying fields
    * are inherited mutable state.
    */
  def applyUniversal[R <: X2CpgConfig[R]](c: R, args: Map[String, String]): R =
    val excludes = csv(args, "exclude").toSeq.map(c.createPathForIgnore)
    if excludes.nonEmpty then c.ignoredFiles = c.ignoredFiles ++ excludes
    strOpt(args, "exclude-regex").foreach(r => c.ignoredFilesRegex = r.r)
    // vendored code (decision 0001, P5): one meaning in every source frontend
    strOpt(args, "external-paths").foreach(p => c.externalPaths = p)
    if bool(args, "enable-early-schema-checking", default = false) then
      c.withSchemaValidation(ValidationMode.Enabled)
    c

  /** Applies the type-recovery knobs (`no-dummyTypes`, `type-prop-iterations`) shared by the
    * frontends that mix in [[TypeRecoveryParserConfig]].
    *
    * @param defaults
    *   the config as the *caller* built it, before this object's copy-based builders ran. Taking
    *   the fallbacks from `c` instead looks equivalent and is not: by the time this runs, `c` has
    *   been through several `copy` calls, each of which re-initialises the inherited trait vars to
    *   their declared defaults. Reading them back therefore yields `disableDummyTypes = false` and
    *   `typePropagationIterations = 2` no matter what the caller asked for - which is how
    *   `Atom.createPythonCpg`, having explicitly requested `withDisableDummyTypes(true)`, shipped
    *   Python graphs full of placeholder types for as long as the flag has existed.
    */
  def applyTypeRecovery[R <: X2CpgConfig[R] & TypeRecoveryParserConfig[R]](
    c: R,
    args: Map[String, String],
    defaults: R
  ): R =
    var r = c
    r = r.withDisableDummyTypes(bool(args, "no-dummyTypes", defaults.disableDummyTypes))
    r = r.withTypePropagationIterations(
      int(args, "type-prop-iterations", defaults.typePropagationIterations)
    )
    r

  // The apply methods below run every copy-based `withX(...)` builder FIRST and defer the in-place
  // mutations (`applyUniversal`/`applyTypeRecovery`) to the end. The frontend `Config` case classes
  // re-initialise inherited trait state on `copy`, so anything set in place before a copy would be
  // silently lost. Executing the in-place setters last guarantees they survive.

  /** C / C++ frontend. Note: `enable-ast-cache` honours the user value rather than being forced on,
    * so a project can disable the on-disk AST cache for a single run.
    */
  def applyC(c: CConfig, args: Map[String, String]): CConfig =
    var r = c
    r = r.withDefines(r.defines ++ csv(args, "defines"))
    r = r.withIncludePaths(r.includePaths ++ csv(args, "includes") ++ csv(args, "include-paths"))
    r = r.withIncludeFiles(r.includeFiles ++ csv(args, "include-files"))
    r = r.withMacroFiles(r.macroFiles ++ csv(args, "macro-files"))
    r = r.withCppStandard(str(args, "cpp-standard", r.cppStandard))
    r = r.withCompileCommands(str(args, "compile-commands", r.compileCommands))
    r = r.withCompileCommandsOnly(bool(args, "compile-commands-only", r.compileCommandsOnly))
    r = r.withBuildContexts(str(args, "c-build-contexts", r.buildContexts))
    r = r.withCIsolate(bool(args, "c-isolate", r.cIsolate))
    r = r.withIncludeComments(bool(args, "include-comments", r.includeComments))
    r = r.withLogProblems(bool(args, "log-problems", r.logProblems))
    r = r.withLogPreprocessor(bool(args, "log-preprocessor", r.logPreprocessor))
    r = r.withPrintIfDefsOnly(bool(args, "print-ifdef-only", r.printIfDefsOnly))
    r = r.withAutoDefines(bool(args, "auto-defines", r.autoDefines))
    r = r.withMacroCensusReport(str(args, "macro-census", r.macroCensusReport))
    r = r.withIncludePathsAutoDiscovery(bool(
      args,
      "include-auto-discovery",
      r.includePathsAutoDiscovery
    ))
    r = r.withFunctionBodies(bool(args, "function-bodies", r.includeFunctionBodies))
    r = r.withImageLocations(bool(args, "with-image-locations", r.includeImageLocations))
    r = r.withProjectIndexes(bool(args, "with-project-index", r.useProjectIndex))
    r = r.withParseInactiveCode(bool(args, "parse-inactive-code", r.parseInactiveCode))
    r = r.withIncludeTrivialExpressions(bool(
      args,
      "include-trivial-expressions",
      r.includeTrivialExpressions
    ))
    r = r.withAstCache(bool(args, "enable-ast-cache", r.enableAstCache))
    // Not eagerly defaulted here: an unset key leaves the config's own "" and chen's
    // AstCacheStore.resolveCacheDir substitutes <input>/.chen, keeping that spelling in one
    // place instead of duplicating it on every frontend.
    strOpt(args, "ast-cache-dir").foreach(v => r = r.withCacheDir(v))
    r = r.withOnlyAstCache(bool(args, "only-ast-cache", r.onlyAstCache))
    applyUniversal(r, args)
    r
  end applyC

  /** Java source frontend. */
  def applyJava(c: JavaConfig, args: Map[String, String]): JavaConfig =
    var r = c
    r = r.withInferenceJarPaths(r.inferenceJarPaths ++ csv(args, "inference-jar-paths"))
    r = r.withFetchDependencies(bool(args, "fetch-dependencies", r.fetchDependencies))
    r = r.withEnableTypeRecovery(bool(args, "enable-type-recovery", r.enableTypeRecovery))
    r = r.withShowEnv(bool(args, "show-env", r.showEnv))
    r = r.withSkipTypeInfPass(bool(args, "skip-type-inf-pass", r.skipTypeInfPass))
    r = r.withDumpJavaparserAsts(bool(args, "dump-javaparser-asts", r.dumpJavaparserAsts))
    strOpt(args, "delombok-java-home").foreach(v => r = r.withDelombokJavaHome(v))
    strOpt(args, "delombok-mode").foreach(v => r = r.withDelombokMode(v))
    strOpt(args, "jdk-path").foreach(v => r = r.withJdkPath(v))
    applyUniversal(r, args)
    applyTypeRecovery(r, args, c)
    r

  /** JavaScript / TypeScript / Flow frontend. */
  def applyJs(c: JSConfig, args: Map[String, String]): JSConfig =
    var r = c
    r = r.withTsTypes(bool(args, "ts-types", r.tsTypes))
    r = r.withFlow(bool(args, "flow", r.flow))
    strOpt(args, "ast-cache-dir").foreach(v => r = r.withCacheDir(v))
    strOpt(args, "astgen-out").foreach(v => r = r.withAstGenOutDir(v))
    astgenTypes(args).foreach(v => r = r.withAstGenTypes(v))
    applyUniversal(r, args)
    applyTypeRecovery(r, args, c)
    r

  /** JVM bytecode / Android / Scala frontend. */
  def applyJimple(c: JimpleConfig, args: Map[String, String]): JimpleConfig =
    var r = c
    r = r.withDepth(int(args, "depth", r.depth))
    r = r.withFullResolver(bool(args, "full-resolver", r.fullResolver))
    r = r.withRecurse(bool(args, "recurse", r.recurse))
    r = r.withOnlyClasses(bool(args, "only-classes", r.onlyClasses))
    r = r.withDynamicDirs(r.dynamicDirs ++ csv(args, "dynamic-dirs").toSeq)
    r = r.withDynamicPkgs(r.dynamicPkgs ++ csv(args, "dynamic-pkgs").toSeq)
    strOpt(args, "android").foreach(v => r = r.withAndroid(v))
    strOpt(args, "scala-sdk").foreach(v => r = r.withScalaSdk(v))
    strOpt(args, "jdk-path").foreach(v => r = r.withJdkPath(v))
    applyUniversal(r, args)
    r

  /** Python frontend. */
  def applyPython(c: PyConfig, args: Map[String, String]): PyConfig =
    var r = c
    r = r.withIgnoreVenvDir(bool(args, "ignore-venv-dir", r.ignoreVenvDir))
    r = r.withIgnoreDirNames(r.ignoreDirNames ++ csv(args, "ignore-dir-names").toSeq)
    r = r.withIgnorePaths(r.ignorePaths ++ csv(args, "ignore-paths").toSeq.map(p => Paths.get(p)))
    strOpt(args, "venv-dir").foreach(v => r = r.withVenvDir(Paths.get(v)))
    strOpt(args, "requirements-txt").foreach(v => r = r.withRequirementsTxt(v))
    r = r.withStrictParse(bool(args, "strict-parse", r.strictParse))
    // Dependency treatment: `none` (default) | `stubs` | `summaries` | `full`.
    r = r.withPythonDeps(PythonDepsMode.parse(str(args, "python-deps", "none")))
    r = r.withPythonDepsRounds(int(args, "python-deps-rounds", r.pythonDepsRounds))
    strOpt(args, "typeshed-dir").foreach(v => r = r.withTypeshedDir(Paths.get(v)))
    strOpt(args, "ast-cache-dir").foreach(v => r = r.withCacheDir(v))
    applyUniversal(r, args)
    applyTypeRecovery(r, args, c)
    r

  /** PHP frontend. */
  def applyPhp(c: PhpConfig, args: Map[String, String]): PhpConfig =
    var r = c
    r = r.withAstCache(bool(args, "enable-ast-cache", r.enableAstCache))
    strOpt(args, "ast-cache-dir").foreach(v => r = r.withCacheDir(v))
    strOpt(args, "php-ini").foreach(v => r = r.withPhpIni(v))
    strOpt(args, "php-parser-bin").foreach(v => r = r.withPhpParserBin(v))
    applyUniversal(r, args)
    applyTypeRecovery(r, args, c)
    r

  /** Ruby frontend. */
  def applyRuby(c: RubyConfig, args: Map[String, String]): RubyConfig =
    var r = c
    if bool(args, "disable-type-stubs", default = false) then r = r.withTypeStubs(false)
    strOpt(args, "ast-cache-dir").foreach(v => r = r.withCacheDir(v))
    applyUniversal(r, args)
    applyTypeRecovery(r, args, c)
    r

  /** Description of a single tunable, used to generate the `--frontend-args-keys` reference. */
  final case class KeyDoc(
    name: String,
    typ: String,
    default: String,
    description: String,
    languages: Seq[String]
  )

  /** Language groups referenced by [[allKeys]]. Defined first so the `allKeys` initializer sees
    * non-null values (Scala evaluates object members top to bottom).
    */
  private val Universal: Seq[String] = Seq(
    "c",
    "cpp",
    "h",
    "java",
    "jar",
    "jimple",
    "android",
    "apk",
    "dex",
    "scala",
    "sbt",
    "js",
    "ts",
    "flow",
    "python",
    "py",
    "php",
    "ruby",
    "rb"
  )
  private val CLike: Seq[String] = Seq("c", "cpp", "h")
  private val TypeRecovery: Seq[String] =
      Seq("java", "js", "ts", "flow", "python", "py", "php", "ruby", "rb")

  /** The canonical list of tunables, grouped by the language(s) they apply to. Used both as the
    * source of truth for `--frontend-args-keys` and as living documentation of the surface.
    */
  val allKeys: Seq[KeyDoc] = Seq(
    KeyDoc("exclude", "csv", "", "Paths to exclude, relative to the input or absolute.", Universal),
    KeyDoc("exclude-regex", "string", "", "Regex of file paths to exclude.", Universal),
    KeyDoc(
      "enable-early-schema-checking",
      "bool",
      "false",
      "Validate the schema during AST creation.",
      Universal
    ),
    KeyDoc(
      "no-dummyTypes",
      "bool",
      "false",
      "Disable placeholder dummy types during type propagation.",
      TypeRecovery
    ),
    KeyDoc(
      "type-prop-iterations",
      "int",
      "2",
      "Maximum type-propagation iterations.",
      TypeRecovery
    ),
    KeyDoc("defines", "csv", "", "Preprocessor defines, e.g. `DEBUG`.", CLike),
    KeyDoc("includes", "csv", "", "Header include paths (alias: `include-paths`).", CLike),
    KeyDoc("include-paths", "csv", "", "Header include paths (alias of `includes`).", CLike),
    KeyDoc("include-files", "csv", "", "Specific header files to include.", CLike),
    KeyDoc("macro-files", "csv", "", "Macro definition files.", CLike),
    KeyDoc("cpp-standard", "string", "", "C++ standard, e.g. `c++17`, `c++20`.", CLike),
    KeyDoc(
      "compile-commands",
      "string",
      "",
      "A JSON compilation database (`compile_commands.json`, or a directory holding one): its " +
          "translation units are parsed with their own flags.",
      CLike
    ),
    KeyDoc(
      "compile-commands-only",
      "bool",
      "false",
      "With `compile-commands`, parse only the database's translation units.",
      CLike
    ),
    KeyDoc(
      "c-build-contexts",
      "string",
      "first",
      "With a compilation database that compiles one file more than once: analyse the first " +
          "entry's build context (`first`) or every distinct one (`all`).",
      CLike
    ),
    KeyDoc(
      "c-isolate",
      "bool",
      "false",
      "Parse each translation unit in a worker process of its own.",
      CLike
    ),
    KeyDoc(
      "c-frontend",
      "string",
      "cdt",
      "The C/C++ frontend: `cdt` (the Eclipse CDT parser), `edg` (the EDG front end, through " +
          "the `edga` exporter), or `edg-fallback` (`edg`, with `cdt` for the files `edga` cannot " +
          "export, and for the whole project when `edga` is not installed).",
      CLike
    ),
    KeyDoc(
      "edga-path",
      "string",
      "",
      "The `edga` binary for the `edg` frontends (default: `EDGA_PATH`, then the `PATH`).",
      CLike
    ),
    KeyDoc("include-comments", "bool", "false", "Embed comments into the graph.", CLike),
    KeyDoc("log-problems", "bool", "false", "Log every parse problem.", CLike),
    KeyDoc("log-preprocessor", "bool", "false", "Log every preprocessor statement.", CLike),
    KeyDoc("print-ifdef-only", "bool", "false", "Print preprocessor conditionals and exit.", CLike),
    KeyDoc(
      "auto-defines",
      "bool",
      "false",
      "Run the macro census and define its build-option macros before parsing.",
      CLike
    ),
    KeyDoc(
      "macro-census",
      "string",
      "",
      "Write the macro census to <file>.json and <file>.h.",
      CLike
    ),
    KeyDoc(
      "include-auto-discovery",
      "bool",
      "false",
      "Ask gcc and clang for the system include paths and guess the project's include directories.",
      CLike
    ),
    KeyDoc("function-bodies", "bool", "true", "Parse function and method bodies.", CLike),
    KeyDoc(
      "with-image-locations",
      "bool",
      "false",
      "Record image/macro-expansion locations.",
      CLike
    ),
    KeyDoc("with-project-index", "bool", "false", "Use an existing Eclipse project index.", CLike),
    KeyDoc("parse-inactive-code", "bool", "false", "Parse `#if 0` branches.", CLike),
    KeyDoc("include-trivial-expressions", "bool", "false", "Emit trivial expressions.", CLike),
    KeyDoc(
      "enable-ast-cache",
      "bool",
      "true",
      "Persist the parsed AST to disk for reuse.",
      CLike ++ Seq("php")
    ),
    KeyDoc(
      "ast-cache-dir",
      "string",
      "<input>/.chen",
      "Directory for the cached parser output (resolved by chen when unset). The first-class " +
          "atom flag `--cache-dir` feeds this key; chen's standalone frontend CLIs spell it " +
          "`--cache-dir` too.",
      CLike ++ Seq("js", "ts", "flow", "php", "python", "ruby")
    ),
    KeyDoc("only-ast-cache", "bool", "false", "Build the AST cache then skip CPG creation.", CLike),
    KeyDoc("inference-jar-paths", "csv", "", "Extra jars used for type information.", Seq("java")),
    KeyDoc(
      "fetch-dependencies",
      "bool",
      "false",
      "Fetch dependency jars for type info.",
      Seq("java")
    ),
    KeyDoc(
      "delombok-java-home",
      "string",
      "",
      "Java home used to run Delombok (17 recommended).",
      Seq("java")
    ),
    KeyDoc(
      "delombok-mode",
      "enum",
      "types-only",
      "Delombok strategy: no-delombok|default|types-only|run-delombok.",
      Seq("java")
    ),
    KeyDoc("enable-type-recovery", "bool", "false", "Enable generic type recovery.", Seq("java")),
    KeyDoc(
      "jdk-path",
      "string",
      "",
      "JDK used to resolve builtin Java types. The native image otherwise searches ATOM_JAVA_HOME, JAVA_HOME, JDK_HOME, PATH and common install locations.",
      Seq("java", "jimple", "scala")
    ),
    KeyDoc("show-env", "bool", "false", "Print the resolved environment and exit.", Seq("java")),
    KeyDoc("skip-type-inf-pass", "bool", "false", "Skip the type-inference pass.", Seq("java")),
    KeyDoc("dump-javaparser-asts", "bool", "false", "Dump JavaParser ASTs and exit.", Seq("java")),
    KeyDoc(
      "ts-types",
      "bool",
      "true",
      "Resolve types from TypeScript declarations.",
      Seq("js", "ts")
    ),
    KeyDoc("flow", "bool", "false", "Enable Flow mode.", Seq("js")),
    KeyDoc("astgen-out", "string", "", "Permanent directory for astgen output.", Seq("js", "ts")),
    KeyDoc(
      "astgen-types",
      "string",
      "",
      "Engine for astgen's type maps: native (parsa, which atom-parsetools 2.x installs) or ts6 (TypeScript 6). Sets ASTGEN_TYPES for the astgen process; unset keeps astgen's default.",
      Seq("js", "ts")
    ),
    KeyDoc("depth", "int", "1", "Recursive jar unpacking depth.", Seq("jimple", "scala")),
    KeyDoc(
      "full-resolver",
      "bool",
      "false",
      "Whole-program, transitive call resolution.",
      Seq("jimple", "scala")
    ),
    KeyDoc("recurse", "bool", "false", "Recursively unpack nested jars.", Seq("jimple", "scala")),
    KeyDoc("only-classes", "bool", "false", "Only include `.class` files.", Seq("jimple", "scala")),
    KeyDoc(
      "dynamic-dirs",
      "csv",
      "",
      "Dirs whose classes may be loaded dynamically.",
      Seq("jimple")
    ),
    KeyDoc(
      "dynamic-pkgs",
      "csv",
      "",
      "Packages whose classes may be loaded dynamically.",
      Seq("jimple")
    ),
    KeyDoc("android", "string", "", "Path to `android.jar` for APK analysis.", Seq("jimple")),
    KeyDoc("scala-sdk", "string", "", "Scala library jar for scala-built jars.", Seq("scala")),
    KeyDoc("venv-dir", "string", ".venv", "Virtual-environment directory.", Seq("python")),
    KeyDoc(
      "ignore-venv-dir",
      "bool",
      "true",
      "Whether to ignore the venv directory.",
      Seq("python")
    ),
    KeyDoc("ignore-paths", "csv", "", "Paths to ignore from analysis.", Seq("python")),
    KeyDoc("ignore-dir-names", "csv", "", "Directory name fragments to exclude.", Seq("python")),
    KeyDoc(
      "requirements-txt",
      "string",
      "requirements.txt",
      "Requirements file name.",
      Seq("python")
    ),
    KeyDoc(
      "strict-parse",
      "bool",
      "false",
      "Fail the run when any statement fails to parse (errors are always summarized).",
      Seq("python")
    ),
    KeyDoc(
      "python-deps",
      "enum",
      "none",
      "Dependency treatment: none | stubs (signature-only, external) | summaries (stubs + flow summaries) | full (whole dependency tree with bodies, external for attribution, explorable by the engine; opt-in, trades build cost for accuracy).",
      Seq("python")
    ),
    KeyDoc(
      "python-deps-rounds",
      "int",
      "2",
      "Transitive import-closure rounds for python-deps=stubs|summaries only (full ingests everything, unbounded); default 2 = the imported distributions' own modules; raise to 3-4 for deeper chains.",
      Seq("python")
    ),
    KeyDoc(
      "typeshed-dir",
      "string",
      "",
      "Typeshed checkout (with a `stdlib/` subtree) for python-deps stubs/summaries/full (full ingests stdlib signatures); falls back to $CHEN_TYPESHED_DIR.",
      Seq("python")
    ),
    KeyDoc("php-ini", "string", "", "php.ini path for the PHP parser.", Seq("php")),
    KeyDoc("php-parser-bin", "string", "", "Path to the php-parser.phar binary.", Seq("php")),
    KeyDoc(
      "disable-type-stubs",
      "bool",
      "false",
      "Disable type-stub based type recovery.",
      Seq("ruby")
    )
  )

  /** Parses one `--frontend-args` value: `key=value` pairs separated by commas. A list (`csv`) key
    * keeps the commas of its own value, so `includes=/a,/b,cpp-standard=c++17` sets `includes` to
    * `/a,/b`: after a list key, every segment that does not name a known key continues its value
    * (`defines=DEBUG,VERSION=2` defines both names).
    */
  def parseFrontendArgs(raw: String): Either[String, Map[String, String]] =
    val known    = allKeys.map(k => k.name -> k.typ).toMap
    val segments = raw.split(",").map(_.trim).filter(_.nonEmpty).toList
    segments
        .foldLeft(Right(Vector.empty): Either[String, Vector[(String, String)]]) {
            case (Left(err), _) => Left(err)
            case (Right(pairs), segment) =>
                val eq  = segment.indexOf('=')
                val key = if eq > 0 then segment.take(eq).trim else ""
                val listOpen = pairs.lastOption.exists { case (k, _) =>
                    known.get(k).contains("csv")
                }
                if listOpen && !known.contains(key) then
                  val (k, v) = pairs.last
                  Right(pairs.init :+ (k -> s"$v,$segment"))
                else if eq > 0 then Right(pairs :+ (key -> segment.drop(eq + 1).trim))
                else Left(s"Expected a key=value pair, got '$segment'")
        }
        .map(_.toMap)
        .flatMap(args =>
            args.get("c-build-contexts") match
              case Some(v) if !Set("first", "all").contains(v.trim.toLowerCase) =>
                  Left(s"unknown c-build-contexts `$v`; expected first or all")
              case _ => Right(args)
        )
  end parseFrontendArgs

  /** The other `-l` spellings atom accepts, by the name [[allKeys]] lists them under. */
  private val LanguageAliases: Map[String, String] = Map(
    "newc"       -> "c",
    "c++"        -> "cpp",
    "hpp"        -> "h",
    "i"          -> "h",
    "javasrc"    -> "java",
    "jar"        -> "jimple",
    "android"    -> "jimple",
    "apk"        -> "jimple",
    "dex"        -> "jimple",
    "sbt"        -> "scala",
    "tasty"      -> "scala",
    "jssrc"      -> "js",
    "javascript" -> "js",
    "typescript" -> "ts",
    "pythonsrc"  -> "python",
    "rubysrc"    -> "ruby",
    "jruby"      -> "ruby"
  )

  /** Returns the keys relevant to a given atom `-l` value, formatted for display. */
  def keysForLanguage(language: String): Seq[KeyDoc] =
    val normalized = language.trim.toLowerCase
    val canonical  = LanguageAliases.getOrElse(normalized, normalized)
    allKeys.filter(_.languages.contains(canonical))

  /** Renders the supported keys for a language as a human-readable table. */
  def renderKeys(language: String): String =
    val rows = keysForLanguage(language)
    if rows.isEmpty then s"No frontend-args keys documented for language '$language'."
    else
      val header = f"${"key"}%-28s ${"type"}%-6s ${"default"}%-16s description"
      val sep    = "-" * 80
      val body = rows.map { k =>
          f"${k.name}%-28s ${k.typ}%-6s ${k.default}%-16s ${k.description}"
      }
      (Seq(header, sep) ++ body).mkString("\n")
end FrontendArgsApplier
