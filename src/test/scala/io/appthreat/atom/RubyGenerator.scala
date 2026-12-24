package io.appthreat.atom

import io.appthreat.ruby2atom.parser.RubyAstGenRunner
import io.appthreat.x2cpg.utils.ExternalCommand
import org.scalatest.Assertions.assume

/** The Ruby parser of atom-parsetools, `rbastgen`, which needs a Ruby of its own: 3.4 or 4.0. It is
  * started here as the frontend starts it, so it is also found on Windows, where the command is a
  * script.
  */
object RubyGenerator:

  private lazy val version: Option[String] =
      ExternalCommand
          .runTool(
            RubyAstGenRunner.resolveProgram(),
            Seq("--version"),
            System.getProperty("java.io.tmpdir"),
            separateStdErr = true
          )
          .toOption.flatMap(_.headOption).map(_.trim).filter(_.headOption.exists(_.isDigit))

  /** Cancels the test on a machine where the parser cannot run. */
  def assumeAvailable(): Unit =
      assume(version.isDefined, "rbastgen needs atom-parsetools and Ruby 3.4 or 4.0")
