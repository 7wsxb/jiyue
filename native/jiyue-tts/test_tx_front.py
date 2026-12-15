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
        cls.normalize = frontend.sg_normalize
        cls.normalize.argtypes = [ct.c_char_p, ct.c_void_p, ct.c_int]
        cls.normalize.restype = ct.c_int
        cls.ids = load_profile("shixiong", "16k").ids

    def actual(self, text, capacity):
        if isinstance(text, str):
            buf = ct.create_string_buffer(len(text.encode()) * 16 + 1)
            self.assertGreaterEqual(self.normalize(text.encode(), buf, len(buf)), 0)
            text = buf.value
        out = (ct.c_int * (capacity + 1))()
        out[capacity] = -1234
        n = self.tx_tokens(text, out, capacity)
        self.assertEqual(out[capacity], -1234)
        self.assertLessEqual(n, capacity)
        return out[:n] if n > 0 else n

    def check(self, text):
        expected = [self.ids[token] for token in tokenize(text)]
        self.assertEqual(self.actual(text, len(expected)), expected, text)
        self.assertEqual(self.actual(text, len(expected) - 1), -2, text)

    def test_mixed_reading(self):
        for text in ("你好，Hello world。", "《重庆银行》？", "AI", "I’m a doctor...",
                     "ＡＩ，Ｈｅｌｌｏ！", "好  just a moment   好。", "“嗯……我知道。”",
                     "𠀀", "〇", "hello!\r\n world.", "Hello? 他回答：「Hello!」",
                     "你好，world! 123ABC", " A: test; B, C! ", "上——下", "zqxqzzzzz",
                     "I’M HERE!", "甲/乙", "2023/02/29", "「他说」：OK。",
                     "第10章，共101次。", "0, 11, 1010, 110000, 100000001",
                     "1,000,000和3.14159。", "007，０９，13012345566",
                     "2026年01月02日", "2024-02-29，2026/12/15", "2026.1.7日",
                     "￥1,234.50、¥123.05、12.00元", "￥0.05，￥1.5万，零售人民币99元",
                     "-5.1% 和 ８０％"):
            with self.subTest(text=text):
                self.check(text)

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
