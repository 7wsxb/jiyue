"""Compile the fixed-offset character rules in Sogou's plain-text rule block."""

from functools import lru_cache
from pathlib import Path
import re
import struct

from catalog import DEFAULT_ROOT


SOURCE = DEFAULT_ROOT / "搜狗/公共资源/front/zh/dict.dat"
HEADER = Path(__file__).with_suffix(".h")
_TERM = re.compile(r'MatchChar\(\s*(-?[1-3])\s*,\s*\1\s*,\s*"([\u3000-\u9fff,]+)"\s*\)')


def rule_block(data):
    # v1.1.0 stores its character rules in a length-prefixed text section
    # embedded among binary tables. Never interpret a partial block.
    if data[:10] != b"\x06\0\0\0v1.1.0":
        raise ValueError("Unsupported Sogou dictionary version")
    start = data.index(b'begin char "')
    size, = struct.unpack_from("<I", data, start - 4)
    if size > len(data) - start:
        raise ValueError("Truncated Sogou context rules")
    block = data[start:start + size].decode().rstrip("\0").strip()
    if not block.endswith("\nend"):
        raise ValueError("Incomplete Sogou context rules")
    return block


def parse_punctuation(data):
    """Classify the punctuation recognized by the active puncoriginal rules."""
    definitions = re.findall(rb'^PUNCTUATION_(?:WEAK|MEDIUM|STRONG)\s+"([^"]+)"', data, re.M)
    if len(definitions) != 3 or not re.search(rb'^ +PUNCTUATION_STRICT +"puncoriginal"', data, re.M):
        raise ValueError("Unsupported punctuation definitions")
    marks = {c for definition in definitions for c in definition.decode().split("|")}
    if not all(len(c) == 1 for c in marks):
        raise ValueError("Expected single punctuation scalars")
    start = data.index(b"begin interpret puncoriginal")
    block = data[start:data.index(b"\nend", start)].decode().splitlines()[1:]
    lines = [s.strip() for s in block if s.strip() and not s.lstrip().startswith("//")]
    if not lines or lines.pop() != "true : str":
        raise ValueError("Unsupported punctuation default")
    groups = {"w": "", "m": ""}
    for line in lines:
        rule = re.fullmatch(r'MatchChar\(0,0,"([^"]+)"\)\s*:\s*([wm])', line)
        if not rule or not set(rule[1]) <= marks:
            raise ValueError(f"Unsupported punctuation rule {line!r}")
        groups[rule[2]] += rule[1]
        marks.difference_update(rule[1])
    groups["str"] = "".join(sorted(marks))
    return groups


@lru_cache(maxsize=1)
def punctuation():
    return parse_punctuation(SOURCE.read_bytes())


def parse_rules(block):
    """Keep complete, unambiguous MatchChar predicates in declaration order.

    Word segmentation, POS tests, ranges, multiple possible pronunciations
    and unconditional defaults require more of the original frontend.
    """
    result = {}
    for char, body in re.findall(r'begin char "(.)"\n(.*?)\nend', block, re.S):
        for line in body.splitlines():
            condition, _, reading = line.partition(":")
            reading = reading.strip()
            if not re.fullmatch("[a-z]+[1-5]", reading):
                continue
            matches = [_TERM.fullmatch(part.strip()) for part in condition.split("&")]
            if len(matches) > 3 or not all(matches):
                continue
            terms = tuple((int(m[1]), m[2].replace(",", "")) for m in matches)
            if len({pos for pos, _ in terms}) != len(terms):
                continue
            rules = result.setdefault(char, [])
            if (terms, reading) not in rules:
                rules.append((terms, reading))
    return result


@lru_cache(maxsize=1)
def rules():
    return parse_rules(rule_block(SOURCE.read_bytes()))


def apply_readings(text, readings, words=None):
    """Preserve known phrase readings, applying rules to isolated dictionary entries."""
    from pypinyin.seg.simpleseg import seg

    markers = {0x1b: None, 0x1c: None, 0x1d: None}
    context = text.translate(markers)
    index = offset = 0
    for word in seg(text) if words is None else words:
        for terms, reading in rules().get(word, ()):
            if all(0 <= offset + shift < len(context) and context[offset + shift] in allowed
                   for shift, allowed in terms):
                readings[index] = reading
                break
        index += len(word)
        offset += len(word.translate(markers))
    return readings


def render():
    from sg_dictionary import packed_syllable

    lines = [
        "/* Generated from Sogou dict.dat v1.1.0 by sg_context.py. */",
        *(f'static const unsigned sg_punc_{kind}[] = U"{marks}";'
          for kind, marks in punctuation().items()),
        "static const struct {",
        "    unsigned short scalar;",
        "    signed char shift[3];",
        "    unsigned reading;",
        "    const unsigned *allowed[3];",
        "} sg_context[] = {",
    ]
    for char, entries in sorted(rules().items()):
        for terms, reading in entries:
            shifts = ", ".join(str(pos) for pos, _ in terms)
            allowed = ", ".join(f'U"{chars}"' for _, chars in terms)
            lines.append(f"    {{U'{char}', {{{shifts}}}, 0x{packed_syllable(reading):06x}, "
                         f"{{{allowed}}}}}, /* {reading} */")
    return "\n".join([*lines, "};", ""])


if __name__ == "__main__":
    HEADER.write_text(render(), encoding="utf-8")
