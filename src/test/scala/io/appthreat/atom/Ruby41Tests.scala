package io.appthreat.atom

import better.files.File as BFile
import org.scalatest.matchers.should.Matchers
import org.scalatest.wordspec.AnyWordSpec

/** atom over a project with the syntax Ruby 4.1 added: a file that does not parse is left out of
  * the atom without an error, so the test looks for the uses in it.
  */
class Ruby41Tests extends AnyWordSpec with Matchers:

  "atom callsites for Ruby 4.1" should {
      "find the uses in files with a trailing comma in the parameters or a nil block parameter" in {
          ParserTools.ruby41Unavailable.foreach(cancel(_))
          val workspace = BFile.newTemporaryDirectory("atomRuby41")
          try
            val project = (workspace / "proj").createDirectory()
            (project / "comma.rb").write("def a(x, y,)\n  JSON.parse(x)\nend\n")
            (project / "no_block.rb").write("def b(x, &nil)\n  JSON.generate(x)\nend\n")
            val slice = workspace / "slice.json"
            val result = Atom.run(
              Array(
                "callsites",
                "--cache",
                "none",
                "-l",
                "ruby",
                "-o",
                (workspace / "app.atom").pathAsString,
                "-s",
                slice.pathAsString,
                project.pathAsString
              )
            )
            result.isRight shouldBe true
            ujson.read(slice.contentAsString).obj("callsites").arr
                .map(r => (r("line").num.toInt, r("path").str)).toSet shouldBe
                Set((2, "parse"), (2, "generate"))
          finally workspace.delete(swallowIOExceptions = true)
          end try
      }
  }
end Ruby41Tests
