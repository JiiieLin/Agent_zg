
package com.zhugui.log;

import org.apache.commons.codec.binary.Base32;
import org.slf4j.MDC;

import java.nio.charset.StandardCharsets;
import java.util.Map;
import java.util.concurrent.ThreadLocalRandom;

/**
 * @Author: JiieNuo
 * @Date: 2026-12-25 - 12 - 25
 * @Description: com.zhugui.log
 * @version: 2.0
 *
 * 修正点（相对 1.0）：
 * 1. wrap() 在【提交线程】先快照父线程上下文，再在工作线程恢复，修复异步断流 / 串号；
 * 2. encode() 用 Base32(paddingByte=-1) 去掉 '=' 填充，保证 traceId 可安全放入 URL / Header；
 * 3. 随机后缀改用 ThreadLocalRandom 取 4 位（0-9a-z），去掉 UUID 的 SecureRandom 同步开销；
 * 4. finally 恢复进入线程原有上下文（而非无脑 clear），兼容嵌套提交，防线程池复用污染。
 */
public class TraceContext {

    public static final String MDC_KEY = "traceId";
    public static final String SESSION_ID_KEY = "sessionId";

    /** 随机后缀字符集：0-9 + a-z（36 进制字符表，无易混淆问题） */
    private static final char[] RANDOM_CHARS = "0123456789abcdefghijklmnopqrstuvwxyz".toCharArray();

    /** 不补 '=' 填充的 Base32 编码器，线程安全可复用 */
    private static final Base32 BASE32_NO_PAD = new Base32((byte) -1);

    public static String generateTraceId() {
        return "zg-" + encode(System.currentTimeMillis()) + "-" + randomSuffix(4);
    }

    public static void set(String traceId, String sessionId) {
        if (traceId != null) {
            MDC.put(MDC_KEY, traceId);
        }
        if (sessionId != null) {
            MDC.put(SESSION_ID_KEY, sessionId);
        }
    }

    public static String current() {
        return MDC.get(MDC_KEY);
    }

    public static String currentSessionId() {
        return MDC.get(SESSION_ID_KEY);
    }

    public static void clear() {
        MDC.remove(MDC_KEY);
        MDC.remove(SESSION_ID_KEY);
    }

    /**
     * 包装任务：在【调用 wrap 的线程】立即快照当前上下文，闭包只捕获已取好的值，
     * 避免工作线程运行时才读 MDC 而拿到 null 或残留值。
     */
    public static Runnable wrap(Runnable task) {
        // 关键：快照发生在提交线程，而非工作线程
        final String traceId = current() != null ? current() : generateTraceId();
        final String sessionId = currentSessionId() != null ? currentSessionId() : "session-UNKNOWN";

        return () -> {
            // 记录工作线程原有上下文，便于结束后精确恢复（嵌套场景安全）
            Map<String, String> previous = MDC.getCopyOfContextMap();
            set(traceId, sessionId);
            try {
                task.run();
            } finally {
                if (previous != null) {
                    MDC.setContextMap(previous);
                } else {
                    clear();
                }
            }
        };
    }

    /** 把时间戳编码为不含 '=' 的 Base32 字符串（大写 A-Z、2-7） */
    public static String encode(long timestamp) {
        return BASE32_NO_PAD.encodeToString(String.valueOf(timestamp).getBytes(StandardCharsets.UTF_8));
    }

    public static String encode(Number num) {
        return encode(num.longValue());
    }

    /** 轻量随机后缀：ThreadLocalRandom 无锁，避免 UUID.randomUUID 的同步开销 */
    private static String randomSuffix(int len) {
        StringBuilder sb = new StringBuilder(len);
        ThreadLocalRandom rnd = ThreadLocalRandom.current();
        for (int i = 0; i < len; i++) {
            sb.append(RANDOM_CHARS[rnd.nextInt(RANDOM_CHARS.length)]);
        }
        return sb.toString();
    }
}