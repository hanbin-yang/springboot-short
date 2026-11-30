package com.xiandou.utils.ast;

import org.junit.jupiter.api.Test;

import java.lang.reflect.Array;
import java.lang.reflect.Field;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Random;
import java.util.concurrent.ConcurrentHashMap;

import static org.junit.jupiter.api.Assertions.assertEquals;

/**
 * 自动机压力差分测试。
 *
 * <p>对同一批复杂表达式，分别用"自动机路径"和"逐词 contains 路径"求值并逐条比对。
 * 后者通过反射临时摘掉编译产物里的自动机得到，语义等价于阈值设成无穷大。
 * 覆盖深层嵌套、多组 AND/OR、NOT / - 前缀、重复词条、子串互相包含、中文、混合字段等场景。</p>
 */
class AutomatonStressTest {

    /** 故意选大量互相包含的词条（a⊂ab⊂abc, b⊂bc, error⊂errors, warn⊂warning, time⊂timeout）。 */
    private static final String[] WORDS = {
            "a", "ab", "abc", "b", "bc", "c",
            "error", "errors", "warn", "warning", "timeout", "time", "out"
    };

    private static final String[] CN_WORDS = {
            "失败", "错误", "超时", "订单", "支付", "连接", "断开", "重试", "拒绝", "警告", "异常"
    };

    /** 构造 30+ 种复杂表达式；除末尾几个特例外，message 词条数都 > 8 以触发自动机。 */
    private static List<String> patterns() {
        List<String> ps = new ArrayList<>();
        String w = String.join(" AND ", andTerms(WORDS, 0, 10));
        ps.add("message:" + quote(String.valueOf(WORDS[0]))
                + " AND " + String.join(" AND ", fieldTerms(WORDS, 1, 10)));

        // 1. 纯 AND / 纯 OR
        ps.add(join(" AND ", fieldTerms(WORDS, 0, 10)));
        ps.add(join(" OR ", fieldTerms(WORDS, 0, 10)));

        // 2. AND + 单个 OR 组
        ps.add("message:\"a\" AND \"b\" AND c AND (message:\"error\" OR message:\"errors\")"
                + " AND warn AND warning AND timeout AND time AND out");

        // 3. 多个 OR 组串联
        ps.add("(message:\"a\" OR message:\"b\") AND (message:\"c\" OR message:\"error\")"
                + " AND (message:\"errors\" OR message:\"warn\")"
                + " AND (message:\"warning\" OR message:\"timeout\") AND time AND out");

        // 4. 嵌套括号
        ps.add("((message:\"a\" OR message:\"b\") AND (message:\"c\" OR (message:\"error\" AND message:\"errors\")))"
                + " AND warn AND warning AND timeout AND time AND out");

        // 5. NOT 散布在 AND 链
        ps.add("message:\"a\" AND -message:\"b\" AND c AND NOT message:\"error\""
                + " AND errors AND warn AND warning AND timeout AND time AND out");

        // 6. NOT 包裹整个 OR 组
        ps.add("-(message:\"a\" OR message:\"b\") AND c AND error AND errors"
                + " AND warn AND warning AND timeout AND time AND out");

        // 7. OR 分支里含 NOT
        ps.add("message:\"a\" AND (message:\"b\" OR NOT message:\"c\") AND error"
                + " AND errors AND warn AND warning AND timeout AND time AND out");

        // 8. OR 链里混 NOT
        ps.add("message:\"a\" OR -message:\"b\" OR message:\"c\" OR NOT message:\"error\""
                + " OR errors OR warn OR warning OR timeout OR time OR out");

        // 9. 重复词条
        ps.add("message:\"a\" AND message:\"a\" AND message:\"b\" AND message:\"b\""
                + " AND c AND error AND errors AND warn AND warning AND timeout AND time");

        // 10. 同一词同时出现在 AND 和 NOT（恒假）
        ps.add("message:\"a\" AND -message:\"a\" AND b AND c AND error"
                + " AND errors AND warn AND warning AND timeout AND time AND out");

        // 11. 裸词 + 字段词混合
        ps.add("message:\"a\" AND \"b\" AND (message:\"c\" OR \"error\") AND errors"
                + " AND warn AND warning AND timeout AND time AND out");

        // 12. 混合其他字段（前置过滤路径）
        ps.add("loglevel:\"WARN\" AND subapp:\"web\" AND message:\"a\" AND b AND c"
                + " AND error AND errors AND warn AND warning AND timeout AND time AND out");

        // 13. 其他字段出现在 OR / NOT 中
        ps.add("(loglevel:\"WARN\" OR subapp:\"web\") AND message:\"a\" AND b AND c"
                + " AND -appid:\"123\" AND error AND errors AND warn AND warning AND timeout");

        // 14. 大写词条（大小写折叠）
        ps.add("message:\"A\" AND \"B\" AND \"C\" AND message:\"ERROR\""
                + " AND \"ERRORS\" AND \"WARN\" AND \"WARNING\" AND \"TIMEOUT\" AND \"TIME\"");

        // 15. 大小写混合
        ps.add("message:\"a\" AND \"Bc\" AND \"c\" AND message:\"Error\""
                + " AND \"errors\" AND \"WARN\" AND \"warning\" AND \"timeout\" AND \"Time\"");

        // 16. 中文 AND
        ps.add("message:\"失败\" AND \"错误\" AND message:\"超时\" AND \"订单\""
                + " AND \"支付\" AND message:\"连接\" AND \"断开\" AND \"重试\" AND \"拒绝\" AND \"警告\"");

        // 17. 中文 OR + NOT
        ps.add("message:\"失败\" AND (message:\"超时\" OR message:\"异常\")"
                + " AND -message:\"支付\" AND \"订单\" AND \"连接\" AND \"断开\""
                + " AND \"重试\" AND \"拒绝\" AND \"警告\" AND \"错误\"");

        // 18. 引号内带空格的短语
        ps.add("message:\"a b\" AND \"error warn\" AND message:\"time out\""
                + " AND c AND errors AND warning AND timeout AND ab AND bc");

        // 19. 短词与长词混合（子串命中）
        ps.add("message:\"err\" AND \"errors\" AND message:\"war\" AND \"warning\""
                + " AND \"time\" AND \"timeout\" AND a AND ab AND abc AND bc");

        // 20. 前缀 / 后缀关系
        ps.add("message:\"abc\" AND \"bc\" AND message:\"ab\" AND \"a\""
                + " AND error AND errors AND warn AND warning AND timeout AND time");

        // 21. 感叹号 NOT
        ps.add("!message:\"a\" AND message:\"b\" AND !message:\"c\" AND error"
                + " AND errors AND warn AND warning AND timeout AND time AND out");

        // 22. 三层括号 + OR 嵌套
        ps.add("(((message:\"a\" OR message:\"b\") OR (message:\"c\" AND message:\"error\"))"
                + " AND ((message:\"errors\" OR message:\"warn\") AND (message:\"warning\" OR message:\"timeout\")))"
                + " AND time AND out");

        // 23. OR 组全员 NOT
        ps.add("message:\"a\" AND (-message:\"b\" OR -message:\"c\")"
                + " AND error AND errors AND warn AND warning AND timeout AND time AND out");

        // 24. 重复 OR 分支
        ps.add("(message:\"a\" OR message:\"a\" OR message:\"b\")"
                + " AND (message:\"c\" OR message:\"c\")"
                + " AND error AND errors AND warn AND warning AND timeout AND time");

        // 25. 字段重复 + 词重复
        ps.add("message:\"a\" AND message:\"a\" AND message:\"a\""
                + " AND (message:\"b\" OR message:\"b\" OR message:\"c\")"
                + " AND error AND errors AND warn AND warning AND timeout");

        // 26. 短文本路径（阈值以下，对照组）
        ps.add("message:\"a\" AND message:\"b\" AND message:\"c\"");

        // 27. 混合中文与英文
        ps.add("message:\"失败\" AND \"error\" AND message:\"超时\" AND \"warn\""
                + " AND \"订单\" AND message:\"timeout\" AND \"重试\" AND \"out\" AND \"ab\"");

        // 28. 单个 NOT 加长 AND（NOT 词条不出现）
        ps.add("message:\"a\" AND b AND c AND error AND errors AND warn"
                + " AND warning AND timeout AND time AND out AND -message:\"never\"");

        // 29. NOT 在末尾且命中
        ps.add("message:\"a\" AND b AND c AND error AND errors AND warn"
                + " AND warning AND timeout AND time AND out AND -message:\"a\"");

        // 30. 全 OR 但含重复与 NOT
        ps.add("message:\"a\" OR message:\"a\" OR -message:\"b\" OR message:\"c\""
                + " OR error OR errors OR warn OR warning OR timeout OR time");

        return ps;
    }

    /**
     * 每条表达式配 600 条日志：随机子集 + 全词命中 + 无命中 + 针对性边界，
     * 长短文本各半，中文/英文/大小写混合，保证 true/false 两种结果都被大量覆盖。
     */
    private static List<Map<String, Object>> logs(Random rnd) {
        List<Map<String, Object>> result = new ArrayList<>(600);
        String[] alphabet = new String[WORDS.length + CN_WORDS.length + 3];
        System.arraycopy(WORDS, 0, alphabet, 0, WORDS.length);
        System.arraycopy(CN_WORDS, 0, alphabet, WORDS.length, CN_WORDS.length);
        alphabet[alphabet.length - 3] = "never";
        alphabet[alphabet.length - 2] = "A";
        alphabet[alphabet.length - 1] = "ERROR";
        String allEn = String.join(" ", WORDS) + " " + String.join(" ", CN_WORDS);
        String allUpper = String.join(" ", WORDS).toUpperCase();

        for (int n = 0; n < 600; n++) {
            StringBuilder text = new StringBuilder();
            if (n % 100 == 0) {
                text.append(allEn);                       // 全命中
            } else if (n % 100 == 1) {
                text.append(allUpper);                    // 全大写命中
            } else if (n % 100 == 2) {
                text.append("never zzz");                 // 全不命中
            } else if (n % 100 == 3) {
                text.append(WORDS[0]).append(' ').append(WORDS[1]); // 首词命中
            } else if (n % 100 == 4) {
                text.append(WORDS[WORDS.length - 1]);     // 末词命中
            } else {
                int count = rnd.nextInt(14);
                for (int i = 0; i < count; i++) {
                    text.append(alphabet[rnd.nextInt(alphabet.length)]).append(' ');
                }
            }
            int len = (n % 2 == 0) ? 200 : 8000;
            while (text.length() < len) {
                text.append('z');
            }
            Map<String, Object> log = new HashMap<>();
            log.put("message", text.toString());
            log.put("loglevel", rnd.nextBoolean() ? "WARN" : "ERROR");
            log.put("subapp", rnd.nextBoolean() ? "web" : "batch");
            log.put("appid", rnd.nextBoolean() ? "123" : "456");
            result.add(log);
        }
        return result;
    }

    @Test
    void automatonMatchesDirectContainsOnAllComplexCombinations() throws Exception {
        List<String> patterns = patterns();
        List<Map<String, Object>> logs = logs(new Random(20261130L));
        int checks = 0;
        int automatonCount = 0;
        int trueResults = 0;

        for (String pattern : patterns) {
            AutomatonState state = AutomatonState.capture(pattern);
            if (state.hasAutomaton()) {
                automatonCount++;
            }
            try {
                for (Map<String, Object> log : logs) {
                    state.enable();
                    boolean withAutomaton = DslMatcher.matches(log, pattern);
                    state.disable();
                    boolean withoutAutomaton = DslMatcher.matches(log, pattern);
                    assertEquals(withoutAutomaton, withAutomaton,
                            "pattern=" + pattern + " log=" + log.get("message").toString().substring(0, 40));
                    if (withAutomaton) {
                        trueResults++;
                    }
                    checks++;
                }
            } finally {
                state.restore();
            }
        }

        assertEquals(32, patterns.size());
        // 确保绝大多数用例真的走了自动机，否则差分测试没有覆盖目标路径
        org.junit.jupiter.api.Assertions.assertTrue(automatonCount >= 28,
                "触发自动机的表达式数量不足: " + automatonCount + "/" + patterns.size());
        org.junit.jupiter.api.Assertions.assertTrue(trueResults > checks / 10,
                "命中样本太少，测试覆盖不足: " + trueResults + "/" + checks);
        System.out.println("Automaton stress: " + patterns.size() + " patterns x "
                + logs.size() + " logs = " + checks + " differential checks, "
                + automatonCount + " patterns used automaton, " + trueResults + " true results");
    }

    /** 反射摘掉/恢复自动机，得到逐词 contains 的语义基准。 */
    private static final class AutomatonState {
        private final Object compiled;
        private final Field fieldsField;
        private final Object[] originalFields;
        private final Object emptyFields;
        private final List<Field> automatonFields = new ArrayList<>();
        private final List<Object> originalAutomata = new ArrayList<>();

        private AutomatonState(Object compiled, Field fieldsField, Object[] originalFields) {
            this.compiled = compiled;
            this.fieldsField = fieldsField;
            this.originalFields = originalFields;
            this.emptyFields = Array.newInstance(fieldsField.getType().getComponentType(), 0);
            for (Object fm : originalFields) {
                try {
                    Field af = fm.getClass().getDeclaredField("automaton");
                    af.setAccessible(true);
                    automatonFields.add(af);
                    originalAutomata.add(af.get(fm));
                } catch (ReflectiveOperationException e) {
                    throw new IllegalStateException(e);
                }
            }
        }

        static AutomatonState capture(String pattern) throws Exception {
            Map<String, Object> probe = new HashMap<>();
            probe.put("message", "probe");
            DslMatcher.matches(probe, pattern);
            Field cacheField = PatternCompiler.class.getDeclaredField("CACHE");
            cacheField.setAccessible(true);
            @SuppressWarnings("unchecked")
            ConcurrentHashMap<String, Object> cache =
                    (ConcurrentHashMap<String, Object>) cacheField.get(null);
            Object compiled = cache.get(pattern);
            Field fieldsField = compiled.getClass().getDeclaredField("automatonFields");
            fieldsField.setAccessible(true);
            return new AutomatonState(compiled, fieldsField, (Object[]) fieldsField.get(compiled));
        }

        boolean hasAutomaton() {
            return originalFields.length > 0;
        }

        void enable() throws Exception {
            fieldsField.set(compiled, originalFields);
            for (int i = 0; i < automatonFields.size(); i++) {
                automatonFields.get(i).set(originalFields[i], originalAutomata.get(i));
            }
        }

        void disable() throws Exception {
            fieldsField.set(compiled, emptyFields);
            for (int i = 0; i < automatonFields.size(); i++) {
                automatonFields.get(i).set(originalFields[i], null);
            }
        }

        void restore() throws Exception {
            enable();
        }
    }

    private static String join(String sep, List<String> terms) {
        return String.join(sep, terms);
    }

    private static List<String> fieldTerms(String[] words, int from, int to) {
        List<String> terms = new ArrayList<>();
        for (int i = from; i < to; i++) {
            terms.add("message:" + quote(words[i]));
        }
        return terms;
    }

    private static List<String> andTerms(String[] words, int from, int to) {
        return fieldTerms(words, from, to);
    }

    private static String quote(String s) {
        return "\"" + s + "\"";
    }
}
