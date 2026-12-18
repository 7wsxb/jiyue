#ifndef JIYUE_TTS_H
#define JIYUE_TTS_H
#include <stdint.h>
#include <stddef.h>

#ifdef __cplusplus
extern "C" {
#endif
#define JY_API __attribute__((visibility("default")))
enum { JY_OK = 0, JY_STOPPED = 1, JY_INVALID = -1, JY_TEXT = -2, JY_MEMORY = -3 };
typedef struct JyModel JyModel;
/* The callback is synchronous. Return nonzero to cancel. The PCM pointer
 * expires on return. The half-open UTF-16 range covers the source segment. */
typedef int (*JyPcm)(void *, const int16_t *, int, int, int, int);

/* The caller can release the packed bytes after opening. A model may be
 * shared by concurrent utterances, and must outlive all of them. */
JY_API JyModel *jy_open(int voice_id, const void *bytes, size_t length);
JY_API int jy_sample_rate(const JyModel *model);
JY_API void jy_close(JyModel *model);
JY_API int jy_synthesize(const JyModel *model, const char *utf8, float speed, float volume,
                         JyPcm callback, void *context);
/* Optional hints indexed by source UTF-16 offset, before each character.
 * Each engine maps the hints to its own labels and predicts the timing. */
enum { JY_PHRASE = 1, JY_WORD = 2 };
JY_API int jy_synthesize_phrased(const JyModel *model, const char *utf8, float speed, float volume,
                                const uint8_t *before, size_t length, JyPcm callback, void *context);
#ifdef __cplusplus
}
#endif
#endif
