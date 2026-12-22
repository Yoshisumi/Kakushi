// Linux: cc -Wall -Wextra -Werror -pthread tools/test-platform-dns.c -o test-dns
// Run ./test-dns. All Android calls and time are simulated; no network is used.
#define _GNU_SOURCE
#include <assert.h>
#include <dlfcn.h>
#include <errno.h>
#include <netdb.h>
#include <poll.h>
#include <stdint.h>
#include <stdio.h>
#include <string.h>
#include <sys/wait.h>
#include <time.h>
#include <unistd.h>

static const uint64_t net = UINT64_C(0x100000001);
static const uint8_t question[] = {
    0x12, 0x34, 1, 0x20, 0, 1, 0, 0, 0, 0, 0, 0,
    1, 'a', 4, 't', 'e', 's', 't', 0, 0, 1, 0, 1
};
static uint8_t answer[512];
static int api, loads, elapsed, sends, polls, results, cancels, lookups, frees;
enum { OK, INTERRUPT, TIMEOUT, ERROR, LATE, SEND_FAIL, RESULT_FAIL, SHORT, LARGE, CANCEL, QUEUED,
       UNDERSCORE, LEGACY_NO_DATA };
static int mode;

static int mock_clock(clockid_t clock, struct timespec *ts) {
    assert(clock == CLOCK_MONOTONIC);
    *ts = (struct timespec){.tv_nsec = elapsed * 1000000};
    return 0;
}

static int mock_send(uint64_t network, const uint8_t *q, size_t len, uint32_t flags) {
    assert(network == net && len == sizeof(question) && !memcmp(q, question, len));
    assert(flags == 6);
    sends++;
    elapsed += 2;
    return mode == SEND_FAIL ? -ENETDOWN : 0; // fd 0 is valid.
}

static int mock_poll(struct pollfd *p, nfds_t n, int timeout) {
    if (n == 1) {
        assert(p->fd == 42 && p->events == POLLIN && !timeout);
        return mode == QUEUED;
    }
    assert(n == 2 && p->fd == 0 && p->events == POLLIN && p[1].fd == 42);
    assert(timeout == 20 - elapsed);
    polls++;
    if (mode == INTERRUPT && elapsed == 2) {
        elapsed += 5;
        errno = EINTR;
        return -1;
    }
    if (mode == ERROR) {
        errno = ENOMEM;
        return -1;
    }
    if (mode == TIMEOUT) return 0;
    if (mode == CANCEL) p[1].revents = POLLHUP;
    if (mode == LATE) elapsed += timeout;
    p->revents = POLLIN | POLLHUP;
    return 1;
}

static int mock_result(int fd, int *rcode, uint8_t *out, size_t cap) {
    assert(fd == 0 && out == answer && cap == sizeof(answer));
    results++;
    if (mode == RESULT_FAIL) return -EINTR;
    if (mode == SHORT) return 11;
    if (mode == LARGE) return (int)cap + 1;
    memcpy(out, question, sizeof(question));
    out[2] = 0x81;
    out[3] = 0x83;
    *rcode = 3;
    return sizeof(question);
}

static void mock_cancel(int fd) {
    assert(fd == 0);
    cancels++;
}

static struct addrinfo item;
static int mock_lookup(uint64_t network, const char *host, const char *service,
                       const struct addrinfo *hints, struct addrinfo **list) {
    static struct sockaddr_in v4 = {.sin_family = AF_INET};
    static struct sockaddr_in6 v6 = {.sin6_family = AF_INET6};
    assert(network == net && !strcmp(host, mode == UNDERSCORE ? "a.t_st." : "a.test.") && !service);
    assert(hints->ai_socktype == SOCK_STREAM);
    lookups++;
    if (mode == ERROR) return EAI_AGAIN;
    if (mode == LEGACY_NO_DATA) return EAI_NODATA;
    if (mode == LATE) elapsed += 21;
    item = *hints;
    if (item.ai_family == AF_INET) {
        memset(&v4.sin_addr, 1, 4);
        item.ai_addr = (struct sockaddr *)&v4;
        item.ai_addrlen = sizeof(v4);
    } else {
        assert(item.ai_family == AF_INET6);
        memset(&v6.sin6_addr, 2, 16);
        item.ai_addr = (struct sockaddr *)&v6;
        item.ai_addrlen = sizeof(v6);
    }
    *list = &item;
    return 0;
}

static void mock_free(struct addrinfo *a) {
    assert(a == &item);
    frees++;
}

static void *mock_open(const char *name, int flags) {
    assert(!strcmp(name, "libandroid.so") && (flags & RTLD_NOW));
    loads++;
    return &api;
}

static void *mock_sym(void *lib, const char *name) {
    assert(lib == &api);
    if (!strcmp(name, "android_getaddrinfofornetwork")) return mock_lookup;
    if (api == 28) return NULL;
    if (!strcmp(name, "android_res_nsend")) return mock_send;
    if (!strcmp(name, "android_res_nresult")) return mock_result;
    if (!strcmp(name, "android_res_cancel")) return mock_cancel;
    return NULL;
}

#define dlopen mock_open
#define dlsym mock_sym
#define poll mock_poll
#define clock_gettime mock_clock
#define freeaddrinfo mock_free
#include "../native/platform_dns_android.c"

static int run(const uint8_t *q, size_t len) {
    elapsed = 0;
    return kakushi_android_dns(net, q, len, answer, sizeof(answer), 20, 42);
}

static void raw(void) {
    const int expected[] = {24, 24, -ETIMEDOUT, -ENOMEM, -ETIMEDOUT,
                            -ENETDOWN, -EINTR, -EBADMSG, -EMSGSIZE, -ECANCELED};
    for (mode = OK; mode <= CANCEL; mode++) {
        sends = polls = results = cancels = 0;
        assert(run(question, sizeof(question)) == expected[mode]);
        assert(sends == 1 && loads == 1 && !lookups);
        assert(polls == (mode == SEND_FAIL ? 0 : mode == INTERRUPT ? 2 : 1));
        assert(cancels == (mode == TIMEOUT || mode == ERROR || mode == LATE || mode == CANCEL));
        assert(results + cancels == (mode != SEND_FAIL));
        if (mode == OK) assert(answer[3] == 0x83);
    }
    sends = 0;
    assert(run(question, sizeof(question)) == -ECANCELED && !sends);
}

static void legacy(void) {
    uint8_t q[300] = {0};
    memcpy(q, question, 24);
    assert(run(q, 24) == 40);
    const uint8_t rr[] = {0xc0,12,0,1,0,1,0,0,0,10,0,4,1,1,1,1};
    assert(!memcmp(answer + 24, rr, sizeof(rr)));
    assert(answer[2] == 0x81 && answer[3] == 0x80 && answer[7] == 1);
    assert(!memcmp(answer + 12, q + 12, 12));
    q[21] = 28;
    q[11] = 1;
    q[26] = 41;
    q[27] = 4;
    assert(run(q, 35) == 52);
    assert(!answer[11] && answer[27] == 28 && answer[35] == 16);
    for (int i = 36; i < 52; ++i) assert(answer[i] == 2);
    q[34] = 1;
    assert(run(q, 35) == -EINVAL);
    assert(run(q, 36) == -EINVAL);
    memcpy(q, question, 24);
    assert(kakushi_android_dns(net, q, 24, answer, 39, 20, -1) == -EMSGSIZE);
    for (size_t i = 0; i < 24; i++) assert(run(q, i) < 0);
    assert(run(q, 25) == -EINVAL);
    const uint8_t bad[][2] = {{2,129},{2,9},{5,2},{7,1},{12,0},{12,192},
                              {13,0},{13,'.'},{13,'-'},{14,63},{15,'_'},{18,'_'},{19,1}};
    for (size_t i = 0; i < sizeof(bad)/sizeof(bad[0]); i++) {
        memcpy(q, question, 24);
        q[bad[i][0]] = bad[i][1];
        assert(run(q, 24) == -EINVAL);
    }
    memcpy(q, question, 24);
    q[21] = 16;
    assert(run(q, 24) == -EOPNOTSUPP);
    q[21] = 1;
    q[23] = 3;
    assert(run(q, 24) == -EOPNOTSUPP);
    memset(q + 12, 'a', 256);
    for (int i = 12; i < 268; i += 64) q[i] = 63;
    memcpy(q + 268, question + 19, 5);
    assert(run(q, 273) == -EINVAL);
    assert(lookups == 2 && frees == 2 && loads == 1 && !sends);
    mode = ERROR;
    assert(run(question, 24) == -EAGAIN);
    mode = LATE;
    assert(run(question, 24) == -ETIMEDOUT && frees == 3);
    mode = LEGACY_NO_DATA;
    assert(run(question, 24) == -EIO && frees == 3);
    mode = UNDERSCORE;
    memcpy(q, question, 24);
    q[16] = '_';
    assert(run(q, 24) == 40 && frees == 4);
}

int main(void) {
    assert(kakushi_android_dns(0, question, 24, answer, 512, 20, -1) == -EINVAL);
    assert(kakushi_android_dns(net, question, 24, answer, 512, 0, -1) == -ETIMEDOUT);
    assert(!loads);
    // Give each platform its own pristine pthread_once state.
    pid_t child = fork();
    assert(child >= 0);
    if (!child) {
        api = 28;
        legacy();
        _exit(0);
    }
    api = 29;
    raw();
    int status;
    assert(waitpid(child, &status, 0) == child && WIFEXITED(status) && !WEXITSTATUS(status));
    puts("platform DNS mocks passed (API 28 and 29)");
}
