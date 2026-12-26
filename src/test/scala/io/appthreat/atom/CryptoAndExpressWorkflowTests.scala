package io.appthreat.atom

import better.files.File as BFile
import org.scalatest.matchers.should.Matchers
import org.scalatest.wordspec.AnyWordSpec

/** End-to-end atom verification for `chen#355` (multi-language crypto reachability flows) and
  * `chen#359` (CommonJS callable default requires such as `express()`).
  */
class CryptoAndExpressWorkflowTests extends AnyWordSpec with Matchers:

  private def runAtom(args: Seq[String]): Unit =
    val result = Atom.run(args.toArray)
    withClue(s"atom ${args.mkString(" ")} failed: "):
      result.isRight shouldBe true

  private def flowTexts(sliceFile: BFile): Seq[String] =
    val json = ujson.read(sliceFile.contentAsString)
    val arr = json match
      case a: ujson.Arr => a.arr.toSeq
      case o: ujson.Obj => o.value("reachables").arr.toSeq
      case _            => Seq.empty
    arr.map { entry =>
        entry("flows").arr.toSeq.map(_("code").str).mkString(" -> ")
    }

  "atom reachables --include-crypto" should {
      "report Java MessageDigest, Signature, KeyPairGenerator, Cipher and Mac flows" in {
          BFile.usingTemporaryDirectory("atomCryptoJava") { dir =>
            val src = (dir / "src" / "main" / "java" / "demo").createDirectories()
            (src / "Crypto.java").write(
              """package demo;
                |import java.security.KeyPairGenerator;
                |import java.security.MessageDigest;
                |import java.security.Signature;
                |import javax.crypto.Cipher;
                |import javax.crypto.KeyGenerator;
                |import javax.crypto.Mac;
                |import javax.crypto.SecretKey;
                |public class Crypto {
                |  public byte[] digest(byte[] data) throws Exception {
                |    return MessageDigest.getInstance("SHA-256").digest(data);
                |  }
                |  public byte[] sign(byte[] data) throws Exception {
                |    KeyPairGenerator kpg = KeyPairGenerator.getInstance("RSA");
                |    kpg.initialize(2048);
                |    Signature s = Signature.getInstance("SHA256withRSA");
                |    s.initSign(kpg.generateKeyPair().getPrivate());
                |    s.update(data);
                |    return s.sign();
                |  }
                |  public byte[] tag(byte[] data, SecretKey key) throws Exception {
                |    Mac m = Mac.getInstance("HmacSHA256");
                |    m.init(key);
                |    return m.doFinal(data);
                |  }
                |  public byte[] seal(byte[] data) throws Exception {
                |    KeyGenerator kg = KeyGenerator.getInstance("AES");
                |    SecretKey key = kg.generateKey();
                |    Cipher c = Cipher.getInstance("AES/GCM/NoPadding");
                |    c.init(Cipher.ENCRYPT_MODE, key);
                |    return c.doFinal(data);
                |  }
                |}
                |""".stripMargin
            )
            val atomOut  = dir / "app.atom"
            val sliceOut = dir / "reachables.json"
            runAtom(Seq(
              "reachables",
              "--cache",
              "none",
              "--include-crypto",
              "-l",
              "java",
              "-o",
              atomOut.pathAsString,
              "-s",
              sliceOut.pathAsString,
              dir.pathAsString
            ))
            val flows = flowTexts(sliceOut)
            flows.exists(f => f.contains("SHA-256") && f.contains("digest")) shouldBe true
            flows.exists(f => f.contains("SHA256withRSA") && f.contains("sign")) shouldBe true
            flows.exists(f => f.contains("RSA") && f.contains("generateKeyPair")) shouldBe true
            flows.exists(f => f.contains("HmacSHA256") && f.contains("doFinal")) shouldBe true
            flows.exists(f =>
                f.contains("AES/GCM/NoPadding") && f.contains("doFinal")
            ) shouldBe true
          }
      }

      "report Python cryptography, hmac, hashlib and jwt flows" in {
          BFile.usingTemporaryDirectory("atomCryptoPy") { dir =>
            (dir / "crypto_app.py").write(
              """import hashlib
                |import hmac
                |import os
                |import jwt
                |from cryptography.hazmat.primitives import hashes
                |from cryptography.hazmat.primitives.asymmetric import ec, x25519
                |from cryptography.hazmat.primitives.ciphers.aead import AESGCM
                |from cryptography.hazmat.primitives.kdf.hkdf import HKDF
                |
                |def seal(data):
                |    key = AESGCM.generate_key(bit_length=256)
                |    return AESGCM(key).encrypt(os.urandom(12), data, None)
                |
                |def agree(peer):
                |    mine = x25519.X25519PrivateKey.generate()
                |    shared = mine.exchange(peer)
                |    return HKDF(algorithm=hashes.SHA256(), length=32, salt=None, info=b"x").derive(shared)
                |
                |def sign(data):
                |    key = ec.generate_private_key(ec.SECP256R1())
                |    return key.sign(data, ec.ECDSA(hashes.SHA384()))
                |
                |def tag(key, data):
                |    return hmac.new(key, data, hashlib.sha256).digest()
                |
                |def token(payload, secret):
                |    return jwt.encode(payload, secret, algorithm="HS256")
                |""".stripMargin
            )
            val atomOut  = dir / "app.atom"
            val sliceOut = dir / "reachables.json"
            runAtom(Seq(
              "reachables",
              "--cache",
              "none",
              "--include-crypto",
              "-l",
              "python",
              "-o",
              atomOut.pathAsString,
              "-s",
              sliceOut.pathAsString,
              dir.pathAsString
            ))
            val flows = flowTexts(sliceOut)
            flows.exists(f => f.contains("AESGCM") && f.contains("encrypt")) shouldBe true
            flows.exists(f => f.contains("SHA256") && f.contains("derive")) shouldBe true
            flows.exists(f =>
                f.contains("SECP256R1") && f.contains("generate_private_key")
            ) shouldBe true
            flows.exists(f => f.contains("SHA384") && f.contains("sign")) shouldBe true
            flows.exists(f => f.contains("exchange")) shouldBe true
            flows.exists(f => f.contains("hashlib.sha256") && f.contains("digest")) shouldBe true
            flows.exists(f => f.contains("HS256") && f.contains("encode")) shouldBe true
          }
      }

      "report a named algorithm that reaches no operation as a flow of its own" in {
          BFile.usingTemporaryDirectory("atomCryptoStandalone") { dir =>
            (dir / "app.py").write(
              """import hashlib
                |from cryptography.hazmat.primitives.hashes import SHA1, SHA512
                |from cryptography.hazmat.primitives.twofactor.hotp import HOTP
                |
                |class H:
                |    ALG = SHA1()
                |    def __init__(self, k):
                |        self._h = HOTP(k, 6, self.ALG)
                |
                |def nested(k):
                |    return HOTP(k, 8, SHA512())
                |
                |def digest(data):
                |    signer = hashlib.sha1(data)
                |    signer.update(data)
                |    return signer.digest()
                |""".stripMargin
            )
            val atomOut  = dir / "app.atom"
            val sliceOut = dir / "reachables.json"
            val args = Seq(
              "reachables",
              "--cache",
              "none",
              "-l",
              "python",
              "-o",
              atomOut.pathAsString,
              "-s",
              sliceOut.pathAsString,
              dir.pathAsString
            )
            runAtom(args :+ "--include-crypto")
            val flows = flowTexts(sliceOut)
            // the class attribute, which no flow reaches
            flows.count(_ == "SHA1()") shouldBe 1
            flows.count(_ == "HOTP(k, 6, self.ALG)") shouldBe 1
            // an algorithm written inside a reported algorithm call has no entry of its own
            flows.count(_ == "HOTP(k, 8, SHA512())") shouldBe 1
            flows should not contain "SHA512()"
            // `sha1(data)` starts the flows into `update` and `digest`, so it is not repeated alone
            flows should not contain "hashlib.sha1(data)"
            flows.exists(_.startsWith("hashlib.sha1(data) -> ")) shouldBe true
            // the standalone entries follow the source order
            flows.filter(f => f == "SHA1()" || f.startsWith("HOTP")) shouldBe
                Seq("SHA1()", "HOTP(k, 6, self.ALG)", "HOTP(k, 8, SHA512())")

            runAtom(args)
            flowTexts(sliceOut).filter(f => f == "SHA1()" || f.startsWith("HOTP")) shouldBe empty
          }
      }

      "report a Cipher that nothing consumes, showing its algorithm and mode" in {
          BFile.usingTemporaryDirectory("atomCryptoCipher") { dir =>
            (dir / "app.py").write(
              """import os
                |from cryptography.hazmat.primitives.ciphers import Cipher, algorithms, modes
                |from cryptography.hazmat.primitives.ciphers.algorithms import AES
                |from cryptography.hazmat.primitives.ciphers.modes import CTR
                |
                |def build():
                |    return Cipher(AES(os.urandom(32)), CTR(os.urandom(16)))
                |
                |class Holder:
                |    def __init__(self, key, iv):
                |        self.cipher = Cipher(algorithms.AES(key), modes.CTR(iv))
                |""".stripMargin
            )
            val atomOut  = dir / "app.atom"
            val sliceOut = dir / "reachables.json"
            runAtom(Seq(
              "reachables",
              "--cache",
              "none",
              "--include-crypto",
              "-l",
              "python",
              "-o",
              atomOut.pathAsString,
              "-s",
              sliceOut.pathAsString,
              dir.pathAsString
            ))
            val flows = flowTexts(sliceOut)
            // the outer call states the cipher and the mode, so its parts are not repeated
            (flows should contain).theSameElementsInOrderAs(Seq(
              "Cipher(AES(os.urandom(32)), CTR(os.urandom(16)))",
              "Cipher(algorithms.AES(key), modes.CTR(iv))"
            ))
          }
      }

      "report C OpenSSL crypto flows" in {
          BFile.usingTemporaryDirectory("atomCryptoC") { dir =>
            (dir / "crypto.c").write(
              """void seal(void *ctx, const unsigned char *key, const unsigned char *iv) {
                |  EVP_EncryptInit_ex(ctx, EVP_aes_256_gcm(), 0, key, iv);
                |}
                |void digest_buf(const unsigned char *data, int len, unsigned char *md, unsigned int *md_len) {
                |  EVP_Digest(data, len, md, md_len, EVP_sha256(), 0);
                |}
                |""".stripMargin
            )
            val atomOut  = dir / "app.atom"
            val sliceOut = dir / "reachables.json"
            runAtom(Seq(
              "reachables",
              "--cache",
              "none",
              "--include-crypto",
              "-l",
              "c",
              "-o",
              atomOut.pathAsString,
              "-s",
              sliceOut.pathAsString,
              dir.pathAsString
            ))
            val flows = flowTexts(sliceOut)
            flows.exists(f =>
                f.contains("EVP_aes_256_gcm") && f.contains("EVP_EncryptInit_ex")
            ) shouldBe true
            flows.exists(f => f.contains("EVP_sha256") && f.contains("EVP_Digest")) shouldBe true
          }
      }
  }

  "atom usages on CommonJS express()" should {
      val expressServer =
          """const express = require("express");
            |
            |const app = express();
            |app.get("/", (req, res) => {
            |  res.send("hello");
            |});
            |app.listen(3000);
            |""".stripMargin

      "resolve express() to express:default with module express even without node_modules" in {
          ParserTools.astgenUnavailable.foreach(reason => cancel(reason))
          BFile.usingTemporaryDirectory("atomExpressNoTypes") { dir =>
            val projectDir = (dir / "proj").createDirectories()
            (projectDir / "server.js").write(expressServer)
            val atomOut  = dir / "app.atom"
            val sliceOut = dir / "usages.json"
            runAtom(Seq(
              "usages",
              "--cache",
              "none",
              "-l",
              "javascript",
              "-o",
              atomOut.pathAsString,
              "-s",
              sliceOut.pathAsString,
              projectDir.pathAsString
            ))
            val json   = ujson.read(sliceOut.contentAsString)
            val usages = json("objectSlices").arr.flatMap(_("usages").arr).toSeq
            val expressCallTargets = usages
                .map(_("targetObj"))
                .filter(t => t.obj.get("resolvedMethod").contains(ujson.Str("express:default")))
            expressCallTargets should not be empty
            expressCallTargets.head.obj.get("module") shouldBe Some(ujson.Str("express"))
            expressCallTargets.head.obj.get("symbol") shouldBe Some(ujson.Str("default"))
          }
      }

      "name app, app.get, app.listen and res.send after express when @types/express is installed" in {
          ParserTools.astgenUnavailable.foreach(reason => cancel(reason))
          BFile.usingTemporaryDirectory("atomExpressWithTypes") { dir =>
            val projectDir = (dir / "proj").createDirectories()
            (projectDir / "server.js").write(expressServer)
            val coreDir =
                (projectDir / "node_modules" / "@types" / "express-serve-static-core")
                    .createDirectories()
            (coreDir / "index.d.ts").write(
              """export interface Request { body: any; }
                |export interface Response { send(body?: any): this; }
                |export interface Express {
                |  get(path: string, handler: (req: Request, res: Response) => void): this;
                |  listen(port: number): void;
                |}
                |""".stripMargin
            )
            val expressDir =
                (projectDir / "node_modules" / "@types" / "express").createDirectories()
            (expressDir / "index.d.ts").write(
              """import * as core from "express-serve-static-core";
                |declare function e(): core.Express;
                |declare namespace e {
                |  export var json: () => any;
                |  export interface Express extends core.Express {}
                |  export interface Request extends core.Request {}
                |  export interface Response extends core.Response {}
                |}
                |export = e;
                |""".stripMargin
            )
            val atomOut  = dir / "app.atom"
            val sliceOut = dir / "usages.json"
            runAtom(Seq(
              "usages",
              "--cache",
              "none",
              "-l",
              "javascript",
              "-o",
              atomOut.pathAsString,
              "-s",
              sliceOut.pathAsString,
              projectDir.pathAsString
            ))
            val json   = ujson.read(sliceOut.contentAsString)
            val usages = json("objectSlices").arr.flatMap(_("usages").arr).toSeq

            val allResolved = usages.flatMap { u =>
              val tgt = u.obj.get("targetObj").flatMap(_.obj.get("resolvedMethod")).filterNot(
                _.isNull
              ).map(_.str)
              val inv = u.obj.get("invokedCalls").map(
                _.arr.flatMap(_.obj.get("resolvedMethod")).filterNot(_.isNull).map(_.str)
              ).getOrElse(Nil)
              val arg = u.obj.get("argToCalls").map(
                _.arr.flatMap(_.obj.get("resolvedMethod")).filterNot(_.isNull).map(_.str)
              ).getOrElse(Nil)
              tgt.toSeq ++ inv ++ arg
            }.toSet

            (allResolved should contain).allOf(
              "express:default",
              "express:Express:get",
              "express:Express:listen",
              "express:Response:send"
            )

            val appTarget = usages
                .map(_("targetObj"))
                .find(t => t.obj.get("name").contains(ujson.Str("app")))
            appTarget.flatMap(_.obj.get("typeFullName")).map(_.str) shouldBe Some("express:Express")
          }
      }
  }
end CryptoAndExpressWorkflowTests
