#ifndef _GNU_SOURCE
#define _GNU_SOURCE
#endif
#include <errno.h>
#include <jni.h>
#include <linux/bpf.h>
#include <linux/filter.h>
#include <linux/if_ether.h>
#include <net/if.h>
#include <netinet/in.h>
#include <poll.h>
#include <stdbool.h>
#include <stddef.h>
#include <stdint.h>
#include <string.h>
#include <sys/socket.h>
#include <sys/stat.h>
#include <sys/syscall.h>
#include <sys/un.h>
#include <time.h>
#include <unistd.h>

#define NAME_PREFIX "kakushi-"
enum { PREFIX_LEN = sizeof(NAME_PREFIX) - 1, NAME_LEN = PREFIX_LEN + 32 };

static bool authorized(jint uid) {
    return uid >= 10000 && getuid() == 0 && geteuid() == 0;
}

// Validate UTF-16 code units before producing the abstract socket name.
static bool route_name(JNIEnv *env, jstring name, char *out) {
    if (!name || (*env)->GetStringLength(env, name) != NAME_LEN) return false;
    jchar chars[NAME_LEN];
    (*env)->GetStringRegion(env, name, 0, NAME_LEN, chars);
    if ((*env)->ExceptionCheck(env)) return false;
    for (int i = 0; i < NAME_LEN; ++i) {
        jchar c = chars[i];
        if (i < PREFIX_LEN) {
            if (c != NAME_PREFIX[i]) return false;
        } else if (!((c >= '0' && c <= '9') || (c >= 'a' && c <= 'f'))) {
            return false;
        }
        out[i] = (char)c;
    }
    out[NAME_LEN] = '\0';
    return true;
}

JNIEXPORT jint JNICALL Java_app_yoshisumi_kakushi_RouteHost_listen(
        JNIEnv *env, jclass cls, jstring name, jint uid) {
    (void)cls;
    struct sockaddr_un addr = {.sun_family = AF_UNIX};
    if (!authorized(uid) || !route_name(env, name, addr.sun_path + 1)) return -1;
    int fd = socket(AF_UNIX, SOCK_STREAM | SOCK_CLOEXEC, 0);
    if (fd < 0) return -1;
    // Android ABSTRACT includes the leading NUL, but no trailing NUL or padding.
    socklen_t len = offsetof(struct sockaddr_un, sun_path) + 1 + NAME_LEN;
    if (bind(fd, (struct sockaddr *)&addr, len) || listen(fd, 32)) {
        close(fd);
        return -1;
    }
    return fd;
}

static bool socket_option(int fd, int option, int *value) {
    socklen_t len = sizeof(*value);
    return !getsockopt(fd, SOL_SOCKET, option, value, &len) && len == sizeof(*value);
}

static bool enable_transparent(int fd, uid_t uid, uint8_t version) {
    if (version != 4 && version != 6) return false;
    int family, type, protocol;
    if (!socket_option(fd, SO_DOMAIN, &family) || family != (version == 4 ? AF_INET : AF_INET6) ||
        !socket_option(fd, SO_TYPE, &type) || !socket_option(fd, SO_PROTOCOL, &protocol) ||
        !((type == SOCK_STREAM && protocol == IPPROTO_TCP) ||
          (type == SOCK_DGRAM && protocol == IPPROTO_UDP))) return false;

    // A peer can forward descriptors it got from another UID.
    struct stat st;
    if (fstat(fd, &st) || !S_ISSOCK(st.st_mode) || st.st_uid != uid) return false;
    union {
        struct sockaddr sa;
        struct sockaddr_in v4;
        struct sockaddr_in6 v6;
    } addr;
    socklen_t len = sizeof(addr);
    if (!getpeername(fd, &addr.sa, &len) || errno != ENOTCONN) return false;
    len = sizeof(addr);
    if (getsockname(fd, &addr.sa, &len) || addr.sa.sa_family != family) return false;
    const int on = 1;
    if (family == AF_INET) {
        if (len != sizeof(addr.v4) || addr.v4.sin_port || addr.v4.sin_addr.s_addr != INADDR_ANY)
            return false;
        return !setsockopt(fd, IPPROTO_IP, IP_TRANSPARENT, &on, sizeof(on));
    }
    if (len != sizeof(addr.v6) || addr.v6.sin6_port || addr.v6.sin6_scope_id ||
        !IN6_IS_ADDR_UNSPECIFIED(&addr.v6.sin6_addr)) return false;
    if (setsockopt(fd, IPPROTO_IPV6, IPV6_TRANSPARENT, &on, sizeof(on))) return false;
    return type != SOCK_DGRAM || !setsockopt(fd, IPPROTO_IP, IP_TRANSPARENT, &on, sizeof(on));
}

// TPROXY can deliver subsequent packets to an established UDP reply
// socket rather than the original listener. Filter both before bind.
static bool prepare_socket(int fd, uid_t uid, uint8_t version, int filter) {
    return enable_transparent(fd, uid, version) && (filter == -1 ||
        setsockopt(fd, SOL_SOCKET, SO_ATTACH_BPF, &filter, sizeof(filter)) == 0);
}

static bool bind_reply(int fd, uid_t uid, const uint8_t *data, ssize_t size, int filter) {
    int type;
    if (!socket_option(fd, SO_TYPE, &type) || type != SOCK_DGRAM) return false;
    if (!((size == 7 && data[0] == 0x84) || (size == 19 && data[0] == 0x86))) return false;
    uint16_t port = ((uint16_t)data[1] << 8) | data[2];
    if (!port || port >= 1024) return false;
    if (size == 7) {
        if (!data[3] || data[3] == 127 || data[3] >= 224) return false;
        struct sockaddr_in addr = {.sin_family = AF_INET, .sin_port = htons(port)};
        memcpy(&addr.sin_addr, data + 3, 4);
        return prepare_socket(fd, uid, 4, filter) && !bind(fd, (struct sockaddr *)&addr, sizeof(addr));
    }
    struct sockaddr_in6 addr = {.sin6_family = AF_INET6, .sin6_port = htons(port)};
    memcpy(&addr.sin6_addr, data + 3, 16);
    if (IN6_IS_ADDR_UNSPECIFIED(&addr.sin6_addr) || IN6_IS_ADDR_LOOPBACK(&addr.sin6_addr) ||
        IN6_IS_ADDR_MULTICAST(&addr.sin6_addr) || IN6_IS_ADDR_V4MAPPED(&addr.sin6_addr)) return false;
    return prepare_socket(fd, uid, 6, filter) && !bind(fd, (struct sockaddr *)&addr, sizeof(addr));
}

static bool handle_request(int client, uid_t uid, int filter) {
    struct ucred peer;
    socklen_t len = sizeof(peer);
    if (getsockopt(client, SOL_SOCKET, SO_PEERCRED, &peer, &len) ||
        len != sizeof(peer) || peer.uid != uid) return false;
    struct pollfd wait = {.fd = client, .events = POLLIN};
    // The client waits 500 ms for its reply. Leave time for the next client
    // if a previous one connected and stalled before sending its descriptor.
    if (poll(&wait, 1, 250) != 1 || !(wait.revents & POLLIN)) return false;

    // CMSG_SPACE(int) can hold TWO descriptors on LP64. Limit the kernel to
    // CMSG_LEN(int); it discards excess rights and reports MSG_CTRUNC.
    union {
        struct cmsghdr align;
        unsigned char bytes[CMSG_SPACE(sizeof(int))];
    } control;
    uint8_t data[20]; // family, optional UDP port + IP, one byte for overlong messages.
    struct iovec iov = {.iov_base = data, .iov_len = sizeof(data)};
    struct msghdr msg = {
        .msg_iov = &iov, .msg_iovlen = 1,
        .msg_control = control.bytes, .msg_controllen = CMSG_LEN(sizeof(int)),
    };
    ssize_t size = recvmsg(client, &msg, MSG_CMSG_CLOEXEC | MSG_DONTWAIT);
    if (size < 0) return false;
    struct cmsghdr *cmsg = CMSG_FIRSTHDR(&msg);
    if (!cmsg || cmsg->cmsg_level != SOL_SOCKET || cmsg->cmsg_type != SCM_RIGHTS ||
        cmsg->cmsg_len != CMSG_LEN(sizeof(int))) return false;
    int fd;
    memcpy(&fd, CMSG_DATA(cmsg), sizeof(fd));
    // Even a truncated, malformed or rejected request can have installed an fd.
    bool ok = (size == 1 || size == 7 || size == 19) && !(msg.msg_flags & (MSG_CTRUNC | MSG_TRUNC));
    if (ok) {
        // A rights message can end recvmsg even if a second write is queued.
        uint8_t scratch;
        ssize_t extra = recv(client, &scratch, 1, MSG_PEEK | MSG_DONTWAIT);
        ok = extra == 0 || (extra < 0 && errno == EAGAIN);
        if (ok && size == 1) {
            ok = prepare_socket(fd, uid, data[0], filter);
        } else if (ok) {
            ok = bind_reply(fd, uid, data, size, filter);
        }
    }
    close(fd);
    return ok;
}

JNIEXPORT jboolean JNICALL Java_app_yoshisumi_kakushi_RouteHost_serve(
        JNIEnv *env, jclass cls, jint fd, jint uid, jint filter) {
    (void)env;
    (void)cls;
    if (!authorized(uid) || fd < 0 || filter < -1) return JNI_FALSE;
    int client;
    do {
        client = accept4(fd, NULL, NULL, SOCK_CLOEXEC | SOCK_NONBLOCK);
    } while (client < 0 && errno == EINTR);
    if (client < 0) {
        switch (errno) {
            case EBADF:
            case EINVAL:
            case ENOTSOCK:
            case EOPNOTSUPP:
                return JNI_FALSE;
            case ECONNABORTED:
                return JNI_TRUE;
            default:
                // Avoid spinning on temporary resource exhaustion.
                nanosleep(&(struct timespec){.tv_nsec = 50000000}, NULL);
                return JNI_TRUE;
        }
    }
    uint8_t result = handle_request(client, (uid_t)uid, filter) ? 1 : 0;
    ssize_t sent;
    do {
        sent = send(client, &result, 1, MSG_NOSIGNAL | MSG_DONTWAIT);
    } while (sent < 0 && errno == EINTR);
    close(client);
    return JNI_TRUE;
}

// Socket-local admission filter. netd can rebuild mangle without reopening
// any private program. On receive skb->sk is Concord's socket, so sender
// policy must run at OUTPUT, before the transparent redirect.
#define INSN(op, d, s, o, k) \
    { .code = (op), .dst_reg = (d), .src_reg = (s), .off = (o), .imm = (k) }
#define MOV(d, s) INSN(BPF_ALU64 | BPF_MOV | BPF_X, d, s, 0, 0)
#define ALU(d, op, k) INSN(BPF_ALU64 | (op) | BPF_K, d, 0, 0, k)
#define CTX(d, field) INSN(BPF_LDX | BPF_MEM | BPF_W, d, 6, offsetof(struct __sk_buff, field), 0)
#define NET(size, n) INSN(BPF_LD | BPF_ABS | (size), 0, 0, 0, SKF_NET_OFF + (n))
#define IF(pc, op, k, dest) \
    [pc] = INSN(BPF_JMP | (op) | BPF_K, 0, 0, (dest) - (pc) - 1, k)
#define GOTO(pc, dest) [pc] = INSN(BPF_JMP | BPF_JA, 0, 0, (dest) - (pc) - 1, 0)
#define EXIT_INSN INSN(BPF_JMP | BPF_EXIT, 0, 0, 0, 0)

JNIEXPORT jint JNICALL Java_app_yoshisumi_kakushi_RouteHost_classifier(
        JNIEnv *env, jclass cls, jint uid, jint tag, jint mask, jint dns) {
    (void)env;
    (void)cls;
    if (!authorized(uid) || mask != 0x1fe00000 || !tag || (tag & ~mask) ||
        (dns && (dns < 1024 || dns > 65535))) return -1;
    unsigned lo = if_nametoindex("lo");
    if (!lo) return -1;

    // Only validated TCP/UDP sockets receive this program. Linux has already
    // parsed transport headers (including IPv6 extension headers) and defragmented
    // the packet. skb->data begins at TCP/UDP; skb->len is NOT an IP length.
    // LD_ABS requires the context in R6 and clobbers R1..R5.
    enum { V6 = 15, PORT = 23, ACCEPT = 25, REJECT = 27 };
    const struct bpf_insn program[] = {
        [0] = MOV(6, 1),
        [1] = CTX(0, ingress_ifindex),
        IF(2, BPF_JNE, lo, REJECT),
        [3] = CTX(0, len),
        IF(4, BPF_JLT, 8, REJECT),
        [5] = CTX(0, mark),
        [6] = ALU(0, BPF_AND, mask),
        IF(7, BPF_JEQ, tag, ACCEPT),
        IF(8, BPF_JNE, 0, REJECT),
        // The only untagged exception is a direct request to Concord's
        // loopback DNS listener, never to the generic transparent port.
        [9] = CTX(0, protocol),
        IF(10, BPF_JEQ, htons(ETH_P_IPV6), V6),
        IF(11, BPF_JNE, htons(ETH_P_IP), REJECT),
        [12] = NET(BPF_W, 16),
        IF(13, BPF_JNE, 0x7f000001, REJECT),
        GOTO(14, PORT),
        [V6] = NET(BPF_W, 24),
        IF(V6 + 1, BPF_JNE, 0, REJECT),
        [V6 + 2] = NET(BPF_W, 28),
        IF(V6 + 3, BPF_JNE, 0, REJECT),
        [V6 + 4] = NET(BPF_W, 32),
        IF(V6 + 5, BPF_JNE, 0, REJECT),
        [V6 + 6] = NET(BPF_W, 36),
        IF(V6 + 7, BPF_JNE, 1, REJECT),
        [PORT] = INSN(BPF_LD | BPF_ABS | BPF_H, 0, 0, 0, 2),
        IF(PORT + 1, BPF_JNE, dns ? dns : 65536, REJECT),
        [ACCEPT] = CTX(0, len),
        [ACCEPT + 1] = EXIT_INSN,
        [REJECT] = ALU(0, BPF_MOV, 0),
        [REJECT + 1] = EXIT_INSN,
    };

    union bpf_attr attr;
    memset(&attr, 0, sizeof(attr));
    attr.prog_type = BPF_PROG_TYPE_SOCKET_FILTER;
    attr.insn_cnt = sizeof(program) / sizeof(program[0]);
    attr.insns = (uintptr_t)program;
    attr.license = (uintptr_t)"GPL";
    return (int)syscall(SYS_bpf, BPF_PROG_LOAD, &attr, sizeof(attr));
}
