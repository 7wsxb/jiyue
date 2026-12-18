#ifndef JIYUE_TX_ENCODER_H
#define JIYUE_TX_ENCODER_H
#include "tx_model.h"

/* Outputs [channels,n], [channels,n] and [n], in that order. */
int tx_encode(const TxModel *model, const int *ids, int n,
              float *mean, float *logs, float *duration);
/* Returns the untrimmed decoder frame count, 0 for invalid durations/input,
 * or -1 on encoder/allocation failure. The caller frees *latent. counts[n]
 * uses the original token indices and describes the final blended audio. */
int tx_prepare(const TxModel *model, const int *ids, int n, float speed,
               const uint8_t *words, int max_frames, float **latent,
               int *counts, TxBlendPlan *plan);
#endif
