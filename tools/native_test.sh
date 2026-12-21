#!/usr/bin/env bash
# Builds llama.cpp (third_party/llama.cpp) and the executor's engine for this computer and
# runs the engine's tests. Nothing here says anything about the phone's speed.
#
#   tools/native_test.sh [stand-in.gguf]
#       app/src/test/cpp/ff_engine_test.cpp against a small GGUF model: the code around the
#       model (reuse of a common beginning, limits, cancel). Without a file it downloads a 1 MB
#       test model (stories260K, from ggml-org/models on Hugging Face) into build/native-test/.
#
#   tools/native_test.sh --model [model.gguf]
#       that, and then app/src/test/cpp/ff_model_test.cpp against the executor's own model
#       (docs/10) with real prompts from tools/tests/golden_v1: the answer docs/10 expects for
#       its example, and that going back to a checkpoint gives the answer of a cold start.
#       A file that is not there is downloaded (812 MB) and its SHA-256 checked
#       (tools/fetch_executor_model.sh); without a path it goes to build/native-test/.
set -euo pipefail

root="$(cd "$(dirname "$0")/.." && pwd)"
llama="$root/third_party/llama.cpp"
out="$root/build/native-test"
model=""
real=""
with_real=0
while [ $# -gt 0 ]; do
    case "$1" in
        --model)
            with_real=1
            if [ $# -gt 1 ] && [ "${2#--}" = "$2" ]; then real="$2"; shift; fi
            ;;
        *) model="$1" ;;
    esac
    shift
done

if [ ! -f "$llama/CMakeLists.txt" ]; then
    echo "third_party/llama.cpp is empty. Run: git submodule update --init --depth 1" >&2
    exit 2
fi
mkdir -p "$out"

launcher=()
if command -v ccache >/dev/null 2>&1; then
    launcher=(-DCMAKE_C_COMPILER_LAUNCHER=ccache -DCMAKE_CXX_COMPILER_LAUNCHER=ccache)
fi

cmake -S "$llama" -B "$out/llama" -DCMAKE_BUILD_TYPE=Release -DBUILD_SHARED_LIBS=OFF \
    -DLLAMA_BUILD_COMMON=OFF -DLLAMA_BUILD_TESTS=OFF -DLLAMA_BUILD_TOOLS=OFF -DLLAMA_BUILD_EXAMPLES=OFF \
    -DLLAMA_BUILD_SERVER=OFF -DLLAMA_BUILD_APP=OFF -DLLAMA_OPENSSL=OFF -DGGML_OPENMP=OFF -DGGML_NATIVE=OFF \
    "${launcher[@]}" >"$out/configure.log"
cmake --build "$out/llama" -j "$(nproc 2>/dev/null || echo 2)" >"$out/build.log"

libs=()
while IFS= read -r lib; do libs+=("$lib"); done < <(find "$out/llama/vendor" -name '*.a' 2>/dev/null | sort)
c++ -std=c++17 -O2 -Wall -Wextra \
    -I"$root/app/src/main/cpp" -I"$llama/include" -I"$llama/ggml/include" \
    "$root/app/src/main/cpp/ff_engine.cpp" "$root/app/src/test/cpp/ff_engine_test.cpp" \
    "$out/llama/src/libllama.a" "$out/llama/ggml/src/libggml.a" "$out/llama/ggml/src/libggml-cpu.a" \
    "$out/llama/ggml/src/libggml-base.a" "${libs[@]}" -lpthread -ldl -o "$out/ff_engine_test"
c++ -std=c++17 -O2 -Wall -Wextra \
    -I"$root/app/src/main/cpp" -I"$llama/include" -I"$llama/ggml/include" \
    "$root/app/src/main/cpp/ff_engine.cpp" "$root/app/src/test/cpp/ff_model_test.cpp" \
    "$out/llama/src/libllama.a" "$out/llama/ggml/src/libggml.a" "$out/llama/ggml/src/libggml-cpu.a" \
    "$out/llama/ggml/src/libggml-base.a" "${libs[@]}" -lpthread -ldl -o "$out/ff_model_test"

if [ -z "$model" ]; then
    model="$out/stories260K.gguf"
    if [ ! -s "$model" ]; then
        curl -fsSL -o "$model" https://huggingface.co/ggml-org/models/resolve/main/tinyllamas/stories260K.gguf
    fi
fi
"$out/ff_engine_test" "$model"

if [ "$with_real" = 1 ]; then
    if [ -z "$real" ]; then real="$out/ff-exec-q35-08b-v1-Q8_0.gguf"; fi
    "$root/tools/fetch_executor_model.sh" "$real"
    "$out/ff_model_test" "$real" "$root/tools/tests/golden_v1"
fi
