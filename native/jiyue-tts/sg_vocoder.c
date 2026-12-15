/* MelGAN graph (network 4) for the five 7.9.486 Sogou voices.
 * The converter stores regular kernels as [group,tap,input,output] and
 * transposed kernels as [input,tap,output]. Channels in a group are contiguous.
 */
#include "sg_internal.h"

/* The Android and host builds use Clang or GCC. Unaligned four-float loads
 * allow a caller to place model and PCM buffers on ordinary float boundaries. */
typedef float SgVec4 __attribute__((vector_size(16), aligned(4), may_alias));

/* y += x @ w. All three row strides are measured in floats. Blocking across
 * four frames lets them reuse each vector of weights before it leaves a register. */
static void sg_accumulate(float *restrict y, const float *restrict x, const float *restrict w,
                          int rows, int inputs, int outputs, int ldy, int ldx, int ldw) {
    int t = 0;
    for (; t + 4 <= rows && outputs >= 8; t += 4) {
        for (int j = 0; j < outputs; j += 8) {
            SgVec4 *a = (SgVec4 *)(y + t * ldy + j);
            SgVec4 *b = (SgVec4 *)(y + (t + 1) * ldy + j);
            SgVec4 *c = (SgVec4 *)(y + (t + 2) * ldy + j);
            SgVec4 *d = (SgVec4 *)(y + (t + 3) * ldy + j);
            SgVec4 a0 = a[0], a1 = a[1], b0 = b[0], b1 = b[1];
            SgVec4 c0 = c[0], c1 = c[1], d0 = d[0], d1 = d[1];
            const float *src = x + t * ldx;
            for (int k = 0; k < inputs; ++k) {
                const SgVec4 *v = (const SgVec4 *)(w + k * ldw + j);
                a0 += v[0] * src[k];
                a1 += v[1] * src[k];
                b0 += v[0] * src[ldx + k];
                b1 += v[1] * src[ldx + k];
                c0 += v[0] * src[2 * ldx + k];
                c1 += v[1] * src[2 * ldx + k];
                d0 += v[0] * src[3 * ldx + k];
                d1 += v[1] * src[3 * ldx + k];
            }
            a[0] = a0; a[1] = a1;
            b[0] = b0; b[1] = b1;
            c[0] = c0; c[1] = c1;
            d[0] = d0; d[1] = d1;
        }
    }
    for (; t < rows; ++t) {
        for (int j = 0; j < outputs; j += 4) {
            SgVec4 *dst = (SgVec4 *)(y + t * ldy + j);
            SgVec4 acc = *dst;
            for (int k = 0; k < inputs; ++k) {
                acc += *(const SgVec4 *)(w + k * ldw + j) * x[t * ldx + k];
            }
            *dst = acc;
        }
    }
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

static void sg_conv(SgFilter filter, float *y, const float *x,
                    int rows, int inputs, int outputs, int kernel, int dilation, int groups) {
    const float *w = filter.weight;
    sg_bias(y, rows, outputs, filter.bias);
    /* The graph only uses a full convolution or two equal channel groups. */
    int ci = groups == 2 ? inputs / 2 : inputs;
    int co = groups == 2 ? outputs / 2 : outputs;
    for (int g = 0; g < groups; ++g) {
        for (int k = 0; k < kernel; ++k) {
            sg_accumulate(y + g * co, x + k * dilation * inputs + g * ci,
                          w, rows, ci, co, outputs, inputs, co);
            w += ci * co;
        }
    }
}

static int sg_upsample(SgFilter filter, float *y, const float *x,
                       int frames, int channels, int stride) {
    /* Kernel size is 2 * stride. Two overlapping projections implement the
     * entire transposed convolution without allocating expanded patches. */
    const float *w = filter.weight;
    int width = channels * stride;
    int rows = (frames + 1) * stride;
    sg_bias(y, rows, channels, filter.bias);
    for (int offset = 0; offset <= width; offset += width) {
        sg_accumulate(y + offset, x, w + offset, frames, channels * 2, width,
                      width, channels * 2, 2 * width);
    }
    return rows;
}

/* The caller owns the original (unclipped) output and supplies 320*n floats.
 * For streaming, use 27 history frames and 3 look-ahead frames at inner seams. */
int sg_vocode(const float *weights, const float *mel, int n, float *pcm) {
    if (!weights || !mel || !pcm || n <= 0 || n > 8192) return -1;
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
    int frames = n + 21;
    sg_conv(front, x, y, frames, 80, 256, 7, 1, 1);

    int channels = 256;
    for (int stage = 0; stage < 3; ++stage) {
        sg_leaky(x, x, frames * channels, 0.2f);
        channels /= 2;
        frames = sg_upsample(up[stage], y, x, frames, channels, stage == 2 ? 5 : 4);
        float *swap = x; x = y; y = swap;
        const int dilations[] = {16, 8, 4, 1};
        for (int block = 0; block < 4; ++block) {
            int dilation = dilations[block];
            int skip = (2 * dilation + 2) * channels;
            sg_leaky(y, x, frames * channels, 0.01f);
            frames -= 2 * dilation;
            sg_conv(blocks[stage][2 * block], tmp, y, frames, channels, channels, 3, dilation, 2);
            sg_leaky(tmp, tmp, frames * channels, 0.01f);
            frames -= 2;
            sg_conv(blocks[stage][2 * block + 1], y, tmp, frames, channels, channels, 3, 1, 2);
            for (int i = 0; i < frames * channels; ++i) y[i] += x[skip + i];
            swap = x; x = y; y = swap;
        }
    }

    /* Slice 63 frames from the 4-band output, then right-pad by 15 before
     * the synthesis filter bank. Each output row is four consecutive samples. */
    int rows = n * 80;
    sg_leaky(x, x, frames * channels, 0.2f);
    sg_conv(bands, y, x + 63 * channels, rows, channels, 4, 7, 1, 1);
    memset(y + rows * 4, 0, 15 * 4 * sizeof(float));
    sg_conv(bank, pcm, y, rows, 4, 4, 16, 1, 1);
    free(work);
    return 0;
}
