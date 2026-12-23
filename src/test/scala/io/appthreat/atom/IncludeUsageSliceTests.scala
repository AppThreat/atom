package io.appthreat.atom

import io.appthreat.atom.slicing.*
import io.appthreat.c2cpg.testfixtures.CCodeToCpgSuite
import io.circe.syntax.*

/** A C/C++ include's usages slice names the file the include resolved to and whether it is a system
  * include, so an SBOM tool can tell which package provides the header.
  */
class IncludeUsageSliceTests extends CCodeToCpgSuite:

  private val cpg = code(
    """
      |#include "lib/api.h"
      |#include <no_such_system_header.h>
      |static int local_helper(void) { return 1; }
      |int main(void) { return api() + local_helper(); }
      |""".stripMargin,
    "main.c"
  ).moreCode("int api(void);\n", "lib/api.h")

  private lazy val slices =
      UsageSlicing.calculateUsageSlice(cpg, UsagesConfig()).asInstanceOf[ProgramUsageSlice]
          .objectSlices

  private def includeSlice(header: String) =
      slices.find(s => s.fullName == header && s.fileName.endsWith("main.c")).get

  "an include's usages slice" should {
      "name the file the include resolved to" in {
          val api = includeSlice("lib/api.h")
          api.resolvedPath.map(_.replace('\\', '/')).get should endWith("/lib/api.h")
          api.isSystem shouldBe None
      }

      "list the functions the includer calls that the header declares" in {
          includeSlice("lib/api.h").importedSymbols shouldBe Some(List("api"))
          includeSlice("no_such_system_header.h").importedSymbols shouldBe None
      }

      "mark a system include, with no path when it did not resolve" in {
          val system = includeSlice("no_such_system_header.h")
          system.isSystem shouldBe Some(true)
          system.resolvedPath shouldBe None
      }

      "carry the include fields in JSON only on include slices" in {
          val api = includeSlice("lib/api.h").asJson
          api.hcursor.downField("resolvedPath").as[String].isRight shouldBe true
          api.hcursor.downField("importedSymbols").as[List[String]].toOption shouldBe
              Some(List("api"))
          api.hcursor.downField("isSystem").succeeded shouldBe false
          val method = slices.find(_.fullName == "main").get.asJson
          method.hcursor.downField("resolvedPath").succeeded shouldBe false
          method.hcursor.downField("isSystem").succeeded shouldBe false
          // and read back, include and method slices alike
          api.as[MethodUsageSlice].toOption.flatMap(_.resolvedPath) shouldBe
              includeSlice("lib/api.h").resolvedPath
          method.as[MethodUsageSlice].toOption shouldBe slices.find(_.fullName == "main")
      }
  }

  "the usages slice of code outside any function" should {
      val globals = code(
        """
          |#include <curl/curl.h>
          |static CURL *handle = curl_easy_init();
          |static int table[] = {1, 2, 3};
          |int main() { curl_easy_cleanup(handle); return 0; }
          |""".stripMargin,
        "init.cpp"
      ).moreCode("int counter;\nint read_counter() { return counter; }\n", "plain.cpp")

      lazy val entries =
          UsageSlicing.calculateUsageSlice(globals, UsagesConfig()).asInstanceOf[ProgramUsageSlice]
              .objectSlices.filter(_.fullName.endsWith("<global>"))

      "list the calls of a namespace-scope initialiser" in {
          val init = entries.find(_.fullName == "init.cpp:<global>").get
          init.slices.flatMap(_.definedBy).map(_.name) should contain("curl_easy_init")
          init.slices.map(_.targetObj.name) should not contain "<global>"
      }

      "have no entry for a file with no call outside its functions, nor for the includes" in {
          entries.map(_.fullName) shouldBe List("init.cpp:<global>")
      }
  }
end IncludeUsageSliceTests
