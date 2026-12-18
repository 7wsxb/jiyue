/* Duration expansion, causal latent network and two recurrent decoder layers.
 * Model widths are fixed at conversion time for the five verified graphs. */
#include "sg_internal.h"

/* The recovered kernels round each float operation independently. */
#if defined(__clang__)
#pragma clang fp contract(off)
#elif defined(__GNUC__)
#pragma GCC optimize ("fp-contract=off")
#endif

static void residual(float *x, int n, float *gates, const float *b1, const float *w1,
                     const float *kernel, const float *b2, const float *w2,
                     const float *b3, const float *w3) {
    float tmp[128], result[32];
    for (int t = 0; t < n; ++t) {
        sg_linear(x+t*32, 32, tmp, 64, b1, w1);
        for (int i = 0; i < 32; ++i)
            gates[t*32+i] = tmp[i] * sg_sigmoid(tmp[i+32]);
    }
    for (int t = 0; t < n; ++t, x += 32) {
        for (int i = 0; i < 32; ++i) {
            float sum = 0;
            for (int k = t < 8 ? 8-t : 0; k < 9; ++k)
                sum = sg_mac(kernel[9*i+k], gates[(t+k-8)*32+i], sum);
            x[i] += sum;
        }
        sg_linear(x, 32, tmp, 128, b2, w2);
        for (int i = 0; i < 128; ++i) if (tmp[i] < 0) tmp[i] = 0;
        sg_linear(tmp, 128, result, 32, b3, w3);
        for (int i = 0; i < 32; ++i) x[i] += result[i];
    }
}

/* Each group of eight expanded frames shares a three-channel latent vector. */
static int condition(const float *w, float *frames, int n) {
    int groups = (n+7)/8;
    float *x = malloc((groups*64 + 257*17) * sizeof(float));
    if (!x) return -1;
    float *scratch = x + groups*32;
    const float *shift = SG(w,2,0,0);
    for (int t = 0; t < groups; ++t) {
        for (int c = 0; c < 257; ++c) {
            for (int k = 0; k < 17; ++k) {
                int f = t*8 + k - 16;
                scratch[c*17+k] = f < 0 ? 0 : frames[f*260+c] + shift[c];
            }
        }
        sg_linear(scratch, 257*17, x+t*32, 32, SG(w,2,2,1), SG(w,2,2,0));
    }
#define RESIDUAL(a,b,c,d) residual(x, groups, scratch, SG(w,2,a,0), SG(w,2,a,1), \
    SG(w,2,b,0), SG(w,2,c,0), SG(w,2,c,1), SG(w,2,d,0), SG(w,2,d,1))
    RESIDUAL(4,7,11,13);
    RESIDUAL(17,20,24,26);
    RESIDUAL(30,33,37,39);
#undef RESIDUAL
    float latent[3];
    for (int t = 0; t < n; ++t) {
        if (!(t % 8)) sg_linear(x+t/8*32, 32, latent, 3, SG(w,2,42,0), SG(w,2,42,1));
        for (int i = 0; i < 3; ++i) frames[t*260+257+i] = latent[i];
    }
    free(x);
    return 0;
}

/* ARM64 FixedGru (0x274618). Its input GEMM quantizes one entire call,
 * while its recurrent GEMV scales the preceding hidden vector at each step. */
static float activation_scale(const float *x, int n) {
    float peak = 0;
    for (int i = 0; i < n; ++i) {
        float magnitude = x[i] < 0 ? -x[i] : x[i];
        if (magnitude > peak) peak = magnitude;
    }
    return peak > 0 ? 127.f / peak : 1.f;
}

static void quantize(const float *x, int n, float scale, int8_t *dst) {
    for (int i = 0; i < n; ++i) {
        float y = x[i] * scale + (x[i] < 0 ? -.5f : .5f);
        dst[i] = y > 127 ? 127 : y < -127 ? -127 : (int8_t)y;
    }
}

static int dot_i8(const int8_t *x, const int8_t *w, int n) {
    int sum = 0;
    for (int i = 0; i < n; ++i) sum += x[i] * w[i];
    return sum;
}

static void fixed_gru(const float *wi, const float *wh, const float *bi, const float *bh,
                      const float *x, int n, int input, float *state, float *out) {
    enum { HIDDEN = 256, GATES = 3 * HIDDEN };
    const int8_t *iw = (const int8_t *)(wi + 1), *hw = (const int8_t *)(wh + 1);
    float a[GATES], b[GATES];
    int8_t row[520], prev[HIDDEN];
    float scale = activation_scale(x, n * input);
    /* Evalite 0xc9ed4 and 0xd04e4 have distinct division orders. */
    float ratio = 1.f / scale / wi[0];
    for (int t = 0; t < n; ++t) {
        float recurrent_scale = activation_scale(state, HIDDEN);
        quantize(x + t*input, input, scale, row);
        quantize(state, HIDDEN, recurrent_scale, prev);
        for (int k = 0; k < GATES; ++k) {
            a[k] = dot_i8(row, iw + k*input, input) * ratio + bi[k];
            b[k] = dot_i8(prev, hw + k*HIDDEN, HIDDEN) / wh[0] / recurrent_scale;
        }
        sg_gru_step(a, b, bh, HIDDEN, state, out + t*HIDDEN);
    }
}

static float mel_scale(float speed) {
    float scale = 1.f / speed;
    return scale < 1.0 - 1e-6 || scale > 1.0 + 1e-6 ? scale : 1.f;
}

static float mel_position(int row, float scale) {
    return row / scale;
}

/* Assign each emitted row to the phone covering its source position.
 * Rounding the inverse mapping with ceilf can move a cue by one row. */
void sg_mel_counts(int *counts, int n, int rows, float speed) {
    float scale = mel_scale(speed);
    int steps = 0, row = 0;
    for (int i = 0; i < n; ++i) {
        int start = row;
        steps += counts[i];
        while (row < rows && mel_position(row, scale) < steps * .5f) ++row;
        counts[i] = row - start;
    }
}

/* The 7.9.486 DurIAN wrapper resamples clipped mel frames, not phone
 * durations. A frame is emitted only when both neighbours are available. */
static int resample_mel(const float *src, int frames, float scale, float *dst) {
    int count = 0;
    for (;;) {
        float pos = mel_position(count, scale);
        int left = (int)pos;
        if (left >= frames - 1) break;
        double fraction = (double)pos - left;
        const float *a = src + left*80;
        for (int j = 0; j < 80; ++j)
            *dst++ = (float)((1.0 - fraction)*a[j] + fraction*a[j+80]);
        ++count;
    }
    return count;
}

int sg_frame_counts(const float *duration, int n, int *counts) {
    if (!duration || !counts || n < 1 || n > SG_MAX_PHONES) return -1;
    int total = 0;
    for (int i = 0; i < n; ++i) {
        float d = expf(duration[i]);
        if (!(d >= 0)) return -1;
        counts[i] = d >= 40 ? 40 : d <= 1 ? 1 : (int)ceilf(d);
        total += counts[i];
    }
    /* The last phone extends to the next pair boundary, even for an even
     * length. Its position feature must use this extended duration. */
    int tail = 2 - total % 2;
    counts[n-1] += tail;
    return total + tail;
}

int sg_decode(const float *w, const float *encoded, const float *duration,
              int n, float speed, float **mel) {
    int counts[SG_MAX_PHONES];
    int total = sg_frame_counts(duration, n, counts);
    if (total < 0 || !(speed >= .5f && speed <= 2.f)) return -1;
    int pairs = total / 2;
    float scale = mel_scale(speed);
    int interpolate = pairs > 1 && scale != 1.f;
    float *frames = malloc(pairs*520*sizeof(float));
    float *states = malloc(pairs*512*sizeof(float));
    /* scale <= 2, so even at half speed the result fits in 2*pairs rows. */
    float *out = malloc((scale > 1 ? 2 : 1)*pairs*80*sizeof(float));
    int rc = -1;
    if (!frames || !states || !out) goto done;
    float *dst = frames;
    for (int i = 0; i < n; ++i) {
        float length = (float)log(1.0 + counts[i]*.01);
        for (int j = 0; j < counts[i]; ++j, dst += 260) {
            memcpy(dst, encoded + i*256, 256*sizeof(float));
            dst[256] = (float)(log(1.0 + j*.01) / length);
        }
    }
    if (condition(w, frames, total)) goto done;
    const float *shift = SG(w,3,0,0);
    for (int t = 0; t < total; ++t)
        for (int i = 0; i < 260; ++i) frames[t*260+i] += shift[i];
    float *second = states + pairs*256;
    /* 0x224764 and 0x228684: feed two phones per call. Both duration
     * convolutions need one look-ahead phone, flushed on the last call.
     * The 260 -> 520 reshape keeps any unpaired row for the next call. */
    float h1[256] = {0}, h2[256] = {0};
    int steps = 0, start = 0;
    for (int i = 0; i < n; ++i) {
        steps += counts[i];
        if (i + 1 < n && (!(i & 1) || n - (i + 1) <= 2)) continue;
        int batch = steps / 2 - start;
        fixed_gru(SG(w,3,2,0), SG(w,3,2,1), SG(w,3,2,2), SG(w,3,2,3),
                  frames + start*520, batch, 520, h1, states + start*256);
        fixed_gru(SG(w,3,3,0), SG(w,3,3,1), SG(w,3,3,2), SG(w,3,3,3),
                  states + start*256, batch, 256, h2, second + start*256);
        start += batch;
    }
    /* The original decoder takes even rows after its 160 -> 80 reshape.
     * Reuse the first GRU's storage for the unscaled rows if needed. */
    float *projected = interpolate ? states : out;
    for (int t = 0; t < pairs; ++t) {
        float *row = projected + t*80;
        sg_linear(second+t*256, 256, row, 80, SG(w,3,4,0), SG(w,3,4,1));
        for (int j = 0; j < 80; ++j) row[j] = row[j] < 0 ? 0 : row[j] > 1 ? 1 : row[j];
    }
    *mel = out;
    rc = interpolate ? resample_mel(projected, pairs, scale, out) : pairs;
done:
    free(frames);
    free(states);
    if (rc < 0) free(out);
    return rc;
}
