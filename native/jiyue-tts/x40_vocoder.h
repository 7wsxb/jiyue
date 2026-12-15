#ifndef X40_VOCODER_H
#define X40_VOCODER_H
#include "jiyue_tts.h"

/* Normalized Q7 frames, [n,50]. Statistics are two consecutive 50-float rows. */
int xf_stream(const int16_t *network, const float *stats, int n, float volume,
              JyPcm emit, void *ctx, int begin, int end);
#endif
