#ifndef JIYUE_TX_FRONT_H
#define JIYUE_TX_FRONT_H

/* Normalized UTF-8. Outputs 16 kHz graph IDs, including BOS, padding and EOS.
 * Returns the number of IDs, 0 for silence, -1 on unsupported input, or -2
 * when the caller should split a long clause. Capacity is in int elements. */
int tx_tokens(const char *normalized, int *ids, int capacity);

#endif
