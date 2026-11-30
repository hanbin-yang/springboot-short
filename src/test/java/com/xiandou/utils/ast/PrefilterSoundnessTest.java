package com.xiandou.utils.ast;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;

import java.lang.reflect.Field;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;

import static org.junit.jupiter.api.Assertions.assertEquals;

/**
 * 差分测试：把「带前置过滤 + OR 快速短路」的结果和「完整求值」的结果逐条对比。
 *
 * <p>完整求值通过反射把 CompiledPattern 的 prefilterTerms 清空、fastOrTerm 置 null 得到，
 * 它不做任何提前返回，是语义基准。两者若有差异，说明前置过滤漏掉了某种字段组合。</p>
 */
class PrefilterSoundnessTest {

    @AfterEach
    void clear() {
        PatternCompiler.clearCache();
    }

    private static Map<String, Object> log(String message, String subapp, String loglevel, String appid) {
        Map<String, Object> m = new HashMap<>();
        m.put("message", message);
        m.put("subapp", subapp);
        m.put("loglevel", loglevel);
        m.put("appid", appid);
        return m;
    }

    /** 关闭某条策略的前置过滤和 OR 快速短路，得到完整求值版本 */
    @SuppressWarnings("unchecked")
    private static void disableShortcuts(String pattern) throws Exception {
        Field cacheField = PatternCompiler.class.getDeclaredField("CACHE");
        cacheField.setAccessible(true);
        ConcurrentHashMap<String, Object> cache =
                (ConcurrentHashMap<String, Object>) cacheField.get(null);
        Object compiled = cache.get(pattern);

        Field prefilterField = compiled.getClass().getDeclaredField("prefilterTerms");
        prefilterField.setAccessible(true);
        prefilterField.set(compiled, java.lang.reflect.Array.newInstance(
                prefilterField.getType().getComponentType(), 0));

        Field fastOrField = compiled.getClass().getDeclaredField("fastOrTerm");
        fastOrField.setAccessible(true);
        fastOrField.set(compiled, null);
    }

    @Test
    void prefilterNeverChangesResult() throws Exception {
        List<String> patterns = List.of(
                // 典型 AND：非 message 字段必选
                "message:\"alpha\" AND subapp:\"web\" AND loglevel:\"WARN\"",
                // 非 message 字段纯 OR：单个字段失败不能提前返回
                "subapp:\"web\" OR loglevel:\"WARN\"",
                // AND + OR 组合：OR 分支内的字段不能前置
                "message:\"alpha\" AND (subapp:\"web\" OR loglevel:\"WARN\")",
                // AND + NOT：NOT 分支不能前置
                "message:\"alpha\" AND NOT subapp:\"batch\"",
                // OR + AND：左侧 AND 链的字段对整体不是必选
                "(subapp:\"web\" AND loglevel:\"WARN\") OR message:\"alpha\"",
                // NOT 包裹 OR
                "NOT (subapp:\"batch\" OR loglevel:\"ERROR\") AND message:\"alpha\"",
                // OR 嵌套 AND
                "subapp:\"web\" OR (message:\"alpha\" AND loglevel:\"WARN\")",
                // AND + OR（同字段多值）
                "message:\"alpha\" AND subapp:\"web\" AND (loglevel:\"WARN\" OR loglevel:\"ERROR\")",
                // AND + NOT 包裹 AND
                "message:\"alpha\" AND NOT (subapp:\"batch\" AND loglevel:\"ERROR\")",
                // message 的 OR + 字段 AND
                "(message:\"alpha\" OR message:\"beta\") AND subapp:\"web\"",
                // 深层嵌套
                "((subapp:\"web\" AND loglevel:\"WARN\") OR appid:\"10086\") AND message:\"alpha\"",
                // 只有 NOT 字段
                "message:\"alpha\" AND NOT loglevel:\"ERROR\"",
                // 字段既出现在 AND 又出现在 OR
                "subapp:\"web\" AND (subapp:\"web\" OR message:\"alpha\")",
                // 三个字段 AND + message 在 OR 里
                "loglevel:\"WARN\" AND appid:\"10086\" AND (message:\"alpha\" OR subapp:\"web\")",
                // - 前缀的 NOT 与隐式 AND
                "message:\"alpha\" -subapp:\"batch\"",
                "subapp:\"web\" -loglevel:\"ERROR\"",
                "message:\"alpha\" OR -subapp:\"web\""
        );

        List<Map<String, Object>> logs = new ArrayList<>();
        String[] messages = {"alpha", "beta", "nothing", ""};
        String[] subapps = {"web", "web-service", "batch", ""};
        String[] levels = {"WARN", "ERROR", "INFO", ""};
        String[] appids = {"10086", "99999", ""};
        for (String message : messages) {
            for (String subapp : subapps) {
                for (String level : levels) {
                    for (String appid : appids) {
                        logs.add(log(message, subapp, level, appid));
                    }
                }
            }
        }

        for (String pattern : patterns) {
            // 先编译并缓存
            DslMatcher.matches(logs.get(0), pattern);
            // 保存带优化的结果
            List<Boolean> optimized = new ArrayList<>();
            for (Map<String, Object> log : logs) {
                optimized.add(DslMatcher.matches(log, pattern));
            }
            // 关闭优化后再跑一遍
            disableShortcuts(pattern);
            for (int i = 0; i < logs.size(); i++) {
                boolean reference = DslMatcher.matches(logs.get(i), pattern);
                assertEquals(reference, optimized.get(i),
                        "前置过滤改变了结果: pattern=" + pattern + " log=" + logs.get(i));
            }
            PatternCompiler.clearCache();
        }
    }
}
