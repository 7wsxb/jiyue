"""Exercise the freestanding C frontend against independent pypinyin labels."""

import ctypes as ct
import os
from pathlib import Path
from random import Random
import subprocess
import sys
from tempfile import TemporaryDirectory
import unittest

from pypinyin.constants import PHRASES_DICT, PINYIN_DICT

from sg_dictionary import DEFAULT_DEST, generate
from sogou_front import PHONE_ID, phonemes, split_pinyin


class FrontendTest(unittest.TestCase):
    @classmethod
    def setUpClass(cls):
        temp = TemporaryDirectory()
        cls.addClassCleanup(temp.cleanup)
        root = Path(temp.name)
        include = DEFAULT_DEST / "generated"
        if not (include / "sg_dictionary.h").is_file():
            generate(root)
            include = root / "generated"
        # No model weights are required for label generation.
        (root / "sg_offsets.h").touch()
        src = Path(__file__).with_name("sg_front.c")
        lib = root / "frontend.so"
        subprocess.run([os.environ.get("CC", "cc"), "-std=c11", "-O2", "-fPIC",
                        "-dynamiclib" if sys.platform == "darwin" else "-shared",
                        f"-I{root}", f"-I{include}", str(src), "-o", str(lib)], check=True)
        cls.front = ct.CDLL(str(lib)).sg_front
        cls.front.argtypes = [ct.c_char_p] + [ct.POINTER(ct.c_int)] * 3 + [ct.c_int]
        cls.front.restype = ct.c_int

    def labels(self, text, capacity=None):
        capacity = len(text) + 2 if capacity is None else capacity
        arrays = [(ct.c_int * (capacity + 1))() for _ in range(3)]
        for array in arrays:
            array[capacity] = -123
        count = self.front(text, *arrays, capacity)
        for array in arrays:
            self.assertEqual(array[capacity], -123)
        self.assertLessEqual(count, capacity)
        return count if count < 0 else list(zip(*(a[:count] for a in arrays)))

    def test_pronunciation(self):
        for syllable, expected in {
            "zi": ("z", "ii"), "si": ("s", "ii"), "zhi": ("zh", "iii"),
            "ri": ("r", "iii"), "shi": ("sh", "iii"), "qqq": None,
            "yun": ("", "vn"), "xue": ("x", "ve"), "nv": ("n", "v"),
            "qiu": ("q", "iou"), "hui": ("h", "uei"), "lun": ("l", "uen"),
        }.items():
            if expected is None:
                with self.assertRaises(ValueError):
                    split_pinyin(syllable)
            else:
                self.assertEqual(split_pinyin(syllable), expected)
        self.assertEqual(phonemes("你好！"), [
            ("sil", 0, 0), ("n", 2, 1), ("i", 2, 1), ("-", 0, 0),
            ("h", 3, 1), ("ao", 3, 1), ("/", 7, 0), ("sil", 0, 0),
        ])

    def test_c_labels(self):
        rng = Random(42)
        sentences = ["今天天气很好，我们一起去公园散步。", "重庆银行行长", "四是四，十是十。",
                     "极阅听书，欢迎使用。", "秋月与圆云，温柔吹过微风。", "𠀀", "嗯"]
        sentences += rng.sample(list(PHRASES_DICT), 1000)
        sentences += [chr(x) for x in rng.sample(list(PINYIN_DICT), 1000)]
        for text in sentences:
            expected = [(PHONE_ID[p], t, lang) for p, t, lang in phonemes(text)]
            self.assertEqual(self.labels(text.encode(), len(expected)), expected, text)
            self.assertEqual(self.labels(text.encode(), len(expected) - 1), -2, text)

    def test_english(self):
        self.assertEqual(self.labels(b"AI", 6), [
            (3, 0, 0), (108, 8, 2), (223, 7, 0), (101, 8, 2), (225, 7, 0), (3, 0, 0),
        ])
        mixed = self.labels("你好，Hello world！".encode(), 32)
        self.assertEqual([p for p, t, lang in mixed if t == 8 and lang == 2],
                         [111, 98, 116, 120, 131, 107, 116, 104])
        self.assertEqual(mixed.count((1, 0, 0)), 1)
        self.assertEqual(self.labels(b"xyzxyz", 64), self.labels(b"X Y Z X Y Z", 64))
        self.assertEqual(self.labels(b"WW", 8), -2)

    def test_silent_span(self):
        for raw in [b"", b" \t\n", "，。…！".encode(), "“”　".encode()]:
            self.assertEqual(self.labels(raw), [])

    def test_invalid_text(self):
        for raw in [b"\xc2", b"\xe2\x80", b"\x80", b"\xed\xbf\xbf",
                    b"\xe0\x81\x81", b"\xf4\x90\x80\x80", "猫🐱".encode()]:
            self.assertEqual(self.labels(raw), -1, raw)


if __name__ == "__main__":
    unittest.main()
