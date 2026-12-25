# 知规 ZhiGui · 项目规划书（v1.0）

> 银行合规知识库问答 + 多 Agent 路由系统 · 面试作品集项目
> 本文档基于三轮需求问答梳理生成，仅供学习与面试展示使用

| 项目 | 内容 |
|---|---|
| 项目定位 | 学习 + 面试作品集（非生产系统） |
| 编排核心 | Spring AI Alibaba Graph 1.1.2.2（Java 17）；AgentScope Java 仅学习对比 |
| 模型接入 | 阿里云百炼：qwen-plus / qwen-max 生成答案，qwen-flash 负责路由与护栏判断 |
| 检索策略 | Milvus 2.5+ 向量 + BM25 混合检索，RRF 融合，密级字段参与过滤 |
| 前端 / 部署 | Vue3 + Element Plus（SSE 流式）；单机 docker-compose 部署 |
| 交付节奏 | 4 周全力投入出第一版；知识库约 80 篇模拟文档；评估测试集 80 条 QA |

---

## 一、项目定位

**一句话定位**：基于 Spring AI Alibaba Graph 构建的银行合规领域知识库问答系统，多 Agent 按业务领域路由，答案强制带来源引用，全链路可审计、可溯源。

- **项目性质**：学习 + 面试作品集，非生产系统
- **V1 范围**：带引用的 RAG 问答；多 Agent 路由；文档上传与知识库管理；多轮对话记忆；合规审计日志 / 敏感词过滤；Ragas 效果评估
- **明确不做（负面清单，同样是卖点）**：授信审批、额度建议等决策类输出；交易执行与任何系统写入；真实客户数据

---

## 二、总体架构

```text
Vue3 + Element Plus（聊天 / 文档管理 / 审计查询）── SSE 流式
        │
Spring Boot 3 + Spring AI Alibaba Graph 1.1.2.2（编排核心）
        │
┌─ 护栏层 ── 脱敏节点 → 输入校验 → 输出护栏
├─ 路由层 ── Router（结构化输出）→ 条件边分发
├─ 专家层 ── 6 个领域 Agent（独立上下文 + 独立检索范围）
├─ 汇聚层 ── 冲突裁决 → 引用校验 → 拒答兜底
└─ 审计层 ── trace_id 贯穿，全事件落库
        │
Milvus 2.5+ 单机        PostgreSQL            百炼 API
（dense + BM25 混合）  （文档/会话/审计/评估） （qwen + embedding）
```

**Graph 主流程**：

```text
用户问题
  ▼
[脱敏节点]  正则规则掩码 PII，命中记录入审计
  ▼
[输入护栏]  敏感词 / 提示注入检测 ──命中──▶ 固定话术拒绝 + 审计
  ▼
[Router]   qwen-flash 结构化输出 {domain, confidence}
  │ 条件边
  ├──置信度低──▶ 澄清反问（最多 1 轮）或通用合规兜底 Agent
  ▼
[专家 Agent ×N]  独立 ChatMemory · 按域过滤检索 · 迭代计数 ≤3 ──超限──▶ 强制终止 + 兜底
  ▼
[冲突裁决]  按来源优先级裁决，合并多域答案
  ▼
[引用校验]  答案中的 [S1][S2] 必须与检索块一一对应 ──失败──▶ 重写 / 拒答
  ▼
[输出护栏]  决策类措辞检测（"建议批贷/提额"等）+ 敏感词
  ▼
[落库收尾]  规范化引用格式 + 审计事件持久化
```

---

## 三、技术栈清单

| 层次 | 选型 | 说明 |
|---|---|---|
| 运行时 | Java 17 + Spring Boot 3.x | 主场技术栈 |
| 编排 | Spring AI Alibaba Graph 1.1.2.2 | 主框架；AgentScope Java 仅学习对比，不阻塞主线 |
| 答案生成 | 百炼 qwen-plus（复杂题升 qwen-max） | 兼容性最好、成本低 |
| 路由 / 护栏 | qwen-flash | 轻、快、便宜 |
| Embedding | text-embedding-v3（或 v4） | 入库与查询同模型 |
| 向量检索 | Milvus 2.5+ standalone | 内置 BM25 全文检索实现混合检索，单存储免引 ES |
| 业务库 | PostgreSQL | 文档元数据、会话、审计事件（JSONB）、评估结果 |
| 前端 | Vue3 + Vite + Element Plus | SSE 流式输出 |
| 评估 | Ragas（独立 Python 目录） | 指标全；跑不通降级 Java 自建 LLM 裁判 |
| 部署 | 单机 docker-compose | milvus / postgres / 后端 / nginx+前端，一键起 |

---

## 四、多 Agent 设计

### 4.1 Router（路由）

- qwen-flash 结构化分类（JSON Schema 约束）：`{primary_domain, secondary_domain, confidence}`
- 置信度低于阈值 → 澄清反问一次；仍不明 → 通用合规兜底 Agent
- 支持一题多域（并行或串行分发给多个专家）

### 4.2 六个专家 Agent

| Agent | 检索过滤域 | 提示词侧重 | 典型问题 |
|---|---|---|---|
| 反洗钱专家 | aml | 客户风险等级、可疑交易报告、制裁名单 | "可疑交易报告的时限要求是什么？" |
| 征信专家 | credit | 征信查询授权、异议处理、报送规范 | "查询个人征信需要什么授权？" |
| 消保专家 | consumer | 适当性管理、投诉处理时限、销售行为规范 | "投诉处理的最长时限？" |
| 贷款合规专家 | loan | 贷款三查、受托支付、利率定价规范 | 只答规则，不答"该不该批" |
| 账户结算专家 | account | 账户开立分类、II/III 类户限额、对公结算 | "III 类户账户余额上限？" |
| 数据安全专家 | data | 个保法要求、数据分级、外包数据管理 | "客户信息可以给外包公司吗？" |

每个 Agent：独立 system prompt（含本域负面清单）+ **独立 ChatMemory（session_id + agent_id 键控，互不串上下文）** + 检索时强制附加 domain 过滤。

### 4.3 多 Agent 协作边界的落地方式

1. **独立上下文窗口**：ChatMemory 按 agent 隔离；Graph State 只共享「问题、路由结果、各专家产出」等必要字段
2. **迭代熔断**：State 中维护 iteration_count，节点每轮自增，>3 时条件边强制转向兜底节点，答案注明「受迭代限制返回阶段性结论」并打审计标记
3. **冲突裁决优先级**（建议值，可调）：监管规章 > 监管规范性文件 > 内部制度 > 一般解读；同级取生效日期新者；存在冲突时，答案明确列出两个来源、采用高优先级一方，并附提示「存在表述冲突，建议咨询合规部门」

---

## 五、RAG 管道

### 5.1 摄取（Ingestion）

上传（md / docx / pdf / txt）→ 解析清洗 → 按标题层级分块（块约 500 token，15% 重叠）→ 保留条款号作为引用锚点 → embedding → 写 Milvus，元数据写 PG。

块元数据 Schema（脱敏字段、生效日期都要，过滤和评估全靠它）：

```json
{
  "doc_id": "DOC-AML-007",
  "title": "XX银行反洗钱客户风险等级划分管理办法（模拟）",
  "domain": "aml",
  "source_type": "regulation | internal_policy",
  "classification_level": "public | internal | sensitive",
  "effective_date": "2024-06-01",
  "article_no": "第十二条",
  "chunk_seq": 3,
  "status": "effective | expired"
}
```

### 5.2 检索（Hybrid）

- dense top-k=20 + BM25 top-k=20 → **RRF 融合**取 top 6-8 进上下文
- 检索表达式强制拼接：`domain in [...] && classification_level ∈ 会话密级 && status == "effective"` ——「密级字段参与检索过滤」的落地点
- 若 Spring AI 对混合检索封装不成熟：自建 Retriever 组件做双路查询 + RRF 合并（大概率要自己写，提前列入工作量）

### 5.3 引用与拒答

- System prompt 强制答案用 `[S1]` `[S2]` 标注来源；引用校验节点逐一核对标记 ↔ 检索块
- 校验失败 → 先重写一次，再失败 → 走拒答
- **拒答兜底（不会就是不知道）**：检索得分低于阈值或「知识库中未找到依据」→ 固定格式回答："当前知识库中未找到该问题的明确依据，建议咨询合规部门，本系统不作推测性回答。"绝不编造

### 5.4 脱敏

正则 + 规则库（身份证、银行卡、手机号、姓名可选）在**任何 LLM 调用前**执行；命中规则与计数写入审计。模拟语料本身无真实 PII，脱敏主要防的是用户问题里带入的客户信息。

---

## 六、边界 → 实现映射表（面试讲解核心页）

| 边界 | 实现点 | 落在哪个模块 |
|---|---|---|
| 答案必须带引用 | 格式约束 + 引用校验节点 | Graph cite-verify 节点 |
| 不做决策类输出 | 各域提示词负面清单 + 输出护栏语义/关键词检测 | prompts + output-guard |
| 密级参与检索过滤 | classification_level 进 Milvus filter 表达式 | Retriever |
| 个人敏感信息进模型前脱敏 | 脱敏节点位于一切 LLM 调用之前 | preprocess 节点 |
| 只读 + 工具白名单 | v1 仅有检索工具；白名单注册表预留，人工确认位做成待确认事件 + 占位接口 | tool-registry + 审计页 |
| 多 Agent 边界 | 独立 memory / 迭代熔断 / 裁决优先级 | Graph State 设计 |
| 全程可溯源 | trace_id 贯穿 + 结构化事件落库 | audit 模块 |

---

## 七、审计日志设计

- **trace_id**：请求入口生成，贯穿 Graph State 与所有事件
- **事件类型**：请求接收、脱敏命中明细、路由决策（含置信度）、每次检索（query、filter、命中块与得分）、每次 LLM 调用（模型、token、耗时）、迭代轮次、冲突与裁决结果、最终答案 + 引用、终态（正常 / 熔断 / 拒绝 / 待人工确认）
- **存储**：PG audit_event 表（JSONB），保留 ≥90 天；管理端可按 trace_id 查完整链路
- **价值**：人工复核时能回答「它当时为什么这么答」

---

## 八、模拟知识库准备（约 80 篇）

| 领域 | 篇数 | 构成 |
|---|---|---|
| 反洗钱/制裁 | 12-15 | 公开法规改写（如大额与可疑交易报告要求要点）+ AI 生成内部办法 |
| 征信 | 10-12 | 同上 |
| 消保/投诉 | 10-12 | 同上 |
| 贷款与授信 | 12-15 | 同上（强调只含规则条款） |
| 账户/支付结算 | 10-12 | 同上 |
| 数据安全/个保 | 10-12 | 同上 |

- 规模估算：每篇 3000-5000 字 → 每域 300-500 块，总计 2000-3000 块，单机 Milvus 毫无压力
- 每篇文档必须带完整元数据（密级、生效日期、来源类型），并附「预期答案要点」供评估用
- 全部标注「模拟数据，仅供学习演示」，开头页注明不构成任何合规意见

---

## 九、评估方案（Ragas）

- **测试集 80 条**：单域事实题 40 + 跨域题 15 + 应拒答题 10（范围外问题）+ 敏感/脱敏题 10 + 冲突题 5
- **指标**：Faithfulness（忠实度）、Answer Relevancy、Context Precision、Context Recall + 自定义引用命中率（答案引用 ⊆ 检索块）
- **实现**：独立 `eval/` Python 目录，通过 HTTP 调后端拿「答案 + contexts」→ Ragas 打分 → 结果写 PG；每次改动分块/k 值/模型后重跑，留存 before/after 对比——面试时展示「评估驱动迭代」的证据链
- **降级预案**：Ragas 联调卡住超过 1 天 → 切换为 Java 自建 LLM-as-judge，指标同名同口径

---

## 十、四周开发里程碑

| 周次 | 目标 | 验收标准 |
|---|---|---|
| **W1 端到端闭环** | 工程脚手架、百炼连通、Milvus 起、摄取管道、单域 RAG + 引用、前端聊天骨架（SSE） | 上传文档 → 提问 → 返回带引用的答案 |
| **W2 路由与多 Agent** | Router 结构化输出、6 专家 Agent、独立 memory、迭代熔断、冲突裁决、多轮对话 | 跨域问题正确分发；同会话多轮不串上下文；录路由演示 |
| **W3 边界与审计** | 脱敏节点、密级过滤、输出护栏、拒答策略、审计全链路落库、文档管理页 + 审计查询页 | 六大边界逐条可演示；trace_id 全程可回放 |
| **W4 评估与打包** | 80 条测试集、Ragas 基线、调参（分块/k/权重）并留对比数据、README + 架构图 + 讲稿 | v1.0 打 tag，评估报告，演示录屏 |

**超时砍单顺序（预设降级线）**：① Rerank 重排（本来就没进 v1）→ ② AgentScope Java 对比 Demo → ③ 审计查询页（保落库、砍界面）→ ④ 专家 Agent 收敛到 3 个主力域

---

## 十一、风险与对策

| 风险 | 对策 |
|---|---|
| SAA Graph 1.1.x API 变动快 | 锁死版本号；编排层做薄封装，别让业务代码直接依赖 Graph API |
| Spring AI 混合检索封装不成熟 | 自建 RRF 合并 Retriever；实在来不及降级纯向量 |
| Milvus 单机资源 | docker 限内存；Milvus Lite 仅支持 Python 不适合 Java，直接用 standalone |
| Ragas 跨语言联调成本 | 独立目录 + HTTP 解耦；1 天卡住即降级 LLM 裁判 |
| 模拟语料质量参差 | 生成时同步写「预期答案要点」，抽样人工校对后再入库 |
| 引用对不上 | 条款号进 chunk 元数据 + 校验节点双保险 |

---

## 十二、面试讲法建议

1. **为什么用 Graph 而不是链式调用**：路由需要条件边、需要迭代熔断和状态回放 → 状态机编排天然匹配银行「过程可控」的要求
2. **检索设计**：合规术语为什么必须混合检索（"三查""II 类户"这类词向量会漂移）；密级字段如何参与过滤
3. **安全工程**：脱敏时机在所有 LLM 调用之前、输出护栏拦决策类回答、审计可回放——把「银行人思维」讲成差异化优势
4. **评估叙事**：基线分数 → 改了分块策略/融合权重 → 分数提升，用前后对比数字说话
5. **边界意识**：只读系统 + 工具白名单 + 人工确认位，体现企业级 AI 落地的分寸感

---

## 十三、V1 之后可演进

- Rerank 重排升级（百炼 gte-rerank，改动只在融合层之后）
- 人工确认位做成真流程（审计页上对待确认事件执行确认/驳回）
- 用 AgentScope Java 并行实现同一路由场景，写一篇对比文章（学习目的的完美收官）
- 前端用 Vue Flow 把 Graph 执行过程可视化，演示效果极佳

---

## 附录 A：Spring Boot 项目文件架构

```text
zhigui/
├── pom.xml                      # Spring Boot 3.x + Java 17，锁定 SAA 1.1.2.2
├── docker/                      # docker-compose：milvus + postgres + backend + nginx
├── frontend/                    # Vue3 + Element Plus
├── eval/                        # Ragas 评估（独立 Python：requirements / dataset / run_eval.py / reports）
├── docs/                        # 架构图、语料生成规范、模拟文档 md 源
└── src/main/java/com/zhigui/
    ├── ZhiguiApplication.java
    ├── config/                  # AiModelConfig / EmbeddingConfig / MilvusConfig / GraphConfig / WebConfig
    ├── graph/                   # ★ 编排核心
    │   ├── ComplianceGraph.java #   StateGraph 装配：节点 + 条件边 + 兜底出口
    │   ├── ZhiguiState.java     #   State：question/traceId/routeResult/expertOutputs/
    │   │                        #   iterationCount/finalAnswer/citations
    │   ├── nodes/               #   Preprocess / Router / ExpertAgent / Adjudicate /
    │   │                        #   CiteVerify / OutputGuard / Fallback
    │   └── edges/RoutingEdges.java  # 条件边：置信度分流、迭代>3 强制终止
    ├── agent/                   # ExpertAgent 抽象 + AgentRegistry + impl/ 六专家
    │                            #   （独立 ChatMemory：session_id + agent_id）
    ├── rag/
    │   ├── ingest/              #   DocumentParser / StructuredChunker / IngestService
    │   ├── retrieve/            #   HybridRetriever（RRF） / MilvusFilterBuilder / RetrievalResult
    │   └── cite/CitationResolver.java
    ├── security/
    │   ├── desensitize/         #   PiiDesensitizer + 规则库（命中计数入审计）
    │   ├── guard/               #   InputGuard / OutputGuard（决策类措辞拦截）
    │   └── whitelist/           #   ToolWhitelist + 人工确认位占位
    ├── audit/                   #   TraceContext / AuditEvent / AuditCollector（JSONB 落库）
    ├── controller/              #   Chat(SSE) / Document / Audit / Eval
    ├── storage/                 #   entity / repository(JPA) / milvus(CollectionInit, VectorDao)
    ├── memory/ChatSessionService.java
    └── common/                  #   api / exception / util
```

`resources`：`prompts/`（router-system、6 个 expert-*.st、cite-verify、refusal）、`sensitive/`（pii-regex、sensitive-words）、`db/migration/V1__init.sql`

关键依赖：`spring-ai-alibaba-bom 1.1.2.2`、`spring-ai-alibaba-starter-dashscope`、`spring-ai-alibaba-graph-core`、`milvus-sdk-java 2.5.x`、`data-jpa + postgresql + flyway`

设计要点：① graph/ 只做编排不做业务（编排层薄封装）；② 提示词 / 脱敏规则 / 敏感词全部外置资源文件；③ eval/ 独立于 JVM 之外，评估不污染主工程