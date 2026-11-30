package com.xiandou.utils.ast;

import org.junit.jupiter.api.Test;

import java.lang.reflect.Field;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** 多组 AND / OR / NOT 混合时，message 词条合并策略的正确性回归测试。 */
class ComplexPatternTest {

    /** 1 个 AND 词条 + 1 个裸词 + 1 组 OR + 8 个 AND 词条 = 10 个 message 词条 */
    private static final String PATTERN = "message:\"a\" AND \"BDC\" AND (message:\"dc\" OR message:\"ddfs\")"
            + " AND message:\"df\" AND message:\"token5\" AND message:\"token6\""
            + " AND message:\"token7\" AND message:\"token8\" AND message:\"token9\"";

    private static final String[] TERMS = {
            "a", "bdc", "dc", "ddfs", "df",
            "token5", "token6", "token7", "token8", "token9"
    };

    @Test
    void allMessageTermsAcrossAndOrShareOneAutomaton() throws Exception {
        AutomatonInfo info = inspect(PATTERN);
        assertEquals(1, info.automata, "多组 AND/OR 应合并为同一个 message 自动机");
        assertEquals(10, info.automatonTerms, "AND 与 OR 分支内的词条都应进入该自动机");
        assertEquals(10, info.totalSlots);
    }

    @Test
    void notAndOtherFieldsDoNotCreateExtraAutomata() throws Exception {
        AutomatonInfo withNot = inspect(PATTERN + " AND -message:\"excluded\"");
        assertEquals(1, withNot.automata);
        assertEquals(11, withNot.automatonTerms, "NOT 分支的词条也要进自动机，否则无法判定取反");

        AutomatonInfo mixed = inspect("subapp:\"web\" AND " + PATTERN);
        assertEquals(1, mixed.automata, "非 message 字段不建自动机");
        assertEquals(10, mixed.automatonTerms);
        assertEquals(11, mixed.totalSlots, "非 message 词条独占一个 slot");
    }

    @Test
    void mergedAutomatonPreservesBooleanSemantics() {
        // 期望值以逐词 contains 为准（等价于不建自动机的语义），
        // 覆盖 2^10 种词条出现组合，验证合并后 AND/OR 语义不变。
        for (int mask = 0; mask < (1 << TERMS.length); mask++) {
            String text = buildText(mask, 400);
            Map<String, Object> log = new HashMap<>();
            log.put("message", text);

            boolean a = text.contains("a");
            boolean bdc = text.contains("bdc");
            boolean dc = text.contains("dc");
            boolean ddfs = text.contains("ddfs");
            boolean df = text.contains("df");
            boolean tail = true;
            for (int i = 5; i <= 9; i++) {
                tail &= text.contains("token" + i);
            }
            boolean expected = a && bdc && (dc || ddfs) && df && tail;

            assertEquals(expected, DslMatcher.matches(log, PATTERN),
                    "mask=" + mask + " 语义与逐词 contains 不一致");
        }
    }

    /** OR 分支单独命中即可让整体成立（其余 AND 条件都满足时）。 */
    @Test
    void orBranchAloneCanSatisfyItsGroup() {
        Map<String, Object> log = new HashMap<>();
        StringBuilder text = new StringBuilder("a bdc ddfs df");
        for (int i = 5; i <= 9; i++) {
            text.append(" token").append(i);
        }
        log.put("message", text.toString());

        assertTrue(DslMatcher.matches(log, PATTERN),
                "dc 不出现但 ddfs 出现时，OR 分支成立，整体应命中");
    }

    private static String buildText(int mask, int length) {
        StringBuilder sb = new StringBuilder();
        for (int i = 0; i < TERMS.length; i++) {
            if ((mask & (1 << i)) != 0) {
                sb.append(TERMS[i]).append(' ');
            }
        }
        while (sb.length() < length) {
            sb.append('z');
        }
        return sb.toString();
    }

    private static AutomatonInfo inspect(String pattern) throws Exception {
        Map<String, Object> probe = new HashMap<>();
        probe.put("message", "probe");
        DslMatcher.matches(probe, pattern);

        Field cacheField = PatternCompiler.class.getDeclaredField("CACHE");
        cacheField.setAccessible(true);
        @SuppressWarnings("unchecked")
        ConcurrentHashMap<String, Object> cache =
                (ConcurrentHashMap<String, Object>) cacheField.get(null);
        Object compiled = cache.get(pattern);

        Field afField = compiled.getClass().getDeclaredField("automatonFields");
        afField.setAccessible(true);
        Object[] automatonFields = (Object[]) afField.get(compiled);
        Field slotsField = compiled.getClass().getDeclaredField("totalSlots");
        slotsField.setAccessible(true);

        int automatonTerms = 0;
        for (Object fm : automatonFields) {
            Field af = fm.getClass().getDeclaredField("automaton");
            af.setAccessible(true);
            Object automaton = af.get(fm);
            Field termsField = automaton.getClass().getDeclaredField("terms");
            termsField.setAccessible(true);
            automatonTerms += ((List<?>) termsField.get(automaton)).size();
        }
        return new AutomatonInfo(automatonFields.length, automatonTerms, slotsField.getInt(compiled));
    }

    private static final class AutomatonInfo {
        final int automata;
        final int automatonTerms;
        final int totalSlots;

        AutomatonInfo(int automata, int automatonTerms, int totalSlots) {
            this.automata = automata;
            this.automatonTerms = automatonTerms;
            this.totalSlots = totalSlots;
        }
    }
}
