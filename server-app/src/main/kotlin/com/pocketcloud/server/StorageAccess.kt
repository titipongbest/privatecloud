package com.pocketcloud.server

import android.Manifest
import android.content.Context
import android.content.pm.PackageManager
import android.net.Uri
import android.os.Build
import android.os.Environment
import androidx.core.content.ContextCompat
import com.pocketcloud.shared.CloudStorage
import java.io.File

object StorageAccess {

    fun hasAllFilesAccess(context: Context): Boolean =
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
            Environment.isExternalStorageManager()
        } else {
            ContextCompat.checkSelfPermission(context, Manifest.permission.WRITE_EXTERNAL_STORAGE) ==
                PackageManager.PERMISSION_GRANTED
        }

    /** file:// comes from the built-in picker, content:// from the Android system picker. */
    fun open(context: Context, uriString: String): CloudStorage {
        val uri = Uri.parse(uriString)
        val path = uri.path
        return if (uri.scheme == "file" && path != null) {
            DeviceFileStorage(File(path))
        } else {
            SafCloudStorage(context, uri)
        }
    }

    /** Internal storage first, then SD cards / USB drives. */
    fun volumeRoots(context: Context): List<File> {
        @Suppress("DEPRECATION")
        val primary = Environment.getExternalStorageDirectory()
        val others = context.getExternalFilesDirs(null).filterNotNull().mapNotNull { dir ->
            dir.path.substringBefore("/Android/data/", "").takeIf { it.isNotEmpty() }?.let(::File)
        }
        return (listOf(primary) + others).distinctBy { it.path }
    }
}
