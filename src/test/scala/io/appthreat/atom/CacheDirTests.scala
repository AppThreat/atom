package io.appthreat.atom

import better.files.File
import io.appthreat.x2cpg.passes.frontend.CacheControl
import org.scalatest.BeforeAndAfterEach
import org.scalatest.matchers.should.Matchers
import org.scalatest.wordspec.AnyWordSpec

/** `--cache-dir` holds what every frontend caches, and nothing is written below the input. */
class CacheDirTests extends AnyWordSpec with Matchers with BeforeAndAfterEach:

  private var workspace: File = scala.compiletime.uninitialized

  /** Other suites in this forked JVM pass `--cache none`, which stays set for later runs. */
  private def allCachesOn(): Unit =
    Seq("", ".ast", ".cpg", ".astgen", ".summary")
        .foreach(kind => System.clearProperty(s"chen.cache.disabled$kind"))
    CacheControl.enableAll()

  override def beforeEach(): Unit =
    allCachesOn()
    workspace = File.newTemporaryDirectory("atomCacheDir")

  override def afterEach(): Unit =
    allCachesOn()
    if workspace != null then workspace.delete(swallowIOExceptions = true)

  /** Runs `reachables` over one file and returns the project and the cache directory, whose parent
    * does not exist before the run.
    */
  private def run(
    language: String,
    fileName: String,
    code: String,
    extra: String*
  ): (File, File) =
    val project = (workspace / "project").createDirectories()
    (project / fileName).write(code)
    val out   = (workspace / "out").createDirectories()
    val cache = workspace / "not" / "there" / "cache"
    val args = Seq("reachables", "-l", language, "--cache-dir", cache.pathAsString) ++ extra ++
        Seq(
          "-o",
          (out / "app.atom").pathAsString,
          "-s",
          (out / "slices.json").pathAsString,
          project.pathAsString
        )
    val result = Atom.run(args.toArray)
    withClue(s"$result: ")(result.isRight shouldBe true)
    (project, cache)
  end run

  private def filesIn(dir: File): Seq[File] =
      if dir.exists then dir.listRecursively.filter(_.isRegularFile).toSeq else Nil

  private def shouldCacheOutsideTheInput(language: String, fileName: String, code: String): Unit =
    val (project, cache) = run(language, fileName, code)
    filesIn(cache) should not be empty
    (project / ".chen").exists shouldBe false
    filesIn(project).map(_.name) shouldBe Seq(fileName)

  "--cache-dir" should {

      "hold the JavaScript caches" in {
          ParserTools.astgenUnavailable.foreach(reason => cancel(reason))
          shouldCacheOutsideTheInput("javascript", "app.js", "console.log(process.argv[2]);\n")
      }

      "hold the TypeScript caches" in {
          ParserTools.astgenUnavailable.foreach(reason => cancel(reason))
          shouldCacheOutsideTheInput("typescript", "app.ts", "const n: number = 1;\nprint(n);\n")
      }

      "hold the Ruby cache" in {
          ParserTools.rubyUnavailable.foreach(reason => cancel(reason))
          shouldCacheOutsideTheInput("ruby", "app.rb", "puts ARGV[0]\n")
      }

      "hold the PHP cache" in {
          ParserTools.phpUnavailable.foreach(reason => cancel(reason))
          shouldCacheOutsideTheInput("php", "app.php", "<?php echo $_GET['a'];\n")
      }

      "hold the Python cache" in
          shouldCacheOutsideTheInput("python", "app.py", "import os\nprint(os.getcwd())\n")

      "hold the C cache" in
          shouldCacheOutsideTheInput("c", "main.c", "int main(void) { return 0; }\n")

      "hold the flow summaries, which otherwise go beside the slices" in {
          // a project with source files gets its summaries as tags and writes no file
          val (_, cache)           = run("python", "requirements.txt", "requests==2.0\n")
          def summaries(dir: File) = filesIn(dir).map(_.name).filter(_.startsWith("flowsummary-"))
          summaries(cache) should have size 1
          summaries(workspace / "out") shouldBe empty
      }

      "hold no flow summaries with --cache no-summary" in {
          val (_, cache) =
              run("python", "requirements.txt", "requests==2.0\n", "--cache", "no-summary")
          filesIn(cache).map(_.name).filter(_.startsWith("flowsummary-")) shouldBe empty
          filesIn(workspace / "out").map(_.name)
              .filter(_.startsWith("flowsummary-")) shouldBe empty
      }

      "not be created when the caches are off" in {
          // what `--cache none` does at startup: this JVM has read that switch already
          CacheControl.disableAll()
          val (project, cache) = run("python", "app.py", "print(1)\n")
          cache.exists shouldBe false
          (project / ".chen").exists shouldBe false
      }
  }
end CacheDirTests
