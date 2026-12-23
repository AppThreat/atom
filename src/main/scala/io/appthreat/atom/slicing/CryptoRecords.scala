package io.appthreat.atom.slicing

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
    purls: List[String]
  )

  implicit val valueEncoder: Encoder[CryptoValue] =
      io.circe.generic.semiauto.deriveEncoder[CryptoValue]
  implicit val recordEncoder: Encoder[CryptoRecord] =
      io.circe.generic.semiauto.deriveEncoder[CryptoRecord]

  def toJson(records: List[CryptoRecord]): String =
      Json.obj("version" -> FormatVersion.asJson, "records" -> records.asJson).noSpaces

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
                r.parentMethod
              )
          )
  end collect

  private val MaxDepth = 8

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

  private class Reader(atom: Cpg, language: String):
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

    /** javasrc writes an implicit `this.` in front of a member the source names alone. */
    private def unknown(e: Expression): List[CryptoValue] =
        List(CryptoValue(if isJava then e.code.stripPrefix("this.") else e.code, Unknown))

    /** The values an expression states. */
    private def values(e: Expression, site: Call, depth: Int = 0): List[CryptoValue] =
        constantName(e) match
          case Some(name)               => List(CryptoValue(name, Constant))
          case None if depth > MaxDepth => unknown(e)
          case None =>
              e match
                case l: Literal    => List(CryptoValue(text(l), Literal_))
                case i: Identifier => named(i.name, i, site, depth)
                case c: Call if ArrayCalls.contains(c.name) || c.name == Operators.or =>
                    positional(c).flatMap(values(_, site, depth + 1))
                case c: Call if c.name == Operators.fieldAccess => field(c, site, depth)
                case c: Call if isC && c.dispatchType == DispatchTypes.INLINED =>
                    macroValue(c)
                case other => unknown(other)

    /** A value read through a name: the parameter it is, or the one assignment that fixes it. */
    private def named(
      name: String,
      use: Expression,
      site: Call,
      depth: Int
    ): List[CryptoValue] =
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
      if local.isEmpty && method.parameter.name.l.contains(name) then
        List(CryptoValue(name, Parameter))
      else if mutated.contains((file, name)) then unknown(use)
      else
        definition.flatMap(argumentAt(_, 2)) match
          case Some(value) if definition.exists(_.name == Operators.assignment) =>
              values(value, definition.get, depth + 1).map {
                  case CryptoValue(v, Literal_) => CryptoValue(v, Constant)
                  case other                    => other
              }
          case _ => unknown(use)
    end named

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

    /** `Cls.NAME` of a `static final` field, or a PHP or Ruby constant. */
    private def field(access: Call, site: Call, depth: Int): List[CryptoValue] =
      val member = access.argument.l.lastOption.map(_.code).getOrElse("")
      if isJava then
        val owner = argumentAt(access, 1) match
          case Some(i: Identifier) => Some(i.typeFullName)
          case _                   => None
        val declared = owner.toList.flatMap(o => atom.typeDecl.fullNameExact(o).l)
        val constant = declared.flatMap(_.member.nameExact(member).l).filter(m =>
          val modifiers = m.modifier.modifierType.toSet
          modifiers.contains("FINAL") && modifiers.contains("STATIC")
        )
        (constant.headOption, declared.headOption) match
          case (Some(_), Some(typeDecl)) =>
              val definitions = typeDecl.method.call.nameExact(Operators.assignment).l.filter(a =>
                  argumentAt(a, 1).exists {
                      case i: Identifier => i.name == member
                      case t             => t.code.endsWith(s".$member")
                  }
              )
              val file = typeDecl.filename
              definitions match
                case List(definition) if !mutated.contains((file, member)) =>
                    argumentAt(definition, 2).toList
                        .flatMap(values(_, definition, depth + 1))
                        .map {
                            case CryptoValue(v, Literal_) => CryptoValue(v, Constant)
                            case other                    => other
                        }
                case _ => unknown(access)
          case _ => unknown(access)
      else if language == Languages.PHP || language == Languages.RUBYSRC then
        // a constant is read as a field of the global scope
        named(access.code, access, site, depth)
      else unknown(access)
      end if
    end field

    /** A C macro that stands for one literal: the frontend keeps the expansion under the call. */
    private def macroValue(call: Call): List[CryptoValue] =
        call.astChildren.isBlock.astChildren.l match
          case List(l: Literal) => List(CryptoValue(text(l), Constant))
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
      * each.
      */
    def records(kind: String, call: Call): List[CryptoRecord] =
      val file   = call.method.filename
      val parent = call.method.fullName

      def record(
        setting: String,
        name: String,
        stated: List[CryptoValue],
        objectId: Option[String]
      ): CryptoRecord =
          CryptoRecord(
            TlsSettingType,
            language,
            file,
            call.lineNumber.map(_.intValue),
            call.columnNumber.map(_.intValue),
            name,
            setting,
            stated,
            objectId,
            parent,
            (call.tag.name.l ++ argumentAt(call, 0).toList.flatMap(_.tag.name.l))
                .filter(_.startsWith("pkg:")).distinct.sorted
          )

      if isAssignment(call) then
        (argumentAt(call, 1), argumentAt(call, 2)) match
          case (Some(target: Call), Some(value)) =>
              val receiver = argumentAt(target, 1)
              val member = argumentAt(target, 2).map {
                  case l: Literal => text(l)
                  case e          => e.code
              }.getOrElse("")
              val stated = kind match
                case TlsConfigTags.KindOptions    => flagValues(value)
                case TlsConfigTags.KindContextUse => List(CryptoValue(value.code, Unknown))
                case _                            => values(value, call)
              val objectId =
                  if kind == TlsConfigTags.KindContextUse then identity(Some(value), call)
                  else identity(receiver, call)
              List(record(kind, qualified(receiver, member), stated, objectId))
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
        def one(stated: List[Expression]) =
            List(record(kind, name, stated.flatMap(values(_, call)), objectId))

        kind match
          case TlsConfigTags.KindContext => List(record(kind, name, Nil, objectId))
          case TlsConfigTags.KindContextUse =>
              keyword(call, "ssl_context").toList.map(context =>
                  record(
                    kind,
                    name,
                    List(CryptoValue(context.code, Unknown)),
                    identity(Some(context), call)
                  )
              )
          case TlsConfigTags.KindOptions =>
              List(record(kind, name, argumentAt(call, 2).toList.flatMap(flagValues), objectId))
          case TlsConfigTags.KindContextOptions =>
              val fromKeywords = call.argument.l
                  .filter(_.argumentName.exists(KeywordSettings.contains))
                  .map(a => (KeywordSettings(a.argumentName.get), values(a, call)))
              val fromArrays =
                  if language == Languages.PHP then phpEntries(call) else Nil
              (fromKeywords ++ fromArrays).map((setting, stated) =>
                  record(setting, name, stated, objectId)
              )
          case TlsConfigTags.KindConfCommand =>
              one(positional(call).drop(1))
          case _ =>
              if isC then
                val index =
                    if call.name == "SSL_CONF_cmd" || call.name == "curl_easy_setopt" then 3 else 2
                one(argumentAt(call, index).toList)
              else if language == Languages.PHP then
                val index = call.name match
                  case "stream_context_set_option"   => 4
                  case "stream_socket_enable_crypto" => 3
                  case "curl_setopt"                 => 3
                  case _                             => 1
                one(argumentAt(call, index).toList)
              else if call.name == "setProperty" then one(argumentAt(call, 2).toList)
              else if call.name == "getInstance" then one(argumentAt(call, 1).toList)
              else if call.name == "SSLContext" || call.name == "__init__" then
                one(argumentAt(call, 1).orElse(keyword(call, "protocol")).toList)
              else
                val stated = positional(call)
                one(if stated.nonEmpty then stated
                else call.argument.l.filter(_.argumentIndex != 0))
        end match
      end if
    end records

    /** The TLS option constants combined in an expression (`A | B`). */
    private def flagValues(e: Expression): List[CryptoValue] =
      val found = e.ast.collectAll[Expression].l.flatMap(constantName).distinct
      if found.nonEmpty then found.map(CryptoValue(_, Constant)) else unknown(e)

    /** The entries of an option array a PHP call takes, written in place or held in a variable. */
    private def phpEntries(call: Call): List[(String, List[CryptoValue])] =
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
