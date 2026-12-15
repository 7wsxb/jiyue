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
float tanhf(float);
float log1pf(float);
float ceilf(float);
#endif
#include "sg_offsets.h"
#define SG(w,g,l,t) ((w) + SG_OFFSET_##g##_##l##_##t)

#define SG_MAX_PHONES 192
int sg_decode(const float *, const float *, const float *, int, float, float **);
int sg_read_scalar(const unsigned char **cursor);
int sg_mandarin_word(const unsigned char **cursor, int *packed, int capacity, int *pause);
int sg_english_word(const unsigned char **cursor, int *packed, int capacity);
int sg_normalize(const char *, char *, int);
int sg_front(const char *, int *, int *, int *, int);
int sg_encode(const float *, const int *, const int *, const int *, int, float *, float *);
void sg_gru(const float *, const float *, const float *, const float *,
            const float *, int, int, int, int, float *, int);
int sg_vocode(const float *, const float *, int, float *);
#endif
