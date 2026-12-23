import test from "node:test";
import assert from "node:assert";
import { spawnSync } from "node:child_process";
import fs from "node:fs";
import os from "node:os";
import path from "node:path";
import { fileURLToPath } from "node:url";
import { resolveAtomProvider } from "../packages/atom/resolve.js";

const PACKAGE_SRC = fileURLToPath(new URL("../packages/atom/", import.meta.url));
const { kind, preferredPkg } = resolveAtomProvider();

// Run the launcher as npm installs it, with a script in place of the native atom that prints the
// PHP_PARSER_BIN it gets.
function parserSeenByAtom({ shipped, given }) {
  const root = fs.realpathSync(fs.mkdtempSync(path.join(os.tmpdir(), "atom-php-")));
  try {
    const modules = path.join(root, "node_modules");
    const launcher = path.join(modules, "@appthreat", "atom");
    fs.mkdirSync(launcher, { recursive: true });
    for (const file of fs.readdirSync(PACKAGE_SRC)) {
      if (file.endsWith(".js") || file === "package.json") {
        fs.copyFileSync(path.join(PACKAGE_SRC, file), path.join(launcher, file));
      }
    }
    const bin = path.join(modules, preferredPkg, "bin");
    fs.mkdirSync(bin, { recursive: true });
    fs.writeFileSync(
      path.join(bin, "atom"),
      '#!/bin/sh\necho "parser=${PHP_PARSER_BIN-unset}"\n',
      { mode: 0o755 }
    );
    if (shipped) {
      fs.writeFileSync(path.join(bin, "php-parse"), "");
    }
    const env = { ...process.env };
    delete env.PHP_PARSER_BIN;
    if (given !== undefined) {
      env.PHP_PARSER_BIN = given;
    }
    const result = spawnSync(process.execPath, [path.join(launcher, "index.js")], {
      cwd: root,
      encoding: "utf8",
      env
    });
    assert.equal(result.status, 0, result.stderr);
    return result.stdout.trim().replace(root, "").replace("parser=", "");
  } finally {
    fs.rmSync(root, { recursive: true, force: true });
  }
}

test(
  "atom gets a PHP_PARSER_BIN only for a parser that exists or that the caller names",
  { skip: process.platform === "win32" || kind !== "native" },
  () => {
    assert.equal(parserSeenByAtom({ shipped: false }), "unset");
    assert.equal(parserSeenByAtom({ shipped: false, given: "/opt/php-parse" }), "/opt/php-parse");
    assert.equal(parserSeenByAtom({ shipped: true, given: "/opt/php-parse" }), "/opt/php-parse");
    assert.equal(
      parserSeenByAtom({ shipped: true }),
      path.join("/node_modules", preferredPkg, "bin", "php-parse")
    );
  }
);
