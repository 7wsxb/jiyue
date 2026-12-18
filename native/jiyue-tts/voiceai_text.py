"""Local text reference for the 16 kHz and 22.05 kHz VoiceAI inventories.

Number readings follow the reader's sg_normalize.c. Tone sandhi, word
boundaries and pronunciations are local approximations, without an SDK.
"""
from datetime import date
import re

_DIGITS = "零一二三四五六七八九"
_SPELL = str.maketrans("0123456789", _DIGITS)
_WIDTH = {ord(c): ord(c) - 0xfee0 for c in "０１２３４５６７８９．％＋－"}
_WIDTH.update({i: i - 0xfee0 for i in (*range(0xff21, 0xff3b), *range(0xff41, 0xff5b))})
_DATE = re.compile(r"(?<![0-9])([0-9]{4})([-/.])([0-9]{1,2})\2([0-9]{1,2})(?![0-9])")
_CLOCK = re.compile(r"(?<![0-9¥￥+\-])(?<![0-9][:：∶])([0-9]{1,2})[:：∶]([0-9]{2})"
                    r"(?:[:：∶]([0-9]{2}))?(?![0-9]|[:：∶][0-9])"
                    r"(?:[ \t]*([AaPp])[Mm](?![A-Za-z]))?")
_NUMBER = re.compile(r"(?P<sign>(?<![0-9])[+-])?(?P<yuan>[¥￥])?"
                     r"(?P<int>[0-9]{1,3}(?:,[0-9]{3})+(?![0-9])|[0-9]+)"
                     r"(?:\.(?P<frac>[0-9]+))?(?P<unit>%|[万亿]?元|[万亿])?")
_HAN = r"[〇\u3400-\u4dbf\u4e00-\u9fff\ue815-\ue864\uf900-\ufaff\U00020000-\U000323af]"
_PARTS = re.compile(_HAN + r"+|[A-Za-z]+(?:'[A-Za-z]+)*|\s+|…+|—+|\.{3,}|.")
_SYLLABLE = re.compile(r"(zh|ch|sh|[bpmfdtnlgkhjqxrzcswy])?([a-z]+)([1-5])")
# A syllabic nasal has no dedicated final in either inventory.
_NASALS = {"n": "en", "ng": "eng", "m": "mu", "hm": "heng", "hng": "heng"}


def _cardinal(value, trim=False):
    if len(value) > 12 or (not trim and value[0] == "0"):
        return value.translate(_SPELL)
    result = []
    group = zero = False
    for pos, digit in zip(reversed(range(len(value))), value):
        if digit == "0":
            zero = bool(result)
        else:
            if zero:
                result.append("零")
            if result or digit != "1" or pos % 4 != 1:
                result.append(_DIGITS[int(digit)])
            result.append(("", "十", "百", "千")[pos % 4])
            group, zero = True, False
        if not pos % 4 and group:
            result.append(("", "万", "亿")[pos // 4])
            group = zero = False
    return "".join(result) or "零"


def _date(match):
    year, _, month, day = match.groups()
    try:
        date(int(year), int(month), int(day))
    except ValueError:
        return match[0]
    suffix = "" if match.string.startswith(("日", "号"), match.end()) else "日"
    return (year.translate(_SPELL) + "年" + _cardinal(month, True) + "月"
            + _cardinal(day, True) + suffix)


def _clock(match):
    hour, minutes, seconds, tag = match.groups("")
    h, m, s = int(hour), int(minutes), int(seconds or "0")
    if h > 24 or m > 59 or s > 59 or (h == 24 and (m or s)) or (tag and not 1 <= h <= 12):
        return match[0]
    result = {"": "", "a": "上午", "p": "下午"}[tag.lower()]
    result += ("两" if h == 2 else _cardinal(hour, True)) + "点"
    if m:
        result += _cardinal(minutes) + "分"
    elif s:
        result += "过"
    elif tag:
        result += "整"
    if s:
        result += _cardinal(seconds, not m) + "秒"
    return result


def _number(match):
    sign, currency, whole, fraction, unit = match.groups("")
    whole = whole.replace(",", "")
    prefix = {"": "", "+": "正", "-": "负"}[sign]
    rest = match.string[match.end():match.end() + 1]
    if not unit and not currency and not fraction and (
            (len(whole) == 4 and rest == "年") or re.fullmatch(r"1[3-9][0-9]{9}", whole)):
        return prefix + whole.translate(_SPELL)
    if (currency or unit == "元") and unit in ("", "元") and len(fraction) <= 2:
        jiao, fen = map(int, fraction.ljust(2, "0"))
        nonzero = bool(whole.strip("0"))
        result = _cardinal(whole, True) + "元" if nonzero or not (jiao or fen) else ""
        if jiao:
            result += _DIGITS[jiao] + "角"
        if fen:
            result += ("零" if nonzero and not jiao else "") + _DIGITS[fen] + "分"
        return prefix + result
    if unit == "%":
        prefix += "百分之"
        unit = ""
    result = _cardinal(whole, rest in ("月", "日", "号"))
    if fraction:
        result += "点" + fraction.translate(_SPELL)
    if currency and not unit.endswith("元"):
        unit += "元"
    return prefix + result + unit


def normalize(text):
    """Expand calendar dates, clocks, RMB, percentages, cardinals and phone numbers."""
    text = _DATE.sub(_date, text.translate(_WIDTH))
    return _NUMBER.sub(_number, _CLOCK.sub(_clock, text))


def _english(word):
    # Reuse the shared CMUdict byte format and letter-name fallback. Keep the
    # lexical stress on vowels, including AH0 which VoiceAI distinguishes.
    from sg_dictionary import CMU_PHONES
    from x40_front import _readings

    # The native dictionary only treats all-letter words as abbreviations.
    for i, reading in enumerate(_readings(word.lower() if "'" in word else word)):
        if i:
            yield "EN: "
        for code in reading:
            stress = code >> 6
            yield "EN:" + CMU_PHONES[code & 63] + (str(stress - 1) if stress else "")


def syllable_tokens(reading):
    base = reading[:-1]
    syllable = _NASALS.get(base, base) + reading[-1]
    match = _SYLLABLE.fullmatch(syllable)
    if not match:
        raise ValueError(f"unsupported Mandarin syllable: {reading}")
    initial, final, tone = match.groups()
    return initial or "Ø", final, tone


def tokenize(text):
    """Emit BOS, initial/final/tone or stressed English phones, PAD and EOS."""
    from pypinyin import Style, lazy_pinyin

    text = re.sub("(?<=[A-Za-z])’(?=[A-Za-z])", "'", normalize(text).strip())
    tokens = ["^"]
    spoken = english = False
    for found in _PARTS.finditer(text):
        part = found[0]
        if re.match(_HAN, part):
            if len(tokens) == 1:
                tokens.extend(["，", "_"])
            for reading in lazy_pinyin(part, style=Style.TONE3, neutral_tone_with_five=True,
                                        tone_sandhi=True, errors=list):
                tokens.extend(syllable_tokens(reading))
                tokens.append("_")
            spoken, english = True, False
        elif part.isascii() and part[0].isalpha():
            for phone in _english(part):
                tokens.extend([phone, "_"])
            spoken = english = True
        elif part.isspace():
            if "\n" in part or "\r" in part:
                tokens.extend(["<br>", "_"])
                english = False
            else:
                following = text[found.end():found.end() + 1]
                between_words = english and following.isascii() and following.isalpha()
                tokens.extend(["EN: " if between_words else " ", "_"])
        elif part in "。？！，、；：,.?!;:":
            tokens.extend(["EN:" + part if english and part.isascii() else part, "_"])
            english = english and part.isascii()
        elif part[0] in "—-….":
            tokens.extend(["…" if part[0] in "…." else "—", "_"])
            english = False
        elif part not in """“”‘’"'（）()[]{}·/\ufeff""" and not "\u3008" <= part <= "\u301b":
            raise ValueError(f"unsupported text: {part}")
    if not spoken:
        raise ValueError("no speakable text")
    return tokens + ["$"]
