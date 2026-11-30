package com.xiandou.utils.ast;

import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

/**
 * 大小写不敏感的多模式串匹配自动机（Aho-Corasick）。
 *
 * <p>一次扫描文本即可判断全部词条是否出现，复杂度 O(文本长度 + 状态跳转)，
 * 而不是"每个词条各扫一遍文本"的 O(词条数 × 文本长度)。
 * 构造时所有模式串必须已经转成小写；扫描时逐字符小写后再走状态机。</p>
 *
 * <p>输出写入调用方传入的 boolean 数组，可通过 offset 支持多个字段共用一个结果数组。</p>
 */
final class AhoCorasick {

    /**
     * 全局共享的小写映射，128KB 常量；扫描期用数组读取代替逐字符方法调用。
     * 包级可见：DslMatcher.containsIgnoreCase 的首字符过滤复用同一份表，避免重复分配。
     */
    static final char[] LOWER_MAP = new char[1 << 16];

    static {
        for (int i = 0; i < LOWER_MAP.length; i++) {
            LOWER_MAP[i] = Character.toLowerCase((char) i);
        }
    }

    private List<Map<Character, Integer>> gotoTable = new ArrayList<>();
    private List<Integer> fail = new ArrayList<>();
    private final List<int[]> output = new ArrayList<>();
    private final List<String> terms;

    /** 构建完成后改用数组：扫描期不再装箱 Character，也不走 HashMap.get */
    private char[][] edgeChars;
    private int[][] edgeNext;
    private int[] failArray;

    AhoCorasick(List<String> terms) {
        this.terms = terms;
        gotoTable.add(new HashMap<>());
        fail.add(0);
        output.add(null);
        for (int id = 0; id < terms.size(); id++) {
            add(terms.get(id), id);
        }
        build();
    }

    private void add(String lowerTerm, int id) {
        int state = 0;
        for (int i = 0; i < lowerTerm.length(); i++) {
            char c = lowerTerm.charAt(i);
            Integer next = gotoTable.get(state).get(c);
            if (next == null) {
                next = gotoTable.size();
                gotoTable.get(state).put(c, next);
                gotoTable.add(new HashMap<>());
                fail.add(0);
                output.add(null);
            }
            state = next;
        }
        int[] old = output.get(state);
        if (old == null) {
            output.set(state, new int[]{id});
        } else {
            int[] merged = Arrays.copyOf(old, old.length + 1);
            merged[old.length] = id;
            output.set(state, merged);
        }
    }

    /** BFS 构造失败指针，并把失败节点的输出继承到当前节点 */
    private void build() {
        ArrayDeque<Integer> queue = new ArrayDeque<>();
        for (Integer child : gotoTable.get(0).values()) {
            queue.add(child);
        }
        while (!queue.isEmpty()) {
            int state = queue.poll();
            for (Map.Entry<Character, Integer> entry : gotoTable.get(state).entrySet()) {
                char c = entry.getKey();
                int child = entry.getValue();
                int fallback = fail.get(state);
                while (fallback != 0 && !gotoTable.get(fallback).containsKey(c)) {
                    fallback = fail.get(fallback);
                }
                Integer candidate = gotoTable.get(fallback).get(c);
                int childFail = (candidate == null || candidate == child) ? 0 : candidate;
                fail.set(child, childFail);

                int[] inherited = output.get(childFail);
                if (inherited != null) {
                    int[] own = output.get(child);
                    if (own == null) {
                        output.set(child, inherited.clone());
                    } else {
                        int[] merged = Arrays.copyOf(own, own.length + inherited.length);
                        System.arraycopy(inherited, 0, merged, own.length, inherited.length);
                        output.set(child, merged);
                    }
                }
                queue.add(child);
            }
        }

        // 转成紧凑数组供热路径使用，并释放构建期的 HashMap/装箱 Integer
        int states = gotoTable.size();
        edgeChars = new char[states][];
        edgeNext = new int[states][];
        failArray = new int[states];
        for (int s = 0; s < states; s++) {
            Map<Character, Integer> edges = gotoTable.get(s);
            char[] chars = new char[edges.size()];
            int[] nexts = new int[edges.size()];
            int i = 0;
            for (Map.Entry<Character, Integer> entry : edges.entrySet()) {
                chars[i] = entry.getKey();
                nexts[i] = entry.getValue();
                i++;
            }
            edgeChars[s] = chars;
            edgeNext[s] = nexts;
            failArray[s] = fail.get(s);
        }
        gotoTable = null;
        fail = null;
    }

    /** 无装箱的状态跳转；状态出边很少，线性查找比 HashMap 更快且零分配 */
    private int transition(int state, char c) {
        char[] chars = edgeChars[state];
        int[] nexts = edgeNext[state];
        for (int i = 0; i < chars.length; i++) {
            if (chars[i] == c) {
                return nexts[i];
            }
        }
        return -1;
    }

    /** 扫描文本，命中的词条下标写入 found[offset + id] */
    void scan(String text, boolean[] found, int offset) {
        int state = 0;
        for (int i = 0; i < text.length(); i++) {
            char c = LOWER_MAP[text.charAt(i)];
            int next = transition(state, c);
            while (next < 0 && state != 0) {
                state = failArray[state];
                next = transition(state, c);
            }
            state = next < 0 ? 0 : next;
            int[] hits = output.get(state);
            if (hits != null) {
                for (int id : hits) {
                    found[offset + id] = true;
                }
            }
        }
    }

    void scan(String text, boolean[] found) {
        scan(text, found, 0);
    }

    int size() {
        return terms.size();
    }

    String term(int id) {
        return terms.get(id);
    }
}
