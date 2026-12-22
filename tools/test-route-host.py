#!/usr/bin/env python3
"""Linux laptop: JAVA_HOME=... CC=cc python3 tools/test-route-host.py

Run unprivileged. Use a temporary host build, actual Unix fd passing, unbound
Internet sockets, and an in-memory interpreter. No BPF or transparent socket
option is sent to the kernel. No Android device, network traffic or bpffs.
"""
import array
import ctypes as ct
import os
from pathlib import Path
import secrets
import socket
import struct
import subprocess
import tempfile

UID = 1012345
NAME = b"kakushi-" + secrets.token_hex(16).encode()
NATIVE = Path(__file__).resolve().parents[1] / "native"

SHIM = r"""
#define _GNU_SOURCE
#include <assert.h>
#include <fcntl.h>
#include <jni.h>
#include <linux/bpf.h>
#include <netinet/in.h>
#include <stdint.h>
#include <string.h>
#include <sys/eventfd.h>
#include <sys/socket.h>
#include <sys/stat.h>
#include <sys/syscall.h>
#include <unistd.h>

int caller, app, option, fail_option, fail_load, fail_attach, bound, foreign;
int filter_fd = -1, attached;
struct bpf_insn insns[512];
unsigned count;

static int mock_getsockopt(int fd, int level, int opt, void *value, socklen_t *len) {
    int rc = getsockopt(fd, level, opt, value, len);
    if (!rc && opt == SO_PEERCRED && ((struct ucred *)value)->uid == getuid())
        ((struct ucred *)value)->uid = app;
    return rc;
}
static int owner(int fd, struct stat *st) {
    int rc = fstat(fd, st);
    if (!rc && st->st_uid == getuid()) st->st_uid = app + foreign;
    return rc;
}
static int local(int fd, struct sockaddr *addr, socklen_t *len) {
    int rc = getsockname(fd, addr, len);
    if (!rc && bound) {
        if (addr->sa_family == AF_INET) ((struct sockaddr_in *)addr)->sin_port = 1;
        else ((struct sockaddr_in6 *)addr)->sin6_port = 1;
    }
    return rc;
}
static int enable(int fd, int level, int opt, const void *val, socklen_t len) {
    assert(fcntl(fd, F_GETFD) == FD_CLOEXEC && len == sizeof(int));
    if (level == SOL_SOCKET && opt == SO_ATTACH_BPF) {
        assert(option && filter_fd >= 0 && *(const int *)val == filter_fd);
        assert(fcntl(filter_fd, F_GETFD) == FD_CLOEXEC);
        ++attached;
        return -fail_attach;
    }
    assert(*(const int *)val == 1);
    if (level == IPPROTO_IP && opt == IP_TRANSPARENT) {
        if (option != 6) option = 4;
    }
    else if (level == IPPROTO_IPV6 && opt == IPV6_TRANSPARENT) option = 6;
    else assert(0);
    return -fail_option;
}
static long capture(long nr, int cmd, union bpf_attr *a, size_t len) {
    assert(nr == SYS_bpf && len == sizeof(*a));
    if (cmd == BPF_PROG_LOAD) {
        assert(a->prog_type == BPF_PROG_TYPE_SOCKET_FILTER && !a->log_level && !a->log_buf);
        assert(a->insn_cnt && a->insn_cnt <= sizeof(insns)/sizeof(insns[0]));
        count = a->insn_cnt;
        memcpy(insns, (void *)(uintptr_t)a->insns, count * sizeof(insns[0]));
        return fail_load ? -1 : eventfd(0, EFD_CLOEXEC);
    }
    assert(0 && "never pin or attach to system hooks");
    return -1;
}
static int mock_bind(int fd, const struct sockaddr *addr, socklen_t len) {
    if (addr->sa_family == AF_UNIX) return bind(fd, addr, len);
    assert(filter_fd == -1 || (attached == 1 && !fail_attach));
    if (addr->sa_family == AF_INET) {
        assert(option == 4 && ntohs(((const struct sockaddr_in *)addr)->sin_port) == 443);
    } else {
        assert(option == 6 && ntohs(((const struct sockaddr_in6 *)addr)->sin6_port) == 443);
    }
    return 0;
}
#define bind mock_bind
#define getuid() caller
#define geteuid() caller
#define getsockopt mock_getsockopt
#define fstat owner
#define getsockname local
#define setsockopt enable
#define syscall capture
#include "route_host.c"

static jsize length(JNIEnv *e, jstring s) {
    (void)e;
    return strlen((const char *)s);
}
static void region(JNIEnv *e, jstring s, jsize start, jsize n, jchar *out) {
    assert(start == 0 && n == length(e, s));
    for (int i = 0; i < n; ++i) out[i] = ((const unsigned char *)s)[i];
}
static jboolean exception(JNIEnv *e) { (void)e; return JNI_FALSE; }
static const struct JNINativeInterface_ api = {
    .GetStringLength = length, .GetStringRegion = region, .ExceptionCheck = exception,
};
static JNIEnv env = &api;
int start(jstring name, jint uid) {
    return Java_app_yoshisumi_kakushi_RouteHost_listen(&env, NULL, name, uid);
}
int serve(jint fd, jint uid) {
    return Java_app_yoshisumi_kakushi_RouteHost_serve(&env, NULL, fd, uid, filter_fd);
}
int load(jint uid, jint tag, jint mask, jint dns) {
    return Java_app_yoshisumi_kakushi_RouteHost_classifier(&env, NULL, uid, tag, mask, dns);
}
"""


LO = socket.if_nametoindex("lo")
TAG, MASK = 0x19c00000, 0x1fe00000


def interpret(program, packet, ip, *, ingress=LO, ether=None, mark=0):
    """Exercise emitted instruction bytes. Poison caller-saved registers."""
    if ether is None:
        ether = 0x0800 if ip[0] >> 4 == 4 else 0x86dd
    ctx = {0: len(packet), 8: mark, 16: socket.htons(ether), 36: ingress}
    regs = [None, ctx] + [None] * 9
    pc = 0
    while pc < len(program):
        op, pair, off, k = program[pc]
        dst, src = pair & 15, pair >> 4
        assert off >= 0
        pc += 1
        if op == 0x95:  # EXIT
            return regs[0]
        if op == 0x61:  # LDX W
            assert regs[src] is ctx
            regs[dst] = ctx[off]
        elif op in (0x20, 0x28):  # LD ABS W/H relative to network or transport
            assert regs[6] is ctx and dst == src == off == 0 and k >= -0x100000
            data, pos = (ip, k + 0x100000) if k < 0 else (packet, k)
            size = 2 if op == 0x28 else 4
            if pos + size > len(data):
                return 0
            regs[:6] = [int.from_bytes(data[pos:pos + size], "big")] + [None] * 5
        elif op in (0xbf, 0xb7):
            regs[dst] = regs[src] if op == 0xbf else k
        elif op in (0x07, 0x0f):
            regs[dst] += regs[src] if op == 0x0f else k
        elif op == 0x57:
            regs[dst] &= k
        elif op == 0x67:
            regs[dst] <<= k
        elif op == 0x77:
            regs[dst] >>= k
        elif op == 0x05:
            pc += off
        else:
            a, b = regs[dst], regs[src] if op & 8 else k
            if {0x15: a == b, 0x55: a != b, 0x25: a > b,
                    0xa5: a < b, 0x45: a & b}[op & ~8]:
                pc += off
    raise AssertionError("fell off program")


def packets(program, dns):
    for family, local, remote in ((socket.AF_INET, "127.0.0.1", "192.0.2.11"),
                                  (socket.AF_INET6, "::1", "2001:db8::1")):
        for proto in (6, 17):
            ip = bytearray(20 if family == socket.AF_INET else 40)
            ip[0] = 0x45 if family == socket.AF_INET else 0x60
            ip[9 if family == socket.AF_INET else 6] = proto
            for address in (local, remote):
                ip[16 if family == socket.AF_INET else 24:] = socket.inet_pton(family, address)
                for port in (0, 53, 443, 39000, 39001, 65535):
                    for size in ((20, 1500) if proto == 6 else (8, 1500)):
                        pkt = struct.pack("!HH", 54321, port) + bytes(size - 4)
                        for bits in (0, 0xf0067, 0x801f0067, 0xffffffff ^ MASK):
                            assert interpret(program, pkt, ip, mark=TAG | bits) == size
                            assert not interpret(program, pkt, ip, mark=TAG | bits, ingress=LO + 1)
                            assert not interpret(program, pkt, ip, mark=TAG | bits, ingress=0)
                            assert not interpret(program, pkt[:7], ip, mark=TAG | bits)
                            direct = address == local and dns and port == dns
                            assert bool(interpret(program, pkt, ip, mark=bits)) == bool(direct)
                        for tag in range(1, 256):
                            assert bool(interpret(program, pkt, ip, mark=tag << 21)) == (tag << 21 == TAG)


def check(lib):
    def var(key):
        return ct.c_int.in_dll(lib, key)

    var("app").value = UID
    var("caller").value = UID
    assert lib.start(NAME, UID) == -1 and lib.load(UID, TAG, MASK, 0) == -1
    var("caller").value = 0
    for bad in (None, NAME[:-1], NAME + b"1", b"x" + NAME[1:], NAME[:-1] + b"A", NAME[:-1] + b"/"):
        assert lib.start(bad, UID) == -1
    assert lib.start(NAME, 9999) == -1 and lib.load(9999, TAG, MASK, 0) == -1
    for tag, mask, port in ((0, MASK, 0), (TAG | 1, MASK, 0), (TAG, -1, 0),
                            (TAG, MASK, -1), (TAG, MASK, 53), (TAG, MASK, 65536)):
        assert lib.load(UID, tag, mask, port) == -1
    assert var("count").value == 0 and not lib.serve(-1, UID)
    var("fail_load").value = 1
    assert lib.load(UID, TAG, MASK, 0) == -1
    var("fail_load").value = 0
    for dns in (0, 39001, 65535):
        fd = lib.load(UID, TAG, MASK, dns)
        assert fd >= 0
        os.close(fd)
        raw = (ct.c_char * (8 * var("count").value)).in_dll(lib, "insns")
        packets(list(struct.iter_unpack("<BBhi", raw)), dns)

    with socket.socket(fileno=lib.start(NAME, UID)) as listener:
        assert listener.getsockname() == b"\0" + NAME and not listener.get_inheritable()
        assert lib.start(NAME, UID) == -1

        def request(data, fds, option=0, uid=UID, repeat=1):
            var("option").value = 0
            var("attached").value = 0
            with socket.socket(socket.AF_UNIX) as client:
                client.settimeout(3)
                client.connect(b"\0" + NAME)
                if data:
                    rights = [(socket.SOL_SOCKET, socket.SCM_RIGHTS, array.array("i", fds))]
                    for _ in range(repeat):
                        client.sendmsg([data], rights if fds else [])
                assert lib.serve(listener.fileno(), uid) == 1
                attach = bool(option and not var("fail_option").value and var("filter_fd").value >= 0)
                assert var("attached").value == int(attach)
                success = option and not var("fail_option").value and not (attach and var("fail_attach").value)
                assert client.recv(1) == bytes([int(success)])
                assert var("option").value == option

        request(None, [])  # timeout
        request(b"\4", [])
        request(b"\4", [listener.fileno()])
        for family, version in ((socket.AF_INET, 4), (socket.AF_INET6, 6)):
            for kind in (socket.SOCK_STREAM, socket.SOCK_DGRAM):
                with socket.socket(family, kind) as sock:
                    data, fds = bytes([version]), [sock.fileno()]
                    request(data, fds, version)
                    var("filter_fd").value = lib.load(UID, TAG, MASK, 39001)
                    assert var("filter_fd").value >= 0
                    request(data, fds, version)
                    var("fail_attach").value = 1
                    request(data, fds, version)
                    var("fail_attach").value = 0
                    request(data, fds, uid=UID + 1)
                    request(b"\x05", fds)
                    request(bytes([10 - version]), fds)
                    request(data * 2, fds)
                    request(data, fds, repeat=2)
                    request(data, fds * 2)
                    request(data, fds * 40)
                    addr = socket.inet_pton(family, "192.0.2.42" if version == 4 else "2001:db8::42")
                    reply = bytes([128 | version])
                    low_port = reply + struct.pack("!H", 443) + addr
                    request(low_port, fds, version if kind == socket.SOCK_DGRAM else 0)
                    if kind == socket.SOCK_DGRAM:
                        var("fail_attach").value = 1
                        request(low_port, fds, version)
                        var("fail_attach").value = 0
                    request(reply + struct.pack("!H", 443) + bytes(len(addr)), fds)
                    request(reply + struct.pack("!H", 1024) + addr, fds)
                    for flag in ("bound", "foreign", "fail_option"):
                        var(flag).value = 1
                        request(data, fds, version if flag == "fail_option" else 0)
                        var(flag).value = 0
                    request(data, fds, version)
                    os.close(var("filter_fd").value)
                    var("filter_fd").value = -1
                    if kind == socket.SOCK_DGRAM:
                        request(low_port, fds, version)


def main():
    if not __debug__ or os.getuid() == 0 or os.geteuid() == 0:
        raise SystemExit("Run as an unprivileged Linux user without Python -O.")
    include = Path(os.environ["JAVA_HOME"]) / "include"
    with tempfile.TemporaryDirectory() as tmp:
        so = Path(tmp) / "test-route.so"
        subprocess.run([os.environ.get("CC", "cc"), "-std=c11", "-Wall", "-Wextra", "-Werror",
                        "-shared", "-fPIC", "-I", NATIVE, "-I", include, "-I", include / "linux",
                        "-o", so, "-x", "c", "-"], input=SHIM, text=True, check=True)
        lib = ct.CDLL(str(so))
        before = set(os.listdir("/proc/self/fd"))
        check(lib)
        assert set(os.listdir("/proc/self/fd")) == before
    print("RouteHost: Unix fd passing, mocked options and classifier checks passed")


if __name__ == "__main__":
    main()
