// BOXP-1539（Obsidian Projects/codex-drive-backup/spec.md §7-7c）: 木を歩き、全部の inode の「属性と中身のハッシュ」を台帳に書く。
// 控えの前に稼働中の home で 1 回、隔離復元した側で 1 回、同じこの道具で読み、home-compare.clj で突き合わせる。
// ログに名前は出さない。フォルダの中身は「名前と inode 番号の一覧」のハッシュ。
// 稼働中の home を読むので、O_DIRECT で読み（メモリの読み置きを汚さない）、毎秒の量と回数に上限をかける。木には書かない。
//
// 使い方: home-manifest ROOT OUT PREV|- THREADS MB毎秒 回数毎秒
//   PREV    前の台帳。属性が全部同じファイルは前のハッシュを使い、変わった物だけ読む。
//           途中で切れた時は、5 分ごとに書く OUT.part を PREV に渡せば続きになる。
//   HOT_SEC （環境変数、既定 300）ctime がこの秒数より新しい物は、書かれている途中とみて印 1 を付ける。
//           0 は「動かない木」。名前が見えるのに開けない物は、歩く間に消えたのではなく、読めない物とする。
//   SAVE_SEC（環境変数、既定 300）OUT.part を書く間隔。
// 終わり方: 0 = 全部読めた、3 = 読めない物があった、1・2 = 動かせなかった。
// 組み立て: gcc -O2 -pthread home-manifest.c /usr/lib/x86_64-linux-gnu/libcrypto.so.3（image に OpenSSL のヘッダは無い）
//
// 形式（ビッグエンディアン）: 先頭 64 バイト = "HOMEMAN1"・件数 u64・作った時刻 ns i64・残り 0。続けて 1 件 64 バイト、inode の順:
//   inode u64・大きさ u64・mtime ns i64・ctime ns i64・mode u32・uid u32・gid u32・印 u32・SHA-256 の先頭 16 バイト
//   印: 1 = 中身を比べない（読む間に変わった、または直前まで書かれていた） 2 = 読めなかった
// 記録の後ろに、先頭が SQLite の印のファイルの場所（ROOT からの相対、NUL 区切り）を並べる（OUT.part には無い）。
#define _GNU_SOURCE
#include <dirent.h>
#include <endian.h>
#include <errno.h>
#include <fcntl.h>
#include <pthread.h>
#include <stdint.h>
#include <stdio.h>
#include <stdlib.h>
#include <string.h>
#include <sys/mman.h>
#include <sys/stat.h>
#include <time.h>
#include <unistd.h>

extern int SHA256_Init(void *), SHA256_Update(void *, const void *, size_t), SHA256_Final(unsigned char *, void *);

typedef struct __attribute__((packed)) {
  uint64_t ino, size;
  int64_t mtime, ctime;
  uint32_t mode, uid, gid, flag;
  uint8_t hash[16];
} rec;
_Static_assert(sizeof(rec) == 64, "rec");
typedef struct { uint64_t opaque[32]; } sha; // SHA256_CTX は 112 バイト
typedef struct { char *name; uint64_t ino; uint8_t type; } entry;
typedef struct { char *path; struct stat st; } todo;
enum { OK = 0, HOT = 1, UNREADABLE = 2, CHUNK = 1 << 20 };

static int64_t hot_ns = 300 * 1000000000LL;
static dev_t dev;
static size_t root_len;
static FILE *dbs;
static char *db_list;
static size_t db_len;
static double rate, iops, next_slot;
static pthread_mutex_t queue_mu = PTHREAD_MUTEX_INITIALIZER, rec_mu = PTHREAD_MUTEX_INITIALIZER;
static pthread_mutex_t rate_mu = PTHREAD_MUTEX_INITIALIZER, seen_mu = PTHREAD_MUTEX_INITIALIZER;
static pthread_cond_t queue_cv = PTHREAD_COND_INITIALIZER;
static todo *queue;
static size_t queue_n, queue_cap;
static int busy, finished;
static rec *recs;
static size_t rec_n, rec_cap;
static const rec *prev;
static size_t prev_n;
static uint64_t *seen_set;
static size_t seen_cap = 1 << 16, seen_n;
static _Atomic long n_files, n_dirs, n_links, n_other, n_hashed, n_bytes, n_reused, n_hot, n_gone, n_err, n_db;

static void *must(void *p) { if (!p) { perror("memory"); exit(1); } return p; }
static int64_t ns(struct timespec t) { return t.tv_sec * 1000000000LL + t.tv_nsec; }
static int64_t now(clockid_t c) { struct timespec t; clock_gettime(c, &t); return ns(t); }
static double mono(void) { return now(CLOCK_MONOTONIC) / 1e9; }

static void throttle(double bytes) {
  pthread_mutex_lock(&rate_mu);
  double n = mono();
  if (next_slot < n) next_slot = n;
  double wait = next_slot - n;
  next_slot += bytes / rate + 1 / iops;
  pthread_mutex_unlock(&rate_mu);
  if (wait > 0) usleep(wait * 1e6);
}

static void push(char *path, const struct stat *s) {
  pthread_mutex_lock(&queue_mu);
  if (queue_n == queue_cap) queue = must(realloc(queue, (queue_cap = queue_cap ? queue_cap * 2 : 4096) * sizeof *queue));
  queue[queue_n++] = (todo){path, *s};
  pthread_cond_signal(&queue_cv);
  pthread_mutex_unlock(&queue_mu);
}

static void emit(const struct stat *s, uint32_t flag, const uint8_t *hash) {
  rec r = {s->st_ino, s->st_size, ns(s->st_mtim), ns(s->st_ctim), s->st_mode, s->st_uid, s->st_gid, flag, {0}};
  if (hash) memcpy(r.hash, hash, sizeof r.hash);
  if (flag == HOT) n_hot++;
  if (flag == UNREADABLE) n_err++;
  pthread_mutex_lock(&rec_mu);
  if (rec_n == rec_cap) recs = must(realloc(recs, (rec_cap = rec_cap ? rec_cap * 2 : 1 << 16) * sizeof *recs));
  recs[rec_n++] = r;
  pthread_mutex_unlock(&rec_mu);
}

// 名前が 2 つ以上ある物（ハードリンク）を 2 度読まないための集合。
static size_t slot(uint64_t ino) {
  size_t i = ino * 0x9E3779B97F4A7C15ull % seen_cap;
  while (seen_set[i] && seen_set[i] != ino) i = (i + 1) % seen_cap;
  return i;
}
static int seen(const struct stat *s) {
  if (s->st_nlink < 2) return 0;
  pthread_mutex_lock(&seen_mu);
  if (seen_n * 2 > seen_cap) {
    uint64_t *old = seen_set;
    size_t old_cap = seen_cap;
    seen_set = must(calloc(seen_cap *= 2, sizeof *seen_set));
    for (size_t i = 0; i < old_cap; i++) if (old[i]) seen_set[slot(old[i])] = old[i];
    free(old);
  }
  size_t i = slot(s->st_ino);
  int found = seen_set[i] != 0;
  if (!found) { seen_set[i] = s->st_ino; seen_n++; }
  pthread_mutex_unlock(&seen_mu);
  return found;
}

static const rec *in_prev(const struct stat *s) {
  size_t lo = 0, hi = prev_n;
  while (lo < hi) { size_t mid = (lo + hi) / 2; if (be64toh(prev[mid].ino) < s->st_ino) lo = mid + 1; else hi = mid; }
  if (lo == prev_n) return 0;
  rec p = prev[lo];
  return be64toh(p.ino) == s->st_ino && be64toh(p.size) == (uint64_t)s->st_size && (int64_t)be64toh(p.mtime) == ns(s->st_mtim) &&
         (int64_t)be64toh(p.ctime) == ns(s->st_ctim) && be32toh(p.mode) == s->st_mode && be32toh(p.uid) == s->st_uid &&
         be32toh(p.gid) == s->st_gid && !p.flag ? &prev[lo] : 0;
}

static int same(const struct stat *a, const struct stat *b) {
  return a->st_ino == b->st_ino && a->st_size == b->st_size && ns(a->st_mtim) == ns(b->st_mtim) && ns(a->st_ctim) == ns(b->st_ctim);
}
static int vanished(void) { return errno == ENOENT && hot_ns && ++n_gone; } // 歩く間に消えた
static int hot(const struct stat *s) { return now(CLOCK_REALTIME) - ns(s->st_ctim) < hot_ns; }

static int open_quiet(int d, const char *name, int flags) { // atime を変えない開き方から順に試す
  int f = openat(d, name, flags | O_NOATIME);
  return f < 0 && errno == EPERM ? openat(d, name, flags) : f;
}

static int open_file(int d, const char *name) {
  int f = open_quiet(d, name, O_RDONLY | O_NOFOLLOW | O_DIRECT);
  return f < 0 && errno == EINVAL ? open_quiet(d, name, O_RDONLY | O_NOFOLLOW) : f;
}

static void note_db(const char *path, const char *name, const uint8_t *head, ssize_t k) {
  if (k < 16 || memcmp(head, "SQLite format 3", 16)) return;
  const char *rel = path + root_len; // 空か、「/」で始まる
  n_db++;
  flockfile(dbs);
  fprintf(dbs, "%s%s%s", rel + (*rel == '/'), *rel ? "/" : "", name);
  fputc(0, dbs);
  funlockfile(dbs);
}

// 全部は読まない物も、SQLite かどうかは先頭で見る（SQLite の大きさは必ず 512 の倍数）。読めなければ 0
static int peek(int d, const char *path, const char *name, const struct stat *s, uint8_t *buf) {
  if (!s->st_size || s->st_size % 512) return 1;
  throttle(4096);
  int f = open_file(d, name);
  ssize_t k = f < 0 ? -1 : read(f, buf, 4096);
  note_db(path, name, buf, k);
  if (f >= 0) close(f);
  return k >= 0;
}

static void do_file(int d, const char *path, const char *name, const struct stat *s, uint8_t *buf) {
  if (seen(s)) { peek(d, path, name, s, buf); return; } // 2 つ目からの名前も、SQLite の一覧には入れる
  n_files++;
  const rec *p = in_prev(s);
  if (p || hot(s)) {
    if (!peek(d, path, name, s, buf)) { if (!vanished()) emit(s, UNREADABLE, 0); return; }
    // この後で書き換わっても誤らない。書けば ctime が変わるので、戻した側では「変わった」になり、このハッシュとは比べない
    if (p) n_reused++;
    emit(s, p ? OK : HOT, p ? p->hash : 0);
    return;
  }
  sha ctx;
  uint8_t hash[32];
  SHA256_Init(&ctx);
  int f = open_file(d, name); // 空のファイルも、開けることは確かめる
  if (f < 0) { if (!vanished()) emit(s, UNREADABLE, 0); return; }
  off_t left = s->st_size;
  ssize_t k = 1;
  while (left > 0 && k > 0) {
    throttle(left > CHUNK ? CHUNK : left < 4096 ? 4096 : left);
    if ((k = read(f, buf, CHUNK)) <= 0) break;
    if (left == s->st_size) note_db(path, name, buf, k);
    SHA256_Update(&ctx, buf, k);
    n_bytes += k;
    left -= k;
  }
  struct stat after;
  int changed = fstat(f, &after) || !same(s, &after);
  close(f);
  if (changed || left) { emit(s, k < 0 && !changed ? UNREADABLE : HOT, 0); return; }
  SHA256_Final(hash, &ctx);
  n_hashed++;
  emit(s, OK, hash);
}

static void do_link(int d, const char *name, const struct stat *s) {
  char target[4097];
  sha ctx;
  uint8_t hash[32];
  if (seen(s)) return;
  n_links++;
  ssize_t k = readlinkat(d, name, target, sizeof target);
  if (k < 0) { emit(s, UNREADABLE, 0); return; }
  SHA256_Init(&ctx);
  SHA256_Update(&ctx, target, k);
  SHA256_Final(hash, &ctx);
  emit(s, OK, hash);
}

static int by_name(const void *a, const void *b) { return strcmp(((const entry *)a)->name, ((const entry *)b)->name); } // バイト順

static void do_dir(const char *path, const struct stat *listed, uint8_t *buf) {
  struct stat before, after;
  int d = open_quiet(AT_FDCWD, path, O_RDONLY | O_DIRECTORY | O_NOFOLLOW);
  if (d < 0) { if (!vanished()) emit(listed, UNREADABLE, 0); return; }
  DIR *D = must(fdopendir(d));
  fstat(d, &before);
  entry *e = 0;
  size_t n = 0, cap = 0;
  errno = 0;
  for (struct dirent *x; (x = readdir(D));) {
    if (!strcmp(x->d_name, ".") || !strcmp(x->d_name, "..")) continue;
    if (n == cap) e = must(realloc(e, (cap = cap ? cap * 2 : 64) * sizeof *e));
    e[n++] = (entry){must(strdup(x->d_name)), x->d_ino, x->d_type};
  }
  int failed = errno;
  fstat(d, &after);
  if (n) qsort(e, n, sizeof *e, by_name);
  sha ctx;
  uint8_t hash[32];
  SHA256_Init(&ctx);
  for (size_t i = 0; i < n; i++) {
    uint64_t ino = htobe64(e[i].ino);
    SHA256_Update(&ctx, e[i].name, strlen(e[i].name) + 1);
    SHA256_Update(&ctx, &ino, sizeof ino);
  }
  SHA256_Final(hash, &ctx);
  n_dirs++;
  uint32_t flag = failed ? UNREADABLE : !same(&before, &after) || hot(&before) ? HOT : OK;
  emit(&before, flag, flag ? 0 : hash);
  for (size_t i = 0; i < n; free(e[i++].name)) {
    struct stat s;
    if (fstatat(d, e[i].name, &s, AT_SYMLINK_NOFOLLOW)) {
      if (vanished()) continue;
      // 名前は見えるのに属性も読めない（inode が壊れている、など）。落とすと「消えた」に見えるので、番号と種類だけで残す。
      s = (struct stat){.st_ino = e[i].ino, .st_mode = DTTOIF(e[i].type)};
      emit(&s, UNREADABLE, 0);
      continue;
    }
    if (s.st_dev != dev) continue; // 上に別の物が付いている
    if (S_ISREG(s.st_mode)) do_file(d, path, e[i].name, &s, buf);
    else if (S_ISLNK(s.st_mode)) do_link(d, e[i].name, &s);
    else if (S_ISDIR(s.st_mode)) {
      char *p;
      if (asprintf(&p, "%s/%s", path, e[i].name) < 0) must(0);
      push(p, &s);
    } else if (!seen(&s)) { n_other++; emit(&s, OK, 0); }
  }
  free(e);
  closedir(D);
}

static void *worker(void *arg) {
  uint8_t *buf = 0;
  if (posix_memalign((void **)&buf, 4096, CHUNK)) must(0);
  for (;;) {
    pthread_mutex_lock(&queue_mu);
    while (!queue_n && busy) pthread_cond_wait(&queue_cv, &queue_mu);
    if (!queue_n) break;
    todo t = queue[--queue_n];
    busy++;
    pthread_mutex_unlock(&queue_mu);
    do_dir(t.path, &t.st, buf);
    free(t.path);
    pthread_mutex_lock(&queue_mu);
    if (!--busy) pthread_cond_broadcast(&queue_cv);
    pthread_mutex_unlock(&queue_mu);
  }
  finished = 1;
  pthread_cond_broadcast(&queue_cv);
  pthread_mutex_unlock(&queue_mu);
  free(buf);
  return arg;
}

static int unreached(const rec *r) { return r->flag == UNREADABLE && !r->ctime; } // 属性も読めなかった物
static int by_ino(const void *a, const void *b) { uint64_t x = ((const rec *)a)->ino, y = ((const rec *)b)->ino; return x < y ? -1 : x > y; }

static void save(const char *out, int final) {
  pthread_mutex_lock(&rec_mu);
  size_t n = rec_n, m = 0;
  rec *c = must(malloc((n + 1) * sizeof *c));
  memcpy(c, recs, n * sizeof *c);
  pthread_mutex_unlock(&rec_mu);
  qsort(c, n, sizeof *c, by_ino);
  for (size_t i = 0; i < n; i++) {
    if (!m || c[m - 1].ino != c[i].ino) c[m++] = c[i];
    else if (unreached(&c[m - 1])) c[m - 1] = c[i]; // 別の名前からは読めた
    else if (!unreached(&c[i])) c[m - 1].flag |= HOT; // 歩く間に inode が使い回された
  }
  for (rec *r = c; r < c + m; r++) {
    r->ino = htobe64(r->ino), r->size = htobe64(r->size), r->mtime = htobe64(r->mtime), r->ctime = htobe64(r->ctime);
    r->mode = htobe32(r->mode), r->uid = htobe32(r->uid), r->gid = htobe32(r->gid), r->flag = htobe32(r->flag);
  }
  uint64_t head[8] = {0, htobe64(m), htobe64(now(CLOCK_REALTIME))};
  memcpy(head, "HOMEMAN1", 8);
  // 別の名前に書き終えてから入れ替える。PREV として読んでいる OUT.part も、途中で止められた時の OUT.part も壊さない。
  char tmp[4096], part[4096];
  snprintf(tmp, sizeof tmp, "%s.tmp", out);
  snprintf(part, sizeof part, "%s.part", out);
  FILE *f = fopen(tmp, "w");
  if (!f || fwrite(head, sizeof head, 1, f) != 1 || fwrite(c, sizeof *c, m, f) != m ||
      (final && fwrite(db_list, 1, db_len, f) != db_len) || fflush(f) || fsync(fileno(f)) || fclose(f) ||
      rename(tmp, final ? out : part)) { perror("save"); exit(1); }
  if (final) unlink(part);
  free(c);
}

static void show(const char *what, double start) {
  printf("%s sec=%.0f files=%ld dirs=%ld links=%ld other=%ld hashed=%ld gb=%.2f reused=%ld hot=%ld gone=%ld err=%ld db=%ld\n", what,
         mono() - start, n_files, n_dirs, n_links, n_other, n_hashed, n_bytes / 1e9, n_reused, n_hot, n_gone, n_err, n_db);
  fflush(stdout);
}

int main(int argc, char **argv) {
  struct stat root, s;
  if (argc != 7) { fprintf(stderr, "usage: home-manifest ROOT OUT PREV|- THREADS MB_PER_S READS_PER_S\n"); return 2; }
  int threads = atoi(argv[4]);
  rate = atof(argv[5]) * 1e6, iops = atof(argv[6]);
  if (threads < 1 || threads > 256 || rate <= 0 || iops <= 0) { fprintf(stderr, "bad THREADS or rate\n"); return 2; }
  if (stat(argv[1], &root)) { perror("root"); return 1; }
  dev = root.st_dev, root_len = strlen(argv[1]), dbs = must(open_memstream(&db_list, &db_len));
  if (getenv("HOT_SEC")) hot_ns = atoll(getenv("HOT_SEC")) * 1000000000LL;
  if (strcmp(argv[3], "-")) {
    int f = open(argv[3], O_RDONLY);
    if (f < 0 || fstat(f, &s) || s.st_size < 64) { fprintf(stderr, "PREV cannot be read\n"); return 1; }
    const char *m = mmap(0, s.st_size, PROT_READ, MAP_PRIVATE, f, 0);
    if (m == MAP_FAILED || memcmp(m, "HOMEMAN1", 8)) { fprintf(stderr, "PREV is not a manifest\n"); return 1; }
    prev = (const rec *)(m + 64), prev_n = be64toh(((const uint64_t *)m)[1]);
    if (prev_n > (size_t)s.st_size / 64 - 1) { fprintf(stderr, "PREV is cut short\n"); return 1; }
  }
  seen_set = must(calloc(seen_cap, sizeof *seen_set));
  double start = mono(), shown = start, saved = start, every = getenv("SAVE_SEC") ? atof(getenv("SAVE_SEC")) : 300;
  push(must(strdup(argv[1])), &root);
  pthread_t t[256];
  for (int i = 0; i < threads; i++) if (pthread_create(&t[i], 0, worker, 0)) { perror("thread"); return 1; }
  for (int end = 0; !end;) {
    usleep(100000);
    pthread_mutex_lock(&queue_mu);
    end = finished;
    pthread_mutex_unlock(&queue_mu);
    if (mono() - shown > 60) { show("progress", start); shown = mono(); }
    if (mono() - saved > every) { save(argv[2], 0); saved = mono(); }
  }
  for (int i = 0; i < threads; i++) pthread_join(t[i], 0);
  if (fclose(dbs)) { perror("memory"); return 1; }
  save(argv[2], 1);
  show("done", start);
  return n_err ? 3 : 0;
}
