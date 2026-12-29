package io.appthreat.atom

import io.appthreat.x2cpg.utils.ExecutableLookup

import java.nio.charset.StandardCharsets
import java.nio.file.{Files, Path, Paths, StandardOpenOption}
import java.util.concurrent.TimeUnit
import scala.util.{Try, Using}

/** The versions of atom and of the tools it runs: chen, which atom is built on, atom-parsetools,
  * whose astgen, rbastgen, phpastgen and scalasem commands atom finds on the PATH, and parsa, the
  * native type map writer that atom-parsetools 2.x installs as an npm platform package and astgen
  * runs itself. `atom --version` prints them and `--perf-report` records them.
  *
  * atom-parsetools is found from the `astgen` command on the PATH, the one chen runs. That command
  * is either a symlink into the package (npm, yarn and bun on Linux and macOS) or a script that a
  * package manager wrote, which names astgen.js in the package (pnpm everywhere, npm on Windows).
  * The script is read as text and never run. The package's package.json names the version. parsa is
  * found in the order astgen looks for it: `ASTGEN_NATIVE_BIN`, beside astgen.js, the platform
  * package nested in or beside atom-parsetools, then the PATH. atom-parsetools 1.x has no parsa.
  */
object ToolVersions:

  final case class Found(version: String, path: Option[Path])

  final case class Versions(
    atom: String,
    chen: String,
    atomParsetools: Option[Found],
    parsa: Option[Found],
    astgen: Option[Path] = None
  ):
    def lines: Seq[String] =
        Seq(
          s"atom $atom",
          s"chen $chen",
          atomParsetools.fold(parsetoolsMissing)(f =>
              s"atom-parsetools ${f.version}${f.path.fold("")(p => s" ($p)")}"
          ),
          parsa.fold("parsa not found (astgen writes TypeScript 6 type maps)")(f =>
              s"parsa ${f.version}${f.path.fold("")(p => s" ($p)")}"
          )
        )

    private def parsetoolsMissing: String =
        astgen.fold("atom-parsetools not found (no astgen on the PATH)")(p =>
            s"atom-parsetools not found (no atom-parsetools package could be found for $p)"
        )

    /** One NDJSON line for the perf report, in the shape of its `__meta__` record. */
    def perfRecord: String =
      def str(s: String)        = "\"" + s.replace("\\", "\\\\").replace("\"", "\\\"") + "\""
      def opt(f: Option[Found]) = f.fold("null")(x => str(x.version))
      s"""{"stage":"__versions__","phase":"meta","atom":${str(atom)},"chen":${str(chen)},""" +
          s""""atomParsetools":${opt(atomParsetools)},"parsa":${opt(parsa)}}"""
  end Versions

  def current(
    env: Map[String, String] = sys.env,
    os: String = System.getProperty("os.name", ""),
    arch: String = System.getProperty("os.arch", ""),
    excluded: Seq[Path] = Nil
  ): Versions =
    val astgen = findAstgen(env, isWindows(os), excluded)
    val pkgDir = astgen.flatMap(parsetoolsDir(_, excluded))
    Versions(
      versionOf(Atom.getClass),
      versionOf(classOf[io.appthreat.x2cpg.passes.taggers.ChennaiTagsPass]),
      pkgDir.flatMap(dir =>
          packageVersion(dir.resolve("package.json")).map(v => Found(v, Some(dir)))
      ),
      findParsa(env, pkgDir, os, arch, excluded).map(bin =>
          Found(parsaVersion(bin).getOrElse("unknown"), Some(bin))
      ),
      astgen
    )

  /** Appends the versions to the perf report when one is being written and already exists, after
    * PerfReporter has written its `__meta__` header line.
    */
  def appendToPerfReport(versions: => Versions): Unit =
      Option(System.getProperty("chen.perf.report"))
          .orElse(sys.env.get("CHEN_PERF_REPORT"))
          .filter(_.nonEmpty)
          .map(Paths.get(_))
          .filter(Files.isRegularFile(_))
          .foreach { p =>
              Try(
                Files.writeString(
                  p,
                  versions.perfRecord + "\n",
                  StandardCharsets.UTF_8,
                  StandardOpenOption.APPEND
                )
              )
          }

  private def isWindows(os: String): Boolean = os.toLowerCase.startsWith("windows")

  private def versionOf(clazz: Class[?]): String =
      Option(clazz.getPackage)
          .flatMap(p => Option(p.getImplementationVersion))
          .getOrElse("unknown")

  /** The absolute directories a `PATH` value lists. A relative entry (or an empty one, which POSIX
    * reads as the working directory) depends on where this process was started - the scanned
    * project - and is skipped.
    */
  private def pathDirs(env: Map[String, String]): Seq[Path] =
      env.collectFirst { case (k, v) if k.equalsIgnoreCase("PATH") => v }
          .toSeq
          .flatMap(_.split(java.io.File.pathSeparator))
          .filter(_.nonEmpty)
          .flatMap(d => Try(Paths.get(d)).toOption)
          .filter(_.isAbsolute)
          .map(_.normalize)

  private def isOutside(candidate: Path, excluded: Seq[Path]): Boolean =
      excluded.isEmpty || ExecutableLookup.isOutside(candidate, excluded)

  private def onPath(
    env: Map[String, String],
    names: Seq[String],
    excluded: Seq[Path] = Nil
  ): Option[Path] =
      pathDirs(env).iterator
          .flatMap(d => names.iterator.map(d.resolve))
          .find(p => Files.isRegularFile(p) && isOutside(p, excluded))

  private[atom] def findAstgen(
    env: Map[String, String],
    windows: Boolean,
    excluded: Seq[Path] = Nil
  ): Option[Path] =
      onPath(
        env,
        if windows then Seq("astgen.cmd", "astgen.exe", "astgen") else Seq("astgen"),
        excluded
      )

  /** The atom-parsetools package directory for the `astgen` command found on the PATH. The package,
    * its package.json and the astgen.js a script names must all lie outside `excluded`, by their
    * paths and by their real paths.
    */
  private[atom] def parsetoolsDir(astgen: Path, excluded: Seq[Path] = Nil): Option[Path] =
    val real       = Try(astgen.toRealPath()).getOrElse(astgen)
    val scriptDirs = Seq(real, astgen).flatMap(p => Option(p.getParent)).distinct
    def usable(dir: Path) =
      val pkgJson = dir.resolve("package.json")
      isParsetools(pkgJson) && isOutside(pkgJson, excluded)
    // a symlink to astgen.js
    def beside = Option(real.getParent).filter(usable)
    def fromScript =
      val targets = scriptTargets(real)
      if targets.nonEmpty then
        val found =
            for
              dir    <- scriptDirs.iterator
              target <- targets.iterator
              file   <- resolveTarget(dir, target)
              if Files.isRegularFile(file) && isOutside(file, excluded)
              pkg <- Option(file.getParent) if usable(pkg)
            yield pkg
        found.nextOption()
      else
        // a script that names no astgen.js, in node_modules/.bin or beside node_modules
        scriptDirs.reverse.iterator.flatMap { dir =>
          val inBin = Option(dir.getFileName).exists(_.toString == ".bin")
          val modules =
              (if inBin then Option(dir.getParent) else None).toSeq :+ dir.resolve("node_modules")
          modules.map(_.resolve("@appthreat").resolve("atom-parsetools"))
        }.find(usable)
    end fromScript
    beside.orElse(fromScript)
  end parsetoolsDir

  /** How much of a script or a package.json is read. A shim is a few kilobytes, and a file named
    * `astgen` can be a large binary.
    */
  private val MaxReadBytes = 64 * 1024

  /** The first [[MaxReadBytes]] of a regular file. Bytes that are not UTF-8 are replaced. */
  private def readHead(file: Path): Option[String] =
      if !Files.isRegularFile(file) then None
      else
        Try(Using.resource(Files.newInputStream(file))(_.readNBytes(MaxReadBytes))).toOption
            .map(new String(_, StandardCharsets.UTF_8))

  /** A quoted path ending in astgen.js, which is how the sh, cmd and PowerShell shims of npm's
    * cmd-shim and of pnpm name their target.
    */
  private val AstgenTarget = """"([^"\r\n]*[/\\]astgen\.js)"""".r

  private def scriptTargets(script: Path): Seq[String] =
      readHead(script).toSeq.flatMap(text =>
          AstgenTarget.findAllMatchIn(text).map(_.group(1)).distinct.take(16).toSeq
      )

  /** The variables the shims use for their own directory, with forward slashes. */
  private val ShimDirPrefixes =
      Seq("$basedir/", "$basedir_win/", "$basedir_abs/", "%~dp0", "%dp0%")

  /** The files a shim in `dir` may mean by `target`: a path under its own directory or an absolute
    * one. Anything else, such as a path under some other variable, names nothing.
    */
  private def resolveTarget(dir: Path, target: String): Seq[Path] =
    val slashed = target.replace('\\', '/')
    // pnpm writes a literal percent sign in a .cmd file as two
    Seq(slashed, slashed.replace("%%", "%")).distinct.flatMap { t =>
        ShimDirPrefixes.find(p => t.startsWith(p)) match
          case Some(prefix) =>
              Try(dir.resolve(t.substring(prefix.length).dropWhile(_ == '/')).normalize).toOption
          case None => Try(Paths.get(t)).toOption.filter(_.isAbsolute).map(_.normalize)
    }

  private def isParsetools(pkgJson: Path): Boolean =
      readHead(pkgJson)
          .flatMap(s => io.circe.parser.parse(s).toOption)
          .flatMap(_.hcursor.downField("name").as[String].toOption)
          .contains("@appthreat/atom-parsetools")

  private def packageVersion(pkgJson: Path): Option[String] =
      readHead(pkgJson)
          .flatMap(s => io.circe.parser.parse(s).toOption)
          .flatMap(_.hcursor.downField("version").as[String].toOption)

  /** The npm platform package astgen loads parsa from, as astgen names it. */
  private[atom] def parsaPackage(os: String, arch: String): Option[String] =
    val o = os.toLowerCase match
      case s if s.startsWith("windows") => Some("win32")
      case s if s.startsWith("mac")     => Some("darwin")
      case s if s.startsWith("linux")   => Some("linux")
      case _                            => None
    val a = arch.toLowerCase match
      case "amd64" | "x86_64"  => Some("x64")
      case "aarch64" | "arm64" => Some("arm64")
      case _                   => None
    for oo <- o; aa <- a yield s"parsa-$oo-$aa"

  private[atom] def findParsa(
    env: Map[String, String],
    pkgDir: Option[Path],
    os: String,
    arch: String,
    excluded: Seq[Path] = Nil
  ): Option[Path] =
    val bin = if isWindows(os) then "parsa.exe" else "parsa"
    val fromEnv =
        // a relative ASTGEN_NATIVE_BIN would name a file in the working directory
        env.get("ASTGEN_NATIVE_BIN").filter(_.nonEmpty).flatMap(p => Try(Paths.get(p)).toOption)
            .filter(p => p.isAbsolute && Files.isRegularFile(p) && isOutside(p, excluded))
    // Node resolves the platform package from the package's real directory, which in pnpm's store
    // is where parsa is linked beside it. The directory as linked is looked at afterwards.
    def packaged =
        for
          dir  <- pkgDir
          name <- parsaPackage(os, arch)
          p <- Seq(Try(dir.toRealPath()).getOrElse(dir), dir).distinct.flatMap(d =>
              Seq(
                d.resolve(bin),
                d.resolve("node_modules").resolve("@appthreat").resolve(name).resolve("bin")
                    .resolve(bin),
                d.resolveSibling(name).resolve("bin").resolve(bin)
              )
          ).find(p => Files.isRegularFile(p) && isOutside(p, excluded))
        yield p
    fromEnv.orElse(packaged).orElse(onPath(env, Seq(bin), excluded))
  end findParsa

  /** `parsa --version` prints "<version> (TypeScript <commit>)". */
  private def parsaVersion(bin: Path): Option[String] =
      Try {
          val proc = new ProcessBuilder(bin.toString, "--version").redirectErrorStream(true).start()
          val out  = new String(proc.getInputStream.readAllBytes(), StandardCharsets.UTF_8).trim
          if proc.waitFor(10, TimeUnit.SECONDS) && proc.exitValue() == 0 && out.nonEmpty then
            Some(out.linesIterator.next())
          else
            proc.destroyForcibly()
            None
      }.toOption.flatten
end ToolVersions
