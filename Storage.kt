package com.example.imgmounter

import android.Manifest
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.net.Uri
import android.os.Build
import android.os.Environment
import android.provider.Settings
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.*
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp

/** Shared-storage access following Android's storage guidelines. */
object Storage {
    val LEGACY = arrayOf(Manifest.permission.READ_EXTERNAL_STORAGE, Manifest.permission.WRITE_EXTERNAL_STORAGE)

    fun granted(ctx: Context): Boolean =
        if (Build.VERSION.SDK_INT >= 30) Environment.isExternalStorageManager()
        else LEGACY.all { ctx.checkSelfPermission(it) == PackageManager.PERMISSION_GRANTED }

    /** Android 11+: send the user to the "All files access" screen. Android 7-10: ask via the runtime dialog. */
    fun request(ctx: Context, legacyRequest: () -> Unit) {
        if (Build.VERSION.SDK_INT >= 30) {
            val app = Intent(Settings.ACTION_MANAGE_APP_ALL_FILES_ACCESS_PERMISSION, Uri.parse("package:${ctx.packageName}"))
                .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            try { ctx.startActivity(app) } catch (e: Exception) {
                ctx.startActivity(Intent(Settings.ACTION_MANAGE_ALL_FILES_ACCESS_PERMISSION).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
            }
        } else legacyRequest()
    }
}

@Composable
fun StorageBanner(onGrant: () -> Unit) {
    val cs = MaterialTheme.colorScheme
    Surface(color = cs.secondaryContainer, shape = RoundedCornerShape(20.dp), modifier = Modifier.fillMaxWidth().padding(16.dp, 4.dp)) {
        Row(Modifier.padding(start = 16.dp, top = 6.dp, bottom = 6.dp, end = 8.dp), verticalAlignment = Alignment.CenterVertically) {
            Text("File access is off", Modifier.weight(1f), style = MaterialTheme.typography.bodyMedium, color = cs.onSecondaryContainer)
            TextButton(onGrant) { Text("Grant") }
        }
    }
}
