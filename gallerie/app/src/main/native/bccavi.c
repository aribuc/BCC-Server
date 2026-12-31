/*
 * What the app calls (Native.kt): pictures of DivX and Xvid videos (mpeg4.c) and AC-3 sound (ac3.c).
 * Built by bauen.sh with clang alone: no NDK, no libc, no imports; memory comes straight from the kernel.
 *
 * mpeg4.c is the same file as on the NAS website and keeps its state in global variables, because there every video has an
 * instance of its own. Here several videos share them: the state of the video that is not in use is put aside (see `use`).
 * That is why Native.kt lets only one call for pictures in at a time.
 */
#define PART
#include "mpeg4.c"
#include "ac3.h"

#define JAVA(type, name) __attribute__((visibility("default"))) type Java_de_bcc_fotos_avi_Native_##name
typedef const void *const *const *Env;                      /* the table of JNI functions; numbers from the JNI specification */
typedef void *Obj;
typedef i64 jlong;
#define ADDRESS(env, buf) ((u8 *(*)(Env, Obj))(*(env))[230])(env, buf)
#define CAPACITY(env, buf) ((jlong (*)(Env, Obj))(*(env))[231])(env, buf)

void *memset(void *d, int v, unsigned long n) { u8 *p = d; while (n--) *p++ = (u8)v; return d; }
void *memcpy(void *restrict d, const void *restrict s, unsigned long n) { u8 *restrict p = d; const u8 *restrict q = s; while (n--) *p++ = *q++; return d; }

/* ------------------------------------------------------------------ memory */
/** Fresh pages, all zero; 0 = there is none. */
static void *map(unsigned long n) {
  long r;
#if defined __aarch64__
  register long x8 __asm__("x8") = 222, x0 __asm__("x0") = 0, x1 __asm__("x1") = (long)n, x2 __asm__("x2") = 3, x3 __asm__("x3") = 0x22, x4 __asm__("x4") = -1, x5 __asm__("x5") = 0;
  __asm__ volatile("svc 0" : "+r"(x0) : "r"(x8), "r"(x1), "r"(x2), "r"(x3), "r"(x4), "r"(x5) : "memory", "cc");
  r = x0;
#elif defined __x86_64__
  register long r10 __asm__("r10") = 0x22, r8 __asm__("r8") = -1, r9 __asm__("r9") = 0;
  __asm__ volatile("syscall" : "=a"(r) : "0"(9L), "D"(0L), "S"(n), "d"(3L), "r"(r10), "r"(r8), "r"(r9) : "rcx", "r11", "memory");
#else
#error "unknown processor"
#endif
  return r < 0 && r > -4096 ? 0 : (void *)r;
}
static void unmap(void *p, unsigned long n) {
#if defined __aarch64__
  register long x8 __asm__("x8") = 215, x0 __asm__("x0") = (long)p, x1 __asm__("x1") = (long)n;
  __asm__ volatile("svc 0" : "+r"(x0) : "r"(x8), "r"(x1) : "memory", "cc");
#else
  long r;
  __asm__ volatile("syscall" : "=a"(r) : "0"(11L), "D"(p), "S"(n) : "rcx", "r11", "memory");
#endif
}

/* ------------------------------------------------------------------ several videos at once */
/** everything mpeg4.c remembers from one call to the next */
#define STATE(F) F(in) F(v) F(s) F(shown) F(shownCount) F(hurried) F(rgbaOut) F(block) F(failed) F(lastMv) F(problem)
#define PIECES 64
typedef struct {
#define FIELD(x) __typeof__(x) x;
  STATE(FIELD)
  struct { void *p; unsigned long n; } piece[PIECES];
  int pieces;
} Film;
static Film *now;

static void use(Film *f) {
  if (f == now) return;
#define AWAY(x) __builtin_memcpy(&now->x, &x, sizeof x);
#define BACK(x) __builtin_memcpy(&x, &f->x, sizeof x);
  if (now) { STATE(AWAY) }
  STATE(BACK)
  now = f;
}
static void *take(u32 n) {
  if (!now || now->pieces >= PIECES) return 0;
  void *p = map(n);
  if (p) { now->piece[now->pieces].p = p; now->piece[now->pieces++].n = n; }
  return p;
}

JAVA(jlong, filmOpen)(Env env, Obj c) { return (jlong)map(sizeof(Film)); }
JAVA(void, filmClose)(Env env, Obj c, jlong film) {
  Film *f = (Film *)film;
  if (f == now) now = 0;
  for (int i = 0; i < f->pieces; i++) unmap(f->piece[i].p, f->piece[i].n);
  unmap(f, sizeof *f);
}
/** Decodes the packet at data[from]; see decode() */
JAVA(int, filmDecode)(Env env, Obj c, jlong film, Obj data, int from, int size) {
  const u8 *p = ADDRESS(env, data);
  if (!p || from < 0 || size < 0 || size > 64 << 20 || from + (jlong)size > CAPACITY(env, data)) return -1;
  use((Film *)film);
  u8 *to = input(size);
  if (!to) { problem = 3; return -1; }
  __builtin_memcpy(to, p + from, size);
  return decode();
}
JAVA(int, filmFinish)(Env env, Obj c, jlong film) { use((Film *)film); return finish(); }
JAVA(void, filmRestart)(Env env, Obj c, jlong film) { use((Film *)film); restart(); }
JAVA(void, filmHurry)(Env env, Obj c, jlong film, int on) { use((Film *)film); hurry(on); }
JAVA(int, filmInfo)(Env env, Obj c, jlong film, int what) { use((Film *)film); return info(what); }
/** Writes result i as RGBA to `to`; 0 = that picture could not be made. */
JAVA(int, filmPicture)(Env env, Obj c, jlong film, int i, Obj to) {
  use((Film *)film);
  u8 *p = ADDRESS(env, to), *own = rgbaOut;
  if (!p || CAPACITY(env, to) < (jlong)v.width * v.height * 4) return 0;
  rgbaOut = p;
  int ok = result(i) != 0;
  rgbaOut = own;
  return ok;
}

/* ------------------------------------------------------------------ sound */
JAVA(jlong, soundOpen)(Env env, Obj c) { return (jlong)map(ac3Size()); }
JAVA(void, soundClose)(Env env, Obj c, jlong sound) { unmap((void *)sound, ac3Size()); }
JAVA(void, soundRestart)(Env env, Obj c, jlong sound) { ac3Restart((Ac3 *)sound); }
/** One frame at data[from] -> 1536 samples left and right (6144 bytes); 0 = it was broken. */
JAVA(int, soundDecode)(Env env, Obj c, jlong sound, Obj data, int from, int size, Obj to, int at) {
  const u8 *p = ADDRESS(env, data);
  u8 *o = ADDRESS(env, to);
  if (!p || !o || from < 0 || size < 0 || at < 0 || at & 1 || from + (jlong)size > CAPACITY(env, data) || at + 6144LL > CAPACITY(env, to)) return 0;
  return ac3Decode((Ac3 *)sound, p + from, size, (i16 *)(o + at));
}
