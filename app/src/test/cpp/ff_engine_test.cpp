// Host test of the engine with a small GGUF model of the plain kind, one that can drop the end
// of a sequence (tools/native_test.sh fetches a 1 MB one). The executor's own model cannot, and
// reuses its cache through checkpoints: that is ff_model_test.cpp.
// It checks the logic around the model, not the model: that a reused prefix gives exactly the
// answer a cold start gives, how many tokens are reported as cached, limits, and cancel.
#include <chrono>
#include <cstdio>
#include <string>
#include <thread>

#include "ff_engine.h"

static int failures = 0;

#define CHECK(cond, ...)                         \
    do {                                         \
        if (!(cond)) {                           \
            failures++;                          \
            printf("FAIL %s:%d: ", __FILE__, __LINE__); \
            printf(__VA_ARGS__);                 \
            printf("\n");                        \
        }                                        \
    } while (0)

static ff::Result cold(const std::string & model, const std::string & prompt, int max_tokens, int n_batch) {
    ff::Engine e;
    const std::string err = e.load(model, 4096, 2, n_batch);
    if (!err.empty()) printf("cold load failed: %s\n", err.c_str());
    return e.run(prompt, max_tokens);
}

int main(int argc, char ** argv) {
    if (argc < 2) {
        printf("usage: %s model.gguf\n", argv[0]);
        return 2;
    }
    const std::string model = argv[1];
    ff::Engine::init(nullptr);

    const std::string a = "Once upon a time, there was a little girl named Lily. She loved to play outside in the sunshine.";
    const std::string b = "Once upon a time, there was a little girl named Lily. She had a big red ball and a small dog.";
    const std::string c = "The cat sat on the mat and looked at the bird.";

    ff::Engine e;
    CHECK(!e.loaded(), "loaded before load");
    ff::Result none = e.run(a, 8);
    CHECK(none.code == ff::NOT_LOADED, "run without a model gave %d", none.code);
    CHECK(e.describe().empty(), "describe without a model");

    CHECK(!e.load("/nonexistent/model.gguf", 512, 2, 64).empty(), "a missing file loaded");
    const std::string err = e.load(model, 4096, 2, 16);
    CHECK(err.empty(), "load: %s", err.c_str());
    if (!err.empty()) return 1;
    CHECK(e.loaded(), "not loaded after load");
    CHECK(!e.load(model, 4096, 2, 16).empty(), "a second load was accepted");
    printf("model: %s\n", e.describe().c_str());

    // 1. Cold, then the same prompt again: everything but the last token comes from the cache.
    ff::Result r1 = e.run(a, 12);
    CHECK(r1.code == ff::OK, "first run: %d %s", r1.code, r1.text.c_str());
    CHECK(r1.cached_tokens == 0, "first run reports %d cached tokens", r1.cached_tokens);
    CHECK(r1.prompt_tokens > 10, "prompt has only %d tokens", r1.prompt_tokens);
    CHECK(r1.generated_tokens > 0 && r1.generated_tokens <= 12, "generated %d tokens", r1.generated_tokens);
    ff::Result r2 = e.run(a, 12);
    CHECK(r2.code == ff::OK, "second run: %d", r2.code);
    CHECK(r2.cached_tokens == r1.prompt_tokens - 1, "same prompt: %d of %d cached", r2.cached_tokens, r1.prompt_tokens);
    CHECK(r2.text == r1.text, "same prompt, different answer: '%s' / '%s'", r1.text.c_str(), r2.text.c_str());
    printf("same prompt twice: %d tokens, cached %d then %d, answer '%s'\n", r1.prompt_tokens, r1.cached_tokens, r2.cached_tokens, r1.text.c_str());

    // 2. A prompt that shares a beginning: part is reused, and the answer is the cold answer.
    ff::Result r3 = e.run(b, 12);
    ff::Result r3c = cold(model, b, 12, 16);
    CHECK(r3.code == ff::OK && r3c.code == ff::OK, "shared prefix: %d / %d", r3.code, r3c.code);
    CHECK(r3.cached_tokens > 5 && r3.cached_tokens < r3.prompt_tokens - 1, "shared prefix: %d of %d cached", r3.cached_tokens, r3.prompt_tokens);
    CHECK(r3c.cached_tokens == 0, "cold run reports cached tokens");
    CHECK(r3.text == r3c.text, "shared prefix: warm '%s' / cold '%s'", r3.text.c_str(), r3c.text.c_str());
    printf("shared beginning: %d of %d cached, answer '%s'\n", r3.cached_tokens, r3.prompt_tokens, r3.text.c_str());

    // 3. Nothing in common: (almost) nothing reused, same answer as cold. Batch size differs on purpose.
    ff::Result r4 = e.run(c, 12);
    ff::Result r4c = cold(model, c, 12, 512);
    CHECK(r4.code == ff::OK, "different prompt: %d", r4.code);
    CHECK(r4.cached_tokens <= 1, "different prompt: %d cached", r4.cached_tokens);
    CHECK(r4.text == r4c.text, "different prompt: warm '%s' / cold '%s'", r4.text.c_str(), r4c.text.c_str());

    // 4. Back to the first prompt after the cache held something else.
    ff::Result r5 = e.run(a, 12);
    CHECK(r5.text == r1.text, "back to the first prompt: '%s' / '%s'", r5.text.c_str(), r1.text.c_str());

    // 5. Too long for the context.
    std::string huge;
    for (int i = 0; i < 2000; i++) huge += "the dog and the cat ran to the big tree. ";
    ff::Result r6 = e.run(huge, 12);
    CHECK(r6.code == ff::TOO_LONG, "a huge prompt gave %d", r6.code);
    ff::Result r7 = e.run(a, 12);
    CHECK(r7.code == ff::OK && r7.text == r1.text, "after a refused prompt: %d '%s'", r7.code, r7.text.c_str());

    // 6. max_tokens is a hard limit.
    ff::Result r8 = e.run(a, 3);
    CHECK(r8.generated_tokens <= 3, "max 3 gave %d tokens", r8.generated_tokens);

    // 7. Cancel in the middle, then the cache must still be right.
    std::string longer;
    for (int i = 0; i < 4; i++) longer += b + " ";
    bool aborted = false;
    for (int attempt = 0; attempt < 200 && !aborted; attempt++) {
        e.run(c, 1);  // so that `longer` has to be decoded again
        std::thread t([&] {
            std::this_thread::sleep_for(std::chrono::microseconds(50 * (attempt % 20)));
            e.cancel();
        });
        ff::Result rc = e.run(longer, 40);
        t.join();
        if (rc.code == ff::ABORTED) aborted = true;
        else CHECK(rc.code == ff::OK, "cancel attempt gave %d", rc.code);
    }
    CHECK(aborted, "cancel never interrupted a run in 200 attempts");
    ff::Result r9 = e.run(b, 12);
    CHECK(r9.code == ff::OK && r9.text == r3c.text, "after a cancel: %d warm '%s' / cold '%s'", r9.code, r9.text.c_str(), r3c.text.c_str());

    // 8. Another thread count (Android changed the allowed cores): the model still answers
    //    the same prompt; a count below 1 is ignored.
    e.set_threads(1);
    ff::Result r9b = e.run(c, 12);
    e.set_threads(0);
    e.set_threads(2);
    ff::Result r9c = e.run(c, 12);
    CHECK(r9b.code == ff::OK && r9c.code == ff::OK && r9b.prompt_tokens == r9c.prompt_tokens && r9b.prompt_tokens > 0,
          "after a change of threads: %d and %d, %d and %d prompt tokens", r9b.code, r9c.code, r9b.prompt_tokens, r9c.prompt_tokens);

    // 9. Counting tokens (the prompt's budget is kept with it): what run() reports for a prompt
    //    without the start token this stand-in model puts in front (the executor's model has
    //    none), nothing for nothing, and more for more.
    const int n_c = e.count_tokens(c);
    CHECK(n_c == r9c.prompt_tokens || n_c + 1 == r9c.prompt_tokens, "count_tokens says %d, run() said %d prompt tokens", n_c, r9c.prompt_tokens);
    CHECK(e.count_tokens("") == 0, "the empty text has %d tokens", e.count_tokens(""));
    CHECK(e.count_tokens(c + c) > n_c, "twice the text does not have more tokens");

    e.unload();
    CHECK(!e.loaded(), "still loaded after unload");
    e.set_threads(2);  // no model: nothing happens
    CHECK(e.count_tokens(a) == -1, "count_tokens without a model gave %d", e.count_tokens(a));
    CHECK(e.run(a, 4).code == ff::NOT_LOADED, "run after unload");
    CHECK(e.load(model, 4096, 2, 16).empty(), "load after unload");
    ff::Result r10 = e.run(a, 12);
    CHECK(r10.text == r1.text && r10.cached_tokens == 0, "after a reload: '%s', cached %d", r10.text.c_str(), r10.cached_tokens);

    printf(failures == 0 ? "native engine test: all checks passed\n" : "native engine test: %d check(s) FAILED\n", failures);
    return failures == 0 ? 0 : 1;
}
