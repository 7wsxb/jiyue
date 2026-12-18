"""X40 v2 Mandarin and English feature encoder for the offline inference probe.

The 1009 ordered (question, argument) pairs and phone classes are data
describing this model's inputs. They are represented here by ranges and
groups, without loading a vendor library. The first 898 answers are reused by
the acoustic network. Word/phrase breaks and tone sandhi must come from the
caller for faithful prosody. The fallback is intended only for diagnostics.
"""

from operator import index

import numpy as np


DURATION_DIM = 1009
ACOUSTIC_DIM = 898
FRAME_DIM = 11

# Ordered local phone sets for 7001..7066, then 101001..101119.
# The last 37 classes capture similarities across English and Mandarin.
_GROUPS = (
    # English, indices 0..65
    (12, 14, 16, 13, 15, 17), (21, 22, 24), (10, 1, 4, 3, 2, 8, 6, 7, 5, 11, 18),
    (12, 13, 21, 10, 11), (12, 13, 21), (3, 2), (10, 11), (15, 14, 4, 1, 22), (8, 7, 5, 6),
    (16, 17, 24), (12, 13), (14, 15), (16, 17), (12, 14, 16), (12, 14), (13, 15, 17),
    (4, 1, 2, 3, 5, 8), (4, 1, 5, 8), (4, 1), (5, 8), (2, 3), (4, 5, 2), (1, 8, 3), (4, 5),
    (1, 8), (44, 42, 36, 35, 37, 38, 43), (41, 39, 29, 27, 23, 40),
    (45, 47, 32, 34, 28, 33, 31, 30, 46), (44, 42, 36, 35, 37, 33, 31),
    (41, 39, 29, 27, 23, 46, 38, 43), (45, 47, 32, 34, 28, 40, 30), (25, 42, 44, 43),
    (45, 47, 46), (36, 41, 38, 39, 34, 27, 23, 40), (36, 41, 38), (39, 34, 27, 23, 40),
    (35, 37, 29, 32, 28, 33, 31, 30), (42, 44, 37, 33, 31), (45, 47, 30, 40),
    (36, 41, 39, 27, 23, 34, 43, 38, 46), (36, 41), (39, 34, 27, 23, 43, 38, 46),
    (35, 29, 32, 28), (28, 29, 30, 31), (35, 28, 29, 30, 31), (34, 32, 33), (36, 38),
    (39, 41, 27, 23), (39, 40, 41), (39, 41), (42, 44, 43), (25, 42, 44, 43), (45, 47, 46),
    (26, 29, 30, 31), (34, 32, 33, 35, 38, 36, 37, 39, 40, 41, 27, 23),
    (35, 38, 36, 37, 39, 40, 41, 27, 23), (34, 32, 33, 36, 37, 39, 40, 41, 27, 23),
    (36, 37, 39, 40, 41, 27, 23), (29, 28), (41, 38, 46, 43), (39, 41, 38, 46, 43),
    (47, 40, 30), (45, 47, 40, 30), (44, 31, 37, 33), (42, 44, 31, 37, 33), (48, 49, 50),
    # Mandarin, indices 66..147
    (54, 55, 56), (54, 56), (57, 58, 59), (60, 61, 62), (60, 62), (60, 61, 62, 63), (54, 60),
    (55, 61), (56, 62), (64, 67, 66), (64, 67, 69), (64, 67), (64, 65), (67, 68), (69, 70, 71),
    (69, 70), (72, 73, 74), (73, 74), (65, 68, 70), (65, 68, 70, 71), (54, 56, 60, 62, 63),
    (64, 65, 66), (64, 65, 66, 67, 68), (64, 65, 66, 67, 68, 69, 70, 71),
    (65, 68, 70, 71, 55, 61), (54, 55, 56, 57, 58, 59, 60, 61, 62, 63), (75, 109, 111, 85, 110),
    (76, 77, 78, 88, 89, 90, 82, 112), (79, 83, 84, 80, 86, 87, 81),
    (91, 92, 93, 94, 95, 96, 97, 98, 99, 100, 101, 102, 103, 104, 105, 106, 115, 116),
    (91, 92, 93, 94, 95, 96, 97, 98, 115), (91, 92, 93, 94), (95, 96, 97, 98),
    (99, 100, 101, 102, 103, 104, 105, 106, 116), (99, 100, 101), (102, 103, 104, 105, 106),
    (107, 108), (75, 109, 111), (76, 77, 78, 88, 89), (78, 88, 89), (90, 82, 112), (80, 86, 87),
    (79, 83, 84), (75, 85, 91, 99), (85, 91, 99), (85, 110),
    (76, 86, 78, 83, 82, 90, 95, 102, 104), (76, 86, 78, 83, 82, 90, 95, 102),
    (78, 83, 95, 102), (79, 87, 88, 109, 92, 110, 100, 96, 103, 105),
    (87, 88, 109, 92, 110, 100, 96, 103, 105), (109, 92, 110, 100), (96, 103, 105), (96, 103),
    (80, 77, 111, 84, 93, 101, 97, 106, 112), (77, 111, 84, 93, 101, 97, 106, 112),
    (81, 89, 98, 94), (89, 98, 94), (83, 84), (82, 112), (85, 110), (75, 91), (76, 77),
    (111, 77), (109, 111), (109, 88), (92, 94), (88, 89), (82, 83), (112, 84), (82, 85),
    (86, 85), (91, 99), (95, 102), (93, 101, 97, 106), (93, 97), (101, 106), (93, 101),
    (97, 106), (92, 100), (110, 87),
    (79, 87, 88, 109, 92, 110, 100, 96, 103, 105, 80, 77, 111, 84, 93, 101, 97, 112, 106),
    # Cross-language, indices 148..184
    (70, 65, 68, 64, 17, 13, 15, 12), (66, 56, 10, 1), (72, 73, 102, 21, 22, 24), (70, 17),
    (65, 13), (68, 15), (64, 12), (66, 10), (56, 1), (72, 21), (73, 22), (102, 24), (67, 14),
    (69, 16), (54, 4), (56, 3), (63, 2), (57, 5), (11,), (71, 18), (79, 25), (107, 44),
    (79, 42), (83, 37), (80, 47), (80, 45), (75, 29), (78, 39), (86, 40), (78, 41), (75, 28),
    (85, 34), (82, 31), (80, 26), (74, 23), (63, 9), (85, 32),
)


def _questions():
    # X40 orders by context phone (previous, current, next) within each language.
    result = []

    def add(q, arguments, base=0):
        result.extend((q, base + arg) for arg in arguments)

    for offset in range(3):
        add(6 + offset, (9001,))
        add(3 + offset, (6001, 6002))
    result.extend(((2, -1), (1, 0), (2, 0), (2, 1)))
    initials = (
        (25, 10, 21, 1, 3, 4, 11, 20, 17, 18, 12, 13, 14, 16, 7, 8, 9, 2, 5),
        (1001, 26, 24, 17, 1, 4, 3, 22, 11, 19, 13, 14, 15),
        (1001, 26, 23, 15, 16, 17, 18, 3, 1, 6, 4, 22, 13, 14, 7, 8, 9, 11, 19),
    )
    finals = (
        (27, 28, 29, 37, 38, 39, 41, 42, 46, 43, 59, 32, 33, 35, 36),
        (1002, 44, 45, 47, 49, 50, 51, 57, 58, 37, 38, 39, 60, 42, 46, 43, 32, 33, 35, 36, 62,
         63, 65, 68, 59, 69, 72, 52, 53, 54, 71, 74, 73, 70, 75, 79, 78, 67, 80, 64),
        (1002, 44, 47, 48, 50, 51, 57, 58, 37, 72, 69, 71, 74, 73, 53, 54, 52, 80, 70, 75, 79,
         78, 66, 64, 82, 81, 67, 76, 77),
    )
    final_order = (22, 56, 58, 23, 24, 25, 35, 36, 37, 27, 32, 57, 33, 34, 26, 29,
                   59, 30, 31, 28, 54, 55, 38, 39, 40, 41, 42, 43, 44, 45, 46, 48,
                   47, 49, 50, 53, 51, 52)
    for offset in range(3):
        add(6 + offset, initials[offset], 101000)
        add(3 + offset, range(1, 22), 100000)
        add(6 + offset, finals[offset], 101000)
        add(3 + offset, final_order, 100000)
    english = (
        (29, 30, 31, 38, 39, 40, 41, 42, 43, 59, 60, 61, 62, 63, 64, 65),
        (26, 27, 28, 29, 30, 31, 32, 33, 34, 35, 36, 37, 38, 39, 40, 41, 42, 43, 44, 45, 46, 48,
         47, 49, 50, 51, 52, 53, 54, 55, 56, 57, 58, 59, 60, 61, 62, 63, 64, 65),
        (26, 27, 28, 32, 33, 34, 35, 36, 37, 44, 45, 46, 48, 47, 49, 50, 51, 52, 53, 54, 55, 56,
         57, 58),
    )
    eng_order = (25, 44, 42, 37, 36, 35, 30, 47, 45, 29, 39, 40, 41, 28, 34, 31, 33, 26, 23, 9,
                 32, 43, 38, 46, 12, 14, 16, 13, 17, 15, 21, 22, 24, 10, 1, 4, 3, 2,
                 8, 6, 7, 5, 11, 18)
    for offset in range(3):
        add(6 + offset, (8001, 8003, 8002))
        add(6 + offset, english[offset], 7000)
        add(6 + offset, (1, 3, 2, 4, 5, 7, 6, *range(8, 21), 22, 23, 24, 25), 7000)
        add(3 + offset, eng_order, 5000)
    for i, (tone_class, stress) in enumerate(zip(_TONE_CLASSES, _STRESS)):
        add(9 + i, (-5, 5, 1, 2, 3, 4), 105000)
        add(tone_class, (106008,))
        add(stress, (3001, 3003, 3002))
        choices = (1, 5, 7) if i < 2 else (1, 2, 3, 7) if i == 2 else (3, 7, 4)
        add(tone_class, choices, 106000)
    for code in (5004, 5001):
        for q in (18, 17):
            add(q, ((code << 16) | code,))
    add(19, (*range(1128, 1132), *range(1001, 1011)))
    for q in (21, 22, 23, 24, 20):
        add(q, (2072, 2077, 2084, 2065, 2000))
    for q, limit in zip((25, 26, 28, 29, 30, 31, 32, 33, 34), (14, 50, 5, 10, 4, 14, 5, 10, 4)):
        add(q, range(1, limit + 1))
    for q in (38, 40, 42, 44):
        add(q, (0, 2, 3, 4, 8, 10, 0))
        add(q + 1, (0, 2, 3, 4, 8))
    add(119, (0, 1, 2, -1))
    add(88, (0, 1, 2))
    for q in (6, 7, 8):
        add(q, range(101083, 101120))
    return tuple(result)


_TONE_CLASSES = (48, 14, 15, 16, 49)
_STRESS = (121, 95, 97, 99, 123)
QUESTIONS = _questions()


def frame_features(counts, state_scale, phone_scale):
    """Expand one phone's five state lengths, omitting states of length zero.

    Returns unquantized columns. The acoustic network's Q6 conversion rounds
    positive values by adding 0.5 before truncation.
    """
    lengths = tuple(index(v) for v in counts)
    if len(lengths) != 5 or min(lengths) < 0:
        raise ValueError("Expected five non-negative state lengths")
    if not all(np.isfinite(x) and x > 0 for x in (state_scale, phone_scale)):
        raise ValueError("Expected positive duration scales")
    total = sum(lengths)
    features = np.zeros((total, FRAME_DIM), np.float32)
    start = 0
    for state, size in enumerate(lengths):
        if size == 0:
            continue
        f = features[start:start + size]
        f[:, state] = 1
        f[:, 5] = size * state_scale
        f[:, 6] = total * phone_scale
        t = np.arange(size, dtype=np.float32)
        f[:, 7] = (t + 1) / size
        f[:, 8] = (size - t) / size
        f[:, 9] = (start + t + 1) / total
        f[:, 10] = (total - start - t) / total
        start += size
    return features


def _members(arg):
    if 7001 <= arg <= 7066:
        return _GROUPS[arg - 7001]
    if 101001 <= arg <= 101119:
        return _GROUPS[66 + arg - 101001]
    return {
        8001: range(1, 48),
        8002: tuple(i for i in range(1, 27) if i not in (9, 23, 25, 26)),
        8003: (9, 23, 25, 26, *range(27, 48)),
        9001: (49, 50),
        102001: range(54, 75),
        102002: range(75, 134),
    }[arg]


def _phone_columns():
    """Compile exact and class questions into sparse indices by context."""
    columns = [[[] for _ in range(134)] for _ in range(3)]
    for i, (q, arg) in enumerate(QUESTIONS):
        if 3 <= q <= 5:
            base = 5000 if arg < 6000 else 5952 if arg < 100000 else 99947
            columns[q - 3][arg - base].append(i)
        elif 6 <= q <= 8:
            for phone in _members(arg):
                columns[q - 6][phone].append(i)
    return columns


_PHONE_COLUMNS = _phone_columns()
_TONE_GROUPS = ((1, 2), (1, 3), (1, 4), (2, 3), (3, 4), (4, 5), (1, 2, 4), (6, 7, 8, 9))
_BOUNDARY_GROUPS = ((1, 4, 6), (2, 5, 7), (1, 4), (2, 5))
_POSITIONS = (2077, 2084, 2072, 2065)  # Middle, tail, head, alone.


def _boundary_type(before, after, count):
    if before >= 8:
        if after >= 8:
            return 3
        if after >= 2:
            return 10
        return 1 if count > 1 else 4
    if after >= 8:
        return 2
    if after >= 4:
        return 5
    if before >= 2 and after >= 2:
        return 9
    if before >= 4:
        return 4
    if before >= 2:
        return 6
    return 7 if after >= 2 else 8


def _prosody(edges):
    """Derive per-syllable H/M/T/A positions, lengths and boundary levels."""
    size = len(edges) - 1
    # edges[j] is the boundary immediately BEFORE syllable j. Level zero
    # selects individual syllables, then 2, 4 and 8 form larger units.
    bounds = {}
    for threshold in (0, 2, 4, 8):
        starts = [i for i, level in enumerate(edges) if level >= threshold]
        spans = []
        for start, end in zip(starts, starts[1:]):
            spans.extend([(start, end)] * (end - start))
        bounds[threshold] = spans

    # prefix[level][i] counts qualifying boundaries strictly before i.
    prefix = {}
    for threshold in (0, 2, 4):
        rank = [0]
        for v in edges:
            rank.append(rank[-1] + (v >= threshold))
        prefix[threshold] = rank

    for j in range(size):
        lo, hi = bounds[2][j]
        result = {19: _boundary_type(edges[j], edges[j + 1], size),
                  25: bounds[4][j][1] - bounds[4][j][0],
                  26: bounds[8][j][1] - bounds[8][j][0],
                  38: edges[j], 40: edges[j + 1], 42: edges[lo], 44: edges[hi]}
        for level, parent, position_q, from_start_q, from_end_q in (
                (0, 2, 21, None, None), (2, 4, 22, 28, 32),
                (2, 8, 23, 29, 33), (4, 8, 24, 30, 34), (0, 4, None, None, 31)):
            start, end = bounds[level][j]
            if position_q:
                result[position_q] = _POSITIONS[2 * (edges[start] >= parent) + (edges[end] >= parent)]
            left, right = bounds[parent][j]
            if from_start_q:
                result[from_start_q] = 1 + prefix[level][start + 1] - prefix[level][left + 1]
            if from_end_q:
                result[from_end_q] = 1 + prefix[level][right] - prefix[level][end]
        yield result


def _labels(phones, breaks):
    # A leading initial and its final share one tone and one prosody record.
    # Short pauses are attached to the preceding syllable for context lookup.
    labels = []
    edges = [10]
    owners = []
    for pos, (phone, tone) in enumerate(phones):
        if phone in (49, 50):
            if tone != 0:
                raise ValueError("Pauses require tone 0")
            # A phrase-internal SP keeps tone context across its level-4
            # boundary. Punctuation and silence terminate that context.
            if phone != 49 or edges[-1] != 4:
                edges[-1] = max(edges[-1], 8 if phone == 49 else 10)
            owners.append(len(labels) - 1)
            continue
        if 1 <= phone <= 47:
            if tone not in (0, 1, 2):
                raise ValueError("Expected English stress 0..2")
            owners.append(len(labels))
            edge = 2 if breaks is None else breaks[pos]
            if not edge:
                if (pos + 1 == len(phones) or not 1 <= phones[pos + 1][0] <= 47
                        or phones[pos + 1][1] != tone):
                    raise ValueError("Missing English syllable boundary")
                continue
            # Negative values separate the three English stress categories
            # from Mandarin tones 1..5 and the absent-context sentinel -5.
            labels.append(-1 - tone)
            edges.append(0 if edge == 1 else edge)
            continue
        if not 54 <= phone <= 133 or not 1 <= tone <= 5:
            raise ValueError("Expected Mandarin phone ID 54..133 and tone 1..5")
        owners.append(len(labels))
        if phone < 75:
            if (pos + 1 >= len(phones) or phones[pos + 1][0] < 75
                    or phones[pos + 1][1] != tone):
                raise ValueError("An initial requires a final with the same tone")
            if breaks is not None and breaks[pos]:
                raise ValueError("Cannot insert a break inside a syllable")
            continue
        labels.append(tone)
        edges.append(2 if breaks is None else breaks[pos])
    edges[-1] = 10
    return owners, labels, edges


def duration_features(phones, breaks=None):
    """Encode (local phone ID, tone) pairs as [phone, 1009] binary answers.

    Supply Mandarin initials/finals with the same surface tone 1..5,
    English phones with lexical stress 0..2 and a break after each syllable,
    (49, 0) for a short pause or (50, 0) for silence. Optional breaks is a
    parallel sequence of levels after each phone. Without it, each syllable
    is treated as one word. The input does not carry expressive annotations.
    Silence and short-pause alignment are provisional.
    """
    phones = [(index(p), index(t)) for p, t in phones]
    if breaks is not None:
        breaks = tuple(index(b) for b in breaks)
        if len(breaks) != len(phones) or any(b not in (0, 1, 2, 3, 4, 8, 10) for b in breaks):
            raise ValueError("Provide one X40 break level per phone")
    owners, tones, edges = _labels(phones, breaks)
    syllables = list(_prosody(edges))
    ids = [51] + [p for p, _ in phones] + [52]
    result = np.zeros((len(phones), DURATION_DIM), dtype=np.uint8)
    for i, (current, _) in enumerate(phones):
        row = result[i]
        previous, _, following = ids[i:i + 3]
        for role, p in enumerate((previous, current, following)):
            row[_PHONE_COLUMNS[role][p]] = 1
        if current == 50:
            continue
        if current >= 54:
            row[[0x394, 0x3b9, 0x3de]] = 0
        vowel = 27 <= current <= 47 or current >= 75
        consonant = 1 <= previous <= 26 or 54 <= previous <= 74
        row[9:13] = (previous >= 72, vowel and not consonant,
                     current >= 72, following >= 72)
        j = owners[i]
        if j < 0:
            continue
        answers = syllables[j].copy()
        answers[20] = _POSITIONS[2 * (i == 0 or owners[i - 1] != j)
                                 + (i + 1 == len(owners) or owners[i + 1] != j or following in (49, 50))]
        answers[119] = 2
        if current < 48 or (current == 49 and previous < 48):
            # Distinguish onset from nucleus/coda. The latter uses all
            # nonzero arguments of question 119 in this version.
            p = i
            while p >= 0 and owners[p] == j and not 27 <= phones[p][0] <= 47:
                p -= 1
            answers[119] = 1 if p >= 0 and owners[p] == j else 0
        answers[88] = 2 if current == 49 else 0
        for k in range(5):
            off = k - 2
            other = j + off + (current == 49 and off < 0)
            valid = (0 <= other < len(tones) and not (current == 49 and off == 0)
                     and all(v < 8 for v in edges[min(j, other) + 1:max(j, other) + 1]))
            answers[9 + k] = tones[other] if valid else -5
        for col in range(618, ACOUSTIC_DIM):
            q, arg = QUESTIONS[col]
            if col in (0x351, 0x35d, 0x369, 0x376):
                continue
            if col in (0x356, 0x373, 0x37a):
                arg = 8
            if 9 <= q <= 13:
                value = answers[q] == arg - 105000
            elif q in _TONE_CLASSES:
                value = answers[9 + _TONE_CLASSES.index(q)] in _TONE_GROUPS[arg - 106001]
            elif q in _STRESS:
                value = answers[9 + _STRESS.index(q)] == 3000 - arg
            elif q in (17, 18):
                key = 11 - (q == 18)
                value = current != 49 and answers[key] == answers[key + 1] == (arg & 65535) - 5000
            elif q == 19:
                value = (answers[q] in _BOUNDARY_GROUPS[arg - 1128] if arg >= 1128
                         else answers[q] == arg - 1000)
            elif 25 <= q <= 34:
                value = answers[q] <= arg
            elif q in (39, 41, 43, 45):
                value = answers[q - 1] <= arg
            elif q == 119 and answers[119] == 1:
                value = arg != 0
            else:
                value = answers[q] == arg
            row[col] = value
    return result


def emit_c(path):
    """Generate the local sparse lookup tables used by the C frontend."""
    from sg_dictionary import array
    from sogou_front import PHONE_ID as sg
    from x40_front import CMU_TO_X40, PHONE_ID as xf

    # The shared pronunciation dictionary stores initial and final separately.
    # Syllabic m/n/ng use different IDs from their initial counterparts.
    initials, finals = [0] * 256, [0] * 256
    for name, number in xf.items():
        if name in sg:
            (initials if number < 75 else finals)[sg[name]] = number
    for name, number in (("m", 114), ("n", 115), ("ng", 116), ("io", 117)):
        finals[sg[name]] = number

    offsets, columns = [0], []
    for role in _PHONE_COLUMNS:
        for indices in role:
            columns.extend(indices)
            offsets.append(len(columns))

    # Each test is a byte-sized feature ID, comparator and operand. Stable
    # constants zero out reserved slots even when the question ID repeats.
    tests = []
    for col in range(618, ACOUSTIC_DIM):
        q, arg = QUESTIONS[col]
        if col in (0x351, 0x35d, 0x369, 0x376):
            continue
        if col in (0x356, 0x373, 0x37a):
            arg = 8
        op = "XF_EQ"
        if 9 <= q <= 13:
            arg -= 105000
        elif q in _TONE_CLASSES:
            q = 9 + _TONE_CLASSES.index(q)
            op, arg = "XF_SET", sum(1 << v for v in _TONE_GROUPS[arg - 106001])
        elif q in _STRESS:
            q, arg = 9 + _STRESS.index(q), 3000 - arg
        elif q in (17, 18):
            arg = (arg & 65535) - 5000
        elif q == 19 and arg >= 1128:
            op, arg = "XF_SET", sum(1 << v for v in _BOUNDARY_GROUPS[arg - 1128])
        elif q == 19:
            arg -= 1000
        elif 25 <= q <= 34:
            op = "XF_LE"
        elif q in (39, 41, 43, 45):
            q -= 1
            op = "XF_LE"
        tests.append(f"    {{{col}, {q}, {op}, {arg}}},")
    lines = [
        "/* Generated by x40_features.py. */",
        *array("xf_english", CMU_TO_X40, "uint8_t"),
        *array("xf_initial", initials, "uint8_t"), *array("xf_final", finals, "uint8_t"),
        *array("xf_offsets", offsets, "uint16_t"), *array("xf_columns", columns, "uint16_t"),
        f"#define XF_ROLE_STRIDE {len(_PHONE_COLUMNS[0])}",
        "static const struct xf_question xf_questions[] = {", *tests, "};",
    ]
    path.parent.mkdir(parents=True, exist_ok=True)
    path.write_text("\n".join(lines) + "\n", encoding="utf-8")


if __name__ == "__main__":
    import argparse
    from pathlib import Path

    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--emit-c", type=Path, required=True)
    emit_c(parser.parse_args().emit_c)
