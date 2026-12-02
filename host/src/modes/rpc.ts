import { spawn } from "node:child_process";
import { readFile, stat, writeFile } from "node:fs/promises";
import type { Socket } from "node:net";
import { join } from "node:path";
import type { Readable } from "node:stream";
import {
  AppInputRouter,
  CHANNEL_FD,
  ChannelReader,
  encodeChannelMessage,
  HELLO_TOPIC,
  OutputMerger,
} from "../channel.js";
import { compileCacheDir, ensureJitiCacheDir, folderNotFound, HostError, installedPiVersion, loadPi, piEntry, piInstallComplete } from "../env.js";
import { isObject } from "../framing.js";
import type { ModeContext } from "../mode.js";
import { nullableStringParam, stringParam } from "../params.js";
import { installedPipkinExtensionFiles, pipkinExtensionFingerprintsParam, REMOTE_EXTENSION } from "../pipkin-extensions.js";
import { remoteSystemAppend, SYSTEM_APPEND } from "../prompt.js";
import { findHost } from "../remote/hosts.js";
import { remotePaths } from "../remote/paths.js";
import { readStandIn } from "../remote/stand-ins.js";
import { openSettingsIfValid, readGlobalSettings, userNpmPackages } from "../settings.js";
import { termuxSessionEnv } from "../termux-session.js";
import { configBusy, isConfigLocked } from "../config-lock.js";

const STDERR_TAIL = 16 * 1024;
const TERM_AFTER_MS = 5000;
const KILL_AFTER_MS = 5000;
/**
 * Pi output the host holds while Pipkin is not reading, for example while the phone has frozen Pipkin with the screen
 * off. Below this Pi never waits on Pipkin; above it Pi waits until Pipkin reads again, so the host's memory stays
 * bounded.
 */
const OUTPUT_BACKLOG_LIMIT = 32 * 1024 * 1024;
/** Pipkin's copy of pi-web-access, and the npm package a user can install in its place. */
const WEB_ACCESS_EXTENSION = "pipkin-web-access";
const WEB_ACCESS_NPM_PACKAGE = "pi-web-access";

/** Keeps only the newest bytes of Pi's stderr for the exit report. */
class TailBuffer {
  private bytes: Buffer = Buffer.alloc(0);

  push(chunk: Buffer): void {
    const joined = Buffer.concat([this.bytes, chunk]);
    this.bytes = joined.length > STDERR_TAIL ? Buffer.from(joined.subarray(joined.length - STDERR_TAIL)) : joined;
  }

  text(): string {
    return this.bytes.toString("utf8");
  }
}

/**
 * One timestamped line on the host's stderr. Termux returns it to Pipkin once the host exits, which logs it, so a
 * dropped connection can be traced to its side.
 */
function note(message: string): void {
  process.stderr.write(`pipkin-host rpc ${new Date().toISOString()}: ${message}\n`);
}

/** Notes a channel line from [from] that the host dropped, which only a bug in Pipkin sends. */
function droppedChannelLine(from: string): (reason: string) => void {
  return (reason) => note(`dropped a channel line from ${from}: ${reason}`);
}

/**
 * Copies Pi's stdout through [merger] to the socket like `pipe`, but lets up to `OUTPUT_BACKLOG_LIMIT` bytes queue in
 * the socket instead of pipe's 16 KiB, so Pi keeps working while Pipkin is not reading. Never ends the socket: the exit
 * line follows Pi's output. Once the socket is gone the output is dropped, so a Pi waiting to write gets going again
 * and sees its stdin close instead of waiting for SIGTERM.
 */
function forwardOutput(output: Readable, socket: Socket, merger: OutputMerger): void {
  output.on("data", (chunk: Buffer) => {
    if (!socket.writable) return;
    merger.output(chunk);
    if (socket.writableLength >= OUTPUT_BACKLOG_LIMIT) output.pause();
  });
  socket.on("drain", () => output.resume());
  socket.on("close", () => output.resume());
}

/**
 * Sets pipkin-web-access's `toolActivation` to `eager` in its `web-search.json` unless the user chose one, so every
 * chat has the web tools from its first request instead of behind a `web_enable` call some models only make
 * sometimes. A file that is not a JSON object is left alone; the extension reports it itself. So is one with
 * `toolExposure: "deferred"`, which the extension refuses to load beside `eager`.
 */
async function defaultWebToolsToEager(configDir: string): Promise<void> {
  const path = join(configDir, "web-search.json");
  let config: unknown;
  try {
    config = JSON.parse(await readFile(path, "utf8"));
  } catch (error) {
    if ((error as NodeJS.ErrnoException).code !== "ENOENT") return;
    config = {};
  }
  if (!isObject(config) || "toolActivation" in config || config.toolExposure === "deferred") return;
  await writeFile(path, `${JSON.stringify({ ...config, toolActivation: "eager" }, null, 2)}\n`);
}

/**
 * Sets Pi's `steeringMode` to `all` unless the user chose one, so every steer sent during a turn reaches the model
 * together, as Pipkin's single steering box shows them. Writes through Pi's locked `SettingsManager`, since another
 * chat's Pi may be saving settings too; Pi itself reports settings it cannot read. A failed write only leaves Pi's
 * one-at-a-time default, which the steering box follows as well.
 */
async function defaultSteeringToAll(ctx: ModeContext, settings: unknown): Promise<void> {
  if (isObject(settings) && "steeringMode" in settings) return;
  const current = openSettingsIfValid(ctx, await loadPi(ctx.env.root));
  if (current === undefined || current.manager.getGlobalSettings().steeringMode !== undefined) return;
  current.manager.setSteeringMode("all");
  await current.manager.flush();
}

/** Error results for rpc; success has no result line, only `pipkin_exit`. */
function fail(ctx: ModeContext, refusal: HostError): void {
  ctx.conn.send({ type: "pipkin_result", ok: false, error: refusal.message, code: refusal.code, i18n: refusal.i18n });
  ctx.conn.finish();
}

/** What a remote chat's Pi starts with instead of a local one's: `pipkin-remote`, and a prompt naming the remote. */
interface RemoteChat {
  extension: string;
  prompt: string;
}

/**
 * The remote chat in [cwd], or null when it's a local folder; the refusal to send when its host was removed or Pipkin's
 * `pipkin-remote` isn't among the installed [extensionFiles], which only an out-of-date app leaves out.
 */
async function remoteChat(ctx: ModeContext, cwd: string, extensionFiles: { name: string; path: string }[]): Promise<RemoteChat | HostError | null> {
  const paths = remotePaths(ctx.env.configDir, ctx.env.prefix, ctx.env.home);
  const standIn = await readStandIn(paths.remotes, cwd);
  if (standIn === null) return null;
  const extension = extensionFiles.find(({ name }) => name === REMOTE_EXTENSION);
  if (extension === undefined) {
    return new HostError("pi_version", "The agent's bundled extensions are out of date", { key: "agent_extensions_outdated" });
  }
  try {
    const host = await findHost(paths, standIn.hostId);
    return { extension: extension.path, prompt: remoteSystemAppend(host, standIn.path) };
  } catch (error) {
    if (error instanceof HostError) return error;
    throw error;
  }
}

/**
 * Bridges the socket to `pi --mode rpc` byte-for-byte. Pi exits on stdin EOF, so closing the
 * socket stops the agent; signals only cover a Pi that ignores EOF.
 */
export async function rpc(ctx: ModeContext): Promise<void> {
  const cwd = stringParam(ctx.params, "cwd");
  const sessionPath = nullableStringParam(ctx.params, "sessionPath");
  const expectedVersion = stringParam(ctx.params, "expectedVersion");
  const packageJson = stringParam(ctx.params, "packageJson");
  const pipkinExtensions = pipkinExtensionFingerprintsParam(ctx.params);
  const [installed, installedPackageJson, installComplete, extensionFiles, isDirectory, configLocked] = await Promise.all([
    installedPiVersion(ctx.env.root),
    readFile(join(ctx.env.root, "pi", "package.json"), "utf8").catch(() => null),
    piInstallComplete(ctx.env.root),
    installedPipkinExtensionFiles(ctx.env.root, pipkinExtensions),
    stat(cwd).then(
      (stats) => stats.isDirectory(),
      () => false,
    ),
    isConfigLocked(ctx.env),
  ]);
  if (installed !== expectedVersion) {
    const refusal =
      installed === null
        ? new HostError("pi_version", `The agent is not installed; Pipkin needs ${expectedVersion}`, {
            key: "agent_not_installed_needs",
            args: { expected: expectedVersion },
          })
        : new HostError("pi_version", `Agent ${installed} is installed; Pipkin needs ${expectedVersion}`, {
            key: "agent_version_mismatch",
            args: { installed, expected: expectedVersion },
          });
    fail(ctx, refusal);
    return;
  }
  // The runtime's packages and Pipkin's extensions can change while Pi's version stays put; ensure installs both.
  if (installedPackageJson !== packageJson) {
    fail(ctx, new HostError("pi_version", "The agent's packages are out of date", { key: "agent_packages_outdated" }));
    return;
  }
  if (!installComplete) {
    fail(ctx, new HostError("pi_version", "The agent's install is incomplete", { key: "agent_install_incomplete" }));
    return;
  }
  if (extensionFiles === null) {
    fail(ctx, new HostError("pi_version", "The agent's bundled extensions are out of date", { key: "agent_extensions_outdated" }));
    return;
  }
  if (!isDirectory) {
    fail(ctx, folderNotFound("cwd_missing", cwd));
    return;
  }
  const remote = await remoteChat(ctx, cwd, extensionFiles);
  if (remote instanceof HostError) {
    fail(ctx, remote);
    return;
  }
  // A restore swaps the configuration while it holds the lock, and an extension update rewrites the packages Pi loads;
  // Pi must start on one side of the change or the other.
  if (configLocked) {
    fail(ctx, configBusy());
    return;
  }

  const [entry, settings, sessionEnv] = await Promise.all([
    piEntry(ctx.env.root),
    readGlobalSettings(ctx.env.configDir).then(async (loaded) => {
      await defaultSteeringToAll(ctx, loaded);
      return loaded;
    }),
    termuxSessionEnv(ctx.env),
    pipkinExtensions.some(({ name }) => name === WEB_ACCESS_EXTENSION) ? defaultWebToolsToEager(ctx.env.configDir) : Promise.resolve(),
    ensureJitiCacheDir(ctx.env.root),
  ]);
  const args = [entry, "--mode", "rpc"];
  if (sessionPath !== null) args.push("--session", sessionPath);
  // Pi exits when two copies of one extension register the same tools, so pi-web-access from npm replaces Pipkin's copy.
  const replacedByNpm = userNpmPackages(settings).has(WEB_ACCESS_NPM_PACKAGE);
  for (const { name, path } of extensionFiles) {
    if (name !== REMOTE_EXTENSION && !(replacedByNpm && name === WEB_ACCESS_EXTENSION)) args.push("--extension", path);
  }
  // Last, so it turns grep, find and ls off after every other extension set up its tools.
  if (remote !== null) args.push("--extension", remote.extension);
  args.push("--append-system-prompt", remote === null ? SYSTEM_APPEND : remote.prompt);
  const env: NodeJS.ProcessEnv =
    sessionEnv.NODE_COMPILE_CACHE !== undefined || sessionEnv.NODE_DISABLE_COMPILE_CACHE !== undefined
      ? sessionEnv
      : { ...sessionEnv, NODE_COMPILE_CACHE: compileCacheDir(ctx.env.root) };
  // The channel socket goes last, at CHANNEL_FD; Pi hands none of its fds past stderr to the commands it runs.
  const child = spawn(process.execPath, args, { cwd, env, stdio: ["pipe", "pipe", "pipe", "pipe"] });
  const channel = child.stdio[CHANNEL_FD] as Socket;
  const { socket } = ctx.conn;
  const stderr = new TailBuffer();
  child.stderr.on("data", (chunk: Buffer) => {
    stderr.push(chunk);
  });
  child.stdin.on("error", () => undefined);
  channel.on("error", (error) => note(`channel error: ${error.message}`));
  const merger = new OutputMerger((data) => {
    if (socket.writable) socket.write(data);
  });
  const fromPi = new ChannelReader((message) => merger.channel(message), droppedChannelLine("pi"));
  channel.on("data", (chunk: Buffer) => fromPi.push(chunk));
  channel.write(encodeChannelMessage({ topic: HELLO_TOPIC, data: null }));

  let reported = false;
  const report = (code: number | null, signal: string | null): void => {
    if (reported) return;
    reported = true;
    note(`pi exited: code=${code} signal=${signal} socketWritable=${socket.writable}`);
    merger.end();
    ctx.conn.send({ type: "pipkin_exit", code, signal, stderr: stderr.text() });
    ctx.conn.finish();
  };
  // `close` fires only after stdout and the channel ended, so the exit line follows everything Pi sent.
  child.on("close", report);
  child.on("error", (error) => {
    stderr.push(Buffer.from(`\n${error.message}\n`));
    report(null, null);
  });

  const toPi = new AppInputRouter(
    (data) => {
      if (!child.stdin.write(data)) socket.pause();
    },
    (message) => {
      if (!channel.destroyed) channel.write(encodeChannelMessage(message));
    },
    droppedChannelLine("the app"),
  );
  child.stdin.on("drain", () => socket.resume());
  const { leftover } = ctx.conn;
  if (leftover.length > 0) toPi.push(leftover);
  socket.on("data", (chunk: Buffer) => toPi.push(chunk));
  socket.on("end", () => {
    toPi.end();
    child.stdin.end();
  });
  socket.resume();
  forwardOutput(child.stdout, socket, merger);
  socket.on("end", () => {
    note("Pipkin ended the connection");
  });
  socket.on("error", (error) => {
    note(`socket error: ${error.message}`);
  });

  const stop = (): void => {
    note("stopping pi");
    if (!child.stdin.writableEnded) child.stdin.end();
    const running = (): boolean => child.exitCode === null && child.signalCode === null;
    setTimeout(() => {
      if (!running()) return;
      note("pi ignored stdin EOF; sending SIGTERM");
      child.kill("SIGTERM");
      setTimeout(() => {
        if (!running()) return;
        note("pi ignored SIGTERM; sending SIGKILL");
        child.kill("SIGKILL");
      }, KILL_AFTER_MS).unref();
    }, TERM_AFTER_MS).unref();
  };
  if (ctx.signal.aborted) stop();
  else ctx.signal.addEventListener("abort", stop, { once: true });
}
