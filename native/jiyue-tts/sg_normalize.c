/* Local Mandarin number normalization. Non-numeric text stays in UTF-8. */
#include "sg_internal.h"

typedef struct {
    char *out;
    int used, capacity, failed;
} Output;

static const char *const digits[] = {"零","一","二","三","四","五","六","七","八","九"};

static void put_byte(Output *buf, char c) {
    if (buf->used == buf->capacity - 1) buf->failed = 1;
    else buf->out[buf->used++] = c;
}

static void put(Output *buf, const char *word) {
    while (*word) put_byte(buf, *word++);
}

static int starts(const char *s, const char *prefix) {
    while (*prefix) if (*s++ != *prefix++) return 0;
    return 1;
}

/* ASCII or full-width decimal digits. */
static int digit(const char *s) {
    if (*s >= '0' && *s <= '9') return *s - '0';
    const unsigned char *p = (const unsigned char *)s;
    if (p[0] == 0xef && p[1] == 0xbc && p[2] >= 0x90 && p[2] <= 0x99) return p[2] - 0x90;
    return -1;
}

static const char *next_digit(const char *s) {
    return s + ((unsigned char)*s < 128 ? 1 : 3);
}

typedef struct {
    const char *begin, *end;
    size_t count;
    int d[12]; /* Larger values and long identifiers are read digit by digit. */
} Number;

static Number scan(const char *p, int thousands) {
    Number num;
    num.begin = p;
    num.count = 0;
    int grouped = 0;
    while (digit(p) >= 0) {
        if (num.count < 12) num.d[num.count] = digit(p);
        ++num.count;
        p = next_digit(p);
        if (thousands && *p == ',' && (grouped || num.count <= 3)) {
            const char *q = p + 1;
            int k = 0;
            while (k < 4 && digit(q) >= 0) {
                q = next_digit(q);
                ++k;
            }
            if (k == 3) {
                grouped = 1;
                ++p;
            }
        }
    }
    num.end = p;
    return num;
}

static void spell(Output *buf, const Number *num) {
    for (const char *s = num->begin; s < num->end;) {
        if (*s == ',') ++s;
        else {
            put(buf, digits[digit(s)]);
            s = next_digit(s);
        }
    }
}

static void cardinal(Output *buf, const Number *num, int trim_zero) {
    static const char *const small[] = {"", "十", "百", "千"};
    static const char *const large[] = {"", "万", "亿"};
    if (num->count > 12 || (!trim_zero && num->count > 1 && num->d[0] == 0)) {
        spell(buf, num);
        return;
    }
    int spoken = 0, group = 0, zero = 0;
    for (int i = 0; i < (int)num->count; ++i) {
        int d = num->d[i], pos = (int)num->count - i - 1;
        if (d == 0) zero = spoken;
        else {
            if (zero) put(buf, "零");
            if (spoken || d != 1 || pos % 4 != 1) put(buf, digits[d]);
            put(buf, small[pos % 4]);
            spoken = group = 1;
            zero = 0;
        }
        if (pos % 4 == 0 && group) {
            put(buf, large[pos / 4]);
            zero = group = 0;
        }
    }
    if (!spoken) put(buf, "零");
}

static int value(const Number *num) {
    int result = 0;
    for (size_t i = 0; i < num->count; ++i) result = result * 10 + num->d[i];
    return result;
}

static const char *date(Output *buf, const Number *year) {
    const char *p = year->end;
    if (year->count != 4 || (*p != '-' && *p != '/' && *p != '.')) return 0;
    Number month = scan(p + 1, 0);
    if (!month.count || month.count > 2 || *month.end != *p) return 0;
    Number day = scan(month.end + 1, 0);
    if (!day.count || day.count > 2) return 0;
    static const int days[] = {0,31,28,31,30,31,30,31,31,30,31,30,31};
    int y = value(year), m = value(&month), d = value(&day);
    int leap = y % 4 == 0 && (y % 100 != 0 || y % 400 == 0);
    if (m < 1 || m > 12 || d < 1 || d > days[m] + (m == 2 && leap)) return 0;
    spell(buf, year);
    put(buf, "年");
    cardinal(buf, &month, 1);
    put(buf, "月");
    cardinal(buf, &day, 1);
    if (!starts(day.end, "日") && !starts(day.end, "号")) put(buf, "日");
    return day.end;
}

static void yuan(Output *buf, const Number *whole, const Number *fraction) {
    int jiao = fraction->count ? fraction->d[0] : 0;
    int fen = fraction->count == 2 ? fraction->d[1] : 0;
    int nonzero = 0;
    for (const char *s = whole->begin; s < whole->end; ++s) {
        if (digit(s) > 0) nonzero = 1;
    }
    if (nonzero || (!jiao && !fen)) {
        cardinal(buf, whole, 1);
        put(buf, "元");
    }
    if (jiao) {
        put(buf, digits[jiao]);
        put(buf, "角");
    }
    if (fen) {
        if (nonzero && !jiao) put(buf, "零");
        put(buf, digits[fen]);
        put(buf, "分");
    }
}

static const char *number(Output *buf, const char *p, int currency) {
    Number whole = scan(p, 1);
    p = whole.end;
    if (!currency) {
        const char *after = date(buf, &whole);
        if (after) return after;
        if (whole.count == 4 && starts(p, "年")) {
            spell(buf, &whole);
            return p;
        }
    }
    int point = *p == '.' ? 1 : starts(p, "．") ? 3 : 0;
    Number fraction = scan(p + point, 0);
    if (fraction.count) p = fraction.end;
    int percent = *p == '%' ? 1 : starts(p, "％") ? 3 : 0;
    if (percent) put(buf, "百分之");
    int suffix = starts(p, "元");
    int magnitude = starts(p, "万") || starts(p, "亿");
    if (!percent && !magnitude && (currency || suffix) && fraction.count <= 2) {
        yuan(buf, &whole, &fraction);
        return p + (suffix ? 3 : 0);
    }
    int calendar = starts(p, "月") || starts(p, "日") || starts(p, "号");
    if (whole.count == 11 && whole.d[0] == 1 && whole.d[1] >= 3
        && !currency && !suffix && !fraction.count && !percent && !magnitude) {
        spell(buf, &whole);
    } else {
        cardinal(buf, &whole, calendar);
    }
    if (fraction.count) {
        put(buf, "点");
        spell(buf, &fraction);
    }
    if (currency && magnitude) {
        put(buf, starts(p, "万") ? "万" : "亿");
        p += 3;
        suffix = starts(p, "元");
    }
    if (currency && !suffix) put(buf, "元");
    return p + percent;
}

int sg_normalize(const char *text, char *out, int capacity) {
    if (!text || !out || capacity <= 0) return -1;
    Output buf = {out, 0, capacity, 0};
    int after_number = 0;
    for (const char *p = text; *p && !buf.failed;) {
        const char *q = p;
        int sign = !after_number && (*q == '-' || *q == '+') ? *q++ : 0;
        int currency = starts(q, "￥") ? 3 : starts(q, "¥") ? 2 : 0;
        q += currency;
        if (digit(q) >= 0) {
            if (sign) put(&buf, sign == '-' ? "负" : "正");
            p = number(&buf, q, currency);
            after_number = 1;
        } else {
            put_byte(&buf, *p++);
            after_number = 0;
        }
    }
    out[buf.failed ? 0 : buf.used] = 0;
    return buf.failed ? -1 : buf.used;
}
