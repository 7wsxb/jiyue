"""Offline Mandarin phoneme labels for the Sogou P1 reference."""

from itertools import accumulate
import re
import unicodedata

import numpy as np
from pypinyin import Style, lazy_pinyin
from pypinyin.constants import PHRASES_DICT
from pypinyin.contrib.tone_convert import to_finals, to_initials
from pypinyin.seg.simpleseg import seg

from sg_context import apply_readings, punctuation
from sg_lexicon import phrases, split_compound

# The encoder reserves 226 symbol channels followed by nine tone channels.
# The rhotic finals follow zh. English starts at 96.
_PHONES = """
~ pau sp sil a ai an ang ao b c ch d e ei en eng er f g h i ia ian iang
iao ie ii iii in ing io iong iou iu j k l m n ng o ong ou p q r s sh t
u ua uai uan uang uei uen ueng ui un uo v van ve vn w x y z zh
angr aor ar eir engr enr iangr ianr iaor iar ier ingr iour ir ongr or our
uangr uar ueir uir uor ur vanr ver vr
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


_WORD, _PHRASE, _PAUSE, _SPACE, _COMMA, _SENTENCE = range(1, 7)
_HAN = r"〇\u3400-\u9fff\uf900-\ufaff\U00020000-\U000323af"
_RUN = re.compile(rf"[{_HAN}][{_HAN}\x1b\x1d]*")


def mandarin_word_ends(text, words=None):
    """One-based fallback word ends for runs without lexical hints."""
    ends = set(accumulate(len(word) for word in (seg(text) if words is None else words)))
    for run in _RUN.finditer(text):
        if "\x1b" in run[0]:
            ends.difference_update(range(run.start() + 1, run.end() + 1))
    return ends


def _boundary(item):
    groups = punctuation()
    if item in ("\x1c", " "):
        return _SPACE
    if item in "\x1b(（":
        return _WORD
    if item == "\x1d":
        return _PHRASE
    if item in ",，":
        return _COMMA
    if item in "、…。：；！？;:!?\n":
        return _SENTENCE
    if item.isspace() or unicodedata.category(item).startswith("P") or any(
            item in marks for marks in groups.values()):
        return 0
    raise ValueError(f"Unsupported Mandarin text at {item!r}")


_RHOTIC = {"会": "ueir", "点": "iar", "那": "ar", "哪": "ar", "这": "er",
           "玩": "uar", "块": "uar", "花": "uar", "鸟": "iaor", "猫": "aor",
           "今": "ir", "事": "eir"}
_DIGITS = "零〇一二三四五六七八九十"

def rhotic_final(final):
    """The er_ suffix changes the preceding final without adding a syllable."""
    folded = {"ai": "a", "an": "a", "en": "ei", "ii": "ei", "iii": "ei",
              "in": "i", "ian": "ia", "uai": "ua", "uan": "ua", "uen": "uei"}
    return folded.get(final, final) + "r"


def _words(text):
    pos = 0
    dictionary = phrases()
    while pos < len(text):
        end = min(len(text), pos + 10)
        while end > pos+1 and text[pos:end] not in dictionary and text[pos:end] not in PHRASES_DICT:
            end -= 1
        yield text[pos:end]
        pos = end


def _rhotic(before, previous):
    return "ar" if previous == "孩" and before in ("小", "女") else _RHOTIC.get(previous)


def _end_group(size, char, before, rest):
    if not re.match(rf"[{_HAN}]", rest):
        return size >= 2
    nxt = rest[0]
    two = bool(re.match(rf"[{_HAN}]{{2}}", rest))
    if nxt == "儿" and _rhotic(before, char):
        return False
    if size == 1:
        if not two:
            return False
        if nxt in _DIGITS and rest[1] in _DIGITS and char not in "第" + _DIGITS:
            return True
        if rest[1] == char:
            return False
        if char == "去" or rest.startswith("什么") or (char in "他她" and nxt not in "在和的把就也"):
            return True
        if char in "我你听是":
            return nxt in "很不一" or len(next(_words(rest))) > 1
        return rest[1] in "过了" and bool(re.match(rf"[{_HAN}]", rest[2:])) and nxt != char
    if size == 2:
        if char in "了一" and before == nxt:
            return False
        if nxt in "的们了着过吗呀呢吧嘛啦" or (nxt in "年月日号章点元" and char in _DIGITS):
            return False
        if before in ("这", "那") and char in "个本只扇位":
            return False
        if not two and not ((nxt in "好您" and rest[1:2] and rest[1] in "、…。：；！？;:!?\n") or
                            nxt in "和与见说"):
            return False
    return not (size == 3 and before == "了" and nxt == "说")


def phonemes(text):
    """Return (phone, tone, language), including a boundary per syllable."""
    pending = 0
    syllables = 0
    phones = []
    words = list(_words(text))
    readings = []
    for word in words:
        if word in phrases():
            readings.extend(phrases()[word])
        else:
            kwargs = dict(style=Style.TONE3, neutral_tone_with_five=True, errors=list)
            base = lazy_pinyin(word, **kwargs)
            spoken = lazy_pinyin(word, tone_sandhi=True, **kwargs)
            readings.extend(r[:-1] + "6" if r.endswith("2") and b.endswith("3") else r
                            for r, b in zip(spoken, base))
    previous = before = ""
    first = 0
    ends = mandarin_word_ends(text, words)
    lexical_ends = set(accumulate(len(word) for word in words))
    starts = {1} | {end+1 for end in lexical_ends}
    unmarked = {p for end, word in zip(accumulate(map(len, words)), words)
                if end in ends for p in range(end - len(word)+1, end+1)}
    internal = set()
    for end, word in zip(accumulate(map(len, words)), words):
        if end not in ends:
            continue
        if split_compound(word):
            internal.add(end - 2)
        if len(word) == 3 and word.startswith("很"):
            internal.add(end - 2)
        if word.find("什么") > 0:
            internal.add(end - len(word) + word.index("什么"))
    for pos, item in enumerate(apply_readings(text, readings, words), 1):
        match = re.fullmatch(r"([a-zü]+|er_)([1-6])", item)
        if not match:
            pending = max(pending, _boundary(item))
            if item not in ("\x1b", "\x1d"):
                previous = before = ""
            continue
        if phones and pending:
            phones[-1] = ("/" if pending >= _COMMA else "*" if pending == _WORD else "#", 7, 0)
            if pending >= _PAUSE:
                phones.append(("sil" if pending == _SENTENCE else "pau", 0, 0))
                previous = before = ""
            syllables = 0
        pending = 0
        initial, final = split_pinyin(match[1].rstrip("_"))
        tone = int(match[2])
        char = text[pos-1]
        if char == "二":
            final = "ar"
        if char == "嗯" and item == "n2":
            final, tone = "en", 4
        if char == "上" and previous in ("早", "晚"):
            tone = 5
        if char == "过" and previous and previous in "吹流走路经":
            tone = 4
        singleton = pos in lexical_ends and (pos == 1 or pos - 1 in lexical_ends)
        if char == "朴" and singleton and text[pos:pos+1] in ("宝", "智", "有"):
            final, tone = "iao", 2
        if char == "儿" and previous and phones[-1][0] == "-":
            suffix = rhotic_final(phones[-2][0]) if item == "er_1" else (
                _rhotic(before, previous) if pos in lexical_ends else None)
            if suffix:
                phones[-2] = (suffix, phones[-2][1], 1)
                if pos in ends and _end_group(syllables, char, previous, text[pos:]):
                    phones[-1] = ("*", 7, 0)
                    syllables = 0
                previous = before = ""
                continue
        if previous:
            t = phones[first][1]
            decimal = previous == "点" and char in "零一二三四五六七八九"
            if t == 3 and tone in (3, 6) and (phones[-1][0] == "-" or
                                              (phones[-1][0] == "*" and (not before or decimal))):
                t = 6
            if previous == "不" and t == 4 and tone == 4:
                t = 2
            if previous == "一" and before != "第" and t != 5:
                digits = "零〇一二三四五六七八九"
                if before == char and char not in digits + "十":
                    t = 5
                elif t == 1 and char not in digits and (not before or before not in digits + "十"):
                    t = 2 if tone == 4 else 4
            for i in range(first, len(phones) - 1):
                phones[i] = (phones[i][0], t, 1)
        previous, before, first = char, previous, len(phones)
        if initial:
            phones.append((initial, tone, 1))
        phones.append((final, tone, 1))
        syllables += 1
        rest = text[pos:]
        edge = pos in internal or (pos in ends and _end_group(syllables, char, before, rest))
        if pos in starts and pos in unmarked and before:
            if syllables == 3 and before in "个本只扇位":
                edge = True
            if syllables == 2 and char in "上下进出" and before in "走跑跳爬冲飞":
                edge = True
        if syllables == 2 and pos + 1 in ends and re.match(r"[好您][、…。：；！？;:!?\n]", rest):
            edge = True
        if edge and syllables >= 2 and char not in _DIGITS and re.match(r"[零〇一二三四五六七八九]{3,}。", rest):
            pending = _PAUSE
        if char == "啊" and pos in ends and singleton:
            if (len(phones) == 1 and re.match(rf"[{_HAN}]{{2}}", rest)
                    and (not rest.startswith("啊啊") or rest.startswith("啊啊啊"))):
                pending = _PAUSE
            if before == char and rest.startswith(char):
                edge = False
        if edge:
            phones.append(("*", 7, 0))
            syllables = 0
        else:
            phones.append(("-", 0, 0))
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
