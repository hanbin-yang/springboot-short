package com.xiandou.utils.ast;

import org.junit.jupiter.api.Test;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

class LogPatternIndexTest {

    private static Map<String, Object> log(String message, String level) {
        Map<String, Object> source = new HashMap<>();
        source.put("@timestamp", "2026-11-28T23:05:30.319+08:00");
        source.put("appid", "10086");
        source.put("subapp", "web-service");
        source.put("loglevel", level);
        source.put("message", message);
        return source;
    }

    @Test
    void candidateSelectionKeepsExactSemantics() {
        Map<String, String> patterns = new LinkedHashMap<>();
        patterns.put("a", "message:\"Unable to connect\" AND loglevel:WARN");
        patterns.put("b", "message:\"Unable to connect\" AND NOT loglevel:INFO");
        patterns.put("c", "\"ClosedChannelException\"");            // 裸词 → message
        patterns.put("d", "subapp:web-service OR appid:99999");       // 无必选词条 → 始终候选
        patterns.put("e", "loglevel:ERROR");
        LogPatternIndex index = new LogPatternIndex(patterns);

        Map<String, Object> log = log("Unable to connect to redis: ClosedChannelException", "WARN");
        List<String> expected = new ArrayList<>();
        for (Map.Entry<String, String> e : patterns.entrySet()) {
            if (DslMatcher.matches(log, e.getValue())) {
                expected.add(e.getKey());
            }
        }
        List<String> actual = index.match(log);
        assertTrue(actual.containsAll(expected) && expected.containsAll(actual),
                "候选筛选结果应与逐条精确匹配一致: expected=" + expected + " actual=" + actual);
        assertTrue(actual.contains("a"));
        assertTrue(actual.contains("c"));
        assertTrue(actual.contains("d"));
        assertFalse(actual.contains("e"));

        // NOT 分支必须生效
        Map<String, Object> infoLog = log("Unable to connect", "INFO");
        assertFalse(index.match(infoLog).contains("b"));
    }

    @Test
    void minusExclusionInIndex() {
        Map<String, String> patterns = new LinkedHashMap<>();
        patterns.put("keep", "message:\"connect\" -subapp:\"admin\"");
        patterns.put("drop", "message:\"connect\" -subapp:\"web-service\"");
        LogPatternIndex index = new LogPatternIndex(patterns);

        assertEquals(List.of("keep"), index.match(log("unable to connect", "WARN")));

        Map<String, Object> adminLog = log("unable to connect", "WARN");
        adminLog.put("subapp", "admin-service");
        assertEquals(List.of("drop"), index.match(adminLog));
    }

    @Test
    void chinesePatternsInIndex() {
        Map<String, String> patterns = new LinkedHashMap<>();
        patterns.put("fail", "message:\"失败了\" AND subapp:\"订单服务\"");
        patterns.put("ok", "message:\"成功了\"");
        LogPatternIndex index = new LogPatternIndex(patterns);

        Map<String, Object> log = log("订单服务调用失败：连接超时，失败了两次", "WARN");
        log.put("subapp", "订单服务");
        assertEquals(List.of("fail"), index.match(log));
        assertTrue(index.match(log("一切正常", "INFO")).isEmpty());
    }

    @Test
    void unindexedTermsStillVerified() {
        // 每策略只选 2 个筛选词，第三个 message 词条不在索引里，必须回退到字符串匹配
        Map<String, String> patterns = new LinkedHashMap<>();
        patterns.put("p", "message:\"alpha\" AND message:\"beta\" AND message:\"gamma\"");
        LogPatternIndex index = new LogPatternIndex(patterns);

        assertEquals(List.of("p"), index.match(log("alpha beta gamma", "WARN")));
        assertTrue(index.match(log("alpha beta", "WARN")).isEmpty());
    }

    @Test
    void indexTermCapFallsBackToLocalArrays() {
        int old = LogPatternIndex.getMaxIndexTerms();
        try {
            LogPatternIndex.setMaxIndexTerms(1);
            Map<String, String> patterns = new LinkedHashMap<>();
            patterns.put("a", "message:\"alpha\" AND loglevel:WARN");
            patterns.put("b", "message:\"beta\" AND loglevel:WARN");
            LogPatternIndex index = new LogPatternIndex(patterns);

            assertEquals(List.of("a"), index.match(log("alpha here", "WARN")));
            assertEquals(List.of("b"), index.match(log("beta here", "WARN")));
            assertTrue(index.match(log("nothing special", "WARN")).isEmpty());
        } finally {
            LogPatternIndex.setMaxIndexTerms(old);
        }
    }

    @Test
    void manyStrategiesOnlyVerifyCandidates() {
        Map<String, String> patterns = new LinkedHashMap<>();
        for (int i = 0; i < 500; i++) {
            patterns.put("s" + i, "message:\"token" + i + "-xyz\" AND loglevel:WARN");
        }
        LogPatternIndex index = new LogPatternIndex(patterns);

        Map<String, Object> log = log("some log token237-xyz here", "WARN");
        assertEquals(List.of("s237"), index.match(log));

        Map<String, Object> miss = log("nothing special", "WARN");
        assertTrue(index.match(miss).isEmpty());
    }

    @Test
    void fiftyAndTermsStillWork() {
        StringBuilder pattern = new StringBuilder();
        StringBuilder message = new StringBuilder();
        for (int i = 0; i < 50; i++) {
            if (i > 0) {
                pattern.append(" AND ");
            }
            pattern.append("message:\"term").append(i).append("-abcdef\"");
            message.append(" term").append(i).append("-abcdef");
        }
        Map<String, Object> log = log(message.toString(), "WARN");
        assertTrue(DslMatcher.matches(log, pattern.toString()));

        Map<String, String> patterns = new LinkedHashMap<>();
        patterns.put("long", pattern.toString());
        assertEquals(List.of("long"), new LogPatternIndex(patterns).match(log));

        Map<String, Object> missing = log(message.substring(0, message.length() - 8), "WARN");
        assertFalse(DslMatcher.matches(missing, pattern.toString()));
        assertTrue(new LogPatternIndex(patterns).match(missing).isEmpty());
    }

    @Test
    void prefilterRunsBeforeMessageAutomaton() throws Exception {
        // 编译期必须把非 message 字段的 AND 必选词条收进前置过滤列表
        Map<String, String> patterns = new LinkedHashMap<>();
        patterns.put("p", "message:\"token0\" AND message:\"token1\" AND message:\"token2\" "
                + "AND subapp:\"web-service\" AND loglevel:\"WARN\"");
        LogPatternIndex index = new LogPatternIndex(patterns);
        PatternCompiler.clearCache();
        DslMatcher.matches(log("token0 token1 token2", "WARN"), patterns.get("p"));

        java.lang.reflect.Field cacheField = PatternCompiler.class.getDeclaredField("CACHE");
        cacheField.setAccessible(true);
        Map<?, ?> cache = (Map<?, ?>) cacheField.get(null);
        Object compiled = cache.get(patterns.get("p"));
        java.lang.reflect.Field prefilterField = compiled.getClass().getDeclaredField("prefilterTerms");
        prefilterField.setAccessible(true);
        Object[] prefilterTerms = (Object[]) prefilterField.get(compiled);
        assertEquals(2, prefilterTerms.length, "只有 subapp 和 loglevel 两个非 message 必选词条应进入前置过滤");

        Map<String, Object> log = log("token0 token1 token2", "WARN");
        log.put("subapp", "batch-service");
        assertFalse(index.match(log).contains("p"));
        assertTrue(index.match(log("token0 token1 token2", "ERROR")).isEmpty());
    }
}
