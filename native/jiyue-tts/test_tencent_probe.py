"""Verify what the supplied VoiceAI archives expose independently of the SDK."""

from pathlib import Path
import struct
from tempfile import TemporaryDirectory
import unittest
import zipfile

from catalog import DEFAULT_ROOT
from tencent_probe import graph_candidates, param_info, probe, read_manifest, weight_info


class VoiceAiTest(unittest.TestCase):
    def test_assets_and_profiles(self):
        report, maps = probe(DEFAULT_ROOT)
        self.assertEqual(sum(p["matching_md5_entries"] for p in report["manifest_checks"].values()), 21)
        self.assertEqual({quality: len(set(ids[0] for ids in mapping.values()))
                          for quality, mapping in maps.items()}, {"16k": 149, "22k": 165})
        self.assertEqual(len(report["graphs"]), 4)
        for graph in report["graphs"].values():
            self.assertTrue(graph["params_identical"])
            self.assertFalse(graph["weights_identical"])
            for item in graph["params"]:
                self.assertIsNone(item["ncnn_text_header"])
                self.assertEqual(item["ncnn_text_offset"], -1)
                self.assertEqual(item["ncnn_binary_offset"], -1)
            for weights in graph["weights"]:
                self.assertGreater(weights["entropy"], 7.9999)
                self.assertFalse(any(weights["ncnn_tag_counts"].values()))
                rates = weights["raw_nonfinite_fraction"]
                self.assertTrue(.030 < rates["fp16"] < .032)
                self.assertTrue(.0037 < rates["fp32"] < .0041)
        for prefixes in report["shared_prefix_bytes"].values():
            self.assertEqual(prefixes["same_rate_encdp_flowdec_weights"], {"16k": 32, "22k": 32})
            self.assertEqual(prefixes["same_stage_16k_22k_params"], {"encdp": 176, "flowdec": 368})
        scan = report["resource_scan"]
        self.assertGreaterEqual(scan["scanned_files_and_members"], 123)
        self.assertEqual(scan["ncnn_marker_hits"], [])
        self.assertEqual(scan["other_graph_filenames"], [])

    def test_standard_model_detection(self):
        with TemporaryDirectory() as directory:
            root = Path(directory)
            param = root / "model.param"
            param.write_bytes(b"7767517\n1 1\nInput input 0 1 tokens\n")
            self.assertEqual(param_info(param)["ncnn_text_header"], [1, 1])
            with zipfile.ZipFile(root / "extra.zip", "w", zipfile.ZIP_DEFLATED) as archive:
                archive.writestr("other.bin", b"X" * 1048574 + struct.pack("<III", 7767517, 1, 1))
            report = graph_candidates(root)
            self.assertEqual(report["other_graph_filenames"], ["model.param"])
            self.assertEqual(report["ncnn_marker_hits"], [
                {"file": "extra.zip!other.bin", "kind": "binary", "offset": 1048574},
                {"file": "model.param", "kind": "text", "offset": 0},
            ])
        stats = weight_info(struct.pack("<Iee", 0x01306B47, .5, float("inf")))
        self.assertEqual(stats["ncnn_tag_counts"]["fp16"], 1)
        self.assertEqual(stats["raw_nonfinite_fraction"]["fp16"], .25)

    def test_truncated_manifest(self):
        raw = (DEFAULT_ROOT / "腾讯 VoiceAI/公共资源/sign.dat").read_bytes()
        with self.assertRaises(ValueError):
            read_manifest(raw[:-1])


if __name__ == "__main__":
    unittest.main()
