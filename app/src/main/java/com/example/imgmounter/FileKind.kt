package com.example.imgmounter

import androidx.compose.ui.graphics.lerp
import androidx.compose.runtime.Composable
import androidx.compose.material3.MaterialTheme
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.vector.ImageVector

/** What a file is, judged by its extension. */
enum class FileKind(val label: String, private val ext: String) {
    DiskImage("Disk image", "img iso raw dmg sqsh squashfs"),
    Photo("Photo", "jpg jpeg png gif webp bmp heic heif avif svg tif tiff"),
    Video("Video", "mp4 mkv webm avi mov 3gp m4v ts"),
    Audio("Audio", "mp3 m4a aac flac wav ogg opus amr mid"),
    Archive("Archive", "zip 7z rar tar gz tgz bz2 xz zst jar wim esd cab"),
    App("Android app", "apk apks xapk apkm"),
    Package("macOS package", "pkg"),
    Document("Document", "pdf doc docx xls xlsx ppt pptx odt ods odp epub rtf"),
    Text("Text", "txt md log json xml yaml yml ini cfg conf prop sh bat reg csv kt kts java c h cpp py js html css plist"),
    Other("File", "");

    private val extensions get() = ext.split(' ')

    val icon: ImageVector get() = when (this) {
        DiskImage -> Ic.Disc
        Photo -> Ic.Photo
        Video -> Ic.Video
        Audio -> Ic.Audio
        Archive, Package -> Ic.Archive
        App -> Ic.Apps
        else -> Ic.File
    }

    /** The tile colour in file lists. It follows the app theme, including wallpaper colours. */
    val color: Color @Composable get() {
        val cs = MaterialTheme.colorScheme
        return when (this) {
            DiskImage -> cs.tertiary
            Photo, Video, Audio -> lerp(cs.primary, cs.tertiary, 0.5f)
            Archive, App, Package, Document -> cs.secondary
            else -> cs.outline
        }
    }

    companion object {
        fun of(name: String): FileKind {
            val e = name.substringAfterLast('/').substringAfterLast('.', "").lowercase()
            return if (e.isEmpty()) Other else entries.firstOrNull { e in it.extensions } ?: Other
        }
    }
}
