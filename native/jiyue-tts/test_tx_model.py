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
                    # The embedding, two attention heads and acoustic flow widen
                    # together. The duration network and waveform stages do not.
                    h = profile.hidden_channels
                    self.assertEqual(enc[1].params[0], h)
                    self.assertEqual(enc[1].params[1], 149 if rate == "16k" else 165)
                    self.assertEqual(enc[8].params[1] * enc[8].params[2], h)
                    self.assertEqual(enc[34].params[0], 4 * h)
                    self.assertEqual(enc[221].params[0], 2 * h)
                    self.assertEqual(enc[224].params[0], 192)
                    self.assertEqual(dec[4].params[0], h)
                    self.assertEqual(dec[173].params[0], 256)
                    pcm, d = infer(profile, tokenize("你好，世界。"),
                                   partial(encode, enc), partial(decode, dec))
                    self.assertEqual(len(pcm), d.sum() * profile.hop_length)
                    self.assertGreater(len(pcm), profile.sample_rate // 2)
                    self.assertGreater(pcm.std(), .001)
                    self.assertLessEqual(abs(pcm).max(), 1)

    def test_roundtrip_model_files(self):
        checksums = set()
        for rate, suffix, size, count in (("16k", "", 10866556, 5397371),
                                          ("22k", "_22k", 31376188, 15632987)):
            layouts = []
            for voice in VOICES:
                with self.subTest(voice=voice, rate=rate):
                    blob, crc, spans = pack(voice, rate)
                    self.assertEqual(blob, (BUILD / "models" / f"{voice}{suffix}.jyt").read_bytes())
                    self.assertEqual(len(blob), size)
                    self.assertEqual(sum(n + b for _, _, n, b in spans), count)
                    layouts.append(spans)
                    checksums.add(crc)
            self.assertEqual(layouts[0], layouts[1])
        self.assertEqual(len(checksums), 4)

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
