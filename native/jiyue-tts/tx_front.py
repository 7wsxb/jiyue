"""Generate VoiceAI 16 kHz token IDs for the reader's shared lexicons."""

import argparse
from pathlib import Path

from pypinyin.constants import PINYIN_DICT, PHRASES_DICT
from pypinyin.contrib.tone_convert import to_tone3

from sg_dictionary import CMU_PHONES, array, english_words, packed_syllable
from voiceai_graph import load_profile, SPEAKERS
from voiceai_text import syllable_tokens


def emit_c(path):
    profiles = [load_profile(voice, "16k") for voice in SPEAKERS]
    ids = profiles[0].ids
    if any(profile.ids != ids for profile in profiles) or max(ids.values()) > 255:
        raise ValueError("VoiceAI 16 kHz mapping is not shared or no longer fits a byte")
    # Recover spellings like yuan, hui, jue and shi from the dictionary's
    # contracted, toneless phone pairs. Reject any ambiguous conversion.
    readings = {item.split(",")[0] for item in PINYIN_DICT.values()}
    readings.update(item[0] for word in PHRASES_DICT.values() for item in word)
    mapping = {}
    for raw in readings:
        reading = to_tone3(raw, neutral_tone_with_five=True)
        key = packed_syllable(reading) >> 8
        start, end, _ = syllable_tokens(reading)
        pair = ids[start], ids[end]
        if mapping.setdefault(key, pair) != pair or key > 65535:
            raise ValueError(f"Ambiguous or out-of-range Mandarin reading {reading}")
    cmu = [0] * 256
    for i, symbol in enumerate(CMU_PHONES):
        for stress, suffix in enumerate(("", "0", "1", "2")):
            cmu[i | stress << 6] = ids.get("EN:" + symbol + suffix, 0)
    if not all(cmu[code] for word in english_words().values() for code in word):
        raise ValueError("VoiceAI cannot represent all phones in the English dictionary")
    # All Chinese commas, colons, dashes and spaces share one ID in 16k.
    special = {"BOS": "^", "EOS": "$", "PAD": "_", "BR": "<br>", "SPACE": " ",
               "STOP": "。", "QUERY": "？", "EXCLAIM": "！", "EN_SPACE": "EN: ",
               "EN_COMMA": "EN:,", "EN_STOP": "EN:.", "EN_QUERY": "EN:?", "EN_EXCLAIM": "EN:!"}
    if ({ids[t] for t in "，,；;：:—…、 "} != {ids[" "]} or
            {ids["EN:" + t] for t in ",;:"} != {ids["EN:,"]}):
        raise ValueError("VoiceAI punctuation aliases changed")
    rows = ["/* Generated from the two supplied VoiceAI 16 kHz maps. */", "enum {"]
    rows.extend(f"    TX_{name} = {ids[token]}," for name, token in special.items())
    rows.extend(["};", *array("tx_tone", [ids[str(i)] for i in range(1, 6)], "uint8_t"),
                 *array("tx_cmu", cmu, "uint8_t"),
                 "static const struct tx_syllable tx_zh[] = {"])
    rows.extend(f"    {{{key}, {start}, {end}}}," for key, (start, end) in sorted(mapping.items()))
    rows.append("};")
    path.parent.mkdir(exist_ok=True, parents=True)
    path.write_text("\n".join(rows) + "\n", encoding="ascii")


if __name__ == "__main__":
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--emit-c", type=Path, required=True)
    emit_c(parser.parse_args().emit_c)
