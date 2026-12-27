/* hfsedit <volume> <new size in bytes> <manifest>: grows an HFS+ volume and adds files to it.
 * Manifest lines, tab separated: D path mode | F path source mode | L path target.
 * Built against libdmg-hfsplus (GPL-3.0). */
#include <stdio.h>
#include <stdlib.h>
#include <string.h>
#include <sys/stat.h>
#include <hfs/hfsplus.h>
#include <hfs/hfslib.h>
#include "abstractfile.h"

char endianness;

static void fail(const char *what) { printf("FAIL %s\n", what); exit(1); }

int main(int argc, char **argv) {
    if (argc != 4) { printf("usage: hfsedit <volume> <bytes> <manifest>\n"); return 2; }
    endianness = IS_LITTLE_ENDIAN;
    io_func *io = openFlatFile(argv[1]);
    if (!io) fail("cannot open the volume");
    Volume *v = openVolume(io);
    if (!v) fail("not an HFS+ volume");
    grow_hfs(v, strtoull(argv[2], NULL, 10));
    FILE *m = fopen(argv[3], "r");
    if (!m) fail("cannot open the manifest");
    static char line[8192];
    while (fgets(line, sizeof line, m)) {
        line[strcspn(line, "\n")] = 0;
        char *type = strtok(line, "\t"), *path = strtok(NULL, "\t"), *a = strtok(NULL, "\t"), *b = strtok(NULL, "\t");
        if (!type || !path || !a) continue;
        HFSPlusCatalogRecord *r = getRecordFromPath(path, v, NULL, NULL);
        if (*type == 'D') {
            if (!r) { newFolder(path, v); chmodFile(path, atoi(a), v); }
        } else if (*type == 'L') {
            if (!r) makeSymlink(path, a, v);
        } else if (b) {
            struct stat st;
            FILE *in = fopen(a, "rb");
            if (!in || stat(a, &st)) fail(a);
            printf("adding %s\n", path); fflush(stdout);
            add_hfs(v, createAbstractFileFromFile(in), path);
            chmodFile(path, atoi(b), v);
            free(r);
            r = getRecordFromPath(path, v, NULL, NULL);
            if (!r || r->recordType != kHFSPlusFileRecord ||
                ((HFSPlusCatalogFile *)r)->dataFork.logicalSize != (uint64_t)st.st_size) fail(path);
        }
        free(r);
        r = getRecordFromPath(path, v, NULL, NULL);
        if (!r) fail(path);
        free(r);
    }
    closeVolume(v);
    CLOSE(io);
    printf("DONE\n");
    return 0;
}
