package com.sanny.pointertest

import android.content.Context
import android.os.Build
import java.io.File
import java.io.FileOutputStream
import java.util.zip.ZipFile

/**
 * Wrapper JNI untuk membuka /dev/input/eventN, memanggil ioctl EVIOCGRAB (0x40044590),
 * membaca struct input_event secara native, dan menutup file descriptor.
 */
object TouchGrabNative {
    const val EVIOCGRAB_CMD: Int = 0x40044590

    @Volatile
    private var loaded: Boolean = false

    @Volatile
    var loadDetail: String = "belum dimuat"
        private set

    private val loadLock = Any()

    fun ensureLoaded(context: Context? = null): Boolean {
        if (loaded) return true
        synchronized(loadLock) {
            if (loaded) return true
            val errors = ArrayList<String>()

            // 1. Jalur standar System.loadLibrary (memakai ClassLoader / java.library.path)
            try {
                System.loadLibrary("touchgrab")
                loaded = true
                loadDetail = "System.loadLibrary(\"touchgrab\")"
                return true
            } catch (t: Throwable) {
                errors.add("loadLibrary: ${t.message}")
            }

            // 2. Jalur nativeLibraryDir eksplisit atau dari Context (jika tersedia)
            val nativeDir = context?.applicationInfo?.nativeLibraryDir
            if (tryLoadFromNativeDir(nativeDir, errors)) {
                return true
            }

            // 3. Jalur UserService app_process: cari base.apk dari ClassLoader / protectionDomain / CLASSPATH
            val apkCandidates = LinkedHashSet<String>()
            try {
                val codeLoc = TouchGrabNative::class.java.protectionDomain?.codeSource?.location?.path
                if (!codeLoc.isNullOrBlank()) apkCandidates.add(codeLoc)
            } catch (_: Throwable) {}
            try {
                val classPath = System.getenv("CLASSPATH")
                if (!classPath.isNullOrBlank()) {
                    classPath.split(':').forEach { part ->
                        if (part.endsWith(".apk", ignoreCase = true)) {
                            apkCandidates.add(part)
                        }
                    }
                }
            } catch (_: Throwable) {}
            try {
                val srcDir = context?.applicationInfo?.sourceDir
                if (!srcDir.isNullOrBlank()) apkCandidates.add(srcDir)
            } catch (_: Throwable) {}

            for (apkPath in apkCandidates) {
                val apkFile = File(apkPath)
                if (!apkFile.exists() || !apkFile.canRead()) continue
                val parentDir = apkFile.parentFile
                if (parentDir != null) {
                    for (abiDirName in listOf("arm64", "arm", "x86_64", "x86")) {
                        val extractedSo = File(parentDir, "lib/$abiDirName/libtouchgrab.so")
                        if (extractedSo.exists() && extractedSo.canRead()) {
                            try {
                                System.load(extractedSo.absolutePath)
                                loaded = true
                                loadDetail = "System.load(${extractedSo.absolutePath})"
                                return true
                            } catch (t: Throwable) {
                                errors.add("extracted(${extractedSo.absolutePath}): ${t.message}")
                            }
                        }
                    }
                }
                // Ekstrak dari dalam APK ke cache / /data/local/tmp
                val extractedPath = extractFromApk(apkFile, context)
                if (extractedPath != null) {
                    try {
                        System.load(extractedPath)
                        loaded = true
                        loadDetail = "System.load($extractedPath dari APK)"
                        return true
                    } catch (t: Throwable) {
                        errors.add("apkExtract($extractedPath): ${t.message}")
                    }
                }
            }

            loadDetail = "Gagal muat JNI: ${errors.joinToString(" | ")}"
            return false
        }
    }

    private fun extractFromApk(apkFile: File, context: Context?): String? {
        return try {
            ZipFile(apkFile).use { zip ->
                val abiList = Build.SUPPORTED_ABIS.toList()
                var matchedEntryPath: String? = null
                for (abi in abiList) {
                    val candidate = "lib/$abi/libtouchgrab.so"
                    if (zip.getEntry(candidate) != null) {
                        matchedEntryPath = candidate
                        break
                    }
                }
                val entry = matchedEntryPath?.let { zip.getEntry(it) } ?: return null
                val targetDirs = ArrayList<File>()
                context?.cacheDir?.let { targetDirs.add(it) }
                targetDirs.add(File("/data/local/tmp"))
                for (dir in targetDirs) {
                    try {
                        if (!dir.exists()) dir.mkdirs()
                        val outFile = File(dir, "pt_libtouchgrab_${BuildConfig.VERSION_CODE}.so")
                        if (!outFile.exists() || outFile.length() != entry.size) {
                            zip.getInputStream(entry).use { input ->
                                FileOutputStream(outFile).use { output ->
                                    input.copyTo(output)
                                }
                            }
                            outFile.setReadable(true, false)
                            outFile.setExecutable(true, false)
                        }
                        if (outFile.exists() && outFile.canRead()) {
                            return outFile.absolutePath
                        }
                    } catch (_: Throwable) {}
                }
                null
            }
        } catch (_: Throwable) {
            null
        }
    }

    fun ensureLoadedFromNativeLibDir(nativeLibDir: String?): Boolean {
        if (loaded) return true
        synchronized(loadLock) {
            if (loaded) return true
            val errors = ArrayList<String>()
            if (tryLoadFromNativeDir(nativeLibDir, errors)) {
                return true
            }
            if (ensureLoaded(null)) {
                return true
            }
            if (errors.isNotEmpty()) {
                loadDetail = "${errors.joinToString(" | ")} | $loadDetail"
            }
            return false
        }
    }

    private fun tryLoadFromNativeDir(nativeDir: String?, errors: MutableList<String>): Boolean {
        if (nativeDir.isNullOrBlank()) return false
        val directFile = File(nativeDir, "libtouchgrab.so")
        if (!directFile.exists()) {
            errors.add("nativeDir missing ${directFile.absolutePath}")
            return false
        }
        return try {
            System.load(directFile.absolutePath)
            loaded = true
            loadDetail = "System.load(${directFile.absolutePath})"
            true
        } catch (t: Throwable) {
            errors.add("nativeDir(${directFile.absolutePath}): ${t.message}")
            false
        }
    }

    external fun nativeOpenReadOnlyNonBlock(path: String): Int
    external fun nativeIoctlGrab(fd: Int, grab: Int): Int
    external fun nativePollAndReadEvents(fd: Int, timeoutMs: Int, statsOut: LongArray): Int
    external fun nativeCloseFd(fd: Int): Int
    external fun nativeGetDeviceName(fd: Int): String?
    external fun nativeStrError(errNum: Int): String
    external fun nativePollAndReadRawEvents(
        fd: Int,
        timeoutMs: Int,
        outTypes: IntArray,
        outCodes: IntArray,
        outValues: IntArray,
        maxEvents: Int
    ): Int
    external fun nativeGetAbsAxisRange(fd: Int, absCode: Int, outMinMax: IntArray): Int
}
