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
   Watch, Kubernetes API, Internet).
2. Files: Landlock via setpriv. Read-write only below --rw, read-only below
   --ro, read+execute below --rx. Everything else (gh/ssh config, /run/secrets,
   other processes' /proc/<pid>/environ) is denied.
3. Unix sockets: seccomp denies socket(AF_UNIX) and io_uring_setup, because
   Landlock (ABI <= 5) does not stop connect() to a socket path.

Usage:
  python3 -I localllm_coder_sandbox.py --sock PATH --upstream HOST:PORT \
     --listen-port N [--rw DIR]... [--ro DIR]... [--rx DIR]... -- CMD ARGS...
  python3 -I localllm_coder_sandbox.py --print-seccomp   (self-check helper)
"""

import argparse
import errno
import fcntl
import os
import platform
import socket
import struct
import sys
import tempfile
import threading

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
    op(BPF_JEQ_K, 0, 1, nr_uring)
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


def run(args):
    host, _, port = args.upstream.rpartition(":")
    if not host or not port.isdigit():
        raise SystemExit("sandbox-bad-upstream")
    for d in args.rw + args.ro + args.rx:
        if not os.path.isabs(d) or not os.path.isdir(d):
            raise SystemExit("sandbox-bad-path: " + d)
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
    child = os.fork()
    if child == 0:
        # Namespace side: single threaded until unshare(CLONE_NEWUSER) is done.
        os.close(ready_r)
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
        os.close(ready_w)
        pid = os.fork()
        if pid == 0:
            inner.close()
            argv = setpriv_argv(args.rw, args.ro, args.rx, seccomp_path, args.cmd)
            try:
                os.execvp(argv[0], argv)
            except OSError as e:
                sys.stderr.write("sandbox-exec-failed: %s\n" % e)
                os._exit(126)

        def connect_outer():
            s = socket.socket(socket.AF_UNIX, socket.SOCK_STREAM)
            s.connect(args.sock)
            return s
        threading.Thread(target=serve, args=(inner, connect_outer), daemon=True).start()
        _, status = os.waitpid(pid, 0)
        os._exit(exit_code(status))
    os.close(ready_w)
    failure = b""
    while True:
        chunk = os.read(ready_r, 4096)
        if not chunk:
            break
        failure += chunk
    os.close(ready_r)
    if failure:
        os.waitpid(child, 0)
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
    threading.Thread(target=serve, args=(outer, connect_upstream), daemon=True).start()
    _, status = os.waitpid(child, 0)
    cleanup(args.sock, seccomp_path)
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
    p.add_argument("--print-seccomp", action="store_true")
    args = p.parse_args(opts)
    if args.print_seccomp:
        sys.stdout.write(seccomp_program(platform.machine()).hex() + "\n")
        return 0
    if not cmd or not args.sock or not args.upstream:
        p.error("--sock, --upstream and a command after -- are required")
    args.cmd = cmd
    return run(args)


if __name__ == "__main__":
    sys.exit(main(sys.argv[1:]))
