package com.example.imgmounter

import java.io.File
import java.io.IOException
import java.math.BigInteger
import java.net.HttpURLConnection
import java.net.URL
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.security.MessageDigest
import java.security.SecureRandom

// Apple's startup system (the BaseSystem.dmg behind Internet Recovery). Installers for macOS 12 and
// newer only carry it as a patch that needs Apple's tools, so it is downloaded once and kept for offline use.
// The requests and signature check follow macrecovery from OpenCorePkg (BSD-3-Clause).

/** A release, and the Mac model Apple is asked about to get that release's recovery image. */
class RecoveryRelease(val major: Int, val name: String, val board: String, val os: String = "default")

val RECOVERY_RELEASES = listOf(
    RecoveryRelease(26, "Tahoe", "Mac-CFF7D910A743CAAF", "latest"),
    RecoveryRelease(15, "Sequoia", "Mac-7BA5B2D9E42DDD94"),
    RecoveryRelease(14, "Sonoma", "Mac-827FAC58A8FDFA22"),
    RecoveryRelease(13, "Ventura", "Mac-B4831CEBD52A0C4C"),
    RecoveryRelease(12, "Monterey", "Mac-E43C1C25D4880AD6"),
    RecoveryRelease(11, "Big Sur", "Mac-2BD1B31983FE1663")
)

/** The major version in an installer's file name, such as 26 for InstallAssistant-26.7.5-25G450.pkg. */
fun installerMajor(name: String): Int? =
    Regex("InstallAssistant-(\\d+)\\.").find(name)?.groupValues?.get(1)?.toInt()

private fun recoveryDir(downloads: File, major: Int) = File(downloads, "macOS-recovery/$major")

/** A downloaded image for [major], or the newest one when the version isn't known. */
fun findRecovery(downloads: File, major: Int?): File? =
    (if (major != null) listOf(major) else RECOVERY_RELEASES.map { it.major })
        .map { File(recoveryDir(downloads, it), "BaseSystem.dmg") }
        .firstOrNull { it.isFile && File(it.parentFile, "BaseSystem.chunklist").isFile }

// Apple's public key for chunk lists.
private val APPLE_KEY = BigInteger(
    "C3E748CAD9CD384329E10E25A91E43E1A762FF529ADE578C935BDDF9B13F2179D4855E6FC89E9E29CA12517D17DFA1ED" +
    "CE0BEBF0EA7B461FFE61D94E2BDF72C196F89ACD3536B644064014DAE25A15DB6BB0852ECBD120916318D1CCDEA3C84C" +
    "92ED743FC176D0BACA920D3FCF3158AFF731F88CE0623182A8ED67E650515F75745909F07D415F55FC15A35654D118C5" +
    "5A462D37A3ACDA08612F3F3F6571761EFCCBCC299AEE99B3A4FD6212CCFFF5EF37A2C334E871191F7E1C31960E010A54" +
    "E86FA3F62E6D6905E1CD57732410A3EB0C6B4DEFDABE9F59BF1618758C751CD56CEF851D1C0EAA1C558E37AC108DA908" +
    "9863D20E2E7E4BF475EC66FE6B3EFDCF", 16
)

/** Checks [dmg] against its chunk list, and that Apple signed the list. */
fun appleImageIntact(dmg: File, list: File, key: BigInteger = APPLE_KEY, progress: (Float) -> Unit = {}): Boolean {
    val data = list.readBytes()
    if (data.size < 36 + 256 || String(data, 0, 4) != "CNKL") return false
    val head = ByteBuffer.wrap(data).order(ByteOrder.LITTLE_ENDIAN)
    val count = head.getLong(12)
    val offset = head.getLong(20)
    val signature = head.getLong(28)
    if (data[10].toInt() != 1 || offset != 36L || count !in 1..100000 || signature != offset + count * 36 ||
        data.size.toLong() != signature + 256
    ) return false

    val digest = MessageDigest.getInstance("SHA-256").apply { update(data, 0, signature.toInt()) }.digest()
    val expected = BigInteger("1" + "f".repeat(404) + "003031300d060960864801650304020105000420" + "0".repeat(64), 16)
        .or(BigInteger(1, digest))
    val signed = BigInteger(1, data.copyOfRange(signature.toInt(), data.size).reversedArray())
    if (signed.modPow(BigInteger.valueOf(65537), key) != expected) return false

    val length = dmg.length()
    var done = 0L
    val buffer = ByteArray(1 shl 20)
    dmg.inputStream().use { input ->
        repeat(count.toInt()) { i ->
            val at = 36 + i * 36
            var left = head.getInt(at).toLong() and 0xFFFFFFFFL
            val sha = MessageDigest.getInstance("SHA-256")
            while (left > 0) {
                val n = input.read(buffer, 0, minOf(left, buffer.size.toLong()).toInt())
                if (n < 0) return false
                sha.update(buffer, 0, n)
                left -= n
                done += n
                progress(done.toFloat() / length)
            }
            if (!sha.digest().contentEquals(data.copyOfRange(at + 4, at + 36))) return false
        }
        return input.read() < 0
    }
}

private const val AGENT = "InternetRecovery/1.0"

private fun open(url: String, cookie: String? = null): HttpURLConnection =
    (URL(url).openConnection() as HttpURLConnection).apply {
        connectTimeout = 30000
        readTimeout = 60000
        setRequestProperty("User-Agent", AGENT)
        if (cookie != null) setRequestProperty("Cookie", cookie)
    }

private fun hex(length: Int) = SecureRandom().let { r -> (1..length).map { "0123456789ABCDEF"[r.nextInt(16)] }.joinToString("") }

private fun save(url: String, token: String, into: File, progress: (Float) -> Unit) {
    val connection = open(url, "AssetToken=$token")
    try {
        if (connection.responseCode != 200) throw IOException("Apple's server answered ${connection.responseCode}")
        val total = connection.contentLengthLong
        var done = 0L
        val buffer = ByteArray(1 shl 16)
        connection.inputStream.use { input ->
            into.outputStream().use { output ->
                while (true) {
                    val n = input.read(buffer)
                    if (n < 0) break
                    output.write(buffer, 0, n)
                    done += n
                    if (total > 0) progress(done.toFloat() / total)
                }
            }
        }
        if (total > 0 && done != total) throw IOException("The download stopped early")
    } finally {
        connection.disconnect()
    }
}

/** Downloads and verifies the image. Files only get their real names once Apple's signature checks out. */
fun downloadRecovery(
    release: RecoveryRelease, downloads: File, step: (String) -> Unit, progress: (Float) -> Unit,
    server: String = "http://osrecovery.apple.com", key: BigInteger = APPLE_KEY,
    cancel: () -> Boolean = { false }
): File {
    fun stopIfCancelled() { if (cancel()) throw IOException("Cancelled") }
    step("Asking Apple for the ${release.name} startup system")
    val hello = open("$server/")
    val session = try {
        hello.responseCode
        hello.headerFields.entries.filter { it.key.equals("Set-Cookie", ignoreCase = true) }.flatMap { it.value }
            .map { it.substringBefore(';') }.firstOrNull { it.startsWith("session=") }
            ?: throw IOException("Apple's recovery server did not start a session")
    } finally {
        hello.disconnect()
    }
    val request = open("$server/InstallationPayload/RecoveryImage", session)
    val info = try {
        request.doOutput = true
        request.setRequestProperty("Content-Type", "text/plain")
        val body = "cid=${hex(16)}\nsn=00000000000000000\nbid=${release.board}\nk=${hex(64)}\nfg=${hex(64)}\nos=${release.os}"
        request.outputStream.use { it.write(body.toByteArray()) }
        if (request.responseCode != 200) throw IOException("Apple's recovery server answered ${request.responseCode}")
        request.inputStream.bufferedReader().readLines()
            .filter { ": " in it }.associate { it.substringBefore(": ") to it.substringAfter(": ").trim() }
    } finally {
        request.disconnect()
    }
    fun field(name: String) = info[name] ?: throw IOException("Apple's reply is missing $name")

    val dir = recoveryDir(downloads, release.major)
    if (!dir.isDirectory && !dir.mkdirs()) throw IOException("Can't create ${dir.path}")
    val list = File(dir, "chunklist.part")
    // Named after the file Apple offers, so an interrupted download of the same image carries on.
    val address = field("AU")
    val image = File(dir, "image-${address.substringBefore('?').hashCode()}.part")
    dir.listFiles().orEmpty().filter { it.name.startsWith("image") && !it.name.startsWith(image.name) }.forEach { it.delete() }
    try {
        step("Downloading the checksum list")
        save(field("CU"), field("CT"), list) {}
        stopIfCancelled()
        step("Downloading the startup system")
        Downloads.fetch(
            address, image, "${release.name} startup system", cancel, progress,
            listOf("User-Agent: $AGENT", "Cookie: AssetToken=${field("AT")}")
        )
        stopIfCancelled()
        step("Checking Apple's signature")
        if (!appleImageIntact(image, list, key) { stopIfCancelled(); progress(it) }) {
            image.delete()
            throw IOException("The download failed Apple's signature check")
        }
        val dmg = File(dir, "BaseSystem.dmg")
        val chunks = File(dir, "BaseSystem.chunklist")
        dmg.delete(); chunks.delete()
        if (!image.renameTo(dmg) || !list.renameTo(chunks)) throw IOException("Can't save the download")
        return dmg
    } finally {
        list.delete() // the image part stays, to be resumed
    }
}
