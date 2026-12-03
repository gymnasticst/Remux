<p align="center">
  <img src="android/app/src/main/res/drawable/ic_launcher_fg.xml" width="128" alt="Remux">
</p>

<h1 align="center">Remux</h1>

<p align="center">
  <b>Мощный терминал для Android с PRoot-средами Ubuntu, Debian и Kali Linux.</b>
</p>

<p align="center">
  <a href="https://github.com/gymnasticst/Remux/actions/workflows/android.yml"><img src="https://github.com/gymnasticst/Remux/actions/workflows/android.yml/badge.svg" alt="Build"></a>
  <a href="https://github.com/gymnasticst/Remux/actions"><img src="https://img.shields.io/github/actions/workflow/status/gymnasticst/Remux/android.yml?branch=master&label=CI&logo=github" alt="CI"></a>
  <a href="https://github.com/gymnasticst/Remux/releases"><img src="https://img.shields.io/github/v/release/gymnasticst/Remux?logo=github&label=Release" alt="Release"></a>
  <a href="https://github.com/gymnasticst/Remux/blob/master/LICENSE"><img src="https://img.shields.io/badge/license-MIT-blue.svg" alt="License"></a>
  <a href="https://www.rust-lang.org/"><img src="https://img.shields.io/badge/Rust-core-orange?logo=rust&logoColor=white" alt="Rust"></a>
  <a href="https://developer.android.com/kotlin"><img src="https://img.shields.io/badge/Kotlin-Android-7F52FF?logo=kotlin&logoColor=white" alt="Kotlin"></a>
  <a href="https://t.me/nthntr"><img src="https://img.shields.io/badge/Telegram-%40nthntr-26A5E4?logo=telegram&logoColor=white" alt="Telegram"></a>
</p>

<p align="center">
  <a href="#русский">Русский</a> • <a href="#english">English</a>
</p>

---

## Русский

**Remux** — терминал для Android на базе Rust и Kotlin. Приложение совмещает VT-консоль, PTY, интеграцию PRoot и полноценные Linux-среды Ubuntu, Debian и Kali Linux.

### Возможности

- VT100/xterm-совместимая эмуляция терминала
- 256 цветов и true-color, альтернативный экран и scrollback
- Rust-ядро с PTY, JNI-мостом и поиском по буферу
- PRoot-среды Ubuntu, Debian и Kali Linux
- Автоматическое первое подключение и запуск shell
- Общий доступ к хранилищу Android через `/sdcard`
- Ubuntu и Debian с обновляемым окружением и базовыми пакетами
- Уведомления о завершении длительных команд
- Вкладки, темы, анимации и пользовательские палитры
- Размер и вид курсора, прозрачность фона и дополнительные клавиши
- Samsung DeX и внешние клавиатуры
- Проверка обновлений и загрузка APK из GitHub Releases

### Поддерживаемая архитектура

- `arm64-v8a`
- `x86_64`

Устройства ARMv7 и 32-битные x86 не поддерживаются.

### Архитектура проекта

```text
crates/term-core/       Rust: VT-парсер, экран, scrollback, PTY, JNI
android/app/            Kotlin UI, рендеринг, настройки, PRoot-интеграция
android/tools/          подготовка PRoot и вспомогательные инструменты
scripts/                кросс-компиляция Rust
.github/workflows/      сборка, тесты и публикация релизов
```

### Сборка

Требования:

- Rust с Android-таргетами
- Android SDK 34 или новее
- Android NDK 27
- JDK 17+

```bash
rustup target add aarch64-linux-android armv7-linux-androideabi x86_64-linux-android
export ANDROID_HOME=$HOME/android-sdk
export ANDROID_NDK_HOME=$HOME/android-sdk/ndk/27.2.12479018

bash scripts/build-rust.sh
cd android
./gradlew assembleDebug assembleRelease
```

Готовые APK:

```text
android/app/build/outputs/apk/debug/app-debug.apk
android/app/build/outputs/apk/release/app-release-unsigned.apk
```

### Тесты

```bash
cargo test --workspace --tests
cd android
./gradlew :app:test --console=plain
```

### Релиз

1. Обновите значение в файле `VERSION`.
2. Создайте соответствующий тег:

```bash
git tag v$(cat VERSION)
git push origin master v$(cat VERSION)
```

GitHub Actions соберёт APK и опубликует файлы релиза.

### Связь

Telegram: [@nthntr](https://t.me/nthntr)

### Лицензия

Проект распространяется по лицензии [MIT](LICENSE).

---

## English

**Remux** is an Android terminal powered by Rust and Kotlin. It combines VT terminal emulation, PTY support, PRoot integration, and Linux environments such as Ubuntu, Debian, and Kali Linux.

### Features

- VT100/xterm-compatible terminal emulation
- 256 colors and true-color support
- Alternative screen and scrollback buffer
- Rust PTY core with a Kotlin JNI bridge
- PRoot environments for Ubuntu, Debian, and Kali Linux
- Automatic first-run setup
- Shared Android storage access through `/sdcard`
- Tabs, themes, animations, and custom palettes
- Cursor customization and extra keyboard keys
- Samsung DeX and external keyboard support
- Mouse scrolling and command completion notifications
- Update checks with APK downloads from GitHub Releases

### Supported architectures

- `arm64-v8a`
- `x86_64`

ARMv7 and 32-bit x86 devices are not supported.

### Project structure

```text
crates/term-core/       Rust: VT parser, screen, scrollback, PTY, JNI
android/app/            Kotlin UI, renderer, settings, PRoot integration
android/tools/          PRoot preparation and support tools
scripts/                Rust cross-compilation
.github/workflows/      build, testing, and release automation
```

### Build

Requirements:

- Rust with Android targets
- Android SDK 34 or newer
- Android NDK 27
- JDK 17+

```bash
rustup target add aarch64-linux-android armv7-linux-androideabi x86_64-linux-android
export ANDROID_HOME=$HOME/android-sdk
export ANDROID_NDK_HOME=$HOME/android-sdk/ndk/27.2.12479018

bash scripts/build-rust.sh
cd android
./gradlew assembleDebug assembleRelease
```

### Tests

```bash
cargo test --workspace --tests
cd android
./gradlew :app:test --console=plain
```

### Release

1. Update the value in `VERSION`.
2. Create and push the matching tag:

```bash
git tag v$(cat VERSION)
git push origin master v$(cat VERSION)
```

GitHub Actions builds the APKs and publishes the release artifacts.

### Contact

Telegram: [@nthntr](https://t.me/nthntr)

### License

Released under the [MIT License](LICENSE).
