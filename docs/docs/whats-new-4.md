---
sidebar_position: 2
title: What is new in atom 4.0
---

# What is new in atom 4.0

atom 4.0 is built on [chen 4.0](https://github.com/AppThreat/chen/blob/main/docs/v4/README.md). It
adds a slice that records every use of a dependency for every language, a memory-safety command for
C and C++, a second C and C++ frontend built on the EDG front end, and makes slicing faster and its
output identical from run to run. This page lists what changed since atom 3.2.1 and what tools that
read atom's output need to know.

## New commands and slices

- **`callsites`** writes one record per use of an imported module, class, function or header, at
  the position of the use: `file`, `line`, `col`, `method`, `module`, `path`, `kind`, `via`,
  `resolvedMethod`, `builtin`, `declaringModule` and, when known, `purl`; a C or C++ record whose
  module is a header also carries `resolvedPath` and `isSystem`, saying where the include of that
  header resolved (AppThreat/atom#399). It covers JavaScript and
  TypeScript, Python, Java source, PHP, Ruby, JVM bytecode (jars, class directories, DEX and APKs)
  and C and C++. Package URLs come from a CycloneDX BOM, `java-classpath.json`, Composer's
  `installed.json`, `Gemfile.lock` and installed gems, or the local Gradle and Maven caches,
  depending on the language. Records are ordered totally, so the output is byte-identical across
  runs. [Lesson 9](lessons/callsites.md) describes them per language.
- **`usages --also-callsites <file>`** writes the usages and callsites slices from one process,
  with the same output as running the two commands.
- **`memory-safety`** runs chen's memory-safety overlay on C and C++ and writes findings with a rule
  id, CWE, confidence and flow, as JSON or SARIF 2.1.0 (`--format sarif`). `--min-confidence`
  filters them, and `--memory-api-config` declares in-house allocation and copy wrappers. Later
  4.0.x releases added `--memory-api-profiles` for the library allocation styles large projects
  use, `--include-system-headers`, findings limited to the analysed directory, and a stable
  `fingerprint` on every finding (carried into SARIF `partialFingerprints`), next to the matching
  `function` and `purl` fields. The schema of a finding is published under
  `specification/schemas/MemorySafetyFinding.json`.

## C and C++

- **`--c-frontend cdt|edg|edg-fallback`** chooses the parser. `cdt`, the Eclipse CDT parser, is the
  default. `edg` uses the EDG front end through [edga](https://github.com/AppThreat/edga) 0.4.2,
  which resolves overloads, templates, implicit conversions and object lifetimes as a compiler
  does; `edg-fallback` parses with CDT the units edga cannot export. `--edga-path` or `EDGA_PATH`
  name the binary. Later 4.0.x releases added `--c-build-contexts` for translation units a
  compilation database compiles more than once, `--c-isolate` for per-unit worker processes, and
  grouping of the template instances the EDG front end reports. See [C/C++ frontends](c-frontends.md).
- **`--compile-commands <file|dir>`** parses each translation unit of a compilation database with
  its own flags, and `--compile-commands-only` limits the run to them.
- **`--auto-defines`** and **`--suggest-defines <file>`** run a census of the configuration macros
  a project tests and define, or write out, the ones that hide code.
- The default ignore pattern matches path segments under the input root, so an input directory
  whose name contains an ignored word is no longer skipped, and atom says how many files a pattern
  dropped.

## Vendored code and BOMs

- **`--external-paths <regex>`** marks vendored directories (`third_party/`, a copied
  single-header library) external in every source frontend: their code is parsed, but treated as a
  dependency, and uses of it become call sites.
- **`--bom-file`** and **`--bom-dir`** give atom the project's CycloneDX BOMs. Reachables takes
  package URLs and component tags from them, callsites attributes records to packages, and the
  directories a BOM records as vendored are marked external.
- **`--app-prefix`** sets the application package of a bytecode input, where the manifest does not.

## Languages

- Python 3.15, the PHP 8.5 pipe operator and 8.4 property hooks, Java source read in the encoding
  the build declares and Lombok without delombok, and Ruby constants and calls from outside the
  project.
- JavaScript and TypeScript use atom-parsetools 2.x, which writes type maps with `parsa`, its
  native TypeScript 7 engine, when installed. `--frontend-args astgen-types=ts6` selects TypeScript 6. atom-parsetools 1.x still works.
- JavaScript reachables find flows without an SBOM for Angular, DOM APIs, Next.js server actions
  and SvelteKit.
- The native images read JDK classes for the bytecode languages from an installed JDK
  (`--jdk-path`, `ATOM_JAVA_HOME`, `JAVA_HOME` and others), so jars and APKs work there too.
- PHP projects skip `vendor/` at any depth as dependency code: usages on symfony-demo went from 74
  seconds and 11 GB to 2 seconds and 0.3 GB.

## Performance and determinism

- Reachables deduplicates flows with an index instead of pairwise comparison: on DefectDojo the
  reachables stage went from 140 seconds and 231 GB allocated to 95 seconds and 72 GB, with
  identical output.
- Tags are computed once per input state, so callsites on a saved atom does not tag again (juice-shop:
  5.2 to 2.7 seconds).
- Usages has no per-slice timeout any more, so its output no longer depends on machine load, and
  six runs on DefectDojo gave identical slices.
- The callsites, usages and memory-safety outputs are byte-identical across runs; callsites is
  tested by building graphs in reversed and shuffled node order.
- Semantics are built once per graph: on libavformat the old per-step rebuild created 4.5 TB of
  garbage in 155 seconds.

## What changes for consumers of atom's output

Tools that read the slices, such as cdxgen, dep-scan and atom-tools, should know about these
changes:

- **Usages, JavaScript and TypeScript:** `resolvedMethod` holds the resolved name, not source text;
  the source text is in the new `code` field, next to `module` and `symbol`. Each decorator is an
  ANNOTATION entry and each heritage clause an EXTENDS entry.
- **Usages, all languages:** there is one entry per external call site, at the call, so counts and
  positions change (cdxgen's usage recall went from 0.713 to 0.887). A method's definition no
  longer takes its name and line from a caller.
- **Usages, C and C++:** `#include` directives appear in `objectSlices` with `resolvedPath`,
  `isSystem` and `importedSymbols`.
- **Usages:** an optional top-level `sourceIntegrity` array reports Unicode look-alike
  identifiers, bidirectional controls and hidden code.
- **Reachables:** the default source tags include `ai-model-artifact`, `mcp-input` and
  `service-ingress`, and the default sink tags `sandbox-render`, `ai-prompt`, `ai-invoke` and
  `service-egress`. A tagged library call also carries the package URLs of its callee. JavaScript
  flows without a sink and similar noise are dropped: a flow from a response, WebSocket message or
  stored value into nothing but the URL of the next request is an API walk, not a finding, whether
  the client is `fetch`, axios or Angular's `HttpClient`. A response that reaches markup, or a
  route parameter that decides a request's URL, stays reported. Flows that pass through forwarded
  headers are opt-in: `--source-tag proxy-derived`. `--profile appsec` applies a post-filter for
  application-security reviews (web-facing sources only, validators and ORM reads act as
  barriers), and `--include-crypto` computes the algorithm-to-operation flows of the crypto
  taggers, which cover every language (Lesson 10).
- **Reachables files:** stale `<base>_N.json` chunks are removed before writing, and files are
  written through a temporary sibling, so a reader never sees half a file.
- **Analysis scope:** the C and C++ ignore pattern works on path segments, and PHP `vendor/` is not
  project code. Both change what is analysed.
- **npm wrapper:** atom exits with status 124 when `ATOM_TIMEOUT` stops it and 128 plus the signal
  number when it is killed. `ATOM_PARENT_PID` stops atom when its parent exits, and a second signal
  kills it.

No command or option of atom 3.2.1 was removed.

## Later 4.0.x releases

The point releases after 4.0.0 changed behavior tools that drive atom should know about:

- atom resolves the helper programs it starts (`atom-tools`, `scalasem`, the frontend runners)
  through the absolute entries of the `PATH` outside the scanned project, and fails with a named
  error instead of executing a program the project directory happens to contain. The `--version`
  lookup excludes tools found inside the analysed input for the same reason.
- A fatal JavaParser error while parsing Java is recorded as an unparsed file in the parse report
  (`--parse-report`) instead of stopping the run, and the parse report's `units` section names
  every file a frontend left out or only partly read, with the stage and the parser's reason.
- The memory-safety command fingerprints every finding stably, so a finding keeps its identity
  across runs; consumers can deduplicate on the SARIF `partialFingerprints` value.
- atom 4.0.12, built on chen 4.0.15, writes the TLS settings of Java, Python, C, C++, PHP and Ruby
  code as records when `reachables` runs with `--include-crypto`. The records are in a new file
  beside the slices, `<slices file without .json>.crypto.json`, described under
  [Crypto records](slicing.md#crypto-records). The reachables slices keep their format and do not
  carry the `crypto-tls-config` tag that marks these sites in the atom.
- With `--include-crypto`, atom 4.0.12 keeps the JavaScript crypto flows that no sink follows, and
  writes a call that names its own algorithm, such as PHP `md5($data)`, as a flow of its own
  ([issue 438](https://github.com/AppThreat/atom/issues/438)).
- atom 4.0.13, built on chen 4.0.16, no longer leaves out Java files in the native binary when
  `JAVA_HOME` is missing, names a JDK that was removed, or names JDK 27. It then uses the classes of
  an installed JDK outside the analysed project.
- atom 4.0.13 keeps the uses of PHP libraries that load their own classes, such as Swift Mailer 5,
  when `vendor/` is installed. Such a record has an empty `purl`, because Composer's metadata does
  not name the package that declares the class. Packages installed by Composer 1 are read too.
- A PHP file with an array of a thousand entries or more no longer ends the run of the native
  binary with a stack overflow.
- The memory-safety command no longer reports the pointer in `p = next(p); if (p == NULL)` as
  checked after its use.
- atom 4.0.14, built on chen 4.0.20, names the npm package of a call on a typed value by the type's
  declaration. In a project that imports Angular anywhere, a call such as `this.cache.set(...)` on
  a class of another package had lost its package URL, and with it the reachable flow. The type is
  followed through project factories, re-exports and type aliases, also in React, Vue, Svelte,
  Solid and NestJS projects.
- A value taken out of a container, such as `useContext(Ctx)` or `inject(token)`, is no longer
  credited to the package of the container, and names like `RequestWithBody:next` for a plain
  `next()` are gone.
- A JavaScript variable that is assigned from itself in a guard, or barrels that export each other,
  no longer end the run with a stack overflow.
- atom 4.0.14 analyses Ruby 4.1 code, with atom-parsetools 2.0.11 and Ruby 4.1. A method declared as
  `def foo(&nil)` has no block parameter, and a `yield` in it is a throw. `autoload` and the new
  `autoload_relative` are imports of the path, in projects of any Ruby version. The constants Ruby
  4.0 and 4.1 added, such as `OpenSSL::HPKE`, are `builtin` in the callsites slice.
- After an upgrade of Ruby, atom parses the files of a Ruby project again when it builds an atom.
  Files with syntax that the older Ruby could not parse stayed out before, because the cache did not
  notice. The `usages` and `callsites` commands read the atom that `-o` names when it exists, so
  build that one again first.
- With `--include-crypto`, atom 4.0.14 reports an algorithm that reaches no operation in the analysed
  code, such as `SHA1()` kept in a class attribute or a `Cipher` that is only stored or returned, as
  a flow of one node.
- A PHP file with a string literal whose bytes are not valid UTF-8, such as `"\x80"`, is no longer
  missing from the atom of a small project. This needs atom-parsetools 2.0.12, which the container
  images include.
- atom 4.0.14 finds more flows in PHP. Calls to inherited, trait and interface methods, and calls
  through `$this->`, `self::`, `static::` and `parent::`, reach the method PHP would run. `$_GET`,
  `$_POST`, `$_REQUEST`, `$_COOKIE` and `$_FILES` are sources wherever they are read, and `foreach`
  passes a flow to the key and the value. `$_ENV` is no longer a source.
- In every language, a flow into a function with more than 100 call sites is no longer dropped, and
  a read of a read, such as `$_GET["a"]["b"]`, depends on the inner read.
- JavaScript and TypeScript calls on a receiver named `db`, `dao`, `mongo`, `prisma` or a repository
  are tagged `library-call` instead of `framework-output`, because a query is not a response to a
  client. Calls that build SQL keep the `sql` tag. Computed template sources given to `pug`, `jade`,
  `ejs`, `handlebars` and `nunjucks` are tagged `template-injection`.
- `--cache-dir` holds the caches of every language. JavaScript, TypeScript and Ruby used to cache in
  `<input>/.chen` whatever the option said. The flow summaries go there too, and atom creates the
  directory when its parent does not exist, where it used to cache nothing.
- `--cache no-summary` turns the flow-summary file off with the default data-flow engine as well.
- Graphs with many small nodes, such as those of large PHP projects, need much less memory.
- With `--c-frontend edg` and edga 0.4.2, a C++ call that passes a `char **` as a `const char **` is
  missing from the atom, because g++ and clang++ reject that conversion. The code around it is kept.
- atom 4.0.15 no longer leaves out C++ files in the native binary when the parser reports a problem in
  a header. On macOS, that was every file that includes `<iostream>`.
- atom 4.0.15, built on chen 4.0.21, follows imports that name the emitted file, such as
  `import { seal } from "./seal.js"` for `seal.ts`. TypeScript projects that compile to ES modules
  write them so, and their flows used to stop at each import. Members of a module object
  (`import * as h`, `const h = require("./hash")`), of a default exported object and of a relative
  dynamic `import()` reach the project's own functions too.
- A flow into the response of an Express handler names the `express` package again when
  `@types/express` is installed. atom 4.0.14 had lost it.
- WebCrypto calls are tagged however the project names `crypto.subtle`, and so are the calls of
  `crypto-js`, `node-forge`, `tweetnacl`, `@noble/*`, `@node-rs/bcrypt`, `@node-rs/argon2` and
  `bcrypt-ts`. An algorithm given through a constant of the same file is a `crypto-algorithm`.
- With `--include-crypto`, a JavaScript or TypeScript crypto operation that no framework input
  reaches is reported with the flows from the parameters of exported functions, which are the entry
  points of a library. The slices of a cryptographic library become much larger.
- atom 4.0.16, built on chen 4.0.22, reports JavaScript and TypeScript flows from the value that brings
  the input in, such as `req.body` or `this.model()`. The `req` or `this` in front of it is a start of
  its own only where nothing else reaches the call.
- Values that a closure captures, also through `this`, are followed into the closure. The fields of an
  object are kept apart along a flow, unless a call or a closure may have written them unseen.
- A call such as `path.resolve(name)` no longer carries `name` into every later use of `path`. An npm
  package object that is handed a value in one statement and read in another, such as a queue, still
  does.
- What a user types into an Angular reactive form is followed through `toSignal`, `firstValueFrom`,
  `lastValueFrom`, `value`, `getRawValue()` and `events`. `subject.next(value)` of rxjs is a sink.
- Each npm package that an application registers as middleware, as in `app.use(helmet())`, has an entry
  in the reachables slice with the package URL from the BOM. Its flow is the single node of the
  registration, tagged `framework-middleware`. Tools that expect two nodes in a flow should allow for it.
- atom 4.0.17, built on chen 4.0.23, no longer stops with a `StackOverflowError` on JavaScript that
  TypeScript compiled to CommonJS when an exported arrow function calls itself. atom 4.0.16 did.
- A value that is checked on one path and not on another is reported, in JavaScript and Python. A
  check such as `names.filter((n) => n.startsWith('ls'))` does not clear the names, while choosing
  from a fixed list, as in `names.filter((n) => LIST.includes(n))`, does.
- Flows that atom 4.0.16 had lost are reported again: through rest elements (`{ a, ...rest }`),
  setters, descriptors and `__dict__`, and through a package that hands back what it was given when
  the result of the first call is used or the value is read in a callback.
- A run no longer goes on without end when functions that call themselves pass on an object with
  several fields. atom 4.0.16 did on some large JavaScript packages, such as sequelize.
- Two calls of static methods on the same library class, as in `Integer.parseInt(a)` and
  `Integer.parseInt(b)` in Java, are no longer linked through the class name. The same holds for
  Python's built-in types, as in `str.join`.

## Requirements

atom 4.0 needs Java 23 or later (the native images need none), and atom-parsetools 2.x for
JavaScript, TypeScript, PHP and Ruby. The container images include atom-parsetools 2.0.12 and, in
`atom` and `atom-sle`, edga 0.4.2.
