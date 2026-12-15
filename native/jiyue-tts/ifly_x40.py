"""Inspect the supplied X40 v2 resources and optionally export lossless DAT blocks.

No inference semantics are implied by a block's storage width or scale byte.
"""

import argparse
from collections import Counter
import hashlib
import json
from pathlib import Path
import struct
import zipfile

from catalog import DEFAULT_ROOT, assets


MAGIC = b"IsResV4\0"


def _body(source, irf):
    if len(source) < 448 + 1024 or struct.unpack_from(">II", source) != (448, 32):
        raise ValueError("Unknown X40 resource header")
    raw = source[448:]
    # Both kinds contain long runs of 32-byte-aligned encoded zero padding.
    start = (len(raw) - 1024 + 31) // 32 * 32 if irf else 32
    chunks = [raw[i:i + 32] for i in range(start, start + 960, 32)]
    pattern, repeats = Counter(chunks).most_common(1)[0]
    if repeats != len(chunks):
        raise ValueError("Unexpected X40 padding")
    table = [bytes(x ^ v for x in range(256)) for v in pattern]
    result = bytearray(len(raw))
    for i, translation in enumerate(table):
        result[i::32] = raw[i::32].translate(translation)
    return memoryview(result)


def _directory(data):
    if len(data) < 16 or data[:8] != MAGIC:
        raise ValueError("Missing IsResV4 directory")
    size, count = struct.unpack_from("<II", data, 8)
    cursor = 16 + 24 * count
    if size != len(data) or cursor > size:
        raise ValueError("Invalid IsResV4 directory size")
    entries = []
    for i in range(count):
        offset, length = struct.unpack_from("<II", data, 32 + 24 * i)
        if offset < cursor or offset + length > size:
            raise ValueError("IsResV4 section overlap or truncation")
        cursor = offset + length
        entries.append(data[offset:cursor])
    return entries


def _irf(source):
    data = _body(source, True)
    if any(data[-1024:]):
        raise ValueError("Unexpected IRF trailer")
    entries = _directory(data[:-1024])
    # Entry 0 is a version record that shares the directory magic.
    nested = [_directory(block) for block in entries[1:] if block[:8] == MAGIC]
    return {"entries": len(entries), "children": [len(items) for items in nested]}, nested


def _dat(source, speaker_id, output=None):
    data = _body(source, False)
    number, first, second, major, minor = struct.unpack_from("<IIIHH", data)
    if (number != speaker_id or data[16:24] != MAGIC or (major, minor) != (2, 3)
            or min(first, second) < 1024 or first + second + 1024 != len(data)):
        raise ValueError("Invalid DAT header or mismatched speaker")
    parts = {"header.bin": data[:1024]}
    sections = []
    start = 1024
    for index, (size, count) in enumerate(((first, 10), (second, 16))):
        segment = data[start:start + size]
        parts[f"{index}/header.bin"] = segment[:1024]
        offsets = struct.unpack_from("<20I", segment)
        rows = struct.unpack_from("<20H", segment, 80)
        cols = struct.unpack_from("<20H", segment, 120)
        if offsets[0] or any(rows[count:] + cols[count:] + offsets[count:]):
            raise ValueError("Unexpected DAT parameter table")
        blocks = []
        for i in range(count):
            begin = offsets[i] + 1024
            end = offsets[i + 1] + 1024 if i + 1 < count else size
            elements = rows[i] * cols[i]
            if not elements or not 1024 <= begin < end <= size:
                raise ValueError("Invalid DAT block bounds")
            width, remainder = divmod(end - begin, elements)
            if remainder or width not in (1, 2, 4):
                raise ValueError("Invalid DAT block shape")
            parts[f"{index}/{i:02d}.bin"] = segment[begin:end]
            blocks.append({"shape": [rows[i], cols[i]], "element_bytes": width,
                           "parameter_byte": segment[160 + i]})
        sections.append({"bytes": size, "blocks": blocks})
        start += size
    digest = hashlib.sha256(data).hexdigest()
    if output is not None:
        with zipfile.ZipFile(output, "x", compression=zipfile.ZIP_DEFLATED) as archive:
            for name, part in parts.items():
                archive.writestr(name, part)
            archive.writestr("layout.json", json.dumps({"id": number, "sections": sections,
                                                       "payload_sha256": digest}))
        with zipfile.ZipFile(output) as archive:
            reconstructed = hashlib.sha256()
            for name in parts:
                reconstructed.update(archive.read(name))
            if reconstructed.hexdigest() != digest:
                raise ValueError("DAT export failed round-trip check")
    return {"sections": sections, "payload_sha256": digest}


def inspect_x40(root, output=None):
    root = Path(root).resolve()
    config = json.loads((root / "iflyx40_ext_config.json").read_text(encoding="utf-8"))
    common = assets(root, root / "公共资源", config["common"])
    front, _ = _irf((root / common[0][0]).read_bytes())
    voices = []
    if output is not None:
        output = Path(output)
        output.mkdir(parents=True, exist_ok=True)
    for voice in config["speakers"]:
        if voice["online"]:
            continue
        folder = root / "音色模型" / (voice["name"] + "_" + voice["identifier"])
        paths = {Path(name).suffix: root / name for name, _ in assets(root, folder, voice)}
        info, nested = _irf(paths[".irf"].read_bytes())
        metadata = [item for group in nested for item in group if item[:8] == b"iflytek\0"]
        if len(metadata) != 1 or len(metadata[0]) < 112:
            raise ValueError("Missing X40 speaker metadata")
        speaker_id, name = struct.unpack_from("<I32s", metadata[0], 76)
        package = output / f"{speaker_id}.zip" if output is not None else None
        dat = _dat(paths[".dat"].read_bytes(), speaker_id, package)
        voices.append({"identifier": voice["identifier"], "internal_name": name.rstrip(b"\0").decode("ascii"),
                       "speaker_id": speaker_id, "irf": info, **dat})
    return {"front": front, "voices": voices}


if __name__ == "__main__":
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--root", type=Path, default=DEFAULT_ROOT / "讯飞 X40")
    parser.add_argument("--export", type=Path, help="write new local ZIPs; existing files are preserved")
    args = parser.parse_args()
    print(json.dumps(inspect_x40(args.root, args.export), ensure_ascii=False, indent=2))
