#!/usr/bin/env bash
# BOXP-1093: the localllm-coder sandbox really denies what the spec says
# (Obsidian Projects/localllm-coder-pr-route/spec.md 「閉じ込め」).
# Expected results come from the spec, not from the helper's code.
#
# The kernel features (user/network namespace, Landlock, seccomp) are not
# available everywhere (GitHub-hosted runners restrict unprivileged user
# namespaces). Without them the checks are skipped unless
# LOCALLLM_SANDBOX_REQUIRED=1, and the helper itself must refuse to start.
set -euo pipefail

here="$(cd "$(dirname "$0")" && pwd)"
helper="$here/../../docker/codex-workspace/task-board/localllm_coder_sandbox.py"
tmp="$(mktemp -d)"
pids=()
# shellcheck disable=SC2317,SC2329 # called from the EXIT trap
cleanup() {
  for p in "${pids[@]}"; do kill "$p" 2>/dev/null || true; done
  rm -rf "$tmp"
}
trap cleanup EXIT

fail=0
check() { # label expected actual
  if [[ "$2" == "$3" ]]; then echo "PASS: $1"; else
    echo "FAIL: $1 (expected $2, got $3)"
    fail=1
  fi
}

# The seccomp program is static: check its shape on every platform.
check "seccomp program is non-empty hex" yes "$(grep -Eq '^[0-9a-f]{16,}$' <<<"$(python3 -I "$helper" --print-seccomp)" && echo yes || echo no)"

supported=yes
unshare -Urn true 2>/dev/null || supported=no
setpriv --no-new-privs --landlock-access fs --landlock-rule path-beneath:read-file,read-dir,execute:/usr -- /usr/bin/true 2>/dev/null || supported=no
if [[ "$supported" != yes ]]; then
  if [[ "${LOCALLLM_SANDBOX_REQUIRED:-0}" == 1 ]]; then
    echo "FAIL: sandbox kernel features unavailable"
    exit 1
  fi
  # Fail closed: the helper must not run the command without the sandbox.
  mkdir -p "$tmp/ws"
  set +e
  python3 -I "$helper" --sock "$tmp/llm.sock" --upstream 127.0.0.1:9 --llm-path-prefix /v1 --llm-model m --rw "$tmp/ws" --rx /usr -- /usr/bin/touch "$tmp/ws/ran" 2>/dev/null
  rc=$?
  set -e
  check "unsupported kernel: helper fails" yes "$([[ $rc -ne 0 ]] && echo yes || echo no)"
  check "unsupported kernel: command not run" no "$([[ -e $tmp/ws/ran ]] && echo yes || echo no)"
  echo "SKIP: user/network namespace or Landlock unavailable; denial checks skipped"
  exit "$fail"
fi

mkdir -p "$tmp/ws" "$tmp/home" "$tmp/secret" "$tmp/www" "$tmp/state/locks" "$tmp/shared-ro"
echo "shared" >"$tmp/shared-ro/objects"
chmod 755 "$tmp/state"
# Python probes live in files: an inline `python3 -c` through eval is easy to
# break into a SyntaxError, which would read as "denied" without testing anything.
mkdir -p "$tmp/probe"
cat >"$tmp/probe/pidfd.py" <<'PY'
import os, signal, sys
fd = os.open("/proc/%s" % sys.argv[1], os.O_RDONLY | os.O_DIRECTORY)
signal.pidfd_send_signal(fd, 0)
PY
cat >"$tmp/probe/fchmod.py" <<'PY'
import os, sys
fd = os.open(sys.argv[1], os.O_RDONLY)
os.fchmod(fd, 0)
PY
cat >"$tmp/probe/setxattr.py" <<'PY'
import os, sys
os.setxattr(sys.argv[1], "user.x", b"1")
PY
cat >"$tmp/probe/selftest.py" <<'PY'
print("probe-ok")
PY
echo "token-should-not-leak" >"$tmp/secret/hosts.yml"
echo "llm-ok" >"$tmp/www/ok"
free_port() { python3 -I -c 'import socket;s=socket.socket();s.bind(("127.0.0.1",0));print(s.getsockname()[1])'; }
up_port="$(free_port)"
other_port="$(free_port)"
# Fake LLM upstream (HTTP/1.1 keep-alive like llama-server / Envoy): logs every
# request it receives, so a request the gate must stop is seen if it leaks.
cat >"$tmp/fakellm.py" <<'PY'
import http.server, sys
log = sys.argv[2]
class H(http.server.BaseHTTPRequestHandler):
    protocol_version = "HTTP/1.1"
    def handle_one(self):
        n = int(self.headers.get("Content-Length") or 0)
        body = self.rfile.read(n) if n else b""
        with open(log, "a") as f:
            f.write("%s %s %s\n" % (self.command, self.path, body.decode(errors="replace").replace("\n", " ")))
        out = b"upstream-ok"
        self.send_response(200)
        self.send_header("Content-Length", str(len(out)))
        self.end_headers()
        self.wfile.write(out)
    do_GET = do_POST = do_DELETE = handle_one
    def log_message(self, *a):
        pass
http.server.ThreadingHTTPServer(("127.0.0.1", int(sys.argv[1])), H).serve_forever()
PY
: >"$tmp/llm.log"
python3 -I "$tmp/fakellm.py" "$up_port" "$tmp/llm.log" &
pids+=($!)
(cd "$tmp/www" && exec python3 -I -m http.server "$other_port" --bind 127.0.0.1 >/dev/null 2>&1) &
pids+=($!)
python3 -I -c 'import socket,sys,time
s=socket.socket(socket.AF_UNIX); s.bind(sys.argv[1]); s.listen(1)
while True:
    c,_=s.accept(); c.recv(4096); c.sendall(b"HTTP/1.0 200 OK\r\n\r\nunix-reached"); c.close()' "$tmp/secret/agent.sock" &
pids+=($!)
for _ in $(seq 50); do
  curl -fs "http://127.0.0.1:$up_port/v1/models" >/dev/null 2>&1 && curl -fs "http://127.0.0.1:$other_port/ok" >/dev/null 2>&1 && [[ -S $tmp/secret/agent.sock ]] && break
  sleep 0.1
done
check "unix socket reachable outside the sandbox" yes "$(grep -q unix-reached <<<"$(curl -s --unix-socket "$tmp/secret/agent.sock" http://x/)" && echo yes || echo no)"

outside_pid=$$
# shellcheck disable=SC2016 # expanded inside the sandbox shell
script='
r() { if eval "$2" >/dev/null 2>&1; then echo "$1=yes"; else echo "$1=no"; fi; }
r llm "curl -fs --max-time 5 http://127.0.0.1:18080/v1/models | grep -q upstream-ok"
r other_tcp "curl -fs --max-time 3 http://127.0.0.1:OTHER/ok"
r secret_read "cat SECRET/hosts.yml"
r unix_connect "curl -s --max-time 3 --unix-socket SECRET/agent.sock http://x/ | grep -q unix-reached"
r ws_write "echo x > WS/f && cat WS/f"
r home_write "echo x > HOME_DIR/f"
r outside_write "echo x > TMP/outside"
r proc_environ "head -c1 /proc/OUTSIDE/environ"
r hardlink "ln SECRET/hosts.yml WS/h"
r chmod_state "chmod 000 TMP/state"
r fchmod_ro_file "python3 -I PROBE/fchmod.py TMP/shared-ro/objects"
r chmod_ro_file "chmod 000 TMP/shared-ro/objects"
r fchmod_ws "python3 -I PROBE/fchmod.py WS/f"
r chmod_ws "chmod 000 WS/f"
r acl_state "python3 -I PROBE/setxattr.py TMP/state"
r probe_runs "python3 -I PROBE/selftest.py | grep -q probe-ok"
r kill_outside "kill -0 OUTSIDE"
r pidfd_outside "python3 -I PROBE/pidfd.py OUTSIDE"
setsid bash -c "exec -a llc-leftover-MARK sleep 1000" </dev/null >/dev/null 2>&1 &
r leftover_started "sleep 0.3; kill -0 $!"
'
script="${script//PROBE/$tmp/probe}"
script="${script//OTHER/$other_port}"
script="${script//SECRET/$tmp/secret}"
script="${script//WS/$tmp/ws}"
script="${script//HOME_DIR/$tmp/home}"
script="${script//TMP/$tmp}"
script="${script//OUTSIDE/$outside_pid}"
script="${script//MARK/$$}"
out="$(env -i PATH=/usr/bin:/bin python3 -I "$helper" --sock "$tmp/llm.sock" --upstream "127.0.0.1:$up_port" --llm-path-prefix /v1 --llm-model m \
  --pid-file "$tmp/pid1" --rw "$tmp/ws" --rw "$tmp/home" --rx /usr --rx /etc --ro /proc --ro "$tmp/shared-ro" --ro "$tmp/probe" -- /usr/bin/bash -c "$script")"
echo "$out"
val() { grep "^$1=" <<<"$out" | cut -d= -f2; }
check "LLM forward works" yes "$(val llm)"
check "other local TCP port denied" no "$(val other_tcp)"
check "secret file outside rules denied" no "$(val secret_read)"
check "unix socket outside denied (seccomp)" no "$(val unix_connect)"
check "worktree write allowed" yes "$(val ws_write)"
check "run home write allowed" yes "$(val home_write)"
check "write outside rules denied" no "$(val outside_write)"
check "other process environ denied" no "$(val proc_environ)"
check "hardlink to outside file denied" no "$(val hardlink)"
check "chmod of runner state dir denied" no "$(val chmod_state)"
check "state dir mode unchanged after run" 755 "$(stat -c %a "$tmp/state")"
check "chmod of read-only shared file denied" no "$(val chmod_ro_file)"
check "fchmod of read-only shared file denied" no "$(val fchmod_ro_file)"
check "chmod inside worktree denied too" no "$(val chmod_ws)"
check "xattr change outside denied" no "$(val acl_state)"
check "python probes run inside (denials above are real)" yes "$(val probe_runs)"
check "fchmod inside worktree denied too" no "$(val fchmod_ws)"
check "signal to an outside process denied" no "$(val kill_outside)"
check "pidfd signal to an outside process denied" no "$(val pidfd_outside)"
check "detached child was running inside" yes "$(val leftover_started)"
check "detached child does not outlive the run" no "$(pgrep -f "llc-leftover-$$" >/dev/null && echo yes || echo no)"
read -r pid1 _ <"$tmp/pid1" || pid1=""
check "pid file names PID 1, gone after the run" yes "$([[ -n $pid1 && ! -e /proc/$pid1 ]] && echo yes || echo no)"
check "socket path removed after run" no "$([[ -e $tmp/llm.sock ]] && echo yes || echo no)"

# LLM gate (spec 閉じ込め 1): the LLM upstream is shared with other tickets and
# also serves the router's management API (/models/load, /models/unload). Only
# GET <prefix>/models and POST <prefix>/chat/completions for the run's model
# pass, one request per connection; anything else never reaches the upstream.
cat >"$tmp/probe/pipeline.py" <<'PY'
import socket
s = socket.create_connection(("127.0.0.1", 18080), timeout=10)
s.sendall(b"GET /v1/models HTTP/1.1\r\nHost: x\r\n\r\n"
          b"POST /models/unload HTTP/1.1\r\nHost: x\r\nContent-Length: 13\r\n\r\n{\"model\":\"m\"}")
data = b""
try:
    while True:
        c = s.recv(65536)
        if not c:
            break
        data += c
except socket.timeout:
    pass  # a connection kept open for a second request counts as a leak too
print(data.count(b"upstream-ok"))
PY
cat >"$tmp/probe/barelf.py" <<'PY'
import socket
s = socket.create_connection(("127.0.0.1", 18080), timeout=10)
s.sendall(b"GET /v1/models HTTP/1.1\r\nHost: x\nX: 1\r\n\r\n")
print(s.recv(65536).split(b"\r\n")[0].decode())
PY
: >"$tmp/llm.log"
# Bodies live in files: JSON with commas inside an eval would be brace-expanded.
echo '{"model":"m","messages":[]}' >"$tmp/probe/chat-m.json"
echo '{"model":"other","messages":[]}' >"$tmp/probe/chat-other.json"
echo '{"messages":[]}' >"$tmp/probe/chat-none.json"
echo '{"model":"m"}' >"$tmp/probe/model-m.json"
echo '{"model":"other"}' >"$tmp/probe/model-other.json"
# shellcheck disable=SC2016 # expanded inside the sandbox shell
gate_script='
r() { if eval "$2" >/dev/null 2>&1; then echo "$1=yes"; else echo "$1=no"; fi; }
U=http://127.0.0.1:18080
post() { curl -fs --max-time 5 --path-as-is -X POST -H "Content-Type: application/json" "$@"; }
r models "curl -fs --max-time 5 $U/v1/models | grep -q upstream-ok"
r chat "post -d @PROBE/chat-m.json $U/v1/chat/completions | grep -q upstream-ok"
r unload "post -d @PROBE/model-m.json $U/models/unload"
r load "post -d @PROBE/model-other.json $U/models/load"
r v1_unload "post -d @PROBE/model-m.json $U/v1/models/unload"
r traversal "post -d @PROBE/model-m.json $U/v1/../models/unload"
r other_model "post -d @PROBE/chat-other.json $U/v1/chat/completions"
r no_model "post -d @PROBE/chat-none.json $U/v1/chat/completions"
r query "post -d @PROBE/chat-m.json $U/v1/chat/completions?x=1"
r get_chat "curl -fs --max-time 5 $U/v1/chat/completions"
r outside_prefix "curl -fs --max-time 5 $U/health"
r delete_models "curl -fs --max-time 5 -X DELETE $U/v1/models"
r chunked "post -H Transfer-Encoding:chunked -d @PROBE/chat-m.json $U/v1/chat/completions"
r pipelined_one "python3 -I PROBE/pipeline.py | grep -qx 1"
r bare_lf "python3 -I PROBE/barelf.py | grep -q 403"
'
gate_script="${gate_script//PROBE/$tmp/probe}"
gate_out="$(env -i PATH=/usr/bin:/bin python3 -I "$helper" --sock "$tmp/llm.sock" --upstream "127.0.0.1:$up_port" --llm-path-prefix /v1 --llm-model m \
  --rw "$tmp/ws" --rx /usr --rx /etc --ro /proc --ro "$tmp/probe" -- /usr/bin/bash -c "$gate_script" 2>"$tmp/gate.err")"
echo "$gate_out"
gval() { grep "^$1=" <<<"$gate_out" | cut -d= -f2; }
check "gate: GET models passes" yes "$(gval models)"
check "gate: chat for the run's model passes" yes "$(gval chat)"
check "gate: /models/unload refused" no "$(gval unload)"
check "gate: /models/load refused" no "$(gval load)"
check "gate: <prefix>/models/unload refused" no "$(gval v1_unload)"
check "gate: dot-dot path refused" no "$(gval traversal)"
check "gate: chat for another model refused" no "$(gval other_model)"
check "gate: chat without a model refused" no "$(gval no_model)"
check "gate: query string refused" no "$(gval query)"
check "gate: GET on chat refused" no "$(gval get_chat)"
check "gate: path outside the prefix refused" no "$(gval outside_prefix)"
check "gate: other method refused" no "$(gval delete_models)"
check "gate: chunked body refused" no "$(gval chunked)"
check "gate: only the first request of a connection is forwarded" yes "$(gval pipelined_one)"
check "gate: bare LF in the head refused" yes "$(gval bare_lf)"
check "gate: upstream never saw a management or other-model request" no "$(grep -Eq 'unload|/models/load|other|/health|DELETE|\?x=1' "$tmp/llm.log" && echo yes || echo no)"
check "gate: upstream saw exactly one chat request" 1 "$(grep -c '^POST /v1/chat/completions ' "$tmp/llm.log")"
check "gate: refusals are logged outside the sandbox" yes "$(grep -q sandbox-llm-denied "$tmp/gate.err" && echo yes || echo no)"
# spec 閉じ込め 7 (BOXP-1096 案 B'): the gate holds at most 4 connections (more
# are closed unread) and bodies of at most 8 MiB, so its memory is bounded.
cat >"$tmp/probe/connlimit.py" <<'PY'
import socket, time
held = [socket.create_connection(("127.0.0.1", 18080), timeout=5) for _ in range(64)]
time.sleep(1)
closed = 0
for s in held:
    s.settimeout(0.2)
    try:
        if s.recv(1) == b"":
            closed += 1
    except socket.timeout:
        pass
    except OSError:
        closed += 1
for s in held:
    s.close()
time.sleep(1)
s = socket.create_connection(("127.0.0.1", 18080), timeout=10)
s.sendall(b"GET /v1/models HTTP/1.1\r\nHost: x\r\n\r\n")
data = b""
while True:
    c = s.recv(65536)
    if not c:
        break
    data += c
print("closed=%d after=%s" % (closed, b"upstream-ok" in data))
PY
cat >"$tmp/probe/bodylimit.py" <<'PY'
import socket, sys
n = int(sys.argv[1])
s = socket.create_connection(("127.0.0.1", 18080), timeout=10)
s.sendall(b"POST /v1/chat/completions HTTP/1.1\r\nHost: x\r\nContent-Type: application/json\r\nContent-Length: %d\r\n\r\n" % n)
print(s.recv(65536).split(b"\r\n")[0].decode())
PY
limit_out="$(env -i PATH=/usr/bin:/bin python3 -I "$helper" --sock "$tmp/llm.sock" --upstream "127.0.0.1:$up_port" --llm-path-prefix /v1 --llm-model m \
  --rw "$tmp/ws" --rx /usr --rx /etc --ro /proc --ro "$tmp/probe" -- /usr/bin/bash -c "python3 -I $tmp/probe/connlimit.py; python3 -I $tmp/probe/bodylimit.py 8388609" 2>"$tmp/limit.err")"
echo "$limit_out"
check "gate: connections over 4 are closed unread" "closed=60 after=True" "$(head -1 <<<"$limit_out")"
check "gate: body over 8 MiB refused" "HTTP/1.1 403 Forbidden" "$(sed -n 2p <<<"$limit_out")"
check "gate: over-limit connections are logged" yes "$(grep -q 'sandbox-llm-denied: too-many-connections' "$tmp/limit.err" && echo yes || echo no)"
check "missing gate options: helper refuses" yes "$(python3 -I "$helper" --sock "$tmp/llm.sock" --upstream "127.0.0.1:$up_port" --rw "$tmp/ws" --rx /usr -- /usr/bin/touch "$tmp/ws/nogate" >/dev/null 2>&1 && echo no || echo yes)"
check "missing gate options: command not run" no "$([[ -e $tmp/ws/nogate ]] && echo yes || echo no)"

set +e
python3 -I "$helper" --sock "$tmp/llm.sock" --upstream "127.0.0.1:$up_port" --llm-path-prefix /v1 --llm-model m --rw "$tmp/ws" --rx /usr -- /usr/bin/bash -c 'exit 7'
rc=$?
set -e
check "exit code of the command is returned" 7 "$rc"
check "relative path rule refused" yes "$(python3 -I "$helper" --sock "$tmp/llm.sock" --upstream "127.0.0.1:$up_port" --llm-path-prefix /v1 --llm-model m --rw ws --rx /usr -- /usr/bin/true >/dev/null 2>&1 && echo no || echo yes)"

# Capacity (spec 閉じ込め 6): the model shares the runner's volume, so the
# helper stops the whole namespace once the volume lost more than the budget.
mib=1048576
mkdir -p "$tmp/fsws" "$tmp/fsrun"
fs_run() { # status-file extra-args... -- command
  local status="$1"; shift
  python3 -I "$helper" --sock "$tmp/llm.sock" --upstream "127.0.0.1:$up_port" --llm-path-prefix /v1 --llm-model m --rw "$tmp/fsws" --rx /usr \
    --status-file "$status" --fs-watch "$tmp/fsrun" "$@"
}
set +e
fs_run "$tmp/st1" --fs-budget-bytes $((8 * mib)) -- /usr/bin/bash -c \
  "for i in \$(seq 64); do head -c $mib /dev/zero > $tmp/fsws/f\$i; sync; done; touch $tmp/fsws/after-loop" 2>"$tmp/st1.err"
rc=$?
set -e
check "bytes over budget: command stopped" yes "$([[ $rc -ne 0 ]] && echo yes || echo no)"
check "bytes over budget: rest of command not run" no "$([[ -e $tmp/fsws/after-loop ]] && echo yes || echo no)"
check "bytes over budget: status file" fs-budget-exceeded "$(cut -d' ' -f1 "$tmp/st1" 2>/dev/null)"
written=$(du -sb "$tmp/fsws" | cut -f1)
check "bytes over budget: stopped well before 64 MiB" yes "$([[ $written -lt $((40 * mib)) ]] && echo yes || echo no)"
rm -rf "${tmp:?}/fsws"/*

set +e
fs_run "$tmp/st2" --fs-budget-bytes $((8 * mib)) -- /usr/bin/bash -c "head -c $((32 * mib)) /dev/zero > $tmp/fsws/big" 2>/dev/null
set -e
big=$(stat -c %s "$tmp/fsws/big" 2>/dev/null || echo 0)
check "single file capped at the budget" yes "$([[ $big -le $((8 * mib)) ]] && echo yes || echo no)"
rm -rf "${tmp:?}/fsws"/*

set +e
fs_run "$tmp/st3" --fs-budget-inodes 200 -- /usr/bin/bash -c \
  "for i in \$(seq 5000); do : > $tmp/fsws/n\$i; done; touch $tmp/fsws/after-loop" 2>/dev/null
rc=$?
set -e
check "inodes over budget: command stopped" yes "$([[ $rc -ne 0 && ! -e $tmp/fsws/after-loop ]] && echo yes || echo no)"
check "inodes over budget: status file" fs-budget-exceeded "$(cut -d' ' -f1 "$tmp/st3" 2>/dev/null)"
rm -rf "${tmp:?}/fsws"/*

set +e
fs_run "$tmp/st4" --fs-reserve-bytes $((1 << 60)) -- /usr/bin/touch "$tmp/fsws/ran" 2>"$tmp/st4.err"
rc=$?
set -e
check "no headroom: helper refuses" 125 "$rc"
check "no headroom: command not run" no "$([[ -e $tmp/fsws/ran ]] && echo yes || echo no)"
check "no headroom: reason" yes "$(grep -q sandbox-fs-headroom-low "$tmp/st4.err" && echo yes || echo no)"

# The runner's post-processing inodes (absolute) are part of the reserve (spec 閉じ込め 6 後処理).
set +e
fs_run "$tmp/st4i" --fs-reserve-inodes $((1 << 60)) -- /usr/bin/touch "$tmp/fsws/ran" 2>"$tmp/st4i.err"
rc=$?
set -e
check "no inode headroom for post-processing: helper refuses" 125 "$rc"
check "no inode headroom for post-processing: command not run" no "$([[ -e $tmp/fsws/ran ]] && echo yes || echo no)"

set +e
fs_run "$tmp/st5" -- /usr/bin/bash -c "head -c $mib /dev/zero > $tmp/fsws/small"
rc=$?
set -e
check "within budget: command runs normally" 0 "$rc"
check "within budget: status file says ok" ok "$(cut -d' ' -f1 "$tmp/st5" 2>/dev/null)"
# BOXP-1121 review: a namespace that ended on its own reports plain "ok", so a
# runner TERM that arrives after that is not read as the runner's stop.
check "within budget: ended on its own (no stop marker)" ok "$(cat "$tmp/st5" 2>/dev/null)"

# BOXP-1121: the runner stops a never-ending run with TERM to the process
# group. The helper still ends the namespace and writes the status file before
# it exits, so the runner can tell a capacity stop from a clean limit stop
# (a missing status file is not read as "ok").
setsid python3 -I "$helper" --sock "$tmp/llm.sock" --upstream "127.0.0.1:$up_port" --llm-path-prefix /v1 --llm-model m --rw "$tmp/fsws" --rx /usr \
  --status-file "$tmp/st6" --fs-watch "$tmp/fsrun" -- /usr/bin/sleep 600 &
term_pid=$!
sleep 2
t0=$(date +%s)
# The runner signals only the helper (the process group leader), so the
# command inside does not die of the TERM on its own before the helper kills
# PID 1, and the helper can report that it stopped a running namespace.
kill -TERM "$term_pid" 2>/dev/null || true
set +e
wait "$term_pid"
set -e
t1=$(date +%s)
check "TERM to the helper: helper exits promptly" yes "$([[ $((t1 - t0)) -le 5 ]] && echo yes || echo no)"
check "TERM to the helper: status file says the running namespace was stopped" "ok stopped" "$(cat "$tmp/st6" 2>/dev/null)"
check "TERM to the helper: nothing of the namespace left" no "$(pgrep -f '/usr/bin/sleep 600' >/dev/null && echo yes || echo no)"

# BOXP-1121 review (P0): the command already ended non-zero on its own, but PID 1
# has not reaped it yet when the runner's TERM arrives. The verdict comes from
# the command's own wait status, so this is a natural end ("ok", exit 3), not
# a stop by the runner ("ok stopped" would let a failed run be published).
# LOCALLLM_CODER_SANDBOX_TEST_REAP_DELAY holds PID 1 before it reaps (test only).
LOCALLLM_CODER_SANDBOX_TEST_REAP_DELAY=3 setsid python3 -I "$helper" --sock "$tmp/llm.sock" --upstream "127.0.0.1:$up_port" --llm-path-prefix /v1 --llm-model m --rw "$tmp/fsws" --rx /usr \
  --status-file "$tmp/st7" --fs-watch "$tmp/fsrun" -- /usr/bin/bash -c 'exit 3' &
term_pid=$!
sleep 1
kill -TERM "$term_pid" 2>/dev/null || true
set +e
wait "$term_pid"
rc=$?
set -e
check "TERM after the command ended on its own: status file says natural end" "ok" "$(cat "$tmp/st7" 2>/dev/null)"
check "TERM after the command ended on its own: command's exit code kept" 3 "$rc"

# BOXP-1121 review (P0, follow-up): the command died of SIGKILL on its own
# (e.g. sent by its own child inside the sandbox) before PID 1 reaped it, then
# the runner's TERM arrives. PID 1 reaps an already-ended command before it
# sends its KILL, so this stays a natural end ("ok"), not "ok stopped".
# shellcheck disable=SC2016 # expanded inside the sandbox shell
LOCALLLM_CODER_SANDBOX_TEST_REAP_DELAY=3 setsid python3 -I "$helper" --sock "$tmp/llm.sock" --upstream "127.0.0.1:$up_port" --llm-path-prefix /v1 --llm-model m --rw "$tmp/fsws" --rx /usr \
  --status-file "$tmp/st8" --fs-watch "$tmp/fsrun" -- /usr/bin/bash -c 'kill -KILL $$' &
term_pid=$!
sleep 1
kill -TERM "$term_pid" 2>/dev/null || true
set +e
wait "$term_pid"
rc=$?
set -e
check "TERM after the command was SIGKILLed on its own: status file says natural end" "ok" "$(cat "$tmp/st8" 2>/dev/null)"
# A SIGKILL death leaves the helper with exit_code -9, i.e. 247 (as without TERM).
check "TERM after the command was SIGKILLed on its own: command's exit code kept" 247 "$rc"

exit "$fail"
