package io.appthreat.atom.slicing

import better.files.File as BFile
import io.appthreat.atom.Atom
import org.scalatest.BeforeAndAfterAll
import org.scalatest.matchers.should.Matchers
import org.scalatest.wordspec.AnyWordSpec

/** Which flows `reachables` finds in a PHP page, by the line they end at. */
class PhpFlowEndTests extends AnyWordSpec with Matchers with BeforeAndAfterAll:

  private var workspace: BFile = scala.compiletime.uninitialized

  override def beforeAll(): Unit =
      workspace = BFile.newTemporaryDirectory("atomPhpFlowEnds")

  override def afterAll(): Unit =
      if workspace != null then workspace.delete(swallowIOExceptions = true)

  /** The lines at which the flows of the program end. */
  private def endLines(name: String, source: String): Set[Int] =
      flowsOf(name, source).map(_.last("lineNumber").num.toInt).toSet

  private def flowsOf(
    name: String,
    source: String,
    options: String*
  ): List[List[ujson.Value]] =
    val projectDir = (workspace / name).createDirectories()
    (projectDir / "page.php").write(source)
    val sliceFile = workspace / s"$name.json"
    Atom.run(Array("reachables") ++ options ++ Array(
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
    ujson.read(sliceFile.contentAsString).arr.map(_("flows").arr.toList).toList
  end flowsOf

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

  "a value that PHP functions share" should {
      "be followed from one function to the other" in {
          endLines(
            "shared",
            """<?php
              |$name = $_GET["a"]; function f() { global $name; echo $name; }
              |try { throw new Exception($_GET["b"]); } catch (Exception $e) {
              |  echo $e->getMessage();
              |}
              |$ref = &$other; $other = $_GET["c"];
              |echo $ref;
              |function g() { $GLOBALS["d"] = $_GET["d"]; }
              |g(); echo $d;
              |echo $unset;
              |""".stripMargin
          ) shouldBe Set(2, 4, 7, 9)
      }
  }

  "a PHP class named by the request" should {
      "be shown as the end of its flow where all is on one line" in {
          val flows = flowsOf("named", """<?php $c = $_GET["c"]; $o = new $c; echo "made";""")
          flows.map(_.last("code").str) shouldBe List("$c.<alloc>()")
      }
  }

  "a PHP constant that names a crypto algorithm" should {
      "be shown as the start of the flow into the operation" in {
          val flows = flowsOf(
            "crypto",
            """<?php
              |$a = password_hash($_POST["p"], PASSWORD_DEFAULT);
              |$b = password_hash($a, PASSWORD_BCRYPT);
              |""".stripMargin,
            "--include-crypto"
          )
          flows.map(f => f.head("code").str -> f.last("lineNumber").num.toInt).toSet shouldBe
              Set("PASSWORD_DEFAULT" -> 2, "PASSWORD_BCRYPT" -> 3)
      }
  }
end PhpFlowEndTests
