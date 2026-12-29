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
│   └── download_llm.py      # 下载并校验 Qwen2.5-7B-Instruct GGUF（ModelScope）
├── Dockerfile               # 云端 API 镜像
├── Dockerfile.llama         # llama.cpp Vulkan 镜像（Ubuntu 26.04 软件包）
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

# 4. 启动云端 API + 本地 Qwen（Vulkan GPU）
docker compose --profile local-llm up -d --build

# 5. 健康检查
curl http://127.0.0.1:8080/health
```

管理后台：`http://<服务器IP>:8080/admin/`，输入 `.env` 的 `ADMIN_TOKEN` 登录。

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

## 总结模型配置

### 方案一：本地 Qwen2.5-7B-Instruct（llama.cpp Vulkan）

```env
SUMMARY_PROVIDER=ollama
SUMMARY_BASE_URL=http://llama:8081/v1
SUMMARY_API_KEY=<与 LLAMA_API_KEY 相同>
SUMMARY_MODEL=qwen2.5-7b-instruct
LLAMA_API_KEY=<随机强令牌>
```

- 启动命令：`docker compose --profile local-llm up -d --build`
- `llama` 服务的 `--api-key` 与 `LLAMA_API_KEY` 一致，云端 API Key 使用同一个值。
- 长会议转写会按 `SUMMARY_CHUNK_CHARS` 分段总结，再合并成最终 Markdown 纪要。

### 方案二：云端 DeepSeek

```env
SUMMARY_PROVIDER=deepseek
SUMMARY_BASE_URL=https://api.deepseek.com/v1
SUMMARY_API_KEY=sk-xxxx
SUMMARY_MODEL=deepseek-chat
```

启动时不需要 `--profile local-llm`：`docker compose up -d --build`。

## 手机端极简模式

1. 普通模式首页 → “云端极简模式”卡片 → 填写云端地址（如 `http://<服务器IP>:8080`）和设备令牌（与服务端 `DEVICE_TOKEN` 一致，可留空）→ 保存并测试连接。
2. 打开“开启极简模式”开关，首页只保留“开始会议”按钮。
3. 点击开始会议后，手机通过 WebSocket 把 16kHz PCM 实时发送到云端；云端返回实时转写，停止后保存 WAV、生成纪要。
4. 管理后台可查看每次会议的标题、状态、时长、录音、摘要和转写全文。

## 主要接口

- `GET /health`：健康检查、已安装模型列表、总结配置状态
- `POST /api/v1/meetings`：创建会议，返回 `websocket_path`
- `WS /api/v1/meetings/{id}/stream`：音频流（二进制 PCM16LE 16kHz 单声道）+ JSON 控制消息（`pause` / `resume` / `stop`）
- `GET /api/v1/admin/meetings`：管理后台会议列表
- `GET /api/v1/admin/meetings/{id}`：会议详情（摘要、转写分段）
- `GET /api/v1/admin/meetings/{id}/audio`：下载/播放 WAV 录音
- `DELETE /api/v1/admin/meetings/{id}`：删除会议

鉴权：设备接口使用 `X-Device-Token`（`DEVICE_TOKEN` 为空时不校验）；管理接口使用 `X-Admin-Token` 或 `Authorization: Bearer <ADMIN_TOKEN>`。

## 生产运维建议

- 数据目录：`cloud/data/`（SQLite `meetings.db` + `audio/*.wav`）；模型目录：`cloud/models/`。
  请定期备份 `cloud/data/`，模型可从脚本重新下载。
- Docker 已设置 `restart: unless-stopped`，Docker 服务开机自启后容器会自动恢复。
- 生产环境请务必修改 `.env` 中的 `ADMIN_TOKEN`、`DEVICE_TOKEN`、`LLAMA_API_KEY`，并保持 `.env` 权限 600。
- 如需对公网开放，请在前面增加 TLS 反向代理（Nginx/Caddy），不要直接暴露 8080。
- 排查日志：`docker compose logs -f meeting-cloud meeting-llama`；健康检查 `curl /health`。

## 本地测试

```bash
docker run --rm -v "$PWD/tests:/app/tests:ro" -e PYTHONPATH=/app \
  -e MEETING_DATA_DIR=/tmp/data -e MEETING_MODELS_DIR=/tmp/models \
  meetassistant-cloud:test sh -c "pip install -q pytest pytest-asyncio && pytest -q"
```
