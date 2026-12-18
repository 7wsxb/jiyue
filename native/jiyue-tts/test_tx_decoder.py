"""Check duration repair, cue projection and streaming PCM against graph evaluation."""

import ctypes as ct
import os
from pathlib import Path
import subprocess
import sys
import tempfile
import unittest
from zipfile import ZipFile

import numpy as np

from tx_decoder import decode
from catalog import BUILD
from tx_model import VOICES, load
from voiceai_graph import load_profile, path_attention, tokenize


FP = ct.POINTER(ct.c_float)
Emitter = ct.CFUNCTYPE(ct.c_int, ct.c_void_p, FP, ct.c_int)


class Weights(ct.Structure):
    _fields_ = [("w", FP), ("b", FP)]


class Model(ct.Structure):
    _fields_ = [("channels", ct.c_int), ("sample_rate", ct.c_int),
                ("encoder", Weights * 407), ("decoder", Weights * 260)]


class Blend(ct.Structure):
    _fields_ = [("start", ct.c_int), ("overlap", ct.c_int), ("comma", ct.c_int)]


class BlendPlan(ct.Structure):
    _fields_ = [("count", ct.c_int), ("edits", Blend * 64)]


def ptr(array):
    return array.ctypes.data_as(FP)


def native_model(graph):
    model = Model()
    model.channels = graph[4].params[0]
    model.sample_rate = {96: 16000, 192: 22050}[model.channels]
    layers = model.decoder
    arrays = []
    for layer in graph:
        if layer.weights:
            w = layer.weights[0].reshape(layer.params[0], -1, layer.params[1])
            arrays.append(w.transpose(2, 1, 0).copy())
            layers[layer.index].w = ptr(arrays[-1])
            if len(layer.weights) == 2:
                layers[layer.index].b = ptr(layer.weights[1])
    model.storage = (arrays, graph)
    return model


class VoiceAiDecoder(unittest.TestCase):
    @classmethod
    def setUpClass(cls):
        tmp = tempfile.TemporaryDirectory(dir=BUILD)
        cls.addClassCleanup(tmp.cleanup)
        darwin = sys.platform == "darwin"
        library = Path(tmp.name) / ("decoder.dylib" if darwin else "decoder.so")
        subprocess.run([os.environ.get("CC", "cc"), "-std=c11", "-O3", "-Wall", "-Wextra",
                        "-Werror", "-fPIC", "-dynamiclib" if darwin else "-shared",
                        str(Path(__file__).with_name("tx_decoder.c")), "-lm", "-o", str(library)],
                       check=True)
        cls.lib = ct.CDLL(str(library))
        cls.lib.tx_decode.argtypes = [ct.POINTER(Model), FP, ct.c_int, FP]
        cls.lib.tx_decode_stream.argtypes = [ct.POINTER(Model), FP, ct.c_int, Emitter, ct.c_void_p]
        cls.lib.tx_decode_blended.argtypes = [ct.POINTER(Model), FP, ct.c_int,
                                              ct.POINTER(BlendPlan), Emitter, ct.c_void_p]

    def test_streaming_both_voices(self):
        for voice, quality in ((v, q) for v in VOICES for q in ("16k", "22k")):
            with self.subTest(voice=voice, quality=quality):
                graph = load(voice, quality, "flowdec")
                model = native_model(graph)
                latent = np.random.default_rng(451).normal(size=(model.channels, 145)).astype(np.float32)
                expected = decode(graph, latent)
                blocks = []

                @Emitter
                def emit(_, pcm, count):
                    blocks.append(np.ctypeslib.as_array(pcm, shape=(count,)).copy())
                    return 0

                self.assertEqual(self.lib.tx_decode_stream(model, ptr(latent), 145, emit, None), 0)
                self.assertEqual([x.size for x in blocks], [4096, 16384, 16384, 256])
                actual = np.concatenate(blocks)
                np.testing.assert_allclose(actual, expected, atol=1e-4)
                self.assertLess(np.std(actual - expected), 1e-5)

    def test_short_inputs_and_cancellation(self):
        for quality in ("16k", "22k"):
            with self.subTest(quality=quality):
                self._check_short_inputs(quality)

    def test_residuals_round_before_branches_are_added(self):
        # Route one channel from the last generator stage to the output.
        # Branch 2 cancels to zero. Folding branch 1 into that convolution
        # would round away its +1 at the float32 precision boundary.
        graph = load("shimei", "16k", "flowdec")
        for layer in graph:
            layer.weights = tuple(np.zeros_like(w) for w in layer.weights)
        model = native_model(graph)
        model.decoder[236].b[0] = 1
        model.decoder[241].b[0] = 2**24
        model.decoder[245].b[0] = -(2**24)
        model.decoder[258].w[3*32] = 1
        latent = np.zeros((96, 1), np.float32)
        pcm = np.empty(256, np.float32)
        self.assertEqual(self.lib.tx_decode(model, ptr(latent), 1, ptr(pcm)), 0)
        np.testing.assert_allclose(pcm, np.tanh(np.float32(1/3)), atol=1e-7)

    def test_overlap_across_stream_blocks_and_cancellation(self):
        # Boundaries 16 and 80 fall inside the left and right overlap respectively.
        model = native_model(load("shimei", "16k", "flowdec"))
        n = 95
        latent = np.random.default_rng(170).normal(size=(96, n)).astype(np.float32)
        raw = np.empty((n, 256), np.float32)
        self.assertEqual(self.lib.tx_decode(model, ptr(latent), n, ptr(raw)), 0)
        plan = BlendPlan()
        plan.count = 2
        plan.edits[0] = Blend(14, 4, 3)
        plan.edits[1] = Blend(68, 5, 5)
        expected = np.concatenate([raw[:14], (raw[14:18]+raw[21:25])*.5, raw[25:68],
                                   (raw[68:73]+raw[78:83])*.5, raw[83:]]).ravel()
        blocks = []

        @Emitter
        def emit(stop_after, pcm, count):
            blocks.append(np.ctypeslib.as_array(pcm, shape=(count,)).copy())
            return -17 if len(blocks) == stop_after else 0

        args = (model, ptr(latent), n, plan, emit)
        self.assertEqual(self.lib.tx_decode_blended(*args, None), 0)
        np.testing.assert_array_equal(np.concatenate(blocks), expected)
        blocks.clear()
        self.assertEqual(self.lib.tx_decode_blended(*args, 2), -17)
        self.assertEqual([len(x) for x in blocks], [14*256, 4*256])
        blocks.clear()
        for invalid in (Blend(24, 2, 1), Blend(26, 0, 1), Blend(28, 3, -1),
                        Blend(90, 3, 1), Blend(32, 2**31-1, 1)):
            plan.edits[1] = invalid
            self.assertEqual(self.lib.tx_decode_blended(*args, None), -1)
        self.assertFalse(blocks)

    def _check_short_inputs(self, quality):
        graph = load("shixiong", quality, "flowdec")
        model = native_model(graph)
        for n in (1, 16, 17):
            latent = np.zeros((model.channels, n), np.float32)
            pcm = np.full(n*256, np.nan, np.float32)
            self.assertEqual(self.lib.tx_decode(model, ptr(latent), n, ptr(pcm)), 0)
            np.testing.assert_allclose(pcm, decode(graph, latent), atol=1e-4)

        calls = []

        @Emitter
        def cancel(user, _, count):
            calls.append((user, count))
            return -17

        self.assertEqual(self.lib.tx_decode_stream(model, ptr(latent), n, cancel, 134), -17)
        self.assertEqual(calls, [(134, 4096)])

    def test_reject_invalid_input(self):
        graph = load("shimei", "16k", "flowdec")
        model = native_model(graph)
        latent, pcm = np.zeros((96, 1), np.float32), np.zeros(256, np.float32)
        for n in (0, -1, 2**31 - 1):
            self.assertNotEqual(self.lib.tx_decode(model, ptr(latent), n, ptr(pcm)), 0)
        for value in (np.nan, np.inf):
            latent[0, 0] = value
            self.assertNotEqual(self.lib.tx_decode(model, ptr(latent), 1, ptr(pcm)), 0)
            with self.assertRaises(ValueError):
                decode(graph, latent)
        latent.fill(0)
        model.channels = 128
        self.assertNotEqual(self.lib.tx_decode(model, ptr(latent), 1, ptr(pcm)), 0)
        model.channels = 96
        model.decoder[175].w = None
        self.assertNotEqual(self.lib.tx_decode(model, ptr(latent), 1, ptr(pcm)), 0)
        with self.assertRaises(ValueError):
            decode(graph, np.zeros((192, 1), np.float32))

    def test_22k_reference(self):
        latent = np.random.default_rng(157).normal(size=(192, 8)).astype(np.float32)
        for voice in VOICES:
            with self.subTest(voice=voice):
                pcm = decode(load(voice, "22k", "flowdec"), latent)
                self.assertEqual(pcm.shape, (8 * 256,))
                self.assertEqual(pcm.dtype, np.float32)
                self.assertGreater(np.std(pcm), 1e-4)
                self.assertLessEqual(np.max(np.abs(pcm)), 1)


I = ct.c_int
IP = ct.POINTER(I)


class PauseRepairTest(unittest.TestCase):
    @classmethod
    def setUpClass(cls):
        tmp = tempfile.TemporaryDirectory()
        cls.addClassCleanup(tmp.cleanup)
        root, src = Path(tmp.name), Path(__file__).parent
        with ZipFile(src / "runtime-tables.zip") as tables:
            for name in ("sg_offsets.h", "tx_offsets.h"):
                tables.extract(name, root)
        lib = root / "encoder.so"
        subprocess.run([os.environ.get("CC", "cc"), "-std=c11", "-O3", "-Wall", "-Wextra",
                        "-Werror", "-fPIC", "-dynamiclib" if sys.platform == "darwin" else "-shared",
                        f"-I{root}", *(str(src / f"tx_{part}.c") for part in ("model", "encoder", "ops")),
                        "-lm", "-o", str(lib)], check=True)
        cls.c = ct.CDLL(str(lib))
        cls.c.tx_model_init.argtypes = [ct.POINTER(Model), ct.c_char_p, ct.c_size_t, FP]
        cls.c.tx_encode.argtypes = [ct.POINTER(Model), IP, I, FP, FP, FP]
        cls.c.tx_prepare.argtypes = [ct.POINTER(Model), IP, I, ct.c_float, ct.c_char_p, I,
                                     ct.POINTER(FP), IP, ct.POINTER(BlendPlan)]
        cls.libc = ct.CDLL(None)
        cls.libc.free.argtypes = [ct.c_void_p]
        cls.libc.free.restype = None
        blob = (BUILD / "models/shixiong_22k.jyt").read_bytes()[16:]
        cls.model, cls.profile = Model(), load_profile("shixiong", "22k")
        cls.weights = np.empty(len(blob)//2, np.float32)
        if cls.c.tx_model_init(cls.model, blob, len(blob), ptr(cls.weights)):
            raise ValueError("reader model layout changed")

    def ids(self, text):
        tokens = tokenize(text)
        return (I * len(tokens))(*(self.profile.ids[t] for t in tokens))

    def encode(self, ids):
        n = len(ids)
        mean, logs = np.empty((2, self.model.channels, n), np.float32)
        duration = np.empty(n, np.float32)
        self.assertEqual(self.c.tx_encode(self.model, ids, n, ptr(mean), ptr(logs), ptr(duration)), 0)
        return mean, logs, duration

    def prepare(self, ids, marks, speed):
        words = bytes(marks.get(i, 0) for i in range(len(ids)))
        plan, latent, counts = BlendPlan(), FP(), (I * len(ids))()
        frames = self.c.tx_prepare(self.model, ids, len(ids), speed, words, 8192,
                                   ct.byref(latent), counts, plan)
        self.assertGreater(frames, 0)
        try:
            data = np.ctypeslib.as_array(latent, shape=(self.model.channels, frames)).copy()
            edits = [(e.start, e.overlap, e.comma) for e in plan.edits[:plan.count]]
            self.assertEqual(sum(counts) + sum(m+c for _, m, c in edits), frames)
            return data, counts[:], edits
        finally:
            self.libc.free(latent)

    def test_threshold_word_flags_and_real_punctuation(self):
        ids = self.ids("我重庆")
        mean, logs, duration = self.encode(ids)
        rates = np.linspace(.5, 1., 1001, dtype=np.float32)
        pairs = np.ceil(np.exp(duration[9:11, None].astype(float))/rates).sum(axis=0)
        for threshold in (17, 18):
            # Use the midpoint to avoid relying on last-bit differences in exp().
            speed = np.median(rates[pairs == threshold])
            _, _, edits = self.prepare(ids, {6: 2, 10: 1, 14: 2}, speed)
            self.assertEqual(len(edits), int(threshold == 18))
        # A long syllable at a word end, or at the first word, is ineligible.
        for marks in ({6: 2, 10: 2, 14: 2}, {6: 1, 10: 1, 14: 2}):
            actual, counts, edits = self.prepare(ids, marks, .5)
            expected, d = path_attention(self.profile, mean, logs, duration, .5)
            self.assertFalse(edits)
            np.testing.assert_array_equal(counts, d)
            np.testing.assert_allclose(actual, expected, atol=5e-6, rtol=2e-6)
        _, _, edits = self.prepare(self.ids("我，重庆"), {6: 2, 12: 1, 16: 2}, .5)
        self.assertFalse(edits)

    def test_two_words_reencode_and_restore_cue_indices(self):
        ids = self.ids("我重庆银行")
        actual, counts, edits = self.prepare(ids, {6: 2, 10: 1, 14: 2, 18: 1, 22: 2}, .5)
        _, first = path_attention(self.profile, *self.encode(ids), .5)
        mean, logs, logd = self.encode(self.ids("我，重庆，银行"))
        _, revised = path_attention(self.profile, mean, logs, logd, .5)
        expected, cue_counts = [], []
        for i, k in enumerate((7, 17)):
            before = k-2*i
            revised[k-2:k] = np.ceil(first[before-2:before] * np.float32(.7))
            overlap = min(revised[k-1], revised[k+1])
            expected.append((revised[:k].sum()-overlap, overlap, revised[k]))
            cue_counts.extend(revised[len(cue_counts)+2*i:k-1])
            cue_counts.append(max(revised[k-1], revised[k+1]))
        cue_counts.extend(revised[19:])
        self.assertEqual(edits, expected)
        np.testing.assert_array_equal(counts, cue_counts)
        latent, _ = path_attention(self.profile, mean, logs, np.log(revised-.5))
        np.testing.assert_allclose(actual, latent, atol=5e-6, rtol=2e-6)

    def test_one_edit_per_word(self):
        ids = self.ids("我去北京大学。")
        marks = {6: 2, 10: 2, 14: 1, 18: 1, 22: 1, 26: 2}
        _, first = path_attention(self.profile, *self.encode(ids), .5)
        self.assertTrue(all(sum(first[i-1:i+1]) >= 18 for i in (14, 22)))
        _, _, edits = self.prepare(ids, marks, .5)
        self.assertEqual(len(edits), 1)


if __name__ == "__main__":
    unittest.main()
