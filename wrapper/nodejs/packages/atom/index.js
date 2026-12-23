#!/usr/bin/env node

import { platform as _platform } from "node:os";
import { dirname, join, delimiter } from "node:path";
import { existsSync, readFileSync } from "node:fs";
import { spawnSync } from "node:child_process";
import { fileURLToPath } from "node:url";
import { locateAtomBinary, describeAtomSearch } from "./resolve.js";
import { absolutePathDirectories, resolveJavaPath } from "./java-command.js";
import { splitRuntimeOptions, superviseRuntime } from "./supervise.js";

export { TIMEOUT_EXIT_CODE } from "./supervise.js";

const isWin = _platform() === "win32";

// On Windows the JVM and its children search the working directory of the process that starts
// them for a program named without a path, and that working directory is the scanned project.
// The variable takes effect in the environment of the process doing the lookup, so setting it
// here stops this process and every child inheriting this environment from searching. The
// programs this package starts are named by absolute path; this is defence in depth for what
// the JVM and its children start.
if (isWin && process.env.NoDefaultCurrentDirectoryInExePath === undefined) {
  process.env.NoDefaultCurrentDirectoryInExePath = "1";
}

const dirName = dirname(fileURLToPath(import.meta.url));
const selfPJson = JSON.parse(
  readFileSync(join(dirName, "package.json"), "utf8")
);
export const ATOM_VERSION = selfPJson.version;

export const JVM_ARGS = "-XX:MinRAMPercentage=30 -XX:MaxRAMPercentage=90";
export const JAVA_OPTS =
  process.env?.ATOM_JVM_ARGS || `${process.env?.JAVA_OPTS || ""} ${JVM_ARGS}`;
export const APP_MAIN_CLASS = "io.appthreat.atom.Atom";

export let LOG4J_CONFIG;
export let ATOM_HOME;
export let APP_LIB_DIR;
export let PHP_PARSER_BIN;
export let APP_CLASSPATH;

const provider = locateAtomBinary();

if (provider) {
  if (provider.kind === "native") {
    ATOM_HOME = dirname(dirname(provider.binPath));
  } else {
    ATOM_HOME = provider.pluginsDir;
    APP_LIB_DIR = join(ATOM_HOME, "lib");
    LOG4J_CONFIG = join(ATOM_HOME, "log4j2.xml");
    APP_CLASSPATH = join(
      APP_LIB_DIR,
      `io.appthreat.atom-${ATOM_VERSION}-classpath.jar`
    );
  }
  // The published packages hold no php-parse. phpastgen reads the variable as well, so naming a
  // missing file would keep it from using its own parser, and no PHP file would be parsed.
  const phpParser = join(ATOM_HOME, "bin", "php-parse");
  if (existsSync(phpParser)) {
    PHP_PARSER_BIN = phpParser;
  }
}

function detectJava() {
  const java = resolveJavaPath();
  if (!java) {
    return false;
  }
  const result = spawnSync(java, ["-version"], {
    encoding: "utf-8"
  });
  return result.status === 0 && !result.error;
}

export const executeAtom = (atomArgs) => {
  if (!provider) {
    console.error(
      "Error: The '@appthreat/atom' package was not installed correctly or is unsupported on this platform."
    );
    console.error(
      "Please verify your installation and make sure optional dependencies are not blocked."
    );
    // Dump the full resolution search so installation issues are diagnosable from
    // CI logs without needing to re-run with ATOM_DEBUG.
    try {
      const diag = describeAtomSearch();
      console.error(
        `\n[atom] resolution diagnostics:\n` +
          `  dispatcher dir: ${diag.selfDir}\n` +
          `  platform=${diag.platform} arch=${diag.arch} libc=${diag.libc}\n` +
          `  preferred package: ${diag.preferredPkg}\n` +
          `  paths checked (${diag.attempts.length}):`
      );
      for (const a of diag.attempts) {
        console.error(
          `    [${a.exists ? "found" : "missing"}] (${a.pkg}, ${a.kind}) ${a.path}`
        );
      }
    } catch (e) {
      console.error(`[atom] failed to produce diagnostics: ${e?.message || e}`);
    }
    process.exit(1);
  }

  const cwd = process.env.ATOM_CWD || process.cwd();
  const env = { ...process.env, ATOM_HOME };
  // A caller-supplied PHP_PARSER_BIN wins.
  if (!env.PHP_PARSER_BIN && PHP_PARSER_BIN) {
    env.PHP_PARSER_BIN = PHP_PARSER_BIN;
  }

  if (provider.kind === "native") {
    superviseRuntime(provider.binPath, atomArgs, env, cwd);
    return;
  }
  if (!detectJava()) {
    const atomJavaHome = process.env.ATOM_JAVA_HOME || process.env.JAVA_HOME;
    if (atomJavaHome) {
      // Only absolute entries are kept: an empty PATH entry means the working directory on
      // POSIX, and this directory is the scanned project.
      process.env.PATH = [
        join(atomJavaHome, "bin"),
        ...absolutePathDirectories(process.env.PATH)
      ].join(delimiter);
      env.PATH = process.env.PATH;
    } else {
      console.warn(
        "A Java JDK is not installed or can't be found. Please install JDK version 21 or higher before running atom."
      );
      process.exit(1);
    }
  }

  // The JVM starts by absolute path: JAVA_HOME's java when there is one, else the java found
  // in the absolute PATH directories (never a bare name, which the working directory could
  // supply).
  const JAVACMD = process.env.JAVA_HOME
    ? join(process.env.JAVA_HOME, "bin", "java" + (isWin ? ".exe" : ""))
    : resolveJavaPath();
  if (!JAVACMD) {
    console.warn(
      "java was not found in the absolute PATH directories. Set JAVA_HOME, or install JDK version 21 or higher."
    );
    process.exit(1);
  }

  // Runtime options given in front of the atom arguments belong to the JVM. They come after
  // JAVA_OPTS so that an explicit heap size overrides the default RAM percentages.
  const { runtimeOptions, programArgs } = splitRuntimeOptions(atomArgs);
  const atomLibs = [APP_CLASSPATH];
  const args = JAVA_OPTS.trim()
    .split(" ")
    .filter(Boolean)
    .concat(runtimeOptions, [
      "-cp",
      atomLibs.join(delimiter),
      `-Dlog4j2.configurationFile=${LOG4J_CONFIG}`,
      APP_MAIN_CLASS,
      ...programArgs
    ]);
  superviseRuntime(JAVACMD, args, env, cwd);
};

if (process.argv[1]) {
  const argv = process.argv.slice(2);
  executeAtom(argv);
}
