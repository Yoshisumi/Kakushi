//go:build cgo && (android || hostjni)

#include <jni.h>
#include <dlfcn.h>
#include <pthread.h>
#include <stdlib.h>
#include <string.h>
#include "_cgo_export.h"

// Loading a JNI runtime would start the engine. Look up the parser ABI on
// each library's own handle: both export the same symbol and may be in use
// concurrently (e.g. subscription validation during a settings change).
typedef int (*profile_check)(const void *, size_t, size_t);
static pthread_once_t concord_once = PTHREAD_ONCE_INIT;
static pthread_once_t kakusu_once = PTHREAD_ONCE_INIT;
static profile_check concord_check;
static profile_check kakusu_check;

static profile_check load_preflight(const char *library) {
    void *lib = dlopen(library, RTLD_NOW | RTLD_LOCAL);
    if (lib == NULL) return NULL;
    return (profile_check)dlsym(lib, "kakushi_check_profile");
}

static void load_concord(void) { concord_check = load_preflight("libconcord.so"); }
static void load_kakusu(void) { kakusu_check = load_preflight("libkakusu.so"); }

int check_converted(const void *data, size_t size, size_t additions, int kakusu) {
    if (kakusu) {
        if (pthread_once(&kakusu_once, load_kakusu) != 0 || kakusu_check == NULL) return -3;
        return kakusu_check(data, size, additions);
    }
    if (pthread_once(&concord_once, load_concord) != 0 || concord_check == NULL) return -3;
    return concord_check(data, size, additions);
}

// Use UTF-8 arrays, not modified UTF-8: names can contain supplementary
// characters. No app-supplied string goes through a logging API.
JNIEXPORT jbyteArray JNICALL
Java_app_yoshisumi_kakushi_ProfileBridge_call(JNIEnv *env, jobject self, jbyteArray request) {
    (void)self;
    if (request == NULL) return NULL;
    jsize size = (*env)->GetArrayLength(env, request);
    jbyte *data = (*env)->GetByteArrayElements(env, request, NULL);
    if (data == NULL) return NULL;
    char *answer = profileExchange(data, size);
    (*env)->ReleaseByteArrayElements(env, request, data, JNI_ABORT);
    if (answer == NULL) return NULL;
    jsize count = (jsize)strlen(answer);
    jbyteArray result = (*env)->NewByteArray(env, count);
    if (result != NULL) {
        (*env)->SetByteArrayRegion(env, result, 0, count, (const jbyte *)answer);
    }
    free(answer);
    return result;
}
