"""Compare the independent C path with inference directly from each vendor model."""

import ctypes as ct
from functools import partial
import hashlib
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


def model_bytes(number, rate=16000):
    if number in TX:
        filename = TX[number] + ("_22k" if rate == 22050 else "") + ".jyt"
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
        lib.jy_sample_rate.argtypes = [ct.c_void_p]
        lib.jy_sample_rate.restype = ct.c_int
        lib.jy_close.argtypes = [ct.c_void_p]
        lib.jy_close.restype = None
        lib.jy_synthesize.argtypes = [ct.c_void_p, ct.c_char_p, ct.c_float, ct.c_float, PCM, ct.c_void_p]
        lib.jy_synthesize_phrased.argtypes = [ct.c_void_p, ct.c_char_p, ct.c_float, ct.c_float,
                                              ct.c_char_p, ct.c_size_t, PCM, ct.c_void_p]
        cls.lib = lib

    def render(self, number, text, speed=1, volume=1, cancel=False, status=0, sample_rate=16000,
               breaks=()):
        data = model_bytes(number, sample_rate)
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
            self.assertEqual(self.lib.jy_sample_rate(model), sample_rate)
            if breaks:
                mask = bytearray(len(text.encode("utf-16-le")) // 2)
                for i in breaks:
                    mask[i] = breaks[i] if isinstance(breaks, dict) else 1
                rc = self.lib.jy_synthesize_phrased(model, text.encode(), speed, volume,
                                                    bytes(mask), len(mask), receive, None)
            else:
                rc = self.lib.jy_synthesize(model, text.encode(), speed, volume, receive, None)
            self.assertEqual(rc, status)
        finally:
            self.lib.jy_close(model)
        for rate, start, end in ranges:
            self.assertEqual(rate, sample_rate)
            self.assertLess(start, end)
            self.assertLessEqual(end, len(text.encode("utf-16-le")) // 2)
        return np.frombuffer(b"".join(chunks), "<i2"), ranges

    def test_sogou_arm64_packets(self):
        # libsgtts_lib native_read, yunlong, 1x, 33 mel frames.
        pcm, ranges = self.render(10001, "你好。")
        self.assertEqual(ranges, [(16000, 0, 3)] * 4)
        self.assertEqual(len(pcm), 12800)
        self.assertFalse(pcm[:800].any())
        self.assertFalse(pcm[10560:].any())
        self.assertEqual(hashlib.sha256(pcm.tobytes()).hexdigest(),
                         "f800ac071c51080f8bb49223db37766fdf96d934644516abafe09b11c989a091")
        first, _ = self.render(10001, "你好。", cancel=True, status=1)
        np.testing.assert_array_equal(first, pcm[:3200])

    def test_sogou_arm64_full_utterances(self):
        # Independent of the Python graph. Hash the complete sequence of
        # little-endian native_read packets, including both margins.
        for text, speed, digest in (
                ("今天天气很好，我们一起去公园散步。", 1,
                 "098909c7ac89311bb37df84503c5159a9ca089eca12146b6b55e097fc86b8208"),
                ("今天天气很好，我们一起去公园散步。", 1.5,
                 "ca2462edce648f728be27e048c3dccae95b92093cd2bb5f42a0e8cea7a85ef98"),
                ("今天天气很好，我们一起去公园散步。", 2,
                 "5d1d9c6d7fc4fbba3e86fa529ed8c255525c1da7e3d91afe84b6cadc52565a41"),
                ("重庆银行的行长说，今天是2026年12月15日。", 1,
                 "bcc60e0df4215c80d92bac1dcc992b359c33bdf5af35d6fb7a541e0629c05191"),
                ("小明说 Hello world，欢迎使用 AI 读书。", 1,
                 "767073e86ee1a4d042a63b70fa28077de606eeb2cd31fb6955283addae3a0a97")):
            with self.subTest(text=text, speed=speed):
                pcm, _ = self.render(10001, text, speed)
                self.assertEqual(hashlib.sha256(pcm.tobytes()).hexdigest(), digest)

    def test_raw_to_native(self):
        sentence = "今天天气很好，我们一起去公园散步。"
        labels, language = frontend(sentence)
        for number, name in VOICES.items():
            raw = next((DEFAULT_ROOT / "搜狗/音色模型").glob(f"*/{name}.backend.bin")).read_bytes()
            graphs = parse_backend(raw)
            states, log_duration = encode(raw, graphs, labels, language)
            # Model output is in 10 ms units. The wrapper always advances
            # to the next 20 ms boundary, then interpolates in mel space.
            pairs = int(np.ceil(np.exp(log_duration)).clip(1, 40).sum()) // 2
            for speed in (1, 1.5, 2):
                with self.subTest(name=name, speed=speed):
                    mel = decode(raw, graphs, states, log_duration, speed)
                    expected_rows = pairs + 1 if speed == 1 else int(np.ceil(pairs / speed))
                    self.assertEqual(mel.shape, (expected_rows, 80))
                    audio = vocode(raw, graphs, mel, stream=True)
                    self.assertEqual(len(audio), len(mel)*320 - 800)
                    expected = np.clip(audio * 32768, -32768, 32767)
                    expected = np.pad(expected, (800, -len(mel) % 10 * 320))
                    actual, ranges = self.render(number, sentence, speed=speed)
                    self.assertEqual(len(ranges), (len(mel) + 9) // 10)
                    self.assertEqual(set(ranges), {(16000, 0, len(sentence))})
                    self.assertGreater(np.std(actual), 100)
                    np.testing.assert_allclose(actual, expected, rtol=0, atol=3)

    def test_x40_raw_to_native(self):
        sentence = "今天天气很好，我们一起去公园散步。"
        for number, name in X40.items():
            model = load_voice(name)
            for speed in (1, 1.5, 2):
                with self.subTest(voice=name, speed=speed):
                    expected, info = synthesize(model, sentence, speed)
                    actual, ranges = self.render(number, sentence, speed=speed)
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
        for number, voice, quality in ((i, v, q) for i, v in TX.items() for q in ("16k", "22k")):
            profile = load_profile(voice, quality)
            encoder = partial(tx_encode, tx_load(voice, quality, "encdp"))
            decoder = partial(tx_decode, tx_load(voice, quality, "flowdec"))
            for sentence, speed in [("今天天气很好，我们一起去公园散步。", 1.0),
                                    ("小明说 Hello world，欢迎使用 AI 读书。", 1.25),
                                    ("今天天气很好，我们一起去公园散步。", 2.0),
                                    ("重庆银行的行长说，今天是2026年12月15日。", 1.0)]:
                with self.subTest(voice=voice, quality=quality, sentence=sentence, speed=speed):
                    expected, durations = infer(profile, tokenize(sentence), encoder, decoder, speed)
                    pcm, ranges = self.render(number, sentence, speed=speed, sample_rate=profile.sample_rate)
                    self.assertEqual(len(pcm), durations.sum() * 256)
                    self.assertGreater(len(ranges), 2)
                    self.assertEqual(set(ranges), {(profile.sample_rate, 0, len(sentence))})
                    self.assertGreater(np.std(pcm), 100)
                    diff = pcm - np.clip(expected * 32768, -32768, 32767)
                    self.assertLess(np.sqrt(np.mean(diff*diff)), 2)
                    self.assertLess(np.max(np.abs(diff)), 64)

    def test_tx_high_rate_cues_and_identity(self):
        for number in TX:
            data = model_bytes(number, 22050)
            other = next(i for i in TX if i != number)
            forged = data[:4] + other.to_bytes(4, "little") + data[8:]
            self.assertFalse(self.lib.jy_open(other, forged, len(forged)))
            text = "太阳升起来了。\x1f雨停了。"
            _, ranges = self.render(number, text, sample_rate=22050)
            self.assertEqual(list(dict.fromkeys(ranges)),
                             [(22050, 0, 7), (22050, 8, len(text))])
            self.assertEqual(len(self.render(number, text, sample_rate=22050,
                                             cancel=True, status=1)[1]), 1)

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
        self.assertEqual(len(set(ranges)), 3)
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
        text += "他关上窗，转身离开了房间" * 10 + "。"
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

    def test_voice_specific_phrase_durations(self):
        text = "雪终于停了。"
        hints = {1: 2, 3: 1}
        marked = "雪\x1b终于\x1d停了。"
        for number, name in X40.items():
            with self.subTest(voice=name):
                expected, _ = synthesize(load_voice(name), marked)
                actual, ranges = self.render(number, text, breaks=hints)
                self.assertEqual(set(ranges), {(16000, 0, len(text))})
                np.testing.assert_allclose(actual, expected, rtol=0, atol=1)
        for number, name in VOICES.items():
            raw = next((DEFAULT_ROOT / "搜狗/音色模型").glob(f"*/{name}.backend.bin")).read_bytes()
            graphs = parse_backend(raw)
            # A phrase hint carries no pause. An actual space includes pau.
            for source, labels in [(text, marked), ("雪终于 停了。", "雪\x1b终于\x1c 停了。")]:
                with self.subTest(voice=name, source=source):
                    _, duration = encode(raw, graphs, *frontend(labels))
                    pairs = int(np.ceil(np.exp(duration)).clip(1, 40).sum()) // 2
                    actual, ranges = self.render(number, source, breaks=hints)
                    self.assertEqual(len(actual), ((pairs + 10)//10)*3200)
                    self.assertEqual(set(ranges), {(16000, 0, len(source))})

    def test_voiceai_word_hints_do_not_force_comma_audio(self):
        for voice, rate in ((100001, 16000), (100002, 22050)):
            with self.subTest(voice=voice, rate=rate):
                render = partial(self.render, voice, sample_rate=rate)
                text = "远处传来钟声。"
                plain, _ = render(text)
                phrased, ranges = render(text, breaks={2: 2, 4: 1})
                np.testing.assert_array_equal(plain, phrased)
                self.assertEqual(set(ranges), {(rate, 0, len(text))})
                spaced, _ = render("远处 传来 钟声。", breaks=(2, 5))
                expected, _ = render("远处 传来 钟声。")
                np.testing.assert_array_equal(spaced, expected)
                self.assertFalse(np.array_equal(plain, spaced))

    def test_phone_overflow_restarts_at_a_group_without_dropping_text(self):
        text = "微风吹过村庄旁的田野" * 10 + "。"
        breaks = [i for i in range(1, len(text) - 1) if i % 10 in (0, 4)]
        for voice in (50001, 10001, 100001):
            with self.subTest(voice=voice):
                _, ranges = self.render(voice, text, speed=2, breaks=breaks)
                spans = list(dict.fromkeys(ranges))
                self.assertGreater(len(spans), 1)
                self.assertTrue(all(start in breaks for _, start, _ in spans[1:]))
                self.assertEqual("".join(text[start:end] for _, start, end in spans), text)

    def test_voiceai_text_budget_is_independent_of_sogou_phones(self):
        line = "微风吹过村庄旁的田野" * 8
        self.assertEqual(len(line), 80)
        for voice, rate in ((100001, 16000), (100002, 22050)):
            with self.subTest(voice=voice, rate=rate):
                render = partial(self.render, voice, sample_rate=rate, speed=2)
                for length in (48, 60, 80):
                    _, ranges = render(line[:length] + "。", cancel=True, status=1)
                    self.assertEqual(ranges, [(rate, 0, length + 1)])
                overflow = line + "山间小路尽头亮起一盏灯。"
                _, ranges = render(overflow)
                spans = list(dict.fromkeys(ranges))
                self.assertEqual(len(spans), 2)
                self.assertLessEqual(spans[0][2], 80)
                self.assertEqual("".join(overflow[a:b] for _, a, b in spans), overflow)

    def test_voiceai_clause_limit_keeps_closing_marks(self):
        first = "清晨风起，窗外雨停，远处钟声响起，"
        last = "他终于走出了安静的小院。"
        _, ranges = self.render(100001, first + last, speed=2)
        self.assertEqual(list(dict.fromkeys(ranges)),
                         [(16000, 0, len(first)), (16000, len(first), len(first + last))])

    def test_group_breaks_respect_dictionary_words_and_joined_utf16_cues(self):
        for voice in (50001, 10001, 100001):
            with self.subTest(voice=voice):
                plain, _ = self.render(voice, "重庆银行。")
                protected, _ = self.render(voice, "重庆银行。", breaks=(1, 3))
                np.testing.assert_array_equal(plain, protected)
                left = "🌙清风吹过树梢，"
                split = len(left.encode("utf-16-le")) // 2
                right = "细雨落在屋檐。"
                joined, ranges = self.render(voice, left + "\x1f" + right,
                                             breaks=(6, split + 5))
                whole, _ = self.render(voice, left + right, breaks=(6, split + 4))
                np.testing.assert_array_equal(joined, whole)
                self.assertEqual(list(dict.fromkeys(ranges)), [
                    (16000, 0, split), (16000, split + 1, split + 1 + len(right))])

    def test_joined_clauses_keep_continuous_pcm_and_utf16_cues(self):
        left, right = "🌙银行门口，", "他付了12.50元。"
        split = len(left.encode("utf-16-le")) // 2
        text = left + "\x1f" + right
        for voice in (*X40, *VOICES, *TX):
            for speed in (1, 1.5):
                with self.subTest(voice=voice, speed=speed):
                    joined, ranges = self.render(voice, text, speed=speed)
                    expected, _ = self.render(voice, left + right, speed=speed)
                    np.testing.assert_array_equal(joined, expected)
                    self.assertEqual(list(dict.fromkeys(ranges)), [
                        (16000, 0, split), (16000, split + 1, split + 1 + len(right))])

    def test_joined_batch_rolls_back_full_phones_without_losing_or_repeating_text(self):
        for voice in (50001, 10001, 100001):
            sentence = "风吹过寂静的树林。”"
            chapter = "\x1f".join([sentence] * 30)
            stride = len(sentence) + 1
            _, ranges = self.render(voice, chapter, speed=2)
            self.assertEqual(list(dict.fromkeys(ranges)), [
                (16000, i * stride, (i + 1) * stride - 1) for i in range(30)])
            _, stopped = self.render(voice, chapter, cancel=True, status=1)
            self.assertEqual(stopped, [(16000, 0, len(sentence))])

    def test_decorative_bullets_do_not_change_word_or_source_offsets(self):
        for voice in (50001, 10001, 100001):
            clean = "他去重庆银行。"
            line = "▪他去重•庆银◦行\ufffc。"
            expected, _ = self.render(voice, clean)
            actual, ranges = self.render(voice, line)
            np.testing.assert_array_equal(expected, actual)
            self.assertEqual(set(ranges), {(16000, 0, len(line))})

    def test_clause_and_word_boundaries(self):
        # A single-phone syllable keeps the prefix inside the acoustic
        # budget while placing each token across the 102-unit source cut.
        prefix = "阿" * 90
        tail = "他慢慢向山坡上的那座房子走过去。"
        for first, rest in ((prefix + "；", tail),
                            (prefix + "他说还要再付", "￥1,234.50元" + tail),
                            (prefix + "他念了一遍", "beautiful" + tail),
                            (prefix + "现在的时间是", "12:34:56" + tail)):
            with self.subTest(rest=rest):
                _, ranges = self.render(50001, first + rest)
                self.assertEqual(list(dict.fromkeys(ranges)), [
                    (16000, 0, len(first)), (16000, len(first), len(first + rest))])

    def test_phone_capacity_keeps_narration_words_and_ranges(self):
        text = ("他从很远的地方回来后就一直想去河边的那座小楼里看看当初带着他一起看书的老人"
                "有没有把那些记载了村庄往事的古老书籍重新放回图书馆最里面那一排积满灰尘的"
                "木架子上面然后再沿着山路穿过村庄从那条小巷慢慢回家。")
        for voice in (50001, 10001, 100001):
            with self.subTest(voice=voice):
                _, ranges = self.render(voice, text, speed=2)
                spans = list(dict.fromkeys(ranges))
                parts = [text[start:end] for _, start, end in spans]
                self.assertEqual("".join(parts), text)
                self.assertGreaterEqual(len(parts[-1]), 8)
                for word in ("那些", "记载", "村庄", "图书馆", "架子", "山路"):
                    self.assertEqual(sum(part.count(word) for part in parts), text.count(word), word)

    def test_short_tail_and_normalization_overflow(self):
        text = ("微风吹过村庄旁的田野" * 11)[:104]
        _, ranges = self.render(50001, text)
        self.assertEqual(len(set(ranges)), 2)
        self.assertGreaterEqual(len(text) - ranges[-1][1], 8)
        # Each amount expands to 23 Han characters. Three fit, four must split.
        amount = "123456789012元"
        _, ranges = self.render(100001, amount * 3, speed=2)
        self.assertEqual(set(ranges), {(16000, 0, len(amount) * 3)})
        _, ranges = self.render(100001, amount * 4, speed=2)
        self.assertGreater(len(set(ranges)), 1)
        self.assertEqual(ranges[-1][2], len(amount) * 4)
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
