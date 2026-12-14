# MultiJ2ME — Emulator J2ME Multitask Multi-Tab

Android + Linux. Banyak MIDlet jalan bersamaan, tiap tab proses sendiri (maks 12 tab).

Fitur: daftar tab, tambah game dari JAR/katalog lokal, mode daftar + kotak/grid,
pindah tab tanpa mematikan game, keypad virtual (di dalam game), pantauan RAM/CPU,
pengaturan proxy, mode tidur (Android: render berhenti; Linux: proses di-pause SIGSTOP).

## Basis & lisensi
- Android: fork J2ME Loader 1.8.2 (Apache-2.0, lihat LICENSE). Modifikasi: TabsActivity,
  Tab1..12Activity (proses :tab1..:tab12), Config.startAppTab, proxy + sleep render.
- Linux: MicroEmulator 2.0.4 (LGPL) + manajer tab Swing.

## Build
- Android: `./gradlew assembleOpenDebug` (JDK 17, SDK 34, NDK 22.1.7171670)
- Linux: `bash linux/build-linux.sh` -> dist/MultiJ2ME-linux.tar.gz
- GitHub Actions: .github/workflows/build.yml membangun keduanya, artifact APK + tar.gz.
