#ifndef JIYUE_TX_MODEL_H
#define JIYUE_TX_MODEL_H
#include <stddef.h>
#include <stdint.h>
typedef struct { const float *w, *b; } TxWeights;
enum { TX_ENCODER_LAYERS = 407, TX_DECODER_LAYERS = 260,
       TX_CHANNELS_16K = 96, TX_CHANNELS_22K = 192, TX_MAX_TOKENS = 512,
       /* One repair at most per word of two or more Mandarin syllables. */
       TX_MAX_REPAIRS = TX_MAX_TOKENS / 8 };
/* Frame offsets in the unedited decoder output. The two adjacent PAD
 * regions are overlapped, discarding only the temporary comma in between. */
typedef struct { int start, overlap, comma; } TxBlend;
typedef struct { int count; TxBlend edits[TX_MAX_REPAIRS]; } TxBlendPlan;
typedef struct {
    int channels, sample_rate;
    TxWeights encoder[TX_ENCODER_LAYERS];
    TxWeights decoder[TX_DECODER_LAYERS];
} TxModel;
int tx_model_init(TxModel *model, const uint8_t *packed, size_t length, float *dst);
#endif
