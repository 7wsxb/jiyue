"""Independent low/mid/high band and shape checks for the local MelGAN graphs."""
import unittest

import numpy as np

from catalog import DEFAULT_ROOT
from sogou_backend import parse_backend
from sogou_vocoder import vocode, vocode_chunks


MODELS = DEFAULT_ROOT / "搜狗" / "音色模型"


class VocoderTest(unittest.TestCase):
    def test_malformed_mel(self):
        for x in (np.zeros((0, 80)), np.zeros((1, 79)), np.full((1, 80), np.nan)):
            with self.assertRaises(ValueError):
                vocode(b"", [], x)
        with self.assertRaises(ValueError):
            list(vocode_chunks(b"", [], np.zeros((1, 80)), chunk_frames=0))

    def test_chunk_boundaries(self):
        data = next(MODELS.glob("*/yunlong.backend.bin")).read_bytes()
        graphs = parse_backend(data)
        mel = np.random.default_rng(1).uniform(0, 0.7, (71, 80)).astype(np.float32)
        blocks = list(vocode_chunks(data, graphs, mel, chunk_frames=17))
        self.assertEqual([len(x) for x in blocks], [17 * 320] * 4 + [3 * 320])
        np.testing.assert_allclose(np.concatenate(blocks), vocode(data, graphs, mel), atol=2e-6)

    def test_local_frequency_response(self):
        models = sorted(MODELS.glob("*/*.backend.bin"))
        self.assertEqual(len(models), 5)
        for path in models:
            data = path.read_bytes()
            graphs = parse_backend(data)
            with self.subTest(model=path.name, input="silence"):
                quiet = vocode(data, graphs, np.zeros((16, 80), np.float32))
                self.assertLess(np.sqrt(np.mean(quiet**2)), 1e-4)
            for band, low, high in ((10, 300, 500), (40, 1400, 2000), (79, 6600, 7900)):
                with self.subTest(model=path.name, band=band):
                    # A narrow Gaussian in mel space should excite a matching PCM band.
                    envelope = 0.7 * np.exp(-0.5 * ((np.arange(80) - band) / 1.3)**2)
                    pcm = vocode(data, graphs, np.tile(envelope, (40, 1)))
                    self.assertEqual(pcm.shape, (40 * 320,))
                    self.assertEqual(pcm.dtype, np.float32)
                    middle = pcm[4 * 320:-2 * 320]
                    energy = abs(np.fft.rfft(middle * np.hanning(len(middle))))
                    peak = np.fft.rfftfreq(len(middle), 1 / 16000)[energy.argmax()]
                    self.assertTrue(low <= peak <= high, f"unexpected peak at {peak:.2f} Hz")


if __name__ == "__main__":
    unittest.main()
