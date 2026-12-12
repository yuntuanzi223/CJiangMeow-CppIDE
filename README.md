# C酱酱 喵次元 · C/C++ IDE

一款面向 C/C++ 学习与算法刷题场景打造的 **跨平台离线 C/C++ IDE**，包含 **Windows 桌面端（Electron）** 与 **Android 移动端 / 平板端**，并支持通过 **Tailscale / 局域网** 将平板变身为桌面端的 **无线双屏可视化副屏**。

> 📦 **直接下载安装包**：请前往本仓库右侧 [Releases](https://github.com/yuntuanzi223/CJiangMeow-CppIDE/releases) 页面下载开箱即用的 Windows `.exe` 安装包（已内置 GCC/G++）与 Android `.apk` 安装包（已内置 ARM64 `clang++`）。

---

## ✨ 核心特性

### 💻 Windows 桌面端（`desktop/`）
- **开箱即用离线编译器**：内置便携版 `w64devkit`（GCC/G++ 16.2.0 x64），无需配置系统环境变量，安装即可编译运行 C / C++ 程序，并支持在源码所在目录直接进行 `fopen` / `freopen` / `fstream` 文件读写操作。
- **动态逐行追踪引擎**：支持自定义每行延时慢放、高亮当前执行行、拟真固定交互终端、大循环与深层递归 O(1) 自动折叠（`…`）及免重编译按需展开。
- **内置 OJ 浏览器侧栏**：
  - 持久化登录态、自定义网址书签、Windows DPAPI 加密凭据记忆（自动跳过验证码框）；
  - **双通道无剪贴板交题**：支持直接向 Monaco / CodeMirror / Ace / `textarea` 填入代码，或通过 `DataTransfer` 直接向 `<input type="file">` 填入源文件；
  - 支持「适配宽度」排版与独立 `Ctrl + 滚轮` 缩放，支持一键将 OJ 题目推送给 AI 查错、生成测试或推送到平板副屏作为电子题纸。
- **AI 编程助手与幽灵补全**：支持自定义对话 API / 视觉识图 API、AI 幽灵补全（支持替换光标后冗余后缀）、Markdown 渲染、局部精准补丁应用（Diff 预览）、读图找 Bug 与参考标程校验的批量测试。
- **MSVS 风格资源管理器目录树**：支持打开任意本地文件夹作为工作区，多级折叠目录树、实时搜索过滤、悬停新建文件/子目录/重命名/删除。
- **Wallpaper Engine 动态壁纸引擎**：集成 `WebWallGL` 实时渲染本地 `Scene` 壁纸（含粒子与着色器动画），支持图片/视频/网页壁纸与多种比例适配模式，侧栏打开时壁纸位置固定不被挤压。

### 📱 Android 移动端 & 双屏副屏（`android/`）
- **完整离线移动端 C/C++ IDE**：内置 ARM64 `clang++` 工具链，支持单机随时写代码、编译运行、动态逐行追踪、AI 助手与自定义壁纸。
- **双屏无线副屏（Tailscale / 局域网）**：
  - 原生网卡检测本机 Tailscale VPN 状态与 IP，内置 3 包往返延迟测速与实时心跳延迟徽章；
  - **「电脑管输入 · 平板管展示」分工模式**：连上副屏后桌面端自动隐藏冗余侧栏，电脑按 `Ctrl + Shift + A` 用极简命令条打字提问，平板自动跟随切换对应视图；
  - **可视化执行驾驶舱**：实时变量舞台（变更青光脉冲、`旧值 → 新值`、数值增减标签、`NEW` 徽章、SVG 迷你趋势折线图）、5 行当前代码焦距窗、彩色递归阶梯时间轴（仅显示变更量、支持循环/递归展开与点击历史步骤「时光倒流」）；
  - **AI 助手完整 Markdown + 一键应用到电脑**、**OJ 电子题纸**、**底部 Stream Deck 零打字快捷控制台** 以及 **一键拉取源码到平板本地**。

---

## 📁 仓库结构

```text
CJiangMeow-CppIDE/
├── desktop/          # Windows 桌面端（Electron + Node.js）
│   ├── main.js       # Electron 主进程与 IPC 桥接
│   ├── preload.js    # contextBridge 安全预加载脚本
│   ├── src/          # 编译器引擎、动态追踪器、AI 客户端、壁纸桥接、副屏服务端
│   └── renderer/     # 前端 IDE 界面与 WebWallGL 渲染页
├── android/          # Android 移动端（Java + WebView）
│   └── app/src/main/ # 原生桥接、工具链管理、动态追踪器、前端界面
├── CHANGELOG.md      # v1.1 → v1.8.0 完整更新日志
└── README.md
```

---

## 🛠️ 从源码构建指南

> **注意**：由于 GitHub 单文件 100 MB 限制，本源码仓库不包含离线编译器二进制包（`w64devkit` 与 Android `toolchain.zip`）。

### 1. 构建 Windows 桌面端
```bash
cd desktop
npm install
# 将便携版 w64devkit 解压至 desktop/toolchain/w64devkit/（确保存在 bin/g++.exe）
npm start       # 开发运行
npm run dist    # 打包 Windows NSIS 安装包
```

### 2. 构建 Android 移动端
1. 将 Android ARM64 `clang++` 工具链压缩包放入 `android/app/src/main/assets/toolchain.zip`（可从 Releases 下载）。
2. 在 `android/` 目录下配置好 Android SDK（JDK 17 + Gradle 8.x）：
```bash
cd android
gradle assembleDebug
```

---

## 🙏 致谢
- [Electron](https://www.electronjs.org/)
- [w64devkit](https://github.com/skeeto/w64devkit)
- [WebWallGL](https://github.com/elysia395/dsh-wallpaper-engine)
- [Tailscale](https://tailscale.com/)
