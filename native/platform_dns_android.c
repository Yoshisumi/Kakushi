#include <dlfcn.h>
#include <errno.h>
#include <netdb.h>
#include <netinet/in.h>
#include <poll.h>
#include <pthread.h>
#include <stdint.h>
#include <string.h>
#include <time.h>

// android/multinetwork.h. Keep libandroid loaded for the lifetime of the bridge.
static pthread_once_t once = PTHREAD_ONCE_INIT;
static int (*nsend)(uint64_t, const uint8_t *, size_t, uint32_t);
static int (*nresult)(int, int *, uint8_t *, size_t);
static void (*cancel_query)(int);
static int (*lookup)(uint64_t, const char *, const char *, const struct addrinfo *,
                     struct addrinfo **);

static void load_resolver(void) {
    void *lib = dlopen("libandroid.so", RTLD_NOW | RTLD_LOCAL);
    if (!lib) return;
    nsend = dlsym(lib, "android_res_nsend");
    nresult = dlsym(lib, "android_res_nresult");
    cancel_query = dlsym(lib, "android_res_cancel");
    if (!nsend && !nresult && !cancel_query)
        lookup = dlsym(lib, "android_getaddrinfofornetwork");
}

static int64_t now_ns(void) {
    struct timespec ts;
    if (clock_gettime(CLOCK_MONOTONIC, &ts)) return -1;
    return (int64_t)ts.tv_sec * 1000000000 + ts.tv_nsec;
}

static int remaining(int64_t deadline) {
    int64_t now = now_ns();
    if (now < 0) return -EIO;
    if (now >= deadline) return -ETIMEDOUT;
    return (int)((deadline - now + 999999) / 1000000);
}

static int wait_result(int fd, uint8_t *answer, size_t capacity, int64_t deadline, int cancel_fd) {
    struct pollfd p[] = {{.fd = fd, .events = POLLIN}, {.fd = cancel_fd, .events = POLLIN}};
    int rc;
    for (;;) {
        rc = remaining(deadline);
        if (rc < 0) break;
        rc = poll(p, 2, rc);
        if (rc < 0) {
            if (errno == EINTR) continue;
            rc = -errno;
            break;
        }
        if (!rc) {
            rc = -ETIMEDOUT;
            break;
        }
        if (p[0].revents & POLLNVAL) return -EBADF;
        if (p[1].revents) {
            rc = -ECANCELED;
            break;
        }
        if (!(p[0].revents & POLLIN)) {
            rc = -EIO;
            break;
        }
        rc = remaining(deadline);
        if (rc < 0) break;
        // nresult consumes fd even on failure, including EINTR.
        int rcode;
        rc = nresult(fd, &rcode, answer, capacity);
        if (rc < 0) return rc;
        if ((size_t)rc > capacity) return -EMSGSIZE;
        return rc < 12 ? -EBADMSG : rc;
    }
    cancel_query(fd);
    return rc;
}

static unsigned read16(const uint8_t *p) {
    return (unsigned)p[0] << 8 | p[1];
}

// Allow a single EDNS(0) OPT after the question. Never copy it into the reply.
static int valid_opt(const uint8_t *p, size_t len) {
    if (len < 11 || p[0] || read16(p + 1) != 41 || p[5] || p[6] ||
        read16(p + 9) != len - 11) return 0;
    for (size_t i = 11; i < len;) {
        if (len - i < 4) return 0;
        size_t size = read16(p + i + 2);
        if (size > len - i - 4) return 0;
        i += 4 + size;
    }
    return 1;
}

static int address_query(uint64_t network, const uint8_t *q, size_t len,
                         uint8_t *out, size_t cap) {
    if ((read16(q + 2) & ~0x0130u) || read16(q + 4) != 1 ||
        read16(q + 6) || read16(q + 8)) return -EINVAL;
    char host[255];
    size_t pos = 12, used = 0;
    while (pos < len && q[pos]) {
        size_t n = q[pos++];
        if (n > 63 || n > len - pos || used + n + 1 >= sizeof(host) ||
            q[pos] == '-' || q[pos + n - 1] == '-') return -EINVAL;
        for (size_t i = 0; i < n; i++) {
            uint8_t c = q[pos++];
            // Android 9's res_hnok also accepts underscores within a label.
            if (!((c >= 'A' && c <= 'Z') || (c >= 'a' && c <= 'z') ||
                  (c >= '0' && c <= '9') || c == '-' ||
                  (c == '_' && i > 0 && i + 1 < n))) return -EINVAL;
            host[used++] = (char)c;
        }
        host[used++] = '.'; // Absolute name: suppress resolver search domains.
    }
    if (!used || len - pos < 5) return -EINVAL;
    host[used] = '\0';
    unsigned type = read16(q + pos + 1);
    if ((type != 1 && type != 28) || read16(q + pos + 3) != 1) return -EOPNOTSUPP;
    size_t end = pos + 5;
    unsigned extra = read16(q + 10);
    if (extra > 1 || (extra ? !valid_opt(q + end, len - end) : end != len))
        return -EINVAL;

    size_t bytes = type == 1 ? 4 : 16;
    if (cap < end + 12 + bytes) return -EMSGSIZE;
    struct addrinfo hints = {.ai_family = type == 1 ? AF_INET : AF_INET6,
                             .ai_socktype = SOCK_STREAM};
    struct addrinfo *list = NULL;
    int rc = lookup(network, host, NULL, &hints, &list);
    if (rc == EAI_SYSTEM && errno) return -errno;
    if (rc == EAI_AGAIN) return -EAGAIN;
    if (rc == EAI_MEMORY) return -ENOMEM;
    // Android 9's DNS proxy folds transport failures into EAI_NODATA too.
    // There is no trustworthy wire RCODE here. Never synthesize NXDOMAIN.
    if (rc == EAI_NONAME) return -ENOENT;
    if (rc) return -EIO;
    if (!list) return -ENOENT;

    memmove(out, q, end);
    out[2] |= 0x80;
    out[3] = 0x80 | (out[3] & 0x10); // RA, preserve CD; never claim AD.
    out[10] = out[11] = 0;
    unsigned count = 0;
    for (struct addrinfo *a = list; a; a = a->ai_next) {
        if (!a->ai_addr || a->ai_family != hints.ai_family) continue;
        const void *addr;
        if (type == 1) {
            if (a->ai_addrlen < (socklen_t)sizeof(struct sockaddr_in)) continue;
            addr = &((struct sockaddr_in *)a->ai_addr)->sin_addr;
        } else {
            if (a->ai_addrlen < (socklen_t)sizeof(struct sockaddr_in6)) continue;
            addr = &((struct sockaddr_in6 *)a->ai_addr)->sin6_addr;
        }
        if (cap - end < 12 + bytes) {
            freeaddrinfo(list);
            return -EMSGSIZE;
        }
        const uint8_t rr[] = {0xc0, 12, 0, (uint8_t)type, 0, 1,
                              0, 0, 0, 10, 0, (uint8_t)bytes};
        memcpy(out + end, rr, sizeof(rr));
        memcpy(out + end + sizeof(rr), addr, bytes);
        end += sizeof(rr) + bytes;
        count++;
    }
    freeaddrinfo(list);
    out[6] = (uint8_t)(count >> 8);
    out[7] = (uint8_t)count;
    return count ? (int)end : -ENOENT;
}

int kakushi_android_dns(uint64_t network, const uint8_t *query, size_t length,
                        uint8_t *answer, size_t capacity, int timeout_ms, int cancel_fd) {
    if (!network || !query || !answer || length < 12 || length > UINT16_MAX)
        return -EINVAL;
    if (capacity < 12 || capacity > UINT16_MAX) return -EMSGSIZE;
    if (timeout_ms <= 0) return -ETIMEDOUT;
    int64_t start = now_ns();
    if (start < 0) return -EIO;
    int64_t deadline = start + (int64_t)timeout_ms * 1000000;
    pthread_once(&once, load_resolver);
    // A cancelled request may still have been queued on a blocking worker.
    // Only the caller closes this pipe. The query FD has a single owner here.
    if (cancel_fd >= 0) {
        struct pollfd p = {.fd = cancel_fd, .events = POLLIN};
        int status;
        do {
            status = poll(&p, 1, 0);
        } while (status < 0 && errno == EINTR && remaining(deadline) > 0);
        if (status < 0) return -errno;
        if (status) return -ECANCELED;
    }
    int rc = remaining(deadline);
    if (rc < 0) return rc;
    if (nsend && nresult && cancel_query) {
        // Set both flags explicitly: early Android 10 did not imply lookup.
        int fd = nsend(network, query, length, (1u << 1) | (1u << 2));
        if (fd < 0) return fd;
        rc = wait_result(fd, answer, capacity, deadline, cancel_fd);
    } else if (lookup) {
        // Pre-29 lookup is synchronous and cannot be cancelled. Reject late replies.
        rc = address_query(network, query, length, answer, capacity);
    } else {
        return -ENOSYS;
    }
    int left = remaining(deadline);
    return left < 0 ? left : rc;
}
