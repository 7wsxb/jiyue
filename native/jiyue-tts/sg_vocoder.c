/* MelGAN graph (network 4) for the five 7.9.486 Sogou voices.
 * The converter stores regular kernels as [group,tap,input,output] and
 * transposed kernels as [input,tap,output]. Channels in a group are contiguous.
 */
#include "sg_internal.h"

/* The Android and host builds use Clang or GCC. Unaligned four-float loads
 * allow a caller to place model and PCM buffers on ordinary float boundaries. */
typedef float SgVec4 __attribute__((vector_size(16), aligned(4), may_alias));

/* The scalar tails in Evalite round each product before addition. */
#if defined(__clang__)
#pragma clang fp contract(off)
#elif defined(__GNUC__)
#pragma GCC optimize ("fp-contract=off")
#endif

/* The host tests also need one rounding per FMLA. Dispatch once per
 * projection on Intel Macs compiled without a fixed CPU target. */
#if defined(__clang__) && defined(__x86_64__) && __STDC_HOSTED__ && !defined(__FMA__)
#define SG_SELECT_FMA 1
#else
#define SG_SELECT_FMA 0
#endif

static inline __attribute__((always_inline)) SgVec4 sg_madd(SgVec4 acc, SgVec4 w, float x) {
#if defined(__clang__) && __clang_major__ >= 15
    return __builtin_elementwise_fma(w, (SgVec4){x,x,x,x}, acc);
#else
    for (int i = 0; i < 4; ++i) acc[i] = __builtin_fmaf(w[i], x, acc[i]);
    return acc;
#endif
}

/* A term indexes one input scalar and a contiguous row of weights.
 * Keep channel/tap accumulation order while sharing loads across frames. */
typedef struct { int input, weight; } SgTerm;

static inline __attribute__((always_inline)) void sg_project_kernel(
                       float *restrict y, const float *restrict x, const float *restrict w,
                       const SgTerm *terms, int count, int outputs, int rows, int ldy, int ldx) {
    int t = 0;
    for (; t + 4 <= rows; t += 4) {
        for (int j = 0; j < outputs; j += 4) {
            SgVec4 *a = (SgVec4 *)(y + t * ldy + j);
            SgVec4 *b = (SgVec4 *)(y + (t + 1) * ldy + j);
            SgVec4 *c = (SgVec4 *)(y + (t + 2) * ldy + j);
            SgVec4 *d = (SgVec4 *)(y + (t + 3) * ldy + j);
            SgVec4 av = *a, bv = *b, cv = *c, dv = *d;
            for (int k = 0; k < count; ++k) {
                const float *src = x + t * ldx + terms[k].input;
                SgVec4 v = *(const SgVec4 *)(w + terms[k].weight + j);
                av = sg_madd(av, v, src[0]);
                bv = sg_madd(bv, v, src[ldx]);
                cv = sg_madd(cv, v, src[2 * ldx]);
                dv = sg_madd(dv, v, src[3 * ldx]);
            }
            *a = av; *b = bv; *c = cv; *d = dv;
        }
    }
    for (; t < rows; ++t) {
        for (int j = 0; j < outputs; j += 4) {
            SgVec4 *dst = (SgVec4 *)(y + t * ldy + j);
            SgVec4 acc = *dst;
            for (int k = 0; k < count; ++k) {
                SgVec4 v = *(const SgVec4 *)(w + terms[k].weight + j);
                acc = sg_madd(acc, v, x[t * ldx + terms[k].input]);
            }
            *dst = acc;
        }
    }
}

#if SG_SELECT_FMA
__attribute__((target("fma")))
static void sg_project_fma(float *y, const float *x, const float *w, const SgTerm *terms, int count,
                           int outputs, int rows, int ldy, int ldx) {
    sg_project_kernel(y, x, w, terms, count, outputs, rows, ldy, ldx);
}
#endif

static void sg_project(float *y, const float *x, const float *w, const SgTerm *terms, int count,
                       int outputs, int rows, int ldy, int ldx) {
#if SG_SELECT_FMA
    if (__builtin_cpu_supports("fma")) {
        sg_project_fma(y, x, w, terms, count, outputs, rows, ldy, ldx);
        return;
    }
#endif
    sg_project_kernel(y, x, w, terms, count, outputs, rows, ldy, ldx);
}

static void sg_bias(float *y, int rows, int channels, const float *bias) {
    if (!bias) {
        memset(y, 0, rows * channels * sizeof(float));
        return;
    }
    for (int i = 0; i < rows; ++i) {
        memcpy(y + i * channels, bias, channels * sizeof(float));
    }
}

static void sg_leaky(float *dst, const float *src, int size, float slope) {
    for (int i = 0; i < size; ++i) {
        dst[i] = src[i] < 0 ? slope * src[i] : src[i];
    }
}

typedef struct {
    const float *weight;
    const float *bias;
} SgFilter;

#define SG_FILTER(layer) {SG(weights, 4, layer, 0), SG(weights, 4, layer, 1)}

static void sg_conv(SgFilter filter, float *y, const float *x, int rows,
                    int inputs, int outputs, int kernel, int dilation, int groups, int first) {
    int ci = inputs / groups, co = outputs / groups;
    int count = ci * kernel;
    int front = inputs == 80;
    sg_bias(y, rows, outputs, front ? NULL : filter.bias);
    SgTerm terms[80 * 7];  /* The largest dot product is in the first layer. */
    for (int i = 0; i < ci; ++i)
        for (int k = 0; k < kernel; ++k)
            terms[i * kernel + k] = (SgTerm){k * dilation * inputs + i, (k * ci + i) * co};

    /* Evalite 0x77640..0x7765c consumes lanes 3 then 2 in each last
     * vector of the 4-channel, 3-tap dilated kernel. */
    if (dilation > 1) {
        for (int i = 10; i < count; i += 12) {
            SgTerm tmp = terms[i];
            terms[i] = terms[i + 1];
            terms[i + 1] = tmp;
        }
    }
    /* After the first packet all residual blocks produce multiples of
     * four rows. The unfused scalar tail is confined to the first packet. */
    int tail = !front && first > 0 ? first % 4 : 0;
    int stop = tail ? first - tail : rows;
    for (int g = 0; g < groups; ++g) {
        const float *w = filter.weight + g * count * co;
        float *dst = y + g * co;
        const float *src = x + g * ci;
        sg_project(dst, src, w, terms, count, co, stop, outputs, inputs);
        if (!tail) continue;
        int block = kernel == 7 ? 2 : 4;
        for (int t = stop; t < first; ++t) {
            for (int j = 0; j < co; ++j) {
                float acc = dst[t * outputs + j];
                for (int i = 0; i < ci; i += block) {
                    float part = 0;
                    for (int a = i; a < i + block; ++a)
                        for (int k = 0; k < kernel; ++k)
                            part += src[(t + k * dilation) * inputs + a] * w[(k * ci + a) * co + j];
                    acc += part;
                }
                dst[t * outputs + j] = acc;
            }
        }
        sg_project(dst + first * outputs, src + first * inputs, w, terms,
                   count, co, rows - first, outputs, inputs);
    }
    if (front)
        for (int t = 0; t < rows; ++t)
            for (int j = 0; j < outputs; ++j)
                y[t * outputs + j] += filter.bias[j];
}

static void sg_upsample(SgFilter filter, float *y, const float *x, int frames,
                        int channels, int stride, int first, int step, int origin, int stream) {
    int ci = channels * 2, width = channels * stride;
    sg_bias(y, (frames + 1 - stream) * stride, channels, filter.bias);
    /* Evalite 0xaba58 and 0xa354c update four input frames together.
     * At their boundaries a group from the preceding frame is accumulated
     * before the next frame. Within a block the two taps alternate. */
    int group = stride == 4 ? 4 : 2;
    SgTerm current[256], paired[512], boundary[512];
    for (int i = 0; i < ci; ++i) {
        SgTerm a = {i, i * 2 * width}, b = {i - ci, i * 2 * width + width};
        current[i] = paired[i * 2] = a;
        paired[i * 2 + 1] = b;
        int pos = i * 2 - i % group;
        boundary[pos] = b;
        boundary[pos + group] = a;
    }
    sg_project(y, x, filter.weight, current, ci, width, 1, width, ci);
    if (!stream)
        sg_project(y + frames * width, x + (frames - 1) * ci, filter.weight + width,
                   current, ci, width, 1, width, ci);
    int start = 0;
    for (int end = first; ; end += step) {
        if (end > frames) end = frames;
        int offset = end == first ? origin : start - 1;
        int stop = end - (end - offset) % 4;
        /* Every fourth row has the same order. Interleave independent
         * projections to reuse each loaded weight four times. */
        int begin = start > 1 ? start : 1;
        for (int t = begin; t < begin + 4 && t < stop; ++t) {
            const SgTerm *order = (t - offset) % 4 == 0 ? boundary : paired;
            sg_project(y + t * width, x + t * ci, filter.weight, order, 2 * ci, width,
                       (stop - t + 3) / 4, 4 * width, 4 * ci);
        }
        if (stop < begin) stop = begin;
        if (stop < end)
            sg_project(y + stop * width, x + stop * ci, filter.weight, boundary, 2 * ci, width,
                       end - stop, width, ci);
        if (end == frames) break;
        start = end;
    }
}

static int sg_graph(const float *weights, const float *mel, int n, int left, float *pcm) {
    if (!weights || !mel || !pcm || n <= 0 || n > 8192) return -1;
    int stream = left >= 0;
    if (stream && n < 3) return 0;
    /* Maximum live activation size over the three upsamplers:
     * max(128*(4*n+88), 64*(16*n+92), 32*(80*n+135)). */
    int capacity = 2560 * (n + 5);
    float *work = malloc(3 * capacity * sizeof(float));
    if (!work) return -1;
    float *x = work, *y = work + capacity, *tmp = work + 2 * capacity;
    memset(y, 0, 26 * 80 * sizeof(float));
    memcpy(y + 26 * 80, mel, n * 80 * sizeof(float));
    memset(y + (26 + n) * 80, 0, 80 * sizeof(float));
    const SgFilter front = SG_FILTER(1), bands = SG_FILTER(129);
    const SgFilter bank = {SG(weights, 4, 132, 0), 0};
    const SgFilter up[] = {SG_FILTER(3), SG_FILTER(45), SG_FILTER(87)};
    const SgFilter blocks[][8] = {
        {SG_FILTER(9), SG_FILTER(11), SG_FILTER(19), SG_FILTER(21),
         SG_FILTER(29), SG_FILTER(31), SG_FILTER(39), SG_FILTER(41)},
        {SG_FILTER(51), SG_FILTER(53), SG_FILTER(61), SG_FILTER(63),
         SG_FILTER(71), SG_FILTER(73), SG_FILTER(81), SG_FILTER(83)},
        {SG_FILTER(93), SG_FILTER(95), SG_FILTER(103), SG_FILTER(105),
         SG_FILTER(113), SG_FILTER(115), SG_FILTER(123), SG_FILTER(125)}
    };
    /* Only a negative End flag flushes the right padding. libsgtts
     * 0x20dc90 submits successive ten-frame packets without a flush.
     * Track the first packet's end relative to this window, as later
     * packets restart the vector loops with one retained deconv row. */
    int frames = n + 21 - stream;
    int first = stream && left + n > 10 ? 30 - left : frames;
    int step = 10, origin = stream ? -left : 0;
    sg_conv(front, x, y, frames, 80, 256, 7, 1, 1, first);

    int channels = 256;
    for (int stage = 0; stage < 3; ++stage) {
        sg_leaky(x, x, frames * channels, 0.2f);
        channels /= 2;
        int stride = stage == 2 ? 5 : 4;
        sg_upsample(up[stage], y, x, frames, channels, stride, first, step, origin, stream);
        frames = (frames + 1 - stream) * stride;
        first = (first + 1 - stream) * stride;
        step *= stride;
        origin *= stride;
        float *swap = x; x = y; y = swap;
        const int dilations[] = {16, 8, 4, 1};
        for (int block = 0; block < 4; ++block) {
            int dilation = dilations[block];
            int skip = (2 * dilation + 2) * channels;
            sg_leaky(y, x, frames * channels, 0.01f);
            frames -= 2 * dilation;
            first -= 2 * dilation;
            sg_conv(blocks[stage][2 * block], tmp, y, frames, channels, channels, 3, dilation, 2, first);
            sg_leaky(tmp, tmp, frames * channels, 0.01f);
            frames -= 2;
            first -= 2;
            sg_conv(blocks[stage][2 * block + 1], y, tmp, frames, channels, channels, 3, 1, 2, first);
            for (int i = 0; i < frames * channels; ++i) y[i] += x[skip + i];
            swap = x; x = y; y = swap;
        }
    }

    /* The four-band projection precedes the 63-row slice. Preserve its
     * initial alignment and only right-pad by 15 in a flushed graph. */
    int rows = n * 80 - (stream ? 200 : 0);
    sg_leaky(x, x, frames * channels, 0.2f);
    sg_conv(bands, y, x, frames - 6, channels, 4, 7, 1, 1, first - 6);
    if (!stream) memset(y + (frames - 6) * 4, 0, 15 * 4 * sizeof(float));
    sg_conv(bank, pcm, y + 63 * 4, rows, 4, 4, 16, 1, 1, rows);
    free(work);
    return 0;
}

int sg_vocode(const float *weights, const float *mel, int n, float *pcm) {
    return sg_graph(weights, mel, n, -1, pcm);
}

int sg_vocode_stream(const float *weights, const float *mel, int n, int left, float *pcm) {
    if (left < 0 || left > 8192) return -1;
    return sg_graph(weights, mel, n, left, pcm);
}
