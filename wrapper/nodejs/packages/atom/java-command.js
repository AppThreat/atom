import { join } from "node:path";
import { statSync } from "node:fs";

const isWin = process.platform === "win32";

const isBareName = (name) =>
  name && !name.includes("/") && !name.includes("\\") && name !== "." && name !== "..";

/** The java command to run, by absolute path. A bare name is resolved against the absolute
  * PATH directories only: on Windows the working directory (the scanned project) is searched
  * before PATH, and an empty PATH entry means the working directory on POSIX, so neither kind
  * of entry is consulted. A JAVA_CMD override naming a path is taken as given.
  */
export function resolveJavaPath(env = process.env) {
  if (env.JAVA_CMD && !isBareName(env.JAVA_CMD)) {
    return env.JAVA_CMD;
  }
  const name = "java" + (isWin ? ".exe" : "");
  const pathEnv = env.PATH || env.Path || "";
  for (const entry of pathEnv.split(isWin ? ";" : ":")) {
    const isAbsoluteEntry = isWin
      ? /^[A-Za-z]:[\\/]/.test(entry) || entry.startsWith("\\\\")
      : entry.startsWith("/");
    if (!entry || !isAbsoluteEntry) {
      continue;
    }
    const full = join(entry, name);
    try {
      if (statSync(full).isFile()) {
        return full;
      }
    } catch {
      // not in this directory
    }
  }
  return name;
}
