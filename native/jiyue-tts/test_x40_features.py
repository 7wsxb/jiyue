"""Test the X40 feature layout, Mandarin contexts, C frontend and frame timing."""

import ctypes as ct
import hashlib
import os
from pathlib import Path
from random import Random
import struct
import subprocess
import sys
from tempfile import TemporaryDirectory
import unittest

import numpy as np
from pypinyin.constants import PHRASES_DICT, PINYIN_DICT

from sg_dictionary import DEFAULT_DEST, english_words, generate
from x40_features import (ACOUSTIC_DIM, DURATION_DIM, QUESTIONS, _GROUPS, duration_features,
                          emit_c, frame_features)
from x40_front import phones_for_text


class FeatureTest(unittest.TestCase):
    def test_original_layout(self):
        # ARM64 AEE e9726477…, question records at 0x44bfa0, class records
        # reached via the pointer/length table at virtual address 0x50fed0.
        encoded = b"".join(struct.pack("<ii", *record) for record in QUESTIONS)
        self.assertEqual(hashlib.sha256(encoded).hexdigest(),
                         "c34bdc920019e7fe78ae7d2b4e288fabbe1817a33b3b80b865b2073623efba47")
        classes = b"".join(bytes((len(group), *group)) for group in _GROUPS)
        self.assertEqual(hashlib.sha256(classes).hexdigest(),
                         "fb06cb8ebfa380416d0fd4b39a02106b370e36cbadb8ad09ed319a7eea4eb236")
        self.assertEqual(len(QUESTIONS), DURATION_DIM)
        self.assertEqual(QUESTIONS[ACOUSTIC_DIM:],
                         tuple((q, j) for q in range(6, 9) for j in range(101083, 101120)))

    def test_known_context(self):
        phones = [(50, 0), (73, 2), (79, 2), (71, 3), (85, 3), (50, 0)]
        matrix = duration_features(phones, [0, 0, 0, 0, 10, 0])
        self.assertEqual(matrix.shape, (6, 1009))
        self.assertEqual(matrix.dtype, np.uint8)
        self.assertEqual(set(np.unique(matrix)), {0, 1})
        # Current n, previous silence, next i and tones 2/3 for ni2 hao3.
        self.assertEqual(tuple(matrix[1, [2, 138, 301, 647, 662]]), (1, 1, 1, 1, 1))
        self.assertEqual(tuple(matrix[1, [1, 139, 648, 661]]), (0, 0, 0, 0))
        self.assertEqual(tuple(matrix[1, 722:727]), (1, 0, 0, 0, 0))
        self.assertEqual(tuple(matrix[2, 722:727]), (0, 0, 1, 0, 0))
        self.assertEqual(tuple(matrix[1, 727:730]), (0, 1, 1))
        self.assertFalse(matrix[:, [0x351, 0x35d, 0x369, 0x376]].any())
        self.assertFalse(matrix[1:-1, [0x394, 0x3b9, 0x3de]].any())

    def test_invalid_labels(self):
        for bad in [[(73, 2)], [(73, 2), (79, 1)], [(49, 2)], [(9, 3)], [(79, 0)]]:
            with self.assertRaises(ValueError):
                duration_features(bad)
        for bad in [[0], [2, 0], [0, 15]]:
            with self.assertRaises(ValueError):
                duration_features([(73, 2), (79, 2)], bad)
        for bad in [(0, 1, 0), (0, 0, 0, 1, -1)]:
            with self.assertRaises(ValueError):
                frame_features(bad, 0.1, 0.2)

    def test_english_stress_and_phone_ids(self):
        phones, breaks = phones_for_text("Hello world")
        self.assertEqual(phones, [(50, 0), (18, 0), (39, 0), (23, 1), (40, 1),
                                  (26, 1), (41, 1), (23, 1), (14, 1), (50, 0)])
        self.assertEqual(breaks, [0, 0, 1, 0, 2, 0, 0, 0, 10, 0])
        binary = duration_features(phones, breaks)
        self.assertEqual(tuple(binary[2, 651:654]), (1, 0, 0))
        self.assertEqual(tuple(binary[4, 651:654]), (0, 0, 1))
        self.assertEqual(tuple(binary[1, 891:895]), (1, 0, 0, 0))
        self.assertEqual(tuple(binary[2, 891:895]), (0, 1, 1, 1))
        self.assertFalse(binary[2, 644:650].any())
        self.assertEqual(phones_for_text("AI")[0], [(50, 0), (37, 1), (31, 1), (50, 0)])
        self.assertEqual(phones_for_text("xyzxyz"), phones_for_text("X Y Z X Y Z"))

    def test_frame_positions(self):
        features = frame_features([0, 2, 0, 1, 0], 0.125, 0.25)
        self.assertEqual(features.shape, (3, 11))
        np.testing.assert_array_equal(features[:, :5], np.eye(5)[[1, 1, 3]])
        np.testing.assert_allclose(features[:, 5:], [
            [0.25, 0.75, 0.5, 1, 1 / 3, 1],
            [0.25, 0.75, 1, 0.5, 2 / 3, 2 / 3],
            [0.125, 0.75, 1, 1, 1, 1 / 3],
        ])
        self.assertEqual(frame_features([0] * 5, 1, 1).shape, (0, 11))


class NativeFeatureTest(unittest.TestCase):
    @classmethod
    def setUpClass(cls):
        temp = TemporaryDirectory()
        cls.addClassCleanup(temp.cleanup)
        dst = Path(temp.name)
        src = Path(__file__).parent
        include = DEFAULT_DEST / "generated"
        header = include / "sg_dictionary.h"
        if not header.is_file() or b"#define SG_EN_STRESS" not in header.read_bytes():
            generate(dst)
            include = dst / "generated"
        (dst / "sg_offsets.h").touch()
        emit_c(dst / "x40_tables.inc")
        library = dst / "features.so"
        subprocess.run([os.environ.get("CC", "cc"), "-std=c11", "-O2", "-fPIC",
                        "-Wall", "-Wextra", "-Werror",
                        "-dynamiclib" if sys.platform == "darwin" else "-shared",
                        f"-I{dst}", f"-I{include}", str(src / "x40_features.c"),
                        str(src / "sg_front.c"), "-o", str(library)], check=True)
        native = ct.CDLL(str(library))
        cls.front = native.xf_labels_utf8
        cls.front.argtypes = [ct.c_char_p, ct.POINTER(ct.c_void_p)]
        cls.front.restype = ct.c_int
        cls.frames = native.xf_frame_features
        cls.frames.argtypes = [ct.POINTER(ct.c_int), ct.c_float, ct.c_float, ct.POINTER(ct.c_float)]
        cls.frames.restype = None
        cls.free = ct.CDLL(None).free
        cls.free.argtypes = [ct.c_void_p]
        cls.free.restype = None

    def labels(self, text):
        data = ct.c_void_p(1)
        n = self.front(text, ct.byref(data))
        if n <= 0:
            self.assertIsNone(data.value)
            return n
        try:
            self.assertLessEqual(n, 192)
            raw = ct.string_at(data, n * DURATION_DIM)
            return np.frombuffer(raw, dtype=np.uint8).reshape(n, DURATION_DIM)
        finally:
            self.free(data)

    def test_mandarin(self):
        rng = Random(171)
        texts = ["你好！", "极阅听书，欢迎使用。", "重庆银行行长", "四是四，十是十。",
                 "窗外的雨，轻轻地落在屋檐上。", "啊！你、我、他", "“你好！”……你好。",
                 "嗯，哟。", "一二三四五六七八九十", "啊" * 190, "你好" * 47]
        texts.extend(rng.sample(list(PHRASES_DICT), 100))
        texts.extend(chr(i) for i in rng.sample(list(PINYIN_DICT), 100))
        for text in texts:
            with self.subTest(text=text):
                expected = duration_features(*phones_for_text(text))
                np.testing.assert_array_equal(self.labels(text.encode()), expected)

    def test_dictionary_group_boundaries(self):
        for text, expected in (
                ("去重庆银行呀", [0, 0, 2, 0, 4, 10]), ("听一会儿呀", [0, 0, 0, 4, 10]),
                ("一会儿啊啊啊", [0, 0, 2, 0, 4, 10]),
                ("有中国特色的社会主义呀", [0] * 9 + [4, 10]),
                ("啊啊啊啊啊啊", [0, 2, 0, 4, 0, 10]),
                ("啊重庆，银行啊", [0, 0, 8, 0, 2, 10]),
                ("你好你好，嗯", [0, 2, 0, 8, 10])):
            with self.subTest(text=text):
                phones, breaks = phones_for_text(text)
                finals = [b for (phone, _), b in zip(phones, breaks) if phone >= 75]
                self.assertEqual(finals, expected)
                self.assertEqual(phones.count((49, 0)), text.count("，"))
                np.testing.assert_array_equal(self.labels(text.encode()), duration_features(phones, breaks))

        # A marker immediately after a four-syllable phrase still adds one SP.
        plain = self.labels("听一会儿去重庆".encode())
        marked = self.labels("听一会儿\x1d去重庆".encode())
        self.assertEqual(len(marked), len(plain) + 1)

    def test_lexical_hints_change_features_without_a_pause_phone(self):
        text = "雪\x1b终于\x1d停了，远处\x1b响起钟声。"
        phones, breaks = phones_for_text(text)
        self.assertEqual(phones.count((49, 0)), 2)
        finals = [b for (p, _), b in zip(phones, breaks) if p >= 75]
        self.assertEqual(finals, [2, 0, 4, 0, 8, 0, 2, 0, 0, 0, 10])
        np.testing.assert_array_equal(self.labels(text.encode()), duration_features(phones, breaks))

    def test_rejection_and_limits(self):
        for text in [b"", b" \t\n", "……，。".encode()]:
            self.assertEqual(self.labels(text), 0)
        for text in [None, b"\xc2", b"\xe0\x80", b"3", "表情🐱".encode()]:
            self.assertEqual(self.labels(text), -1)
        for text in ["啊" * 191, "你" * 96, "你" * 95 + "，啊", "W" * 500]:
            self.assertEqual(self.labels(text.encode()), -2)

    def test_mixed_and_english(self):
        texts = ["她说 Hello world，然后离开了。", "小明用 AI 听书。", "A", "a", "API",
                 "你好Reader", "测试未知词 xyzxyz", "Wow! Yes, it's OK.", "hello，世界。",
                 "People read novels every day.", "你好，OpenAI！", "AI 机器人，你好。",
                 "中央处理器 CPU 和 GPU。", "abc中文def", "John's book isn't on the shelf."]
        texts.extend(Random(180).sample(list(english_words()), 100))
        for text in texts:
            with self.subTest(text=text):
                expected = duration_features(*phones_for_text(text))
                np.testing.assert_array_equal(self.labels(text.encode()), expected)

    def test_native_frames(self):
        rng = Random(461)
        for _ in range(50):
            counts = [rng.randrange(12) for _ in range(5)]
            a, b = np.float32(0.001767), np.float32(0.001683)
            expected = frame_features(counts, a, b)
            data = (ct.c_float * (expected.size + 1))()
            data[-1] = 123
            self.frames((ct.c_int * 5)(*counts), a, b, data)
            self.assertEqual(data[-1], 123)
            np.testing.assert_array_equal(np.ctypeslib.as_array(data)[:-1].reshape(-1, 11), expected)


if __name__ == "__main__":
    unittest.main()
