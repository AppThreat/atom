package io.appthreat.atom.slicing

import io.appthreat.x2cpg.Defines
import io.appthreat.x2cpg.passes.taggers.TlsConfigTags
import io.circe.syntax.*
import io.circe.{Encoder, Json}
import io.shiftleft.codepropertygraph.Cpg
import io.shiftleft.codepropertygraph.generated.{DispatchTypes, Languages, Operators}
import io.shiftleft.codepropertygraph.generated.nodes.*
import io.shiftleft.semanticcpg.language.*

/** The structured crypto output of `reachables --include-crypto` (atom#431): one record per place
  * that uses cryptography, stated as facts the source fixes rather than as code text.
  *
  * The records of this file are TLS settings (chen's `crypto-tls-config` tag, atom#431 and
  * cdxgen#4962). `type` says what a record describes, so records of algorithm uses can be added to
  * the same list; the fields below `type`, `language`, `file`, `line`, `column`, `call`,
  * `objectId`, `parentMethod` and `purls` are common to every type.
  */
object CryptoRecords:

  /** The version of the record format. A reader must ignore a `type` or `setting` it does not know,
    * so those can be added without a new version.
    */
  final val FormatVersion = 1

  final val TlsSettingType = "tls-setting"

  /** A value the source writes at the site. */
  final val Literal_ = "literal"

  /** A value reached through a name: a TLS API constant, a constant, or a local variable assigned
    * once. `value` is what the name stands for.
    */
  final val Constant  = "constant"
  final val Parameter = "parameter"

  /** A value the source does not fix. `value` is the expression as written. */
  final val Unknown = "unknown"

  final case class CryptoValue(value: String, kind: String)

  final case class CryptoRecord(
    `type`: String,
    language: String,
    file: String,
    line: Option[Int],
    column: Option[Int],
    call: String,
    setting: String,
    values: List[CryptoValue],
    objectId: Option[String],
    parentMethod: String,
    purls: List[String],
    use: Option[String] = None,
    conditional: Option[Boolean] = None,
    via: Option[String] = None
  )

  implicit val valueEncoder: Encoder[CryptoValue] =
      io.circe.generic.semiauto.deriveEncoder[CryptoValue]
  implicit val recordEncoder: Encoder[CryptoRecord] =
      io.circe.generic.semiauto.deriveEncoder[CryptoRecord]

  def toJson(records: List[CryptoRecord]): String =
      Json.obj("version" -> FormatVersion.asJson, "records" -> records.asJson)
          .deepDropNullValues.noSpaces

  /** Every record of the graph, sorted and without duplicates. */
  def collect(atom: Cpg): List[CryptoRecord] =
    val language = atom.metaData.language.headOption.getOrElse("")
    val sites = atom.tag.nameExact(TlsConfigTags.TagName).l
        .filter(t => TlsConfigTags.SettingKinds.contains(t.value))
        .flatMap(t => t._taggedByIn.collectAll[Call].l.map(t.value -> _))
    if sites.isEmpty then Nil
    else
      val reader = new Reader(atom, language)
      sites
          .flatMap((kind, call) => reader.records(kind, call))
          .distinct
          .sortBy(r =>
              (
                r.file,
                r.line.getOrElse(0),
                r.column.getOrElse(0),
                r.setting,
                r.call,
                r.values.map(v => s"${v.kind}:${v.value}").mkString(","),
                r.objectId.getOrElse(""),
                r.parentMethod,
                r.via.getOrElse("")
              )
          )
  end collect

  private val MaxDepth = 8

  final val OptionsCleared  = "options-cleared"
  final val OptionsReplaced = "options-replaced"

  private val Client  = "client"
  private val Server  = "server"
  private val Escapes = "escapes"

  private val Assignment = "<operators?>\\.assignment.*"

  private val ArrayCalls =
      Set("<operator>.arrayInitializer", "<operator>.listLiteral", "<operator>.tupleLiteral")

  private val KeywordSettings: Map[String, String] = Map(
    "ssl_version"         -> TlsConfigTags.KindProtocol,
    "ciphers"             -> TlsConfigTags.KindCipherSuites,
    "ssl_minimum_version" -> TlsConfigTags.KindMinVersion,
    "ssl_maximum_version" -> TlsConfigTags.KindMaxVersion,
    "min_version"         -> TlsConfigTags.KindMinVersion,
    "max_version"         -> TlsConfigTags.KindMaxVersion,
    "ecdh_curves"         -> TlsConfigTags.KindGroups
  )

  private val PhpKeySettings: Map[String, String] = Map(
    "crypto_method"                 -> TlsConfigTags.KindProtocol,
    "ciphers"                       -> TlsConfigTags.KindCipherSuites,
    "CURLOPT_SSLVERSION"            -> TlsConfigTags.KindProtocol,
    "CURLOPT_PROXY_SSLVERSION"      -> TlsConfigTags.KindProtocol,
    "CURLOPT_SSL_CIPHER_LIST"       -> TlsConfigTags.KindCipherSuites,
    "CURLOPT_PROXY_SSL_CIPHER_LIST" -> TlsConfigTags.KindCipherSuites,
    "CURLOPT_TLS13_CIPHERS"         -> TlsConfigTags.KindCipherSuitesTls3,
    "CURLOPT_PROXY_TLS13_CIPHERS"   -> TlsConfigTags.KindCipherSuitesTls3,
    "CURLOPT_SSL_EC_CURVES"         -> TlsConfigTags.KindGroups
  )

  /** The values of a setting by the caller that decides them; the key is empty when none does. */
  private type Branches = Vector[(String, List[CryptoValue])]

  private val MaxBranches = 16

  private class Reader(atom: Cpg, language: String):
    private val isPython = language == Languages.PYTHON || language == Languages.PYTHONSRC
    private val callers  = scala.collection.mutable.HashMap.empty[Long, Option[List[Call]]]
    private val isJava =
        Seq(Languages.JAVA, Languages.JAVASRC, "JAR", "JIMPLE", "ANDROID", "APK", "DEX")
            .contains(language)
    private val isC = language == Languages.NEWC || language == Languages.C

    /** Assignments by file and by the code of their target, built once. */
    private lazy val assignments: Map[String, Map[String, List[Call]]] =
        atom.call.name(Assignment).l
            .flatMap(a => argumentAt(a, 1).map(t => (a.method.filename, targetName(t), a)))
            .groupBy(_._1)
            .map((file, entries) => file -> entries.groupMap(_._2)(_._3))

    /** Names whose value some statement changes in place, per file. */
    private lazy val mutated: Set[(String, String)] =
      val elementWrites = atom.call.name(Assignment).l.flatMap { a =>
          argumentAt(a, 1).collect {
              case t: Call
                  if t.name == Operators.indexAccess || t.name == Operators.indirectIndexAccess =>
                  argumentAt(t, 1).map(b => (a.method.filename, targetName(b)))
          }.flatten
      }
      val augmented = atom.call.name("<operators?>\\.assignment[A-Z].*").l.flatMap(a =>
          argumentAt(a, 1).map(t => (a.method.filename, targetName(t)))
      )
      val addressTaken =
          if isC then
            atom.call.nameExact(Operators.addressOf).l.flatMap(a =>
                argumentAt(a, 1).map(t => (a.method.filename, targetName(t)))
            )
          else Nil
      val appended = atom.call.nameExact("append", "extend", "insert", "remove", "push", "add").l
          .flatMap(c => argumentAt(c, 0).map(r => (c.method.filename, targetName(r))))
      (elementWrites ++ augmented ++ addressTaken ++ appended).toSet
    end mutated

    private def targetName(e: Expression): String = e match
      case i: Identifier => i.name
      case other         => other.code

    private def argumentAt(call: Call, index: Int): Option[Expression] =
        call.argument.l.find(a => a.argumentIndex == index && a.argumentName.isEmpty)

    private def positional(call: Call): List[Expression] =
        call.argument.l.filter(a => a.argumentIndex > 0 && a.argumentName.isEmpty)
            .sortBy(_.argumentIndex)

    private def keyword(call: Call, name: String): Option[Expression] =
        call.argument.l.find(_.argumentName.contains(name))

    private def isAssignment(call: Call): Boolean = call.name.matches(Assignment)

    private def constantName(e: Expression): Option[String] =
        e.tag.nameExact(TlsConfigTags.TagName).value.l
            .find(v => !TlsConfigTags.SettingKinds.contains(v))

    private def text(literal: Literal): String =
      val code = literal.code.trim
      val at   = code.indexWhere(c => c == '"' || c == '\'')
      if at >= 0 && code.length >= at + 2 && code.last == code.charAt(at) then
        code.substring(at + 1, code.length - 1)
      else code

    /** A literal as written. The EDG frontend writes a C macro argument as the macro's name, with
      * the string it stands for in a tag.
      */
    private def literal(l: Literal): Branches =
      val code = l.code.trim
      if isC && code.matches("[A-Za-z_]\\w*") && !Set("true", "false", "NULL").contains(code) then
        l.tag.nameExact(Defines.ConstValueTag).value.l.headOption
            .fold(unknown(l))(v => one(List(CryptoValue(v, Constant))))
      else one(List(CryptoValue(text(l), Literal_)))

    /** javasrc writes an implicit `this.` in front of a member the source names alone. */
    private def written(e: Expression): String =
        if isJava then e.code.stripPrefix("this.") else e.code

    private def unknown(e: Expression): Branches = one(List(CryptoValue(written(e), Unknown)))

    private def one(stated: List[CryptoValue]): Branches = Vector("" -> stated)

    private def asConstant(branches: Branches): Branches =
        branches.map((key, stated) =>
            key -> stated.map {
                case CryptoValue(v, Literal_) => CryptoValue(v, Constant)
                case other                    => other
            }
        )

    /** The values of several expressions as one list. Branches of one caller stay together. */
    private def together(parts: List[Branches]): Branches =
      val callers = parts.flatMap(_.map(_._1)).distinct.filter(_.nonEmpty)
      val keys    = if callers.isEmpty then List("") else callers.take(MaxBranches)
      keys.toVector.map { key =>
          key -> parts.flatMap(part =>
              part.find(_._1 == key).orElse(part.find(_._1.isEmpty)).map(_._2).getOrElse(Nil)
          )
      }

    /** The values an expression states, one branch for each caller that decides them. */
    private def values(e: Expression, site: Call, depth: Int = 0): Branches =
        constantName(e) match
          case Some(name)               => one(List(CryptoValue(name, Constant)))
          case None if depth > MaxDepth => unknown(e)
          case None =>
              e match
                case l: Literal    => literal(l)
                case i: Identifier => named(i.name, i, site, depth)
                case c: Call if ArrayCalls.contains(c.name) || c.name == Operators.or =>
                    together(positional(c).map(values(_, site, depth + 1)))
                case c: Call if c.name == Operators.fieldAccess => field(c, site, depth)
                case c: Call if isC && c.dispatchType == DispatchTypes.INLINED =>
                    macroValue(c)
                case other => unknown(other)

    /** A value read through a name: the parameter it is, or the one assignment that fixes it. */
    private def named(name: String, use: Expression, site: Call, depth: Int): Branches =
      val method = site.method
      val file   = method.filename
      val all    = assignments.getOrElse(file, Map.empty).getOrElse(name, Nil)
      val local  = all.filter(_.method.id == method.id)
      val definition =
          if local.nonEmpty then
            Option.when(local.size == 1 && certain(local.head, site))(local.head)
          else if method.parameter.name.l.contains(name) then None
          else
            // a module, class or file level constant: assigned once in the whole file
            val everywhere =
                if isC then
                  assignments.values.flatMap(_.getOrElse(name, Nil)).toList
                else all
            Option.when(everywhere.size == 1 && everywhere.head.method.id != method.id)(
              everywhere.head
            )
      if mutated.contains((file, name)) then unknown(use)
      else if local.isEmpty && method.parameter.name.l.contains(name) then
        passed(method, name, depth)
      else
        definition.flatMap(argumentAt(_, 2)) match
          case Some(value) if definition.exists(_.name == Operators.assignment) =>
              asConstant(values(value, definition.get, depth + 1))
          case _ => unknown(use)
    end named

    /** The values the callers of a method pass for one of its parameters, when every caller is in
      * sight; otherwise the parameter itself.
      */
    private def passed(method: Method, name: String, depth: Int): Branches =
      val parameter = one(List(CryptoValue(name, Parameter)))
      if depth > MaxDepth then parameter
      else
        callersOf(method) match
          case Some(callers) if callers.nonEmpty && callers.size <= MaxBranches =>
              val branches = callers.toVector.flatMap { caller =>
                val key = location(caller, caller.method.filename)
                argumentFor(method, name, caller) match
                  case Some(argument) =>
                      asConstant(values(argument, caller, depth + 1)).map((inner, stated) =>
                          (if inner.isEmpty then key else s"$key;$inner") -> stated
                      )
                  case None => Vector(key -> List(CryptoValue(name, Unknown)))
              }
              branches.take(MaxBranches)
          case _ => parameter

    private def argumentFor(method: Method, name: String, caller: Call): Option[Expression] =
      val parameters = method.parameter.l.sortBy(_.index).filterNot(_.name == "this")
      keyword(caller, name).orElse {
          val position = parameters.indexWhere(_.name == name)
          // Python writes `self` as a parameter and passes it as the receiver
          val selfFirst = isPython &&
              parameters.headOption.exists(p => p.name == "self" || p.name == "cls")
          if position < 0 then None
          else argumentAt(caller, if selfFirst then position else position + 1)
      }

    /** Every call of a method, when the program cannot call it any other way: it is private to its
      * class or file and its name is used for nothing but calling it.
      */
    private def callersOf(method: Method): Option[List[Call]] =
        callers.getOrElseUpdate(method.id, findCallers(method))

    private def findCallers(method: Method): Option[List[Call]] =
      val name      = method.name
      val file      = method.filename
      val modifiers = method.modifier.modifierType.toSet
      val hidden =
          if isJava || language == Languages.PHP then modifiers.contains("PRIVATE")
          else if isPython then name.startsWith("_") && !name.startsWith("__")
          else if isC then method.code.trim.startsWith("static ")
          else false
      // a constructor, a lambda or a top level block has no name a caller writes
      if (isC && !onlyCalled(name, file)) || !hidden || name.startsWith("<") || name.startsWith(
          "__"
        )
      then None
      else if atom.method.nameExact(name).filterNot(_.isExternal).filenameExact(file)
            .filterNot(_.id == method.id).hasNext && !isJava
      then None
      else
        val calls        = atom.call.nameExact(name).l
        val (own, other) = calls.partition(_.method.filename == file)
        // a name used as a string, a reference or a value may be a call nobody can see
        val quoted = Set(name, s"\"$name\"", s"'$name'")
        // `def` itself binds the name to the function
        val bound = atom.methodRef.methodFullNameExact(method.fullName).l.exists(r =>
            !(isPython && r.argumentIndex == 2 &&
                r.inCall.exists(c => argumentAt(c, 1).exists(_.code == name)))
        )
        val referred = bound || atom.literal.l.exists(l => quoted.contains(l.code)) ||
            atom.call.filter(_.code.endsWith(s"::$name")).hasNext ||
            (!isJava && atom.identifier.nameExact(name).l.exists(i => isValue(i, name))) ||
            (isPython && atom.call.nameExact(Operators.fieldAccess).l.exists(a =>
                a.argument.l.lastOption.exists(_.code == name) && isValue(a, name)
            ))
        val elsewhere =
            if isJava then
              own.exists(_.methodFullName.startsWith("<unresolved"))
            else other.nonEmpty
        if referred || elsewhere then None
        else if isJava then Some(own.filter(_.methodFullName == method.fullName))
        else Some(own)
      end if
    end findCallers

    /** Whether the source of a C file writes a name only before `(`. The frontend drops some
      * function pointer initialisers, so the graph alone does not show every use.
      */
    private def onlyCalled(name: String, file: String): Boolean =
      val root = atom.metaData.root.headOption.getOrElse("")
      val path = java.nio.file.Paths.get(root).resolve(file)
      scala.util.Try(java.nio.file.Files.readString(
        path,
        java.nio.charset.StandardCharsets.ISO_8859_1
      )).toOption.exists { source =>
          s"\\b${java.util.regex.Pattern.quote(name)}\\b(?!\\s*\\()".r
              .findFirstIn(source).isEmpty
      }

    /** Whether a name is read as a value rather than called or defined. */
    private def isValue(e: Expression, name: String): Boolean =
      // a negative index is the callee of a dynamic call
      val called = e.argumentIndex < 0 ||
          (e.argumentIndex == 0 && e.inCall.exists(_.name == name))
      val defined = e.argumentIndex == 1 && e.inCall.exists(c =>
          isAssignment(c) && argumentAt(c, 2).exists(_.isInstanceOf[MethodRef])
      )
      !called && !defined

    /** The assignment runs before the use whenever the use runs: it is written above it, and every
      * branch or loop around the assignment is around the use too.
      */
    private def certain(assignment: Call, use: Call): Boolean =
      val before = (assignment.lineNumber, use.lineNumber) match
        case (Some(a), Some(b)) => a.intValue <= b.intValue
        case _                  => true
      def controls(node: AstNode): Set[Long] =
          node.inAst.collectAll[ControlStructure].id.toSet
      before && controls(assignment).subsetOf(controls(use))

    /** Whether a call runs only on some paths: it sits in a branch, a loop or a handler. A call in
      * the condition of an `if` runs whenever the statement is reached.
      */
    private def inBranch(call: Call): Boolean =
      def walk(node: AstNode): Boolean =
          node._astIn.nextOption() match
            case Some(m: Method) => false
            case Some(cs: ControlStructure) =>
                val condition = cs._conditionOut.collectAll[AstNode].id.toSet
                val branches  = cs.controlStructureType != "TRY" && !condition.contains(node.id)
                branches || walk(cs)
            case Some(c: Call) if c.name == Operators.conditional =>
                !argumentAt(c, 1).exists(_.id == node.id) || walk(c)
            case Some(parent: AstNode) => walk(parent)
            case _                     => false
      walk(call)

    /** `Cls.NAME` of a field assigned once, or a PHP or Ruby constant. */
    private def field(access: Call, site: Call, depth: Int): Branches =
      val member = access.argument.l.lastOption.map(_.code).getOrElse("")
      if isJava then javaField(access, member, depth)
      else if isPython then pythonField(access, member, site, depth)
      else if language == Languages.PHP || language == Languages.RUBYSRC then
        // a constant is read as a field of the global scope
        named(access.code, access, site, depth)
      else unknown(access)

    /** A field the class fixes: `final`, or private and assigned only while the object or class is
      * built. Every assignment has to give the same values.
      */
    private def javaField(access: Call, member: String, depth: Int): Branches =
      val owner = argumentAt(access, 1) match
        case Some(i: Identifier) => Some(i.typeFullName)
        case _                   => None
      val declared = owner.toList.flatMap(o => atom.typeDecl.fullNameExact(o).l).headOption
      val modifiers = declared.toList.flatMap(_.member.nameExact(member).l)
          .flatMap(_.modifier.modifierType.l).toSet
      declared match
        case Some(typeDecl) if modifiers.contains("FINAL") || modifiers.contains("PRIVATE") =>
            val definitions = typeDecl.method.l.flatMap(m =>
                m.ast.isCall.nameExact(Operators.assignment).l.filter(a =>
                    a.method.id == m.id && argumentAt(a, 1).exists {
                        case i: Identifier =>
                            i.name == member && i.refsTo.collectAll[Member].hasNext
                        case c: Call if c.name == Operators.fieldAccess =>
                            c.argument.l.lastOption.exists(_.code == member) &&
                            argumentAt(c, 1).exists(o =>
                                o.code == "this" || o.code == typeDecl.name
                            )
                        case t => t.code == member
                    }
                )
            )
            val built = definitions.forall(d =>
                Set("<init>", "<clinit>").contains(d.method.name) && !inBranch(d)
            )
            val stated = definitions.flatMap(d =>
                argumentAt(d, 2).map(v => asConstant(values(v, d, depth + 1)))
            ).distinct
            if definitions.nonEmpty && built && stated.size == 1 &&
              !mutated.contains((typeDecl.filename, member))
            then stated.head
            else unknown(access)
        case _ => unknown(access)
      end match
    end javaField

    /** `self.name` that only `__init__` of the class assigns, once. */
    private def pythonField(access: Call, member: String, site: Call, depth: Int): Branches =
      val onSelf = argumentAt(access, 1).exists(_.code == "self")
      val owner  = site.method.typeDecl.fullName.headOption
      val writes = atom.call.name(Assignment).l.filter(a =>
          argumentAt(a, 1).exists {
              case c: Call if c.name == Operators.fieldAccess =>
                  c.argument.l.lastOption.exists(_.code == member)
              case _ => false
          }
      )
      val dynamic = atom.call.nameExact("setattr", "__setattr__").l
          .exists(_.method.filename == site.method.filename)
      writes match
        case List(write)
            if onSelf && !dynamic && write.method.name == "__init__" && !inBranch(write) &&
                write.method.typeDecl.fullName.headOption == owner &&
                argumentAt(write, 1).exists(_.code == s"self.$member") &&
                !mutated.contains((site.method.filename, s"self.$member")) =>
            argumentAt(write, 2) match
              case Some(value) => asConstant(values(value, write, depth + 1))
              case None        => unknown(access)
        case _ => unknown(access)
    end pythonField

    /** A C macro that stands for one literal: the frontend keeps the expansion under the call. */
    private def macroValue(call: Call): Branches =
        call.astChildren.isBlock.astChildren.l match
          case List(l: Literal) => one(List(CryptoValue(text(l), Constant)))
          case _                => unknown(call)

    private def location(node: AstNode, file: String): String =
        s"$file:${node.lineNumber.map(_.intValue).getOrElse(0)}:${node.columnNumber.map(_.intValue).getOrElse(0)}"

    /** Where the object a setting is made on is defined: the assignment that created it, the
      * parameter that brought it in, or else the expression that builds it.
      */
    private def identity(receiver: Option[Expression], site: Call): Option[String] =
      val file = site.method.filename
      receiver match
        case None                                             => Some(createdBy(site, file))
        case Some(c: Call) if c.name != Operators.fieldAccess =>
            // a builder chain: `new Builder(..).tlsVersions(..).cipherSuites(..)`
            def root(node: Call): AstNode =
                argumentAt(node, 0) match
                  case Some(inner: Call) => root(inner)
                  case Some(block: Block) =>
                      block.ast.isCall.name("<init>").headOption.getOrElse(block)
                  case _ => node
            Some(location(root(c), file))
        case Some(block: Block) =>
            Some(location(block.ast.isCall.name("<init>").headOption.getOrElse(block), file))
        case Some(e) =>
            val name  = targetName(e)
            val all   = assignments.getOrElse(file, Map.empty).getOrElse(name, Nil)
            val local = all.filter(_.method.id == site.method.id)
            val before = local.filter(_.lineNumber.exists(l =>
                site.lineNumber.forall(s => l.intValue <= s.intValue)
            ))
            val parameter = site.method.parameter.nameExact(name).headOption
            before.sortBy(_.lineNumber.map(_.intValue)).lastOption
                .orElse(parameter)
                .orElse(all.sortBy(_.lineNumber.map(_.intValue)).headOption)
                .map(location(_, file))
                .orElse(Some(s"$file:$name"))
      end match
    end identity

    /** The object a call creates: the variable it is assigned to, else the call itself. */
    private def createdBy(site: Call, file: String): String =
      val assigned = site.inCall.filter(isAssignment).headOption
      location(assigned.getOrElse(site), file)

    private def qualified(receiver: Option[Expression], member: String): String =
      val owner = receiver.collect {
          case i: Identifier if i.typeFullName != "ANY" && !i.typeFullName.startsWith("<") =>
              i.typeFullName
      }
      owner.fold(member)(o => s"$o.$member")

    private def callName(call: Call): String =
      val full = call.methodFullName
      // a C function a header wraps in a macro resolves to the header's path, not to its name
      if isC || full == null || full.startsWith("<") || full.isEmpty then call.name
      else if isJava then full.takeWhile(_ != ':')
      else full.stripSuffix(".__init__")

    /** The records of one tagged site. A call that states several settings gives one record for
      * each, and a value its callers decide one for each caller.
      */
    def records(kind: String, call: Call): List[CryptoRecord] =
      val file   = call.method.filename
      val parent = call.method.fullName

      def record(
        setting: String,
        name: String,
        branches: Branches,
        objectId: Option[String]
      ): List[CryptoRecord] =
        val same = branches.map(_._2).distinct
        val stated: Vector[(Option[String], List[CryptoValue])] =
            if branches.isEmpty then Vector(None -> Nil)
            else if same.size == 1 then Vector(None -> same.head)
            else branches.map((key, values) => Option.when(key.nonEmpty)(key) -> values)
        stated.toList.map((via, values) =>
            CryptoRecord(
              TlsSettingType,
              language,
              file,
              call.lineNumber.map(_.intValue),
              call.columnNumber.map(_.intValue),
              name,
              setting,
              values,
              objectId,
              parent,
              (call.tag.name.l ++ argumentAt(call, 0).toList.flatMap(_.tag.name.l))
                  .filter(_.startsWith("pkg:")).distinct.sorted,
              Option.when(isJava && call.name == "getInstance")(contextUse(call)).flatten,
              Option.when(inBranch(call))(true),
              via
            )
        )
      end record

      if isAssignment(call) then
        (argumentAt(call, 1), argumentAt(call, 2)) match
          case (Some(target: Call), Some(value)) =>
              val receiver = argumentAt(target, 1)
              val member = argumentAt(target, 2).map {
                  case l: Literal => text(l)
                  case e          => e.code
              }.getOrElse("")
              val (setting, stated) = kind match
                case TlsConfigTags.KindOptions => optionChange(call, target, value)
                case TlsConfigTags.KindContextUse =>
                    kind -> one(List(CryptoValue(value.code, Unknown)))
                case _ => kind -> values(value, call)
              val objectId =
                  if kind == TlsConfigTags.KindContextUse then identity(Some(value), call)
                  else identity(receiver, call)
              record(setting, qualified(receiver, member), stated, objectId)
          case _ => Nil
      else
        val name     = callName(call)
        val receiver = argumentAt(call, 0)
        // the object a C or PHP function changes is its first argument
        val subject: Option[Expression] =
            if isC || (language == Languages.PHP && call.name.startsWith("curl_")) ||
              call.name == "stream_context_set_option"
            then argumentAt(call, 1)
            else if call.name == "getInstance" || call.name == "SSLContext" ||
              call.name == "setProperty" || call.name.startsWith("create_") ||
              call.name == "PoolManager" || call.name == "wrap_socket" ||
              call.name == "stream_context_create" || call.name == "start"
            then None
            else receiver.filterNot(r => r.isInstanceOf[TypeRef])
        val objectId = identity(subject, call)
        def of(stated: List[Expression]) =
            record(kind, name, together(stated.map(values(_, call))), objectId)

        kind match
          case TlsConfigTags.KindContext => record(kind, name, one(Nil), objectId)
          case TlsConfigTags.KindContextUse =>
              keyword(call, "ssl_context").toList.flatMap(context =>
                  record(
                    kind,
                    name,
                    one(List(CryptoValue(context.code, Unknown))),
                    identity(Some(context), call)
                  )
              )
          case TlsConfigTags.KindOptions =>
              val setting =
                  if call.name.endsWith("clear_options") then OptionsCleared else kind
              record(
                setting,
                name,
                argumentAt(call, 2).fold(one(Nil))(flagValues),
                objectId
              )
          case TlsConfigTags.KindContextOptions =>
              val fromKeywords = call.argument.l
                  .filter(_.argumentName.exists(KeywordSettings.contains))
                  .map(a => (KeywordSettings(a.argumentName.get), values(a, call)))
              val fromArrays =
                  if language == Languages.PHP then phpEntries(call) else Nil
              (fromKeywords ++ fromArrays).flatMap((setting, stated) =>
                  record(setting, name, stated, objectId)
              )
          case TlsConfigTags.KindConfCommand =>
              of(positional(call).drop(1))
          case _ =>
              if isC then
                val index =
                    if call.name == "SSL_CONF_cmd" || call.name == "curl_easy_setopt" then 3 else 2
                of(argumentAt(call, index).toList)
              else if language == Languages.PHP then
                val index = call.name match
                  case "stream_context_set_option"   => 4
                  case "stream_socket_enable_crypto" => 3
                  case "curl_setopt"                 => 3
                  case _                             => 1
                of(argumentAt(call, index).toList)
              else if call.name == "setProperty" then of(argumentAt(call, 2).toList)
              else if call.name == "getInstance" then of(argumentAt(call, 1).toList)
              else if call.name == "SSLContext" || call.name == "__init__" then
                of(argumentAt(call, 1).orElse(keyword(call, "protocol")).toList)
              else
                val stated = positional(call)
                of(if stated.nonEmpty then stated
                else call.argument.l.filter(_.argumentIndex != 0))
        end match
      end if
    end records

    /** The TLS option constants combined in an expression (`A | B`). */
    private def flagValues(e: Expression): Branches =
      val found = e.ast.collectAll[Expression].l.flatMap(constantName).distinct
      if found.nonEmpty then one(found.map(CryptoValue(_, Constant))) else unknown(e)

    /** What an assignment does to the protocol options: switch versions off (`options`), switch
      * them back on (`options-cleared`), or replace the flags (`options-replaced`).
      */
    private def optionChange(call: Call, target: Call, value: Expression): (String, Branches) =
      val code     = call.code
      val negated  = value.ast.isCall.filter(_.code.trim.startsWith("~")).l
      val keepsOld = value.code.contains(target.code)
      if code.contains("&=") || (keepsOld && value.code.contains("&")) then
        OptionsCleared -> negated.headOption.fold(unknown(value))(flagValues)
      else if code.contains("|=") || (keepsOld && value.code.contains("|")) then
        TlsConfigTags.KindOptions -> flagValues(value)
      else if code.contains("^=") || code.contains("-=") then OptionsCleared -> unknown(value)
      else OptionsReplaced                                                   -> flagValues(value)

    /** Whether a Java `SSLContext` is used for clients or for servers. `None` when both, neither,
      * or when the context goes somewhere its use cannot be seen.
      */
    private def contextUse(created: Call): Option[String] =
      val method = created.method
      val assigned = created.inCall.filter(isAssignment).l.headOption
          .filter(a => argumentAt(a, 2).exists(_.id == created.id))
      val uses: List[Option[String]] = assigned match
        case None => List(useOf(created, method))
        case Some(a) =>
            argumentAt(a, 1) match
              case Some(i: Identifier) if !i.refsTo.collectAll[Member].hasNext =>
                  referencesOf(i.name, a, method).map(useOf(_, method))
              case Some(target) =>
                  val name = target match
                    case c: Call => c.argument.l.lastOption.map(_.code).getOrElse("")
                    case other   => other.code.stripPrefix("this.")
                  val hidden = method.typeDecl.member.nameExact(name).modifier
                      .modifierType.l.contains("PRIVATE")
                  if !hidden then List(Some(Escapes))
                  else
                    val accesses = atom.call.nameExact(Operators.fieldAccess).l.filter(f =>
                        f.method.filename == method.filename &&
                            f.argument.l.lastOption.exists(_.code == name)
                    )
                    val bare = atom.identifier.nameExact(name).l
                        .filter(_.method.filename == method.filename)
                        .filter(_.refsTo.collectAll[Member].hasNext)
                    (accesses ++ bare).filterNot(isTarget).map(e => useOf(e, e.method))
              case None => List(Some(Escapes))
      // a socket of the factory can still be turned into a server socket
      val turned = method.ast.isCall.nameExact("setUseClientMode").l.exists(c =>
          argumentAt(c, 1).exists(_.code == "false") &&
              !argumentAt(c, 0).exists {
                  case i: Identifier => i.typeFullName.endsWith("SSLEngine")
                  case _             => false
              }
      )
      val found = (uses.flatten ++ Option.when(turned)(Server)).toSet
      // a socket or engine may enable versions the context name leaves off
      val enabled = method.ast.isCall
          .nameExact("setEnabledProtocols", "setProtocols", "setSSLParameters").nonEmpty
      if found == Set(Client) && !enabled then Some(Client)
      else if found == Set(Server) then Some(Server)
      else None
    end contextUse

    private def isTarget(e: Expression): Boolean =
        e.argumentIndex == 1 && e.inCall.exists(isAssignment)

    private def referencesOf(name: String, definition: Call, method: Method): List[Expression] =
      val inLambdas = atom.method.name("<lambda>.*").filenameExact(method.filename).l
      (method :: inLambdas).flatMap(m =>
          m.ast.isIdentifier.nameExact(name).l.filter(_.method.id == m.id)
      ).distinctBy(_.id).filterNot(isTarget)

    /** How one occurrence of a context is used: `None` for a use that says nothing. */
    private def useOf(context: Expression, method: Method): Option[String] =
        context._astIn.nextOption() match
          case Some(call: Call) if context.argumentIndex == 0 =>
              call.name match
                case "getSocketFactory"       => Some(Client)
                case "getServerSocketFactory" => Some(Server)
                case "createSSLEngine"        => engineUse(call, method)
                case "init" | "getSupportedSSLParameters" | "getDefaultSSLParameters" |
                    "getProtocol" | "getProvider" | "getClientSessionContext" => None
                case _ => Some(Escapes)
          case Some(call: Call)
              if call.name == "sslContext" && call.methodFullName.contains("HttpClient") =>
              Some(Client)
          case Some(_: Block) => None
          case _              => Some(Escapes)

    /** The role `setUseClientMode` gives an engine. An engine handed on without one escapes. */
    private def engineUse(created: Call, method: Method): Option[String] =
      val variable = created.inCall.filter(isAssignment).l.headOption.flatMap(a =>
          argumentAt(a, 1).collect { case i: Identifier => a -> i.name }
      )
      variable match
        case None => Some(Escapes)
        case Some((definition, name)) =>
            val references = referencesOf(name, definition, method)
            val modes = references.flatMap(r =>
                r._astIn.nextOption().collect {
                    case c: Call if r.argumentIndex == 0 && c.name == "setUseClientMode" =>
                        argumentAt(c, 1).map(_.code) match
                          case Some("true")  => Client
                          case Some("false") => Server
                          case _             => Escapes
                }
            ).distinct
            modes match
              case List(mode) => Some(mode)
              case _          => Some(Escapes)
    end engineUse

    /** The entries of an option array a PHP call takes, written in place or held in a variable. */
    private def phpEntries(call: Call): List[(String, Branches)] =
      val file                   = call.method.filename
      val inPlace: List[AstNode] = call.argument.l
      val held = call.argument.l.collect { case i: Identifier => i.name }.flatMap(name =>
          assignments.getOrElse(file, Map.empty).getOrElse(name, Nil)
              .filter(_.method.id == call.method.id)
      )
      (inPlace ++ held).flatMap(_.ast.isCall.name(Assignment).l).distinctBy(_.id).flatMap {
          assignment =>
              for
                target <- argumentAt(assignment, 1).collect {
                    case c: Call if c.name == Operators.indexAccess => c
                }
                key   <- argumentAt(target, 2)
                value <- argumentAt(assignment, 2)
                setting <- PhpKeySettings.get((key match
                  case l: Literal => text(l)
                  case e          => e.code
                ).stripPrefix("\\"))
              yield setting -> values(value, call)
      }
    end phpEntries
  end Reader
end CryptoRecords
