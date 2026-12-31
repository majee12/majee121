import sys
p = sys.argv[1]; s = open(p).read()
def rep(a, b):
    global s
    assert s.count(a) == 1, a
    s = s.replace(a, b)
# Keep the way out of the chroot, so the volume can be truly unmounted (and committed) on exit.
rep('static int start_lkl(void)\n{', 'static long lklfuse_hostroot = -1;\nstatic char lklfuse_mpoint[32];\n\nstatic int start_lkl(void)\n{')
rep('\tret = lkl_sys_chroot(mpoint);\n', '\tsnprintf(lklfuse_mpoint, sizeof(lklfuse_mpoint), "%s", mpoint);\n\tlklfuse_hostroot = lkl_sys_open("/", LKL_O_RDONLY | LKL_O_DIRECTORY, 0);\n\n\tret = lkl_sys_chroot(mpoint);\n')
a = s[s.index('static void stop_lkl(void)'):s.index('int main(int argc')]
s = s.replace(a, '''static void stop_lkl(void)
{
	long ret;

	lkl_sys_sync();
	ret = lklfuse_hostroot < 0 ? lklfuse_hostroot : lkl_sys_fchdir(lklfuse_hostroot);
	if (!ret)
		ret = lkl_sys_chroot(".");
	if (!ret) {
		lkl_sys_close(lklfuse_hostroot);
		ret = lkl_umount_timeout(lklfuse_mpoint, 0, 30000);
	}
	if (!ret) {
		/* The volume is torn down after the call returns: give it time to write its final state. */
		struct __lkl__kernel_timespec wait = { .tv_sec = 2 };

		lkl_sys_nanosleep(&wait, NULL);
	}
	if (ret)
		fprintf(stderr, "failed to umount disk: %ld: %s\\n",
			ret, lkl_strerror(ret));
	lkl_sys_sync();
	lkl_sys_halt();
}

''')
open(p, 'w').write(s)
