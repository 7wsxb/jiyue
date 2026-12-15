#!/usr/bin/env bash
set -euo pipefail

here=$(cd "$(dirname "$0")" && pwd)
root=$(cd "$here/../.." && pwd)
out="$root/other/build/jiyue-tts"
export PYTHONPATH="$out/p1-deps${PYTHONPATH:+:$PYTHONPATH}"
python3 -B "$here/sg_convert.py"
python3 -B "$here/sg_dictionary.py"
python3 -B "$here/x40_convert.py"
python3 -B "$here/x40_features.py" --emit-c "$out/generated/x40_tables.inc"
python3 -B "$here/tx_convert.py"
python3 -B "$here/tx_front.py" --emit-c "$out/generated/tx_tables.inc"
exec bash "$here/compile.sh" "$out"
