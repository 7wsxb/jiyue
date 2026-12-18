"""Check VoiceAI initial-consonant F0 edits independently of the synthesizer."""
from types import SimpleNamespace
import unittest

import numpy as np

from tx_f0 import correct_initials
from voiceai_graph import infer, load_profile


class Probe:
    def __init__(self):
        self.edits = []

    def analyze(self, x, rate, options):
        self.options = options
        return SimpleNamespace(f0=np.full(x.size * 200 // rate + 1, 150.), hop=rate // 200)

    def synthesize(self, analysis, f0, rate, count):
        np.testing.assert_array_equal(analysis.f0, 150.)
        self.edits.append((count, np.flatnonzero(f0 == 0)))
        y = np.full(count, .5)
        y[count // 2] = np.nan
        return y


class InitialCorrectionTest(unittest.TestCase):
    def test_forward_windows_rounding_and_fades(self):
        for quality, nframes, end, fade in (("16k", 47, 3760, 400), ("22k", 33, 3638, 551)):
            p = load_profile("shimei", quality)
            x = np.sin(4200 * 2 * np.pi * np.arange(4096) / p.sample_rate).astype(np.float32)
            backend = Probe()
            y = correct_initials(p, [p.ids["x"]], [16], x, backend)
            self.assertEqual(backend.options, (5., 71., 800.))
            np.testing.assert_array_equal(backend.edits[0][1], np.arange(nframes))
            self.assertEqual(y[0], x[0])
            self.assertEqual(y[2048], x[2048])  # Nonfinite synthesis sample.
            self.assertEqual(y[fade - 1], .5)
            self.assertEqual(y[end - fade], .5)
            self.assertAlmostEqual(y[1], x[1] + (.5 - x[1]) / (fade - 1), places=6)
            np.testing.assert_array_equal(y[end - 1:], x[end - 1:])

    def test_preceding_pad_and_regions(self):
        p = load_profile("shixiong", "16k")
        # A single 256-sample gap merges the analysis runs but remains
        # protected in the output. A two-hop gap separates the regions.
        for initial in ("x", "c", "s", "zh", "ch", "sh"):
            ids = [p.ids[t] for t in ("_", "_", initial, "z", initial, "_", "z", initial)]
            durations = [2, 3, 4, 1, 4, 1, 1, 4]
            x = np.sin(2 * np.pi * 4200 * np.arange(5120) / 16000).astype(np.float32)
            backend = Probe()
            y = correct_initials(p, ids, durations, x, backend)
            self.assertEqual([n for n, _ in backend.edits], [3392, 1184])
            np.testing.assert_array_equal(y[:512], x[:512])
            np.testing.assert_array_equal(y[2304:2560], x[2304:2560])
            np.testing.assert_array_equal(y[3584:4096], x[3584:4096])
            self.assertEqual(y[1000], .5)
            self.assertEqual(y[2940], .5)

    def test_graph_integration_and_band_limits(self):
        p = load_profile("shixiong", "16k")
        mean = np.zeros((p.hidden_channels, 1))

        def encoder(ids, noise):
            return mean, mean, np.log([15.5])

        t = 2 * np.pi * np.arange(4096) / p.sample_rate
        high, middle = np.sin(4200 * t), np.sin(2000 * t)
        for signal, edit in ((middle, False), (high + .3 * middle, False),
                             (high + .6 * middle, True), (high * 0, False)):
            backend = Probe()
            y, _ = infer(p, ["sh"], encoder, lambda latent: signal, f0_backend=backend)
            self.assertEqual(bool(backend.edits), edit)
            self.assertEqual(np.any(y != signal.astype(np.float32)), edit)
