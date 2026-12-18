"""Refresh the reader's model assets, matched WAV previews and native lookup tables."""
import argparse
from io import BytesIO
from pathlib import Path
import struct
import wave
from zipfile import ZIP_DEFLATED, ZipFile, ZipInfo
import zlib

from catalog import BUILD, HERE, LOCAL

ASSETS = HERE.parents[1] / "app/src/main/assets"
VOICES = (
    (50001, "xiaoyan.jyx"), (50002, "xiaozhang.jyx"), (50003, "yifei.jyx"),
    (10001, "yunlong.jys"), (10002, "guishu.jys"), (10003, "jialin.jys"),
    (20001, "linglan.jys"), (20002, "yaxin.jys"),
    (100001, "shixiong.jyt"), (100002, "shimei.jyt"),
)
ABIS = ("arm64-v8a", "armeabi-v7a", "x86", "x86_64")
TABLES = ("sg_dictionary.h", "sg_offsets.h", "tx_offsets.h", "tx_tables.inc",
          "x40_offsets.h", "x40_tables.h", "x40_tables.inc")
TABLE_ARCHIVE = HERE / "runtime-tables.zip"


def variants():
    for sid, (number, name) in enumerate(VOICES):
        yield number, name, f"{sid}.wav", 16000
        if name.endswith(".jyt"):
            yield number, Path(name).stem + "_22k.jyt", f"{sid}_22k.wav", 22050


def expected_files():
    for number, name, preview, rate in variants():
        data = (BUILD / "models" / name).read_bytes()
        magic, voice, size, crc = struct.unpack_from("<4sIII", data)
        if (magic != (Path(name).suffix[1:].upper() + "1").encode() or voice != number
                or size != len(data)-16 or zlib.crc32(data[16:]) != crc):
            raise ValueError(f"Invalid model for {name}")
        yield ASSETS / "jiyue-tts" / name, data
        pcm = (BUILD / "pcm" / (Path(name).stem + ".pcm")).read_bytes()
        if len(pcm) < rate * 2 or len(pcm) % 2 or not any(pcm):
            raise ValueError(f"Invalid JNI preview for {name}")
        buf = BytesIO()
        with wave.open(buf, "wb") as clip:
            clip.setparams((1, 2, rate, 0, "NONE", "not compressed"))
            clip.writeframes(pcm)
        yield ASSETS / "voice-previews" / preview, buf.getvalue()
    for name in ("cmudict-LICENSE.txt", "pypinyin-LICENSE.txt"):
        yield ASSETS / "licenses" / name, (BUILD / name).read_bytes()


def sync(write):
    files = list(expected_files())
    if write:
        # Stable member timestamps avoid changing the archive on every rebuild.
        with ZipFile(TABLE_ARCHIVE, "w") as tables:
            for name in TABLES:
                tables.writestr(ZipInfo(name), (BUILD / "generated" / name).read_bytes(),
                                compress_type=ZIP_DEFLATED)
        for path, data in files:
            path.parent.mkdir(parents=True, exist_ok=True)
            path.write_bytes(data)
    with ZipFile(TABLE_ARCHIVE) as tables:
        if set(tables.namelist()) != set(TABLES):
            raise ValueError("Unexpected native lookup tables")
        for name in TABLES:
            if tables.read(name) != (BUILD / "generated" / name).read_bytes():
                raise ValueError(f"Stale lookup table: {name}")
    for path, data in files:
        if path.read_bytes() != data:
            raise ValueError(f"Stale reader input: {path}")
    print("Verified 12 models, 12 PCM previews, lookup tables and licenses.")


def verify_apk(apk, native_dir, offline=False):
    with ZipFile(apk) as archive:
        names = set(archive.namelist())
        if archive.testzip() or len(names) != len(archive.namelist()):
            raise ValueError("Damaged APK or duplicate entries")
        if any(any(s in name.lower() for s in ("sherpa", "kokoro", "onnxruntime", ".onnx")) for name in names):
            raise ValueError("Legacy voice runtime or models in APK")
        if {name for name in names if name.endswith(".so")} != {
                f"lib/{abi}/libjiyue_tts.so" for abi in ABIS}:
            raise ValueError("Unexpected APK native libraries")
        for abi in ABIS:
            lib = "libjiyue_tts.so"
            if archive.read(f"lib/{abi}/{lib}") != (native_dir / abi / lib).read_bytes():
                raise ValueError(f"Unverified native library in APK: {abi}")
        expected = {f"assets/jiyue-tts/{name}" for _, name, _, _ in variants()}
        expected.update(f"assets/voice-previews/{preview}" for _, _, preview, _ in variants())
        if expected != {n for n in names if n.startswith(("assets/voice-previews/", "assets/jiyue-tts/"))}:
            raise ValueError("Unexpected model or preview files")
        for name in expected:
            entry = archive.getinfo(name)
            if entry.compress_type or archive.read(entry) != (ASSETS.parent / name).read_bytes():
                raise ValueError(f"Compressed or mismatched APK entry: {name}")
        for name in ("licenses/cmudict-LICENSE.txt", "licenses/pypinyin-LICENSE.txt", "novel-sources.json"):
            if archive.read("assets/" + name) != (ASSETS / name).read_bytes():
                raise ValueError(f"Missing or changed app resource: {name}")
        manifest = archive.read("AndroidManifest.xml")
        network = any("android.permission.INTERNET".encode(enc) in manifest for enc in ("utf-8", "utf-16-le"))
        if network == offline:
            raise ValueError("Incorrect network permission for this build")
    print(f"Verified 12 model/preview pairs and 4 native ABIs in {apk}")


if __name__ == "__main__":
    parser = argparse.ArgumentParser(description=__doc__)
    mode = parser.add_mutually_exclusive_group()
    mode.add_argument("--write", action="store_true", help="replace app inputs from verified local outputs")
    mode.add_argument("--apk", type=Path, help="verify a packaged reader APK")
    options = parser.parse_args()
    if options.apk:
        verify_apk(options.apk, LOCAL / "build/app/jiyue-tts/android")
    else:
        sync(options.write)
