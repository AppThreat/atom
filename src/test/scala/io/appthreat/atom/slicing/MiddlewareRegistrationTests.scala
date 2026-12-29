package io.appthreat.atom.slicing

import better.files.File as BFile
import io.appthreat.atom.{Atom, ParserTools}
import org.scalatest.BeforeAndAfterAll
import org.scalatest.matchers.should.Matchers
import org.scalatest.wordspec.AnyWordSpec

/** A middleware that an application registers has one reachables entry, which is the registration
  * itself, with the package that the BOM of the project gives it.
  */
class MiddlewareRegistrationTests extends AnyWordSpec with Matchers with BeforeAndAfterAll:

  private var workspace: BFile = scala.compiletime.uninitialized

  override def beforeAll(): Unit =
      workspace = BFile.newTemporaryDirectory("atomMiddleware")

  override def afterAll(): Unit =
      if workspace != null then workspace.delete(swallowIOExceptions = true)

  private def component(name: String, version: String): String =
      s"""{"type":"library","name":"$name","version":"$version",
         |"purl":"pkg:npm/$name@$version","bom-ref":"pkg:npm/$name@$version"}""".stripMargin

  "reachables" should {
      "report each registered middleware that names a package, in the order of the source" in {
          ParserTools.astgenUnavailable.foreach(reason => cancel(reason))
          val projectDir = (workspace / "app").createDirectories()
          (projectDir / "server.js").write(
            """const cors = require('cors');
              |const helmet = require('helmet');
              |const morgan = require('morgan');
              |const unlisted = require('unlisted');
              |const local = require('./local');
              |const app = require('express')();
              |app.use(morgan('dev'));
              |app.use(helmet());
              |app.use(cors);
              |app.use(unlisted());
              |app.use(local());
              |""".stripMargin
          )
          (projectDir / "local.js").write("module.exports = () => (req, res, next) => next();\n")
          (projectDir / "package.json").write(
            """{"name":"app","dependencies":{"cors":"2.8.5","express":"4.21.0","helmet":"8.0.0",
              |"morgan":"1.10.0","unlisted":"1.0.0"}}""".stripMargin
          )
          // `unlisted` is no component, so its registration names no package
          val components = Seq(
            "cors"    -> "2.8.5",
            "express" -> "4.21.0",
            "helmet"  -> "8.0.0",
            "morgan"  -> "1.10.0"
          ).map(component)
          val bom = (workspace / "bom.json").write(
            s"""{"bomFormat":"CycloneDX","specVersion":"1.6","version":1,
               |"components":[${components.mkString(",")}]}""".stripMargin
          )
          val slice = workspace / "slices.json"
          Atom.run(Array(
            "reachables",
            "--cache",
            "none",
            "-l",
            "javascript",
            "--bom-file",
            bom.pathAsString,
            "-o",
            (workspace / "app.atom").pathAsString,
            "-s",
            slice.pathAsString,
            projectDir.pathAsString
          )).isRight shouldBe true

          val entries = ujson.read(slice.contentAsString).arr.toSeq
              .filter(_("flows").arr.exists(_("tags").str.contains("framework-middleware")))
          entries.map(_("flows").arr.size) shouldBe Seq(1, 1, 1)
          entries.map(_("flows")(0)("code").str) shouldBe
              Seq("morgan('dev')", "helmet()", "app.use(cors)")
          entries.map(_("purls").arr.map(_.str).toList) shouldBe Seq(
            List("pkg:npm/morgan@1.10.0"),
            List("pkg:npm/helmet@8.0.0"),
            List("pkg:npm/cors@2.8.5")
          )
          entries.map(_("flows")(0)("lineNumber").num.toInt) shouldBe Seq(7, 8, 9)
      }
  }
end MiddlewareRegistrationTests
