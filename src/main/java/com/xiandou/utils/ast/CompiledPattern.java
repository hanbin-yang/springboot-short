package com.xiandou.utils.ast;

/**
 * 编译产物：一条 DSL 策略从文本编译后的可执行结构。
 *
 * <p>由 {@link PatternCompiler} 生成，{@link DslMatcher} 在匹配时直接读取数组，无正则、无反射、无小写副本。</p>
 */
final class CompiledPattern {

    final DslAst.Node root;
    /** 只有 message 字段可能建自动机；编译期存成数组，求值时遍历不产生迭代器 */
    final FieldMatcher[] automatonFields;
    final int totalSlots;
    /** 仅当根节点是纯词条 OR 链时有值，用于扫描前快速短路 */
    final DslAst.TermNode fastOrTerm;
    /** 位于 AND 链上、且不在 OR / NOT 分支内的非 message 词条，用于前置过滤 */
    final DslAst.TermNode[] prefilterTerms;

    CompiledPattern(DslAst.Node root, FieldMatcher[] automatonFields, int totalSlots,
                    DslAst.TermNode fastOrTerm, DslAst.TermNode[] prefilterTerms) {
        this.root = root;
        this.automatonFields = automatonFields;
        this.totalSlots = totalSlots;
        this.fastOrTerm = fastOrTerm;
        this.prefilterTerms = prefilterTerms;
    }

    /** 字段与它对应的自动机（message 长文本专用；短字段 automaton 为 null） */
    static final class FieldMatcher {
        final String field;
        final int slotOffset;
        final AhoCorasick automaton;

        FieldMatcher(String field, int slotOffset, AhoCorasick automaton) {
            this.field = field;
            this.slotOffset = slotOffset;
            this.automaton = automaton;
        }
    }
}
