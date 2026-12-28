/* hfsedit <volume> <new size in bytes> <manifest>: grows an HFS+ volume and adds files to it.
 * Manifest lines, tab separated: D path mode | F path source mode | L path target | R path -
 * R removes a file or link, so that a folder can take its place.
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

/* Removes a file or link without following it. libdmg's removeFile also looks up extended
 * attributes, which crashes on some volumes; a link has none to clean up. A missing path is fine. */
static void removeLink(const char *path, Volume *v) {
    HFSPlusCatalogKey key;
    HFSPlusCatalogRecord *r = getRecordFromPath3(path, v, NULL, &key, TRUE, FALSE, kHFSRootFolderID);
    if (!r) return;
    if (r->recordType != kHFSPlusFileRecord) { free(r); return; } /* already a folder */
    HFSPlusCatalogFile *file = (HFSPlusCatalogFile *)r;
    HFSPlusCatalogFolder *parent = (HFSPlusCatalogFolder *)getRecordByCNID(key.parentID, v);
    if (!parent || parent->recordType != kHFSPlusFolderRecord) fail(path);
    io_func *data = openRawFile(file->fileID, &file->dataFork, r, v);
    if (!data) fail(path);
    allocate((RawFile *)data->data, 0);
    CLOSE(data);
    removeFromBTree(v->catalogTree, (BTKey *)&key);
    key.parentID = file->fileID; /* the thread record */
    key.nodeName.length = 0;
    key.keyLength = sizeof(key.parentID) + sizeof(key.nodeName.length);
    removeFromBTree(v->catalogTree, (BTKey *)&key);
    v->volumeHeader->fileCount--;
    parent->valence--;
    updateCatalog(v, (HFSPlusCatalogRecord *)parent);
    updateVolume(v);
    free(parent);
    free(r);
}

int main(int argc, char **argv) {
    if (argc != 4) { printf("usage: hfsedit <volume> <bytes> <manifest>\n"); return 2; }
    endianness = IS_LITTLE_ENDIAN;
    io_func *io = openFlatFile(argv[1]);
    if (!io) fail("cannot open the volume");
    Volume *v = openVolume(io);
    if (!v) fail("not an HFS+ volume");
    /* A volume that already fills its partition has nothing to grow. */
    uint64_t wanted = strtoull(argv[2], NULL, 10);
    if (wanted / v->volumeHeader->blockSize > v->volumeHeader->totalBlocks) grow_hfs(v, wanted);
    FILE *m = fopen(argv[3], "r");
    if (!m) fail("cannot open the manifest");
    static char line[8192];
    while (fgets(line, sizeof line, m)) {
        line[strcspn(line, "\n")] = 0;
        char *type = strtok(line, "\t"), *path = strtok(NULL, "\t"), *a = strtok(NULL, "\t"), *b = strtok(NULL, "\t");
        if (!type || !path || !a) continue;
        HFSPlusCatalogRecord *r = getRecordFromPath(path, v, NULL, NULL);
        if (*type == 'R') {
            removeLink(path, v);
            free(r);
            continue;
        }
        if (*type == 'D') {
            if (!r) { newFolder(path, v); chmodFile(path, atoi(a), v); }
        } else if (*type == 'L') {
            /* The target may not exist, so the lookup below, which follows links, can't check it. */
            if (!r && !makeSymlink(path, a, v)) fail(path);
            free(r);
            continue;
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
