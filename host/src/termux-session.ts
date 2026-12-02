import { spawn } from "node:child_process";
import { createHash } from "node:crypto";
import { open, readdir, readFile, rename, rm, stat, writeFile } from "node:fs/promises";
import { join } from "node:path";
import { type HostEnv, withoutHostVariables } from "./env.js";
import { isObject } from "./framing.js";

/** How long the user's startup files get before Pi starts with the host's own environment. */
const CAPTURE_TIMEOUT_MS = 5000;
/** Variables that describe the capturing shell itself and would be stale in Pi. */
const SHELL_BOOKKEEPING: Record<string, true> = { PWD: true, OLDPWD: true, SHLVL: true, _: true };
const CACHE_FILE = "session-env-cache.json";

async function statSignature(file: string): Promise<string> {
  try {
    const info = await stat(file);
    return `${info.mtimeMs}:${info.size}:${info.ino}`;
  } catch {
    return "-";
  }
}

/** Startup files whose modification invalidates the cached Termux session environment. */
async function watchedPaths(env: HostEnv): Promise<string[]> {
  const profileDir = join(env.prefix, "etc", "profile.d");
  const profileEntries = await readdir(profileDir).then(
    (names) => names.toSorted().map((name) => join(profileDir, name)),
    () => [] as string[],
  );
  return [
    join(env.prefix, "bin", "login"),
    join(env.prefix, "etc", "profile"),
    profileDir,
    ...profileEntries,
    join(env.prefix, "etc", "bash.bashrc"),
    join(env.prefix, "etc", "termux-login.sh"),
    join(env.prefix, "etc", "zshrc"),
    join(env.home, ".profile"),
    join(env.home, ".bash_profile"),
    join(env.home, ".bash_login"),
    join(env.home, ".bashrc"),
    join(env.home, ".zshrc"),
    join(env.home, ".zprofile"),
    join(env.home, ".zshenv"),
    join(env.home, ".env"),
    join(env.home, ".termux", "shell"),
    join(env.home, ".config", "fish", "config.fish"),
  ];
}

async function sessionFingerprint(env: HostEnv, base: NodeJS.ProcessEnv): Promise<string> {
  const paths = await watchedPaths(env);
  const signatures = await Promise.all(paths.map(statSignature));
  const hash = createHash("sha256");
  hash.update(`${env.prefix}\0${env.home}\0`);
  for (const key of Object.keys(base).toSorted()) {
    const value = base[key];
    if (value !== undefined) hash.update(`${key}=${value}\0`);
  }
  for (let i = 0; i < paths.length; i++) {
    hash.update(`${paths[i]}=${signatures[i]}\0`);
  }
  return hash.digest("hex");
}

async function readCachedEnv(file: string, fingerprint: string): Promise<Record<string, string> | undefined> {
  try {
    const parsed = JSON.parse(await readFile(file, "utf8")) as unknown;
    if (!isObject(parsed) || parsed.fingerprint !== fingerprint || !isObject(parsed.variables)) return undefined;
    const variables: Record<string, string> = {};
    for (const [key, value] of Object.entries(parsed.variables)) {
      if (typeof value !== "string") return undefined;
      variables[key] = value;
    }
    return variables;
  } catch {
    return undefined;
  }
}

async function writeCachedEnv(file: string, fingerprint: string, variables: Record<string, string>): Promise<void> {
  const tmp = `${file}.${process.pid}.tmp`;
  try {
    await writeFile(tmp, JSON.stringify({ fingerprint, variables }));
    await rename(tmp, file);
  } catch {
    await rm(tmp, { force: true }).catch(() => undefined);
  }
}

/**
 * Runs Termux's `login` as an interactive login shell, the way a Termux session starts, and returns the environment its
 * profile and `~/.bashrc` leave behind. `env -0` writes to a file on fd 3, so whatever the startup files print stays out
 * of it. Undefined when the shell fails, never runs the command (a startup file that `exec`s another program), or
 * outlasts `CAPTURE_TIMEOUT_MS`.
 */
async function captureSessionEnv(env: HostEnv, base: NodeJS.ProcessEnv): Promise<Record<string, string> | undefined> {
  const file = join(env.root, `session-env-${process.pid}`);
  const output = await open(file, "w+");
  try {
    const child = spawn(join(env.prefix, "bin", "login"), ["-i", "-c", "env -0 >&3"], {
      env: base,
      stdio: ["ignore", "ignore", "ignore", output.fd],
      detached: true,
    });
    const { promise, resolve } = Promise.withResolvers<number | null>();
    child.on("error", () => resolve(null));
    child.on("exit", resolve);
    const timer = setTimeout(() => {
      if (child.pid !== undefined) process.kill(-child.pid, "SIGKILL");
    }, CAPTURE_TIMEOUT_MS);
    const code = await promise;
    clearTimeout(timer);
    if (code !== 0) return undefined;
    const variables: Record<string, string> = {};
    // By path: the shell's write moved the shared file offset to the end.
    for (const entry of (await readFile(file, "utf8")).split("\0")) {
      const separator = entry.indexOf("=");
      if (separator <= 0) continue;
      const name = entry.slice(0, separator);
      if (SHELL_BOOKKEEPING[name] === undefined) variables[name] = entry.slice(separator + 1);
    }
    return Object.keys(variables).length > 0 ? variables : undefined;
  } finally {
    await output.close();
    await rm(file, { force: true });
  }
}

/**
 * The environment for Pi: what a Termux session exports after its profile and `~/.bashrc`, such as API keys and PATH
 * additions, so Pi, its extensions and the commands it runs see what `pi` in a Termux terminal would. The startup files
 * run without the host's own variables, and Pipkin's config directory wins over one the user exports. Cached under
 * `$PIPKIN_ROOT` while the base environment and startup files stay unchanged so chats don't spawn a login shell every
 * time. Falls back to the host's environment, minus its own variables, when the capture fails.
 */
export async function termuxSessionEnv(env: HostEnv): Promise<NodeJS.ProcessEnv> {
  const base = withoutHostVariables(process.env);
  const cacheFile = join(env.root, CACHE_FILE);
  const fingerprint = await sessionFingerprint(env, base);
  const cached = await readCachedEnv(cacheFile, fingerprint);
  if (cached !== undefined) return { ...cached, PI_CODING_AGENT_DIR: env.configDir };
  const captured = await captureSessionEnv(env, base);
  if (captured !== undefined) await writeCachedEnv(cacheFile, fingerprint, captured);
  return { ...(captured ?? base), PI_CODING_AGENT_DIR: env.configDir };
}
