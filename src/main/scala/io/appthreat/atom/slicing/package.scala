package io.appthreat.atom

import better.files.File
import io.appthreat.atom.slicing.callsites.CallSiteRecord
import io.circe.{Decoder, Encoder, HCursor, Json, JsonObject}
import io.shiftleft.codepropertygraph.generated.PropertyNames
import io.shiftleft.codepropertygraph.generated.nodes.*
import io.shiftleft.semanticcpg.language.*
import overflowdb.PropertyKey

import java.io.{BufferedWriter, FileWriter}
import java.util.regex.Pattern
import scala.collection.concurrent.TrieMap

package object slicing:

  import cats.syntax.functor.*
  import io.circe.generic.auto.*
  import io.circe.generic.semiauto.{deriveDecoder, deriveEncoder}
  import io.circe.syntax.EncoderOps

  trait BaseConfig:

    var inputPath: File = File("app.atom")

    var outputSliceFile: File = File("slices")

    private var dummyTypesEnabled: Boolean = false

    var fileFilter: Option[String] = None

    var methodNameFilter: Option[String] = None

    var methodParamTypeFilter: Option[String] = None

    var methodAnnotationFilter: Option[String] = None

    def withInputPath(x: File): BaseConfig =
      this.inputPath = x
      this

    def withOutputSliceFile(x: File): BaseConfig =
      this.outputSliceFile = x
      this

    def withDummyTypesEnabled(x: Boolean): BaseConfig =
      this.dummyTypesEnabled = x
      this

    def withFileFilter(x: Option[String]): BaseConfig =
      this.fileFilter = x
      this

    def withMethodNameFilter(x: Option[String]): BaseConfig =
      this.methodNameFilter = x
      this

    def withMethodParamTypeFilter(x: Option[String]): BaseConfig =
      this.methodParamTypeFilter = x
      this

    def withMethodAnnotationFilter(x: Option[String]): BaseConfig =
      this.methodParamTypeFilter = x
      this
  end BaseConfig

  case class DefaultSliceConfig() extends BaseConfig

  case class DataFlowConfig(
    sinkPatternFilter: Option[String] = None,
    mustEndAtExternalMethod: Boolean = true,
    excludeOperatorCalls: Boolean = true,
    sliceDepth: Int = 7,
    sliceNodesLimit: Int = 200
  ) extends BaseConfig

  case class UsagesConfig(
    minNumCalls: Int = 1,
    excludeOperatorCalls: Boolean = true,
    excludeMethodSource: Boolean = true,
    extractEndpoints: Boolean = false
  ) extends BaseConfig

  case class CallsitesConfig() extends BaseConfig

  case class ReachablesConfig(
    sourceTag: Seq[String],
    sinkTag: Seq[String],
    sliceDepth: Int,
    includeCryptoFlows: Boolean,
    useSummaries: Boolean = false,
    profile: ReachabilityProfile = ReachabilityProfile.Generic,
    // where the flow summaries are kept; empty keeps them beside the slices file
    cacheDir: String = ""
  ) extends BaseConfig

  /** A named, language-agnostic post-filter applied to reachable flows to cut false positives.
    *
    * A profile is purely tag-driven so it works for every frontend:
    *   - `neutralizerTags`: a flow that passes through a call (or a call to a method) carrying any
    *     of these tags is dropped. This covers validators, sanitisers, encoders and
    *     declassification barriers such as ORM reads (`db-read`).
    *   - `sourceTagsOverride`: when set, restricts the source tags considered, e.g. to web-facing
    *     inputs only, so CLI/driver sources don't flood an application-security review.
    *
    * Profiles are additive over the existing sanitiser handling; the default `Generic` profile
    * changes nothing.
    */
  case class ReachabilityProfile(
    name: String,
    description: String,
    neutralizerTags: Set[String] = Set.empty,
    sourceTagsOverride: Option[Seq[String]] = None
  )

  object ReachabilityProfile:
    val Generic: ReachabilityProfile =
        ReachabilityProfile("generic", "No additional filtering (default).")

    /** Application-security review: keep web/remote-facing sources, and treat validation,
      * sanitisation, encoding and ORM reads as flow barriers.
      */
    val AppSec: ReachabilityProfile = ReachabilityProfile(
      "appsec",
      "Web app review: drop flows neutralised by validation/sanitisation/encoding or ORM reads, and consider only web-facing sources.",
      neutralizerTags =
          Set("validation", "sanitization", "sanitizer", "encode", "db-read"),
      sourceTagsOverride = Some(Seq(
        "framework-input",
        "framework-route",
        "framework",
        "service-ingress"
      ))
    )

    private val all: Map[String, ReachabilityProfile] =
        Seq(Generic, AppSec).map(p => p.name -> p).toMap

    def byName(name: String): Option[ReachabilityProfile] =
        all.get(name.trim.toLowerCase)

    def names: Seq[String] = all.keys.toSeq.sorted
  end ReachabilityProfile

  /** Adds extensions to modify a method traversal based on config options
    */
  implicit class MethodFilterExt(trav: Iterator[Method]):

    def withMethodNameFilter(implicit config: BaseConfig): Iterator[Method] =
        config.methodNameFilter match
          case Some(filter) => trav.name(filter)
          case None         => trav

    def withMethodParameterFilter(implicit config: BaseConfig): Iterator[Method] =
        config.methodParamTypeFilter match
          case Some(filter) => trav.where(_.parameter.evalType(filter))
          case None         => trav

    def withMethodAnnotationFilter(implicit config: BaseConfig): Iterator[Method] =
        config.methodAnnotationFilter match
          case Some(filter) => trav.where(_.annotation.code(filter))
          case None         => trav

  /** A trait for all objects that represent a 1:1 relationship between the CPG and all the slices
    * extracted.
    */
  sealed trait ProgramSlice:

    def toJson: String

    def toJsonPretty: String

    def toJsonFile(outFile: File): Unit = outFile.write(toJson)

  /** A data-flow slice vector for a given backwards intraprocedural path.
    *
    * @param nodes
    *   the nodes in the slice.
    * @param edges
    *   a map linking nodes with their edges.
    */
  case class DataFlowSlice(nodes: Set[SliceNode], edges: Set[SliceEdge]) extends ProgramSlice:
    def toJson: String = this.asJson.noSpaces

    def toJsonPretty: String = this.asJson.spaces2

  case class ReachableSlice(reachables: List[ReachableFlows]) extends ProgramSlice:
    def toJson: String = this.asJson.noSpaces

    def toJsonPretty: String = this.asJson.spaces2

  /** What the bytecode source reports beside its records: the application boundary it used and the
    * synthetic (R8-compacted) line tables it counted (atom#326, atom#328). The other sources carry
    * none, and the slice JSON keeps its shape for them.
    */
  case class CallSitesMetadata(
    appPrefixes: List[String],
    appAll: Boolean,
    boundarySource: String,
    syntheticLineTables: Int,
    methodsWithLineTables: Int,
    lineQuality: String,
    sourceFileGuesses: Int
  )

  object CallSitesMetadata:
    implicit val encoder: Encoder[CallSitesMetadata] =
        io.circe.generic.semiauto.deriveEncoder[CallSitesMetadata]

  case class ProgramCallSites(
    callsites: List[CallSiteRecord],
    metadata: Option[CallSitesMetadata] = None
  ) extends ProgramSlice:
    def toJson: String = ProgramCallSites.toJsonValue(this).noSpaces

    def toJsonPretty: String = ProgramCallSites.toJsonValue(this).spaces2

  object ProgramCallSites:
    private def toJsonValue(p: ProgramCallSites): Json =
        p.metadata match
          case None => Json.obj("callsites" -> p.callsites.asJson)
          case Some(meta) =>
              Json.obj("callsites" -> p.callsites.asJson, "metadata" -> meta.asJson)

  implicit val encodeDataFlowSlice: Encoder[DataFlowSlice] =
      Encoder.instance { case DataFlowSlice(nodes, edges) =>
          Json.obj("nodes" -> nodes.asJson, "edges" -> edges.asJson)
      }

  /** One reachable flow: the rendered path, the package URLs its elements resolve to, and for a
    * flow the instances of one C++ template share, the `template-args` of every instantiation that
    * produced an entry in its group.
    */
  case class ReachableFlows(
    flows: List[SliceNode],
    purls: Set[String],
    instances: List[String] = Nil
  )

  implicit val encodeReachableFlows: Encoder[ReachableFlows] = Encoder.instance { r =>
    // the instances list only appears on an entry that groups template instances
    val base = List("flows" -> r.flows.asJson, "purls" -> r.purls.asJson)
    Json.obj((if r.instances.isEmpty then base
              else base :+ ("instances" -> r.instances.asJson))*)
  }

  implicit val decodeReachableFlows: Decoder[ReachableFlows] = (c: HCursor) =>
      for
        f <- c.downField("flows").as[List[SliceNode]]
        p <- c.downField("purls").as[Set[String]]
        i <- c.downField("instances").as[Option[List[String]]]
      yield ReachableFlows(f, p, i.getOrElse(Nil))

  case class SliceNode(
    id: Long,
    label: String,
    name: String = "",
    fullName: String = "",
    signature: String = "",
    isExternal: Boolean = false,
    code: String,
    typeFullName: String = "",
    parentMethodName: String = "",
    parentMethodSignature: String = "",
    parentFileName: String = "",
    parentPackageName: String = "",
    parentClassName: String = "",
    lineNumber: Option[Integer] = None,
    columnNumber: Option[Integer] = None,
    tags: String = ""
  )

  implicit val encodeSliceNode: Encoder[SliceNode] = Encoder.instance {
      case SliceNode(
            id,
            label,
            name,
            fullName,
            signature,
            isExternal,
            code,
            typeFullName,
            parentMethodName,
            parentMethodSignature,
            parentFileName,
            parentPackageName,
            parentClassName,
            lineNumber,
            columnNumber,
            tags
          ) =>
          Json.obj(
            "id"                    -> id.asJson,
            "label"                 -> label.asJson,
            "name"                  -> name.asJson,
            "fullName"              -> fullName.asJson,
            "signature"             -> signature.asJson,
            "isExternal"            -> isExternal.asJson,
            "code"                  -> code.asJson,
            "typeFullName"          -> typeFullName.asJson,
            "parentMethodName"      -> parentMethodName.asJson,
            "parentMethodSignature" -> parentMethodSignature.asJson,
            "parentFileName"        -> parentFileName.asJson,
            "parentPackageName"     -> parentPackageName.asJson,
            "parentClassName"       -> parentClassName.asJson,
            "lineNumber"            -> lineNumber.asJson,
            "columnNumber"          -> columnNumber.asJson,
            "tags"                  -> tags.asJson
          )
  }

  case class SliceEdge(src: Long, dst: Long, label: String)

  implicit val encodeSliceEdge: Encoder[SliceEdge] =
      Encoder.instance { case SliceEdge(src, dst, label) =>
          Json.obj("src" -> src.asJson, "dst" -> dst.asJson, "label" -> label.asJson)
      }

  /** A usage slice of an object at the start of its definition until its final usage.
    *
    * @param targetObj
    *   the name and type of the focus object.
    * @param definedBy
    *   the name of the call, identifier, or literal that defined the target object, if available.
    * @param invokedCalls
    *   calls this object is observed to call.
    * @param argToCalls
    *   the calls this object is observed to be an argument of.
    */
  case class ObjectUsageSlice(
    targetObj: DefComponent,
    definedBy: Option[DefComponent],
    invokedCalls: List[ObservedCall],
    argToCalls: List[ObservedCallWithArgPos]
  ):
    override def toString: String =
        s"{tgt: $targetObj${definedBy.map(p => s" = $p").getOrElse("")}, " +
            s"inv: [${invokedCalls.mkString(",")}], " +
            s"argsTo: [${argToCalls.mkString(",")}]" +
            s"}"

  implicit val decodeObjectUsageSlice: Decoder[ObjectUsageSlice] =
      (c: HCursor) =>
          for
            x <- c.downField("targetObj").as[DefComponent]
            p <- c.downField("definedBy").as[Option[DefComponent]]
            r <- c.downField("invokedCalls").as[List[ObservedCall]]
            a <- c.downField("argToCalls").as[List[ObservedCallWithArgPos]]
          yield ObjectUsageSlice(x, p, r, a)
  implicit val encodeObjectUsageSlice: Encoder[ObjectUsageSlice] =
      Encoder.instance { case ObjectUsageSlice(c, p, r, a) =>
          Json.obj(
            "targetObj"    -> c.asJson,
            "definedBy"    -> p.asJson,
            "invokedCalls" -> r.asJson,
            "argToCalls"   -> a.asJson
          )
      }

  /** Packages the object usage slices along with the method source code.
    *
    * @param code
    *   raw source code.
    * @param fullName
    *   method full name.
    * @param fileName
    *   the file name.
    * @param slices
    *   the object usage slices.
    * @param instances
    *   the `template-args` of every instantiation the entry covers, when the method is the instance
    *   of a C++ template; the entry is one for the whole template, and the field names the
    *   instances it holds.
    */
  /** The usages in a method, or for a C/C++ `#include`, the include: `fullName` is the header as
    * written, `fileName` the file that includes it, `resolvedPath` the file it resolved to,
    * `isSystem` whether it was written as a system include (`<...>`) and `importedSymbols` the
    * functions the including file calls that the resolved header declares.
    */
  case class MethodUsageSlice(
    code: String,
    fullName: String,
    signature: String,
    fileName: String,
    slices: Set[ObjectUsageSlice],
    lineNumber: Option[Int] = None,
    columnNumber: Option[Int] = None,
    resolvedPath: Option[String] = None,
    isSystem: Option[Boolean] = None,
    importedSymbols: Option[List[String]] = None,
    instances: Option[List[String]] = None
  )

  implicit val decodeMethodUsageSlice: Decoder[MethodUsageSlice] =
      (c: HCursor) =>
          for
            code      <- c.downField("code").as[String]
            fn        <- c.downField("fullName").as[String]
            signature <- c.downField("signature").as[String]
            fln       <- c.downField("fileName").as[String]
            // written as "usages"; "slices" is the field's name
            ss <- c.downField("usages").as[Set[ObjectUsageSlice]]
                .orElse(c.downField("slices").as[Set[ObjectUsageSlice]])
            lin      <- c.downField("lineNumber").as[Option[Int]]
            col      <- c.downField("columnNumber").as[Option[Int]]
            resolved <- c.downField("resolvedPath").as[Option[String]]
            system   <- c.downField("isSystem").as[Option[Boolean]]
            symbols  <- c.downField("importedSymbols").as[Option[List[String]]]
            inst     <- c.downField("instances").as[Option[List[String]]]
          yield MethodUsageSlice(
            code,
            fn,
            signature,
            fln,
            ss,
            lin,
            col,
            resolved,
            system,
            symbols,
            inst
          )
  implicit val encodeMethodUsageSlice: Encoder[MethodUsageSlice] =
      Encoder.instance {
          case MethodUsageSlice(
                a,
                b,
                signature,
                c,
                d,
                e,
                f,
                resolved,
                system,
                symbols,
                instances
              ) =>
              // the include fields only appear on include slices, and the
              // instances list only on an entry that groups template instances
              val include = resolved.map(p => "resolvedPath" -> p.asJson).toList ++
                  system.map(v => "isSystem" -> v.asJson).toList ++
                  symbols.filter(_.nonEmpty).map(v => "importedSymbols" -> v.asJson).toList ++
                  instances.filter(_.nonEmpty).map(v => "instances" -> v.asJson).toList
              Json.fromFields(
                List(
                  "code"         -> a.asJson,
                  "fullName"     -> b.asJson,
                  "signature"    -> signature.asJson,
                  "fileName"     -> c.asJson,
                  "lineNumber"   -> e.asJson,
                  "columnNumber" -> f.asJson
                ) ++ include :+ ("usages" -> d.asJson)
              )
      }

  /** Represents a source of data-generation, i.e., where data is defined and can be assigned to
    * some variable or used in an argument.
    */
  sealed trait DefComponent:
    def name: String

    def typeFullName: String

    def label: String

    def lineNumber: Option[Int]

    def columnNumber: Option[Int]

    override def toString: String =
        s"[$label] $name" + (if typeFullName.nonEmpty then s": $typeFullName" else "")

  /** Represents a local transfer of data via aliasing. The data defined is via some alias.
    */
  case class LocalDef(
    name: String,
    typeFullName: String,
    lineNumber: Option[Int] = None,
    columnNumber: Option[Int] = None,
    label: String = "LOCAL"
  ) extends DefComponent

  implicit val localDefDecoder: Decoder[LocalDef] = deriveDecoder[LocalDef]
  implicit val localDefEncoder: Encoder[LocalDef] = deriveEncoder[LocalDef]

  /** Represents a literal.
    */
  case class LiteralDef(
    name: String,
    typeFullName: String,
    lineNumber: Option[Int] = None,
    columnNumber: Option[Int] = None,
    label: String = "LITERAL"
  ) extends DefComponent

  implicit val literalDefDecoder: Decoder[LiteralDef] = deriveDecoder[LiteralDef]
  implicit val literalDefEncoder: Encoder[LiteralDef] = deriveEncoder[LiteralDef]

  /** Represents data introduced via a parameter.
    *
    * @param position
    *   the index of the parameter.
    */
  case class ParamDef(
    name: String,
    typeFullName: String,
    position: Integer,
    lineNumber: Option[Int] = None,
    columnNumber: Option[Int] = None,
    label: String = "PARAM"
  ) extends DefComponent:
    override def toString: String = super.toString + s" @ pos #$position"

  implicit val paramDefDecoder: Decoder[ParamDef] = deriveDecoder[ParamDef]
  implicit val paramDefEncoder: Encoder[ParamDef] = deriveEncoder[ParamDef]

  /** Represents data introduced by the return value of a call.
    *
    * @param resolvedMethod
    *   the full method path if resolved.
    * @param code
    *   JavaScript only: the call's source text where it says more than the resolved name (an import
    *   expression, an unresolved callee).
    * @param module
    *   JavaScript only: the imported module the call resolves to (`node:fs`, `@scope/pkg/sub`).
    * @param symbol
    *   JavaScript only: the path within the module (`readFile`, `Parser.on`).
    */
  case class CallDef(
    name: String,
    typeFullName: String,
    resolvedMethod: Option[String] = None,
    isExternal: Option[Boolean],
    lineNumber: Option[Int] = None,
    columnNumber: Option[Int] = None,
    label: String = "CALL",
    code: Option[String] = None,
    module: Option[String] = None,
    symbol: Option[String] = None
  ) extends DefComponent:
    override def toString: String =
        super.toString + resolvedMethod.map(s => s" @ $s").getOrElse("")

  implicit val callDefDecoder: Decoder[CallDef] = deriveDecoder[CallDef]
  implicit val callDefEncoder: Encoder[CallDef] =
      deriveEncoder[CallDef].mapJsonObject(dropUnsetJsNames)

  /** The JavaScript-only name fields are left out when unset, so other languages' slices keep their
    * shape.
    */
  private def dropUnsetJsNames(o: JsonObject): JsonObject =
      o.filter { case (k, v) => !(jsNameFields.contains(k) && v.isNull) }

  private val jsNameFields = Set("code", "module", "symbol")

  private def jsNamesJson(
    code: Option[String],
    module: Option[String],
    symbol: Option[String]
  ): List[(String, Json)] =
      code.map("code" -> _.asJson).toList ++ module.map("module" -> _.asJson).toList ++
          symbol.map("symbol" -> _.asJson).toList

  /** Representds data introduced by an unhandled data structure.
    */
  case class UnknownDef(
    name: String,
    typeFullName: String,
    lineNumber: Option[Int] = None,
    columnNumber: Option[Int] = None,
    label: String = "UNKNOWN"
  ) extends DefComponent

  implicit val unknownDefDecoder: Decoder[UnknownDef] = deriveDecoder[UnknownDef]
  implicit val unknownDefEncoder: Encoder[UnknownDef] = deriveEncoder[UnknownDef]

  // The following encoders make sure the object does follow ClassName: { properties ... } format but instead
  // is just { properties }. This makes it less automatically serializable but we have `label` to encode classes.

  implicit val encodeDefComponent: Encoder[DefComponent] = Encoder.instance {
      case local @ LocalDef(_, _, _, _, _)     => local.asJson
      case literal @ LiteralDef(_, _, _, _, _) => literal.asJson
      case call: CallDef                       => call.asJson
      case param @ ParamDef(_, _, _, _, _, _)  => param.asJson
      case unknown @ UnknownDef(_, _, _, _, _) => unknown.asJson
  }

  // The label names the kind. Trying each kind in turn would read every kind as a LocalDef, whose
  // fields every kind has, and drop the rest (a call's resolved method, a parameter's position).
  implicit val decodeDefComponent: Decoder[DefComponent] = Decoder.instance { c =>
      c.downField("label").as[Option[String]].flatMap {
          case Some("LOCAL")   => c.as[LocalDef]
          case Some("LITERAL") => c.as[LiteralDef]
          case Some("CALL")    => c.as[CallDef]
          case Some("PARAM")   => c.as[ParamDef]
          case Some("UNKNOWN") => c.as[UnknownDef]
          case _ =>
              List[Decoder[DefComponent]](
                Decoder[CallDef].widen,
                Decoder[ParamDef].widen,
                Decoder[LocalDef].widen,
                Decoder[LiteralDef].widen,
                Decoder[UnknownDef].widen
              ).reduceLeft(_.or(_)).apply(c)
      }
  }

  object DefComponent:

    val unresolvedCallPattern: Pattern = Pattern.compile("^(<unknown|ANY).*$")
    private val unknownMethodDeclCache = new TrieMap[String, DefComponent]()

    /** Attempts to generate an [[DefComponent]] from the given CPG node.
      *
      * @param node
      *   the CPG node.
      * @return
      *   an ID type pair with default values "UNKNOWN" if the respective properties for
      *   [[LocalDef]] could not be extracted.
      */
    def fromNode(
      node: StoredNode,
      definedCallNode: StoredNode,
      typeMap: Map[String, String] = Map.empty[String, String]
    ): DefComponent =
      var nodeType = (node.property(PropertyNames.TYPE_FULL_NAME, "ANY") +: node.property(
        PropertyNames.DYNAMIC_TYPE_HINT_FULL_NAME,
        Seq.empty[String]
      )).filterNot(_.matches("(ANY|UNKNOWN)")).headOption.getOrElse("ANY")
      if nodeType == "ANY" && definedCallNode.nonEmpty then
        definedCallNode match
          case x: Call =>
              val callName = x.code.takeWhile(_ != '(')
              if callName == "require" || x.methodFullName == "<operator>.fieldAccess"
              then
                nodeType = x.argument.last.code.replace("\"", "")
          case _ =>
              nodeType = "ANY"
      val typeFullName = typeMap.getOrElse(nodeType, nodeType)
      val lineNumber = Option(
        node.property(new PropertyKey[Integer](PropertyNames.LINE_NUMBER))
      ).map(_.toInt)
      val columnNumber = Option(
        node.property(new PropertyKey[Integer](PropertyNames.COLUMN_NUMBER))
      ).map(_.toInt)
      val isExternal =
          Option(node.property(new PropertyKey[Boolean](PropertyNames.IS_EXTERNAL)))
      node match
        case x: MethodParameterIn =>
            ParamDef(x.name, typeFullName, x.index, lineNumber, columnNumber)
        case x: Call if x.code.startsWith("new ") =>
            val typeName = x.code.stripPrefix("new ").takeWhile(!_.equals('('))
            CallDef(
              x.code.takeWhile(_ != '('),
              typeMap.getOrElse(typeName, x.typeFullName),
              typeMap.get(typeName),
              isExternal,
              lineNumber,
              columnNumber
            )
        case x: Call if unresolvedCallPattern.matcher(x.methodFullName).matches() =>
            val callName = x.code.takeWhile(_ != '(')
            CallDef(
              callName,
              typeFullName,
              Option(callName),
              isExternal,
              lineNumber,
              columnNumber
            )
        case x: Call =>
            val callName       = x.code.takeWhile(_ != '(')
            var resolvedMethod = Option(x.methodFullName)
            if callName == "require" && resolvedMethod.get == "<operator>.fieldAccess" then
              resolvedMethod = Option(x.code)
            CallDef(
              callName,
              typeFullName,
              resolvedMethod,
              isExternal,
              lineNumber,
              columnNumber
            )
        case x: Identifier => LocalDef(x.name, typeFullName, lineNumber, columnNumber)
        case x: Local      => LocalDef(x.name, typeFullName, lineNumber, columnNumber)
        case x: Literal    => LiteralDef(x.code, typeFullName, lineNumber, columnNumber)
        case x: Member     => LocalDef(x.name, typeFullName, lineNumber, columnNumber)
        case x: Method if x.callIn.nonEmpty =>
            // Name, type and position are the method's own, never a caller's: `callIn` order is
            // arbitrary, so anything taken from one of its calls comes from a random call site.
            val returnType = x.methodReturn.typeFullName
            CallDef(
              x.name,
              typeMap.getOrElse(returnType, returnType),
              Option(x.fullName),
              isExternal,
              lineNumber,
              columnNumber
            )
        case x: Method if x.annotation.nonEmpty =>
            val annotation = x.annotation.last
            CallDef(
              annotation.name,
              annotation.fullName,
              Option(annotation.code),
              isExternal,
              annotation.lineNumber.map(_.intValue()),
              annotation.columnNumber.map(_.intValue()),
              label = annotation.label
            )
        case x: Method =>
            // A method definition with no call-sites and no annotations in this CPG (e.g. a
            // top-level function or an entry-point only reachable from outside the analysed
            // source).  Represent it as a CallDef so the slice carries a typed, labelled entry
            // rather than falling through to an UnknownDef with label UNKNOWN and type ANY.
            CallDef(
              x.name,
              x.methodReturn.typeFullName,
              Option(x.fullName),
              isExternal,
              lineNumber,
              columnNumber
            )
        case x: AstNode =>
            var methodDecl = x.code.takeWhile(_ != ')')
            if methodDecl.contains("(") && !methodDecl.endsWith(")") then
              methodDecl = methodDecl + ")"
            if (methodDecl.contains("\n") || methodDecl.contains(
                "  "
              )) && methodDecl.contains("(")
            then
              methodDecl = methodDecl.takeWhile(_ != '(')
            methodDecl = methodDecl
                .replaceAll("\n", "")
                .replaceAll("\t", " ")
                .replaceAll("\\n", "")
                .replaceAll("\\t\\t", " ")
                .replaceAll("\\s+", " ")
            unknownMethodDeclCache.getOrElseUpdate(
              s"$methodDecl|$lineNumber|$columnNumber",
              UnknownDef(methodDecl, typeFullName, lineNumber, columnNumber)
            )
      end match
    end fromNode
  end DefComponent

  /** Call details in the usage slice.
    *
    * @param callName
    *   the name of the call.
    * @param resolvedMethod
    *   the method full name if the call is resolved.
    * @param paramTypes
    *   the observed parameter types.
    * @param returnType
    *   the observed return type.
    */
  sealed abstract class UsedCall(
    callName: String,
    resolvedMethod: Option[String],
    paramTypes: List[String],
    returnType: String,
    isExternal: Option[Boolean],
    lineNumber: Option[Int] = None,
    columnNumber: Option[Int] = None
  ):
    override def toString: String =
        s"$callName(${paramTypes.mkString(",")}):$returnType"

  /** Details related to an observed call.
    */
  case class ObservedCall(
    callName: String,
    resolvedMethod: Option[String],
    paramTypes: List[String],
    returnType: String,
    isExternal: Option[Boolean],
    lineNumber: Option[Int] = None,
    columnNumber: Option[Int] = None,
    code: Option[String] = None,
    module: Option[String] = None,
    symbol: Option[String] = None
  ) extends UsedCall(
        callName,
        resolvedMethod,
        paramTypes,
        returnType,
        isExternal,
        lineNumber,
        columnNumber
      )

  implicit val decodeObservedCall: Decoder[ObservedCall] =
      (c: HCursor) =>
          for
            x   <- c.downField("callName").as[String]
            m   <- c.downField("resolvedMethod").as[Option[String]]
            p   <- c.downField("paramTypes").as[List[String]]
            r   <- c.downField("returnType").as[String]
            ex  <- c.downField("isExternal").as[Option[Boolean]]
            lin <- c.downField("lineNumber").as[Option[Int]]
            col <- c.downField("columnNumber").as[Option[Int]]
            cd  <- c.downField("code").as[Option[String]]
            md  <- c.downField("module").as[Option[String]]
            sy  <- c.downField("symbol").as[Option[String]]
          yield ObservedCall(x, m, p, r, ex, lin, col, cd, md, sy)
  implicit val encodeObservedCall: Encoder[ObservedCall] =
      Encoder.instance { oc =>
          Json.fromFields(
            List(
              "callName"       -> oc.callName.asJson,
              "resolvedMethod" -> oc.resolvedMethod.asJson,
              "paramTypes"     -> oc.paramTypes.asJson,
              "returnType"     -> oc.returnType.asJson,
              "isExternal"     -> oc.isExternal.asJson,
              "lineNumber"     -> oc.lineNumber.asJson,
              "columnNumber"   -> oc.columnNumber.asJson
            ) ++ jsNamesJson(oc.code, oc.module, oc.symbol)
          )
      }

  /** Extends observed call with a specific argument in mind.
    *
    * @param position
    *   adds the argument position as either a named argument or positional argument.
    */
  case class ObservedCallWithArgPos(
    callName: String,
    resolvedMethod: Option[String],
    paramTypes: List[String],
    returnType: String,
    position: Either[String, Int],
    isExternal: Option[Boolean],
    lineNumber: Option[Int] = None,
    columnNumber: Option[Int] = None,
    code: Option[String] = None,
    module: Option[String] = None,
    symbol: Option[String] = None
  ) extends UsedCall(
        callName,
        resolvedMethod,
        paramTypes,
        returnType,
        isExternal,
        lineNumber,
        columnNumber
      ):
    override def toString: String = super.toString + " @ " + (position match
      case Left(namedArg) => namedArg
      case Right(argIdx)  => argIdx
    )
  end ObservedCallWithArgPos

  object ObservedCallWithArgPos:
    def fromObservedCall(oc: ObservedCall, pos: Either[String, Int]): ObservedCallWithArgPos =
        ObservedCallWithArgPos(
          oc.callName,
          oc.resolvedMethod,
          oc.paramTypes,
          oc.returnType,
          pos,
          oc.isExternal,
          oc.lineNumber,
          oc.columnNumber,
          oc.code,
          oc.module,
          oc.symbol
        )

  implicit val decodeObservedCallWithArgPos: Decoder[ObservedCallWithArgPos] =
      (c: HCursor) =>
          for
            x   <- c.downField("callName").as[String]
            m   <- c.downField("resolvedMethod").as[Option[String]]
            p   <- c.downField("paramTypes").as[List[String]]
            r   <- c.downField("returnType").as[String]
            ex  <- c.downField("isExternal").as[Option[Boolean]]
            lin <- c.downField("lineNumber").as[Option[Int]]
            col <- c.downField("columnNumber").as[Option[Int]]
            cd  <- c.downField("code").as[Option[String]]
            md  <- c.downField("module").as[Option[String]]
            sy  <- c.downField("symbol").as[Option[String]]
          yield
            val pos = c.downField("position").as[Int] match
              case Left(_) =>
                  c.downField("position").as[String] match
                    case Left(err) =>
                        throw new RuntimeException(
                          "Unable to decode `position` as the field is neither a string nor an integer",
                          err
                        )
                    case Right(argName) => Left(argName)
              case Right(argIdx) => Right(argIdx)
            ObservedCallWithArgPos(x, m, p, r, pos, ex, lin, col, cd, md, sy)
  implicit val encodeObservedCallWithArgPos: Encoder[ObservedCallWithArgPos] =
      Encoder.instance { oc =>
          Json.fromFields(
            List(
              "callName"       -> oc.callName.asJson,
              "resolvedMethod" -> oc.resolvedMethod.asJson,
              "paramTypes"     -> oc.paramTypes.asJson,
              "returnType"     -> oc.returnType.asJson,
              "position" -> (oc.position match
                case Left(argName) => argName.asJson
                case Right(argIdx) => argIdx.asJson
              ),
              "isExternal"   -> oc.isExternal.asJson,
              "lineNumber"   -> oc.lineNumber.asJson,
              "columnNumber" -> oc.columnNumber.asJson
            ) ++ jsNamesJson(oc.code, oc.module, oc.symbol)
          )
      }

  implicit val encodeUsedCall: Encoder[UsedCall] = Encoder.instance {
      case oc: ObservedCall            => oc.asJson
      case oca: ObservedCallWithArgPos => oca.asJson
  }

  implicit val decodeUsedCall: Decoder[UsedCall] =
      List[Decoder[UsedCall]](
        Decoder[ObservedCall].widen,
        Decoder[ObservedCallWithArgPos].widen
      ).reduceLeft(_.or(_))

  /** Describes types defined within the application.
    *
    * @param name
    *   name of the type.
    * @param fields
    *   the static or object fields.
    * @param procedures
    *   defined, named procedures within the type.
    */
  case class UserDefinedType(
    name: String,
    fields: List[LocalDef],
    procedures: List[ObservedCall],
    fileName: String = "",
    lineNumber: Option[Int] = None,
    columnNumber: Option[Int] = None
  )

  implicit val decodeUserDefinedType: Decoder[UserDefinedType] =
      (c: HCursor) =>
          for
            n   <- c.downField("name").as[String]
            f   <- c.downField("fields").as[List[LocalDef]]
            p   <- c.downField("procedures").as[List[ObservedCall]]
            fn  <- c.downField("fileName").as[String]
            lin <- c.downField("lineNumber").as[Option[Int]]
            col <- c.downField("columnNumber").as[Option[Int]]
          yield UserDefinedType(n, f, p, fn, lin, col)
  implicit val encodeUserDefinedType: Encoder[UserDefinedType] =
      Encoder.instance { case UserDefinedType(n, f, p, fn, lin, col) =>
          Json.obj(
            "name"         -> n.asJson,
            "fields"       -> f.asJson,
            "procedures"   -> p.asJson,
            "fileName"     -> fn.asJson,
            "lineNumber"   -> lin.asJson,
            "columnNumber" -> col.asJson
          )
      }

  /** Unicode in the source that hides what the code does: a name that looks like another name of
    * its file, or that the file spells differently from what it means (`unicode-confusable`,
    * `detail` naming the look-alikes or the spelling), bidirectional formatting characters in a
    * string or comment (`unicode-bidi-control`, `detail` the code points), or a Java Unicode escape
    * that ends a line, comment or literal (`unicode-hidden-code`, `name` the method, `detail` the
    * escapes).
    */
  case class SourceIntegrityFinding(
    kind: String,
    fileName: String,
    lineNumber: Option[Int],
    name: String,
    detail: String
  )

  implicit val encodeSourceIntegrityFinding: Encoder[SourceIntegrityFinding] =
      Encoder.instance { f =>
          Json.obj(
            "kind"       -> f.kind.asJson,
            "fileName"   -> f.fileName.asJson,
            "lineNumber" -> f.lineNumber.asJson,
            "name"       -> f.name.asJson,
            "detail"     -> f.detail.asJson
          )
      }

  implicit val decodeSourceIntegrityFinding: Decoder[SourceIntegrityFinding] =
      (c: HCursor) =>
          for
            kind   <- c.downField("kind").as[String]
            file   <- c.downField("fileName").as[String]
            line   <- c.downField("lineNumber").as[Option[Int]]
            name   <- c.downField("name").as[String]
            detail <- c.downField("detail").as[String]
          yield SourceIntegrityFinding(kind, file, line, name, detail)

  /** The program usage slices and UDTs.
    *
    * @param objectSlices
    *   the object slices under each procedure
    * @param userDefinedTypes
    *   the UDTs.
    * @param sourceIntegrity
    *   Unicode that hides what the code does; written only when there is some
    */
  case class ProgramUsageSlice(
    objectSlices: List[MethodUsageSlice],
    userDefinedTypes: List[UserDefinedType],
    sourceIntegrity: List[SourceIntegrityFinding] = Nil
  ) extends ProgramSlice:

    def toJson: String = this.asJson.noSpaces

    def toJsonPretty: String = this.asJson.spaces2

    override def toJsonFile(outFile: File): Unit =
      val writer = new BufferedWriter(new FileWriter(outFile.toJava))
      try
        writer.write("""{"objectSlices":[""")
        objectSlices.zipWithIndex.foreach { case (slice, i) =>
            if i > 0 then writer.write(",")
            writer.write(slice.asJson.noSpaces)
        }
        writer.write("""],"userDefinedTypes":[""")
        userDefinedTypes.zipWithIndex.foreach { case (udt, i) =>
            if i > 0 then writer.write(",")
            writer.write(udt.asJson.noSpaces)
        }
        writer.write("]")
        if sourceIntegrity.nonEmpty then
          writer.write(""","sourceIntegrity":""")
          writer.write(sourceIntegrity.asJson.noSpaces)
        writer.write("}")
      finally
        writer.close()
    end toJsonFile
  end ProgramUsageSlice

  implicit val decodeProgramUsageSlice: Decoder[ProgramUsageSlice] =
      (c: HCursor) =>
          for
            o <- c.downField("objectSlices").as[List[MethodUsageSlice]]
            u <- c.downField("userDefinedTypes").as[List[UserDefinedType]]
            s <- c.downField("sourceIntegrity").as[Option[List[SourceIntegrityFinding]]]
          yield ProgramUsageSlice(o, u, s.getOrElse(Nil))
  implicit val encodeProgramUsageSlice: Encoder[ProgramUsageSlice] = Encoder.instance {
      case ProgramUsageSlice(os, udts, integrity) =>
          val base = List("objectSlices" -> os.asJson, "userDefinedTypes" -> udts.asJson)
          Json.obj(
            (if integrity.isEmpty then base
             else base :+ ("sourceIntegrity" -> integrity.asJson))*
          )
  }
end slicing
