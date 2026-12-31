# AI 会议助手

独立的 Android 端侧会议记录应用（从 ai-phone 仓库拆分），目标设备为三星 Galaxy S23 Ultra（港版，Android 17），免 Root。默认在手机本地完成录音、转写、说话人分离、会议纪要；也可以开启“极简模式”，把录音实时发送到自建 Docker 云端服务，由云端完成实时转写、录音存储和会议纪要，并通过管理后台查看每次会议。

## 分支与构建产物

| 分支 | 用途 | 构建 | APK 包名 | 发布标签 / 资产 |
|---|---|---|---|---|
| `main` | 探索分支 | `assembleLocalRelease` | `com.yyh.aimeeting` | `ci-latest` / `ai-meeting.apk` |
| `debug` | 本地推理调试/预览 | `assembleLocalDebug` | `com.yyh.aimeeting.debug` | `debug-latest` / `meet-assistant-debug.apk` |
| `release` | 云端正式版（iOS 风格极简界面） | `assembleCloudRelease` | `com.yyh.aimeeting.cloud` | `cloud-latest` / `meet-assistant-cloud.apk` |

- 云端正式版：[meet-assistant-cloud.apk](https://github.com/yyh4165306-gif/MeetAssistant/releases/download/cloud-latest/meet-assistant-cloud.apk)
- 本地推理调试版：[meet-assistant-debug.apk](https://github.com/yyh4165306-gif/MeetAssistant/releases/download/debug-latest/meet-assistant-debug.apk)
- 探索版：[ai-meeting.apk](https://github.com/yyh4165306-gif/MeetAssistant/releases/download/ci-latest/ai-meeting.apk)
- 构建历史：[Actions](https://github.com/yyh4165306-gif/MeetAssistant/actions)

APK 使用独立发布签名，后续版本可直接覆盖升级；本地签名密钥在 `.secrets/release.keystore`（不会提交到仓库，请自行备份）。

## 云端正式版（Docker）

`cloud/` 目录提供基于 Docker Compose 的云端服务：

- **云端正式版 App**（`release` 分支 / `cloud` flavor）：iOS 风格极简首页，仅一个“开始记录”大按钮；左上角抽屉显示设备验证码、会议记录、文件柜和公共空间；会议详情支持录音、转写、纪要、共享到公共空间、生成 OA 待办（模拟）、移动/删除文件柜和 AI 自动归档。
- **设备账号与验证码**：账号采用设备唯一信息（ANDROID_ID + 本机随机密钥），后端生成 2 位数字验证码；手机抽屉展示验证码和局域网管理面板地址。网页控制台支持不输入验证码仅查看公共空间，输入验证码后展示私有空间；登录模块独立，预留 OA 一键登录/账号密码登录扩展。
- **实时转写**：手机通过 WebSocket 把 16kHz PCM 实时发送到云端，云端使用本地 sherpa-onnx 模型自动选择 ASR 模型（SenseVoice / 粤语 / 中文等）。
- **文件柜与检索**：会议可手动归档或由 AI 自动放入文件柜；搜索优先关键词匹配，支持空格多关键词、`-关键词` 排除、`"强匹配"` 精确短语；结合 Qdrant 向量库和本地 BGE-small-zh 向量模型做近似词语语义查找，强匹配时先过滤强匹配结果再做向量查找。
- **录音与纪要**：云端保存每次会议的 WAV 录音、转写分段和会议纪要；总结支持云端 DeepSeek 或本地离线千问 7B（llama.cpp Vulkan，已验证 RX580 显卡），长转写自动分段 map-reduce 汇总。
- **公共共享与 OA**：会议可共享到全员公共空间（后续扩展部门/跨部门/职位可见范围）；OA 待办生成当前为模拟成功并保存任务号。
- **应用更新**：云端版启动时与抽屉“应用更新”检查 `/api/v1/public/app-update`；发现新版本后下载 APK、校验 SHA-256/包名/版本号并调起系统安装（Android 原生代码不做热更新）。

部署步骤与模型下载见 [cloud/README.md](cloud/README.md)。

## 功能

- **实时转写**：录音过程中边录边转写，会议控制页显示最近段落和流式部分文本，进度持续保存到 `live_transcript.json`；停止时只收尾当前语句，已完成的结果直接复用，仅对队列溢出、引擎失败或进程中断留下的时间缺口补转写，不再整段重转。
- **云端极简模式（本地调试版）**：普通模式首页保留“云端极简模式”卡片；调试版可通过它预览云端流程。云端正式版则只提供 iOS 风格极简界面。
- **方言/口音与档位**：
  - 旗舰档：Fun-ASR-Nano 全国方言模型（约 265MB），支持吴语、粤语、闽语、客家话、赣语、湘语、晋语 7 大方言及 26 个地区口音（河南、陕西、湖北、四川、重庆、云南、贵州、广东、广西、河北、天津、山东、安徽、南京、江苏、杭州、甘肃、宁夏等）。
  - 中端档：普通话轻量流式模型（约 62MB）、粤语 Wenet CTC（约 117MB）、四川口音兼容 Paraformer（约 78MB，非专门四川话声学模型）。
  - 四川话默认使用更快的 Paraformer 口音兼容模型（旗舰档也默认），会议详情页可显式用 Fun-ASR-Nano 重新转写对比。
  - 默认按内存自动选择旗舰/中端（8GB 以下或 low-RAM 选中端），可手动切换并持久化。
- **说话人分离**：pyannote segmentation 3.0 + 3D-Speaker CAM++ 声纹（约 30MB），结束后把说话人 ID 对齐到实时转写段落。
- **会议纪要**：OpenAI 兼容接口，默认连接局域网 Magpie（`http://192.168.1.23:3425/v1`，API Key `magpie`，模型 `auto/deepseek-v4.1-flash`）；可在会议主页修改配置、从 `/v1/models` 加载并选择模型、测试连接。
- **Markdown 预览**：应用内自研轻量 Markdown 渲染，支持纪要复制/分享、转写按说话人查看与重命名、重新生成纪要、删除音频/整场会议。
- **后台可靠性**：录音使用 `microphone` 前台服务；整理阶段切换为无声 `dataSync` 前台服务保活；App 进程重启时自动恢复停在录制/整理阶段的会议。
- **省电**：非会议期间不启动前台服务、不持有麦克风、不轮询。

## 模型来源（均校验 SHA-256，存应用私有 `noBackupFilesDir`）

| 模型 | 大小 | 来源 |
|---|---|---|
| 普通话流式 Zipformer multi-zh-hans int8 | 62MB | k2-fsa/sherpa-onnx GitHub Releases |
| 四川口音兼容 Paraformer-zh-small | 78MB | k2-fsa/sherpa-onnx GitHub Releases |
| 粤语 WenetSpeech-Yue int8 | 117MB | k2-fsa/sherpa-onnx GitHub Releases |
| 旗舰 Fun-ASR-Nano（SenseVoice 图，int8） | 265MB | HuggingFace 镜像 `csukuangfj/sherpa-onnx-sense-voice-funasr-nano-int8-2025-12-17` |
| 旧版 SenseVoice（仅兼容旧会议） | 228MB | HuggingFace 镜像 |
| 说话人分离 pyannote 3.0 + CAM++ | 30MB | HuggingFace 镜像 |

模型只在用户点击下载后联网，不会自动下载。

## 构建

环境：JDK 17、Android SDK 35、arm64-v8a 设备。

```bash
./gradlew testDebugUnitTest
./gradlew assembleRelease -PappVersionCode=1 -PappVersionName=0.1.0
```

签名可通过环境变量注入（与 CI 一致）：`SIGNING_KEYSTORE_PATH`、`SIGNING_STORE_PASSWORD`、`SIGNING_KEY_ALIAS`、`SIGNING_KEY_PASSWORD`；未提供时回退 debug 签名。CI 在每次推送到 `main` 时构建 APK 并发布到 `ci-latest` Release，资产名 `ai-meeting.apk`。仓库的 GitHub Actions Secrets 已配置 `ANDROID_KEYSTORE_BASE64`、`ANDROID_KEYSTORE_PASSWORD`、`ANDROID_KEY_ALIAS`、`ANDROID_KEY_PASSWORD`。

包名：`com.yyh.aimeeting`（debug 为 `com.yyh.aimeeting.debug`），可与 AI Phone 同时安装。

## 代码结构

```
app/src/main/java/com/yyh/aimeeting/
├── AiMeetingApp.kt              # Application：模型注册、处理器、启动恢复
├── MainActivity.kt              # 主页 / 会话 / 详情路由 + 通知跳转
├── asr/                         # sherpa-onnx 模型下载、校验、流式引擎
├── agent/OpenAiClient.kt        # OpenAI 兼容客户端（complete/listModels/testConnection）
├── cloud/                       # 云端极简模式：WebSocket 服务、状态总线、通知
├── data/                        # DataStore：档位、会议 AI 与云端配置
├── debug/                       # AppLog / CrashHandler
├── meeting/                     # 录音、实时转写、分离、转写、纪要、仓库、前台服务
└── ui/meeting/                  # 会议主页/控制页/详情页、极简模式、Markdown 预览
cloud/                           # Docker 云端服务（FastAPI + SQLite + 管理后台）
```

## 已知限制

- 说话人分离需要整段 WAV 读入内存，长会议（30 分钟以上）在手机上可能需要数分钟；建议单场约 1 小时内。
- 旗舰 800M 模型实时推理速度取决于机型；实时队列落后时自动回退完整会后转写。
- 会议纪要发送到配置的 Base URL；不发送音频。
- 实时转写段落先不带说话人标签，详情页按说话人分离结果对齐。
- 音频/转写/纪要存应用私有目录，不写公共存储。

## 第三方开源组件（Markdown 渲染）

- Android：`io.noties.markwon:core:4.6.2` + `io.noties.markwon:ext-tables:4.6.2`（Apache-2.0），替换原有自研渲染，支持 GFM 表格。
- 网页控制台：`marked` 18.4.5（MIT，`cloud/app/admin/vendor/marked.js`）+ `DOMPurify` 3.5.2（Apache-2.0/MPL-2.0，`cloud/app/admin/vendor/purify.min.js`），本地 vendored，不依赖外部 CDN；表格增加横向滚动容器。
