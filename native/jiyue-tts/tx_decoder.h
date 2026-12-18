#ifndef JIYUE_TX_DECODER_H
#define JIYUE_TX_DECODER_H

#include "tx_model.h"

/* flowdec: layers[260] in graph order, weights [tap, input, output].
 * latent is [channels, nframes]. PCM is mono float in [-1,1], 256 samples/frame.
 * An emitter consumes the samples before returning. Returning a nonzero code
 * stops decoding immediately and propagates that code to the caller. */
typedef int (*TxPcmEmitter)(void *user, const float *pcm, int count);
int tx_decode_stream(const TxModel *model, const float *latent, int nframes,
                     TxPcmEmitter emit, void *user);
/* Same streaming and cancellation contract, applying the plan from tx_prepare. */
int tx_decode_blended(const TxModel *model, const float *latent, int nframes,
                      const TxBlendPlan *plan, TxPcmEmitter emit, void *user);
int tx_decode(const TxModel *model, const float *latent, int nframes, float *pcm);

#endif
