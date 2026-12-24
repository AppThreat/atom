package io.appthreat.atom.frontends

import io.appthreat.ruby2atom.parser.RubyAstGenRunner
import io.appthreat.x2cpg.utils.{ExecutableLookup, JavaScriptTool}

import java.nio.file.Path

/** Lets the Ruby frontend start `rbastgen` on Windows.
  *
  * npm installs the command there as a `.cmd` file, and chen starts no batch file with an argument
  * `cmd.exe` would interpret. The exclusion pattern the frontend passes always holds a `|`, so
  * `rbastgen` never ran and every Ruby project gave an empty atom. The JavaScript file behind the
  * `.cmd` file is started with Node itself, and no shell reads its arguments.
  */
object RubyGeneratorScript:

  /** The script behind the `rbastgen` batch file on the `PATH`, outside the project at `input`. */
  def find(
    input: Path,
    pathEnvironment: String = ExecutableLookup.currentPath(),
    windows: Boolean = scala.util.Properties.isWin
  ): Option[Path] =
      if !windows then None
      else
        ExecutableLookup
            .resolve(RubyAstGenRunner.DefaultProgram, Seq(input), pathEnvironment, windows)
            .filter(ExecutableLookup.isBatchFile)
            .flatMap(JavaScriptTool.packageScript)

  /** Selects that script for the frontend, unless a generator was already chosen. */
  def select(input: Path): Unit =
      if RubyAstGenRunner.resolveProgram() == RubyAstGenRunner.DefaultProgram then
        find(input).foreach(script =>
            System.setProperty(RubyAstGenRunner.ProgramProperty, script.toString)
        )
end RubyGeneratorScript
