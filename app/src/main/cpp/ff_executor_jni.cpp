// JNI face of the engine for dev.zenithblue.freefall.exec.LlamaNative. One engine per
// process: the executor process holds one model. Text crosses as UTF-8 bytes, because JNI's
// own strings are "modified UTF-8" and break on emoji.
#include <jni.h>

#include <cstdio>
#include <string>
#include <vector>

#include "ff_engine.h"

namespace {

ff::Engine g_engine;

std::string from_bytes(JNIEnv * env, jbyteArray arr) {
    if (arr == nullptr) return "";
    const jsize n = env->GetArrayLength(arr);
    std::string s(static_cast<size_t>(n), '\0');
    if (n > 0) env->GetByteArrayRegion(arr, 0, n, reinterpret_cast<jbyte *>(&s[0]));
    return s;
}

jbyteArray to_bytes(JNIEnv * env, const std::string & s) {
    jbyteArray arr = env->NewByteArray(static_cast<jsize>(s.size()));
    if (arr != nullptr && !s.empty()) {
        env->SetByteArrayRegion(arr, 0, static_cast<jsize>(s.size()), reinterpret_cast<const jbyte *>(s.data()));
    }
    return arr;
}

}  // namespace

extern "C" {

JNIEXPORT void JNICALL
Java_dev_zenithblue_freefall_exec_LlamaNative_init(JNIEnv * env, jobject, jbyteArray backendDir) {
    const std::string dir = from_bytes(env, backendDir);
    ff::Engine::init(dir.empty() ? nullptr : dir.c_str());
}

JNIEXPORT jboolean JNICALL
Java_dev_zenithblue_freefall_exec_LlamaNative_pin(JNIEnv * env, jobject, jintArray cpus) {
    std::vector<int> list;
    if (cpus != nullptr) {
        const jsize n = env->GetArrayLength(cpus);
        std::vector<jint> tmp(static_cast<size_t>(n));
        if (n > 0) env->GetIntArrayRegion(cpus, 0, n, tmp.data());
        list.assign(tmp.begin(), tmp.end());
    }
    return ff::Engine::pin(list) ? JNI_TRUE : JNI_FALSE;
}

JNIEXPORT jint JNICALL
Java_dev_zenithblue_freefall_exec_LlamaNative_tokens(JNIEnv * env, jobject, jbyteArray text) {
    return g_engine.count_tokens(from_bytes(env, text));
}

JNIEXPORT void JNICALL
Java_dev_zenithblue_freefall_exec_LlamaNative_setThreads(JNIEnv *, jobject, jint nThreads) {
    g_engine.set_threads(nThreads);
}

// Returns "" or what went wrong, as UTF-8.
JNIEXPORT jbyteArray JNICALL
Java_dev_zenithblue_freefall_exec_LlamaNative_load(JNIEnv * env, jobject, jbyteArray path, jint nCtx, jint nThreads, jint nBatch) {
    return to_bytes(env, g_engine.load(from_bytes(env, path), nCtx, nThreads, nBatch));
}

// stable: byte lengths of beginnings of the prompt that the next prompts will share (ff_engine.h).
// Returns one header line, "code prompt cached generated tokenize_us prefill_us generate_us checkpoints",
// a newline, then the answer (or the error text) as UTF-8.
JNIEXPORT jbyteArray JNICALL
Java_dev_zenithblue_freefall_exec_LlamaNative_run(JNIEnv * env, jobject, jbyteArray prompt, jint maxTokens, jintArray stable) {
    std::vector<size_t> marks;
    if (stable != nullptr) {
        const jsize n = env->GetArrayLength(stable);
        std::vector<jint> tmp(static_cast<size_t>(n));
        if (n > 0) env->GetIntArrayRegion(stable, 0, n, tmp.data());
        for (jint v : tmp) {
            if (v > 0) marks.push_back(static_cast<size_t>(v));
        }
    }
    const ff::Result r = g_engine.run(from_bytes(env, prompt), maxTokens, marks);
    char head[192];
    snprintf(head, sizeof(head), "%d %d %d %d %lld %lld %lld %d\n", r.code, r.prompt_tokens, r.cached_tokens, r.generated_tokens,
             static_cast<long long>(r.tokenize_us), static_cast<long long>(r.prefill_us), static_cast<long long>(r.generate_us),
             r.checkpoints);
    return to_bytes(env, std::string(head) + r.text);
}

JNIEXPORT void JNICALL
Java_dev_zenithblue_freefall_exec_LlamaNative_cancel(JNIEnv *, jobject) { g_engine.cancel(); }

JNIEXPORT void JNICALL
Java_dev_zenithblue_freefall_exec_LlamaNative_unload(JNIEnv *, jobject) { g_engine.unload(); }

JNIEXPORT jbyteArray JNICALL
Java_dev_zenithblue_freefall_exec_LlamaNative_describe(JNIEnv * env, jobject) { return to_bytes(env, g_engine.describe()); }

}  // extern "C"
