// llama.cpp behind four JNI entry points: load, generate, cancel, free.
//
// Everything here is deliberately blunt. There is no streaming, no session cache, no
// speculative decoding and no attempt to be a general-purpose binding. The app asks one
// question and renders one finished paragraph, and every feature not needed for that is a
// failure mode on a device nobody can attach a debugger to.
//
// Threading contract: `generate` is not reentrant and must be called from one thread at a
// time. LocalLlamaEngine enforces that on the Kotlin side with a single-permit lock rather
// than a mutex here, so a second caller gets a clear rejection instead of blocking a UI
// thread inside a native call.

#include <jni.h>
#include <android/log.h>

#include <atomic>
#include <cstring>
#include <string>
#include <vector>

#include "llama.h"

#define TAG "gzmslm"
#define LOGI(...) __android_log_print(ANDROID_LOG_INFO,  TAG, __VA_ARGS__)
#define LOGW(...) __android_log_print(ANDROID_LOG_WARN,  TAG, __VA_ARGS__)
#define LOGE(...) __android_log_print(ANDROID_LOG_ERROR, TAG, __VA_ARGS__)

namespace {

// Set from Kotlin to abort a generation in flight. A responder who navigates away from the
// panel should not leave four cores pinned finishing a paragraph nobody will read — which,
// on the battery this whole subsystem is gated by, is the difference that matters.
std::atomic<bool> g_cancel{false};

struct Session {
    llama_model   *model = nullptr;
    llama_context *ctx   = nullptr;
    int32_t        n_ctx = 0;
};

void throw_java(JNIEnv *env, const char *message) {
    jclass clazz = env->FindClass("java/io/IOException");
    if (clazz != nullptr) {
        env->ThrowNew(clazz, message);
    }
}

std::string jstring_to_utf8(JNIEnv *env, jstring value) {
    if (value == nullptr) return {};
    const char *chars = env->GetStringUTFChars(value, nullptr);
    std::string out = chars == nullptr ? std::string{} : std::string(chars);
    if (chars != nullptr) env->ReleaseStringUTFChars(value, chars);
    return out;
}

// llama_token_to_piece writes into a caller buffer and returns a negative required size when
// it does not fit. Multi-byte pieces and a first call that under-allocates are both ordinary,
// so the retry is the normal path rather than an error path.
std::string token_to_text(const llama_vocab *vocab, llama_token token) {
    std::vector<char> buf(64);
    int32_t written = llama_token_to_piece(vocab, token, buf.data(), (int32_t) buf.size(), 0, true);
    if (written < 0) {
        buf.resize(-written);
        written = llama_token_to_piece(vocab, token, buf.data(), (int32_t) buf.size(), 0, true);
        if (written < 0) return {};
    }
    return std::string(buf.data(), written);
}

std::vector<llama_token> tokenize(const llama_vocab *vocab, const std::string &text, bool add_special) {
    // Negative return is the required capacity. Ask once, size exactly, ask again.
    int32_t needed = -llama_tokenize(vocab, text.c_str(), (int32_t) text.size(), nullptr, 0, add_special, true);
    if (needed <= 0) return {};
    std::vector<llama_token> tokens(needed);
    int32_t got = llama_tokenize(vocab, text.c_str(), (int32_t) text.size(),
                                 tokens.data(), (int32_t) tokens.size(), add_special, true);
    if (got < 0) return {};
    tokens.resize(got);
    return tokens;
}

} // namespace

extern "C" {

JNIEXPORT jlong JNICALL
Java_org_groundzero_mesh_slm_LlamaNative_nativeLoad(
        JNIEnv *env, jobject /*self*/,
        jstring j_path, jint n_ctx, jint n_threads) {

    static std::atomic<bool> backend_started{false};
    if (!backend_started.exchange(true)) {
        llama_backend_init();
        // ggml is chatty at info level and this lands in an app log a responder may be asked
        // to read. Warnings and errors still come through.
        llama_log_set([](enum ggml_log_level level, const char *text, void * /*user*/) {
            if (level >= GGML_LOG_LEVEL_WARN) LOGW("%s", text);
        }, nullptr);
    }

    const std::string path = jstring_to_utf8(env, j_path);
    if (path.empty()) {
        throw_java(env, "no model path given");
        return 0;
    }

    llama_model_params mparams = llama_model_default_params();
    // No GPU layers: the CPU backend is the only one built. See CMakeLists.txt.
    mparams.n_gpu_layers = 0;
    // mmap, so the weights are paged in from the (uncompressed) file on demand and the
    // kernel can evict them under memory pressure instead of the app being killed. This is
    // the reason the model ships uncompressed in jniLibs rather than in assets.
    mparams.use_mmap  = true;
    mparams.use_mlock = false;

    llama_model *model = llama_model_load_from_file(path.c_str(), mparams);
    if (model == nullptr) {
        LOGE("could not load model at %s", path.c_str());
        throw_java(env, "model failed to load");
        return 0;
    }

    llama_context_params cparams = llama_context_default_params();
    cparams.n_ctx       = (uint32_t) (n_ctx > 0 ? n_ctx : 2048);
    cparams.n_batch     = 256;
    cparams.n_threads   = n_threads > 0 ? n_threads : 4;
    cparams.n_threads_batch = cparams.n_threads;

    llama_context *ctx = llama_init_from_model(model, cparams);
    if (ctx == nullptr) {
        llama_model_free(model);
        LOGE("could not create a context (n_ctx=%d)", (int) cparams.n_ctx);
        throw_java(env, "model loaded but no context could be created");
        return 0;
    }

    auto *session = new Session{model, ctx, (int32_t) cparams.n_ctx};
    LOGI("model up: n_ctx=%d threads=%d", (int) cparams.n_ctx, (int) cparams.n_threads);
    return reinterpret_cast<jlong>(session);
}

/**
 * Apply the model's own chat template to role/content pairs.
 *
 * Doing this natively rather than formatting the prompt in Kotlin matters: every instruct
 * model has its own control tokens, and a hand-built prompt that is close-but-wrong does not
 * fail — it produces a fluent answer that ignores the system message. On this board that
 * looks exactly like a model that decided to rank the casualties itself.
 */
JNIEXPORT jstring JNICALL
Java_org_groundzero_mesh_slm_LlamaNative_nativeApplyTemplate(
        JNIEnv *env, jobject /*self*/,
        jlong handle, jobjectArray j_roles, jobjectArray j_contents) {

    auto *session = reinterpret_cast<Session *>(handle);
    if (session == nullptr) {
        throw_java(env, "no model loaded");
        return nullptr;
    }

    const jsize count = env->GetArrayLength(j_roles);
    std::vector<std::string> roles, contents;
    roles.reserve(count);
    contents.reserve(count);
    for (jsize i = 0; i < count; i++) {
        roles.push_back(jstring_to_utf8(env, (jstring) env->GetObjectArrayElement(j_roles, i)));
        contents.push_back(jstring_to_utf8(env, (jstring) env->GetObjectArrayElement(j_contents, i)));
    }

    std::vector<llama_chat_message> messages;
    messages.reserve(count);
    for (jsize i = 0; i < count; i++) {
        messages.push_back({roles[i].c_str(), contents[i].c_str()});
    }

    const char *tmpl = llama_model_chat_template(session->model, nullptr);
    if (tmpl == nullptr) {
        // A GGUF with no embedded template. Rather than guess at one, say so: the caller
        // falls back to a plain concatenation and marks the answer accordingly.
        return nullptr;
    }

    std::vector<char> buf(8192);
    int32_t written = llama_chat_apply_template(tmpl, messages.data(), messages.size(), true,
                                                buf.data(), (int32_t) buf.size());
    if (written > (int32_t) buf.size()) {
        buf.resize(written);
        written = llama_chat_apply_template(tmpl, messages.data(), messages.size(), true,
                                            buf.data(), (int32_t) buf.size());
    }
    if (written < 0) {
        throw_java(env, "the model's chat template could not be applied");
        return nullptr;
    }
    return env->NewStringUTF(std::string(buf.data(), written).c_str());
}

JNIEXPORT jstring JNICALL
Java_org_groundzero_mesh_slm_LlamaNative_nativeGenerate(
        JNIEnv *env, jobject /*self*/,
        jlong handle, jstring j_prompt, jint max_tokens, jfloat temperature, jint seed) {

    auto *session = reinterpret_cast<Session *>(handle);
    if (session == nullptr) {
        throw_java(env, "no model loaded");
        return nullptr;
    }
    g_cancel.store(false);

    const llama_vocab *vocab = llama_model_get_vocab(session->model);
    const std::string prompt = jstring_to_utf8(env, j_prompt);

    std::vector<llama_token> tokens = tokenize(vocab, prompt, true);
    if (tokens.empty()) {
        throw_java(env, "the prompt tokenized to nothing");
        return nullptr;
    }
    // A prompt longer than the context is a caller bug, and truncating it silently would
    // drop the system message — the one part that must survive. Refuse instead; the advisor
    // has a defined fallback and the battery gate already shrinks the context deliberately.
    if ((int32_t) tokens.size() >= session->n_ctx) {
        throw_java(env, "prompt is longer than the context this run was given");
        return nullptr;
    }

    // Fresh KV cache per question. The board changes between questions, so carrying state
    // over would let a stale ranking leak into a new answer.
    llama_memory_clear(llama_get_memory(session->ctx), true);

    llama_sampler *chain = llama_sampler_chain_init(llama_sampler_chain_default_params());
    if (temperature <= 0.0f) {
        // Greedy. Deterministic, which is what this panel wants: two responders asking the
        // same question of the same board should not get different answers.
        llama_sampler_chain_add(chain, llama_sampler_init_greedy());
    } else {
        llama_sampler_chain_add(chain, llama_sampler_init_top_p(0.9f, 1));
        llama_sampler_chain_add(chain, llama_sampler_init_temp(temperature));
        llama_sampler_chain_add(chain, llama_sampler_init_dist((uint32_t) seed));
    }

    std::string out;
    bool failed = false;
    const char *failure = nullptr;

    if (llama_decode(session->ctx, llama_batch_get_one(tokens.data(), (int32_t) tokens.size())) != 0) {
        failed  = true;
        failure = "the prompt could not be evaluated";
    }

    int32_t used = (int32_t) tokens.size();
    for (int32_t i = 0; !failed && i < max_tokens; i++) {
        if (g_cancel.load()) break;

        const llama_token id = llama_sampler_sample(chain, session->ctx, -1);
        if (llama_vocab_is_eog(vocab, id)) break;

        out += token_to_text(vocab, id);

        if (++used >= session->n_ctx) break;

        llama_token one = id;
        if (llama_decode(session->ctx, llama_batch_get_one(&one, 1)) != 0) {
            failed  = true;
            failure = "generation stopped: the context could not be extended";
        }
    }

    llama_sampler_free(chain);

    if (failed) {
        throw_java(env, failure);
        return nullptr;
    }
    return env->NewStringUTF(out.c_str());
}

JNIEXPORT void JNICALL
Java_org_groundzero_mesh_slm_LlamaNative_nativeCancel(JNIEnv * /*env*/, jobject /*self*/) {
    g_cancel.store(true);
}

JNIEXPORT void JNICALL
Java_org_groundzero_mesh_slm_LlamaNative_nativeFree(JNIEnv * /*env*/, jobject /*self*/, jlong handle) {
    auto *session = reinterpret_cast<Session *>(handle);
    if (session == nullptr) return;
    if (session->ctx   != nullptr) llama_free(session->ctx);
    if (session->model != nullptr) llama_model_free(session->model);
    delete session;
}

} // extern "C"
