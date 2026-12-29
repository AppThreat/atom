package io.appthreat.atom

import better.files.File as BFile
import org.scalatest.matchers.should.Matchers
import org.scalatest.wordspec.AnyWordSpec

/** The crypto flows of `reachables --include-crypto` that need no sink, and calls that name their
  * own algorithm (atom#438).
  */
class CryptoFlowTests extends AnyWordSpec with Matchers:

  /** The line and code of the nodes of each flow. */
  private def flows(
    language: String,
    sources: Map[String, String],
    crypto: Boolean = true
  ): List[List[(Int, String)]] =
    val dir = BFile.newTemporaryDirectory("atomCryptoFlows")
    try
      val src = (dir / "src").createDirectories()
      sources.foreach((name, source) => (src / name).write(source))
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
          flow("flows").arr.toList.map(n => n("lineNumber").num.toInt -> n("code").str)
      }
    finally dir.delete(swallowIOExceptions = true)
    end try
  end flows

  /** The code and line of the last node of each flow. */
  private def ends(
    language: String,
    fileName: String,
    source: String,
    crypto: Boolean = true
  ): List[(Int, String)] =
      flows(language, Map(fileName -> source), crypto).map(_.last).sorted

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

      "start a flow at an exported function's parameter when no input reaches the operation" in {
          ParserTools.astgenUnavailable.foreach(reason => cancel(reason))
          val files = Map(
            "seal.ts" ->
                """export async function seal(data: Uint8Array, key: CryptoKey) {
                  |  return crypto.subtle.encrypt({ name: 'AES-GCM' }, key, data);
                  |}
                  |async function internal(data: Uint8Array, key: CryptoKey) {
                  |  return crypto.subtle.sign('HMAC', key, data);
                  |}
                  |""".stripMargin,
            "index.ts" -> "import { seal } from './seal.js';\nexport const all = [seal];\n"
          )
          val sources = flows("js", files).map(flow => flow.head -> flow.last)
          // `data` and `key` of the exported function, none for the function nothing exports
          // the algorithm's literal reaches the operation too, so it is one of the sources
          sources.filter(_._2._2.startsWith("crypto.subtle.encrypt")).map(_._1._2).toSet shouldBe
              Set("AES-GCM", "data: Uint8Array", "key: CryptoKey")
          sources.filter(_._2._2.startsWith("crypto.subtle.sign")).map(_._1._2)
              .filter(_.startsWith("data:")) shouldBe Nil
          flows("js", files, crypto = false) shouldBe Nil
      }

      "start such a flow past a shorter path that is checked" in {
          ParserTools.astgenUnavailable.foreach(reason => cancel(reason))
          val files = Map(
            "seal.js" ->
                """export function seal(text, key, raw) {
                  |  let data = parseInt(text);
                  |  if (raw) {
                  |    const given = text;
                  |    const trimmed = given.trim();
                  |    const lowered = trimmed.toLowerCase();
                  |    const kept = lowered.normalize();
                  |    data = kept;
                  |  }
                  |  return crypto.subtle.encrypt({ name: 'AES-GCM' }, key, data);
                  |}
                  |export function sealNumber(number, key) {
                  |  const data = parseInt(number);
                  |  return crypto.subtle.encrypt({ name: 'AES-GCM' }, key, data);
                  |}
                  |""".stripMargin,
            "index.js" ->
                """import { seal, sealNumber } from './seal.js';
                  |export const all = [seal, sealNumber];
                  |""".stripMargin
          )
          val starts = flows("js", files).map(_.head._2).toSet
          starts should contain("text")
          starts should not contain "number"
      }

      "write none of these without --include-crypto" in {
          ParserTools.astgenUnavailable.foreach(reason => cancel(reason))
          ends("js", "index.js", javascript, crypto = false) shouldBe Nil
          ParserTools.phpUnavailable.foreach(reason => cancel(reason))
          ends("php", "a.php", php, crypto = false) shouldBe Nil
      }
  }
end CryptoFlowTests
