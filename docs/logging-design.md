# 知规 ZhiGui · 日志与审计体系设计（v1.0）

> 配套：CLAUDE.md 硬边界 #8、规划第七节。规划中事件类型为 8 类，本文细化为 11 类，
> audit_event.event_type 是 VARCHAR(32) 无 CHECK 约束，枚举由代码 AuditEventType 控制，无需改表。
> 本文档是日志/审计实现唯一依据，实现与文档冲突时：先改文档再写代码。

## 一、设计总览：双轨制

| | 轨道 A：技术日志 | 轨道 B：审计事件流 |
|---|---|---|
| 给谁看 | 开发者（调试排障） | 人工复核 / 合规溯源 / 面试演示 |
| 内容 | 人读文本，自由措辞 | 结构化事件，键名规范化，机器可查 |
| 落地 | Logback → 控制台 + 滚动文件（保留30天） | PG audit_event（JSONB，append-only，保留≥90天） |
| 附加 | — | JSONL 镜像文件（logs/zhigui-audit-*.jsonl，PG 故障时降级载体 + 灾备核对） |
| 修改权限 | 可删可滚 | **只许 INSERT，禁止 UPDATE/DELETE**（应用 DB 账号后续只授 INSERT+SELECT） |

**铁律**：写审计只能走 `AuditCollector.emit()`，任何代码禁止直接 INSERT audit_event；
任何技术日志与审计 payload 中出现 PII 明文（身份证/银行卡/手机号/姓名）= 违反硬边界。

## 二、trace_id 规范

1. **生成**：请求入口（Controller 层 Filter）生成，格式 `zg-{base36时间戳}-{4位随机}`，如 `zg-m1x7k2-a3f9`
2. **双载体传递**（缺一不可）：
    - MDC（key 固定为 `traceId`）→ 技术日志自动携带
    - Graph State 字段 `traceId` → 跨节点传递的唯一事实源
3. **线程切换红线**：SSE 异步、LLM 回调、批量落库线程都会换线程，MDC 会丢。
   规定：**每个 Graph 节点入口第一行** `TraceContext.set(state.traceId())`；
   提交线程池的任务必须用 `TraceContext.wrap(runnable)` 包装
4. session 维度：多轮对话共用 sessionId，每轮请求一个新 traceId，审计里两者都带，可互相反查
5. 对外暴露：SSE 响应首事件与错误响应体都回传 traceId（用户报障时直接按 id 查链路）

## 三、审计事件模型

### 3.1 信封（公共字段，每个事件都有）

| 键 | 类型 | 说明 |
|---|---|---|
| traceId | string | 见第二节 |
| sessionId | string | 会话标识 |
| type | string | AuditEventType 枚举值 |
| node | string | 产生事件的节点/组件名，如 `preprocess`/`router`/`retriever` |
| ts | — | 不由应用传，落库时 DB `now()` 为准（复核以 DB 时钟为准） |

### 3.2 事件类型与专有 payload（键名固定，camelCase）

| type | 专有键 | 说明 / 红线 |
|---|---|---|
| request | questionChars:int, questionHash:string(sha256前16), sessionClearance | **不存问题原文**（此时未脱敏），存哈希用于对账 |
| preprocess_hit | rule:string, hits:int, maskedSample:string | rule 如 ID_CARD/PHONE/BANK_CARD；只存掩码后样例，**明文禁止** |
| input_guard | action:pass\|block, reason, keywords:string[] | 命中敏感词/注入特征 |
| routing | primaryDomain, secondaryDomain?, confidence:double, model, latencyMs | qwen-flash 结构化输出结果 |
| retrieval | agentDomain, query(脱敏后), filterExpr, denseTop:hit[≤5], sparseTop:hit[≤5], finalChunks:[{chunkId,docId,score,docTitle,articleNo}], latencyMs | hit={chunkId,score}；query 必须是脱敏后文本 |
| llm_call | seq:int(本次请求第几次调用), agentId?, model, promptTemplate(如 expert-aml.st), promptHash, promptChars, completionChars, tokensIn?, tokensOut?, latencyMs, outcome:ok\|parse_fail\|error | **不存 prompt/completion 原文**，只存模板名+hash+长度 |
| citation_check | markers:int, resolved:int, outcome:pass\|rewritten\|refused | 规划 5.3 |
| output_guard | action:pass\|block\|masked, reason, keywords:string[] | 决策类措辞/敏感词拦截 |
| conflict | domains:string[], winner, rule:string, sources:[{docId,effectiveDate,sourceType}] | 裁决依据要写清 |
| final | status:normal\|truncated\|refused\|needs_confirmation, desensitizedQuestion, answer, citations:[{marker,docId,docTitle,articleNo,chunkId}], iterations, totalLatencyMs | 复核闭环载体：脱敏后问题+最终答案+引用 |
| error | node, errorType, message(≤500字符), occurredAt(node 内序号) | message 截断，禁止整段堆栈入 payload（堆栈走技术日志） |

### 3.3 PII 红线与测试

- 所有 payload 进入 Collector 前过一遍 `PiiDesensitizer.sanitizePayload()`（W1 脱敏器就绪后接入）
- 强制单测：构造含身份证/手机号的问题 → 断言 audit_event 全部 payload 中无明文（正则扫描）

## 四、AuditCollector 运行时设计

- 异步批量：`LinkedBlockingQueue`(容量10000) + 后台线程，每 2s 或攒满 200 条批量 INSERT
- **不阻塞主流程**：SSE 链路对 emit 只做入队
- **溢出降级**：队列满 → 事件写 `logs/zhigui-audit-overflow.jsonl` + ERROR 技术日志；绝不静默丢弃
- 收口：JVM shutdown hook 强制 flush；容器优雅停机依赖 Spring lifecycle
- 权衡（面试可讲）：审计用异步有极小丢失窗口，换来主链路零阻塞；溢出落盘兜底 + JSONL 镜像可对账，学习项目可接受，生产可换事务性 MQ

## 五、技术日志规范（轨道 A）

| 级别 | 用于 |
|---|---|
| DEBUG | 开发排查：分块细节、RRF 中间分、State 变化（含脱敏后文本可以，原文不行） |
| INFO | 生命周期：启动完成、collection 初始化、批次 flush、会话开始/结束 |
| WARN | 可自愈异常：Milvus 重连、解析降级、队列高水位(>70%) |
| ERROR | 需要人看：LLM 调用失败、落库失败、护栏异常放行 |

- 统一 pattern（traceId 自动入日志，见 logback 文件）；禁止 `System.out.println`；禁止字符串拼接，用 `{}` 占位符
- 禁止打印：API Key（启动横幅里遮罩为 sk-***后4位）、prompt 原文、用户问题原文（DEBUG 也要脱敏后）

## 六、logback-spring.xml（放 src/main/resources）

```xml
<?xml version="1.0" encoding="UTF-8"?>
<configuration>
    <springProperty scope="context" name="APP" source="spring.application.name" defaultValue="zhigui"/>
    <property name="LOG_HOME" value="logs"/>

    <!-- 全局 pattern（用于技术日志） -->
    <property name="PATTERN" value="%d{yyyy-MM-dd HH:mm:ss.SSS} %-5level [%X{traceId:-noTrace}] [%thread] %logger{36} - %msg%n"/>

    <!-- 技术日志：按天+大小滚动，保留30天 -->
    <appender name="APP_FILE" class="ch.qos.logback.core.rolling.RollingFileAppender">
        <file>${LOG_HOME}/${APP}-app.log</file>
        <rollingPolicy class="ch.qos.logback.core.rolling.SizeAndTimeBasedRollingPolicy">
            <fileNamePattern>${LOG_HOME}/${APP}-app.%d{yyyy-MM-dd}.%i.log.gz</fileNamePattern>
            <maxFileSize>50MB</maxFileSize>
            <maxHistory>30</maxHistory>
            <totalSizeCap>2GB</totalSizeCap>
        </rollingPolicy>
        <encoder>
            <pattern>${PATTERN}</pattern>
            <charset>UTF-8</charset>
        </encoder>
    </appender>

    <!-- 审计日志：使用 LogstashEncoder 来生成结构化 JSON，便于 ELK 解析 -->
    <appender name="AUDIT_FILE" class="ch.qos.logback.core.rolling.RollingFileAppender">
        <file>${LOG_HOME}/${APP}-audit.log</file>
        <rollingPolicy class="ch.qos.logback.core.rolling.TimeBasedRollingPolicy">
            <fileNamePattern>${LOG_HOME}/${APP}-audit.%d{yyyy-MM-dd}.jsonl.gz</fileNamePattern>
            <maxHistory>90</maxHistory>
        </rollingPolicy>
        <encoder class="ch.qos.logback.classic.encoder.LogstashEncoder">
            <pattern>%{json}</pattern>
        </encoder>
    </appender>

    <logger name="AUDIT.mirror" level="INFO" additivity="false">
        <appender-ref ref="AUDIT_FILE"/>
    </logger>

    <root level="INFO">
        <appender-ref ref="APP_FILE"/>
        <appender-ref ref="CONSOLE"/>
    </root>

    <!-- 开发控制台 -->
    <appender name="CONSOLE" class="ch.qos.logback.core.ConsoleAppender">
        <encoder>
            <pattern>${PATTERN}</pattern>
            <charset>UTF-8</charset>
        </encoder>
    </appender>
</configuration>
```

## 七、代码骨架（接口约定，实现在 W1/W3 按 CLAUDE.md 分步做）

```java
// audit/TraceContext.java —— 线程切换红线（第二节 3）
public final class TraceContext {
    public static final String MDC_KEY = "traceId";
    public static String newTraceId() { /* zg-{base36(ts)}-{4random} */ }
    public static String current()    { return MDC.get(MDC_KEY); }
    public static void bind(String traceId)   { MDC.put(MDC_KEY, traceId); }
    public static void clear()        { MDC.remove(MDC_KEY); }
    public static Runnable wrap(Runnable task) { /* 捕获 current，run 内 bind/clear */ }
}

// audit/AuditEventType.java
public enum AuditEventType {
    REQUEST, PREPROCESS_HIT, INPUT_GUARD, ROUTING, RETRIEVAL, LLM_CALL,
    CITATION_CHECK, OUTPUT_GUARD, CONFLICT, FINAL, ERROR
}

// audit/AuditEvent.java
public record AuditEvent(String traceId, String sessionId, AuditEventType type,
                         String node, Map<String, Object> payload) { }

// audit/AuditCollector.java —— 全项目唯一审计写入口
public interface AuditCollector {
    /** 非阻塞：入队即返回；队列满自动降级写 overflow JSONL */
    void emit(AuditEvent event);
    /** 供 shutdown hook 与测试用 */
    void flush();
}
```

- 技术日志 Logger 获取：`LoggerFactory.getLogger(当前类)`，正常 slf4j 用法
- JSONL 镜像实现：AsyncBatchAuditCollector 内部持 `Logger log = LoggerFactory.getLogger("AUDIT.mirror")`，每事件一行紧凑 JSON 同时 `log.info(jsonLine)`

## 八、验收清单（日志体系算「完成」的标准）

1. 发一次 mock 请求后，`SELECT event_type FROM audit_event WHERE trace_id='zg-xxx' ORDER BY id`
   能看到完整序列：request → preprocess_hit(如有) → input_guard → routing → retrieval →
   llm_call → citation_check → output_guard → final
2. 技术日志文件任意行都带 `[zg-...]`，且与 audit 表 traceId 能对上
3. PII 扫描单测通过（3.3）
4. 降级演练：停掉 PG 容器再发请求，主流程仍正常返回、overflow JSONL 有事件；
   恢复 PG 后 JSONL 与 DB 可人工对账