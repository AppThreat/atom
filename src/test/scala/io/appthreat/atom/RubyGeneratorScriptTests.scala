package io.appthreat.atom

import better.files.File as BFile
import io.appthreat.atom.frontends.RubyGeneratorScript
import io.appthreat.ruby2atom.parser.RubyAstGenRunner
import io.appthreat.x2cpg.utils.JavaScriptTool
import org.scalatest.matchers.should.Matchers
import org.scalatest.wordspec.AnyWordSpec

/** The npm commands of a Windows machine, laid out in a temporary directory. */
class RubyGeneratorScriptTests extends AnyWordSpec with Matchers:

  private val arguments = RubyAstGenRunner.generatorArgs("in", "out", "(docs|vendor|^spec)")

  private def npmPrefix(dir: BFile): BFile =
    val prefix = (dir / "npm").createDirectories()
    (prefix / "node.exe").write("")
    (prefix / "rbastgen.cmd").write("")
    (prefix / "node_modules" / "@appthreat" / "atom-parsetools" / "rbastgen.js")
        .createIfNotExists(createParents = true)
    prefix

  "RubyGeneratorScript" should {
      "find a script that takes the exclusion pattern, which the batch file does not" in {
          BFile.usingTemporaryDirectory("atomRubyScript") { dir =>
            val prefix  = npmPrefix(dir)
            val path    = prefix.pathAsString
            val project = (dir / "project").createDirectories().path

            def command(program: String) =
                JavaScriptTool.command(program, arguments, Seq(project), path, windows = true)

            command("rbastgen").isLeft shouldBe true
            val script = RubyGeneratorScript.find(project, path, windows = true)
            script.map(_.getFileName.toString) shouldBe Some("rbastgen.js")
            command(script.get.toString) shouldBe Right(
              Seq((prefix / "node.exe").pathAsString, script.get.toString) ++ arguments
            )
          }
      }

      "take no script from inside the scanned project, and none elsewhere than on Windows" in {
          BFile.usingTemporaryDirectory("atomRubyScript") { dir =>
            val path = npmPrefix(dir).pathAsString
            RubyGeneratorScript.find(dir.path, path, windows = true) shouldBe None
            RubyGeneratorScript.find((dir / "x").path, path, windows = false) shouldBe None
          }
      }
  }
end RubyGeneratorScriptTests
