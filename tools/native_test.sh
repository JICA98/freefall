#!/usr/bin/env bash
# Builds llama.cpp (third_party/llama.cpp) and the executor's engine for this computer and
# runs app/src/test/cpp/ff_engine_test.cpp against a small GGUF model. It checks the code
# around the model (prefix reuse, limits, cancel), not the model and not the phone's speed.
#
#   tools/native_test.sh [model.gguf]
#
# Without a model it downloads a 1 MB test model (stories260K, from ggml-org/models on
# Hugging Face) into build/native-test/.
set -euo pipefail

root="$(cd "$(dirname "$0")/.." && pwd)"
llama="$root/third_party/llama.cpp"
out="$root/build/native-test"
model="${1:-}"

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

if [ -z "$model" ]; then
    model="$out/stories260K.gguf"
    if [ ! -s "$model" ]; then
        curl -fsSL -o "$model" https://huggingface.co/ggml-org/models/resolve/main/tinyllamas/stories260K.gguf
    fi
fi
"$out/ff_engine_test" "$model"
