import test from "node:test";
import assert from "node:assert";
import fs from "node:fs";
import os from "node:os";
import path from "node:path";
import {
  absolutePathDirectories,
  resolveJavaPath,
  resolveProgramPath
} from "../packages/atom/java-command.js";

const isWin = process.platform === "win32";
const sep = path.delimiter;
const javaName = "java" + (isWin ? ".exe" : "");

const withBin = (prefix, fn) => {
  const bin = fs.mkdtempSync(path.join(os.tmpdir(), prefix));
  try {
    fs.writeFileSync(path.join(bin, javaName), "");
    fn(bin);
  } finally {
    fs.rmSync(bin, { recursive: true, force: true });
  }
};

test("java is found in an absolute PATH directory", () => {
  withBin("atom-java-bin-", (bin) => {
    const env = { PATH: `${bin}${sep}${path.dirname(bin)}` };
    assert.equal(resolveJavaPath(env), path.join(bin, javaName));
  });
});

test("empty and relative PATH entries, which mean the working directory, are never searched", () => {
  withBin("atom-java-rel-", (bin) => {
    const relative = path.relative(process.cwd(), bin);
    const cwd = process.cwd();
    try {
      // the working directory itself holds a java, as a scanned project could
      process.chdir(bin);
      assert.equal(resolveJavaPath({ PATH: `${sep}.${sep}${relative}${sep}` }), null);
    } finally {
      process.chdir(cwd);
    }
  });
});

test("no java anywhere yields null, never a bare name", () => {
  assert.equal(resolveJavaPath({ PATH: "" }), null);
  assert.equal(resolveJavaPath({}), null);
});

test("a bare JAVA_CMD is looked up like java, a JAVA_CMD path is made absolute", () => {
  withBin("atom-java-cmd-", (bin) => {
    const java21 = "java21" + (isWin ? ".exe" : "");
    fs.writeFileSync(path.join(bin, java21), "");
    assert.equal(
      resolveJavaPath({ PATH: bin, JAVA_CMD: "java21" }),
      path.join(bin, java21)
    );
    assert.equal(resolveJavaPath({ PATH: "", JAVA_CMD: "java21" }), null);
  });
  const custom = path.join("custom", "java");
  assert.equal(resolveJavaPath({ JAVA_CMD: custom }), path.resolve(custom));
});

test("Windows PATH entries may be quoted, and relative ones are dropped", () => {
  assert.deepEqual(
    absolutePathDirectories(
      '"C:\\Program Files\\Java\\bin";bin;;.\\x;C:\\tools',
      true
    ),
    ["C:\\Program Files\\Java\\bin", "C:\\tools"]
  );
  assert.deepEqual(absolutePathDirectories("/usr/bin::.:bin:/opt/x", false), [
    "/usr/bin",
    "/opt/x"
  ]);
});

test("resolveProgramPath refuses names with a directory part", () => {
  assert.equal(resolveProgramPath("./java", { PATH: "/usr/bin" }), null);
  assert.equal(resolveProgramPath("..", { PATH: "/usr/bin" }), null);
});
