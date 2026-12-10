# MemoVR — PICO Vibe Lab submission

这是 PICO Vibe Lab 的**提交工程**，不是日常开发工程。

- 仓库根目录就是 Gradle 工程根目录（`gradlew` 在根上）。
- 只含一个应用、一个 Application module、一个 Pico 变体。
- `assembleRelease` 只产出一个 APK；APK 由 Vibe Lab 平台统一签名，仓库内没有 keystore。
- 代码来自 `vr-player` 仓库（双 flavor 开发版）的 HEAD，通过
  `vr-player/tools/vibelab/sync.ps1` 同步；**不要直接改本仓库的源码**。

## 本地验证

```bash
./gradlew assembleRelease --no-daemon
# 产物：build/outputs/apk/release/*.apk（应只有一个）
```

要求 JDK 17、Android SDK Platform 35、NDK 27.2.12479018、CMake 3.22.1。

## 提交到 Vibe Lab

```bash
git add -A
git commit -m "VibeLab 1.33.0"
git rev-parse HEAD        # 40 位 commit id
```

在平台填写本仓库地址 + 上面的 commit id。每次更新都要新 commit 并重新审核；
提交过的 commit 不要 force push 或删除。
