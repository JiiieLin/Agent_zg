# CLAUDE.md

本文件指导 Claude Code 在本仓库的一切工作，与《知规项目规划 v1.0》配套（冲突时以规划文档为准）。
每次会话开始请先阅读本文件，**「硬性业务边界」一节具有最高优先级**。

## 项目概述

**知规 ZhiGui** —— 银行合规领域知识库问答 + 多 Agent 路由系统（v1.0）。

- 性质：个人学习 + 面试作品集项目，非生产系统
- 核心链路：用户提问 → 脱敏/输入护栏 → Router 路由 → 6 个领域专家 Agent（RAG 问答）→ 冲突裁决 → 引用校验 → 输出护栏 → 审计落库
- 灵魂原则：一切答案必须带来源引用；不会就拒答，绝不编造；过程可审计、可回放

## 技术栈（版本锁死，禁止擅自升级/替换）

| 组件 | 版本 / 选型 |
|---|---|
| Java | 17 |
| Spring Boot | 3.x |
| Spring AI Alibaba | **1.1.2.2**（编排用 spring-ai-alibaba-graph-core） |
| Milvus | 2.5+ standalone（docker，用内置 BM25，不引 ES） |
| PostgreSQL | 16（JPA + Flyway） |
| 前端 | Vue3 + Vite + Element Plus |
| 评估 | Ragas（eval/ 独立 Python 目录，HTTP 调后端，不进 JVM） |

⚠️ 两个已知坑：
1. SAA Graph 1.1.x API 变动较快——写编排代码前先查依赖 jar 源码或官方示例，**不要凭记忆猜 API**
2. Spring AI 对混合检索封装不成熟——RRF 融合用自建 Retriever 实现（rag/retrieve/HybridRetriever）

## 常用命令

```bash
# 后端
mvn spring-boot:run                                   # 启动后端（:8080）
mvn test                                              # 全量测试
mvn test -Dtest=HybridRetrieverTest                   # 跑单个测试类

# 基础设施（单机）
docker compose -f docker/docker-compose.yml up -d     # milvus + postgres
docker compose -f docker/docker-compose.yml ps

# 前端
cd frontend && npm install && npm run dev             # Vite :5173

# 评估（独立 Python）
cd eval && pip install -r requirements.txt
python run_eval.py --dataset dataset/testset_v1.jsonl # 结果写 PG + eval/reports/
```

## 目录结构（核心包职责，新代码必须放到对应位置）

```text
com.zhigui
├── graph/       ★ 编排核心：ComplianceGraph（StateGraph 装配）、ZhiguiState、
│                nodes/{Preprocess,Router,ExpertAgent,Adjudicate,CiteVerify,OutputGuard,Fallback}、
│                edges/RoutingEdges —— 只做编排，不放业务逻辑
├── agent/       六专家：ExpertAgent 抽象 + impl/{Aml,Credit,Consumer,Loan,Account,DataSecurity}
│                + AgentRegistry；独立 ChatMemory（session_id + agent_id 键控）
├── rag/         ingest/{DocumentParser,StructuredChunker,IngestService}、
│                retrieve/{HybridRetriever(★RRF),MilvusFilterBuilder}、cite/CitationResolver
├── security/    desensitize/PiiDesensitizer、guard/{InputGuard,OutputGuard}、
│                whitelist/ToolWhitelist（只读 + 人工确认位占位）
├── audit/       TraceContext、AuditEvent、AuditCollector（JSONB 落库，traceId 贯穿）
├── controller/  Chat(SSE) / Document / Audit / Eval —— 薄壳，无业务逻辑
├── storage/     entity / repository(JPA) / milvus/{MilvusCollectionInit,VectorDao}
├── memory/      ChatSessionService（多轮会话 JDBC 持久化）
└── common/      api / exception / util

resources：prompts/*.st（提示词）、sensitive/（脱敏正则+敏感词表）、db/migration/
```

## ⚠️ 硬性业务边界（违反任何一条 = 推倒重写，无商量余地）

1. **答案必须带引用**：答案中 [S1][S2] 标记必须与检索块一一对应，CiteVerifyNode 校验失败先重写一次、再失败走拒答
2. **禁止决策类输出**：不得输出授信审批、额度建议、投资建议等决策性内容；OutputGuard 拦截"建议批贷/提额"类措辞；Loan 专家提示词含本域负面清单
3. **密级参与检索过滤**：所有 Milvus 检索必须拼接 `domain in [...] && classification_level ∈ 会话密级 && status == "effective"`，禁止裸查询
4. **脱敏先行**：PiiDesensitizer 在**一切 LLM 调用之前**执行（含路由调用），命中记录入审计
5. **只读系统**：仅允许检索类工具；ToolWhitelist 白名单外一律拒绝；任何写入型操作必须挂"人工确认位"占位（v1 只做占位不做实现）
6. **多 Agent 边界**：每个 Agent 独立上下文窗口；State 中 iteration_count > 3 强制终止转 Fallback；冲突裁决优先级=监管规章 > 规范性文件 > 内部制度 > 一般解读，同级取生效日期新者
7. **拒答兜底**：检索得分低于阈值 → 固定话术："当前知识库中未找到该问题的明确依据，建议咨询合规部门，本系统不作推测性回答。"禁止自由发挥话术，禁止编造
8. **审计完整**：路由决策、每次检索（query/filter/命中/得分）、每次 LLM 调用（模型/token/耗时）、护栏命中、终态（正常/熔断/拒绝/待确认）全部落 AuditEvent，traceId 从请求入口生成贯穿全链路

## 编码约定

- 提示词一律放 `resources/prompts/*.st`，禁止在 Java 代码里写死长提示词；脱敏规则、敏感词表外置
- 所有 LLM 输出解析用结构化方式（JSON Schema 约束），解析失败要有兜底分支而不是抛异常裸奔
- 每实现一个边界行为，必须配对应测试（graph 分支 / 脱敏规则 / 密级过滤 / 引用校验），测试里"客户信息"一律虚构
- 中文注释；类/方法 javadoc 标注对应规划文档章节（如 `对应规划 4.3 迭代熔断`）
- 新增第三方依赖前先询问；不改 pom 中已锁定版本；不引入 ES / Redis / Rerank（v1 明确不做）
- 语料与文档全部为模拟数据，银行名用"XX银行"，禁止真实机构名、真实法规原文整段复制、任何真实个人数据

## 开发阶段（每完成一项更新本清单）

- [ ] **W1 端到端闭环**：脚手架 → 百炼连通 → Milvus → 摄取管道 → 单域 RAG+引用 → 前端聊天（SSE）。验收：上传文档 → 提问 → 返回带引用答案
- [ ] **W2 路由与多 Agent**：Router 结构化输出、6 专家、独立 memory、迭代熔断、冲突裁决、多轮。验收：跨域问题正确分发，多轮不串上下文
- [ ] **W3 边界与审计**：脱敏/密级过滤/输出护栏/拒答/审计落库 + 文档管理页 + 审计查询页。验收：六大边界逐条可演示
- [ ] **W4 评估与打包**：80 条测试集、Ragas 基线、调参留对比、README + 讲稿。验收：v1.0 tag + 评估报告

**当前阶段：W1 起步。** 新会话默认只做当前阶段的任务，不要越阶段实现（比如现在不要写 Ragas）。

## 与 Claude 的协作约定

- 每完成一个可运行的小步骤就停下等我验证，不要一次性生成大量代码
- 修改提示词时，说明修改前后的行为差异
- Git 提交信息用中文，格式：`[W1] 摄取管道：按标题层级分块`
- 遇到不确定的 SAA Graph API：先查源码 → 再问我要不要看官方示例 → 最后才允许尝试性代码


## 日志与审计（唯一依据：docs/logging-design.md，实现与文档冲突先改文档）

- 双轨制：技术日志走 Logback；审计事件只能走 AuditCollector.emit()，禁止直接 INSERT audit_event
- 节点入口第一行 TraceContext.bind(state.traceId())；线程池任务必须 TraceContext.wrap()
- 审计 payload 键名按 docs/logging-design.md 3.2 的表，禁止自造键名
- 任何日志/审计 payload 出现 PII 明文 = 违反硬边界，先过 PiiDesensitizer.sanitizePayload()