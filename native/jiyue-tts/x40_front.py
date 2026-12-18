"""Mandarin and English labels for the X40 reference pipeline."""

import re
import unicodedata

from pypinyin import Style, lazy_pinyin
from pypinyin.contrib.tone_convert import to_finals, to_initials

from sg_dictionary import CMU_PHONES, english_words
from sogou_front import mandarin_word_ends

# Local labels, before expansion to the question table's Mandarin namespace.
_INVENTORY = """
z c s j q x zh ch sh r b p f d t g k h m n l
a o uo e i u v ai ei uei ao ou iou ie ve er an ian uan van en in uen vn
ang iang uang eng ing ong iong ueng ii iii ia iao ua uai
""".split()
PHONE_ID = {p: i for i, p in enumerate(_INVENTORY, 54)}
SP, SIL = 49, 50


def syllable_ids(syllable):
    special = {"hm": [71, 114], "m": [114], "n": [115], "ng": [116], "yo": [117]}
    if syllable in special:
        return special[syllable]
    initial = to_initials(syllable, strict=True)
    final = to_finals(syllable, strict=True).replace("ü", "v")
    if final == "i" and initial in ("z", "c", "s"):
        final = "ii"
    elif final == "i" and initial in ("zh", "ch", "sh", "r"):
        final = "iii"
    if final not in PHONE_ID or PHONE_ID[final] < 75 or (initial and initial not in PHONE_ID):
        raise ValueError(f"Unsupported X40 syllable {syllable!r}")
    return ([PHONE_ID[initial]] if initial else []) + [PHONE_ID[final]]


# Local IDs 1..47 are X40's English inventory. Contractions and letter names
# follow the same CMUdict lookup as the existing offline English frontend.
_ENGLISH = """
s dh th z jh zh ch sh r f v b p d t g k hh dr tr m n l ng y w el
aa ah aw ay oo oy ao ae eh ey ar ax ow er ih ir iy uh ur uw
""".split()
CMU_TO_X40 = tuple(_ENGLISH.index(symbol.lower()) + 1 for symbol in CMU_PHONES)
_EY1 = bytes([CMU_PHONES.index("EY") | (2 << 6)])
_WORD = re.compile(r"([A-Za-z]+(?:'[A-Za-z]+)*)")


def _readings(word):
    dictionary = english_words()
    key = word.lower()
    if key in dictionary and not (word.isupper() and len(word) <= 3):
        yield dictionary[key]
    else:
        for letter in key:
            if letter != "'":
                yield _EY1 if letter == "a" else dictionary[letter]


def _english_syllables(reading):
    # Treat the last consonant between two vowel nuclei as the next onset.
    # CMUdict supplies lexical stress but does not mark syllable boundaries.
    vowels = [i for i, code in enumerate(reading) if code >> 6]
    start = 0
    for k, vowel in enumerate(vowels or [None]):
        stress = (reading[vowel] >> 6) - 1 if vowel is not None else 0
        end = len(reading)
        if k + 1 < len(vowels):
            end = max(vowel + 1, vowels[k + 1] - 1)
        ids = []
        for code in reading[start:end]:
            phone = CMU_TO_X40[code & 63]
            # CMU's unstressed AH0 is schwa, represented by AX.
            ids.append(39 if phone == 29 and stress == 0 else phone)
        yield ids, stress, end == len(reading)
        start = end


def _tokens(text):
    for i, chunk in enumerate(_WORD.split(text)):
        if i % 2:
            for reading in _readings(chunk):
                for phones, stress, end in _english_syllables(reading):
                    yield phones, stress, end, True
            continue
        ends = mandarin_word_ends(chunk)
        readings = lazy_pinyin(chunk, style=Style.TONE3, neutral_tone_with_five=True,
                               tone_sandhi=True, errors=list)
        for pos, token in enumerate(readings, 1):
            match = re.fullmatch(r"([a-zü]+)([1-5])", token)
            if match:
                yield syllable_ids(match[1]), int(match[2]), pos in ends, False
            elif len(token) == 1 and (token == "\x1b" or token.isspace()
                                      or unicodedata.category(token).startswith("P")):
                yield token
            else:
                raise ValueError(f"Unsupported X40 input at {token!r}")


def phones_for_text(text):
    """Return X40 ID/tone (or stress) pairs and approximate break levels.

    Break 1 ends a word-internal English syllable. Levels 2 and above
    delimit larger units. No vendor text engine is needed.
    """
    phones, breaks = [(SIL, 0)], [0]
    position, group_size, pending = 0, 0, 0
    for token in _tokens(text):
        if isinstance(token, str):
            if token in "。？！.!?…\n":
                pending = 10
            elif token in "，、,;；：:":
                pending = max(pending, 8)
            elif token == "\x1d":
                pending = max(pending, 4)
            elif token == "\x1b" and len(phones) > 1 and not pending:
                breaks[-1] = 2
                group_size = 0
            continue
        if pending and len(phones) > 1:
            breaks[-1] = pending
            phones.append((SP, 0))
            breaks.append(0)
            position = group_size = 0
        pending = 0
        ids, tone, word_end, english = token
        if english and phones[-1][0] >= 54:
            breaks[-1] = max(2, breaks[-1])
        for phone in ids:
            phones.append((phone, tone))
            breaks.append(0)
        position += 1
        if english:
            position %= 4
            group_size = position % 2
            breaks[-1] = (4 if position == 0 else 2) if word_end else 1
        else:
            group_size += 1
            if word_end and group_size >= 2:
                breaks[-1] = 4 if position >= 4 else 2
                group_size = 0
                if position >= 4:
                    position = 0
    if len(phones) == 1:
        raise ValueError("No speakable X40 text")
    breaks[-1] = 10
    phones.append((SIL, 0))
    breaks.append(0)
    return phones, breaks
