package io.appthreat.atom.nativeimage

import org.objectweb.asm.{ClassReader, ClassVisitor, FieldVisitor, MethodVisitor, Opcodes, Type}

import java.nio.file.{Files, Path}
import java.util.zip.ZipFile
import scala.collection.mutable
import scala.jdk.CollectionConverters.*
import scala.util.Using

/** A class of the runtime classpath, as far as the metadata rules need to know it. Names are binary
  * names with dots, and nothing here loads the class, so the index does not depend on which
  * optional dependencies are present.
  */
final case class ClassInfo(
  name: String,
  superName: Option[String],
  interfaces: List[String],
  isInterface: Boolean,
  isAbstract: Boolean,
  fields: Set[String]
)

/** A call that names its reflective target with constants and that native image does not fold
  * itself: a Scala 3 lazy val offset (`LazyVals.getOffset(classOf[T], "f$lzy1")` or
  * `LazyVals.getOffsetStatic(classOf[T].getDeclaredField("f$lzy1"))`), which hands the name or the
  * `Field` to a helper that reads it through `Unsafe`, or `Class.forName("T")` with more than the
  * name. A plain `classOf[T].getDeclaredField("f")` is not collected: native image registers it
  * from the constants. `caller` is the class that makes the call.
  */
final case class ConstantSite(caller: String, kind: String, owner: String, member: String)

/** The classes, `META-INF/services` files and bundled resources of a classpath. `resources` are
  * those of the chen and atom jars, `properties` the property files of every jar.
  */
final case class ClassIndex(
  classes: Map[String, ClassInfo],
  sites: List[ConstantSite],
  services: Map[String, List[String]],
  resources: Map[String, List[String]],
  properties: Set[String] = Set.empty
):

  /** The packages that the classes of the classpath belong to. */
  lazy val packages: Set[String] =
      classes.keySet.flatMap(n => Option.when(n.contains('.'))(n.substring(0, n.lastIndexOf('.'))))

  private lazy val subtypesByParent: Map[String, List[String]] =
      classes.values.toList.flatMap(c =>
          (c.superName.toList ++ c.interfaces).map(_ -> c.name)
      ).groupMap(_._1)(_._2)

  /** `root` and every class that extends or implements it, directly or not. */
  def subtypesOf(root: String): List[ClassInfo] =
    val seen  = mutable.LinkedHashSet.empty[String]
    val queue = mutable.Queue(root)
    while queue.nonEmpty do
      val next = queue.dequeue()
      if seen.add(next) then queue.enqueueAll(subtypesByParent.getOrElse(next, Nil))
    seen.toList.flatMap(classes.get).sortBy(_.name)
end ClassIndex

object ClassIndex:

  private val FieldLookups = Set("getDeclaredField", "getField")
  private val HandleLookups =
      Set("findVarHandle", "findStaticVarHandle", "findGetter", "findSetter", "findStaticGetter")

  /** Reads every class of the jars and directories, in order, the first definition of a class
    * winning as it does for a class loader.
    */
  def build(classpath: List[Path]): ClassIndex =
    val classes    = mutable.LinkedHashMap.empty[String, ClassInfo]
    val sites      = mutable.ArrayBuffer.empty[ConstantSite]
    val services   = mutable.TreeMap.empty[String, List[String]]
    val resources  = mutable.TreeMap.empty[String, List[String]]
    val properties = mutable.TreeSet.empty[String]

    def addClass(bytes: Array[Byte]): Unit =
      val reader = ClassReader(bytes)
      val name   = reader.getClassName.replace('/', '.')
      if !classes.contains(name) then
        val fields = mutable.Set.empty[String]
        val found  = mutable.ArrayBuffer.empty[ConstantSite]
        reader.accept(
          new ClassVisitor(Opcodes.ASM9):
            override def visitField(
              access: Int,
              n: String,
              desc: String,
              sig: String,
              value: Any
            ): FieldVisitor =
              fields += n
              null

            override def visitMethod(
              access: Int,
              n: String,
              desc: String,
              sig: String,
              ex: Array[String]
            ): MethodVisitor = ConstantCallScanner(name, found)
          ,
          ClassReader.SKIP_FRAMES | ClassReader.SKIP_DEBUG
        )
        sites ++= found
        classes(name) = ClassInfo(
          name,
          Option(reader.getSuperName).map(_.replace('/', '.')),
          reader.getInterfaces.toList.map(_.replace('/', '.')),
          (reader.getAccess & Opcodes.ACC_INTERFACE) != 0,
          (reader.getAccess & Opcodes.ACC_ABSTRACT) != 0,
          fields.toSet
        )
      end if
    end addClass

    def addEntry(entry: String, bytes: () => Array[Byte]): Unit =
        if entry.endsWith(".class") then
          if !entry.startsWith("META-INF/") && entry != "module-info.class" then
            addClass(bytes())
        else if entry.startsWith("META-INF/services/") && !entry.endsWith("/") then
          val providers = String(bytes(), "UTF-8").linesIterator.map(_.takeWhile(_ != '#').trim)
              .filter(_.nonEmpty).toList
          services(entry.stripPrefix("META-INF/services/")) =
              services.getOrElse(entry.stripPrefix("META-INF/services/"), Nil) ++ providers

    for path <- classpath do
      if Files.isDirectory(path) then
        Using.resource(Files.walk(path))(_.iterator.asScala.filter(Files.isRegularFile(_)).toList)
            .sortBy(_.toString).foreach { f =>
              // a zip entry name always uses '/'
              val entry = path.relativize(f).iterator.asScala.mkString("/")
              addEntry(entry, () => Files.readAllBytes(f))
            }
      else if Files.isRegularFile(path) then
        Using.resource(ZipFile(path.toFile)) { zip =>
          val names = zip.entries.asScala.filterNot(_.isDirectory).map(_.getName).toList
          names.sorted.foreach(n =>
              addEntry(
                n,
                () => Using.resource(zip.getInputStream(zip.getEntry(n)))(_.readAllBytes())
              )
          )
          val bundled = names.filterNot(n =>
              n.endsWith(".class") || n.startsWith("META-INF/") || n.endsWith(".tasty")
          )
          properties ++= bundled.filter(_.endsWith(".properties"))
          if names.exists(n => n.startsWith("io/appthreat/") && n.endsWith(".class")) then
            bundled.foreach(n => resources(n) = List(path.getFileName.toString))
        }
    end for
    ClassIndex(classes.toMap, sites.toList, services.toMap, resources.toMap, properties.toSet)
  end build

  /** Finds the constant-argument reflective calls of one method. Only the instruction sequences
    * that put the receiver class and the member name on the stack with constants right before the
    * call count, so a call whose arguments are computed never produces a site.
    */
  private final class ConstantCallScanner(caller: String, out: mutable.ArrayBuffer[ConstantSite])
      extends MethodVisitor(Opcodes.ASM9):
    private var recent       = Vector.empty[Any]
    private var lastString   = Option.empty[String]
    private var pendingField = Option.empty[(String, String)]
    private var sinceString  = Int.MaxValue

    private def other(): Unit =
      recent = Vector.empty
      pendingField = None
      sinceString = sinceString.saturatingPlus(1)

    private def className(t: Any): Option[String] = t match
      case t: Type if t.getSort == Type.OBJECT => Some(t.getClassName)
      case _                                   => None

    override def visitLdcInsn(value: Any): Unit =
      recent = (recent :+ value).takeRight(3)
      value match
        case s: String =>
            lastString = Some(s)
            sinceString = 0
        case _ => sinceString = sinceString.saturatingPlus(1)

    override def visitInsn(opcode: Int): Unit                                     = other()
    override def visitIntInsn(opcode: Int, operand: Int): Unit                    = other()
    override def visitVarInsn(opcode: Int, varIndex: Int): Unit                   = other()
    override def visitTypeInsn(opcode: Int, t: String): Unit                      = other()
    override def visitFieldInsn(op: Int, o: String, n: String, d: String): Unit   = other()
    override def visitJumpInsn(opcode: Int, label: org.objectweb.asm.Label): Unit = other()
    override def visitIincInsn(varIndex: Int, increment: Int): Unit               = other()

    override def visitMethodInsn(
      opcode: Int,
      owner: String,
      name: String,
      desc: String,
      itf: Boolean
    ): Unit =
      def site(kind: String, cls: Option[String], member: Option[String]): Unit =
          for c <- cls; m <- member do out += ConstantSite(caller, kind, c, m)
      def str(v: Any): Option[String] = v match
        case s: String => Some(s)
        case _         => None
      val previous = pendingField
      pendingField = None
      owner match
        case "scala/runtime/LazyVals$" if name == "getOffsetStatic" =>
            previous.foreach((c, f) => site("field", Some(c), Some(f)))
        case "scala/runtime/LazyVals$" if name == "getOffset" && recent.size >= 2 =>
            site("field", className(recent(recent.size - 2)), str(recent.last))
        case "java/lang/Class" if name == "getDeclaredField" && recent.size >= 2 =>
            for c <- className(recent(recent.size - 2)); f <- str(recent.last) do
              pendingField = Some((c, f))
        case "java/lang/Class" if name == "forName" && sinceString <= 4 =>
            site("class", lastString, lastString)
        case _ => ()
      recent = Vector.empty
      sinceString = sinceString.saturatingPlus(1)
    end visitMethodInsn

    override def visitInvokeDynamicInsn(
      n: String,
      d: String,
      h: org.objectweb.asm.Handle,
      a: Object*
    ): Unit =
        other()
  end ConstantCallScanner

  extension (i: Int)
      private def saturatingPlus(n: Int): Int = if i > Int.MaxValue - n then i else i + n
end ClassIndex
