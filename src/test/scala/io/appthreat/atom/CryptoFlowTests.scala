package io.appthreat.atom

import better.files.File as BFile
import org.scalatest.matchers.should.Matchers
import org.scalatest.wordspec.AnyWordSpec

/** The crypto flows of `reachables --include-crypto` that need no sink, and calls that name their
  * own algorithm (atom#438).
  */
class CryptoFlowTests extends AnyWordSpec with Matchers:

  /** The code and line of the last node of each flow. */
  private def ends(
    language: String,
    fileName: String,
    source: String,
    crypto: Boolean = true
  ): List[(Int, String)] =
    val dir = BFile.newTemporaryDirectory("atomCryptoFlows")
    try
      val src = (dir / "src").createDirectories()
      (src / fileName).write(source)
      val slices = dir / "reachables.slices.json"
      val args = Array(
        "reachables",
        "--cache",
        "none",
        "-l",
        language,
        "-o",
        (dir / "app.atom").pathAsString,
        "-s",
        slices.pathAsString,
        src.pathAsString
      ) ++
          Option.when(crypto)("--include-crypto")
      withClue("atom reachables failed: ")(Atom.run(args).isRight shouldBe true)
      ujson.read(slices.contentAsString).arr.toList.map { flow =>
        val last = flow("flows").arr.last
        last("lineNumber").num.toInt -> last("code").str
      }.sorted
    finally dir.delete(swallowIOExceptions = true)
    end try
  end ends

  private val javascript =
      """const crypto = require("crypto");
      |function enc(key, data) {
      |  const c = crypto.createCipheriv("des-ede3-cbc", key, crypto.randomBytes(8));
      |  return c.update(data, "utf8", "hex") + c.final("hex");
      |}
      |function md5(data) {
      |  return crypto.createHash("md5").update(data).digest("hex");
      |}
      |function weakKey() {
      |  return crypto.generateKeyPairSync("rsa", { modulusLength: 1024 });
      |}
      |console.log(enc(process.argv[2], process.argv[3]), md5(process.argv[3]), weakKey());
      |""".stripMargin

  private val php = "<?php\nfunction h($data) {\n  return md5($data);\n}\n"

  "atom reachables --include-crypto" should {
      "keep the JavaScript crypto flows that no sink follows" in {
          ParserTools.astgenUnavailable.foreach(reason => cancel(reason))
          ends("js", "index.js", javascript).map(_._1).distinct shouldBe List(3, 7, 10)
      }

      "write a PHP call that names its own algorithm, once" in {
          ParserTools.phpUnavailable.foreach(reason => cancel(reason))
          ends("php", "a.php", php) shouldBe List(3 -> "md5($data)")
      }

      "write a Ruby digest call that names its own algorithm" in {
          ParserTools.rubyUnavailable.foreach(reason => cancel(reason))
          ends(
            "ruby",
            "app.rb",
            "require 'digest'\ndef digest_md5(data)\n  Digest::MD5.hexdigest(data)\nend\n"
          ).map(_._1) should contain(3)
      }

      "write a C key generation call that names its own algorithm" in {
          ends(
            "c",
            "main.c",
            """#include <openssl/rsa.h>
              |#include <openssl/bn.h>
              |RSA *weak_rsa(void) {
              |  RSA *rsa = RSA_new();
              |  BIGNUM *e = BN_new();
              |  BN_set_word(e, RSA_F4);
              |  RSA_generate_key_ex(rsa, 1024, e, NULL);
              |  return rsa;
              |}
              |""".stripMargin
          ).map(_._1) should contain(7)
      }

      "write none of these without --include-crypto" in {
          ParserTools.astgenUnavailable.foreach(reason => cancel(reason))
          ends("js", "index.js", javascript, crypto = false) shouldBe Nil
          ParserTools.phpUnavailable.foreach(reason => cancel(reason))
          ends("php", "a.php", php, crypto = false) shouldBe Nil
      }
  }
end CryptoFlowTests
