/*
 * A small read-only UDF reader (ECMA-167 / OSTA UDF 1.02 - 2.01 with plain partitions), enough for DVD and
 * Windows installation ISOs. Not handled: metadata partitions (UDF 2.50+, Blu-ray) and packet-written discs.
 * No FUSE in here, so it can be tested on any machine.
 */
#include <errno.h>
#include <stdint.h>
#include <stdio.h>
#include <stdlib.h>
#include <string.h>
#include <time.h>
#include <unistd.h>

#define BS 2048u
#define MAX_PARTS 4

typedef struct { uint64_t pos, len; int zero; } Extent;   /* pos = byte offset in the image */
typedef struct { uint32_t lbn; uint16_t part; } Icb;
typedef struct {
    uint64_t size; int isdir; time_t mtime;
    Extent *ext; size_t n;
    unsigned char *inl;                                     /* small files live inside their file entry */
} Node;

static int udf_fd = -1;
static uint32_t part_start[MAX_PARTS];                      /* by partition map index */
static unsigned part_count;
static Icb root_icb;

static unsigned le16(const unsigned char *p) { return p[0] | p[1] << 8; }
static uint32_t le32(const unsigned char *p) { return le16(p) | (uint32_t)le16(p + 2) << 16; }
static uint64_t le64(const unsigned char *p) { return le32(p) | (uint64_t)le32(p + 4) << 32; }

static int read_at(void *buf, size_t n, uint64_t pos) {
    unsigned char *p = buf;
    while (n) {
        ssize_t r = pread(udf_fd, p, n, (off_t)pos);
        if (r < 0 && errno == EINTR) continue;
        if (r <= 0) return -EIO;
        p += r; n -= (size_t)r; pos += (uint64_t)r;
    }
    return 0;
}
static int block(unsigned char *b, uint16_t part, uint32_t lbn) {
    if (part >= part_count) return -EIO;
    return read_at(b, BS, ((uint64_t)part_start[part] + lbn) * BS);
}

static void node_free(Node *n) { free(n->ext); free(n->inl); memset(n, 0, sizeof(*n)); }

static time_t stamp(const unsigned char *p) {
    struct tm t = {0};
    t.tm_year = (int)le16(p + 2) - 1900; t.tm_mon = p[4] - 1; t.tm_mday = p[5];
    t.tm_hour = p[6]; t.tm_min = p[7]; t.tm_sec = p[8];
    int tz = le16(p) & 0x0FFF; if (tz & 0x800) tz -= 0x1000;    /* minutes east of UTC */
    if (tz == -2047) tz = 0;
    return timegm(&t) - tz * 60;
}

/* Loads the file entry at [icb]. */
static int node_load(Icb icb, Node *n) {
    unsigned char b[BS], more[BS];
    memset(n, 0, sizeof(*n));
    if (block(b, icb.part, icb.lbn)) return -EIO;
    unsigned tag = le16(b), head, mtime;
    uint32_t l_ea, l_ad;
    if (tag == 261) { l_ea = le32(b + 168); l_ad = le32(b + 172); head = 176; mtime = 84; }
    else if (tag == 266) { l_ea = le32(b + 208); l_ad = le32(b + 212); head = 216; mtime = 92; }
    else return -EIO;
    if (l_ea > BS - head || l_ad > BS - head - l_ea) return -EIO;
    n->isdir = b[27] == 4;
    n->size = le64(b + 56);
    n->mtime = stamp(b + mtime);
    unsigned type = le16(b + 34) & 7;
    const unsigned char *ad = b + head + l_ea;
    if (type == 3) {
        if (n->size > l_ad) return -EIO;
        n->inl = malloc(l_ad ? l_ad : 1);
        if (!n->inl) return -ENOMEM;
        memcpy(n->inl, ad, l_ad);
        return 0;
    }
    if (type > 1) return -EIO;
    size_t step = type == 0 ? 8 : 16, cap = 0;
    uint32_t left = l_ad;
    uint16_t part = icb.part;
    for (int chain = 0; left >= step;) {
        uint32_t raw = le32(ad), len = raw & 0x3FFFFFFF, kind = raw >> 30, lbn = le32(ad + 4);
        uint16_t p = type == 0 ? part : (uint16_t)le16(ad + 8);
        if (!len) break;
        if (kind == 3) {                                    /* the list continues in another block */
            if (++chain > 4096 || block(more, p, lbn) || le16(more) != 258) goto bad;
            left = le32(more + 20);
            if (left > BS - 24) goto bad;
            ad = more + 24; part = p;
            continue;
        }
        if (p >= part_count) goto bad;
        if (n->n == cap) {
            cap = cap ? cap * 2 : 8;
            Extent *e = realloc(n->ext, cap * sizeof(*e));
            if (!e) goto bad;
            n->ext = e;
        }
        n->ext[n->n++] = (Extent){ ((uint64_t)part_start[p] + lbn) * BS, len, kind != 0 };
        ad += step; left -= (uint32_t)step;
    }
    return 0;
bad:
    node_free(n);
    return -EIO;
}

/* Reads up to [size] bytes of the file at [off]; returns the count. */
static long node_read(const Node *n, char *out, size_t size, uint64_t off) {
    if (off >= n->size) return 0;
    if (size > n->size - off) size = (size_t)(n->size - off);
    if (n->inl) { memcpy(out, n->inl + off, size); return (long)size; }
    size_t done = 0;
    uint64_t at = 0;                                        /* file offset where this extent starts */
    for (size_t i = 0; i < n->n && done < size; i++) {
        const Extent *e = &n->ext[i];
        if (off + done < at + e->len) {
            uint64_t in = off + done - at, can = e->len - in;
            size_t take = size - done < can ? size - done : (size_t)can;
            if (e->zero) memset(out + done, 0, take);
            else if (read_at(out + done, take, e->pos + in)) return -EIO;
            done += take;
        }
        at += e->len;
    }
    if (done < size) memset(out + done, 0, size - done);
    return (long)size;
}

/* OSTA compressed Unicode to UTF-8. */
static void name_utf8(const unsigned char *s, unsigned len, char *out, size_t max) {
    size_t o = 0;
    unsigned width = len && s[0] == 16 ? 2 : 1;
    for (unsigned i = 1; i + width <= len && o + 5 < max; i += width) {
        uint32_t c = width == 2 ? (uint32_t)(s[i] << 8 | s[i + 1]) : s[i];
        if (width == 2 && c >= 0xD800 && c < 0xDC00 && i + 4 <= len) {
            uint32_t low = (uint32_t)(s[i + 2] << 8 | s[i + 3]);
            if (low >= 0xDC00 && low < 0xE000) { c = 0x10000 + ((c - 0xD800) << 10) + (low - 0xDC00); i += 2; }
        }
        if (c == '/' || c == 0) c = '_';
        if (c < 0x80) out[o++] = (char)c;
        else if (c < 0x800) { out[o++] = (char)(0xC0 | c >> 6); out[o++] = (char)(0x80 | (c & 63)); }
        else if (c < 0x10000) { out[o++] = (char)(0xE0 | c >> 12); out[o++] = (char)(0x80 | (c >> 6 & 63)); out[o++] = (char)(0x80 | (c & 63)); }
        else { out[o++] = (char)(0xF0 | c >> 18); out[o++] = (char)(0x80 | (c >> 12 & 63)); out[o++] = (char)(0x80 | (c >> 6 & 63)); out[o++] = (char)(0x80 | (c & 63)); }
    }
    out[o] = 0;
}

typedef int (*EntryFn)(const char *name, Icb icb, void *arg);   /* non-zero stops the listing */

/* Calls [fn] for every entry of directory [dir]. */
static int dir_each(const Node *dir, EntryFn fn, void *arg) {
    if (!dir->isdir) return -ENOTDIR;
    if (dir->size > (64u << 20)) return -EIO;
    unsigned char *d = malloc(dir->size ? (size_t)dir->size : 1);
    if (!d) return -ENOMEM;
    int rc = 0;
    if (node_read(dir, (char *)d, (size_t)dir->size, 0) < 0) rc = -EIO;
    for (size_t at = 0; !rc && at + 38 <= dir->size;) {
        const unsigned char *f = d + at;
        if (le16(f) != 257) break;
        unsigned chars = f[18], l_fi = f[19], l_iu = le16(f + 36);
        size_t total = (38u + l_iu + l_fi + 3) & ~(size_t)3;
        if (at + 38 + l_iu + l_fi > dir->size) break;
        if (!(chars & (0x04 | 0x08)) && l_fi) {             /* skip deleted and ".." */
            char name[1024];
            name_utf8(f + 38 + l_iu, l_fi, name, sizeof(name));
            Icb icb = { le32(f + 24), (uint16_t)le16(f + 28) };
            if (fn(name, icb, arg)) break;
        }
        at += total;
    }
    free(d);
    return rc;
}

struct find { const char *name; size_t len; Icb icb; int found; };
static int match(const char *name, Icb icb, void *arg) {
    struct find *f = arg;
    if (strlen(name) != f->len || memcmp(name, f->name, f->len)) return 0;
    f->icb = icb; f->found = 1;
    return 1;
}

static int lookup(const char *path, Node *out) {
    int rc = node_load(root_icb, out);
    while (!rc) {
        while (*path == '/') path++;
        if (!*path) return 0;
        const char *end = strchr(path, '/');
        struct find f = { path, end ? (size_t)(end - path) : strlen(path), {0, 0}, 0 };
        rc = dir_each(out, match, &f);
        node_free(out);
        if (!rc) rc = f.found ? node_load(f.icb, out) : -ENOENT;
        path += f.len;
    }
    return rc;
}

/* Reads the volume structures of the already opened udf_fd. Returns 0, or prints why not. */
static int udf_open_volume(void) {
    unsigned char b[BS];
    uint16_t numbers[8]; uint32_t starts[8]; unsigned partitions = 0;
    unsigned char lvd[BS]; int have_lvd = 0;
    if (read_at(b, BS, 256 * (uint64_t)BS) || le16(b) != 2) { fprintf(stderr, "udffuse: no UDF anchor found\n"); return -1; }
    uint32_t len = le32(b + 16), loc = le32(b + 20);
    for (uint32_t i = 0; i < len / BS && i < 256; i++) {
        if (read_at(b, BS, ((uint64_t)loc + i) * BS)) break;
        unsigned tag = le16(b);
        if (tag == 8) break;
        if (tag == 5 && partitions < 8) { numbers[partitions] = (uint16_t)le16(b + 22); starts[partitions++] = le32(b + 188); }
        if (tag == 6) { memcpy(lvd, b, BS); have_lvd = 1; }
    }
    if (!have_lvd || le32(lvd + 212) != BS) { fprintf(stderr, "udffuse: unsupported UDF volume\n"); return -1; }
    uint32_t maps = le32(lvd + 268), at = 440;
    if (!maps || maps > MAX_PARTS) return -1;
    for (uint32_t m = 0; m < maps; m++) {
        if (at + 6 > BS || lvd[at] != 1) { fprintf(stderr, "udffuse: this UDF version (metadata or virtual partition) isn't supported\n"); return -1; }
        unsigned number = le16(lvd + at + 4), i = 0;
        while (i < partitions && numbers[i] != number) i++;
        if (i == partitions) return -1;
        part_start[m] = starts[i];
        at += lvd[at + 1];
    }
    part_count = maps;
    if (block(b, (uint16_t)le16(lvd + 256), le32(lvd + 252)) || le16(b) != 256) { fprintf(stderr, "udffuse: no file set\n"); return -1; }
    root_icb = (Icb){ le32(b + 404), (uint16_t)le16(b + 408) };
    return 0;
}
