/* AC-3 sound, see ac3.c */
#pragma once
typedef struct Ac3 Ac3;
/** Bytes one decoder needs; the memory has to be zero. Call it once before anything else: it also prepares the tables. */
int ac3Size(void);
/** After a jump: forgets the sound before. */
void ac3Restart(Ac3 *a);
/** The frame that starts at p: its length in bytes, 0 = none starts here. *rate = samples per second. Reads at most 8 bytes. */
int ac3Frame(const unsigned char *p, int size, int *rate);
/** Decodes one whole frame to 1536 samples with 16 bits, always left and right. Returns 0 when it was broken (then it is silent or incomplete). */
int ac3Decode(Ac3 *a, const unsigned char *p, int size, short *out);
