#!/usr/bin/env bash
# Fetches the executor's model of docs/11 (the Q8_0 GGUF of jica98/ff-exec-q35-08b-v2 on
# Hugging Face, 812 MB) and checks its SHA-256. A file that is already there and has the right
# hash is left alone; a download that was cut off continues.
#
#   tools/fetch_executor_model.sh <destination file>
set -euo pipefail

dest="${1:?usage: tools/fetch_executor_model.sh <destination file>}"
url="https://huggingface.co/jica98/ff-exec-q35-08b-v2/resolve/main/ff-exec-q35-08b-v2-Q8_0.gguf"
want="6722a5398d2107e5b24cf4061613fd1ffd52dc306047a978248a3361a26d9cb6"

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
