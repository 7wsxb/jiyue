#ifndef JIYUE_TX_FRONT_H
#define JIYUE_TX_FRONT_H
#include <stdint.h>

/* Normalized UTF-8 to 16000 or 22050 Hz graph IDs, including BOS, padding
 * and EOS. Returns the number of IDs, 0 for silence, -1 on unsupported
 * input/rate, or -2 to split a long clause. Capacity is in int elements. */
int tx_tokens_rate(const char *normalized, int *ids, int capacity, int sample_rate);
/* Only Mandarin syllable PADs carry word information. Lexical (0x1B) and
 * phrase (0x1D) edges never generate an audible space. */
enum { TX_INSIDE_WORD = 1, TX_WORD_END = 2, TX_REPAIR_COMMA = 72, TX_REPAIR_PAD = 0 };
/* Optional words has capacity bytes. Only the first returned count are used. */
int tx_tokens_words(const char *normalized, int *ids, int capacity, int sample_rate,
                    uint8_t *words);
/* Legacy entry point selects 16000 Hz. */
int tx_tokens(const char *normalized, int *ids, int capacity);

#endif
