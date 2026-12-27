package com.sapphire.launcher

import android.content.Context
import android.os.Build
import org.json.JSONObject
import java.io.BufferedInputStream
import java.io.File
import java.io.FileInputStream
import java.io.FileOutputStream
import java.net.HttpURLConnection
import java.net.URL
import java.util.zip.GZIPInputStream
import java.util.zip.ZipInputStream

object RuntimeInstaller {

    data class Status(
        val jreInstalled: Boolean,
        val authlibInstalled: Boolean,
        val arch: String,
        val runtimePath: String,
        val sizeMb: Long,
        val libsCount: Int
    ) {
        fun toJson(): String = JSONObject().apply {
            put("jreInstalled", jreInstalled)
            put("authlibInstalled", authlibInstalled)
            put("arch", arch)
            put("runtimePath", runtimePath)
            put("sizeMb", sizeMb)
            put("libsCount", libsCount)
        }.toString()
    }

    fun getAbi(): String = Build.SUPPORTED_ABIS.firstOrNull() ?: "arm64-v8a"

    private fun adoptiumArch(): String = when {
        getAbi().contains("arm64") -> "aarch64"
        getAbi().contains("armeabi") -> "arm"
        getAbi().contains("x86_64") -> "x64"
        else -> "aarch64"
    }

    fun getRuntimeDir(ctx: Context): File =
        File(ctx.filesDir, "runtimes/jre-21").apply { mkdirs() }

    fun getLibsDir(ctx: Context): File =
        File(GameLauncher.getGameDir(ctx), "libraries/natives").apply { mkdirs() }

    fun getJavaBinary(ctx: Context): File? {
        val root = getRuntimeDir(ctx)
        return root.walkTopDown()
            .firstOrNull { it.isFile && it.name == "java" && it.parentFile?.name == "bin" }
    }

    fun getStatus(ctx: Context): Status {
        val root = getRuntimeDir(ctx)
        val javaBin = getJavaBinary(ctx)
        val authlib = File(GameLauncher.getGameDir(ctx), "authlib-injector.jar")
        val sizeBytes = root.walkTopDown().filter { it.isFile }.sumOf { it.length() }
        val libsCount = getLibsDir(ctx).listFiles()?.size ?: 0
        return Status(
            jreInstalled = javaBin != null && javaBin.exists(),
            authlibInstalled = authlib.exists() && authlib.length() > 10_000L,
            arch = getAbi(),
            runtimePath = root.absolutePath,
            sizeMb = sizeBytes / (1024L * 1024L),
            libsCount = libsCount
        )
    }

    fun installAuthlibInjector(
        ctx: Context,
        onLog: (String) -> Unit,
        onProgress: (Int, String) -> Unit
    ): Boolean {
        return try {
            onProgress(10, "Checking latest authlib-injector...")
            onLog("[Authlib] Fetching metadata from authlib-injector.yushi.moe...")
            val metaConn = (URL("https://authlib-injector.yushi.moe/artifact/latest.json").openConnection() as HttpURLConnection).apply {
                connectTimeout = 12000
                readTimeout = 12000
                setRequestProperty("User-Agent", "SapphireLauncher/1.0 (Android)")
            }
            val meta = JSONObject(metaConn.inputStream.bufferedReader().readText())
            val dlUrl = meta.getString("download_url")
            val version = meta.optString("version", "latest")
            val outFile = File(GameLauncher.getGameDir(ctx), "authlib-injector.jar")
            downloadFile(dlUrl, outFile, "authlib-injector $version", 20, 95, onProgress)
            onLog("[Authlib] Installed v$version -> ${outFile.absolutePath}")
            onProgress(100, "authlib-injector ready")
            true
        } catch (e: Exception) {
            onLog("[ERROR] authlib-injector install failed: ${e.message}")
            onProgress(0, "Authlib failed")
            false
        }
    }

    fun installAll(
        ctx: Context,
        customJreUrl: String,
        onLog: (String) -> Unit,
        onProgress: (Int, String) -> Unit
    ) {
        val arch = adoptiumArch()
        val runtimeDir = getRuntimeDir(ctx)
        val cacheDir = File(ctx.cacheDir, "runtime_dl").apply { mkdirs() }

        onLog("[Runtime] Device ABI: ${getAbi()} (Adoptium arch: $arch)")
        onProgress(5, "Preparing runtime directories...")

        // Step 1: Download authlib-injector (Ely.by support)
        val authlib = File(GameLauncher.getGameDir(ctx), "authlib-injector.jar")
        if (!authlib.exists() || authlib.length() < 10_000L) {
            installAuthlibInjector(ctx, onLog) { pct, label ->
                onProgress(5 + (pct * 0.15).toInt(), label)
            }
        } else {
            onLog("[Authlib] Already installed.")
        }

        // Step 2: Download LWJGL 3.3.3 core + GLFW + OpenAL JARs
        val libsDir = getLibsDir(ctx)
        val lwjglModules = listOf(
            "lwjgl" to "3.3.3",
            "lwjgl-glfw" to "3.3.3",
            "lwjgl-opengl" to "3.3.3",
            "lwjgl-openal" to "3.3.3"
        )
        lwjglModules.forEachIndexed { idx, (mod, ver) ->
            val jarName = "$mod-$ver.jar"
            val out = File(libsDir, jarName)
            if (!out.exists() || out.length() < 5_000L) {
                val url = "https://repo1.maven.org/maven2/org/lwjgl/$mod/$ver/$jarName"
                try {
                    onLog("[Natives] Downloading $jarName...")
                    downloadFile(url, out, jarName, 20 + idx * 5, 25 + idx * 5, onProgress)
                } catch (e: Exception) {
                    onLog("[WARN] Could not fetch $jarName: ${e.message}")
                }
            }
        }

        // Step 3: Download JRE 21 archive (custom Bionic URL or official Adoptium JRE 21)
        val jreUrl = if (customJreUrl.isNotBlank()) {
            onLog("[Runtime] Using custom JRE 21 URL: $customJreUrl")
            customJreUrl.trim()
        } else {
            "https://api.adoptium.net/v3/binary/latest/21/ga/linux/$arch/jre/hotspot/normal/eclipse"
        }

        val isZip = jreUrl.lowercase().endsWith(".zip")
        val archiveFile = File(cacheDir, if (isZip) "jre21.zip" else "jre21.tar.gz")

        try {
            onLog("[Runtime] Downloading OpenJDK JRE 21...")
            downloadFile(jreUrl, archiveFile, "OpenJDK JRE 21", 40, 80, onProgress)

            onProgress(82, "Extracting JRE 21...")
            onLog("[Runtime] Extracting archive into ${runtimeDir.absolutePath}...")
            runtimeDir.deleteRecursively()
            runtimeDir.mkdirs()

            if (isZip) extractZip(archiveFile, runtimeDir)
            else extractTarGz(archiveFile, runtimeDir)

            // Mark binaries executable
            getJavaBinary(ctx)?.let { javaBin ->
                javaBin.setExecutable(true, false)
                javaBin.parentFile?.listFiles()?.forEach { it.setExecutable(true, false) }
                onLog("[Runtime] JRE 21 binary ready: ${javaBin.absolutePath}")
            } ?: onLog("[WARN] Archive extracted, but bin/java was not found inside.")

            archiveFile.delete()
            onProgress(100, "JRE 21 & natives installed!")
            onLog("[INFO] Note: standard Linux glibc JRE requires Bionic-patched ARM64 builds (e.g. Pojav/Zalith runtime) to execute directly on stock Android.")
        } catch (e: Exception) {
            onLog("[ERROR] JRE 21 install failed: ${e.message}")
            onProgress(0, "Install failed")
        }
    }

    private fun downloadFile(
        urlStr: String,
        dest: File,
        label: String,
        startPct: Int,
        endPct: Int,
        onProgress: (Int, String) -> Unit
    ) {
        var currentUrl = urlStr
        var conn: HttpURLConnection
        var redirects = 0
        while (true) {
            conn = (URL(currentUrl).openConnection() as HttpURLConnection).apply {
                connectTimeout = 20000
                readTimeout = 60000
                instanceFollowRedirects = true
                setRequestProperty("User-Agent", "SapphireLauncher/1.0 (Android)")
            }
            val code = conn.responseCode
            if (code in 300..399 && redirects < 6) {
                val loc = conn.getHeaderField("Location") ?: break
                currentUrl = loc
                redirects++
                conn.disconnect()
                continue
            }
            break
        }
        val total = conn.contentLengthLong
        conn.inputStream.use { input ->
            FileOutputStream(dest).use { output ->
                val buf = ByteArray(16 * 1024)
                var read: Int
                var done = 0L
                var lastPct = -1
                while (input.read(buf).also { read = it } != -1) {
                    output.write(buf, 0, read)
                    done += read
                    if (total > 0) {
                        val pct = startPct + ((done.toDouble() / total.toDouble()) * (endPct - startPct)).toInt()
                        if (pct != lastPct) {
                            lastPct = pct
                            val mb = done / (1024 * 1024)
                            val tmb = total / (1024 * 1024)
                            onProgress(pct.coerceIn(startPct, endPct), "$label ($mb/$tmb MB)")
                        }
                    }
                }
            }
        }
        conn.disconnect()
    }

    private fun extractZip(zipFile: File, targetDir: File) {
        val canonicalTarget = targetDir.canonicalPath + File.separator
        ZipInputStream(BufferedInputStream(FileInputStream(zipFile))).use { zis ->
            var entry = zis.nextEntry
            while (entry != null) {
                val outFile = File(targetDir, entry.name)
                if (!outFile.canonicalPath.startsWith(canonicalTarget)) {
                    throw SecurityException("Zip slip detected: ${entry.name}")
                }
                if (entry.isDirectory) {
                    outFile.mkdirs()
                } else {
                    outFile.parentFile?.mkdirs()
                    FileOutputStream(outFile).use { fos -> zis.copyTo(fos) }
                }
                zis.closeEntry()
                entry = zis.nextEntry
            }
        }
    }

    // Minimal pure-Kotlin POSIX/USTAR tar.gz extractor (zero external dependencies)
    private fun extractTarGz(tarGzFile: File, targetDir: File) {
        val canonicalTarget = targetDir.canonicalPath + File.separator
        GZIPInputStream(BufferedInputStream(FileInputStream(tarGzFile))).use { gis ->
            val header = ByteArray(512)
            while (true) {
                val read = readFully(gis, header)
                if (read < 512) break
                if (header.all { it == 0.toByte() }) break

                val name = parseString(header, 0, 100)
                val prefix = parseString(header, 345, 155)
                val fullName = if (prefix.isNotEmpty()) "$prefix/$name" else name
                val sizeStr = parseString(header, 124, 12).trim()
                val size = if (sizeStr.isEmpty()) 0L else sizeStr.toLongOrNull(8) ?: 0L
                val typeFlag = header[156].toInt().toChar()

                val outFile = File(targetDir, fullName)
                if (!outFile.canonicalPath.startsWith(canonicalTarget)) {
                    skipFully(gis, size + ((512 - (size % 512)) % 512))
                    continue
                }

                when (typeFlag) {
                    '5' -> outFile.mkdirs()
                    '0', '\u0000' -> {
                        outFile.parentFile?.mkdirs()
                        FileOutputStream(outFile).use { fos ->
                            var remaining = size
                            val buf = ByteArray(8192)
                            while (remaining > 0) {
                                val r = gis.read(buf, 0, minOf(buf.size.toLong(), remaining).toInt())
                                if (r <= 0) break
                                fos.write(buf, 0, r)
                                remaining -= r
                            }
                        }
                        val pad = (512 - (size % 512)) % 512
                        if (pad > 0) skipFully(gis, pad)
                    }
                    else -> {
                        val totalSkip = size + ((512 - (size % 512)) % 512)
                        if (totalSkip > 0) skipFully(gis, totalSkip)
                    }
                }
            }
        }
    }

    private fun parseString(buf: ByteArray, offset: Int, len: Int): String {
        var end = offset
        while (end < offset + len && buf[end] != 0.toByte()) end++
        return String(buf, offset, end - offset, Charsets.UTF_8).trim()
    }

    private fun readFully(input: java.io.InputStream, buf: ByteArray): Int {
        var total = 0
        while (total < buf.size) {
            val r = input.read(buf, total, buf.size - total)
            if (r == -1) break
            total += r
        }
        return total
    }

    private fun skipFully(input: java.io.InputStream, n: Long) {
        var remaining = n
        val skipBuf = ByteArray(4096)
        while (remaining > 0) {
            val r = input.read(skipBuf, 0, minOf(skipBuf.size.toLong(), remaining).toInt())
            if (r == -1) break
            remaining -= r
        }
    }
}
