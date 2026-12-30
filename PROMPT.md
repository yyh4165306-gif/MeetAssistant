# 新会话开发提示词（AI 会议助手）

你正在开发一个独立的 Android 端侧会议助手项目，目录：`/home/caterpillar/Desktop/project/ai-meeting`。它已从 `ai-phone` 仓库拆分出来；`ai-phone` 仓库以后只做手机助手，不要修改它。请先阅读本目录的 `README.md` 和代码。

## 项目背景与硬约束
- 目标设备：三星 Galaxy S23 Ultra（SM-S9180，港版 Android 17，免 Root，Knox 0x0）。
- 应用包名：`com.yyh.aimeeting`（debug 为 `com.yyh.aimeeting.debug`），可与 AI Phone 同时安装。
- 无端侧大模型/NDK 推理库；语音识别和说话人分离使用 sherpa-onnx AAR v2.0.3，全部端侧离线。
- 会议纪要走 OpenAI 兼容接口，默认局域网 Magpie：`http://192.168.1.23:3425/v1`、Key `magpie`、模型 `auto/deepseek-v4.1-flash`。配置可在会议主页修改、从 `/v1/models` 选择模型、测试连接并持久化到 DataStore；不要把 API Key 写日志。
- 省电：非会议期间禁止前台服务、麦克风、轮询、WebSocket、常驻通知；模型只在用户点击下载时联网，必须校验 SHA-256；音频/转写/纪要只存 `noBackupFilesDir`，不写公共存储。
- 不把音频发送到云端，只发送转写文本生成纪要。

## 分支约定
- `main`：探索分支，持续尝试新功能。
- `debug`：本地推理调试/预览版，CI 构建 `assembleLocalDebug`，发布 `debug-latest` / `meet-assistant-debug.apk`，包名 `com.yyh.aimeeting.debug`。
- `release`：云端正式版，CI 构建 `assembleCloudRelease`，发布 `cloud-latest` / `meet-assistant-cloud.apk`，包名 `com.yyh.aimeeting.cloud`。
- 改版先在 `debug` 分支开发，完成后合并到 `release` 发布。

## 当前已实现
- **实时转写**：`MeetingAudioRecorder` 每 ~100ms 回调 PCM；`MeetingLiveTranscriber` 单 worker + Channel(512)：
  - 普通话：`SherpaOnlineAsrEngine` 流式，partial + endpoint，最长 15s 段。
  - 其他模型：`OfflineRecognizer` 按静音 800ms/最长 12s 切段；峰值过低跳过。
  - `MeetingSessionBus.liveTranscript` 推送状态；`MeetingSessionScreen` 显示最近 8 段 + partial + 状态。
- **停止后**：`MeetingLiveTranscriber.finish()` 立即停止处理排队音频并返回已完成段落 + 缺失时间区间（`LiveTranscriptSnapshot`）；`MeetingProcessor` 先保存实时转写草稿，再分离说话人，仅对缺失区间按 diarization turns 求交补转写，`LiveTranscriptAligner` 对齐并合并相邻段；实时进度持久化到 `live_transcript.json` 用于进程恢复。只有没有实时结果或显式重新转写时才执行完整 ASR。
- **后台可靠性**：录音用 `microphone` FGS；停止后切 `dataSync` 无声 FGS 保活直到整理完成；`AiMeetingApp.onCreate` 通过 `MeetingRepository.recoverableMeetings()` 自动恢复 PREPARING/RECORDING/PAUSED/FINALIZING 且有非空 WAV 的会议；FinalizeStage 有 READING/DIARIZING/TRANSCRIBING 进度。
- **模型/档位**：
  - 旗舰档 Fun-ASR-Nano（`sherpa-onnx-sense-voice-funasr-nano-int8-2025-12-17`，265MB，7 大方言 + 26 地区口音）。
  - 中端档普通话 62MB、粤语 117MB、四川口音兼容 Paraformer 78MB（非专门四川话模型）。
  - 四川话在旗舰/中端档均默认使用更快的 Paraformer 口音兼容模型；详情页“用旗舰模型重新转写”仍可显式使用 Fun-ASR-Nano 对比。
  - `MeetingModelKind` 与 `MeetingDialect` 分离，`MeetingMeta.modelKind` 持久化；默认按 RAM 自动选旗舰/中端，可手动切换并存 DataStore。
- **纪要/详情**：`MeetingSummaryService` 用会议 AI 配置生成 Markdown；`MeetingDetailScreen` 支持 Markdown 预览、转写、重命名说话人、重新生成、旗舰模型重新转写、删除音频/会议。
- **云端极简模式**：`cloud/` 为 Docker 云端服务（FastAPI + SQLite + sherpa-onnx 本地模型自动路由 + llama.cpp Vulkan 本地千问 7B 或 DeepSeek 总结 + `/admin/` 管理后台）。手机首页“云端极简模式”卡片配置服务地址/设备令牌并切换极简模式；开启后仅显示“开始会议”按钮，`CloudMeetingService` 通过 WebSocket 上传 16kHz PCM，云端实时转写、保存 WAV、生成纪要，管理后台查看每次会议摘要/转写/录音。
- 云端正式版（`release`/`cloud` flavor）：iOS 风格极简首页（仅开始记录按钮 + 抽屉），抽屉显示验证码/会议记录/文件柜/公共空间；设备唯一账号（X-Device-Id/Secret + 验证码）、独立验证码登录模块、会议详情录音/转写/纪要、公共空间共享、OA 待办 mock、文件柜手动/AI 自动归档、关键词+强匹配+排除+多词搜索与 Qdrant/fastembed 向量语义检索。
- 现有 JVM 测试通过；构建：`./gradlew testDebugUnitTest` / `./gradlew assembleRelease`。CI workflow 已建并配置签名 Secrets（`.github/workflows/android.yml`，资产 `ai-meeting.apk`，固定 `ci-latest` release）。

## 真机状态与待办
1. **新仓库与 CI**：新仓库已创建为 `https://github.com/yyh4165306-gif/MeetAssistant`，独立签名密钥在 `.secrets/release.keystore`（不提交，需提醒用户备份），4 个 Actions Secrets 已配置，固定下载链接为 `https://github.com/yyh4165306-gif/MeetAssistant/releases/download/ci-latest/ai-meeting.apk`；后续确认 CI 构建成功并下载校验签名即可，不要复用 AI Phone 的仓库和密钥。
2. **真机验收**：安装新包，验证权限（录音/通知）、开始/暂停/继续/结束、实时转写卡片、停止后 dataSync FGS 保活（锁屏等待）、通知完成即消失、自动恢复中断会议；短会议先验证普通话流式，再测旗舰 Fun-ASR-Nano 下载/加载/实时速度。测试时不要主动播放声音（除非用户明确允许）。
3. **性能**：30 分钟以上会议说话人分离目前约 5–9 分钟（已把分离线程调到 6、转写线程 4）；如仍慢，研究可接受的分块/更轻分离策略或给用户“快速模式（跳过说话人分离）”。注意 1 小时音频 FloatArray 约 230MB 内存。
4. **实时体验**：旗舰 800M 模型实时推理若落后，确认回退完整转写日志；可考虑实时滚动纪要/实时要点，但控制 LLM 调用次数与耗电；减少静音/噪声导致的误识别段。
5. **稳定性**：验证进程重启恢复、长会议 OOM/被杀、模型文件损坏/取消下载、Magpie 不可达时的纪要失败保留转写并重试。

## 工作方式
- 先检查真机/ADB 是否可用（用户可能已连接），遵循用户“测试时不要让手机发出声音”的要求；改动前先读相关文件，改动后运行测试与 release 构建。
- 保持中文界面和日志；记录关键诊断日志（模型加载、实时队列丢弃、回退完整转写、恢复会议、FGS 类型切换失败等），但不要记录会议正文/密钥。
- 交付时说明：改动、测试结果、真机验证情况、遗留问题、版本/下载链接。
