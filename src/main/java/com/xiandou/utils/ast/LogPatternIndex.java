package com.xiandou.utils.ast;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.BitSet;
import java.util.Collections;
import java.util.Comparator;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;

/**
 * 批量日志策略匹配器：ES percolator（反向查询）思路的实现。
 *
 * <p>直接用 {@link DslMatcher#matches} 逐条日志 × 逐个策略匹配是 O(日志数 × 策略数)。
 * 单项目 2000 条策略、2000 条/s 时每秒要执行 400 万次匹配，即使单次 1μs 也需要 4 个 CPU 核。</p>
 *
 * <p>本类把策略本身"索引"起来：</p>
 * <ol>
 *     <li>建索引：抽取每条策略的必选词条（AND 分支），过滤高频词后建"词条 → 策略集合"倒排索引；
 *         保留的词条再建一个 Aho-Corasick 自动机用于单次扫描；</li>
 *     <li>查询：一条日志进来，扫描各字段得到命中的词条，用倒排索引做 bitset 并集得到候选策略；
 *         没有必选词条的策略（纯 OR / NOT）始终作为候选；</li>
 *     <li>验证：只对候选策略调用 {@link DslMatcher#matches} 做完整布尔求值，
 *         候选数量通常只有策略总数的百分之几。</li>
 * </ol>
 *
 * <p>构造后只读、线程安全，可在 Kafka 消费线程间共享。</p>
 */
public final class LogPatternIndex {

    private final String[] ids;
    private final String[] patterns;
    private final Map<String, Integer> idToIndex;
    private final AhoCorasick automaton;
    private final Map<String, BitSet> termToStrategies = new LinkedHashMap<>();
    /** 词条 → 自动机下标，候选验证时直接读首次扫描结果 */
    private final Map<String, Integer> termToId = new HashMap<>();
    private final BitSet alwaysCandidates = new BitSet();

    /**
     * 批量索引的候选词条数上限，超过后不撑大线程缓冲，改为本次查询临时分配。
     * 默认 16384（2000 条策略 × 每策略最多 2 个筛选词）；可用 -Dxiandou.ast.indexMaxTerms=N 调整。
     */
    private static volatile int maxIndexTerms =
            Integer.getInteger("xiandou.ast.indexMaxTerms", 16384);

    /** 查询期的 hits 数组和候选 bitset 按线程复用，避免每条日志都重新分配 */
    private static final ThreadLocal<QueryBuffers> BUFFERS = ThreadLocal.withInitial(QueryBuffers::new);

    /** 当前线程复用缓冲区的候选词条数上限 */
    public static int getMaxIndexTerms() {
        return maxIndexTerms;
    }

    /** 调整批量索引的复用上限；必须在 1 以上，通常不需要改 */
    public static void setMaxIndexTerms(int terms) {
        if (terms < 1) {
            throw new IllegalArgumentException("maxIndexTerms must be >= 1");
        }
        maxIndexTerms = terms;
    }

    private static final class QueryBuffers {
        private boolean[] hits = new boolean[64];
        private final BitSet candidates = new BitSet();
        private final IndexMessageHits messageHits = new IndexMessageHits();
    }

    /** 把首次扫描结果以 O(1) 查询交给 DslMatcher，避免候选验证重复扫长文本 */
    private static final class IndexMessageHits implements DslMatcher.MessageTermHits {
        private boolean[] hits;
        private Map<String, Integer> termToId;

        @Override
        public int hit(String lowerTerm) {
            Integer id = termToId.get(lowerTerm);
            return id == null ? -1 : (hits[id] ? 1 : 0);
        }
    }

    /**
     * @param patternsById 策略 ID → dslPattern；ID 可为项目名、策略主键等任意标识
     */
    public LogPatternIndex(Map<String, String> patternsById) {
        int count = patternsById.size();
        this.ids = new String[count];
        this.patterns = new String[count];
        this.idToIndex = new HashMap<>(Math.max(16, count * 2));

        // 第一遍：统计每个候选词条出现在多少条策略中
        List<List<String>> candidatesPerStrategy = new ArrayList<>(count);
        Map<String, Integer> documentFrequency = new HashMap<>();
        int i = 0;
        for (Map.Entry<String, String> entry : patternsById.entrySet()) {
            ids[i] = entry.getKey();
            patterns[i] = entry.getValue();
            idToIndex.put(entry.getKey(), i);
            List<String> candidates = new ArrayList<>();
            for (String term : PatternCompiler.candidateTerms(entry.getValue())) {
                String lower = term.toLowerCase(Locale.ROOT);
                candidates.add(lower);
                documentFrequency.merge(lower, 1, Integer::sum);
            }
            candidatesPerStrategy.add(candidates);
            i++;
        }

        // 第二遍：效仿 ES percolator 的 selective term 选取，丢掉高频词
        // （如每条策略都有的 loglevel:WARN），否则倒排索引会退化成全量候选
        int maxFrequency = Math.max(1, count / 20);
        Set<String> selectedTerms = new LinkedHashSet<>();
        for (int s = 0; s < count; s++) {
            List<String> selective = new ArrayList<>();
            for (String term : candidatesPerStrategy.get(s)) {
                if (documentFrequency.get(term) <= maxFrequency) {
                    selective.add(term);
                }
            }
            if (selective.isEmpty()) {
                // 只有 NOT 或只有高频词的策略：无法筛选，始终作为候选
                alwaysCandidates.set(s);
                continue;
            }
            // 最多取两个最低频词条，候选集够小即可，避免索引膨胀
            selective.sort(Comparator.comparingInt(documentFrequency::get));
            for (int k = 0; k < Math.min(2, selective.size()); k++) {
                selectedTerms.add(selective.get(k));
            }
        }

        List<String> terms = new ArrayList<>(selectedTerms);
        this.automaton = new AhoCorasick(terms);
        for (int id = 0; id < terms.size(); id++) {
            termToId.put(terms.get(id), id);
        }

        for (int s = 0; s < count; s++) {
            if (alwaysCandidates.get(s)) {
                continue;
            }
            for (String term : candidatesPerStrategy.get(s)) {
                if (!selectedTerms.contains(term)) {
                    continue;
                }
                BitSet posting = termToStrategies.computeIfAbsent(term, k -> new BitSet());
                posting.set(s);
            }
        }
    }

    /**
     * 返回该日志命中的全部策略 ID。
     */
    public List<String> match(Map<String, Object> log) {
        if (log == null || log.isEmpty()) {
            return Collections.emptyList();
        }

        // 阶段二：一次扫描日志全部字段，得到命中词条，用倒排索引筛出候选策略
        QueryBuffers buffers = BUFFERS.get();
        int termCount = automaton.size();
        boolean[] hits;
        if (termCount > maxIndexTerms) {
            hits = new boolean[termCount];
        } else {
            hits = buffers.hits;
            if (hits.length < termCount) {
                buffers.hits = new boolean[termCount];
                hits = buffers.hits;
            } else {
                Arrays.fill(hits, 0, termCount, false);
            }
        }
        for (Object value : log.values()) {
            if (value == null) {
                continue;
            }
            String text = value instanceof String ? (String) value : String.valueOf(value);
            automaton.scan(text, hits);
        }

        BitSet candidates = buffers.candidates;
        candidates.clear();
        candidates.or(alwaysCandidates);
        for (int id = 0; id < termCount; id++) {
            if (hits[id]) {
                BitSet posting = termToStrategies.get(automaton.term(id));
                if (posting != null) {
                    candidates.or(posting);
                }
            }
        }
        if (candidates.isEmpty()) {
            return Collections.emptyList();
        }

        // 阶段三：只对候选策略做完整求值，保证 NOT / 括号 / 优先级语义不变。
        // message 词条直接复用阶段二的扫描结果，8000 字符的长文本不会为每个候选重扫。
        IndexMessageHits messageHits = buffers.messageHits;
        messageHits.hits = hits;
        messageHits.termToId = termToId;

        // 常见情况是 0 或 1 条命中，用不可变单例代替 ArrayList，省掉一次数组分配。
        String first = null;
        List<String> result = null;
        for (int s = candidates.nextSetBit(0); s >= 0; s = candidates.nextSetBit(s + 1)) {
            if (!DslMatcher.matches(log, patterns[s], messageHits)) {
                continue;
            }
            if (first == null) {
                first = ids[s];
            } else {
                if (result == null) {
                    result = new ArrayList<>();
                    result.add(first);
                }
                result.add(ids[s]);
            }
        }
        if (first == null) {
            return Collections.emptyList();
        }
        return result == null ? Collections.singletonList(first) : result;
    }

    /** 策略总数 */
    public int size() {
        return ids.length;
    }

    /** 是否包含指定策略 ID；供动态索引判断增量层归属 */
    public boolean containsId(String id) {
        return id != null && idToIndex.containsKey(id);
    }

    /** 是否为无候选词条的“始终候选”策略；动态合并时避免丢失这类策略的语义 */
    boolean isAlwaysCandidate(String id) {
        Integer index = idToIndex.get(id);
        return index != null && alwaysCandidates.get(index);
    }
}
