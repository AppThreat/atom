import { isAbsolute, join, win32, posix } from "node:path";
import { statSync } from "node:fs";

const isWin = process.platform === "win32";

const isBareName = (name) =>
  name &&
  !name.includes("/") &&
  !name.includes("\\") &&
  name !== "." &&
  name !== "..";

/**
 * The absolute directories a PATH value lists. Empty and relative entries are dropped: an empty
 * entry means the working directory on POSIX, a relative one depends on it, and the working
 * directory is the scanned project. Windows entries may be quoted.
 */
export function absolutePathDirectories(pathEnv, windows = isWin) {
  const pathApi = windows ? win32 : posix;
  return (pathEnv || "")
    .split(pathApi.delimiter)
    .map((entry) => (windows ? entry.trim().replace(/^"(.*)"$/, "$1") : entry))
    .filter((entry) => entry && pathApi.isAbsolute(entry));
}

const pathOf = (env) => {
  const key = Object.keys(env).find((k) => k.toUpperCase() === "PATH");
  return key ? env[key] : "";
};

/**
 * The absolute path of the program `name` in the absolute PATH directories, or null. On Windows
 * the names tried are `<name>.exe`, `<name>.cmd` and `<name>.bat`, in that order. A bare name is
 * never handed to the operating system, which on Windows looks in the working directory first.
 */
export function resolveProgramPath(name, env = process.env, windows = isWin) {
  if (!isBareName(name)) {
    return null;
  }
  const names = windows
    ? [".exe", ".cmd", ".bat"].map((ext) =>
        name.toLowerCase().endsWith(ext) ? name : name + ext
      )
    : [name];
  for (const dir of absolutePathDirectories(pathOf(env), windows)) {
    for (const candidate of names) {
      const full = (windows ? win32 : posix).join(dir, candidate);
      try {
        if (statSync(full).isFile()) {
          return full;
        }
      } catch {
        // not in this directory
      }
    }
  }
  return null;
}

/**
 * The java command to run, by absolute path, or null when there is none. A JAVA_CMD naming a
 * path is taken as given (made absolute); a bare JAVA_CMD such as `java21`, or the default
 * `java`, is looked up in the absolute PATH directories only.
 */
export function resolveJavaPath(env = process.env, windows = isWin) {
  const override = env.JAVA_CMD;
  if (override && !isBareName(override)) {
    return isAbsolute(override) ? override : join(process.cwd(), override);
  }
  return resolveProgramPath(override || "java", env, windows);
}
