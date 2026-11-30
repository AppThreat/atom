package io.appthreat.atom

import better.files.File
import org.scalatest.funsuite.AnyFunSuite
import org.scalatest.matchers.should.Matchers

import java.nio.file.attribute.PosixFilePermissions

/** [[HelperCommand]] starts `atom-tools` and `scalasem` with an argument vector whose first
  * element is always an absolute path found outside the scanned project, so shell syntax in a
  * scanned path stays part of one argument and no program is ever looked up in the working
  * directory.
  */
class HelperCommandTests extends AnyFunSuite with Matchers:

  private val shellSyntax = Seq(
    "usages$(touch dollar-marker).json",
    "x';touch quote-marker;'",
    "a;touch semicolon-marker",
    "`touch backtick-marker`",
    "b && touch and-marker"
  )

  test("arguments with shell syntax reach the program as they are and run nothing"):
    assume(!scala.util.Properties.isWin, "needs a POSIX shell script as the stand-in program")
    File.usingTemporaryDirectory("atom-helper") { dir =>
      val bin      = (dir / "bin").createDirectories()
      val recorded = dir / "args.txt"
      val program  = bin / "record-args"
      program.write(
        s"""#!/bin/sh
           |for arg in "$$@"; do printf '%s\\n' "$$arg"
           |done > '${recorded.pathAsString}'
           |""".stripMargin
      )
      java.nio.file.Files.setPosixFilePermissions(
        program.path,
        PosixFilePermissions.fromString("rwx------")
      )
      val result = HelperCommand.run(
        "record-args",
        shellSyntax,
        dir.pathAsString,
        pathEnvironment = bin.pathAsString
      )
      result.isSuccess shouldBe true
      recorded.lines.toSeq shouldBe shellSyntax
      dir.list.map(_.name).filter(_.endsWith("-marker")).toSeq shouldBe empty
    }

  test("a helper inside the excluded roots is not run, whatever the PATH lists"):
    assume(!scala.util.Properties.isWin, "needs a POSIX shell script as the stand-in program")
    File.usingTemporaryDirectory("atom-helper") { dir =>
      val bin     = (dir / "bin").createDirectories()
      val program = bin / "atom-tools"
      program.write("#!/bin/sh\nexit 0\n")
      java.nio.file.Files.setPosixFilePermissions(
        program.path,
        PosixFilePermissions.fromString("rwx------")
      )
      val result = HelperCommand.run(
        "atom-tools",
        Seq("convert"),
        dir.pathAsString,
        excluded = Seq(dir.path),
        pathEnvironment = bin.pathAsString
      )
      result.isFailure shouldBe true
      result.failed.get.getMessage should include(
        "atom-tools was not found in the PATH directories outside the scanned project"
      )
    }

  test("a missing helper fails with a message naming it"):
    val result = HelperCommand.run(
      "no-such-helper-anywhere",
      Seq.empty,
      ".",
      pathEnvironment = ""
    )
    result.isFailure shouldBe true
    result.failed.get.getMessage should include("no-such-helper-anywhere")

  test("atom-tools convert gets one argument per value"):
    Atom.atomToolsConvertArgs(
      "/scan/usages$(id).json",
      Some("/scan/x y-semantics.slices.json"),
      "scala",
      "openapi3.1.0",
      "/work/scala-openapi.json"
    ) shouldBe Seq(
      "convert",
      "-i",
      "/scan/usages$(id).json",
      "-e",
      "/scan/x y-semantics.slices.json",
      "-t",
      "scala",
      "-f",
      "openapi3.1.0",
      "-o",
      "/work/scala-openapi.json"
    )
    Atom.atomToolsConvertArgs("s.json", None, "js", "openapi3.0.1", "o.json") shouldBe
        Seq("convert", "-i", "s.json", "-t", "js", "-f", "openapi3.0.1", "-o", "o.json")

  test("on Windows a batch script is refused an argument cmd.exe interprets"):
    File.usingTemporaryDirectory("atom-helper") { dir =>
      val bin    = (dir / "bin").createDirectories()
      val script = (bin / "atom-tools.cmd").write("@echo off")
      val result = HelperCommand.run(
        "atom-tools",
        Seq("C:\\scan\\%USERPROFILE%"),
        dir.pathAsString,
        pathEnvironment = bin.pathAsString,
        windows = true
      )
      result.isFailure shouldBe true
      result.failed.get.getMessage should include("cmd.exe would interpret")
    }
end HelperCommandTests
