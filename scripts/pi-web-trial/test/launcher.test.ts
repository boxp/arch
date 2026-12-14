// Expected behaviour comes from the spec note
// (Obsidian: Projects/pi-web-agent-trial/spec.md「起動・停止と Pod 再作成後の自動起動」), not from
// the implementation. The launcher runs against a temporary $ROOT whose "pi-web-ui" and "gate" are
// tiny stand-ins that only listen on their ports and answer /api/health.
import assert from "node:assert/strict";
import { type ChildProcess, spawn, spawnSync } from "node:child_process";
import { existsSync, mkdirSync, mkdtempSync, readFileSync, rmSync, writeFileSync } from "node:fs";
import { createServer, get } from "node:http";
import type { AddressInfo } from "node:net";
import { tmpdir } from "node:os";
import { dirname, join } from "node:path";
import { after, test } from "node:test";
import { fileURLToPath } from "node:url";

const LAUNCHER = join(dirname(fileURLToPath(import.meta.url)), "..", "bin", "pi-web-trial");
const roots: string[] = [];
const children: ChildProcess[] = [];

after(() => {
	for (const c of children) if (c.exitCode === null) c.kill("SIGKILL");
	for (const r of roots) {
		spawnSync("tmux", ["-L", `pwt-test-${r.split("/").pop()}`, "kill-server"]);
		rmSync(join(tmpdir(), `tmux-${process.getuid?.()}`, `pwt-test-${r.split("/").pop()}`), { force: true });
		rmSync(r, { recursive: true, force: true });
	}
});

// Stand-in server: listens on the port from --port (gate) or PI_WEB_PORT (pi-web-ui) and answers
// /api/health with its pid. Each start appends a line to $ROOT/spawned.log.
const STUB = `
import { createServer } from "node:http";
import { appendFileSync } from "node:fs";
const i = process.argv.indexOf("--port");
const port = Number(i >= 0 ? process.argv[i + 1] : process.env.PI_WEB_PORT);
const root = process.env.STUB_ROOT_HINT || process.argv.find((a) => a.includes("/pwt-root-"))?.replace(/\\/(gate|pwu)\\/.*$/, "");
if (root) appendFileSync(root + "/spawned.log", (i >= 0 ? "gate" : "ui") + " " + process.pid + "\\n");
createServer((_q, s) => { s.end(JSON.stringify({ ok: true, pid: process.pid })); }).listen(port, "127.0.0.1");
`;

async function freePort(): Promise<number> {
	const s = createServer();
	await new Promise<void>((r) => s.listen(0, "127.0.0.1", r));
	const p = (s.address() as AddressInfo).port;
	await new Promise<void>((r) => s.close(() => r()));
	return p;
}

type Env = { root: string; env: NodeJS.ProcessEnv; port: number };

async function setup(opts: { installed?: boolean } = {}): Promise<Env> {
	const root = mkdtempSync(join(tmpdir(), "pwt-root-"));
	roots.push(root);
	const vault = join(root, "vault");
	mkdirSync(vault, { recursive: true });
	if (opts.installed !== false) install(root);
	writeFileSync(join(root, "ui"), "pwu\n");
	const port = await freePort();
	const env = {
		PATH: process.env.PATH,
		HOME: root,
		PI_WEB_TRIAL_ROOT: root,
		PI_WEB_TRIAL_VAULT: vault,
		PI_WEB_TRIAL_GATE_PORT: String(port),
		PI_WEB_TRIAL_PWU_PORT: String(await freePort()),
		PI_WEB_TRIAL_ACCESS_PORT: String(await freePort()),
		PI_WEB_TRIAL_SUPERVISE_INTERVAL: "0.3",
		PI_WEB_TRIAL_TMUX_SOCKET: `pwt-test-${root.split("/").pop()}`,
	};
	return { root, env, port };
}

function install(root: string) {
	const pkg = join(root, "pwu/node_modules/pi-web-ui/dist/server");
	mkdirSync(pkg, { recursive: true });
	writeFileSync(join(pkg, "index.js"), STUB);
	writeFileSync(join(pkg, "resolve-global-sdk.js"), "");
	mkdirSync(join(root, "gate"), { recursive: true });
	writeFileSync(join(root, "gate/gate.ts"), STUB);
}

function cli(e: Env, ...args: string[]) {
	return spawnSync("bash", [LAUNCHER, ...args], { env: e.env, encoding: "utf8", timeout: 90_000 });
}

function supervise(e: Env): ChildProcess {
	const c = spawn("bash", [LAUNCHER, "supervise"], { env: e.env, stdio: "ignore" });
	children.push(c);
	return c;
}

function health(port: number): Promise<{ pid: number } | null> {
	return new Promise((resolve) => {
		const q = get({ host: "127.0.0.1", port, path: "/api/health", timeout: 1000 }, (r) => {
			let b = "";
			r.on("data", (d) => (b += d));
			r.on("end", () => resolve(r.statusCode === 200 ? JSON.parse(b) : null));
		});
		q.on("error", () => resolve(null));
		q.on("timeout", () => {
			q.destroy();
			resolve(null);
		});
	});
}

async function until<T>(f: () => Promise<T> | T, ms = 15_000): Promise<T> {
	const end = Date.now() + ms;
	for (;;) {
		const v = await f();
		if (v) return v;
		if (Date.now() > end) throw new Error("timed out");
		await new Promise((r) => setTimeout(r, 100));
	}
}

const sleep = (ms: number) => new Promise((r) => setTimeout(r, ms));
const spawned = (e: Env) =>
	existsSync(join(e.root, "spawned.log")) ? readFileSync(join(e.root, "spawned.log"), "utf8").trim().split("\n") : [];
const exited = (c: ChildProcess) => new Promise((r) => (c.exitCode !== null ? r(c.exitCode) : c.once("exit", r)));

test("Pod start without the stop marker: supervise starts the UI and the gate", async () => {
	const e = await setup();
	const s = supervise(e);
	await until(() => health(e.port));
	const st = cli(e, "status");
	assert.equal(st.status, 0);
	assert.match(st.stdout, /manager: supervisor/);
	assert.match(st.stdout, /stopped: no/);
	s.kill("SIGTERM");
	await exited(s);
});

test("Pod start with the stop marker: supervise keeps it stopped, start brings it up", async () => {
	const e = await setup();
	writeFileSync(join(e.root, "stopped"), "");
	const s = supervise(e);
	await sleep(2000);
	assert.equal(await health(e.port), null);
	assert.deepEqual(spawned(e), []);
	assert.equal(s.exitCode, null); // still waiting, not crashed
	const r = cli(e, "start");
	assert.equal(r.status, 0, r.stderr);
	assert.ok(await health(e.port));
	assert.equal(existsSync(join(e.root, "stopped")), false);
	// start handed over to the supervisor: no tmux instance
	assert.notEqual(spawnSync("tmux", ["-L", e.env.PI_WEB_TRIAL_TMUX_SOCKET!, "has-session", "-t", "pi-web-trial"]).status, 0);
	s.kill("SIGTERM");
	await exited(s);
});

test("stop while supervised: stops, writes the marker and stays stopped", async () => {
	const e = await setup();
	const s = supervise(e);
	await until(() => health(e.port));
	const r = cli(e, "stop");
	assert.equal(r.status, 0, r.stderr);
	assert.equal(await health(e.port), null);
	assert.equal(existsSync(join(e.root, "stopped")), true);
	await sleep(1500);
	assert.equal(await health(e.port), null);
	assert.match(cli(e, "status").stdout, /stopped: yes/);
	s.kill("SIGTERM");
	await exited(s);
});

test("restart while supervised: the supervisor starts new processes", async () => {
	const e = await setup();
	const s = supervise(e);
	const before = await until(() => health(e.port));
	const r = cli(e, "restart");
	assert.equal(r.status, 0, r.stderr);
	const now = await until(() => health(e.port));
	assert.notEqual(now.pid, before.pid);
	assert.equal(existsSync(join(e.root, "run/restart-request")), false);
	s.kill("SIGTERM");
	await exited(s);
});

test("another instance already answers on the gate port: supervise yields", async () => {
	const e = await setup();
	const other = createServer((_q, s) => s.end('{"ok":true,"pid":1}'));
	await new Promise<void>((r) => other.listen(e.port, "127.0.0.1", r));
	const s = supervise(e);
	await sleep(2000);
	assert.deepEqual(spawned(e), []);
	await new Promise<void>((r) => other.close(() => r()));
	other.closeAllConnections();
	await until(() => health(e.port).then((h) => h && h.pid !== 1));
	s.kill("SIGTERM");
	await exited(s);
});

test("a child exits: both are restarted", async () => {
	const e = await setup();
	const s = supervise(e);
	const first = await until(() => health(e.port));
	process.kill(first.pid, "SIGKILL");
	const again = await until(() => health(e.port).then((h) => h && h.pid !== first.pid && h));
	assert.ok(again);
	assert.equal(spawned(e).filter((l) => l.startsWith("ui")).length, 2);
	s.kill("SIGTERM");
	await exited(s);
});

test("SIGTERM (Pod deletion): children are stopped and supervise exits", async () => {
	const e = await setup();
	const s = supervise(e);
	await until(() => health(e.port));
	s.kill("SIGTERM");
	assert.equal(await exited(s), 0);
	await until(async () => (await health(e.port)) === null, 5000);
});

test("not installed: supervise waits instead of exiting", async () => {
	const e = await setup({ installed: false });
	const s = supervise(e);
	await sleep(1500);
	assert.equal(s.exitCode, null);
	assert.equal(await health(e.port), null);
	s.kill("SIGTERM");
	await exited(s);
});

test("without a supervisor, start / stop use the tmux instance and stop writes the marker", async () => {
	const e = await setup();
	const r = cli(e, "start");
	assert.equal(r.status, 0, r.stderr);
	assert.ok(await health(e.port));
	assert.match(cli(e, "status").stdout, /manager: tmux/);
	assert.equal(cli(e, "stop").status, 0);
	await until(async () => (await health(e.port)) === null, 5000);
	assert.equal(existsSync(join(e.root, "stopped")), true);
});
