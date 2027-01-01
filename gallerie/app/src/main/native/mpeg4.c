/*
 * MPEG-4 Part 2 video (DivX, Xvid: Simple and Advanced Simple Profile) for the browser. Browsers cannot play it, but many
 * old AVI files contain it. One packet of the AVI file goes in, the pictures that are ready come out as RGBA.
 *
 * Written after ISO/IEC 14496-2. Built with build.sh to mpeg4.wasm (clang, no libc, no imports); mpeg4.test.ts compares it
 * with pictures decoded by ffmpeg. The transform uses the same integer arithmetic as ffmpeg's "-idct simple", so the pictures
 * must be the same bit for bit.
 *
 * Not in here: data partitioning with reversible codes, static sprites, arbitrary shapes, scalability (never used in AVI files).
 *
 * The order of the code tables and the inverse transform (half1, transform) follow FFmpeg's libavcodec (h263data.c, simple_idct),
 * Copyright (c) 2000-2001 Fabrice Bellard, Copyright (c) 2001 Michael Niedermayer, LGPL 2.1 or later.
 */
typedef unsigned char u8;
typedef unsigned short u16;
typedef short i16;
typedef unsigned int u32;
typedef int i32;
typedef long long i64;

#ifdef PART                                                /* included by a bigger program (the Android app): it brings memory, memset and memcpy */
#define EXPORT static
#elif defined NATIVE
#include <stdio.h>
#include <stdlib.h>
#include <string.h>
#define EXPORT
#else
#define EXPORT __attribute__((visibility("default")))
void *memset(void *d, int v, unsigned long n) { u8 *p = d; while (n--) *p++ = (u8)v; return d; }
void *memcpy(void *d, const void *s, unsigned long n) { u8 *p = d; const u8 *q = s; while (n--) *p++ = *q++; return d; }
#endif

static inline int least(int a, int b) { return a < b ? a : b; }
static inline int most(int a, int b) { return a > b ? a : b; }
static inline int absolute(int v) { return v < 0 ? -v : v; }
static inline int clamp(int v, int lo, int hi) { return v < lo ? lo : v > hi ? hi : v; }
static inline u8 pixel(int v) { return v < 0 ? 0 : v > 255 ? 255 : v; }
/** a / b to the nearest whole number, halves away from zero ("//" in the standard) */
static inline int nearest(int a, int b) { return (a > 0 ? a + (b >> 1) : a - (b >> 1)) / b; }
static inline i64 nearest64(i64 a, i64 b) { return (a > 0 ? a + (b >> 1) : a - (b >> 1)) / b; }

/* ------------------------------------------------------------------ memory: only grows, thrown away with the instance */
#ifdef PART
static void *take(u32 n);                                  /* fresh memory has to be zero */
#elif defined NATIVE
static void *take(u32 n) { return calloc(1, n); }
#else
extern u8 __heap_base;
static u32 top;
static void *take(u32 n) {
  if (!top) top = (u32)&__heap_base;
  u32 at = (top + 15) & ~15u, end = at + n, have = __builtin_wasm_memory_size(0) << 16;
  if (end < at) return 0;
  if (end > have && __builtin_wasm_memory_grow(0, (end - have + 65535) >> 16) == (unsigned long)-1) return 0;
  top = end;
  return (void *)at;                                       /* fresh memory is zero */
}
#endif

/* ------------------------------------------------------------------ bits of the packet */
#define AFTER 4096                                         /* zeros behind the packet: one macroblock may read past its end */
static struct { u8 *p; int room, size; int pos, end; } in;

static inline u32 show32(void) {
  const u8 *q = in.p + (in.pos >> 3);
  u32 w; __builtin_memcpy(&w, q, 4);
  w = __builtin_bswap32(w);
  int s = in.pos & 7;
  return s ? (w << s) | (q[4] >> (8 - s)) : w;
}
static inline u32 show(int n) { return show32() >> (32 - n); }
static inline u32 get(int n) { u32 r = show(n); in.pos += n; return r; }

/* ------------------------------------------------------------------ code tables of the standard: {code, length} */
static const u16 interCode[103][2] = {
  {2,2},{15,4},{21,6},{23,7},{31,8},{37,9},{36,9},{33,10},{32,10},{7,11},{6,11},{32,11},{6,3},{20,6},{30,8},{15,10},{33,11},{80,12},
  {14,4},{29,8},{14,10},{81,12},{13,5},{35,9},{13,10},{12,5},{34,9},{82,12},{11,5},{12,10},{83,12},{19,6},{11,10},{84,12},{18,6},{10,10},
  {17,6},{9,10},{16,6},{8,10},{22,7},{85,12},{21,7},{20,7},{28,8},{27,8},{33,9},{32,9},{31,9},{30,9},{29,9},{28,9},{27,9},{26,9},{34,11},{35,11},
  {86,12},{87,12},{7,4},{25,9},{5,11},{15,6},{4,11},{14,6},{13,6},{12,6},{19,7},{18,7},{17,7},{16,7},{26,8},{25,8},{24,8},{23,8},{22,8},{21,8},
  {20,8},{19,8},{24,9},{23,9},{22,9},{21,9},{20,9},{19,9},{18,9},{17,9},{7,10},{6,10},{5,10},{4,10},{36,11},{37,11},{38,11},{39,11},{88,12},{89,12},
  {90,12},{91,12},{92,12},{93,12},{94,12},{95,12},{3,7} };
/* the same in short: for each run how many levels there are (level 1..n), first those with last = 0, then last = 1 */
static const u8 interRuns[2][65] = {
  {12,6,4,3,3,3,3,2,2,2,2,1,1,1,1,1,1,1,1,1,1,1,1,1,1,1,1,0},
  {3,2,1,1,1,1,1,1,1,1,1,1,1,1,1,1,1,1,1,1,1,1,1,1,1,1,1,1,1,1,1,1,1,1,1,1,1,1,1,1,1,0} };
static const u16 intraCode[103][2] = {
  {2,2},{6,3},{15,4},{13,5},{12,5},{21,6},{19,6},{18,6},{23,7},{31,8},{30,8},{29,8},{37,9},{36,9},{35,9},{33,9},{33,10},{32,10},{15,10},{14,10},
  {7,11},{6,11},{32,11},{33,11},{80,12},{81,12},{82,12},{14,4},{20,6},{22,7},{28,8},{32,9},{31,9},{13,10},{34,11},{83,12},{85,12},{11,5},{21,7},
  {30,9},{12,10},{86,12},{17,6},{27,8},{29,9},{11,10},{16,6},{34,9},{10,10},{13,6},{28,9},{8,10},{18,7},{27,9},{84,12},{20,7},{26,9},{87,12},
  {25,8},{9,10},{24,8},{35,11},{23,8},{25,9},{24,9},{7,10},{88,12},{7,4},{12,6},{22,8},{23,9},{6,10},{5,11},{4,11},{89,12},{15,6},{22,9},{5,10},
  {14,6},{4,10},{17,7},{36,11},{16,7},{37,11},{19,7},{90,12},{21,8},{91,12},{20,8},{19,8},{26,8},{21,9},{20,9},{19,9},{18,9},{17,9},{38,11},{39,11},
  {92,12},{93,12},{94,12},{95,12},{3,7} };
static const u8 intraRuns[2][65] = {
  {27,10,5,4,3,3,3,3,2,2,1,1,1,1,1,0},
  {8,3,2,2,2,2,2,1,1,1,1,1,1,1,1,1,1,1,1,1,1,0} };
static const u8 mcbpcIntra[9][2] = { {1,1},{1,3},{2,3},{3,3},{1,4},{1,6},{2,6},{3,6},{1,9} };
/* inter, intra, inter+q, intra+q, four vectors: always the chroma pattern 0..3; then stuffing */
static const u8 mcbpcInter[21][2] = { {1,1},{3,4},{2,4},{5,6},{3,5},{4,8},{3,8},{3,7},{3,3},{7,7},{6,7},{5,9},{4,6},{4,9},{3,9},{2,9},{2,3},{5,7},{4,7},{5,8},{1,9} };
static const u8 cbpyCode[16][2] = { {3,4},{5,5},{4,5},{9,4},{3,5},{7,4},{2,6},{11,4},{2,5},{3,6},{5,4},{10,4},{4,4},{8,4},{6,4},{3,2} };
static const u8 vectorCode[33][2] = { {1,1},{1,2},{1,3},{1,4},{3,6},{5,7},{4,7},{3,7},{11,9},{10,9},{9,9},{17,10},{16,10},{15,10},{14,10},{13,10},{12,10},
  {11,10},{10,10},{9,10},{8,10},{7,10},{6,10},{5,10},{4,10},{7,11},{6,11},{5,11},{4,11},{3,11},{2,11},{3,12},{2,12} };
static const u8 dcLumaCode[13][2] = { {3,3},{3,2},{2,2},{2,3},{1,3},{1,4},{1,5},{1,6},{1,7},{1,8},{1,9},{1,10},{1,11} };
static const u8 dcChromaCode[13][2] = { {3,2},{2,2},{1,2},{1,3},{1,4},{1,5},{1,6},{1,7},{1,8},{1,9},{1,10},{1,11},{1,12} };

static const u8 zigzag[64] = { 0,1,8,16,9,2,3,10,17,24,32,25,18,11,4,5,12,19,26,33,40,48,41,34,27,20,13,6,7,14,21,28,
  35,42,49,56,57,50,43,36,29,22,15,23,30,37,44,51,58,59,52,45,38,31,39,46,53,60,61,54,47,55,62,63 };
static const u8 alongRows[64] = { 0,1,2,3,8,9,16,17,10,11,4,5,6,7,15,14,13,12,19,18,24,25,32,33,26,27,20,21,22,23,28,29,
  30,31,34,35,40,41,48,49,42,43,36,37,38,39,44,45,46,47,50,51,56,57,58,59,52,53,54,55,60,61,62,63 };
static const u8 alongColumns[64] = { 0,8,16,24,1,9,2,10,17,25,32,40,48,56,57,49,41,33,26,18,3,11,4,12,19,27,34,42,50,58,35,43,
  51,59,20,28,5,13,6,14,21,29,36,44,52,60,37,45,53,61,22,30,7,15,23,31,38,46,54,62,39,47,55,63 };
static const u8 intraMatrix[64] = { 8,17,18,19,21,23,25,27,17,18,19,21,23,25,27,28,20,21,22,23,24,26,28,30,21,22,23,24,26,28,30,32,
  22,23,24,26,28,30,32,35,23,24,26,28,30,32,35,38,25,26,28,30,32,35,38,41,27,28,30,32,35,38,41,45 };
static const u8 interMatrix[64] = { 16,17,18,19,20,21,22,23,17,18,19,20,21,22,23,24,18,19,20,21,22,23,24,25,19,20,21,22,23,24,26,27,
  20,21,22,23,25,26,27,28,21,22,23,24,26,27,28,30,22,23,24,26,27,28,30,31,23,24,25,27,28,30,31,33 };

/* look-up tables made of them: value << 4 | length, 0 = no such code */
static u16 tMcbpcI[512], tMcbpcP[512], tCbpy[64], tVector[4096], tDcL[2048], tDcC[4096];
typedef struct { i16 level; u8 run, bits; } Coef;           /* run 0..63, +64 = last, 255 = escape */
static Coef tInter[4096], tIntra[4096];
static u8 maxLevel[2][2][64], maxRun[2][2][64];             /* [intra][last][run or level] */
static int ready;

static void codes(u16 *t, int width, const u8 (*c)[2], int n) {
  for (int i = 0; i < n; i++) {
    int free = width - c[i][1];
    for (int k = 0; k < 1 << free; k++) t[(c[i][0] << free) + k] = i << 4 | c[i][1];
  }
}
static void coefs(Coef *t, int intra, const u16 (*c)[2], const u8 (*runs)[65]) {
  int i = 0;
  for (int last = 0; last < 2; last++) for (int run = 0; runs[last][run]; run++) {
    maxLevel[intra][last][run] = runs[last][run];
    for (int level = 1; level <= runs[last][run]; level++, i++) {
      maxRun[intra][last][level] = most(maxRun[intra][last][level], run);
      int free = 12 - c[i][1];
      for (int k = 0; k < 1 << free; k++) t[(c[i][0] << free) + k] = (Coef){ level, run | last << 6, c[i][1] };
    }
  }
  for (int k = 0; k < 32; k++) t[(3 << 5) + k] = (Coef){ 0, 255, 7 };
}
static void tables(void) {
  if (ready) return;
  codes(tMcbpcI, 9, mcbpcIntra, 9); codes(tMcbpcP, 9, mcbpcInter, 21); codes(tCbpy, 6, cbpyCode, 16);
  codes(tVector, 12, vectorCode, 33); codes(tDcL, 11, dcLumaCode, 13); codes(tDcC, 12, dcChromaCode, 13);
  coefs(tInter, 0, interCode, interRuns); coefs(tIntra, 1, intraCode, intraRuns);
  ready = 1;
}
/** Next code of a table with 2^width entries; -1 = there is no such code. */
static inline int code(const u16 *t, int width) {
  int v = t[show(width)];
  in.pos += v & 15;
  return v ? v >> 4 : -1;
}

/* ------------------------------------------------------------------ the video and its pictures */
enum { I, P, B, S };
enum { INTRA = 1, SKIPPED = 2, FOUR = 4, FIELDS = 8 };      /* what is kept about a macroblock */

typedef struct { u8 *plane[3]; } Picture;
#define PICTURES 6
static struct {
  int width, height, mbw, mbh, mbs, stride;                 /* stride of the luma plane; chroma has half of it */
  int ticks, tickBits, interlaced, points, accuracy, gmc, mpegQuant, quarter, resync, partitioned, lowDelay;
  int parW, parH;
  int divx, divxBuild, xvid;                                /* who made it: some versions had their own idea of the standard */
  u8 intraQ[64], interQ[64];
  Picture pic[PICTURES];
  int past, next, waiting;                                  /* pictures the others are predicted from; waiting = "next" was not shown yet */
  /* about the last I, P or S picture */
  u8 *kind, *field;                                         /* per macroblock; field = from which field: bit 0 top, bit 1 bottom */
  i16 (*mv)[4][2];                                          /* vectors of its four blocks */
  i16 (*fmv)[2][2];                                         /* of its two fields */
  i16 (*dc)[6], (*ac)[6][2][8];                             /* to predict from: [0] first row, [1] first column */
  u8 *q;
  int pastType, nextType;
  i64 baseTime, lastBase, refTime; int gap, gapB, tick;     /* clock of the stream */
} v;
static struct {
  int type, rounding, dcLimit, topFirst, altScan, q, fcode, bcode, start;     /* start = first macroblock of this video packet */
  Picture *to, *past, *next;
  i64 a[2], b[2], o[2], oc[2]; int shift;                   /* moving the whole picture (S) */
} s;
#define SHOWN 8
static int shown[SHOWN], shownCount;                        /* results of the last call: picture number, or -1 */
static int hurried;                                        /* B pictures are left out: no other one needs them */
static u8 *rgbaOut;

static void show_(int n) { if (shownCount < SHOWN) shown[shownCount++] = n; }

/* ------------------------------------------------------------------ inverse transform (accuracy as required by the standard) */
#define W1 22725
#define W2 21407
#define W3 19266
#define W4 16383
#define W5 12873
#define W6 8867
#define W7 4520
static inline void half1(const i32 *b, int d, int first, i32 *e, i32 *o) {
  i32 a = first;
  e[0] = a + W2 * b[2 * d]; e[1] = a + W6 * b[2 * d]; e[2] = a - W6 * b[2 * d]; e[3] = a - W2 * b[2 * d];
  o[0] = W1 * b[d] + W3 * b[3 * d]; o[1] = W3 * b[d] - W7 * b[3 * d]; o[2] = W5 * b[d] - W1 * b[3 * d]; o[3] = W7 * b[d] - W5 * b[3 * d];
  if (b[4 * d] | b[5 * d] | b[6 * d] | b[7 * d]) {
    e[0] += W4 * b[4 * d] + W6 * b[6 * d]; e[1] += -W4 * b[4 * d] - W2 * b[6 * d]; e[2] += -W4 * b[4 * d] + W2 * b[6 * d]; e[3] += W4 * b[4 * d] - W6 * b[6 * d];
    o[0] += W5 * b[5 * d] + W7 * b[7 * d]; o[1] += -W1 * b[5 * d] - W5 * b[7 * d]; o[2] += W7 * b[5 * d] + W3 * b[7 * d]; o[3] += W3 * b[5 * d] - W1 * b[7 * d];
  }
}
/** Transforms b (row by row, natural order) and writes it (add = 0) or adds it to what is there. b is zero afterwards. */
static void transform(i32 *b, u8 *d, int stride, int add) {
  i32 e[4], o[4], c[64];
  for (int y = 0; y < 8; y++) {
    i32 *r = b + 8 * y;
    if (!(r[1] | r[2] | r[3] | r[4] | r[5] | r[6] | r[7])) { for (int x = 0; x < 8; x++) c[8 * y + x] = r[0] * 8; continue; }
    half1(r, 1, W4 * r[0] + (1 << 10), e, o);
    for (int x = 0; x < 4; x++) { c[8 * y + x] = (e[x] + o[x]) >> 11; c[8 * y + 7 - x] = (e[x] - o[x]) >> 11; }
  }
  for (int x = 0; x < 8; x++) {
    half1(c + x, 8, W4 * (c[x] + 32), e, o);
    for (int y = 0; y < 4; y++) {
      int hi = (e[y] + o[y]) >> 20, lo = (e[y] - o[y]) >> 20;
      u8 *p = d + y * stride + x, *r = d + (7 - y) * stride + x;
      *p = pixel(add ? *p + hi : hi); *r = pixel(add ? *r + lo : lo);
    }
  }
  __builtin_memset(b, 0, 64 * sizeof *b);
}

/* ------------------------------------------------------------------ coefficients of a block */
static i32 block[64];

/** Next (run, level) of a block. Returns run | last << 6, or -1; *level has its sign. */
static inline int coef(const Coef *t, int intra, int *level) {
  Coef c = t[show(12)];
  if (!c.bits) return -1;
  in.pos += c.bits;
  if (c.run != 255) { *level = get(1) ? -c.level : c.level; return c.run; }
  int mode = show(2);
  if (mode == 3) {                                          /* written out */
    u32 w = show32(); in.pos += 2 + 1 + 6 + 1 + 12 + 1;
    int run = w >> 23 & 127;                                /* last, run */
    *level = (i32)(w << 10) >> 20;
    return run;
  }
  in.pos += mode < 2 ? 1 : 2;
  c = t[show(12)];
  if (!c.bits || c.run == 255) return -1;
  in.pos += c.bits;
  int last = c.run >> 6, run = c.run & 63, l = c.level;
  if (mode < 2) l += maxLevel[intra][last][run]; else run += maxRun[intra][last][l] + 1;
  if (run > 63) return -1;
  *level = get(1) ? -l : l;
  return run | last << 6;
}

static inline int dcScale(int q, int chroma) {
  if (q < 5) return 8;
  if (chroma) return q < 25 ? (q + 13) / 2 : q - 6;
  return q < 9 ? 2 * q : q < 25 ? q + 8 : 2 * q - 16;
}

/** The sum of all coefficients has to be odd (MPEG quantisation), otherwise the last one changes. */
static inline void evenOut(int sum) { block[63] ^= ~sum & 1; }

/** The macroblock next to this one that DC, AC and vectors may be predicted from; -1 = other video packet or outside. */
static inline int near(int mb, int dx, int dy) {
  int x = mb % v.mbw + dx, n = mb + dx + dy * v.mbw;
  return x < 0 || x >= v.mbw || n < s.start ? -1 : n;
}

static int intraBlock(int mb, int n, int coded, int dcCode, int acPred, u8 *to, int stride) {
  static const struct { signed char side, diag, up, a, b, c; } from[6] = {     /* 1 = in the neighbour macroblock, and which block of it */
    {1,1,1,1,3,2}, {0,1,1,0,2,3}, {1,1,0,3,1,0}, {0,0,0,2,0,1}, {1,1,1,4,4,4}, {1,1,1,5,5,5} };
  int q = s.q, scale = dcScale(q, n > 3), left = mb, diag = mb, up = mb;
  if (from[n].side) left = near(mb, -1, 0);
  if (from[n].up) up = near(mb, 0, -1);
  if (n == 0 || n > 3) diag = near(mb, -1, -1); else if (n == 1) diag = near(mb, 0, -1); else if (n == 2) diag = near(mb, -1, 0);
#define USABLE(m) ((m) >= 0 && (v.kind[m] & INTRA))
  int a = USABLE(left) ? v.dc[left][from[n].a] : 1024, b = USABLE(diag) ? v.dc[diag][from[n].b] : 1024, c = USABLE(up) ? v.dc[up][from[n].c] : 1024;
  int above = absolute(a - b) < absolute(b - c), dc = 0, i = 0, level, sum = 0;
  if (dcCode) {
    int size = n < 4 ? code(tDcL, 11) : code(tDcC, 12);
    if (size < 0) return 0;
    if (size) {
      dc = get(size);
      if (!(dc >> (size - 1))) dc -= (1 << size) - 1;
      if (size > 8) in.pos++;
    }
    i = 1;
  }
  const u8 *scan = v.interlaced && s.altScan ? alongColumns : !acPred ? zigzag : above ? alongRows : alongColumns;
  i32 *f = block;
  if (coded) for (;;) {
    int r = coef(tIntra, 1, &level);
    if (r < 0) return 0;
    i += r & 63;
    if (i > 63) return 0;
    f[scan[i++]] = level;
    if (r & 64) break;
  }
  if (!dcCode) dc = f[0];
  dc = clamp((dc + nearest(above ? c : a, scale)) * scale, 0, 2047);
  v.dc[mb][n] = dc;
  if (acPred) {
    int m = above ? up : left, k = above ? from[n].c : from[n].a;
    if (USABLE(m)) {
      const i16 *p = v.ac[m][k][above ? 0 : 1];
      int same = v.q[m] == q, d = above ? 1 : 8;
      for (int j = 1; j < 8; j++) f[j * d] += same ? p[j] : nearest(p[j] * v.q[m], q);
    }
  }
  i16 (*keep)[8] = v.ac[mb][n];
  for (int j = 1; j < 8; j++) { keep[0][j] = f[j]; keep[1][j] = f[8 * j]; }
  f[0] = dc;
  if (v.mpegQuant) {
    sum = dc;
    for (int j = 1; j < 64; j++) if (f[j]) { f[j] = clamp(f[j] * v.intraQ[j] * q / 8, -2048, 2047); sum += f[j]; }
    evenOut(sum);
  } else {
    int odd = q & 1 ? 0 : 1;
    for (int j = 1; j < 64; j++) if (f[j]) f[j] = clamp(f[j] > 0 ? q * (2 * f[j] + 1) - odd : q * (2 * f[j] - 1) + odd, -2048, 2047);
  }
  transform(f, to, stride, 0);
  return 1;
#undef USABLE
}

static int interBlock(u8 *to, int stride) {
  const u8 *scan = v.interlaced && s.altScan ? alongColumns : zigzag;
  int q = s.q, odd = q & 1 ? 0 : 1, sum = 0, level;
  for (int i = 0;;) {
    int r = coef(tInter, 0, &level);
    if (r < 0) return 0;
    i += r & 63;
    if (i > 63) return 0;
    int j = scan[i++], f;
    if (v.mpegQuant) { f = clamp((2 * level + (level > 0 ? 1 : -1)) * v.interQ[j] * q / 16, -2048, 2047); sum += f; }
    else f = clamp(level > 0 ? q * (2 * level + 1) - odd : q * (2 * level - 1) + odd, -2048, 2047);
    block[j] = f;
    if (r & 64) break;
  }
  if (v.mpegQuant) evenOut(sum);
  transform(block, to, stride, 1);
  return 1;
}

/* ------------------------------------------------------------------ prediction from another picture */
static u8 outside[32 * 32];
/** Where to predict from: a plane, or every second row of it (field 0 or 1; -1 = all rows). */
typedef struct { const u8 *p; int stride, w, h, field; } Plane;
/** w x h pixels at (x, y) of a plane. Beyond the edge of the picture its last pixels go on (the last rows of the whole
 *  picture, also for a field). */
static const u8 *area(const Plane *a, int x, int y, int w, int h, int *step) {
  int f = a->field >= 0, line = f ? a->field : 0;
  if (x >= 0 && y >= 0 && x + w <= a->w && y + h <= a->h >> f) { *step = a->stride << f; return a->p + ((y << f) + line) * a->stride + x; }
  for (int j = 0; j < h; j++) {
    const u8 *row = a->p + clamp(((y + j) * (1 << f)) + line, 0, a->h - 1) * a->stride;
    for (int i = 0; i < w; i++) outside[32 * j + i] = row[clamp(x + i, 0, a->w - 1)];
  }
  *step = 32;
  return outside;
}

/** Writes w x h pixels, or the average with what is there (second direction of a B picture). */
#define PUT(expr) for (int y = 0; y < h; y++, d += ds, a += as) { \
    if (mix) for (int x = 0; x < w; x++) d[x] = (d[x] + (expr) + 1) >> 1; \
    else for (int x = 0; x < w; x++) d[x] = (expr); }
static inline __attribute__((always_inline)) void halfPel(u8 *restrict d, int ds, const u8 *restrict a, int as, int w, int h, int fx, int fy, int rnd, int mix) {
  const u8 *c;
  if (!fx && !fy) PUT(a[x])
  else if (!fy) PUT((a[x] + a[x + 1] + 1 - rnd) >> 1)
  else if (!fx) { c = a + as; for (int y = 0; y < h; y++, d += ds, a += as, c += as) {
    if (mix) for (int x = 0; x < w; x++) d[x] = (d[x] + ((a[x] + c[x] + 1 - rnd) >> 1) + 1) >> 1;
    else for (int x = 0; x < w; x++) d[x] = (a[x] + c[x] + 1 - rnd) >> 1; } }
  else { c = a + as; for (int y = 0; y < h; y++, d += ds, a += as, c += as) {
    if (mix) for (int x = 0; x < w; x++) d[x] = (d[x] + ((a[x] + a[x + 1] + c[x] + c[x + 1] + 2 - rnd) >> 2) + 1) >> 1;
    else for (int x = 0; x < w; x++) d[x] = (a[x] + a[x + 1] + c[x] + c[x + 1] + 2 - rnd) >> 2; } }
}
/** Block of a plane moved by (mx, my) half pixels. */
static void half(u8 *d, int ds, const Plane *from, int x, int y, int w, int h, int mx, int my, int rnd, int mix) {
  int step, fx = mx & 1, fy = my & 1;
  /* far outside everything is the same colour: keeps the numbers small */
  x = clamp(x + (mx >> 1), -w - 2, from->w + 1); y = clamp(y + (my >> 1), -h - 2, from->h + 1);
  const u8 *a = area(from, x, y, w + fx, h + fy, &step);
  if (w == 16) halfPel(d, ds, a, step, 16, h, fx, fy, rnd, mix); else halfPel(d, ds, a, step, 8, h, fx, fy, rnd, mix);
}

/** Eight neighbours -> the value in the middle between the 4th and the 5th. */
#define MIDDLE(p, k) pixel((20 * (p[0] + p[k]) - 6 * (p[-(k)] + p[2 * (k)]) + 3 * (p[-2 * (k)] + p[3 * (k)]) - (p[-3 * (k)] + p[4 * (k)]) + 16 - rnd) >> 5)
/** Square block (n = 8 or 16) moved by quarter pixels: first along the rows, then along the columns. */
static inline __attribute__((always_inline)) void quarterPel(u8 *restrict d, int ds, const u8 *restrict a, int as, int n, int fx, int fy, int rnd, int mix) {
  static u8 rows[(17 + 7) * 32], line[32];
  u8 *r = rows + 3 * 32;                                    /* three rows above and below for the mirrored edge */
  int h = n + (fy ? 1 : 0);
  for (int y = 0; y < h; y++, a += as) {
    u8 *o = r + 32 * y;
    if (!fx) { for (int x = 0; x < n; x++) o[x] = a[x]; continue; }
    u8 *l = line + 4;
    for (int x = 0; x <= n; x++) l[x] = a[x];
    for (int x = 0; x < 3; x++) { l[-1 - x] = l[x]; l[n + 1 + x] = l[n - x]; }
    if (fx == 2) for (int x = 0; x < n; x++) o[x] = MIDDLE((l + x), 1);
    else { const u8 *near = l + (fx == 3); for (int x = 0; x < n; x++) o[x] = (MIDDLE((l + x), 1) + near[x] + 1 - rnd) >> 1; }
  }
  if (fy) for (int k = 0; k < 3; k++) for (int x = 0; x < n; x++) { r[32 * (-1 - k) + x] = r[32 * k + x]; r[32 * (n + 1 + k) + x] = r[32 * (n - k) + x]; }
  for (int y = 0; y < n; y++, d += ds) {
    const u8 *o = r + 32 * y, *near = fy == 3 ? o + 32 : o;
    u8 out[16];
    if (!fy) for (int x = 0; x < n; x++) out[x] = o[x];
    else if (fy == 2) for (int x = 0; x < n; x++) out[x] = MIDDLE((o + x), 32);
    else for (int x = 0; x < n; x++) out[x] = (MIDDLE((o + x), 32) + near[x] + 1 - rnd) >> 1;
    if (mix) for (int x = 0; x < n; x++) d[x] = (d[x] + out[x] + 1) >> 1; else for (int x = 0; x < n; x++) d[x] = out[x];
  }
}
static void quarter(u8 *d, int ds, const Plane *from, int x, int y, int n, int mx, int my, int rnd, int mix) {
  int step, fx = mx & 3, fy = my & 3;
  x = clamp(x + (mx >> 2), -n - 2, from->w + 1); y = clamp(y + (my >> 2), -n - 2, from->h + 1);
  const u8 *a = area(from, x, y, n + (fx ? 1 : 0), n + (fy ? 1 : 0), &step);
  if (n == 16) quarterPel(d, ds, a, step, 16, fx, fy, rnd, mix); else quarterPel(d, ds, a, step, 8, fx, fy, rnd, mix);
}

typedef struct { int kind; i16 mv[4][2]; int field[2]; } Motion;   /* kind: 0, FOUR or FIELDS */

/** Vector of a whole block -> vector of the chroma block (half pixels). */
static inline int chromaOf(int m, int across) {
  if (v.quarter) {
    static const u8 odd[8] = { 0,0,1,1,0,0,0,1 };
    if (v.divx > 502 && v.divxBuild < 1814) m = (m >> 1) + odd[m & 7];                   /* DivX 5.0.3 to 5.2 */
    else if (v.divx >= 500 && v.divxBuild < 1814) m = (m >> 1) | (m & 1);
    else m = across ? m >> 1 : m / 2;
  }
  return (m >> 1) | (m & 1);
}
static inline int chromaOfFour(int sum) {
  static const u8 r[16] = { 0,0,0,1,1,1,1,1,1,1,1,1,1,1,2,2 };
  return r[sum & 15] + ((sum >> 3) & ~1);
}

static void predict(const Picture *from, const Motion *m, int mbx, int mby, int mix) {
  int st = v.stride, cs = st / 2, w = v.mbw * 16, h = v.mbh * 16, x = mbx * 16, y = mby * 16, rnd = s.type == B ? 0 : s.rounding, cx, cy;
  u8 *Y = s.to->plane[0] + y * st + x, *C[2] = { s.to->plane[1] + (y / 2) * cs + x / 2, s.to->plane[2] + (y / 2) * cs + x / 2 };
  Plane L = { from->plane[0], st, w, h, -1 }, K[2] = { { from->plane[1], cs, w / 2, h / 2, -1 }, { from->plane[2], cs, w / 2, h / 2, -1 } };
  if (m->kind == FIELDS) {
    for (int f = 0; f < 2; f++) {                           /* every second row on its own */
      int mx = m->mv[f][0], my = m->mv[f][1];
      L.field = K[0].field = K[1].field = m->field[f];
      if (v.quarter) for (int i = 0; i < 16; i += 8) quarter(Y + f * st + i, 2 * st, &L, x + i, y / 2, 8, mx, my, rnd, mix);
      else half(Y + f * st, 2 * st, &L, x, y / 2, 16, 8, mx, my, rnd, mix);
      cx = chromaOf(mx, 0); cy = chromaOf(my, 1);
      for (int c = 0; c < 2; c++) half(C[c] + f * cs, 2 * cs, &K[c], x / 2, y / 4, 8, 4, cx, cy, rnd, mix);
    }
    return;
  }
  if (m->kind == FOUR) {
    cx = cy = 0;
    for (int i = 0; i < 4; i++) {
      int bx = (i & 1) * 8, by = (i >> 1) * 8, mx = m->mv[i][0], my = m->mv[i][1];
      if (v.quarter) { quarter(Y + by * st + bx, st, &L, x + bx, y + by, 8, mx, my, rnd, mix); cx += mx / 2; cy += my / 2; }
      else { half(Y + by * st + bx, st, &L, x + bx, y + by, 8, 8, mx, my, rnd, mix); cx += mx; cy += my; }
    }
    cx = chromaOfFour(cx); cy = chromaOfFour(cy);
  } else {
    int mx = m->mv[0][0], my = m->mv[0][1];
    if (v.quarter) quarter(Y, st, &L, x, y, 16, mx, my, rnd, mix); else half(Y, st, &L, x, y, 16, 16, mx, my, rnd, mix);
    cx = chromaOf(mx, 0); cy = chromaOf(my, 0);
  }
  for (int c = 0; c < 2; c++) half(C[c], cs, &K[c], x / 2, y / 2, 8, 8, cx, cy, rnd, mix);
}

/* ------------------------------------------------------------------ moving, turning and zooming the whole picture (GMC) */
static int globalStart(void) {
  int d[3][2] = { {0} }, w = v.width, h = v.height;
  for (int i = 0; i < v.points; i++) for (int k = 0; k < 2; k++) {
    int n = 0;
    if (get(1)) { n = get(1) ? get(1) ? 6 : 5 : get(1) ? 4 : 3; if (n == 6) { n = 5; while (n < 14 && get(1)) n++; if (n > 5) n++; else n = 5; } }
    else if (get(1)) n = 1 + get(1);
    if (n) { int x = get(n); d[i][k] = x >> (n - 1) ? x : x - (1 << n) + 1; }
    in.pos++;
  }
  int acc = v.accuracy, a = 2 << acc, r = 16 / a, rho = 3 - acc, al = 0, be = 0;
  while (1 << al < w) al++;
  while (1 << be < h) be++;
  i64 w2 = 1 << al, h2 = 1 << be, p0[2], p1[2], p2[2];      /* where three corners of the picture go to, in 1/a pixels */
  for (int k = 0; k < 2; k++) {
    p0[k] = (a >> 1) * (i64)d[0][k];
    p1[k] = (a >> 1) * (i64)((k ? 0 : 2 * w) + d[0][k] + d[1][k]);
    p2[k] = (a >> 1) * (i64)((k ? 2 * h : 0) + d[0][k] + d[2][k]);
  }
  for (int k = 0; k < 2; k++) { s.a[k] = k ? 0 : a; s.b[k] = k ? a : 0; s.o[k] = p0[k]; s.oc[k] = (p0[k] >> 1) | (p0[k] & 1); }
  s.shift = 0;
  if (v.points < 2) return 1;
  /* the same corners for a picture whose sides are powers of two: then no division is needed later */
  i64 v1[2], v2[2];
  for (int k = 0; k < 2; k++) {
    i64 x = k ? 0 : 16 * w, y = k ? 16 * h : 0;
    v1[k] = (k ? 0 : 16 * w2) + nearest64((w - w2) * r * p0[k] + w2 * (r * p1[k] - x), w);
    v2[k] = (k ? 16 * h2 : 0) + nearest64((h - h2) * r * p0[k] + h2 * (r * p2[k] - y), h);
  }
  i64 scale = w2 * r; int shift = al + rho;
  if (v.points == 2) {
    s.a[0] = v1[0] - r * p0[0]; s.b[0] = r * p0[1] - v1[1];
    s.a[1] = v1[1] - r * p0[1]; s.b[1] = v1[0] - r * p0[0];
  } else {
    scale *= h2; shift += be;
    for (int k = 0; k < 2; k++) { s.a[k] = (v1[k] - r * p0[k]) * h2; s.b[k] = (v2[k] - r * p0[k]) * w2; }
  }
  for (int k = 0; k < 2; k++) {
    s.o[k] = p0[k] * scale + (1ll << (shift - 1));
    s.oc[k] = s.a[k] + s.b[k] + 2 * scale * p0[k] - 16 * (scale / r) + (1ll << (shift + 1));
  }
  s.shift = shift;
  return 1;
}
static void globalPlane(const u8 *from, u8 *to, int stride, int pw, int ph, int x0, int y0, int n, const i64 *o, int scale, int shift) {
  int bits = v.accuracy + 1, one = 1 << bits, half = (1 << (2 * bits - 1)) - s.rounding;
  for (int y = 0; y < n; y++) for (int x = 0; x < n; x++) {
    i64 fx = (o[0] + scale * (s.a[0] * (x0 + x) + s.b[0] * (y0 + y))) >> shift, fy = (o[1] + scale * (s.a[1] * (x0 + x) + s.b[1] * (y0 + y))) >> shift;
    int px = (int)(fx & (one - 1)), py = (int)(fy & (one - 1));
    i64 ix = fx >> bits, iy = fy >> bits;
    int xa = ix < 0 ? 0 : ix > pw - 1 ? pw - 1 : (int)ix, xb = ix + 1 < 0 ? 0 : ix + 1 > pw - 1 ? pw - 1 : (int)ix + 1;
    int ya = iy < 0 ? 0 : iy > ph - 1 ? ph - 1 : (int)iy, yb = iy + 1 < 0 ? 0 : iy + 1 > ph - 1 ? ph - 1 : (int)iy + 1;
    const u8 *a = from + ya * stride, *b = from + yb * stride;
    to[y * stride + x] = ((a[xa] * (one - px) + a[xb] * px) * (one - py) + (b[xa] * (one - px) + b[xb] * px) * py + half) >> (2 * bits);
  }
}
/** Predicts a macroblock that moves with the whole picture; mv = its average vector (others are predicted from it). */
static void globalMb(int mbx, int mby, i16 *mv) {
  int st = v.stride, x = mbx * 16, y = mby * 16, w = v.mbw * 16, h = v.mbh * 16, c4 = s.shift ? 4 : 1;
  globalPlane(s.past->plane[0], s.to->plane[0] + y * st + x, st, w, h, x, y, 16, s.o, 1, s.shift);
  for (int c = 1; c < 3; c++)
    globalPlane(s.past->plane[c], s.to->plane[c] + (y / 2) * (st / 2) + x / 2, st / 2, w / 2, h / 2, x / 2, y / 2, 8, s.oc, c4, s.shift ? s.shift + 2 : 0);
  int acc = v.accuracy, a = 2 << acc, limit = 16 << s.fcode;
  for (int k = 0; k < 2; k++) {
    i64 sum = 0; int bits;
    if (!s.shift) { sum = s.o[k] * (1 << v.quarter); bits = acc; }
    else {
      for (int j = 0; j < 16; j++) for (int i = 0; i < 16; i++) sum += ((s.o[k] + s.a[k] * (x + i) + s.b[k] * (y + j)) >> s.shift) - (i64)a * (k ? y + j : x + i);
      bits = acc + 8 - v.quarter;
    }
    i64 r = (1ll << bits) >> 1;
    sum = sum > 0 ? (sum + r) >> bits : (sum + r - 1) >> bits;
    mv[k] = sum < -limit ? -limit : sum >= limit ? limit - 1 : (int)sum;
  }
}

/* ------------------------------------------------------------------ vectors */
static int failed;
static inline int vector(int from, int fcode) {
  int c = code(tVector, 12);
  if (c < 0) { failed = 1; return 0; }
  if (c) {
    int minus = get(1), more = fcode - 1;
    if (more) c = (((c - 1) << more) | get(more)) + 1;
    if (minus) c = -c;
  }
  int range = 32 - 5 - fcode;
  return (i32)((u32)(from + c) << range) >> range;           /* wraps around at the ends of the range */
}
static inline int median(int a, int b, int c) { return most(least(a, b), least(most(a, b), c)); }

/** Vector block n of the macroblock is predicted from: the middle one of its neighbours to the left, above and above right. */
static void guess(int mb, int n, int *px, int *py) {
  static const i16 none[2] = { 0, 0 };
  const i16 *c[3]; int have[3], m, count = 0;
#define FROM(k, dx, dy, b) m = near(mb, dx, dy); have[k] = m >= 0; c[k] = m >= 0 ? v.mv[m][b] : none
#define OWN(k, b) have[k] = 1; c[k] = v.mv[mb][b]
  if (n == 0) { FROM(0, -1, 0, 1); FROM(1, 0, -1, 2); FROM(2, 1, -1, 2); }
  else if (n == 1) { OWN(0, 0); FROM(1, 0, -1, 3); FROM(2, 1, -1, 2); }
  else if (n == 2) { FROM(0, -1, 0, 3); OWN(1, 0); OWN(2, 1); }
  else { OWN(0, 2); OWN(1, 0); OWN(2, 1); }
#undef FROM
#undef OWN
  for (int k = 0; k < 3; k++) count += have[k];
  if (count == 1) for (int k = 0; k < 3; k++) if (have[k]) { *px = c[k][0]; *py = c[k][1]; return; }
  *px = median(c[0][0], c[1][0], c[2][0]); *py = median(c[0][1], c[1][1], c[2][1]);
}

/* ------------------------------------------------------------------ macroblocks */
static const signed char dquant[4] = { -1, -2, 1, 2 };

static int residual(int mbx, int mby, int cbp, int fieldDct) {
  int st = v.stride, cs = st / 2;
  u8 *Y = s.to->plane[0] + mby * 16 * st + mbx * 16;
  for (int n = 0; n < 6; n++) if (cbp >> (5 - n) & 1) {
    u8 *to = n > 3 ? s.to->plane[n - 3] + mby * 8 * cs + mbx * 8 : Y + (n & 1) * 8 + (n >> 1) * (fieldDct ? st : 8 * st);
    if (!interBlock(to, n > 3 ? cs : fieldDct ? 2 * st : st)) return 0;
  }
  return 1;
}

static void copyMb(const Picture *from, int mbx, int mby) {
  int st = v.stride, cs = st / 2;
  for (int y = 0; y < 16; y++) __builtin_memcpy(s.to->plane[0] + (mby * 16 + y) * st + mbx * 16, from->plane[0] + (mby * 16 + y) * st + mbx * 16, 16);
  for (int c = 1; c < 3; c++) for (int y = 0; y < 8; y++)
    __builtin_memcpy(s.to->plane[c] + (mby * 8 + y) * cs + mbx * 8, from->plane[c] + (mby * 8 + y) * cs + mbx * 8, 8);
}

static int macroblock(int mb) {
  int mbx = mb % v.mbw, mby = mb / v.mbw, type, cbp, st = v.stride, cs = st / 2;
  i16 (*mv)[2] = v.mv[mb];
  if (s.type == I) {
    do type = code(tMcbpcI, 9); while (type == 8 && in.pos < in.end);
    if (type < 0 || type > 7) return 0;
    type = (type & 3) | (type & 4 ? 12 : 4);                 /* same numbers as in P pictures */
  } else {
    for (;;) {
      if (get(1)) {                                          /* nothing written about this one */
        v.kind[mb] = 0;
        if (s.type == S) { globalMb(mbx, mby, mv[0]); }
        else { v.kind[mb] = SKIPPED; mv[0][0] = mv[0][1] = 0; copyMb(s.past, mbx, mby); }
        for (int i = 1; i < 4; i++) { mv[i][0] = mv[0][0]; mv[i][1] = mv[0][1]; }
        return 1;
      }
      type = code(tMcbpcP, 9);
      if (type != 20) break;
      if (in.pos >= in.end) return 0;
    }
    if (type < 0) return 0;
  }
  if ((type & 12) == 4 || (type & 12) == 12) {               /* on its own */
    int acPred = get(1), y = code(tCbpy, 6), dcCode = s.q < s.dcLimit, fieldDct = 0;
    if (y < 0) return 0;
    cbp = (type & 3) | y << 2;
    if (type & 8) s.q = clamp(s.q + dquant[get(2)], 1, 31);
    if (v.interlaced) fieldDct = get(1);
    v.kind[mb] = INTRA; v.q[mb] = s.q;
    for (int i = 0; i < 4; i++) mv[i][0] = mv[i][1] = 0;
    for (int n = 0; n < 6; n++) {
      u8 *to = n > 3 ? s.to->plane[n - 3] + mby * 8 * cs + mbx * 8 : s.to->plane[0] + (mby * 16 + (n >> 1) * (fieldDct ? 1 : 8)) * st + mbx * 16 + (n & 1) * 8;
      if (!intraBlock(mb, n, cbp >> (5 - n) & 1, dcCode, acPred, to, n > 3 ? cs : fieldDct ? 2 * st : st)) return 0;
    }
    return 1;
  }
  int four = type >= 16, global = s.type == S && !four ? get(1) : 0, y = code(tCbpy, 6), fieldDct = 0;
  if (y < 0) return 0;
  cbp = (type & 3) | (15 - y) << 2;
  if (type & 8) s.q = clamp(s.q + dquant[get(2)], 1, 31);
  if (v.interlaced && cbp) fieldDct = get(1);
  Motion m = { 0 };
  v.kind[mb] = 0;
  if (global) {
    globalMb(mbx, mby, mv[0]);
    for (int i = 1; i < 4; i++) { mv[i][0] = mv[0][0]; mv[i][1] = mv[0][1]; }
  } else if (four) {
    m.kind = v.kind[mb] = FOUR;
    for (int i = 0; i < 4; i++) {
      int px, py; guess(mb, i, &px, &py);
      m.mv[i][0] = mv[i][0] = vector(px, s.fcode); m.mv[i][1] = mv[i][1] = vector(py, s.fcode);
    }
  } else if (v.interlaced && get(1)) {
    m.kind = v.kind[mb] = FIELDS;
    m.field[0] = get(1); m.field[1] = get(1);
    v.field[mb] = m.field[0] | m.field[1] << 1;
    int px, py; guess(mb, 0, &px, &py);
    for (int i = 0; i < 2; i++) {
      v.fmv[mb][i][0] = m.mv[i][0] = vector(px, s.fcode); v.fmv[mb][i][1] = m.mv[i][1] = vector(py / 2, s.fcode);
    }
    int sx = m.mv[0][0] + m.mv[1][0];
    for (int i = 0; i < 4; i++) { mv[i][0] = (sx >> 1) | (sx & 1); mv[i][1] = m.mv[0][1] + m.mv[1][1]; }
  } else {
    int px, py; guess(mb, 0, &px, &py);
    px = vector(px, s.fcode); py = vector(py, s.fcode);
    for (int i = 0; i < 4; i++) { m.mv[i][0] = mv[i][0] = px; m.mv[i][1] = mv[i][1] = py; }
  }
  if (failed) return 0;
  if (!global) predict(s.past, &m, mbx, mby, 0);
  return residual(mbx, mby, cbp, fieldDct);
}

/* B pictures: predicted from the one before and the one after */
static i16 lastMv[2][2][2];                                 /* [forward, backward][field] */

static int divided(int a, int b, int c) { return (int)((i64)a * b / c); }

static int macroblockB(int mb) {
  int mbx = mb % v.mbw, mby = mb / v.mbw, cbp = 0, fieldDct = 0, fields = 0;
  if (!mbx) __builtin_memset(lastMv, 0, sizeof lastMv);
  if (v.kind[mb] & SKIPPED) { copyMb(s.past, mbx, mby); return 1; }
  Motion m[2] = { {0}, {0} };
  int mode = 0, uses = 3;                                    /* 0 direct, 1 both, 2 backward, 3 forward */
  int dx = 0, dy = 0;
  if (!get(1)) {
    int pattern = !get(1);
    while (mode < 4 && !get(1)) mode++;
    if (mode > 3) return 0;
    if (pattern) cbp = get(6);
    if (mode && cbp && get(1)) s.q = clamp(s.q + (get(1) ? 2 : -2), 1, 31);
    if (v.interlaced) {
      if (cbp) fieldDct = get(1);
      if (mode && get(1)) {
        fields = 1;
        if (mode != 2) { m[0].field[0] = get(1); m[0].field[1] = get(1); }
        if (mode != 3) { m[1].field[0] = get(1); m[1].field[1] = get(1); }
      }
    }
    if (mode == 0) { dx = vector(0, 1); dy = vector(0, 1); }
  }
  if (mode) {
    uses = mode == 1 ? 3 : mode == 2 ? 2 : 1;
    for (int d = 0; d < 2; d++) if (uses >> d & 1) {
      int f = d ? s.bcode : s.fcode;
      if (fields) {
        m[d].kind = FIELDS;
        for (int i = 0; i < 2; i++) {
          m[d].mv[i][0] = lastMv[d][i][0] = vector(lastMv[d][i][0], f);
          m[d].mv[i][1] = vector(lastMv[d][i][1] / 2, f);
          lastMv[d][i][1] = m[d].mv[i][1] * 2;
        }
      } else {
        int x = vector(lastMv[d][0][0], f), y = vector(lastMv[d][0][1], f);
        m[d].mv[0][0] = lastMv[d][0][0] = lastMv[d][1][0] = x; m[d].mv[0][1] = lastMv[d][0][1] = lastMv[d][1][1] = y;
      }
    }
  } else {                                                   /* the vectors of the same place in the next picture, shortened */
    int kind = v.kind[mb];
    if (kind & FIELDS) {
      m[0].kind = m[1].kind = FIELDS;
      int t = v.tick ? v.tick : 1;
      i64 past = nearest64(v.refTime - v.gap, t), gp = (nearest64(v.refTime, t) - past) * 2, gb = (nearest64(v.refTime - v.gap + v.gapB, t) - past) * 2;
      for (int i = 0; i < 2; i++) {
        int from = v.field[mb] >> i & 1, off = s.topFirst ? i - from : from - i;
        int tp = (int)gp + off, tb = (int)gb + off;
        if (!tp) tp = 1;
        m[0].field[i] = from; m[1].field[i] = i;
        for (int k = 0; k < 2; k++) {
          int c = v.fmv[mb][i][k], e = k ? dy : dx;
          m[0].mv[i][k] = divided(c, tb, tp) + e;
          m[1].mv[i][k] = e ? m[0].mv[i][k] - c : divided(c, tb - tp, tp);
        }
      }
    } else {
      /* quarter pixels: always in four parts (as the standard says; DivX did not) */
      if ((kind & FOUR) || (v.quarter && v.divx < 0)) m[0].kind = m[1].kind = FOUR;
      for (int i = 0; i < 4; i++) for (int k = 0; k < 2; k++) {
        int c = v.mv[mb][i][k], e = k ? dy : dx;
        m[0].mv[i][k] = divided(c, v.gapB, v.gap) + e;
        m[1].mv[i][k] = e ? m[0].mv[i][k] - c : divided(c, v.gapB - v.gap, v.gap);
      }
    }
  }
  if (failed) return 0;
  if (uses & 1) predict(s.past, &m[0], mbx, mby, 0);
  if (uses & 2) predict(s.next, &m[1], mbx, mby, uses == 3);
  return residual(mbx, mby, cbp, fieldDct);
}

/* ------------------------------------------------------------------ one picture */
static int resyncZeros(void) { return s.type == I ? 16 : s.type == B ? 15 + most(most(s.fcode, s.bcode), 2) : 15 + s.fcode; }

/** Is a marker next (a new video packet starts there)? Returns how many bits to leave out before it, or 0. */
static int markerNext(void) {
  int fill = 8 - (in.pos & 7);
  if (show(fill) != (1u << (fill - 1)) - 1) return 0;
  int at = in.pos;
  in.pos += fill;
  int yes = show(resyncZeros() + 1) == 1;
  in.pos = at;
  return yes ? fill : 0;
}
static int bitsFor(int n) { int b = 0; while (n >> b) b++; return b; }

static int packetHeader(void) {
  in.pos += resyncZeros() + 1;
  int mb = get(most(1, bitsFor(v.mbs - 1)));
  int q = get(5);
  if (q) s.q = q;
  if (get(1)) {
    while (get(1)) if (in.pos >= in.end) return -1;
    in.pos += 1 + v.tickBits + 1 + 2 + 3;
    if (s.type == S && v.points) globalStart();
    if (s.type != I) in.pos += 3;
    if (s.type == B) in.pos += 3;
  }
  return mb;
}

/** Decodes all macroblocks. What is broken or missing is taken from the picture before. */
static void body(void) {
  int mb = 0;
  s.start = 0; failed = 0;
  __builtin_memset(lastMv, 0, sizeof lastMv);
  while (mb < v.mbs) {
    int ok = !failed && (s.type == B ? macroblockB(mb) : macroblock(mb)) && in.pos <= in.end;
    if (ok) mb++;
    int fill = v.resync ? markerNext() : 0, at = 0;
    if (!ok) {
      __builtin_memset(block, 0, sizeof block);
      failed = 0;
      /* go on at the next marker, if there is one */
      if (v.resync) for (in.pos = (in.pos + 7) & ~7; in.pos + 40 < in.end; in.pos += 8) if (show(resyncZeros() + 1) == 1) { at = 1; break; }
      fill = 0;
      if (!at) break;
    }
    if (!fill && !at) continue;
    in.pos += fill;
    int go = packetHeader();
    if (go < 0 || go >= v.mbs || (!at && go < mb)) break;
    if (go < mb) { mb = go; }
    for (; mb < go; mb++) {
      if (s.type != B) { v.kind[mb] = SKIPPED; __builtin_memset(v.mv[mb], 0, sizeof v.mv[mb]); }
      if (s.past) copyMb(s.past, mb % v.mbw, mb / v.mbw);
    }
    s.start = mb;
    __builtin_memset(lastMv, 0, sizeof lastMv);
  }
  for (; mb < v.mbs; mb++) {
    if (s.type != B) { v.kind[mb] = SKIPPED; __builtin_memset(v.mv[mb], 0, sizeof v.mv[mb]); }
    if (s.past) copyMb(s.past, mb % v.mbw, mb / v.mbw);
  }
}

static int freePicture(void) {
  for (int i = 0; i < PICTURES; i++) {
    int used = i == v.past || i == v.next;
    for (int k = 0; k < shownCount; k++) used |= shown[k] == i;
    if (!used) return i;
  }
  return -1;
}

static void picture_(void) {
  if (!v.width) return;
  s.type = get(2);
  int seconds = 0;
  while (get(1)) { if (++seconds > 100000 || in.pos >= in.end) return; }
  in.pos++;
  int ticks = get(v.tickBits);
  in.pos++;
  i64 time;
  if (s.type != B) {
    v.lastBase = v.baseTime; v.baseTime += seconds;
    time = v.baseTime * v.ticks + ticks;
  } else time = (v.lastBase + seconds) * v.ticks + ticks;
  if (!get(1)) {                                             /* "nothing new": also the empty place after two pictures in one packet */
    if (v.waiting) { show_(v.next); v.waiting = 0; }
    return;
  }
  if (s.type != B) { v.gap = (int)(time - v.refTime); v.refTime = time; }
  else {
    v.gapB = v.gap - (int)(v.refTime - time);
    v.lowDelay = 0;
    /* right after a jump the picture before is missing, and then the distances mean nothing */
    int alone = v.past < 0 || v.next < 0 || v.gap <= 0 || v.gapB <= 0 || v.gapB >= v.gap;
    if (!v.tick && !alone) v.tick = v.gapB;
    if (alone || hurried) { show_(-1); return; }
  }
  if (s.type == S && !v.gmc) { show_(-1); return; }
  s.rounding = s.type == P || s.type == S ? get(1) : 0;
  static const u8 limit[8] = { 99, 13, 15, 17, 19, 21, 23, 0 };
  s.dcLimit = limit[get(3)];
  if (v.interlaced) { s.topFirst = get(1); s.altScan = get(1); }
  if (s.type == S && v.points) globalStart(); else if (s.type == S) { s.a[0] = s.b[1] = 2 << v.accuracy; s.a[1] = s.b[0] = s.o[0] = s.o[1] = s.oc[0] = s.oc[1] = 0; s.shift = 0; }
  s.q = get(5);
  if (!s.q) s.q = 1;
  s.fcode = s.bcode = 1;
  if (s.type != I) s.fcode = most(1, get(3));
  if (s.type == B) s.bcode = most(1, get(3));
  if ((s.type == P || s.type == S) && v.next < 0) { show_(-1); return; }
  int to = freePicture();
  if (to < 0) return;
  s.to = &v.pic[to];
  if (s.type == B) {
    s.past = &v.pic[v.past]; s.next = &v.pic[v.next];
    body();
    show_(to);
    return;
  }
  s.past = v.next < 0 ? 0 : &v.pic[v.next];
  body();
  if (v.waiting) show_(v.next);
  v.past = v.next; v.next = to;
  v.waiting = !v.lowDelay;
  if (v.lowDelay) show_(to);
}

/* ------------------------------------------------------------------ headers */
static int problem;                                         /* why it cannot be shown: 1 kind of MPEG-4, 2 size, 3 memory */

static void matrix(u8 *m, const u8 *standard) {
  for (int i = 0; i < 64; i++) m[i] = standard[i];
  if (!get(1)) return;
  int last = 8, i = 0;
  for (; i < 64; i++) { int x = get(8); if (!x) break; last = x; m[zigzag[i]] = x; }
  for (; i < 64; i++) m[zigzag[i]] = last;
}

static void readHeader(void) {
  static const u8 par[6][2] = { {1,1},{1,1},{12,11},{10,11},{16,11},{40,33} };
  int version = 1, w, h, shape;
  in.pos += 1 + 8;
  if (get(1)) { version = get(4); in.pos += 3; }
  int aspect = get(4), pw = 1, ph = 1;
  if (aspect == 15) { pw = get(8); ph = get(8); } else if (aspect < 6) { pw = par[aspect][0]; ph = par[aspect][1]; }
  if (get(1)) {
    in.pos += 2;
    v.lowDelay = get(1);
    if (get(1)) in.pos += 79;
  }
  shape = get(2);
  if (shape) { problem = 1; return; }
  in.pos++;
  v.ticks = get(16);
  if (!v.ticks) v.ticks = 1;
  in.pos++;
  v.tickBits = most(1, bitsFor(v.ticks - 1));
  if (get(1)) v.tick = get(v.tickBits);
  in.pos++; w = get(13); in.pos++; h = get(13); in.pos++;
  v.interlaced = get(1);
  in.pos++;
  int sprite = get(version == 1 ? 1 : 2);
  v.gmc = sprite == 2; v.points = v.accuracy = 0;
  if (sprite == 1 || sprite == 3) { problem = 1; return; }
  if (v.gmc) { v.points = get(6); v.accuracy = get(2); if (get(1) || v.points > 3) { problem = 1; return; } }
  if (get(1)) { problem = 1; return; }                       /* more than 8 bits */
  v.mpegQuant = get(1);
  if (v.mpegQuant) { matrix(v.intraQ, intraMatrix); matrix(v.interQ, interMatrix); }
  v.quarter = version != 1 ? get(1) : 0;
  if (!get(1)) { problem = 1; return; }                      /* complexity estimation */
  v.resync = !get(1);
  v.partitioned = get(1);
  if (v.partitioned) { problem = 1; return; }
  if (!w || !h || w > 4096 || h > 4096) { problem = 2; return; }
  v.parW = pw ? pw : 1; v.parH = ph ? ph : 1;
  problem = 0;
  if (w == v.width && h == v.height) return;
  if (v.width) { problem = 2; return; }                      /* it never changes in an AVI file: this header is broken */
  int mbw = (w + 15) >> 4, mbh = (h + 15) >> 4, n = mbw * mbh;
  for (int i = 0; i < PICTURES; i++) {
    u8 *p = take(n * 384);
    if (!p) { problem = 3; return; }
    v.pic[i].plane[0] = p; v.pic[i].plane[1] = p + n * 256; v.pic[i].plane[2] = p + n * 320;
  }
  v.kind = take(n); v.field = take(n); v.q = take(n); v.mv = take(n * sizeof *v.mv); v.fmv = take(n * sizeof *v.fmv);
  v.dc = take(n * sizeof *v.dc); v.ac = take(n * sizeof *v.ac); rgbaOut = take(w * h * 4);
  if (!v.kind || !v.field || !v.q || !v.mv || !v.fmv || !v.dc || !v.ac || !rgbaOut) { problem = 3; return; }
  v.mbw = mbw; v.mbh = mbh; v.mbs = n; v.stride = mbw * 16; v.width = w; v.height = h;
  v.past = v.next = -1; v.waiting = 0;
}

/** The header is in front of every key picture. When a later one is broken, the first one stays in use. */
static void videoHeader(void) {
  static __typeof__(v) before;
  before = v;
  readHeader();
  if (problem && before.width) { v = before; problem = 0; }
}

static int number(const u8 *p, const u8 *end, int *n) { int k = 0; *n = 0; while (p + k < end && p[k] >= '0' && p[k] <= '9' && k < 8) *n = *n * 10 + p[k++] - '0'; return k; }
/** "DivX503b1393p", "DivX501Build413", "XviD0046": who made it. */
static void maker(const u8 *p, const u8 *end) {
  int n, k;
  if (end - p < 7) return;
  if (p[0] == 'D' && p[1] == 'i' && p[2] == 'v' && p[3] == 'X') {
    k = number(p + 4, end, &n);
    if (!k) return;
    v.divx = n; p += 4 + k;
    if (p < end && *p == 'b') p++; else if (p + 5 <= end && p[0] == 'B') p += 5;
    if (number(p, end, &n)) v.divxBuild = n;
  } else if (p[0] == 'X' && p[1] == 'v' && p[2] == 'i' && p[3] == 'D' && number(p + 4, end, &n)) { v.xvid = n; v.divx = -1; }
}

/* ------------------------------------------------------------------ what the page calls */
/** Room for a packet of `size` bytes. */
EXPORT u8 *input(int size) {
  if (!in.p || size + AFTER > in.room) {
    in.room = size + size / 2 + AFTER;
    in.p = take(in.room);
  }
  in.size = size;
  if (in.p) __builtin_memset(in.p + size, 0, AFTER);
  return in.p;
}
/** After a jump: forgets the pictures, not the header. */
EXPORT void restart(void) { v.past = v.next = -1; v.waiting = 0; shownCount = 0; v.gap = 0; }

/** Behind the sound, or on the way to a place in the video. */
EXPORT void hurry(int on) { hurried = on; }

/** Decodes the packet; returns how many results there are (see `result`), or -1 when this video cannot be decoded. */
EXPORT int decode(void) {
  tables();
  if (!v.divx) v.divx = v.xvid = -1;
  shownCount = 0;
  const u8 *p = in.p; int n = in.size;
  for (int i = 0; i + 4 <= n; i++) {
    if (p[i] || p[i + 1] || p[i + 2] != 1) continue;
    int what = p[i + 3], to = i + 4;
    while (to + 3 <= n && (p[to] || p[to + 1] || p[to + 2] > 1)) to++;      /* the next one, or the zeros before it */
    if (to + 3 > n) to = n;
    in.pos = (i + 4) * 8; in.end = to * 8;
    if (what >= 0x20 && what <= 0x2f) videoHeader();
    else if (what == 0xb2) maker(p + i + 4, p + to);
    else if (what == 0xb3) { int h = get(5), m = get(6); in.pos++; v.baseTime = (h * 60 + m) * 60 + (int)get(6); }
    else if (what == 0xb6) { if (problem) return -1; picture_(); }
    i = to - 1;
  }
  return problem ? -1 : shownCount;
}
/** The last picture may still be waiting when the video is over. */
EXPORT int finish(void) {
  shownCount = 0;
  if (v.waiting) { show_(v.next); v.waiting = 0; }
  return shownCount;
}
/** 0 width, 1 height, 2 and 3 shape of a pixel, 4 why not, 5 a picture is waiting for the next packet. */
EXPORT int info(int what) { return what == 0 ? v.width : what == 1 ? v.height : what == 2 ? v.parW : what == 3 ? v.parH : what == 4 ? problem : v.waiting; }

/** Result i as RGBA, or 0 when that picture could not be made. */
EXPORT u8 *result(int i) {
  if (i < 0 || i >= shownCount || shown[i] < 0) return 0;
  const Picture *pic = &v.pic[shown[i]];
  int w = v.width, st = v.stride;
  for (int y = 0; y < v.height; y++) {
    const u8 *Y = pic->plane[0] + y * st, *U = pic->plane[1] + (y >> 1) * (st >> 1), *V = pic->plane[2] + (y >> 1) * (st >> 1);
    u8 *restrict o = rgbaOut + y * w * 4;
    static i16 u[4112], w_[4112];
    for (int x = 0; x < (w + 1) >> 1; x++) { u[2 * x] = u[2 * x + 1] = U[x] - 128; w_[2 * x] = w_[2 * x + 1] = V[x] - 128; }
    for (int x = 0; x < w; x++) {
      int c = 298 * (Y[x] - 16) + 128, r = (c + 409 * w_[x]) >> 8, g = (c - 100 * u[x] - 208 * w_[x]) >> 8, b = (c + 516 * u[x]) >> 8;
      r = r < 0 ? 0 : r; g = g < 0 ? 0 : g; b = b < 0 ? 0 : b;
      o[4 * x] = r > 255 ? 255 : r; o[4 * x + 1] = g > 255 ? 255 : g; o[4 * x + 2] = b > 255 ? 255 : b; o[4 * x + 3] = 255;
    }
  }
  return rgbaOut;
}

#ifdef NATIVE
/* mpeg4 <packets> <yuv>: packets = 4 bytes length + data each; writes every result as I420 (-1: skipped). For the tests. */
int main(int argc, char **argv) {
  FILE *f = fopen(argv[1], "rb"), *o = argc > 2 ? fopen(argv[2], "wb") : 0;
  u32 n; int packets = 0, pictures = 0, missing = 0;
  while (fread(&n, 4, 1, f) == 1) {
    u8 *p = input(n);
    if (fread(p, 1, n, f) != n) break;
    int k = decode();
    packets++;
    if (k < 0) { printf("problem %d\n", problem); return 1; }
  out:
    for (int i = 0; i < k; i++) {
      if (shown[i] < 0) { missing++; continue; }
      pictures++;
      if (o) for (int c = 0; c < 3; c++) for (int y = 0; y < (c ? (v.height + 1) / 2 : v.height); y++)
        fwrite(v.pic[shown[i]].plane[c] + y * (c ? v.stride / 2 : v.stride), 1, c ? (v.width + 1) / 2 : v.width, o);
      if (argc > 3) result(i);
    }
    if (feof(f)) break;
    int c = fgetc(f); if (c == EOF) { k = finish(); goto out; } ungetc(c, f);
  }
  printf("%d packets, %d pictures, %d missing, %dx%d, divx %d b%d xvid %d\n", packets, pictures, missing, v.width, v.height, v.divx, v.divxBuild, v.xvid);
  return 0;
}
#endif
