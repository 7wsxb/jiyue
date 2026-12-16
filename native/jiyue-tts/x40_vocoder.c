/* Mixed excitation renderer for the X40 16 kHz mode.
 * See x40_vocoder.py for the independent vectorized reference. */
#include "x40_vocoder.h"
#include "sg_internal.h"
#if !__STDC_HOSTED__
double sin(double);
double cos(double);
double exp(double);
double sqrt(double);
#endif

enum { FFT = 512, HALF = 256, HOP = 80, BLOCK = 64, RATE = 16000 };
enum { RADIUS = 24 };
typedef struct { double r, i; } Complex;
typedef struct {
    Complex roots[HALF], filter[FFT], source[FFT];
    double overlap[FFT];
    int16_t pcm[BLOCK * HOP];
} Workspace;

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

/* Input power is log10. The warped minimum-phase cepstrum determines the
 * spectral shape. Its scalar offset cancels when normalizing the gain. */
static void envelope(Workspace *w, const float *frame) {
    double cep[45] = {0};
    for (int k = 39; k >= 0; --k) {
        double a = cep[0], b = cep[1];
        cep[0] = frame[k] - .42 * a;
        cep[1] = .8236 * a - .42 * b;
        for (int j = 2; j < 45; ++j) {
            double old = cep[j];
            cep[j] = b - .42 * (old - cep[j-1]);
            b = old;
        }
    }
    Complex *h = w->filter;
    memset(h, 0, FFT * sizeof(*h));
    for (int j = 1; j < 45; ++j) h[j].r = 2 * cep[j];
    transform(h, w->roots, 0);
    double peak = h[0].r;
    for (int j = 1; j <= HALF; ++j) if (peak < h[j].r) peak = h[j].r;
    double power = 0;
    for (int j = 0; j <= HALF; ++j) {
        double mag = exp(h[j].r - peak);
        power += mag * mag * ((j == 0 || j == HALF) ? 1 : 2);
        h[j] = (Complex){mag * cos(h[j].i), mag * sin(h[j].i)};
    }
    /* The inverse transform above is unscaled, fold its 1/N into the gain. */
    double scale = sqrt(exp(2.302585092994046 * frame[0]) / (FFT * power));
    for (int j = 0; j <= HALF; ++j) {
        h[j].r *= scale;
        h[j].i *= scale;
    }
}

static double noise(uint32_t x) {
    x = (x ^ (x >> 16)) * 0x7feb352du;
    x = (x ^ (x >> 15)) * 0x846ca68bu;
    x ^= x >> 16;
    int sum = (int)((x&255) + ((x>>8)&255) + ((x>>16)&255) + (x>>24));
    return (sum - 510) / 147.80054127099805;
}

static double pulse_sinc(double x) {
    const double a = 3.141592653589793 * .91 * x;
    return a > -1e-12 && a < 1e-12 ? 1 : sin(a) / a;
}

static double pitch(const float *frames, int t, int n) {
    const float *cur = frames + 50*t;
    if (cur[44] < .5f) return 100;
    double left = t > 0 && cur[-6] >= .5f ? cur[-9] : cur[41];
    double right = t+1 < n && cur[94] >= .5f ? cur[91] : cur[41];
    double hz = exp(.25 * (left + 2*cur[41] + right));
    return hz < 16 ? 16 : hz > RATE ? RATE : hz;
}

static void excite(const float *frames, int n, double *pulses) {
    double phase = .5, left = pitch(frames, 0, n), right = left;
    for (int i = 0; i < n*HOP; ++i) {
        int step = (i + HOP/2) % HOP;
        if (!step) {
            left = right;
            int next = (i + HOP/2) / HOP;
            if (next < n) right = pitch(frames, next, n);
        }
        double hz = left + (right - left) * step / HOP;
        phase += hz / RATE;
        if (phase >= 1) {
            phase -= 1;
            double period = RATE / hz, weight = phase * period;
            double amplitude = sqrt(period);
            /* Window the periodic source at 0.91 times Nyquist with a Blackman window.
             * The three-point quadrature preserves the triangular pulse's
             * second and fourth moments while limiting the periodic source. */
            const double s = sqrt(.4);
            double kernel[2*RADIUS], sum = 0;
            for (int k = -RADIUS; k < RADIUS; ++k) {
                double x = k + weight;
                double win = .42 + .5*cos(3.141592653589793*x/RADIUS) +
                             .08*cos(2*3.141592653589793*x/RADIUS);
                kernel[k + RADIUS] = (7.0/12*pulse_sinc(x) +
                                      5.0/24*(pulse_sinc(x + s) + pulse_sinc(x - s))) * win;
                sum += kernel[k + RADIUS];
            }
            for (int k = -RADIUS; k < RADIUS; ++k) {
                int j = i + k;
                if (j >= 0 && j < n*HOP) {
                    pulses[j] += amplitude * kernel[k + RADIUS] / sum;
                }
            }
        }
    }
}

static void synth_frame(Workspace *w, const float *frame, const double *pulses, int t, int n) {
    envelope(w, frame);
    Complex *s = w->source;
    memset(s, 0, FFT*sizeof(*s));
    /* A real pulse train and an imaginary noise track share one forward FFT. */
    for (int j = 0; j < 2*HOP; ++j) {
        int i = t*HOP + j - HOP/2;
        if (i >= 0 && i < n*HOP) {
            double gain = (j < HOP ? j + .5 : 2*HOP - j - .5) / HOP;
            s[j] = (Complex){pulses[i] * gain, noise((uint32_t)i + 1) * gain};
        }
    }
    transform(s, w->roots, 0);
    static const int last[] = {31, 63, 127, 191, 256};
    for (int band = 0, j = 0; band < 5; ++band) {
        double db = frame[45 + band];
        double a = frame[44] < .5f || db >= 0 ? 1 : exp(db * .1151292546497023);
        double h = sqrt(1 - a*a);
        for (; j <= last[band]; ++j) {
            int flip = (FFT - j) & (FFT - 1);
            Complex u = s[j], v = s[flip];
            Complex mixed = {.5 * ((u.r + v.r)*h + (u.i + v.i)*a),
                             .5 * ((u.i - v.i)*h + (v.r - u.r)*a)};
            s[j] = product(mixed, w->filter[j]);
            s[flip] = (Complex){s[j].r, -s[j].i};
        }
    }
    transform(s, w->roots, 1);
    for (int j = 0; j < FFT; ++j) w->overlap[j] += s[j].r;
}

int xf_stream(const int16_t *network, const float *stats, int n, float volume,
              JyPcm emit, void *ctx, int begin, int end) {
    if (n <= 0 || n > 16000) return JY_INVALID;
    Workspace *w = calloc(1, sizeof(*w));
    float *frames = malloc((size_t)n*50*sizeof(float));
    double *pulses = calloc((size_t)n*HOP, sizeof(double));
    int rc = JY_MEMORY;
    if (!w || !frames || !pulses) goto done;
    for (int i = 0; i < n*50; ++i) {
        int k = i % 50;
        float q = network[i] / stats[k+50] + 128 * stats[k] + .5f;
        if (!(q > -32768 && q < 32768)) { rc = JY_INVALID; goto done; }
        frames[i] = (int)q / 128.f;
    }
    for (int j = 0; j < HALF; ++j) {
        double angle = -6.283185307179586 * j / FFT;
        w->roots[j] = (Complex){cos(angle), sin(angle)};
    }
    excite(frames, n, pulses);
    int count = 0, limit = 24 * HOP;
    for (int t = 0; t < n; ++t) {
        synth_frame(w, frames + t*50, pulses, t, n);
        int stop = t == n-1 ? HOP + HOP/2 : HOP;
        for (int i = t ? 0 : HOP/2; i < stop; ++i) {
            double sample = w->overlap[i] * 2 * volume;
            w->pcm[count++] = sample > 32767 ? 32767 : sample < -32768 ? -32768 : (int16_t)sample;
            if (count == limit) {
                if (emit(ctx, w->pcm, count, RATE, begin, end)) { rc = JY_STOPPED; goto done; }
                count = 0;
                limit = BLOCK * HOP;
            }
        }
        for (int j = 0; j < FFT-HOP; ++j) w->overlap[j] = w->overlap[j + HOP];
        memset(w->overlap + FFT-HOP, 0, HOP*sizeof(double));
    }
    rc = count && emit(ctx, w->pcm, count, RATE, begin, end) ? JY_STOPPED : JY_OK;
done:
    free(w);
    free(frames);
    free(pulses);
    return rc;
}
