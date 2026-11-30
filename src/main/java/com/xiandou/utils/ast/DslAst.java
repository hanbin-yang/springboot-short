package com.xiandou.utils.ast;

import java.util.Arrays;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.Locale;
import java.util.Map;
import java.util.Set;

/**
 * DSL 抽象语法树（AST）节点定义。
 *
 * <p>由 {@link DslParser} 构造、{@link PatternCompiler} 编译、{@link MatchContext} 求值。
 * 每个节点承担三个职责：布尔求值、代价估计（用于 AND/OR 子句短路排序）、词条提取（供倒排索引使用）。</p>
 */
final class DslAst {

    /** 裸词条（未指定字段）默认匹配的字段 */
    static final String DEFAULT_FIELD = "message";

    private DslAst() {
    }

    interface Node {
        boolean eval(MatchContext ctx);

        /** 代价估计，用于 AND/OR 子句排序：越小越先算，越容易短路 */
        int cost();

        String signature();

        /** 提取 AND 语义下必须满足的词条 */
        void collectRequiredTerms(Set<String> out);

        /** 提取候选词条：命中其中之一策略才可能匹配 */
        void collectCandidateTerms(Set<String> out);
    }

    static final class TermNode implements Node {
        final String field;
        final String lowerTerm;
        /** 词条里是否存在大小写变体；中文/数字/符号为 false，可直接走 String.indexOf */
        final boolean caseFoldNeeded;
        CompiledPattern.FieldMatcher matcher;
        int slot = -1;

        TermNode(String field, String term) {
            this.field = (field == null || field.isEmpty()) ? DEFAULT_FIELD : field;
            this.lowerTerm = term.toLowerCase(Locale.ROOT);
            boolean fold = false;
            for (int i = 0; i < this.lowerTerm.length(); i++) {
                char c = this.lowerTerm.charAt(i);
                if (Character.toLowerCase(c) != c || Character.toUpperCase(c) != c) {
                    fold = true;
                    break;
                }
            }
            this.caseFoldNeeded = fold;
        }

        @Override
        public boolean eval(MatchContext ctx) {
            return lowerTerm.isEmpty() || ctx.contains(this);
        }

        @Override
        public int cost() {
            int base = DEFAULT_FIELD.equals(field) ? 100 : 1;
            return base - Math.min(lowerTerm.length(), 50);
        }

        @Override
        public String signature() {
            return "T:" + field + '\u0000' + lowerTerm;
        }

        @Override
        public void collectRequiredTerms(Set<String> out) {
            if (!lowerTerm.isEmpty()) {
                out.add(lowerTerm);
            }
        }

        @Override
        public void collectCandidateTerms(Set<String> out) {
            if (!lowerTerm.isEmpty()) {
                out.add(lowerTerm);
            }
        }
    }

    static final class AndNode implements Node {
        final Node[] children;

        AndNode(java.util.List<Node> nodes) {
            this.children = optimize(nodes);
        }

        private static Node[] optimize(java.util.List<Node> nodes) {
            Map<String, Node> unique = new LinkedHashMap<>();
            for (Node node : nodes) {
                unique.putIfAbsent(node.signature(), node);
            }
            Node[] result = unique.values().toArray(new Node[0]);
            Arrays.sort(result, Comparator.comparingInt(Node::cost));
            return result;
        }

        @Override
        public boolean eval(MatchContext ctx) {
            for (Node child : children) {
                if (!child.eval(ctx)) {
                    return false;
                }
            }
            return true;
        }

        @Override
        public int cost() {
            int sum = 1;
            for (Node child : children) {
                sum += child.cost();
            }
            return sum;
        }

        @Override
        public String signature() {
            StringBuilder sb = new StringBuilder("A(");
            for (Node child : children) {
                sb.append(child.signature()).append('|');
            }
            return sb.append(')').toString();
        }

        @Override
        public void collectRequiredTerms(Set<String> out) {
            for (Node child : children) {
                child.collectRequiredTerms(out);
            }
        }

        @Override
        public void collectCandidateTerms(Set<String> out) {
            for (Node child : children) {
                child.collectCandidateTerms(out);
            }
        }
    }

    static final class OrNode implements Node {
        final Node[] children;

        OrNode(java.util.List<Node> nodes) {
            this.children = AndNode.optimize(nodes);
        }

        @Override
        public boolean eval(MatchContext ctx) {
            for (Node child : children) {
                if (child.eval(ctx)) {
                    return true;
                }
            }
            return false;
        }

        @Override
        public int cost() {
            int min = Integer.MAX_VALUE;
            for (Node child : children) {
                min = Math.min(min, child.cost());
            }
            return min == Integer.MAX_VALUE ? 0 : min;
        }

        @Override
        public String signature() {
            StringBuilder sb = new StringBuilder("O(");
            for (Node child : children) {
                sb.append(child.signature()).append('|');
            }
            return sb.append(')').toString();
        }

        @Override
        public void collectRequiredTerms(Set<String> out) {
            if (children.length == 0) {
                return;
            }
            Set<String> common = new LinkedHashSet<>();
            children[0].collectRequiredTerms(common);
            for (int i = 1; i < children.length && !common.isEmpty(); i++) {
                Set<String> next = new LinkedHashSet<>();
                children[i].collectRequiredTerms(next);
                common.retainAll(next);
            }
            out.addAll(common);
        }

        @Override
        public void collectCandidateTerms(Set<String> out) {
            for (Node child : children) {
                child.collectCandidateTerms(out);
            }
        }
    }

    static final class NotNode implements Node {
        final Node child;

        NotNode(Node child) {
            this.child = child;
        }

        @Override
        public boolean eval(MatchContext ctx) {
            return !child.eval(ctx);
        }

        @Override
        public int cost() {
            return child.cost() + 1;
        }

        @Override
        public String signature() {
            return "N:" + child.signature();
        }

        @Override
        public void collectRequiredTerms(Set<String> out) {
            // NOT 分支不能作为候选筛选的必选条件
        }

        @Override
        public void collectCandidateTerms(Set<String> out) {
            // NOT 分支不提供正向候选
        }
    }
}
