package io.appthreat.atom

import io.appthreat.x2cpg.utils.{ExecutableLookup, ExternalCommand}

import java.nio.file.Path
import scala.util.{Failure, Try}

/** Starts the helper programs atom hands its results to (`atom-tools`, `scalasem`) with one
  * argument per array element and no shell, so a path or name in an argument is never parsed as
  * shell syntax.
  *
  * The program is resolved with [[ExecutableLookup.command]] on every operating system: a bare
  * name comes from the absolute `PATH` directories only, outside `excluded` (the scanned project,
  * and for `scalasem` its work directory). Nothing is looked up in the working directory, which
  * is where the operating system searches first on Windows and which is the scanned project: the
  * JDK resolves a bare name against the parent process's working directory before `PATH`. A
  * helper that is not found there fails with a message naming the miss instead of handing a bare
  * name to the operating system.
  *
  * On Windows a batch script (`npm` installs its commands as `.cmd`) runs through the absolute
  * `cmd.exe`, which expands `%` and treats `"`, `^`, `&`, `|`, `<` and `>` specially even inside
  * quotes, so a script is not started with an argument holding any of those characters.
  */
object HelperCommand:

  /** Runs `name` with `args` in `cwd`, with `name` resolved from the absolute `PATH` directories
    * outside `excluded`. The remaining parameters carry the lookup's test seams through
    * ([[ExecutableLookup.command]] takes the same ones).
    */
  def run(
    name: String,
    args: Seq[String],
    cwd: String,
    excluded: Seq[Path] = Nil,
    pathEnvironment: String = ExecutableLookup.currentPath(),
    windows: Boolean = scala.util.Properties.isWin
  ): Try[Seq[String]] =
      ExecutableLookup.find(name, excluded, pathEnvironment, windows) match
        case None =>
            Failure(
              new IllegalArgumentException(
                s"$name was not found in the PATH directories outside the scanned project"
              )
            )
        case Some(_) =>
            ExecutableLookup.command(name, args, excluded, pathEnvironment, windows) match
              case Left(reason) => Failure(new IllegalArgumentException(reason))
              case Right(cmd)   => ExternalCommand.runWithResult(cmd, cwd).toTry
end HelperCommand
