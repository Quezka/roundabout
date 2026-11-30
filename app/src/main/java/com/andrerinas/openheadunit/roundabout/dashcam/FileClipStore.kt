package com.andrerinas.openheadunit.roundabout.dashcam

import android.content.Context
import android.os.Environment
import android.os.StatFs
import java.io.File

class FileClipStore(context: Context) : ClipStore {
    // app dir -> no storage permission need ; visible via usb @ Android/data
    val dir: File = File(context.getExternalFilesDir(Environment.DIRECTORY_MOVIES) ?: context.filesDir, "dashcam").apply { mkdirs() }
    private val savedDir = File(dir, "saved").apply { mkdirs() }

    private fun list(d: File, saved: Boolean) =
        d.listFiles { f -> f.isFile && f.name.endsWith(".mp4") }.orEmpty()
            .map { Clip(it.name, it.length(), it.lastModified(), saved) }

    override fun clips(): List<Clip> = list(dir, false)
    override fun saved(): List<Clip> = list(savedDir, true)

    override fun protect(clip: Clip): Boolean =
        clip.saved || File(dir, clip.name).renameTo(File(savedDir, clip.name))

    override fun delete(clip: Clip) {
        File(if (clip.saved) savedDir else dir, clip.name).delete()
    }

    @Suppress("DEPRECATION")
    override fun freeBytes(): Long = StatFs(dir.path).let {
        if (android.os.Build.VERSION.SDK_INT >= 18) it.availableBlocksLong * it.blockSizeLong
        else it.availableBlocks.toLong() * it.blockSize
    }

    override fun path(clip: Clip): String = File(if (clip.saved) savedDir else dir, clip.name).path
}
