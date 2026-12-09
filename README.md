# ReadestForVIVOX6D (`Readest X6D`)

面向 **Vivo X6D（联发科 MT6752 + Mali-T760 MP2 + Android 5.1 / API 22）** 全量原生重写的轻量电子书阅读器。  
以开源项目 [readest/readest](https://github.com/readest/readest) 为蓝本，彻底移除 WebView、AI、语音朗读、翻译、内置浏览器/抓包/OPDS/RSS 等沉重模块，保留**核心本地阅读体验**与**协议级兼容的 Readest 多设备云同步**。

---

## 为什么选择全量原生重写？

原版 `readest/readest` 采用 Next.js 16 + React 19 + Tailwind CSS v4 + Tauri v2 + `<foliate-view>` WebView 架构：
- 硬性要求 `minSdk = 26`（Android 8.0+）与 Chromium 111+ WebView；
- Android 5.1（Funtouch OS 2.5）自带旧版 Chromium WebView 无法解析现代 CSS/ES2022/WASM，强行魔改或嵌套现代 WebView 在 MT6752 + Mali-T760 MP2 上内存占用极高且翻页卡顿。

本项目使用 **纯原生 Kotlin + Android Views + 自定义 Canvas 分页引擎** 从零重写：
- **`minSdk = 21`（Android 5.0 / 5.1 原生支持）**，同时包含 **`arm64-v8a` + `armeabi-v7a`** 双 ABI，兼容 32/64 位 MT6752 固件；
- **零 WebView、零 Compose 开销**，Release R8 压缩包仅 **~3.8 MB**；
- **完整兼容 Readest 官方多设备云同步协议**（可直接登录 Readest 官方账号或自建服务端，与桌面/Web/iOS/Android 原版同步书架、阅读进度、书签、高亮与笔记）。

---

## 针对 MT6752 + Mali-T760 MP2 + Vivo X6D 的专项优化

| 优化维度 | 实现方案 |
| :--- | :--- |
| **MT6752 8×Cortex-A53 调度** | `Mt6752Executors` 将排版分页（2 线程 `MORE_FAVORABLE`）、流式文件解析/哈希（2 线程 `BACKGROUND`）、云同步网络（2 线程 `LOWEST`）隔离在有界线程池，避免 A53 顺序核 L2 缓存抖动与 UI 线程掉帧。 |
| **Mali-T760 MP2 渲染加速** | `BookPageView` 采用扁平单层 `Canvas` 直接绘制（零嵌套过度绘制），翻页拖拽时复用 `RGB_565` 离屏页缓存（相比 `ARGB_8888` 减少 50% 纹理内存与显存带宽）。 |
| **Vivo X6D 5.2" Super AMOLED** | 内置 **AMOLED 纯黑（`#000000`）** 主题，显著降低 OLED 功耗并提升夜间对比度。 |
| **流式低内存文档引擎** | EPUB/CBZ 直接基于 `ZipFile` 按章按需读取；大体积 TXT 采用 16KB 编码探测（UTF-8/UTF-16/GB18030）+ 字节偏移流式分章（>40KB 自动切分 ~24KB 段）；封面与漫画页使用 `inSampleSize` + `RGB_565` 写入内存受控 `BitmapPoolCache`；自动响应 `onTrimMemory`。 |
| **Android 5.1 现代 HTTPS/TLS** | 集成 **Conscrypt (`org.conscrypt:conscrypt-android`)** 作为最高优先级安全提供者，在 2015 年的 Android 5.1 固件上直接支持 TLS 1.3/1.2 与现代密码套件，正常连接 Cloudflare (`auth-cf.readest.com`)、Supabase 及 R2/S3 对象存储。 |
| **Android 5.1 本地导书适配** | 除系统 SAF 文件选择器外，内置极速本地目录浏览器 `LocalFilePickerActivity`（快速直达内部存储、`Download`、`Books`、`Fonts`），规避老旧 Funtouch OS 文件选择器识别不到 EPUB/TXT 的问题。 |

---

## 功能清单

### 保留与强化（核心阅读 + 多设备同步）
- **多格式原生阅读**：
  - **EPUB 2 / 3**：流式 ZIP 解析、OPF/NCX/NAV 目录、章节排版、内嵌图片、兼容 Readest/foliate-js 的 **EPUB CFI** 生成与解析。
  - **TXT**：自动识别 UTF-8 / UTF-16 / GBK / GB18030，智能识别中英文章节标题，超大网文秒开。
  - **PDF**：调用 Android 5.0+ 原生 `android.graphics.pdf.PdfRenderer`（零额外十几 MB 原生 PDF 库体积），支持双击缩放与拖拽。
  - **CBZ / FB2 (`.fb2`, `.fb2.zip`, `.fbz`)**：原生流式漫画与 FictionBook 阅读。
- **核心阅读交互**：
  - 仿真平移分页模式 & 垂直滚动模式切换；
  - 硬件**音量键翻页**、左/中/右点击分区；
  - 字号、行距、边距、本地自定义 `.ttf`/`.otf` 字体加载；
  - 4 套主题（AMOLED 纯黑 / 夜间深灰 / 护眼羊皮 / 日间纯白）；
  - 目录抽屉、书签、长按段落高亮（5 色）与笔记、全书检索、进度条跳转。
- **Readest 多设备云同步**：
  - 登录方式：邮箱+密码、邮箱验证码（OTP）、设备码（Device Code RFC 8628），默认走 `auth-cf.readest.com` 并自动回退至 Supabase，支持自定义自建服务器地址；
  - 数据同步：`GET/POST /api/sync` 增量拉取与 LWW 冲突合并（书架元数据、`book_configs` 阅读进度/CFI、`book_notes` 书签/高亮/笔记及删除墓碑）；
  - 文件同步：基于 KOReader/Readest 精确一致的 `partialMD5` 计算 `book_hash`，通过 `/api/storage/upload` 与 `/api/storage/download` 预签名直传/按需下载云端书籍与封面；
  - 可选附加 **KOSync**（KOReader 进度同步）。

### 已彻底移除（零代码、零依赖）
- AI 对话 / X-Ray / WordLens / Reedy
- 语音朗读（TTS / EdgeTTS / Readest Voice / 后台音频服务）
- 翻译引擎（DeepL / Google / Azure / Yandex）
- 内置 WebView 浏览器 / 网页下载抓包 / 剪藏 / 网文抓取 / OPDS / RSS

---

## 本地编译（不改动本机 JDK 环境变量）

项目根目录提供 [`build-apk.ps1`](build-apk.ps1)，会优先使用项目内隔离的 `.local-toolchain`（已加入 `.gitignore`，不会修改系统 `JAVA_HOME` 或 `PATH`），也可直接使用已安装的 JDK 17 + Android SDK：

```powershell
# 运行全部单元测试
.\build-apk.ps1 -Task test

# 编译 Debug APK（可直接安装到 Vivo X6D）
.\build-apk.ps1 -Task debug

# 编译 Release APK（启用 R8 混淆与资源裁剪，约 3.8 MB）
.\build-apk.ps1 -Task release
```

生成路径：
- Debug APK: `app/build/outputs/apk/debug/app-debug.apk`
- Release APK: `app/build/outputs/apk/release/app-release-unsigned.apk`

同时内置 GitHub Actions 工作流 [`.github/workflows/build-apk.yml`](.github/workflows/build-apk.yml)，推送代码后可自动运行测试并产出 APK Artifact。

---

## 项目结构

```text
app/src/main/java/com/wdr/readestx6d/
├── ReadestApp.kt          # 应用入口：Conscrypt Android 5.1 TLS 注册、内存裁剪
├── perf/                  # MT6752 线程池调度 & Mali-T760 RGB_565 Bitmap 缓存池
├── data/                  # Room 数据库（books / book_configs / book_notes）& 偏好设置
├── engine/                # 零 WebView 流式引擎（EPUB/TXT/PDF/CBZ/FB2、partialMD5、EPUB CFI）
├── reader/                # 离屏分页器、Canvas BookPageView、ReaderActivity
├── sync/                  # Android 5.1 TLS OkHttp、Readest Auth/Sync/Storage、KOSync
└── ui/                    # 书架 LibraryActivity、云同步设置 AuthSyncActivity、本地选书器
```
