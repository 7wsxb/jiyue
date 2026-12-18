"""Decode the standard Mandarin phrase pronunciations of Sogou v1.1.0."""

from functools import lru_cache
import struct

from catalog import DEFAULT_ROOT
from sg_context import SOURCE


def _syllables():
    # The two relocation tables have the same ordered 411 syllables. The
    # read-only string segment of this ARM64 ELF is mapped at file offset 0.
    so = (DEFAULT_ROOT / "搜狗/动态库/arm64-v8a/libsgtts.so").read_bytes()
    if so[0x1d8:0x1ec].hex() != "e2917736d401f3b2876f0986b16d501a52692e2e":
        raise ValueError("Unsupported Sogou ARM64 syllable table")
    relocations = {address: target for address, kind, target in
                   struct.iter_unpack("<QQq", so[0x2e78:0x88150]) if kind == 1027}

    def decode(base):
        offsets = [relocations[base + 8*i] for i in range(411)]
        return tuple(so[o:so.index(0, o)].decode("ascii") for o in offsets)

    syllables = decode(0x4ad728)
    if syllables != decode(0x4aea38) or syllables[82:84] != ("er", "er_"):
        raise ValueError("Inconsistent Sogou syllables")
    return syllables


def _words(data):
    # Double-array trie. A child of state s is at slot s + 1 + byte.
    # A negative base at slot s is a terminal with value -base - 1.
    parents = {}
    terminals = {}
    for slot, (base, check) in enumerate(struct.iter_unpack("<ii", data)):
        if not slot or not check:
            continue
        if base < 0 and slot == check:
            terminals[-base - 1] = slot
        elif base > 0 and 1 <= slot - check <= 256 and base not in parents:
            parents[base] = (check, slot - check - 1)
        else:
            raise ValueError("Invalid Sogou phrase trie")
    for index in range(len(terminals)):
        node = terminals[index]
        key = bytearray()
        while node != 1:
            if len(key) >= 24 or node not in parents:
                raise ValueError("Invalid Sogou phrase key")
            node, byte = parents[node]
            key.append(byte)
        yield key[::-1].decode("utf8")


@lru_cache(maxsize=1)
def phrases():
    data = SOURCE.read_bytes()
    if data[:10] != b"\x06\0\0\0v1.1.0":
        raise ValueError("Unsupported Sogou dictionary version")
    pos = 10
    # Skip normalization, tokenization, prosody and the character lexicon.
    for _ in range(7):
        pos += 4 + struct.unpack_from("<I", data, pos)[0]
    pos += 4 + struct.unpack_from("<I", data, pos+4)[0] + 4
    pos += 4 + 2 * struct.unpack_from("<I", data, pos)[0]
    size, = struct.unpack_from("<I", data, pos)
    nodes = memoryview(data)[pos+4:pos+4+size]
    pos += 4 + size
    count, = struct.unpack_from("<I", data, pos)
    if size != 2820792 or count != 283688:
        raise ValueError("Unexpected Sogou phrase tables")
    codes = struct.unpack_from(f"<{count}h", data, pos+4)
    names = _syllables()
    dictionary = {}
    start = 0
    for word in _words(nodes):
        end = start + len(word)
        if codes[end] != -1 or not all(0 <= v < len(names)*6 for v in codes[start:end]):
            raise ValueError("Sogou phrase/reading alignment error")
        # er_ marks a rhotic suffix. Do not confuse it with lexical er2.
        dictionary[word] = tuple(names[v//6] + str(v%6 + 1) for v in codes[start:end])
        start = end + 1
    if len(dictionary) != 79880 or start != count:
        raise ValueError("Incomplete Sogou phrase data")
    return dictionary


def split_compound(word):
    """Estimate the middle boundary for idioms without splitting rhotic suffixes."""
    from pypinyin.constants import PHRASES_DICT

    return len(word) == 4 and "儿" not in word and word in phrases() and (
        word in PHRASES_DICT or word[:2] not in phrases() or word[2:] not in phrases())
