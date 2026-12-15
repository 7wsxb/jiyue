"""Verify VoiceAI 2.0 / 3.0 metadata without loading the SDK or authenticating signatures."""
import argparse
import hashlib
import json
import math
import re
import zipfile
from collections import Counter
from pathlib import Path

import numpy as np

from catalog import DEFAULT_ROOT


NCNN_MARKERS = {"text": b"7767517", "binary": (7767517).to_bytes(4, "little")}
# ModelBin type tags checked by the bundled arm64 reader at 0x1e3528..0x1e3550.
WEIGHT_TAGS = {"fp16": 0x01306B47, "int8": 0x000D4B38, "fp32": 0x0002C056, "zero": 0}


def fields(data):
    # The supplied sign.dat files use only short length-delimited fields.
    while data:
        if len(data) < 2 or data[0] not in (10, 18, 26) or data[1] >= 128 or len(data) < 2 + data[1]:
            raise ValueError("unsupported or truncated sign.dat field")
        end = 2 + data[1]
        yield data[0] >> 3, data[2:end]
        data = data[end:]


def read_manifest(data):
    items = list(fields(data))
    if len(items) < 3 or items[0][0] != 1 or not items[0][1] or items[-1][0] != 3:
        raise ValueError("invalid sign.dat envelope")
    files = {}
    for tag, raw in items[1:-1]:
        pair = list(fields(raw))
        if tag != 2 or [x for x, _ in pair] != [1, 2] or len(pair[1][1]) != 16:
            raise ValueError("invalid sign.dat file entry")
        name = pair[0][1].decode("utf-8")
        if not name or name in files or name != Path(name).name:
            raise ValueError(f"invalid sign.dat filename: {name}")
        files[name] = pair[1][1]
    return items[-1][1], files


def verify_package(folder, archive, names):
    version, files = read_manifest((folder / "sign.dat").read_bytes())
    if set(files) != names or (folder / "version.txt").read_bytes() != version:
        raise ValueError(f"unexpected version or file list for {folder}")
    with zipfile.ZipFile(archive) as source:
        if sorted(source.namelist()) != sorted(names | {"sign.dat", "version.txt"}):
            raise ValueError(f"ZIP entries differ from sign.dat: {archive}")
        for name in source.namelist():
            data = (folder / name).read_bytes()
            if name in files and hashlib.md5(data).digest() != files[name]:
                raise ValueError(f"sign.dat digest mismatch: {folder / name}")
            if source.read(name) != data:
                raise ValueError(f"ZIP content mismatch: {folder / name}")
    return {"version": version.decode("utf-8"), "matching_md5_entries": len(files)}


def param_info(path):
    data = path.read_bytes()
    entropy = -sum(n/len(data)*math.log2(n/len(data)) for n in Counter(data).values())
    # The arm64 graph loader goes through an intermediate transform before the
    # parser at 0x1e85d4 reads the decimal magic, layer count and blob count.
    header = re.match(rb"\s*7767517\s+([1-9]\d{0,9})\s+([1-9]\d{0,9})\s", data)
    return {"bytes": len(data), "entropy": round(entropy, 5),
            "ncnn_text_header": list(map(int, header.groups())) if header else None,
            "ncnn_text_offset": data.find(NCNN_MARKERS["text"]),
            "ncnn_binary_offset": data.find(NCNN_MARKERS["binary"])}


def weight_info(data):
    """Measure the *stored bytes*. This cannot identify the original precision."""
    if not data:
        raise ValueError("empty weight file")
    counts = np.zeros(256, dtype=np.int64)
    values = np.frombuffer(data, np.uint8)
    for start in range(0, len(data), 1 << 20):
        counts += np.bincount(values[start:start + (1 << 20)], minlength=256)
    probabilities = counts[counts > 0] / len(data)
    rates = {}
    for size in (2, 4):
        samples = np.frombuffer(data, f"<f{size}", count=len(data) // size)
        rates[f"fp{size * 8}"] = round(float((~np.isfinite(samples)).mean()), 7) if samples.size else None
    return {"entropy": round(float(-probabilities @ np.log2(probabilities)), 5),
            "raw_nonfinite_fraction": rates,
            "ncnn_tag_counts": {k: data.count(v.to_bytes(4, "little")) for k, v in WEIGHT_TAGS.items()}}


def common_prefix_bytes(left, right):
    """Compare stored prefixes without assuming any header layout."""
    length = 0
    with left.open("rb") as a, right.open("rb") as b:
        while True:
            x, y = a.read(4096), b.read(4096)
            if not x or not y:
                return length
            if x != y:
                return length + next((i for i, pair in enumerate(zip(x, y)) if pair[0] != pair[1]),
                                     min(len(x), len(y)))
            length += len(x)


def graph_candidates(root):
    """Look for NCNN markers regardless of filename, also inside each original ZIP.

    A match only identifies a candidate. Files in other formats are reported by
    name for inspection, with no claim that they contain either target voice.
    """
    matches = []
    other_names = []
    scanned = 0

    def scan(name, source):
        nonlocal scanned
        scanned += 1
        if name.lower().endswith((".param", ".param.bin", ".onnx", ".tflite", ".pt", ".safetensors")):
            other_names.append(name)
        tail = b""
        offset = 0
        while chunk := source.read(1 << 20):
            block = tail + chunk
            for kind, marker in NCNN_MARKERS.items():
                index = block.find(marker)
                if index >= 0:
                    matches.append({"file": name, "kind": kind, "offset": offset - len(tail) + index})
                    return
            offset += len(chunk)
            tail = block[-6:]

    for path in sorted(root.rglob("*")):
        if not path.is_file() or path.is_symlink() or path.name == "sign.dat":
            continue
        name = path.relative_to(root).as_posix()
        if path.suffix.lower() == ".zip":
            with zipfile.ZipFile(path) as archive:
                for item in archive.infolist():
                    if item.is_dir() or Path(item.filename).name == "sign.dat":
                        continue
                    with archive.open(item) as source:
                        scan(name + "!" + item.filename, source)
        else:
            with path.open("rb") as source:
                scan(name, source)
    return {"scanned_files_and_members": scanned, "ncnn_marker_hits": matches,
            "other_graph_filenames": other_names}


def probe(root):
    folder = root / "腾讯 VoiceAI"
    archives = folder / "原始压缩包"
    speakers = ["师兄_shixiong", "师妹_shimei"]
    rates = {"16k": 16000, "22k": 22050}
    models = [folder / "音色模型" / s for s in speakers]
    names = {f"config_{quality}.json" for quality in rates}
    names.update(f"{part}_{quality}.ncnn.liteav{kind}" for part in ("encdp", "flowdec")
                 for quality in rates for kind in ("params", "bin"))
    checks = {"common": verify_package(folder / "公共资源", archives / "common_resources_2.0.zip",
                                       {"common_resources.bin"})}
    for model in models:
        voice = model.name.split("_")[1]
        checks[voice] = verify_package(model, archives / f"voice_{voice}_3.0.zip", names)
    graphs = {}
    maps = {}
    profiles = {}
    for quality, sample_rate in rates.items():
        for model in models:
            cfg = json.loads((model / f"config_{quality}.json").read_bytes())
            mapping = cfg["phoneme_id_map"]
            if (cfg["speaker_id_map"] != {model.name.split("_")[1]: 0}
                    or cfg["audio"]["sample_rate"] != sample_rate
                    or cfg["num_speakers"] != 1
                    or not all(isinstance(v, list) and len(v) == 1 and type(v[0]) is int
                               for v in mapping.values())
                    or {v[0] for v in mapping.values()} != set(range(cfg["num_symbols"]))):
                raise ValueError(f"invalid model config: {model} {quality}")
            if quality in maps and maps[quality] != mapping:
                raise ValueError("voice-specific phoneme mappings detected")
            maps[quality] = mapping
            profiles[quality] = {"sample_rate": sample_rate, "piper_version": cfg["piper_version"],
                                 "hop_length": cfg["hop_length"], "num_symbols": cfg["num_symbols"],
                                 "entries": len(mapping), "test_tokens": "^ n i 2 h ao 3 ， EN:HH EN:AH0 EN:L EN:OW1 。 $".split()}
            profiles[quality]["test_ids"] = [mapping[t][0] for t in profiles[quality]["test_tokens"]]
        for part in ("encdp", "flowdec"):
            prefix = f"{part}_{quality}.ncnn.liteav"
            params = [model / (prefix + "params") for model in models]
            weights = [(model / (prefix + "bin")).read_bytes() for model in models]
            graphs[f"{part}_{quality}"] = {
                "params": [param_info(p) for p in params],
                "params_identical": params[0].read_bytes() == params[1].read_bytes(),
                "weights_identical": weights[0] == weights[1],
                "weight_bytes": [len(w) for w in weights],
                "weights": [weight_info(w) for w in weights]}
    prefix_bytes = {
        model.name: {
            "same_rate_encdp_flowdec_weights": {
                q: common_prefix_bytes(model / f"encdp_{q}.ncnn.liteavbin",
                                       model / f"flowdec_{q}.ncnn.liteavbin") for q in rates},
            "same_stage_16k_22k_params": {
                part: common_prefix_bytes(model / f"{part}_16k.ncnn.liteavparams",
                                          model / f"{part}_22k.ncnn.liteavparams")
                for part in ("encdp", "flowdec")},
        } for model in models
    }
    return {"manifest_checks": checks, "profiles": profiles, "graphs": graphs,
            "shared_prefix_bytes": prefix_bytes,
            "resource_scan": graph_candidates(root)}, maps


if __name__ == "__main__":
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("root", type=Path, nargs="?", default=DEFAULT_ROOT)
    parser.add_argument("--export-phonemes", type=Path, help="Optional directory for shared token-to-ID tables")
    args = parser.parse_args()
    report, maps = probe(args.root)
    if args.export_phonemes:
        args.export_phonemes.mkdir(parents=True, exist_ok=True)
        for rate, mapping in maps.items():
            target = args.export_phonemes / f"phonemes_{rate}.json"
            target.write_text(json.dumps({k: v[0] for k, v in mapping.items()}, ensure_ascii=False,
                                         separators=(",", ":")) + "\n", encoding="utf-8")
    print(json.dumps(report, indent=2, ensure_ascii=False))
