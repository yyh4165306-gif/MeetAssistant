# 会议助手云端服务（Docker / 生产部署）

云端服务提供：**实时转写**、**录音存储**、**会议纪要生成**，并附带管理后台查看每次会议的摘要、转写与录音。

技术栈：
- Python 3.11 + FastAPI + SQLite
- sherpa-onnx 本地 ASR 模型（自动按语言选择模型）
- 本地总结模型：llama.cpp Vulkan（Qwen2.5-7B-Instruct Q4_K_M，适配 AMD RX580 等显卡）
  或云端 DeepSeek（OpenAI 兼容接口）
- 管理后台：`/admin/`（静态页面，无外部 CDN 依赖）

## 目录结构

```
cloud/
├── app/
│   ├── asr.py               # ASR 模型发现、自动路由、流式分块识别
│   ├── summary.py           # 总结模型调用、长转写分段 map-reduce
│   ├── session.py           # WAV 存储 + 转写会话
│   ├── db.py                # SQLite
│   ├── main.py              # HTTP / WebSocket / 管理 API
│   └── admin/               # 管理后台
├── scripts/
│   ├── download_models.py   # 下载并校验 ASR 模型（hf-mirror）
│   ├── download_diarization.py # 下载并校验说话人分离模型
│   └── download_llm.py      # 下载并校验 Qwen2.5-7B-Instruct GGUF（ModelScope）
├── Dockerfile               # 云端 API 镜像
├── Dockerfile.llama         # llama.cpp Vulkan 镜像（Ubuntu 26.04 软件包）
├── deploy/
│   └── meeting-assistant.service  # systemd 开机自启（仅调用 docker compose）
├── docker-compose.yml
├── .env.example
└── tests/
```

## 生产快速启动（RX580 / Vulkan 本地模型）

```bash
cd cloud

# 1. 准备环境变量并修改其中的令牌（ADMIN_TOKEN / DEVICE_TOKEN / LLAMA_API_KEY）
cp .env.example .env
chmod 600 .env

# 2. 下载并校验 ASR 模型（约 500MB，hf-mirror 直链，带 SHA-256 校验）
docker compose run --rm meeting-cloud \
  python scripts/download_models.py --models-dir /models \
  --models sense-voice paraformer cantonese streaming-zipformer

# 3. 下载并校验 Qwen2.5-7B-Instruct Q4_K_M（约 4.7GB，ModelScope）
docker compose run --rm meeting-cloud \
  python scripts/download_llm.py --models-dir /models

# 4. 下载并校验本地向量检索模型 BAAI/bge-small-zh-v1.5（约 90MB，hf-mirror）
docker compose run --rm meeting-cloud \
  python scripts/download_embedding.py --models-dir /models

# 5. 下载并校验说话人分离模型（pyannote segmentation 3.0 + CAM++，约 29MB）
docker compose run --rm meeting-cloud \
  python scripts/download_diarization.py --models-dir /models

# 6. 启动全部服务：云端 API + Qdrant + 本地 Qwen（Vulkan GPU）
docker compose up -d --build

# 7. 健康检查
curl http://127.0.0.1:20000/health
```

网页控制台：`http://<服务器IP>:20000/admin/`，输入手机端抽屉菜单中的设备验证码登录。管理员仍可使用 `X-Admin-Token: ADMIN_TOKEN` 调用旧版管理 API。

Android 云端正式版默认服务地址为 `http://192.168.1.23:20000`（可通过 `-PcloudBaseUrl=...` 覆盖构建）。
所有相关进程（`meeting-cloud`、`meeting-qdrant`、`meeting-llama`）都运行在 Docker 容器中，不在宿主机直接运行；数据目录通过 bind mount 挂载到宿主机 `cloud/data/`（SQLite、录音、Qdrant）和 `cloud/models/`（ASR、Qwen、fastembed）。

> RX580 说明：服务使用 `Dockerfile.llama` 中的 Ubuntu 26.04 软件包
> `llama.cpp-tools` + `libggml0-backend-vulkan` + `mesa-vulkan-drivers`，
> compose 只把 `/dev/dri` 设备传入容器，`llama` 服务不映射宿主机端口，仅在同一
> Compose 网络内以 API Key 鉴权提供 `http://llama:8081/v1`。
> 显存 8GB 建议 `-c 8192`、KV cache `q8_0`；模型文件按 split GGUF 两块加载。

## 模型说明（ASR 自动路由）

| 模型 | 用途 | 大小 |
|---|---|---|
| `sense-voice` | 多语言（中/英/日/韩/粤）+ 标点，用于识别语言并作为默认中文模型 | 约 234MB |
| `paraformer` | 中文快速模型（可选 `ASR_ZH_MODEL=paraformer`，适合四川口音等场景） | 约 78MB |
| `cantonese` | 粤语 Wenet CTC；检测到粤语后自动切换 | 约 117MB |
| `streaming-zipformer` | 普通话流式模型（兜底/流式 partial） | 约 62MB |
| `funasr-nano` | 旗舰方言模型（可选，0.8B，CPU 较慢） | 约 265MB |

自动路由逻辑（`ASR_PROVIDER=auto`）：
- 会话开始默认用 `ASR_DEFAULT_MODEL=sense-voice` 检测语言；
- 首段检测到 `yue`（粤语）→ 后续分块自动切换到 `cantonese`；
- 中文 `zh` → `ASR_ZH_MODEL`（默认 `sense-voice`，可改 `paraformer`）；
- 英语/日语/韩语 → 保持 `sense-voice`；
- 客户端 `POST /api/v1/meetings` 可传 `language`（`zh`/`yue`/`en` 等）直接指定。

模型文件全部落在 `cloud/models/`（已加入 `.gitignore`），每个文件下载后都做 SHA-256 校验。

## 说话人识别（云端 Diarization）

- 默认 `DIARIZATION_MODE=segments`：按每条转写片段提取 **3D-Speaker CAM++ 中文声纹**嵌入并聚类，约 30–60 秒完成 1 小时会议；可选 `DIARIZATION_MODE=full`：使用 **pyannote segmentation 3.0** + CAM++ 对整段录音做离线说话人聚类（更细但更慢）。
- 手机端和网页控制台的转写详情会显示“说话人1 / 说话人2 …”，纪要提示词要求保留说话人归属，不把自动编号臆造成真实姓名。
- 模型位于 `cloud/models/diarization/`（`segmentation.onnx` 与 `embedding.onnx`），可单独运行 `python scripts/download_diarization.py --models-dir /models` 下载校验。
- 相关配置：`DIARIZATION_ENABLED=true`、`DIARIZATION_MODE=segments`、`DIARIZATION_CLUSTER_THRESHOLD=0.55`、`DIARIZATION_NUM_THREADS=6`、`DIARIZATION_MIN_SEGMENT_MS=800`、`DIARIZATION_MIN_DURATION_ON=0.6`、`DIARIZATION_MIN_DURATION_OFF=0.5`。
- 说话人分离失败或模型缺失时不会阻断转写和纪要，只是不显示说话人标签；`/health` 返回 `diarization_enabled` 与 `diarization_configured`。

## 总结模型配置

### 方案一：本地 Qwen2.5-7B-Instruct（llama.cpp Vulkan）

```env
SUMMARY_PROVIDER=ollama
SUMMARY_BASE_URL=http://llama:8081/v1
SUMMARY_API_KEY=<与 LLAMA_API_KEY 相同>
SUMMARY_MODEL=qwen2.5-7b-instruct
LLAMA_API_KEY=<随机强令牌>
```

- 启动命令：`docker compose up -d --build`（`llama` 已纳入默认 Compose 服务，无需额外 profile）
- `llama` 服务的 `--api-key` 与 `LLAMA_API_KEY` 一致，云端 API Key 使用同一个值。
- 长会议转写会按 `SUMMARY_CHUNK_CHARS` 分段总结，再合并成最终 Markdown 纪要。

### 方案二：云端 DeepSeek

```env
SUMMARY_PROVIDER=deepseek
SUMMARY_BASE_URL=https://api.deepseek.com/v1
SUMMARY_API_KEY=sk-xxxx
SUMMARY_MODEL=deepseek-chat
```

所有服务（`meeting-cloud`、`qdrant`、`llama`）均由同一个 Compose 项目统一管理，启动命令为 `docker compose up -d --build`，无需额外 profile。

## 账号、验证码与网页控制台

- 账号统一使用设备唯一信息：Android 端以 `ANDROID_ID` 作为 `device_id`，并生成随机 `device_secret` 持久化；所有设备请求携带 `X-Device-Id` / `X-Device-Secret`。
- `POST /api/v1/auth/device` 首次注册即返回 2 位数字设备验证码（10–99，仅面向局域网使用；后续对外开放前会做安全加固）；已有旧版长验证码会在服务启动时自动迁移为 2 位数字。手机端抽屉菜单展示该验证码（并支持复制/刷新），同时展示局域网管理面板地址。
- 网页控制台通过 `POST /api/v1/auth/code-login` 用验证码换取 Bearer 会话令牌（HMAC 签名，7 天有效），后续调用 `/api/v1/me/*`。
- 网页控制台支持游客访问：不输入验证码（或点击“仅进入公共空间”）只展示公共空间；输入设备码后展示私有空间（本设备会议、文件柜）和公共空间。公共空间列表/详情/录音使用 `/api/v1/public/meetings*` 接口，无需设备码，且只返回 `visibility=public` 的会议。
- 登录页提供 Android 客户端下载二维码与地址 `http://<PUBLIC_BASE_URL>/upload/meeting.apk`；把最新 APK 复制到宿主机 `cloud/data/upload/meeting.apk` 即可（`PUBLIC_BASE_URL` 默认 `http://192.168.1.23:20000`，二维码由服务端 `segno` 动态生成，`/api/v1/public/app-download` 返回下载信息）。
- App 更新检测（`/api/v1/public/app-update`）：读取 `cloud/data/upload/app-update.json`（含 `version_code`、`version_name`、`sha256`、`size_bytes`、`notes`、`published_at`）并与 `meeting.apk` 配套发布；Android 云端版启动及抽屉“应用更新”会对比 `versionCode`，发现新版本后下载 APK、校验 SHA-256/包名/版本号并调起系统安装程序。原生 Android 代码不支持安全热更新，因此采用 APK 更新方式；首次安装需允许“安装未知应用”。
- 登录逻辑独立在 `app/auth.py`，后续可增加 OA 一键登录 / 账号密码登录 Provider。
- 兼容旧版 `X-Device-Token`（`DEVICE_TOKEN`）静态令牌，方便旧调试版过渡。

## 文件柜、共享与搜索

- 每个账号可创建多个文件柜（名称 + 说明）；会议可手动移动到文件柜，也可调用 `POST /api/v1/me/meetings/{id}/auto-file` 由本地向量模型根据文件柜名称/说明自动归档。
- 会议可共享到公共空间：`POST /api/v1/me/meetings/{id}/share` / `DELETE .../share`；公共空间会议对所有验证过的设备可见（当前仅支持全员共享，后续扩展部门/跨部门/职位范围）。
- OA 待办为模拟功能：`POST /api/v1/me/meetings/{id}/oa-task` 返回 `OA-日期-随机码` 并写入会议字段。
- 搜索接口 `GET /api/v1/me/search?q=...&cabinet_id=...`：
  - 空格分隔多关键词：全部命中（AND）；
  - `-关键词`：排除包含该词的会议；
  - `"强匹配"`：必须精确包含该短语；启用向量检索时先过滤出强匹配结果，再在过滤结果内部做语义查找；
  - 关键词匹配结果优先返回，随后追加 Qdrant 向量语义近似结果（去重）；
  - 语义检索使用 Qdrant（`meeting-qdrant` 容器）+ 本地 `BAAI/bge-small-zh-v1.5`（fastembed ONNX）。

## 主要接口

- `GET /health`：健康检查、已安装模型列表、总结配置状态
- `POST /api/v1/meetings`：创建会议，返回 `websocket_path`
- `WS /api/v1/meetings/{id}/stream`：音频流（二进制 PCM16LE 16kHz 单声道）+ JSON 控制消息（`pause` / `resume` / `stop`）
- `POST /api/v1/auth/device` / `POST /api/v1/auth/code-login`：设备注册与验证码登录
- `GET /api/v1/me/profile`：设备账号信息与验证码
- `GET /api/v1/me/meetings` / `GET /api/v1/public/meetings`：自己的会议 / 公共空间会议
- `GET /api/v1/me/meetings/{id}` / `.../audio` / `DELETE`：会议详情、录音、删除
- `POST /api/v1/me/meetings/{id}/share` / `DELETE .../share`：共享到公共空间 / 取消
- `POST /api/v1/me/meetings/{id}/oa-task`：生成 OA 任务待办（模拟）
- `GET/POST/PUT/DELETE /api/v1/me/cabinets`：文件柜管理
- `PUT /api/v1/me/meetings/{id}/cabinet` / `POST .../auto-file`：手动归档 / AI 自动归档
- `GET /api/v1/me/search?q=...`：关键词 + 向量语义检索
- 旧版 `/api/v1/admin/*`：保留，使用 `X-Admin-Token` 或 Bearer `ADMIN_TOKEN`

鉴权：新接口使用 `X-Device-Id`/`X-Device-Secret` 或 Bearer 会话令牌；旧版 `X-Device-Token` 仍兼容。

## 生产运维建议

- 数据目录：`cloud/data/`（SQLite `meetings.db`、`audio/*.wav`、Qdrant `qdrant/`）；模型目录：`cloud/models/`（ASR、Qwen、fastembed、diarization）。
  两者均通过 Compose bind mount 持久化到宿主机，请定期备份 `cloud/data/`，模型可从脚本重新下载。
- 所有容器均设置 `restart: unless-stopped`，Docker 服务已设置开机自启；同时提供 systemd 单元确保开机时由 Docker Compose 拉起全部容器（不在宿主机直接运行应用进程）：
  ```bash
  sudo cp cloud/deploy/meeting-assistant.service /etc/systemd/system/
  sudo systemctl daemon-reload
  sudo systemctl enable --now meeting-assistant
  ```
  可通过 `systemctl status meeting-assistant` 和 `docker compose ps` 检查状态。
- **Docker 端口分配规则**：每个新应用的宿主机端口从 `20000` 开始依次向后分配；已占用的端口必须登记到全局记忆，后续应用不得复用。当前 `MeetAssistant` 占用 `20000`（API + 管理后台）；`meeting-llama` 的 `8081` 和 `meeting-qdrant` 的 `6333` 仅容器内网使用，不映射宿主机。
- 生产环境请务必修改 `.env` 中的 `ADMIN_TOKEN`、`DEVICE_TOKEN`、`LLAMA_API_KEY`，并保持 `.env` 权限 600。
- 如需对公网开放，请在前面增加 TLS 反向代理（Nginx/Caddy），不要直接暴露 20000。
- 排查日志：`docker compose logs -f meeting-cloud meeting-llama`；健康检查 `curl http://127.0.0.1:20000/health`。

## 本地测试

```bash
docker run --rm -v "$PWD/tests:/app/tests:ro" -e PYTHONPATH=/app \
  -e MEETING_DATA_DIR=/tmp/data -e MEETING_MODELS_DIR=/tmp/models \
  meetassistant-cloud:test sh -c "pip install -q pytest pytest-asyncio && pytest -q"
```

## Markdown 渲染

网页控制台使用开源 `marked`（MIT）解析 GFM（含表格）并使用 `DOMPurify`（Apache-2.0/MPL-2.0）净化 HTML，文件位于 `app/admin/vendor/`（离线本地加载）。Android 端使用 `Markwon` core + `ext-tables`（Apache-2.0）渲染会议纪要表格。
