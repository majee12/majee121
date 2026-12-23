/*
 * imgview: exposes one byte range of a disk image as a regular file, /disk, through FUSE.
 *
 * Why it exists: the kernel loop driver is missing on many phones. A FUSE filesystem (ntfs-3g, fuse2fs,
 * exfat-fuse, hfsfuse, apfs-fuse) can read a plain file, so imgview turns "partition 2 of this image" into a
 * plain file those drivers can mount. No loop device, no kernel driver.
 *
 * Usage: imgview ro|rw IMAGE OFFSET LENGTH MOUNTPOINT
 *   OFFSET and LENGTH are bytes. LENGTH 0 means "to the end of the image".
 * Writes are only accepted in rw mode, and never go past LENGTH.
 */
#define _GNU_SOURCE            /* pread/pwrite and S_IF* constants */
#define FUSE_USE_VERSION 31
#include <fuse3/fuse.h>
#include <errno.h>
#include <fcntl.h>
#include <stdio.h>
#include <stdlib.h>
#include <string.h>
#include <sys/stat.h>
#include <unistd.h>

static int img_fd = -1;
static off_t base_off = 0;
static off_t part_len = 0;
static int writable = 0;

static int vw_getattr(const char *path, struct stat *st, struct fuse_file_info *fi) {
    (void)fi;
    memset(st, 0, sizeof(*st));
    if (strcmp(path, "/") == 0) {
        st->st_mode = S_IFDIR | 0755;
        st->st_nlink = 2;
        return 0;
    }
    if (strcmp(path, "/disk") == 0) {
        st->st_mode = S_IFREG | (writable ? 0644 : 0444);
        st->st_nlink = 1;
        st->st_size = part_len;
        st->st_blksize = 512;
        st->st_blocks = part_len / 512;
        return 0;
    }
    return -ENOENT;
}

static int vw_readdir(const char *path, void *buf, fuse_fill_dir_t fill, off_t off,
                      struct fuse_file_info *fi, enum fuse_readdir_flags flags) {
    (void)off; (void)fi; (void)flags;
    if (strcmp(path, "/") != 0) return -ENOENT;
    fill(buf, ".", NULL, 0, 0);
    fill(buf, "..", NULL, 0, 0);
    fill(buf, "disk", NULL, 0, 0);
    return 0;
}

static int vw_open(const char *path, struct fuse_file_info *fi) {
    if (strcmp(path, "/disk") != 0) return -ENOENT;
    if ((fi->flags & O_ACCMODE) != O_RDONLY && !writable) return -EROFS;
    return 0;
}

static int vw_read(const char *path, char *buf, size_t size, off_t off, struct fuse_file_info *fi) {
    (void)fi;
    if (strcmp(path, "/disk") != 0) return -ENOENT;
    if (off < 0 || off >= part_len) return 0;
    if ((off_t)size > part_len - off) size = (size_t)(part_len - off);
    ssize_t r = pread(img_fd, buf, size, base_off + off);
    return r < 0 ? -errno : (int)r;
}

static int vw_write(const char *path, const char *buf, size_t size, off_t off, struct fuse_file_info *fi) {
    (void)fi;
    if (strcmp(path, "/disk") != 0) return -ENOENT;
    if (!writable) return -EROFS;
    if (off < 0 || off >= part_len) return -ENOSPC;
    if ((off_t)size > part_len - off) size = (size_t)(part_len - off);
    ssize_t w = pwrite(img_fd, buf, size, base_off + off);
    return w < 0 ? -errno : (int)w;
}

static int vw_fsync(const char *path, int datasync, struct fuse_file_info *fi) {
    (void)path; (void)datasync; (void)fi;
    return fsync(img_fd) < 0 ? -errno : 0;
}

static const struct fuse_operations vw_ops = {
    .getattr = vw_getattr,
    .readdir = vw_readdir,
    .open    = vw_open,
    .read    = vw_read,
    .write   = vw_write,
    .fsync   = vw_fsync,
};

static void usage(void) {
    fprintf(stderr, "usage: imgview ro|rw IMAGE OFFSET LENGTH MOUNTPOINT\n");
}

int main(int argc, char *argv[]) {
    if (argc == 2 && strcmp(argv[1], "--help") == 0) { usage(); return 0; }
    if (argc != 6) { usage(); return 2; }

    writable = strcmp(argv[1], "rw") == 0;
    if (!writable && strcmp(argv[1], "ro") != 0) { usage(); return 2; }

    char *end = NULL;
    long long off = strtoll(argv[3], &end, 10);
    if (*end != '\0' || off < 0) { fprintf(stderr, "imgview: bad offset\n"); return 2; }
    long long len = strtoll(argv[4], &end, 10);
    if (*end != '\0' || len < 0) { fprintf(stderr, "imgview: bad length\n"); return 2; }

    img_fd = open(argv[2], writable ? O_RDWR : O_RDONLY);
    if (img_fd < 0) { perror("imgview: open image"); return 1; }

    /* lseek, not fstat: st_size is 0 for block devices. All I/O uses pread/pwrite, so the file position is unused. */
    off_t size = lseek(img_fd, 0, SEEK_END);
    if (size < 0) { perror("imgview: size"); return 1; }
    if (off >= size) { fprintf(stderr, "imgview: offset is past the end of the image\n"); return 1; }
    base_off = (off_t)off;
    if (len > size - base_off) { fprintf(stderr, "imgview: length runs past the end of the image\n"); return 1; }
    part_len = (len == 0) ? (size - base_off) : (off_t)len;

    /* fuse_main gets: program name, mountpoint, options. It daemonises unless -f is given. */
    char *fargv[] = { argv[0], argv[5], "-o", writable ? "fsname=imgview" : "ro,fsname=imgview", NULL };
    return fuse_main(4, fargv, &vw_ops, NULL);
}
