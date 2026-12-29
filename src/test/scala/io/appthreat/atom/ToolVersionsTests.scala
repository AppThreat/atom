package io.appthreat.atom

import org.scalatest.funsuite.AnyFunSuite
import org.scalatest.matchers.should.Matchers

import java.nio.file.{Files, Path, Paths}
import java.nio.file.attribute.PosixFilePermissions
import scala.util.Properties

/** atom-parsetools and parsa are found in the layouts package managers install astgen in. The
  * scripts are shortened copies of what npm's cmd-shim and pnpm write.
  */
class ToolVersionsTests extends AnyFunSuite with Matchers:

  private def withDir[T](body: Path => T): T =
    val dir = Files.createTempDirectory("atom-versions-")
    try body(dir)
    finally
        Files.walk(dir).sorted(java.util.Comparator.reverseOrder()).forEach(p =>
            Files.deleteIfExists(p)
        )

  private def write(p: Path, text: String): Path =
    Files.createDirectories(p.getParent)
    Files.writeString(p, text)

  private def parsetools(dir: Path, version: String): Path =
    write(
      dir.resolve("package.json"),
      s"""{"name":"@appthreat/atom-parsetools","version":"$version"}"""
    )
    write(dir.resolve("astgen.js"), "")
    dir

  /** A stand-in parsa that prints what the real one does. */
  private def fakeParsa(bin: Path, version: String): Path =
    write(bin, s"#!/bin/sh\necho '$version (TypeScript 622d4f7)'\n")
    Files.setPosixFilePermissions(bin, PosixFilePermissions.fromString("rwxr-xr-x"))
    bin

  private def env(path: Path*): Map[String, String] =
      Map("PATH" -> path.mkString(java.io.File.pathSeparator))

  private def shim(at: Path, lines: String*): Path =
      write(at, lines.mkString("", "\n", "\n"))

  /** An sh shim as pnpm writes it, naming `target`. */
  private def shShim(at: Path, target: String): Path =
      shim(
        at,
        "#!/bin/sh",
        """basedir=$(dirname "$(echo "$0" | sed -e 's,\\,/,g')")""",
        s"""  exec node  "$target" "$$@""""
      )

  /** Creates a symlink, cancelling the test where the host refuses one. */
  private def symlink(link: Path, target: Path): Path =
    Files.createDirectories(link.getParent)
    try Files.createSymbolicLink(link, target)
    catch
      case e: (java.io.IOException | UnsupportedOperationException | SecurityException) =>
          cancel(s"symbolic links cannot be created here: ${e.getMessage}")

  /** A directory link as pnpm makes it: a junction on Windows, a symlink elsewhere. */
  private def linkDir(link: Path, target: Path): Unit =
    Files.createDirectories(link.getParent)
    if Properties.isWin then
      val mklink =
          new ProcessBuilder("cmd", "/c", "mklink", "/J", link.toString, target.toString)
              .redirectOutput(ProcessBuilder.Redirect.DISCARD)
              .start()
      if mklink.waitFor() != 0 then cancel("a junction cannot be created here")
    else symlink(link, target)

  private def real(p: Option[Path]): Option[Path] = p.map(_.toRealPath())

  private def realOf(p: Path): Option[Path] = Some(p.toRealPath())

  test("a global npm install on Linux: astgen links into the package, parsa is nested in it"):
    assume(!Properties.isWin)
    withDir { root =>
      val pkg = parsetools(root.resolve("lib/node_modules/@appthreat/atom-parsetools"), "2.0.0")
      val bin = Files.createDirectories(root.resolve("bin"))
      Files.createSymbolicLink(bin.resolve("astgen"), pkg.resolve("astgen.js"))
      val parsa =
          fakeParsa(pkg.resolve("node_modules/@appthreat/parsa-linux-x64/bin/parsa"), "2.0.0")
      val v = ToolVersions.current(env(bin), "Linux", "amd64")
      v.atomParsetools.map(_.version) shouldBe Some("2.0.0")
      v.parsa.map(_.version) shouldBe Some("2.0.0 (TypeScript 622d4f7)")
      v.parsa.flatMap(_.path).map(_.toRealPath()) shouldBe Some(parsa.toRealPath())
    }

  test("a local install: parsa is hoisted beside atom-parsetools"):
    assume(!Properties.isWin)
    withDir { root =>
      val nm  = root.resolve("node_modules")
      val pkg = parsetools(nm.resolve("@appthreat/atom-parsetools"), "2.0.0-rc.1")
      val bin = Files.createDirectories(nm.resolve(".bin"))
      Files.createSymbolicLink(bin.resolve("astgen"), pkg.resolve("astgen.js"))
      fakeParsa(nm.resolve("@appthreat/parsa-darwin-arm64/bin/parsa"), "2.0.0-rc.1")
      val v = ToolVersions.current(env(bin), "Mac OS X", "aarch64")
      v.parsa.map(_.version) shouldBe Some("2.0.0-rc.1 (TypeScript 622d4f7)")
    }

  test("atom-parsetools 1.x has no parsa, and ASTGEN_NATIVE_BIN names one outside the package"):
    assume(!Properties.isWin)
    withDir { root =>
      val pkg = parsetools(root.resolve("pt"), "1.10.6")
      val bin = Files.createDirectories(root.resolve("bin"))
      Files.createSymbolicLink(bin.resolve("astgen"), pkg.resolve("astgen.js"))
      val v = ToolVersions.current(env(bin), "Linux", "aarch64")
      v.atomParsetools.map(_.version) shouldBe Some("1.10.6")
      v.parsa shouldBe None
      v.lines.last should startWith("parsa not found")
      val own = fakeParsa(root.resolve("own/parsa"), "dev")
      ToolVersions.current(env(bin) + ("ASTGEN_NATIVE_BIN" -> own.toString), "Linux", "aarch64")
          .parsa.flatMap(_.path) shouldBe Some(own)
    }

  test("npm on Windows: a .cmd shim beside node_modules"):
    withDir { root =>
      val pkg  = parsetools(root.resolve("node_modules/@appthreat/atom-parsetools"), "2.0.0")
      val shim = write(root.resolve("astgen.cmd"), "@node astgen.js %*")
      ToolVersions.findAstgen(env(root), windows = true) shouldBe Some(shim)
      ToolVersions.parsetoolsDir(shim) shouldBe Some(pkg)
      val exe = write(pkg.resolve("node_modules/@appthreat/parsa-win32-arm64/bin/parsa.exe"), "")
      real(ToolVersions.findParsa(Map.empty, Some(pkg), "Windows 11", "aarch64")) shouldBe
          realOf(exe)
    }

  test("no astgen on the PATH"):
    withDir { root =>
      val v = ToolVersions.current(env(root), "Linux", "amd64")
      v.atomParsetools shouldBe None
      v.lines(2) shouldBe "atom-parsetools not found (no astgen on the PATH)"
    }

  test("a script in node_modules/.bin, for a local install"):
    withDir { root =>
      val nm  = root.resolve("node_modules")
      val pkg = parsetools(nm.resolve("@appthreat/atom-parsetools"), "2.0.0")
      val bin = nm.resolve(".bin")
      shShim(bin.resolve("astgen"), "$basedir/../@appthreat/atom-parsetools/astgen.js")
      val v = ToolVersions.current(env(bin), "Linux", "amd64")
      real(v.atomParsetools.flatMap(_.path)) shouldBe realOf(pkg)
      v.perfRecord should include("\"atomParsetools\":\"2.0.0\"")
    }

  test("a script in node_modules/.bin that names no astgen.js"):
    withDir { root =>
      val nm  = root.resolve("node_modules")
      val pkg = parsetools(nm.resolve("@appthreat/atom-parsetools"), "2.0.0")
      val own = shim(nm.resolve(".bin/astgen"), "#!/bin/sh", "exec some-launcher astgen \"$@\"")
      real(ToolVersions.parsetoolsDir(own)) shouldBe realOf(pkg)
    }

  test("pnpm global: the script holds a hashed path, in sh, cmd and PowerShell"):
    withDir { root =>
      val store = "global/v11/becfa711c42ff9344cefd7c978f71c06/node_modules"
      val pkg   = parsetools(root.resolve(store).resolve("@appthreat/atom-parsetools"), "2.0.12")
      val bin   = root.resolve("bin")
      val rel   = s"$store/@appthreat/atom-parsetools/astgen.js"
      val sh    = shShim(bin.resolve("astgen"), s"$$basedir/../$rel")
      // pnpm 12 names the shim's physical directory, and repeats the target in a comment
      val sh12 = shim(
        bin.resolve("astgen12"),
        "#!/bin/sh",
        s"""  exec "$$basedir/node"  "$$basedir_abs/../$rel" "$$@"""",
        s"# cmd-shim-target=${root.resolve(rel)}"
      )
      val win = rel.replace('/', '\\')
      val cmd = write(
        bin.resolve("astgen.cmd"),
        s"""@SETLOCAL\r\n@IF EXIST "%~dp0\\node.exe" (\r\n  "%~dp0\\node.exe"  "%~dp0\\..\\$win" %*\r\n) ELSE (\r\n  node  "%~dp0\\..\\$win" %*\r\n)\r\n"""
      )
      val ps1 = write(
        bin.resolve("astgen.ps1"),
        s"""#!/usr/bin/env pwsh\r\n  & "node$$exe"  "$$basedir/../$rel" $$args\r\n"""
      )
      Seq(sh, sh12, cmd, ps1).foreach { script =>
          real(ToolVersions.parsetoolsDir(script)) shouldBe realOf(pkg)
      }
      val v = ToolVersions.current(env(bin), "Windows 11", "amd64")
      v.atomParsetools.map(_.version) shouldBe Some("2.0.12")
    }

  test("an absolute path in a script, with either slash"):
    withDir { root =>
      val pkg    = parsetools(root.resolve("store/atom-parsetools"), "2.0.0")
      val target = pkg.resolve("astgen.js").toString
      val bin    = root.resolve("bin")
      Seq(target.replace('\\', '/'), target.replace('/', '\\')).zipWithIndex.foreach {
          case (spelled, i) =>
              val script = shShim(bin.resolve(s"astgen$i"), spelled)
              real(ToolVersions.parsetoolsDir(script)) shouldBe realOf(pkg)
      }
    }

  test("npm on Windows: the cmd and sh scripts name the package with %dp0% and $basedir_win"):
    withDir { root =>
      val pkg = parsetools(root.resolve("node_modules/@appthreat/atom-parsetools"), "2.0.0")
      // a second copy elsewhere shows that the path in the script is what is read
      val other =
          parsetools(root.resolve("prefix/node_modules/@appthreat/atom-parsetools"), "1.0.0")
      val cmd = write(
        root.resolve("astgen.cmd"),
        "@ECHO off\r\nSET dp0=%~dp0\r\n\"%_prog%\"  " +
            "\"%dp0%\\prefix\\node_modules\\@appthreat\\atom-parsetools\\astgen.js\" %*\r\n"
      )
      val sh = shShim(
        root.resolve("astgen"),
        "$basedir_win/prefix/node_modules/@appthreat/atom-parsetools/astgen.js"
      )
      real(ToolVersions.parsetoolsDir(cmd)) shouldBe realOf(other)
      real(ToolVersions.parsetoolsDir(sh)) shouldBe realOf(other)
      real(ToolVersions.parsetoolsDir(cmd)) should not be realOf(pkg)
    }

  test("a .cmd file from pnpm writes a percent sign twice"):
    withDir { root =>
      val pkg = parsetools(root.resolve("100%/atom-parsetools"), "2.0.0")
      val cmd = write(
        root.resolve("bin/astgen.cmd"),
        "@SETLOCAL\r\n@node  \"%~dp0\\..\\100%%\\atom-parsetools\\astgen.js\" %*\r\n"
      )
      real(ToolVersions.parsetoolsDir(cmd)) shouldBe realOf(pkg)
    }

  test("a hoisted workspace: .bin is in a package and the module is further up"):
    withDir { root =>
      val pkg = parsetools(root.resolve("node_modules/@appthreat/atom-parsetools"), "2.0.0")
      val script = shShim(
        root.resolve("packages/a/node_modules/.bin/astgen"),
        "$basedir/../../../../node_modules/@appthreat/atom-parsetools/astgen.js"
      )
      real(ToolVersions.parsetoolsDir(script)) shouldBe realOf(pkg)
    }

  test("a path with spaces"):
    withDir { root =>
      val base = root.resolve("Program Files/a user")
      val pkg  = parsetools(base.resolve("my store/atom-parsetools"), "2.0.0")
      val bin  = base.resolve("my bin")
      shShim(bin.resolve("astgen"), "$basedir/../my store/atom-parsetools/astgen.js")
      real(ToolVersions.current(env(bin), "Linux", "amd64").atomParsetools.flatMap(_.path)) shouldBe
          realOf(pkg)
    }

  test("a symlink to a script: its path starts at the script's own directory"):
    withDir { root =>
      val pkg = parsetools(root.resolve("home/store/atom-parsetools"), "2.0.0")
      val script =
          shShim(root.resolve("home/bin/astgen"), "$basedir/../store/atom-parsetools/astgen.js")
      val bin = root.resolve("usr/local/bin")
      symlink(bin.resolve("astgen"), script)
      real(ToolVersions.current(env(bin), "Linux", "amd64").atomParsetools.flatMap(_.path)) shouldBe
          realOf(pkg)
    }

  test("pnpm's virtual store: parsa is beside the real package, not the linked one"):
    withDir { root =>
      val nm    = root.resolve("node_modules")
      val store = nm.resolve(".pnpm/@appthreat+atom-parsetools@2.0.12/node_modules/@appthreat")
      val pkg   = parsetools(store.resolve("atom-parsetools"), "2.0.12")
      val parsa = write(store.resolve("parsa-linux-x64/bin/parsa"), "")
      linkDir(nm.resolve("@appthreat/atom-parsetools"), pkg)
      val script = shShim(
        nm.resolve(".bin/astgen"),
        "$basedir/../@appthreat/atom-parsetools/astgen.js"
      )
      val dir = ToolVersions.parsetoolsDir(script)
      real(dir) shouldBe realOf(pkg)
      real(ToolVersions.findParsa(Map.empty, dir, "Linux", "amd64")) shouldBe realOf(parsa)
    }

  test("a version manager's shim does not name the package, and the message says so"):
    withDir { root =>
      val bin = root.resolve("shims")
      val script = shim(
        bin.resolve("astgen"),
        "#!/usr/bin/env bash",
        "export ASDF_DATA_DIR=\"$HOME/.asdf\"",
        "exec asdf exec \"astgen\" \"$@\""
      )
      val v = ToolVersions.current(env(bin), "Linux", "amd64")
      v.atomParsetools shouldBe None
      v.lines(2) shouldBe
          s"atom-parsetools not found (no atom-parsetools package could be found for $script)"
    }

  test("a script's text is read in any encoding, and only its first 64 KB"):
    withDir { root =>
      val pkg  = parsetools(root.resolve("pt"), "2.0.0")
      val line = "exec node \"$basedir/../pt/astgen.js\"\n".getBytes("UTF-8")
      val bin  = Files.createDirectories(root.resolve("bin"))
      val odd  = bin.resolve("odd")
      Files.write(odd, Array[Byte](-1, -2, 0, -61, 10) ++ line)
      val large = bin.resolve("large")
      Files.write(large, new Array[Byte](64 * 1024) ++ line)
      real(ToolVersions.parsetoolsDir(odd)) shouldBe realOf(pkg)
      ToolVersions.parsetoolsDir(large) shouldBe None
    }

  test("a package that only depends on atom-parsetools is not taken for it"):
    withDir { root =>
      val app = root.resolve("app")
      write(
        app.resolve("package.json"),
        """{"name":"app","version":"1.0.0","dependencies":{"@appthreat/atom-parsetools":"2"}}"""
      )
      write(app.resolve("astgen.js"), "")
      val script = shShim(root.resolve("bin/astgen"), "$basedir/../app/astgen.js")
      ToolVersions.parsetoolsDir(script) shouldBe None
      // nor for a script that sits in such a package
      ToolVersions.parsetoolsDir(shim(app.resolve("astgen"), "#!/bin/sh")) shouldBe None
    }

  test("a script outside the scanned project that points into it is not used"):
    withDir { root =>
      val scan = root.resolve("project")
      val pkg  = parsetools(scan.resolve("node_modules/@appthreat/atom-parsetools"), "9.9.9")
      val bin  = root.resolve("bin")
      shShim(
        bin.resolve("astgen"),
        "$basedir/../project/node_modules/@appthreat/atom-parsetools/astgen.js"
      )
      def found(excluded: Seq[Path]) =
          ToolVersions.current(env(bin), "Linux", "amd64", excluded = excluded).atomParsetools
      real(found(Nil).flatMap(_.path)) shouldBe realOf(pkg)
      found(Seq(scan)) shouldBe None
      shShim(bin.resolve("astgen"), pkg.resolve("astgen.js").toString)
      found(Seq(scan)) shouldBe None
      // a .bin script that names nothing, with the module beside it inside the project
      val own = shim(scan.resolve("node_modules/.bin/astgen"), "#!/bin/sh")
      ToolVersions.parsetoolsDir(own, Seq(scan)) shouldBe None
    }

  test("a package or parsa whose real path is inside the scanned project is not used"):
    withDir { root =>
      val scan   = root.resolve("project")
      val inside = parsetools(scan.resolve("pt"), "9.9.9")
      val linked = root.resolve("linked")
      linkDir(linked, inside)
      val script = shShim(root.resolve("bin/astgen"), "$basedir/../linked/astgen.js")
      real(ToolVersions.parsetoolsDir(script)) shouldBe realOf(inside)
      ToolVersions.parsetoolsDir(script, Seq(scan)) shouldBe None

      val outside = parsetools(root.resolve("pt"), "2.0.0")
      write(scan.resolve("parsa-linux-x64/bin/parsa"), "")
      linkDir(
        outside.resolve("node_modules/@appthreat/parsa-linux-x64"),
        scan.resolve("parsa-linux-x64")
      )
      ToolVersions.findParsa(Map.empty, Some(outside), "Linux", "amd64") should not be None
      ToolVersions.findParsa(Map.empty, Some(outside), "Linux", "amd64", Seq(scan)) shouldBe None
    }

  test("a relative PATH entry, which the lookup reads as the working directory, is skipped"):
    assume(!Properties.isWin)
    withDir { root =>
      val pkg = parsetools(root.resolve("pt"), "2.0.0")
      val bin = Files.createDirectories(root.resolve("bin"))
      Files.createSymbolicLink(bin.resolve("astgen"), pkg.resolve("astgen.js"))
      val relative = Paths.get("").toAbsolutePath.relativize(bin).toString
      ToolVersions.findAstgen(Map("PATH" -> relative), windows = false) shouldBe None
      ToolVersions.findAstgen(env(bin), windows = false) shouldBe Some(bin.resolve("astgen"))
    }

  test("ASTGEN_NATIVE_BIN inside the scanned project is ignored"):
    assume(!Properties.isWin)
    withDir { root =>
      val pkg  = parsetools(root.resolve("pt"), "2.0.0")
      val bin  = Files.createDirectories(root.resolve("bin"))
      val scan = Files.createDirectories(root.resolve("project"))
      Files.createSymbolicLink(bin.resolve("astgen"), pkg.resolve("astgen.js"))
      val planted = fakeParsa(scan.resolve("parsa"), "9.9.9")
      val v = ToolVersions.current(
        env(bin) + ("ASTGEN_NATIVE_BIN" -> planted.toString),
        "Linux",
        "aarch64",
        excluded = Seq(scan)
      )
      v.atomParsetools.map(_.version) shouldBe Some("2.0.0")
      v.parsa shouldBe None
    }

  test("platform package names match astgen's"):
    ToolVersions.parsaPackage("Linux", "amd64") shouldBe Some("parsa-linux-x64")
    ToolVersions.parsaPackage("Mac OS X", "aarch64") shouldBe Some("parsa-darwin-arm64")
    ToolVersions.parsaPackage("Windows 11", "amd64") shouldBe Some("parsa-win32-x64")
    ToolVersions.parsaPackage("Linux", "riscv64") shouldBe None

  test("the perf report gets one versions record after its header"):
    withDir { root =>
      val report =
          write(root.resolve("perf.ndjson"), """{"stage":"__meta__","phase":"meta"}""" + "\n")
      val v = ToolVersions.Versions("5.0.0", "4.0.0", Some(ToolVersions.Found("2.0.0", None)), None)
      System.setProperty("chen.perf.report", report.toString)
      try ToolVersions.appendToPerfReport(v)
      finally System.clearProperty("chen.perf.report")
      val lines = Files.readAllLines(report)
      lines.size shouldBe 2
      lines.get(1) shouldBe
          """{"stage":"__versions__","phase":"meta","atom":"5.0.0","chen":"4.0.0","atomParsetools":"2.0.0","parsa":null}"""
    }

  test("atom --version prints the four versions without needing an input"):
    Atom.run(Array("--version")) shouldBe Right("Displayed versions")
end ToolVersionsTests
