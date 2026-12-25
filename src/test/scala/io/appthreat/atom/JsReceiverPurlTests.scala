package io.appthreat.atom

import better.files.File as BFile
import org.scalatest.BeforeAndAfterAll
import org.scalatest.matchers.should.Matchers
import org.scalatest.wordspec.AnyWordSpec

/** The package URL of a call on a typed receiver, from source to `reachables` slice: the request
  * reaches a cache held in a field, in a project where one file imports Angular
  * (AppThreat/chen#383). The packages are stubs with typings, so nothing is installed. The
  * JavaScript frontend needs the external `astgen` generator, so the suite cancels (not fails)
  * without one, like [[JsCallSitesTests]].
  */
class JsReceiverPurlTests extends AnyWordSpec with Matchers with BeforeAndAfterAll:

  private val LruPurl = "pkg:npm/lru-cache@10.4.3"

  private var workspace: BFile = scala.compiletime.uninitialized

  override def beforeAll(): Unit = workspace = BFile.newTemporaryDirectory("atomJsReceiverPurl")

  override def afterAll(): Unit =
      if workspace != null then workspace.delete(swallowIOExceptions = true)

  /** A class that keeps `cache` in a field and stores a query value in it with `store`. */
  private def handler(imports: String, name: String, cache: String, store: String): String =
      s"""import type { Express } from 'express';
         |$imports
         |export class $name {
         |  private readonly cache = $cache;
         |  register(app: Express): void {
         |    app.get('/$name', (req, res) => {
         |      this.cache.$store('last', String(req.query.value));
         |      res.send('ok');
         |    });
         |  }
         |}
         |""".stripMargin

  private val Sources = Map(
    "package.json" ->
        """{ "name": "p", "dependencies": { "@angular/core": "^21.0.0", "express": "^4.21.2",
          |  "lru-cache": "^10.4.3" } }""".stripMargin,
    "tsconfig.json" ->
        """{ "compilerOptions": { "target": "ES2022", "module": "ESNext", "strict": true,
          |  "moduleResolution": "Bundler" }, "include": ["src"] }""".stripMargin,
    "node_modules/lru-cache/package.json" ->
        """{ "name": "lru-cache", "version": "10.4.3", "types": "index.d.ts" }""",
    "node_modules/lru-cache/index.d.ts" ->
        """export declare class LRUCache<K, V> { constructor(o: { max: number }); set(k: K, v: V): this; }""",
    "src/flags.ts" ->
        """import { isDevMode } from '@angular/core';
          |export const isDevelopment = isDevMode();
          |""".stripMargin,
    "src/factory.ts" ->
        """import { LRUCache } from 'lru-cache';
          |export type Cache = LRUCache<string, string>;
          |export function makeCache(): LRUCache<string, string> {
          |  return new LRUCache<string, string>({ max: 10 });
          |}
          |export const makeAlias = (): Cache => makeCache();
          |""".stripMargin,
    "src/store.ts" ->
        """export class Store {
          |  private last = '';
          |  put(key: string, value: string): void { this.last = key + value; }
          |}
          |""".stripMargin,
    "src/imported.ts" -> handler(
      "import { LRUCache } from 'lru-cache';",
      "Imported",
      "new LRUCache<string, string>({ max: 10 })",
      "set"
    ),
    "src/made.ts" -> handler(
      "import { makeCache } from './factory';",
      "Made",
      "makeCache()",
      "set"
    ),
    "src/aliased.ts" -> handler(
      "import { makeAlias } from './factory';",
      "Aliased",
      "makeAlias()",
      "set"
    ),
    "src/own.ts" -> handler("import { Store } from './store';", "Own", "new Store()", "put")
  )

  /** The files that have a flow ending in a call of lru-cache. */
  private def filesReachingCache(): Set[String] =
    val dir = (workspace / "project").createDirectories()
    Sources.foreach((path, text) =>
        (dir / path).createIfNotExists(createParents = true).overwrite(text)
    )
    val bom = (workspace / "bom.json").overwrite(
      s"""{ "bomFormat": "CycloneDX", "components": [{ "type": "library", "purl": "$LruPurl" }] }"""
    )
    val slices = workspace / "reachables.json"
    val result = Atom.run(Array(
      "reachables",
      "--cache",
      "none",
      "-l",
      "js",
      "-o",
      (workspace / "project.atom").pathAsString,
      "-s",
      slices.pathAsString,
      "--bom-file",
      bom.pathAsString,
      dir.pathAsString
    ))
    result.isRight shouldBe true
    ujson.read(slices.contentAsString).arr
        .filter(_.obj.get("purls").exists(_.arr.exists(_.str == LruPurl)))
        .map(_("flows").arr.last("parentFileName").str.replace('\\', '/'))
        .toSet
  end filesReachingCache

  "atom reachables" should {

      "name the package of a cache built in place, by a factory or behind an alias, and none for a class of the project" in {
          ParserTools.astgenUnavailable.foreach(reason => cancel(reason))
          filesReachingCache() shouldBe Set("src/imported.ts", "src/made.ts", "src/aliased.ts")
      }
  }
end JsReceiverPurlTests
