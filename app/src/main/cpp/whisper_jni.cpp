// JNI bridge for com.onyxnotes.transcribe.Whisper.
#include <jni.h>
#ifdef __ANDROID__
#include <android/log.h>
#else
#include <cstdio>
#define ANDROID_LOG_WARN 0
static int __android_log_write(int, const char *, const char *t) { return fputs(t, stderr); }
#endif
#include <string>
#include <thread>
#include "whisper.h"
#include "ggml-backend.h"

#define TAG "OnyxWhisper"

namespace {
struct Callbacks {
    JNIEnv *env;
    jobject listener;
    jmethodID progress;
    jmethodID cancelled;
};

void on_progress(whisper_context *, whisper_state *, int p, void *user) {
    auto *cb = static_cast<Callbacks *>(user);
    cb->env->CallVoidMethod(cb->listener, cb->progress, p);
}

bool on_abort(void *user) {
    auto *cb = static_cast<Callbacks *>(user);
    return cb->env->CallBooleanMethod(cb->listener, cb->cancelled);
}

void quiet_log(ggml_log_level level, const char *text, void *) {
    if (level >= GGML_LOG_LEVEL_WARN) __android_log_write(ANDROID_LOG_WARN, TAG, text);
}
}

extern "C" JNIEXPORT void JNICALL
Java_com_onyxnotes_transcribe_Whisper_nativeLoadBackends(JNIEnv *env, jclass, jstring dir) {
    whisper_log_set(quiet_log, nullptr);
    const char *d = env->GetStringUTFChars(dir, nullptr);
    ggml_backend_load_all_from_path(d);
    env->ReleaseStringUTFChars(dir, d);
}

extern "C" JNIEXPORT jstring JNICALL
Java_com_onyxnotes_transcribe_Whisper_nativeSystemInfo(JNIEnv *env, jclass) {
    std::string s = whisper_print_system_info();
    for (size_t i = 0; i < ggml_backend_dev_count(); i++) {
        s += " | ";
        s += ggml_backend_dev_description(ggml_backend_dev_get(i));
    }
    return env->NewStringUTF(s.c_str());
}

extern "C" JNIEXPORT jlong JNICALL
Java_com_onyxnotes_transcribe_Whisper_nativeInit(JNIEnv *env, jclass, jstring path) {
    const char *p = env->GetStringUTFChars(path, nullptr);
    whisper_context_params cp = whisper_context_default_params();
    cp.use_gpu = false;
    whisper_context *ctx = whisper_init_from_file_with_params(p, cp);
    env->ReleaseStringUTFChars(path, p);
    return reinterpret_cast<jlong>(ctx);
}

extern "C" JNIEXPORT void JNICALL
Java_com_onyxnotes_transcribe_Whisper_nativeFree(JNIEnv *, jclass, jlong ctx) {
    if (ctx) whisper_free(reinterpret_cast<whisper_context *>(ctx));
}

/**
 * Transcribes 16 kHz mono samples. Returns UTF-8 "t0\tt1\ttext\n" lines (times in ms), or null
 * if cancelled or failed.
 */
extern "C" JNIEXPORT jbyteArray JNICALL
Java_com_onyxnotes_transcribe_Whisper_nativeTranscribe(JNIEnv *env, jclass, jlong handle, jfloatArray samples,
                                                       jint threads, jstring prompt, jobject listener) {
    auto *ctx = reinterpret_cast<whisper_context *>(handle);
    jclass lc = env->GetObjectClass(listener);
    Callbacks cb{env, listener, env->GetMethodID(lc, "onProgress", "(I)V"), env->GetMethodID(lc, "isCancelled", "()Z")};

    whisper_full_params wp = whisper_full_default_params(WHISPER_SAMPLING_GREEDY);
    wp.n_threads = threads;
    wp.language = "en";
    wp.translate = false;
    wp.print_progress = false;
    wp.print_realtime = false;
    wp.print_special = false;
    wp.print_timestamps = false;
    wp.suppress_blank = true;
    wp.no_context = false;
    wp.progress_callback = on_progress;
    wp.progress_callback_user_data = &cb;
    wp.abort_callback = on_abort;
    wp.abort_callback_user_data = &cb;
    const char *pr = prompt ? env->GetStringUTFChars(prompt, nullptr) : nullptr;
    if (pr && *pr) wp.initial_prompt = pr;

    jsize n = env->GetArrayLength(samples);
    jfloat *data = env->GetFloatArrayElements(samples, nullptr);
    int rc = whisper_full(ctx, wp, data, n);
    env->ReleaseFloatArrayElements(samples, data, JNI_ABORT);
    if (pr) env->ReleaseStringUTFChars(prompt, pr);
    if (rc != 0 || env->CallBooleanMethod(listener, cb.cancelled)) return nullptr;

    std::string out;
    int segs = whisper_full_n_segments(ctx);
    for (int i = 0; i < segs; i++) {
        // whisper times are in 10 ms units
        out += std::to_string(whisper_full_get_segment_t0(ctx, i) * 10);
        out += '\t';
        out += std::to_string(whisper_full_get_segment_t1(ctx, i) * 10);
        out += '\t';
        std::string t = whisper_full_get_segment_text(ctx, i);
        for (char &c : t) if (c == '\n' || c == '\t') c = ' ';
        out += t;
        out += '\n';
    }
    jbyteArray arr = env->NewByteArray((jsize) out.size());
    env->SetByteArrayRegion(arr, 0, (jsize) out.size(), reinterpret_cast<const jbyte *>(out.data()));
    return arr;
}
