#ifndef JIYUE_TX_ENCODER_H
#define JIYUE_TX_ENCODER_H
#include "tx_model.h"

/* VoiceAI 16 kHz. Outputs [96,n], [96,n] and [n], in that order. */
int tx_encode(const TxWeights *layers, const int *ids, int n,
              float *mean, float *logs, float *duration);
#endif
