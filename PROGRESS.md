# PROGRESS

## 2026-12-05 学习资源与尖塔工坊清理

- `b23afaf` 将内置学习课程与运行方案移入 `src/main/resources/learning/`。打包后的 9 门课程、88 节课、176 道题及 8 个运行方案与旧 Java 常量逐项一致。数据库有课程时不会初始化内置课程加载器，文件补充课程继续按语言编码去重。
- `9250c5b` 将六处重复 DAO 调用收敛到服务层。ArchGuard 为 0 组循环依赖、0 条告警、0 条错误，Java 83 项单测及 220 个接口鉴权覆盖检查通过。
- Admin `3d84c78` 裁剪了旧游戏引擎副本，保留工坊卡池和净化逻辑。浏览器回归覆盖 8 个工坊页面、自定义角色的卡组及技能引用和保存请求。B/C 地图契约通过 808 条断言。
- Java 发布后复验了公开和后台课程响应摘要及受影响只读接口的既有权限状态。

## 2026-12-05 Java 架构与模型工具调用发布

- Java `67e2d75` 将会话、权限和模型依赖移到启动装配层，保留两端原有的登录与权限规则。模型网关增加单轮工具调用，AI Lab `b379d42` 增加对应支持与多密钥轮换。
- Java 通过 83 项单元测试和 220 个接口映射的鉴权覆盖检查。ArchGuard 扫描为 0 组循环依赖、0 条错误，另有 6 条既有警告。
- Java 和 AI Lab 都用真实模型验证了工具请求和结果回传。发布后验证 B/C 登录与会话隔离、AI Lab 单点登录与普通 SSE 聊天、Java 模型清单和上游可用性，以及 AI Lab 历史记录按账号隔离。
- `729fe9c` 修正 AI Lab 发布目录。Java 发布前校验了旧 JAR 备份，随后两项服务分别通过标准部署脚本发布并探活。

## 2026-12-02 前端隔离发布

- 运营看板首次发布期间，原地构建移除了运行中实例读取的清单，`/admin/analytics` 临时返回 500。随后改为在 `/root/scratch/notelab-next` 的 Git 快照内构建，继续使用全局部署锁和构建限额。
- 新构建通过后，将产物移到应用自己的 `.next`。这个路径使 Node 能按应用目录解析依赖。探活要求 2xx 或 3xx，失败后恢复上一份产物。
- C 端实测 `/dashboard` 返回 200，测试账号可以查看翻译趋势和切换日期。Admin 隔离构建期间，`/admin/analytics` 返回 200。
- 发布结束后，Admin `db5fb37` 和 C 端 `b13a7b8` 均从各自的 `.next` 目录运行，公网看板均返回 200。Admin 测试账号访问统计接口返回 403，图表交互通过本机构建验收。

## 阶段1（2026-08-06）✅ 完成

### 完成内容
- Spring Boot 3.4.5 骨架：端口 8001，绑定 127.0.0.1（同 Python 版 uvicorn host）。
- 配置加载：`进程环境变量 → ./.env → /root/notelab/.env（只读）→ 默认值`；实测读到
  QWEN_BASE_URL=token-plan 网关、QWEN_MODEL=qwen3.8-max、QWEN_API_KEY、SECRET_KEY（与 Python 版同源，保证 Cookie 兼容）。
- SQLite 独立数据文件 `data/notelab-java.db`：users / conversations / messages / english_conversations /
  english_messages / ui_config 全表结构（后阶段接口直接使用）。
- 认证四接口：register（用户名/密码/邮箱校验、限流 5次10分钟、PBKDF2-HMAC-SHA256 120000 轮）、
  login（限流 10次5分钟）、logout、me；HMAC 会话 Cookie 与 Python 版算法完全一致。
- GET /api/menu（含 ui-config 覆盖逻辑 + 30s 缓存）、GET /api/models（600s 缓存 + image/audio/tts/wan2/vl 过滤）。
- 限流：与 Python 版共用 Redis（键 rl:*），Redis 不可用退回内存滑动窗口。
- 404/405/422 错误响应风格对齐 FastAPI（{"detail": ...}）。
- CORS：允许 `https?://.*:3000` 携带 Cookie。
- pm2 进程 `notelab-java` 已启动；README.md 已更新。

### 验证（构建 + pm2 + curl 对比 8000 vs 8001）
```bash
mvn -DskipTests package                      # BUILD SUCCESS（target/notelab-java.jar）
pm2 start "java -jar target/notelab-java.jar" --name notelab-java
bash /tmp/cmp_stage1.sh                      # 对比脚本（内容见下）
```
结果：
- 未登录 /api/me、/api/menu、/api/models：两端均 `{"error":"请先登录"} | 401` ✅
- register：两端均 `{"ok":true} | 200` 并下发 notelab_session Cookie ✅
- **Cookie 双向互认**：
  - Python 签发的 cookie 经 Java 侧 HMAC 验签通过（用 Python 算法为 Java 用户 id=1 生成 token，
    Java /api/me 返回 `{"id":1,"username":"crosstest..."} | 200`）✅
  - Java 签发的 cookie 打 Python /api/me 验签通过并解析出用户（uid=2 → Python 库用户）✅
- /api/me 键集合一致：["email","id","username"] ✅
- /api/menu 完全一致：10 个菜单项、首项 dashboard、background 配置相同 ✅
- /api/models 完全一致：16 个模型、顺序相同、首项 qwen3.6-plus、默认模型 qwen3.8-max 在 index 15 ✅
- login 成功/失败、logout：响应体一致；Set-Cookie 细节差异见 README「已知差异」 ✅
- register 校验：用户名/密码/邮箱/非法JSON 错误文案与状态码一致（400/400/400/422）✅
- 404：两端均 `{"detail":"Not Found"} | 404` ✅
- 限流联动：Python 用尽 `rl:register:127.0.0.1` 配额后 Java 同样返回 429（共用 Redis 生效）✅

### 下一步（阶段2）
- conversations 全套（list/create/messages/delete/set-model）
- POST /api/chat SSE 流式（历史入库、首条消息自动命名）
- POST /api/toolbox、POST /api/extract

## 阶段2（2026-08-06）✅ 完成

### 完成内容
- conversations 全套：GET/POST /api/conversations、GET /api/conversations/{cid}/messages、
  DELETE /api/conversations/{cid}、POST /api/conversations/{cid}/model（默认模型、404 语义与 Python 一致）。
- POST /api/chat：SSE 流式（`data: {"delta":...}` 帧 + 结束 `{"done":true}`），用户消息先入库、
  首条消息自动设为标题（前 30 字符）、助手回复完整入库、上游非 200/超时/异常分别发 error 事件，文案与 Python 一致。
- POST /api/toolbox：4 个动作（summarize/translate/rewrite/sentiment）提示词照抄 Python 版。
- POST /api/extract：结构化抽取，raw + result（首个 `{` 到末尾 `}` 的 JSON 解析）逻辑与 Python 一致。

### 验证（pm2 restart + /tmp/cmp_stage2.sh，8000 vs 8001）
- 创建会话：`{"id":N,"title":"新对话","model":"qwen3.8-max"}` 两端一致；默认模型创建一致 ✅
- 会话列表：键结构、条目字段、updated_at 格式（`2026-08-06 23:29:28`）一致 ✅
- 会话消息：空会话/404 语义一致 ✅
- chat SSE 第一轮：两端事件序列均为 `{"delta":...}* + {"done":true}` ✅
- 多轮历史：第二轮问「刚才记住的数字」，两端均正确回答 42（历史入库生效）✅
- 标题自动命名：两端标题均被设为首条消息前 30 字 ✅；消息数 4 条、角色交替一致 ✅
- chat 错误路径：空消息 400、会话不存在 404，文案一致 ✅
- set-model/delete：200/404 行为一致，删除后查消息 404 ✅
- toolbox：summarize 返回 `{action,name,result}` 结构一致；未知动作 400、空文本 400 文案一致 ✅
- extract：`{raw,result}` 结构一致，抽取结果完全一致（姓名/电话/城市）✅

### 下一步（阶段3）
- RAG：/api/rag/upload（JSON {name,content}，注意不是 multipart，以 main.py 为准）、/api/rag/docs、/api/rag/ask
- 英语：scenarios / conversations（创建时生成开场白）/ messages / delete / chat（JSON 语法纠错，非流式）

## 阶段3（2026-08-06）✅ 完成

### 完成内容
- RAG：POST /api/rag/upload（JSON {name,content}，文件名清洗规则与 Python 一致）、GET /api/rag/docs、
  POST /api/rag/ask（bigram 重叠打分 top3 + 引用编号提示词，照抄 Python）。文档持久化在 data/uploads/*.txt，
  启动时自动加载；与 Python 版 uploads 目录互相独立。
- 英语学习全套：GET /api/english/scenarios（8 场景常量照抄）、GET|POST /api/english/conversations
  （创建时调用模型生成开场白、非法场景回退 free）、GET .../messages（含 correction/error_note 字段）、
  DELETE、POST /api/english/chat（语法纠错 JSON 提示词照抄 Python；注意该接口在 Python 版即为非流式 JSON，
  任务简报中的「SSE」描述以 main.py 源码为准）。

### 验证（pm2 restart + /tmp/cmp_stage3.sh，8000 vs 8001）
- RAG upload：名称清洗 `我的 文档@v1 → 我的_文档_v1` 两端一致；长文分块数一致（2 块）；空内容 400 一致 ✅
- RAG docs：条目结构一致 ✅
- RAG ask：**citations 完全一致（同一片段、同分 0.438）**，证明 chunk/bigram/round 逻辑逐位对齐；
  两端回答都正确引用 [1]；空问题 400 一致 ✅
- English scenarios：diff 无任何差异 ✅
- English 创建会话：结构一致、开场白正常生成、非法 scenario 回退 free ✅
- English chat：两端均把 "I go ... yesterday and eat noodles" 纠错为 "I went ... and ate noodles"，
  error_note 为中文说明；响应键集合一致 ✅
- English messages/list/delete：字段结构、404、删除语义一致 ✅

### 下一步（阶段4）
- POST /api/arena（并行多模型 + 10s 心跳）
- GET|POST /api/ui-config（30s 缓存 + 失效逻辑）
- 全量回归所有接口

## 阶段4（2026-08-06）✅ 完成

### 完成内容
- POST /api/arena：并行调用最多 6 个模型（CachedThreadPool + 队列聚合），SSE 事件序列与 Python 一致：
  `{"started":true,"models":[...]}` → 每个模型完成即发 `{"model","content"}` 或 `{"model","error"}`（按完成顺序），
  期间每 10s 无结果发 `{"keepalive":true}` 心跳，最后 `{"done":true}`。
- GET /api/ui-config：`{config, defaults}`，config 走 30s 缓存（DB → 默认值兜底）。
- POST /api/ui-config：原始入参解析（非法 JSON → 400 {"error":"请求体不是合法 JSON"}，与 Python 一致），
  `config = body.config 或 body`，仅保留 background/menus 两键（缺省用默认值），入库后缓存失效。

### 验证（pm2 restart + /tmp/cmp_stage4.sh，8000 vs 8001）
- arena 双模型并行：两端事件序列完全一致（started → qwen-plus 404 error 事件（该网关无此模型，两端同样报错，
  文案 `HTTP 404: {"error":{"message":"Model not exist."...` 一致）→ qwen3.8-max content 事件 → done）✅
- arena 坏模型名：error 事件结构一致 ✅
- arena 校验：空消息 400、无模型 400 文案一致 ✅
- **arena 心跳实测**：单模型长任务（约 70s）期间每 10s 收到一个 `{"keepalive":true}`（共 7 个），
  随后 content + done ✅
- ui-config GET：键结构与 defaults 完全一致 ✅
- ui-config POST 往返：保存 `{"menus":{"chat":{"name":"对话Pro","icon":"🚀"}}}` 后 /api/menu 立即生效，
  background 颜色同步生效；还原默认成功 ✅
- ui-config 非法 JSON / config 非对象：两端均 400 且文案一致 ✅

## 全量回归（2026-08-06）✅ 通过

重跑阶段1~4 全部对比脚本（/tmp/cmp_stage1.sh ~ cmp_stage4.sh），所有接口 8000 vs 8001 行为一致：

| 模块 | 接口 | 结果 |
|---|---|---|
| 认证 | register/login/logout/me | ✅ 校验文案、状态码、Cookie 双向互认一致 |
| 菜单/模型 | menu / models | ✅ 结构、顺序、缓存行为一致 |
| 智能对话 | conversations* / chat SSE | ✅ 流式帧、历史、自动命名、404/400 一致 |
| 文本工具箱 | toolbox | ✅ 4 动作 + 错误路径一致 |
| RAG | upload/docs/ask | ✅ 名称清洗、分块数、检索打分（0.438）逐位一致 |
| 英语学习 | scenarios/conversations/messages/delete/chat | ✅ scenarios diff 为空、纠错结构一致 |
| 结构化抽取 | extract | ✅ raw/result 一致 |
| 模型竞技场 | arena | ✅ 事件序列 + 心跳一致 |
| 界面配置 | ui-config GET/POST | ✅ 往返 + 错误路径一致 |

期间还验证：共享 Redis 限流（Python 用尽配额后 Java 同样 429；本轮回归 Java 登录也被同一限流键拦下，
换 X-Forwarded-For 后通过——与 Python 行为完全一致）。

### 剩余工作（切流前，属后续步骤）
1. 数据迁移：Python MySQL 的 users/conversations/messages/english_*/ui_config → data/notelab-java.db
   （用户密码哈希与 id 需原样迁移，迁移后交叉登录态即可无缝衔接）。
2. 人工切流：/root/myapp/next.config.ts 的 rewrites 目标 8000 → 8001，重启 myapp。
3. 观察期后 pm2 stop notelab。

## 阶段5（2026-08-07）✅ 完成：数据层切换为 Python 版同一个 MySQL（两服务共享数据）

### 改动内容
- **切换前备份**：`mysqldump --single-transaction` 全库导出到 `data/backup-before-mysql-switch.sql`
  （6 表：users/conversations/messages/english_conversations/english_messages/ui_config，含全部数据；
  备份文件在 data/ 下，已被 .gitignore 排除，不入库）。
- **pom.xml**：移除 `org.xerial:sqlite-jdbc`，新增 `spring-boot-starter-jdbc`（HikariCP 5.1.0）+
  `com.mysql:mysql-connector-j`（9.1.0，版本由 Spring Boot 3.4.5 管理）。
- **Db.java 全面重写**（方法签名不变，控制器零改动）：
  - HikariCP 连接池 `notelab-mysql`，**maximumPoolSize=10**，连接串
    `jdbc:mysql://<MYSQL_HOST>:<MYSQL_PORT>/<MYSQL_DB>?useUnicode=true&characterEncoding=UTF-8&allowPublicKeyRetrieval=true`；
  - 配置来自 `MYSQL_HOST/MYSQL_PORT/MYSQL_USER/MYSQL_PASSWORD/MYSQL_DB`（AppConfig 新增读取，
    优先级：进程环境变量 → ./.env → /root/notelab/.env，默认值与 db.py 一致；密钥不硬编码、不提交）；
  - 建表语句逐条照抄 db.py（CREATE TABLE IF NOT EXISTS，MySQL 方言，InnoDB/utf8mb4），
    并按 db.py migrate_schema 补 users.email 列（仅缺列时 ALTER）与 ui_config 表——只增不改；
  - 方言适配：占位符 ?（JDBC 通用）、时间列交给 MySQL `DEFAULT CURRENT_TIMESTAMP`（与 db.py 一致）、
    `ON DUPLICATE KEY UPDATE`（ui_config upsert）、唯一键冲突按 SQLState 23000 映射 UniqueViolation；
  - 删除会话/英语会话改为与 db.py 一致的单条 DELETE（消息由外键 ON DELETE CASCADE 级联，
    顺带消除了 SQLite 版「兜底删消息」可能误删他人会话消息的隐患）；
  - DATETIME 读取统一格式化为 `yyyy-MM-dd HH:mm:ss`（对齐 Python `str(datetime)`），
    updated_at 等字段两端输出逐字节一致（已实测）。
- **NoteLabApplication**：`exclude = DataSourceAutoConfiguration`（连接池由 Db 手动管理，不走 Spring 装配）。
- **Bootstrap**：启动日志打印 MySQL 连接信息（不含密码）。
- **EnglishController**：scenarios 改用 LinkedHashMap 固定键序 id/name/en/desc，与 Python
  ENGLISH_SCENARIOS 字节级一致（此前 Map.of 迭代序导致 JSON 键序差异，回归中发现并修复）。
- SQLite 相关依赖与代码已全部移除；`data/notelab-java.db` 保留为历史产物，不再读写。

### 验收（逐条执行）
1. **Java 注册 → Python 登录**：Java 侧注册 `s5j2p1786106786`（users.id=12）→ Python /api/login 成功，
   /api/me 返回同一用户 ✅
2. **Java 建会话 → Python 可见**：Java 侧创建会话 id=7 → Python /api/conversations 列表可见 ✅
3. **Python 已有用户 → Java 登录读历史**：
   - Python 侧新注册 `s5p2j1786106786`（id=13）→ Java 登录成功 ✅（反向互认）
   - 切换前已存在的老用户 `crosstest1786029852`（id=8，密码哈希来自 Python 侧写入）在 Java 登录成功，
     并读到我切换前在 MySQL 中的历史会话 id=4,6 ✅
   - 消息级共享:Python 侧 chat 一轮（会话 id=8）→ Java 侧读取该会话得 2 条消息、角色交替正确 ✅
4. **全量接口回归**（/tmp/cmp_stage5_share.sh、cmp_stage5_full.sh、cmp_stage5_full2.sh，共享库适配版）：
   - 未登录 me/menu/models、404：两端一致 ✅
   - Cookie 双向互认（共享用户表，同一 uid=8 两端互打 /api/me 一致）✅
   - menu / models：字节级一致（16 模型、10 菜单项、默认背景）✅
   - login 成功/失败、logout、register 全部校验文案与状态码一致；**重复注册两侧均 409「用户名已存在」**
     （共享唯一约束生效）✅
   - conversations：**同一用户会话列表两端 id 序列完全相同 [9,10,6,4]**；create/404/set-model/
     跨端删除（Python 删 Java 建的会话）全部一致 ✅
   - chat SSE：两端事件序列一致，多轮历史均答 42，标题自动命名一致，空消息 400/会话不存在 404 一致 ✅
   - toolbox 4 动作 + 错误路径一致 ✅；extract raw/result 完全一致 ✅
   - RAG：upload 名称清洗、chunks 一致；ask citations 同文档同分（0.733）——两端 citations 条数不同仅因
     RAG 文档为各自 uploads 目录的文件态数据（非 DB，设计如此，阶段3 已说明）✅
   - 英语：scenarios 字节级一致（修复键序后复验）；create/chat 纠错/messages/404/delete 一致 ✅
   - arena：两端事件序列一致（started → qwen-plus 404 error（网关无此模型，报错文案一致）→
     qwen3.8-max content → done）；校验文案一致 ✅（10s 心跳已在阶段4 实测，数据层切换不影响，未重跑 70s 长任务）
   - ui-config：GET 结构一致；**Java 保存配置 → Python 侧 /api/menu 同步生效（对话Pro/🚀/#123456）**，
     证明 ui_config 表真共享 ✅；非法 JSON / config 非对象文案一致 ✅
5. **Python 服务不受影响**：pm2 status `notelab` online（自 08-06 00:08 起零重启，切换期间未重启）；
   /api/menu、/api/conversations（含共享数据）、404 行为正常 ✅

### 过程中发现并处理的问题
- **ui_config 测试残留**：B14 往返测试在共享表写入了一行 `menus:{}`，导致两端菜单 icon 回退为空串
  （build_menu_items 对空 menus 的行为，两端逻辑一致，但切换前该表为 0 行、菜单 icon 取默认值 💬）。
  已删除该行（仅回滚本次测试自己写入的数据，非既有生产数据），复验两端菜单恢复默认 icon，
  表恢复切换前状态（0 行）。今后对共享 ui_config 的写操作即生产操作，需谨慎。
- extract 缺 `fields` 字段：Python 返回 422 detail（Pydantic），Java 返回 400 {"error":"文本和目标字段都不能为空"}；
  属 README「已知差异」同类（缺字段时 FastAPI 422 vs Java 400），正常请求行为一致。

### 剩余风险
1. ui_config / 限流外的所有数据现为单点共享：任何一侧的写入即时影响另一侧（这是本阶段目标，但意味着
   误操作影响面变大）；备份文件 data/backup-before-mysql-switch.sql 可用于恢复。
2. 并发写同一行（如两端同时保存 ui_config）为后写覆盖，与 Python 单服务时的语义一致，可接受。
3. Java 侧连接池 10 + Python 侧 pymysql 短连接并存，当前负载余量充足；如后续上量需关注 MySQL
   max_connections 与慢查询。
4. arena 10s 心跳未在本阶段重跑长任务（阶段4 已实测；数据层不参与心跳路径）。

### 下一步（人工）
1. 切流：/root/myapp/next.config.ts rewrites 目标 8000 → 8001，重启 myapp（数据已共享，无需迁移）。
2. 观察期后 pm2 stop notelab。

## 2026-08-07 22:45 切流完成：前端流量 8000 → 8001
- /root/myapp/next.config.ts 的 rewrites 目标改为 8001，原文件备份为 /root/myapp/next.config.ts.bak-8000
- npm run build 成功（Next 16.2.12 Turbopack，13 个静态页），pm2 restart myapp
- 验证：经 3000 的 /api/models 与 /api/menu 响应头无 uvicorn server 头、响应体与直连 8001 逐字节一致、Python uvicorn access 日志行数前后不变、登录页 HTTP 200、公网 IP 访问正常 → 流量全部走 Java
- 副作用：pm2 watch 使 myapp-dev 随构建自动重启，3001 开发服也一并切到 8001
- 回滚方法：next.config.ts 改回 8000（或恢复备份文件）后 npm run build 并 pm2 restart myapp
- 下一步：观察期无异常后 pm2 stop notelab 退役 Python 版

## 2026-08-08 RBAC 权限体系上线（关注册 + users.role + 权限路由表 + 权限管理）
### 改动
- 数据库（改前已备份 data/backup-before-rbac.sql）：
  - users 表 ADD COLUMN role VARCHAR(20) DEFAULT 'user'（只增不改，Python 版不受影响）
  - 新表 perm_routes（权限路由表，code 主键）、perm_roles（super_admin/user）、perm_role_routes（角色↔路由组）
- 后端：PermService（启动时从 RequestMappingHandlerMapping 自动采集全部 API 路由 + 页面路由 upsert 入库=自动注册；首次启动无超管则提升最早用户）、PermController（overview/角色路由组/建号/角色赋予/重置密码，全部超管守卫）、MenuController 按角色过滤菜单、/api/register 改 403、/api/me 增加 role
- 前端：新增 /perm 权限管理页；登录页移除注册链接；/register 改为关闭提示页
### 验收（curl 实测）
1. POST /api/register → 403「注册入口已关闭」✅（直连 8001 与经 3000 代理均验证）
2. 启动日志 perm_routes=40（11 页面 + 29 API 自动注册）✅；tester1 自动提升 super_admin ✅
3. 超管登录 → /api/menu 全量 11 项含 /perm /ui ✅；/api/perm/overview 200 ✅；/api/me 含 role ✅
4. 普通用户登录 → 菜单仅 9 项（无 /ui /perm）✅；/api/perm/overview 403 ✅
5. 超管给普通角色路由组加 page:/ui → 普通用户菜单即时多出 /ui（无需重登）✅
6. 超管建号 POST /api/perm/users ✅（修复：空邮箱存 NULL，多账号不撞 UNIQUE）
7. 生产验证：/perm 页 200、/login 无注册入口、/register 显示关闭提示 ✅
- 临时测试账户已全部删除，普通角色路由组已恢复默认 9 项
### 备注
- Python 版 8000 的 register 仍在（内网不可达，前端流量只到 Java），退役 Python 时一并消失
- API 级权限码已登记备用，当前仅页面路由参与菜单过滤；后续可做接口级拦截
## 2026-08-24 B/C 拆分阶段1：C 端独立身份体系
### 前置
- 开工备份：`mysqldump notelab > data/bc-p1-dump.sql`（74KB）。
- 基线：perm_routes=65，pm2 notelab-java 在线。

### 改动清单（仅 /root/notelab-java 内）
- `dao/DbSchema.java`：migrateSchema 末尾新增 c_users / c_user_groups 建表（CREATE TABLE IF NOT EXISTS）+ `INSERT IGNORE` 默认组种子。
- `model/entity/CUser.java`、`model/entity/CUserGroup.java`（新）、`mapper/CUserMapper.java`、`mapper/CUserGroupMapper.java`（新，后者含注解 SQL：组列表+成员数）。
- `dao/DaoSupport.java`：注入 CUserMapper / CUserGroupMapper（构造器 + 静态 accessor）。
- `dao/CUserDao.java`（新）：静态门面，Map 出口（RowUtil 键序），用户分页/筛选/改密/删除 + 用户组 CRUD。
- `common/AppConfig.java`：新增常量 `SESSION_COOKIE_C = "notelab_c_session"`。
- `common/Session.java`：**原方法零改动**；新增 `makeCToken`（4 段 `c.<uid>.<exp>.<sig>` 的 base64url）、`parseCToken`（恰好 4 段且首段 `c` 才认）、`currentUserC`（查 c_users 且要求 status='active'）、`setCookieC/deleteCookieC`。
- `controller/CAuthUtil.java`（新）、`controller/CAuthController.java`（新，/api/c/auth：login/me/logout/register，register 受 `C_REGISTER_OPEN` 开关控制默认关闭）、`controller/CAdminController.java`（新，/api/c-admin：users + groups 全套，全部 B 端登录守卫）。

### 验证（127.0.0.1:8001 直连，全部实测）
1. ✅ `mvn -DskipTests package` 通过；`pm2 restart notelab-java` 后启动日志无 ERROR，perm_routes 65→74（+9：c-auth 4 条 + c-admin 5 条）。
2. ✅ 超管 Cookie（按 Session.java 签发逻辑的一次性脚本，SECRET_KEY 取自 /root/notelab/.env，uid=18/admin）
   经 POST /api/c-admin/users 建 `ctest1`（组 default，昵称「C测试一」）→ 列表可见（含 created_at 格式 `yyyy-MM-dd HH:mm:ss`）→ 重复建 409「用户名已存在」。
3. ✅ POST /api/c/auth/login ctest1 → 200 `{"ok":true,"id":1,"username":"ctest1","nickname":"C测试一","group_code":"default"}` + Set-Cookie notelab_c_session（4 段 c. token）；
   GET /api/c/auth/me（C Cookie）→ 200；**同一 C Cookie 打 B 端 /api/menu → 401**；**B Cookie 打 /api/c/auth/me → 401**（双端互不认）。
4. ✅ 错密码 → 401「用户名或密码错误」；连打 20 次 → 前 8 次 401（桶内余量，此前登录已计数 2 次）后全部 429「尝试过于频繁，请 5 分钟后再试」，语义与 B 端一致（10 次/300s，Redis 桶 `rl:c-login:<ip>`）。
5. ✅ POST /api/c/auth/register → 403「注册未开放」（开关默认关闭）；另临时 `C_REGISTER_OPEN=true` 重启验证开启路径：
   注册成功自动登录（Set-Cookie + me 200，默认入 default 组），测毕删除该行并重启恢复 403。
6. ✅ 回归：B 端错密码登录 401、/api/me、/api/menu、/api/perm/users 分页行为不变；Python :8000 可达，
   /api/login 错密码仍 401「用户名或密码错误」、/api/models 未登录 401（原有行为）。
   前后 mysqldump diff：现有表结构/数据零变化（唯一差异为 perm_routes 数据行——重启自动 upsert 时同路径多方法路由的 name 取值变化，属既有行为）。
7. ✅ 用户组：建组 vip → 重复建 409 → 改名 200 → ctest1 移入后删组 409「该用户组下仍有 1 名成员，不可删除」→
   移回 default 后删空组 200 → 删 default 组 400「默认组 default 不可删除」（保护）→ 删不存在组 404。
8. ✅ 附加：重置密码后新密码可登录/旧密码 401；禁用账号后登录 403「账号已被禁用」、其已发 Cookie 即时视同未登录（me 401）；
   重新启用恢复；/api/c-admin/* 未登录 → 401「请先登录」；无效 status 400；删用户后重复删 404。

### 遗留事项 / 下一步
- 阶段2：C 端业务接口（对话等）与数据隔离；C 端菜单/模型范围按组控制。
- `C_REGISTER_OPEN=true` 开启注册时暂无图形化管理入口，靠环境变量/`.env`。
- perm_routes 中同路径多方法路由的 name 字段在每次重启时可能变化（putIfAbsent 遍历顺序），展示性字段，无功能影响（既有行为，非本阶段引入）。
- 测试数据：保留 `ctest1`（密码已重置为 newpass888）作为验收证据；组表仅剩种子组 default。

## 2026-08-24 B/C 拆分阶段2：C 端数据域（scope/发布标记）+ /api/c/trpg 游玩接口 + /api/c/config 背景与 Spire 发布
### 前置
- 开工备份：`mysqldump notelab > data/bc-p2-dump.sql`（76KB）。
- 基线：perm_routes=74，pm2 notelab-java 在线；trpg_scenarios 2 行 / trpg_playthroughs 2 行（均属 B 端 admin）。

### 改动清单（仅 /root/notelab-java 内）
- `dao/DbSchema.java`：migrateSchema 末尾新增阶段2补列——`trpg_playthroughs.scope CHAR(1) NOT NULL DEFAULT 'b'` + 索引 `idx_trpg_p_scope_user(scope,user_id)`、`trpg_scenarios.published TINYINT NOT NULL DEFAULT 0`；
  新增私有守护 `hasColumn/hasIndex`（information_schema 探测，MySQL 无 ADD COLUMN IF NOT EXISTS），重启幂等。
- `model/entity/TrpgPlaythrough.java`（+scope）、`model/entity/TrpgScenario.java`（+published）。
- `mapper/TrpgPlaythroughMapper.java`：`listPlaysJoined` 增加 scope 参数（`WHERE p.scope=#{scope} AND p.user_id=#{userId}`，投影列不变）。
- `dao/TrpgDao.java`：剧本列表/详情投影尾部新增 `published`；对局行投影新增 `scope`（仅内部使用，响应经 playPayload 选键，对外契约不变）；
  新增 `listPublishedTrpgScenarios`、`setTrpgScenarioPublished`、`createTrpgPlay(.., scope)` 重载、`listTrpgPlays(scope,userId)` 重载（原 `listTrpgPlays(userId)` 内部固定 'b'，B 端签名不变）。
- `service/TrpgService.java`：`playPayload` / `scenarioOfPlay` 自 TrpgController 原样迁入；新增 `applyChoice`（choose 推进引擎：校验选项→服务端掷骰→日志→更新存档）+ `ChooseException`（携带状态码）。
- `controller/TrpgController.java`：新增 `POST /scenarios/{id}/publish|unpublish`（登录态即可，不存在 404）；
  plays 详情/choose/删除补 `scope='b'` 守护；choose 委托 `TrpgService.applyChoice`（检查顺序与原实现逐条一致）；响应键集合不变。
- `controller/SpireContentController.java`：新增 `POST /publish`（spire 键整体快照 → 顶层键 `spire_published`，合并写保留 background/menus/spire）、`POST /unpublish`（删除该键）。
- `controller/CTrpgController.java`（新，/api/c/trpg，CAuthUtil 守卫）：
  `GET /scenarios`（仅 published=1，RowUtil 同 B 端风格）、`GET /scenarios/{id}`（未发布/不存在 404）、`POST /scenarios/{id}/play`（scope='c'、user_id=C uid）、
  `GET /plays`、`GET /plays/{id}`、`POST /plays/{id}/choose`、`DELETE /plays/{id}`（一律 `scope='c' AND user_id=当前C用户`，他人存档 404；剧本下架后存量存档可继续）。
- `controller/CConfigController.java`（新，匿名）：`GET /api/c/config/background`（ui_config.background，空时回退 UiConfigService 默认）、`GET /api/c/spire/content`（spire_published，未发布返回空三数组，键序 cards/characters/skills 与 B 端一致）。

### 验证（127.0.0.1:8001 直连，全部实测；脚本 tmp-bc-p2/verify.sh，测后已删）
1. ✅ 构建 + `pm2 restart` 启动日志无 ERROR，perm_routes 74→86（+12：trpg 发布/下架 2、spire 发布/下架 2、c/trpg 6 路径、c 配置 2）；
   SHOW CREATE TABLE 确认 `scope char(1) NOT NULL DEFAULT 'b'`、`KEY idx_trpg_p_scope_user (scope,user_id)`、`published tinyint NOT NULL DEFAULT '0'`；
   再次重启（幂等性）启动正常、列/索引不重复、接口健康。
2. ✅ 发布流：SQL 建测试剧本 A（owner=超管）默认 unpublished → C 列表空、C 详情 404、C 开局 404 → B publish → B 列表 published=1、C 列表可见、C 详情 200（含 scenario 与 published）→
   C 开局（start/playing）→ choose c1 到 n2（steps=1）→ B unpublish → C 列表空、新开 404，**存量存档继续 choose 到结局（steps=2、state=ended、ending_title 正确）**；
   publish 不存在剧本 404；未登录 publish 401。
3. ✅ 隔离性（对抗用例：构造 B 用户 uid=4 恰等于 C 测试用户 uid=4）：
   B4 的 /api/trpg/plays 只见自己的 scope='b' 存档、C-A 的 /api/c/trpg/plays 只见自己的 scope='c' 存档、另一 C 用户列表为空；
   B4 看/choose/删 C 存档均 404，C-A 看/choose B 存档均 404，C-B 看 C-A 存档 404，未登录 401。
   DB 核对：同一 uid=4 下 scope='c' 与 scope='b' 存档并存互不串。
4. ✅ 背景：匿名 `GET /api/c/config/background` 200，内容与 B 端 /api/ui-config 的 config.background（`{"theme":"tech"}`）逐字节一致。
5. ✅ Spire：发布前匿名 `GET /api/c/spire/content` 空三数组 → B 端写入非空测试内容后 publish → C 端返回与 B 工坊当前内容逐字节一致 →
   ui_config 键保留（background,menus,spire,spire_published）且 B 端 GET /api/spire-content 不受影响 → unpublish → C 端回空、键删除。
6. ✅ 回归：B 端 /api/trpg/scenarios 键序 `id,user_id,title,genre,summary,created_at,updated_at,published`（新增字段在尾部）；
   /api/trpg/plays 存量存档（2,5）仍全部可见、存档响应键集合 `play_id,scenario_id,scenario_title,state,steps,ending_title,node,history` 不变；
   /api/menu、/api/ui-config 逻辑零改动（与 :8000 的差异仅为 Java 版 MenuTree/defaults 页面更多，属既有差异，非本阶段引入；两端 config 段一致）；
   Python :8000 正常（/api/models、/api/menu 带 Cookie 200，ui_config 同表读取一致）。
7. ✅ 清理：删除测试剧本 8/9、测试存档 10/11、测试 C 用户 ctest_p2_a/ctest_p2_b（经 /api/c-admin 删除）、B 端对抗用户 ctest_b4（uid=4）；
   ui_config 恢复开工前快照（Java/Python 双端校验与快照逐字节一致）；c_users 仅剩阶段1 保留的 ctest1。

### 遗留事项 / 下一步
- 阶段3（待排期）：C 端菜单/模型范围按用户组控制、其余 C 端业务域（对话等）拆分。
- `POST /api/trpg/scenarios/{id}/publish|unpublish` 按任务约定为「登录态即可」，未做剧本归属校验（任意 B 端登录用户可发布他人剧本，属内容运营场景设计）；如需仅属主/管理员可发布，后续加守卫即可。
- /vs（吸血鬼幸存者）纯前端无后端接口，本阶段零改动（符合预期）。
- C 端剧本列表未分页（与 B 端现状一致，LIMIT 未设）；内容量增大后再议。

## 2026-08-25 B/C 端拆分（阶段 0-5）总结
### 架构总览

```
                     公网/内网用户
                          │ :80（唯一推荐入口）
                       ┌──▼────────────── nginx ──────────────┐
                       │ /api/*（含 SSE 直通配置）  ──────────► 127.0.0.1:8001  notelab-java（Spring Boot，API 主后端）
                       │ ^~ /admin（前缀保留，含 _next 静态） ► 127.0.0.1:3020  notelab-b（B 端 antd 管理后台，basePath=/admin）
                       │ /（其余全部）              ──────────► 127.0.0.1:3010  notelab-c（C 端游戏中心）
                       └──────────────────────────────────────┘
旧链路（观察期保留，回滚依赖）：
  :3000 myapp（旧 Next 站，/api rewrites → 8001）；:3001 myapp-dev；:8000 Python FastAPI（pm2 notelab）
数据库：共享 MySQL notelab 库（notelab-java 连接池 + Python pymysql 短连接并存；ui_config 等表双端同读）
```

| 进程 (pm2)   | 端口 | 角色                                   | 状态（阶段5 回归确认） |
|--------------|------|----------------------------------------|------------------------|
| notelab      | 8000 | Python FastAPI（旧，观察期，未动）      | online |
| notelab-java | 8001 | Spring Boot API 主后端                  | online |
| myapp        | 3000 | 旧 Next 生产站（观察期，回滚依赖）      | online |
| myapp-dev    | 3001 | 旧 Next dev（观察期，回滚依赖）         | online |
| notelab-c    | 3010 | C 端游戏中心（新）                      | online |
| notelab-b    | 3020 | B 端 antd 管理后台（新，/admin）        | online |
| nginx        | 80   | 统一入口（systemd，非 pm2）             | active |

pm2 dump（`pm2 save`）已含全部 6 进程（阶段5 复核：notelab-c/notelab-b 均在 dump 内）。

### 各阶段 commit 清单

| 阶段 | 仓库 | commit | 内容 |
|------|------|--------|------|
| 0 | notelab-java | `3acaec2` | nginx 前缀代理与双前端壳（运维归档，无 Java 代码改动）；服务器侧装 nginx 1.24 + 建 notelab-c/notelab-b 两个 Next 16.2.12 壳 + pm2 登记 |
| 1 | notelab-java | `15df99c` | C 端身份体系：c_users/c_user_groups 表、4 段 `c.` token 隔离、/api/c/auth（login/me/logout/register 受 C_REGISTER_OPEN 开关）、/api/c-admin（users/groups 全套） |
| 2 | notelab-java | `1cfb02b` | C 端数据域：trpg_playthroughs.scope + trpg_scenarios.published（只增不改）、/api/c/trpg 游玩全套、/api/c/config 匿名接口、剧本与 Spire 内容 publish/unpublish |
| 3 | notelab-c | `3eda8c5` | C 端前端：游戏中心外壳（顶部导航+移动端 Tab+登录守卫）+ 落地页 + TRPG/爬塔/VS 三游戏页（引擎零改动，接口改 /api/c/*） |
| 3 | notelab-java | `cee707a` | 阶段3 记录与任务简报归档 |
| 4 | notelab-b | `ac181cb` | B 端前端：antd 管理后台（21 路由，myapp 19 页 1:1 + trpg 旧跳转 + 新增 /c-users）、SSE 代码与 myapp 逐字节一致、/admin/api/tts 保留、localStorage b_ 前缀 |
| 5 | notelab-java | 本次提交 | 全量回归 + 测试数据清理 + 文档收尾（PROGRESS 本章节 + ops/BC-SPLIT-SUMMARY.md） |

### 阶段5 全量回归结论（2026-08-25，经 nginx :80 实测）

**B 端**：登录错密码/无此用户 401 ✅；/api/me、/api/menu（7 项）、/api/models、/api/conversations、/api/tools、
/api/toolbox（summarize 真实调用 200）、/api/extract（结构化抽取正确）、/api/rag/docs、/api/english/scenarios（8 场景）、
/api/perm/overview（roles=super_admin/user）、/api/perm/users、/api/ui-config、/api/c-admin/users、/api/c-admin/groups、
/api/trpg/scenarios（含 published 字段）全部 200 ✅；/admin 307→dashboard、/admin/login 200、_next 静态 200 ✅；
POST /admin/api/tts → 200 audio/mpeg 11KB（Kokoro 本地合成）✅；:8001 直连对照一致 ✅。
SSE：/api/chat 分块渐进（ttfb 0.42s → done）✅；/api/arena 双模型并行（started/双 content/done，keepalive 代码在位、
模型响应快未触发，P4 已长跑实测）✅；/api/english/chat 含语法纠错 correction 事件 ✅。
trpg-gen 轮询：POST /api/trpg/scenarios → 202 task_id → GET tasks/{id} state=done 产出剧本 ✅（测试剧本已清理）。
spire-editor 发布闭环：写测试草稿→publish→C 端匿名可见→unpublish→恢复原草稿逐字节一致 ✅。

**C 端**：登录 ctest1 200 ✅、错密码 401 ✅、me ✅、发布前剧本列表空 ✅、临时发布剧本 3 后列表/详情可见 ✅、
开局（play_id 分配、state=playing）✅、choose 推进（steps=1）✅、存档列表/详情 ✅、删除存档 ✅、下架后列表归空 ✅、
匿名 /api/c/spire/content 空三数组 ✅、匿名 /api/c/config/background ✅、登出后（浏览器语义）me 401 ✅。

**隔离对抗**：B Cookie → /api/c/auth/me 401 ✅；C Cookie → /api/menu、/api/me 401 ✅；
C 活跃存档对 B 不可见（列表不含、详情 404、choose 404）✅。

**旧链路**：:3000 / 307、:3000/api/menu 401 ✅；:8000 /docs 200、登录错密码 401、未登录 /api/menu 401 ✅；:8001 直连 ✅。
**进程**：pm2 六进程全 online，notelab-c/notelab-b 在 dump ✅。

**测试数据清理**（清理前 SELECT 展示、清理后复验归零）：
- 删：会话 23（本阶段 chat SSE 测试）、剧本 10「bctest_p5_temp」（本阶段 trpg-gen 测试）及其 gen task 4、
  回归过程中产生的 C 端存档（play 13/14，随测随删）。
- 恢复：剧本 3「雾港惊魂」的临时发布已下架复位；ui_config 与回归前快照一致（spire_published 键已随 unpublish 移除）。
- 保留：c_users 仅剩 **ctest1**（阶段1 建、阶段3/4/5 回归 fixture，任务矩阵依赖；是否删除由用户决定）；
  正式数据（admin/user/11 及全部真实内容）零触碰。
- 另发现旧系列遗留（不在本系列清理范围，未动）：trpg_gen_tasks id=2（MP 迁移系列测试任务，剧本 6 已不存在）、
  users 表 crosstest*/dup*/s5* 旧测试账号（数据层迁移系列遗留）。

### 回滚方法汇总（自下而上，均不删数据）

1. **C 端前端**：改 nginx `^~ /admin` / `/` 的 proxy_pass 目标后 `systemctl reload nginx`（秒级止血）；
   或代码级回退（notelab-b 占位壳备份在 /root/.notelab-b-p0-backup；notelab-c 见 ops/BC-SPLIT-P3.md 回滚节）。
2. **B 端前端**：同上；如需回到旧 myapp 单站入口，把 nginx `/` 指向 :3000 并保留 `/api` → :8001 即可。
3. **Java 后端 C 端接口**：接口为纯增量（新表/新列/新路由），无需回滚；如必须撤销，停 notelab-java 回退到
   `1cfb02b` 之前的构建（`3acaec2` 及以前不含 C 接口）再重启，新表新列保留无害。
4. **nginx 整体**：`systemctl stop nginx && systemctl disable nginx` → 流量入口回到原状（用户直连 :3000）。
5. **Python 版**：保持运行未动，:8000 随时可作为后端兜底（myapp 的 next.config 备份 next.config.ts.bak-8000 仍在）。

### 遗留事项（详见 ops/BC-SPLIT-SUMMARY.md）
Python 版与旧 myapp 的退役决定权在用户（观察期建议见 SUMMARY）；C_REGISTER_OPEN 开放方式、公网安全组 :80 确认、
/c-users 菜单项、/api/c-admin 超管限制等事项均已记录。

---

## 2026-08-25 · BC 拆分 P6：B 端移除游玩功能 + 传统管理系统样式改造

详见 `ops/BC-SPLIT-P6.md`（含 /api/menu 前后对比、构建输出、404/307 验证、备份与提交号）。

### Part A：移除 B 端游玩功能
- MenuTree 删除 `trpg-play`/`vs`/`spire` 三叶子（g_games 拍平为仅 `trpg-gen`）；PageRoutes 同步删除，
  启动 upsert 不再重建（实测重启后 perm_routes 三行未复活，page 路由 20→17）。
- 共享 MySQL 先 mysqldump 备份（/root/backups/notelab-before-p6-20260825-201209.sql）再删
  perm_routes 3 行 + perm_role_routes 3 条悬空引用。
- notelab-b 删除 vs/、spire/、trpg/play/ 页面与孤儿 vs-engine；`/trpg` 改 next.config 服务端 307 → `/trpg/gen`；
  trpg/gen 移除跳转游玩页的两个按钮。玩法 API（/api/trpg/plays 等）保留未动。
- 验证：/api/menu 无玩剧本/吸血鬼/爬塔 ✅；/admin/vs|/spire|/trpg/play 404 ✅；/admin/trpg 307 ✅（nginx 同）。

### Part B：传统 antd 管理后台样式（功能与契约零变化）
- 外壳：白底固定 Sider + 白底 Header（用户/超管 Tag/退出）+ #f0f2f5 内容区；移除主题背景铺底、毛玻璃、ThemePicker。
- 登录/注册/仪表盘 antd 化；403 态改 antd Result；各 Table 去透明 hack。
- chat/english（SSE/TTS/打字机逻辑保留，外壳与气泡中性化）、trpg/gen（antd Modal/Form）、
  lowcode（Tabs/Card/antd 控件，逻辑不变）、tools（卡片网格→Table）、ui（antd 化，C 端背景管理保留）。
- 删除 components/ui/{modal,confirm,select,form}、ThemePicker；globals.css 删毛玻璃/主题工具类（-51 行）。
- 验证：`npm run build` ✅；16 个页面 curl 200 ✅；`/admin/api/tts` 200 audio/mpeg ✅；pm2 六进程 online。

### 提交
notelab-java `b183951`；notelab-b `4cf3b38`（A）、`f1151ad`（B1）、`23243a1`（B2）。

---

## 2026-08-25 · BC 拆分 P7：B 端 light/dark 双主题切换

详见 `ops/BC-SPLIT-P7.md`（含改动清单、自检清单、验证输出、提交号）。

### 实现
- 主题状态：localStorage `notelab_b_theme`（light|dark，默认 light）；`AntdProvider` 内 ThemeContext + `useTheme()`，
  ConfigProvider `algorithm` 动态切换 `darkAlgorithm`/`defaultAlgorithm`（AntdRegistry SSR 样式收集保持不变）。
- 防闪烁：根 layout `<body>` 顶部内联脚本，首帧前按 localStorage 给 `<html>` 加/去 `.dark`（App Router 中 `<head>` 由框架托管，此为官方等效写法）；`<html suppressHydrationWarning>`。
- Tailwind v4：globals.css `@custom-variant dark (&:where(.dark, .dark *));` + `.dark` 深色 CSS 变量（#141414/#e4e4e7）；
  speak-btn/tts 流光/骨架等自定义件加 `.dark` 覆盖。
- 切换入口：Header 右侧（用户信息左边）antd Button(type=text) + lucide Sun/Moon（目标模式图标），点击即持久化。
- 深色适配 24 文件 230 处 `dark:` 变体：外壳（Sider/Header/内容区/Drawer）、登录/注册、15 业务页残留浅色
  （chat/english 气泡与侧栏选中态、lowcode 画布节点、spire-editor 弹窗块、ui/rag/arena 等）；
  SpireCardView 卡面美术为固定设计不反转；themes.ts 属 C 端背景数据未动。**交互逻辑零改动。**

### 验证
- `npm run build` ✅（0 错）；`pm2 restart notelab-b` 后 `/admin/login` 200、`/admin/register` 200、
  `/admin/dashboard` 未登录 200+客户端守卫跳登录（与 P6 契约一致）、`/admin/trpg` 307→/admin/trpg/gen。
- 超管 Cookie：16 个 (admin) 页全 200；`:8001/api/me` 返回 super_admin（会话机制未受影响）。
- SSR HTML 含首帧脚本；编译 CSS 含 `.dark{--background:#141414}` 与全系 `dark:` 选择器。
- 自检：裸 `bg-white`/`bg-[#f0f2f5]` 均 0 残留；仅存预期例外（亮色模式专属 Moon 图标、卡面美术、C 端背景数据）。

### 提交
notelab-b `f15a058`（主题本体）、`d89402f`（gitignore）；本记录归档于 notelab-java。

---

## 2026-09-22 · 每日英语翻译练习（三仓联动：服务端 + B 端 + C 端）

需求：每天 0 点自动激活一组中文句子（B 端预建 + 入队），句子分 3 阶梯（1 简单 / 2 中等 / 3 困难，每阶约 3-5 句，
中文 10-50 字），C 端用户逐句提交英文译文 → 大模型判分（是否准确 + 0-100 分 + 修正译文 + 中文讲解 + 逐点错误标注），
同一 (用户 + 日期 + 句子) 只留一条记录（重复提交覆盖）；B 端支持手动输入 / 批量导入（中文句末标点+换行切分）/ AI 批量生成。

### 实现（本仓 notelab-java）
- **建表（纯只增，重启幂等）**：`dao/DbSchema.translateSchema()` 新增 `en_tr_groups` / `en_tr_sentences` / `en_tr_submissions`
  三表（`CREATE TABLE IF NOT EXISTS`，`ENGINE=InnoDB DEFAULT CHARSET=utf8mb4`），由 `initSchema()` 追加调用。
  `en_tr_submissions` 的 `UNIQUE KEY uk_user_sentence_date (c_user_id, sentence_id, submit_date)` 是去重覆盖核心；
  `en_tr_sentences` 带 `fk_entr_s_group ... ON DELETE CASCADE`；未对 `c_users` 建外键（避免耦合，仅索引）。
  **不改/删任何现有表**；验收数据备份 `data/backup/en_tr_acceptance_data_*.sql`。
- **持久层（照 EnglishDao/TrpgDao 范式）**：`model/entity/EnTrGroup|EnTrSentence|EnTrSubmission`、
  `mapper/EnTrGroupMapper|EnTrSentenceMapper|EnTrSubmissionMapper`（含 `@Insert` upsert 与 JOIN 查询）、
  `dao/TranslateDao`（静态门面 + RowUtil Map 出口）；`DaoSupport` 构造器注入三个新 Mapper。
- **RowUtil 增强**：`norm()` 支持 `LocalDate` / `java.sql.Date` → `'yyyy-MM-dd'`（DATE 列出口字符串确定化，
  DATETIME 仍为 `'yyyy-MM-dd HH:mm:ss'`，存量契约不变）。
- **业务层** `service/TranslateService`：判分提示词（只输出 JSON 对象，明确「允许合理多样译法、ref_en 仅供参考」）、
  出题提示词（只输出 JSON 数组 `[{tier,zh_text,ref_en}]`）、`splitZhText()` 中文切句（句末标点 `。！？；…!?;` + 换行，
  trim/去空/去重/过滤 <4 字，>50 字仅提示仍入库）、`todayPayload()` 组装（组 + 阶梯元信息 + 句子 + 既有提交回填）、
  `parseJsonObject/parseJsonArray`（容忍三反引号围栏）。上游异常/解析失败统一抛 `GradeException`/`GenerateException`，
  Controller 转明确 error（502），不冒泡 500。
- **C 端** `controller/TranslateController`（`/api/translate`，`CAuthUtil`）：`GET /today`、`POST /submit`（校验登录 /
  非空 / ≤2000 字 / 句子属于当天激活组，判分后 upsert）、`GET /history?date=`。当天无激活组返回空态（不报错）。
- **B 端** `controller/TranslateAdminController`（`/api/admin/translate`，`AuthUtil` + RBAC `page:/translate`，无权 403）：
  组列表/新建/详情/改（含 draft↔queued、手动设 activated_date 强制发布、清空退草稿）/删、入队、手动加句、改删单句、
  批量导入（返回 `{imported, skipped, long_count}`）、AI 生成（限流 `entr-gen:<ip>` 6 次/300s）、`POST /activate-today`（手动补跑）。
- **定时任务（本仓首次启用 Spring Scheduling）**：`common/SchedulingConfig`（`@EnableScheduling`）+
  `scheduler/TranslateScheduler`（`@Scheduled(cron = "0 0 0 * * ?")`）：取 `queued` 中 `created_at` 最早的组置 `used` +
  `activated_date=CURDATE()`；幂等（当天已有 used 组则跳过）+ CAS（`WHERE status='queued'`，受影响行数=1 才算成功）；异常只记日志不影响存活。
- **RBAC/菜单**：`PageRoutes` 加 `{"/translate", "翻译句子库"}`（启动自动 upsert 进 `perm_routes`），
  `MenuTree` 在「工具箱」组加菜单项（超管默认可见，可在 `/perm` 分配角色）。

### 验证（自验命令与结果）
```bash
cd /root/notelab-java && mvn -DskipTests package     # BUILD SUCCESS，产物 target/notelab-java.jar
pm2 restart notelab-java && pm2 logs notelab-java --lines 25 --nostream
```
- 启动日志无错，`Started NoteLabApplication in 4.7s`；`Bootstrap` 输出 `perm_routes=104`（含 11 条 translate 相关路由）。
- `SHOW TABLES LIKE 'en_tr_%'` → `en_tr_groups` / `en_tr_sentences` / `en_tr_submissions` ✅；
  `SHOW CREATE TABLE en_tr_submissions` 确认 `uk_user_sentence_date` 与 `idx_user_date` 均建成 ✅。
- `perm_routes` 自动登记：`page:/translate` + `api:/api/translate/{today,submit,history}` +
  `api:/api/admin/translate/{groups,groups/{id},groups/{id}/sentences,groups/{id}/import,groups/{id}/generate,groups/{id}/queue,sentences/{sid},activate-today}` ✅。
- **定时激活实测**：0 点整真实触发并打日志
  `每日翻译练习激活任务：{date=2026-09-22, activated=false, group_id=null, title=null, reason=队列为空（无 queued 组），跳过}`；
  随后建组 → 导入句子 → `POST /queue`（status=queued, queued=1）→ `POST /activate-today`
  返回 `{activated:true, group_id:3, date:"2026-09-22"}`，组变 `used` + `activated_date=2026-09-22` ✅；
  **再次调用**返回 `{activated:false, reason:"当天已有激活组，跳过"}`（幂等）✅。
- **B 端接口 curl**（超管 Cookie）：组列表/新建/详情/改标题+强制发布日期/清空日期退草稿/入队/空组入队 400/删组（级联）/
  手动加句/改 sort_order/删句/404 组与句 — 全部符合预期；批量导入 `{"imported":5,"skipped":2}`
  （跳过项 = 文本内重复 1 + 过短「好。」1），切分保留句末标点 ✅；AI 生成（机场出行，t1=3/t2=3/t3=2）
  返回 `{"generated":8,"skipped":0,"requested":8}`，含分阶 zh_text + ref_en，耗时约 78s ✅。
- **C 端接口 curl**（`notelab_c_session`）：`GET /today` 返回 group/date/tiers/sentences（submission 初始 null）；
  `POST /submit` 准确译文 → `{"accurate":true,"score":100,"errors":[]}`；错误译文 `He buy a book yesterday.` →
  `{"accurate":false,"score":60,"corrected":"He bought a book yesterday.","errors":[{"type":"时态","original":"buy","suggestion":"bought","note":"…"}]}` ✅；
  `GET /today` 二次拉取正确回填 submission（含 errors 数组与 updated_at）✅；`GET /history?date=` 正常、非法日期 400 ✅。
- **去重覆盖实测**：同一句（sentence_id=13）连续提交 3 次，`SELECT * FROM en_tr_submissions` 仅 **1 行**（id=2），
  `en_text/accurate/score/corrected/explanation/errors_json` 全部为最后一次结果，`created_at` 不变、`updated_at` 刷新 ✅。
- **优雅降级**：无激活组时 submit → `400 {"error":"今日暂无练习内容"}`；句子不属于今日 → `400 {"error":"该句子不属于今日练习"}`；
  空译文 → 400；缺 sentence_id → 422；未登录 → 401；非超管 B 端账号 → `403 {"error":"无「翻译句子库」页面权限"}` ✅（无 500 冒泡）。
- **经 nginx（:80）全链路**：`/api/translate/today`、`/api/translate/submit`、`/api/translate/history`、
  `/api/admin/translate/groups`、`/admin/translate`（B 端页 200）、`/games/translate`（C 端页 200）全部正常 ✅。
- 前端构建：`cd /root/notelab-b && npm run build` ✅（路由表含 `/translate`）→ `pm2 restart notelab-b` →
  `curl -o /dev/null -w %{http_code} http://127.0.0.1:3020/admin/translate` = **200**（经 nginx `/admin/translate` 亦 200）；
  `cd /root/notelab-c && npm run build` ✅（路由表含 `/translate`）→ `pm2 restart notelab-c` →
  `curl -o /dev/null -w %{http_code} http://127.0.0.1:3010/games/translate` = **200**
  （C 端 `basePath=/games`，故对外为 `/games/translate`；裸 `/translate` 属 basePath 外，404 符合既有 `/trpg` 同款行为）。
- 收尾：验收用的 4 组 / 16 句 / 3 条提交已删除归零（先 `mysqldump` 备份到 `data/backup/`），生产库无残留测试数据。

### 下一步（可选，未做）
- 0 点激活依赖服务在线；若需停机维护后补跑，可在 B 端点「立即激活今日」（同一幂等逻辑）。
- C 端练习统计（连续打卡 / 平均分）与 B 端答题情况看板尚未做，需求未提出。

## 2026-09-25 · 补齐 `/c-users` 菜单节点与 3 条缺失的页面路由

### 问题
B 端 `/admin/c-users`（C 端用户管理）**不在左侧菜单里**，只能从 `/perm` 页的一张 Card 手工跳转。

根因：菜单显示的唯一起点是硬编码常量 `model/MenuTree.java` 的 `MENUS`（不来自页面目录、不来自数据库，`/ui` 界面配置只能覆盖**已有 key** 的 name/icon）；能否分配给角色则由另一份常量 `model/PageRoutes.java` 的 `PAGE_ROUTES` 决定（启动时 upsert 成 `page:*` 进 `perm_routes`）。`/c-users` **两处都没有登记**，所以菜单不显示（任何角色都看不到），且 `page:/c-users` 从未进 `perm_routes`——连「角色组管理」的「📦 未挂菜单的页面」分组都进不去，无法分配给任何角色。

顺带发现两处同类偏差：`/docs`（文档编辑）、`/user/invites`（邀请码）**只有菜单节点、缺页面路由**。超管因 `allowed==null` 不过滤而可见，普通角色却因 `page:/docs` 不在 `perm_routes` 里而永久看不到。

### 改动（提交 `1934629`）
- `model/MenuTree.java`：`g_users` 组追加 `menu("c-users", "C端用户管理", "🙋", "/c-users", true)`。
- `model/PageRoutes.java`：补齐 `/c-users`、`/docs`、`/user/invites` 三条页面路由。

### 验收（服务器实测）
- 构建：`cd /root/notelab-java && git pull --ff-only && /usr/bin/mvn -B -DskipTests -q package` ✅（jar 重新生成 11:51:29，46.5 MB）→ `pm2 restart notelab-java` → `online`。
- 探活：`curl http://127.0.0.1:8001/api/menu` = **401** ✅；经 nginx `http://127.0.0.1/api/menu` 亦 **401** ✅；`/api/c-admin/groups` = **401** ✅（未登录即正常）。
- 路由登记：重启后 `perm_routes` 新增三行 ✅
  | code | path | name |
  |---|---|---|
  | `page:/c-users` | `/c-users` | C端用户管理 |
  | `page:/docs` | `/docs` | 文档编辑 |
  | `page:/user/invites` | `/user/invites` | 邀请码 |
- 影响面：只增菜单节点与权限码，无接口行为、无数据变更。

### 待人工确认 / 未做
- **普通角色尚未授权**：`perm_role_routes` 里 `user` 角色当前只有 `page:/`、`page:/trpg/gen` 两条，**不会**自动获得新页面（`PermService` 的普通角色默认权限仅在 `roleRouteCodes(ROLE_USER)` 为空时写入一次）。需在 B 端 `/user/roles` 勾选，或执行
  `INSERT IGNORE INTO perm_role_routes (role_code,route_code) VALUES ('user','page:/c-users');`（回滚：`DELETE FROM perm_role_routes WHERE role_code='user' AND route_code='page:/c-users';`）。
- **超管可见性**待用户在 `/admin` 页面刷新后目视确认（超管 `allowed==null` 不过滤，按逻辑必然出现）。
- ⚠️ **文档纠错**：`AGENTS.md` 原「构建与发布」里的探活命令 `curl -i http://127.0.0.1:8001/api/health` **是错的**——本服务**没有 `/api/health`** 端点（`src/` 全量检索零命中），请求只会返回 `{"detail":"Not Found"}`，易被误判为服务未启动。已改为 `curl -s -o /dev/null -w '%{http_code}\n' http://127.0.0.1:8001/api/menu`（401 即正常），与 `ops/daily-iteration/daily-check.py` 的探法一致（该脚本本就用 `/api/menu` + 接受 200/401/403，未受影响）。

## 2026-09-25 · 新增批量设置账户用户组接口 `POST /api/perm/users/batch-role`

### 背景
B 端「用户组 → 路由菜单」的绑定此前已通（角色组分配路由 → 成员菜单即时生效 → 页面守卫按同一份授权拦直接敲 URL），但**把账户放进组只能一个一个改**：`POST /api/perm/users/{id}/role` 是单账户接口，账户管理页也只有行内单选下拉。批量授权是日常动作，缺入口就只能靠人重复点。

### 改动（提交 `4711aaf`）
- `controller/PermController.java`：新增 `POST /api/perm/users/batch-role`（仅超管），body `{ids:[], role}`，把一批账户的 `role` 直接设为目标角色组。
- `dao/UserDao.java`：新增 `setUsersRole(ids, role)`（一条 `UPDATE ... WHERE id IN`）与 `listUsersByIds(ids)`（一次查完核对存在性与当前角色，避免 N+1）。

### 语义与守护（都在服务端，不依赖前端）
- **语义**：`users.role` 是单值、一个账户只属于一个用户组，所以这是「**改属**」而非「追加」，与单人接口一致。
- 目标角色组必须已存在（防脏 `role` 值写进 `users` 表造成悬空账户）；
- 单批上限 200；不存在的 id 剔除后返回实际生效数量（前端已删账户时仍可提交）；
- **超管归零保护**：按「**本次降级了几个超管**」计算，若剩余超管为 0 则整批拒绝。这里不能照抄单人接口的 `countSuperAdmins() <= 1`——单人接口只降一个所以够用，批量场景下「一次把仅剩的 2 个超管都改走」会被漏判。

### 验收（服务器实测）
- 编译预检：先 scp 两个文件到服务器 `mvn -B -DskipTests -q package` → **MVN_EXIT=0**，随后 `git checkout --` 还原工作区（避免推编译不过的提交）。
- 部署：`git pull --ff-only` → `mvn package` → `pm2 restart notelab-java` → `online`。
- **挂载验证（401 vs 404 有区分度）**：`POST /api/perm/users/batch-role` = **401**（路由存在、需鉴权）；对照 `POST /api/perm/definitely-not-here` = **404**。
- **权限码自动登记**：重启后 `perm_routes` 出现 `api:/api/perm/users/batch-role`，`method=POST`，`kind=api` ✅（证明 PermService 启动时采集到了新端点）。

### 边界
`api:*` 权限码**只登记、不强制校验**——接口实际防护仍靠各 Controller 自己的登录/超管判断，勾掉某个 `api:*` 不会让接口拒绝访问。本次新接口自身做了 `isSuperAdmin` 校验，故不依赖该机制。

## 2026-10-16 · 博客文章补齐生命周期接口（P1：机制收敛到 service + 编辑/上下线/删除/干跑）

### 背景
「博客管理」原来只能**新建**文章：存量 202 篇在后台打不开、改不了、下线不了；草稿在 prod 构建里被
`data.draft !== true` 过滤，等于没有预览途径；`GET /api/blog/list` 还有 `items.size() >= 200` 的硬截断，
而仓里已经 202 篇 —— 「最近文章」永远少两篇。更根上的问题是 frontmatter 解析、slug 规则、去重、建文件
全塞在 controller 里，「预检会写成什么」与「真正写下去什么」没法共用一份实现
（练习实践 `PracticeController.buildPlan` 已经吃过这个亏：**预检与真发必须共用同一个构建函数**）。

### 改动（提交 `5f7a294`）
- 新增 `service/BlogArticleService`：文章机制的唯一收敛点 —— frontmatter 解析与**行内改写**、slug 规则与
  去重、校验（`plan()`）、`apply()` / `setDraft()` / `delete()`、读-改-写串行化（`WRITE_LOCK`：
  `BlogRepoService` 的锁只保护单条 git 命令，保护不了「读文件 → 改 → 写回」整段）、
  元信息 5 分钟缓存 + **写后失效**（不清缓存后台刚改完列表还是旧的）。
- `controller/BlogContentController` 退化为纯 HTTP 层（鉴权 / 解析 / 响应 / 记改动日志），新增：
  `POST /plan`（干跑）、`PUT /articles/{slug}`（更新，可改名）、`POST /articles/{slug}/draft`（上下线）、
  `DELETE /articles/{slug}`（仅限草稿）、`GET /options`（分类 / 标签候选取自仓内现状）；
  详情 `GET /articles/{slug}` 追加 `body` 与原文 `markdown`；`GET /list` 上限 200 → 5000。
- 三条刻意的语义：① 更新走**行内改写**，保留 `image` / `lang` / `updated` 等本类不管理的键（重建 frontmatter
  会把它们静默抹掉）；② `published` 更新时**默认保持原值**（改一次正文就把文章顶回时间线是不对的），
  要改日期必须显式传；③ 新建时**显式指定的 slug 撞名 = 报错**，只有「slug 由标题推导出来」才自动加 `-1`
  —— 静默换名会让人以为发成功了、其实 URL 不是他要的。

### 验收（服务器实测 + 真打生产 HTTP）
- `mvn -B -DskipTests -q package` 通过 → `pm2 restart notelab-java` → 探活 `/api/menu` = **401** ✅
- `.sync/verify-blog-admin-p1.js`（会话由服务器侧 `gen-cookie.mjs 18` 签发；**46 条断言全绿**）：
  - 干跑：缺标题 → `ready=false` + 「标题不能为空」；显式撞已存在 slug → 拒绝；更新不存在的文章 → 拒绝；
    更新既有文章的干跑 `published` 与原文一致（2026-10-03 → 2026-10-03）。
  - 读接口：`/list` 条目 **202 ≥ 202**（截断修复）；`/articles` total=202 且与 items 长度一致；
    详情回 4271 字符原文 markdown、body 已剥 frontmatter、tags 解析成数组；
    `/options` 分类候选 17 个 / 标签候选 40 个（前者含 `notelab`）。
  - 权限：`/articles`、`/options`、`/plan`、`/content`、`DELETE` 未登录一律 **401**（不是 403/200）。
  - 写入路径（探针 `zz-p1-probe-1792153271129`）：建草稿 → 更新（标题/正文/标签数组落盘、published 未被刷、
    frontmatter 仍 `draft: true`）→ 发布 → **已发布直接删 = 409** → 下线 → 删除 → 再读 404；
    `blog_article_log` 里 `create/update/publish/unpublish` 四种动作齐全。
- 清理：探针文件已从博客仓删除（`c3bc9e6`，posts 复位 202 篇）；探针的 5 条改动记录已清理
  （留底 `/root/scratch/20261016-tmp-blog_article_log-backup.sql`）。
  ⚠️ 探针的 5 个 commit 留在博客仓**公开历史**里（与仓内既有 `solutions: add …-e2e-probe` 惯例一致，撤不掉）。
- CI 队列无副作用：验收期间触发的运行里只有 `6d207c1`（工作流改动）在跑、`c3bc9e6`（删探针）在排队，
  中间态被 GitHub 按 concurrency 规则自动取消 —— 探针没有可能真的上线。
- 顺带修好：`.sync/gen-cookie.mjs` 的 env 候选路径过期（`/root/notelab-java/.env` → 2026-10-01 仓搬家后的
  `/root/Notelab/notelab-java/.env`），此前一律输出 `NO_SECRET_KEY_FOUND`；`gen-cookie18.mjs` 收敛成它的别名。

### 边界
- 前端仍是老样子：`blog-gen` 只能新建、`blog-articles` 只读 —— 编辑 / 上下线 / 删除的 UI 是 **P3**。
- 发布**还不是**「点一下就上线」：admin 侧要等后台触发的服务器本地构建（**P2**，实测构建 80 秒）。

## 2026-10-16 · 博客部署闭环（P2：后台触发服务器本地构建）

### 背景
博客是静态站，文章改完必须重新构建才会上线。原来只有两条路：① 等 GitHub Actions —— 逐步骤实测
`Upload dist to server` 要 **11.5–24.9 分钟**，而且对当时的 HEAD 是**失败**的；② 人上服务器手跑
`ops/deploy-ssr.sh`（线上当时就是这么发的）。后台点完发布之后既没有部署动作，也没有任何「上线了没有」的反馈。

### 改动（提交 `9d95f16` + 四处修正 `1b814cf` / `605cc47` / `3ddf340` / `22ea4b5`）
- 新表 `blog_deploy_job`（`DbSchema`，纯 `CREATE TABLE IF NOT EXISTS`）+ `dao/BlogDeployDao`
  （含 `abortStaleJobs`：JVM 重启会让 `running` 永远停住，不清的话活跃任务数恒 > 0，
  之后任何部署都会被当成并发部署挡掉 —— 照 `TrpgDao.abortStaleTrpgGenTasks` 的先例挂在 `Bootstrap`）。
- `service/BlogDeployService`：单线程 + 有界队列（容量 2）、`nice -n 19`、独立线程读流、可配超时
  （`BLOG_DEPLOY_TIMEOUT_SEC` 默认 600s）、输出尾部与退出码落库、成功后 `curl --resolve` 探活。
- `BlogRepoService`：新增 `headCommit()`（部署任务记录触发时的版本）与 `exclusive(Supplier)`
  （**构建也要占仓库锁**，见下面第 3 条踩坑）。
- 接口：`POST /api/blog/deploy`（手动/重试，body 可选 `{slug}` 指定探活目标）、
  `GET /api/blog/deploy/{id}`、`GET /api/blog/deploy/latest`、`GET /api/blog/deploy`（最近 20 条）。
- 自动部署：**会影响线上**的写入（发布 / 更新已发布文章 / 上下线）成功后自动排一次构建
  （`BLOG_AUTO_DEPLOY=0` 可关）；**草稿的保存与草稿的删除不构建** —— 读者看不到的变化不值得占机器 70 秒。

### 验收（服务器实测 + 真打生产 HTTP）
- `.sync/verify-blog-deploy-p2.js` **40 条断言全绿**（耗时约 4 分钟，含 3 次真实构建）：
  - 手动触发 → 轮询 → `success`，**构建 69–75 秒**（与 P0 实测的 80 秒一致）、`probe_code=200`、
    输出尾部 8000 字符落库、`headCommit` 与触发时一致；
  - **并发挡板**：构建中再触发 → **429**「已经有一个部署在跑」；
  - **发布探针文章 → 构建完成后该 URL 真的 200**（`verify_path` = `/blog/posts/<slug>/`）；
  - **构建期间写入 → 409**；草稿保存/删除 **skipped**（不构建）；探针自清理（再读 404）；
  - 未登录的三个部署接口一律 401，`/deploy/999999` → 404。
- 上线前实测：`mvn -B -DskipTests -q package` ✅ → `pm2 restart` → `/api/menu` 401 ✅。

### 三条真实踩坑（都值得记，避免后人重犯）
1. **JVM 直连自己的域名会 `ConnectException`** —— 服务器把域名解析出 IPv6 而那条路由不通；
   curl 有 Happy Eyeballs 会回落 IPv4，Java 的 `HttpClient` 不会。
   → 探活改走 `curl --resolve haolo.cloud:443:127.0.0.1`，与 ops 脚本、`nginx-blog-ssr.sh` **同一口径**。
   （另注：`HttpClient` 到 Java 21 才 implements `AutoCloseable`，本仓 Java 17 不能写 `try (HttpClient ...)`。）
2. **域名拼错**：常量写成了 `haola.cloud`（正确 `haolo.cloud`）。`--resolve` 映射的是正确拼写，
   两者不一致 → 映射不生效 → curl 回落 DNS → 报 `Could not resolve host: haola.cloud`。
   为此白跑了两次诊断（先怀疑 IPv6、再怀疑代理变量）。**教训：报到脸上的主机名要逐字读。**
   现在探活的失败原因会连同 curl 原文压成一行落进 `log_tail` 的 `[探活细节]`（这正是它把问题说清的地方）。
3. **构建与写入并发会互相踩**：部署脚本 `git pull` 与 java 在同一份 clone 上 commit/push 撞车 →
   `fatal: Cannot fast-forward to multiple branches`，脚本退出 **128**、整次部署白失败，
   **而写入本身是成功的**（「一半成功」最难排查）；失败还让挡板误判空闲、紧接着又排了一次构建。
   → ① 部署脚本整段跑在 `BlogRepoService.exclusive` 里；② 部署进行中所有写入快速失败 **409**
   （挂锁等一分钟对前端更糟）；③ 验证脚本加 `waitIdle` 适配。

### 边界与残留
- 部署进行中（约 1 分钟）后台**改不了文章**（409）—— 这是刻意互斥，不是 bug；P3 的界面会显示构建进度。
- `blog_deploy_job` 里留下了本次验收的若干条记录（含 3 条失败：探活 null / probe 0 / exit 128）——
  那是真实的部署历史与排查线索，刻意保留，未清空。
- CI 那条路**当时**仍会把 runner 产物复制到服务器，风险是「用一个更旧的提交覆盖线上」——
  当天晚些时候真的发生了（见下节），已改掉。

## 2026-10-16 · 草稿预览（P3a：正文交给博客自己的渲染管线）

### 背景与决策
用户要求「预览界面要和线上博客文章页一致」。线上正文是一条**构建期管线**（expressive-code 代码高亮 /
KaTeX / admonition 提示块 / 标题锚点 / 阅读时长），后台再怎么配都是另一套库 —— 所以预览必须由**博客侧**渲染。
博客仓早有 `src/utils/runtime-markdown.ts`（把同一套插件在运行时原样再跑一遍，练习解答页在用），
于是只差最后一环：那份**还没落盘的草稿**放哪。

### 改动（提交 `49107b0`；博客仓 `6b8c33a`）
- 新增 `service/BlogPreviewService`：内存短时存储（**128 位随机 token**、**30 分钟 TTL**、条数上限 200，
  超出先清过期再清最旧）。刻意**不复用** `BlogArticleService.plan()` —— 那是「要写进仓库」的计划，
  会因为标题为空 / slug 撞名直接 blocker，而预览恰恰要能看半成品。
- 接口：`POST /api/blog/preview`（超管：存草稿，返回可嵌 iframe 的地址）+
  `GET /api/blog/preview/{token}`（**匿名**：博客 SSR 去取）。`PermGuard.PUBLIC_PREFIXES` 加
  `/api/blog/preview` —— 必须在注释里写明安全边界：SSR 没有 B 端会话，授权手段只剩不可猜的 token；
  POST 那侧在 Controller 里自带登录判断。
- 博客仓：`src/pages/preview/[token].astro`（`prerender=false`，取草稿 → `renderMarkdown` +
  `expressiveCodeAssets` → 与 `src/pages/posts/[...slug].astro` 同一套布局：字数/阅读时长/朗读按钮/
  标题/`PostMetadata`/正文/license；`noindex`）+ `src/utils/notelab-preview-api.ts`。
  与线上**刻意不同**的四处（都写在文件头）：卡片外多一个「预览」徽标、无上下篇、无浏览数、无封面图。
- `ops/nginx-blog-ssr.sh` 改成**逐个前缀**判断（原来一看 solutions 在就 exit 0，加第二个前缀永远不生效），
  现在同时保证 `/blog/solutions` 与 `/blog/preview` 反代到本机 3012；验证段加了
  「用不存在的 token 探预览路由」——⚠️ 注意：内容不存在时 Astro 会用**默认 404 页**盖掉页面自己渲染的
  404 卡片（solutions 与 preview 都一样），所以判据只能是「404 + Astro 的 404 页特征」，
  不能 grep 页面里的自定义文案。

### 验收（真打生产）
- `.sync/verify-blog-preview-api.js` **18 条全绿**：token 形状/URL/TTL、匿名读、404、AI 那条路
  （从整篇 Markdown 的 frontmatter 取字段并剥掉 frontmatter）、半成品也能预览。
- `.sync/verify-blog-preview-page.js` **24 条全绿**：预览页 200、含 `#post-container`/`card-base`/
  `onload-animation`/noindex/预览徽标；正文由 expressive-code（样式内联）+ admonition + KaTeX +
  标题锚点渲染；**与线上真实文章页逐项比对同类特征**（5 项两边都有）；刻意不同的两处确实没有。

### 真实事故：CI 把服务器构建回退了（同日，已修）
预览页上线后 404，且真 token 也 404。证据链：`/root/blog-src/dist/server` 的 manifest 里路径是
`/home/runner/work/blog/blog/...`（runner 上构建的），而 `dist/server/pages/*` 的 mtime 晚于我本地构建
—— 即**一次 CI 发布把产物覆盖成了更早提交的版本**。根因：CI 上传要排队 11–25 分钟，
「这一次的产物」可能来自十来分钟前的提交；复制过去就是回退线上，顺带盖掉后台刚发布的文章。
**修法**：`deploy.yml` 删掉 scp + 复制产物两步（runner 只保留「能不能构建」的校验），
发布改为 ssh 执行 `ops/deploy-ssr.sh`（先 pull 到最新 origin/main 再构建，与后台同一条路）；
`deploy-ssr.sh` 加 flock（`/var/lock/blog-deploy.lock`）把多个触发者排成一队 ——
⚠️ 那把锁保护**服务器产物**，`BlogRepoService.LOCK` 保护**仓库**，两件事都要有。

### 边界
- 预览是**未发布内容**：谁拿到 URL 谁就能看（token 只出现在后台界面里）；30 分钟后自动失效。
- 内存存储随 JVM 重启清空：那是刻意的（刷新一次编辑器就重新 POST 一份），代价是重启后旧预览链接失效。

## 2026-10-16 · B 端博客三页收口（P3b：编辑器 / 部署状态页 / 列表行操作 + 常量登记）

### 背景
P1（生命周期接口）、P2（部署闭环）、P3a（预览链路）的能力都在后端，界面还停在「只能新建、列表只读」。
用户定的三条落地口径：**新建=编辑同页**、**预览必须与线上文章页一致**、**部署状态单开一页**。

### 改动
- **Java（提交 `361c9dd`）**：新增页面 `/blog-deploy` 的**四处常量**同轮补齐 ——
  `MenuTree.g_blog` 加「部署状态」🚀、`PageRoutes` 加 `/blog-deploy`、
  `PermGuard.SUPER_ONLY_PAGES` 加它（能触发一次线上构建＝能改线上内容）、
  `RouteGroups` 把 `/blog-deploy` 归到 `blog` 模块（与另两页共用一套 `/api/blog` 接口）。
  ⚠️ 少改一处分别表现为「谁都看不见」（只加 PageRoutes）或「超管能看普通角色看不见」（只加 MenuTree）。
- **notelab-b（提交 `a0164a9` + `d37971b`）**：
  - `/blog-gen` 重写为**唯一编辑器**：`?slug=` 决定新建还是编辑；干跑检查（与真写共用同一份
    `plan()`，所以弹窗里的 URL/阻塞项就是真写会遇到的）；存草稿 / 发布（二次确认并说明会触发约 1 分钟构建）；
    AI 起草（生成结果**填进同一套字段**，不另存一份「AI 结果」）；预览（`POST /api/blog/preview` 拿 token →
    iframe 嵌 `/blog/preview/<token>/`）；写入响应的 `deploy` 字段如实显示「已排队 #id / 草稿不构建 / 被拒原因」。
  - 新增 `/blog-deploy`：最近一次 + 配置（脚本路径 / 自动部署开关 / 仓里 HEAD 与已部署 commit 的差异提示）
    + 历史 20 条 + 日志抽屉（失败原因不用登服务器）；有构建时 5 秒轮询、空闲 20 秒。
  - `/blog-articles` 补行操作：编辑（跳编辑器）、上线 / 下线、重新部署、删除（仅草稿 + 二次确认）。

### 验收（真打生产）
- `.sync/verify-blog-admin-ui-p3.js` **16 条全绿**：`/api/menu` 里菜单节点与 `pages` 都有 `/blog-deploy`
  （两处常量都生效）、三个页面都能被服务出来、数据接口仍未登录 401、编辑器依赖的 `plan`/`preview` 在线上可用。
- **浏览器级验收** `.sync/shot-blog-p3b.js`（系统 Chrome + CDP，共用 `.agent/tmp/cdp-profile`，
  带登录态）：打开部署状态页读到「立即部署/最近一次」、打开编辑器读到文章已加载、
  **点「预览」后 iframe 真的指向 `/blog/preview/<32位token>/`**、列表页有「编辑/部署」行按钮；
  四张截图落 `.agent/tmp/shots/20261016-shot-blog-*.png`。
  截图证据：预览弹窗里是**博客真实页面**（导航栏 / 预览徽标 / 1739 字 9 分钟 阅读按钮 / 标题色条 /
  日期+分类+标签 / NOTE 提示块 / 正文表格 / 右侧分类栏），部署状态页显示最近一次成功（66.1 秒、探活 200、
  触发 admin「发布后自动」）与历史里那条 exit 128 的失败（5.7 秒）。
- 本地 `npx tsc --noEmit` exit 0 + `npm run build` 52/52 页面预渲染（含三个博客页）。

### 边界
- 编辑器里有两个预览：编辑区右侧是 `MdEditor` 自带的 marked 快速预览（看结构够用），
  上方「预览」才是博客侧渲染出来的**一致观感** —— 页面上已写明，免得以为其中一个坏了。
- 界面未做自动化交互测试（除上述截图脚本）；P3b 之后仍是「发布 → 等约 1 分钟 → 上线」，
  进度看 `/blog-deploy`。

## 2026-10-16 · 澄清「文章起草 vs 博客文章生成」并统一预览口径

### 背景（用户提问驱动）
用户问「文章起草和博客文章生成的功能是不是重复了」。核对结论：**产物不重复**，但**命名与位置**确实让人误解，
而且预览口径不一致又加重了这种观感：

| | 文章起草（`/blog-gen`） | 练习解答（原「博客文章生成」，`/practice`） |
|---|---|---|
| 产物 | posts：路线文章 / 笔记（202 篇） | solutions：练习题解 |
| 真相源 | 博客仓 `src/content/posts/*.md`（**git**） | MySQL `practice_record`（**数据库**） |
| 发布方式 | commit+push → 服务器构建（实测 66–70 秒） | 打公开名 + 标发布态，**运行时读接口，秒级**；2026-10-15 起不写仓库 |
| 线上地址 | `/blog/posts/<slug>/` | `/blog/solutions/<slug>/` |
| 内容流 | 进首页 / 归档 / RSS / 搜索 | **不进**（那几个页面只 `getCollection("posts")`） |
| 一条记录 | 一篇文章 | 一道题（module / 篇章号 / 题号 / 难度 / relatedPost + 插图） |

**不改**的是「真合并」：两者真相源与发布时延不同，硬合并等于推翻其中一条的发布模型。

### 改动（Java `c05a639`；博客仓 `e8c57ff`；notelab-b `bb40201`）
1. **改名 + 独立成组**：菜单「博客文章生成」→ **「练习解答」**，从「博客管理」挪出、独立成顶层分组
   `g_solutions`（叶子「解答记录」）；`PageRoutes` 标签由「博客·**博客**文章生成」改为「练习解答·解答记录」
   （顺带修掉那个"博客"重复两遍的写法）；`ApiModules` → 「练习解答接口」；`PermGuard` 注释同步；
   B 端两处页面标题与文件头注释同步。
   ⚠️ **只改显示名与菜单归属**：菜单 key 与页面 path（`/practice`）都没动，所以权限码 `page:/practice`
   不变 —— 历史角色授权与 `/practice?id=N` 二级页书签都不受影响。
2. **预览口径对齐**：`BlogPreviewService` 增加 `kind`（post/solution）与 `difficulty`/`relatedPost`，
   新增 `putSolution(...)`；`PracticeController` 新增 `POST /records/{id}/blog-preview` ——
   走**同一个 `buildPlan`** 拿 difficulty / relatedPost / 正文再存预览，所以预览的就是发布计划
   （不让浏览器自己拼一份，避免「预览一个样、发布另一个样」）。
   博客仓新增 `/blog/solutions/preview/<token>/`（复用 `runtime-markdown` 与解答页布局：难度徽章 /
   返回原题 / 字数行）；两条预览路由各认自己的 `kind`，跨类型 404。
   ⚠️ nginx 不必改：`^~ /blog/solutions` 已经覆盖这个子路径。

### 验收（真打生产）
- `.sync/verify-blog-solutions-preview.js` **22 条全绿**：菜单里出现「练习解答」分组且
  `/practice` 挂在它下面、「博客管理」里已无 `/practice`（仍保留 `/blog-deploy`）、`pages` 仍有 `/practice`；
  未登录 401；`POST blog-preview` 返回 `/blog/solutions/preview/<32hex>/`；预览页 200 且含难度徽章 /
  返回原题 / runtime-markdown 渲染 / noindex；**解答 token 走文章预览路由 → 404**。
- 浏览器级 `.sync/shot-practice-preview.js`：点「博客预览」后 iframe 指向
  `/blog/solutions/preview/<token>/`，弹窗里是真实解答页（截图
  `.agent/tmp/shots/20261016-shot-practice-preview.png`）；侧边栏分组实读为
  `… | 📖博客管理 | 🏋️练习解答`。
  ⚠️ 该脚本第一版用 `innerText` 判侧边栏文本，连「博客管理」都判成 false —— 换成 `textContent` 才对
  （`innerText` 受可见性/滚动容器影响，别用它做这类断言）。
- 本地 `npx tsc --noEmit` exit 0；`notelab-b` 构建通过。

### 边界
- 解答的预览读的是**库里已保存**的内容（与文章预览提交编辑器当前内容不同）：有未保存改动时页面会提示。
- 预览里的插图走 B 端受登录保护的 `/api/practice/images/{id}` —— iframe 与后台同源会带上会话，
  所以未发布的图也能显示；公开解答页走的是另一条匿名出口。

## 2026-10-16 · 题解并入站内搜索（方案②：不动发布模型，额外维护索引）

### 背景（用户提问驱动）
「文章起草 vs 练习解答」澄清之后暴露一个真实取舍：解答页是**运行时渲染**（`prerender=false`），
构建产物 `dist/client` 里没有它们，而 pagefind 只索引构建产物 → **题解搜不到**
（可靠证据：构建日志 `Indexed 203 pages` = 只有静态页；顺带纠正一条错误判据：`grep 索引目录里的 slug`
永远零命中，因为 pagefind 索引是压缩编码的 —— 我一开始用它当证据，差点把后来的成功判成失败）。

用户选定**方案②**：保留「秒级发布」，额外跑一次索引生成（而不是把题解改回构建期渲染）。

### 改动（博客仓 `530ef7a`+`f434319`；Java `cd51247`；notelab-b `9b0c626`）
1. **`ops/reindex-search.sh`（新）**：取公开的已发布解答清单 → `cp -al` 造站点副本（硬链接，秒级）
   → 抓每篇解答的 SSR HTML 进副本 → `pagefind --site <副本> --output-subdir pagefind-new`
   → **原子 rename** 换入 `/var/www/blog/pagefind`。三条硬约束写在脚本头：
   ① 抓来的 HTML **绝不能进 `dist/client`**（静态文件会盖住 SSR 路由，秒级生效就没了）；
   ② 与部署脚本共用同一把 flock（构建重写 dist/client，索引读它 —— 不能并发）；
   ③ `REINDEX_LOCK=0` 供部署脚本内嵌调用（同锁嵌套会死锁）。
2. **`deploy-ssr.sh` 末尾补跑它**：`npm run build` 里的 pagefind 每次都会把题解从索引抹掉，
   所以「索引的完整形态 = 静态页 + 这一步」；刻意不 fail-fast（索引失败不影响站点）。
3. **任务分两类**：`blog_deploy_job.job_kind`（`deploy` / `reindex`，ALTER + `hasColumn` 守护）；
   `BlogDeployService` 拆出 `deployScript()` / `reindexScript()` 与 `runDeploy()` / `runReindex()`（共用收尾），
   新增 `triggerReindex()`：已有索引任务在跑/排队就**跳过**（它执行时才取最新清单，天然覆盖期间变化）。
   `PracticeController` 的发布与下线各入队一次（best-effort，结果以 `search` 字段回前端）。
   ⚠️「部署期间不许改文章」的判据改成 `countActiveDeploys()`：索引任务几秒钟结束，不该挡住编辑。
   ⚠️ reindex **不占仓库锁**（不碰 git），与构建的互斥由脚本自身 flock 保证。
4. **B 端**：`/blog-deploy` 历史加「类型」列（部署 / 搜索索引）并修掉「非 manual 即发布」这个会导致
   reindex 被显示成「发布」的二分；发布弹窗在 `search.ok=false` 时显示一行说明。

### 验收（真打生产）
- **功能级（唯一算数的证据）**：站内搜索「两数之和」→ 结果第 1 条是
  `/blog/solutions/algo-01-ex01-two-sum-ii/`（另有 `/blog/solutions/algo-01-ex06-three-sum/`），
  截图 `.agent/tmp/shots/20261016-shot-blog-search.png`（`.sync/shot-blog-search.js` 顺带断言结果里
  必须出现 `/solutions/` 链接）。
- **索引元数据**：`/blog/pagefind/pagefind-entry.json` → `page_count: 209`（静态带标记 203 + 已发布解答 6）。
- `.sync/verify-blog-search-reindex.js` **14 条全绿**：`job_kind` 生效；发布 → `search.ok` + jobId；
  紧接着再发布 → `skipped`；任务跑完 `success`/`probe=200`，日志尾部含
  `索引页数=209（静态带标记 203 + 解答 6 = 期望 ≥ 209）` 与「已换入」；下线 → 重新发布，
  且结束时解答页仍在线上（200）。
- 脚本自检**不能用 grep 索引目录**（见上），已改成页数判据并把这条教训写进脚本注释。
- 索引任务实测 **4.4–4.8 秒**（`/blog-deploy` 历史可见），不打断读者的秒级发布体验。

### 边界
- 索引重建**不删任何内容**：它读「当前已发布清单」，所以下线一篇解答后跑一次，索引里自然不含它。
- 新增一篇解答后，从「发布成功」到「搜得到」有几秒延迟（排队 + 抓页 + 建索引），页面本身仍是即时可见。
- 搜索索引是**覆盖式**的：万一 reindex 脚本坏了，下次站点构建会把索引恢复到「静态页」状态
  （题解又搜不到，但搜索本身不坏）。

## 2026-10-16 · 题解并入 sitemap（同一份清单的第二个消费者）

### 背景
上一条解决了「站内搜得到」，但**搜索引擎**仍发现不了题解：sitemap 同样是构建产物
（`@astrojs/sitemap` 只枚举预渲染路由），线上 247 条 URL 里只有聚合页 `/blog/solutions/`，
单篇题解进不去 —— 只能靠文章正文里的内链被爬到。

### 改动（博客仓 `3753bde`；Java `039997a`）
- **脚本改名** `ops/reindex-search.sh` → **`ops/refresh-indexes.sh`**：它现在管**两份**衍生索引
  （pagefind 站内搜索 + sitemap），名字得跟得上；两份索引消费的是**同一份已发布清单**，
  且都必须在每次构建后补跑（构建会把两份都重置成「只有静态页」的形态）—— 合在一个脚本里才不会漂移。
- **新增第 6 步**：把已发布清单拼成带 `<!-- notelab:solutions -->` 标记的 `<url>` 块，**幂等**注入
  `/var/www/blog/sitemap-0.xml`（重复跑先删旧块再插，不会叠加）；`<lastmod>` 取 `updated` 回退
  `published`，两者都没有就不写（空的 `<lastmod>` 是无效值）。自检要求**注入条数 == 已发布条数**、
  且注入后整份 XML 仍可被 `xml.dom.minidom` 解析。
- Java：`BLOG_REINDEX_SCRIPT` 默认路径改指新脚本名；`reindexScript()`/`queueReindex()` 注释与
  发布响应的 note 文案补上 sitemap 这一路。
- **为什么不做成 SSR 的 sitemap 路由**：那要多改一处 nginx（`location = /blog/sitemap-solutions.xml`）
  且每次爬取都打一次 java+DB；而就地注入写在现有 sitemap 里，对爬虫是**一个**文件、零运行时依赖。
  代价是注入块会被构建抹掉 —— 这正好由 deploy 脚本第 6 步兜住（与 pagefind 同一套机制）。

### 验收（真打生产）
- `.sync/verify-blog-sitemap.js` **26 条全绿**：robots 指向 sitemap-index、index 引用 sitemap-0.xml；
  sitemap 是合法 XML、注入标记**恰好一对**；**已发布 6 篇 = sitemap 里 6 篇（双向包含）**、
  聚合页仍在；预览路由（`/blog/preview/`、`/blog/solutions/preview/`）**没有**混进去、无字面量 `[slug]`；
  每条解答都有合法 `<lastmod>`，抽查地址 200。
- **幂等**：连跑两次脚本 → 解答 URL 仍是 6 条、sitemap 总 URL 253（247+6）不变。
- **未发布内容结构上进不来**：`PracticeDao.markUnpublished` 会把 `published_slug` **清空**，
  而 sitemap 块只由公开清单（只出已发布）生成 —— 两道保险。
- **构建后能自愈**：完整跑一次 `ops/deploy-ssr.sh`（构建会抹掉注入块）→ 第 6 步重新注入 →
  sitemap 校验仍全绿。

### 边界
- sitemap 与搜索索引一样是**最终一致**的：题解发布后几秒内进 sitemap（排队 + 抓页 + 注入）。
- 单文件 sitemap 现在 253 条 URL，远未触及 5 万条/50MB 的分片阈值；涨到接近时再考虑分片。

## 2026-10-17 · 解答浏览数回流（白名单扩到 posts ∪ 已发布解答）

### 背景
浏览数这套体系（读者浏览器上报 → `blog_article_stat` → 后台「文章记录」）对文章是完整的，
但**解答这条链是断的**：`POST /api/blog/public/view` 传题解 slug 直接 404「没有这篇文章」
—— 白名单只扫博客仓 `src/content/posts`，解答的 slug（`practice_record.published_slug`）不在里面；
解答页也没有 `ViewCount` 组件，后台解答列表更没有浏览列。⇒「读者读了哪道题」永远回不到后台。

### 改动（Java `8a694d0`；notelab-b `34534de`；博客 `5f713d7`）
1. 新增 `service/BlogViewWhitelist`：白名单 = posts（仓内文件名）∪ 已发布解答
   （`published_slug <> ''`，与公开接口同一判据）。两份各自 5 分钟缓存、读失败沿用旧缓存
   （清空 = 所有上报判非法 = 整站计数停摆），失败后 30 秒重试。
   **发布/下线后主动 `invalidateSolutions()`** —— 发布是秒级动作，不失效的话刚发的题解
   前 5 分钟的阅读会进不了统计。
2. `BlogStatController` 委托它；文案「没有这篇文章」→「博客上没有这篇内容」。
   三条护栏（slug 白名单 / visitorId 形状 / IP 节流）一条都没放宽。
3. `PracticeController`：`/records` 与 `/records/{id}` 批量补 `views`（按 `published_slug` 一次 `IN` 查）。
   三条刻意口径：**只给已发布补**（没地址就谈不上被读了多少）；**没有记录补 0**
   （后台要的正是「确实没人看」这个信息，与博客前端「不显示 0」刻意相反）；
   **查失败不抛**（展示性指标，数据库抖一下不该让列表 500）。
4. 博客：解答详情挂 `<ViewCount primary>`（会记一次阅读）、解答清单每条只展示不上报
   （整页合并成一次批量请求，与文章列表同一个机制）。
5. 后台：解答列表加「浏览」列（未发布显示 —）+ 详情地址行显示「N 次浏览」。

### 为什么解答能复用 blog_article_stat
键是**对外 slug** —— 那正是两者各自的 URL 身份，也是浏览器上报时手里唯一的标识。
两个后台页面各按自己的 slug 集合取数（文章记录看 posts、解答记录看 published_slug），混表不混口径。
⚠️ 下线会清 `published_slug` ⇒ 浏览数随之不可见；重新发布到同一 slug 会**接回历史计数**
（统计认 slug、不认记录 id）。这是刻意的：改个错别字重发不该把阅读量清零。

### 验收（真打生产）
- `.sync/verify-solution-views.js` **24 条全绿**：解答 slug 上报 200（改前 404）、同访客去重、
  未知 slug 仍 404、visitorId 形状 400、文章那条路未受影响；批量读；博客详情/清单的挂载点
  （清单页「带 primary 的元素 = 0」）；后台列表/详情 `views` 与公开接口一致；未登录 401。
- `.sync/shot-practice-views.js` **7 条全绿**（系统 Chrome + CDP，注 cookie）：列表表头含「浏览」
  且有一行等于公开值、详情行读到「2 次浏览」、博客页 `.vc-num` 从 `hidden` 变可见并显示数字。
  三张截图：`.agent/tmp/shots/20261017-shot-practice-views-{list,detail}.png`、`20261017-shot-blog-solution-views.png`。
- 回归：`verify-blog-sitemap.js` 26 条仍全绿；pagefind `page_count` 仍 209（构建后 refresh-indexes 正常）。

### 两条踩坑
1. **假红**：断言「清单页不该上报」时直接 grep 字面量 `data-view-primary="1"`，把 ViewCount
   **内联脚本里的选择器字符串**也数进去了（详情页因此数到 2 个）。只数标签上的属性才对
   （`/<[^>]*data-view-primary="1"[^>]*>/`）。
2. **两个仓的构建撞车**：push 博客仓会触发 CI → ssh 上服务器跑 `deploy-ssr.sh`，
   而我这边同时发起了 `notelab-b` 的 build（load 冲到 2.55，机器扛住了但很险）。
   ⇒ 发下一个仓的构建前先 `ps` 看有没有 `deploy-ssr`/`astro build` 在跑（与「部署一律串行」同一条纪律）。

### 边界
- 浏览数仍是**展示性指标**：同浏览器同 slug 只算一次，换浏览器/无痕会算新访客。
- 统计接口 `GET /views` 不校验白名单（只回数字），所以「已下线解答的历史数字」仍可被读到 —— 不构成信息泄露。

## 2026-10-18 · 后台「文档管理」成组（笔记表加 doc_type，新增 PRD 管理）

### 背景
后台的「文档编辑」与「笔记」原先塞在「工具箱」里，和压测、低代码、文生图并列 —— 三者
没有任何共同点；而新增的 PRD 管理又是一类同类内容。同时 PRD 与笔记在数据上完全同构
（Markdown 正文 + 列表 + 导出），各建一张表/各写一套 Controller 只会让功能慢慢分叉。

### 改动（Java `da246a7`；notelab-b `ebc4177`）
1. **菜单**：新增一级分组 `g_docs`「文档管理」= 文档编辑 / 笔记 / PRD 管理；
   `docs`、`notes` 从 `g_tools` 移出。菜单 key 保持不变（`/ui` 的名称覆盖按键存），
   改的是 **page path**：`/docs → /documents/editor`、`/notes → /documents/notes`、新增 `/documents/prd`。
2. **权限**：权限码是 `page:<path>`，所以这次是**刻意让 key 变化** —— 旧 `page:/docs`、
   `page:/notes` 由启动期 `pruneRoutes` 清掉，连带 `deleteOrphanRoleRoutes` 删掉角色授予。
   不存在「换了地址权限还悄悄跟着走」这种事，非超管必须重新勾。
3. **数据**：`notes` 加 `doc_type`（note | prd，默认 note），老数据自动归入笔记；
   列与索引分别用 `hasColumn` / `hasIndex` 守护（老库 `CREATE TABLE IF NOT EXISTS` 是空操作，
   只补列会永远少 `idx_notes_type`）。
4. **接口**：`NoteController` 每个入口收 `type`（缺省 note），白名单校验（非法 400）；
   读/改/删按 `(id, doc_type)` 定位，跨类型 404。新增 `model/NoteType` 收口常量与归一化。
5. **仪表盘**：笔记卡与内容趋势线改成 `WHERE doc_type='note'`，另加 PRD 卡；
   三张卡的 path 同步指向新页面。
6. **前端**：`notes/page.tsx` 抽成 `components/notes-panel.tsx`（`type` 参数化，差异只有文案/图标），
   三个页面分别是「原 docs 页（git mv）」「两行薄页」。旧地址在 next.config 里 307。

### 验收
- `.sync/verify-doc-admin.js` **40/40**：菜单结构（工具箱已无文档/笔记、g_docs 三页有序）、
  权限码（新三条在、旧两条已下线）、类型隔离（跨类型读/删 404、非法类型 400、两列表互不串）、
  P8 六份已导入、三页 200、旧地址 307、未登录 401、仪表盘三张卡 path 正确。
- `.agent/tmp/shot-doc-admin.mjs` **14/14**（系统 Chrome + CDP + 注 cookie）：六行 PRD 在表里、
  打开一篇 h2 渲染出来（Markdown 真解析）、笔记页看不到 PRD-P8、文档编辑页「导入 docx」在。
- 服务器 `npx tsc --noEmit` exit 0；`.sync/import-prds.js` 幂等（首跑 6 新建、再跑 6 更新）。
- 截图：`.agent/tmp/shots/20261018-docadmin-0{1..5}-*.png`。

### 一条口径
PRD 与笔记**同表同接口**，但 `doc_type` 是**归类**不是安全边界：接口权限是模块级的
（`/api/notes` 对应 `notes` 模块），勾了 PRD 页就连带勾上笔记接口，反之亦然。
这不是疏漏 —— B 端接口权限从来是模块级；真要按类型隔离数据，得先有按类型的接口授权，
目前没有这个需求（见 `RouteGroups.PAGE_MODULES` 的注释）。

## 2026-10-19 · 同步/发布快捷脚本（bash；本地与服务器同一个文件）

### 背景
「手改了某个仓、push 了，怎么让服务器重建对应服务」这件事每次都要现查长命令：

```bash
ssh myapp "/root/Notelab/notelab-java/ops/sync-deploy.sh notelab-b"
```

### 改动
`ops/` 下新增一组入口（**实现只有一份**，其余是转发）：

| 文件 | 作用 |
|---|---|
| `sync-notelab-java.sh` / `sync-notelab-b.sh` / `sync-notelab-c.sh` / `sync-ai-lab.sh` / `sync-all.sh` | `bash ops/sync-notelab-b.sh` 即同步该仓；开关原样透传（`--build` / `--no-build` / `--dry-run` / `-h`） |
| `sync-repo.sh` | 真正的实现：校验仓名 → **在服务器上就直接跑 `sync-deploy.sh`；在本机则 `ssh -n myapp` 让服务器跑** |
| `sync.cmd` | 唯一的 Windows 兜底入口（自己去找 Git 自带的 bash），仅当本机 `bash` 不在 PATH 时用 |

**为什么是 bash 而不是 `.cmd`/`.ps1`**：这批入口会随仓库同步到服务器（Linux），而且
"在服务器上直接跑"才是它的第二种正常用法 —— 用 bash 就做到**同一个文件两边都能跑**。
⚠️ 所以实现里**不能写死 `ssh`**：先判断能不能看到 `/root/Notelab/notelab-java/ops/sync-deploy.sh`，
看得到就直接 `exec bash` 它（在服务器上自己 ssh 自己会绕回本机或直接失败）。

> 历史（同日先做过一版，已删除）：`.cmd` + `.ps1`。被 Windows 默认执行策略拦（`PSSecurityException`），
> 于是不用 `[CmdletBinding()]`、`.ps1` 加 BOM、`.cmd` 垫 `-ExecutionPolicy Bypass` 才跑通 —— 三个坑都真实存在，
> 但那套只能在本机用、且与 bash 版是两份要同步维护的东西。改成 bash 后全部作废。

### 验收
- `bash -n` 六个脚本全部通过（0 语法错）；文件均为 **LF、无 BOM**（`write` 落地时确认过字节）。
- 本机跑 `bash ops/sync-notelab-java.sh` → ssh → 「已是最新（aa02e26），无需构建」。
- 本机跑 `ops\sync.cmd notelab-c`（走 Git Bash 兜底）→ 「已是最新（3eab27f）」。
- 开关透传：`bash ops/sync-notelab-b.sh --dry-run` → 服务器脚本收到 `--dry-run`。
- 坏仓名 → 本地拒绝，不跑 ssh（`[x] 不认识的仓：notelab-xx`）。
- 在**服务器上**跑同一批脚本 → 走"本地实现"分支，不 ssh：实测
  `ssh myapp "bash /root/.../ops/sync-notelab-java.sh"` → 「已是最新（a2f8f29）」，`file` 显示
  该脚本为 `Bourne-Again shell script … executable`、`grep -c $'\r'` = 0（LF 干净）。
- 这些文件都在 `ops/` 下，而 `sync-deploy.sh` 把 `ops/*` 算作文档变更 → 提交它们**不会**触发无谓重建。

### 顺手补的坑：`.gitattributes`（`a9e1f97`）
本机 `core.autocrlf=true`，而仓库此前**没有** `.gitattributes` —— 提交时 git 已经在提示
「LF will be replaced by CRLF」，也就是下一次检出会把工作副本里的 `.sh` 变成 CRLF，
带 CR 的 bash 脚本一跑就 `$'\r': command not found`（本机 Git Bash 与服务器都一样）。
所以加了 `.gitattributes`：`*.sh` 固定 `eol=lf`、`*.cmd`/`*.bat` 固定 `eol=crlf`（批处理的 label/goto 怕 LF-only）。
验证：`git check-attr eol` → `sync-repo.sh: lf` / `sync-deploy.sh: lf` / `sync.cmd: crlf`。

## 2026-10-20 · 大模型 provider 切到 DeepSeek + 用量账本与每日限额

### 背景
原 provider 是阿里云 token-plan 网关（\qwen3.8-max\），当天探测发现**整条链路已停**：
key#1 401 \Invalid API-key\、key#2 403 \AccessDenied.Unpurchased\（密钥有效但没买该模型），
网关只挂这一个模型（其它名字全 404）。线上 \/api/health/llm\ 报 \vailable:false\。
于是整体切到 **DeepSeek**（\pi.deepseek.com/v1\、\deepseek-flash\），并把「用量可见 + 每日限额」做出来。

### 一、切换（纯配置，代码侧本来就是 OpenAI 兼容协议）
- \.env\ 改为 \LLM_BASE_URL / LLM_MODEL / LLM_API_KEYS\（与 ai-lab 的命名对齐）；
  \AppConfig\ 新增 \llmBaseUrl/llmModel/llmKey/llmApiKeys\，取值顺序 **LLM_* → QWEN_* → 默认值**，
  旧的 \qwen*\ 全部标 @Deprecated 并委托过去（35 处调用点零改动）。
- **清掉 \/etc/environment\ 里的 \QWEN_API_KEY\**（历史遗留的阿里云死 key）。这条很关键，见下。
- ai-lab 同步切（\LLM_BASE_URL/LLM_MODEL\ + 自己的 \QWEN_API_KEY\）。

### 二、验证时挖出的两个真 bug
1. **\/api/models\ 永远 401，但对话正常**：\AppConfig.qwenKey()\ 只读单值 \QWEN_API_KEY\，
   而它还在 \/etc/environment\（进程环境变量优先级高于 \.env\），轮换却用 \.env\ 的 \QWEN_API_KEYS\
   → 「对话用对的 key、拉模型列表用死 key」。修法：单值与列表两条路径统一口径（提交 \6bdeb86\）。
2. **老会话一发送就 400**：\conversations.model\ 里 13 条 \qwen3.8-max\ + 1 条 \deepseek-v3.2\，
   而聊天页选会话时**无条件采纳会话里存的模型**。三层修：前端 \pickModel()\ + 兜底 effect（\995b5ac\）、
   数据迁移（14 条 → \deepseek-flash\/\deepseek-chat\，迁移前 mysqldump 到 \/root/backups/\）、
   建表默认值（\fcc072\）。
3. **改 .env 变量名必须先上代码**：本次曾先改 \.env\ 后改代码，服务当场回落到
   「dashscope + qwen-plus + \/root/notelab/.env\ 的死 key」（健康检查 401，\key_count=1\ 就是线索）。
   部署顺序：**先发布读新名的代码，再改 .env**。

### 三、用量账本 + 每日限额（新功能）
- 表 \llm_usage\：每次调用一行（模型 / key 掩码 / ok / HTTP 码 / prompt+completion+total tokens / 是否流式）。
  provider 只给余额、没有按天用量接口，所以限额只能自己记账自己拦。**只存 key 掩码，不存明文。**
- 记账与拦截都放在 \QwenClient\ 的两个出口（\complete\ / \doStreamChat\）—— 那是全站唯一出网点，
  拦一次覆盖聊天 / 竞技场 / RAG / 抽取 / 工具箱 / TRPG / 翻译判分 / 博客 AI 起草。
  ⚠️ 流式请求必须带 \stream_options.include_usage:true\，否则流式调用的 usage 拿不到
  （聊天与 TRPG 全是流式，不补就是漏大头）。实测一条流式聊天记下 37+92=129 tokens。
- \LlmUsageService\：\ssertWithinDaily()\（超限抛异常，消息写明已用/上限）、\summary(days)\、
  限额读写（存 \ui_config.llm_quota\，整份替换，**0 = 该维度不限制**，默认 \enabled=false\）、
  余额（\/user/balance\，去掉 \/v1\ 前缀，best-effort + 5 分钟缓存）。
- \LlmUsageController\：\GET /api/admin/llm-usage?days=N\、\PUT /api/admin/llm-usage/limits\（仅超管）。
- 后台页 \/admin/llm-usage\（notelab-b，⚙️ 系统管理 → 🔋 模型用量）：今天 tokens/请求/剩余/余额、
  7/14/30 天窗口、按天表格、按模型与按 key、限额编辑、超限时红色横幅。
- 常量四处登记：\MenuTree\（g_system）、\PageRoutes\、\RouteGroups\、\PermGuard.SUPER_ONLY_PAGES\。

### 验收（真打生产）
- \/api/health/llm?force=1\ → \{"available":true,"mode":"llm","key_count":1}\。
- \/api/models\ → \["deepseek-flash","deepseek-v4-pro"]\（切 flash 前还会带上 \deepseek-chat\ 别名）。
- **权威校验**：直连 API 请求 \deepseek-chat\，响应 \model\ 字段 = \deepseek-flash\ → 别名关系明确；
  余额接口返回 80.79 CNY。
  ⚠️ 期间一次 UI 测试里模型自称「我是 Qwen3.8」——那是**会话历史里的身份追问导致的编造**，
  判断 provider 只能看响应 \model\ 字段，不能看模型自述。
- 记账：一次流式聊天落一行 \deepseek-flash / sk-972f…1c97 / ok=1 / stream=1 / 129 tokens\；
  \/api/admin/llm-usage\ 的 today/days/byModel/byKey 与账本一致。
- 限额：设 \dailyTokens=1\（当天已用 129）→ 聊天页报
  \请求模型出错：今日大模型额度已用完（tokens 129 / 上限 1），明天 0 点自动恢复…\；
  **验证后已恢复为「不限制」**。
- 文案：\QuotaExceededException.toString()\ 只返回 message（默认会带全限定类名，不该给用户看）。

### 边界与后续
- \LlmHealth\ 的探活自己发 HTTP（为了拿到错误体），**不经过 QwenClient**，所以不计入账本（每次几个 token，可忽略）。
- \/etc/environment\ 里已无 \QWEN_API_KEY\：\un-codex-task.sh\（服务器 codex 派活）因此会直接报"未配置" ——
  要恢复 codex 得单独给它一把 key，不要再把 key 塞回全局环境变量（那正是本次两个 bug 的根源）。
- provider 侧无按天用量接口，账本的准确性取决于「所有调用都走 QwenClient」；新增出网点必须复用它。

## 2026-10-20 · 大模型层重构（平台/模型/密钥三者解耦，落地 ops/LLM-ARCHITECTURE.md）

### 做了什么（新文件）
- `infra/LlmProviders`：平台注册表，只从环境变量读 `LLM_PROVIDERS` + `LLM_<NAME>_{PROTOCOL,BASE_URL,API_KEYS,ENABLED,LABEL}`；
  key 只在内存，对外只有 `maskedKey()`。没配 `LLM_PROVIDERS` 时走引导模式（旧的单平台变量）。
- `infra/KeyRing`：**按平台隔离**的 key 轮换（provider→key→标记、provider→最近成功 key），判定补了 Anthropic 形状。
- `infra/LlmTransport` + `OpenAiCompatTransport`：协议可插拔；OpenAI 兼容那一套（DeepSeek/OpenAI/Qwen）从旧 `QwenClient` 逐字搬迁；
  `anthropic` 只留协议位，命中时明确报"实现未写"，不静默走兼容协议。
- `infra/ModelRegistry`：别名 → (平台, 厂商模型名) + 每平台 catalog（allowlist）+ `resolveModelId` 校验点；读 `ui_config.llm_models`（60s 缓存）。
- `service/LlmGateway`：唯一门面（`chat(别名)` / `chatModel(厂商名)` / `stream*` / `models()`），
  内含 allowlist 本地拒绝、日限额、协议分派、错误归一（`ConfigException extends LlmException(400)`，
  避免配置错误被误报成 504 超时）。
- `controller/LlmPlatformsController` + 后台页 `/admin/llm-platforms`：平台只读（key 显示掩码+条数）、
  探测候选、别名与可选清单可编辑（保存后立即生效）。

### 删掉的东西（旧结构）
`QwenClient`（含 11 个调用点用的旧签名）、`QwenKeys`、`AppConfig.qwen*`、`QWEN_*` 环境变量兼容、
`ModelsController` 里"直连 provider 拉列表"的逻辑。旧的两条真相（单值 key vs 列表 key、旧模型名 vs 新模型名）
正是 2026-10-20 两个事故的根因，所以这次不留兼容层。

### 服务器侧改动（均已备份）
- `.env`：`LLM_PROVIDERS=deepseek` + `LLM_DEEPSEEK_{PROTOCOL,BASE_URL,API_KEYS,LABEL}`；旧的单平台变量移除。
- `ui_config.llm_models`：别名 chat→deepseek:flash、reasoning→deepseek:v4-pro、fast→deepseek:flash；
  catalog `{deepseek:[deepseek-flash, deepseek-v4-pro]}`；`defaultAlias=chat`。
- 14 条历史会话 `conversations.model` 从 `deepseek-chat` 迁到 `deepseek-flash`（不在 catalog 里的会被本地拒绝）。

### 验收
- `.sync/verify-llm-regression.js` **14/14**：health/models/账本、竞技场（多模型）、博客 AI 起草、
  extract/toolbox/trpg/english 的路由与守卫、**allowlist 本地拒绝**（竞技场传 `qwen3.8-max` →
  `模型不在可用清单里` 且响应里没有上游错误）。
- 浏览器级：`/admin/chat` 流式正常；`/admin/llm-platforms` 渲染正常（截图 `.agent/tmp/shots/20261020-shot-llm-platforms.png`）。
- 账本可分辨流式/非流式：`129/170/5353(非流式)/157/84(探活)/201` tokens。

### 踩坑与边界（都是这次实际遇到的）
1. **批量正则改 Java 有风险**：一次替换把 `String` 改成了 `ttring`，把 `ModelRegistry` 弄坏 →
   从上一个提交 `git checkout <sha> -- <file>` 恢复后只重做一行。教训：**批量替换后必须立刻编译**，不要连改多个文件再一起构建。
2. **`catch` 顺序**：`LlmException` 必须先于 `RuntimeException`；`IllegalArgumentException` 先于 `RuntimeException`；
   原来 `catch (HttpTimeoutException)` 因"永不抛出"编译失败（超时已被 gateway 包成 ISE）。
3. **`/api/chat` 忽略 body 里的 `model`**，用会话里存的那个 —— 换模型只能通过选/改会话。
4. **translate 未纳入自动回归**：`/api/translate/*` 是 C 端会话（`CAuthUtil`），要 `account.json` 登录 C 端才能测；
   它和判分共用 `LlmGateway.chat("chat")` 同一条路径，但这是"论证"而不是"实测"。
5. 平台的 baseUrl/protocol/key **仍只在环境变量**：后台只读展示。要"后台配 key"得先做加密存储 + 只写不读 + 审计（架构文档 §7），未做。
### 回归补充（同日）
- **translate 已实测**：用 `notelab-c/account.json` 登录 C 端（字段是 `username` 不是 `account`），
  提交一条译文 → `{"mode":"llm","score":93,"accurate":true,"corrected":"Let's talk about the price.","model":"deepseek-flash"}`。
  **`mode: llm` 是关键**：说明判分走的是大模型，不是本地降级。已固化进 `.sync/verify-llm-regression.js`（现 17 条）。
- **rag 已实测（间接）**：`/api/rag/ask` 在有文档时 `citations` 非空 → 命中检索 → 真的调了模型；
  无文档时会**本地短路**（返回"参考资料中没有提到"，不调模型 —— 所以之前的空库测试不算数）。
  我没有为了测而上传测试文档：`uploads` 是文件目录，传了就得手动删，不值得。
- 最终回归：**17/17 全绿**（health/models/账本 + 竞技场 + 博客 AI + extract/toolbox/trpg/english 路由与守卫 +
  allowlist 本地拒绝 + C 端 translate 判分）。
## 2026-10-22 博客浏览数白名单兼容 MDX

- **问题**：文章页 `POST /api/blog/public/view` 返回 404 `{"error":"博客上没有这篇内容"}`。
- **根因**：`BlogViewWhitelist.posts()` 只收集 `.md`；博客仓已全量转 `.mdx`（服务器 228 篇 mdx / 0 篇 md），白名单为空。
- **修复**：扫描 `src/content/posts` 时同时接受 `.mdx`（去 4 字符后缀）与 `.md`（去 3 字符后缀）。
- **验收**：生产环境 `POST /api/blog/public/view`（slug=`nextjs-roadmap-04-data-fetching-caching`）→ 200 `{"views":1}`；浏览器进入文章页 POST 200、浏览数正常显示。

## 2026-12-12 英语翻译改为按章节练习

- Admin 按场景维护章节，按简单、普通、困难录入或通过 `notelab-translate` 生成题目，并即时发布或下架。
- C 端从 `/api/translate/chapters` 读取全部已发布章节，按难度与题目排序逐题练习。旧的已激活题组可直接使用，已有译文按账号和题目回填最近一次提交。
- 本地 MySQL 8 与 Java HTTP 联调通过。覆盖历史章节、跨日回填、两账号进度隔离、重复提交、手动与 AI 出题、发布和下架。生成测试使用模拟模型网关。

## 2026-12-14 英语学习中心错题重练

新增 GET /api/translate/mistakes，按 C 端会话查询已发布章节中最近一次判错的句子。沿用原有提交接口订正。
本地 mvn -o -q package 通过，隔离 MySQL 8 配合模拟模型网关验证匿名 curl 401、双账号隔离、跨天最新判分、下架过滤、订正移除及原章节链路通过。
