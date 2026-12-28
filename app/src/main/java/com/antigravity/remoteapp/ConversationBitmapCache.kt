package com.antigravity.remoteapp

import android.app.Activity
import android.content.Context
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Rect
import android.os.Handler
import android.os.Looper
import android.util.LruCache
import android.view.PixelCopy
import android.view.View
import java.io.File
import java.io.FileOutputStream
import java.util.concurrent.Executors

/**
 * Pixel-exact WebView viewport snapshot cache per conversationId.
 *
 * Showing the actual rendered WebView pixels while the live page loads behind it prevents
 * both double-text ghosting and font/layout jumps between native cache views and HTML/CSS.
 */
object ConversationBitmapCache {
    private const val MAX_MEMORY_ENTRIES = 8
    private const val MAX_DISK_FILES = 20
    private const val DIR_NAME = "conv_shots_v3"

    private val memCache = LruCache<String, Bitmap>(MAX_MEMORY_ENTRIES)
    private val ioExecutor = Executors.newSingleThreadExecutor()
    private val mainHandler by lazy { Handler(Looper.getMainLooper()) }

    private fun safeFileName(conversationId: String): String {
        val clean = conversationId.trim().replace(Regex("[^A-Za-z0-9._-]"), "_")
        return "${clean.take(96)}.jpg"
    }

    private fun cacheDir(context: Context, accountId: String = AccountRegistry.activeAccountId(context)): File =
        if (accountId == AccountRegistry.DEFAULT_ACCOUNT_ID || accountId.isBlank()) {
            File(context.cacheDir, DIR_NAME)
        } else {
            File(context.cacheDir, "${DIR_NAME}_$accountId")
        }

    private fun scopedMemKey(accountId: String, conversationId: String): String =
        if (accountId == AccountRegistry.DEFAULT_ACCOUNT_ID || accountId.isBlank()) conversationId
        else "${accountId}__$conversationId"

    fun clearAccount(context: Context, accountId: String) {
        memCache.evictAll()
        ioExecutor.execute {
            runCatching { cacheDir(context.applicationContext, accountId).deleteRecursively() }
        }
    }

    /** Non-blocking memory-only lookup (0ms on UI thread). Triggers async disk warm on miss. */
    fun get(context: Context, conversationId: String): Bitmap? {
        val key = conversationId.trim()
        if (key.isEmpty()) return null
        val acct = AccountRegistry.activeAccountId(context)
        val memKey = scopedMemKey(acct, key)
        memCache.get(memKey)?.takeIf { !it.isRecycled }?.let { return it }
        warmAsync(context.applicationContext, key)
        return null
    }

    /** Pre-decodes up to [MAX_MEMORY_ENTRIES] newest cached screenshots off the UI thread. */
    fun preloadRecentAsync(context: Context) {
        val appCtx = context.applicationContext
        val acct = AccountRegistry.activeAccountId(appCtx)
        ioExecutor.execute {
            val dir = cacheDir(appCtx, acct)
            val files = dir.listFiles()
                ?.filter { it.isFile && it.name.endsWith(".jpg") && it.length() > 0L }
                ?.sortedByDescending { it.lastModified() }
                ?.take(MAX_MEMORY_ENTRIES)
                ?: return@execute
            for (file in files) {
                val key = file.name.removeSuffix(".jpg")
                val memKey = scopedMemKey(acct, key)
                if (memCache.get(memKey)?.takeIf { !it.isRecycled } != null) continue
                val decoded = runCatching { BitmapFactory.decodeFile(file.absolutePath) }.getOrNull()
                if (decoded != null && !decoded.isRecycled) {
                    memCache.put(memKey, decoded)
                }
            }
        }
    }

    private fun warmAsync(context: Context, key: String) {
        val acct = AccountRegistry.activeAccountId(context)
        val memKey = scopedMemKey(acct, key)
        ioExecutor.execute {
            if (memCache.get(memKey)?.takeIf { !it.isRecycled } != null) return@execute
            val file = File(cacheDir(context, acct), safeFileName(key))
            if (!file.isFile || file.length() <= 0L) return@execute
            val decoded = runCatching { BitmapFactory.decodeFile(file.absolutePath) }.getOrNull()
            if (decoded != null && !decoded.isRecycled) {
                memCache.put(memKey, decoded)
            }
        }
    }

    fun capture(activity: Activity, targetView: View, conversationId: String) {
        val key = conversationId.trim()
        if (key.isEmpty()) return
        if (activity.isFinishing || activity.isDestroyed) return
        if (!targetView.isAttachedToWindow || targetView.width <= 0 || targetView.height <= 0) return
        val decor = activity.window?.decorView ?: return
        if (decor.width <= 0 || decor.height <= 0) return

        val loc = IntArray(2)
        targetView.getLocationInWindow(loc)
        val left = loc[0].coerceIn(0, decor.width)
        val top = loc[1].coerceIn(0, decor.height)
        val right = (loc[0] + targetView.width).coerceIn(left, decor.width)
        val bottom = (loc[1] + targetView.height).coerceIn(top, decor.height)
        val w = right - left
        val h = bottom - top
        if (w < 16 || h < 16) return

        val rect = Rect(left, top, right, bottom)
        val bmp = runCatching {
            Bitmap.createBitmap(w, h, Bitmap.Config.ARGB_8888)
        }.getOrNull() ?: return

        val appCtx = activity.applicationContext
        val acct = AccountRegistry.activeAccountId(appCtx)
        val memKey = scopedMemKey(acct, key)
        runCatching {
            PixelCopy.request(
                activity.window,
                rect,
                bmp,
                { result ->
                    if (result == PixelCopy.SUCCESS) {
                        memCache.put(memKey, bmp)
                        saveToDiskAsync(appCtx, acct, key, bmp)
                    } else {
                        bmp.recycle()
                    }
                },
                mainHandler
            )
        }.onFailure {
            bmp.recycle()
        }
    }

    private fun saveToDiskAsync(context: Context, accountId: String, key: String, bitmap: Bitmap) {
        val copy = runCatching {
            if (bitmap.isRecycled) null else bitmap.copy(Bitmap.Config.RGB_565, false)
        }.getOrNull() ?: return
        ioExecutor.execute {
            try {
                val dir = cacheDir(context, accountId)
                if (!dir.exists()) dir.mkdirs()
                val tmp = File(dir, "${safeFileName(key)}.tmp")
                val dest = File(dir, safeFileName(key))
                FileOutputStream(tmp).use { out ->
                    copy.compress(Bitmap.CompressFormat.JPEG, 92, out)
                }
                if (dest.exists()) dest.delete()
                tmp.renameTo(dest)
                pruneDisk(dir)
            } catch (_: Exception) {
            } finally {
                copy.recycle()
            }
        }
    }

    private fun pruneDisk(dir: File) {
        val files = dir.listFiles()?.filter { it.isFile && it.name.endsWith(".jpg") } ?: return
        if (files.size <= MAX_DISK_FILES) return
        files.sortedBy { it.lastModified() }
            .take(files.size - MAX_DISK_FILES)
            .forEach { runCatching { it.delete() } }
    }
}
