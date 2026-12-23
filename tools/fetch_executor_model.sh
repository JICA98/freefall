#!/usr/bin/env bash
# Fetches the executor's model, v5 (the Q8_0 GGUF of jica98/ff-exec-q35-08b-v5 on
# Hugging Face, 812 MB) and checks its SHA-256. A file that is already there and has the right
# hash is left alone; a download that was cut off continues.
#
#   tools/fetch_executor_model.sh <destination file>
set -euo pipefail

dest="${1:?usage: tools/fetch_executor_model.sh <destination file>}"
url="https://huggingface.co/jica98/ff-exec-q35-08b-v5/resolve/main/ff-exec-q35-08b-v5-Q8_0.gguf"
want="3bab52f65256cc21fae2dc1bd4dcb5cd3becef310bb0d6a46c68b40b66d3c16e"

sum() { sha256sum "$1" | cut -d' ' -f1; }

if [ -s "$dest" ] && [ "$(sum "$dest")" = "$want" ]; then
    echo "model is there: $dest"
    exit 0
fi
if [ -s "$dest" ]; then
    # Some other file, for example another version of the model: it is not written over.
    echo "$dest exists and is not this model (its SHA-256 is $(sum "$dest")); move it away or give another name" >&2
    exit 1
fi
mkdir -p "$(dirname "$dest")"
curl -fL --retry 4 --retry-delay 5 -C - -o "$dest.part" "$url"
got="$(sum "$dest.part")"
if [ "$got" != "$want" ]; then
    rm -f "$dest.part"
    echo "the downloaded file's SHA-256 is $got, not $want; it was deleted" >&2
    exit 1
fi
mv "$dest.part" "$dest"
echo "model downloaded and checked: $dest"
