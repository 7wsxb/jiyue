#ifndef JIYUE_TX_MODEL_H
#define JIYUE_TX_MODEL_H
#include <stddef.h>
#include <stdint.h>
typedef struct { const float *w, *b; } TxWeights;
enum { TX_ENCODER_LAYERS = 407, TX_DECODER_LAYERS = 260 };
typedef struct {
    TxWeights encoder[TX_ENCODER_LAYERS];
    TxWeights decoder[TX_DECODER_LAYERS];
} TxModel;
int tx_model_init(TxModel *model, const uint8_t *packed, size_t length, float *dst);
#endif
