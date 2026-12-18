#!/usr/bin/env bash
set -euo pipefail
here=$(cd "$(dirname "$0")" && pwd)
out="$here/../../other/build/jiyue-tts"
export PYTHONPATH="$out/p1-deps${PYTHONPATH:+:$PYTHONPATH}"
python3 -B "$here/catalog.py" --check-active
# Cover all three model families, original resources and shared API.
(cd "$here" && python3 -B -m unittest -v test_android_abi test_jiyue_tts test_ifly_x40 \
    test_sg_front test_sogou_vocoder test_x40_features test_x40_recurrent test_x40_vocoder \
    test_tencent_probe test_voiceai_graph test_tx_front test_tx_ops test_tx_model test_tx_decoder test_tx_f0)
"${CC:-cc}" -std=c11 -Wall -Wextra -Werror -I"$out/generated" \
    "$here/sg_normalize.c" "$here/test_sg_normalize.c" -o "$out/host/test-normalize"
"$out/host/test-normalize"
"$here/smoke.sh"
