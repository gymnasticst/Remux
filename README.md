# RustTerm
[![CodeQL](https://github.com/gymnasticst/rustterm/actions/workflows/github-code-scanning/codeql/badge.svg)](https://github.com/gymnasticst/rustterm/actions/workflows/github-code-scanning/codeql)

Терминал для Android на Rust: ядро эмуляции, PTY, Debian под PRoot с Node 24,
вкладки, общее хранилище (`/sdcard`), анимации, темы и поддержка Samsung DeX.

При первом запуске Debian и storage настраиваются автоматически — один раз;
все последующие запуска сразу открывают bash в PRoot.

Приложение собрано из двух частей: Rust-библиотека, которая делает всю работу
(эмуляция, PTY, установка Debian), и тонкий Kotlin/Compose-слой, который рисует
кадры и принимает ввод.

## Возможности

- **Эмуляция VT100/xterm**: SGR, 256 и true-colour, альтернативный экран,
  области прокрутки, вставка/удаление символов, OSC-заголовок, DSR/DA-ответы.
- **PTY через Rust**: `openpty` + `fork`/`exec`, ресайз окна, прощание с
  процессом при закрытии.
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
crates/term-core      парсер VT-последовательностей, сетка, скроллбэк, SGR
crates/term-session   bootstrap Debian, распаковка .deb, PTY-сессия
crates/term-jni       мост JNI (io.rustterm.core.Native) и Engine
android/app           Kotlin + Compose UI, рендерер, установщик, настройки
scripts/build-rust.sh кросс-сборка под arm64-v8a / armeabi-v7a / x86_64
```

Кадр передаётся в Kotlin одним `ByteArray`: заголовок `rows, cols, cursor`,
далее по 13 байт на ячейку (символ, цвет текста, цвет фона, атрибуты).

## Сборка

Нужны Rust (с таргетами Android), Android SDK 34, NDK 27 и JDK 17+.

```bash
rustup target add aarch64-linux-android armv7-linux-androideabi x86_64-linux-android
export ANDROID_HOME=$HOME/android-sdk
export ANDROID_NDK_HOME=$HOME/android-sdk/ndk/27.2.12479018

bash scripts/build-rust.sh          # соберёт .so в app/src/main/jniLibs
cd android && ./gradlew assembleDebug
```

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
  ни эмулятора, ни Android-устройства. Проверено: кросс-компиляция под три ABI,
  `cargo test`, `gradle test`, сборка APK.
- Мышь в полноэкранных TUI-приложениях (например, `htop`) пока только
  прокручивается, SGR-mouse-репорты не отправляются.

## Лицензия

MIT, см. `LICENSE`.
