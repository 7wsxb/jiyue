"""Compile local pypinyin, CMUdict and Sogou letter-to-sound data."""

import argparse
from functools import lru_cache
from importlib.metadata import distribution
from pathlib import Path
import re
import struct

from pypinyin import Style, lazy_pinyin
from pypinyin.constants import PHRASES_DICT, PINYIN_DICT
from pypinyin.contrib.tone_convert import to_tone3

from catalog import BUILD as DEFAULT_DEST, DEFAULT_ROOT
from sg_lexicon import phrases, split_compound
from sogou_front import PHONE_ID, rhotic_final, split_pinyin


@lru_cache(None)
def packed_syllable(reading):
    initial, final = split_pinyin(reading[:-1])
    tone = int(reading[-1])
    if not 1 <= tone <= 5:
        raise ValueError(f"Invalid tone in {reading}")
    return PHONE_ID.get(initial, 0) << 16 | PHONE_ID[final] << 8 | tone


def array(name, values, kind="unsigned"):
    yield f"static const {kind} {name}[] = {{"
    width = 32 if kind == "unsigned char" else 12
    for start in range(0, len(values), width):
        yield "    " + ",".join(map(str, values[start:start + width])) + ","
    yield "};"


CMU_PHONES = ("AA AE AH AO AW AY B CH D DH EH ER EY F G HH IH IY JH K L M N NG "
              "OW OY P R S SH T TH UH UW V W Y Z ZH").split()


def mixed_english():
    """Read the mixed-language letter-to-sound trees from engdict.dat v0.2.0."""
    data = (DEFAULT_ROOT / "搜狗/公共资源/front/zh/engdict.dat").read_bytes()
    if data[:6] != b"v0.2.0":
        raise ValueError("Unknown Sogou English dictionary version")
    pos = 10

    def string():
        nonlocal pos
        size = data[pos]
        pos += size + 1
        return data[pos - size:pos].decode("ascii")

    def strings():
        nonlocal pos
        count = data[pos]
        pos += 1
        return [string() for _ in range(count)]

    abbreviations = {}
    for _ in range(struct.unpack_from("<I", data, 6)[0]):
        item = string()
        abbreviations.setdefault(item[:-1], item[-1])
    spell = sorted(k.lower() for k, v in abbreviations.items() if v == "0" and k.isupper())
    alphabet = strings()
    if alphabet != ["nothing", "#", "0", *"abcdefghijklmnopqrstuvwxyz"]:
        raise ValueError("Unexpected Sogou letter contexts")

    def encode(phone):
        vowel = phone[-1].isdigit()
        name = phone.rstrip("01").upper()
        return CMU_PHONES.index("AH" if name == "AX" else name) | (64 if vowel else 0)

    outputs = []
    for label in strings():
        phones = [] if label == "_epsilon_" else label.split("-")
        if len(phones) > 2:
            raise ValueError("Unexpected Sogou letter output")
        outputs.append(sum(encode(phone) << (8 * i) for i, phone in enumerate(phones)))
    if data[pos] != 26:
        raise ValueError("Expected 26 letter roots")
    *roots, count = struct.unpack_from("<27H", data, pos + 1)
    pos += 55
    nodes = data[pos:pos + count * 6]
    if len(nodes) != count * 6 or max(roots) >= count:
        raise ValueError("Invalid Sogou letter tree size")
    for feature, symbol, yes, no in struct.iter_unpack("<BBHH", nodes):
        if feature == 255:
            if symbol >= len(outputs):
                raise ValueError("Invalid Sogou letter output")
        elif not (1 <= feature <= 6 and symbol < len(alphabet) and max(yes, no) < count):
            raise ValueError("Invalid Sogou letter branch")
    yield from array("sg_lts_roots", roots, "unsigned short")
    yield from array("sg_lts_outputs", outputs, "unsigned short")
    yield from array("sg_lts_nodes", nodes, "unsigned char")
    width = max(map(len, spell)) + 1
    yield f"static const unsigned char sg_lts_spell[][{width}] = {{"
    for i in range(0, len(spell), 12):
        yield "    " + ",".join(f'"{word}"' for word in spell[i:i+12]) + ","
    yield "};"


@lru_cache(maxsize=1)
def english_words():
    """The low six bits index CMU_PHONES, the high two encode vowel stress + 1."""
    folder = distribution("cmudict").locate_file("cmudict/data")
    ids = {name: i for i, name in enumerate(CMU_PHONES)}

    def encode(phone):
        if phone[-1] in "012":
            return ids[phone[:-1]] | ((int(phone[-1]) + 1) << 6)
        return ids[phone]

    words = {}
    with (folder / "cmudict.dict").open(encoding="utf-8") as source:
        for line in source:
            parts = line.partition("#")[0].split()
            if not parts or not re.fullmatch("[a-z]+(?:'[a-z]+)*", parts[0]):
                continue
            words[parts[0]] = bytes(encode(p) for p in parts[1:])
    return words


def english(dest):
    package = distribution("cmudict")
    folder = package.locate_file("cmudict/data")
    notice = (folder / "LICENSE").read_text(encoding="utf-8")
    (dest / "cmudict-LICENSE.txt").write_text(notice, encoding="utf-8")
    words = english_words()
    # Store only the suffix that changed since the preceding word. Every
    # sixteenth entry starts a block that can be located by binary search.
    offsets, entries = [], bytearray()
    block = 16
    for i, (word, reading) in enumerate(sorted(words.items())):
        if i % block == 0:
            offsets.append(len(entries))
            previous = ""
        prefix = 0
        while prefix < len(previous) and previous[prefix] == word[prefix]:
            prefix += 1
        suffix = word[prefix:].encode("ascii")
        entries.extend((prefix, len(suffix), len(reading)))
        entries.extend(suffix)
        entries.extend(reading)
        previous = word
    offsets.append(len(entries))
    print(f"CMUdict: {len(words)} entries, {len(entries) + 4 * len(offsets)} bytes")
    return [
        f"/* CMUdict data from package {package.version}.", notice, "*/",
        "#define SG_EN_STRESS 1",
        f"#define SG_EN_MAX {max(map(len, words))}",
        *array("sg_en_offsets", offsets), *array("sg_en", entries, "unsigned char"),
    ]


def generate(dest):
    package = distribution("pypinyin")
    license_file = next(path for path in package.files if path.name == "LICENSE.txt"
                        or path.name == "LICENSE")
    notice = license_file.read_text(encoding="utf-8")
    pronunciations = {}
    offsets = [0]
    entries = []
    words = sorted([chr(cp) for cp in PINYIN_DICT] + list(PHRASES_DICT))
    for word in words:
        if len(word) == 1:
            reading = PINYIN_DICT[ord(word)].split(",")[0]
            readings = [to_tone3(reading, neutral_tone_with_five=True)]
        else:
            readings = lazy_pinyin(word, style=Style.TONE3, neutral_tone_with_five=True,
                                   tone_sandhi=True)
        if len(readings) != len(word):
            raise ValueError(f"Unexpected reading count for {word}")
        # The shared reading keeps the surface tone used by X40 and VoiceAI.
        # DurIAN distinguishes a sandhi third tone (6) from a lexical second
        # tone (2). Preserve this distinction before deduplicating syllables.
        lexical = (lazy_pinyin(word, style=Style.TONE3, neutral_tone_with_five=True)
                   if len(word) > 1 and any(r.endswith("2") for r in readings) else readings)
        for j, (char, reading) in enumerate(zip(word, readings)):
            packed = packed_syllable(reading)
            if reading.endswith("2") and lexical[j].endswith("3"):
                packed |= 1 << 24
            index = pronunciations.setdefault(packed, len(pronunciations))
            if index >= 4096 or ord(char) >= 1 << 20:
                raise ValueError("Dictionary entry exceeds the packed format")
            entries.append(ord(char) << 12 | index)
        offsets.append(len(entries))
    # The second index is only searched by DurIAN. Share the packed
    # pronunciations without changing word matches for either other engine.
    phrase_offsets = [len(entries)]
    for word, readings in sorted(phrases().items()):
        for i, (char, reading) in enumerate(zip(word, readings)):
            if reading == "er_1":
                final = rhotic_final(split_pinyin(readings[i-1][:-1])[1])
                packed = (1 << 25) | (PHONE_ID[final] << 8)
            else:
                initial, final = split_pinyin(reading[:-1])
                packed = PHONE_ID.get(initial, 0) << 16 | PHONE_ID[final] << 8 | int(reading[-1])
            if i == 1 and split_compound(word):
                packed |= 1 << 26
            code = pronunciations.setdefault(packed, len(pronunciations))
            if code >= 4096:
                raise ValueError("Too many Sogou pronunciations")
            entries.append(ord(char) << 12 | code)
        phrase_offsets.append(len(entries))
    output = dest / "generated/sg_dictionary.h"
    output.parent.mkdir(parents=True, exist_ok=True)
    (dest / "pypinyin-LICENSE.txt").write_text(notice, encoding="utf-8")
    lines = [
        f"/* Generated by sg_dictionary.py using pypinyin {package.version}.",
        notice, "*/",
        f"#define SG_MAX_WORD {max(map(len, words))}",
        *array("sg_syllables", list(pronunciations)),
        *array("sg_word_offsets", offsets),
        *array("sg_phrase_offsets", phrase_offsets),
        *array("sg_entries", entries),
        *english(dest),
        *mixed_english(),
    ]
    output.write_text("\n".join(lines) + "\n", encoding="utf-8")
    print(f"{output.name}: {len(words)} words, {len(pronunciations)} syllables")


if __name__ == "__main__":
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--dest", type=Path, default=DEFAULT_DEST)
    generate(parser.parse_args().dest)
