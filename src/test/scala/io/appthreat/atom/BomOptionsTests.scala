package io.appthreat.atom

import better.files.File as BFile
import org.scalatest.BeforeAndAfterAll
import org.scalatest.matchers.should.Matchers
import org.scalatest.wordspec.AnyWordSpec

/** `--bom-file` and `--bom-dir`: the BOM a reachables run takes purls from, given from outside the
  * project. A given BOM replaces any the project directory holds, so a stale `bom.json` there
  * contributes nothing. The JavaScript frontend needs the external `astgen` generator, so the suite
  * cancels (not fails) without one, like [[JsCallSitesTests]].
  */
class BomOptionsTests extends AnyWordSpec with Matchers with BeforeAndAfterAll:

  private var workspace: BFile = scala.compiletime.uninitialized

  override def beforeAll(): Unit = workspace = BFile.newTemporaryDirectory("atomBomOptions")

  override def afterAll(): Unit =
      if workspace != null then workspace.delete(swallowIOExceptions = true)

  private def requireAstgen(): Unit =
      ParserTools.astgenUnavailable.foreach(reason => cancel(reason))

  private def bom(purls: String*): String =
      purls.map(p => s"""{ "type": "library", "purl": "$p" }""")
          .mkString("""{ "bomFormat": "CycloneDX", "components": [""", ", ", "] }")

  /** An express app whose request reaches `axios.get`, with a stale `bom.json` of its own. */
  private def project(name: String): BFile =
    val dir = (workspace / name).createDirectories()
    (dir / "server.ts").overwrite(
      """import express from 'express';
        |import axios from 'axios';
        |const app = express();
        |app.get('/proxy', async (req, res) => {
        |  const r = await axios.get(req.query.url as string);
        |  res.send(r.data);
        |});
        |app.listen(3000);
        |""".stripMargin
    )
    (dir / "package.json").overwrite(
      """{ "name": "p", "dependencies": { "express": "^4.21.0", "axios": "^1.7.0" } }"""
    )
    (dir / "bom.json").overwrite(bom("pkg:npm/axios@0.0.1-stale", "pkg:npm/express@0.0.1-stale"))
    dir

  private def reachables(dir: BFile, bomArgs: String*): Either[String, Set[String]] =
      slice("reachables", dir, dir, bomArgs*)

  /** Runs `command` over `input` with the atom and the slices of `dir`, and returns the purls the
    * slices file names.
    */
  private def slice(
    command: String,
    dir: BFile,
    input: BFile,
    extra: String*
  ): Either[String, Set[String]] =
    val slices = workspace / s"${dir.name}-$command.json"
    Atom.run(
      (Seq(
        command,
        "--cache",
        "none",
        "-l",
        "js",
        "-o",
        (workspace / s"${dir.name}.atom").pathAsString,
        "-s",
        slices.pathAsString
      ) ++ extra :+ input.pathAsString).toArray
    ).map(_ => Purl.findAllIn(slices.contentAsString).toSet)
  end slice

  /** The result of `body`, and what it wrote to stdout and to stderr. */
  private def capturing[A](body: => A): (A, String, String) =
    val out    = new java.io.ByteArrayOutputStream()
    val err    = new java.io.ByteArrayOutputStream()
    val result = scala.Console.withOut(out)(scala.Console.withErr(err)(body))
    (result, out.toString, err.toString)

  private val Purl = """pkg:npm/[^"\\]+""".r

  "atom reachables" should {

      "take purls from the BOM given with --bom-file, not the project's own" in {
          requireAstgen()
          val dir = project("bom-file")
          val sbom = (workspace / "reports" / "sbom-js.cdx.json").createIfNotExists(createParents =
              true
          ).overwrite(bom("pkg:npm/axios@1.7.9", "pkg:npm/express@4.21.2"))
          val purls = reachables(dir, "--bom-file", sbom.pathAsString)
          purls.isRight shouldBe true
          purls.toOption.get should contain("pkg:npm/axios@1.7.9")
          purls.toOption.get.filter(_.contains("stale")) shouldBe empty
      }

      "take purls from every BOM and VDR under --bom-dir" in {
          requireAstgen()
          val dir     = project("bom-dir")
          val reports = (workspace / "dir-reports").createDirectories()
          (reports / "depscan-js.vdr.json").overwrite(bom("pkg:npm/axios@1.7.9"))
          (reports / "depscan-risk-js.json").overwrite(bom("pkg:npm/axios@9.9.9-not-a-bom"))
          val purls = reachables(dir, "--bom-dir", reports.pathAsString)
          purls.isRight shouldBe true
          purls.toOption.get should contain("pkg:npm/axios@1.7.9")
          purls.toOption.get.filter(p => p.contains("stale") || p.contains("not-a-bom")) shouldBe
              empty
      }

      "refuse --bom-file with --bom-dir, as depscan does" in {
          val dir  = project("both")
          val file = (workspace / "both.cdx.json").overwrite(bom("pkg:npm/axios@1.7.9"))
          val result =
              reachables(dir, "--bom-file", file.pathAsString, "--bom-dir", workspace.pathAsString)
          result.left.toOption.get should include("mutually exclusive")
      }

      "refuse a --bom-dir that holds no BOM" in {
          val dir   = project("empty-dir")
          val empty = (workspace / "no-boms").createDirectories()
          reachables(dir, "--bom-dir", empty.pathAsString).left.toOption.get should include(
            "No BOM"
          )
      }
      "read a given BOM whatever its file is called" in {
          requireAstgen()
          val dir = project("any-name")
          val sbom = (workspace / "node_modules" / "deps.json").createIfNotExists(createParents =
              true
          ).overwrite(bom("pkg:npm/axios@1.7.9"))
          val purls = reachables(dir, "--bom-file", sbom.pathAsString)
          purls.map(_.filter(_.startsWith("pkg:npm/axios"))) shouldBe
              Right(Set("pkg:npm/axios@1.7.9"))
      }

      "refuse a --bom-file that is not JSON, instead of running without it" in {
          val dir = project("not-json")
          val xml = (workspace / "bom.xml").overwrite("<bom/>")
          reachables(dir, "--bom-file", xml.pathAsString).left.toOption.get should include(
            "not a CycloneDX BOM in JSON"
          )
      }

      "build a reused atom again when another BOM is given" in {
          requireAstgen()
          val dir    = project("reused")
          val first  = (workspace / "first.cdx.json").overwrite(bom("pkg:npm/axios@1.0.0"))
          val second = (workspace / "second.cdx.json").overwrite(bom("pkg:npm/axios@2.0.0"))
          reachables(dir, "--bom-file", first.pathAsString).map(
            _.contains("pkg:npm/axios@1.0.0")
          ) shouldBe Right(true)

          Seq("reachables", "data-flow", "usages", "callsites").foreach { command =>
            val (result, printed, _) = capturing(
              slice(command, dir, dir, "--reuse-atom", "--bom-file", first.pathAsString)
            )
            withClue(s"$command with the same BOM: ") {
                result.isRight shouldBe true
                (printed should not).include("built again")
            }
          }

          val (purls, printed, _) = capturing(
            slice("reachables", dir, dir, "--reuse-atom", "--bom-file", second.pathAsString)
          )
          printed should include("built again")
          purls.toOption.get should contain("pkg:npm/axios@2.0.0")
          purls.toOption.get should not contain "pkg:npm/axios@1.0.0"

          // without a BOM the reused atom is taken as it is
          slice("reachables", dir, dir, "--reuse-atom").map(
            _.contains("pkg:npm/axios@2.0.0")
          ) shouldBe Right(true)
      }

      "warn and keep the atom when the input is not the atom's source" in {
          requireAstgen()
          val dir   = project("other-input")
          val other = (workspace / "other-input-cwd").createDirectories()
          val first = (workspace / "first-other.cdx.json").overwrite(bom("pkg:npm/axios@1.0.0"))
          val next  = (workspace / "next-other.cdx.json").overwrite(bom("pkg:npm/axios@2.0.0"))
          reachables(dir, "--bom-file", first.pathAsString).isRight shouldBe true

          val (purls, _, warned) = capturing(
            slice("reachables", dir, other, "--reuse-atom", "--bom-file", next.pathAsString)
          )
          warned should include("is not used")
          warned should include("own source")
          purls.map(_.contains("pkg:npm/axios@1.0.0")) shouldBe Right(true)
      }

      "tag callsites of a reused atom with a new BOM, without building it again" in {
          requireAstgen()
          val dir = project("callsites-reuse")
          (dir / "bom.json").delete()
          slice("callsites", dir, dir).isRight shouldBe true
          val sbom  = (workspace / "callsites.cdx.json").overwrite(bom("pkg:npm/axios@3.0.0"))
          val other = (workspace / "callsites-cwd").createDirectories()

          val (purls, printed, warned) = capturing(
            slice("callsites", dir, other, "--reuse-atom", "--bom-file", sbom.pathAsString)
          )
          purls.map(_.contains("pkg:npm/axios@3.0.0")) shouldBe Right(true)
          ((printed + warned) should not).include("built again")
          (warned should not).include("is not used")

          // the BOM callsites left in the atom did not tag it, so reachables still rebuilds
          val (_, rebuilt, _) = capturing(
            slice("reachables", dir, dir, "--reuse-atom", "--bom-file", sbom.pathAsString)
          )
          rebuilt should include("built again")
      }

      "not build the atom again for an export with another BOM" in {
          requireAstgen()
          val dir   = project("export-reuse")
          val first = (workspace / "first-export.cdx.json").overwrite(bom("pkg:npm/axios@1.0.0"))
          val next  = (workspace / "next-export.cdx.json").overwrite(bom("pkg:npm/axios@2.0.0"))
          reachables(dir, "--bom-file", first.pathAsString).isRight shouldBe true

          // the default input is the current directory, which is not the atom's source
          val (result, printed, _) = capturing(
            Atom.run(Array(
              "export",
              "-l",
              "js",
              "-o",
              (workspace / "export-reuse.atom").pathAsString,
              "--export-dir",
              (workspace / "export-out").pathAsString,
              "--bom-file",
              next.pathAsString,
              dir.pathAsString
            ))
          )
          result.isRight shouldBe true
          (printed should not).include("built again")
          slice("reachables", dir, dir, "--reuse-atom").map(
            _.contains("pkg:npm/axios@1.0.0")
          ) shouldBe Right(true)
      }
  }
end BomOptionsTests
