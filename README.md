# Sapphire Launcher (Android + GitHub Actions)

Готовый Android-проект (Kotlin + WebView с интерфейсом Halftone + Shimmer) для автоматической сборки APK через **GitHub Actions**.

## Возможности
- **Чистый интерфейс Halftone + Shimmer** (`app/src/main/assets/index.html`).
- **Автоматический вызов клавиатуры** при нажатии на текстовые поля (`windowSoftInputMode="adjustResize|stateVisible"` + `SapphireBridge.showKeyboard()`).
- **Аккаунты**:
  - **Offline (Без лицензии)** — произвольный никнейм с детерминированным UUID.
  - **Ely.by** — вход через `https://authserver.ely.by/auth/authenticate` + аргумент `-javaagent:authlib-injector.jar=ely.by`.
  - **Microsoft** — заготовка для OAuth 2.0 Device Code (укажите ваш Azure AD Client ID в `MainActivity.kt`).
- **Кнопка Open Game Folder** — открывает папку `.minecraft` (`Android/data/com.sapphire.launcher/files/.minecraft`) через проводник (`FileProvider`).
- **Встроенный Modrinth API** — поиск модов прямо внутри лаунчера по версии Minecraft и лоадеру (`fabric`, `forge`, `neoforge`, `quilt`) и прямое скачивание `.jar` в `.minecraft/mods/`.
- **Запуск Minecraft Java**: `GameLauncher.kt` создаёт структуру `.minecraft/`, формирует флаги JVM и стримит логи в консоль лаунчера. Для полноценного рендера настольного Minecraft Java на Android нужно добавить нативный ARM64 рантайм **OpenJDK 21 + LWJGL/GLFW** в `files/runtimes/jre-21/`.

## Как собрать APK через GitHub Actions
1. Создайте новый репозиторий на GitHub.
2. Распакуйте этот архив и загрузите все файлы в корень репозитория (включая скрытую папку `.github/workflows/build-apk.yml`).
3. Перейдите во вкладку **Actions** → **Build Sapphire Launcher APK** → **Run workflow** (или просто сделайте `git push` в `main`).
4. После завершения сборки скачайте готовый APK в разделе **Artifacts** → `Sapphire-Launcher-debug-apk`.
