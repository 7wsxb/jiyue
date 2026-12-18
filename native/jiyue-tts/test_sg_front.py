"""Exercise the freestanding C frontend against independent pypinyin labels."""

import ctypes as ct
import os
from pathlib import Path
from random import Random
import subprocess
import sys
from tempfile import TemporaryDirectory
import unittest

from pypinyin.constants import PHRASES_DICT, PINYIN_DICT

from sg_context import HEADER, parse_rules, punctuation, render, rule_block
from sg_dictionary import DEFAULT_DEST, generate
from sg_lexicon import phrases
from sogou_front import PHONE_ID, phonemes, split_pinyin


class FrontendTest(unittest.TestCase):
    @classmethod
    def setUpClass(cls):
        temp = TemporaryDirectory()
        cls.addClassCleanup(temp.cleanup)
        root = Path(temp.name)
        include = DEFAULT_DEST / "generated"
        if not (include / "sg_dictionary.h").is_file():
            generate(root)
            include = root / "generated"
        # No model weights are required for label generation.
        (root / "sg_offsets.h").touch()
        src = Path(__file__).with_name("sg_front.c")
        lib = root / "frontend.so"
        subprocess.run([os.environ.get("CC", "cc"), "-std=c11", "-O2", "-fPIC",
                        "-dynamiclib" if sys.platform == "darwin" else "-shared",
                        f"-I{root}", f"-I{include}", str(src), "-o", str(lib)], check=True)
        native = ct.CDLL(str(lib))
        cls.front = native.sg_front
        cls.front.argtypes = [ct.c_char_p] + [ct.POINTER(ct.c_int)] * 3 + [ct.c_int]
        cls.front.restype = ct.c_int
        cls.paused = native.sg_front_paused
        cls.paused.argtypes = cls.front.argtypes + [ct.POINTER(ct.c_uint8)]
        cls.paused.restype = ct.c_int
        cls.join = native.sg_join_labels
        cls.join.argtypes = [ct.POINTER(ct.c_int), ct.c_int]
        cls.join.restype = ct.c_int

    def labels(self, text, capacity=None, pauses=None):
        capacity = len(text) + 2 if capacity is None else capacity
        arrays = [(ct.c_int * (capacity + 1))() for _ in range(3)]
        for array in arrays:
            array[capacity] = -123
        if pauses is None:
            count = self.front(text, *arrays, capacity)
        else:
            flags = (ct.c_uint8 * (capacity + 1))()
            flags[capacity] = 255
            count = self.paused(text, *arrays, capacity, flags)
            self.assertEqual(flags[capacity], 255)
            pauses.extend(i for i in range(capacity) if flags[i])
        for array in arrays:
            self.assertEqual(array[capacity], -123)
        self.assertLessEqual(count, capacity)
        return count if count < 0 else list(zip(*(a[:count] for a in arrays)))

    def test_pronunciation(self):
        for syllable, expected in {
            "zi": ("z", "ii"), "si": ("s", "ii"), "zhi": ("zh", "iii"),
            "ri": ("r", "iii"), "shi": ("sh", "iii"), "qqq": None,
            "yun": ("", "vn"), "xue": ("x", "ve"), "nv": ("n", "v"),
            "qiu": ("q", "iou"), "hui": ("h", "uei"), "lun": ("l", "uen"),
        }.items():
            if expected is None:
                with self.assertRaises(ValueError):
                    split_pinyin(syllable)
            else:
                self.assertEqual(split_pinyin(syllable), expected)
        self.assertEqual(phonemes("你好！"), [
            ("sil", 0, 0), ("n", 6, 1), ("i", 6, 1), ("-", 0, 0),
            ("h", 3, 1), ("ao", 3, 1), ("/", 7, 0), ("sil", 0, 0),
        ])

    def test_c_labels(self):
        rng = Random(42)
        sentences = ["今天天气很好，我们一起去公园散步。", "重庆银行行长", "四是四，十是十。",
                     "极阅听书，欢迎使用。", "秋月与圆云，温柔吹过微风。", "𠀀", "嗯"]
        sentences += rng.sample(list(PHRASES_DICT), 1000)
        sentences += [chr(x) for x in rng.sample(list(PINYIN_DICT), 1000)]
        for text in sentences:
            expected = [(PHONE_ID[p], t, lang) for p, t, lang in phonemes(text)]
            self.assertEqual(self.labels(text.encode(), len(expected)), expected, text)
            self.assertEqual(self.labels(text.encode(), len(expected) - 1), -2, text)

    def test_dictionary_group_boundaries(self):
        for text, expected, pauses in (
                ("去重庆银行呀", "*-*--/", 0), ("听一会儿呀", "*--/", 0),
                ("一会儿啊啊啊", "-*--/", 0), ("有中国特色的社会主义呀", "-" * 9 + "*/", 0),
                ("啊啊啊啊啊啊", "#----/", 1), ("啊重庆，银行啊", "#-/--/", 2),
                ("去公园。", "*-/", 0), ("你好吗", "--/", 0), ("数字一二三四。", "-#-*-/", 1)):
            with self.subTest(text=text):
                reference = phonemes(text)
                self.assertEqual("".join(p for p, _, _ in reference if p in "-*#/"), expected)
                self.assertEqual(sum(p == "pau" for p, _, _ in reference), pauses)
                labels = [(PHONE_ID[p], t, lang) for p, t, lang in reference]
                self.assertEqual(self.labels(text.encode(), len(labels)), labels)
                self.assertEqual(self.labels(text.encode(), len(labels) - 1), -2)

    def test_boundary_levels_and_explicit_pauses(self):
        for text, edges, pause in (
                ("啊啊啊\x1b啊啊啊", "--*--/", None),
                ("啊啊啊\x1d啊啊啊", "--#--/", None),
                ("啊啊啊\x1b啊啊啊\x1d啊啊啊，啊啊啊", "--*--#--/--/", "pau"),
                ("听一会儿\x1d去重庆", "*-#*-/", None),
                ("听一会儿\x1c 去重庆", "*-#*-/", "pau"),
                ("啊\x1c　啊", "#/", "pau"),
                ("啊\x1b\x1d”啊", "#/", None),
                ("啊\x1d、啊", "//", None),
                ("啊\x1c，”\x1d啊", "//", "pau")):
            with self.subTest(text=text):
                reference = phonemes(text)
                self.assertEqual("".join(p for p, _, _ in reference if p in "-*#/"), edges)
                self.assertEqual([p for p, _, _ in reference if p in ("pau", "sp")],
                                 [pause] if pause else [])
                expected = [(PHONE_ID[p], t, lang) for p, t, lang in reference]
                flags = []
                self.assertEqual(self.labels(text.encode(), len(expected), flags), expected)
                self.assertEqual(flags, [i for i, (p, _, _) in enumerate(reference) if p == "pau" and "\x1c" in text and "，" not in text])
                self.assertEqual(self.labels(text.encode(), len(expected) - 1, []), -2)

    def test_dictionary_punctuation(self):
        # The final DurIAN stream was captured after normalization. Several
        # marks in dict.dat are dropped rather than pronounced as pauses.
        for mark in "".join(punctuation().values()) + ",;:!? .—()":
            for hint in ("", "\x1d"):
                with self.subTest(mark=mark, hint=hint):
                    text = "天" + hint + mark + "地"
                    reference = phonemes(text)
                    pause = []
                    if mark in "、…。：；！？;:!?":
                        edge, pause = "/", ["sil"]
                    elif mark in "，, ":
                        edge, pause = "#" if mark == " " else "/", ["pau"]
                    else:
                        edge = "#" if hint else "*" if mark in "（(" else "-"
                    self.assertEqual(reference[3], (edge, 0 if edge == "-" else 7, 0))
                    self.assertEqual([p for p, _, _ in reference[1:-1] if p in ("sil", "pau", "sp")], pause)
                    self.assertEqual(self.labels(text.encode(), len(reference)),
                                     [(PHONE_ID[p], t, lang) for p, t, lang in reference])

    def test_durian_phones_against_arm64(self):
        for text, sequence in (
                ("我想你", "uo6 -0 x6 iang6 -0 n3 i3"),
                ("一二三", "i1 -0 ar4 -0 s1 an1"),
                ("不会", "b2 u2 -0 h4 uei4"),
                ("看一看", "k4 an4 -0 i5 -0 k4 an4"),
                ("一会儿", "i2 -0 h4 ueir4"),
                ("一点儿", "i4 -0 d3 iar3"),
                ("有点儿", "iou6 -0 d3 iar3"),
                ("女儿", "n3 v3 -0 er2"),
                ("早上好！", "z3 ao3 -0 sh5 ang5 *7 h3 ao3"),
                ("一起去公园", "i4 -0 q3 i3 *7 q4 v4 *7 g1 ong1 -0 van2")):
            with self.subTest(text=text):
                tokens = ("sil0 " + sequence + " /7 sil0").split()
                expected = [(p[:-1], int(p[-1]), int(p[:-1] not in ("sil", "-", "*", "/")))
                            for p in tokens]
                self.assertEqual(phonemes(text), expected)
                self.assertEqual(self.labels(text.encode(), len(expected)),
                                 [(PHONE_ID[p], t, lang) for p, t, lang in expected])

    def test_context_ignores_internal_boundaries(self):
        for left, right in (("弹", "窗"), ("抽", "血")):
            plain = self.labels((left + right).encode())
            for marker in ("\x1b", "\x1c", "\x1d"):
                with self.subTest(left=left, right=right, marker=marker):
                    text = left + marker + right
                    marked = self.labels(text.encode())
                    self.assertEqual([v for v in marked if v[2]], [v for v in plain if v[2]])
                    self.assertEqual(marked, [(PHONE_ID[p], t, l) for p, t, l in phonemes(text)])

    def test_joined_prefix_keeps_pause_but_not_next_phone(self):
        for sep, extra in (("、", 1), ("”", 0), ("、“", 1), ("，", 1),
                           ("，”", 1), ("。”", 1), ("\x1c ", 1), ("\x1d", 0)):
            for right in ("钟声。", "啊。"):
                with self.subTest(separator=sep, right=right):
                    left = "远处" + sep
                    prefix = self.labels(left.encode())
                    whole = self.labels((left + right).encode())
                    ids = (ct.c_int * len(whole))(*(phone for phone, _, _ in whole))
                    cut = self.join(ids, len(prefix))
                    self.assertEqual(cut, len(prefix) - 1 + extra)
                    self.assertEqual(whole[cut:], self.labels(right.encode())[1:])

    def test_durian_phrase_table(self):
        words = phrases()
        self.assertEqual(len(words), 79880)
        self.assertEqual(sum(map(len, words)), 203808)
        self.assertEqual(words["早上"], ("zao3", "shang5"))
        self.assertEqual(words["有点儿"], ("you6", "dian3", "er_1"))
        self.assertEqual(words["人工智能"], ("ren2", "gong1", "zhi4", "neng2"))
        self.assertEqual(words["银行"], ("yin2", "hang2"))
        self.assertEqual(words["行长"], ("hang2", "zhang3"))

    def test_vendor_table(self):
        self.assertEqual(HEADER.read_text(encoding="utf-8"), render())
        with self.assertRaises(ValueError):
            rule_block(b'\x06\0\0\0v1.1.0\xff\xff\xff\xffbegin char "')
        # Do not silently drop POS constraints, alternate readings or ranges.
        self.assertEqual(parse_rules('''begin char "行"
MatchChar(-1,-1,"两") & POS(0,"n"):hang2
MatchChar(-1,-1,"两"):hang2/xing2
MatchChar(-2,-1,"两"):hang2
end'''), {})

    def test_sogou_context(self):
        for text, index, expected in (
                ("弹窗", 0, "tan2"), ("弹孔", 0, "dan4"), ("一尺", 0, "yi4"),
                ("盛满", 0, "cheng2"), ("还我", 0, "huan2"), ("圈养", 0, "juan4"),
                ("两行", 1, "hang2"), ("办得了", 2, "liao3"), ("朴宝剑", 0, "piao2"),
                ("朴宝", 0, "piao2"), ("𠀀抽血", 2, "xie3"), ("抽，血", 1, "xue4"),
                ("行路", 0, "xing2"), ("一行人", 1, "xing2")):
            with self.subTest(text=text):
                labels = self.labels(text.encode())
                self.assertEqual(labels, [(PHONE_ID[p], t, lang) for p, t, lang in phonemes(text)])
                syllables = [[]]
                for phone, tone, language in labels:
                    if language == 1:
                        syllables[-1].append((phone, tone))
                    elif syllables[-1]:
                        syllables.append([])
                self.assertEqual(syllables[index], [(PHONE_ID[p], int(expected[-1]))
                                 for p in split_pinyin(expected[:-1]) if p])
        self.assertEqual(self.labels("弹".encode() + b"\xe2\x80"), -1)

    def test_english(self):
        self.assertEqual(self.labels(b"AI", 6), [
            (3, 0, 0), (108, 8, 2), (222, 0, 0), (101, 8, 2), (225, 7, 0), (3, 0, 0),
        ])
        mixed = self.labels("你好，Hello world！".encode(), 32)
        self.assertEqual([p for p, t, lang in mixed if t == 8 and lang == 2],
                         [111, 106, 116, 120, 107, 116, 104])
        self.assertEqual(mixed[6:-2], [
            (223, 7, 0), (111, 8, 2), (106, 8, 2), (222, 0, 0),
            (116, 8, 2), (120, 8, 2), (222, 0, 0), (107, 8, 2), (116, 8, 2), (104, 8, 2)])
        self.assertNotIn((1, 0, 0), mixed)
        self.assertEqual(self.labels(b"Hello world", 13), [
            (3, 0, 0), (111, 8, 2), (98, 8, 2), (222, 0, 0), (116, 8, 2),
            (120, 8, 2), (223, 7, 0), (131, 8, 2), (107, 8, 2), (116, 8, 2),
            (104, 8, 2), (225, 7, 0), (3, 0, 0)])
        self.assertEqual([p for p, _, lang in self.labels(b"xyzxyz", 64) if lang],
                         [p for p, _, lang in self.labels(b"X Y Z X Y Z", 64) if lang])
        self.assertEqual(self.labels(b"WW", 8), -2)

    def test_silent_span(self):
        for raw in [b"", b" \t\n", "，。…！".encode(), "“”　".encode()]:
            self.assertEqual(self.labels(raw), [])

    def test_invalid_text(self):
        for raw in [b"\xc2", b"\xe2\x80", b"\x80", b"\xed\xbf\xbf",
                    b"\xe0\x81\x81", b"\xf4\x90\x80\x80", "猫🐱".encode()]:
            self.assertEqual(self.labels(raw), -1, raw)


if __name__ == "__main__":
    unittest.main()
