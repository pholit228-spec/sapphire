package com.sapphire.launcher

import android.content.Context
import org.json.JSONObject
import java.io.File

object GameLauncher {

    fun getGameDir(context: Context): File {
        val base = context.getExternalFilesDir(null) ?: context.filesDir
        val mcDir = File(base, ".minecraft")
        listOf(
            mcDir,
            File(mcDir, "mods"),
            File(mcDir, "versions"),
            File(mcDir, "saves"),
            File(mcDir, "config"),
            File(mcDir, "resourcepacks"),
            File(mcDir, "shaderpacks"),
            File(mcDir, "logs")
        ).forEach { if (!it.exists()) it.mkdirs() }
        return mcDir
    }

    fun launch(
        context: Context,
        configJson: String,
        onLog: (String) -> Unit
    ) {
        val mcDir = getGameDir(context)
        val cfg = runCatching { JSONObject(configJson) }.getOrElse { JSONObject() }
        val mcVersion = cfg.optString("mcVersion", "1.21.4")
        val loader = cfg.optString("loader", "fabric")
        val ramMb = cfg.optInt("ramMb", 4096)
        val renderer = cfg.optString("renderer", "zink")
        val flags = cfg.optString("flags", "")
        val account = cfg.optJSONObject("account") ?: JSONObject()
        val accName = account.optString("name", "Player")
        val accType = account.optString("type", "Offline")
        val accUuid = account.optString("uuid", "00000000-0000-0000-0000-000000000000")
        val authServer = account.optString("authServer", "")

        onLog("[Sapphire] Game directory: ${mcDir.absolutePath}")
        onLog("[Sapphire] Account: $accName ($accType) | UUID: $accUuid")
        onLog("[Sapphire] Target: Minecraft $mcVersion ($loader) | RAM: ${ramMb}MB | Renderer: $renderer")

        val modsCount = File(mcDir, "mods").listFiles()?.count { it.extension == "jar" } ?: 0
        onLog("[Sapphire] Detected $modsCount mod JAR(s) in .minecraft/mods")

        val args = mutableListOf<String>()
        args.add("-Xmx${ramMb}M")
        if (accType.equals("Ely.by", ignoreCase = true) || authServer.contains("ely.by")) {
            val authlib = File(mcDir, "authlib-injector.jar")
            args.add("-javaagent:${authlib.absolutePath}=ely.by")
            onLog("[Sapphire] Enabled Ely.by authlib-injector hook")
        }
        if (flags.isNotBlank()) args.addAll(flags.split("\\s+".toRegex()).filter { it.isNotBlank() })

        val runtimeDir = RuntimeInstaller.getRuntimeDir(context)
        val javaBin = RuntimeInstaller.getJavaBinary(context)

        if (javaBin == null || !javaBin.exists()) {
            onLog("[WARN] Embedded ARM64 JRE 21 runtime not found at: ${runtimeDir.absolutePath}")
            onLog("[INFO] Prepared launch command: java ${args.joinToString(" ")} net.minecraft.client.main.Main --version $mcVersion --username $accName --uuid $accUuid --gameDir ${mcDir.absolutePath}")
            onLog("[INFO] To run real desktop Minecraft Java, bundle ARM64 OpenJDK 21 + LWJGL/GLFW natives into files/runtimes/jre-21/")
            return
        }

        try {
            onLog("[Sapphire] Starting native JVM process...")
            val cmd = mutableListOf(javaBin.absolutePath).apply {
                addAll(args)
                add("-Dorg.lwjgl.opengl.libname=$renderer")
                add("net.minecraft.client.main.Main")
                addAll(listOf("--username", accName, "--version", mcVersion, "--gameDir", mcDir.absolutePath, "--uuid", accUuid))
            }
            val proc = ProcessBuilder(cmd).directory(mcDir).redirectErrorStream(true).start()
            proc.inputStream.bufferedReader().forEachLine { line -> onLog("[MC] $line") }
        } catch (e: Exception) {
            onLog("[ERROR] Launch failed: ${e.message}")
        }
    }
}
