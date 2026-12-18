/* VoiceAI encdp graphs. Token-major scratch buffers keep all output
 * channels adjacent. Only the final acoustic parameters are channel-major. */
#include "sg_internal.h"
#include "tx_encoder.h"
#include "tx_front.h"
#include "tx_ops.h"
#if !__STDC_HOSTED__
float erff(float);
double ceil(double);
#endif

/* Both graphs use the same 192-wide duration predictor. */
enum { D = 192 };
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
                      const float *v, float *out, float *scores, int n, int H) {
    const int HEAD = H/2;
    const float divisor = H == TX_CHANNELS_16K ? 6.92820311f : 9.79795933f;
    for (int t = 0; t < n; ++t) for (int head = 0; head < H; head += HEAD) {
        float *row = out + t*H + head;
        float scaled[TX_CHANNELS_22K/2], peak = -__FLT_MAX__, sum = 0;
        for (int c = 0; c < HEAD; ++c) scaled[c] = q[t*H+head+c] / divisor;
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
        /* Graph layers 21 and 24 each complete a matrix product before
         * layer 25 adds the relative-position contribution. */
        float relative[TX_CHANNELS_22K/2] = {0};
        for (int j = 0; j < n; ++j) {
            float weight = scores[j]/sum;
            int rel = j-t+4;
            for (int c = 0; c < HEAD; ++c) row[c] += weight * v[j*H+head+c];
            if ((unsigned)rel < 9)
                for (int c = 0; c < HEAD; ++c) relative[c] += weight * l[18].w[rel*HEAD+c];
        }
        for (int c = 0; c < HEAD; ++c) row[c] += relative[c];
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

int tx_encode(const TxModel *model, const int *ids, int n,
              float *mean, float *logs, float *duration) {
    if (!model || !ids || !mean || !logs || !duration || n < 1 || n > TX_MAX_TOKENS) return -1;
    const TxWeights *layers = model->encoder;
    const int H = model->channels;
    if (H != TX_CHANNELS_16K && H != TX_CHANNELS_22K) return -1;
    const int FF = H*4;
    const unsigned symbols = H == TX_CHANNELS_16K ? 149 : 165;
    const float gain = H == TX_CHANNELS_16K ? 9.79795933f : 13.8564062f;
    for (int i = 0; i < n; ++i) if ((unsigned)ids[i] >= symbols) return -1;
    /* a and b each hold two attention tensors or one duration tensor.
     * The feed-forward network uses them together as a 4*H temporary. */
    float *h = malloc((size_t)n * (H + FF + 2*D + 2)*sizeof(float));
    if (!h) return -1;
    float *a = h + n*H, *b = a + n*2*H, *x = a + n*FF, *cond = x + n*D;
    float *first = cond + n*D, *second = first+n;
    for (int t = 0; t < n; ++t)
        for (int c = 0; c < H; ++c)
            h[t*H+c] = layers[1].w[ids[t]*H+c] * gain;
    for (int block = 0; block < 6; ++block) {
        const TxWeights *l = layers + 5 + block*36;
        float *q = a, *k = a + n*H, *v = b, *att = b + n*H;
        conv(l, h, q, n, H, H, 1);
        conv(l+1, h, k, n, H, H, 1);
        conv(l+2, h, v, n, H, H, 1);
        attention(l, q, k, v, att, first, n, H);
        conv(l+23, att, x, n, H, H, 1);
        for (int i = 0; i < n*H; ++i) h[i] += x[i];
        norm(l+26, h, n, H, 0);
        conv(l+29, h, a, n, H, FF, 3);  /* Uses both a and b. */
        for (int i = 0; i < n*FF; ++i) if (a[i] < 0) a[i] = 0;
        conv(l+30, a, x, n, FF, H, 3);
        for (int i = 0; i < n*H; ++i) h[i] += x[i];
        norm(l+33, h, n, H, 0);
    }
    conv(layers+221, h, a, n, H, 2*H, 1);
    for (int t = 0; t < n; ++t) for (int c = 0; c < H; ++c) {
        mean[c*n+t] = a[t*2*H+c];
        logs[c*n+t] = a[t*2*H+H+c];
    }
    conv(layers+224, h, x, n, H, D, 1);
    dds(layers+226, x, a, b, n);
    conv(layers+261, x, cond, n, D, D, 1);
    /* All four verified profiles set duration noise to zero. */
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

/* An anomalous pause is a long tone + PAD *inside* a Mandarin word.
 * The temporary comma goes before that word, after a complete syllable
 * of the preceding word. Punctuation and explicit spaces break adjacency. */
static int repair_tokens(const int *ids, const uint8_t *words, const int *counts, int n,
                         int *expanded, int *positions) {
    if (!words) return 0;
    int edits = 0, from = 0;
    for (int pad = 3; pad < n; ++pad) {
        if (words[pad] != TX_INSIDE_WORD) continue;
        int start = pad - 3, abnormal = 0;
        do {
            if (counts[pad-1] + counts[pad] >= 18) abnormal = 1;
            pad += 4;
        } while (pad < n && words[pad] == TX_INSIDE_WORD);
        if (!abnormal || pad >= n || words[pad] != TX_WORD_END || start < 2 ||
            words[start-1] != TX_WORD_END || ids[start-1] != TX_REPAIR_PAD) continue;
        /* Never truncate the original utterance to accommodate temporary IDs. */
        if (edits >= n/8 || n + 2*(edits+1) > TX_MAX_TOKENS) return 0;
        memcpy(expanded + from + 2*edits, ids + from, (start-from)*sizeof(int));
        from = start;
        int k = start + 2*edits;
        positions[edits++] = k;
        expanded[k] = TX_REPAIR_COMMA;
        expanded[k+1] = TX_REPAIR_PAD;
    }
    if (edits) memcpy(expanded + from + 2*edits, ids + from, (n-from)*sizeof(int));
    return edits;
}

/* Keep the revised durations for latent expansion. Fold each comma and
 * its two overlapping PADs back onto the original PAD for source cues. */
static void repair_counts(const int *positions, int edits, int n, int *counts,
                          int *revised, TxBlendPlan *plan) {
    for (int i = 0; i < edits; ++i) {
        int k = positions[i], original = k - 2*i;
        revised[k-2] = (int)ceil((double)counts[original-2] * .7f);
        revised[k-1] = (int)ceil((double)counts[original-1] * .7f);
    }
    int offset = 0, next = 0;
    for (int i = 0, j = 0; i < n; ++i, ++j) {
        counts[i] = revised[j];
        offset += revised[j];
        if (next == edits || positions[next] != j+1) continue;
        int left = revised[j], comma = revised[j+1], right = revised[j+2];
        int overlap = left < right ? left : right;
        plan->edits[next++] = (TxBlend){offset-overlap, overlap, comma};
        counts[i] += right-overlap;
        offset += comma+right;
        j += 2;
    }
    plan->count = edits;
}

int tx_prepare(const TxModel *model, const int *ids, int n, float speed,
               const uint8_t *words, int max_frames, float **latent,
               int *counts, TxBlendPlan *plan) {
    if (!latent || !plan) return 0;
    *latent = NULL;
    plan->count = 0;
    if (!model || !ids || !counts || n < 1 || n > TX_MAX_TOKENS || n > max_frames ||
        max_frames > INT32_MAX/256 || !__builtin_isfinite(speed) || speed <= 0) return 0;
    int h = model->channels;
    if (h != TX_CHANNELS_16K && h != TX_CHANNELS_22K) return 0;
    /* Each affected word already occupies at least eight IDs. Reuse the
     * first pass buffers for the one optional re-encode. */
    int capacity = n + 2*(n/8);
    if (capacity > TX_MAX_TOKENS) capacity = TX_MAX_TOKENS;
    float *mean = malloc((size_t)capacity * (2*h + 1) * sizeof(float));
    if (!mean) return -1;
    float *logs = mean + capacity*h, *duration = logs + capacity*h;
    int expanded[TX_MAX_TOKENS], revised[TX_MAX_TOKENS], positions[TX_MAX_REPAIRS];
    int result = -1;
    if (tx_encode(model, ids, n, mean, logs, duration)) goto done;
    result = 0;
    if (!tx_frame_counts(duration, n, speed, 1.f, max_frames, counts)) goto done;
    int edits = repair_tokens(ids, words, counts, n, expanded, positions);
    int total = n + edits*2;
    if (edits) {
        result = -1;
        if (tx_encode(model, expanded, total, mean, logs, duration)) goto done;
        result = 0;
        if (!tx_frame_counts(duration, total, speed, 1.f, max_frames, revised)) goto done;
        repair_counts(positions, edits, n, counts, revised, plan);
    }
    result = tx_path_frames(mean, logs, edits ? revised : counts, total, .667f,
                            max_frames, latent, h);
done:
    free(mean);
    return result;
}
