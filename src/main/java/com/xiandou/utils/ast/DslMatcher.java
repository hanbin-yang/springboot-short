package com.xiandou.utils.ast;

import java.util.Arrays;
import java.util.Map;

/**
 * DSL 策略匹配引擎：用 Elasticsearch query_string 风格的策略匹配 Kafka 日志（对外入口）。
 *
 * <p>支持的语法：</p>
 * <ul>
 *     <li>{@code field:"一段文本"}、{@code field:word}：字段值"包含"该文本即命中，忽略大小写</li>
 *     <li>{@code "一段文本"}、{@code word}：不写字段时默认匹配 {@code message} 字段</li>
 *     <li>{@code AND / OR / NOT}（等价 {@code && / || / !}）与 {@code ()} 分组；
 *         {@code -} 前缀与 {@code NOT} 等价，如 {@code -message:"error"} 等同 {@code NOT message:"error"}</li>
 *     <li>优先级：{@code NOT > AND > OR}，与 Lucene/ES query_string 一致；
 *         否定子句前可省略 AND，如 {@code message:"connect" -subapp:"admin"}</li>
 * </ul>
 *
 * <p>本类只负责匹配流程编排与线程缓冲复用；词法/语法/AST/编译分别在
 * {@link DslLexer} / {@link DslParser} / {@link DslAst} / {@link PatternCompiler} 中，
 * 编译产物见 {@link CompiledPattern}，词条命中查询见 {@link MatchContext}。</p>
 *
 * <p>如果需要同时匹配一个项目下的 2000+ 条策略，请配合 {@link LogPatternIndex} 使用，
 * 它实现了 ES percolator 的"候选策略倒排索引 + 精确验证"两阶段流程。</p>
 */
public final class DslMatcher {

    /**
     * 批量索引复用消息字段扫描结果用：给定已转成小写的词条，返回它是否出现。
     * 返回 -1 表示该词条不在索引扫描范围内，调用方需回退到字符串包含匹配。
     */
    interface MessageTermHits {
        int hit(String lowerTerm);
    }

    /**
     * 单条策略超过该词条数时不再放进线程缓冲，改为本次匹配临时分配。
     * 默认 8192：按 2 字节/slot 算，单线程最多常驻约 16KB；200 个消费线程约 3.2MB。
     * 可用 JVM 参数 -Dxiandou.ast.maxBufferSlots=N 或 setMaxBufferSlots 调整。
     */
    private static volatile int maxBufferSlots =
            Integer.getInteger("xiandou.ast.maxBufferSlots", 8192);

    /**
     * 每次匹配要用的临时数组按线程复用，避免 2000 条/s 的日志流里每条都新建 boolean[]。
     * 数组只增不减；同一线程内不会重入，因此不存在并发覆盖问题。
     */
    private static final ThreadLocal<MatchBuffers> BUFFERS = ThreadLocal.withInitial(MatchBuffers::new);

    private DslMatcher() {
    }

    /** 当前线程复用缓冲区的词条数上限 */
    public static int getMaxBufferSlots() {
        return maxBufferSlots;
    }

    /** 调整复用上限；必须在 1 以上，通常不需要改 */
    public static void setMaxBufferSlots(int slots) {
        if (slots < 1) {
            throw new IllegalArgumentException("maxBufferSlots must be >= 1");
        }
        maxBufferSlots = slots;
    }

    private static final class MatchBuffers {
        private boolean[] hits = new boolean[64];
        private byte[] directState = new byte[64];
        private final MatchContext context = new MatchContext();
    }

    /** 取一块按 slots 清零的上下文；超长策略走临时数组，不撑大线程缓冲 */
    private static MatchContext acquireContext(Map<String, Object> source, int slots,
                                               DslMatcher.MessageTermHits messageHits) {
        MatchBuffers buffers = BUFFERS.get();
        boolean[] hits;
        byte[] directState;
        if (slots > maxBufferSlots) {
            hits = new boolean[slots];
            directState = new byte[slots];
        } else {
            if (buffers.hits.length < slots) {
                int capacity = Math.min(maxBufferSlots, Math.max(slots, buffers.hits.length * 2));
                buffers.hits = new boolean[capacity];
                buffers.directState = new byte[capacity];
            } else if (buffers.directState.length < slots) {
                buffers.directState = new byte[buffers.hits.length];
            }
            Arrays.fill(buffers.hits, 0, slots, false);
            Arrays.fill(buffers.directState, 0, slots, (byte) 0);
            hits = buffers.hits;
            directState = buffers.directState;
        }
        MatchContext ctx = buffers.context;
        ctx.reset(source, hits, directState, messageHits);
        return ctx;
    }

    /**
     * 判断一条日志是否匹配用户配置的策略。
     *
     * @param source     Kafka 日志 JSON 反序列化后的对象，字段如 @timestamp / appid / message / loglevel / subapp
     * @param dslPattern ES query_string 风格策略
     * @return 匹配返回 true；策略为空视为 match_all 返回 true；策略非法或日志为空时返回 false（fail-closed）
     */
    public static boolean matches(Map<String, Object> source, String dslPattern) {
        return matches(source, dslPattern, null);
    }

    /** 供 LogPatternIndex 复用已扫描出的 message 词条命中结果 */
    static boolean matches(Map<String, Object> source, String dslPattern, MessageTermHits messageHits) {
        if (dslPattern == null || dslPattern.trim().isEmpty()) {
            return true;
        }
        if (source == null || source.isEmpty()) {
            return false;
        }
        CompiledPattern compiled = PatternCompiler.getOrCompile(dslPattern);
        if (compiled == null) {
            return false;
        }

        MatchContext ctx = acquireContext(source, compiled.totalSlots, messageHits);
        try {
            // 纯 OR 链快速短路：第一个词条命中就不必扫描自动机。
            if (compiled.fastOrTerm != null && ctx.containsDirect(compiled.fastOrTerm)) {
                return true;
            }

            // 阶段一：先判非 message 字段的必选条件（字符串包含）。
            for (DslAst.TermNode term : compiled.prefilterTerms) {
                if (!ctx.containsDirect(term)) {
                    return false;
                }
            }

            // 阶段二：仅 message 字段做一次自动机扫描；批量索引已扫描过则直接复用其结果
            if (messageHits == null) {
                for (CompiledPattern.FieldMatcher matcher : compiled.automatonFields) {
                    Object value = source.get(matcher.field);
                    if (value == null) {
                        continue;
                    }
                    String text = value instanceof String ? (String) value : String.valueOf(value);
                    matcher.automaton.scan(text, ctx.hitsArray(), matcher.slotOffset);
                }
            }

            // 阶段三：完整布尔求值（非 message 词条复用阶段一的结果）
            return compiled.root.eval(ctx);
        } finally {
            ctx.clearMessageHits();
        }
    }
}
