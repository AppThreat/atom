package io.appthreat.atom.slicing

import io.appthreat.dataflowengineoss.DefaultSemantics
import io.appthreat.dataflowengineoss.language.*
import io.appthreat.dataflowengineoss.semanticsloader.{PassThroughMapping, Semantics}
import io.shiftleft.codepropertygraph.Cpg
import io.shiftleft.codepropertygraph.generated.{Languages, PropertyNames}
import io.shiftleft.codepropertygraph.generated.nodes.*
import io.shiftleft.semanticcpg.language.*

import java.util.concurrent.*
import java.util.concurrent.atomic.AtomicBoolean
import scala.collection.concurrent.TrieMap

class DataFlowSlicing:

  implicit val resolver: ICallResolver = NoResolve
  protected val exec: ExecutorService =
      Executors.newVirtualThreadPerTaskExecutor()
  private val excludeOperatorCalls     = new AtomicBoolean(true)
  private val nodeCache                = new TrieMap[Long, SliceNode]()
  private var language: Option[String] = scala.compiletime.uninitialized

  /** Language-scoped semantics for the graph being sliced, built once per
    * [[calculateDataFlowSlice]] call. The slicing `repeat` invokes the DDG steps as bare `_.ddgIn`,
    * so the implicit default semantics is consulted for every step: it must be (a) built once, not
    * per step - a per-step rebuild of the table was measured at ~28 GB/s of garbage (4.5 TB in 155
    * s) while slicing libavformat - and (b) scoped to the graph's own language, so a C graph is not
    * matched against the Java summaries and vice versa.
    *
    * Volatile because `TrackDataFlowTask` reads it from the slicing thread pool: the write happens
    * before any task is submitted, but without it the workers are not guaranteed to see anything
    * but the uninitialised value.
    */
  @volatile private var graphSemantics: Semantics = scala.compiletime.uninitialized

  private def buildGraphSemantics(atom: Cpg): Semantics =
    val known = language.map(DefaultSemantics.flowsForLanguage).getOrElse(List.empty)
    // A node is left out of the slice when nothing says that it keeps its value. The operators of
    // Ruby leave their operands as they are, as `label` in `"echo #{label}"`.
    val extra = if language.contains(Languages.RUBYSRC) then
      known.map(s => s.copy(mappings = s.mappings :+ PassThroughMapping))
    else known
    val semantics = Semantics.fromList(DefaultSemantics().elements ++ extra)
    // Warm the regex-result cache once, up front: the per-step lookups below only read it,
    // and an unwarmed instance silently never matches regex semantics (the clamping macros).
    semantics.loadRegexSemantics(atom)
    semantics

  def calculateDataFlowSlice(atom: Cpg, config: DataFlowConfig): Option[DataFlowSlice] =
    language = atom.metaData.language.headOption
    graphSemantics = buildGraphSemantics(atom)
    excludeOperatorCalls.set(config.excludeOperatorCalls)

    val dataFlowSlice = (config.fileFilter match
      case Some(fileRegex) => atom.call.where(_.file.name(fileRegex))
      case None            => atom.call
    )
    .where(c => c.callee.isExternal)
        .flatMap {
            case c
                if excludeOperatorCalls.get() && (c.name.startsWith(
                  "<operator"
                ) || c.methodFullName.contains(
                  ".lambda$"
                ) || c.location.filename.contains("Exception") || c.methodFullName.contains(
                  ":program:"
                )) =>
                None
            case c => Some(c)
        }
        .map(c => exec.submit(new TrackDataFlowTask(config, c)))
        .flatMap(TimedGet)
        .reduceOption { (a, b) => DataFlowSlice(a.nodes ++ b.nodes, a.edges ++ b.edges) }
    nodeCache.clear()
    dataFlowSlice
  end calculateDataFlowSlice

  protected def TimedGet(dsf: Future[Option[DataFlowSlice]]): Option[DataFlowSlice] =
      try
        dsf.get(5, TimeUnit.SECONDS)
      catch
        case _: Throwable => None

  /** Convert cfg node to a sliceable node with backing cache
    */
  protected def fromCfgNode(cfgNode: CfgNode): SliceNode =
      nodeCache.getOrElseUpdate(cfgNode.id(), cfgNodeToSliceNode(cfgNode))

  protected def cfgNodeToSliceNode(cfgNode: CfgNode): SliceNode =
    val sliceNode = SliceNode(
      cfgNode.id(),
      cfgNode.label,
      code = cfgNode.code,
      parentMethodName = cfgNode.method.fullName,
      parentMethodSignature = cfgNode.method.signature,
      parentFileName = cfgNode.file.name.headOption.getOrElse(""),
      parentPackageName = cfgNode.method.location.packageName,
      parentClassName = cfgNode.method.location.className,
      lineNumber = cfgNode.lineNumber,
      columnNumber = cfgNode.columnNumber,
      tags = if cfgNode.tag.nonEmpty then cfgNode.tag.name.mkString(", ") else ""
    )
    cfgNode match
      case n: Call =>
          sliceNode.copy(
            name = n.name,
            fullName = n.methodFullName,
            isExternal = n.callee.isExternal.headOption.getOrElse(false),
            signature = n.callee.signature.headOption.getOrElse(""),
            typeFullName = n.typeFullName
          )
      case n: Method =>
          sliceNode.copy(
            name = n.name,
            fullName = n.fullName,
            isExternal = n.isExternal,
            signature = n.signature,
            typeFullName = n.methodReturn.typeFullName
          )
      case n: Return =>
          sliceNode.copy(name = "RET", typeFullName = n.method.methodReturn.typeFullName)
      case n: MethodRef => sliceNode.copy(name = n.methodFullName, code = n.code)
      case n: TypeRef   => sliceNode.copy(name = n.typeFullName, code = n.code)
      case n: Block =>
          var typeFullName = n.property(PropertyNames.TYPE_FULL_NAME, "")
          if typeFullName == "ANY" then
            if n.code.startsWith("[") then typeFullName = "Array"
            else if n.code.startsWith("{") then typeFullName = "Object"
          sliceNode.copy(
            name = n.property(PropertyNames.NAME, ""),
            fullName = n.property(PropertyNames.FULL_NAME, ""),
            isExternal = n.property(PropertyNames.IS_EXTERNAL, false),
            typeFullName = typeFullName,
            signature = n.property(PropertyNames.SIGNATURE, "")
          )
      case n: Identifier =>
          var typeFullName = n.property(PropertyNames.TYPE_FULL_NAME, "")
          if typeFullName == "ANY" then
            if n.code.startsWith("[") then typeFullName = "Array"
            else if n.code.startsWith("{") then typeFullName = "Object"
          sliceNode.copy(
            name = n.property(PropertyNames.NAME, ""),
            fullName = n.property(PropertyNames.FULL_NAME, ""),
            isExternal = n.property(PropertyNames.IS_EXTERNAL, false),
            typeFullName = typeFullName,
            signature = n.property(PropertyNames.SIGNATURE, "")
          )
      case n =>
          sliceNode.copy(
            name = n.property(PropertyNames.NAME, ""),
            fullName = n.property(PropertyNames.FULL_NAME, ""),
            isExternal = n.property(PropertyNames.IS_EXTERNAL, false),
            typeFullName = n.property(PropertyNames.TYPE_FULL_NAME, ""),
            signature = n.property(PropertyNames.SIGNATURE, "")
          )
    end match
  end cfgNodeToSliceNode

  private class TrackDataFlowTask(config: DataFlowConfig, c: Call)
      extends Callable[Option[DataFlowSlice]]:
    override def call(): Option[DataFlowSlice] =
      implicit val semantics: Semantics = graphSemantics
      val sinks =
          config.sinkPatternFilter.map(filter => c.argument.code(filter).l).getOrElse(
            c.argument.filterNot(_.isBlock).l
          )
      // Slow operation
      val sliceNodes = sinks.repeat(_.ddgIn)(using _.maxDepth(config.sliceDepth).emit).dedup.l
      // This is required to create paths
      val sliceNodesIdSet = sliceNodes.id.toSet
      // Lazily set up the rest if the filters are satisfied
      lazy val sliceEdges = sliceNodes
          .flatMap(_.outE)
          .filter(x => sliceNodesIdSet.contains(x.inNode().id()))
          .map { e => SliceEdge(e.outNode().id(), e.inNode().id(), e.label()) }
          .toSet
      lazy val slice = Option(DataFlowSlice(sliceNodes.map(fromCfgNode).toSet, sliceEdges))
      if sliceNodes.isEmpty || sliceNodes.size > config.sliceNodesLimit then None else slice
  end TrackDataFlowTask
end DataFlowSlicing
