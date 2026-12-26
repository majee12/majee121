/* mkbcd OUT DISK_GUID ESP_GUID WINDOWS_GUID           (GPT disk)
 * mkbcd OUT mbr:SIGNATURE_HEX ESP_OFFSET WINDOWS_OFFSET  (MBR disk, partition offsets in bytes)
 * Add "bios" at the end of the MBR form for the Legacy BIOS store (\\Boot\\BCD), which starts winload.exe.
 * Writes a minimal BCD store (a "regf" registry hive),
 * the part of "bcdboot" that can't be copied from the Windows image. */
#include <stdint.h>
#include <stdio.h>
#include <stdlib.h>
#include <string.h>

#define BOOTMGR "{9dea862c-5cdd-4e70-acc1-f32b344d4795}"
#define LOADER  "{7b1d3f2a-5c84-4e19-9a6d-2f0c8e41b7d3}"
enum { SZ = 1, BIN = 3, DWORD = 4, MULTI = 7 };
static uint8_t H[65536];              /* hive bins */
static uint32_t top = 32, sk, keys;

static void w16(uint8_t *p, uint32_t v) { p[0] = v; p[1] = v >> 8; }
static void w32(uint8_t *p, uint32_t v) { w16(p, v); w16(p + 2, v >> 16); }
static uint32_t cell(uint32_t n) {    /* allocates a cell, returns its offset */
    uint32_t o = top, size = (n + 4 + 7) & ~7u;
    if (o + size > sizeof H - 8) { fputs("mkbcd: hive too large\n", stderr); exit(1); }
    w32(H + o, -size); top += size; return o;
}
typedef struct { const char *name; int type; uint8_t data[200]; int len; } Val;
typedef struct Key { char name[48]; struct Key *kid[8]; int nkid; Val val[3]; int nval; } Key;

static Key *key(Key *parent, const char *name) {   /* callers add subkeys in sorted order */
    Key *k = calloc(1, sizeof *k);
    snprintf(k->name, sizeof k->name, "%s", name);
    if (parent) parent->kid[parent->nkid++] = k;
    return k;
}
static Val *val(Key *k, const char *name, int type) { Val *v = &k->val[k->nval++]; v->name = name; v->type = type; return v; }
static void str(Key *k, const char *name, const char *s, int type) {
    Val *v = val(k, name, type);
    for (; *s; s++, v->len += 2) v->data[v->len] = *s;
    v->len += type == MULTI ? 4 : 2;
}
static void num(Key *k, const char *name, int type, uint64_t n, int len) {
    Val *v = val(k, name, type);
    for (v->len = 0; v->len < len; v->len++) v->data[v->len] = n >> (8 * v->len);
}

static uint32_t emit(const Key *k, uint32_t parent, int root) {
    size_t n = strlen(k->name);
    uint32_t o = cell(76 + n); uint8_t *p = H + o + 4;
    memcpy(p, "nk", 2); w16(p + 2, root ? 0x2C : 0x20); w32(p + 16, parent);
    w32(p + 20, k->nkid); w32(p + 28, ~0u); w32(p + 32, ~0u); w32(p + 36, k->nval); w32(p + 40, ~0u);
    w32(p + 44, sk); w32(p + 48, ~0u); w16(p + 72, n); memcpy(p + 76, k->name, n); keys++;
    uint32_t mk = 0, mv = 0, md = 0;
    if (k->nval) {
        uint32_t list = cell(4 * k->nval); w32(p + 40, list);
        for (int i = 0; i < k->nval; i++) {
            const Val *v = &k->val[i]; size_t vn = strlen(v->name);
            uint32_t vo = cell(20 + vn); uint8_t *q = H + vo + 4; w32(H + list + 4 + 4 * i, vo);
            memcpy(q, "vk", 2); w16(q + 2, vn); w32(q + 12, v->type); w16(q + 16, 1); memcpy(q + 20, v->name, vn);
            if (v->len <= 4) { w32(q + 4, v->len | 0x80000000u); memcpy(q + 8, v->data, 4); }
            else { uint32_t d = cell(v->len); memcpy(H + d + 4, v->data, v->len); w32(q + 4, v->len); w32(q + 8, d); }
            if (2 * vn > mv) mv = 2 * vn;
            if ((uint32_t)v->len > md) md = v->len;
        }
    }
    if (k->nkid) {
        uint32_t list = cell(4 + 4 * k->nkid); w32(p + 28, list);
        memcpy(H + list + 4, "li", 2); w16(H + list + 6, k->nkid);
        for (int i = 0; i < k->nkid; i++) {
            w32(H + list + 8 + 4 * i, emit(k->kid[i], o, 0));
            if (2 * strlen(k->kid[i]->name) > mk) mk = 2 * strlen(k->kid[i]->name);
        }
    }
    w32(p + 52, mk); w32(p + 60, mv); w32(p + 64, md);
    return o;
}

/* GUID text to the mixed-endian bytes used on disk. */
static void guid(const char *s, uint8_t *out) {
    static const int order[16] = {3,2,1,0,5,4,7,6,8,9,10,11,12,13,14,15};
    unsigned b[16];
    if (strlen(s) != 36 || sscanf(s, "%2x%2x%2x%2x-%2x%2x-%2x%2x-%2x%2x-%2x%2x%2x%2x%2x%2x", &b[0],&b[1],&b[2],&b[3],&b[4],&b[5],
            &b[6],&b[7],&b[8],&b[9],&b[10],&b[11],&b[12],&b[13],&b[14],&b[15]) != 16) { fprintf(stderr, "mkbcd: bad GUID %s\n", s); exit(1); }
    for (int i = 0; i < 16; i++) out[i] = b[order[i]];
}
static Key *element(Key *elements, const char *id) { return key(elements, id); }
static int mbr;
static void device(Key *e, const uint8_t *disk, const uint8_t *part) {  /* 88-byte "qualified partition" device */
    Val *v = val(e, "Element", BIN); v->len = 88;
    v->data[16] = 6; v->data[24] = 0x48; memcpy(v->data + 32, part, 16); memcpy(v->data + 56, disk, 16);
    v->data[52] = mbr;                                  /* partition style: 0 = GPT, 1 = MBR */
}
/* A number as little-endian bytes in a zeroed 16-byte identifier. */
static void number(const char *s, int base, int len, uint8_t *out) {
    char *end; unsigned long long n = strtoull(s, &end, base);
    if (!*s || *end || !n || (len < 8 && n >> (8 * len))) { fprintf(stderr, "mkbcd: bad number %s\n", s); exit(1); }
    memset(out, 0, 16);
    for (int i = 0; i < len; i++) out[i] = n >> (8 * i);
}
static Key *object(Key *objects, const char *id, uint32_t type) {
    Key *o = key(objects, id);
    num(key(o, "Description"), "Type", DWORD, type, 4);
    return key(o, "Elements");
}

int main(int argc, char **argv) {
    int bios = argc == 6 && !strcmp(argv[5], "bios") && !strncmp(argv[2], "mbr:", 4);
    if (argc != 5 && !bios) { fputs("usage: mkbcd OUT DISK_GUID ESP_GUID WINDOWS_GUID | OUT mbr:SIGNATURE ESP_OFFSET WINDOWS_OFFSET [bios]\n", stderr); return 2; }
    uint8_t disk[16], esp[16], win[16];
    mbr = !strncmp(argv[2], "mbr:", 4);
    if (mbr) { number(argv[2] + 4, 16, 4, disk); number(argv[3], 10, 8, esp); number(argv[4], 10, 8, win); }
    else { guid(argv[2], disk); guid(argv[3], esp); guid(argv[4], win); }

    Key *root = key(NULL, "BCD00000000"), *d = key(root, "Description"), *objs = key(root, "Objects"), *e;
    str(d, "KeyName", "BCD00000000", SZ); num(d, "System", DWORD, 1, 4); num(d, "TreatAsSystem", DWORD, 1, 4);

    e = object(objs, LOADER, 0x10200003);                                  /* Windows loader */
    device(element(e, "11000001"), disk, win);
    str(element(e, "12000002"), "Element", bios ? "\\Windows\\system32\\winload.exe" : "\\Windows\\system32\\winload.efi", SZ);
    str(element(e, "12000004"), "Element", "Windows To Go", SZ);
    device(element(e, "21000001"), disk, win);
    str(element(e, "22000002"), "Element", "\\Windows", SZ);
    num(element(e, "25000020"), "Element", BIN, 0, 8);                     /* NX: opt in */

    e = object(objs, BOOTMGR, 0x10100002);                                 /* boot manager */
    device(element(e, "11000001"), disk, esp);
    if (!bios) str(element(e, "12000002"), "Element", "\\EFI\\Microsoft\\Boot\\bootmgfw.efi", SZ);
    str(element(e, "12000004"), "Element", "Windows Boot Manager", SZ);
    str(element(e, "23000003"), "Element", LOADER, SZ);
    str(element(e, "24000001"), "Element", LOADER, MULTI);
    num(element(e, "25000004"), "Element", BIN, 5, 8);                     /* timeout, seconds */

    /* One security descriptor shared by every key: owner and group Administrators, Everyone full access. */
    static const uint8_t sd[] = {
        1,0,0x04,0x80, 48,0,0,0, 64,0,0,0, 0,0,0,0, 20,0,0,0,
        2,0,28,0,1,0,0,0, 0,2,20,0, 0x3F,0,0x0F,0, 1,1,0,0,0,0,0,1,0,0,0,0,
        1,2,0,0,0,0,0,5,32,0,0,0,32,2,0,0,
        1,2,0,0,0,0,0,5,32,0,0,0,32,2,0,0 };
    sk = cell(20 + sizeof sd);
    uint8_t *s = H + sk + 4; memcpy(s, "sk", 2); w32(s + 4, sk); w32(s + 8, sk); w32(s + 16, sizeof sd); memcpy(s + 20, sd, sizeof sd);
    uint32_t rootcell = emit(root, ~0u, 1);
    w32(s + 12, keys);

    uint32_t bins = (top + 8 + 4095) & ~4095u;
    w32(H + top, bins - top);                                              /* the rest is one free cell */
    memcpy(H, "hbin", 4); w32(H + 8, bins);
    static uint8_t base[4096];
    memcpy(base, "regf", 4); w32(base + 4, 1); w32(base + 8, 1); w32(base + 20, 1); w32(base + 24, 3); w32(base + 32, 1);
    w32(base + 36, rootcell); w32(base + 40, bins); w32(base + 44, 1);
    uint32_t sum = 0;
    for (int i = 0; i < 508; i += 4) sum ^= base[i] | base[i+1] << 8 | base[i+2] << 16 | (uint32_t)base[i+3] << 24;
    w32(base + 508, sum == 0 ? 1 : sum == ~0u ? ~0u - 1 : sum);

    FILE *f = fopen(argv[1], "wb");
    if (!f || fwrite(base, 1, sizeof base, f) != sizeof base || fwrite(H, 1, bins, f) != bins || fclose(f)) { perror("mkbcd"); return 1; }
    return 0;
}
