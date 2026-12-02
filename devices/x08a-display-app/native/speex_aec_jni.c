#include <jni.h>
#include <stdint.h>
#include <stdlib.h>
#include <string.h>
#include <android/log.h>
#include "speex/speex_echo.h"
#include "speex/speex_preprocess.h"

#define LOG_TAG "AuraSpeexAEC"
#define LOGI(...) __android_log_print(ANDROID_LOG_INFO, LOG_TAG, __VA_ARGS__)
#define LOGE(...) __android_log_print(ANDROID_LOG_ERROR, LOG_TAG, __VA_ARGS__)

typedef struct {
    SpeexEchoState *echo;
    SpeexPreprocessState *prep;
    int frame_size;
} AecHandle;

JNIEXPORT jlong JNICALL
Java_com_auragrid_x08a_SpeexAec_nativeCreate(
        JNIEnv *env,
        jobject thiz,
        jint frameSize,
        jint filterLength,
        jint sampleRate) {
    (void)env;
    (void)thiz;

    AecHandle *h = (AecHandle *)calloc(1, sizeof(AecHandle));
    if (!h) {
        LOGE("calloc AecHandle failed");
        return 0;
    }
    h->frame_size = (int)frameSize;
    h->echo = speex_echo_state_init((int)frameSize, (int)filterLength);
    h->prep = speex_preprocess_state_init((int)frameSize, (int)sampleRate);
    if (!h->echo || !h->prep) {
        LOGE("speex_echo_state_init or speex_preprocess_state_init failed");
        if (h->prep) speex_preprocess_state_destroy(h->prep);
        if (h->echo) speex_echo_state_destroy(h->echo);
        free(h);
        return 0;
    }

    spx_int32_t sr = (spx_int32_t)sampleRate;
    speex_echo_ctl(h->echo, SPEEX_ECHO_SET_SAMPLING_RATE, &sr);
    speex_preprocess_ctl(h->prep, SPEEX_PREPROCESS_SET_ECHO_STATE, h->echo);

    spx_int32_t denoise = 1;
    spx_int32_t noise_suppress = -18;
    spx_int32_t echo_suppress = -45;
    spx_int32_t echo_suppress_active = -15;
    speex_preprocess_ctl(h->prep, SPEEX_PREPROCESS_SET_DENOISE, &denoise);
    speex_preprocess_ctl(h->prep, SPEEX_PREPROCESS_SET_NOISE_SUPPRESS, &noise_suppress);
    speex_preprocess_ctl(h->prep, SPEEX_PREPROCESS_SET_ECHO_SUPPRESS, &echo_suppress);
    speex_preprocess_ctl(h->prep, SPEEX_PREPROCESS_SET_ECHO_SUPPRESS_ACTIVE, &echo_suppress_active);

    LOGI("SpeexAec created: frame=%d filter=%d sr=%d", (int)frameSize, (int)filterLength, (int)sampleRate);
    return (jlong)(intptr_t)h;
}

JNIEXPORT void JNICALL
Java_com_auragrid_x08a_SpeexAec_nativeProcess(
        JNIEnv *env,
        jobject thiz,
        jlong handle,
        jshortArray micArr,
        jshortArray refArr,
        jshortArray outArr,
        jint len) {
    (void)thiz;
    AecHandle *h = (AecHandle *)(intptr_t)handle;
    if (!h || !h->echo || !h->prep || len <= 0) return;

    jshort *mic = (*env)->GetShortArrayElements(env, micArr, NULL);
    jshort *ref = (*env)->GetShortArrayElements(env, refArr, NULL);
    jshort *out = (*env)->GetShortArrayElements(env, outArr, NULL);
    if (!mic || !ref || !out) {
        if (mic) (*env)->ReleaseShortArrayElements(env, micArr, mic, JNI_ABORT);
        if (ref) (*env)->ReleaseShortArrayElements(env, refArr, ref, JNI_ABORT);
        if (out) (*env)->ReleaseShortArrayElements(env, outArr, out, JNI_ABORT);
        return;
    }

    int fs = h->frame_size;
    int offset = 0;
    while (offset + fs <= (int)len) {
        speex_echo_cancellation(
            h->echo,
            (const spx_int16_t *)(mic + offset),
            (const spx_int16_t *)(ref + offset),
            (spx_int16_t *)(out + offset)
        );
        speex_preprocess_run(h->prep, (spx_int16_t *)(out + offset));
        offset += fs;
    }
    if (offset < (int)len) {
        memcpy(out + offset, mic + offset, (size_t)((int)len - offset) * sizeof(jshort));
    }

    (*env)->ReleaseShortArrayElements(env, micArr, mic, JNI_ABORT);
    (*env)->ReleaseShortArrayElements(env, refArr, ref, JNI_ABORT);
    (*env)->ReleaseShortArrayElements(env, outArr, out, 0);
}

JNIEXPORT void JNICALL
Java_com_auragrid_x08a_SpeexAec_nativeReset(
        JNIEnv *env,
        jobject thiz,
        jlong handle) {
    (void)env;
    (void)thiz;
    AecHandle *h = (AecHandle *)(intptr_t)handle;
    if (h && h->echo) {
        speex_echo_state_reset(h->echo);
    }
}

JNIEXPORT void JNICALL
Java_com_auragrid_x08a_SpeexAec_nativeDestroy(
        JNIEnv *env,
        jobject thiz,
        jlong handle) {
    (void)env;
    (void)thiz;
    AecHandle *h = (AecHandle *)(intptr_t)handle;
    if (!h) return;
    if (h->prep) {
        speex_preprocess_state_destroy(h->prep);
        h->prep = NULL;
    }
    if (h->echo) {
        speex_echo_state_destroy(h->echo);
        h->echo = NULL;
    }
    free(h);
    LOGI("SpeexAec destroyed");
}
