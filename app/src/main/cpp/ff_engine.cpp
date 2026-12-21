#include "ff_engine.h"

#include <algorithm>
#include <cstdio>

#include "ggml-backend.h"
#include "llama.h"

#if defined(__linux__) || defined(__ANDROID__)
#include <sched.h>
#endif

namespace ff {

namespace {

bool abort_cb(void * data) { return static_cast<std::atomic<bool> *>(data)->load(std::memory_order_relaxed); }

void quiet_log(enum ggml_log_level level, const char * text, void *) {
    // llama.cpp is chatty while it loads; only errors are worth a line.
    if (level == GGML_LOG_LEVEL_ERROR) fputs(text, stderr);
}

}  // namespace

void Engine::init(const char * backend_dir) {
    static std::once_flag once;
    std::string dir = backend_dir ? backend_dir : "";
    std::call_once(once, [dir] {
        llama_log_set(quiet_log, nullptr);
        llama_backend_init();
        if (!dir.empty()) ggml_backend_load_all_from_path(dir.c_str());
    });
}

bool Engine::pin(const std::vector<int> & cpus) {
#if defined(__linux__) || defined(__ANDROID__)
    if (cpus.empty()) return false;
    cpu_set_t set;
    CPU_ZERO(&set);
    for (int c : cpus) {
        if (c >= 0 && c < CPU_SETSIZE) CPU_SET(c, &set);
    }
    return sched_setaffinity(0, sizeof(set), &set) == 0;
#else
    (void) cpus;
    return false;
#endif
}

Engine::~Engine() { unload(); }

bool Engine::loaded() {
    std::lock_guard<std::mutex> lock(mu_);
    return ctx_ != nullptr;
}

std::string Engine::load(const std::string & path, int n_ctx, int n_threads, int n_batch) {
    std::lock_guard<std::mutex> lock(mu_);
    if (ctx_ != nullptr) return "a model is already loaded";

    llama_model_params mp = llama_model_default_params();
    mp.n_gpu_layers = 0;  // CPU only (docs/09: no usable GPU or NPU path on the test phone)
    mp.load_mode = LLAMA_LOAD_MODE_MMAP;  // mapped, not copied: a warm reload is quick
    model_ = llama_model_load_from_file(path.c_str(), mp);
    if (model_ == nullptr) return "the model file could not be loaded";

    llama_context_params cp = llama_context_default_params();
    const int trained = llama_model_n_ctx_train(model_);
    if (trained > 0 && n_ctx > trained) n_ctx = trained;
    cp.n_ctx = static_cast<uint32_t>(n_ctx);
    cp.n_batch = static_cast<uint32_t>(std::min(n_batch, n_ctx));
    cp.n_ubatch = cp.n_batch;
    cp.n_seq_max = 1;
    cp.n_threads = n_threads;
    cp.n_threads_batch = n_threads;
    cp.abort_callback = abort_cb;
    cp.abort_callback_data = &cancel_;
    cp.no_perf = true;
    ctx_ = llama_init_from_model(model_, cp);
    if (ctx_ == nullptr) {
        llama_model_free(model_);
        model_ = nullptr;
        return "the model's context could not be created (not enough memory?)";
    }
    n_ctx_ = static_cast<int>(llama_n_ctx(ctx_));
    n_batch_ = static_cast<int>(cp.n_batch);

    sampler_ = llama_sampler_chain_init(llama_sampler_chain_default_params());
    llama_sampler_chain_add(sampler_, llama_sampler_init_greedy());  // temperature 0
    batch_ = llama_batch_ext_init(ctx_);
    cache_.clear();
    checkpoints_.clear();
    recurrent_ = llama_model_is_recurrent(model_) || llama_model_is_hybrid(model_);
    return "";
}

int Engine::count_tokens(const std::string & text) {
    std::lock_guard<std::mutex> lock(mu_);
    if (model_ == nullptr) return -1;
    if (text.empty()) return 0;
    const llama_vocab * vocab = llama_model_get_vocab(model_);
    // With no room given, llama_tokenize answers with minus the number of tokens it needs.
    const int n = llama_tokenize(vocab, text.data(), static_cast<int32_t>(text.size()), nullptr, 0, false, true);
    if (n == INT32_MIN) return -1;
    return n < 0 ? -n : n;
}

void Engine::set_threads(int n_threads) {
    std::lock_guard<std::mutex> lock(mu_);
    if (ctx_ == nullptr || n_threads < 1) return;
    llama_set_n_threads(ctx_, n_threads, n_threads);
}

void Engine::unload() {
    cancel_.store(true);
    std::lock_guard<std::mutex> lock(mu_);
    if (batch_ != nullptr) llama_batch_ext_free(batch_);
    if (sampler_ != nullptr) llama_sampler_free(sampler_);
    if (ctx_ != nullptr) llama_free(ctx_);
    if (model_ != nullptr) llama_model_free(model_);
    batch_ = nullptr;
    sampler_ = nullptr;
    ctx_ = nullptr;
    model_ = nullptr;
    cache_.clear();
    checkpoints_.clear();
    cancel_.store(false);
}

void Engine::cancel() { cancel_.store(true); }

std::string Engine::describe() {
    std::lock_guard<std::mutex> lock(mu_);
    if (model_ == nullptr) return "";
    char name[256] = {0};
    if (llama_model_meta_val_str(model_, "general.name", name, sizeof(name)) <= 0) {
        llama_model_desc(model_, name, sizeof(name));
    }
    char out[512];
    snprintf(out, sizeof(out), "%s | %.0f MB | %.2f B parameters | context %d", name,
             static_cast<double>(llama_model_size(model_)) / (1024.0 * 1024.0),
             static_cast<double>(llama_model_n_params(model_)) / 1e9, n_ctx_);
    return out;
}

// Drops everything after the first n_keep tokens from the model's memory, or more than that
// when the model cannot go back to exactly there: then to the latest checkpoint that lies
// within those tokens, and without one to nothing. cache_ says what is left.
void Engine::forget_from(int n_keep) {
    llama_memory_t mem = llama_get_memory(ctx_);
    if (n_keep > 0 && llama_memory_seq_rm(mem, 0, n_keep, -1)) {
        cache_.resize(static_cast<size_t>(n_keep));
        trim_checkpoints(n_keep);
        return;
    }
    // Model families with a running state cannot drop part of a sequence.
    for (int i = static_cast<int>(checkpoints_.size()) - 1; n_keep > 0 && i >= 0; i--) {
        const Checkpoint & c = checkpoints_[static_cast<size_t>(i)];
        if (c.pos > n_keep) continue;
        const size_t got = llama_state_seq_set_data_ext(ctx_, c.data.data(), c.data.size(), 0, LLAMA_STATE_SEQ_FLAGS_PARTIAL_ONLY);
        // The running state is back at c.pos; the KV cache still has what came after it.
        if (got == c.data.size() && llama_memory_seq_rm(mem, 0, c.pos, -1)) {
            cache_.resize(static_cast<size_t>(c.pos));
            trim_checkpoints(c.pos);
            return;
        }
        break;  // the state may be half written: start again from nothing
    }
    llama_memory_clear(mem, true);
    cache_.clear();
    checkpoints_.clear();
}

// Remembers the running state as it is now, after all of cache_.
bool Engine::save_checkpoint() {
    const size_t size = llama_state_seq_get_size_ext(ctx_, 0, LLAMA_STATE_SEQ_FLAGS_PARTIAL_ONLY);
    if (size == 0) return false;
    Checkpoint c;
    c.pos = static_cast<int>(cache_.size());
    c.data.resize(size);
    const size_t got = llama_state_seq_get_data_ext(ctx_, c.data.data(), size, 0, LLAMA_STATE_SEQ_FLAGS_PARTIAL_ONLY);
    if (got == 0 || got > size) return false;
    c.data.resize(got);
    trim_checkpoints(c.pos - 1);  // one checkpoint per place
    checkpoints_.push_back(std::move(c));
    return true;
}

// Forgets the checkpoints that lie beyond what the cache holds.
void Engine::trim_checkpoints(int n_cached) {
    while (!checkpoints_.empty() && checkpoints_.back().pos > n_cached) checkpoints_.pop_back();
}

// Decodes n tokens at positions pos0… in chunks of at most n_batch_. On success they are in
// the KV cache and in cache_. On failure the cache is as it was before the call.
bool Engine::decode(const int32_t * tokens, int n, int pos0, bool logits_last) {
    const int before = static_cast<int>(cache_.size());
    for (int done = 0; done < n;) {
        const int chunk = std::min(n_batch_, n - done);
        llama_batch_ext_clear(batch_);
        for (int i = 0; i < chunk; i++) {
            const int32_t idx = llama_batch_ext_add_token(batch_, 0, tokens[done + i]);
            const llama_pos pos = pos0 + done + i;
            if (idx < 0 || !llama_batch_ext_set_pos(batch_, idx, &pos)) {
                last_status_ = -1;
                forget_from(before);
                return false;
            }
            if (logits_last && done + i == n - 1) llama_batch_ext_set_output_logits(batch_, idx, true);
        }
        last_status_ = llama_process(ctx_, LLAMA_PROCESS_TYPE_DECODE, batch_);
        if (last_status_ != 0) {
            // An abort or a fatal error can leave part of the chunk behind.
            forget_from(before);
            return false;
        }
        done += chunk;
    }
    cache_.insert(cache_.end(), tokens, tokens + n);
    return true;
}

Result Engine::run(const std::string & prompt, int max_tokens, const std::vector<size_t> & stable) {
    std::lock_guard<std::mutex> lock(mu_);
    Result r;
    if (ctx_ == nullptr) {
        r.code = NOT_LOADED;
        r.text = "no model is loaded";
        return r;
    }
    cancel_.store(false);
    const llama_vocab * vocab = llama_model_get_vocab(model_);

    // 1. Tokens. The prompt carries the chat template's special tokens as text.
    const int64_t t0 = ggml_time_us();
    std::vector<llama_token> tokens(prompt.size() + 8);
    int n = llama_tokenize(vocab, prompt.data(), static_cast<int32_t>(prompt.size()), tokens.data(),
                           static_cast<int32_t>(tokens.size()), true, true);
    if (n < 0 && n != INT32_MIN) {
        tokens.resize(static_cast<size_t>(-n));
        n = llama_tokenize(vocab, prompt.data(), static_cast<int32_t>(prompt.size()), tokens.data(),
                           static_cast<int32_t>(tokens.size()), true, true);
    }
    if (n <= 0) {
        r.code = FAILED;
        r.text = "the prompt could not be tokenized";
        return r;
    }
    tokens.resize(static_cast<size_t>(n));
    r.prompt_tokens = n;
    const int64_t t1 = ggml_time_us();
    r.tokenize_us = t1 - t0;
    if (max_tokens < 1) max_tokens = 1;
    if (n + max_tokens > n_ctx_) {
        r.code = TOO_LONG;
        char msg[96];
        snprintf(msg, sizeof(msg), "the prompt has %d tokens; with the answer that is more than the context of %d", n, n_ctx_);
        r.text = msg;
        return r;
    }

    // 2. Reuse the common prefix. At least the last token is decoded again: its logits are
    //    what the first answer token is picked from.
    int keep = 0;
    const int lim = std::min(n - 1, static_cast<int>(cache_.size()));
    while (keep < lim && cache_[static_cast<size_t>(keep)] == tokens[static_cast<size_t>(keep)]) keep++;
    if (keep < static_cast<int>(cache_.size())) forget_from(keep);
    keep = static_cast<int>(cache_.size());
    r.cached_tokens = keep;

    // 3. Where to leave checkpoints on the way: where the tokens of a stable beginning end.
    //    A token at such an end can come out differently with what follows it, so the place
    //    is where the two token lists stop agreeing, not the length of the shorter one.
    std::vector<int> marks;
    if (recurrent_) {
        for (size_t bytes : stable) {
            if (bytes == 0 || bytes >= prompt.size() || static_cast<int>(marks.size()) >= MAX_CHECKPOINTS) continue;
            std::vector<llama_token> head(bytes + 8);
            const int hn = llama_tokenize(vocab, prompt.data(), static_cast<int32_t>(bytes), head.data(),
                                          static_cast<int32_t>(head.size()), true, true);
            if (hn <= 0) continue;
            int same = 0;
            while (same < hn && same < n - 1 && head[static_cast<size_t>(same)] == tokens[static_cast<size_t>(same)]) same++;
            const bool have = std::any_of(checkpoints_.begin(), checkpoints_.end(), [same](const Checkpoint & c) { return c.pos == same; });
            if (same > keep && !have && (marks.empty() || same > marks.back())) marks.push_back(same);
        }
        // Checkpoints at places this prompt does not ask for are from another task: make room.
        if (!marks.empty() && static_cast<int>(checkpoints_.size() + marks.size()) > MAX_CHECKPOINTS) {
            checkpoints_.erase(checkpoints_.begin(), checkpoints_.begin() +
                               static_cast<long>(checkpoints_.size() + marks.size() - MAX_CHECKPOINTS));
        }
    }

    // 4. Prefill: the rest of the prompt, stopping at each mark to save the state.
    bool ok = true;
    for (int mark : marks) {
        const int at = static_cast<int>(cache_.size());
        ok = decode(tokens.data() + at, mark - at, at, false);
        if (!ok) break;
        save_checkpoint();  // without one the next prompt is decoded from the start, as before
    }
    if (ok) {
        const int at = static_cast<int>(cache_.size());
        ok = decode(tokens.data() + at, n - at, at, true);
    }
    r.checkpoints = static_cast<int>(checkpoints_.size());
    if (!ok) {
        r.prefill_us = ggml_time_us() - t1;
        r.code = cancel_.load() ? ABORTED : FAILED;
        char msg[64];
        snprintf(msg, sizeof(msg), "decoding the prompt failed (%d)", last_status_);
        r.text = cancel_.load() ? "cancelled" : msg;
        return r;
    }
    const int64_t t2 = ggml_time_us();
    r.prefill_us = t2 - t1;

    // 5. Generate, greedy.
    std::string out;
    for (int i = 0; i < max_tokens; i++) {
        const llama_token tok = llama_sampler_sample(sampler_, ctx_, -1);
        if (llama_vocab_is_eog(vocab, tok)) break;
        char piece[256];
        const int len = llama_token_to_piece(vocab, tok, piece, sizeof(piece), 0, false);
        if (len > 0) out.append(piece, static_cast<size_t>(len));
        r.generated_tokens++;
        if (i == max_tokens - 1) break;  // nothing will be sampled after it
        if (!decode(&tok, 1, static_cast<int>(cache_.size()), true)) {
            r.generate_us = ggml_time_us() - t2;
            r.code = cancel_.load() ? ABORTED : FAILED;
            r.text = cancel_.load() ? "cancelled" : "decoding the answer failed";
            return r;
        }
    }
    r.generate_us = ggml_time_us() - t2;
    r.text = out;
    return r;
}

}  // namespace ff
