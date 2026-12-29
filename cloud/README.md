# 会议助手云端服务（Docker）

云端服务提供：**实时转写**、**录音存储**、**会议纪要生成**，并附带一个管理后台查看每次会议的摘要、转写与录音。

技术栈：Python 3.11 + FastAPI + SQLite + sherpa-onnx（本地 ASR 模型）+ OpenAI 兼容总结接口（DeepSeek 或本地 Ollama 千问 7B）。

## 目录结构

```
cloud/
├── app/                     # FastAPI 服务
│   ├── asr.py               # 本地 ASR 模型管理与自动路由
│   ├── summary.py           # DeepSeek / Ollama 会议纪要
│   ├── session.py           # WAV 存储 + 转写会话
│   ├── db.py                # SQLite
│   ├── main.py              # HTTP / WebSocket / 管理 API
│   └── admin/               # 管理后台静态页面
├── scripts/download_models.py  # 下载并校验本地 ASR 模型
├── Dockerfile
├── docker-compose.yml
└── .env.example
```

## 快速启动

```bash
cd cloud
cp .env.example .env
# 修改 .env 里的 ADMIN_TOKEN、DEVICE_TOKEN、SUMMARY_* 配置

# 1. 下载本地 ASR 模型（首次需要联网，约 500MB；可只选需要的模型）
docker compose run --rm meeting-cloud \
  python scripts/download_models.py --models sense-voice paraformer cantonese streaming-zipformer

# 2. 启动服务（映射到宿主机 8080 端口）
docker compose up -d --build

# 3. 查看健康状态
curl http://127.0.0.1:8080/health
```

管理后台：`http://<服务器IP>:8080/admin/`，输入 `.env` 中的 `ADMIN_TOKEN` 登录。

## 模型说明（自动选择）

| 模型 | 用途 | 大小 |
|---|---|---|
| `sense-voice` | 多语言（中/英/日/韩/粤）+ 标点，默认实时/中文模型 | 约 234MB |
| `paraformer` | 中文快速模型，适合四川口音等中文场景（`ASR_ZH_MODEL=paraformer` 可设为中文默认） | 约 78MB |
| `cantonese` | 粤语 Wenet CTC，检测到粤语自动切换 | 约 117MB |
| `streaming-zipformer` | 普通话流式模型（无 SenseVoice 时的兜底/流式 partial） | 约 62MB |
| `funasr-nano` | 旗舰方言模型（可选，0.8B，CPU 较慢） | 约 265MB |

自动路由逻辑（`ASR_PROVIDER=auto`）：
- 首段音频检测到 `yue`（粤语）→ 切换到 `cantonese` 模型；
- 中文 `zh` → 默认 `ASR_ZH_MODEL`（默认 `sense-voice`，可设为 `paraformer`）；
- 英语/日语/韩语 → 默认 `sense-voice`；
- 客户端可通过 `POST /api/v1/meetings` 的 `language` 字段传入 `zh`/`yue`/`en` 等提示。

## 总结模型配置

### 方案一：云端 DeepSeek

```env
SUMMARY_PROVIDER=deepseek
SUMMARY_BASE_URL=https://api.deepseek.com/v1
SUMMARY_API_KEY=sk-xxxx
SUMMARY_MODEL=deepseek-chat
```

### 方案二：本地离线千问 7B（Ollama）

```bash
docker compose --profile local-llm up -d
docker compose exec ollama ollama pull qwen2.5:7b
```

```env
SUMMARY_PROVIDER=ollama
SUMMARY_BASE_URL=http://ollama:11434/v1
SUMMARY_API_KEY=ollama
SUMMARY_MODEL=qwen2.5:7b
```

## 手机端极简模式

1. 普通模式首页 → “云端极简模式”卡片 → 填写云端服务地址（例如 `http://192.168.1.23:8080`）和设备令牌（与服务端 `DEVICE_TOKEN` 一致，可留空）→ 保存并测试连接。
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

数据默认保存在 `cloud/data/`（SQLite + `audio/*.wav`），模型保存在 `cloud/models/`，均已加入 `.gitignore`。

## 本地测试

```bash
# 构建镜像
docker build -t meetassistant-cloud:test .

# 运行后端单元测试（mock ASR + mock 总结）
docker run --rm -v "$PWD/tests:/app/tests:ro" -e PYTHONPATH=/app \
  -e MEETING_DATA_DIR=/tmp/data -e MEETING_MODELS_DIR=/tmp/models \
  meetassistant-cloud:test sh -c "pip install -q pytest pytest-asyncio && pytest -q"
```
