/*
 * fsresize DEVICE BYTES: shrinks the HFS+, HFS or FAT file system that fills DEVICE (a partition) to BYTES,
 * and grows FAT, using GNU libparted. The partition table is not touched.
 */
#include <errno.h>
#include <stdio.h>
#include <stdlib.h>
#include <parted/parted.h>
#include <parted/filesys.h>

/* libparted asks questions through this; there is nobody to answer, so only harmless notes are accepted. */
static PedExceptionOption on_problem(PedException *e)
{
    fprintf(stderr, "%s\n", e->message);
    if (e->type == PED_EXCEPTION_INFORMATION && (e->options & PED_EXCEPTION_OK)) return PED_EXCEPTION_OK;
    return PED_EXCEPTION_CANCEL;
}

int main(int argc, char **argv)
{
    if (argc != 3) { fputs("usage: fsresize DEVICE BYTES\n", stderr); return 2; }
    errno = 0;
    long long bytes = strtoll(argv[2], NULL, 10);
    if (errno || bytes <= 0) { fputs("bad size\n", stderr); return 2; }
    ped_exception_set_handler(on_problem);
    PedDevice *dev = ped_device_get(argv[1]);
    if (!dev || !ped_device_open(dev)) { fputs("cannot open the partition\n", stderr); return 1; }
    int result = 1;
    PedGeometry *whole = ped_geometry_new(dev, 0, dev->length);
    PedFileSystem *fs = whole ? ped_file_system_open(whole) : NULL;
    PedSector sectors = bytes / dev->sector_size;
    if (!fs) fputs("no HFS or FAT file system found\n", stderr);
    else if (sectors > dev->length) fputs("that is bigger than the partition\n", stderr);
    else {
        PedGeometry *wanted = ped_geometry_new(dev, 0, sectors);
        if (wanted && ped_file_system_resize(fs, wanted, NULL)) result = 0;
        else fputs("the file system could not be resized\n", stderr);
        if (wanted) ped_geometry_destroy(wanted);
    }
    if (fs) ped_file_system_close(fs);
    if (whole) ped_geometry_destroy(whole);
    ped_device_sync(dev);
    ped_device_close(dev);
    return result;
}
