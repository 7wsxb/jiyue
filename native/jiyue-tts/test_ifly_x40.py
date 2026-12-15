"""Check IsResV4 directory bounds, speaker identity and lossless DAT unpacking."""

import hashlib
import json
from pathlib import Path
import tempfile
import unittest
import zipfile

from catalog import DEFAULT_ROOT
from ifly_x40 import _dat, _directory, inspect_x40


ROOT = DEFAULT_ROOT / "讯飞 X40"


class X40Test(unittest.TestCase):
    def test_original_resources(self):
        expected = {"xiaoyan": (60020, "xiaoyan"), "xiaozhang": (65570, "gangge"),
                    "yifei": (62320, "yifei")}
        with tempfile.TemporaryDirectory() as tmp:
            info = inspect_x40(ROOT, tmp)
            self.assertEqual(info["front"], {"entries": 13, "children": [57, 1]})
            self.assertEqual({v["identifier"]: (v["speaker_id"], v["internal_name"])
                              for v in info["voices"]}, expected)
            for v in info["voices"]:
                with self.subTest(voice=v["identifier"]):
                    self.assertEqual([len(s["blocks"]) for s in v["sections"]], [10, 16])
                    with zipfile.ZipFile(Path(tmp) / f"{v['speaker_id']}.zip") as archive:
                        layout = json.loads(archive.read("layout.json"))
                        self.assertEqual(layout["sections"], v["sections"])
                        check = hashlib.sha256()
                        for member in archive.namelist():
                            if member.endswith(".bin"):
                                check.update(archive.read(member))
                        self.assertEqual(check.hexdigest(), v["payload_sha256"])

    def test_reject_mismatched_or_truncated_models(self):
        source = next((ROOT / "音色模型").glob("小燕_*/*.dat")).read_bytes()
        with self.assertRaises(ValueError):
            _dat(source, 65570)
        with self.assertRaises(ValueError):
            _dat(source[:-1], 60020)
        with self.assertRaises(ValueError):
            _directory(b"IsResV4\0" + (16).to_bytes(4, "little") + (1).to_bytes(4, "little"))


if __name__ == "__main__":
    unittest.main()
