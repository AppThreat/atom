# Lesson 10: Cryptography Usage Analysis (`reachables --include-crypto`)

### Learning Objective

Find every place a cryptographic operation is configured with a weak or surprising algorithm, by computing the flows from algorithm specifications (literals, enum constants, named parameters) into the calls that generate keys, digests, signatures and ciphertexts.

### Pre-requisites

- **JDK 23+** and a built `atom`.
- **A target project** in any language atom reads; the crypto taggers cover Java and JVM bytecode, JavaScript and TypeScript, Python, PHP, Ruby, and C and C++.

### Conceptual Background

Three tags, all written by chen's `EasyTagsPass` during enrichment (Lesson 3):

- **`crypto`** marks a call into a known cryptography library, or an identifier whose static type belongs to one. It records where the boundary to crypto code is, and is not used by the flows.
- **`crypto-generate`** marks the operation: key and credential generation, digest computation, signing and verification, encryption and decryption, key agreement, key derivation, encapsulation, random generation.
- **`crypto-algorithm`** marks a specification of the algorithm: a string literal (`"AES/GCM/NoPadding"`, `"SHA-256"`, `"md5"`), a library call that names one (`hashlib.md5`, `EVP_aes_256_gcm`), or an identifier whose type names one.

With `--include-crypto`, the reachables engine computes flows from `crypto-algorithm` nodes into `crypto-generate` calls and appends them to the slice. A weak algorithm reaching a strong-looking operation (`MessageDigest.getInstance("MD5").digest(...)`) then appears with the literal that decided the outcome, which is the evidence a reviewer needs. Without the flag, none of these flows are computed.

Which libraries the taggers read:

| Language                  | Libraries and interfaces                                                                                                                                                                         |
| ------------------------- | ------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------ |
| Java and JVM bytecode     | JCA/JCE (`java.security`, `javax.crypto`, including `KEM` and `KDF`), BouncyCastle, Apache XML Security                                                                                          |
| JavaScript and TypeScript | `node:crypto` (including `webcrypto`), WebCrypto `crypto.subtle`, `jsonwebtoken`, `jose`, `bcrypt`/`bcryptjs`, `argon2`                                                                          |
| Python                    | `cryptography`, PyCryptodome (`Crypto`, `Cryptodome`), `ecdsa`, `nacl`/PyNaCl, `OpenSSL`, `hashlib`, `hmac`, `secrets`, `jwt`, `jose`, `authlib.jose`, `jwcrypto`, `bcrypt`, `argon2`, `passlib` |
| PHP                       | `openssl_*` and `hash_*` builtins, `md5`/`sha1`/`crypt`/`password_hash`, `random_bytes`/`random_int`, `mcrypt_*`, `sodium_crypto_*`, Defuse Crypto, Firebase JWT, phpseclib                      |
| Ruby                      | `OpenSSL` (Cipher, Digest, HMAC, PKey, KDF, PKCS5, Random), `Digest`, `SecureRandom`, `JWT`, `BCrypt`, `RbNaCl`, `SCrypt`, `Argon2`                                                              |
| C and C++                 | OpenSSL, BoringSSL and LibreSSL (EVP and the raw `AES_`/`SHA2` families), libsodium, mbedTLS and PSA Crypto, libgcrypt                                                                           |

The per-language flows differ in how the algorithm node is typed: on the JVM the algorithm rides on string literals, in Python it can be a call (`hashlib.sha256`), and everywhere else it can be a call, a literal or an identifier. Atom picks the node kinds per language family, so the same command needs no per-language flags.

### Algorithms that reach no operation

A project can name an algorithm that no operation in the analysed code consumes: a class attribute such as `ALG = SHA1()` that is handed to a library, or a method that only builds and returns a `Cipher(AES(key), CTR(iv))`. With `--include-crypto`, every call tagged `crypto-algorithm` that is part of no other flow is reported as a flow of one node. Calls in dependency code are left out.

A call written inside another reported `crypto-algorithm` call has no entry of its own, because the outer call's code already states it: an unused `HOTP(key, 6, SHA1())` is one entry. A call that appears anywhere in a longer flow is not repeated either.

The rule applies to calls only. Where the taggers put the tag on a string literal, as they do for Java (`MessageDigest.getInstance("SHA-256")`), JavaScript and TypeScript, a literal that reaches no operation is not reported.

### Real Commands

```bash
atom -l java -o app.atom --with-data-deps -s reach.json \
  reachables --include-crypto /path/to/java/project
```

The option combines with everything else the command accepts: `--profile appsec` filters the application flows, `--source-tag` and `--sink-tag` narrow the tag set, and the crypto flows join the output of all of them.

### Code Example

The real collection logic in [ReachableSlicing.scala](https://github.com/AppThreat/atom/blob/main/src/main/scala/io/appthreat/atom/slicing/ReachableSlicing.scala), abbreviated:

```scala
private def collectCryptoFlows(atom: Cpg, language: String): List[Iterator[Path]] =
    if JVM_BASED_LANGUAGES.contains(language) then
      // the algorithm is always a literal on the JVM: `getInstance("SHA-256")`
      List(atom.tag.name(CRYPTO_GENERATE_TAG).call.reachableByFlows(
        atom.tag.name(CRYPTO_ALGORITHM_TAG).literal
      ))
    else if PYTHON_LANGUAGES.contains(language) then
      // `hashlib.md5` is a call; `"sha256"` inside `hashlib.new("sha256")` is a literal
      List(atom.tag.name(CRYPTO_GENERATE_TAG).call.reachableByFlows(
        atom.tag.name(CRYPTO_ALGORITHM_TAG).call,
        atom.tag.name(CRYPTO_ALGORITHM_TAG).literal
      ))
    else
      // everywhere else the algorithm can also be an identifier or an options-object member
      List(atom.tag.name(CRYPTO_GENERATE_TAG).call.reachableByFlows(
        atom.tag.name(CRYPTO_ALGORITHM_TAG).literal,
        atom.tag.name(CRYPTO_ALGORITHM_TAG).call,
        atom.tag.name(CRYPTO_ALGORITHM_TAG).identifier
      ))
```

### Try It: A Weak Digest Beside a Strong One

This Java service hashes session tokens with SHA-256 and legacy import files with MD5:

```java
public byte[] sessionToken(byte[] raw) throws Exception {
  return MessageDigest.getInstance("SHA-256").digest(raw);
}

public byte[] legacyImport(byte[] raw) throws Exception {
  return MessageDigest.getInstance("MD5").digest(raw);
}
```

Compute the crypto flows:

<!-- command: crypto-java -->

```bash
atom -l java -o /tmp/ex-crypto/app.atom --with-data-deps \
  -s /tmp/ex-crypto/reach.json reachables --include-crypto /tmp/ex-crypto/input
```

The slice contains one flow per algorithm-to-operation pair. The MD5 flow is the finding (the
records below are an excerpt; node ids differ between runs):

<!-- output: crypto-java -->

```json
{
  "flows": [
    { "label": "LITERAL", "code": "\"MD5\"", "tags": "crypto-algorithm" },
    {
      "label": "CALL",
      "code": "MessageDigest.getInstance(\"MD5\")",
      "tags": "crypto, crypto-generate"
    },
    { "label": "CALL", "code": "digest", "tags": "crypto, crypto-generate" }
  ],
  "purls": []
}
```

Every entry also carries the node id, the enclosing method, file and line, and, when the flow
passes through dependency code, the package URLs under `purls`.

The SHA-256 flow has the same shape with `"SHA-256"` as its head. Both appear because
`--include-crypto` reports every algorithm-to-operation pairing it finds; triage happens on the
algorithm names. The same command on a Python project catches `hashlib.md5(data)` without a
literal at all, because the algorithm rides on the call name, and on a C project it pairs the
`EVP_md5()` cipher fetch with the `EVP_Digest` calls the digest context feeds.

### Caveats

- The flows are library-level, not data-level: they say which algorithm a crypto operation is
  configured with, not which data passed through it. Data flows into and out of crypto calls are
  the ordinary reachables flows, reported under the default tags.
- An algorithm constant held in a field or a configuration table reaches the operation only when
  the type propagation can connect them; the taggers tag what the graph records.
- `crypto` alone does not make a flow: the engine joins `crypto-algorithm` to `crypto-generate`
  only, and an entry of one node is always a `crypto-algorithm` call. Calls tagged just `crypto`
  (set up, context management) appear as path nodes, never as endpoints.
