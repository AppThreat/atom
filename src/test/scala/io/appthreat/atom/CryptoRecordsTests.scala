package io.appthreat.atom

import better.files.File as BFile
import org.scalatest.matchers.should.Matchers
import org.scalatest.wordspec.AnyWordSpec

/** The TLS setting records `reachables --include-crypto` writes beside its slices (atom#431,
  * cdxgen#4962), for each language chen tags them in.
  */
class CryptoRecordsTests extends AnyWordSpec with Matchers:

  private case class Record(
    line: Int,
    setting: String,
    values: List[(String, String)],
    objectId: String,
    call: String,
    use: Option[String],
    conditional: Boolean,
    via: Option[String]
  )

  private def records(language: String, fileName: String, source: String): List[Record] =
    val dir = BFile.newTemporaryDirectory("atomCryptoRecords")
    try
      val src = (dir / "src").createDirectories()
      (src / fileName).write(source)
      val slices = dir / "reachables.slices.json"
      def run(): String =
        val result = Atom.run(Array(
          "reachables",
          "--cache",
          "none",
          "--include-crypto",
          "-l",
          language,
          "-o",
          (dir / "app.atom").pathAsString,
          "-s",
          slices.pathAsString,
          src.pathAsString
        ))
        withClue("atom reachables failed: ")(result.isRight shouldBe true)
        (dir / "reachables.slices.crypto.json").contentAsString
      val first = run()
      // the same tree gives the same file
      run() shouldBe first
      val json = ujson.read(first)
      json("version").num.toInt shouldBe 1
      json("records").arr.toList.map { r =>
        r("type").str shouldBe "tls-setting"
        r("file").str should endWith(fileName)
        Record(
          r("line").num.toInt,
          r("setting").str,
          r("values").arr.toList.map(v => v("value").str -> v("kind").str),
          r("objectId").str.split(':').takeRight(2).mkString(":"),
          r("call").str,
          r.obj.get("use").map(_.str),
          r.obj.get("conditional").exists(_.bool),
          r.obj.get("via").map(_.str.split(':').takeRight(2).head)
        )
      }
    finally dir.delete(swallowIOExceptions = true)
    end try
  end records

  private def settings(found: List[Record]) =
      found.map(r => (r.line, r.setting, r.values))

  private def literal(values: String*)  = values.toList.map(_ -> "literal")
  private def constant(values: String*) = values.toList.map(_ -> "constant")

  "atom reachables --include-crypto" should {
      "record Java TLS settings with the values the source fixes" in {
          val found = records(
            "java",
            "Tls.java",
            """package demo;
              |import javax.net.ssl.*;
              |
              |public class Tls {
              |  static final String OLD = "TLSv1";
              |  private static final String[] GROUPS = {"secp256r1", "x25519"};
              |  String proto = "TLSv1.2";
              |
              |  void legacy(SSLSocket s, SSLEngine e, String p) throws Exception {
              |    SSLContext c = SSLContext.getInstance("TLSv1");
              |    SSLContext d = SSLContext.getInstance(OLD);
              |    SSLContext f = SSLContext.getInstance(p);
              |    SSLParameters sp = new SSLParameters();
              |    sp.setProtocols(new String[]{"TLSv1.1", OLD});
              |    sp.setNamedGroups(GROUPS);
              |    String[] suites = {"TLS_RSA_WITH_3DES_EDE_CBC_SHA"};
              |    sp.setCipherSuites(suites);
              |    s.setEnabledProtocols(new String[]{proto});
              |    e.setEnabledCipherSuites(lookup());
              |    System.setProperty("jdk.tls.namedGroups", "secp256r1,x25519");
              |    String chosen = "TLSv1";
              |    if (p != null) chosen = "TLSv1.3";
              |    s.setEnabledProtocols(new String[]{chosen});
              |  }
              |  String[] lookup() { return new String[0]; }
              |  void neg(Local l) {
              |    l.setProtocols(new String[]{"TLSv1"});
              |  }
              |  static class Local {
              |    void setProtocols(String[] p) {}
              |  }
              |}
              |""".stripMargin
          )

          settings(found) shouldBe List(
            (10, "protocol", literal("TLSv1")),
            (11, "protocol", constant("TLSv1")),
            (12, "protocol", List("p" -> "parameter")),
            (14, "protocols", literal("TLSv1.1") ++ constant("TLSv1")),
            (15, "groups", constant("secp256r1", "x25519")),
            (17, "cipher-suites", constant("TLS_RSA_WITH_3DES_EDE_CBC_SHA")),
            (18, "protocols", List("proto" -> "unknown")),
            (19, "cipher-suites", List("lookup()" -> "unknown")),
            (20, "groups", literal("secp256r1,x25519")),
            (23, "protocols", List("chosen" -> "unknown"))
          )
          // the settings made on one SSLParameters object share its definition
          found.filter(r => r.line >= 14 && r.line <= 17).map(_.objectId).distinct should
              have size 1
          found.map(_.call) should contain("javax.net.ssl.SSLParameters.setNamedGroups")
      }

      "record Python TLS settings and join those made on one context" in {
          val found = records(
            "python",
            "app.py",
            """import ssl
              |import urllib3
              |from ssl import PROTOCOL_TLSv1
              |from urllib3.util.ssl_ import create_urllib3_context
              |
              |MIN = ssl.TLSVersion.TLSv1
              |CIPHERS = "DES-CBC3-SHA:HIGH"
              |
              |def legacy():
              |    ctx = ssl.SSLContext(ssl.PROTOCOL_TLSv1)
              |    ctx.minimum_version = MIN
              |    ctx.set_ciphers(CIPHERS)
              |    local = "prime256v1"
              |    ctx.set_ecdh_curve(local)
              |    ctx.options |= ssl.OP_NO_TLSv1_3
              |    return ctx
              |
              |def modern(v):
              |    ctx = ssl.create_default_context()
              |    ctx.minimum_version = v
              |    u = create_urllib3_context(ssl_version=PROTOCOL_TLSv1, ciphers="AES128-SHA")
              |    pool = urllib3.PoolManager(ssl_context=ctx)
              |    return ctx
              |
              |class Other:
              |    def set_ciphers(self, x):
              |        pass
              |
              |def neg():
              |    o = Other()
              |    o.minimum_version = 2
              |    o.set_ciphers("RC4")
              |    return "ssl.SSLContext(ssl.PROTOCOL_TLSv1)"
              |""".stripMargin
          )

          settings(found) shouldBe List(
            (10, "protocol", constant("ssl.PROTOCOL_TLSv1")),
            (11, "min-version", constant("ssl.TLSVersion.TLSv1")),
            (12, "cipher-suites", constant("DES-CBC3-SHA:HIGH")),
            (14, "groups", constant("prime256v1")),
            (15, "options", constant("ssl.OP_NO_TLSv1_3")),
            (19, "context", Nil),
            (20, "min-version", List("v" -> "parameter")),
            (21, "cipher-suites", literal("AES128-SHA")),
            (21, "protocol", constant("ssl.PROTOCOL_TLSv1")),
            (22, "context-use", List("ctx" -> "unknown"))
          )
          val legacy = found.filter(r => r.line >= 10 && r.line <= 15)
          legacy.map(_.objectId).distinct shouldBe List(legacy.head.objectId)
          val modern = found.filter(r => r.line == 19 || r.line == 20 || r.line == 22)
          modern.map(_.objectId).distinct should have size 1
          modern.head.objectId should not be legacy.head.objectId
      }

      "record C TLS settings, reading macros, constants and group arrays" in {
          val found = records(
            "c",
            "tls.c",
            """#include <openssl/ssl.h>
              |#include <curl/curl.h>
              |#define MY_GROUPS "P-256"
              |static const char *kCiphers = "DES-CBC3-SHA";
              |void legacy(SSL_CTX *ctx, SSL *ssl, SSL_CONF_CTX *cctx, CURL *curl, const char *user) {
              |  SSL_CTX_set_min_proto_version(ctx, TLS1_VERSION);
              |  SSL_CTX_set_cipher_list(ctx, kCiphers);
              |  SSL_CTX_set1_groups_list(ctx, MY_GROUPS);
              |  int nids[] = {NID_X9_62_prime256v1, NID_secp384r1};
              |  SSL_CTX_set1_groups(ctx, nids, 2);
              |  SSL_set1_groups_list(ssl, user);
              |  SSL_set_min_proto_version(ssl, 0x0301);
              |  SSL_CONF_cmd(cctx, "MinProtocol", "TLSv1.1");
              |  curl_easy_setopt(curl, CURLOPT_SSLVERSION, CURL_SSLVERSION_TLSv1_0);
              |  char list[64];
              |  build(list);
              |  SSL_CTX_set1_groups_list(ctx, list);
              |}
              |""".stripMargin
          )

          settings(found) shouldBe List(
            (6, "min-version", constant("TLS1_VERSION")),
            (7, "cipher-suites", constant("DES-CBC3-SHA")),
            (8, "groups", constant("P-256")),
            (10, "groups", constant("NID_X9_62_prime256v1", "NID_secp384r1")),
            (11, "groups", List("user" -> "parameter")),
            (12, "min-version", literal("0x0301")),
            (13, "min-version", literal("TLSv1.1")),
            (14, "protocol", constant("CURL_SSLVERSION_TLSv1_0")),
            (17, "groups", List("list" -> "unknown"))
          )
          val onCtx = found.filter(r => Set(6, 7, 8, 10, 17).contains(r.line))
          onCtx.map(_.objectId).distinct should have size 1
      }

      "record PHP TLS settings from calls and option arrays" in {
          val found = records(
            "php",
            "tls.php",
            """<?php
              |const CIPHERS = 'DES-CBC3-SHA';
              |function legacy($host) {
              |  $m = STREAM_CRYPTO_METHOD_TLSv1_0_CLIENT;
              |  $ctx = stream_context_create(['ssl' => ['crypto_method' => $m, 'ciphers' => CIPHERS]]);
              |  $ch = curl_init();
              |  curl_setopt($ch, CURLOPT_SSLVERSION, CURL_SSLVERSION_TLSv1_0);
              |  curl_setopt($ch, CURLOPT_SSL_CIPHER_LIST, 'RC4-SHA');
              |  curl_setopt($ch, CURLOPT_URL, $host);
              |  stream_context_set_option($ctx, 'ssl', 'ciphers', 'HIGH');
              |}
              |function neg($x) {
              |  $x->curl_setopt(1, CURLOPT_SSLVERSION, 1);
              |  stream_context_create(['http' => ['method' => 'GET']]);
              |}
              |""".stripMargin
          )

          settings(found) shouldBe List(
            (5, "cipher-suites", constant("DES-CBC3-SHA")),
            (5, "protocol", constant("STREAM_CRYPTO_METHOD_TLSv1_0_CLIENT")),
            (7, "protocol", constant("CURL_SSLVERSION_TLSv1_0")),
            (8, "cipher-suites", literal("RC4-SHA")),
            (10, "cipher-suites", literal("HIGH"))
          )
          found.filter(r => r.line == 7 || r.line == 8).map(_.objectId).distinct should
              have size 1
      }

      "record Ruby TLS settings" in {
          val found = records(
            "ruby",
            "tls.rb",
            """require "openssl"
              |require "net/http"
              |CIPHERS = "DES-CBC3-SHA"
              |def legacy
              |  ctx = OpenSSL::SSL::SSLContext.new
              |  ctx.min_version = OpenSSL::SSL::TLS1_VERSION
              |  ctx.ciphers = CIPHERS
              |  ctx.ecdh_curves = "P-256:X25519"
              |  ctx.ssl_version = :TLSv1
              |  ctx.set_params(max_version: :TLS1_2)
              |  ctx
              |end
              |""".stripMargin
          )

          settings(found) shouldBe List(
            (6, "min-version", constant("OpenSSL::SSL::TLS1_VERSION")),
            (7, "cipher-suites", constant("DES-CBC3-SHA")),
            (8, "groups", literal("P-256:X25519")),
            (9, "protocol", literal(":TLSv1")),
            (10, "max-version", literal(":TLS1_2"))
          )
          found.map(_.objectId).distinct should have size 1
      }

      "say whether a Java context is used by clients or servers" in {
          val found = records(
            "java",
            "Roles.java",
            """package demo;
              |import javax.net.ssl.*;
              |import java.net.http.HttpClient;
              |
              |public class Roles {
              |  private SSLContext kept;
              |  Object roles(int port) throws Exception {
              |    SSLContext a = SSLContext.getInstance("TLSv1.2");
              |    a.init(null, null, null);
              |    a.getSocketFactory();
              |    SSLContext b = SSLContext.getInstance("TLSv1.2");
              |    b.getServerSocketFactory();
              |    SSLContext c = SSLContext.getInstance("TLSv1.2");
              |    SSLEngine e = c.createSSLEngine();
              |    e.setUseClientMode(false);
              |    SSLContext d = SSLContext.getInstance("TLSv1.2");
              |    HttpClient.newBuilder().sslContext(d).build();
              |    SSLContext f = SSLContext.getInstance("TLSv1.2");
              |    register(f);
              |    SSLContext g = SSLContext.getInstance("TLSv1.2");
              |    g.getSocketFactory();
              |    g.getServerSocketFactory();
              |    SSLContext h = SSLContext.getInstance("TLSv1.2");
              |    h.getSocketFactory();
              |    return h;
              |  }
              |  SSLContext chained() throws Exception {
              |    SSLContext.getInstance("TLSv1.2").getSocketFactory();
              |    kept = SSLContext.getInstance("TLSv1.2");
              |    kept.getSocketFactory();
              |    return null;
              |  }
              |  SSLContext open() throws Exception {
              |    return SSLContext.getInstance("TLSv1.2");
              |  }
              |  void register(SSLContext x) {}
              |}
              |""".stripMargin
          )

          found.map(r => r.line -> r.use) shouldBe List(
            8  -> Some("client"),
            11 -> Some("server"),
            13 -> Some("server"),
            16 -> Some("client"),
            18 -> None,
            20 -> None,
            23 -> None,
            28 -> Some("client"),
            29 -> Some("client"),
            34 -> None
          )
      }

      "follow a parameter to the callers of a method only it can be reached from" in {
          val found = records(
            "java",
            "Helpers.java",
            """package demo;
              |import javax.net.ssl.*;
              |
              |public class Helpers {
              |  private final String cipher;
              |  private String late = "TLSv1";
              |  Helpers() { this.cipher = "TLS_RSA_WITH_AES_128_CBC_SHA"; }
              |  void change() { late = "TLSv1.3"; }
              |
              |  private void pin(SSLSocket s, String version) {
              |    s.setEnabledProtocols(new String[]{version});
              |  }
              |  private void same(SSLSocket s, String version) {
              |    s.setEnabledProtocols(new String[]{version});
              |  }
              |  public void open(SSLSocket s, String version) {
              |    s.setEnabledProtocols(new String[]{version});
              |  }
              |  private void passedOn(SSLSocket s, String version) {
              |    s.setEnabledProtocols(new String[]{version});
              |  }
              |  void use(SSLSocket s, String chosen) {
              |    pin(s, "TLSv1");
              |    pin(s, "TLSv1.2");
              |    same(s, "TLSv1.1");
              |    same(s, "TLSv1.1");
              |    open(s, "TLSv1");
              |    passedOn(s, "TLSv1");
              |    java.util.function.BiConsumer<SSLSocket, String> ref = this::passedOn;
              |    s.setEnabledCipherSuites(new String[]{cipher});
              |    s.setEnabledProtocols(new String[]{late});
              |    if (chosen != null) { s.setEnabledProtocols(new String[]{"TLSv1.3"}); }
              |  }
              |}
              |""".stripMargin
          )

          found.map(r => (r.line, r.values, r.via.isDefined, r.conditional)) shouldBe List(
            (11, constant("TLSv1"), true, false),
            (11, constant("TLSv1.2"), true, false),
            (14, constant("TLSv1.1"), false, false),
            (17, List("version" -> "parameter"), false, false),
            (20, List("version" -> "parameter"), false, false),
            (30, constant("TLS_RSA_WITH_AES_128_CBC_SHA"), false, false),
            (31, List("late" -> "unknown"), false, false),
            (32, literal("TLSv1.3"), false, true)
          )
      }

      "follow Python helpers and fields set only in __init__" in {
          val found = records(
            "python",
            "helpers.py",
            """import ssl
              |
              |def _pin(ctx: ssl.SSLContext, version):
              |    ctx.minimum_version = version
              |
              |def shared(ctx: ssl.SSLContext, version):
              |    ctx.maximum_version = version
              |
              |def use():
              |    _pin(ssl.create_default_context(), ssl.TLSVersion.TLSv1)
              |    shared(ssl.create_default_context(), ssl.TLSVersion.TLSv1_2)
              |
              |class Client:
              |    def __init__(self):
              |        self.ciphers = "AES128-SHA"
              |        self.groups = "X25519"
              |    def reset(self):
              |        self.groups = "prime256v1"
              |    def open(self):
              |        ctx = ssl.create_default_context()
              |        ctx.set_ciphers(self.ciphers)
              |        ctx.set_ecdh_curve(self.groups)
              |""".stripMargin
          )

          settings(found).filterNot(_._2 == "context") shouldBe List(
            (4, "min-version", constant("ssl.TLSVersion.TLSv1")),
            (7, "max-version", List("version" -> "parameter")),
            (21, "cipher-suites", constant("AES128-SHA")),
            (22, "groups", List("self.groups" -> "unknown"))
          )
      }

      "follow a C static helper, and no function whose address is taken" in {
          val found = records(
            "c",
            "helpers.c",
            """#include <openssl/ssl.h>
              |static void pin(SSL_CTX *ctx, int version) {
              |  SSL_CTX_set_min_proto_version(ctx, version);
              |}
              |static void held(SSL_CTX *ctx, int version) {
              |  SSL_CTX_set_max_proto_version(ctx, version);
              |}
              |void open(SSL_CTX *ctx, int version) {
              |  SSL_CTX_set_min_proto_version(ctx, version);
              |}
              |void use(SSL_CTX *ctx) {
              |  pin(ctx, TLS1_VERSION);
              |  held(ctx, TLS1_2_VERSION);
              |  void (*table)(SSL_CTX *, int) = held;
              |  open(ctx, TLS1_VERSION);
              |}
              |""".stripMargin
          )

          settings(found) shouldBe List(
            (3, "min-version", constant("TLS1_VERSION")),
            (6, "max-version", List("version" -> "parameter")),
            (9, "min-version", List("version" -> "parameter"))
          )
      }

      "record the options that switch versions off and back on" in {
          val found = records(
            "python",
            "options.py",
            """import ssl
              |
              |def configure(mask, flag):
              |    ctx = ssl.create_default_context()
              |    ctx.options |= ssl.OP_NO_TLSv1 | ssl.OP_NO_TLSv1_1
              |    ctx.options &= ~ssl.OP_NO_TLSv1
              |    ctx.options &= ~mask
              |    ctx.options = ssl.OP_NO_TLSv1_3
              |    if flag:
              |        ctx.options |= ssl.OP_NO_TLSv1_2
              |""".stripMargin
          )

          found.filter(_.setting.startsWith("options"))
              .map(r => (r.line, r.setting, r.values.map(_._1), r.conditional)) shouldBe List(
            (5, "options", List("ssl.OP_NO_TLSv1", "ssl.OP_NO_TLSv1_1"), false),
            (6, "options-cleared", List("ssl.OP_NO_TLSv1"), false),
            (7, "options-cleared", List("~mask"), false),
            (8, "options-replaced", List("ssl.OP_NO_TLSv1_3"), false),
            (10, "options", List("ssl.OP_NO_TLSv1_2"), true)
          )
      }

      "record C options and the branch a setting is in" in {
          val found = records(
            "c",
            "options.c",
            """#include <openssl/ssl.h>
              |void configure(SSL_CTX *ctx, long mask, int legacy) {
              |  SSL_CTX_set_options(ctx, SSL_OP_NO_TLSv1 | SSL_OP_NO_TLSv1_1);
              |  SSL_CTX_clear_options(ctx, SSL_OP_NO_TLSv1);
              |  SSL_CTX_clear_options(ctx, mask);
              |  if (SSL_CTX_set_min_proto_version(ctx, TLS1_2_VERSION) != 1) return;
              |  if (legacy) SSL_CTX_set_max_proto_version(ctx, TLS1_2_VERSION);
              |}
              |""".stripMargin
          )

          found.map(r => (r.line, r.setting, r.values.map(_._1), r.conditional)) shouldBe List(
            (3, "options", List("SSL_OP_NO_TLSv1", "SSL_OP_NO_TLSv1_1"), false),
            (4, "options-cleared", List("SSL_OP_NO_TLSv1"), false),
            (5, "options-cleared", List("mask"), false),
            (6, "min-version", List("TLS1_2_VERSION"), false),
            (7, "max-version", List("TLS1_2_VERSION"), true)
          )
      }

      "leave the reachables slices without the TLS tag" in {
          BFile.usingTemporaryDirectory("atomCryptoTags") { dir =>
            (dir / "app.py").write(
              """import ssl
                |from flask import Flask, request
                |
                |app = Flask(__name__)
                |
                |@app.route("/")
                |def index():
                |    ctx = ssl.create_default_context()
                |    ctx.set_ciphers(request.args.get("c"))
                |    return ""
                |""".stripMargin
            )
            val slices = dir / "reachables.slices.json"
            Atom.run(Array(
              "reachables",
              "--cache",
              "none",
              "-l",
              "python",
              "-o",
              (dir / "app.atom").pathAsString,
              "-s",
              slices.pathAsString,
              dir.pathAsString
            )).isRight shouldBe true
            (slices.contentAsString should not).include("crypto-tls-config")
            (dir / "reachables.slices.crypto.json").exists shouldBe false
          }
      }
  }
end CryptoRecordsTests
