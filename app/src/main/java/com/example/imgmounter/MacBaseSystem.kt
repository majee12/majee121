package com.example.imgmounter

import java.io.File
import java.io.IOException
import java.io.OutputStream
import java.io.RandomAccessFile
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.security.MessageDigest

// macOS installers from 12 on carry the startup system as "x86_64BaseSystem.dmg", which is not a disk image
// but a BXDIFF50 patch. When it is a full one (no older system needed) it is only a compressed copy:
// a 60-byte header, then a pbzx stream that unpacks to BaseSystem.dmg.
// The layout follows basesystem_extract in anathema (MIT, github.com/summythq/anathema).

private const val HEADER = 60

/** Unpacks [patch] into [out], checking the size and SHA-1 that the header records. */
fun unpackBaseSystemPatch(patch: File, out: File, progress: (Float) -> Unit = {}) {
    val head = ByteArray(HEADER)
    RandomAccessFile(patch, "r").use { it.readFully(head) }
    if (String(head, 0, 8, Charsets.ISO_8859_1) != "BXDIFF50")
        throw IOException("the startup system in this installer is in an unknown format")
    val fields = ByteBuffer.wrap(head).order(ByteOrder.LITTLE_ENDIAN)
    val size = fields.getLong(0x10)
    if (fields.getLong(0x18) != 0L) throw IOException("this installer only holds changes to an older startup system")

    val sha = MessageDigest.getInstance("SHA-1")
    var done = 0L
    var good = false
    try {
        out.outputStream().buffered(1 shl 20).use { file ->
            val checked = object : OutputStream() {
                override fun write(b: Int) = write(byteArrayOf(b.toByte()), 0, 1)
                override fun write(b: ByteArray, off: Int, len: Int) {
                    if (done + len > size) throw IOException("the startup system is larger than it should be")
                    file.write(b, off, len)
                    sha.update(b, off, len)
                    done += len
                    progress(done.toFloat() / size)
                }
            }
            unpbzx(patch, checked, HEADER.toLong())
        }
        if (done != size || !sha.digest().contentEquals(head.copyOfRange(0x28, HEADER)))
            throw IOException("the unpacked startup system doesn't match its checksum")
        good = true
    } finally {
        if (!good) out.delete()
    }
}
