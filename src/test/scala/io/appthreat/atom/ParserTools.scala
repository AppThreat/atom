package io.appthreat.atom

import io.appthreat.php2atom.parser.PhpParser
import io.appthreat.ruby2atom.parser.RubyAstGenRunner
import io.appthreat.x2cpg.utils.{ExternalCommand, JavaScriptTool}

/** The parsers of atom-parsetools that the JavaScript, PHP and Ruby frontends start: `astgen`,
  * `phpastgen` and `rbastgen`. A test that needs one cancels with the reason when it cannot run.
  *
  * The commands are started here as the frontends start them, so they are also found on Windows,
  * where npm installs each as a `.cmd` file that a plain process builder does not start.
  */
object ParserTools:

  private val MinimumMajor = 2

  /** The exit code and standard output lines of `command`, or `None` when it cannot be started. */
  def run(command: Seq[String]): Option[(Int, Seq[String])] =
      JavaScriptTool.command(command.head, command.tail).toOption.map { resolved =>
        val result =
            ExternalCommand.runWithResult(resolved, System.getProperty("java.io.tmpdir"))
        (result.exitCode, result.stdOut)
      }

  /** The standard output lines of `command`, whatever its exit code. */
  def output(command: Seq[String]): Option[Seq[String]] = run(command).map(_._2)

  /** The first line `command` prints for `--version`. */
  def version(command: Seq[String]): Option[String] =
      output(command :+ "--version").flatMap(_.headOption).map(_.trim).filter(_.nonEmpty)

  private def isCurrent(version: Option[String]): Boolean =
      version.flatMap(_.takeWhile(_.isDigit).toIntOption).exists(_ >= MinimumMajor)

  /** The astgen command the JavaScript frontend runs, resolved the way chen's AstGenRunner resolves
    * it, so a probe sees the astgen the fixture will actually use.
    */
  lazy val astgenCommand: Seq[String] =
      sys.props
          .get("jssrc2cpg.test.astgenCmd")
          .map(_.trim)
          .filter(_.nonEmpty)
          .orElse(sys.env.get("JSSRC2CPG_TEST_ASTGEN_CMD").map(_.trim).filter(_.nonEmpty))
          .getOrElse("astgen")
          .split("\\s+")
          .toSeq

  /** Why the JavaScript frontend cannot parse here, if it cannot. */
  lazy val astgenUnavailable: Option[String] =
    val found = version(astgenCommand)
    Option.unless(isCurrent(found))(
      s"astgen '${astgenCommand.mkString(" ")}' reports ${found.getOrElse("no version")}; " +
          s"JavaScript needs $MinimumMajor.x or later from @appthreat/atom-parsetools on PATH"
    )

  /** Why the PHP frontend cannot parse here, if it cannot: phpastgen needs a PHP of its own. */
  lazy val phpUnavailable: Option[String] =
    val phpastgen = sys.env.get(PhpParser.PhpParserBinEnvVar).map(_.trim).filter(_.nonEmpty)
        .getOrElse("phpastgen")
    val info = output(Seq(phpastgen, "--parser-info")).getOrElse(Nil)
    val found = info.find(_.contains("Generator version:"))
        .map(_.split("Generator version:", 2).last.trim).filter(_.nonEmpty)
    if info.exists(_.contains("PHP is not installed")) then
      Some(s"phpastgen '$phpastgen' reports PHP is not installed")
    else
      Option.unless(isCurrent(found))(
        s"phpastgen '$phpastgen' reports ${found.getOrElse("no version")}; " +
            s"PHP needs $MinimumMajor.x or later from @appthreat/atom-parsetools on PATH"
      )

  /** Why the Ruby frontend cannot parse here, if it cannot: rbastgen needs Ruby 3.4, 4.0 or 4.1. An
    * older or missing parser gives an empty atom rather than an error.
    */
  lazy val rubyUnavailable: Option[String] =
    val rbastgen = RubyAstGenRunner.resolveProgram()
    val found    = version(Seq(rbastgen))
    Option.unless(isCurrent(found))(
      s"rbastgen '$rbastgen' reports ${found.getOrElse("no version")}; Ruby needs " +
          s"$MinimumMajor.x or later from @appthreat/atom-parsetools, and Ruby 3.4, 4.0 or 4.1"
    )

  /** Why the Ruby 4.1 grammar's additions cannot be parsed here, if they cannot: they need the
    * prism that Ruby 4.1 brings along.
    */
  lazy val ruby41Unavailable: Option[String] =
      rubyUnavailable.orElse {
          val info  = output(Seq(RubyAstGenRunner.resolveProgram(), "--parser-info")).getOrElse(Nil)
          val found = info.find(_.startsWith("Ruby version:")).map(_.split(':').last.trim)
          Option.unless(found.exists(_.startsWith("4.1.")))(
            s"rbastgen runs on Ruby ${found.getOrElse("(unknown)")}; the test needs Ruby 4.1"
          )
      }

  /** Why a test of Ruby file names cannot run here, if it cannot. ruby2atom cuts `C:\project` off
    * the `C:/project/main.rb` that rbastgen reports, so on Windows it keeps the absolute path.
    */
  lazy val rubyPathsUnavailable: Option[String] =
      rubyUnavailable.orElse(
        Option.when(scala.util.Properties.isWin)(
          "chen records absolute paths for Ruby files on Windows"
        )
      )
end ParserTools
