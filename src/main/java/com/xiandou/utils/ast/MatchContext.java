package com.xiandou.utils.ast;

import java.util.Map;

/**
 * 单次匹配上下文：封装"一条日志 + 一块复用缓冲"，负责词条命中查询。
 *
 * <p>message 字段优先读自动机/批量索引的扫描结果，其他字段走字符串包含；
 * 结果按 slot 缓存，同一个词条在一次匹配里只算一次。由 {@link DslMatcher} 通过 ThreadLocal 复用。</p>
 */
final class MatchContext {

    private Map<String, Object> source;
    private boolean[] hits;
    /** 0=未计算，1=直接匹配失败，2=直接匹配成功；按 TermNode 的 slot 索引 */
    private byte[] directState;
    /** 批量索引扫描结果；非 null 时 message 词条一律读它，不再扫文本 */
    private DslMatcher.MessageTermHits messageHits;

    void reset(Map<String, Object> source, boolean[] hits, byte[] directState,
               DslMatcher.MessageTermHits messageHits) {
        this.source = source;
        this.hits = hits;
        this.directState = directState;
        this.messageHits = messageHits;
    }

    void clearMessageHits() {
        this.messageHits = null;
    }

    /** 供 DslMatcher 阶段二写入自动机扫描结果 */
    boolean[] hitsArray() {
        return hits;
    }

    boolean contains(DslAst.TermNode term) {
        if (messageHits != null && DslAst.DEFAULT_FIELD.equals(term.field)) {
            int hit = messageHits.hit(term.lowerTerm);
            if (hit >= 0) {
                return hit == 1;
            }
            // 该词条没被索引扫描过（每策略只选了 2 个筛选词），回退到字符串包含
            return containsDirect(term);
        }
        CompiledPattern.FieldMatcher matcher = term.matcher;
        if (matcher.automaton != null) {
            return hits[term.slot];
        }
        return containsDirect(term);
    }

    /** 不依赖自动机结果，直接做一次字符串包含判断，结果按 slot 缓存 */
    boolean containsDirect(DslAst.TermNode term) {
        if (term.lowerTerm.isEmpty()) {
            return true;
        }
        if (messageHits != null && DslAst.DEFAULT_FIELD.equals(term.field)) {
            int hit = messageHits.hit(term.lowerTerm);
            if (hit >= 0) {
                return hit == 1;
            }
        }
        int slot = term.slot;
        byte state = directState[slot];
        if (state != 0) {
            return state == 2;
        }
        Object value = source.get(term.matcher.field);
        String text = value instanceof String ? (String) value
                : (value == null ? null : String.valueOf(value));
        boolean result = text != null && containsIgnoreCase(text, term.lowerTerm, term.caseFoldNeeded);
        directState[slot] = result ? (byte) 2 : (byte) 1;
        return result;
    }

    /**
     * 忽略大小写的 contains，不产生小写副本。
     * 中文/数字/符号词条没有大小写变体，直接走 JVM 内联的 String.indexOf；
     * 含字母的词条才走首字符过滤 + regionMatches。
     */
    private static boolean containsIgnoreCase(String text, String lowerTerm, boolean caseFoldNeeded) {
        if (lowerTerm.isEmpty()) {
            return true;
        }
        if (!caseFoldNeeded) {
            return text.indexOf(lowerTerm) >= 0;
        }
        int max = text.length() - lowerTerm.length();
        if (max < 0) {
            return false;
        }
        char first = lowerTerm.charAt(0);
        for (int i = 0; i <= max; i++) {
            if (AhoCorasick.LOWER_MAP[text.charAt(i)] == first
                    && text.regionMatches(true, i, lowerTerm, 0, lowerTerm.length())) {
                return true;
            }
        }
        return false;
    }
}
