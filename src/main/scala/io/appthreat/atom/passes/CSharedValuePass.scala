package io.appthreat.atom.passes

import io.appthreat.dataflowengineoss.passes.reachingdef.{
    GlobalVariableDefUsePass,
    MemberDefUsePass
}
import io.appthreat.dataflowengineoss.queryengine.CallSemantics
import io.appthreat.dataflowengineoss.semanticsloader.{FlowMapping, ParameterNode, Semantics}
import io.shiftleft.codepropertygraph.Cpg
import io.shiftleft.codepropertygraph.generated.{EdgeTypes, Languages, Operators}
import io.shiftleft.codepropertygraph.generated.nodes.*
import io.shiftleft.passes.CpgPass
import io.shiftleft.semanticcpg.language.*
import overflowdb.BatchedUpdate.CreateEdge
import overflowdb.Edge

import scala.collection.mutable
import scala.jdk.CollectionConverters.*

/** Links what one C or C++ function writes to a global variable, or a member function to a data
  * member, to the reads in other functions.
  *
  * chen's [[GlobalVariableDefUsePass]] and [[MemberDefUsePass]] find the writes and the reads and
  * pair each with each, which for a handle or a scratch buffer used all over a program makes tens
  * of thousands of edges. This pass keeps the pairs a value can follow:
  *
  *   - the write changes the variable. A number passed to a call by value is not changed, nor is an
  *     argument that the function called only reads,
  *   - the written value is not replaced before the function ends or calls one that reads it,
  *   - the read does not see a value that its own function has assigned on every path to it, with
  *     no call of a function that writes the variable in between,
  *   - the two are not in files that each have a `main` function, which makes them parts of
  *     different programs.
  *
  * A variable with more than [[CSharedValuePass.MaxPairs]] pairs left is linked within each file
  * only, and not at all where one file has more than that.
  */
class CSharedValuePass(atom: Cpg)(implicit semantics: Semantics) extends CpgPass(atom):

  import CSharedValuePass.*

  // The frontend gives a member that is named without `this->` the type of its class.
  private lazy val memberTypes: Map[String, String] =
      atom.member.map(m => s"${m.typeDecl.fullName}.${m.name}" -> m.typeFullName).toMap

  private lazy val filesWithMain: Set[String] =
      atom.method.isExternal(false).nameExact("main").filename.toSet

  override def run(dstGraph: DiffGraphBuilder): Unit =
      if atom.metaData.language.exists(l => l == Languages.NEWC || l == Languages.C) then
        Seq(new GlobalVariableDefUsePass(atom), new MemberDefUsePass(atom)).foreach { pass =>
          val candidates = new DiffGraphBuilder
          pass.run(candidates)
          candidates.iterator().asScala.collect { case edge: CreateEdge => edge }
              .toList.groupBy(variableOf)
              .foreach { (variable, edges) =>
                  withinLimit(pairsToFollow(variable, edges)).foreach(pair =>
                      dstGraph.addEdge(
                        pair.write,
                        pair.read,
                        pair.edge.label,
                        pair.edge.propertiesAndKeys*
                      )
                  )
              }
        }

  private def pairsToFollow(variable: String, edges: List[CreateEdge]): List[Pair] =
    val pairs =
        edges.map(e => Pair(e, e.src.asInstanceOf[Expression], e.dst.asInstanceOf[Expression]))
            .filter(p => mayShareProgram(p.write, p.read))
    val writes  = pairs.map(_.write).distinct.filter(changes(_, variable))
    val reads   = pairs.map(_.read).distinct.filterNot(isReplaced)
    val writing = methodsRunning(writes)
    val reading = methodsRunning(reads)
    val leaving = writes.filter { write =>
      val start = assignmentOf(write).orElse(write.inCall.headOption).getOrElse(write)
      walk(start, assignmentOf(write).flatMap(targetOf).getOrElse(write), _._cfgOut, reading)
    }.toSet
    val arriving = reads.filter(read => walk(read, read, _._cfgIn, writing)).toSet
    pairs.filter(p => leaving(p.write) && arriving(p.read))

  private def mayShareProgram(write: Expression, read: Expression): Boolean =
      write.method.filename == read.method.filename ||
          !filesWithMain(write.method.filename) || !filesWithMain(read.method.filename)

  /** Whether the write gives the variable a value to follow. */
  private def changes(write: Expression, variable: String): Boolean =
      assignmentOf(write) match
        case Some(assignment) => !assignment.argumentOption(2).exists(_.isInstanceOf[Literal])
        case None             => write.inCall.exists(mayChange(_, write, variable))

  /** Whether the function called may write through the argument. Where nothing is known of it, it
    * may write there what its other arguments hold.
    */
  private def mayChange(call: Call, argument: Expression, variable: String): Boolean =
    val index   = argument.argumentIndex
    val callees = call.callee(using NoResolve).l
    val params  = callees.parameter.index(index).l
    val known   = CallSemantics.of(call).toList
    if Numbers.contains(memberTypes.getOrElse(variable, typeOf(argument))) then
      params.exists(_.typeFullName.contains("&"))
    else if known.nonEmpty then
      known.exists(_.mappings.exists {
          case FlowMapping(ParameterNode(`index`, _), _) => false
          case FlowMapping(_, ParameterNode(`index`, _)) => true
          case _                                         => false
      })
    else if callees.exists(!_.isExternal) then !params.forall(p => ToConstant.matches(p.code))
    else
      !OnlyReading.contains(call.name) && call.argument.exists {
          case _: Literal => false
          case other      => other != argument
      }

  /** Whether the control flow from `start` comes to an end of the function, or to a call that may
    * run one of `others`, before the variable is assigned anew.
    */
  private def walk(
    start: CfgNode,
    variable: Expression,
    next: StoredNode => Iterator[StoredNode],
    others: Set[Long]
  ): Boolean =
    val seen  = mutable.HashSet(start.id())
    val queue = mutable.Queue[StoredNode](start)
    var found = false
    while !found && queue.nonEmpty do
      next(queue.dequeue()).filter(n => seen.add(n.id())).foreach {
          case _: Method | _: MethodReturn                  => found = true
          case call: Call if runs(call, others)             => found = true
          case call: Call if isAssignmentTo(call, variable) =>
          case node                                         => queue.enqueue(node)
      }
    found
end CSharedValuePass

object CSharedValuePass:

  /** As many as chen allows a PHP variable between files. */
  val MaxPairs: Int = 500

  /** Removes the links from the loaded graph, for the rules that follow values within one function.
    */
  def unlink(atom: Cpg): Unit =
      atom.graph.edges(EdgeTypes.REACHING_DEF).asScala.filter(isLink).toList.foreach(_.remove())

  /** Whether the edge is between two functions and is not one of a static member, which links two
    * field accesses.
    */
  private def isLink(edge: Edge): Boolean =
      (edge.outNode(), edge.inNode()) match
        case (write: Expression, read: Expression) =>
            !(isFieldAccess(write) && isFieldAccess(read)) && write.method != read.method
        case _ => false

  private def isFieldAccess(node: Expression): Boolean = node match
    case call: Call =>
        call.name == Operators.fieldAccess || call.name == Operators.indirectFieldAccess
    case _ => false

  private case class Pair(edge: CreateEdge, write: Expression, read: Expression)

  /** Library functions that chen has no summary of and that leave their arguments as they are. */
  private val OnlyReading = Set(
    "access",
    "dprintf",
    "execvp",
    "fopen",
    "fprintf",
    "fputs",
    "lstat",
    "open",
    "perror",
    "printf",
    "puts",
    "stat",
    "syslog",
    "system",
    "unlink",
    "write"
  )

  /** A parameter that points or refers to what the function may not change: `const char *name`. */
  private val ToConstant = """[^*&]*\bconst\b[^*&]*[*&][^*&]*""".r

  private val PointerCall = "<operator>.pointerCall"

  private val Numbers = Set(
    "bool",
    "_Bool",
    "char",
    "signed char",
    "unsigned char",
    "short",
    "unsigned short",
    "int",
    "unsigned",
    "unsigned int",
    "long",
    "unsigned long",
    "long long",
    "unsigned long long",
    "size_t",
    "ssize_t",
    "off_t",
    "float",
    "double"
  )

  /** The name of a global variable, or the class and name of a member. */
  private def variableOf(edge: CreateEdge): String = edge.propertiesAndKeys(1).toString

  private def withinLimit(pairs: List[Pair]): List[Pair] =
      if pairs.sizeIs <= MaxPairs then pairs
      else
        pairs.filter(p => p.write.method.filename == p.read.method.filename)
            .groupBy(_.write.method.filename).values
            .filter(_.sizeIs <= MaxPairs).flatten.toList

  /** The assignment that is `node`, as chen gives the write of a member, or has it as its target.
    */
  private def assignmentOf(node: Expression): Option[Call] = node match
    case call: Call if isAssignment(call) => Some(call)
    case _ => node.inCall.headOption.filter(c => isAssignment(c) && node.argumentIndex == 1)

  private def isAssignment(call: Call): Boolean =
      call.name.startsWith("<operator>.assignment") ||
          call.name.startsWith("<operators>.assignment")

  /** Whether the variable is only named there to be given a new value. */
  private def isReplaced(read: Expression): Boolean =
      assignmentOf(read).exists(_.name == Operators.assignment)

  private def targetOf(assignment: Call): Option[Expression] = assignment.argumentOption(1)

  private def isAssignmentTo(call: Call, variable: Expression): Boolean =
      call.name == Operators.assignment && targetOf(call).exists(target =>
          target.code.stripPrefix("this->") == variable.code.stripPrefix("this->") &&
              declarationOf(target) == declarationOf(variable)
      )

  private def declarationOf(node: Expression): Option[Local] =
      node._refOut.collectFirst { case local: Local => local }

  private def typeOf(node: Expression): String = node match
    case identifier: Identifier => identifier.typeFullName
    case call: Call             => call.typeFullName
    case _                      => ""

  /** The functions that contain one of the nodes, and those that call them, also through others. */
  private def methodsRunning(nodes: List[Expression]): Set[Long] =
    val found = mutable.HashSet.empty[Long]
    val queue = mutable.Queue.from(nodes.map(_.method))
    while queue.nonEmpty do
      val method = queue.dequeue()
      if found.add(method.id()) then queue.enqueueAll(method.caller(using NoResolve))
    found.toSet

  /** Whether the call may run one of the functions. One without a known function, as through a
    * pointer, may run any.
    */
  private def runs(call: Call, methods: Set[Long]): Boolean =
      (!call.name.startsWith("<operator") || call.name == PointerCall) && {
          val callees = call.callee(using NoResolve).l
          callees.isEmpty || callees.exists(m => methods(m.id()))
      }
end CSharedValuePass
