#ifndef X40_NETWORK_H
#define X40_NETWORK_H

#include <stddef.h>
#include <stdint.h>
#include "x40_offsets.h"

typedef struct {
    const uint8_t *payload;
    const float *stats;
    float scales[2];
    int cell_q;
} XfModel;

/* The caller validates JYX1, the external voice ID and CRC, and owns the
 * aligned payload for the full lifetime of the model. No destructor needed. */
int xf_model_init(XfModel *model, const uint8_t *payload, size_t bytes, int speaker_id);

/* Each invocation starts with zero recurrent state. The caller provides
 * binary [nphones,1009] and output [nphones,6] in Q8, or binary [nframes,898],
 * continuous [nframes,11] and normalized output [nframes,50] in Q7. */
int xf_duration(const XfModel *model, const uint8_t *binary, int nphones, int16_t *output);
int xf_acoustic(const XfModel *model, const uint8_t *binary, const float *continuous,
                int nframes, int16_t *output);
/* Use the duration rows directly. indices[t] selects one [1009] row per frame. */
int xf_acoustic_indexed(const XfModel *model, const uint8_t *phone_rows, int nphones,
                        const int *indices, const float *continuous, int nframes, int16_t *output);

#endif
