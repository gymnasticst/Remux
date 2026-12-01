# RustTerm
[![CodeQL](https://github.com/gymnasticst/rustterm/actions/workflows/github-code-scanning/codeql/badge.svg)](https://github.com/gymnasticst/rustterm/actions/workflows/github-code-scanning/codeql)

Терминал для Android на Rust: ядро эмуляции, PTY, Debian под PRoot с Node 24,
вкладки, общее хранилище (`/sdcard`), анимации, темы и поддержка Samsung DeX.

При первом запуске Debian и storage настраиваются автоматически — один раз;
все последующие запуска сразу открывают bash в PRoot.

Приложение собрано из двух частей: Rust-библиотека, которая делает всю работу
(эмуляция, PTY, установка дистрибутивов), и тонкий Kotlin-слой на стандартных
Android-вью, который рисует кадры и принимает ввод.

APK содержит PRoot и Rust-ядро для `arm64-v8a` и `x86_64`; ARMv7-устройства и
32-битные x86 не поддерживаются.

## Возможности

- **Эмуляция VT100/xterm**: SGR, 256 и true-colour, альтернативный экран,
  области прокрутки, вставка/удаление символов, OSC-заголовок, DSR/DA-ответы.
- **PTY через Rust**: `openpty` + `fork`/`exec`, ресайз окна, прощание с
  процессом при закрытии.
- **Поиск по буферу**: без учёта регистра по scrollback и экрану, переход к
  совпадению и подсветка (меню → «Найти в буфере…»).
- **Уведомления о командах**: bash-отметки OSC 133; команда дольше 5 секунд,
  завершившаяся в фоне, присылает уведомление с кодом выхода.
- **Обновления приложения**: настройки → «Проверить обновление»: сравнение с
  GitHub Releases и загрузка APK системным загрузчиком.
- **Debian под PRoot**: установка образа Debian trixie (aarch64, arm, x86_64,
  i686) с проверкой SHA-256, распаковка `.deb` с PRoot и `libtalloc`, затем
  автоматическая установка базовых пакетов и **Node.js 24** (`node -v` → v24.x).
- **Анимации**: мигающий курсор, плавный скролл, анимированные темы,
  bottom-sheet настроек.
- **Кастомизация**: шесть палитр, размер шрифта, форма курсора, прозрачность
  фона, доп. клавиши (Ctrl/C, Tab, стрелки, `|`, `~`), подсветка жирного.
- **Samsung DeX / внешняя клавиатура**: free-form окно (`resizeableActivity`),
  колесо мыши — прокрутка истории, полные Ctrl/Alt-комбинации и F1–F12,
  правая кнопка — вставка.

## Архитектура

```
crates/term-core      парсер VT, сетка, скроллбэк и поиск, PTY, клавиши, JNI-мост
android/app           Kotlin UI (custom views), рендерер, установщик дистрибутивов
android/tools         подготовка PRoot из пакетов Termux (фиксированные SHA-256)
scripts/build-rust.sh кросс-сборка под arm64-v8a / x86_64
```

Версия приложения живёт в одном файле `VERSION` в корне: Gradle берёт из него
`versionName` и вычисляет `versionCode` (`0.5.7` → `507`), CI проверяет, что тег
`vX.Y.Z` совпадает с ним.

Кадр передаётся в Kotlin одним `ByteArray`: заголовок `rows, cols, cursor`,
далее по 13 байт на ячейку (символ, цвет текста, цвет фона, атрибуты).

## Сборка

Нужны Rust (с таргетами Android), Android SDK 34, NDK 27 и JDK 17+.

```bash
rustup target add aarch64-linux-android x86_64-linux-android
export ANDROID_HOME=$HOME/android-sdk
export ANDROID_NDK_HOME=$HOME/android-sdk/ndk/27.2.12479018

bash scripts/build-rust.sh          # соберёт libterm_core.so в app/src/main/jniLibs
cd android && ./gradlew assembleDebug
```

Gradle сам вызывает `cargo ndk` (нужен `cargo install cargo-ndk`) и
`tools/prepare_android_proot.py`; отдельный запуск скрипта нужен только если
хочется собрать ядро без Gradle.

APK появится в `android/app/build/outputs/apk/debug/app-debug.apk`.

## Тесты

```bash
cargo test --workspace              # ядро, bootstrap, .deb, PTY
cd android && ./gradlew test        # разбор кадра на JVM
```

## Установка Debian

На первом экране нажмите **Install Debian**: приложение скачает образ Debian
trixie из релизов `termux/proot-distro`, проверит SHA-256 и распакует его во
внутреннее хранилище. Затем оно попробует поставить PRoot из репозитория Termux
и запустит `/bin/bash` внутри PRoot. Если PRoot поставить не удалось, терминал
всё равно работает — в режиме Android shell.

После распаковки приложение запускает подготовку окружения: `apt-get install`
базовых пакетов (`git`, `curl`, `wget`, `python3`, `build-essential`, `sudo`,
`htop`…) и Node.js 24 из NodeSource. Прогресс виден на экране установки.

## Ограничения

- PRoot и `libtalloc` берутся из APT-репозитория Termux; раскладка репозитория
  может измениться, тогда приложение откатится на нативный shell.
- На устройстве сборка и запуск здесь не проверялись: в окружении не было
  ни эмулятора, ни Android-устройства. Проверено: кросс-компиляция под arm64 и
  x86_64, `cargo test`, `gradle test`, сборка APK.
- Мышь в полноэкранных TUI-приложениях (например, `htop`) пока только
  прокручивается, SGR-mouse-репорты не отправляются.

## Релиз

1. Поднимите версию в `VERSION` и закоммитьте изменения.
2. `git tag v$(cat VERSION) && git push origin master v$(cat VERSION)`.

CI соберёт оба APK, проверит совпадение тега с `VERSION` и опубликует релиз с
файлами `RustTerm-<версия>.apk` и `RustTerm-<версия>-debug.apk`.

## Лицензия

MIT, см. `LICENSE`.
