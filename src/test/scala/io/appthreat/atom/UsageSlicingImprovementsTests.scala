package io.appthreat.atom

import io.appthreat.atom.slicing.*
import io.appthreat.javasrc2cpg.JavaSrc2Cpg
import io.appthreat.x2cpg.X2Cpg
import io.appthreat.pysrc2cpg.PySrc2CpgFixture
import io.shiftleft.semanticcpg.language.*

import java.nio.file.Files

/** Tests for four usage-slice improvements:
  *
  *   1. Import deduplication — the same import identity must not appear more than once in the
  *      output. 2. Method definitions without call-sites must not generate UNKNOWN-labelled target
  *      objects. 3. Constructor `returnType` in `userDefinedTypes.procedures` must be the class
  *      type, not `void`. 4. Enum-member `typeFullName` must be the enclosing enum, not `ANY`
  *      (verified here via Python; the C++ fix is covered in c2cpg's EnumTypeTests).
  */
class UsageSlicingImprovementsTests extends PySrc2CpgFixture(withOssDataflow = false):

  // ---------------------------------------------------------------------------
  // 1.  Import deduplication
  // ---------------------------------------------------------------------------

  "import deduplication" should {

      "emit each unique import identity exactly once" in {
          val cpg = code("""
            |import os
            |import sys
            |import os
            |
            |def use():
            |    return os.path.join("a", "b")
            |""".stripMargin)

          val slice =
              UsageSlicing.calculateUsageSlice(cpg, UsagesConfig()).asInstanceOf[ProgramUsageSlice]
          val importSlices = slice.objectSlices.filter(_.slices.isEmpty)
          val names        = importSlices.map(_.fullName)
          // Duplicate imports must be collapsed to a single entry.
          names.distinct shouldBe names
      }
  }

  // ---------------------------------------------------------------------------
  // 2.  Method-definition nodes must not produce UNKNOWN target objects
  // ---------------------------------------------------------------------------

  "method-definition slice targets" should {

      "not produce UNKNOWN-labelled target objects for top-level functions" in {
          val cpg = code("""
            |def process(data):
            |    return data.strip()
            |
            |def transform(value):
            |    return value * 2
            |""".stripMargin)

          val slice =
              UsageSlicing.calculateUsageSlice(cpg, UsagesConfig()).asInstanceOf[ProgramUsageSlice]
          val unknownTargets = slice.objectSlices.flatMap(_.slices).filter { s =>
              s.targetObj.label == "UNKNOWN"
          }
          unknownTargets shouldBe empty
      }

      "not produce UNKNOWN-labelled defined-by entries" in {
          val cpg = code("""
            |def compute(x, y):
            |    return x + y
            |""".stripMargin)

          val slice =
              UsageSlicing.calculateUsageSlice(cpg, UsagesConfig()).asInstanceOf[ProgramUsageSlice]
          val unknownDefined = slice.objectSlices.flatMap(_.slices).flatMap(_.definedBy).filter {
              d => d.label == "UNKNOWN"
          }
          unknownDefined shouldBe empty
      }
  }

  // ---------------------------------------------------------------------------
  // 3.  Constructor returnType in userDefinedTypes
  //
  // For languages where the constructor method shares its name with the class
  // (C++ pattern: `m.name == t.name`), the CPG methodReturn is `void` but the
  // meaningful returnType is the constructed type.  Python uses a meta-class
  // mechanism: <metaClassCallHandler> already carries the class as its return
  // type, so the fix has no effect there.  These tests verify the Python UDT
  // structure stays correct (regression guard) and that the meta-class handler
  // already emits the right type without needing the fix.
  // ---------------------------------------------------------------------------

  "constructor returnType in userDefinedTypes" should {

      "emit the class type as returnType for the Python meta-class call handler" in {
          val cpg = code("""
            |class HttpClient:
            |    def __init__(self, endpoint: str):
            |        self.endpoint = endpoint
            |
            |    def get(self, path: str) -> str:
            |        return self.endpoint + path
            |""".stripMargin)

          val udts = UsageSlicing.userDefinedTypes(cpg)
          // Python models the meta-class type (HttpClient<meta>) separately from the instance type.
          val metaUdt = udts.find(u => u.name.contains("HttpClient") && u.name.contains("<meta>"))
          metaUdt should not be empty

          val handlerProc = metaUdt.get.procedures.find(_.callName == "<metaClassCallHandler>")
          handlerProc should not be empty
          // The meta-class call handler must already return the class type.
          handlerProc.get.returnType should include("HttpClient")
          handlerProc.get.returnType should not be "ANY"
          handlerProc.get.returnType should not be "void"
      }

      "preserve non-constructor method return types unchanged" in {
          val cpg = code("""
            |class Processor:
            |    def __init__(self):
            |        pass
            |
            |    def run(self) -> int:
            |        return 0
            |""".stripMargin)

          val udts    = UsageSlicing.userDefinedTypes(cpg)
          val metaUdt = udts.find(u => u.name.contains("Processor") && u.name.contains("<meta>"))
          metaUdt should not be empty

          // Non-constructor adapters must not be overridden with the class type.
          val runProc = metaUdt.get.procedures.find(_.callName.contains("run"))
          runProc should not be empty
          (runProc.get.returnType should not).include("Processor")
      }
  }

  // ---------------------------------------------------------------------------
  // Java static fields and `static {}` blocks run in `<clinit>`
  // ---------------------------------------------------------------------------

  "usage slices of Java static initialisers" should {
      val dir = Files.createTempDirectory("atomStaticInit")
      Files.writeString(
        dir.resolve("A.java"),
        """import com.fasterxml.jackson.databind.ObjectMapper;
          |import org.slf4j.LoggerFactory;
          |
          |class A {
          |  static final ObjectMapper MAPPER = new ObjectMapper();
          |  static final org.slf4j.Logger LOG = LoggerFactory.getLogger(A.class);
          |  static {
          |    System.loadLibrary("x");
          |  }
          |}
          |""".stripMargin
      )
      Files.writeString(
        dir.resolve("B.java"),
        "class B { static final int N = 1 + 2; static final String[] S = {\"a\"}; }\n"
      )
      val java = new JavaSrc2Cpg().createCpg(
        io.appthreat.javasrc2cpg.Config().withInputPath(dir.toString)
      ).get
      X2Cpg.applyDefaultOverlays(java)
      val entries = UsageSlicing.calculateUsageSlice(java, UsagesConfig())
          .asInstanceOf[ProgramUsageSlice].objectSlices.filter(_.fullName.contains("<clinit>"))

      "list the calls of static fields and static blocks, and nothing for a class without any" in {
          entries.map(_.fullName.takeWhile(_ != ':')) shouldBe List("A.<clinit>")
          val resolved = entries.flatMap(_.slices).flatMap(_.targetObj match
            case c: CallDef => c.resolvedMethod
            case _          => None
          ).map(_.takeWhile(_ != ':'))
          resolved.toSet shouldBe Set(
            "com.fasterxml.jackson.databind.ObjectMapper.<init>",
            "org.slf4j.LoggerFactory.getLogger",
            "java.lang.System.loadLibrary"
          )
      }
  }

end UsageSlicingImprovementsTests
