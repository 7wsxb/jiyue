"""Check individual model identity, tensor extents and both original sample rates."""
from functools import partial
import unittest

import numpy as np

from tx_convert import pack
from tx_decoder import decode
from tx_encoder import encode
from catalog import BUILD
from tx_model import EXPORTS, STAGES, VOICES, load, parse
from voiceai_graph import infer, load_profile, tokenize


class TxModelTest(unittest.TestCase):
    def test_exported_graphs(self):
        expected = {"16k": [2130619, 3266752], "22k": [6879451, 8753536]}
        for voice in VOICES:
            for rate in expected:
                with self.subTest(voice=voice, rate=rate):
                    enc, dec = (load(voice, rate, stage) for stage in STAGES)
                    counts = [sum(w.size for l in graph for w in l.weights) for graph in (enc, dec)]
                    self.assertEqual(counts, expected[rate])
                    profile = load_profile(voice, rate)
                    pcm, d = infer(profile, tokenize("你好，世界。"),
                                   partial(encode, enc), partial(decode, dec))
                    self.assertEqual(len(pcm), d.sum() * profile.hop_length)
                    self.assertGreater(len(pcm), profile.sample_rate // 2)
                    self.assertGreater(pcm.std(), .001)
                    self.assertLessEqual(abs(pcm).max(), 1)

    def test_roundtrip_model_files(self):
        layouts, checksums = [], set()
        for voice in VOICES:
            blob, crc, spans = pack(voice)
            self.assertEqual(blob, (BUILD / "models" / (voice + ".jyt")).read_bytes())
            self.assertEqual(len(blob), 10866556)
            self.assertEqual(sum(n + b for _, _, n, b in spans), 5397371)
            layouts.append(spans)
            checksums.add(crc)
        self.assertEqual(layouts[0], layouts[1])
        self.assertEqual(len(checksums), 2)

    def test_reject_invalid_graph_and_weights(self):
        root = EXPORTS / "shixiong"
        params = (root / "encdp_16k.ncnn.param").read_bytes()
        data = (root / "encdp_16k.ncnn.bin").read_bytes()
        for graph, weights in [(params[:-100], data), (params, data[:-1]), (params, data + b"0"),
                               (params, data[:32] + b"xxxx" + data[36:]),
                               (params, data[:36] + b"\x00\x7c" + data[38:])]:
            with self.assertRaises(ValueError):
                parse(graph, weights, "encdp")
        with self.assertRaises(ValueError):
            load("unknown", "16k", "encdp")
