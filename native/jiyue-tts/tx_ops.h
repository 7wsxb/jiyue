#ifndef TX_OPS_H
#define TX_OPS_H
#include <stdint.h>

/* VoiceAI. All tensors are contiguous and in row-major order.
 * The first four functions return 1 on success and 0 on invalid input. */

/* Supports in-place reversal. Signed axes are normalized into a set. */
int tx_flip(const float *x, float *out, const int *shape, int rank,
            const int *axes, int axis_count);

/* K maps [batch,n,9] to [batch,n,n], V (inverse=1) does the reverse.
 * Input and output must be separate. */
int tx_relative_embeddings(const float *x, float *out, int batch, int n, int inverse);

/* params [n,29], values [n], out [n]. */
int tx_inverse_spline(const float *params, const float *values, float *out, int n);

/* Duration noise [2,n]. The random sequence restarts for each utterance. */
int tx_encoder_noise(float *out, int n, float noise_w);

/* mean and log_scale [channels,n], log_duration [n]. Returns the frame count,
 * or 0 with *latent=NULL on failure. The caller frees *latent [channels,frames].
 * The optional durations array, when provided, must have room for n ints. */
int tx_path_attention(const float *mean, const float *log_scale, const float *log_duration,
                      int n, float speed, float length_scale, float noise_scale,
                      int max_frames, float **latent, int *durations, int channels);
/* Duration preflight and latent expansion are separate so corrected words can
 * be re-encoded without generating noise or allocating the first latent. */
int tx_frame_counts(const float *log_duration, int n, float speed, float length_scale,
                    int max_frames, int *durations);
int tx_path_frames(const float *mean, const float *log_scale, const int *durations,
                   int n, float noise_scale, int max_frames, float **latent, int channels);
#endif
