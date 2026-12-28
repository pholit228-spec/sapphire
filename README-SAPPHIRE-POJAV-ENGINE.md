# Sapphire Launcher → Real PojavLauncher Engine Integration

Это НЕ скин поверх старых экранов, а **настоящий Sapphire Launcher (`SapphireLauncherActivity`)**, который запускает **реальный движок PojavLauncher `v3_openjdk`** (`MinecraftDownloader` → `MainActivity` → `libpojavexec.so` + Bionic OpenJDK + сенсорное управление).

## Как подключить за 1 минуту (Termux)
```bash
pkg update -y && pkg install -y git unzip
termux-setup-storage

# 1. Клонируем настоящий PojavLauncher (v3_openjdk)
git clone --depth 1 -b v3_openjdk https://github.com/PojavLauncherTeam/PojavLauncher.git ~/sapphire-pojav
cd ~/sapphire-pojav

# 2. Копируем интеграцию Sapphire
unzip -o ~/storage/downloads/Sapphire-Pojav-Engine-Integration.zip -d ~/sapphire-pojav
```

## Единственная правка в `app_pojavlauncher/src/main/AndroidManifest.xml`
Внутри `<application> ... </application>`:
1. Удалите `<intent-filter>` с `MAIN / LAUNCHER` у `LauncherActivity` (оставив сам `<activity android:name=".LauncherActivity" .../>`, чтобы можно было открывать его для Microsoft-входа и установщика модов!).
2. Добавьте:
```xml
<activity
    android:name=".SapphireLauncherActivity"
    android:configChanges="orientation|screenSize|keyboardHidden|keyboard"
    android:exported="true"
    android:theme="@style/Theme.AppCompat.Light.NoActionBar"
    android:windowSoftInputMode="adjustResize|stateVisible">
    <intent-filter>
        <action android:name="android.intent.action.MAIN" />
        <category android:name="android.intent.category.LAUNCHER" />
    </intent-filter>
</activity>
```

## Пуш и сборка настоящего APK через GitHub Actions
```bash
git remote set-url origin https://github.com/pholit228-spec/sapphire.git
git add -A
git commit -m "Integrate Sapphire Launcher UI directly with real Pojav engine"
git push -u origin v3_openjdk --force
```
