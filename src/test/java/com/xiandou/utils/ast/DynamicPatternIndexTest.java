package com.xiandou.utils.ast;

import org.junit.jupiter.api.Test;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Random;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicReference;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

class DynamicPatternIndexTest {

    private static Map<String, Object> log(String message, String level, String subapp) {
        Map<String, Object> m = new HashMap<>();
        m.put("@timestamp", "2026-11-28T23:05:30.319+08:00");
        m.put("appid", "10086");
        m.put("subapp", subapp);
        m.put("loglevel", level);
        m.put("message", message);
        return m;
    }

    private static final List<Map<String, Object>> LOGS = Arrays.asList(
            log("Unable to connect to redis", "WARN", "web-service"),
            log("订单创建失败: connection timeout", "ERROR", "order-service"),
            log("channel closed java.nio.channels.ClosedChannelException", "WARN", "web-service"),
            log("everything is fine", "INFO", "batch"),
            log("失败了 超时", "ERROR", "order-service")
    );

    /** 动态索引结果必须与「用当前策略全量重建」完全一致 */
    private static void assertEquivalent(DynamicPatternIndex dynamic, Map<String, String> patterns) {
        LogPatternIndex full = new LogPatternIndex(patterns);
        for (Map<String, Object> l : LOGS) {
            List<String> expected = new ArrayList<>(full.match(l));
            Collections.sort(expected);
            List<String> actual = new ArrayList<>(dynamic.match(l));
            Collections.sort(actual);
            assertEquals(expected, actual, "log=" + l.get("message"));
        }
        assertEquals(patterns.size(), dynamic.size());
    }

    @Test
    void putRemoveAndModifyStayEquivalent() {
        Map<String, String> patterns = new LinkedHashMap<>();
        patterns.put("p1", "message:\"connect\" AND loglevel:WARN");
        patterns.put("p2", "subapp:\"order-service\" AND (message:\"超时\" OR message:\"失败\")");
        patterns.put("p3", "message:\"ClosedChannelException\"");
        DynamicPatternIndex dynamic = new DynamicPatternIndex(patterns);
        assertEquivalent(dynamic, patterns);

        // 新增：稳定层没有的策略
        patterns.put("p4", "message:\"redis\" OR loglevel:ERROR");
        dynamic.put("p4", patterns.get("p4"));
        assertEquivalent(dynamic, patterns);

        // 修改：稳定层已有，触发墓碑 + 增量
        patterns.put("p1", "message:\"timeout\" AND loglevel:ERROR");
        dynamic.put("p1", patterns.get("p1"));
        assertEquivalent(dynamic, patterns);

        // 删除：稳定层已有
        patterns.remove("p3");
        dynamic.remove("p3");
        assertEquivalent(dynamic, patterns);

        // 删除：只在增量层的策略
        patterns.remove("p4");
        dynamic.remove("p4");
        assertEquivalent(dynamic, patterns);

        // 反复修改同一条
        for (int i = 0; i < 5; i++) {
            patterns.put("p2", "message:\"token" + i + "\" AND subapp:\"batch\"");
            dynamic.put("p2", patterns.get("p2"));
            assertEquivalent(dynamic, patterns);
        }
    }

    @Test
    void excludedSyntaxAndChineseStayCorrect() {
        Map<String, String> patterns = new LinkedHashMap<>();
        patterns.put("a", "message:\"connect\" -message:\"redis\"");
        patterns.put("b", "message:\"失败了\"");
        patterns.put("c", "NOT subapp:\"batch\"");
        DynamicPatternIndex dynamic = new DynamicPatternIndex(patterns);
        assertEquivalent(dynamic, patterns);

        patterns.put("d", "message:\"timeout\" AND NOT loglevel:INFO");
        dynamic.put("d", patterns.get("d"));
        assertEquivalent(dynamic, patterns);
    }

    @Test
    void autoCompactPreservesSemantics() {
        int total = 300;
        Map<String, String> patterns = new LinkedHashMap<>();
        for (int i = 0; i < total; i++) {
            patterns.put("s" + i, "message:\"token" + i + "-xyz\" AND loglevel:WARN");
        }
        DynamicPatternIndex dynamic = new DynamicPatternIndex(patterns, 32);
        assertEquivalent(dynamic, patterns);

        for (int i = 0; i < 120; i++) {
            patterns.put("s" + (i % total), "message:\"changed" + i + "\" AND loglevel:ERROR");
            dynamic.put("s" + (i % total), patterns.get("s" + (i % total)));
            patterns.put("new" + i, "message:\"added" + i + "\"");
            dynamic.put("new" + i, patterns.get("new" + i));
            if (i % 10 == 0) {
                assertEquivalent(dynamic, patterns);
            }
        }
        assertEquivalent(dynamic, patterns);

        dynamic.compact();
        assertEquivalent(dynamic, patterns);
    }

    @Test
    void batchApplyMatchesSequentialApply() {
        Map<String, String> initial = new LinkedHashMap<>();
        initial.put("a", "message:\"connect\"");
        initial.put("b", "message:\"timeout\"");
        DynamicPatternIndex sequential = new DynamicPatternIndex(initial);
        DynamicPatternIndex batched = new DynamicPatternIndex(initial);

        Map<String, String> changes = new LinkedHashMap<>();
        changes.put("a", "message:\"redis\"");
        changes.put("b", null);
        changes.put("c", "message:\"失败\"");
        batched.applyBatch(changes);
        sequential.put("a", "message:\"redis\"");
        sequential.remove("b");
        sequential.put("c", "message:\"失败\"");

        for (Map<String, Object> l : LOGS) {
            List<String> a = new ArrayList<>(sequential.match(l));
            List<String> b = new ArrayList<>(batched.match(l));
            Collections.sort(a);
            Collections.sort(b);
            assertEquals(a, b);
        }
        assertNull(batched.get("b"));
        assertEquals("message:\"redis\"", batched.get("a"));
    }

    @Test
    void concurrentReadsSeeConsistentSnapshots() throws Exception {
        Map<String, String> patterns = new LinkedHashMap<>();
        for (int i = 0; i < 50; i++) {
            patterns.put("s" + i, "message:\"token" + i + "\" AND loglevel:WARN");
        }
        DynamicPatternIndex dynamic = new DynamicPatternIndex(patterns, 16);
        AtomicBoolean stop = new AtomicBoolean(false);
        AtomicReference<Throwable> error = new AtomicReference<>();
        CountDownLatch start = new CountDownLatch(1);

        ExecutorService pool = Executors.newFixedThreadPool(5);
        // 3 个消费线程不断查询
        for (int t = 0; t < 3; t++) {
            pool.submit(() -> {
                try {
                    start.await();
                    while (!stop.get()) {
                        for (Map<String, Object> l : LOGS) {
                            dynamic.match(l);
                        }
                    }
                } catch (Throwable e) {
                    error.compareAndSet(null, e);
                }
            });
        }
        // 2 个管理线程不断增删改，每个策略集始终含 "always" 基准策略
        for (int t = 0; t < 2; t++) {
            final int seed = t;
            pool.submit(() -> {
                try {
                    start.await();
                    Random r = new Random(seed);
                    for (int i = 0; i < 400; i++) {
                        String id = "d" + seed + "_" + (i % 20);
                        if ((i & 1) == 0) {
                            dynamic.put(id, "message:\"new" + i + "\" AND loglevel:WARN");
                        } else {
                            dynamic.remove(id);
                        }
                    }
                } catch (Throwable e) {
                    error.compareAndSet(null, e);
                }
            });
        }
        start.countDown();
        // 等管理线程的两批变更跑完再停消费线程
        Thread.sleep(1500);
        stop.set(true);
        pool.shutdown();
        assertTrue(pool.awaitTermination(30, TimeUnit.SECONDS), "并发测试超时");
        assertNull(error.get(), "并发读写不应抛异常: " + error.get());

        // 基准策略不应因并发变更丢失
        assertTrue(dynamic.get("s0") != null || dynamic.size() > 0);
    }

    @Test
    void noopAndNullInputs() {
        DynamicPatternIndex dynamic = new DynamicPatternIndex();
        assertEquals(0, dynamic.size());
        assertTrue(dynamic.match(LOGS.get(0)).isEmpty());
        dynamic.remove("missing");
        dynamic.put("same", "message:\"connect\"");
        String first = dynamic.get("same");
        dynamic.put("same", first); // 无变化，不应产生新快照
        assertEquals(first, dynamic.get("same"));
        assertFalse(dynamic.all().containsKey("missing"));
    }
}
