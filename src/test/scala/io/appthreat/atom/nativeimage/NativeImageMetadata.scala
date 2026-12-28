package io.appthreat.atom.nativeimage

import io.circe.{Json, JsonObject, Printer}
import io.circe.parser.parse

import java.nio.file.{Files, Path, Paths}
import scala.jdk.CollectionConverters.*

/** One `reflection` entry of a `reachability-metadata.json`. `condition` is the type whose
  * initialization makes the entry apply, so a registration for a class of a library atom never
  * reaches costs nothing in the image.
  */
final case class Entry(
  typeName: String,
  condition: Option[String] = None,
  flags: Set[String] = Set.empty,
  fields: Set[String] = Set.empty,
  methods: Set[(String, List[String])] = Set.empty
):
  def merge(o: Entry): Entry =
      copy(flags = flags ++ o.flags, fields = fields ++ o.fields, methods = methods ++ o.methods)

  def toJson: Json =
    val parts = List(
      condition.map(c => "condition" -> Json.obj("typeReached" -> Json.fromString(c))),
      Some("type" -> Json.fromString(typeName))
    ).flatten ++ Entry.FlagOrder.filter(flags).map(_ -> Json.True) ++
        Option.when(fields.nonEmpty)(
          "fields" -> Json.fromValues(fields.toList.sorted.map(f =>
              Json.obj("name" -> Json.fromString(f))
          ))
        ) ++ Option.when(methods.nonEmpty)(
          "methods" -> Json.fromValues(methods.toList.sortBy(m => (m._1, m._2.mkString(","))).map {
              (n, ps) =>
                  Json.obj(
                    "name"           -> Json.fromString(n),
                    "parameterTypes" -> Json.fromValues(ps.map(Json.fromString))
                  )
          })
        )
    Json.fromJsonObject(JsonObject.fromIterable(parts))
end Entry

object Entry:
  val FlagOrder: List[String] = List(
    "allDeclaredConstructors",
    "allPublicConstructors",
    "allDeclaredMethods",
    "allPublicMethods",
    "allDeclaredFields",
    "allPublicFields"
  )
  private val Known = FlagOrder.toSet ++ Set("type", "condition", "fields", "methods")

  /** The entry of a traced `reflection` array, or None for the shapes the generator leaves alone:
    * proxies, JNI entries and anything with a key it does not know.
    */
  def fromJson(json: Json): Option[Entry] =
    val c = json.hcursor
    for
      obj  <- json.asObject
      name <- c.get[String]("type").toOption
      if obj.keys.forall(Known)
    yield Entry(
      name,
      c.downField("condition").get[String]("typeReached").toOption,
      FlagOrder.filter(f => c.get[Boolean](f).contains(true)).toSet,
      c.downField("fields").as[List[Json]].toOption.getOrElse(Nil)
          .flatMap(_.hcursor.get[String]("name").toOption).toSet,
      c.downField("methods").as[List[Json]].toOption.getOrElse(Nil).flatMap(m =>
          m.hcursor.get[String]("name").toOption.map(n =>
              n -> m.hcursor.get[List[String]]("parameterTypes").getOrElse(Nil)
          )
      ).toSet
    )
end Entry

/** Which classes of the classpath need what, and why. Each rule names the library code that reaches
  * a class by name or by member name, so the rule can be checked against an upgrade.
  */
sealed trait Rule:
  def library: String
  def evidence: String
  def entries(index: ClassIndex): List[Entry]

/** Every class below `root`, found from the class hierarchy. `concreteFlags` apply only to classes
  * that can be instantiated. With `conditional` the entry applies once the class itself has been
  * initialized, which suits a lookup on an instance or inside the class's own initializer.
  * `reachedBy` names the class that looks the selected classes up by name instead: a class that
  * `Class.forName` finds has not been reached at the moment of the lookup, so the registration has
  * to depend on the class that does the looking.
  */
final case class SubtypeRule(
  library: String,
  evidence: String,
  root: String,
  flags: Set[String],
  concreteFlags: Set[String] = Set.empty,
  fields: Set[String] = Set.empty,
  packagePrefix: String = "",
  conditional: Boolean = false,
  reachedBy: Option[String] = None
) extends Rule:
  def entries(index: ClassIndex): List[Entry] =
      index.subtypesOf(root).filter(_.name.startsWith(packagePrefix)).map { c =>
        val concrete = !c.isInterface && !c.isAbstract
        Entry(
          c.name,
          reachedBy.orElse(Option.when(conditional)(c.name)),
          flags ++ (if concrete then concreteFlags else Set.empty),
          fields.filter(c.fields)
        )
      }
end SubtypeRule

/** Every class whose name matches `pattern`, for code that builds a class name from data. */
final case class NamePatternRule(
  library: String,
  evidence: String,
  pattern: String,
  fields: Set[String]
) extends Rule:
  def entries(index: ClassIndex): List[Entry] =
      index.classes.keys.toList.filter(_.matches(pattern)).map(n => Entry(n, fields = fields))

/** The providers listed in `META-INF/services/<service>`. */
final case class ServiceRule(library: String, evidence: String, service: String) extends Rule:
  def entries(index: ClassIndex): List[Entry] =
      index.services.getOrElse(service, Nil).filter(index.classes.contains).map(p =>
          Entry(p, flags = Set("allDeclaredConstructors"))
      )

/** The lazy val fields and the loaded classes that bytecode names with constants, for the classes
  * that exist. A class that has its lazy val offsets read at run time needs each lazy val field
  * registered, or `Unsafe.objectFieldOffset` fails when the class is initialized.
  */
case object ConstantMemberRule extends Rule:
  val library = "scala-library, cats, circe, better-files and every other Scala 3 jar"
  val evidence =
      "scala.runtime.LazyVals.getOffsetStatic(classOf[T].getDeclaredField(\"x$lzy1\")) reads the " +
          "offset of each lazy val and needs the field; TrieMap and similar classes use " +
          "AtomicReferenceFieldUpdater and VarHandle lookups with constant names; " +
          "Delombok.$anonfun$3 loads lombok.launch.Main with Class.forName"

  def entries(index: ClassIndex): List[Entry] =
      index.sites.filterNot(s => NativeImageMetadata.initializedAtBuildTime(s.owner)).flatMap { s =>
          s.kind match
            case "field" =>
                index.classes.get(s.owner).filter(_.fields(s.member)).map(c =>
                    Entry(c.name, Some(s.caller), fields = Set(s.member))
                )
            case _ =>
                Option.when(index.classes.contains(s.owner))(Entry(s.owner, Some(s.caller)))
      }

object NativeImageMetadata:

  val GeneratedFile: Path = Paths.get(
    "src/main/resources/META-INF/native-image/io.appthreat/atom-generated/reachability-metadata.json"
  )
  val TracedFile: Path =
      Paths.get("src/main/resources/META-INF/native-image/reachability-metadata.json")

  /** The packages that `graalVMNativeImageOptions` in build.sbt initializes at build time. A class
    * initialized there reads its lazy val offsets in the image builder, where reflection needs no
    * registration, and registering its fields would only keep the large chen classes' members.
    */
  val BuildTimeInitialized: List[String] = List("io.appthreat.")

  def initializedAtBuildTime(className: String): Boolean =
      BuildTimeInitialized.exists(className.startsWith)

  /** The command that rewrites the generated file and prunes the traced one. */
  val RegenerateCommand =
      "sbt \"Test / runMain io.appthreat.atom.nativeimage.GenerateNativeMetadata\""

  /** Resources of the chen jars that are test data or a logging setup that the image never reads.
    */
  private val NotBundled = Set("symlink-to-main.c", "callsites/gen-ruby-builtins.rb", "log4j2.xml")
  private val NotBundledPrefixes = List("testcode/", "symlink-to-testcode/")

  /** The parent of the Eclipse classes that hold translated messages. */
  val NlsRoot = "org.eclipse.osgi.util.NLS"

  val rules: List[Rule] = List(
    SubtypeRule(
      "javaparser-core",
      "PropertyMetaModel.getValue reads NodeList fields with Class.getDeclaredFields and Field.get " +
          "(LexicalPreservingPrinter setup and the language level validators); " +
          "ObservableProperty.getRawValue and hasMethod call Class.getMethod with a getter name; " +
          "LexicalPreservingPrinter.findNodeListName calls Class.getMethods (atom#436). " +
          "BaseNodeMetaModel.construct reflects on constructors, but nothing in javaparser-core " +
          "or in the frontends calls it, so constructors are not registered",
      "com.github.javaparser.ast.Node",
      flags = Set("allDeclaredFields", "allPublicMethods"),
      packagePrefix = "com.github.javaparser.ast."
    ),
    NamePatternRule(
      "jssrc2cpg (chen)",
      "BabelAst$.fromString turns each astgen node type into its object with Class.forName and " +
          "reads MODULE$ with Class.getField and Field.get",
      """io\.appthreat\.jssrc2cpg\.parser\.BabelAst\$\w+\$""",
      Set("MODULE$")
    ),
    SubtypeRule(
      "scala-library",
      "Enumeration.populateNameMap names a Value that was created without a name from the " +
          "fields (Class.getDeclaredFields) and methods (Class.getMethods) of the enumeration",
      "scala.Enumeration",
      flags = Set("allDeclaredFields", "allPublicMethods"),
      conditional = true
    ),
    SubtypeRule(
      "h2-mvstore (overflowdb on-disk storage)",
      "FilePath.<clinit> loads the file systems from a list of class names with Class.forName " +
          "and getDeclaredConstructor().newInstance()",
      "org.h2.store.fs.FilePath",
      flags = Set.empty,
      concreteFlags = Set("allDeclaredConstructors"),
      reachedBy = Some("org.h2.store.fs.FilePath")
    ),
    SubtypeRule(
      "h2-mvstore (overflowdb on-disk storage)",
      "MetaType.read restores a data type from its class name with Class.forName, then reads " +
          "its INSTANCE field or calls its constructor",
      "org.h2.mvstore.type.DataType",
      flags = Set("allDeclaredFields"),
      concreteFlags = Set("allDeclaredConstructors"),
      reachedBy = Some("org.h2.mvstore.type.MetaType")
    ),
    SubtypeRule(
      "org.eclipse.osgi and the Eclipse jars of c2cpg (chen)",
      "NLS.initializeMessages, called by the initializer of a message class, writes each static " +
          "field with Field.set. A field that is not registered ends the initializer with an " +
          "error, and c2cpg then leaves out the C++ file that it was parsing",
      NlsRoot,
      flags = Set("allDeclaredFields"),
      conditional = true
    ),
    ServiceRule(
      "slf4j-api",
      "LoggerFactory.getServiceLoader loads the SLF4JServiceProvider that is on the classpath",
      "org.slf4j.spi.SLF4JServiceProvider"
    ),
    ServiceRule(
      "org.eclipse.osgi, c2cpg (chen)",
      "FrameworkUtil loads the FrameworkUtilHelper that tells OSGi code which bundle a class " +
          "belongs to; chen ships CdtBundleLocator for it",
      "org.osgi.framework.connect.FrameworkUtilHelper"
    ),
    ConstantMemberRule
  )

  /** The entries the rules select for the classpath, merged per type and condition and sorted. */
  def generatedEntries(index: ClassIndex): List[Entry] =
      rules.flatMap(_.entries(index)).groupBy(e => (e.typeName, e.condition))
          .values.map(_.reduce(_.merge(_))).toList.sortBy(e =>
              (e.typeName, e.condition.getOrElse(""))
          )

  /** The property files with the texts of the Eclipse message classes, which lie beside them.
    * Without its text a message says "NLS missing message".
    */
  def messageFiles(index: ClassIndex): List[String] =
    val folders = index.subtypesOf(NlsRoot).filterNot(_.name == NlsRoot).map(c =>
        c.name.substring(0, c.name.lastIndexOf('.')).replace('.', '/')
    ).toSet
    index.properties.toList.filter(f => folders(f.substring(0, f.lastIndexOf('/').max(0))))

  /** The resource files the chen and atom jars bundle, which the frontends read by name, and the
    * texts of the Eclipse messages.
    */
  def generatedResources(index: ClassIndex): List[String] =
      (index.resources.keys.toList.filterNot(r =>
          NotBundled(r) || NotBundledPrefixes.exists(r.startsWith)
      ) ++ messageFiles(index)).distinct.sorted

  private val printer = Printer.spaces2

  def renderGenerated(index: ClassIndex): String =
    val doc = Json.obj(
      "reflection" -> Json.fromValues(generatedEntries(index).map(_.toJson)),
      "resources" -> Json.fromValues(generatedResources(index).map(r =>
          Json.obj("glob" -> Json.fromString(r))
      ))
    )
    printer.print(doc) + "\n"

  /** The traced file without the entries that the generated ones cover, so a trace that records
    * them again cannot make the two files disagree, and without the entries for classes that no
    * longer exist.
    */
  def renderPruned(traced: String, generated: List[Entry], index: ClassIndex): String =
    val byType = generated.groupBy(_.typeName)
    val doc    = parse(traced).fold(e => throw IllegalStateException(e.toString), identity)
    val kept = doc.hcursor.downField("reflection").as[List[Json]].getOrElse(Nil).filterNot { e =>
        Entry.fromJson(e).exists(t =>
            covers(byType.getOrElse(t.typeName, Nil), t) || isGone(t.typeName, index)
        )
    }
    val out = doc.asObject.get.add("reflection", Json.fromValues(kept))
    printer.print(Json.fromJsonObject(out)) + "\n"

  /** Whether the generated entries of one type already grant everything the traced one does. Only
    * generated entries that apply whenever the traced one applies count: an unconditional entry, or
    * one with the same condition. A traced entry without a condition is not covered by a generated
    * entry that waits for its own type to be reached, since a lookup by name happens before that.
    */
  def covers(generated: List[Entry], traced: Entry): Boolean =
    val applicable = generated.filter(g => g.condition.isEmpty || g.condition == traced.condition)
    coversMembers(applicable, traced)

  private def coversMembers(generated: List[Entry], traced: Entry): Boolean =
    val flags  = generated.flatMap(_.flags).toSet
    val fields = generated.flatMap(_.fields).toSet
    val meths  = generated.flatMap(_.methods).toSet
    def methodOk(m: (String, List[String])) =
        meths(m) || flags("allDeclaredMethods") || flags("allPublicMethods") ||
            (m._1 == "<init>" && (flags("allDeclaredConstructors") || flags(
              "allPublicConstructors"
            )))
    generated.nonEmpty && traced.flags.forall(flags) &&
    traced.fields.forall(f => fields(f) || flags("allDeclaredFields")) &&
    traced.methods.forall(methodOk)

  /** A traced class that is neither on the runtime classpath nor in the JDK, in a package that the
    * classpath defines, so a renamed or removed class of a library atom ships, such as an anonymous
    * class that a refactoring dropped. Array types, JDK classes and classes of packages the
    * classpath does not hold are left alone.
    */
  def isGone(typeName: String, index: ClassIndex): Boolean =
    val pkg = typeName.lastIndexOf('.') match
      case -1 => ""
      case i  => typeName.substring(0, i)
    !typeName.contains('[') && pkg.nonEmpty && index.packages(pkg) &&
    !index.classes.contains(typeName) &&
    ClassLoader.getPlatformClassLoader.getResource(typeName.replace('.', '/') + ".class") == null

  /** The runtime classpath that `runtimeClasspathFile` wrote, which excludes the test jars. */
  def runtimeClasspath(file: Path): List[Path] =
      Files.readAllLines(file).asScala.map(_.trim).filter(_.nonEmpty).map(Paths.get(_)).toList

  def classpathFromProperty(): List[Path] =
      runtimeClasspath(Paths.get(
        sys.props.getOrElse(
          "atom.runtime.classpath.file",
          throw IllegalStateException(
            "atom.runtime.classpath.file is not set; run through sbt, which sets it for Test"
          )
        )
      ))
end NativeImageMetadata

/** Rewrites the generated metadata for the runtime classpath and prunes the traced file. Run it
  * after `ci/trace-native-image.sh`, and after any dependency change:
  * {{{
  * sbt "Test / runMain io.appthreat.atom.nativeimage.GenerateNativeMetadata"
  * }}}
  */
object GenerateNativeMetadata:
  def main(args: Array[String]): Unit =
    val index     = ClassIndex.build(NativeImageMetadata.classpathFromProperty())
    val generated = NativeImageMetadata.generatedEntries(index)
    Files.createDirectories(NativeImageMetadata.GeneratedFile.getParent)
    Files.writeString(NativeImageMetadata.GeneratedFile, NativeImageMetadata.renderGenerated(index))
    Files.writeString(
      NativeImageMetadata.TracedFile,
      NativeImageMetadata.renderPruned(
        Files.readString(NativeImageMetadata.TracedFile),
        generated,
        index
      )
    )
    println(s"wrote ${generated.size} reflection entries to ${NativeImageMetadata.GeneratedFile}")
