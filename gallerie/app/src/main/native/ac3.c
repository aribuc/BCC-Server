/*
 * AC-3 sound (Dolby Digital), as found in many films. Many phones have no decoder for it. One frame goes in, 1536 samples
 * for left and right come out; the other channels are mixed into these two, without the one for the bass.
 *
 * Written after the standard ATSC A/52. No libc, no imports. Compared with ffmpeg by the tests.
 * Not in here: E-AC-3 (bitstream version 16).
 */
#include "ac3.h"
typedef unsigned char u8;
typedef unsigned short u16;
typedef short i16;
typedef unsigned int u32;

static inline int least(int a, int b) { return a < b ? a : b; }
static inline int most(int a, int b) { return a > b ? a : b; }

#define BINS 256
#define BANDS 50
/** the channel all others share for high frequencies, and the one for the bass */
#define CPL 5
#define LFE 6

struct Ac3 {
  const u8 *p; int pos, end, bad;                           /* the frame in bits; bad = read past the end or nonsense */
  int rate, mode, channels, bass;                           /* rate: 0 = 48000, 1 = 44100, 2 = 32000 */
  float centre, surround;
  /* what stays from block to block */
  int coupled, inCpl[5], phase, cplFrom, cplTo, cplBands, cplBand[18];
  float cplGain[5][18], gain[2];
  u8 flip[18];
  int remat[4], to[7];                                      /* to = number of coefficients of a channel */
  u8 exp[7][BINS];
  int slow, fast, slowGain, knee, floor, coarse, fine[7], fastGain[7], fastLeak, slowLeak;
  struct { int on, n; u8 at[8], len[8], by[8]; } delta[7];
  /* of this block */
  u8 bap[7][BINS];
  float c[5][BINS], shared[BINS];
  int group1[3], group2[3], group4[2], left1, left2, left4;
  u32 random;
  float before[5][256];                                     /* second half of the block before */
};

/* ------------------------------------------------------------------ tables of the standard */
static const u16 kbit[19] = { 32,40,48,56,64,80,96,112,128,160,192,224,256,320,384,448,512,576,640 };
static const u8 bandFrom[BANDS + 1] = { 0,1,2,3,4,5,6,7,8,9,10,11,12,13,14,15,16,17,18,19,20,21,22,23,24,25,26,27,28,31,34,37,40,43,46,49,55,61,67,73,79,85,97,109,121,133,157,181,205,229,253 };
static const u8 bits[64] = { 0,1,1,1,1,1,2,2,3,3,3,4,4,5,5,6,6,6,6,7,7,7,7,8,8,8,8,9,9,9,9,10,10,10,10,11,11,11,11,12,12,12,12,13,13,13,13,14,14,14,14,14,14,14,14,15,15,15,15,15,15,15,15,15 };
/** the quietest sound that can be heard, for each rate */
static const u16 hear[3][BANDS] = {
  { 0x4d0,0x4d0,0x440,0x400,0x3e0,0x3c0,0x3b0,0x3b0,0x3a0,0x3a0,0x3a0,0x3a0,0x3a0,0x390,0x390,0x390,0x380,0x380,0x370,0x370,0x360,0x360,0x350,0x350,0x340,
    0x340,0x330,0x320,0x310,0x300,0x2f0,0x2f0,0x2f0,0x2f0,0x300,0x310,0x340,0x390,0x3e0,0x420,0x460,0x490,0x4a0,0x460,0x440,0x440,0x520,0x800,0x840,0x840 },
  { 0x4f0,0x4f0,0x460,0x410,0x3e0,0x3d0,0x3c0,0x3b0,0x3b0,0x3a0,0x3a0,0x3a0,0x3a0,0x3a0,0x390,0x390,0x390,0x380,0x380,0x380,0x370,0x370,0x360,0x360,0x350,
    0x350,0x340,0x340,0x320,0x310,0x300,0x2f0,0x2f0,0x2f0,0x2f0,0x300,0x320,0x350,0x390,0x3e0,0x420,0x450,0x4a0,0x490,0x460,0x440,0x480,0x630,0x840,0x840 },
  { 0x580,0x580,0x4b0,0x450,0x420,0x3f0,0x3e0,0x3d0,0x3c0,0x3b0,0x3b0,0x3b0,0x3a0,0x3a0,0x3a0,0x3a0,0x3a0,0x3a0,0x3a0,0x3a0,0x390,0x390,0x390,0x390,0x380,
    0x380,0x380,0x370,0x360,0x350,0x340,0x330,0x320,0x310,0x300,0x2f0,0x2f0,0x2f0,0x300,0x310,0x330,0x350,0x3c0,0x410,0x470,0x4a0,0x460,0x440,0x450,0x4e0 } };
/** Two sounds together are so much louder than the louder one: about 64 * log2(1 + 2^(-i/32)), but exactly as the standard rounds it. */
static const u8 together[256] = { 64,63,62,61,60,59,58,57,56,55,54,53,52,52,51,50,49,48,47,47,46,45,44,44,43,42,41,41,40,39,38,38,37,36,36,35,35,34,33,33,32,32,31,30,30,29,29,28,28,27,27,26,26,25,25,24,24,23,
  23,22,22,21,21,21,20,20,19,19,19,18,18,18,17,17,17,16,16,16,15,15,15,14,14,14,13,13,13,13,12,12,12,12,11,11,11,11,10,10,10,10,10,9,9,9,9,9,8,8,8,8,8,8,7,7,7,7,7,7,6,6,6,6,6,
  6,6,6,5,5,5,5,5,5,5,5,4,4,4,4,4,4,4,4,4,4,4,3,3,3,3,3,3,3,3,3,3,3,3,3,3,2,2,2,2,2,2,2,2,2,2,2,2,2,2,2,2,2,2,2,1,1,1,1,1,1,1,1,1,1,1,1,1,1,1,1,1,1,1,1,1,1,1,1,1,1,1,1,1,1,1,1 };

static u8 bandOf[BINS];
static float window[256], small[25], cos1[128], sin1[128], cos2[64], sin2[64], turnR[64], turnI[64];
static int ready;

static double root(double x) { double r = x > 1 ? x : 1; for (int i = 0; i < 60; i++) r = (r + x / r) / 2; return r; }
/** Good to the last digit for the angles used here. */
static double cosine(double x) {
  const double pi = 3.14159265358979323846;
  while (x > pi) x -= 2 * pi;
  while (x < -pi) x += 2 * pi;
  double sum = 1, t = 1;
  for (int i = 1; i < 16; i++) { t *= -x * x / ((2 * i - 1) * (2 * i)); sum += t; }
  return sum;
}
static double sine(double x) { return cosine(x - 3.14159265358979323846 / 2); }
static double bessel(double x) {
  double sum = 1, t = 1;
  for (int i = 1; i < 60; i++) { t *= (x / 2 / i) * (x / 2 / i); sum += t; }
  return sum;
}
static void tables(void) {
  const double pi = 3.14159265358979323846;
  if (ready) return;
  for (int b = 0; b < BANDS; b++) for (int i = bandFrom[b]; i < bandFrom[b + 1]; i++) bandOf[i] = b;
  double sum = 0, all = 0;
  for (int pass = 0; pass < 2; pass++) for (int i = 0; i <= 256; i++) {
    double x = 2.0 * i / 256 - 1, k = bessel(5 * pi * root(1 - x * x));
    if (!pass) all += k; else if (i < 256) { sum += k; window[i] = root(sum / all); }
  }
  double v = 1;
  for (int i = 0; i < 25; i++, v /= 2) small[i] = v;
  for (int i = 0; i < 128; i++) { double w = 2 * pi * (8 * i + 1) / 4096; cos1[i] = -cosine(w); sin1[i] = -sine(w); }
  for (int i = 0; i < 64; i++) { double w = 2 * pi * (8 * i + 1) / 2048; cos2[i] = -cosine(w); sin2[i] = -sine(w); }
  for (int i = 0; i < 64; i++) { turnR[i] = cosine(2 * pi * i / 128); turnI[i] = sine(2 * pi * i / 128); }
  ready = 1;
}

/* ------------------------------------------------------------------ bits */
static inline u32 get(Ac3 *a, int n) {
  if (a->pos + n > a->end) { a->bad = 1; a->pos = a->end; return 0; }
  u32 v = 0;
  for (int i = a->pos >> 3, k = 0; k < 4; k++, i++) v = v << 8 | (i < a->end >> 3 ? a->p[i] : 0);
  v = v << (a->pos & 7) >> (32 - n);                        /* n is 1 to 16 */
  a->pos += n;
  return v;
}
static inline int one(Ac3 *a) { return get(a, 1); }

/* ------------------------------------------------------------------ exponents: how far each coefficient is shifted to the right */
/** Groups of three differences; `each` = so many coefficients have the same one. */
static void exponents(Ac3 *a, int ch, int from, int to, int first, int each) {
  int e = first;
  for (int i = from; i < to;) {
    int g = get(a, 7), d[3] = { g / 25, g % 25 / 5, g % 5 };
    if (g > 124) a->bad = 1;
    for (int k = 0; k < 3; k++) {
      e += d[k] - 2;
      if (e < 0 || e > 24) { a->bad = 1; e = e < 0 ? 0 : 24; }
      for (int n = 0; n < each; n++, i++) if (i < BINS) a->exp[ch][i] = e;
    }
  }
}

/* ------------------------------------------------------------------ how many bits each coefficient has: both sides calculate it from the exponents */
static inline int low(int was, int here, int next, int band) {
  if (band < 20) return here + 256 == next ? (band < 7 ? 384 : 320) : here > next ? most(0, was - 64) : was;
  return most(0, was - 128);
}
static void allocate(Ac3 *a, int ch, int from, int to) {
  int loud[BANDS + 1], mask[BANDS], shift = ((((a->coarse - 15) << 4) + a->fine[ch]) << 2);
  u8 *bap = a->bap[ch];
  const u8 *e = a->exp[ch];
  if (shift == -960) { __builtin_memset(bap, 0, BINS); return; }     /* nothing at all */
  int first = bandOf[from], last = bandOf[to - 1] + 1;
  for (int b = first; b < last; b++) {
    int i = most(from, bandFrom[b]), end = least(to, bandFrom[b + 1]), l = 3072 - (e[i] << 7);
    for (i++; i < end; i++) {
      int p = 3072 - (e[i] << 7), d = l - p;
      l = (d >= 0 ? l : p) + together[least(255, (d < 0 ? -d : d) >> 1)];
    }
    loud[b] = l;
  }
  loud[last] = 0;
  int fast, slow, lowest = 0, b = first, gain = a->fastGain[ch];
  if (ch == CPL) { fast = a->fastLeak; slow = a->slowLeak; }
  else {
    int lfe = ch == LFE;
    fast = slow = 0;
    lowest = low(0, loud[0], loud[1], 0);
    mask[0] = loud[0] - gain - lowest;
    lowest = low(lowest, loud[1], loud[2], 1);
    mask[1] = loud[1] - gain - lowest;
    int begin = 7;
    for (b = 2; b < 7; b++) {
      int end = lfe && b == 6;                              /* the last band of the bass has no next one */
      if (!end) lowest = low(lowest, loud[b], loud[b + 1], b);
      fast = loud[b] - gain; slow = loud[b] - a->slowGain;
      mask[b] = fast - lowest;
      if (!end && loud[b] <= loud[b + 1]) { begin = b + 1; break; }
    }
    for (b = begin; b < least(last, 22); b++) {
      if (!(lfe && b == 6)) lowest = low(lowest, loud[b], loud[b + 1], b);
      fast = most(fast - a->fast, loud[b] - gain);
      slow = most(slow - a->slow, loud[b] - a->slowGain);
      mask[b] = most(fast - lowest, slow);
    }
  }
  for (; b < last; b++) {
    fast = most(fast - a->fast, loud[b] - gain);
    slow = most(slow - a->slow, loud[b] - a->slowGain);
    mask[b] = most(fast, slow);
  }
  for (b = first; b < last; b++) {
    if (loud[b] < a->knee) mask[b] += (a->knee - loud[b]) >> 2;
    mask[b] = most(mask[b], hear[a->rate][b]);
  }
  if (a->delta[ch].on) for (int s = 0, at = first; s < a->delta[ch].n; s++) {
    int by = a->delta[ch].by[s];
    at += a->delta[ch].at[s];
    for (int n = a->delta[ch].len[s]; n > 0; n--, at++) if (at < last) mask[at] += (by >= 4 ? by - 3 : by - 4) * 128;
  }
  __builtin_memset(bap, 0, BINS);
  for (b = first; b < last; b++) {
    int m = most(0, mask[b] - shift - a->floor) & 0x1fe0;
    m += a->floor;
    for (int i = most(from, bandFrom[b]); i < least(to, bandFrom[b + 1]); i++) bap[i] = bits[most(0, least(63, (3072 - (e[i] << 7) - m) >> 5))];
  }
}

/* ------------------------------------------------------------------ the coefficients themselves */
static inline float noise(Ac3 *a) {
  a->random = a->random * 1664525u + 1013904223u;
  return (int)a->random * (0.70710678f / 2147483648.0f);
}
/** Next number from -1 to 1; the small ones are written down in groups of two or three. */
static inline float number(Ac3 *a, int bap) {
  static const u8 width[16] = { 0,0,0,3,0,4,5,6,7,8,9,10,11,12,14,16 };
  int v;
  switch (bap) {
    case 1:
      if (!a->left1) { v = get(a, 5); if (v > 26) { a->bad = 1; v = 13; } a->group1[2] = v / 9; a->group1[1] = v % 9 / 3; a->group1[0] = v % 3; a->left1 = 3; }
      return (a->group1[--a->left1] - 1) * (2.0f / 3);
    case 2:
      if (!a->left2) { v = get(a, 7); if (v > 124) { a->bad = 1; v = 62; } a->group2[2] = v / 25; a->group2[1] = v % 25 / 5; a->group2[0] = v % 5; a->left2 = 3; }
      return (a->group2[--a->left2] - 2) * (2.0f / 5);
    case 3: v = get(a, 3); if (v > 6) { a->bad = 1; v = 3; } return (v - 3) * (2.0f / 7);
    case 4:
      if (!a->left4) { v = get(a, 7); if (v > 120) { a->bad = 1; v = 60; } a->group4[1] = v / 11; a->group4[0] = v % 11; a->left4 = 2; }
      return (a->group4[--a->left4] - 5) * (2.0f / 11);
    case 5: v = get(a, 4); if (v > 14) { a->bad = 1; v = 7; } return (v - 7) * (2.0f / 15);
    default: { int n = width[bap]; v = get(a, n); return (float)((int)((u32)v << (32 - n)) * (1.0 / 2147483648.0)); }
  }
}

/* ------------------------------------------------------------------ from frequencies to sound */
/** Complex transform of n = 128 or 64 values, positive direction, without scaling. */
static void fourier(float *re, float *im, int n) {
  for (int i = 1, j = 0; i < n; i++) {
    int bit = n >> 1;
    for (; j & bit; bit >>= 1) j ^= bit;
    j |= bit;
    if (i < j) { float t = re[i]; re[i] = re[j]; re[j] = t; t = im[i]; im[i] = im[j]; im[j] = t; }
  }
  for (int half = 1; half < n; half <<= 1) {
    int step = 64 / half;
    for (int k = 0; k < half; k++) {
      float wr = turnR[k * step], wi = turnI[k * step];
      for (int i = k; i < n; i += 2 * half) {
        float r = re[i + half] * wr - im[i + half] * wi, m = re[i + half] * wi + im[i + half] * wr;
        re[i + half] = re[i] - r; im[i + half] = im[i] - m; re[i] += r; im[i] += m;
      }
    }
  }
}
/** The steps before and after it; the coefficients are x[0], x[step], … */
static void inverse(const float *x, int step, int n, const float *cs, const float *sn, float *yr, float *yi) {
  float re[128], im[128];
  for (int k = 0; k < n; k++) {
    float a = x[(2 * n - 2 * k - 1) * step], b = x[2 * k * step];
    re[k] = a * cs[k] - b * sn[k]; im[k] = b * cs[k] + a * sn[k];
  }
  fourier(re, im, n);
  for (int k = 0; k < n; k++) { yr[k] = re[k] * cs[k] - im[k] * sn[k]; yi[k] = re[k] * sn[k] + im[k] * cs[k]; }
}
/** 256 coefficients -> 256 samples; `before` is the part that overlaps with the next block. */
static void sound(const float *x, int shortOnes, float *before, float *out) {
  float r1[128], i1[128], r2[64], i2[64], next[256];
  const float *w = window;
  if (!shortOnes) {
    inverse(x, 1, 128, cos1, sin1, r1, i1);
    for (int n = 0; n < 64; n++) {
      out[2 * n] = -i1[64 + n] * w[2 * n];                   out[2 * n + 1] = r1[63 - n] * w[2 * n + 1];
      out[128 + 2 * n] = -r1[n] * w[128 + 2 * n];            out[129 + 2 * n] = i1[127 - n] * w[129 + 2 * n];
      next[2 * n] = -r1[64 + n] * w[255 - 2 * n];            next[2 * n + 1] = i1[63 - n] * w[254 - 2 * n];
      next[128 + 2 * n] = i1[n] * w[127 - 2 * n];            next[129 + 2 * n] = -r1[127 - n] * w[126 - 2 * n];
    }
  } else {
    inverse(x, 2, 64, cos2, sin2, r1, i1);
    inverse(x + 1, 2, 64, cos2, sin2, r2, i2);
    for (int n = 0; n < 64; n++) {
      out[2 * n] = -i1[n] * w[2 * n];                        out[2 * n + 1] = r1[63 - n] * w[2 * n + 1];
      out[128 + 2 * n] = -r1[n] * w[128 + 2 * n];            out[129 + 2 * n] = i1[63 - n] * w[129 + 2 * n];
      next[2 * n] = -r2[n] * w[255 - 2 * n];                 next[2 * n + 1] = i2[63 - n] * w[254 - 2 * n];
      next[128 + 2 * n] = i2[n] * w[127 - 2 * n];            next[129 + 2 * n] = -r2[63 - n] * w[126 - 2 * n];
    }
  }
  for (int n = 0; n < 256; n++) { out[n] = 2 * (out[n] + before[n]); before[n] = next[n]; }
}

/* ------------------------------------------------------------------ one block: 256 samples of every channel */
static float loudness(int v) {
  float g = (32 + (v & 31)) / 32.0f;
  int x = v >> 5;
  if (x > 3) x -= 8;
  for (; x < 0; x++) g /= 2;
  for (; x > 0; x--) g *= 2;
  return g;
}

static void block(Ac3 *a, int number_, float pcm[5][256]) {
  int n = a->channels, shortOnes[5], dither[5], plan[7] = { 0 }, stereo = a->mode == 2, first = !number_;
  for (int c = 0; c < n; c++) shortOnes[c] = one(a);
  for (int c = 0; c < n; c++) dither[c] = one(a);
  for (int c = 0; c < (a->mode ? 1 : 2); c++) if (one(a)) a->gain[c] = loudness(get(a, 8)); else if (first) a->gain[c] = 1;
  if (a->mode) a->gain[1] = a->gain[0];

  /* high frequencies several channels share */
  if (one(a)) {
    a->coupled = one(a);
    for (int c = 0; c < 5; c++) a->inCpl[c] = 0;
    a->phase = 0;
    if (a->coupled) {
      if (a->mode < 2) { a->bad = 1; return; }
      for (int c = 0; c < n; c++) a->inCpl[c] = one(a);
      if (stereo) a->phase = one(a);
      int from = get(a, 4), to = get(a, 4) + 3;
      if (to <= from) { a->bad = 1; return; }
      a->cplFrom = 37 + 12 * from; a->cplTo = 37 + 12 * to; a->cplBands = 1;
      a->cplBand[0] = 0;
      for (int k = 1; k < to - from; k++) a->cplBand[k] = one(a) ? a->cplBands - 1 : a->cplBands++;
    }
  } else if (first) { a->bad = 1; return; }
  if (a->coupled) {
    int fresh = 0;
    for (int c = 0; c < n; c++) if (a->inCpl[c]) {
      if (one(a)) {
        int all = 3 * get(a, 2);
        fresh = 1;
        for (int b = 0; b < a->cplBands; b++) {
          int e = get(a, 4), m = get(a, 4);
          float g = e == 15 ? m / 16.0f : (m + 16) / 32.0f;
          for (int k = e + all; k > 0; k--) g /= 2;
          a->cplGain[c][b] = g * 8;
        }
      } else if (first) { a->bad = 1; return; }
    }
    if (stereo && a->phase && fresh) for (int b = 0; b < a->cplBands; b++) a->flip[b] = one(a);
  }
  if (stereo) {
    if (one(a)) for (int b = 0; b < (!a->coupled || a->cplFrom > 61 ? 4 : a->cplFrom > 37 ? 3 : 2); b++) a->remat[b] = one(a);
    else if (first) { a->bad = 1; return; }
  }

  /* exponents */
  if (a->coupled) plan[CPL] = get(a, 2);
  for (int c = 0; c < n; c++) plan[c] = get(a, 2);
  if (a->bass) plan[LFE] = one(a);
  if (first) for (int c = 0; c < 7; c++) if (!plan[c] && (c < n || (c == CPL && a->coupled) || (c == LFE && a->bass))) { a->bad = 1; return; }
  for (int c = 0; c < n; c++) if (plan[c]) {
    if (a->inCpl[c]) a->to[c] = a->cplFrom;
    else { int w = get(a, 6); if (w > 60) { a->bad = 1; return; } a->to[c] = 3 * (w + 12) + 37; }
  }
  if (a->coupled && plan[CPL]) {
    int base = get(a, 4) << 1;
    exponents(a, CPL, a->cplFrom, a->cplTo, base, 1 << (plan[CPL] - 1));
    a->to[CPL] = a->cplTo;
  }
  for (int c = 0; c < n; c++) if (plan[c]) {
    int each = 1 << (plan[c] - 1), e = get(a, 4), groups = (a->to[c] - 1 + 3 * (each - 1)) / (3 * each);
    a->exp[c][0] = e;
    exponents(a, c, 1, 1 + groups * 3 * each, e, each);
    a->pos += 2;                                            /* a hint for decoders with few digits */
  }
  if (plan[LFE]) { int e = get(a, 4); a->exp[LFE][0] = e; exponents(a, LFE, 1, 7, e, 1); a->to[LFE] = 7; }
  for (int c = 0; c < n; c++) if (a->inCpl[c] && a->to[c] > a->cplFrom) a->to[c] = a->cplFrom;

  /* how the bits are shared out */
  if (one(a)) {
    static const u8 slow[4] = { 0x0f, 0x11, 0x13, 0x15 }, fast[4] = { 0x3f, 0x53, 0x67, 0x7b };
    static const u16 gain[4] = { 0x540, 0x4d8, 0x478, 0x410 }, knee[4] = { 0, 0x700, 0x900, 0xb00 };
    static const i16 floor[8] = { 0x2f0, 0x2b0, 0x270, 0x230, 0x1f0, 0x170, 0x0f0, -2048 };
    a->slow = slow[get(a, 2)]; a->fast = fast[get(a, 2)]; a->slowGain = gain[get(a, 2)]; a->knee = knee[get(a, 2)]; a->floor = floor[get(a, 3)];
  } else if (first) { a->bad = 1; return; }
  if (one(a)) {
    a->coarse = get(a, 6);
    if (a->coupled) { a->fine[CPL] = get(a, 4); a->fastGain[CPL] = (get(a, 3) + 1) << 7; }
    for (int c = 0; c < n; c++) { a->fine[c] = get(a, 4); a->fastGain[c] = (get(a, 3) + 1) << 7; }
    if (a->bass) { a->fine[LFE] = get(a, 4); a->fastGain[LFE] = (get(a, 3) + 1) << 7; }
  } else if (first) { a->bad = 1; return; }
  if (a->coupled) {
    if (one(a)) { a->fastLeak = (get(a, 3) << 8) + 768; a->slowLeak = (get(a, 3) << 8) + 768; }
    else if (first) { a->bad = 1; return; }
  }
  if (first) for (int c = 0; c < 7; c++) a->delta[c].on = 0;
  if (one(a)) {
    int what[7] = { 0 };
    if (a->coupled) what[CPL] = get(a, 2);
    for (int c = 0; c < n; c++) what[c] = get(a, 2);
    for (int k = -1; k < n; k++) {
      int c = k < 0 ? CPL : k;
      if (what[c] == 2) a->delta[c].on = 0;
      if (what[c] == 3) { a->bad = 1; return; }
      if (what[c] != 1) continue;
      a->delta[c].on = 1;
      a->delta[c].n = get(a, 3) + 1;
      for (int s = 0; s < a->delta[c].n; s++) { a->delta[c].at[s] = get(a, 5); a->delta[c].len[s] = get(a, 4); a->delta[c].by[s] = get(a, 3); }
    }
  }
  if (one(a)) a->pos += 8 * get(a, 9);                      /* filled up */
  if (a->bad || a->pos > a->end) { a->bad = 1; return; }

  /* coefficients */
  a->left1 = a->left2 = a->left4 = 0;
  for (int c = 0; c < n; c++) allocate(a, c, 0, a->to[c]);
  if (a->coupled) allocate(a, CPL, a->cplFrom, a->cplTo);
  if (a->bass) allocate(a, LFE, 0, 7);
  __builtin_memset(a->c, 0, sizeof a->c);
  for (int c = 0, done = 0; c < n; c++) {
    for (int i = 0; i < a->to[c]; i++) {
      int b = a->bap[c][i];
      a->c[c][i] = (b ? number(a, b) : dither[c] ? noise(a) : 0) * small[a->exp[c][i]];
    }
    if (!a->inCpl[c]) continue;
    if (!done) { for (int i = a->cplFrom; i < a->cplTo; i++) a->shared[i] = a->bap[CPL][i] ? number(a, a->bap[CPL][i]) : 0; done = 1; }
    for (int i = a->cplFrom; i < a->cplTo; i++) {
      int b = a->cplBand[(i - a->cplFrom) / 12];
      float v = (a->bap[CPL][i] ? a->shared[i] : dither[c] ? noise(a) : 0) * small[a->exp[CPL][i]] * a->cplGain[c][b];
      a->c[c][i] = c == 1 && a->phase && a->flip[b] ? -v : v;
    }
  }
  if (a->bass) for (int i = 0; i < 7; i++) if (a->bap[LFE][i]) (void)number(a, a->bap[LFE][i]);

  /* sum and difference instead of left and right */
  if (stereo) {
    static const u8 from[5] = { 13, 25, 37, 61, 253 };
    int end = least(a->to[0], a->to[1]);
    for (int b = 0; b < 4; b++) if (a->remat[b]) for (int i = from[b]; i < least(from[b + 1], end); i++) {
      float l = a->c[0][i], r = a->c[1][i];
      a->c[0][i] = l + r; a->c[1][i] = l - r;
    }
  }
  for (int c = 0; c < n; c++) {
    float g = a->gain[c && !a->mode];
    if (g != 1) for (int i = 0; i < 253; i++) a->c[c][i] *= g;
    sound(a->c[c], shortOnes[c], a->before[c], pcm[c]);
  }
}

/* ------------------------------------------------------------------ frames */
int ac3Size(void) { tables(); return sizeof(Ac3); }
void ac3Restart(Ac3 *a) { __builtin_memset(a->before, 0, sizeof a->before); }

int ac3Frame(const u8 *p, int size, int *rate) {
  static const int rates[3] = { 48000, 44100, 32000 };
  if (size < 8 || p[0] != 0x0b || p[1] != 0x77) return 0;
  int r = p[4] >> 6, code = p[4] & 63, version = p[5] >> 3;
  if (r == 3 || code > 37 || version > 10) return 0;
  int k = kbit[code >> 1];
  *rate = rates[r] >> (version > 8 ? version - 8 : 0);
  return 2 * (r == 0 ? 2 * k : r == 1 ? 320 * k / 147 + (code & 1) : 3 * k);
}

/** The sum over the whole frame has to be zero. */
static int whole(const u8 *p, int size) {
  u32 sum = 0;
  for (int i = 2; i < size; i++) { sum ^= p[i] << 8; for (int k = 0; k < 8; k++) sum = sum & 0x8000 ? sum << 1 ^ 0x18005 : sum << 1; }
  return !(sum & 0xffff);
}

/** Left and right from all channels. The order is left, centre, right, back left, back right. */
static void mix(const Ac3 *a, float pcm[5][256], float *l, float *r) {
  int m = a->mode, centre = m == 1 || (m & 1 && m > 1), front = m == 0 || m == 2 || m == 4 || m == 6 ? 2 : m == 1 ? 1 : 3, back = m >= 4 ? (m & 2 ? 2 : 1) : 0;
  if (m == 1) { for (int i = 0; i < 256; i++) l[i] = r[i] = pcm[0][i]; return; }
  float c = centre ? a->centre : 0, s = back == 1 ? a->surround * 0.70710678f : back ? a->surround : 0, all = 1 / (1 + 0.7f * c + 0.5f * s);
  const float *L = pcm[0], *R = pcm[front - 1], *C = pcm[1], *SL = pcm[front], *SR = pcm[front + back - 1];
  for (int i = 0; i < 256; i++) {
    float mid = centre ? c * C[i] : 0;
    l[i] = (L[i] + mid + (back ? s * SL[i] : 0)) * all;
    r[i] = (R[i] + mid + (back ? s * SR[i] : 0)) * all;
  }
}

#ifndef AC3_TEST
#define tap(a, pcm, l, r)
#endif

int ac3Decode(Ac3 *a, const u8 *p, int size, i16 *out) {
  static const float centres[4] = { 0.70710678f, 0.59460356f, 0.5f, 0.59460356f }, backs[4] = { 0.70710678f, 0.5f, 0, 0.5f };
  static const u8 count[8] = { 2, 1, 2, 3, 3, 4, 4, 5 };
  int rate, length = ac3Frame(p, size, &rate);
  __builtin_memset(out, 0, 1536 * 2 * sizeof *out);
  if (!length || length > size) return 0;
#ifndef AC3_ANY                                            /* the test with random data wants to get past here */
  if (!whole(p, length)) { ac3Restart(a); return 0; }
#endif
  a->p = p; a->pos = 32; a->end = length * 8; a->bad = 0;
  a->rate = get(a, 2); a->pos += 6 + 5 + 3;
  int mode = get(a, 3);
  if (mode != a->mode) ac3Restart(a);
  a->mode = mode; a->channels = count[mode];
  a->centre = mode & 1 && mode != 1 ? centres[get(a, 2)] : 0;
  a->surround = mode & 4 ? backs[get(a, 2)] : 0;
  if (mode == 2) a->pos += 2;
  a->bass = one(a);
  for (int k = mode ? 1 : 2; k > 0; k--) {
    a->pos += 5;
    if (one(a)) a->pos += 8;
    if (one(a)) a->pos += 8;
    if (one(a)) a->pos += 7;
  }
  a->pos += 2;
  if (one(a)) a->pos += 14;
  if (one(a)) a->pos += 14;
  if (one(a)) a->pos += 8 * (get(a, 6) + 1);
  a->coupled = 0;
  for (int b = 0; b < 6; b++) {
    float pcm[5][256], l[256], r[256];
    block(a, b, pcm);
    if (a->bad) { ac3Restart(a); return 0; }                /* the rest cannot be found any more: silence */
    mix(a, pcm, l, r);
    tap(a, pcm, l, r);
    for (int i = 0; i < 256; i++) {
      float x = l[i] * 32768, y = r[i] * 32768;
      out[2 * (256 * b + i)] = x > 32767 ? 32767 : x < -32768 ? -32768 : (i16)(x < 0 ? x - 0.5f : x + 0.5f);
      out[2 * (256 * b + i) + 1] = y > 32767 ? 32767 : y < -32768 ? -32768 : (i16)(y < 0 ? y - 0.5f : y + 0.5f);
    }
  }
  return 1;
}
