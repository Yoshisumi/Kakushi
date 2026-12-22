//go:build cgo && (android || hostjni)

#include <jni.h>
#include <dlfcn.h>
#include <pthread.h>
#include <stdlib.h>
#include <string.h>
#include "_cgo_export.h"

// Load the parser ABI, not libcore_jni: its JNI_OnLoad starts the runtime.
// Android resolves this fixed name in the app's native library namespace.
static pthread_once_t checked = PTHREAD_ONCE_INIT;
static int (*preflight)(const void *, size_t, size_t);

static void load_preflight(void) {
    void *lib = dlopen("libconcord.so", RTLD_NOW | RTLD_LOCAL);
    if (lib != NULL) preflight = dlsym(lib, "kakushi_check_profile");
}

int check_converted(const void *data, size_t size, size_t additions) {
    if (pthread_once(&checked, load_preflight) != 0 || preflight == NULL) return -3;
    return preflight(data, size, additions);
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
