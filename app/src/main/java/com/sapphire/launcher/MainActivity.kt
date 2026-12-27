package com.sapphire.launcher

import android.annotation.SuppressLint
import android.content.Context
import android.content.Intent
import android.net.Uri
import android.os.Bundle
import android.provider.DocumentsContract
import android.view.inputmethod.InputMethodManager
import android.webkit.JavascriptInterface
import android.webkit.WebChromeClient
import android.webkit.WebSettings
import android.webkit.WebView
import android.webkit.WebViewClient
import android.widget.Toast
import androidx.appcompat.app.AppCompatActivity
import androidx.core.content.FileProvider
import org.json.JSONObject
import java.io.File
import java.net.HttpURLConnection
import java.net.URL
import java.util.concurrent.Executors

class MainActivity : AppCompatActivity() {

    private lateinit var webView: WebView
    private val io = Executors.newCachedThreadPool()

    @SuppressLint("SetJavaScriptEnabled")
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)

        // Ensure .minecraft directory exists immediately
        GameLauncher.getGameDir(this)

        webView = WebView(this).apply {
            isFocusable = true
            isFocusableInTouchMode = true
            settings.apply {
                javaScriptEnabled = true
                domStorageEnabled = true
                databaseEnabled = true
                allowFileAccess = true
                cacheMode = WebSettings.LOAD_DEFAULT
                mixedContentMode = WebSettings.MIXED_CONTENT_NEVER_ALLOW
                mediaPlaybackRequiresUserGesture = false
            }
            webChromeClient = WebChromeClient()
            webViewClient = object : WebViewClient() {
                override fun shouldOverrideUrlLoading(view: WebView?, request: android.webkit.WebResourceRequest?): Boolean {
                    val uri = request?.url ?: return false
                    return if (uri.scheme == "http" || uri.scheme == "https") {
                        if (uri.host?.contains("modrinth.com") == true || uri.host?.contains("ely.by") == true || uri.host?.contains("microsoft.com") == true) {
                            startActivity(Intent(Intent.ACTION_VIEW, uri))
                            true
                        } else false
                    } else false
                }
            }
            addJavascriptInterface(SapphireBridge(this@MainActivity, this), "SapphireBridge")
        }

        setContentView(webView)
        webView.loadUrl("file:///android_asset/index.html")
    }

    override fun onBackPressed() {
        if (::webView.isInitialized && webView.canGoBack()) webView.goBack()
        else super.onBackPressed()
    }

    inner class SapphireBridge(
        private val ctx: Context,
        private val view: WebView
    ) {

        @JavascriptInterface
        fun showKeyboard() {
            runOnUiThread {
                view.requestFocus()
                val imm = ctx.getSystemService(Context.INPUT_METHOD_SERVICE) as InputMethodManager
                imm.showSoftInput(view, InputMethodManager.SHOW_IMPLICIT)
            }
        }

        @JavascriptInterface
        fun getGameFolderPath(): String {
            return GameLauncher.getGameDir(ctx).absolutePath
        }

        @JavascriptInterface
        fun openGameFolder() {
            val dir = GameLauncher.getGameDir(ctx)
            runOnUiThread {
                try {
                    val uri = FileProvider.getUriForFile(ctx, "${ctx.packageName}.fileprovider", dir)
                    val intent = Intent(Intent.ACTION_VIEW).apply {
                        setDataAndType(uri, DocumentsContract.Document.MIME_TYPE_DIR)
                        addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION or Intent.FLAG_GRANT_WRITE_URI_PERMISSION or Intent.FLAG_ACTIVITY_NEW_TASK)
                    }
                    startActivity(Intent.createChooser(intent, "Open .minecraft folder"))
                } catch (e: Exception) {
                    try {
                        val fallback = Intent(Intent.ACTION_OPEN_DOCUMENT_TREE).apply {
                            addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                        }
                        startActivity(fallback)
                    } catch (ex: Exception) {
                        Toast.makeText(ctx, "Folder: ${dir.absolutePath}", Toast.LENGTH_LONG).show()
                    }
                }
            }
        }

        @JavascriptInterface
        fun saveConfig(configJson: String) {
            io.execute {
                try {
                    val file = File(GameLauncher.getGameDir(ctx), "sapphire_config.json")
                    file.writeText(configJson, Charsets.UTF_8)
                    emitLog("[Config] Saved ${file.absolutePath}")
                } catch (e: Exception) {
                    emitLog("[ERROR] Config save failed: ${e.message}")
                }
            }
        }

        @JavascriptInterface
        fun loadConfig(): String {
            return try {
                val file = File(GameLauncher.getGameDir(ctx), "sapphire_config.json")
                if (file.exists()) file.readText(Charsets.UTF_8) else ""
            } catch (e: Exception) {
                ""
            }
        }

        @JavascriptInterface
        fun saveAccount(accountJson: String) {
            ctx.getSharedPreferences("sapphire_prefs", Context.MODE_PRIVATE)
                .edit()
                .putString("active_account", accountJson)
                .apply()
        }

        @JavascriptInterface
        fun authenticateElyBy(username: String, password: String) {
            io.execute {
                try {
                    val url = URL("https://authserver.ely.by/auth/authenticate")
                    val conn = (url.openConnection() as HttpURLConnection).apply {
                        requestMethod = "POST"
                        doOutput = true
                        setRequestProperty("Content-Type", "application/json")
                        connectTimeout = 10000
                        readTimeout = 10000
                    }
                    val body = JSONObject().apply {
                        put("username", username)
                        put("password", password)
                        put("requestUser", true)
                    }.toString()
                    conn.outputStream.use { it.write(body.toByteArray(Charsets.UTF_8)) }

                    val code = conn.responseCode
                    val stream = if (code in 200..299) conn.inputStream else conn.errorStream
                    val respText = stream.bufferedReader().readText()
                    if (code in 200..299) {
                        val json = JSONObject(respText)
                        val profile = json.optJSONObject("selectedProfile") ?: JSONObject()
                        val out = JSONObject().apply {
                            put("ok", true)
                            put("name", profile.optString("name", username))
                            put("uuid", profile.optString("id", ""))
                            put("accessToken", json.optString("accessToken", ""))
                        }
                        sendJs("window.onSapphireElyAuth(${JSONObject.quote(out.toString())})")
                    } else {
                        val err = runCatching { JSONObject(respText).optString("errorMessage") }.getOrDefault("Auth failed ($code)")
                        val out = JSONObject().apply { put("ok", false); put("error", err) }
                        sendJs("window.onSapphireElyAuth(${JSONObject.quote(out.toString())})")
                    }
                } catch (e: Exception) {
                    val out = JSONObject().apply { put("ok", false); put("error", e.message ?: "Network error") }
                    sendJs("window.onSapphireElyAuth(${JSONObject.quote(out.toString())})")
                }
            }
        }

        @JavascriptInterface
        fun startMicrosoftAuth() {
            runOnUiThread {
                val uri = Uri.parse("https://login.microsoftonline.com/common/oauth2/v2.0/devicecode")
                Toast.makeText(ctx, "Microsoft OAuth hook ready (configure Azure Client ID in MainActivity.kt)", Toast.LENGTH_LONG).show()
                emitLog("[INFO] Microsoft OAuth requires registering an Azure AD Client ID for device-code login.")
            }
        }

        @JavascriptInterface
        fun downloadMod(downloadUrl: String, fileName: String, instanceId: String) {
            io.execute {
                val safeName = fileName.replace(Regex("[^a-zA-Z0-9._-]"), "_")
                val modsDir = File(GameLauncher.getGameDir(ctx), "mods").apply { mkdirs() }
                val outFile = File(modsDir, safeName)
                try {
                    emitLog("[Modrinth] Downloading $safeName...")
                    val conn = (URL(downloadUrl).openConnection() as HttpURLConnection).apply {
                        connectTimeout = 15000
                        readTimeout = 30000
                        setRequestProperty("User-Agent", "SapphireLauncher/1.0 (Android)")
                    }
                    conn.inputStream.use { input ->
                        outFile.outputStream().use { output -> input.copyTo(output) }
                    }
                    emitLog("[Modrinth] Installed: ${outFile.absolutePath}")
                    runOnUiThread { Toast.makeText(ctx, "Installed $safeName", Toast.LENGTH_SHORT).show() }
                } catch (e: Exception) {
                    emitLog("[ERROR] Mod download failed ($safeName): ${e.message}")
                    runOnUiThread { Toast.makeText(ctx, "Download failed: ${e.message}", Toast.LENGTH_LONG).show() }
                }
            }
        }

        @JavascriptInterface
        fun getRuntimeStatus(): String {
            return RuntimeInstaller.getStatus(ctx).toJson()
        }

        @JavascriptInterface
        fun installRuntime(customUrl: String) {
            io.execute {
                RuntimeInstaller.installAll(
                    ctx,
                    customUrl,
                    onLog = { line -> emitLog(line) },
                    onProgress = { pct, label ->
                        val payload = JSONObject().apply { put("pct", pct); put("label", label) }.toString()
                        sendJs("window.onSapphireRuntimeProgress && window.onSapphireRuntimeProgress(${JSONObject.quote(payload)})")
                    }
                )
                val statusJson = RuntimeInstaller.getStatus(ctx).toJson()
                sendJs("window.onSapphireRuntimeStatus && window.onSapphireRuntimeStatus(${JSONObject.quote(statusJson)})")
            }
        }

        @JavascriptInterface
        fun installAuthlibInjector() {
            io.execute {
                RuntimeInstaller.installAuthlibInjector(
                    ctx,
                    onLog = { line -> emitLog(line) },
                    onProgress = { pct, label ->
                        val payload = JSONObject().apply { put("pct", pct); put("label", label) }.toString()
                        sendJs("window.onSapphireRuntimeProgress && window.onSapphireRuntimeProgress(${JSONObject.quote(payload)})")
                    }
                )
                val statusJson = RuntimeInstaller.getStatus(ctx).toJson()
                sendJs("window.onSapphireRuntimeStatus && window.onSapphireRuntimeStatus(${JSONObject.quote(statusJson)})")
            }
        }

        @JavascriptInterface
        fun launchGame(configJson: String) {
            io.execute {
                GameLauncher.launch(ctx, configJson) { line -> emitLog(line) }
            }
        }

        private fun emitLog(line: String) {
            sendJs("window.onSapphireLog && window.onSapphireLog(${JSONObject.quote(line)})")
        }

        private fun sendJs(js: String) {
            runOnUiThread { view.evaluateJavascript(js, null) }
        }
    }
}
