/* Duration expansion, causal latent network and two recurrent decoder layers.
 * Model widths are fixed at conversion time for the five verified graphs. */
#include "sg_internal.h"

static void linear(const float *x, int in, float *y, int out, const float *bias, const float *w) {
    for (int i = 0; i < out; ++i, w += in) {
        float a = bias[i], b = 0, c = 0, d = 0;
        int j = 0;
        for (; j + 3 < in; j += 4) {
            a += x[j] * w[j];
            b += x[j+1] * w[j+1];
            c += x[j+2] * w[j+2];
            d += x[j+3] * w[j+3];
        }
        for (; j < in; ++j) a += x[j] * w[j];
        y[i] = (a+b) + (c+d);
    }
}

static void residual(float *x, int n, float *gates, const float *b1, const float *w1,
                     const float *kernel, const float *b2, const float *w2,
                     const float *b3, const float *w3) {
    float tmp[128], result[32];
    for (int t = 0; t < n; ++t) {
        linear(x+t*32, 32, tmp, 64, b1, w1);
        for (int i = 0; i < 32; ++i)
            gates[t*32+i] = tmp[i] / (1.f + expf(-tmp[i+32]));
    }
    for (int t = 0; t < n; ++t, x += 32) {
        for (int i = 0; i < 32; ++i)
            for (int k = t < 8 ? 8-t : 0; k < 9; ++k)
                x[i] += kernel[9*i+k] * gates[(t+k-8)*32+i];
        linear(x, 32, tmp, 128, b2, w2);
        for (int i = 0; i < 128; ++i) if (tmp[i] < 0) tmp[i] = 0;
        linear(tmp, 128, result, 32, b3, w3);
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
        linear(scratch, 257*17, x+t*32, 32, SG(w,2,2,1), SG(w,2,2,0));
    }
#define RESIDUAL(a,b,c,d) residual(x, groups, scratch, SG(w,2,a,0), SG(w,2,a,1), \
    SG(w,2,b,0), SG(w,2,c,0), SG(w,2,c,1), SG(w,2,d,0), SG(w,2,d,1))
    RESIDUAL(4,7,11,13);
    RESIDUAL(17,20,24,26);
    RESIDUAL(30,33,37,39);
#undef RESIDUAL
    float latent[3];
    for (int t = 0; t < n; ++t) {
        if (!(t % 8)) linear(x+t/8*32, 32, latent, 3, SG(w,2,42,0), SG(w,2,42,1));
        for (int i = 0; i < 3; ++i) frames[t*260+257+i] = latent[i];
    }
    free(x);
    return 0;
}

int sg_decode(const float *w, const float *encoded, const float *duration,
              int n, float speed, float **mel) {
    int counts[SG_MAX_PHONES], total = 0;
    if (n < 1 || n > SG_MAX_PHONES) return -1;
    for (int i = 0; i < n; ++i) {
        float d = expf(duration[i]);
        int count = d >= 40 ? 40 : (int)ceilf(d);
        counts[i] = 1 + (int)((count-1)/speed + .5f);
        total += counts[i];
    }
    int pairs = (total+1)/2;
    float *frames = malloc(pairs*520*sizeof(float));
    float *states = malloc(pairs*512*sizeof(float));
    float *out = malloc(pairs*80*sizeof(float));
    int rc = -1;
    if (!frames || !states || !out) goto done;
    float *dst = frames;
    for (int i = 0; i < n; ++i) {
        float scale = 1.f/log1pf(counts[i]*.01f);
        for (int j = 0; j < counts[i]; ++j, dst += 260) {
            memcpy(dst, encoded + i*256, 256*sizeof(float));
            dst[256] = log1pf(j*.01f)*scale;
        }
    }
    if (condition(w, frames, total)) goto done;
    const float *shift = SG(w,3,0,0);
    for (int t = 0; t < total; ++t)
        for (int i = 0; i < 260; ++i) frames[t*260+i] += shift[i];
    if (total % 2) memcpy(dst, dst-260, 260*sizeof(float));
    float *second = states + pairs*256;
    sg_gru(SG(w,3,2,0), SG(w,3,2,1), SG(w,3,2,2), SG(w,3,2,3),
           frames, pairs, 520, 256, 0, states, 256);
    sg_gru(SG(w,3,3,0), SG(w,3,3,1), SG(w,3,3,2), SG(w,3,3,3),
           states, pairs, 256, 256, 0, second, 256);
    /* Only the first mel frame of each 160-value projection is consumed. */
    for (int t = 0; t < pairs; ++t) {
        float *row = out + t*80;
        linear(second+t*256, 256, row, 80, SG(w,3,4,0), SG(w,3,4,1));
        for (int j = 0; j < 80; ++j) row[j] = row[j] < 0 ? 0 : row[j] > 1 ? 1 : row[j];
    }
    *mel = out;
    rc = pairs;
done:
    free(frames);
    free(states);
    if (rc < 0) free(out);
    return rc;
}
