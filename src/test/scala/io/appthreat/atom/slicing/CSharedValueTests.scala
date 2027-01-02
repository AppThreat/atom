package io.appthreat.atom.slicing

import better.files.File as BFile
import io.appthreat.atom.Atom
import org.scalatest.matchers.should.Matchers
import org.scalatest.wordspec.AnyWordSpec

/** Which calls `reachables` finds the command line to reach through a global variable or a data
  * member. Each call has a name of its own that starts with `json_`, which makes it a sink.
  */
class CSharedValueTests extends AnyWordSpec with Matchers:

  private def sinksReached(language: String, files: (String, String)*): Set[String] =
    val dir = BFile.newTemporaryDirectory("atomCShared")
    try
      val project = (dir / "src").createDirectories()
      files.foreach((name, source) => (project / name).write(source.stripMargin))
      val slices = dir / "slices.json"
      Atom.run(Array(
        "reachables",
        "--cache",
        "none",
        "-l",
        language,
        "-o",
        (dir / "app.atom").pathAsString,
        "-s",
        slices.pathAsString,
        project.pathAsString
      )).isRight shouldBe true
      ujson.read(slices.contentAsString).arr.map(_("flows").arr)
          .filter(_.head("name").str == "argv")
          .flatMap { flow =>
            // the last step may be the argument alone, so the call is read from its line
            val end  = flow.last
            val file = project / BFile(end("parentFileName").str).name
            file.lines.drop(end("lineNumber").num.toInt - 1).headOption
          }
          .flatMap("""json_\w+""".r.findAllIn(_))
          .toSet
    finally dir.delete(swallowIOExceptions = true)
    end try
  end sinksReached

  "a C global variable" should {
      "be followed from the function that writes it to the one that reads it" in {
          sinksReached(
            "c",
            "main.c" ->
                """char *name;
                  |char buffer[64];
                  |static char *own;
                  |int count;
                  |char *first;
                  |char *second;
                  |char *partly;
                  |char *later;
                  |char *shown;
                  |void set(char *value) {
                  |  own = value;
                  |}
                  |void pass_on(void) {
                  |  second = first;
                  |}
                  |void load(void) {
                  |  later = name;
                  |}
                  |void show(int quiet) {
                  |  json_name(name);
                  |  json_buffer(buffer);
                  |  json_own(own);
                  |  json_count(count);
                  |  json_second(second);
                  |  if (quiet) {
                  |    partly = "none";
                  |  }
                  |  json_partly(partly);
                  |  later = "none";
                  |  load();
                  |  json_later(later);
                  |  json_shown(shown);
                  |}
                  |void (*callback)(int) = show;
                  |int main(int argc, char **argv) {
                  |  name = argv[1];
                  |  strcpy(buffer, argv[1]);
                  |  set(argv[1]);
                  |  count = atoi(argv[1]);
                  |  first = argv[1];
                  |  pass_on();
                  |  partly = argv[1];
                  |  shown = argv[1];
                  |  callback(argc);
                  |  shown = "none";
                  |  return 0;
                  |}
                  |"""
          ) shouldBe Set(
            "json_name",
            "json_buffer",
            "json_own",
            "json_count",
            "json_second",
            "json_partly",
            "json_later",
            "json_shown"
          )
      }

      "not be followed where the value does not reach the other function" in {
          sinksReached(
            "c",
            "main.c" ->
                """char *constant;
                  |char *replaced;
                  |char *assigned;
                  |char *shadowed;
                  |char *hidden;
                  |char banner[64];
                  |char title[64];
                  |int number;
                  |int calls;
                  |void log_line(const char *line, char *detail) {
                  |  lib_log(line, detail);
                  |}
                  |void add(int one, int other) {
                  |  calls = calls + 1;
                  |}
                  |void show(char *hidden) {
                  |  char *shadowed = "none";
                  |  json_constant(constant);
                  |  json_replaced(replaced);
                  |  assigned = "none";
                  |  add(1, 2);
                  |  json_assigned(assigned);
                  |  json_shadowed(shadowed);
                  |  json_hidden(hidden);
                  |  json_banner(banner);
                  |  json_title(title);
                  |  json_number(number);
                  |}
                  |int main(int argc, char **argv) {
                  |  constant = "none";
                  |  replaced = argv[1];
                  |  replaced = "none";
                  |  assigned = argv[1];
                  |  shadowed = argv[1];
                  |  hidden = argv[1];
                  |  fprintf(stderr, "%s %s", banner, argv[1]);
                  |  log_line(title, argv[1]);
                  |  add(number, atoi(argv[1]));
                  |  show("none");
                  |  return 0;
                  |}
                  |"""
          ) shouldBe empty
      }

      "be followed into another file, unless it is static or the files are two programs" in {
          sinksReached(
            "c",
            "main.c" ->
                """char *shared;
                  |static char *own;
                  |int main(int argc, char **argv) {
                  |  shared = argv[1];
                  |  own = argv[1];
                  |  return 0;
                  |}
                  |""",
            "part.c" ->
                """extern char *shared;
                  |static char *own = "none";
                  |void show(void) {
                  |  json_part(shared);
                  |  json_own(own);
                  |}
                  |""",
            "other.c" ->
                """char *shared = "none";
                  |void show_other(void) {
                  |  json_other(shared);
                  |}
                  |int main(void) {
                  |  show_other();
                  |  return 0;
                  |}
                  |"""
          ) shouldBe Set("json_part")
      }

      "not be followed where too many functions of a file write it" in {
          def sinksWith(writers: Int): Set[String] =
            val functions = (1 to writers).map(i =>
                s"void use$i(char *value) {\n  lib_fill(handle, value);\n}\n"
            ).mkString
            sinksReached(
              "c",
              "main.c" -> s"""char *handle;
                   |$functions
                   |void show(void) {
                   |  json_handle(handle);
                   |}
                   |int main(int argc, char **argv) {
                   |  use1(argv[1]);
                   |  show();
                   |  return 0;
                   |}
                   |"""
            )
          sinksWith(3) shouldBe Set("json_handle")
          sinksWith(100) shouldBe empty
      }
  }

  "a C++ data member" should {
      "be followed from one member function to another" in {
          sinksReached(
            "cpp",
            "main.cpp" ->
                """class Box {
                  |  char *data;
                  |  char *other;
                  |  char *kept;
                  |  char *swept;
                  |  char *replaced;
                  |  char *assigned;
                  |  char *hidden;
                  |  int number;
                  |public:
                  |  Box(char *value) {
                  |    data = value;
                  |    other = "none";
                  |    this->kept = value;
                  |    this->swept = value;
                  |    this->swept = "none";
                  |    replaced = value;
                  |    replaced = "none";
                  |    assigned = value;
                  |    hidden = value;
                  |    lib_log(number, value);
                  |  }
                  |  void show() {
                  |    const char *hidden = "none";
                  |    json_data(data);
                  |    json_other(other);
                  |    json_kept(this->kept);
                  |    json_swept(this->swept);
                  |    json_replaced(replaced);
                  |    assigned = "none";
                  |    json_assigned(assigned);
                  |    json_hidden(hidden);
                  |    json_number(number);
                  |  }
                  |};
                  |class Can {
                  |  char *data;
                  |public:
                  |  Can() {
                  |    data = "none";
                  |  }
                  |  void show() {
                  |    json_can(data);
                  |  }
                  |};
                  |int main(int argc, char **argv) {
                  |  Box box(argv[1]);
                  |  box.show();
                  |  Can can;
                  |  can.show();
                  |  return 0;
                  |}
                  |"""
          ) shouldBe Set("json_data", "json_kept")
      }
  }
end CSharedValueTests
