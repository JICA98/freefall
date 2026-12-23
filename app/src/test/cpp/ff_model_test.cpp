// Host test of the engine with the executor's own model (docs/10) and its real prompts.
//
//   ff_model_test model.gguf golden_dir
//
// golden_dir is tools/tests/golden_v1: the prompts are built from the files there, which are
// what tools/executor_v1/to_v1.py writes. It checks that the model, read through this engine,
// gives the answer docs/10 expects for its example, and that going back to a checkpoint gives
// exactly the answer a cold start gives. It says nothing about the phone's speed.
#include <chrono>
#include <cstdio>
#include <fstream>
#include <sstream>
#include <string>
#include <thread>
#include <vector>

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

static std::string read(const std::string & path) {
    std::ifstream in(path, std::ios::binary);
    std::stringstream ss;
    ss << in.rdbuf();
    return ss.str();
}

struct Prompt {
    std::string text;
    std::vector<size_t> stable;  // the system part, and the user turn up to the previous actions
};

// The chat template of docs/10 around a user turn, as ModelPrompt.build does it in the app.
static Prompt prompt(const std::string & system, const std::string & user) {
    Prompt p;
    const std::string fixed = "<|im_start|>system\n" + system + "<|im_end|>\n<|im_start|>user\n";
    p.text = fixed + user + "<|im_end|>\n<|im_start|>assistant\n<think>\n\n</think>\n\n";
    p.stable.push_back(fixed.size());
    const std::string mark = "\"last\":[";
    const size_t at = user.find(mark);
    if (at != std::string::npos) p.stable.push_back(fixed.size() + at + mark.size());
    return p;
}

static const int MAX_TOKENS = 48;

static ff::Result cold(const std::string & model, const Prompt & p) {
    ff::Engine e;
    const std::string err = e.load(model, 2048, 4, 512);
    if (!err.empty()) printf("cold load failed: %s\n", err.c_str());
    return e.run(p.text, MAX_TOKENS);
}

int main(int argc, char ** argv) {
    if (argc < 3) {
        printf("usage: %s model.gguf golden_dir\n", argv[0]);
        return 2;
    }
    const std::string model = argv[1];
    const std::string dir = argv[2];
    ff::Engine::init(nullptr);

    const std::string system = read(dir + "/system_v1.txt");
    const std::string example = read(dir + "/01-docs10-example.user.txt");
    const std::string other = read(dir + "/02-settings-search-keyboard.user.txt");
    CHECK(!system.empty() && !example.empty() && !other.empty(), "golden files are missing in %s", dir.c_str());
    if (failures) return 1;

    const Prompt a = prompt(system, example);
    CHECK(a.text == read(dir + "/example.prompt.txt"), "the prompt built here is not example.prompt.txt");
    // The same task on a screen that has changed: the last element is gone.
    std::string fewer = example.substr(0, example.rfind('\n'));
    const size_t n_at = fewer.find("\"n\":9");
    CHECK(n_at != std::string::npos, "the example's header has no n:9");
    if (n_at != std::string::npos) fewer.replace(n_at, 5, "\"n\":8");
    const Prompt b = prompt(system, fewer);
    // Another task on another screen: only the system part is shared.
    const Prompt c = prompt(system, other);

    ff::Engine e;
    const std::string err = e.load(model, 2048, 4, 512);
    CHECK(err.empty(), "load: %s", err.c_str());
    if (!err.empty()) return 1;
    printf("model: %s\n", e.describe().c_str());

    // 1. The example of docs/10 gives the answer docs/10 expects.
    const ff::Result r1 = e.run(a.text, MAX_TOKENS, a.stable);
    CHECK(r1.code == ff::OK, "example: %d %s", r1.code, r1.text.c_str());
    CHECK(r1.cached_tokens == 0, "first run reports %d cached tokens", r1.cached_tokens);
    CHECK(r1.text == "{\"a\":[{\"open_app\":\"HelloTalk\"}]}", "the example's answer is '%s'", r1.text.c_str());
    printf("docs/10 example: %d prompt tokens, answer %s\n", r1.prompt_tokens, r1.text.c_str());
    const bool marks = r1.checkpoints > 0;  // a model that needs checkpoints
    printf("this model %s checkpoints (%d kept)\n", marks ? "needs" : "does not need", r1.checkpoints);

    // 2. The same prompt again: the stable start comes from the cache, the answer is the same.
    const ff::Result r2 = e.run(a.text, MAX_TOKENS, a.stable);
    CHECK(r2.code == ff::OK && r2.text == r1.text, "same prompt again: %d '%s'", r2.code, r2.text.c_str());
    CHECK(r2.cached_tokens > 100 && r2.cached_tokens < r2.prompt_tokens, "same prompt again: %d of %d cached", r2.cached_tokens, r2.prompt_tokens);
    printf("same prompt again: %d of %d tokens from the cache\n", r2.cached_tokens, r2.prompt_tokens);

    // 3. Same task, changed screen: as much reused, and exactly the answer of a cold start.
    const ff::Result r3 = e.run(b.text, MAX_TOKENS, b.stable);
    const ff::Result r3c = cold(model, b);
    CHECK(r3.code == ff::OK && r3c.code == ff::OK, "changed screen: %d / %d", r3.code, r3c.code);
    CHECK(r3.cached_tokens >= r2.cached_tokens, "changed screen: %d cached, the same prompt had %d", r3.cached_tokens, r2.cached_tokens);
    CHECK(r3c.cached_tokens == 0, "a cold run reports cached tokens");
    CHECK(r3.text == r3c.text, "changed screen: warm '%s' / cold '%s'", r3.text.c_str(), r3c.text.c_str());
    printf("changed screen: %d of %d from the cache, answer %s\n", r3.cached_tokens, r3.prompt_tokens, r3.text.c_str());

    // 4. Another task: the system part is still reused, and the answer is the cold answer.
    const ff::Result r4 = e.run(c.text, MAX_TOKENS, c.stable);
    const ff::Result r4c = cold(model, c);
    CHECK(r4.code == ff::OK && r4c.code == ff::OK, "another task: %d / %d", r4.code, r4c.code);
    CHECK(r4.cached_tokens > 100 && r4.cached_tokens < r3.cached_tokens, "another task: %d cached (the same task had %d)", r4.cached_tokens, r3.cached_tokens);
    CHECK(r4.text == r4c.text, "another task: warm '%s' / cold '%s'", r4.text.c_str(), r4c.text.c_str());
    printf("another task: %d of %d from the cache, answer %s\n", r4.cached_tokens, r4.prompt_tokens, r4.text.c_str());

    // 5. Back to the first task.
    const ff::Result r5 = e.run(a.text, MAX_TOKENS, a.stable);
    CHECK(r5.code == ff::OK && r5.text == r1.text, "back to the example: %d '%s'", r5.code, r5.text.c_str());
    CHECK(r5.cached_tokens > 100, "back to the example: %d cached", r5.cached_tokens);

    // 6. Without the marks the answer must not change either, whatever is or is not reused.
    const ff::Result r6 = e.run(b.text, MAX_TOKENS);
    CHECK(r6.code == ff::OK && r6.text == r3c.text, "no marks: %d warm '%s' / cold '%s'", r6.code, r6.text.c_str(), r3c.text.c_str());
    printf("without marks: %d of %d from the cache\n", r6.cached_tokens, r6.prompt_tokens);

    // 7. Cancel in the middle of a prompt, then the cache must still be right.
    bool aborted = false;
    for (int attempt = 0; attempt < 40 && !aborted; attempt++) {
        e.run(a.text, 1, a.stable);  // so that `c` has to be decoded again
        std::thread t([&] {
            std::this_thread::sleep_for(std::chrono::milliseconds(20 + 40 * (attempt % 10)));
            e.cancel();
        });
        const ff::Result rc = e.run(c.text, MAX_TOKENS, c.stable);
        t.join();
        if (rc.code == ff::ABORTED) aborted = true;
        else CHECK(rc.code == ff::OK, "cancel attempt gave %d", rc.code);
    }
    CHECK(aborted, "cancel never interrupted a run in 40 attempts");
    const ff::Result r7 = e.run(c.text, MAX_TOKENS, c.stable);
    CHECK(r7.code == ff::OK && r7.text == r4c.text, "after a cancel: %d warm '%s' / cold '%s'", r7.code, r7.text.c_str(), r4c.text.c_str());
    const ff::Result r8 = e.run(b.text, MAX_TOKENS, b.stable);
    CHECK(r8.code == ff::OK && r8.text == r3c.text, "after a cancel, other task: %d warm '%s' / cold '%s'", r8.code, r8.text.c_str(), r3c.text.c_str());

    const std::string home = read(dir + "/04-settings-home.user.txt");

    // The prompt's budget is kept in tokens (docs/12). The unit tests count with the table
    // tools/tests/golden_v1/token_counts.tsv, which the reference converter wrote with the
    // model's tokenizer.json; here the tokenizer the app really uses has to agree, row by row.
    {
        std::istringstream table(read(dir + "/token_counts.tsv"));
        std::string row;
        int rows = 0, differ = 0;
        while (std::getline(table, row, '\n')) {
            const size_t tab = row.find('\t');
            if (tab == std::string::npos) continue;
            const int want = std::atoi(row.substr(0, tab).c_str());
            const int got = e.count_tokens(row.substr(tab + 1) + "\n");
            rows++;
            if (got != want) {
                if (differ++ < 5) printf("FAIL token count: llama.cpp %d, table %d for: %s\n", got, want, row.substr(tab + 1).c_str());
            }
        }
        CHECK(rows > 500, "token_counts.tsv has only %d rows", rows);
        CHECK(differ == 0, "%d of %d lines are counted differently by llama.cpp", differ, rows);
        printf("token counts: llama.cpp agrees with the table on %d of %d lines\n", rows - differ, rows);
        // A whole prompt is as many tokens as run() says, and a user turn's lines as many as their sum.
        CHECK(e.count_tokens(a.text) == r1.prompt_tokens, "the example: count_tokens %d, run() %d", e.count_tokens(a.text), r1.prompt_tokens);
        const std::string lines = home.substr(home.find('\n') + 1) + "\n";
        int sum = 0;
        std::istringstream each(lines);
        while (std::getline(each, row, '\n')) sum += e.count_tokens(row + "\n");
        CHECK(sum == e.count_tokens(lines) && sum == 216, "Settings home: %d by line, %d together (the table says 216)", sum, e.count_tokens(lines));
    }

    // A row that is on the screen is tapped: "Open Internet" on the Network & internet page.
    const std::string network = read(dir + "/06-settings-network.user.txt");
    CHECK(network.find("\"subgoal\":\"Open Internet\"") != std::string::npos && network.find("\ne4 btn \"Internet;") != std::string::npos,
          "06-settings-network is not the screen this check is about");
    const Prompt n = prompt(system, network);
    const ff::Result r9 = e.run(n.text, MAX_TOKENS, n.stable);
    CHECK(r9.code == ff::OK && r9.text == "{\"a\":[{\"tap\":\"e4\"}]}", "a row that is on the screen: %d '%s'", r9.code, r9.text.c_str());
    printf("a row that is on the screen: %d of %d from the cache, answer %s\n", r9.cached_tokens, r9.prompt_tokens, r9.text.c_str());

    // A row that is not on the screen: on the Settings home screen, "Open Display" is below the
    // fold. What the model answers here is printed and is not what passes the test, because it is
    // a matter of the model and not of this engine: v1 tapped the list, v2 scrolled (down or up,
    // so close that the number of threads decided), and v5 answers "back", which would leave
    // Settings (DEVIATIONS item 91). The engine's part is checked: one whole action comes out,
    // and it is the answer of a cold start.
    CHECK(home.find("\"subgoal\":\"Open Display\"") != std::string::npos && home.find("Display;") == std::string::npos,
          "04-settings-home is not the screen this check is about");
    const Prompt d = prompt(system, home);
    const ff::Result r10 = e.run(d.text, MAX_TOKENS, d.stable);
    const ff::Result r10c = cold(model, d);
    CHECK(r10.code == ff::OK && r10.text.rfind("{\"a\":[{", 0) == 0 && r10.text.size() > 2 && r10.text.compare(r10.text.size() - 2, 2, "]}") == 0,
          "target below the fold: %d '%s'", r10.code, r10.text.c_str());
    CHECK(r10c.code == ff::OK && r10.text == r10c.text, "target below the fold: warm '%s' / cold '%s'", r10.text.c_str(), r10c.text.c_str());
    printf("target below the fold: %d of %d from the cache, answer %s (%s)\n", r10.cached_tokens, r10.prompt_tokens, r10.text.c_str(),
           r10.text.find("\"scroll\"") != std::string::npos ? "a scroll" : "NOT a scroll: see DEVIATIONS item 91");

    printf(failures == 0 ? "model test: all checks passed\n" : "model test: %d check(s) FAILED\n", failures);
    return failures == 0 ? 0 : 1;
}
