package io.appthreat.atom

import better.files.File
import io.appthreat.atom.nativeimage.{ClassIndex, NativeImageMetadata}
import io.circe.Json
import io.circe.parser.parse
import org.scalatest.funsuite.AnyFunSuite
import org.scalatest.matchers.should.Matchers

import java.nio.file.Paths
import java.util.zip.ZipFile
import scala.jdk.CollectionConverters.*
import scala.util.Using

/** A native image reflects only on what its reachability metadata names. A frontend that looks a
  * class or a getter up by name and finds it missing throws in the native binary alone, and the
  * frontend then drops the whole file it was converting: the JVM build keeps the file, the native
  * one writes no slice for it. Every name the frontends look up this way must be registered.
  */
class NativeImageReflectionTests extends AnyFunSuite with Matchers:

  private val metadataDir = File("src/main/resources/META-INF/native-image")

  private def jsonOf(file: File): Json =
      parse(file.contentAsString).fold(e => fail(s"$file is not valid JSON: $e"), identity)

  private def reflectionOf(file: File): List[Json] =
      jsonOf(file).hcursor.downField("reflection").as[List[Json]].fold(
        e => fail(e.toString),
        identity
      )

  /** The reflection entries of the metadata files, by type name: the traced
    * `reachability-metadata.json`, the generated file next to it (see
    * `NativeImageMetadata.RegenerateCommand`) and the legacy `reflect-config.json` (`name`), which
    * native-image reads as well. Some lookups are registered only in the legacy file.
    */
  private val entries: Map[String, List[Json]] =
    val current =
        (reflectionOf(metadataDir / "reachability-metadata.json") ++
            reflectionOf(File(NativeImageMetadata.GeneratedFile)))
            .flatMap(e => e.hcursor.downField("type").as[String].toOption.map(_ -> e))
    val legacy = jsonOf(metadataDir / "reflect-config.json").as[List[Json]]
        .fold(e => fail(e.toString), identity)
        .flatMap(e => e.hcursor.downField("name").as[String].toOption.map(_ -> e))
    (current ++ legacy).groupMap(_._1)(_._2)

  /** The classes of the jar (or directory) that holds `cls`, as binary names. */
  private def classNames(cls: Class[?]): List[String] =
    val location = Paths.get(cls.getProtectionDomain.getCodeSource.getLocation.toURI)
    val files =
        if location.toString.endsWith(".jar") then
          Using.resource(ZipFile(location.toFile)) { zip =>
              zip.entries.asScala.map(_.getName).toList
          }
        else
          // relativize gives the platform's separator; a zip entry name always uses '/'
          val root = File(location)
          root.listRecursively.filter(_.isRegularFile)
              .map(f => root.path.relativize(f.path).iterator.asScala.mkString("/")).toList
    files.filter(_.endsWith(".class")).map(_.stripSuffix(".class").replace('/', '.'))

  private def flag(entry: Json, name: String): Boolean =
      entry.hcursor.downField(name).as[Boolean].toOption.contains(true)

  private def names(entry: Json, member: String): List[String] =
      entry.hcursor.downField(member).as[List[Json]].toOption.getOrElse(Nil)
          .flatMap(_.hcursor.downField("name").as[String].toOption)

  private def registersField(typeName: String, field: String): Boolean =
      entries.getOrElse(typeName, Nil).exists(e =>
          names(e, "fields").contains(field) || flag(e, "allDeclaredFields") ||
              flag(e, "allPublicFields")
      )

  private def registersMethod(typeName: String, method: String): Boolean =
      entries.getOrElse(typeName, Nil).exists(e =>
          names(e, "methods").contains(method) || flag(e, "allDeclaredMethods") ||
              flag(e, "allPublicMethods")
      )

  /** `Class.getMethod` finds inherited public methods as well, so only `allPublicMethods` covers
    * every getter a node class answers to. The legacy `queryAllPublicMethods` lets the method be
    * found but not invoked.
    */
  private def registersPublicMethods(typeName: String): Boolean =
      entries.getOrElse(typeName, Nil).exists(flag(_, "allPublicMethods"))

  private def registersDeclaredFields(typeName: String): Boolean =
      entries.getOrElse(typeName, Nil).exists(flag(_, "allDeclaredFields"))

  /** The class in `cls`'s hierarchy that actually declares `fieldName`, matching how JavaParser's
    * `PropertyMetaModel.getValue` looks fields up via `Class.getDeclaredFields`.
    */
  private def declaringClassOfField(cls: Class[?], fieldName: String): Option[Class[?]] =
    var cur: Class[?] = cls
    while cur != null do
      if cur.getDeclaredFields.exists(_.getName == fieldName) then return Some(cur)
      cur = cur.getSuperclass
    None

  private lazy val index: ClassIndex =
      ClassIndex.build(NativeImageMetadata.classpathFromProperty())

  test("the generated metadata is what the rules select from the runtime classpath"):
    val expected = NativeImageMetadata.renderGenerated(index)
    val actual   = File(NativeImageMetadata.GeneratedFile).contentAsString
    withClue(
      s"${NativeImageMetadata.GeneratedFile} is out of date with the runtime classpath. " +
          s"Regenerate it with: ${NativeImageMetadata.RegenerateCommand}\n"
    ):
      actual shouldBe expected

  test("the traced metadata holds nothing that the generated metadata already covers"):
    val traced = File(NativeImageMetadata.TracedFile).contentAsString
    val pruned =
        NativeImageMetadata.renderPruned(traced, NativeImageMetadata.generatedEntries(index), index)
    withClue(
      s"${NativeImageMetadata.TracedFile} repeats generated entries, as a new trace does. " +
          s"Prune it with: ${NativeImageMetadata.RegenerateCommand}\n"
    ):
      traced shouldBe pruned

  test("the packages the generator treats as build-time initialized are the ones build.sbt names"):
    val build = File("build.sbt").contentAsString
    NativeImageMetadata.BuildTimeInitialized.foreach(p =>
        build should include(s"--initialize-at-build-time=$p*")
    )

  test("every metadata rule still selects classes"):
    // A library upgrade that renames a package or a root class would otherwise empty a rule
    // silently, and the image would lose the registration without any test failing
    val emptyRules = NativeImageMetadata.rules.filter(_.entries(index).isEmpty).map(r =>
        s"${r.library}: ${r.evidence.take(60)}"
    )
    emptyRules shouldBe empty

  test("every Babel node of jssrc2cpg is registered with its MODULE$ field"):
    // BabelAst.fromString turns each astgen node type into its object with Class.forName and a
    // read of MODULE$, so an unregistered node type (a dotted type name, a type alias, a tuple
    // type) loses the file it occurs in
    val nodes = classNames(io.appthreat.jssrc2cpg.Main.getClass)
        .filter(_.matches("""io\.appthreat\.jssrc2cpg\.parser\.BabelAst\$\w+\$"""))
    nodes should contain("io.appthreat.jssrc2cpg.parser.BabelAst$TSQualifiedName$")
    nodes.filterNot(registersField(_, "MODULE$")) shouldBe empty

  test("every JavaParser AST node is registered with its public methods and declared fields"):
    // A change to a parsed compilation unit (the members javasrc2cpg adds for Lombok) is replayed
    // by the lexical-preserving printer, which reads each property of the changed nodes through
    // its getter (ObservableProperty.getRawValue). Separately, JavaParser's PropertyMetaModel
    // reads NodeList fields through Class.getDeclaredFields during lexical preservation setup and
    // language-level validation (atom#436).
    val nodeClass = classOf[com.github.javaparser.ast.Node]
    val loader    = nodeClass.getClassLoader
    val nodes = classNames(nodeClass)
        .filter(n => n.startsWith("com.github.javaparser.ast.") && !n.contains('$'))
        .filter(n => nodeClass.isAssignableFrom(Class.forName(n, false, loader)))
    nodes should contain("com.github.javaparser.ast.body.ClassOrInterfaceDeclaration")
    nodes should contain("com.github.javaparser.ast.body.CompactConstructorDeclaration")
    nodes.filterNot(registersPublicMethods) shouldBe empty
    nodes.filterNot(registersDeclaredFields) shouldBe empty

  test("every JavaParserMetaModel NodeList field's declaring class registers allDeclaredFields"):
    val missing =
        for
          nm <- com.github.javaparser.metamodel.JavaParserMetaModel.getNodeMetaModels.asScala.toList
          pm <- nm.getAllPropertyMetaModels.asScala if pm.isNodeList
          declaring <- declaringClassOfField(nm.getType, pm.getName)
          if !registersDeclaredFields(declaring.getName)
        yield s"${declaring.getName}.${pm.getName}"
    missing.distinct shouldBe empty

  test("the other members chen looks up by name are registered"):
    // UnicodeSkeleton (x2cpg) reaches java.text.Normalizer through Class.forName, getField and
    // getMethod. CdtLogging (c2cpg) writes the private Plugin.bundle field so that CDT's plugin has
    // a bundle outside OSGi. Both are registered only in the legacy reflect-config.json.
    registersMethod("java.text.Normalizer", "normalize") shouldBe true
    registersField("java.text.Normalizer$Form", "NFD") shouldBe true
    registersField("org.eclipse.core.runtime.Plugin", "bundle") shouldBe true
    // the members still exist under these names
    val form = Class.forName("java.text.Normalizer$Form")
    noException should be thrownBy form.getField("NFD")
    noException should be thrownBy
        Class.forName("java.text.Normalizer").getMethod("normalize", classOf[CharSequence], form)
    noException should be thrownBy
        classOf[org.eclipse.core.runtime.Plugin].getDeclaredField("bundle")

  test("every Eclipse message class is registered with its fields and has its texts in the image"):
    // The initializer of such a class writes its static fields by reflection. CDT reaches one when
    // it reports a problem of a C++ file, for example in <iostream> of macOS
    val messages = index.subtypesOf(NativeImageMetadata.NlsRoot).map(_.name)
        .filterNot(_ == NativeImageMetadata.NlsRoot)
    messages should contain("org.eclipse.core.internal.runtime.CommonMessages")
    messages.filterNot(registersDeclaredFields) shouldBe empty
    NativeImageMetadata.messageFiles(index) should contain(
      "org/eclipse/core/internal/runtime/commonMessages.properties"
    )

  test("pruning keeps a traced entry unless a generated entry applies under the same condition"):
    import io.appthreat.atom.nativeimage.Entry
    val traced = Entry("a.B", fields = Set("x"))
    NativeImageMetadata.covers(
      List(Entry("a.B", Some("a.B"), Set("allDeclaredFields"))),
      traced
    ) shouldBe
        false
    NativeImageMetadata.covers(List(Entry("a.B", None, Set("allDeclaredFields"))), traced) shouldBe
        true
    val conditioned = traced.copy(condition = Some("a.C"))
    NativeImageMetadata.covers(
      List(Entry("a.B", Some("a.C"), fields = Set("x"))),
      conditioned
    ) shouldBe true
    NativeImageMetadata.covers(List(Entry("a.B", None, fields = Set("y"))), traced) shouldBe false

  test("a traced class that the classpath no longer holds is pruned, a JDK or array type is not"):
    NativeImageMetadata.isGone("org.h2.store.fs.FilePathDisk", index) shouldBe true
    NativeImageMetadata.isGone("org.h2.store.fs.FilePath", index) shouldBe false
    NativeImageMetadata.isGone("java.lang.String", index) shouldBe false
    NativeImageMetadata.isGone("org.h2.store.fs.FilePath[]", index) shouldBe false
    NativeImageMetadata.isGone("com.example.NotOnTheClasspath", index) shouldBe false

  test("classes found by Class.forName depend on the class that looks them up"):
    val generated = NativeImageMetadata.generatedEntries(index)
    val disk      = generated.filter(_.typeName == "org.h2.store.fs.disk.FilePathDisk")
    disk.map(_.condition) shouldBe List(Some("org.h2.store.fs.FilePath"))
end NativeImageReflectionTests
