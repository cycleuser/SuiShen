// SuiShen - JNI bridge to llama.cpp.
//
// Design notes
// ------------
// * One Engine per loaded GGUF. The engine keeps the KV cache alive between
//   turns: generate() receives the *whole* formatted prompt and decodes only the
//   part that is not already cached, so multi-turn chat does not re-process the
//   conversation every time.
// * Generation happens on the calling (Kotlin coroutine) thread. Cancellation is
//   a lock-free atomic flag so it works from another thread immediately.
// * The sampler chain is rebuilt for every turn, which is what makes a grammar
//   sampler safe to attach (its state is per-turn).
// * Errors are reported as Java exceptions; a context overflow is signalled with
//   the message prefix "context_overflow" so the Kotlin side can trim history
//   and retry instead of crashing the app.

#include <jni.h>

#include <android/log.h>

#include <algorithm>
#include <atomic>
#include <chrono>
#include <cstdio>
#include <cstring>
#include <unistd.h>
#include <mutex>
#include <string>
#include <vector>

#include <sched.h>
#include <sys/syscall.h>

#include "ggml-cpu.h"
#include "llama.h"
#include "mtmd.h"
#include "mtmd-helper.h"

#define TAG "SuiShenNative"
#define LOGI(...) __android_log_print(ANDROID_LOG_INFO, TAG, __VA_ARGS__)
#define LOGW(...) __android_log_print(ANDROID_LOG_WARN, TAG, __VA_ARGS__)
#define LOGE(...) __android_log_print(ANDROID_LOG_ERROR, TAG, __VA_ARGS__)

namespace {

int64_t now_ms() {
    return std::chrono::duration_cast<std::chrono::milliseconds>(
                   std::chrono::steady_clock::now().time_since_epoch())
            .count();
}

constexpr const char * kContextOverflow = "context_overflow";

// ---------------------------------------------------------------------------
// The agent wire format, enforced by the sampler.
//
// Everything any model has to produce is one JSON object with `thought` first
// and then either `final` (an answer for the user) or `tool` + `args`. Keeping
// the key order fixed removes an entire class of failure for small models and
// makes the Kotlin parser trivial.
// ---------------------------------------------------------------------------
constexpr const char * kAgentGrammar = R"GBNF(
root   ::= "{" ws "\"thought\"" ws ":" ws string ( ws "," ws "\"final\"" ws ":" ws string | ws "," ws "\"tool\"" ws ":" ws string ws "," ws "\"args\"" ws ":" ws value ) ws "}" ws

value  ::= object | array | string | number | ("true" | "false" | "null") ws

object ::=
  "{" ws (
            string ":" ws value
    ("," ws string ":" ws value)*
  )? "}" ws

array  ::=
  "[" ws (
            value
    ("," ws value)*
  )? "]" ws

string ::=
  "\"" (
    [^"\\\x7F\x00-\x1F] |
    "\\" (["\\bfnrt] | "u" [0-9a-fA-F]{4})
  )* "\"" ws

number ::= ("-"? ([0-9] | [1-9] [0-9]{0,15})) ("." [0-9]+)? ([eE] [-+]? [0-9] [1-9]{0,15})? ws

ws ::= | " " | "\n" [ \t]{0,20}
)GBNF";

// How many candidates the grammar sampler is allowed to inspect per token.
//
// The grammar walks every candidate it is handed, so it must never see the
// whole vocabulary: that is a 65k-token scan per generated token and it pins
// every model at well under one token per second. 256 is wide enough that a
// valid continuation is practically always in the shortlist.
constexpr int kGrammarCandidates = 256;

// ---- cpu planning ----------------------------------------------------------
//
// Thread count is the single most dangerous setting on a phone. The reference
// point, measured on a moto g67 power 5G with LFM2.5-350M Q4_K_M:
//
//   4 threads on cores 4-7 (the fast cluster)   55.0 tok/s
//   4 threads on cores 0-7 (scheduler decides)  20.9 tok/s
//   6 threads on cores 0-3 (little cluster)      0.6 tok/s
//
// The last row is what the app used to do by default: the process was confined
// to four cores by Android and asked ggml for six spinning workers, and the
// workers spent their time stealing the cpu from each other. Asking for more
// threads than the cpu set has cores is not a small mistake, and the cpu set of
// a backgrounded app is smaller than the number of cores in the phone.

// The cpus this process is actually allowed to run on.
std::vector<int> allowed_cpus() {
    std::vector<int> cpus;
    cpu_set_t set;
    CPU_ZERO(&set);
    // getpid(), not 0. Zero means "the calling thread", and a previous plan may
    // have pinned this very thread to three cores; asking it what it is allowed
    // to do would then answer "three", and each new plan would shrink further.
    // The main thread is the one Android's cpuset controller moves, so its mask
    // is the one that describes what the process may really use.
    if (sched_getaffinity(getpid(), sizeof(set), &set) != 0) {
        return cpus;
    }
    for (int cpu = 0; cpu < CPU_SETSIZE && static_cast<int>(cpus.size()) < GGML_MAX_N_THREADS; ++cpu) {
        if (CPU_ISSET(cpu, &set)) {
            cpus.push_back(cpu);
        }
    }
    return cpus;
}

// Peak clock of a core in kHz, or 0 when the kernel will not tell us.
int cpu_max_freq_khz(int cpu) {
    char path[96];
    std::snprintf(
            path, sizeof(path), "/sys/devices/system/cpu/cpu%d/cpufreq/cpuinfo_max_freq", cpu);
    std::FILE * file = std::fopen(path, "r");
    if (file == nullptr) {
        return 0;
    }
    int khz = 0;
    if (std::fscanf(file, "%d", &khz) != 1) {
        khz = 0;
    }
    std::fclose(file);
    return khz;
}

struct CpuPlan {
    int         n_threads = 1;
    bool        mask[GGML_MAX_N_THREADS] = {};
    bool        pinned = false;
    std::string note;
};

// How many pools may be built before we stop making new ones and let ggml do it.
constexpr size_t kMaxThreadPools = 4;

// Picks a thread count that fits the cpu set, and pins it to the fast cluster
// when the phone has one and we can see it.
CpuPlan plan_cpus(int requested) {
    CpuPlan plan;
    const std::vector<int> cpus = allowed_cpus();
    if (cpus.empty()) {
        plan.n_threads = requested > 0 ? requested : 4;
        plan.note = "cpu set unknown, asking for " + std::to_string(plan.n_threads) + " threads";
        return plan;
    }

    std::vector<int> freq(cpus.size(), 0);
    int fastest = 0;
    bool have_freq = true;
    for (size_t i = 0; i < cpus.size(); ++i) {
        freq[i] = cpu_max_freq_khz(cpus[i]);
        if (freq[i] <= 0) {
            have_freq = false;
            break;
        }
        if (freq[i] > fastest) {
            fastest = freq[i];
        }
    }

    std::vector<int> fast;
    if (have_freq) {
        for (size_t i = 0; i < cpus.size(); ++i) {
            // within 10% of the peak counts as a fast core
            if (freq[i] * 10 >= fastest * 9) {
                fast.push_back(cpus[i]);
            }
        }
    }
    const bool mixed = have_freq && !fast.empty() && fast.size() < cpus.size();

    int n = requested > 0 ? requested : static_cast<int>(mixed ? fast.size() : cpus.size());
    if (n > static_cast<int>(cpus.size())) {
        n = static_cast<int>(cpus.size());
    }
    if (n < 1) {
        n = 1;
    }
    plan.n_threads = n;

    if (mixed && n <= static_cast<int>(fast.size())) {
        for (int i = 0; i < n; ++i) {
            plan.mask[fast[i]] = true;
        }
        plan.pinned = true;
        plan.note = "pinned to the " + std::to_string(n) + " fastest of " +
                    std::to_string(cpus.size()) + " allowed cores";
    } else {
        plan.note = "spread over all " + std::to_string(cpus.size()) + " allowed cores";
    }
    return plan;
}

struct Engine {
    llama_model * model = nullptr;
    llama_context * ctx = nullptr;
    const llama_vocab * vocab = nullptr;

    int n_ctx = 2048;
    // The batch size the context was created with. This is also the capacity of
    // a llama_batch_ext, and the batch API answers "full" by refusing the token.
    int n_batch = 256;
    int n_threads = 4;

    // Threads the caller asked for; <= 0 means "work it out from the cpu set".
    int requested_threads = 0;

    // The cpu plan currently in force, and the pool that implements it. Any
    // earlier pool is kept alive until unload: the backend only switches to the
    // new pool on its next graph, so freeing the old one here would leave it
    // holding a dangling pointer.
    CpuPlan plan;
    bool plan_applied = false;
    ggml_threadpool * threadpool = nullptr;
    std::vector<ggml_threadpool *> retired;

    // The exact prompt text whose tokens currently live in the KV cache.
    std::string cached_text;

    std::mutex mailbox;          // serialises generate()/reset/load on this engine
    std::atomic<bool> cancel{false};
    std::atomic<bool> busy{false};
};

Engine * as_engine(jlong handle) {
    return reinterpret_cast<Engine *>(handle);
}

bool same_plan(const CpuPlan & a, const CpuPlan & b) {
    return a.n_threads == b.n_threads && a.pinned == b.pinned &&
           std::memcmp(a.mask, b.mask, sizeof(a.mask)) == 0;
}

// (Re)builds the thread pool whenever the cores we are allowed to use change.
//
// Android moves an app between cpu sets depending on whether it is visible, and
// a backgrounded app lands on a four-core little-cluster cpuset. The pool is
// what carries that knowledge into ggml, so it has to be re-made when the plan
// changes; the plan itself is recomputed before every generation because the
// move can happen at any time.
void apply_plan(llama_context * ctx, int requested, CpuPlan * plan, bool * applied,
                ggml_threadpool ** pool, std::vector<ggml_threadpool *> * retired) {
    const CpuPlan next = plan_cpus(requested);
    if (*applied && same_plan(*plan, next)) {
        return;
    }

    llama_set_n_threads(ctx, next.n_threads, next.n_threads);

    bool attached = false;
    if (retired->size() < kMaxThreadPools) {
        ggml_threadpool_params params = ggml_threadpool_params_default(next.n_threads);
        if (next.pinned) {
            std::memcpy(params.cpumask, next.mask, sizeof(params.cpumask));
        }
        params.prio       = GGML_SCHED_PRIO_NORMAL;
        params.poll       = 50;
        params.strict_cpu = false;

        ggml_threadpool * made = ggml_threadpool_new(&params);
        if (made != nullptr) {
            llama_attach_threadpool(ctx, made, nullptr);
            retired->push_back(made);
            *pool = made;
            attached = true;
        }
    }
    if (!attached) {
        // Fall back on the pool ggml builds for itself from n_threads. The pools
        // made earlier are deliberately not freed: the backend only lets go of
        // one on its next graph, so they live until the engine does.
        llama_detach_threadpool(ctx);
        *pool = nullptr;
    }

    *plan = next;
    *applied = true;
    LOGI("threads: %d (%s)", next.n_threads, next.note.c_str());
}

void apply_thread_plan(Engine * engine) {
    apply_plan(engine->ctx, engine->requested_threads, &engine->plan, &engine->plan_applied,
               &engine->threadpool, &engine->retired);
}

void throw_illegal_state(JNIEnv * env, const std::string & message) {
    jclass cls = env->FindClass("java/lang/IllegalStateException");
    if (cls != nullptr) {
        env->ThrowNew(cls, message.c_str());
    }
}

std::string json_escape(const std::string & in) {
    std::string out;
    out.reserve(in.size() + 8);
    for (char c : in) {
        switch (c) {
            case '"':  out += "\\\""; break;
            case '\\': out += "\\\\"; break;
            case '\n': out += "\\n";  break;
            case '\r': out += "\\r";  break;
            case '\t': out += "\\t";  break;
            default:
                if (static_cast<unsigned char>(c) < 0x20) {
                    char buf[8];
                    snprintf(buf, sizeof(buf), "\\u%04x", c);
                    out += buf;
                } else {
                    out += c;
                }
        }
    }
    return out;
}

void log_route(ggml_log_level level, const char * text, void * /*user_data*/) {
    if (level >= GGML_LOG_LEVEL_ERROR) {
        LOGE("%s", text);
    } else if (level == GGML_LOG_LEVEL_WARN) {
        LOGW("%s", text);
    } else {
        LOGI("%s", text);
    }
}

// Renders the conversation with the model's own chat template. llama.cpp sniffs
// the template string and maps it onto a known family (LFM2.5 is ChatML), so
// passing the raw template from the GGUF is enough.
std::string render_chat(
        Engine * engine,
        const std::vector<std::pair<std::string, std::string>> & messages,
        bool add_assistant) {
    std::vector<llama_chat_message> chat;
    chat.reserve(messages.size());
    for (const auto & m : messages) {
        chat.push_back({m.first.c_str(), m.second.c_str()});
    }

    const char * tmpl = llama_model_chat_template(engine->model, /* name */ nullptr);
    if (tmpl == nullptr) {
        tmpl = "chatml";
    }

    int32_t needed = llama_chat_apply_template(
            tmpl, chat.data(), chat.size(), add_assistant, nullptr, 0);
    if (needed < 0) {
        LOGW("chat template not recognised by llama.cpp, falling back to chatml");
        needed = llama_chat_apply_template(
                "chatml", chat.data(), chat.size(), add_assistant, nullptr, 0);
        if (needed < 0) {
            return {};
        }
    }

    std::string out(static_cast<size_t>(needed), '\0');
    const int32_t written = llama_chat_apply_template(
            tmpl, chat.data(), chat.size(), add_assistant, out.data(), needed);
    if (written < 0) {
        out.resize(static_cast<size_t>(needed));
        const int32_t retry = llama_chat_apply_template(
                "chatml", chat.data(), chat.size(), add_assistant, out.data(), needed);
        if (retry < 0) {
            return {};
        }
        out.resize(static_cast<size_t>(retry));
    } else {
        out.resize(static_cast<size_t>(written));
    }
    return out;
}

bool tokenize(Engine * engine, const std::string & text, bool add_special,
              std::vector<llama_token> & out) {
    const int32_t n = -llama_tokenize(
            engine->vocab, text.c_str(), static_cast<int32_t>(text.size()),
            nullptr, 0, add_special, /* parse_special */ true);
    if (n <= 0) {
        return false;
    }
    out.resize(static_cast<size_t>(n));
    const int32_t written = llama_tokenize(
            engine->vocab, text.c_str(), static_cast<int32_t>(text.size()),
            out.data(), static_cast<int32_t>(out.size()), add_special, true);
    if (written < 0) {
        return false;
    }
    out.resize(static_cast<size_t>(written));
    return true;
}

// How many leading bytes of `s` end on a complete UTF-8 code point boundary.
// A token piece can split a multi-byte character (normal for Chinese output), and
// NewStringUTF must never be handed a half sequence.
size_t utf8_complete_len(const std::string & s) {
    if (s.empty()) {
        return 0;
    }
    const size_t n = s.size();
    const size_t back = std::min<size_t>(n, 4);
    for (size_t k = 1; k <= back; ++k) {
        const unsigned char c = static_cast<unsigned char>(s[n - k]);
        if ((c & 0x80) == 0x00) {
            return n;  // ASCII: already complete
        }
        if ((c & 0xC0) == 0xC0) {  // lead byte of a sequence
            size_t expect = 2;
            if ((c & 0xF0) == 0xE0) expect = 3;
            else if ((c & 0xF8) == 0xF0) expect = 4;
            else if ((c & 0xE0) == 0xC0) expect = 2;
            else return n;  // invalid lead, let the sanitiser deal with it
            return (k >= expect) ? n : (n - k);
        }
    }
    return n;  // only continuation bytes visible: not our problem here
}

// Replaces malformed UTF-8 with U+FFFD so the JNI string calls stay well defined.
std::string utf8_sanitize(const std::string & s) {
    std::string out;
    out.reserve(s.size());
    size_t i = 0;
    const size_t n = s.size();
    while (i < n) {
        const unsigned char c = static_cast<unsigned char>(s[i]);
        size_t expect = 1;
        if (c < 0x80) {
            expect = 1;
        } else if ((c & 0xE0) == 0xC0) {
            expect = 2;
        } else if ((c & 0xF0) == 0xE0) {
            expect = 3;
        } else if ((c & 0xF8) == 0xF0) {
            expect = 4;
        } else {
            out += "\xEF\xBF\xBD";  // U+FFFD
            ++i;
            continue;
        }
        bool ok = i + expect <= n;
        for (size_t k = 1; ok && k < expect; ++k) {
            if ((static_cast<unsigned char>(s[i + k]) & 0xC0) != 0x80) {
                ok = false;
            }
        }
        if (ok) {
            out.append(s, i, expect);
            i += expect;
        } else {
            out += "\xEF\xBF\xBD";
            ++i;
        }
    }
    return out;
}

// ---------------------------------------------------------------------------
// Sensory models: audio and image straight into a second model
// ---------------------------------------------------------------------------
//
// The agent's model reads and writes text. Hearing and seeing is a different
// model with an encoder bolted on the front, and libmtmd runs that encoder. The
// point of this section is that neither the audio nor the picture leaves the
// phone: the app hands over raw PCM or RGB, the encoder turns it into
// embeddings, and the model writes down what it found. No system speech
// service, no network round trip, no second app.
//
// One model per load, used on demand and freed when the user is done, so a
// 3 GB audio model never sits in memory while the agent is doing something else.

struct Sense {
    llama_model * model = nullptr;
    llama_context * ctx = nullptr;
    const llama_vocab * vocab = nullptr;
    mtmd_context * mctx = nullptr;

    int n_ctx = 4096;
    int n_batch = 512;
    int requested_threads = 0;

    CpuPlan plan;
    bool plan_applied = false;
    ggml_threadpool * threadpool = nullptr;
    std::vector<ggml_threadpool *> retired;

    std::string marker;
    int audio_rate = 16000;
    bool audio = false;
    bool vision = false;

    std::mutex mailbox;
    std::atomic<bool> cancel{false};
};

/** AudioRecord will not always give the rate the encoder wants; stretch it. */
std::vector<float> resample_linear(const std::vector<float> & in, int from, int to) {
    if (in.empty() || from <= 0 || to <= 0 || from == to) {
        return in;
    }
    const size_t out_n = static_cast<size_t>(
            static_cast<double>(in.size()) * static_cast<double>(to) / from);
    std::vector<float> out(out_n);
    const double step = static_cast<double>(from) / static_cast<double>(to);
    for (size_t i = 0; i < out_n; ++i) {
        const double at = static_cast<double>(i) * step;
        const size_t lo = static_cast<size_t>(at);
        const size_t hi = std::min(lo + 1, in.size() - 1);
        const double frac = at - static_cast<double>(lo);
        out[i] = static_cast<float>(in[lo] * (1.0 - frac) + in[hi] * frac);
    }
    return out;
}

/** Free order matters: the encoder holds the model, the context holds a pool. */
void sense_clear(Sense * sense) {
    if (sense == nullptr) {
        return;
    }
    if (sense->mctx != nullptr) {
        mtmd_free(sense->mctx);
        sense->mctx = nullptr;
    }
    if (sense->ctx != nullptr) {
        llama_free(sense->ctx);
        sense->ctx = nullptr;
    }
    if (sense->model != nullptr) {
        llama_model_free(sense->model);
        sense->model = nullptr;
    }
    for (ggml_threadpool * pool : sense->retired) {
        ggml_threadpool_free(pool);
    }
    sense->retired.clear();
}

}  // namespace

extern "C" {

JNIEXPORT void JNICALL
Java_com_cycleuser_suishen_llm_LlamaNative_nativeBackendInit(JNIEnv *, jclass) {
    llama_log_set(log_route, nullptr);
    llama_backend_init();
    LOGI("llama.cpp backend ready: %s", llama_print_system_info());
}

JNIEXPORT jstring JNICALL
Java_com_cycleuser_suishen_llm_LlamaNative_nativeSystemInfo(JNIEnv * env, jclass) {
    return env->NewStringUTF(llama_print_system_info());
}

JNIEXPORT jlong JNICALL
Java_com_cycleuser_suishen_llm_LlamaNative_nativeLoadModel(
        JNIEnv * env, jclass, jstring jpath, jint n_ctx, jint n_threads, jint n_batch,
        jint n_gpu_layers) {
    const char * path = env->GetStringUTFChars(jpath, nullptr);
    std::string model_path(path == nullptr ? "" : path);
    if (path != nullptr) {
        env->ReleaseStringUTFChars(jpath, path);
    }

    llama_model_params mparams = llama_model_default_params();
    mparams.n_gpu_layers = n_gpu_layers;

    llama_model * model = llama_model_load_from_file(model_path.c_str(), mparams);
    if (model == nullptr) {
        throw_illegal_state(env, "failed to load model: " + model_path);
        return 0;
    }

    llama_context_params cparams = llama_context_default_params();
    // Never ask for more context than the model was trained on: past that the
    // answers degrade and the cache still costs memory.
    const uint32_t trained = llama_model_n_ctx_train(model);
    uint32_t want = static_cast<uint32_t>(n_ctx > 0 ? n_ctx : 4096);
    if (trained > 0 && want > trained) {
        LOGI("context %u exceeds the trained %u, using %u", want, trained, trained);
        want = trained;
    }
    cparams.n_ctx = want;
    cparams.n_batch = static_cast<uint32_t>(n_batch > 0 ? n_batch : n_ctx);
    cparams.n_ubatch = cparams.n_batch;
    // A phone-sized model with a 128k context needs 3 GB of f16 key/value cache.
    // q8_0 halves that for a difference nobody has been able to measure in the
    // output; flash attention is what makes a quantized value cache legal.
    cparams.type_k = GGML_TYPE_Q8_0;
    cparams.type_v = GGML_TYPE_Q8_0;
    cparams.flash_attn_type = LLAMA_FLASH_ATTN_TYPE_ENABLED;
    // Ask for a count that fits the cpu set we have right now; it is corrected
    // again before the first token, because the app can be moved between cpu
    // sets (and therefore between clusters) at any time.
    const CpuPlan initial = plan_cpus(n_threads);
    cparams.n_threads = initial.n_threads;
    cparams.n_threads_batch = initial.n_threads;

    llama_context * ctx = llama_init_from_model(model, cparams);
    if (ctx == nullptr) {
        llama_model_free(model);
        throw_illegal_state(env, "failed to create llama context (n_ctx too large?)");
        return 0;
    }

    auto * engine = new Engine();
    engine->model = model;
    engine->ctx = ctx;
    engine->vocab = llama_model_get_vocab(model);
    engine->n_ctx = static_cast<int>(llama_n_ctx(ctx));
    engine->n_batch = static_cast<int>(llama_n_batch(ctx));
    engine->n_threads = initial.n_threads;
    engine->requested_threads = n_threads;
    apply_thread_plan(engine);

    char desc[256] = {0};
    llama_model_desc(model, desc, sizeof(desc));
    LOGI("loaded %s (n_ctx=%d, n_threads=%d)", desc, engine->n_ctx, engine->plan.n_threads);

    return reinterpret_cast<jlong>(engine);
}

JNIEXPORT jstring JNICALL
Java_com_cycleuser_suishen_llm_LlamaNative_nativeModelInfo(JNIEnv * env, jclass, jlong handle) {
    Engine * engine = as_engine(handle);
    if (engine == nullptr) {
        return env->NewStringUTF("{}");
    }

    char desc[256] = {0};
    llama_model_desc(engine->model, desc, sizeof(desc));

    char name[256] = {0};
    llama_model_meta_val_str(engine->model, "general.name", name, sizeof(name));

    const char * tmpl = llama_model_chat_template(engine->model, nullptr);

    std::string json = "{";
    json += "\"desc\":\"" + json_escape(desc) + "\",";
    json += "\"name\":\"" + json_escape(name) + "\",";
    json += "\"nParams\":" + std::to_string(llama_model_n_params(engine->model)) + ",";
    json += "\"nCtxTrain\":" + std::to_string(llama_model_n_ctx_train(engine->model)) + ",";
    json += "\"nCtx\":" + std::to_string(engine->n_ctx) + ",";
    // Bytes the key/value cache holds at the current context, so the settings
    // screen can tell the truth about what a bigger number costs.
    {
        const int64_t layers = llama_model_n_layer(engine->model);
        const int64_t kv_heads = llama_model_n_head_kv(engine->model);
        const int64_t n_head = llama_model_n_head(engine->model);
        const int64_t head_dim = n_head > 0 ? llama_model_n_embd(engine->model) / n_head : 0;
        const int64_t per_token = 2 * layers * kv_heads * head_dim;  // q8_0 stores one byte per element
        json += "\"kvBytes\":" + std::to_string(per_token * engine->n_ctx) + ",";
    }
    json += "\"nVocab\":" + std::to_string(llama_vocab_n_tokens(engine->vocab)) + ",";
    json += "\"hasChatTemplate\":" + std::string(tmpl != nullptr ? "true" : "false") + ",";
    json += "\"nThreads\":" + std::to_string(engine->plan.n_threads) + ",";
    json += "\"pinned\":" + std::string(engine->plan.pinned ? "true" : "false") + ",";
    json += "\"threadPlan\":\"" + json_escape(engine->plan.note) + "\",";
    json += "\"cachedChars\":" + std::to_string(engine->cached_text.size());
    json += "}";
    return env->NewStringUTF(json.c_str());
}

JNIEXPORT jstring JNICALL
Java_com_cycleuser_suishen_llm_LlamaNative_nativeApplyTemplate(
        JNIEnv * env, jclass, jlong handle, jobjectArray roles, jobjectArray contents,
        jboolean add_assistant) {
    Engine * engine = as_engine(handle);
    if (engine == nullptr) {
        throw_illegal_state(env, "model not loaded");
        return nullptr;
    }

    const jsize n = env->GetArrayLength(roles);
    std::vector<std::pair<std::string, std::string>> messages;
    messages.reserve(static_cast<size_t>(n));
    for (jsize i = 0; i < n; ++i) {
        auto role = (jstring) env->GetObjectArrayElement(roles, i);
        auto content = (jstring) env->GetObjectArrayElement(contents, i);
        const char * role_c = role ? env->GetStringUTFChars(role, nullptr) : nullptr;
        const char * content_c = content ? env->GetStringUTFChars(content, nullptr) : nullptr;
        messages.emplace_back(role_c ? role_c : "", content_c ? content_c : "");
        if (role_c) env->ReleaseStringUTFChars(role, role_c);
        if (content_c) env->ReleaseStringUTFChars(content, content_c);
        if (role) env->DeleteLocalRef(role);
        if (content) env->DeleteLocalRef(content);
    }

    const std::string rendered = render_chat(engine, messages, add_assistant);
    if (rendered.empty()) {
        throw_illegal_state(env, "failed to apply chat template");
        return nullptr;
    }
    return env->NewStringUTF(rendered.c_str());
}

JNIEXPORT void JNICALL
Java_com_cycleuser_suishen_llm_LlamaNative_nativeResetContext(JNIEnv *, jclass, jlong handle) {
    Engine * engine = as_engine(handle);
    if (engine == nullptr) {
        return;
    }
    std::lock_guard<std::mutex> guard(engine->mailbox);
    llama_memory_clear(llama_get_memory(engine->ctx), true);
    engine->cached_text.clear();
}

JNIEXPORT void JNICALL
Java_com_cycleuser_suishen_llm_LlamaNative_nativeCancel(JNIEnv *, jclass, jlong handle) {
    Engine * engine = as_engine(handle);
    if (engine != nullptr) {
        engine->cancel.store(true);
    }
}

JNIEXPORT void JNICALL
Java_com_cycleuser_suishen_llm_LlamaNative_nativeFreeModel(JNIEnv *, jclass, jlong handle) {
    Engine * engine = as_engine(handle);
    if (engine == nullptr) {
        return;
    }
    {
        std::lock_guard<std::mutex> guard(engine->mailbox);
        if (engine->ctx != nullptr) {
            llama_free(engine->ctx);
        }
        if (engine->model != nullptr) {
            llama_model_free(engine->model);
        }
        engine->ctx = nullptr;
        engine->model = nullptr;
        // Safe only now that the context is gone, which is what released the
        // backend's reference to the pool it was last handed.
        for (ggml_threadpool * pool : engine->retired) {
            ggml_threadpool_free(pool);
        }
        engine->retired.clear();
        engine->threadpool = nullptr;
    }
    delete engine;
}

JNIEXPORT jstring JNICALL
Java_com_cycleuser_suishen_llm_LlamaNative_nativeGenerate(
        JNIEnv * env, jclass, jlong handle, jstring jprompt,
        jint max_tokens, jfloat temperature, jint top_k, jfloat min_p, jfloat top_p,
        jfloat repeat_penalty, jint seed, jboolean use_grammar, jboolean ignore_eog,
        jintArray stats_out, jobject sink) {
    Engine * engine = as_engine(handle);
    if (engine == nullptr) {
        throw_illegal_state(env, "model not loaded");
        return nullptr;
    }

    const char * prompt_c = env->GetStringUTFChars(jprompt, nullptr);
    std::string prompt(prompt_c == nullptr ? "" : prompt_c);
    if (prompt_c != nullptr) {
        env->ReleaseStringUTFChars(jprompt, prompt_c);
    }
    if (prompt.empty()) {
        throw_illegal_state(env, "empty prompt");
        return nullptr;
    }

    // Resolve the streaming callback before doing any work.
    jclass sink_cls = nullptr;
    jmethodID on_token = nullptr;
    if (sink != nullptr) {
        sink_cls = env->GetObjectClass(sink);
        on_token = env->GetMethodID(sink_cls, "onToken", "(Ljava/lang/String;)V");
        if (on_token == nullptr) {
            return nullptr;  // pending NoSuchMethodError
        }
    }

    engine->cancel.store(false);
    std::unique_lock<std::mutex> lock(engine->mailbox);

    // The app may have been moved between cpu sets since the last turn (the
    // screen went off, the user went back to the launcher), so re-decide how
    // many threads we may use before doing any real work.
    apply_thread_plan(engine);

    // ---- decide how much of the prompt still needs decoding -----------------
    bool add_special = engine->cached_text.empty();
    std::string delta;
    // The cached text must be a *prefix* of the new prompt; the lengths have to
    // be compared first, because std::string::compare clamps the count and would
    // otherwise call a longer cache a match.
    const bool cached_is_prefix =
            !engine->cached_text.empty() &&
            prompt.size() >= engine->cached_text.size() &&
            prompt.compare(0, engine->cached_text.size(), engine->cached_text) == 0;
    if (cached_is_prefix) {
        delta = prompt.substr(engine->cached_text.size());
    } else {
        llama_memory_clear(llama_get_memory(engine->ctx), true);
        engine->cached_text.clear();
        add_special = true;
        delta = prompt;
    }

    std::vector<llama_token> prompt_tokens;
    if (!delta.empty() && !tokenize(engine, delta, add_special, prompt_tokens)) {
        throw_illegal_state(env, "failed to tokenize prompt");
        return nullptr;
    }

    const int n_ctx = engine->n_ctx;
    int n_ctx_used = static_cast<int>(
            llama_memory_seq_pos_max(llama_get_memory(engine->ctx), 0)) + 1;
    if (n_ctx_used + static_cast<int>(prompt_tokens.size()) + max_tokens > n_ctx) {
        // Kotlin trims the conversation and calls again.
        throw_illegal_state(env, std::string(kContextOverflow) + ": prompt does not fit in context");
        return nullptr;
    }

    // ---- sampler -----------------------------------------------------------
    //
    // The grammar sampler is deliberately kept out of the chain. Inside it, it
    // would run over the entire vocabulary before anything else truncated it,
    // and a 65k-token grammar scan per step is what turns a phone-sized model
    // into a tottering mess. Instead the chain proposes a token, the grammar
    // gets a cheap yes/no on that single candidate, and only a rejection pays
    // for masking a shortlist.
    llama_sampler_chain_params sparams = llama_sampler_chain_default_params();
    sparams.no_perf = true;
    llama_sampler * chain = llama_sampler_chain_init(sparams);
    llama_sampler * grammar = nullptr;

    if (repeat_penalty != 1.0f) {
        llama_sampler_chain_add(chain, llama_sampler_init_penalties(
                llama_vocab_n_tokens(engine->vocab), 64, repeat_penalty, 0.0f, 0.0f));
    }
    if (use_grammar) {
        const int k = top_k > kGrammarCandidates ? top_k : kGrammarCandidates;
        llama_sampler_chain_add(chain, llama_sampler_init_top_k(k));
    } else if (temperature > 0.0f && top_k > 0) {
        llama_sampler_chain_add(chain, llama_sampler_init_top_k(top_k));
    }
    if (temperature > 0.0f) {
        if (top_p > 0.0f && top_p < 1.0f) {
            llama_sampler_chain_add(chain, llama_sampler_init_top_p(top_p, 1));
        }
        if (min_p > 0.0f) {
            llama_sampler_chain_add(chain, llama_sampler_init_min_p(min_p, 1));
        }
        llama_sampler_chain_add(chain, llama_sampler_init_temp(temperature));
        llama_sampler_chain_add(
                chain, llama_sampler_init_dist(seed < 0 ? LLAMA_DEFAULT_SEED : (uint32_t) seed));
    } else {
        llama_sampler_chain_add(chain, llama_sampler_init_greedy());
    }
    if (use_grammar) {
        grammar = llama_sampler_init_grammar(engine->vocab, kAgentGrammar, "root");
    }

    // ---- decode + sample ---------------------------------------------------
    llama_batch_ext * batch = llama_batch_ext_init(engine->ctx);
    std::string generated;
    generated.reserve(static_cast<size_t>(max_tokens) * 4);
    std::string pending;  // bytes not yet on a UTF-8 boundary
    int n_generated = 0;
    bool cancelled = false;
    bool have_logits = false;
    bool logits_ok = true;
    bool first_feed = true;

    int64_t prefill_ms = 0;
    int64_t process_ms = 0;
    int64_t sample_ms = 0;
    int n_process_calls = 0;

    std::vector<llama_token> next_tokens = prompt_tokens;
    llama_token sampled = 0;

    // ---- candidate plumbing -------------------------------------------------
    //
    // Pulling the logits out by hand instead of calling llama_sampler_sample()
    // is what lets the grammar be applied to a shortlist rather than to the
    // whole vocabulary; the logits are copied because the penaliser and top-k
    // write straight into the candidate array they are given.
    const int n_vocab = llama_vocab_n_tokens(engine->vocab);
    std::vector<llama_token_data> candidates;
    auto load_candidates = [&]() {
        const float * logits = llama_get_logits_ith(engine->ctx, -1);
        if (logits == nullptr) {
            // Every decode marks its last token as an output, so this should not
            // happen; reading it anyway is what used to kill the process.
            if (logits_ok) {
                LOGE("decode left no logits to sample from");
                logits_ok = false;
            }
            return llama_token_data_array{candidates.data(), 0, -1, false};
        }
        candidates.resize(static_cast<size_t>(n_vocab));
        for (int i = 0; i < n_vocab; ++i) {
            candidates[static_cast<size_t>(i)] = llama_token_data{
                    static_cast<llama_token>(i), logits[i], 0.0f};
        }
        return llama_token_data_array{candidates.data(), candidates.size(), -1, false};
    };
    auto grammar_allows = [&](llama_token token) {
        if (grammar == nullptr) {
            return true;
        }
        llama_token_data single{token, 1.0f, 0.0f};
        llama_token_data_array one{&single, 1, -1, false};
        llama_sampler_apply(grammar, &one);
        return one.data[0].logit != -INFINITY;
    };
    auto accept_token = [&](llama_token token) {
        if (grammar != nullptr) {
            llama_sampler_accept(grammar, token);
        }
        llama_sampler_accept(chain, token);
    };
    auto next_token = [&]() {
        // Proposal: what the model wants on its own.
        llama_token_data_array array = load_candidates();
        if (array.size == 0) {
            return static_cast<llama_token>(LLAMA_TOKEN_NULL);  // no logits to read
        }
        llama_sampler_apply(chain, &array);
        llama_token token = array.data[array.selected].id;
        if (grammar_allows(token)) {
            accept_token(token);
            return token;
        }

        // Rejected: mask the shortlist with the grammar, then sample again.
        array = load_candidates();
        llama_sampler_apply(grammar, &array);
        llama_sampler_apply(chain, &array);
        token = array.data[array.selected].id;
        if (!grammar_allows(token)) {
            // Nothing the grammar allows survived truncation: fall back to the
            // best token it does allow, wherever in the vocabulary it is.
            array = load_candidates();
            llama_sampler_apply(grammar, &array);
            token = array.data[0].id;
            float best = -INFINITY;
            for (size_t i = 0; i < array.size; ++i) {
                if (array.data[i].logit > best) {
                    best = array.data[i].logit;
                    token = array.data[i].id;
                }
            }
        }
        accept_token(token);
        return token;
    };

    while (true) {
        if (engine->cancel.load()) {
            cancelled = true;
            break;
        }
        if (n_generated >= max_tokens) {
            break;
        }

        if (!next_tokens.empty()) {
            n_ctx_used = static_cast<int>(
                    llama_memory_seq_pos_max(llama_get_memory(engine->ctx), 0)) + 1;
            if (n_ctx_used + static_cast<int>(next_tokens.size()) >= n_ctx) {
                llama_batch_ext_free(batch);
                llama_sampler_free(chain);
                if (grammar != nullptr) {
                    llama_sampler_free(grammar);
                }
                if (sink_cls != nullptr) {
                    env->DeleteLocalRef(sink_cls);
                }
                throw_illegal_state(
                        env, std::string(kContextOverflow) + ": context filled up while generating");
                return nullptr;
            }

            // The batch is only as large as the context was created with, and the
            // batch API answers "full" by refusing the token instead of growing.
            // A prompt carrying a system message, a few tool descriptions and a
            // tool result goes past that easily, so feed it in pieces. The last
            // token of the *whole* prompt keeps the output flag: that flag is the
            // only thing that makes logits available for the next sample, and
            // dropping it used to end in a read of an empty logits buffer.
            size_t fed = 0;
            bool fed_ok = true;
            while (fed < next_tokens.size()) {
                const size_t take = std::min<size_t>(
                        static_cast<size_t>(engine->n_batch), next_tokens.size() - fed);

                llama_batch_ext_clear(batch);
                for (size_t i = 0; i < take; ++i) {
                    const int32_t idx =
                            llama_batch_ext_add_token(batch, 0, next_tokens[fed + i]);
                    if (idx < 0) {
                        LOGE("batch refused token %zu/%zu (n_batch=%d)",
                                fed + i, next_tokens.size(), engine->n_batch);
                        fed_ok = false;
                        break;
                    }
                    const llama_pos pos = n_ctx_used + static_cast<int>(fed + i);
                    if (!llama_batch_ext_set_pos(batch, idx, &pos) ||
                        !llama_batch_ext_set_output_logits(
                                batch, idx, fed + i + 1 == next_tokens.size())) {
                        LOGE("batch rejected pos/output for token %zu", fed + i);
                        fed_ok = false;
                        break;
                    }
                }
                if (!fed_ok) {
                    break;
                }

                const int64_t t_process = now_ms();
                const int rc = llama_process(engine->ctx, LLAMA_PROCESS_TYPE_DECODE, batch);
                process_ms += now_ms() - t_process;
                ++n_process_calls;
                if (rc != 0) {
                    LOGE("llama_process failed on tokens [%zu, %zu)", fed, fed + take);
                    fed_ok = false;
                    break;
                }
                fed += take;
            }
            if (!fed_ok) {
                llama_batch_ext_free(batch);
                llama_sampler_free(chain);
                if (grammar != nullptr) {
                    llama_sampler_free(grammar);
                }
                if (sink_cls != nullptr) {
                    env->DeleteLocalRef(sink_cls);
                }
                throw_illegal_state(env, "llama_process failed");
                return nullptr;
            }
            have_logits = true;
            if (first_feed) {
                prefill_ms = process_ms;
                first_feed = false;
            }
        } else if (!have_logits) {
            break;  // nothing cached and nothing to evaluate: no logits to sample
        }

        const int64_t t_sample = now_ms();
        const llama_token id = next_token();
        sample_ms += now_ms() - t_sample;
        if (id == static_cast<llama_token>(LLAMA_TOKEN_NULL)) {
            llama_batch_ext_free(batch);
            llama_sampler_free(chain);
            if (grammar != nullptr) {
                llama_sampler_free(grammar);
            }
            if (sink_cls != nullptr) {
                env->DeleteLocalRef(sink_cls);
            }
            throw_illegal_state(env, "no logits available to sample from");
            return nullptr;
        }
        const bool is_eog = llama_vocab_is_eog(engine->vocab, id);
        if (is_eog && !ignore_eog) {
            break;
        }

        char piece[512];
        const int n_piece = llama_token_to_piece(engine->vocab, id, piece, sizeof(piece), 0, true);
        if (n_piece <= 0) {
            if (!ignore_eog) {
                break;
            }
            // A token carrying no text — the end-of-turn token, when the caller
            // asked to keep going anyway — still paid for a full decode, and a
            // speed test wants it counted rather than treated as a stop.
            ++n_generated;
            sampled = id;
            next_tokens.assign(1, sampled);
            continue;
        }
        generated.append(piece, static_cast<size_t>(n_piece));
        ++n_generated;

        if (on_token != nullptr) {
            pending.append(piece, static_cast<size_t>(n_piece));
            const size_t complete = utf8_complete_len(pending);
            if (complete > 0) {
                const std::string chunk = utf8_sanitize(pending.substr(0, complete));
                pending.erase(0, complete);
                jstring jpiece = env->NewStringUTF(chunk.c_str());
                if (jpiece != nullptr) {
                    env->CallVoidMethod(sink, on_token, jpiece);
                    env->DeleteLocalRef(jpiece);
                }
                if (env->ExceptionCheck()) {
                    env->ExceptionClear();
                    cancelled = true;
                    break;
                }
            }
        }

        sampled = id;
        next_tokens.assign(1, sampled);
    }

    if (on_token != nullptr && !pending.empty()) {
        const std::string chunk = utf8_sanitize(pending);
        jstring jpiece = env->NewStringUTF(chunk.c_str());
        if (jpiece != nullptr) {
            env->CallVoidMethod(sink, on_token, jpiece);
            env->DeleteLocalRef(jpiece);
        }
        if (env->ExceptionCheck()) {
            env->ExceptionClear();
        }
        pending.clear();
    }

    // With ignore_eog the cache also holds tokens that never became text (the
    // end-of-turn token and whatever followed it), so the bookkeeping below no
    // longer describes the cache. Let the next turn decode from scratch instead
    // of pretending a prefix is warm that is not.
    engine->cached_text = ignore_eog ? std::string() : prompt + generated;

    LOGI(
            "generate: %d tokens | prefill %lld ms (%d tok) | decode %lld ms over %d calls | "
            "sample %lld ms | total %lld ms",
            n_generated, (long long) prefill_ms, (int) prompt_tokens.size(),
            (long long) (process_ms - prefill_ms), n_process_calls - 1, (long long) sample_ms,
            (long long) (prefill_ms + process_ms - prefill_ms + sample_ms));

    llama_batch_ext_free(batch);
    llama_sampler_free(chain);
    if (grammar != nullptr) {
        llama_sampler_free(grammar);
    }
    if (sink_cls != nullptr) {
        env->DeleteLocalRef(sink_cls);
    }

    if (stats_out != nullptr) {
        const int len = env->GetArrayLength(stats_out);
        const jint stats[6] = {
                n_generated,
                static_cast<jint>(prompt_tokens.size()),
                cancelled ? 1 : 0,
                static_cast<jint>(process_ms - prefill_ms),  // decode only
                static_cast<jint>(sample_ms),
                static_cast<jint>(prefill_ms),
        };
        env->SetIntArrayRegion(stats_out, 0, len < 6 ? len : 6, stats);
    }

    return env->NewStringUTF(utf8_sanitize(generated).c_str());
}

// ---------------------------------------------------------------------------
// Sensory model JNI
// ---------------------------------------------------------------------------

JNIEXPORT jlong JNICALL
Java_com_cycleuser_suishen_llm_SenseNative_nativeSenseLoad(
        JNIEnv * env, jclass, jstring jmodel, jstring jmmproj,
        jint ctx_size, jint n_batch, jint threads) {
    const char * model_c = env->GetStringUTFChars(jmodel, nullptr);
    const char * mmproj_c = env->GetStringUTFChars(jmmproj, nullptr);
    std::string model_path(model_c == nullptr ? "" : model_c);
    std::string mmproj_path(mmproj_c == nullptr ? "" : mmproj_c);
    if (model_c != nullptr) env->ReleaseStringUTFChars(jmodel, model_c);
    if (mmproj_c != nullptr) env->ReleaseStringUTFChars(jmmproj, mmproj_c);
    if (model_path.empty() || mmproj_path.empty()) {
        throw_illegal_state(env, "sensory model needs both a model and an mmproj file");
        return 0;
    }

    llama_model_params mparams = llama_model_default_params();
    mparams.n_gpu_layers = 0;
    llama_model * model = llama_load_model_from_file(model_path.c_str(), mparams);
    if (model == nullptr) {
        throw_illegal_state(env, "failed to load " + model_path);
        return 0;
    }

    llama_context_params cparams = llama_context_default_params();
    cparams.n_ctx = static_cast<uint32_t>(ctx_size > 0 ? ctx_size : 4096);
    cparams.n_batch = static_cast<uint32_t>(n_batch > 0 ? n_batch : 512);
    cparams.n_ubatch = cparams.n_batch;
    // One shot per recording, so nothing here benefits from keeping logits.
    llama_context * ctx = llama_init_from_model(model, cparams);
    if (ctx == nullptr) {
        llama_model_free(model);
        throw_illegal_state(env, "failed to create a context for the sensory model");
        return 0;
    }

    mtmd_context_params tparams = mtmd_context_params_default();
    tparams.use_gpu = false;
    tparams.print_timings = false;
    tparams.warmup = false;
    tparams.n_threads = threads > 0 ? threads : 4;
    mtmd_context * mctx = mtmd_init_from_file(mmproj_path.c_str(), model, tparams);
    if (mctx == nullptr) {
        llama_free(ctx);
        llama_model_free(model);
        throw_illegal_state(env, "failed to load the encoder " + mmproj_path);
        return 0;
    }

    auto * sense = new Sense();
    sense->model = model;
    sense->ctx = ctx;
    sense->vocab = llama_model_get_vocab(model);
    sense->mctx = mctx;
    sense->n_ctx = static_cast<int>(cparams.n_ctx);
    sense->n_batch = static_cast<int>(cparams.n_batch);
    sense->requested_threads = threads;
    sense->audio = mtmd_support_audio(mctx);
    sense->vision = mtmd_support_vision(mctx);
    const char * marker = mtmd_get_marker(mctx);
    sense->marker = marker == nullptr ? "" : marker;
    const int rate = mtmd_get_audio_sample_rate(mctx);
    sense->audio_rate = rate > 0 ? rate : 16000;

    LOGI("sensory model ready: audio=%d vision=%d rate=%d marker=%s",
         sense->audio ? 1 : 0, sense->vision ? 1 : 0, sense->audio_rate,
         sense->marker.c_str());
    return reinterpret_cast<jlong>(sense);
}

JNIEXPORT jstring JNICALL
Java_com_cycleuser_suishen_llm_SenseNative_nativeSenseInfo(JNIEnv * env, jclass, jlong handle) {
    Sense * sense = reinterpret_cast<Sense *>(handle);
    if (sense == nullptr) {
        throw_illegal_state(env, "sensory model not loaded");
        return nullptr;
    }
    char buf[512];
    snprintf(buf, sizeof(buf), "{\"audio\":%s,\"vision\":%s,\"rate\":%d,\"marker\":\"%s\"}",
             sense->audio ? "true" : "false", sense->vision ? "true" : "false",
             sense->audio_rate, json_escape(sense->marker).c_str());
    return env->NewStringUTF(buf);
}

/**
 * Runs one turn through the encoder.
 *
 * Exactly one of [pcm] or [rgb] is expected. [instruction] is the sentence the
 * model gets next to the media, for example "Transcribe this audio." A system
 * message is optional: for models whose template has no system role, pass an
 * empty string and it is left out.
 *
 * Returns the model's text, and fills [stats_out] with
 * {prompt_tokens, generated_tokens, encode_ms, decode_ms}.
 */
JNIEXPORT jstring JNICALL
Java_com_cycleuser_suishen_llm_SenseNative_nativeSenseRun(
        JNIEnv * env, jclass, jlong handle,
        jfloatArray jpcm, jint pcm_rate,
        jbyteArray jrgb, jint rgb_w, jint rgb_h,
        jstring jsystem, jstring jinstruction, jstring jprefix, jint prompt_format,
        jint max_tokens, jintArray stats_out) {
    Sense * sense = reinterpret_cast<Sense *>(handle);
    if (sense == nullptr) {
        throw_illegal_state(env, "sensory model not loaded");
        return nullptr;
    }

    const auto to_string = [env](jstring s) {
        if (s == nullptr) return std::string();
        const char * c = env->GetStringUTFChars(s, nullptr);
        std::string out(c == nullptr ? "" : c);
        if (c != nullptr) env->ReleaseStringUTFChars(s, c);
        return out;
    };
    const std::string system_text = to_string(jsystem);
    const std::string instruction = to_string(jinstruction);
    // Some chat models answer a "transcribe this" request instead of transcribing.
    // Starting the assistant turn with "转写：" leaves them no room to reply.
    const std::string assistant_prefix = to_string(jprefix);

    mtmd_bitmap * bitmap = nullptr;
    if (jpcm != nullptr) {
        const jsize n = env->GetArrayLength(jpcm);
        if (n <= 0) {
            throw_illegal_state(env, "no audio samples");
            return nullptr;
        }
        std::vector<float> pcm(static_cast<size_t>(n));
        env->GetFloatArrayRegion(jpcm, 0, n, pcm.data());
        pcm = resample_linear(pcm, pcm_rate > 0 ? pcm_rate : 16000, sense->audio_rate);
        bitmap = mtmd_bitmap_init_from_audio(pcm.size(), pcm.data());
    } else if (jrgb != nullptr) {
        const jsize n = env->GetArrayLength(jrgb);
        if (n <= 0 || rgb_w <= 0 || rgb_h <= 0 || n < static_cast<jsize>(rgb_w) * rgb_h * 3) {
            throw_illegal_state(env, "bad image buffer");
            return nullptr;
        }
        std::vector<unsigned char> rgb(static_cast<size_t>(n));
        env->GetByteArrayRegion(jrgb, 0, n, reinterpret_cast<jbyte *>(rgb.data()));
        bitmap = mtmd_bitmap_init(static_cast<uint32_t>(rgb_w), static_cast<uint32_t>(rgb_h),
                                  rgb.data());
    } else {
        throw_illegal_state(env, "nothing to look at or listen to");
        return nullptr;
    }
    if (bitmap == nullptr) {
        throw_illegal_state(env, "the encoder refused the input");
        return nullptr;
    }

    sense->cancel.store(false);
    const int64_t lock_start = now_ms();
    LOGI("sense-run: enter pcm=%d rgb=%dx%d (tid %d)",
         jpcm != nullptr ? env->GetArrayLength(jpcm) : 0,
         jpcm != nullptr ? 0 : rgb_w, jpcm != nullptr ? 0 : rgb_h,
         (int)syscall(SYS_gettid));
    std::unique_lock<std::mutex> lock(sense->mailbox);
    const int64_t lock_wait = now_ms() - lock_start;
    if (lock_wait > 50) {
        LOGI("sense-run: waited %lld ms for the mailbox", (long long)lock_wait);
    }
    LOGI("sense-run: mailbox held, encoding");
    apply_plan(sense->ctx, sense->requested_threads, &sense->plan, &sense->plan_applied,
               &sense->threadpool, &sense->retired);

    // The template puts the media marker where the encoder's tokens go, so the
    // marker count and the bitmap count have to match: one each here.
    const std::string user_text = sense->marker + "\n" + instruction;
    std::string prompt;
    if (prompt_format == 1) {
        // Gemma 4's template cannot go through llama_chat_apply_template (it is a
        // jinja template and llama.cpp's C API only knows a fixed list), and
        // linking the jinja runtime would drag in llama-common. The rendered form
        // for a plain system + user turn is short enough to write out by hand.
        // The <|think|> tag is deliberately absent: with it the model reasons for
        // hundreds of tokens before transcribing, which on a phone is the whole
        // latency budget.
        prompt = "<|turn>system\n";
        if (!system_text.empty()) {
            prompt += system_text;
        }
        prompt += "<turn|>\n<|turn>user\n" + user_text + "<turn|>\n<|turn>model\n";
    } else {
        std::vector<llama_chat_message> messages;
        if (!system_text.empty()) {
            messages.push_back({"system", system_text.c_str()});
        }
        messages.push_back({"user", user_text.c_str()});

        const char * tmpl = llama_model_chat_template(sense->model, nullptr);
        std::vector<char> buf(4096);
        int32_t need = llama_chat_apply_template(
                tmpl, messages.data(), messages.size(), true, buf.data(),
                static_cast<int32_t>(buf.size()));
        if (need > static_cast<int32_t>(buf.size())) {
            buf.resize(static_cast<size_t>(need));
            need = llama_chat_apply_template(
                    tmpl, messages.data(), messages.size(), true, buf.data(),
                    static_cast<int32_t>(buf.size()));
        }
        if (need < 0) {
            // No template in the GGUF: send the bare instruction rather than
            // failing, because a raw prompt still works for ASR.
            prompt = (system_text.empty() ? "" : system_text + "\n") + user_text + "\n";
        } else {
            prompt.assign(buf.data(), static_cast<size_t>(need));
        }
        if (!assistant_prefix.empty()) {
            prompt += assistant_prefix;
        }
    }

    mtmd_input_chunks * chunks = mtmd_input_chunks_init();
    mtmd_input_text text{prompt.c_str(), prompt.size(), false, true};
    const mtmd_bitmap * bitmaps[1] = {bitmap};
    const int32_t tokenize_rc = mtmd_tokenize(sense->mctx, chunks, &text, bitmaps, 1);
    mtmd_bitmap_free(bitmap);
    if (tokenize_rc != 0) {
        mtmd_input_chunks_free(chunks);
        throw_illegal_state(env, "could not tokenize the media (code " +
                                     std::to_string(tokenize_rc) + ")");
        return nullptr;
    }

    const size_t n_chunk_tokens = mtmd_helper_get_n_tokens(chunks);
    llama_memory_clear(llama_get_memory(sense->ctx), true);

    const int64_t t_encode = now_ms();
    llama_pos n_past = 0;
    const int32_t eval_rc = mtmd_helper_eval_chunks(
            sense->mctx, sense->ctx, chunks, 0, 0, sense->n_batch, true, &n_past);
    const int64_t encode_ms = now_ms() - t_encode;
    mtmd_input_chunks_free(chunks);
    if (eval_rc != 0) {
        mtmd_input_chunks_free(chunks);
        LOGI("sense-run: encode failed rc=%d after %lld ms", eval_rc, (long long)encode_ms);
        throw_illegal_state(env, "the encoder failed (code " + std::to_string(eval_rc) + ")");
        return nullptr;
    }
    LOGI("sense-run: encoded %lld ms, %lld context positions",
         (long long)encode_ms, (long long)n_past);

    llama_sampler_chain_params sparams = llama_sampler_chain_default_params();
    sparams.no_perf = true;
    llama_sampler * sampler = llama_sampler_chain_init(sparams);
    llama_sampler_chain_add(sampler, llama_sampler_init_greedy());

    llama_batch_ext * batch = llama_batch_ext_init(sense->ctx);
    std::string generated;
    std::string pending;
    int n_generated = 0;
    const int limit = max_tokens > 0 ? max_tokens : 256;
    const int64_t t_decode = now_ms();

    while (n_generated < limit) {
        if (sense->cancel.load()) {
            break;
        }
        const llama_token token = llama_sampler_sample(sampler, sense->ctx, -1);
        if (llama_vocab_is_eog(sense->vocab, token)) {
            break;
        }
        char piece[256];
        const int32_t n_piece = llama_token_to_piece(
                sense->vocab, token, piece, sizeof(piece), 0, true);
        if (n_piece > 0) {
            pending.append(piece, static_cast<size_t>(n_piece));
        }
        ++n_generated;

        llama_batch_ext_clear(batch);
        const int32_t idx = llama_batch_ext_add_token(batch, 0, token);
        if (idx < 0) {
            LOGE("sense: batch refused a token");
            break;
        }
        const llama_pos pos = n_past;
        llama_batch_ext_set_pos(batch, idx, &pos);
        llama_batch_ext_set_output_logits(batch, idx, true);
        if (llama_process(sense->ctx, LLAMA_PROCESS_TYPE_DECODE, batch) != 0) {
            LOGE("sense: decode failed");
            break;
        }
        ++n_past;
    }
    const int64_t decode_ms = now_ms() - t_decode;

    generated = utf8_sanitize(pending);
    llama_batch_ext_free(batch);
    llama_sampler_free(sampler);

    if (stats_out != nullptr) {
        const int len = env->GetArrayLength(stats_out);
        const jint stats[4] = {
                static_cast<jint>(n_chunk_tokens),
                n_generated,
                static_cast<jint>(encode_ms),
                static_cast<jint>(decode_ms),
        };
        env->SetIntArrayRegion(stats_out, 0, len < 4 ? len : 4, stats);
    }

    LOGI("sense: %zu prompt tokens, %d generated, encode %lld ms, decode %lld ms",
         n_chunk_tokens, n_generated, static_cast<long long>(encode_ms),
         static_cast<long long>(decode_ms));
    LOGI("sense-run: exit in %lld ms total",
         (long long)(now_ms() - lock_start));
    return env->NewStringUTF(generated.c_str());
}

JNIEXPORT void JNICALL
Java_com_cycleuser_suishen_llm_SenseNative_nativeSenseCancel(JNIEnv *, jclass, jlong handle) {
    Sense * sense = reinterpret_cast<Sense *>(handle);
    if (sense != nullptr) {
        sense->cancel.store(true);
    }
}

JNIEXPORT void JNICALL
Java_com_cycleuser_suishen_llm_SenseNative_nativeSenseFree(JNIEnv *, jclass, jlong handle) {
    Sense * sense = reinterpret_cast<Sense *>(handle);
    if (sense == nullptr) {
        return;
    }
    {
        // Release under the lock, but do not destroy the mutex while holding it.
        std::lock_guard<std::mutex> guard(sense->mailbox);
        sense_clear(sense);
    }
    delete sense;
}

}  // extern "C"
