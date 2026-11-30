import test from "node:test";
import assert from "node:assert";
import fs from "node:fs";
import os from "node:os";
import path from "node:path";
import { resolveJavaPath } from "../packages/atom/java-command.js";

const isWin = process.platform === "win32";
const sep = isWin ? ";" : ":";

test("java is found in an absolute PATH directory", () => {
  const bin = fs.mkdtempSync(path.join(os.tmpdir(), "atom-java-bin-"));
  const name = "java" + (isWin ? ".exe" : "");
  fs.writeFileSync(path.join(bin, name), "");
  const saved = process.env.PATH;
  try {
    process.env.PATH = `${bin}${sep}${path.dirname(bin)}`;
    assert.equal(resolveJavaPath(), path.join(bin, name));
  } finally {
    process.env.PATH = saved;
    fs.rmSync(bin, { recursive: true, force: true });
  }
});

test("an empty or relative PATH entry, which means the working directory, is skipped", () => {
  const bin = fs.mkdtempSync(path.join(os.tmpdir(), "atom-java-rel-"));
  const name = "java" + (isWin ? ".exe" : "");
  fs.writeFileSync(path.join(bin, name), "");
  const relative = path.isAbsolute(bin) ? path.relative(process.cwd(), bin) : bin;
  const saved = process.env.PATH;
  try {
    process.env.PATH = `${sep}${relative}${sep}`;
    assert.notEqual(resolveJavaPath(), path.join(bin, name));
  } finally {
    process.env.PATH = saved;
    fs.rmSync(bin, { recursive: true, force: true });
  }
});

test("a JAVA_CMD override naming a path is taken as given", () => {
  const saved = process.env.JAVA_CMD;
  try {
    process.env.JAVA_CMD = path.join("custom", "java");
    assert.equal(resolveJavaPath(), path.join("custom", "java"));
  } finally {
    if (saved === undefined) {
      delete process.env.JAVA_CMD;
    } else {
      process.env.JAVA_CMD = saved;
    }
  }
});
