"""Offline Mandarin phoneme labels for the Sogou P1 reference."""

import re
import unicodedata

import numpy as np
from pypinyin import Style, lazy_pinyin
from pypinyin.contrib.tone_convert import to_finals, to_initials

# The encoder reserves 226 symbol channels followed by nine tone channels.
# IDs 70..221 contain rhotic finals and other languages unused here.
_PHONES = """
~ pau sp sil a ai an ang ao b c ch d e ei en eng er f g h i ia ian iang
iao ie ii iii in ing io iong iou iu j k l m n ng o ong ou p q r s sh t
u ua uai uan uang uei uen ueng ui un uo v van ve vn w x y z zh
""".split()
PHONE_ID = {phone: i for i, phone in enumerate(_PHONES)}
PHONE_ID.update({"-": 222, "*": 223, "#": 224, "/": 225})


def split_pinyin(syllable):
    """Restore contracted finals and distinguish the two apical vowels."""
    if syllable == "hm":
        return "h", "m"
    if syllable in ("n", "m", "ng"):
        return "", syllable
    if syllable == "yo":
        return "", "io"
    initial = to_initials(syllable, strict=True)
    final = to_finals(syllable, strict=True).replace("ü", "v")
    if final == "i":
        if initial in ("z", "c", "s"):
            final = "ii"
        elif initial in ("zh", "ch", "sh", "r"):
            final = "iii"
    if final not in PHONE_ID or (initial and initial not in PHONE_ID):
        raise ValueError(f"Unsupported Mandarin syllable {syllable!r}")
    return initial, final


def phonemes(text):
    """Return (phone, tone, language), including a boundary per syllable."""
    pending = False
    syllables = 0
    phones = []
    for item in lazy_pinyin(text, style=Style.TONE3, neutral_tone_with_five=True,
                            tone_sandhi=True, errors=lambda chars: list(chars)):
        match = re.fullmatch(r"([a-zü]+)([1-5])", item)
        if not match:
            if item.isspace() or unicodedata.category(item).startswith("P"):
                if item in "，。、,.;；：:！!？?…\n":
                    pending = True
                continue
            raise ValueError(f"Unsupported Mandarin text at {item!r}")
        if phones and pending:
            phones[-1] = ("/", 7, 0)
            phones.append(("pau", 0, 0))
            syllables = 0
        pending = False
        initial, final = split_pinyin(match[1])
        tone = int(match[2])
        if initial:
            phones.append((initial, tone, 1))
        phones.append((final, tone, 1))
        # Two-syllable rhythmic groups approximate missing prosodic boundaries.
        syllables += 1
        phones.append(("-", 0, 0) if syllables % 2 else ("*", 7, 0))
    if not phones:
        raise ValueError("No speakable Mandarin text")
    phones[-1] = ("/", 7, 0)
    return [("sil", 0, 0), *phones, ("sil", 0, 0)]


def frontend(text):
    """Return a float32 [N, 235] label matrix and integer [N] language IDs."""
    sequence = phonemes(text)
    labels = np.zeros((len(sequence), 235), dtype=np.float32)
    ids = np.empty(len(sequence), dtype=np.int32)
    for i, (phone, tone, language) in enumerate(sequence):
        labels[i, PHONE_ID[phone]] = 1
        labels[i, 226 + tone] = 1
        ids[i] = language
    return labels, ids
