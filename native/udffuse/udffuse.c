/* udffuse: mounts a UDF image read-only through FUSE, for kernels built without UDF.
 * usage: udffuse [-o options] IMAGE MOUNTPOINT */
#define _GNU_SOURCE
#define FUSE_USE_VERSION 31
#include <fuse3/fuse.h>
#include <fcntl.h>
#include <sys/stat.h>
#include "udf.h"

static void fill_stat(const Node *n, struct stat *st) {
    memset(st, 0, sizeof(*st));
    st->st_mode = n->isdir ? S_IFDIR | 0555 : S_IFREG | 0444;
    st->st_nlink = n->isdir ? 2 : 1;
    st->st_size = (off_t)n->size;
    st->st_blocks = (blkcnt_t)((n->size + 511) / 512);
    st->st_mtime = st->st_ctime = st->st_atime = n->mtime;
}

static int u_getattr(const char *path, struct stat *st, struct fuse_file_info *fi) {
    (void)fi;
    Node n;
    int rc = lookup(path, &n);
    if (rc) return rc;
    fill_stat(&n, st);
    node_free(&n);
    return 0;
}

struct listing { void *buf; fuse_fill_dir_t fill; };
static int add(const char *name, Icb icb, void *arg) {
    (void)icb;
    struct listing *l = arg;
    return l->fill(l->buf, name, NULL, 0, 0);
}

static int u_readdir(const char *path, void *buf, fuse_fill_dir_t fill, off_t off,
                     struct fuse_file_info *fi, enum fuse_readdir_flags flags) {
    (void)off; (void)fi; (void)flags;
    Node n;
    int rc = lookup(path, &n);
    if (rc) return rc;
    struct listing l = { buf, fill };
    fill(buf, ".", NULL, 0, 0);
    fill(buf, "..", NULL, 0, 0);
    rc = dir_each(&n, add, &l);
    node_free(&n);
    return rc;
}

static int u_open(const char *path, struct fuse_file_info *fi) {
    if ((fi->flags & O_ACCMODE) != O_RDONLY) return -EROFS;
    Node *n = malloc(sizeof(*n));
    if (!n) return -ENOMEM;
    int rc = lookup(path, n);
    if (rc) { free(n); return rc; }
    fi->fh = (uint64_t)(uintptr_t)n;
    return 0;
}

static int u_read(const char *path, char *buf, size_t size, off_t off, struct fuse_file_info *fi) {
    (void)path;
    return (int)node_read((const Node *)(uintptr_t)fi->fh, buf, size, (uint64_t)off);
}

static int u_release(const char *path, struct fuse_file_info *fi) {
    (void)path;
    Node *n = (Node *)(uintptr_t)fi->fh;
    node_free(n);
    free(n);
    return 0;
}

static const struct fuse_operations ops = {
    .getattr = u_getattr, .readdir = u_readdir, .open = u_open, .read = u_read, .release = u_release,
};

int main(int argc, char **argv) {
    char *args[32];
    const char *image = NULL;
    int n = 0;
    args[n++] = argv[0];
    for (int i = 1; i < argc && n < 31; i++) {
        if (!strcmp(argv[i], "-o") && i + 1 < argc && n < 30) { args[n++] = argv[i]; args[n++] = argv[++i]; }
        else if (argv[i][0] != '-' && !image) image = argv[i];
        else if (argv[i][0] != '-' || strcmp(argv[i], "--help")) args[n++] = argv[i];
    }
    if (!image) { fprintf(stderr, "usage: udffuse [-o options] IMAGE MOUNTPOINT\n"); return 1; }
    udf_fd = open(image, O_RDONLY);
    if (udf_fd < 0) { perror("udffuse"); return 1; }
    if (udf_open_volume()) return 1;
    return fuse_main(n, args, &ops, NULL);
}
