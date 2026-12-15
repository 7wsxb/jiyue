#include "sg_internal.h"
#include "tx_model.h"
#define TX_LOADER
#include "tx_offsets.h"

/* The exported weights are finite IEEE half values. Do not require ARM FP16. */
static float expand_half(unsigned h) {
    unsigned exponent = (h >> 10) & 31, mantissa = h & 1023;
    if (!exponent) return (float)mantissa * ((h & 32768) ? -0x1p-24f : 0x1p-24f);
    uint32_t bits = ((h & 32768u) << 16) | ((exponent + 112) << 23) | (mantissa << 13);
    float f;
    memcpy(&f, &bits, sizeof(f));
    return f;
}

int tx_model_init(TxModel *model, const uint8_t *packed, size_t length, float *dst) {
    if (!model || !packed || !dst || length != TX_PACKED_BYTES) return -1;
    memset(model, 0, sizeof(*model));
    const uint8_t *src = packed;
    for (size_t i = 0; i < sizeof(tx_spans)/sizeof(tx_spans[0]); ++i) {
        unsigned index = tx_spans[i].index, n = tx_spans[i].nw, b = tx_spans[i].nb;
        TxWeights *layer = index < TX_ENCODER_LAYERS ? model->encoder + index :
                           model->decoder + (index - TX_ENCODER_LAYERS);
        layer->w = dst;
        if (tx_spans[i].half) {
            for (unsigned j = 0; j < n; ++j)
                dst[j] = expand_half(src[2*j] | ((unsigned)src[2*j+1] << 8));
            src += n*2;
        } else {
            memcpy(dst, src, n*4);
            src += n*4;
        }
        dst += n;
        if (b) {
            layer->b = dst;
            memcpy(dst, src, b*4);
            src += b*4;
            dst += b;
        }
    }
    return src == packed + length ? 0 : -1;
}
