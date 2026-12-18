#ifndef JIYUE_X40_FEATURES_H
#define JIYUE_X40_FEATURES_H

#include <stdint.h>

/* Inputs are normalized UTF-8. On success the caller owns [n,1009] bytes.
 * Returns 0 for silence, -1 for unsupported text, -2 when splitting is
 * needed, and -3 on allocation failure. */
int xf_labels_utf8(const char *text, uint8_t **binary);
/* Optional pauses is a zeroed byte per phone. Only weak group pauses are flagged. */
int xf_labels_paused(const char *text, uint8_t **binary, uint8_t *pauses);

/* The caller provides space for sum(counts[0..4]) rows of 11 floats. */
void xf_frame_features(const int *counts, float state_scale, float phone_scale, float *out);

#endif
