package io.appthreat.atom.slicing

import better.files.File as BFile
import io.appthreat.atom.Atom
import org.scalatest.BeforeAndAfterAll
import org.scalatest.matchers.should.Matchers
import org.scalatest.wordspec.AnyWordSpec

/** Which calls PHP reachables flows may end at. */
class PhpFlowEndTests extends AnyWordSpec with Matchers with BeforeAndAfterAll:

  private var workspace: BFile = scala.compiletime.uninitialized

  override def beforeAll(): Unit =
      workspace = BFile.newTemporaryDirectory("atomPhpFlowEnds")

  override def afterAll(): Unit =
      if workspace != null then workspace.delete(swallowIOExceptions = true)

  /** The lines at which the flows of the program end. */
  private def endLines(name: String, source: String): Set[Int] =
    val projectDir = (workspace / name).createDirectories()
    (projectDir / "page.php").write(source)
    val sliceFile = workspace / s"$name.json"
    Atom.run(Array(
      "reachables",
      "--cache",
      "none",
      "-l",
      "php",
      "-o",
      (workspace / s"$name.atom").pathAsString,
      "-s",
      sliceFile.pathAsString,
      projectDir.pathAsString
    )).isRight shouldBe true
    ujson.read(sliceFile.contentAsString).arr
        .map(_("flows").arr.last("lineNumber").num.toInt).toSet

  "a PHP flow" should {
      "end at print as it does at echo" in {
          endLines(
            "print",
            """<?php
              |echo $_GET["a"];
              |print $_GET["b"];
              |print("Hello " . $_POST["c"]);
              |$d = $_GET["d"]; print "Hi $d";
              |print "constant";
              |print htmlspecialchars($_GET["e"]);
              |""".stripMargin
          ) shouldBe Set(2, 3, 4, 5)
      }
  }
end PhpFlowEndTests
