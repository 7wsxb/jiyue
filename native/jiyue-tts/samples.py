"""Wrap raw PCM returned by Smoke in WAV, without normalization or audio edits."""

import argparse
from pathlib import Path
import wave
from zipfile import ZipFile, ZIP_DEFLATED

from catalog import BUILD, LOCAL


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("directory", type=Path, nargs="?", help="custom PCM and sample output directory")
    custom = parser.parse_args().directory
    directory = custom or BUILD / "pcm"
    output = custom or LOCAL
    voices = {"yunlong":"云龙", "guishu":"诡叔", "jialin":"嘉林", "linglan":"铃兰", "yaxin":"雅欣"}
    voices.update({"xiaoyan": "小燕", "xiaozhang": "小张", "yifei": "一菲"})
    voices.update({"shixiong": "师兄", "shimei": "师妹"})
    if not custom or any(directory.glob("*_22k.pcm")):
        voices.update({"shixiong_22k": "师兄-22050Hz", "shimei_22k": "师妹-22050Hz"})
    with ZipFile(output / "极阅听书-十音色.zip", "w", compression=ZIP_DEFLATED) as archive:
        for ident, name in voices.items():
            rate = 22050 if ident.endswith("_22k") else 16000
            data = (directory / (ident + ".pcm")).read_bytes()
            if len(data) % 2 or len(data) < rate * 2 or not any(data):
                raise ValueError(f"invalid PCM for {ident}")
            path = directory / (name + ".wav")
            with wave.open(str(path), "wb") as wav:
                wav.setparams((1, 2, rate, 0, "NONE", "not compressed"))
                wav.writeframes(data)
            archive.write(path, path.name)


if __name__ == "__main__":
    main()
