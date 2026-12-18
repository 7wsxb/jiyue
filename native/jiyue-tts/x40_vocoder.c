/* Mixed excitation renderer for the X40 16 kHz mode.
 * See x40_vocoder.py for the independent vectorized reference. */
#include "x40_vocoder.h"
#include "sg_internal.h"
#include "x40_excitation.h"
#if !__STDC_HOSTED__
double sin(double);
double cos(double);
#endif

enum { FFT = 512, HALF = 256, HOP = 80, BLOCK = 64, RATE = 16000 };
enum { STRIDE = 50, NOISE_COUNT = 40, NOISE_LENGTH = 2 * HOP };
_Static_assert(sizeof(xf_noise)/sizeof(float) == NOISE_COUNT*FFT, "X40 noise count");
_Static_assert(sizeof(xf_angle)/sizeof(float) == HALF, "X40 phase count");
typedef struct { double r, i; } Complex;
typedef struct {
    Complex roots[HALF], filter[FFT], source[FFT];
    float overlap[FFT];
    int16_t pcm[BLOCK * HOP];
} Workspace;

/* ARM64 v1062 uses binary32 polynomial kernels with fused multiply-add.
 * Keep the range reduction and rounding explicit on every host. */
static inline uint32_t as_bits(float x) {
    uint32_t bits;
    __builtin_memcpy(&bits, &x, sizeof(bits));
    return bits;
}

static inline float as_float(uint32_t bits) {
    float x;
    __builtin_memcpy(&x, &bits, sizeof(x));
    return x;
}

static inline float madd(float a, float b, float c) {
    return __builtin_fmaf(a, b, c);
}

/* 0x13c458. Two iterations for the inverse square root, followed by
 * two iterations for its reciprocal. Input is finite and nonnegative. */
static float xf_sqrt(float x) {
    float y = as_float(0x5f3759dfu - (as_bits(x) >> 1));
    for (int i = 0; i < 2; ++i) y *= .5f * madd(-y, x * y, 3.f);
    uint32_t exponent = 0x3f800000u - (as_bits(y) & 0x7f800000u);
    float m = as_float(as_bits(y) + exponent);
    float r = as_float(as_bits(madd(-m, 8.f/17, 24.f/17)) + exponent);
    for (int i = 0; i < 2; ++i) r *= madd(-y, r, 2.f);
    return r;
}

/* 0x13c4e4 and 0x13c574 share the same degree-seven exp approximation.
 * For pow(10, x), the log reduction gives exactly 2.3025851249694824f. */
static float xf_exp(float x) {
    if (x < -80.f) return 0;
    int n = (int)(x * 1.44269502f);
    float t = madd(-(float)n, .693147182f, x);
    float t2 = t*t;
    float a = madd(t, 1.00000012f, 1.f);
    float b = madd(t, .166665703f, .500000596f);
    float c = madd(t, .00833693705f, .0416598916f);
    float d = madd(t, .000195780929f, .00141226628f);
    float p = madd(madd(d, t2, c), t2*t2, madd(b, t2, a));
    return as_float(as_bits(p) + ((uint32_t)n << 23));
}

/* 0x13c68c. Reflect odd quadrants before evaluating the odd polynomial. */
static float xf_sin(float x) {
    float a = x < 0 ? -x : x;
    int quadrant = (int)(a * .636619747f);
    float t = madd(-(float)quadrant, 1.57079637f, a);
    if (quadrant & 1) t = 1.57079637f - t;
    if (((quadrant >> 1) & 1) != (x < 0)) t = -t;
    float t2 = t*t;
    float lo = madd(t2, -.166648313f*t, .999996603f*t);
    float hi = madd(t2, -.000183650001f*t, .00830635987f*t);
    return madd(hi, t2*t2, lo);
}

static inline float xf_cos(float x) {
    return xf_sin((float)(x + 1.5707963267948966));
}

static inline Complex product(Complex a, Complex b) {
    return (Complex){a.r*b.r - a.i*b.i, a.r*b.i + a.i*b.r};
}

static void transform(Complex *v, const Complex *roots, int inverse) {
    for (int i = 1, j = 0; i < FFT; ++i) {
        int bit = HALF;
        while (j & bit) { j ^= bit; bit >>= 1; }
        j ^= bit;
        if (i < j) { Complex tmp = v[i]; v[i] = v[j]; v[j] = tmp; }
    }
    for (int span = 1; span < FFT; span *= 2) {
        for (int j = 0; j < span; ++j) {
            Complex root = roots[j * (HALF / span)];
            if (inverse) root.i = -root.i;
            for (int i = j; i < FFT; i += 2*span) {
                Complex a = v[i], b = product(v[i + span], root);
                v[i] = (Complex){a.r + b.r, a.i + b.i};
                v[i + span] = (Complex){a.r - b.r, a.i - b.i};
            }
        }
    }
}

/* 0x35e7ec. The first coefficient encodes log10 energy and participates
 * in the same 40-to-45 frequency transformation as the other coefficients. */
static int envelope(Workspace *w, const int16_t *frame) {
    float cep[45] = {0};
    for (int k = 39; k >= 0; --k) {
        float a = cep[0], b = cep[1];
        cep[0] = madd(-.42f, a, frame[k] / 128.f);
        cep[1] = madd(.8236f, a, -.42f*b);
        for (int j = 2; j < 45; ++j) {
            float old = cep[j];
            cep[j] = madd(-.42f, old - cep[j-1], b);
            b = old;
        }
    }
    Complex *h = w->filter;
    memset(h, 0, FFT * sizeof(*h));
    h[0].r = cep[0];
    for (int j = 1; j < 45; ++j) h[j].r = 2 * cep[j];
    transform(h, w->roots, 0);
    /* The packed real FFT places DC and Nyquist first. Both contribute
     * to the normalization before the real projections of bins 1..255. */
    float power = 0;
    for (int i = 0; i <= HALF; ++i) {
        int j = i == 0 ? 0 : i == 1 ? HALF : i - 1;
        if (h[j].r > 40) return JY_INVALID;
        float mag = xf_exp((float)h[j].r);
        float phase = (float)-h[j].i;
        float re = i < 2 ? mag : mag * xf_cos(phase);
        float im = i < 2 ? 0 : mag * xf_sin(phase);
        h[j] = (Complex){re, -im};
        power = madd(re, re, power);
    }
    if (!(power > 0) || !__builtin_isfinite(power)) return JY_INVALID;
    float energy = 128.f * xf_exp(2.302585125f * (frame[0] / 128.f));
    float scale = xf_sqrt(energy / power) / FFT;
    for (int j = 0; j <= HALF; ++j) {
        h[j].r = (float)h[j].r * scale;
        h[j].i = (float)h[j].i * scale;
    }
    return JY_OK;
}

static int run_end(const int16_t *frames, int n, int start) {
    int voiced = frames[start*STRIDE + 44] >= 64;
    int end = start + 1;
    /* The caller at 0x20eae8 flushes on a voicing transition or the
     * 301st frame. Each call processes up to 300 preceding frames. */
    while (end < n && end-start < 300 && (frames[end*STRIDE + 44] >= 64) == voiced) ++end;
    return end;
}

/* Each window uses the preceding Q7 updates in this voiced run. */
static void smooth_pitch(int16_t *frames, int n) {
    for (int t = 0; t < n;) {
        if (frames[t*STRIDE + 44] < 64) {
            frames[t*STRIDE + 41] = 100;
            ++t;
            continue;
        }
        int end = run_end(frames, n, t);
        int16_t *q = frames + t*STRIDE + 41;
        int len = end - t;
        if (len >= 3) q[STRIDE] = (q[0] + q[STRIDE] + q[2*STRIDE]) / 3;
        for (int i = 2; i < len - 2; ++i) {
            int sum = 0;
            for (int k = i-2; k <= i+2; ++k) sum += q[k*STRIDE];
            q[i*STRIDE] = sum / 5;
        }
        if (len >= 5) {
            int16_t *tail = q + (len - 3)*STRIDE;
            tail[STRIDE] = (tail[0] + tail[STRIDE] + tail[2*STRIDE]) / 3;
        }
        for (int i = 0; i < len; ++i) {
            float hz = xf_exp(q[i*STRIDE] / 128.f);
            q[i*STRIDE] = hz < 16 ? 16 : hz > RATE ? RATE : (int16_t)hz;
        }
        t = end;
    }
}

/* 0x35dcd0, 0x35e544 and 0x35f010. Each bank row is a packed RDFT.
 * Use the original positive-exponent convention through the mix, then
 * conjugate to match our inverse complex transform. */
static void add_period(Workspace *w, const int16_t *frame, int row, int at, int length,
                       float residual) {
    int voiced = frame[44] >= 64;
    Complex *s = w->source;
    const float *noise = xf_noise + row * FFT;
    float noise_gain = xf_sqrt(length / (float)NOISE_LENGTH);
    float pulse_gain = xf_sqrt((float)length);
    static const int last[] = {31, 63, 127, 191, HALF - 1};
    for (int band = 0, j = 0; band < 5; ++band) {
        float db = frame[45 + band] * (.05f / 128);
        float a = voiced ? xf_exp(2.302585125f * db) : 1.f;
        float rest = madd(-a, a, 1.f);
        float b = voiced && rest >= 0 ? xf_sqrt(rest) : 0.f;
        for (; j <= last[band]; ++j) {
            float hr = (float)w->filter[j].r;
            float hi = j ? (float)-w->filter[j].i : (float)w->filter[HALF].r;
            float nr = noise_gain * noise[2*j], ni = noise_gain * noise[2*j+1];
            float re = madd(hr*a, nr, -(hi*a*ni));
            float im = madd(hr*a, ni, hi*a*nr);
            re = madd(pulse_gain, hr*b, re);
            im = madd(pulse_gain, hi*b, im);
            if (voiced && residual != 0) {
                float angle = residual * xf_angle[j];
                float c = xf_cos(angle), d = xf_sin(angle);
                float tmp = madd(re, c, -im*d);
                im = madd(im, c, re*d);
                re = tmp;
            }
            s[j] = (Complex){re, j ? -im : 0};
            if (j) s[FFT - j] = (Complex){re, im};
        }
    }
    s[HALF] = (Complex){0, 0};
    transform(s, w->roots, 1);
    /* 0x35df74 multiplies each response by IRF tag 2 (3.4 for all three
     * speakers). The packed inverse at 0x1462bc has gain FFT/2, compared
     * to FFT in transform(). Center each response on the pitch epoch. */
    for (int j = 0; j < FFT; ++j) {
        int index = (at + HALF + j) & (FFT - 1);
        w->overlap[index] = madd((float)(s[j].r * .5), 3.4f, w->overlap[index]);
    }
}

int xf_stream(const int16_t *network, const float *stats, int n, float volume,
              JyPcm emit, void *ctx, int begin, int end) {
    if (!network || !stats || !emit || n <= 0 || n > 16000 ||
        !(volume >= 0 && volume <= 4)) return JY_INVALID;
    Workspace *w = calloc(1, sizeof(*w));
    int16_t *frames = malloc((size_t)n * STRIDE * sizeof(*frames));
    int rc = JY_MEMORY;
    if (!w || !frames) goto done;
    for (int i = 0; i < n*STRIDE; ++i) {
        int k = i % STRIDE;
        if (!(stats[k+STRIDE] > 0)) { rc = JY_INVALID; goto done; }
        float q = network[i] / stats[k+STRIDE] + 128 * stats[k] + .5f;
        if (!(q > -32768 && q < 32768)) { rc = JY_INVALID; goto done; }
        frames[i] = (int16_t)q;
        if ((k == 0 || k == 41) && (frames[i] < -16*128 || frames[i] > 16*128)) {
            rc = JY_INVALID;
            goto done;
        }
    }
    smooth_pitch(frames, n);
    for (int j = 0; j < HALF; ++j) {
        double angle = 6.283185307179586 * j / FFT;
        w->roots[j] = (Complex){cos(angle), -sin(angle)};
    }
    int count = 0, limit = 24 * HOP, previous = -1, row = 0;
    int at = 0, total = n * HOP;
    /* 0x35f698 carries the signed sample remainder into the next run. */
    float time = 0;
    int start = 0, boundary = run_end(frames, n, 0);
    while (at < total) {
        int t = start + (time < 0 ? 0 : (int)madd(time, 1.f / HOP, .5f));
        if (t >= boundary && boundary < n) {
            time -= (boundary - start) * HOP;
            start = boundary;
            boundary = run_end(frames, n, start);
            continue;
        }
        int next = total;
        if (t < n) {
            const int16_t *frame = frames + t * STRIDE;
            if (t != previous && envelope(w, frame)) { rc = JY_INVALID; goto done; }
            previous = t;
            int pos = (int)(time + (time < 0 ? -.5f : .5f));
            float residual = time - pos;
            time += (float)RATE / frame[41];
            int length = (int)(time + (time < 0 ? -.5f : .5f)) - pos;
            if (length <= 0) { rc = JY_INVALID; goto done; }
            add_period(w, frame, row, at, length, residual);
            row = (row + 1) % NOISE_COUNT;
            next = at + length;
        }
        int stop = next < total ? next : total + HALF;
        for (int i = at; i < stop; ++i) {
            int index = i & (FFT - 1);
            float sample = w->overlap[index] * volume;
            w->overlap[index] = 0;
            if (i < HALF) continue;
            w->pcm[count++] = sample > 32767 ? 32767 : sample < -32768 ? -32768 : (int16_t)sample;
            if (count == limit) {
                if (emit(ctx, w->pcm, count, RATE, begin, end)) { rc = JY_STOPPED; goto done; }
                count = 0;
                limit = BLOCK * HOP;
            }
        }
        at = next;
    }
    rc = count && emit(ctx, w->pcm, count, RATE, begin, end) ? JY_STOPPED : JY_OK;
done:
    free(w);
    free(frames);
    return rc;
}
