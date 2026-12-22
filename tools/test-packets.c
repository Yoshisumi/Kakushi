// Linux-only JNI fixture: a pair of private datagram sockets stands in for
// Android's packet-oriented TUN descriptor. No privileges or route changes.
#include <jni.h>
#include <poll.h>
#include <stdint.h>
#include <sys/socket.h>
#include <unistd.h>

JNIEXPORT jlong JNICALL
Java_app_yoshisumi_kakushi_TestPackets_pair(JNIEnv *env, jobject self) {
    int fd[2];
    if (socketpair(AF_UNIX, SOCK_DGRAM | SOCK_CLOEXEC | SOCK_NONBLOCK, 0, fd) < 0) return -1;
    return ((jlong)fd[0] << 32) | (uint32_t)fd[1];
}

JNIEXPORT jint JNICALL
Java_app_yoshisumi_kakushi_TestPackets_send(JNIEnv *env, jobject self, jint fd, jbyteArray bytes) {
    jbyte buf[2048];
    jsize n = (*env)->GetArrayLength(env, bytes);
    if (n < 1 || n > (jsize)sizeof(buf)) return -1;
    (*env)->GetByteArrayRegion(env, bytes, 0, n, buf);
    return send(fd, buf, n, MSG_NOSIGNAL);
}

JNIEXPORT jbyteArray JNICALL
Java_app_yoshisumi_kakushi_TestPackets_receive(JNIEnv *env, jobject self, jint fd) {
    struct pollfd p = { .fd = fd, .events = POLLIN };
    jbyte buf[2048];
    if (poll(&p, 1, 6000) != 1) return NULL;
    ssize_t n = recv(fd, buf, sizeof(buf), 0);
    if (n <= 0) return NULL;
    jbyteArray result = (*env)->NewByteArray(env, n);
    if (result) (*env)->SetByteArrayRegion(env, result, 0, n, buf);
    return result;
}

JNIEXPORT void JNICALL
Java_app_yoshisumi_kakushi_TestPackets_close(JNIEnv *env, jobject self, jint fd) {
    close(fd);
}
