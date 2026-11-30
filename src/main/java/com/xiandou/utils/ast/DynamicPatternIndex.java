package com.xiandou.utils.ast;

import java.util.ArrayList;
import java.util.Collections;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;

/**
 * 支持动态增删改查的策略索引（LSM 风格分层）。
 *
 * <p>直接用 {@link LogPatternIndex} 承载动态策略时，每次变更都要重建整份索引——
 * 5000 策略首次构建约 250 ms、分配约 29 MB，即使 AST 已缓存也要 50 ms / 13 MB。
 * 策略秒级变更时这会持续抖动。</p>
 *
 * <p>本类把策略分成两层：</p>
 * <ol>
 *     <li><b>稳定层</b>（{@code stable}）：不可变的 {@link LogPatternIndex}，承载绝大多数策略；</li>
 *     <li><b>增量层</b>（{@code delta}）：不可变的 {@link LogPatternIndex}，承载新增/修改的策略，
 *         每次写操作用 Copy-On-Write 重建，只含少量策略；</li>
 *     <li><b>墓碑</b>（{@code tombstones}）：稳定层中已被删除或修改的 ID，查询时过滤；</li>
 * </ol>
 *
 * <p>三层连同完整策略表打包进一个不可变 {@link Snapshot}，用 {@code volatile} 引用发布。
 * 查询线程只读一次引用、全程无锁；写线程串行化构建新 Snapshot 后原子替换。
 * 增量层或墓碑数超过阈值时，写线程内把整份策略表合并成新的稳定层——这发生在管理线程，
 * 不会阻塞 Kafka 消费线程。</p>
 *
 * <p><b>语义保证</b>：一段日志命中的策略集合与「用当前全部策略新建 LogPatternIndex」完全一致。
 * 修改一条策略会同时写入墓碑和增量层，保证旧版本被过滤、新版本只出现一次。</p>
 */
public final class DynamicPatternIndex {

    /** 增量层/墓碑的默认阈值；超过后合并成新的稳定层 */
    public static final int DEFAULT_DELTA_THRESHOLD = 256;

    private final int deltaThreshold;
    /** 写操作串行化；读操作不取锁 */
    private final Object writeLock = new Object();
    private volatile Snapshot snapshot;

    private static final class Snapshot {
        final LogPatternIndex stable;
        final LogPatternIndex delta;
        final Set<String> tombstones;
        final Map<String, String> registry;

        Snapshot(LogPatternIndex stable, LogPatternIndex delta,
                 Set<String> tombstones, Map<String, String> registry) {
            this.stable = stable;
            this.delta = delta;
            this.tombstones = tombstones;
            this.registry = registry;
        }
    }

    public DynamicPatternIndex() {
        this(Collections.emptyMap(), DEFAULT_DELTA_THRESHOLD);
    }

    public DynamicPatternIndex(Map<String, String> patterns) {
        this(patterns, DEFAULT_DELTA_THRESHOLD);
    }

    public DynamicPatternIndex(Map<String, String> patterns, int deltaThreshold) {
        if (deltaThreshold < 1) {
            throw new IllegalArgumentException("deltaThreshold must be >= 1");
        }
        this.deltaThreshold = deltaThreshold;
        Map<String, String> copy = new LinkedHashMap<>(Objects.requireNonNull(patterns, "patterns"));
        Snapshot initial = new Snapshot(new LogPatternIndex(copy), emptyIndex(),
                Collections.emptySet(), Collections.unmodifiableMap(copy));
        this.snapshot = initial;
    }

    private static LogPatternIndex emptyIndex() {
        return new LogPatternIndex(Collections.emptyMap());
    }

    /** 新增或修改一条策略；pattern 为 null 等价于删除 */
    public void put(String id, String pattern) {
        if (pattern == null) {
            remove(id);
            return;
        }
        Objects.requireNonNull(id, "id");
        synchronized (writeLock) {
            Snapshot s = snapshot;
            if (pattern.equals(s.registry.get(id))) {
                return;
            }
            Map<String, String> registry = new LinkedHashMap<>(s.registry);
            registry.put(id, pattern);

            Set<String> tombstones = new HashSet<>(s.tombstones);
            if (s.stable.containsId(id)) {
                tombstones.add(id);
            }

            Map<String, String> deltaPatterns = new LinkedHashMap<>();
            for (Map.Entry<String, String> e : registry.entrySet()) {
                if (tombstones.contains(e.getKey()) || !s.stable.containsId(e.getKey())) {
                    deltaPatterns.put(e.getKey(), e.getValue());
                }
            }
            publish(new Snapshot(s.stable, new LogPatternIndex(deltaPatterns),
                    tombstones, Collections.unmodifiableMap(registry)));
        }
    }

    /** 删除一条策略；ID 不存在时不做任何事 */
    public void remove(String id) {
        if (id == null) {
            return;
        }
        synchronized (writeLock) {
            Snapshot s = snapshot;
            if (!s.registry.containsKey(id)) {
                return;
            }
            Map<String, String> registry = new LinkedHashMap<>(s.registry);
            registry.remove(id);

            Set<String> tombstones = new HashSet<>(s.tombstones);
            // 稳定层里仍有这条策略，必须保留墓碑过滤它的命中；
            // 若只存在于增量层，重建 delta 时自然消失，无需墓碑。
            if (s.stable.containsId(id)) {
                tombstones.add(id);
            } else {
                tombstones.remove(id);
            }

            Map<String, String> deltaPatterns = new LinkedHashMap<>();
            for (Map.Entry<String, String> e : registry.entrySet()) {
                if (tombstones.contains(e.getKey()) || !s.stable.containsId(e.getKey())) {
                    deltaPatterns.put(e.getKey(), e.getValue());
                }
            }
            publish(new Snapshot(s.stable, new LogPatternIndex(deltaPatterns),
                    tombstones, Collections.unmodifiableMap(registry)));
        }
    }

    /**
     * 批量应用变更：一次重建增量层，适合规则批量导入/回滚。
     * 传入的 map 中 value 为 null 表示删除该 ID。
     */
    public void applyBatch(Map<String, String> changes) {
        Objects.requireNonNull(changes, "changes");
        synchronized (writeLock) {
            Snapshot s = snapshot;
            Map<String, String> registry = new LinkedHashMap<>(s.registry);
            boolean changed = false;
            for (Map.Entry<String, String> e : changes.entrySet()) {
                String id = e.getKey();
                String pattern = e.getValue();
                if (pattern == null) {
                    changed |= registry.remove(id) != null;
                } else if (!pattern.equals(registry.get(id))) {
                    registry.put(id, pattern);
                    changed = true;
                }
            }
            if (!changed) {
                return;
            }

            Set<String> tombstones = new HashSet<>(s.tombstones);
            for (String id : changes.keySet()) {
                if (s.stable.containsId(id)) {
                    tombstones.add(id);
                } else if (!registry.containsKey(id)) {
                    tombstones.remove(id);
                }
            }

            Map<String, String> deltaPatterns = new LinkedHashMap<>();
            for (Map.Entry<String, String> e : registry.entrySet()) {
                if (tombstones.contains(e.getKey()) || !s.stable.containsId(e.getKey())) {
                    deltaPatterns.put(e.getKey(), e.getValue());
                }
            }
            publish(new Snapshot(s.stable, new LogPatternIndex(deltaPatterns),
                    tombstones, Collections.unmodifiableMap(registry)));
        }
    }

    /** 查询当前策略；只做一次 volatile 读，无锁 */
    public String get(String id) {
        return snapshot.registry.get(id);
    }

    /** 当前策略总数 */
    public int size() {
        return snapshot.registry.size();
    }

    /** 当前全部策略（不可变快照） */
    public Map<String, String> all() {
        return snapshot.registry;
    }

    /**
     * 返回该日志命中的全部策略 ID；语义等价于用当前全部策略新建 LogPatternIndex 后匹配。
     */
    public List<String> match(Map<String, Object> log) {
        if (log == null || log.isEmpty()) {
            return Collections.emptyList();
        }
        Snapshot s = snapshot;

        List<String> result = null;
        for (String id : s.stable.match(log)) {
            if (!s.tombstones.contains(id)) {
                result = add(result, id);
            }
        }
        if (s.delta.size() > 0) {
            for (String id : s.delta.match(log)) {
                result = add(result, id);
            }
        }
        if (result == null) {
            return Collections.emptyList();
        }
        return result.size() == 1 ? Collections.singletonList(result.get(0)) : result;
    }

    private static List<String> add(List<String> result, String id) {
        if (result == null) {
            List<String> one = new ArrayList<>(1);
            one.add(id);
            return one;
        }
        result.add(id);
        return result;
    }

    /**
     * 写操作完成后按阈值合并；构建在写锁内完成，但消费线程读的是旧快照，无感。
     * 无需传入旧快照做 CAS：整个 put/remove/applyBatch 都在 writeLock 内串行执行，
     * volatile 引用赋值本身就是原子的发布点。
     */
    private void publish(Snapshot next) {
        if (next.delta.size() >= deltaThreshold || next.tombstones.size() >= deltaThreshold) {
            next = compactInto(next);
        }
        snapshot = next;
    }

    /** 强制合并稳定层；返回当前快照引用供管理线程判断是否需要 */
    public void compact() {
        synchronized (writeLock) {
            snapshot = compactInto(snapshot);
        }
    }

    private Snapshot compactInto(Snapshot s) {
        if (s.delta.size() == 0 && s.tombstones.isEmpty()) {
            return s;
        }
        return new Snapshot(new LogPatternIndex(s.registry), emptyIndex(),
                Collections.emptySet(), s.registry);
    }
}
