# ReadestForVIVOX6D (`Readest X6D`)

面向 **Vivo X6D（联发科 MT6752 + Mali-T760 MP2 + Android 5.1 / API 22）** 全量原生重写的轻量电子书阅读器。  
以开源项目 [readest/readest](https://github.com/readest/readest) 为蓝本，彻底移除 WebView、AI、语音朗读、翻译、内置浏览器/抓包/OPDS/RSS 等沉重模块，保留**核心本地阅读体验**与**协议级兼容的 Readest 多设备云同步**，并采用 **Google Material 3 Expressive（M3E）** 设计语言。

---

## Vivo X6D 真机实测性能（Release R8）

| 指标 | 真机实测（Vivo X6D / Android 5.1 / MT6752） |
| :--- | :--- |
| **Release R8 安装包体积** | **~3.87 MB**（含 `arm64-v8a` + `armeabi-v7a` 双 ABI 与 Conscrypt） |
| **冷启动耗时** | **~556 ms** |
| **总内存占用（TOTAL PSS）** | **21.3 MB**（私有脏页 **12.96 MB**） |
| **Dalvik / ART 堆内存** | **5.2 MB** |
| **Mali-T760 GPU 缓存** | **183 KB**（`LayerCache = 0`） |
| **最低系统要求** | **Android 5.0（API 21）+** |

---

## 针对 MT6752 + Mali-T760 MP2 + Android 5.1 的专项优化

| 优化维度 | 实现方案 |
| :--- | :--- |
| **MT6752 8×Cortex-A53 调度** | `Mt6752Executors` 将后台分页（2 线程 `MORE_FAVORABLE`）、流式文件解析/哈希（2 线程 `BACKGROUND`）、云同步（2 线程 `LOWEST`）隔离在有界线程池，并在后台线程预计算 `StaticLayout`，UI 线程 `onDraw` 零排字抖动。 |
| **Mali-T760 MP2 渲染加速** | `BookPageView` 采用扁平单层 `Canvas` 绘制，M3E 界面以零阴影色彩层级替代重投影；开启 M3E 动效时使用 `RGB_565` 离屏缓存（比 `ARGB_8888` 省 50% 显存带宽），关闭动效或退后台立即释放离屏位图并切换 0ms 瞬切直绘。 |
| **Android 5.1 位图内存治理** | 针对 Android 5.1 位图位于 Dalvik 堆的特性，将 `BitmapPoolCache` 收紧至 12 MB、`onTrimMemory(UI_HIDDEN)` 自动裁剪、关书回收插图内存、章节与分页采用 5 章 LRU 缓存。 |
| **Vivo X6D Super AMOLED** | 内置 **AMOLED 纯黑（`#000000`）** 主题，且阅读页采用全屏无黑条沉浸布局。 |
| **Android 5.1 现代 HTTPS/TLS** | 集成 **Conscrypt** 注册最高优先级安全提供者，在 2015 年 Android 5.1 固件上直接以 TLS 1.3/1.2 连接 Cloudflare (`auth-cf.readest.com`)、Supabase 及 R2/S3。 |
| **零拷贝本地导书与全机扫描** | 内置 `LocalFilePickerActivity` 支持全机快速扫描（跳过系统/相册/缓存与 <2KB 碎 txt）及批量多选导入；本地 `/sdcard/` 书籍采用零拷贝直连，不占双倍存储，下拉书架自动移除已删除源文件的条目。 |

---

## 核心功能清单

### 1. Google Material 3 Expressive 视觉与动效
- 暖纸色系层级表面、22dp 大圆角书籍卡片、16dp 圆角封面、20dp Squircle 导入按钮；
- **书架顶部常驻「✨ 动效 开 / 关」胶囊开关**：开启享原生 `SpringAnimation` 按压回弹、悬浮阅读药丸栏滑入滑出、M3 Emphasized Decelerate 翻页景深微缩放；关闭即进入零动画极速省电模式；
- 左侧目录/书签抽屉采用 28dp 圆角设计，自动跟随日间/羊皮/深灰/AMOLED 纯黑阅读主题换肤。

### 2. 书库管理（作者合集 + 自定义分类）
- **按作者分组（占 1 本书位置 + 二级书架）**：开启后每位作者在书架占一本书位显示作者合集卡片，点击进入该作者二级书架；
- **两阶段精准作者识别（`AuthorParser`）**：优先解析 `书名 (【国籍】作者名)` / `书名【国籍】作者名` 等文件名格式并自动过滤版本标签，再回退至电子书元数据并归一化国籍前缀/角色后缀/多作者译者；
- **自定义分类**：支持新建、重命名、删除分类与长按书籍移动分类，字段完全兼容 Readest `group_id` / `group_name` 多设备同步。

### 3. 多格式原生阅读 + Readest 多设备云同步
- **格式**：EPUB 2/3（流式 ZIP + EPUB CFI）、TXT（UTF-8/UTF-16/GB18030 智能探测 + 流式分章）、PDF（Android 5.0+ 原生 `PdfRenderer`）、CBZ、FB2；
- **交互**：分页/滚屏切换、硬件音量键翻页、字号/行距/边距/自定义 `.ttf`/`.otf` 字体、目录/书签/5 色高亮与笔记、全书检索；
- **同步**：邮箱+密码 / 邮箱验证码（OTP）/ 设备码（Device Code）登录，对接 `/api/sync` 与 `/api/storage` 实现书架、CFI 进度、书签/高亮/笔记与书籍封面文件的多设备同步（支持自建服务器与可选 KOSync）。

### 4. 已彻底移除（零代码、零依赖）
- AI 对话 / X-Ray / WordLens / Reedy
- 语音朗读（TTS / EdgeTTS / Readest Voice）
- 翻译引擎（DeepL / Google / Azure / Yandex）
- 内置 WebView 浏览器 / 网页下载抓包 / 剪藏 / OPDS / RSS

---

## 本地编译（不改动本机 JDK 环境变量）

```powershell
# 运行全部单元测试（27 项）
.\build-apk.ps1 -Task test

# 编译 Debug APK
.\build-apk.ps1 -Task debug

# 编译 Release R8 APK（若存在 .local-toolchain/release.jks 则自动签名）
.\build-apk.ps1 -Task release
```

同时支持推送 `v*` 标签自动通过 [`.github/workflows/release.yml`](.github/workflows/release.yml) 构建并发布 GitHub Release。

---

## 开源协议与声明
- **开源协议**：本项目为独立原生 Kotlin 重写实现，采用 **MIT License** 开源，详见 [LICENSE](LICENSE)。
- **非官方声明**：本项目仅在设计思路与云同步接口上兼容开源项目 [readest/readest](https://github.com/readest/readest)（AGPL-3.0），**未包含任何上游源代码**，为非官方独立第三方适配客户端，与 Readest 官方项目及品牌无隶属关系。
- **第三方依赖致谢**：[Conscrypt](https://github.com/google/conscrypt)（Apache-2.0）、AndroidX & Material Components for Android（Apache-2.0）。
