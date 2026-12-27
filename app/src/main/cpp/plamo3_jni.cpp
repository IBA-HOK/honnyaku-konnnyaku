/*
 * JNI bridge for the embedded PLaMo 3 Translate engine.
 *
 * Only the translation entry points needed by the keyboard are exposed here.
 * The Kotlin side owns serialization and lifecycle; this file keeps the JNI
 * surface small and converts between Java UTF-16 and the standard UTF-8 that
 * the engine tokenizer expects (JNI's *UTFChars helpers use Modified UTF-8).
 *
 * Engine handles and cancellation tokens are referenced by numeric IDs in a
 * small registry so they can be released from any thread without risking a
 * use-after-free when a queued translation is cancelled.
 */
#include <jni.h>
#include <stdint.h>
#include <string.h>

#include <atomic>
#include <memory>
#include <mutex>
#include <string>
#include <unordered_map>
#include <vector>

#include "plamo3_nano.h"

#if defined(__aarch64__) && defined(__linux__)
#include <asm/hwcap.h>
#include <sys/auxv.h>
#endif

namespace {

static void append_utf8(std::string& out, uint32_t cp) {
    if (cp <= 0x7Fu) {
        out.push_back((char)cp);
    } else if (cp <= 0x7FFu) {
        out.push_back((char)(0xC0u | (cp >> 6)));
        out.push_back((char)(0x80u | (cp & 0x3Fu)));
    } else if (cp <= 0xFFFFu) {
        out.push_back((char)(0xE0u | (cp >> 12)));
        out.push_back((char)(0x80u | ((cp >> 6) & 0x3Fu)));
        out.push_back((char)(0x80u | (cp & 0x3Fu)));
    } else {
        out.push_back((char)(0xF0u | (cp >> 18)));
        out.push_back((char)(0x80u | ((cp >> 12) & 0x3Fu)));
        out.push_back((char)(0x80u | ((cp >> 6) & 0x3Fu)));
        out.push_back((char)(0x80u | (cp & 0x3Fu)));
    }
}

static std::string utf16_to_utf8(const jchar* chars, size_t len) {
    std::string out;
    out.reserve(len * 3u);
    for (size_t i = 0; i < len; ++i) {
        uint32_t cp = chars[i];
        if (cp >= 0xD800u && cp <= 0xDBFFu) {
            if (i + 1u < len) {
                const uint32_t low = chars[i + 1u];
                if (low >= 0xDC00u && low <= 0xDFFFu) {
                    cp = 0x10000u + ((cp - 0xD800u) << 10) + (low - 0xDC00u);
                    ++i;
                } else {
                    cp = 0xFFFDu;
                }
            } else {
                cp = 0xFFFDu;
            }
        } else if (cp >= 0xDC00u && cp <= 0xDFFFu) {
            cp = 0xFFFDu;
        }
        append_utf8(out, cp);
    }
    return out;
}

static std::string jstring_to_utf8(JNIEnv* env, jstring value) {
    if (!value) return {};
    const jsize len = env->GetStringLength(value);
    if (len <= 0) return {};
    const jchar* chars = env->GetStringChars(value, nullptr);
    if (!chars) return {};
    std::string out = utf16_to_utf8(chars, (size_t)len);
    env->ReleaseStringChars(value, chars);
    return out;
}

static jstring utf8_to_jstring(JNIEnv* env, const std::string& value) {
    std::vector<jchar> utf16;
    utf16.reserve(value.size());
    for (size_t i = 0; i < value.size();) {
        const uint8_t b0 = (uint8_t)value[i];
        uint32_t cp = 0;
        size_t extra = 0;
        if (b0 < 0x80u) {
            cp = b0;
        } else if ((b0 & 0xE0u) == 0xC0u) {
            cp = b0 & 0x1Fu;
            extra = 1;
        } else if ((b0 & 0xF0u) == 0xE0u) {
            cp = b0 & 0x0Fu;
            extra = 2;
        } else if ((b0 & 0xF8u) == 0xF0u) {
            cp = b0 & 0x07u;
            extra = 3;
        } else {
            utf16.push_back((jchar)0xFFFD);
            ++i;
            continue;
        }
        if (i + extra >= value.size()) {
            utf16.push_back((jchar)0xFFFD);
            ++i;
            continue;
        }
        bool valid = true;
        for (size_t k = 1; k <= extra; ++k) {
            const uint8_t bx = (uint8_t)value[i + k];
            if ((bx & 0xC0u) != 0x80u) {
                valid = false;
                break;
            }
            cp = (cp << 6) | (bx & 0x3Fu);
        }
        if (!valid ||
            (extra == 1 && cp < 0x80u) ||
            (extra == 2 && cp < 0x800u) ||
            (extra == 3 && cp < 0x10000u) ||
            (cp >= 0xD800u && cp <= 0xDFFFu) ||
            cp > 0x10FFFFu) {
            utf16.push_back((jchar)0xFFFD);
            ++i;
            continue;
        }
        if (cp <= 0xFFFFu) {
            utf16.push_back((jchar)cp);
        } else {
            cp -= 0x10000u;
            utf16.push_back((jchar)(0xD800u + (cp >> 10)));
            utf16.push_back((jchar)(0xDC00u + (cp & 0x3FFu)));
        }
        i += extra + 1u;
    }
    return env->NewString(utf16.data(), (jsize)utf16.size());
}

struct EngineHandle {
    std::shared_ptr<Plamo3Ctx> ctx;
};

struct CancelToken {
    std::atomic<bool> cancelled{false};
};

std::mutex g_registry_mutex;
std::unordered_map<jlong, std::shared_ptr<EngineHandle>> g_handles;
std::unordered_map<jlong, std::shared_ptr<CancelToken>> g_cancel_tokens;
std::atomic<jlong> g_next_id{1};

static jlong next_registry_id() {
    jlong id = g_next_id.fetch_add(1, std::memory_order_relaxed);
    if (id <= 0) {
        // Practically unreachable, but never hand out 0 (the "no handle" value).
        g_next_id.store(2, std::memory_order_relaxed);
        id = 1;
    }
    return id;
}

static std::shared_ptr<EngineHandle> find_handle(jlong id) {
    if (id <= 0) return nullptr;
    std::lock_guard<std::mutex> lock(g_registry_mutex);
    auto it = g_handles.find(id);
    return it == g_handles.end() ? nullptr : it->second;
}

static std::shared_ptr<CancelToken> find_cancel_token(jlong id) {
    if (id <= 0) return nullptr;
    std::lock_guard<std::mutex> lock(g_registry_mutex);
    auto it = g_cancel_tokens.find(id);
    return it == g_cancel_tokens.end() ? nullptr : it->second;
}

struct CollectCtx {
    std::string* out;
    std::shared_ptr<CancelToken> token;
};

struct ConversionProgressCtx {
    JNIEnv* env;
    jobject listener;
    jmethodID onProgress;
};

static void conversion_progress(int percent, const char* message, void* user_data) {
    auto* ctx = static_cast<ConversionProgressCtx*>(user_data);
    if (!ctx || !ctx->env || !ctx->listener || !ctx->onProgress) return;
    if (ctx->env->ExceptionCheck()) return;
    jstring text = ctx->env->NewStringUTF(message ? message : "");
    if (!text) return;
    ctx->env->CallVoidMethod(ctx->listener, ctx->onProgress, (jint)percent, text);
    ctx->env->DeleteLocalRef(text);
    if (ctx->env->ExceptionCheck()) ctx->env->ExceptionClear();
}

static int collect_token(const char* piece, void* user_data) {
    auto* cc = static_cast<CollectCtx*>(user_data);
    if (!cc) return 0;
    if (cc->token && cc->token->cancelled.load(std::memory_order_relaxed)) return 1;
    if (cc->out && piece) cc->out->append(piece);
    return 0;
}

} // namespace

extern "C" {

JNIEXPORT jlong JNICALL
Java_com_kazumaproject_markdownhelperkeyboard_translation_MicroPlamo_nativeCreateCancelToken(
    JNIEnv*, jobject
) {
    auto token = std::make_shared<CancelToken>();
    const jlong id = next_registry_id();
    std::lock_guard<std::mutex> lock(g_registry_mutex);
    g_cancel_tokens.emplace(id, std::move(token));
    return id;
}

JNIEXPORT void JNICALL
Java_com_kazumaproject_markdownhelperkeyboard_translation_MicroPlamo_nativeCancelToken(
    JNIEnv*, jobject, jlong token_id
) {
    auto token = find_cancel_token(token_id);
    if (token) token->cancelled.store(true, std::memory_order_relaxed);
}

JNIEXPORT void JNICALL
Java_com_kazumaproject_markdownhelperkeyboard_translation_MicroPlamo_nativeReleaseCancelToken(
    JNIEnv*, jobject, jlong token_id
) {
    std::shared_ptr<CancelToken> token;
    {
        std::lock_guard<std::mutex> lock(g_registry_mutex);
        auto it = g_cancel_tokens.find(token_id);
        if (it == g_cancel_tokens.end()) return;
        token = std::move(it->second);
        g_cancel_tokens.erase(it);
    }
    // Shared references held by a running nativeTranslate keep the token alive
    // until that call returns.
}

JNIEXPORT jlong JNICALL
Java_com_kazumaproject_markdownhelperkeyboard_translation_MicroPlamo_nativeOpen(
    JNIEnv* env, jobject, jstring jpath, jint max_ctx, jint n_threads
) {
    if (!jpath) return 0;
    const char* path = env->GetStringUTFChars(jpath, nullptr);
    if (!path) return 0;
    Plamo3Ctx* raw = plamo3_open(path, (int)max_ctx, (int)n_threads);
    env->ReleaseStringUTFChars(jpath, path);
    if (!raw) return 0;

    auto handle = std::make_shared<EngineHandle>();
    handle->ctx = std::shared_ptr<Plamo3Ctx>(raw, [](Plamo3Ctx* ctx) {
        if (ctx) plamo3_close(ctx);
    });
    const jlong id = next_registry_id();
    {
        std::lock_guard<std::mutex> lock(g_registry_mutex);
        g_handles.emplace(id, std::move(handle));
    }
    return id;
}

JNIEXPORT void JNICALL
Java_com_kazumaproject_markdownhelperkeyboard_translation_MicroPlamo_nativeClose(
    JNIEnv*, jobject, jlong handle_id
) {
    std::shared_ptr<EngineHandle> handle;
    {
        std::lock_guard<std::mutex> lock(g_registry_mutex);
        auto it = g_handles.find(handle_id);
        if (it == g_handles.end()) return;
        handle = std::move(it->second);
        g_handles.erase(it);
    }
    // If a nativeTranslate copy is still running, its shared_ptr keeps the
    // context (and mmap) alive until it returns.
}

JNIEXPORT jstring JNICALL
Java_com_kazumaproject_markdownhelperkeyboard_translation_MicroPlamo_nativeTranslate(
    JNIEnv* env, jobject, jlong handle_id, jlong cancel_token_id,
    jstring jtext, jint max_new_tokens
) {
    auto handle = find_handle(handle_id);
    auto token = find_cancel_token(cancel_token_id);
    if (!handle || !handle->ctx || !token || !jtext) return nullptr;
    if (token->cancelled.load(std::memory_order_relaxed)) return nullptr;

    const std::string input = jstring_to_utf8(env, jtext);
    std::string output;
    output.reserve(256);
    CollectCtx collect{&output, token};
    const int rc = plamo3_translate(
        handle->ctx.get(),
        input.c_str(),
        "ja",
        "en",
        nullptr,
        (int)max_new_tokens,
        collect_token,
        &collect,
        nullptr,
        0,
        nullptr
    );
    if (rc < 0) return nullptr;
    if (token->cancelled.load(std::memory_order_relaxed)) return nullptr;
    return utf8_to_jstring(env, output);
}

JNIEXPORT jboolean JNICALL
Java_com_kazumaproject_markdownhelperkeyboard_translation_MicroPlamo_nativeIsCpuSupported(
    JNIEnv*, jobject
) {
#if defined(__aarch64__) && defined(__linux__)
    const unsigned long hwcap = getauxval(AT_HWCAP);
    const unsigned long required = HWCAP_ASIMDDP | HWCAP_FPHP | HWCAP_ASIMDHP;
    return (hwcap & required) == required ? JNI_TRUE : JNI_FALSE;
#else
    // arm64-v8a is feature-gated above; the x86_64 emulator fallback builds
    // without the ARM ISA flags and uses the portable scalar/SSE path.
    return JNI_TRUE;
#endif
}

JNIEXPORT jint JNICALL
Java_com_kazumaproject_markdownhelperkeyboard_translation_P3QConverter_nativeConvertSafetensors(
    JNIEnv* env, jobject,
    jstring jsafetensors, jstring jtokenizer, jstring jconfig, jstring joutput,
    jobject listener
) {
    if (!jsafetensors || !jtokenizer || !jconfig || !joutput) return -1;
    const char* safetensors = env->GetStringUTFChars(jsafetensors, nullptr);
    const char* tokenizer = env->GetStringUTFChars(jtokenizer, nullptr);
    const char* config = env->GetStringUTFChars(jconfig, nullptr);
    const char* output = env->GetStringUTFChars(joutput, nullptr);
    if (!safetensors || !tokenizer || !config || !output) {
        if (safetensors) env->ReleaseStringUTFChars(jsafetensors, safetensors);
        if (tokenizer) env->ReleaseStringUTFChars(jtokenizer, tokenizer);
        if (config) env->ReleaseStringUTFChars(jconfig, config);
        if (output) env->ReleaseStringUTFChars(joutput, output);
        return -1;
    }

    ConversionProgressCtx progress{env, listener, nullptr};
    if (listener) {
        jclass listenerClass = env->GetObjectClass(listener);
        if (listenerClass) {
            progress.onProgress = env->GetMethodID(listenerClass, "onProgress", "(ILjava/lang/String;)V");
            env->DeleteLocalRef(listenerClass);
        }
    }
    const int result = plamo3_convert_safetensors(
        safetensors,
        tokenizer,
        config,
        output,
        listener ? conversion_progress : nullptr,
        &progress
    );
    env->ReleaseStringUTFChars(jsafetensors, safetensors);
    env->ReleaseStringUTFChars(jtokenizer, tokenizer);
    env->ReleaseStringUTFChars(jconfig, config);
    env->ReleaseStringUTFChars(joutput, output);
    return (jint)result;
}

JNIEXPORT jboolean JNICALL
Java_com_kazumaproject_markdownhelperkeyboard_translation_P3QConverter_nativeIsCpuSupported(
    JNIEnv*, jobject
) {
#if defined(__aarch64__) && defined(__linux__)
    const unsigned long hwcap = getauxval(AT_HWCAP);
    const unsigned long required = HWCAP_ASIMDDP | HWCAP_FPHP | HWCAP_ASIMDHP;
    return (hwcap & required) == required ? JNI_TRUE : JNI_FALSE;
#else
    return JNI_TRUE;
#endif
}

} // extern "C"
