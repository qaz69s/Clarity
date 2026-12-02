# Clarity App（root 版）

把 Clarity 模块的 WebUI 装进一个独立的安卓 App。Magisk / KernelSU / APatch 都能用。

## 原理
- `module/` 就是原模块，构建时：
  - `module/webroot` 原样复制进 APK 的 assets，由 WebView 加载（`https://appassets.androidplatform.net/`）；
  - 整个 `module/` 打包成 `assets/module.zip`，App 内可一键安装/更新模块。
- App 注入一个与 KernelSU WebUI 相同的 `window.ksu` 对象：
  - `ksu.exec(cmd, options, callback)`：每次起一个 `su` 进程执行（与 KSU 语义一致，支持 options 里的 cwd / env）；
  - `ksu.toast`、`ksu.enableEdgeToEdge`、`ksu.fullScreen`、`ksu.moduleInfo`；
  - `/internal/insets.css` 由 App 按系统栏高度生成，页面的安全区适配照常工作。
- 编辑器的 `config.sh stage` 写到模块 `webroot/cache/` 的文件，App 通过 root 读出来提供给页面。
- 网页不需要改任何代码。

## 功能
- 启动时检查 root 与模块：未安装 → 一键安装；App 内置版本更新 → 提示更新；装完提示重启。
- 快捷设置磁贴「Clarity」：一键启动/停止内核，显示运行状态。
- 返回键：先关底部弹层 → 子页面返回 → 标签页回概览 → 概览退出。
- 退到后台暂停页面定时器，不在后台持续调用脚本。

## 构建
```
./gradlew assembleRelease
```
需要 JDK 17 和 Android SDK（platform 35、build-tools 35.0.0）。产物在 `app/build/outputs/apk/release/`。
推到 GitHub 后 `.github/workflows/build.yml` 会自动编译并上传 APK。

升级模块：把新模块解压覆盖到 `module/`，重新构建即可，App 版本号自动跟随 `module.prop`。

## 签名
默认用 `keystore/clarity.jks`（密码 clarity）。正式分发请换成自己的 keystore，
通过环境变量 `CLARITY_KEYSTORE / CLARITY_KEYSTORE_PASSWORD / CLARITY_KEY_ALIAS / CLARITY_KEY_PASSWORD` 指定。
