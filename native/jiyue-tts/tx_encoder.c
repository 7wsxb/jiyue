/* Fixed 16 kHz encdp graph. Token-major scratch buffers keep all output
 * channels adjacent. Only the final acoustic parameters are channel-major. */
#include "sg_internal.h"
#include "tx_encoder.h"
#include "tx_ops.h"
#if !__STDC_HOSTED__
float erff(float);
#endif

enum { H = TX_HIDDEN_CHANNELS, HEAD = H/2, D = H*2, FF = H*4 };
typedef float V4 __attribute__((vector_size(16), aligned(4), may_alias));

static void conv(const TxWeights *layer, const float *x, float *y, int n,
                 int inputs, int outputs, int width) {
    for (int t = 0; t < n; ++t, y += outputs) {
        memcpy(y, layer->b, outputs*sizeof(float));
        for (int k = 0; k < width; ++k) {
            int pos = t + k - width/2;
            if (pos < 0 || pos >= n) continue;
            const float *src = x + pos*inputs;
            const float *w = layer->w + k*inputs*outputs;
            for (int i = 0; i < inputs; ++i, w += outputs) {
                int j = 0;
                for (; j+4 <= outputs; j += 4)
                    *(V4 *)(y+j) += src[i] * *(const V4 *)(w+j);
                for (; j < outputs; ++j) y[j] += src[i]*w[j];
            }
        }
    }
}

static void norm(const TxWeights *layer, float *x, int n, int channels, int gelu) {
    for (int t = 0; t < n; ++t, x += channels) {
        float avg = 0, var = 0;
        for (int c = 0; c < channels; ++c) avg += x[c];
        avg /= channels;
        for (int c = 0; c < channels; ++c) {
            x[c] -= avg;
            var += x[c]*x[c];
        }
        float scale = 1.f / sqrtf(var / channels + 1e-5f);
        for (int c = 0; c < channels; ++c) {
            float z = x[c]*scale * layer->w[c] + layer->b[c];
            x[c] = gelu ? .5f*z*(1.f + erff(z*.70710678118655f)) : z;
        }
    }
}

/* The relative key and value tables cover distances -4 to +4. Fuse the
 * relative/absolute transforms into one softmax row, avoiding n*n scratch. */
static void attention(const TxWeights *l, const float *q, const float *k,
                      const float *v, float *out, float *scores, int n) {
    for (int t = 0; t < n; ++t) for (int head = 0; head < H; head += HEAD) {
        float *row = out + t*H + head;
        float scaled[HEAD], peak = -__FLT_MAX__, sum = 0;
        for (int c = 0; c < HEAD; ++c) scaled[c] = q[t*H+head+c] / 6.92820311f;
        for (int j = 0; j < n; ++j) {
            int rel = j-t+4;
            float score = 0;
            for (int c = 0; c < HEAD; ++c) score += scaled[c] * k[j*H+head+c];
            if ((unsigned)rel < 9) {
                float offset = 0;
                for (int c = 0; c < HEAD; ++c) offset += scaled[c] * l[10].w[c*9+rel];
                score += offset;
            }
            scores[j] = score;
            if (score > peak) peak = score;
        }
        for (int j = 0; j < n; ++j) sum += (scores[j] = expf(scores[j] - peak));
        memset(row, 0, HEAD*sizeof(float));
        for (int j = 0; j < n; ++j) {
            float weight = scores[j]/sum;
            int rel = j-t+4;
            for (int c = 0; c < HEAD; ++c) row[c] += weight * v[j*H+head+c];
            if ((unsigned)rel < 9)
                for (int c = 0; c < HEAD; ++c) row[c] += weight * l[18].w[rel*HEAD+c];
        }
    }
}

/* Three residual depthwise-separable convolutions with dilations 1, 3, 9. */
static void dds(const TxWeights *l, float *x, float *a, float *b, int n) {
    for (int d = 1; d <= 9; d *= 3, l += 12) {
        for (int t = 0; t < n; ++t) {
            float *dest = a + t*D;
            memcpy(dest, l->b, D*sizeof(float));
            for (int k = 0; k < 3; ++k) {
                int pos = t + (k-1)*d;
                if (pos >= 0 && pos < n)
                    for (int c = 0; c < D; ++c) dest[c] += x[pos*D+c] * l->w[k*D+c];
            }
        }
        norm(l+2, a, n, D, 1);
        conv(l+5, a, b, n, D, D, 1);
        norm(l+7, b, n, D, 1);
        for (int i = 0; i < n*D; ++i) x[i] += b[i];
    }
}

int tx_encode(const TxWeights *layers, const int *ids, int n,
              float *mean, float *logs, float *duration) {
    if (!layers || !ids || !mean || !logs || !duration || n < 1 || n > 512) return -1;
    for (int i = 0; i < n; ++i) if ((unsigned)ids[i] >= 149) return -1;
    float *h = malloc((size_t)n * (H + 4*D + 2)*sizeof(float));
    if (!h) return -1;
    float *a = h + n*H, *b = a + n*D, *x = b + n*D, *cond = x + n*D;
    float *first = cond + n*D, *second = first+n;
    for (int t = 0; t < n; ++t)
        for (int c = 0; c < H; ++c)
            h[t*H+c] = layers[1].w[ids[t]*H+c] * 9.79795933f;
    for (int block = 0; block < 6; ++block) {
        const TxWeights *l = layers + 5 + block*36;
        float *q = a, *k = a + n*H, *v = b, *att = b + n*H;
        conv(l, h, q, n, H, H, 1);
        conv(l+1, h, k, n, H, H, 1);
        conv(l+2, h, v, n, H, H, 1);
        attention(l, q, k, v, att, first, n);
        conv(l+23, att, x, n, H, H, 1);
        for (int i = 0; i < n*H; ++i) h[i] += x[i];
        norm(l+26, h, n, H, 0);
        conv(l+29, h, a, n, H, FF, 3);  /* Uses both a and b. */
        for (int i = 0; i < n*FF; ++i) if (a[i] < 0) a[i] = 0;
        conv(l+30, a, x, n, FF, H, 3);
        for (int i = 0; i < n*H; ++i) h[i] += x[i];
        norm(l+33, h, n, H, 0);
    }
    conv(layers+221, h, a, n, H, D, 1);
    for (int t = 0; t < n; ++t) for (int c = 0; c < H; ++c) {
        mean[c*n+t] = a[t*D+c];
        logs[c*n+t] = a[t*D+H+c];
    }
    conv(layers+224, h, x, n, H, D, 1);
    dds(layers+226, x, a, b, n);
    conv(layers+261, x, cond, n, D, D, 1);
    /* Both verified 16 kHz voices set duration noise to zero. */
    memset(first, 0, 2*n*sizeof(float));
    int rc = -1;
    for (int stage = 0; stage < 3; ++stage) {
        const TxWeights *l = layers + 266 + stage*46;
        float *swap = first;
        first = second;
        second = swap;
        conv(l, first, x, n, 1, D, 1);
        for (int i = 0; i < n*D; ++i) x[i] += cond[i];
        dds(l+3, x, a, b, n);
        conv(l+38, x, a, n, D, 29, 1);
        if (!tx_inverse_spline(a, second, second, n)) goto done;
    }
    for (int i = 0; i < n; ++i)
        duration[i] = (second[i] - layers[402].w[0]) * layers[403].w[0];
    rc = 0;
done:
    free(h);
    return rc;
}
