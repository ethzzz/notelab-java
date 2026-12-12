# NoteLab 模型网关接入

原 Java 模型门面后面还有本地供应商注册、别名配置和密钥轮换。AI Lab 的聊天、简历、命令和 Agent 分别构造客户端，也持有供应商凭据。两套调度分别更改时，模型清单、探活与实际推理容易出现差异。

NoteLab Java 和 AI Lab 通过 `blog-project/model-gateway` 的项目 API 发起模型请求。两者使用独立项目密钥。供应商地址、供应商密钥、真实模型 ID、模型别名和项目授权在网关配置。

| 调用方 | 稳定别名 | 网关接口 | NoteLab 内的入口 |
|---|---|---|---|
| NoteLab Java（通用） | `notelab-chat` | Chat Completions | `service/LlmGateway` → `infra/ModelGatewayClient` |
| NoteLab Java（每日英语翻译） | `notelab-translate`（`MODEL_GATEWAY_TRANSLATE_ALIAS` 可覆盖） | Chat Completions | `service/TranslateService` / `service/GradeEngine` → `LlmGateway.translateAlias()` |
| AI Lab | `ailab-chat` | Chat Completions | `app/llm/gateway.py` 的 `get_model_provider()` |

Java 通用入口覆盖 Admin 聊天和竞技场、英语对话、RAG 问答、抽取、工具箱、TRPG、博客起草和第二大脑。每日英语翻译练习（C 端判分与 B 端批量出题）独立走翻译路由别名（默认 `notelab-translate`，可在网关绑定只调用免费模型的路由，不会回落到 `notelab-chat`；未授权或不可用时自动降级为本地对照判分）。AI Lab 入口覆盖聊天、简历优化、命令生成和 Agent。两端保留各自的登录、会话、业务额度和 Agent 工具执行。Java 的模型列表从网关读取 Java 项目的授权别名。Java 探活按别名独立缓存，翻译路由的探测与降级不影响默认路由。

## 发布前准备

1. 按 `blog-project/model-gateway/README.md` 启动网关。与 Java 和 AI Lab 同机部署时，使用回环地址提供项目 API。网关的 `GATEWAY_TIMEOUT_MS` 至少设为 `300000`，以容纳 TRPG 的长生成。
2. 在网关创建两个项目与独立密钥，并授权各自的稳定别名。供应商和真实模型先按当前生产配置迁移。Java 默认路由需支持同步、SSE 和工具调用。AI Lab 默认路由还需支持结构化输出所用的 `enable_thinking=false` 扩展。为 Java 项目授予的选择项都应是 Chat Completions 路由。
3. 为仍有会话引用的模型 ID 创建同名兼容别名并授权，前提是该 ID 符合网关的别名规则且对应路由仍可使用。会话中已授权的别名继续使用，未授权或已下线的历史值在推理时使用 `notelab-chat`。历史记录无需改写。竞技场使用用户明确选中的别名，授权由网关校验。
4. 在 Java 和 AI Lab 的服务环境分别设置 `MODEL_GATEWAY_BASE_URL` 和其自己的 `MODEL_GATEWAY_PROJECT_KEY`。地址应以 `/v1` 结尾，同机部署示例为 `http://127.0.0.1:4178/v1`。上线前用两把项目密钥分别验证 `GET /v1/models`、同步响应、流式响应和工具调用。检查网关日志中的项目、别名、请求状态和 token 用量。
5. 使用 NoteLab 的隔离构建与切换流程发布 Java 与 AI Lab，最后发布 Admin。复测 `/api/health/llm`、Admin 模型列表与聊天、C 端 AI 练习和 AI Lab Agent。回滚窗口内保留旧版本部署产物及其安全配置备份，以便两端单独回滚。

网关每条路由目前对应一个供应商和真实模型。旧客户端的密钥轮换行为随直连实现移除。切换时须核实凭据和路由的实际可用性。旧 `ui_config.llm_models` 与供应商相关环境变量不再参与调度。Admin 的模型用量保留 NoteLab 请求及额度统计，供应商账户余额由供应商控制台提供。
