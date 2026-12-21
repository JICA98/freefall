// The on-device executor's model engine (docs/09 §3): one llama.cpp model and one context,
// kept warm, with the common prefix of consecutive prompts reused from the KV cache.
//
// Some model families (the executor's own Qwen3.5 is one) keep a running state next to the KV
// cache and cannot drop the end of a sequence. For those the engine saves that state at the
// places the caller says stay the same from prompt to prompt, and goes back to the latest such
// place that still fits when the next prompt parts ways with the cache.
// No JNI in here, so the same code runs in a host test (tools/native_test.sh).
#pragma once

#include <atomic>
#include <cstdint>
#include <mutex>
#include <string>
#include <vector>

struct llama_model;
struct llama_context;
struct llama_sampler;
struct llama_batch_ext;

namespace ff {

enum Code : int {
    OK = 0,
    NOT_LOADED = 1,
    TOO_LONG = 2,    // prompt + answer do not fit in the context
    ABORTED = 3,     // cancel() was called while it ran
    FAILED = 4,
};

struct Result {
    int code = OK;
    std::string text;          // the answer, or what went wrong
    int prompt_tokens = 0;     // tokens of the whole prompt
    int cached_tokens = 0;     // of those, taken from the KV cache
    int checkpoints = 0;       // places the engine can go back to after this run (0 for models that need none)
    int generated_tokens = 0;
    int64_t tokenize_us = 0;
    int64_t prefill_us = 0;    // decoding the part of the prompt that was not cached
    int64_t generate_us = 0;
};

class Engine {
  public:
    // Once per process. backend_dir: where the ggml backend libraries are (Android: the app's
    // native library directory); null or empty when the backends are linked in.
    static void init(const char * backend_dir);

    // Pins the calling thread to these CPUs; threads it creates afterwards inherit that.
    // Returns false when the system refuses.
    static bool pin(const std::vector<int> & cpus);

    // Returns "" or what went wrong. Loads with mmap and creates the one context.
    std::string load(const std::string & path, int n_ctx, int n_threads, int n_batch);

    // Tokens of `text` as inside a prompt: the chat template's markers are one token each,
    // nothing is added at the ends. -1 when no model is loaded or the text cannot be tokenized.
    int count_tokens(const std::string & text);

    // Changes the thread count of the loaded model; the next run() uses it. No model: nothing.
    void set_threads(int n_threads);
    void unload();
    bool loaded();

    // Greedy decoding of at most max_tokens tokens after `prompt`, stopping at end of turn.
    // stable: byte lengths of beginnings of `prompt` that the next prompts are expected to share
    // (ascending; at most MAX_CHECKPOINTS are used). Only models that cannot drop the end of a
    // sequence need them; for the others the common beginning is found without help.
    Result run(const std::string & prompt, int max_tokens, const std::vector<size_t> & stable = {});

    static constexpr int MAX_CHECKPOINTS = 2;

    // Makes a run() in flight return ABORTED as soon as the current chunk allows. Any thread.
    void cancel();

    // "name | size | parameters | context", for the Settings screen. "" when nothing is loaded.
    std::string describe();

    ~Engine();

  private:
    bool decode(const int32_t * tokens, int n, int pos0, bool logits_last);
    void forget_from(int n_keep);
    bool save_checkpoint();
    void trim_checkpoints(int n_cached);

    // The running state after the first `pos` tokens of cache_.
    struct Checkpoint {
        int pos = 0;
        std::vector<uint8_t> data;
    };

    std::mutex mu_;
    llama_model * model_ = nullptr;
    llama_context * ctx_ = nullptr;
    llama_sampler * sampler_ = nullptr;
    llama_batch_ext * batch_ = nullptr;
    std::vector<int32_t> cache_;   // the tokens the KV cache holds for sequence 0, in order
    std::vector<Checkpoint> checkpoints_;  // ascending by pos; every pos <= cache_.size()
    bool recurrent_ = false;       // the model cannot drop the end of a sequence
    int n_ctx_ = 0;
    int n_batch_ = 0;
    int last_status_ = 0;
    std::atomic<bool> cancel_{false};
};

}  // namespace ff
