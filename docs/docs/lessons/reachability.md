# Lesson 6: Interprocedural Reachability Slicing (`reachables`)

### Learning Objective

Compute interprocedural paths from tagged untrusted-input sources to sensitive sinks, accelerated by method flow summaries and the Flux engine, with sanitizer boundaries removed.

### Pre-requisites

- **JDK 23+** and a built `atom`.
- **A pre-compiled `app.atom`** whose taggers have run (Lesson 3): reachables anchors on tags.
- **Optional**: a validator/sanitizer config (`--validation-config chennai.json`).

### Conceptual Background

Reachable slicing runs interprocedural taint analysis between **source-tagged** nodes (e.g. `framework-input`) and **sink-tagged** nodes (e.g. `framework-output`, or a category like `sql`). It explores the DDG backwards from sinks across call boundaries. Three strategies keep it scalable:

- **Flux engine** (`useFluxEngine`, default on): the low-allocation reaching-def engine, reducing GC pressure on large graphs.
- **Flow summaries** (on by default as part of the Flux bundle): precomputed per-method `MethodFlowSummary` facts. If a method cannot propagate taint from a parameter to its return/output, or its return value can carry no taint, the engine prunes traversal into its body. There is no separate flag; `--legacy-dataflow` disables both the Flux engine and summaries.
- **Sanitization**: paths passing through nodes tagged `sanitizer` are dropped from the final result.

Configuration is `ReachablesConfig`:

```scala
case class ReachablesConfig(
  sourceTag: Seq[String],            // --source-tag
  sinkTag: Seq[String],              // --sink-tag
  sliceDepth: Int,                   // --slice-depth
  includeCryptoFlows: Boolean,       // --include-crypto (Lesson 10)
  useSummaries: Boolean = false,     // set from the Flux engine flag at the call site
  profile: ReachabilityProfile = ReachabilityProfile.Generic  // --profile (see below)
) extends BaseConfig
```

### Profiles: filtering false positives with `--profile`

Every default-tag run reports flows an application-security review does not need: a CLI argument
reaching `System.exit`, an ORM read standing in for a sanitizer. The `--profile` option applies a
named, purely tag-driven post-filter, so it works for every frontend:

```bash
atom reachables -l javasrc -o app.atom -s reach.json --profile appsec /path/to/project
```

Two profiles ship today:

- **`generic`** (the default) adds no filtering.
- **`appsec`** drops flows that pass through a call tagged `validation`, `sanitization`,
  `sanitizer`, `encode` or `db-read` (a declassification barrier: once the framework re-reads a
  value through the ORM, the original untrusted string is gone), and restricts the sources it
  considers to web-facing inputs (`framework-input`, `framework-route`, `framework`,
  `service-ingress`), so CLI and driver sources stop flooding an application review.

Profiles are additive over the sanitizer handling: a flow a profile drops was already a candidate
the engine found, the profile only decides whether it is reported.

### API chaining: request chains are not findings

A flow from data the application received itself, such as an HTTP response body, into nothing but
the URL of the next request is how a client walks an API, not a URL an attacker chose. Reachables
drops such paths for JavaScript and TypeScript when the head carries `service-ingress` without
`framework-input` and the tail carries only a request sink tag (`http-client`, `http`, `ssrf`).
The same data reaching markup or code stays a finding.

Each end of the path is judged by its **effective tags**: the node's own tags, or, when it carries
none, those of the call it is shown with. This matters for Angular's `HttpClient`, where the head
of such a chain is often the untagged `this` argument of `firstValueFrom` and the tail the URL
inside the wrapped request:

```ts
this.results = await firstValueFrom(
  this.http.get<Widget[]>(`/api/widgets/${nextCursor}`),
);
```

The chain from the previous response into `nextCursor` is an API walk and is not reported. A
response that reaches markup, and a route parameter that decides a request's URL in a way an
attacker controls, are still reported.

### Real Commands

Reachable paths from `framework-input` to `sql` sinks in a Python project (summaries are built and used automatically):

```bash
./atom.sh reachables -l python -o app.atom \
  --source-tag "framework-input" --sink-tag "sql" \
  --slice-outfile reachables.json /path/to/python/project
```

### Code Example

The real logic in [ReachableSlicing.scala](https://github.com/AppThreat/atom/blob/main/src/main/scala/io/appthreat/atom/slicing/ReachableSlicing.scala) `calculateReachableSliceAndPersist`:

```scala
def calculateReachableSliceAndPersist(
  atom: Cpg,
  config: ReachablesConfig,
  outputBasePath: String,
  chunkSize: Int = DEFAULT_CHUNK_SIZE
): Unit =
  val summaries =
    if config.useSummaries then
      // Prefer the `flow-summary` tags embedded in the atom during enhancement; fall back to the
      // JSON sidecar when the atom carries none.
      val tagged = FlowSummaryTags.fromCpg(atom)
      if tagged.nonEmpty then tagged
      else
        val cacheDir =
            if config.cacheDir.nonEmpty then config.cacheDir // --cache-dir
            else Option(new JFile(outputBasePath).getAbsoluteFile.getParent).getOrElse(".")
        FlowSummaryComputer.loadOrCompute(atom, cacheDir, semantics)
    else Map.empty

  context = EngineContext(
    semantics,
    EngineConfig(
      useSummaries = config.useSummaries,
      summaries    = summaries
    )
  )

  val flowIterator = collectFlowSlices(atom, config, language)
    .iterator.flatten
    .filterNot(isSanitized(_, sanitizerCalls))   // drop paths through sanitizers
    .filter(isUniqueFlow(_, seenSignatures, seenEndpoints))
    .map(toSlice)

  persistChunks(flowIterator, outputBasePath, chunkSize)  // chunked JSON output
```

`FlowSummaryComputer.loadOrCompute` reads cached summaries when present, otherwise computes them callee-before-caller over call-graph SCCs. Each emitted `ReachableFlows` carries the ordered `flows` plus the `purls` of packages the flow passes through, enabling SBOM/reachability correlation.

### The default source and sink tags

`--source-tag` and `--sink-tag` repeat, and each accepts a Java regular expression (the default
sink list contains `pkg.*`). Without them, a run starts from the tag list below. Which pass writes
a tag is Lesson 3's subject; the lists are the `DEFAULT_SOURCE_TAGS` and `DEFAULT_SINK_TAGS`
constants of `Atom.scala`.

Default source tags:

| Tag                 | Meaning                                                                                                               |
| ------------------- | --------------------------------------------------------------------------------------------------------------------- |
| `framework-input`   | Values an application framework hands to a handler untrusted                                                          |
| `framework-route`   | Route registrations and the parameters they decide                                                                    |
| `framework`         | Other framework boundary nodes                                                                                        |
| `cli-source`        | Command-line argument reads                                                                                           |
| `driver-source`     | Test and driver entry points                                                                                          |
| `event`             | Event handler arguments                                                                                               |
| `sensitive-data`    | Sensitive data on the device (JVM/Android taggers)                                                                    |
| `pii`               | Personal data (JVM/Android `PiiTagsPass`)                                                                             |
| `service-ingress`   | Remote content the application fetched: response bodies, WebSocket messages, Web Storage                              |
| `mcp-input`         | MCP tool, resource and prompt arguments (Python recognizers; attacker-controlled by construction)                     |
| `ai-model-artifact` | Model repository artefacts brought into the process: hub downloads, `from_pretrained` loads, chat-template file reads |

Default sink tags:

| Tag                                       | Meaning                                                                                                       |
| ----------------------------------------- | ------------------------------------------------------------------------------------------------------------- |
| `framework-output`                        | Values a framework writes back to a client                                                                    |
| `library-call`                            | Calls into dependency code (SBOM attribution attaches package URLs)                                           |
| `api`                                     | API boundary calls                                                                                            |
| `cloud`                                   | Cloud SDK calls                                                                                               |
| `rpc`                                     | RPC calls                                                                                                     |
| `http`, `http-client`                     | HTTP client requests; a request whose URL a value decides is client-side path traversal or request forgery    |
| `ssrf`                                    | Server-side request forgery sinks                                                                             |
| `network`                                 | Other network calls                                                                                           |
| `file-io`                                 | File reads and writes                                                                                         |
| `sql`                                     | SQL execution                                                                                                 |
| `code-execution`, `shell-exec`            | Code and command execution                                                                                    |
| `path-traversal`                          | Path traversal sinks                                                                                          |
| `template-injection`                      | Template engine rendering of untrusted templates                                                              |
| `ldap`                                    | LDAP queries                                                                                                  |
| `xxe`                                     | XML external entity resolution                                                                                |
| `reflection`                              | Reflective calls                                                                                              |
| `concurrent`                              | Concurrency primitives (thread starts, executor submits)                                                      |
| `serialization`, `unsafe-deserialization` | Object serialization and deserialization                                                                      |
| `regex`                                   | Regular expression compilation                                                                                |
| `cron`                                    | Scheduled job registration                                                                                    |
| `mail`                                    | Mail sending                                                                                                  |
| `pkg.*`                                   | Package-attributed library calls (a pattern, not a single tag)                                                |
| `service-egress`                          | Device-data egress to internet-facing SDKs (JVM/Android)                                                      |
| `on-device-ai`                            | Sensitive data reaching a local AI model                                                                      |
| `ai-prompt`, `ai-invoke`                  | Prompt injection surfaces, model and chain invocations (Python recognizers)                                   |
| `sandbox-render`                          | In-process template and expression rendering: Jinja sandboxes, restricted evaluators, chat-template rendering |
| `tracker`, `adware`                       | Tracker and adware SDK calls (JVM/Android)                                                                    |

Three flow families extend this list. The crypto flows of Lesson 10 join a run only with
`--include-crypto`. The JVM data-privacy flows (sensitive or personal data reaching a data-egress
sink) and the JVM remote-ingress flows (fetched content reaching a dangerous call) join every
default run on a JVM or Android input without a flag.

### Try It: Request Values a Client Can Choose Through Forwarded Headers

Behind a reverse proxy that passes the `Forwarded` and `X-Forwarded-*` headers through unchanged,
the client IP, host and scheme a framework reports can be chosen by the client. The taggers mark
those accessors with `proxy-derived` (value `client-ip`, `host` or `scheme`), the configuration
that turns on forwarded-header handling with `trusted-proxy-config`, and direct reads of the
headers by name with `forwarded-header-read`. These tags are not among the default source tags:
pass `--source-tag proxy-derived` to ask for the flows that start at them. A `proxy-derived` value is only
spoofable behind a proxy that passes the headers through; the tag names where the application
reads the value, not that the deployment is vulnerable.

This Express handler trusts the proxy (`app.set('trust proxy', 1)`), reads `req.ip` and passes it
to a shell:

```js
app.get("/whoami", (req, res) => {
  const ip = req.ip;
  exec("ping -c 1 " + ip, (err, stdout) => res.send(stdout));
});
```

Find the flow from the forwarded-header-derived client IP to the command execution:

<!-- command: forwarded-headers -->

```bash
atom reachables -l js --source-tag proxy-derived \
  -o /tmp/ex-forwarded-headers/app.atom -s /tmp/ex-forwarded-headers/reach.json \
  /tmp/ex-forwarded-headers/input
```

Every record of the excerpt below is in the real output (node ids differ between runs; the excerpt
omits them):

<!-- output: forwarded-headers -->

```json
{"label": "CALL", "name": "<operator>.fieldAccess", "code": "req.ip", "parentFileName": "server.js", "lineNumber": 10, "tags": "framework-input, proxy-derived"}
{"label": "CALL", "name": "exec", "fullName": "child_process", "code": "exec('ping -c 1 ' + ip, (err, stdout) => {\n    res.send(stdout);\n  })", "parentFileName": "server.js", "lineNumber": 11, "tags": "shell-exec, node:child_process"}
```

The first record is the source: `req.ip`, carrying `proxy-derived` (its value, `client-ip`, rides
on the tag pair in the atom). The second is the sink: `exec` from `child_process`, tagged
`shell-exec`. `req.ip` also carries `framework-input`, because it reads the handler's request
parameter, so a default run reports this flow as well. `--source-tag proxy-derived` narrows the
run to the flows that start at a value a forwarded header can set, which is the question this
example asks.
