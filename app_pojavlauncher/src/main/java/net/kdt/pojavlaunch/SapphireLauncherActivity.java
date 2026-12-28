package net.kdt.pojavlaunch;

import android.annotation.SuppressLint;
import android.app.Activity;
import android.content.Context;
import android.content.Intent;
import android.net.Uri;
import android.os.Build;
import android.os.Bundle;
import android.provider.DocumentsContract;
import android.view.inputmethod.InputMethodManager;
import android.webkit.JavascriptInterface;
import android.webkit.ValueCallback;
import android.webkit.WebChromeClient;
import android.webkit.WebResourceRequest;
import android.webkit.WebSettings;
import android.webkit.WebView;
import android.webkit.WebViewClient;
import android.widget.Toast;

import androidx.activity.result.ActivityResultLauncher;
import androidx.activity.result.contract.ActivityResultContracts;
import androidx.appcompat.app.AppCompatActivity;
import androidx.core.content.FileProvider;

import net.kdt.pojavlaunch.extra.ExtraConstants;
import net.kdt.pojavlaunch.extra.ExtraCore;
import net.kdt.pojavlaunch.lifecycle.ContextExecutor;
import net.kdt.pojavlaunch.multirt.MultiRTUtils;
import net.kdt.pojavlaunch.prefs.LauncherPreferences;
import net.kdt.pojavlaunch.tasks.AsyncMinecraftDownloader;
import net.kdt.pojavlaunch.tasks.AsyncVersionList;
import net.kdt.pojavlaunch.tasks.MinecraftDownloader;
import net.kdt.pojavlaunch.value.MinecraftAccount;
import net.kdt.pojavlaunch.value.launcherprofiles.LauncherProfiles;
import net.kdt.pojavlaunch.value.launcherprofiles.MinecraftProfile;

import org.json.JSONArray;
import org.json.JSONObject;

import java.io.BufferedReader;
import java.io.File;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.InputStreamReader;
import java.net.HttpURLConnection;
import java.net.URL;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.UUID;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.zip.ZipEntry;
import java.util.zip.ZipInputStream;

/**
 * Sapphire Launcher custom frontend activity that directly drives the REAL
 * PojavLauncher engine (Auto OpenJDK 21 -> MinecraftDownloader -> MainActivity -> libpojavexec.so).
 */
public class SapphireLauncherActivity extends AppCompatActivity {

    private static final String SAPPHIRE_JRE21_NAME = "Sapphire-JRE-21";
    private static final String MOJO_RELEASES_API =
            "https://api.github.com/repos/MojoLauncher/android-openjdk-build-17-25/releases/latest";
    private static final String FALLBACK_JRE21_ZIP_URL =
            "https://github.com/QuestCraftPlusPlus/android-openjdk-build-multiarch/releases/download/jre22-6.0.0/JRE-21.zip";

    private WebView mWebView;
    private final ExecutorService mIo = Executors.newCachedThreadPool();
    private final AtomicBoolean mInstallingJre = new AtomicBoolean(false);
    private ValueCallback<Uri[]> mFilePathCallback;

    private final ActivityResultLauncher<Intent> mFileChooserLauncher =
            registerForActivityResult(new ActivityResultContracts.StartActivityForResult(), result -> {
                if (mFilePathCallback == null) return;
                ValueCallback<Uri[]> cb = mFilePathCallback;
                mFilePathCallback = null;
                Uri[] uris = null;
                if (result.getResultCode() == Activity.RESULT_OK && result.getData() != null) {
                    Intent data = result.getData();
                    if (data.getClipData() != null) {
                        int count = data.getClipData().getItemCount();
                        uris = new Uri[count];
                        for (int i = 0; i < count; i++) {
                            uris[i] = data.getClipData().getItemAt(i).getUri();
                        }
                    } else if (data.getData() != null) {
                        uris = new Uri[]{data.getData()};
                    }
                }
                cb.onReceiveValue(uris);
            });

    @SuppressLint("SetJavaScriptEnabled")
    @Override
    protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);

        // Initialize PojavLauncher core paths, preferences, and profiles
        Tools.initStorageConstants(this);
        LauncherPreferences.loadPreferences(this);
        LauncherProfiles.load();
        ContextExecutor.setActivity(this);

        // Preload Mojang version_manifest_v2.json into ExtraCore
        new AsyncVersionList().getVersionList(versionList -> {
            if (versionList != null) {
                ExtraCore.setValue(ExtraConstants.RELEASE_TABLE, versionList);
                emitLog("[PojavEngine] Loaded Mojang version list (" + (versionList.versions != null ? versionList.versions.length : 0) + " versions)");
            }
        }, false);

        mWebView = new WebView(this);
        mWebView.setFocusable(true);
        mWebView.setFocusableInTouchMode(true);

        WebSettings ws = mWebView.getSettings();
        ws.setJavaScriptEnabled(true);
        ws.setDomStorageEnabled(true);
        ws.setDatabaseEnabled(true);
        ws.setAllowFileAccess(true);
        ws.setCacheMode(WebSettings.LOAD_DEFAULT);
        ws.setMixedContentMode(WebSettings.MIXED_CONTENT_NEVER_ALLOW);

        mWebView.setWebChromeClient(new WebChromeClient() {
            @Override
            public boolean onShowFileChooser(WebView webView,
                                             ValueCallback<Uri[]> filePathCallback,
                                             FileChooserParams fileChooserParams) {
                if (mFilePathCallback != null) mFilePathCallback.onReceiveValue(null);
                mFilePathCallback = filePathCallback;
                try {
                    Intent intent = fileChooserParams != null
                            ? fileChooserParams.createIntent()
                            : new Intent(Intent.ACTION_GET_CONTENT).addCategory(Intent.CATEGORY_OPENABLE).setType("*/*");
                    mFileChooserLauncher.launch(intent);
                    return true;
                } catch (Exception e) {
                    mFilePathCallback = null;
                    try {
                        Intent fallback = new Intent(Intent.ACTION_GET_CONTENT)
                                .addCategory(Intent.CATEGORY_OPENABLE)
                                .setType("image/*");
                        mFilePathCallback = filePathCallback;
                        mFileChooserLauncher.launch(Intent.createChooser(fallback, "Select file"));
                        return true;
                    } catch (Exception ex) {
                        mFilePathCallback = null;
                        toast("No file picker found");
                        return false;
                    }
                }
            }
        });

        mWebView.setWebViewClient(new WebViewClient() {
            @Override
            public boolean shouldOverrideUrlLoading(WebView view, WebResourceRequest request) {
                Uri uri = request.getUrl();
                if (uri == null) return false;
                String host = uri.getHost() != null ? uri.getHost() : "";
                if ("http".equals(uri.getScheme()) || "https".equals(uri.getScheme())) {
                    if (host.contains("modrinth.com") || host.contains("ely.by") || host.contains("microsoft.com")) {
                        startActivity(new Intent(Intent.ACTION_VIEW, uri));
                        return true;
                    }
                }
                return false;
            }
        });

        mWebView.addJavascriptInterface(new SapphireBridge(this, mWebView), "SapphireBridge");
        setContentView(mWebView);
        mWebView.loadUrl("file:///android_asset/sapphire/index.html");
    }

    @Override
    protected void onResume() {
        super.onResume();
        ContextExecutor.setActivity(this);
    }

    @Override
    protected void onDestroy() {
        ContextExecutor.clearActivity();
        super.onDestroy();
    }

    @Override
    public void onBackPressed() {
        if (mWebView != null && mWebView.canGoBack()) {
            mWebView.goBack();
        } else {
            super.onBackPressed();
        }
    }

    private File getGameDir() {
        File dir = new File(Tools.DIR_GAME_HOME);
        if (!dir.exists()) dir.mkdirs();
        new File(dir, "mods").mkdirs();
        return dir;
    }

    private String mapRenderer(String uiRenderer) {
        if (uiRenderer == null) return "opengles2";
        switch (uiRenderer.toLowerCase(Locale.ROOT)) {
            case "zink":
                return "vulkan_zink";
            case "virgl":
                return "opengles2";
            case "angle":
            case "ltw":
                return "opengles3_ltw";
            default:
                return "opengles2";
        }
    }

    private String detectArchToken() {
        if (Build.SUPPORTED_ABIS != null && Build.SUPPORTED_ABIS.length > 0) {
            String abi = Build.SUPPORTED_ABIS[0].toLowerCase(Locale.ROOT);
            if (abi.contains("arm64") || abi.contains("aarch64")) return "arm64";
            if (abi.contains("armeabi") || abi.contains("arm")) return "arm";
            if (abi.contains("x86_64")) return "x86_64";
            if (abi.contains("x86")) return "x86";
        }
        return "arm64";
    }

    private int requiredJavaMajor(String mcVersion) {
        return 21;
    }

    private String findCompatibleRuntime(int requiredMajor) {
        try {
            List<net.kdt.pojavlaunch.multirt.Runtime> runtimes = MultiRTUtils.getRuntimes();
            net.kdt.pojavlaunch.multirt.Runtime exact = null;
            net.kdt.pojavlaunch.multirt.Runtime bestNewer = null;
            for (net.kdt.pojavlaunch.multirt.Runtime r : runtimes) {
                if (r == null || r.versionString == null || r.javaVersion <= 0) continue;
                if (r.javaVersion == requiredMajor) {
                    exact = r;
                    break;
                }
                if (r.javaVersion > requiredMajor) {
                    if (bestNewer == null || r.javaVersion < bestNewer.javaVersion) {
                        bestNewer = r;
                    }
                }
            }
            if (exact != null) return exact.name;
            if (bestNewer != null) return bestNewer.name;
        } catch (Throwable t) {
            emitLog("[JRE] Failed to scan installed runtimes: " + t.getMessage());
        }
        return null;
    }

    private void emitJreProgress(boolean active, String stage, int pct, String detail, boolean isError) {
        try {
            JSONObject payload = new JSONObject();
            payload.put("active", active);
            payload.put("stage", stage != null ? stage : "");
            payload.put("pct", pct);
            payload.put("detail", detail != null ? detail : "");
            payload.put("error", isError);
            String js = "window.onSapphireJreProgress && window.onSapphireJreProgress(" + payload.toString() + ")";
            runOnUiThread(() -> {
                if (mWebView != null) mWebView.evaluateJavascript(js, null);
            });
        } catch (Throwable ignored) {}
    }

    private HttpURLConnection openWithRedirects(String rawUrl) throws IOException {
        String current = rawUrl;
        for (int i = 0; i < 8; i++) {
            HttpURLConnection conn = (HttpURLConnection) new URL(current).openConnection();
            conn.setInstanceFollowRedirects(false);
            conn.setConnectTimeout(20000);
            conn.setReadTimeout(60000);
            conn.setRequestProperty("User-Agent", "SapphireLauncher/1.0 (PojavEngine; Android)");
            conn.setRequestProperty("Accept", "*/*");
            int code = conn.getResponseCode();
            if (code == HttpURLConnection.HTTP_MOVED_PERM
                    || code == HttpURLConnection.HTTP_MOVED_TEMP
                    || code == HttpURLConnection.HTTP_SEE_OTHER
                    || code == 307 || code == 308) {
                String loc = conn.getHeaderField("Location");
                conn.disconnect();
                if (loc == null || loc.isEmpty()) {
                    throw new IOException("Redirect without Location header from " + current);
                }
                current = new URL(new URL(current), loc).toString();
                continue;
            }
            if (code < 200 || code >= 300) {
                conn.disconnect();
                throw new IOException("HTTP " + code + " for " + current);
            }
            return conn;
        }
        throw new IOException("Too many redirects for " + rawUrl);
    }

    private String fetchText(String url) throws IOException {
        HttpURLConnection conn = openWithRedirects(url);
        try (BufferedReader br = new BufferedReader(new InputStreamReader(conn.getInputStream(), StandardCharsets.UTF_8))) {
            StringBuilder sb = new StringBuilder();
            String line;
            while ((line = br.readLine()) != null) sb.append(line).append('\n');
            return sb.toString();
        } finally {
            conn.disconnect();
        }
    }

    private void downloadFileWithProgress(String url, File dest, String stageLabel) throws IOException {
        HttpURLConnection conn = openWithRedirects(url);
        long total = conn.getContentLengthLong();
        long read = 0;
        int lastPct = -1;
        long lastUiMs = 0;
        try (InputStream in = conn.getInputStream(); FileOutputStream fos = new FileOutputStream(dest)) {
            byte[] buf = new byte[32768];
            int n;
            while ((n = in.read(buf)) != -1) {
                fos.write(buf, 0, n);
                read += n;
                long now = System.currentTimeMillis();
                if (total > 0) {
                    int pct = (int) Math.min(100, (read * 100L) / total);
                    if (pct != lastPct && (now - lastUiMs >= 80 || pct == 100)) {
                        lastPct = pct;
                        lastUiMs = now;
                        String mb = String.format(Locale.US, "%.1f / %.1f MB", read / 1048576.0, total / 1048576.0);
                        emitJreProgress(true, stageLabel, pct, mb, false);
                        if (pct % 10 == 0 || pct == 100) {
                            emitLog("[JRE] " + stageLabel + ": " + pct + "% (" + mb + ")");
                        }
                    }
                } else if (now - lastUiMs >= 200) {
                    lastUiMs = now;
                    String mb = String.format(Locale.US, "%.1f MB", read / 1048576.0);
                    emitJreProgress(true, stageLabel, -1, mb, false);
                }
            }
        } finally {
            conn.disconnect();
        }
    }

    private String[] resolveMojoJre21Urls(String archToken) {
        try {
            String json = fetchText(MOJO_RELEASES_API);
            JSONObject release = new JSONObject(json);
            JSONArray assets = release.optJSONArray("assets");
            if (assets == null) return null;

            String singleUrl = null;
            String universalUrl = null;
            String binUrl = null;

            for (int i = 0; i < assets.length(); i++) {
                JSONObject a = assets.getJSONObject(i);
                String name = a.optString("name", "").toLowerCase(Locale.ROOT);
                String dl = a.optString("browser_download_url", "");
                if (dl.isEmpty()) continue;

                boolean is21 = name.contains("21") && (name.contains("jre") || name.contains("jdk"));
                if (!is21 || name.contains("ios")) continue;

                boolean archMatch = name.contains(archToken)
                        || ("arm64".equals(archToken) && name.contains("aarch64"));

                if (name.endsWith(".tar.xz")) {
                    if (archMatch && name.contains("bin-")) {
                        binUrl = dl;
                    } else if (name.contains("universal")) {
                        universalUrl = dl;
                    } else if (archMatch && singleUrl == null) {
                        singleUrl = dl;
                    }
                } else if (name.endsWith(".zip") && archMatch && singleUrl == null) {
                    singleUrl = dl;
                }
            }

            if (universalUrl != null && binUrl != null) {
                return new String[]{null, universalUrl, binUrl};
            }
            if (singleUrl != null) {
                return new String[]{singleUrl, null, null};
            }
        } catch (Throwable t) {
            emitLog("[JRE] MojoLauncher API lookup skipped: " + t.getMessage());
        }
        return null;
    }

    private File findReleaseDir(File dir, int maxDepth) {
        if (dir == null || !dir.isDirectory() || maxDepth < 0) return null;
        if (new File(dir, "release").isFile()) return dir;
        File[] children = dir.listFiles();
        if (children == null) return null;
        for (File c : children) {
            if (c.isDirectory()) {
                File found = findReleaseDir(c, maxDepth - 1);
                if (found != null) return found;
            }
        }
        return null;
    }

    private void copyDirectory(File src, File dst) throws IOException {
        if (!dst.exists() && !dst.mkdirs()) {
            throw new IOException("Cannot create dir: " + dst.getAbsolutePath());
        }
        File[] children = src.listFiles();
        if (children == null) return;
        byte[] buf = new byte[32768];
        for (File c : children) {
            File target = new File(dst, c.getName());
            if (c.isDirectory()) {
                copyDirectory(c, target);
            } else {
                try (InputStream in = new FileInputStream(c); FileOutputStream out = new FileOutputStream(target)) {
                    int n;
                    while ((n = in.read(buf)) != -1) out.write(buf, 0, n);
                }
                String name = target.getName();
                if (name.endsWith(".so") || name.equals("jspawnhelper") || (target.getParentFile() != null && target.getParentFile().getName().equals("bin"))) {
                    //noinspection ResultOfMethodCallIgnored
                    target.setExecutable(true, false);
                }
            }
        }
    }

    private void collectTarXzFiles(File dir, List<File> out) {
        if (dir == null || !dir.isDirectory()) return;
        File[] children = dir.listFiles();
        if (children == null) return;
        for (File c : children) {
            if (c.isDirectory()) {
                collectTarXzFiles(c, out);
            } else if (c.getName().toLowerCase(Locale.ROOT).endsWith(".tar.xz")) {
                out.add(c);
            }
        }
    }

    private void installFromZipFile(File zipFile, String archToken, String runtimeName) throws IOException {
        File extractDir = new File(getCacheDir(), "sapphire_jre_extract");
        if (extractDir.exists()) deleteRecursive(extractDir);
        if (!extractDir.mkdirs()) throw new IOException("Failed to create temp extract dir");
        String canonicalExtract = extractDir.getCanonicalPath() + File.separator;

        emitJreProgress(true, "Распаковка OpenJDK 21...", -1, "Подготовка архива", false);

        int entryCount = 0;
        long lastUiMs = 0;
        try (ZipInputStream zis = new ZipInputStream(new FileInputStream(zipFile))) {
            ZipEntry entry;
            byte[] buf = new byte[32768];
            while ((entry = zis.getNextEntry()) != null) {
                File out = new File(extractDir, entry.getName());
                String canonicalOut = out.getCanonicalPath();
                if (!canonicalOut.startsWith(canonicalExtract) && !canonicalOut.equals(extractDir.getCanonicalPath())) {
                    zis.closeEntry();
                    continue;
                }
                if (entry.isDirectory()) {
                    //noinspection ResultOfMethodCallIgnored
                    out.mkdirs();
                } else {
                    File parent = out.getParentFile();
                    if (parent != null && !parent.exists()) {
                        //noinspection ResultOfMethodCallIgnored
                        parent.mkdirs();
                    }
                    try (FileOutputStream fos = new FileOutputStream(out)) {
                        int n;
                        while ((n = zis.read(buf)) != -1) fos.write(buf, 0, n);
                    }
                }
                entryCount++;
                long now = System.currentTimeMillis();
                if (now - lastUiMs >= 250) {
                    lastUiMs = now;
                    emitJreProgress(true, "Распаковка OpenJDK 21...", -1, "Файлов: " + entryCount, false);
                }
                zis.closeEntry();
            }
        }

        try {
            // Case A: ZIP contains .tar.xz archives (Pojav / MojoLauncher CI artifacts)
            List<File> tarXzFiles = new ArrayList<>();
            collectTarXzFiles(extractDir, tarXzFiles);

            if (!tarXzFiles.isEmpty()) {
                File singleTarXz = null;
                File universalTarXz = null;
                File binTarXz = null;
                for (File f : tarXzFiles) {
                    String base = f.getName().toLowerCase(Locale.ROOT);
                    if (base.contains("universal")) {
                        universalTarXz = f;
                    } else if (base.contains("bin-") && (base.contains(archToken) || ("arm64".equals(archToken) && base.contains("aarch64")))) {
                        binTarXz = f;
                    } else if (singleTarXz == null) {
                        singleTarXz = f;
                    }
                }
                if (universalTarXz != null && binTarXz != null) {
                    emitLog("[JRE] Unpacking universal + bin-" + archToken + "...");
                    emitJreProgress(true, "Установка OpenJDK 21...", -1, "Распаковка компонентов", false);
                    try (InputStream uIn = new FileInputStream(universalTarXz);
                         InputStream bIn = new FileInputStream(binTarXz)) {
                        MultiRTUtils.installRuntimeNamedBinpack(uIn, bIn, runtimeName, "sapphire-auto-21");
                    }
                    return;
                }
                if (singleTarXz != null) {
                    emitLog("[JRE] Unpacking " + singleTarXz.getName() + "...");
                    emitJreProgress(true, "Установка OpenJDK 21...", -1, singleTarXz.getName(), false);
                    try (InputStream tIn = new FileInputStream(singleTarXz)) {
                        MultiRTUtils.installRuntimeNamed(Tools.NATIVE_LIB_DIR, tIn, runtimeName);
                    }
                    return;
                }
            }

            // Case B: ZIP directly contains extracted JRE tree (e.g. QuestCraftPlusPlus JRE-21.zip)
            File releaseDir = findReleaseDir(extractDir, 3);
            if (releaseDir == null) {
                throw new IOException("Архив JRE не содержит release или .tar.xz");
            }
            emitLog("[JRE] Installing extracted runtime tree from " + releaseDir.getName() + "...");
            emitJreProgress(true, "Установка OpenJDK 21...", -1, "Копирование рантайма", false);
            File runtimeDest = new File(Tools.MULTIRT_HOME, runtimeName);
            if (runtimeDest.exists()) deleteRecursive(runtimeDest);
            if (!runtimeDest.getParentFile().exists()) {
                //noinspection ResultOfMethodCallIgnored
                runtimeDest.getParentFile().mkdirs();
            }
            copyDirectory(releaseDir, runtimeDest);
        } finally {
            deleteRecursive(extractDir);
        }
    }

    private void deleteRecursive(File f) {
        if (f == null || !f.exists()) return;
        if (f.isDirectory()) {
            File[] children = f.listFiles();
            if (children != null) {
                for (File c : children) deleteRecursive(c);
            }
        }
        //noinspection ResultOfMethodCallIgnored
        f.delete();
    }

    private String installOpenJdk21Sync() throws IOException {
        String archToken = detectArchToken();
        String runtimeName = SAPPHIRE_JRE21_NAME;
        File tempDir = new File(getCacheDir(), "sapphire_jre_dl");
        if (tempDir.exists()) deleteRecursive(tempDir);
        if (!tempDir.mkdirs()) throw new IOException("Cannot create download cache dir");

        try {
            emitJreProgress(true, "Поиск OpenJDK 21...", 0, "Подключение к GitHub", false);
            boolean installed = false;
            String[] mojo = resolveMojoJre21Urls(archToken);
            if (mojo != null) {
                try {
                    if (mojo[1] != null && mojo[2] != null) {
                        emitLog("[JRE] Downloading OpenJDK 21 binpack (MojoLauncher)...");
                        File uFile = new File(tempDir, "universal.tar.xz");
                        File bFile = new File(tempDir, "bin-" + archToken + ".tar.xz");
                        downloadFileWithProgress(mojo[1], uFile, "Скачивание OpenJDK 21 (ядро)");
                        downloadFileWithProgress(mojo[2], bFile, "Скачивание OpenJDK 21 (" + archToken + ")");
                        emitJreProgress(true, "Установка OpenJDK 21...", -1, "Распаковка компонентов", false);
                        try (InputStream uIn = new FileInputStream(uFile);
                             InputStream bIn = new FileInputStream(bFile)) {
                            MultiRTUtils.installRuntimeNamedBinpack(uIn, bIn, runtimeName, "sapphire-auto-21");
                        }
                        installed = true;
                    } else if (mojo[0] != null) {
                        emitLog("[JRE] Downloading OpenJDK 21 (MojoLauncher): " + mojo[0]);
                        boolean isZip = mojo[0].toLowerCase(Locale.ROOT).endsWith(".zip");
                        File dlFile = new File(tempDir, isZip ? "jre21.zip" : "jre21.tar.xz");
                        downloadFileWithProgress(mojo[0], dlFile, "Скачивание OpenJDK 21");
                        if (isZip) {
                            installFromZipFile(dlFile, archToken, runtimeName);
                        } else {
                            emitJreProgress(true, "Установка OpenJDK 21...", -1, "Распаковка tar.xz", false);
                            try (InputStream in = new FileInputStream(dlFile)) {
                                MultiRTUtils.installRuntimeNamed(Tools.NATIVE_LIB_DIR, in, runtimeName);
                            }
                        }
                        installed = true;
                    }
                } catch (Throwable t) {
                    emitLog("[JRE] Primary MojoLauncher download failed: " + t.getMessage());
                }
            }

            if (!installed) {
                emitLog("[JRE] Downloading OpenJDK 21 from fallback mirror...");
                File zipFile = new File(tempDir, "JRE-21.zip");
                downloadFileWithProgress(FALLBACK_JRE21_ZIP_URL, zipFile, "Скачивание OpenJDK 21");
                installFromZipFile(zipFile, archToken, runtimeName);
            }

            emitJreProgress(true, "Проверка OpenJDK 21...", 100, "Настройка библиотек", false);
            MultiRTUtils.postPrepare(runtimeName);
            net.kdt.pojavlaunch.multirt.Runtime rt = MultiRTUtils.forceReread(runtimeName);
            if (rt == null || rt.versionString == null || rt.javaVersion < 17) {
                throw new IOException("Installed runtime verification failed");
            }
            emitLog("[JRE] Installed " + runtimeName + " (Java " + rt.versionString + ", " + rt.arch + ")");
            emitJreProgress(true, "OpenJDK 21 готов", 100, "Java " + rt.versionString + " (" + rt.arch + ")", false);
            return runtimeName;
        } finally {
            deleteRecursive(tempDir);
        }
    }

    private void emitLog(String line) {
        String quoted = JSONObject.quote(line);
        runOnUiThread(() -> {
            if (mWebView != null) {
                mWebView.evaluateJavascript("window.onSapphireLog && window.onSapphireLog(" + quoted + ")", null);
            }
        });
    }

    private void startPojavDownloadAndLaunch(String normalized, JMinecraftVersionList.Version mcVersion) {
        runOnUiThread(() -> {
            emitJreProgress(true, "Загрузка Minecraft " + normalized, -1, "Проверка файлов игры...", false);
            emitLog("[PojavEngine] Downloading game files for " + normalized + "...");
            new MinecraftDownloader().start(
                    SapphireLauncherActivity.this,
                    mcVersion,
                    normalized,
                    new AsyncMinecraftDownloader.DoneListener() {
                        @Override
                        public void onDownloadDone() {
                            emitLog("[PojavEngine] Download complete! Starting MainActivity...");
                            emitJreProgress(false, "", 100, "", false);
                            runOnUiThread(() -> {
                                Intent mainIntent = new Intent(SapphireLauncherActivity.this, MainActivity.class);
                                mainIntent.putExtra(MainActivity.INTENT_MINECRAFT_VERSION, normalized);
                                mainIntent.addFlags(Intent.FLAG_ACTIVITY_SINGLE_TOP);
                                startActivity(mainIntent);
                            });
                        }

                        @Override
                        public void onDownloadFailed(Throwable throwable) {
                            String err = throwable != null ? throwable.getMessage() : "Unknown download error";
                            emitLog("[ERROR] Minecraft download failed: " + err);
                            emitJreProgress(true, "Ошибка запуска", 0, err, true);
                        }
                    }
            );
        });
    }

    private void toast(String msg) {
        runOnUiThread(() -> Toast.makeText(this, msg, Toast.LENGTH_SHORT).show());
    }

    public class SapphireBridge {
        private final Context ctx;
        private final WebView view;

        public SapphireBridge(Context ctx, WebView view) {
            this.ctx = ctx;
            this.view = view;
        }

        @JavascriptInterface
        public boolean isRealPojavEngine() {
            return true;
        }

        @JavascriptInterface
        public String getInstalledRuntimes() {
            JSONArray arr = new JSONArray();
            try {
                for (net.kdt.pojavlaunch.multirt.Runtime r : MultiRTUtils.getRuntimes()) {
                    if (r == null || r.versionString == null) continue;
                    JSONObject o = new JSONObject();
                    o.put("name", r.name);
                    o.put("version", r.versionString);
                    o.put("javaVersion", r.javaVersion);
                    o.put("arch", r.arch);
                    arr.put(o);
                }
            } catch (Throwable ignored) {}
            return arr.toString();
        }

        @JavascriptInterface
        public void installJre21() {
            if (!mInstallingJre.compareAndSet(false, true)) return;
            mIo.execute(() -> {
                try {
                    installOpenJdk21Sync();
                    try { Thread.sleep(700); } catch (InterruptedException ignored) {}
                    emitJreProgress(false, "", 100, "", false);
                } catch (Exception e) {
                    emitLog("[ERROR] Auto-install OpenJDK 21 failed: " + e.getMessage());
                    emitJreProgress(true, "Ошибка установки OpenJDK 21", 0, e.getMessage(), true);
                } finally {
                    mInstallingJre.set(false);
                }
            });
        }

        @JavascriptInterface
        public String getEngineInfo() {
            try {
                JSONObject o = new JSONObject();
                o.put("engine", "PojavLauncher v3_openjdk");
                o.put("gameDir", getGameDir().getAbsolutePath());
                o.put("abi", Build.SUPPORTED_ABIS.length > 0 ? Build.SUPPORTED_ABIS[0] : "arm64-v8a");
                o.put("currentAccount", PojavProfile.getCurrentProfileName(ctx));
                o.put("hasJre21", findCompatibleRuntime(21) != null);
                JSONArray profiles = new JSONArray();
                if (LauncherProfiles.mainProfileJson != null && LauncherProfiles.mainProfileJson.profiles != null) {
                    for (String k : LauncherProfiles.mainProfileJson.profiles.keySet()) {
                        MinecraftProfile p = LauncherProfiles.mainProfileJson.profiles.get(k);
                        if (p == null) continue;
                        JSONObject pj = new JSONObject();
                        pj.put("id", k);
                        pj.put("name", p.name != null ? p.name : "Default");
                        pj.put("mc", p.lastVersionId != null ? p.lastVersionId : "1.21.4");
                        profiles.put(pj);
                    }
                }
                o.put("profiles", profiles);
                return o.toString();
            } catch (Exception e) {
                return "{}";
            }
        }

        @JavascriptInterface
        public void showKeyboard() {
            runOnUiThread(() -> {
                view.requestFocus();
                InputMethodManager imm = (InputMethodManager) ctx.getSystemService(Context.INPUT_METHOD_SERVICE);
                if (imm != null) imm.showSoftInput(view, InputMethodManager.SHOW_IMPLICIT);
            });
        }

        @JavascriptInterface
        public String getGameFolderPath() {
            return getGameDir().getAbsolutePath();
        }

        @JavascriptInterface
        public void openGameFolder() {
            File dir = getGameDir();
            runOnUiThread(() -> {
                try {
                    Uri uri = FileProvider.getUriForFile(ctx, ctx.getPackageName() + ".provider", dir);
                    Intent intent = new Intent(Intent.ACTION_VIEW);
                    intent.setDataAndType(uri, DocumentsContract.Document.MIME_TYPE_DIR);
                    intent.addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION | Intent.FLAG_GRANT_WRITE_URI_PERMISSION | Intent.FLAG_ACTIVITY_NEW_TASK);
                    startActivity(Intent.createChooser(intent, "Open .minecraft folder"));
                } catch (Exception e) {
                    try {
                        Intent fallback = new Intent(Intent.ACTION_OPEN_DOCUMENT_TREE);
                        fallback.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK);
                        startActivity(fallback);
                    } catch (Exception ex) {
                        toast("Folder: " + dir.getAbsolutePath());
                    }
                }
            });
        }

        @JavascriptInterface
        public void saveConfig(String configJson) {
            mIo.execute(() -> {
                try {
                    File f = new File(getGameDir(), "sapphire_config.json");
                    Tools.write(f.getAbsolutePath(), configJson);
                } catch (Exception e) {
                    emitLog("[Config] Save error: " + e.getMessage());
                }
            });
        }

        @JavascriptInterface
        public String loadConfig() {
            try {
                File f = new File(getGameDir(), "sapphire_config.json");
                return f.exists() ? Tools.read(f.getAbsolutePath()) : "";
            } catch (Exception e) {
                return "";
            }
        }

        @JavascriptInterface
        public void saveAccount(String accountJson) {
            mIo.execute(() -> {
                try {
                    JSONObject j = new JSONObject(accountJson);
                    String name = j.optString("name", "Player");
                    String type = j.optString("type", "Offline");
                    String uuid = j.optString("uuid", UUID.nameUUIDFromBytes(("OfflinePlayer:" + name).getBytes()).toString());

                    MinecraftAccount acc = new MinecraftAccount();
                    acc.username = name;
                    acc.profileId = uuid;
                    acc.isMicrosoft = "Microsoft".equalsIgnoreCase(type);
                    acc.accessToken = j.optString("accessToken", "0");
                    acc.save();
                    PojavProfile.setCurrentProfile(ctx, name);
                    emitLog("[Account] Active Pojav account set: " + name + " (" + type + ")");
                } catch (Exception e) {
                    emitLog("[Account] Error: " + e.getMessage());
                }
            });
        }

        @JavascriptInterface
        public void startMicrosoftAuth() {
            runOnUiThread(() -> {
                toast("Opening Pojav Microsoft Login...");
                startActivity(new Intent(SapphireLauncherActivity.this, LauncherActivity.class));
            });
        }

        @JavascriptInterface
        public void openClassicPojav() {
            runOnUiThread(() -> startActivity(new Intent(SapphireLauncherActivity.this, LauncherActivity.class)));
        }

        @JavascriptInterface
        public void downloadMod(String downloadUrl, String fileName, String instanceId) {
            mIo.execute(() -> {
                String safe = fileName.replaceAll("[^a-zA-Z0-9._-]", "_");
                File modsDir = new File(getGameDir(), "mods");
                if (!modsDir.exists()) modsDir.mkdirs();
                File out = new File(modsDir, safe);
                try {
                    emitLog("[Modrinth] Downloading " + safe + "...");
                    HttpURLConnection conn = openWithRedirects(downloadUrl);
                    try (InputStream in = conn.getInputStream(); FileOutputStream fos = new FileOutputStream(out)) {
                        byte[] buf = new byte[16384];
                        int r;
                        while ((r = in.read(buf)) != -1) fos.write(buf, 0, r);
                    } finally {
                        conn.disconnect();
                    }
                    emitLog("[Modrinth] Installed -> " + out.getAbsolutePath());
                    toast("Installed " + safe);
                } catch (Exception e) {
                    emitLog("[ERROR] Mod download failed: " + e.getMessage());
                    toast("Download failed");
                }
            });
        }

        @JavascriptInterface
        public void launchGame(String configJson) {
            mIo.execute(() -> {
                try {
                    JSONObject cfg = new JSONObject(configJson);
                    String mcVer = cfg.optString("mcVersion", "1.21.4");
                    String profileName = cfg.optString("name", "Sapphire");
                    int ramMb = cfg.optInt("ramMb", 2048);
                    String renderer = mapRenderer(cfg.optString("renderer", "gl4es"));
                    String flags = cfg.optString("flags", "");
                    JSONObject acctObj = cfg.optJSONObject("account");

                    // 1. Apply settings directly into PojavLauncher Preferences
                    LauncherPreferences.DEFAULT_PREF.edit()
                            .putInt("allocation", ramMb)
                            .putString("renderer", renderer)
                            .putString("javaArgs", flags)
                            .apply();
                    LauncherPreferences.loadPreferences(ctx);

                    // 2. Sync active account into real Pojav MinecraftAccount
                    if (acctObj != null) {
                        String accName = acctObj.optString("name", "Player");
                        String accType = acctObj.optString("type", "Offline");
                        String accUuid = acctObj.optString("uuid", UUID.nameUUIDFromBytes(("OfflinePlayer:" + accName).getBytes()).toString());
                        MinecraftAccount acc = MinecraftAccount.load(accName);
                        if (acc == null) {
                            acc = new MinecraftAccount();
                            acc.username = accName;
                            acc.profileId = accUuid;
                            acc.isMicrosoft = "Microsoft".equalsIgnoreCase(accType);
                            acc.accessToken = acctObj.optString("accessToken", "0");
                            acc.save();
                        }
                        PojavProfile.setCurrentProfile(ctx, accName);
                    }

                    // 3. Auto-install OpenJDK 21 if no compatible runtime is installed yet
                    int reqJava = requiredJavaMajor(mcVer);
                    String rtName = findCompatibleRuntime(reqJava);
                    if (rtName == null) {
                        if (!mInstallingJre.compareAndSet(false, true)) return;
                        try {
                            emitLog("[JRE] No compatible Java " + reqJava + "+ found. Starting automatic OpenJDK 21 install...");
                            rtName = installOpenJdk21Sync();
                        } finally {
                            mInstallingJre.set(false);
                        }
                    } else {
                        emitLog("[JRE] Using installed runtime: " + rtName);
                    }

                    // 4. Create/update real MinecraftProfile in Pojav LauncherProfiles (valid UUID key required!)
                    LauncherProfiles.load();
                    String rawId = cfg.optString("instanceId", profileName);
                    String profileId = UUID.nameUUIDFromBytes(("sapphire:" + rawId).getBytes(StandardCharsets.UTF_8)).toString();
                    MinecraftProfile prof = new MinecraftProfile();
                    prof.name = profileName;
                    prof.lastVersionId = mcVer;
                    prof.pojavRendererName = renderer;
                    prof.javaArgs = flags;
                    prof.javaDir = Tools.LAUNCHERPROFILES_RTPREFIX + rtName;
                    LauncherProfiles.mainProfileJson.profiles.put(profileId, prof);
                    LauncherProfiles.write();
                    LauncherPreferences.DEFAULT_PREF.edit()
                            .putString(LauncherPreferences.PREF_KEY_CURRENT_PROFILE, profileId)
                            .commit();

                    // 5. Launch REAL PojavLauncher MinecraftDownloader -> MainActivity (libpojavexec.so + OpenJDK 21!)
                    String normalized = AsyncMinecraftDownloader.normalizeVersionId(mcVer);
                    JMinecraftVersionList.Version mcVersion = AsyncMinecraftDownloader.getListedVersion(normalized);

                    emitLog("[PojavEngine] Launching real Minecraft " + normalized + " | Java: " + rtName + " | RAM: " + ramMb + "MB | Renderer: " + renderer);
                    if (mcVersion == null) {
                        emitLog("[PojavEngine] Version list missing; refreshing Mojang manifest...");
                        emitJreProgress(true, "Загрузка списка версий...", -1, "Mojang manifest", false);
                        new AsyncVersionList().getVersionList(versionList -> {
                            if (versionList != null) {
                                ExtraCore.setValue(ExtraConstants.RELEASE_TABLE, versionList);
                            }
                            JMinecraftVersionList.Version resolved = AsyncMinecraftDownloader.getListedVersion(normalized);
                            startPojavDownloadAndLaunch(normalized, resolved);
                        }, false);
                    } else {
                        startPojavDownloadAndLaunch(normalized, mcVersion);
                    }
                } catch (Exception e) {
                    emitLog("[ERROR] Pojav launch failed: " + e.getMessage());
                    emitJreProgress(true, "Ошибка запуска", 0, e.getMessage(), true);
                }
            });
        }
    }
}
