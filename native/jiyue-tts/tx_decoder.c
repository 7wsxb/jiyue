/* VoiceAI inverse flow and waveform generator, graphs 100001/100002. */
#include "tx_decoder.h"
#if __STDC_HOSTED__
#include <math.h>
#include <stdlib.h>
#include <string.h>
#else
void *malloc(size_t);
void free(void *);
void *memcpy(void *, const void *, size_t);
void *memset(void *, int, size_t);
float expf(float);
float tanhf(float);
#endif

enum { HOP = 256, FIRST = 16, BLOCK = 64, UP_CONTEXT = 8, FLOW_CONTEXT = 35 };
typedef float Vec4 __attribute__((vector_size(16), aligned(4), may_alias));

/* Accumulate one kernel tap, reusing each group of eight weights for four
 * adjacent frames. All hidden channel counts are multiples of eight. */
static void accumulate(float *restrict y, const float *restrict x, const float *restrict w,
                       int rows, int inputs, int outputs, int ldy, int ldx) {
    int t = 0;
    for (; t + 4 <= rows; t += 4) {
        for (int j = 0; j < outputs; j += 8) {
            Vec4 a[4], b[4];
            for (int r = 0; r < 4; ++r) {
                const Vec4 *dst = (const Vec4 *)(y + (t+r)*ldy + j);
                a[r] = dst[0];
                b[r] = dst[1];
            }
            for (int i = 0; i < inputs; ++i) {
                const Vec4 *v = (const Vec4 *)(w + i*outputs + j);
                for (int r = 0; r < 4; ++r) {
                    float s = x[(t+r)*ldx + i];
                    a[r] += s * v[0];
                    b[r] += s * v[1];
                }
            }
            for (int r = 0; r < 4; ++r) {
                Vec4 *dst = (Vec4 *)(y + (t+r)*ldy + j);
                dst[0] = a[r];
                dst[1] = b[r];
            }
        }
    }
    for (; t < rows; ++t) {
        for (int j = 0; j < outputs; j += 4) {
            Vec4 *dst = (Vec4 *)(y + t*ldy + j);
            Vec4 acc = *dst;
            for (int i = 0; i < inputs; ++i)
                acc += x[t*ldx+i] * *(const Vec4 *)(w + i*outputs + j);
            *dst = acc;
        }
    }
}

static void bias(float *y, const float *b, int n, int co) {
    for (int t = 0; t < n; ++t) memcpy(y + t*co, b, co * sizeof(float));
}

static void convolve(const TxWeights *l, float *y, const float *x, int n, int ci,
                     int co, int kernel, int dilation, int start, int end) {
    bias(y, l->b, end-start, co);
    for (int k = 0; k < kernel; ++k) {
        int offset = (k - kernel/2) * dilation;
        int first = start < -offset ? -offset : start;
        int last = end > n-offset ? n-offset : end;
        if (last > first)
            accumulate(y + (first-start)*co, x + (first+offset)*ci, l->w + k*ci*co,
                       last-first, ci, co, co, ci);
    }
}

static float leaky(float x, float slope) {
    return x < 0 ? slope*x : x;
}

/* Layers 1..172 alternate channel reversal with additive coupling. Each
 * coupling block has four gated convolutions and one skip projection. */
static void flow(const TxWeights *l, float *x, const float *latent, int frames, int n, int H) {
    int size = n*H;
    float *state = x + size, *skip = state + size, *gate = skip + size, *tmp = gate + 2*size;
    for (int t = 0; t < n; ++t)
        for (int j = 0; j < H; ++j) x[t*H+j] = latent[j*frames+t];

    for (int block = 0; block < 4; ++block, l += 43) {
        for (int t = 0; t < n; ++t) {
            float *row = x + t*H;
            for (int j = 0; j < H/2; ++j) {
                float swap = row[j];
                row[j] = row[H-1-j];
                row[H-1-j] = swap;
            }
        }
        bias(state, l[4].b, n, H);
        accumulate(state, x, l[4].w, n, H/2, H, H, H);
        memset(skip, 0, size * sizeof(float));
        const int gates[] = {6, 15, 24, 32};
        for (int j = 0; j < 4; ++j) {
            int index = gates[j], co = j == 3 ? H : 2*H;
            convolve(l+index, gate, state, n, H, 2*H, 5, 1, 0, n);
            for (int t = 0; t < n; ++t) {
                const float *g = gate + t*2*H;
                for (int k = 0; k < H; ++k)
                    tmp[t*H+k] = tanhf(g[k]) * (1.0f / (1.0f + expf(-g[H+k])));
            }
            convolve(l+index+5, gate, tmp, n, H, co, 1, 1, 0, n);
            for (int t = 0; t < n; ++t) {
                for (int k = 0; k < H; ++k) {
                    if (j < 3) state[t*H+k] += gate[t*co+k];
                    skip[t*H+k] += gate[t*co+co-H+k];
                }
            }
        }
        convolve(l+41, tmp, skip, n, H, H/2, 1, 1, 0, n);
        for (int t = 0; t < n; ++t)
            for (int j = 0; j < H/2; ++j) x[t*H+H/2+j] -= tmp[t*(H/2)+j];
    }
}

/* A stride-s transposed convolution scatters 2s taps per input frame.
 * Skip the cropped samples on each side without constructing a padded tensor. */
static void upsample(const TxWeights *l, float *y, const float *x, int n, int c, int s) {
    bias(y, l->b, n*s, c);
    for (int k = 0; k < 2*s; ++k) {
        int start = k < s/2, end = n - (k >= s+s/2);
        if (end > start)
            accumulate(y + (start*s + k - s/2)*c, x + start*2*c, l->w + k*2*c*c,
                       end-start, 2*c, c, s*c, 2*c);
    }
}

/* Layers 195..199, repeated at +28 and +56: each branch adds its skip
 * after the second convolution, then the three branches add left to right.
 * Tile that convolution so the branch doesn't need another full buffer. */
static void residual(const TxWeights *l, float *sum, float *tmp, float *activated,
                     const float *y, int n, int c, float slope) {
    int size = n*c;
    enum { ROWS = 32, MAX_CHANNELS = 128 };
    float tile[ROWS*MAX_CHANNELS];
    for (int j = 0; j < 3; ++j) {
        int kernel = 3 + 2*j;
        const TxWeights *first = l + 5 + 5*j, *second = first + 4;
        for (int i = 0; i < size; ++i) activated[i] = leaky(y[i], 0.1f);
        convolve(first, tmp, activated, n, c, c, kernel, j+1, 0, n);
        for (int i = 0; i < size; ++i) {
            tmp[i] += y[i];
            activated[i] = leaky(tmp[i], 0.1f);
        }
        for (int t = 0; t < n; t += ROWS) {
            int end = t+ROWS < n ? t+ROWS : n;
            convolve(second, tile, activated, n, c, c, kernel, (j+1)*(j+2), t, end);
            for (int i = t*c; i < end*c; ++i) {
                float branch = tile[i-t*c] + tmp[i];
                sum[i] = j ? sum[i] + branch : branch;
            }
        }
    }
    for (int i = 0; i < size; ++i) sum[i] = leaky(sum[i]/3.0f, slope);
}

static void waveform(float *pcm, const float *x, const float *w, int n, int start, int count) {
    for (int t = start; t < start + count; ++t) {
        Vec4 acc = {0};
        for (int k = 0; k < 7; ++k) {
            int frame = t+k-3;
            if (frame < 0 || frame >= n) continue;
            const Vec4 *src = (const Vec4 *)(x + 32*frame);
            const Vec4 *weights = (const Vec4 *)(w + 32*k);
            for (int j = 0; j < 8; ++j) acc += src[j] * weights[j];
        }
        pcm[t-start] = tanhf(acc[0]+acc[1]+acc[2]+acc[3]);
    }
}

static int valid_weights(const TxWeights *l) {
    const int coupling[] = {4, 6, 11, 15, 20, 24, 29, 32, 37, 41};
    const int generator[] = {0, 5, 9, 10, 14, 15, 19};
    if (!l || !l[173].w || !l[173].b || !l[258].w) return 0;
    for (int i = 0; i < 4; ++i) {
        for (int j = 0; j < 10; ++j) {
            int index = 43*i + coupling[j];
            if (!l[index].w || !l[index].b) return 0;
        }
    }
    for (int i = 0; i < 3; ++i) {
        for (int j = 0; j < 7; ++j) {
            int index = 175 + 28*i + generator[j];
            if (!l[index].w || !l[index].b) return 0;
        }
    }
    return 1;
}

int tx_decode_stream(const TxModel *model, const float *latent, int frames,
                     TxPcmEmitter emit, void *user) {
    if (!model || !latent || !emit || frames < 1 || frames > INT32_MAX/HOP ||
        (size_t)frames > SIZE_MAX/sizeof(float)/HOP) return -1;
    const int H = model->channels;
    const TxWeights *l = model->decoder;
    if ((H != TX_CHANNELS_16K && H != TX_CHANNELS_22K) || !valid_weights(l)) return -1;
    for (int i = 0; i < H*frames; ++i)
        if (!__builtin_isfinite(latent[i])) return -1;
    /* The last stage has (64 * BLOCK + 2 * 13) * 4 rows at most, fitting
     * BLOCK+1 latent frames. The smaller stages and flow also fit this size. */
    int window = frames < BLOCK+1 ? frames : BLOCK+1;
    int capacity = window * HOP * 32;
    float *work = malloc(4 * capacity * sizeof(float));
    if (!work) return -1;
    int result = 0;
    for (int start = 0; start < frames; ) {
        int end = start + (start ? BLOCK : FIRST);
        if (end > frames) end = frames;
        /* Each upsampler adds up to 45 samples of residual context. Working
         * back from the final 7-tap convolution gives 13, 8, then 8 frames.
         * Before that, 16 five-tap gates and a seven-tap input need 35 more. */
        int left = start > UP_CONTEXT ? start-UP_CONTEXT : 0;
        int right = end+UP_CONTEXT < frames ? end+UP_CONTEXT : frames;
        int begin = left > FLOW_CONTEXT ? left-FLOW_CONTEXT : 0;
        int limit = right+FLOW_CONTEXT < frames ? right+FLOW_CONTEXT : frames;
        float *x = work, *y = x+capacity, *tmp = y+capacity, *sum = tmp+capacity;
        flow(l, y, latent+begin, frames, limit-begin, H);
        convolve(l+173, x, y, limit-begin, H, 256, 7, 1, 0, limit-begin);
        int n = right-left;
        for (int i = 0; i < n*256; ++i) x[i] = leaky(x[(left-begin)*256+i], 0.1f);
        int before = start-left, after = right-end, offset = 0;
        for (int stage = 0; stage < 3; ++stage) {
            int c = 128 >> stage, s = stage == 2 ? 4 : 8;
            const TxWeights *subgraph = l + 175 + stage*28;
            upsample(subgraph, y, x+offset, n, c, s);
            n *= s;
            residual(subgraph, sum, tmp, x, y, n, c, stage == 2 ? 0.01f : 0.1f);
            float *swap = x; x = sum; sum = swap;
            /* Discard context no longer needed before increasing resolution. */
            before *= s;
            after *= s;
            if (stage < 2) {
                int needed = stage == 0 ? 8 : 13;
                int trim = before > needed ? before-needed : 0;
                offset = trim*c;
                before -= trim;
                n -= trim;
                trim = after > needed ? after-needed : 0;
                after -= trim;
                n -= trim;
            }
        }
        int count = (end-start)*HOP;
        waveform(y, x, l[258].w, n, before, count);
        for (int i = 0; i < count; ++i) {
            if (!__builtin_isfinite(y[i])) {
                free(work);
                return -1;
            }
        }
        result = emit(user, y, count);
        if (result) break;
        start = end;
    }
    free(work);
    return result;
}

typedef struct {
    const TxBlendPlan *plan;
    TxPcmEmitter emit;
    void *user;
    float *left;
    int edit, sample;
} Blender;

/* A decoder block can start or end anywhere within either PAD or the
 * temporary comma. Buffer only the left half of the current overlap. */
static int blend_pcm(void *user, const float *pcm, int count) {
    Blender *b = user;
    while (count > 0) {
        if (b->edit == b->plan->count) return b->emit(b->user, pcm, count);
        const TxBlend *edit = &b->plan->edits[b->edit];
        int left = edit->start * HOP, overlap = edit->overlap * HOP;
        int right = left + overlap + edit->comma * HOP;
        int pos = b->sample;
        int end = pos < left ? left : pos < left+overlap ? left+overlap :
                  pos < right ? right : right+overlap;
        int take = count < end-pos ? count : end-pos;
        const float *out = NULL;
        if (pos < left) {
            out = pcm;
        } else if (pos < left + overlap) {
            memcpy(b->left + (pos-left), pcm, (size_t)take*sizeof(float));
        } else if (pos >= right) {
            float *mixed = b->left + (pos-right);
            for (int i = 0; i < take; ++i) mixed[i] = .5f*(mixed[i] + pcm[i]);
            out = mixed;
            if (pos + take == right + overlap) ++b->edit;
        }
        if (out) {
            int rc = b->emit(b->user, out, take);
            if (rc) return rc;
        }
        b->sample += take;
        pcm += take;
        count -= take;
    }
    return 0;
}

int tx_decode_blended(const TxModel *model, const float *latent, int frames,
                      const TxBlendPlan *plan, TxPcmEmitter emit, void *user) {
    if (!plan || !plan->count) return tx_decode_stream(model, latent, frames, emit, user);
    if (!emit || frames < 1 || frames > INT32_MAX/HOP ||
        (size_t)frames > SIZE_MAX/sizeof(float)/HOP ||
        plan->count < 0 || plan->count > TX_MAX_REPAIRS) return -1;
    int last = 0, longest = 0;
    for (int i = 0; i < plan->count; ++i) {
        const TxBlend *e = &plan->edits[i];
        if (e->start < last || e->overlap < 1 || e->comma < 1 ||
            (int64_t)e->start + 2LL*e->overlap + e->comma > frames) return -1;
        last = e->start + 2*e->overlap + e->comma;
        if (longest < e->overlap) longest = e->overlap;
    }
    float *left = malloc((size_t)longest*HOP*sizeof(float));
    if (!left) return -1;
    Blender state = {plan, emit, user, left, 0, 0};
    int rc = tx_decode_stream(model, latent, frames, blend_pcm, &state);
    free(left);
    return rc;
}

static int copy_pcm(void *arg, const float *samples, int count) {
    float **pcm = arg;
    memcpy(*pcm, samples, count * sizeof(float));
    *pcm += count;
    return 0;
}

int tx_decode(const TxModel *model, const float *latent, int nframes, float *pcm) {
    if (!pcm) return -1;
    return tx_decode_stream(model, latent, nframes, copy_pcm, &pcm);
}
