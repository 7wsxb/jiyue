"""Compare C11 mixed-text IDs with the local VoiceAI reference. No audio SDK."""
import ctypes as ct
import os
from pathlib import Path
from random import Random
import subprocess
import sys
from tempfile import TemporaryDirectory
import unittest

from pypinyin.constants import PHRASES_DICT, PINYIN_DICT

from catalog import BUILD
from sg_dictionary import english_words, generate
from tx_front import emit_c
from voiceai_graph import load_profile, tokenize


class TxFrontendTest(unittest.TestCase):
    @classmethod
    def setUpClass(cls):
        BUILD.mkdir(parents=True, exist_ok=True)
        temp = TemporaryDirectory(dir=BUILD)
        cls.addClassCleanup(temp.cleanup)
        root = Path(temp.name)
        include = BUILD / "generated"
        if not (include / "sg_dictionary.h").is_file():
            generate(root)
            include = root / "generated"
        (root / "sg_offsets.h").touch()
        emit_c(root / "tx_tables.inc")
        src = Path(__file__).parent
        lib = root / "tx_front.so"
        subprocess.run([os.environ.get("CC", "cc"), "-std=c11", "-O2", "-fPIC",
                        "-Wall", "-Wextra", "-Werror",
                        "-dynamiclib" if sys.platform == "darwin" else "-shared",
                        f"-I{root}", f"-I{include}", str(src / "sg_front.c"),
                        str(src / "sg_normalize.c"), str(src / "tx_front.c"), "-o", str(lib)],
                       check=True)
        frontend = ct.CDLL(str(lib))
        cls.tx_tokens = frontend.tx_tokens
        cls.tx_tokens.argtypes = [ct.c_char_p, ct.POINTER(ct.c_int), ct.c_int]
        cls.tx_tokens.restype = ct.c_int
        cls.tx_tokens_rate = frontend.tx_tokens_rate
        cls.tx_tokens_rate.argtypes = [*cls.tx_tokens.argtypes, ct.c_int]
        cls.tx_tokens_rate.restype = ct.c_int
        cls.tx_tokens_words = frontend.tx_tokens_words
        cls.tx_tokens_words.argtypes = [*cls.tx_tokens_rate.argtypes, ct.c_void_p]
        cls.normalize = frontend.sg_normalize
        cls.normalize.argtypes = [ct.c_char_p, ct.c_void_p, ct.c_int]
        cls.normalize.restype = ct.c_int
        cls.ids = {16000: load_profile("shixiong", "16k").ids,
                   22050: load_profile("shimei", "22k").ids}

    def actual(self, text, capacity, rate=None):
        if isinstance(text, str):
            buf = ct.create_string_buffer(len(text.encode()) * 16 + 1)
            self.assertGreaterEqual(self.normalize(text.encode(), buf, len(buf)), 0)
            text = buf.value
        out = (ct.c_int * (capacity + 1))()
        out[capacity] = -1234
        n = (self.tx_tokens(text, out, capacity) if rate is None
             else self.tx_tokens_rate(text, out, capacity, rate))
        self.assertEqual(out[capacity], -1234)
        self.assertLessEqual(n, capacity)
        return out[:n] if n > 0 else n

    def check(self, text):
        phones = tokenize(text)
        for rate, ids in self.ids.items():
            expected = [ids[token] for token in phones]
            self.assertEqual(self.actual(text, len(expected), rate), expected, (rate, text))
            self.assertEqual(self.actual(text, len(expected) - 1, rate), -2, (rate, text))

    def test_rate_specific_ids(self):
        self.assertEqual(self.actual("AI", 8), [1, 107, 0, 77, 0, 94, 0, 2])
        self.assertEqual(self.actual("AI", 8, 22050), [1, 114, 0, 79, 0, 102, 0, 2])
        # 22.05 kHz has separate English colon and semicolon IDs.
        text = "A,B:C;D E\n甲。"
        self.check(text)
        default = self.actual(text, 64)
        self.assertEqual(default, self.actual(text, 64, 16000))
        high = self.actual(text, 64, 22050)
        indices = (3, 9, 15, 21, 25)
        self.assertEqual([default[i] for i in indices], [76, 76, 76, 77, 148])
        self.assertEqual([high[i] for i in indices], [76, 77, 78, 79, 164])
        self.assertEqual(default[27:], high[27:])
        for rate in (0, 22000, 44100):
            self.assertEqual(self.actual("你好", 32, rate), -1)
        self.assertEqual(self.actual("……", 0, 22050), 0)
        self.assertEqual(self.actual(b"\xe2\x80", 16, 22050), -1)

    def test_mixed_reading(self):
        for text in ("你好，Hello world。", "《重庆银行》？", "AI", "I’m a doctor...",
                     "ＡＩ，Ｈｅｌｌｏ！", "好  just a moment   好。", "“嗯……我知道。”",
                     "𠀀", "〇", "hello!\r\n world.", "Hello? 他回答：「Hello!」",
                     "你好，world! 123ABC", " A: test; B, C! ", "上——下", "zqxqzzzzz",
                     "I’M HERE!", "甲/乙", "2023/02/29", "「他说」：OK。",
                     "第10章，共101次。", "0, 11, 1010, 110000, 100000001",
                     "1,000,000和3.14159。", "007，０９，13012345566",
                     "2026年01月02日", "2024-02-29，2026/12/15", "2026.1.7日",
                     "早上08:05，下午２：３０", "00:00、12:30:00、24:00", "9∶00∶03、23:59:07",
                     "提醒：8:00 AM，02:15pm", "3:2、12:60、25:12:33、24:01",
                     "￥1,234.50、¥123.05、12.00元", "￥0.05，￥1.5万，零售人民币99元",
                     "-5.1% 和 ８０％"):
            with self.subTest(text=text):
                self.check(text)

    def test_word_flags_only_mark_mandarin_padding(self):
        for rate in self.ids:
            for text, marks in (("我重庆银行", {6: 2, 10: 1, 14: 2, 18: 1, 22: 2}),
                                ("我\x1d重庆", {6: 2, 10: 1, 14: 2}),
                                ("我 重\x1d庆", {6: 2, 12: 2, 16: 2}),
                                ("我，重庆", {6: 2, 12: 1, 16: 2}),
                                ("我\x1b张三\x1d李四", {6: 2, 10: 1, 14: 2, 18: 1, 22: 2}),
                                ("我\x1b张三 李四", {6: 2, 10: 1, 14: 2, 20: 2, 24: 2}),
                                ("我\x1b张三，李四", {6: 2, 10: 1, 14: 2, 20: 2, 24: 2}),
                                ("张三，李四\x1b我", {6: 2, 10: 2, 16: 1, 20: 2, 24: 2}),
                                ("AI", {})):
                expected = self.actual(text.encode(), 64, rate)
                n = len(expected)
                out = (ct.c_int * n)()
                words = (ct.c_ubyte * (n+1))(*([255] * (n+1)))
                self.assertEqual(self.tx_tokens_words(text.encode(), out, n, rate, words), n)
                self.assertEqual(out[:], expected)
                self.assertEqual(words[:n], [marks.get(i, 0) for i in range(n)])
                self.assertTrue(all(out[i] == 0 for i in marks))
                self.assertEqual(words[n], 255)
                words[n-1] = 255
                self.assertEqual(self.tx_tokens_words(text.encode(), out, n-1, rate, words), -2)
                self.assertEqual(words[n-1], 255)
            self.assertEqual(self.actual("我\x1b张三\x1d李四".encode(), 64, rate),
                             self.actual("我张三李四", 64, rate))
            self.assertEqual(self.actual("我\x1d重庆".encode(), 64, rate),
                             self.actual("我重庆", 64, rate))
            self.assertEqual(self.actual("我 \x1d重庆".encode(), 64, rate),
                             self.actual("我 重庆", 64, rate))

    def test_dictionary(self):
        rng = Random(42)
        for table in (PHRASES_DICT, PINYIN_DICT, english_words()):
            for item in rng.sample(list(table), 1000):
                self.check(chr(item) if isinstance(item, int) else item)

    def test_silence_and_limits(self):
        for text in ("", "  \t\r\n", "，。…！", "“”　"):
            self.assertEqual(self.actual(text, 0), 0)
            self.assertEqual(self.actual(text, 16), 0)
        for text in ("汉", "hello", "字" * 400, "WW" * 500):
            self.assertEqual(self.actual(text, 0), -2)
        self.assertEqual(self.actual("W" * 180, 2048), -2)
        self.assertEqual(self.actual("字" * 400, 512), -2)
        self.assertEqual(self.tx_tokens(None, None, 0), -1)
        self.assertEqual(self.tx_tokens(b"AI", None, 2), -1)

    def test_invalid_utf8_and_unknown_text(self):
        for raw in (b"\xc2", b"\xe2\x80", b"\x80", b"\xed\xbf\xbf", b"\xe0\x81\x81",
                    b"\xf4\x90\x80\x80", b"hello\xf0", "猫🐱", "🦁"):
            self.assertEqual(self.actual(raw, 128), -1, raw)


if __name__ == "__main__":
    unittest.main()
