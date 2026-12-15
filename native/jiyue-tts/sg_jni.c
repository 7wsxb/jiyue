#include <jni.h>
#include "sg_internal.h"
#include "jiyue_tts.h"

typedef struct { JNIEnv *env; jobject sink; jmethodID method; } Callback;

static int forward(void *ctx, const int16_t *data, int count, int rate, int start, int end) {
    Callback *cb = ctx;
    JNIEnv *env = cb->env;
    if (rate != 16000) return 1;
    jshortArray pcm = (*env)->NewShortArray(env, count);
    if (!pcm) return 1;
    (*env)->SetShortArrayRegion(env, pcm, 0, count, data);
    jboolean keep = !(*env)->ExceptionCheck(env) &&
        (*env)->CallBooleanMethod(env, cb->sink, cb->method, pcm, start, end);
    (*env)->DeleteLocalRef(env, pcm);
    return (*env)->ExceptionCheck(env) || !keep;
}

JNIEXPORT jlong JNICALL Java_com_jiyue_reader_JiyueTts_open(
        JNIEnv *env, jclass cls, jint id, jobject buffer) {
    (void)cls;
    void *p = (*env)->GetDirectBufferAddress(env, buffer);
    jlong n = (*env)->GetDirectBufferCapacity(env, buffer);
    return (jlong)(intptr_t)jy_open(id, p, (size_t)n);
}

JNIEXPORT void JNICALL Java_com_jiyue_reader_JiyueTts_release(
        JNIEnv *env, jclass cls, jlong model) {
    (void)env;
    (void)cls;
    jy_close((JyModel *)(intptr_t)model);
}

JNIEXPORT jint JNICALL Java_com_jiyue_reader_JiyueTts_render(
        JNIEnv *env, jclass cls, jlong model, jbyteArray bytes, jfloat speed,
        jfloat volume, jobject sink) {
    (void)cls;
    jclass type = (*env)->GetObjectClass(env, sink);
    if (!type) return JY_INVALID;
    Callback cb = {env, sink, (*env)->GetMethodID(env, type, "onPcm", "([SII)Z")};
    if (!cb.method) return JY_INVALID;
    jsize n = (*env)->GetArrayLength(env, bytes);
    char *text = malloc((size_t)n + 1);
    if (!text) return JY_MEMORY;
    (*env)->GetByteArrayRegion(env, bytes, 0, n, (jbyte *)text);
    text[n] = 0;
    int rc = (*env)->ExceptionCheck(env) ? JY_INVALID :
        jy_synthesize((JyModel *)(intptr_t)model, text, speed, volume, forward, &cb);
    free(text);
    return rc;
}
