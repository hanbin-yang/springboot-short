package com.xiandou.utils.ast;

import com.xiandou.utils.ast.DslAst.AndNode;
import com.xiandou.utils.ast.DslAst.Node;
import com.xiandou.utils.ast.DslAst.NotNode;
import com.xiandou.utils.ast.DslAst.OrNode;
import com.xiandou.utils.ast.DslAst.TermNode;

import java.util.ArrayList;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;

/**
 * 策略编译器：把 DSL 文本解析成 AST、编译成 {@link CompiledPattern} 并缓存。
 *
 * <p>编译期完成三件事：按 (字段,词条) 分组分配 slot、为 message 长文本建 Aho-Corasick 自动机、
 * 提取前置过滤词条与纯 OR 快速短路词条。这些工作每条策略只做一次，运行期零开销。</p>
 */
final class PatternCompiler {

    /** 解析结果缓存上限；总量超过后整体淘汰一轮，避免策略数量无界时占用过多内存 */
    private static final int MAX_CACHED_PATTERNS = 1 << 16;

    /** message 字段词条数超过该阈值才建自动机；低于阈值时逐词短路更快 */
    private static final int AUTOMATON_THRESHOLD = 8;

    private static final ConcurrentHashMap<String, CompiledPattern> CACHE = new ConcurrentHashMap<>();

    private PatternCompiler() {
    }

    static CompiledPattern getOrCompile(String dslPattern) {
        CompiledPattern cached = CACHE.get(dslPattern);
        if (cached != null) {
            return cached;
        }
        CompiledPattern compiled;
        try {
            compiled = compile(dslPattern);
        } catch (RuntimeException e) {
            // 用户配置写错时不要让它匹配所有日志，也不要把异常抛进 kafka 消费线程
            return null;
        }
        if (CACHE.size() >= MAX_CACHED_PATTERNS) {
            CACHE.clear();
        }
        CompiledPattern existing = CACHE.putIfAbsent(dslPattern, compiled);
        return existing != null ? existing : compiled;
    }

    private static CompiledPattern compile(String dslPattern) {
        Node root = DslParser.parse(dslPattern);

        // 按字段 -> 词条 -> 节点分组；相同 (字段, 词条) 的节点共享同一个 slot
        Map<String, Map<String, List<TermNode>>> grouped = new LinkedHashMap<>();
        collectTerms(root, grouped);

        List<CompiledPattern.FieldMatcher> automatonFields = new ArrayList<>();
        int slotOffset = 0;
        for (Map.Entry<String, Map<String, List<TermNode>>> fieldEntry : grouped.entrySet()) {
            List<String> lowerTerms = new ArrayList<>(fieldEntry.getValue().keySet());
            for (int i = 0; i < lowerTerms.size(); i++) {
                int slot = slotOffset + i;
                for (TermNode node : fieldEntry.getValue().get(lowerTerms.get(i))) {
                    node.slot = slot;
                }
            }
            // 自动机只服务于长文本 message；appid / loglevel / subapp / @timestamp 等值短字段
            // 一律走包含匹配，建自动机既费内存又不会比直接 contains 快
            boolean useAutomaton = DslAst.DEFAULT_FIELD.equals(fieldEntry.getKey())
                    && lowerTerms.size() > AUTOMATON_THRESHOLD;
            AhoCorasick automaton = useAutomaton ? new AhoCorasick(lowerTerms) : null;
            CompiledPattern.FieldMatcher matcher =
                    new CompiledPattern.FieldMatcher(fieldEntry.getKey(), slotOffset, automaton);
            if (automaton != null) {
                automatonFields.add(matcher);
            }
            for (List<TermNode> nodes : fieldEntry.getValue().values()) {
                for (TermNode node : nodes) {
                    node.matcher = matcher;
                }
            }
            slotOffset += lowerTerms.size();
        }
        List<TermNode> prefilterTerms = new ArrayList<>();
        collectPrefilterTerms(root, prefilterTerms, true);
        return new CompiledPattern(root, automatonFields.toArray(new CompiledPattern.FieldMatcher[0]),
                slotOffset, pureOrFirstTerm(root), prefilterTerms.toArray(new TermNode[0]));
    }

    /**
     * 收集可作为前置过滤的非 message 词条。
     *
     * <p>只有 AND 链上、且不在 OR / NOT 分支内的词条才是"必选"的：
     * 任一不满足则整个表达式必为 false，因此可以提前返回、跳过 message 自动机扫描。</p>
     */
    private static void collectPrefilterTerms(Node node, List<TermNode> out, boolean required) {
        if (node instanceof TermNode) {
            TermNode term = (TermNode) node;
            if (required && !DslAst.DEFAULT_FIELD.equals(term.field) && !term.lowerTerm.isEmpty()) {
                out.add(term);
            }
        } else if (node instanceof AndNode) {
            for (Node child : ((AndNode) node).children) {
                collectPrefilterTerms(child, out, required);
            }
        } else if (node instanceof OrNode) {
            for (Node child : ((OrNode) node).children) {
                collectPrefilterTerms(child, out, false);
            }
        } else if (node instanceof NotNode) {
            collectPrefilterTerms(((NotNode) node).child, out, false);
        }
    }

    /** 仅当根节点是纯词条 OR 链时启用快速短路；含 NOT / 括号的复杂表达式不走这条路 */
    private static TermNode pureOrFirstTerm(Node root) {
        if (!(root instanceof OrNode)) {
            return null;
        }
        for (Node child : ((OrNode) root).children) {
            if (!(child instanceof TermNode)) {
                return null;
            }
        }
        Node[] children = ((OrNode) root).children;
        return children.length == 0 ? null : (TermNode) children[0];
    }

    private static void collectTerms(Node node, Map<String, Map<String, List<TermNode>>> grouped) {
        if (node instanceof TermNode) {
            TermNode term = (TermNode) node;
            grouped.computeIfAbsent(term.field, k -> new LinkedHashMap<>())
                    .computeIfAbsent(term.lowerTerm, k -> new ArrayList<>())
                    .add(term);
        } else if (node instanceof AndNode) {
            for (Node child : ((AndNode) node).children) {
                collectTerms(child, grouped);
            }
        } else if (node instanceof OrNode) {
            for (Node child : ((OrNode) node).children) {
                collectTerms(child, grouped);
            }
        } else if (node instanceof NotNode) {
            collectTerms(((NotNode) node).child, grouped);
        }
    }

    /** 提取候选词条：日志至少要命中其中之一，策略才有可能匹配（供倒排索引建索引用） */
    static List<String> candidateTerms(String dslPattern) {
        CompiledPattern compiled = getOrCompile(dslPattern);
        if (compiled == null) {
            return Collections.emptyList();
        }
        Set<String> candidates = new LinkedHashSet<>();
        compiled.root.collectCandidateTerms(candidates);
        return new ArrayList<>(candidates);
    }

    /** 仅供测试/运维使用：清空解析缓存 */
    static void clearCache() {
        CACHE.clear();
    }
}
