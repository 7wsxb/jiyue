"""Compare the independent C path with inference directly from each vendor model."""

import ctypes as ct
from functools import partial
import sys
import unittest

import numpy as np

from catalog import BUILD, DEFAULT_ROOT
from sogou_backend import parse_backend
from sogou_decoder import decode
from sogou_encoder import encode
from sogou_front import frontend
from sogou_vocoder import vocode
from x40_reference import load_voice, synthesize
from tx_decoder import decode as tx_decode
from tx_encoder import encode as tx_encode
from tx_model import load as tx_load, VOICES as TX_VOICES
from voiceai_graph import infer, load_profile, tokenize

VOICES = {10001: "yunlong", 10002: "guishu", 10003: "jialin", 20001: "linglan", 20002: "yaxin"}
X40 = {50001: "xiaoyan", 50002: "xiaozhang", 50003: "yifei"}
TX = {number: name for name, number in TX_VOICES.items()}
PCM = ct.CFUNCTYPE(ct.c_int, ct.c_void_p, ct.c_void_p, ct.c_int, ct.c_int, ct.c_int, ct.c_int)


def model_bytes(number):
    if number in TX:
        filename = TX[number] + ".jyt"
    else:
        filename = X40[number] + ".jyx" if number in X40 else VOICES[number] + ".jys"
    return (BUILD / "models" / filename).read_bytes()


class JiyueTest(unittest.TestCase):
    @classmethod
    def setUpClass(cls):
        name = "libjiyue_tts.dylib" if sys.platform == "darwin" else "libjiyue_tts.so"
        lib = ct.CDLL(str(BUILD / "host" / name))
        lib.jy_open.argtypes = [ct.c_int, ct.c_void_p, ct.c_size_t]
        lib.jy_open.restype = ct.c_void_p
        lib.jy_close.argtypes = [ct.c_void_p]
        lib.jy_close.restype = None
        lib.jy_synthesize.argtypes = [ct.c_void_p, ct.c_char_p, ct.c_float, ct.c_float, PCM, ct.c_void_p]
        cls.lib = lib

    def render(self, number, text, speed=1, volume=1, cancel=False, status=0):
        data = model_bytes(number)
        model = self.lib.jy_open(number, data, len(data))
        self.assertTrue(model)
        chunks = []
        ranges = []

        @PCM
        def receive(_, pointer, count, rate, start, end):
            chunks.append(ct.string_at(pointer, count * 2))
            ranges.append((rate, start, end))
            return int(cancel)

        try:
            rc = self.lib.jy_synthesize(model, text.encode(), speed, volume, receive, None)
            self.assertEqual(rc, status)
        finally:
            self.lib.jy_close(model)
        for rate, start, end in ranges:
            self.assertEqual(rate, 16000)
            self.assertLess(start, end)
            self.assertLessEqual(end, len(text.encode("utf-16-le")) // 2)
        return np.frombuffer(b"".join(chunks), "<i2"), ranges

    def test_raw_to_native(self):
        sentence = "今天天气很好，我们一起去公园散步。"
        labels, language = frontend(sentence)
        for number, name in VOICES.items():
            with self.subTest(name=name):
                raw = next((DEFAULT_ROOT / "搜狗/音色模型").glob(f"*/{name}.backend.bin")).read_bytes()
                graphs = parse_backend(raw)
                states, log_duration = encode(raw, graphs, labels, language)
                mel = decode(raw, graphs, states, log_duration)
                expected = np.clip(vocode(raw, graphs, mel) * 32768, -32768, 32767)
                actual, ranges = self.render(number, sentence)
                self.assertGreater(len(ranges), 2)
                self.assertEqual(set(ranges), {(16000, 0, len(sentence))})
                self.assertGreater(np.std(actual), 100)
                np.testing.assert_allclose(actual, expected, rtol=0, atol=3)

    def test_x40_raw_to_native(self):
        sentence = "今天天气很好，我们一起去公园散步。"
        for number, name in X40.items():
            with self.subTest(voice=name):
                expected, info = synthesize(load_voice(name), sentence)
                actual, ranges = self.render(number, sentence)
                self.assertGreater(info["voiced_fraction"], .25)
                self.assertLess(info["voiced_fraction"], .85)
                self.assertEqual(info["frames"] * 80, len(actual))
                self.assertGreater(len(ranges), 2)
                self.assertEqual(set(ranges), {(16000, 0, len(sentence))})
                self.assertGreater(np.std(actual), 100)
                np.testing.assert_allclose(actual, expected, rtol=0, atol=1)

    def test_x40_bilingual(self):
        text = "小明说 Hello world，欢迎使用 AI 读书。"
        for number, name in X40.items():
            with self.subTest(voice=name):
                pcm, _ = self.render(number, text)
                expected, _ = synthesize(load_voice(name), text)
                np.testing.assert_allclose(pcm, expected, rtol=0, atol=1)

    def test_tx_raw_to_streaming_pcm(self):
        for number, voice in TX.items():
            profile = load_profile(voice, "16k")
            encoder = partial(tx_encode, tx_load(voice, "16k", "encdp"))
            decoder = partial(tx_decode, tx_load(voice, "16k", "flowdec"))
            for sentence, speed in [("今天天气很好，我们一起去公园散步。", 1.0),
                                    ("小明说 Hello world，欢迎使用 AI 读书。", 1.25),
                                    ("重庆银行的行长说，今天是2026年12月15日。", 1.0)]:
                with self.subTest(voice=voice, sentence=sentence):
                    expected, durations = infer(profile, tokenize(sentence), encoder, decoder, speed)
                    pcm, ranges = self.render(number, sentence, speed=speed)
                    self.assertEqual(len(pcm), durations.sum() * 256)
                    self.assertGreater(len(ranges), 2)
                    self.assertEqual(set(ranges), {(16000, 0, len(sentence))})
                    self.assertGreater(np.std(pcm), 100)
                    diff = pcm - np.clip(expected * 32768, -32768, 32767)
                    self.assertLess(np.sqrt(np.mean(diff*diff)), 2)
                    self.assertLess(np.max(np.abs(diff)), 64)

    def test_tx_normalized_amount_and_long_text(self):
        for number in TX:
            with self.subTest(voice=number):
                pcm, _ = self.render(number, "他付了12.50元。")
                spelled, _ = self.render(number, "他付了十二元五角。")
                np.testing.assert_array_equal(pcm, spelled)
                self.assertFalse(self.render(number, "……", status=-2)[1])
        text = "𠀀。窗外的雨停了，远处传来清脆的鸟鸣。" + "微风吹过村庄旁的田野" * 5
        pcm, ranges = self.render(100002, text)
        self.assertEqual(ranges[0], (16000, 0, 3))
        self.assertEqual(ranges[-1][-1], len(text.encode("utf-16-le"))//2)
        self.assertGreaterEqual(len(set(ranges)), 4)
        self.assertEqual(ranges, sorted(ranges))

    def test_x40_tx_controls_and_identity(self):
        for number in [*X40, *TX]:
            with self.subTest(voice=number):
                data = model_bytes(number)
                family = TX if number in TX else X40
                other = next(key for key in family if key != number)
                # An edited outer ID cannot rebind the weights.
                forged = data[:4] + other.to_bytes(4, "little") + data[8:]
                damaged = data[:-1] + bytes([data[-1] ^ 1])
                for target, blob in [(other, data), (other, forged), (number, damaged),
                                     (number, data[:-1]), (10001, data), (0, data)]:
                    self.assertFalse(self.lib.jy_open(target, blob, len(blob)))
                sentence = "窗外的雨停了。"
                base, _ = self.render(number, sentence)
                fast, _ = self.render(number, sentence, speed=2)
                slow, _ = self.render(number, sentence, speed=.5)
                self.assertLess(len(fast), len(base))
                self.assertLess(len(base), len(slow))
                muted, _ = self.render(number, sentence, volume=0)
                self.assertEqual(len(muted), len(base))
                self.assertFalse(muted.any())
                _, ranges = self.render(number, sentence, cancel=True, status=1)
                self.assertEqual(len(ranges), 1)

    def test_x40_text_and_ranges(self):
        text = "重庆银行的行长说，2026年12月15日，价格是12.50元。"
        text += "他关上窗，转身离开了房间" * 7 + "。"
        pcm, ranges = self.render(50001, text)
        self.assertGreater(len(pcm), 16000)
        self.assertEqual(ranges[0][1], 0)
        self.assertEqual(ranges[-1][-1], len(text))
        self.assertEqual(ranges, sorted(ranges))
        self.assertGreaterEqual(len(set(ranges)), 3)
        self.assertFalse(self.render(50001, "……", status=-2)[1])

    def test_voice_windows_and_batched_sentence_offsets(self):
        for voice, limit in ((50001, 72), (10001, 60), (100001, 42)):
            with self.subTest(voice=voice):
                sentence = ("微风吹过村庄旁的田野" * 8)[:limit]
                text = sentence + "\n🌙天亮了。\n雨停了"
                _, ranges = self.render(voice, text)
                self.assertEqual(list(dict.fromkeys(ranges)), [
                    (16000, 0, limit), (16000, limit + 1, limit + 7),
                    (16000, limit + 8, limit + 11)])

    def test_clause_and_word_boundaries(self):
        prefix = "微风吹过村庄旁的田野" * 6
        tail = "他慢慢向山坡上的那座房子走过去。"
        for first, rest in ((prefix + "；", tail),
                            (prefix + "他说还要再付", "￥1,234.50元" + tail),
                            (prefix + "他念了一遍", "beautiful" + tail)):
            with self.subTest(rest=rest):
                _, ranges = self.render(50001, first + rest)
                self.assertEqual(list(dict.fromkeys(ranges)), [
                    (16000, 0, len(first)), (16000, len(first), len(first + rest))])

    def test_short_tail_and_normalization_overflow(self):
        text = ("微风吹过村庄旁的田野" * 8)[:74]
        _, ranges = self.render(50001, text)
        self.assertEqual(len(set(ranges)), 2)
        self.assertGreaterEqual(len(text) - ranges[-1][1], 8)
        # Three amounts fit the text window but expand past Tencent's token budget.
        amount = "123456789012元"
        _, ranges = self.render(100001, amount * 3)
        self.assertGreater(len(set(ranges)), 1)
        self.assertEqual(ranges[-1][2], len(amount) * 3)
        self.assertTrue(all(end % len(amount) == 0 for _, _, end in ranges))

    def test_novel_decorations_preserve_source_ranges(self):
        text = "\ufeff★第一章★🌙她说，Ｈｅｌｌｏ！他回答，好。"
        for number in (10001, 50002, 100001, 100002):
            with self.subTest(voice=number):
                audio, ranges = self.render(number, text)
                self.assertGreater(np.std(audio), 100)
                self.assertEqual(ranges[0], (16000, 0, text.index("！") + 2))
                self.assertEqual(ranges[-1][-1], len(text) + 1)
                self.assertEqual(ranges, sorted(ranges))

    def test_no_substitutions(self):
        data = model_bytes(10001)
        for number in [0, 10002, 50001, 100001]:
            self.assertFalse(self.lib.jy_open(number, data, len(data)))
        self.assertFalse(self.lib.jy_open(10001, data, len(data)-1))
        damaged = data[:-1] + bytes([data[-1] ^ 1])
        self.assertFalse(self.lib.jy_open(10001, damaged, len(damaged)))
        for raw in (b"", data, b"\0"*100):
            with self.assertRaises(ValueError):
                parse_backend(raw)

    def test_control(self):
        text = "山上的雪停了。"
        normal, _ = self.render(10001, text)
        fast, _ = self.render(10001, text, speed=1.5)
        self.assertLess(len(fast), len(normal))
        muted, _ = self.render(10001, text, volume=0)
        self.assertEqual(len(muted), len(normal))
        self.assertFalse(muted.any())
        _, ranges = self.render(10001, text, cancel=True, status=1)
        self.assertEqual(len(ranges), 1)
        for speed in [0, float("nan"), 10]:
            self.assertFalse(self.render(10001, text, speed=speed, status=-1)[1])
        self.assertFalse(self.render(10001, "……", status=-2)[1])

    def test_mixed_long_text(self):
        text = "𠀀。他说，Hello world！\n\n重庆银行的行长说，2026年12月15日，价格是12.50元。"
        text += "长夜将尽天边渐渐泛起鱼肚白" * 5
        pcm, ranges = self.render(20002, text)
        self.assertGreater(len(pcm), 16000)
        self.assertEqual(ranges[0], (16000, 0, 3))
        self.assertEqual(ranges[-1][-1], len(text.encode("utf-16-le"))//2)
        self.assertEqual(ranges, sorted(ranges))


if __name__ == "__main__":
    unittest.main()
