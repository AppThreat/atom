package io.appthreat.atom.slicing

import better.files.File as BFile
import io.appthreat.atom.{Atom, ParserTools}
import io.appthreat.dataflowengineoss.language.Path
import io.shiftleft.codepropertygraph.cpgloading.{CpgLoader, CpgLoaderConfig}
import io.shiftleft.semanticcpg.language.*
import org.scalatest.BeforeAndAfterAll
import org.scalatest.matchers.should.Matchers
import org.scalatest.wordspec.AnyWordSpec

import java.util.regex.Pattern

/** Where JavaScript reachables flows start and which calls they may end at. */
class JsFlowStartTests extends AnyWordSpec with Matchers with BeforeAndAfterAll:

  private final case class Flow(start: String, startLine: Int, end: String, endLine: Int)

  private var workspace: BFile = scala.compiletime.uninitialized

  override def beforeAll(): Unit =
      workspace = BFile.newTemporaryDirectory("atomJsFlowStarts")

  override def afterAll(): Unit =
      if workspace != null then workspace.delete(swallowIOExceptions = true)

  private def reachables(project: String, files: (String, String)*): Seq[Flow] =
    val projectDir = (workspace / project).createDirectories()
    files.foreach((name, source) => (projectDir / name).write(source))
    val sliceFile = workspace / s"$project.json"
    val result = Atom.run(Array(
      "reachables",
      "--cache",
      "none",
      "-l",
      "javascript",
      "-o",
      (workspace / s"$project.atom").pathAsString,
      "-s",
      sliceFile.pathAsString,
      projectDir.pathAsString
    ))
    result.isRight shouldBe true
    ujson.read(sliceFile.contentAsString).arr.toSeq.map { entry =>
      val nodes = entry("flows").arr
      val head  = nodes.head
      val last  = nodes.last
      Flow(
        if head("label").str == "IDENTIFIER" then head("name").str else head("code").str,
        head("lineNumber").num.toInt,
        last("code").str,
        last("lineNumber").num.toInt
      )
    }
  end reachables

  private def startsInto(flows: Seq[Flow], sink: String): Set[String] =
      flows.filter(_.end.startsWith(sink)).map(_.start).toSet

  private lazy val angular = reachables(
    "angular",
    "label.component.ts" ->
        """import { Component, inject, signal } from '@angular/core';
          |import { HttpClient } from '@angular/common/http';
          |import { ActivatedRoute, ParamMap } from '@angular/router';
          |import { Subject, BehaviorSubject } from 'rxjs';
          |import { params } from 'query-store';
          |
          |@Component({ selector: 'app-label', template: '' })
          |export class LabelComponent {
          |  private readonly route = inject(ActivatedRoute);
          |  private readonly http = inject(HttpClient);
          |  readonly model = signal({ label: '' });
          |  readonly sortState = signal('');
          |  readonly chosen = new Subject<string>();
          |  readonly fixed = new BehaviorSubject<string>('');
          |
          |  ngOnInit(): void {
          |    this.route.data.subscribe(({ label }) => this.model.set(label));
          |    this.route.queryParamMap.subscribe((map: ParamMap) => this.sortState.set(map.get('sort')!));
          |  }
          |
          |  save(): void {
          |    this.http.post('/api/labels', this.model()).subscribe();
          |  }
          |
          |  load(): void {
          |    const queryObject: any = { size: 10 };
          |    Object.assign(queryObject, { sort: this.sortState() });
          |    params.set(queryObject);
          |  }
          |
          |  choose(): void {
          |    this.chosen.next(this.route.snapshot.queryParamMap.get('id') ?? '');
          |  }
          |
          |  reset(): void {
          |    this.fixed.next('fixed');
          |  }
          |}
          |""".stripMargin
  )

  private lazy val express = reachables(
    "express",
    "server.js" ->
        """const { exec } = require('child_process');
          |const lib = require('some-package');
          |const app = require('express')();
          |app.get('/both', (req, res) => {
          |  const url = req.originalUrl;
          |  exec(url);
          |  lib.audit(req);
          |});
          |app.get('/deep', (req, res) => {
          |  exec(req.query.command);
          |});
          |app.get('/array', (req, res) => {
          |  const parts = [req.query.part];
          |  parts.join(',');
          |});
          |app.get('/iterate', (req, res, next) => {
          |  const it = req.query.items[Symbol.iterator]();
          |  it.next();
          |  next(req.query.err);
          |});
          |function* echo() {
          |  const given = yield 1;
          |}
          |app.get('/generator', (req, res) => {
          |  const gen = echo();
          |  gen.next(req.query.value);
          |});
          |""".stripMargin
  )

  private val names = ReachableSlicing.NON_SINK_NAMES.toSeq.sorted

  // one route per name: a method of a package, and the same name on an object of the project
  private lazy val named = reachables(
    "named",
    "server.js" ->
        ("const lib = require('some-package');\n" +
            "const app = require('express')();\n" +
            "const own = {};\n" +
            names.zipWithIndex.map { (name, i) =>
                s"app.get('/p$i', (req, res) => { lib.$name(req.query.p$i); });\n" +
                    s"app.get('/o$i', (req, res) => { own.$name(req.query.o$i); });\n"
            }.mkString)
  )

  "a JavaScript flow" should {
      "start at the signal that is read and not at the `this` in front of it" in {
          ParserTools.astgenUnavailable.foreach(reason => cancel(reason))
          startsInto(angular, "this.http.post") shouldBe Set("this.model")
          angular.filter(_.end == "this") shouldBe empty
      }

      "start at the signal whose value is put into an object handed to a call" in {
          ParserTools.astgenUnavailable.foreach(reason => cancel(reason))
          startsInto(angular, "params.set") shouldBe Set("this.sortState")
      }

      "keep a `this` start only where no other start reaches the call" in {
          ParserTools.astgenUnavailable.foreach(reason => cancel(reason))
          val projectDir = (workspace / "receiver").createDirectories()
          (projectDir / "store.js").write(
            """const lib = require('some-package');
              |class Store {
              |  save() {
              |    lib.send(this.model);
              |  }
              |}
              |""".stripMargin
          )
          val atomFile = workspace / "receiver.atom"
          Atom.run(Array(
            "reachables",
            "--cache",
            "none",
            "-l",
            "javascript",
            "-o",
            atomFile.pathAsString,
            "-s",
            (workspace / "receiver.json").pathAsString,
            projectDir.pathAsString
          )).isRight shouldBe true
          val odb = overflowdb.Config.withDefaults().withStorageLocation(atomFile.pathAsString)
          val cpg = CpgLoader.loadFromOverflowDb(
            CpgLoaderConfig().withOverflowConfig(odb).doNotCreateIndexesOnLoad
          )
          try
            val send     = cpg.call.codeExact("lib.send(this.model)").head
            val read     = cpg.call.codeExact("this.model").head
            val fromThis = Path(List(read.argument(1), read, send))
            val fromRead = Path(List(read, send))
            val config = ReachablesConfig(
              sourceTag = Atom.DEFAULT_SOURCE_TAGS,
              sinkTag = Atom.DEFAULT_SINK_TAGS,
              sliceDepth = 20,
              includeCryptoFlows = false
            )
            def kept(paths: Path*) = ReachableSlicing.withoutCoveredStarts(
              paths.toVector,
              config,
              Pattern.compile("library-call")
            )
            kept(fromThis) shouldBe Vector(fromThis)
            kept(fromThis, fromRead) shouldBe Vector(fromRead)
          finally cpg.close()
          end try
      }

      "reach an rxjs Subject with the value given to next" in {
          ParserTools.astgenUnavailable.foreach(reason => cancel(reason))
          startsInto(angular, "this.chosen.next") shouldBe Set("this.route.snapshot.queryParamMap")
          startsInto(angular, "this.fixed.next") shouldBe empty
      }

      "start at the member read and not also at the object it reads" in {
          ParserTools.astgenUnavailable.foreach(reason => cancel(reason))
          express.filter(f => f.end == "exec(url)").map(_.start).toSet shouldBe
              Set("req.originalUrl")
          express.filter(_.end == "exec(req.query.command)").map(_.start).toSet shouldBe
              Set("req.query")
      }

      "keep the object as a start where it is handed on whole" in {
          ParserTools.astgenUnavailable.foreach(reason => cancel(reason))
          startsInto(express, "lib.audit") should contain("req")
      }

      "not end at the join of an array" in {
          ParserTools.astgenUnavailable.foreach(reason => cancel(reason))
          express.filter(_.end.startsWith("parts.join")) shouldBe empty
      }

      "not end at next of an iterator, of a generator or of an Express handler" in {
          ParserTools.astgenUnavailable.foreach(reason => cancel(reason))
          express.filter(f =>
              Seq("it.next", "next(", "gen.next").exists(f.end.startsWith)
          ) shouldBe empty
      }

      "end at a package method that shares its name with a builtin of another language" in {
          ParserTools.astgenUnavailable.foreach(reason => cancel(reason))
          names.zipWithIndex.foreach { (name, i) =>
              withClue(s"$name: ") {
                  named.exists(_.end.startsWith(s"lib.$name(")) shouldBe true
                  named.exists(_.end.startsWith(s"own.$name(")) shouldBe false
              }
          }
      }

      "not be hidden by a check on another path" in {
          val checks = reachables(
            "checks",
            "server.js" -> """import { exec } from 'node:child_process';
              |import express from 'express';
              |const app = express();
              |const PROGRAMS = ['ls', 'du'];
              |app.get('/prefix', (req, res) => {
              |  const names = req.query.names.split(',');
              |  const listings = names.filter((name) => name.startsWith('ls'));
              |  exec(listings[0]);
              |});
              |app.get('/number', (req, res) => {
              |  let id = req.query.id;
              |  if (req.query.numeric) {
              |    id = parseInt(id, 10);
              |  }
              |  exec(`kill ${id}`);
              |});
              |app.get('/fallback', (req, res) => {
              |  const id = req.query.id;
              |  const used = parseInt(id) || id;
              |  exec(used);
              |});
              |app.get('/listed', (req, res) => {
              |  const names = req.query.names.split(',');
              |  const allowed = names.filter((name) => PROGRAMS.includes(name));
              |  exec(allowed[0]);
              |});
              |app.get('/converted', (req, res) => {
              |  const id = parseInt(req.query.id);
              |  exec(id);
              |});
              |""".stripMargin
          )
          checks.filter(_.end.startsWith("exec")).map(_.endLine).toSet shouldBe Set(8, 15, 20)
      }
  }
end JsFlowStartTests
