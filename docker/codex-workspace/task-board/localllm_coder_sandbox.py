#!/usr/bin/env python3
"""Run the localllm-coder model (pi) inside an effective-permission sandbox (BOXP-1093).

Spec: Obsidian Projects/localllm-coder-pr-route/spec.md (「閉じ込め」).

Python is used because the sandbox needs unshare(2), an ioctl to bring the
loopback interface up and a raw seccomp program; neither Babashka nor a shell
script can do these without extra tools.

Layers (all must hold or the command is not started, fail closed):
1. Network: a new user + network namespace. Inside, 127.0.0.1:<listen-port>
   is forwarded through a Unix socket (created before the sandbox) to the
   LLM upstream host:port. Nothing else is reachable (local Docker, Task Board
   Watch, Kubernetes API, Internet). The upstream is shared and its router
   also serves a management API, so the outer side forwards only
   GET <prefix>/models and POST <prefix>/chat/completions whose JSON body
   names --llm-model, one request per connection (LLM gate, fail closed:
   both --llm-path-prefix and --llm-model are required).
2. Files: Landlock via setpriv. Read-write only below --rw, read-only below
   --ro, read+execute below --rx. Everything else (gh/ssh config, /run/secrets,
   other processes' /proc/<pid>/environ) is denied.
3. Unix sockets: seccomp denies socket(AF_UNIX) and io_uring_setup, because
   Landlock (ABI <= 5) does not stop connect() to a socket path. seccomp also
   denies chmod / chown / xattr changes (METADATA_SYSCALLS): Landlock does not
   cover them and the model has the runner's uid, so it could otherwise make
   the runner's shared state directory unreadable.
4. Processes: a new PID namespace whose PID 1 is this helper (not the model).
   Processes outside are not addressable by kill(2) / pidfd from inside, so the
   model cannot stop the runner. When the command ends, PID 1 exits and the
   kernel kills every process left in the namespace before PID 1 becomes a
   zombie, so nothing of the model outlives the run. --pid-file receives the
   outer "pid starttime" of PID 1 so the runner can wait for that.
5. Capacity: the writable directories share a volume with the runner's state,
   so a per-path limit is not enough. Before the start every watched file
   system must keep the reserve after spending the whole budget (bytes and
   inodes), else the command is not started (sandbox-fs-headroom-low). While
   it runs, this outer process (outside the namespaces, not signalable from
   inside) polls statvfs and kills PID 1 when the volume lost more than the
   budget since the start or fell below the reserve, whoever wrote it (fail
   closed). RLIMIT_FSIZE caps a single file at the budget. --status-file gets
   "ok" or "fs-budget-exceeded <detail>".

Usage:
  python3 -I localllm_coder_sandbox.py --sock PATH --upstream HOST:PORT \
     --listen-port N --llm-path-prefix /v1 --llm-model ID [--rw DIR]... [--ro DIR]... [--rx DIR]... -- CMD ARGS...
  python3 -I localllm_coder_sandbox.py --print-seccomp   (self-check helper)
"""

import argparse
import errno
import fcntl
import json
import os
import platform
import resource
import select
import signal
import socket
import struct
import sys
import tempfile
import threading
import time

FS_POLL_SECONDS = 0.1
# BOXP-1121: PID 1 checks the stop pipe and reaps at this interval, and the
# helper KILLs PID 1 if it has not ended this long after the runner's TERM
# (the runner KILLs the group 5 s after its TERM).
PID1_POLL_SECONDS = 0.1
STOP_GRACE_SECONDS = 3

RW_ACCESS = ("execute,write-file,read-file,read-dir,remove-dir,remove-file,make-char,"
             "make-dir,make-reg,make-sock,make-fifo,make-block,make-sym,refer,truncate")
RO_ACCESS = "read-file,read-dir"
RX_ACCESS = "read-file,read-dir,execute"
DEV_ACCESS = "read-file,write-file,read-dir"

# seccomp_data layout: nr (u32) at 0, arch (u32) at 4, args[0] low word at 16 (little endian).
SECCOMP_RET_ALLOW = 0x7FFF0000
SECCOMP_RET_KILL_PROCESS = 0x80000000
SECCOMP_RET_ERRNO = 0x00050000
BPF_LD_W_ABS = 0x20
BPF_JEQ_K = 0x15
BPF_JGE_K = 0x35
BPF_RET_K = 0x06
AF_UNIX = 1
ARCHES = {
    # machine: (AUDIT_ARCH, __NR_socket, __NR_io_uring_setup, x32 bit or None)
    "x86_64": (0xC000003E, 41, 425, 0x40000000),
    "aarch64": (0xC00000B7, 198, 425, None),
}

# Syscalls that change a file's mode, owner or ACL / xattrs. Landlock does not
# cover them, and the model runs with the runner's uid, so without this it could
# chmod the runner's shared state directory (or a shared .git it may only read)
# to 000 and stop the queue for every ticket. Denied with EPERM.
METADATA_SYSCALLS = {
    # chmod fchmod chown fchown lchown fchownat fchmodat fchmodat2
    # setxattr lsetxattr fsetxattr removexattr lremovexattr fremovexattr
    # setxattrat removexattrat
    "x86_64": (90, 91, 92, 93, 94, 260, 268, 452,
               188, 189, 190, 197, 198, 199, 463, 466),
    # (asm-generic: no chmod/chown/lchown) fchmod fchmodat fchownat fchown fchmodat2
    # setxattr lsetxattr fsetxattr removexattr lremovexattr fremovexattr
    # setxattrat removexattrat
    "aarch64": (52, 53, 54, 55, 452,
                5, 6, 7, 14, 15, 16, 463, 466),
}


def seccomp_program(machine):
    """Raw struct sock_filter[] (8 bytes each) as setpriv --seccomp-filter expects."""
    if machine not in ARCHES:
        raise SystemExit("sandbox-unsupported-arch: " + machine)
    arch, nr_socket, nr_uring, x32 = ARCHES[machine]
    deny = SECCOMP_RET_ERRNO | errno.EPERM
    ins = []

    def op(code, jt, jf, k):
        ins.append(struct.pack("<HBBI", code, jt, jf, k))

    # 0: load arch; 1: wrong arch -> kill (index of kill computed below)
    op(BPF_LD_W_ABS, 0, 0, 4)
    op(BPF_JEQ_K, 1, 0, arch)
    op(BPF_RET_K, 0, 0, SECCOMP_RET_KILL_PROCESS)
    op(BPF_LD_W_ABS, 0, 0, 0)
    if x32 is not None:
        # x32 syscalls (nr >= 0x40000000) would bypass the numbers below.
        op(BPF_JGE_K, 0, 1, x32)
        op(BPF_RET_K, 0, 0, deny)
    for nr in (nr_uring,) + METADATA_SYSCALLS[machine]:
        op(BPF_JEQ_K, 0, 1, nr)
        op(BPF_RET_K, 0, 0, deny)
    op(BPF_JEQ_K, 0, 3, nr_socket)
    op(BPF_LD_W_ABS, 0, 0, 16)
    op(BPF_JEQ_K, 0, 1, AF_UNIX)
    op(BPF_RET_K, 0, 0, deny)
    op(BPF_RET_K, 0, 0, SECCOMP_RET_ALLOW)
    return b"".join(ins)


def setpriv_argv(rw, ro, rx, seccomp_path, cmd):
    argv = ["setpriv", "--no-new-privs", "--seccomp-filter", seccomp_path,
            "--landlock-access", "fs"]
    for d in rx:
        argv += ["--landlock-rule", "path-beneath:%s:%s" % (RX_ACCESS, d)]
    for d in ro:
        argv += ["--landlock-rule", "path-beneath:%s:%s" % (RO_ACCESS, d)]
    argv += ["--landlock-rule", "path-beneath:%s:/dev" % DEV_ACCESS]
    for d in rw:
        argv += ["--landlock-rule", "path-beneath:%s:%s" % (RW_ACCESS, d)]
    return argv + ["--"] + list(cmd)


def pipe_pair(a, b):
    def pump(src, dst):
        try:
            while True:
                data = src.recv(65536)
                if not data:
                    break
                dst.sendall(data)
        except OSError:
            pass
        finally:
            for s in (src, dst):
                try:
                    s.shutdown(socket.SHUT_RDWR)
                except OSError:
                    pass
    threading.Thread(target=pump, args=(a, b), daemon=True).start()
    threading.Thread(target=pump, args=(b, a), daemon=True).start()


def serve(listener, connect):
    while True:
        try:
            conn, _ = listener.accept()
        except OSError:
            return
        try:
            upstream = connect()
        except OSError:
            conn.close()
            continue
        pipe_pair(conn, upstream)


# LLM gate (spec 閉じ込め 1). The upstream is shared with other tickets and the
# same router also serves its management API (/models/load, /models/unload), so
# forwarding raw bytes would let the model change what every other user gets.
# The outer side (outside the namespaces) parses each request and forwards only
# GET <prefix>/models and POST <prefix>/chat/completions whose JSON body names
# the run's model; anything else is answered 403 here. One request per
# connection: the request is rewritten with "Connection: close" and nothing the
# client sends after it is forwarded (no pipelining / keep-alive smuggling).
LLM_HEAD_MAX = 64 * 1024
# BOXP-1096 案 B': the helper runs in the runner's memory limit, so it holds at
# most LLM_CONN_MAX connections (more are closed unread) with bodies of at most
# LLM_BODY_MAX each: its peak memory is a constant times their product.
LLM_BODY_MAX = 8 * 1024 * 1024
LLM_CONN_MAX = 4
LLM_READ_TIMEOUT = 120
HOP_HEADERS = {"connection", "keep-alive", "proxy-connection", "upgrade", "te", "trailer",
               "transfer-encoding", "expect", "proxy-authorization", "content-length"}
TOKEN_CHARS = set("!#$%&'*+-.^_`|~0123456789abcdefghijklmnopqrstuvwxyzABCDEFGHIJKLMNOPQRSTUVWXYZ")


class LlmDenied(Exception):
    pass


def llm_allowed(prefix):
    return {("GET", prefix + "/models"): False, ("POST", prefix + "/chat/completions"): True}


def llm_read_request(conn):
    buf = b""
    while b"\r\n\r\n" not in buf:
        if len(buf) > LLM_HEAD_MAX:
            raise LlmDenied("head-too-large")
        chunk = conn.recv(65536)
        if not chunk:
            raise LlmDenied("incomplete-head")
        buf += chunk
    head, rest = buf.split(b"\r\n\r\n", 1)
    if len(head) > LLM_HEAD_MAX:
        raise LlmDenied("head-too-large")
    return head, rest


def llm_gate_request(head, rest, recv, prefix, model):
    """The bytes to send upstream for one client request, or LlmDenied."""
    if b"\n" in head.replace(b"\r\n", b"") or b"\r" in head.replace(b"\r\n", b"") or b"\0" in head:
        raise LlmDenied("bad-line-ending")
    lines = head.decode("latin-1").split("\r\n")
    parts = lines[0].split(" ")
    if len(parts) != 3 or parts[2] not in ("HTTP/1.1", "HTTP/1.0"):
        raise LlmDenied("bad-request-line")
    method, target, _ = parts
    needs_body = llm_allowed(prefix).get((method, target))
    if needs_body is None:
        raise LlmDenied("not-allowed %s %s" % (method, target[:200]))
    headers = []
    lengths = []
    for line in lines[1:]:
        name, sep, value = line.partition(":")
        if not sep or not name or not set(name) <= TOKEN_CHARS:
            raise LlmDenied("bad-header")
        lname = name.lower()
        if lname == "transfer-encoding":
            raise LlmDenied("transfer-encoding")
        if lname == "expect":
            raise LlmDenied("expect")
        if lname == "content-length":
            lengths.append(value.strip())
        if lname not in HOP_HEADERS:
            headers.append((name, value.strip()))
    if len(set(lengths)) > 1 or (lengths and not lengths[0].isdigit()):
        raise LlmDenied("bad-content-length")
    length = int(lengths[0]) if lengths else 0
    if not needs_body:
        if length:
            raise LlmDenied("unexpected-body")
        body = b""
    else:
        if not lengths or length > LLM_BODY_MAX:
            raise LlmDenied("bad-content-length")
        if len(rest) > length:
            rest = rest[:length]
        body = bytearray(length)
        body[:len(rest)] = rest
        got = len(rest)
        while got < length:
            chunk = recv(min(65536, length - got))
            if not chunk:
                raise LlmDenied("short-body")
            body[got:got + len(chunk)] = chunk
            got += len(chunk)
        body = bytes(body)
        try:
            obj = json.loads(body)
        except ValueError:
            raise LlmDenied("body-not-json")
        if not isinstance(obj, dict) or obj.get("model") != model:
            raise LlmDenied("model-not-allowed")
    out = "%s %s HTTP/1.1\r\n" % (method, target)
    out += "".join("%s: %s\r\n" % h for h in headers)
    if needs_body:
        out += "Content-Length: %d\r\n" % length
    out += "Connection: close\r\n\r\n"
    return out.encode("latin-1") + body


def llm_deny(conn, reason):
    sys.stderr.write("sandbox-llm-denied: %s\n" % reason)
    sys.stderr.flush()
    msg = b"sandbox-llm-denied\n"
    try:
        conn.sendall(b"HTTP/1.1 403 Forbidden\r\nContent-Type: text/plain\r\nContent-Length: %d\r\n"
                     b"Connection: close\r\n\r\n%s" % (len(msg), msg))
    except OSError:
        pass


def close_all(*socks):
    for s in socks:
        try:
            s.shutdown(socket.SHUT_RDWR)
        except OSError:
            pass
        try:
            s.close()
        except OSError:
            pass


def llm_handle(conn, connect, prefix, model):
    upstream = None
    try:
        conn.settimeout(LLM_READ_TIMEOUT)
        try:
            head, rest = llm_read_request(conn)
            request = llm_gate_request(head, rest, conn.recv, prefix, model)
        except LlmDenied as e:
            llm_deny(conn, str(e))
            return
        except OSError:
            return
        try:
            upstream = connect()
        except OSError:
            return
        conn.settimeout(None)
        upstream.sendall(request)

        def watch_client():
            # Whatever the client sends after its one request (EOF or a second
            # request) ends the exchange; it is never forwarded.
            try:
                conn.recv(1)
            except OSError:
                pass
            close_all(upstream)
        threading.Thread(target=watch_client, daemon=True).start()
        while True:
            data = upstream.recv(65536)
            if not data:
                break
            conn.sendall(data)
    except OSError:
        pass
    finally:
        close_all(conn, *([upstream] if upstream else []))


def serve_llm(listener, connect, prefix, model):
    slots = threading.BoundedSemaphore(LLM_CONN_MAX)

    def handle(conn):
        try:
            llm_handle(conn, connect, prefix, model)
        finally:
            slots.release()
    while True:
        try:
            conn, _ = listener.accept()
        except OSError:
            return
        if not slots.acquire(blocking=False):
            # Over the limit: closed without reading (spec 閉じ込め 7).
            sys.stderr.write("sandbox-llm-denied: too-many-connections\n")
            sys.stderr.flush()
            close_all(conn)
            continue
        threading.Thread(target=handle, args=(conn,), daemon=True).start()


SIOCGIFFLAGS = 0x8913
SIOCSIFFLAGS = 0x8914
IFF_UP = 0x1


def loopback_up():
    s = socket.socket(socket.AF_INET, socket.SOCK_DGRAM)
    try:
        ifr = struct.pack("16sH", b"lo", 0)
        flags = struct.unpack("16sH", fcntl.ioctl(s, SIOCGIFFLAGS, ifr)[:18])[1]
        fcntl.ioctl(s, SIOCSIFFLAGS, struct.pack("16sH", b"lo", flags | IFF_UP))
    finally:
        s.close()


def enter_namespaces():
    uid, gid = os.getuid(), os.getgid()
    os.unshare(os.CLONE_NEWUSER | os.CLONE_NEWNET)
    with open("/proc/self/setgroups", "w") as f:
        f.write("deny")
    with open("/proc/self/uid_map", "w") as f:
        f.write("%d %d 1" % (uid, uid))
    with open("/proc/self/gid_map", "w") as f:
        f.write("%d %d 1" % (gid, gid))
    loopback_up()


def exit_code(status):
    return os.waitstatus_to_exitcode(status) if status else 0


def proc_starttime(pid):
    with open("/proc/%d/stat" % pid) as f:
        return f.read().rsplit(")", 1)[1].split()[19]


def pid_init(gate_r, stop_r, fate_w, argv, fsize_limit=None):
    """PID 1 of the sandbox namespace: start the command once the outer side
    recorded this process, reap every orphan, and exit with the command's code.
    Its exit makes the kernel kill whatever the command left behind.

    BOXP-1121: a byte (or EOF) on stop_r is the helper's limit stop: KILL the
    command. Before exiting, PID 1 writes to fate_w how the command itself
    ended: "stopped" only when the command had not yet ended when PID 1
    handled the stop (an already-ended, unreaped command is reaped first) and
    then died of SIGKILL; "exited" otherwise, with the command's own status."""
    for s in (signal.SIGINT, signal.SIGTERM, signal.SIGHUP, signal.SIGPIPE):
        signal.signal(s, signal.SIG_DFL)
    if os.read(gate_r, 1) != b"g":
        os._exit(125)
    os.close(gate_r)
    pid = os.fork()
    if pid == 0:
        try:
            if fsize_limit:
                resource.setrlimit(resource.RLIMIT_FSIZE, (fsize_limit, fsize_limit))
            os.execvp(argv[0], argv)
        except OSError as e:
            sys.stderr.write("sandbox-exec-failed: %s\n" % e)
        os._exit(126)
    # Test only (tests/codex-workspace/localllm-coder-sandbox-test.sh): hold
    # PID 1 before it reaps, to place a TERM after the command's own end.
    time.sleep(float(os.environ.get("LOCALLLM_CODER_SANDBOX_TEST_REAP_DELAY") or 0))
    stop = False
    while True:
        if not stop:
            ready, _, _ = select.select([stop_r], [], [], PID1_POLL_SECONDS)
            if ready:
                # The command may already have ended on its own (even of a
                # SIGKILL sent from inside the sandbox) and wait unreaped.
                # Reap it first: a KILL reaching its zombie would leave a
                # status that looks like this stop.
                try:
                    wpid, status = os.waitpid(pid, os.WNOHANG)
                except ChildProcessError:
                    os._exit(1)
                if wpid == pid:
                    try:
                        os.write(fate_w, b"exited")
                    except OSError:
                        pass
                    os._exit(exit_code(status))
                stop = True
                try:
                    os.kill(pid, signal.SIGKILL)
                except OSError:
                    pass
        else:
            time.sleep(PID1_POLL_SECONDS)
        while True:
            try:
                wpid, status = os.waitpid(-1, os.WNOHANG)
            except ChildProcessError:
                os._exit(1)
            if wpid == 0:
                break
            if wpid == pid:
                stopped = stop and os.WIFSIGNALED(status) and os.WTERMSIG(status) == signal.SIGKILL
                try:
                    os.write(fate_w, b"stopped" if stopped else b"exited")
                except OSError:
                    pass
                os._exit(exit_code(status))


def run_pid_namespace(args, seccomp_path, ready_w, pid_w, fate_w, stop_r):
    try:
        os.unshare(os.CLONE_NEWPID)
    except OSError as e:
        os.write(ready_w, ("sandbox-namespace-failed: %s\n" % e).encode())
        os._exit(125)
    gate_r, gate_w = os.pipe()
    pid = os.fork()
    if pid == 0:
        # First child after unshare(CLONE_NEWPID): PID 1 of the namespace.
        os.close(ready_w)
        os.close(pid_w)
        os.close(gate_w)
        pid_init(gate_r, stop_r, fate_w, setpriv_argv(args.rw, args.ro, args.rx, seccomp_path, args.cmd),
                 args.fs_budget_bytes)
    os.close(gate_r)
    # PID 1 alone reports the command's end and receives the stop.
    os.close(fate_w)
    os.close(stop_r)
    try:
        if args.pid_file:
            with open(args.pid_file, "w") as f:
                f.write("%d %s\n" % (pid, proc_starttime(pid)))
    except OSError as e:
        os.write(ready_w, ("sandbox-pid-file-failed: %s\n" % e).encode())
        os.kill(pid, signal.SIGKILL)
        os.waitpid(pid, 0)
        os._exit(125)
    os.write(pid_w, b"%d\n" % pid)
    os.close(pid_w)
    os.close(ready_w)
    os.write(gate_w, b"g")
    os.close(gate_w)
    _, status = os.waitpid(pid, 0)
    os._exit(exit_code(status))


def fs_baseline(args):
    """statvfs at the start, one entry per file system of the watched dirs."""
    seen = {}
    for d in args.rw + args.fs_watch:
        dev = os.stat(d).st_dev
        if dev not in seen:
            seen[dev] = (d, os.statvfs(d))
    return list(seen.values())


def fs_free(st):
    return st.f_bavail * st.f_frsize, st.f_favail


def inode_reserve(args, st):
    # Percent of the volume plus an absolute part (the runner's post-processing:
    # git objects of its commit, reserved before the start).
    return st.f_files * args.fs_reserve_inode_percent // 100 + args.fs_reserve_inodes


def fs_headroom_problem(args, baseline):
    for d, st in baseline:
        free_bytes, free_inodes = fs_free(st)
        if free_bytes - args.fs_budget_bytes < args.fs_reserve_bytes:
            return "%s free-bytes=%d budget=%d reserve=%d" % (d, free_bytes, args.fs_budget_bytes, args.fs_reserve_bytes)
        # f_files == 0: the file system has no inode limit (e.g. btrfs).
        if st.f_files and free_inodes - args.fs_budget_inodes < inode_reserve(args, st):
            return "%s free-inodes=%d budget=%d reserve=%d" % (d, free_inodes, args.fs_budget_inodes, inode_reserve(args, st))
    return None


def fs_over_budget(args, baseline):
    for d, st0 in baseline:
        try:
            st = os.statvfs(d)
        except OSError as e:
            # Not measurable any more: fail closed.
            return "%s statvfs-failed %s" % (d, e.strerror)
        b0, i0 = fs_free(st0)
        b, i = fs_free(st)
        if b0 - b > args.fs_budget_bytes or b < args.fs_reserve_bytes:
            return "%s used-bytes=%d budget=%d free-bytes=%d" % (d, b0 - b, args.fs_budget_bytes, b)
        if st.f_files and (i0 - i > args.fs_budget_inodes or i < inode_reserve(args, st)):
            return "%s used-inodes=%d budget=%d free-inodes=%d" % (d, i0 - i, args.fs_budget_inodes, i)
    return None


def write_status(args, text):
    if args.status_file:
        with open(args.status_file, "w") as f:
            f.write(text + "\n")


def run(args):
    host, _, port = args.upstream.rpartition(":")
    if not host or not port.isdigit():
        raise SystemExit("sandbox-bad-upstream")
    if min(args.fs_budget_bytes, args.fs_budget_inodes) <= 0 or min(args.fs_reserve_bytes, args.fs_reserve_inode_percent, args.fs_reserve_inodes) < 0:
        raise SystemExit("sandbox-bad-fs-budget")
    for d in args.rw + args.ro + args.rx + args.fs_watch:
        if not os.path.isabs(d) or not os.path.isdir(d):
            raise SystemExit("sandbox-bad-path: " + d)
    baseline = fs_baseline(args)
    headroom = fs_headroom_problem(args, baseline)
    if headroom:
        sys.stderr.write("sandbox-fs-headroom-low: %s\n" % headroom)
        write_status(args, "fs-headroom-low " + headroom)
        return 125
    program = seccomp_program(platform.machine())
    fd, seccomp_path = tempfile.mkstemp(prefix="seccomp-", dir=os.path.dirname(os.path.abspath(args.sock)))
    with os.fdopen(fd, "wb") as f:
        f.write(program)
    if os.path.exists(args.sock):
        os.unlink(args.sock)
    outer = socket.socket(socket.AF_UNIX, socket.SOCK_STREAM)
    outer.bind(args.sock)
    os.chmod(args.sock, 0o600)
    outer.listen(16)
    ready_r, ready_w = os.pipe()
    pid_r, pid_w = os.pipe()
    fate_r, fate_w = os.pipe()
    stop_r, stop_w = os.pipe()
    child = os.fork()
    if child == 0:
        # Namespace side: single threaded until unshare(CLONE_NEWUSER) is done.
        os.close(ready_r)
        os.close(pid_r)
        os.close(fate_r)
        os.close(stop_w)
        outer.close()
        try:
            enter_namespaces()
            inner = socket.socket(socket.AF_INET, socket.SOCK_STREAM)
            inner.setsockopt(socket.SOL_SOCKET, socket.SO_REUSEADDR, 1)
            inner.bind(("127.0.0.1", args.listen_port))
            inner.listen(16)
        except OSError as e:
            os.write(ready_w, ("sandbox-namespace-failed: %s\n" % e).encode())
            os._exit(125)
        pid = os.fork()
        if pid == 0:
            # A process that has done unshare(CLONE_NEWPID) cannot start threads,
            # so the PID namespace is made by this single-threaded child while
            # the forwarding threads stay in the namespace side.
            inner.close()
            run_pid_namespace(args, seccomp_path, ready_w, pid_w, fate_w, stop_r)
        os.close(ready_w)
        os.close(pid_w)
        os.close(fate_w)
        os.close(stop_r)

        def connect_outer():
            s = socket.socket(socket.AF_UNIX, socket.SOCK_STREAM)
            s.connect(args.sock)
            return s
        threading.Thread(target=serve, args=(inner, connect_outer), daemon=True).start()
        _, status = os.waitpid(pid, 0)
        os._exit(exit_code(status))
    os.close(ready_w)
    os.close(pid_w)
    os.close(fate_w)
    os.close(stop_r)
    failure = b""
    while True:
        chunk = os.read(ready_r, 4096)
        if not chunk:
            break
        failure += chunk
    os.close(ready_r)
    pid1_text = b""
    while True:
        chunk = os.read(pid_r, 64)
        if not chunk:
            break
        pid1_text += chunk
    os.close(pid_r)
    if failure or not pid1_text.strip().isdigit():
        os.waitpid(child, 0)
        os.close(fate_r)
        os.close(stop_w)
        sys.stderr.write(failure.decode(errors="replace"))
        cleanup(args.sock, seccomp_path)
        return 125
    port_n = int(port)

    def connect_upstream():
        # The timeout only bounds the connect: a cold prefill can send nothing
        # for minutes, so reads must block without a timeout.
        s = socket.create_connection((host, port_n), timeout=30)
        s.settimeout(None)
        return s
    threading.Thread(target=serve_llm, args=(outer, connect_upstream, args.llm_path_prefix, args.llm_model),
                     daemon=True).start()
    pid1 = int(pid1_text)
    done = threading.Event()
    exceeded = []

    def watch():
        while not done.wait(FS_POLL_SECONDS):
            reason = fs_over_budget(args, baseline)
            if reason:
                exceeded.append(reason)
                try:
                    os.kill(pid1, signal.SIGKILL)
                except OSError:
                    pass
                return
    terminated = []

    def kill_pid1():
        try:
            os.kill(pid1, signal.SIGKILL)
        except OSError:
            pass

    def on_term(signum, frame):
        # BOXP-1121: the runner stops a never-ending run with TERM to this
        # helper. Ask PID 1 to KILL the command, so the verdict comes from the
        # command's own wait status (a command that already ended on its own
        # stays "exited"), and still reach the status file below; a missing
        # status file is not read as "ok" after a limit stop. If PID 1 does
        # not end within the grace, KILL it: its end is then "unknown".
        if terminated:
            return
        terminated.append(signum)
        try:
            os.write(stop_w, b"s")
        except OSError:
            pass
        timer = threading.Timer(STOP_GRACE_SECONDS, kill_pid1)
        timer.daemon = True
        timer.start()
    signal.signal(signal.SIGTERM, on_term)
    watcher = threading.Thread(target=watch, daemon=True)
    watcher.start()
    _, status = os.waitpid(child, 0)
    if terminated:
        # The namespace side can die of a group TERM before PID 1 does.
        kill_pid1()
    os.close(stop_w)
    done.set()
    # A check already running finishes before the verdict below.
    watcher.join()
    if terminated and not exceeded:
        reason = fs_over_budget(args, baseline)
        if reason:
            exceeded.append(reason)
    cleanup(args.sock, seccomp_path)
    if exceeded:
        sys.stderr.write("sandbox-fs-budget-exceeded: %s\n" % exceeded[0])
        write_status(args, "fs-budget-exceeded " + exceeded[0])
        return 125
    # BOXP-1121: how the command ended, for a runner that stopped it at its
    # limit. "ok stopped": the TERM came and the command died of PID 1's KILL
    # while it was still running. "ok": the command ended on its own (a TERM
    # after that is not the runner's stop). "ok unknown": PID 1 did not report
    # the command's end (it was killed, e.g. after the grace).
    os.set_blocking(fate_r, False)
    try:
        fate = os.read(fate_r, 16)
    except OSError:
        fate = b""
    os.close(fate_r)
    if fate == b"stopped" and terminated:
        write_status(args, "ok stopped")
    elif fate == b"exited":
        write_status(args, "ok")
    else:
        write_status(args, "ok unknown")
    return exit_code(status)


def cleanup(*paths):
    for p in paths:
        try:
            os.unlink(p)
        except OSError:
            pass


def main(argv):
    if "--" in argv:
        i = argv.index("--")
        opts, cmd = argv[:i], argv[i + 1:]
    else:
        opts, cmd = argv, []
    p = argparse.ArgumentParser()
    p.add_argument("--sock")
    p.add_argument("--upstream")
    p.add_argument("--listen-port", type=int, default=18080)
    p.add_argument("--rw", action="append", default=[])
    p.add_argument("--ro", action="append", default=[])
    p.add_argument("--rx", action="append", default=[])
    p.add_argument("--pid-file")
    p.add_argument("--status-file")
    p.add_argument("--fs-watch", action="append", default=[])
    p.add_argument("--fs-budget-bytes", type=int, default=2 << 30)
    p.add_argument("--fs-budget-inodes", type=int, default=50000)
    p.add_argument("--fs-reserve-bytes", type=int, default=0)
    p.add_argument("--fs-reserve-inode-percent", type=int, default=0)
    p.add_argument("--fs-reserve-inodes", type=int, default=0)
    p.add_argument("--llm-path-prefix")
    p.add_argument("--llm-model")
    p.add_argument("--print-seccomp", action="store_true")
    args = p.parse_args(opts)
    if args.print_seccomp:
        sys.stdout.write(seccomp_program(platform.machine()).hex() + "\n")
        return 0
    if not cmd or not args.sock or not args.upstream:
        p.error("--sock, --upstream and a command after -- are required")
    # Without the gate's rules nothing would limit what reaches the shared
    # upstream, so both are required (fail closed).
    prefix = args.llm_path_prefix
    if prefix is None or not args.llm_model or (prefix and not prefix.startswith("/")) \
            or prefix.endswith("/") or any(c in prefix for c in "?#% \r\n"):
        p.error("--llm-path-prefix ('' or /path) and --llm-model are required")
    args.cmd = cmd
    return run(args)


if __name__ == "__main__":
    sys.exit(main(sys.argv[1:]))
