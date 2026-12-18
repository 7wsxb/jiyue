#ifndef SG_INTERNAL_H
#define SG_INTERNAL_H

#include <stddef.h>
#include <stdint.h>
#if __STDC_HOSTED__
#include <math.h>
#include <stdlib.h>
#include <string.h>
#else
void *malloc(size_t);
void *calloc(size_t, size_t);
void free(void *);
void *memcpy(void *, const void *, size_t);
void *memset(void *, int, size_t);
float expf(float);
float sqrtf(float);
double sqrt(double);
double log(double);
float ceilf(float);
#endif
#include "sg_offsets.h"
#define SG(w,g,l,t) ((w) + SG_OFFSET_##g##_##l##_##t)

#define SG_MAX_PHONES 192
/* Private markers in the normalized copy only. A lexical edge carries no
 * silence of its own. Keep an explicit source space distinct from phrasing. */
enum { SG_WORD_BOUNDARY_MARKER = 0x1b, SG_EXPLICIT_PAUSE_MARKER = 0x1c,
       SG_GROUP_PAUSE_MARKER = 0x1d, SG_GROUP_PAUSE_STRENGTH = 4 };
/* Unscaled 10 ms phone lengths, including final padding. Two frames per mel row. */
int sg_frame_counts(const float *duration, int n, int *counts);
/* Convert these lengths in place to output mel rows using sg_decode's row count. */
void sg_mel_counts(int *counts, int n, int rows, float speed);
int sg_decode(const float *, const float *, const float *, int, float, float **);
int sg_read_scalar(const unsigned char **cursor);
static inline int sg_is_han(int c) {
    return c == 0x3007 || (c >= 0x3400 && c <= 0x9fff) ||
           (c >= 0xf900 && c <= 0xfaff) || (c >= 0x20000 && c <= 0x323af);
}
/* Only the current run of Han characters can supply lexical boundaries.
 * Direct users of the native API can also provide just phrase hints. */
static inline int sg_has_word_hints(const unsigned char *p) {
    while (*p) {
        int c = sg_read_scalar(&p);
        if (c == SG_WORD_BOUNDARY_MARKER) return 1;
        if (!sg_is_han(c) && c != SG_GROUP_PAUSE_MARKER) break;
    }
    return 0;
}
const unsigned char *sg_word_end(const unsigned char *cursor);
int sg_mandarin_word(const unsigned char **cursor, int *packed, int capacity, int *pause);
int sg_english_word(const unsigned char **cursor, int *packed, int capacity);
int sg_normalize(const char *, char *, int);
int sg_normalize_durian(const char *, char *, int);
int sg_front(const char *, int *, int *, int *, int);
int sg_join_labels(const int *phones, int labels);
/* Optional pauses is a zeroed byte per phone. Only weak group pauses are flagged. */
int sg_front_paused(const char *text, int *phones, int *tones, int *languages,
                    int capacity, uint8_t *pauses);
int sg_encode(const float *, const int *, const int *, const int *, int, float *, float *);
/* Evalite uses fused multiply-add for the float matrix kernels. On targets
 * without hardware FMA, keep the full product until the float32 store. */
static inline float sg_mac(float a, float b, float sum) {
#if defined(__ARM_FEATURE_FMA) || defined(__FMA__)
    return __builtin_fmaf(a, b, sum);
#else
    return (float)((double)a * b + sum);
#endif
}
void sg_linear(const float *x, int in, float *y, int out, const float *bias, const float *w);
float sg_sigmoid(float x);
void sg_gru_step(const float *input, const float *recurrent, const float *bias,
                 int hidden, float *state, float *out);
int sg_vocode(const float *, const float *, int, float *);
/* Stream a window beginning at mel frame left. Supply 30 frames of history at
 * inner seams and end on a 10-frame boundary or the utterance end. Writes
 * max(0, 320*n - 800) raw samples, before the first-order output filter. */
int sg_vocode_stream(const float *weights, const float *mel, int n, int left, float *pcm);
#endif
