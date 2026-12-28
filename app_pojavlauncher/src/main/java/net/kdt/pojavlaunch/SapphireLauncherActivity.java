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
import net.kdt.pojavlaunch.lifecycle.ContextAwareDoneListener;
import net.kdt.pojavlaunch.lifecycle.ContextExecutor;
import net.kdt.pojavlaunch.tasks.AsyncVersionList;
import net.kdt.pojavlaunch.prefs.LauncherPreferences;
import net.kdt.pojavlaunch.tasks.AsyncMinecraftDownloader;
import net.kdt.pojavlaunch.tasks.MinecraftDownloader;
import net.kdt.pojavlaunch.value.MinecraftAccount;
import net.kdt.pojavlaunch.value.launcherprofiles.LauncherProfiles;
import net.kdt.pojavlaunch.value.launcherprofiles.MinecraftProfile;

import org.json.JSONArray;
import org.json.JSONObject;

import java.io.File;
import java.io.FileOutputStream;
import java.io.InputStream;
import java.net.HttpURLConnection;
import java.net.URL;
import java.util.UUID;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;

/**
 * Sapphire Launcher custom frontend activity that directly drives the REAL
 * PojavLauncher engine (MinecraftDownloader -> MainActivity -> libpojavexec.so + OpenJDK).
 */
public class SapphireLauncherActivity extends AppCompatActivity {

    private WebView mWebView;
    private final ExecutorService mIo = Executors.newCachedThreadPool();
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
                    Intent intent = fileChooserParams != null ? fileChooserParams.createIntent() : new Intent(Intent.ACTION_GET_CONTENT).addCategory(Intent.CATEGORY_OPENABLE).setType("*/*");
                    mFileChooserLauncher.launch(intent);
                    return true;
                } catch (Exception e) {
                    mFilePathCallback = null;
                    try {
                        Intent fallback = new Intent(Intent.ACTION_GET_CONTENT).addCategory(Intent.CATEGORY_OPENABLE).setType("image/*");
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
        switch (uiRenderer.toLowerCase()) {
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
            toast("Downloading Minecraft " + normalized + "...");
            emitLog("[PojavEngine] Downloading game files for " + normalized + "...");
            new MinecraftDownloader().start(
                    SapphireLauncherActivity.this,
                    mcVersion,
                    normalized,
                    new AsyncMinecraftDownloader.DoneListener() {
                        @Override
                        public void onDownloadDone() {
                            emitLog("[PojavEngine] Download complete! Starting MainActivity...");
                            runOnUiThread(() -> {
                                toast("Launching Minecraft " + normalized + "!");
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
                            runOnUiThread(() ->
                                Toast.makeText(SapphireLauncherActivity.this, "Launch error: " + err, Toast.LENGTH_LONG).show()
                            );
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
        public String getEngineInfo() {
            try {
                JSONObject o = new JSONObject();
                o.put("engine", "PojavLauncher v3_openjdk");
                o.put("gameDir", getGameDir().getAbsolutePath());
                o.put("abi", Build.SUPPORTED_ABIS.length > 0 ? Build.SUPPORTED_ABIS[0] : "arm64-v8a");
                o.put("currentAccount", PojavProfile.getCurrentProfileName(ctx));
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
                    HttpURLConnection conn = (HttpURLConnection) new URL(downloadUrl).openConnection();
                    conn.setConnectTimeout(15000);
                    conn.setReadTimeout(30000);
                    conn.setRequestProperty("User-Agent", "SapphireLauncher/1.0 (PojavEngine)");
                    try (InputStream in = conn.getInputStream(); FileOutputStream fos = new FileOutputStream(out)) {
                        byte[] buf = new byte[16384];
                        int r;
                        while ((r = in.read(buf)) != -1) fos.write(buf, 0, r);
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

                    // 3. Create/update real MinecraftProfile in Pojav LauncherProfiles
                    LauncherProfiles.load();
                    // Pojav's LauncherProfiles.normalizeProfileIds() requires EVERY profile key to be a valid UUID!
                    String rawId = cfg.optString("instanceId", profileName);
                    String profileId = UUID.nameUUIDFromBytes(("sapphire:" + rawId).getBytes(java.nio.charset.StandardCharsets.UTF_8)).toString();
                    MinecraftProfile prof = new MinecraftProfile();
                    prof.name = profileName;
                    prof.lastVersionId = mcVer;
                    prof.pojavRendererName = renderer;
                    prof.javaArgs = flags;
                    LauncherProfiles.mainProfileJson.profiles.put(profileId, prof);
                    LauncherProfiles.write();
                    LauncherPreferences.DEFAULT_PREF.edit()
                            .putString(LauncherPreferences.PREF_KEY_CURRENT_PROFILE, profileId)
                            .commit();

                    // 4. Launch REAL PojavLauncher MinecraftDownloader -> MainActivity (libpojavexec.so + OpenJDK!)
                    String normalized = AsyncMinecraftDownloader.normalizeVersionId(mcVer);
                    JMinecraftVersionList.Version mcVersion = AsyncMinecraftDownloader.getListedVersion(normalized);

                    emitLog("[PojavEngine] Launching real Minecraft " + normalized + " | RAM: " + ramMb + "MB | Renderer: " + renderer);
                    if (mcVersion == null) {
                        emitLog("[PojavEngine] Version list missing; refreshing Mojang manifest...");
                        toast("Loading Mojang version list...");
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
                    toast("Launch error: " + e.getMessage());
                }
            });
        }
    }
}
