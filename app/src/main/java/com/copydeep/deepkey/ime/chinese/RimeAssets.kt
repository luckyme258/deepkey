package com.copydeep.deepkey.ime.chinese

import android.content.Context
import android.os.Handler
import android.os.Looper
import android.os.StatFs
import android.util.Log
import com.copydeep.deepkey.ime.StoragePaths
import java.io.BufferedOutputStream
import java.io.File
import java.io.FileOutputStream
import java.io.IOException
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.ThreadPoolExecutor
import java.util.concurrent.TimeUnit

/**
 * Installs the ai-input dictionary shipped in the APK.
 *
 * This used to unpack the 25 MB `rime-ice-prebuilt.zip` — a prebuilt librime
 * tree (`build/` prisms + tables, `opencc/`, `en_dicts/`) that only librime can
 * read. The engine is now ai-input, which needs exactly one file: `dict.bin`
 * (a single packed dictionary, ~6 MB). So the whole "deploy" concept is gone:
 * copy one asset, verify by size, done.
 *
 * Consequences worth knowing:
 *  - no schema yaml, no `.prism.bin`, no OpenCC data — `SelectSchema`/`SetOption`
 *    on the native side are accepted and ignored;
 *  - no version handshake against the native library: the old check compared the
 *    manifest's rime version with `nativeVersion()`, which can only ever differ
 *    now. [ASSET_VERSION] replaces it — bump it whenever `dict.bin` changes, so
 *    an upgrade re-copies the dictionary.
 */
internal object RimeAssets {

    /** Packed dictionary produced by `aiime pack`. */
    const val DICT_ASSET = "rime/dict.bin"

    /**
     * Bump when `dict.bin` is repacked: the marker file name carries it, so a
     * changed value forces a re-copy and drops the previous dictionary.
     */
    const val ASSET_VERSION = "2"

    private const val TAG = "RimeAssets"
    private const val SHARED_NAME = StoragePaths.RIME_SHARED_DIR
    private const val USER_NAME = StoragePaths.RIME_USER_DIR
    private const val DICT_NAME = "dict.bin"
    private const val MARKER_PREFIX = "dict-"
    private const val BUFFER_SIZE = 64 * 1024
    private const val SPACE_MARGIN_BYTES = 8L * 1024 * 1024
    private const val BYTES_PER_MIB = 1024L * 1024L
    private const val FALLBACK_REQUIRED_SPACE_MB = 16

    enum class Error { UNSUPPORTED, NO_SPACE, VERSION_MISMATCH, EXTRACT_FAILED }

    private val executor = ThreadPoolExecutor(
        1,
        1,
        30L,
        TimeUnit.SECONDS,
        LinkedBlockingQueue(),
    ) { runnable ->
        Thread(runnable, "ai-dict-assets").apply { isDaemon = true }
    }.apply {
        allowCoreThreadTimeOut(true)
    }

    private val mainHandler = Handler(Looper.getMainLooper())
    private val lock = Any()

    private var running = false
    private val waiters = mutableListOf<Pair<() -> Unit, (Error) -> Unit>>()

    @Volatile
    private var verifiedInProcess = false

    /**
     * Ensures the dictionary is installed. File work runs off the main thread;
     * callbacks are delivered on the main thread. Concurrent calls share one
     * check/install, same contract as before.
     */
    fun ensure(context: Context, onReady: () -> Unit, onError: (Error) -> Unit) {
        val app = context.applicationContext
        if (!RimeNative.available) {
            mainHandler.post { onError(Error.UNSUPPORTED) }
            return
        }
        if (verifiedInProcess) {
            mainHandler.post(onReady)
            return
        }

        synchronized(lock) {
            waiters += (onReady to onError)
            if (running) return
            running = true
        }
        executor.execute {
            var failure: Error? = null
            try {
                failure = ensureBlocking(app)
            } catch (error: Throwable) {
                Log.w(TAG, "dictionary installation failed", error)
                failure = Error.EXTRACT_FAILED
            } finally {
                val callbacks = synchronized(lock) {
                    running = false
                    val pending = waiters.toList()
                    waiters.clear()
                    pending
                }
                val error = failure
                mainHandler.post {
                    callbacks.forEach { (onReadyCallback, onErrorCallback) ->
                        if (error == null) {
                            onReadyCallback()
                        } else {
                            onErrorCallback(error)
                        }
                    }
                }
            }
        }
    }

    private fun ensureBlocking(app: Context): Error? {
        val root = StoragePaths.rimeRootDir(app)
        val shared = File(root, SHARED_NAME)
        val dict = File(shared, DICT_NAME)
        val marker = File(root, MARKER_PREFIX + ASSET_VERSION)

        File(root, USER_NAME).mkdirs()

        if (marker.isFile && dict.isFile && dict.length() > 0L) {
            verifiedInProcess = true
            return null
        }

        // A previous install put ~100 MB of rime-ice data here (build/, opencc/,
        // en_dicts/). None of it is readable by the new engine, so drop the whole
        // tree instead of leaving dead weight on a small /data partition.
        if (shared.exists() && !shared.deleteRecursively()) {
            Log.w(TAG, "could not remove previous shared/ at ${shared.path}")
            return Error.EXTRACT_FAILED
        }
        if (!shared.mkdirs() && !shared.isDirectory) {
            Log.w(TAG, "could not create ${shared.path}")
            return Error.EXTRACT_FAILED
        }

        val available = StatFs(app.filesDir.absolutePath).availableBytes
        if (available < SPACE_MARGIN_BYTES) {
            Log.w(TAG, "not enough free storage for the dictionary: $available")
            return Error.NO_SPACE
        }

        // Copy to a temp name then rename, so a kill mid-copy cannot leave a
        // truncated dict.bin that the next launch would happily load.
        val tmp = File(shared, "$DICT_NAME.tmp")
        try {
            copyAsset(app, DICT_ASSET, tmp)
            if (!tmp.renameTo(dict)) throw IOException("could not rename ${tmp.path}")
        } catch (error: IOException) {
            tmp.delete()
            Log.w(TAG, "copying $DICT_ASSET failed", error)
            return Error.EXTRACT_FAILED
        }

        marker.writeText(ASSET_VERSION)
        Log.i(TAG, "installed ${DICT_ASSET} (${dict.length()} bytes) at ${shared.path}")
        verifiedInProcess = true
        return null
    }

    private fun copyAsset(context: Context, asset: String, target: File) {
        val buffer = ByteArray(BUFFER_SIZE)
        context.assets.open(asset).use { input ->
            BufferedOutputStream(FileOutputStream(target), BUFFER_SIZE).use { output ->
                while (true) {
                    val count = input.read(buffer)
                    if (count < 0) break
                    output.write(buffer, 0, count)
                }
            }
        }
    }

    /** Estimated storage (MiB) needed to install the dictionary. */
    fun requiredSpaceMb(context: Context): Int {
        // Not `assets.openFd`: aapt deflates assets, and openFd throws on those.
        val dict = File(File(StoragePaths.rimeRootDir(context), SHARED_NAME), DICT_NAME)
        val installed = if (dict.isFile) dict.length() else 0L
        val bytes = installed + SPACE_MARGIN_BYTES
        return ((bytes + BYTES_PER_MIB - 1L) / BYTES_PER_MIB)
            .toInt()
            .coerceAtLeast(FALLBACK_REQUIRED_SPACE_MB)
    }
}
