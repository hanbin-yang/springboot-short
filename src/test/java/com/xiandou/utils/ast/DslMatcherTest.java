package com.xiandou.utils.ast;

import org.junit.jupiter.api.Test;

import java.util.HashMap;
import java.util.Map;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.atomic.AtomicInteger;

import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

class DslMatcherTest {

    private static Map<String, Object> log() {
        Map<String, Object> source = new HashMap<>();
        source.put("@timestamp", "2026-11-28T23:05:30.319+08:00");
        source.put("appid", "10086");
        source.put("subapp", "web-service");
        source.put("loglevel", "WARN");
        source.put("message", "2026-11-28T23:05:30.319+08:00  WARN 4056 --- [ioEventLoop-4-3] "
                + "i.l.c.c.t.DefaultClusterTopologyRefresh  : Unable to connect to "
                + "[192.168.56.186/<unresolved>:6381]: java.nio.channels.ClosedChannelException");
        return source;
    }

    @Test
    void samplePatternMatches() {
        String pattern = "message:\"Unable to connect\" AND subapp:\"web-service\" "
                + "AND (loglevel:\"WARN\" OR loglevel:\"WARN1\" OR loglevel:\"WARN2\" OR loglevel:\"WARN3\" OR loglevel:\"WARN4\" OR loglevel:\"WARN5\") AND \"ClosedChannelException\"";
        assertTrue(DslMatcher.matches(log(), pattern));
    }

    @Test
    void bareTermFallsBackToMessage() {
        assertTrue(DslMatcher.matches(log(), "\"ClosedChannelException\""));
        assertTrue(DslMatcher.matches(log(), "ClosedChannelException"));
        assertFalse(DslMatcher.matches(log(), "\"appid-not-exists\""));
        // 裸词不能去其它字段找：appid 的值不在 message 里
        assertFalse(DslMatcher.matches(log(), "10086"));
    }

    @Test
    void orBranchMatchesWithoutFieldConditions() {
        Map<String, Object> source = log();
        source.put("message", "something happened: java.nio.channels.ClosedChannelException");
        source.put("subapp", "other-service");
        source.put("loglevel", "INFO");
        String pattern = "message:\"Unable to connect\" AND subapp:\"web-service\" "
                + "AND loglevel:\"WARN\" OR \"ClosedChannelException\"";
        assertTrue(DslMatcher.matches(source, pattern));
    }

    @Test
    void noMatchReturnsFalse() {
        Map<String, Object> source = log();
        source.put("message", "everything is fine");
        source.put("subapp", "other-service");
        source.put("loglevel", "INFO");
        String pattern = "message:\"Unable to connect\" AND subapp:\"web-service\" "
                + "AND loglevel:\"WARN\" OR \"ClosedChannelException\"";
        assertFalse(DslMatcher.matches(source, pattern));
    }

    @Test
    void chineseTextMatches() {
        Map<String, Object> m = log();
        m.put("message", "订单服务调用失败：连接超时，失败了两次");
        m.put("subapp", "订单服务");

        assertTrue(DslMatcher.matches(m, "message:\"失败了\""));
        assertTrue(DslMatcher.matches(m, "\"失败了\""));
        assertTrue(DslMatcher.matches(m, "失败"));
        assertTrue(DslMatcher.matches(m, "subapp:\"订单\""));
        assertFalse(DslMatcher.matches(m, "message:\"成功\""));
        assertFalse(DslMatcher.matches(m, "-message:\"失败\""));
        assertTrue(DslMatcher.matches(m, "-message:\"成功\""));

        // 超过阈值走 Aho-Corasick，中文字符同样要能命中
        assertTrue(DslMatcher.matches(m,
                "message:\"订单\" AND message:\"失败\" AND message:\"超时\" AND message:\"两次\""));
    }

    @Test
    void containsAndCaseInsensitive() {
        // ES query_string 合法的字段限定写法：值不加引号
        assertTrue(DslMatcher.matches(log(), "message:connect"));
        assertTrue(DslMatcher.matches(log(), "message:Connect"));
        assertFalse(DslMatcher.matches(log(), "message:not-exists"));
        assertTrue(DslMatcher.matches(log(), "loglevel:\"ARN\""));
        assertTrue(DslMatcher.matches(log(), "subapp:service"));
        assertTrue(DslMatcher.matches(log(), "appid:10086"));
        assertTrue(DslMatcher.matches(log(), "@timestamp:\"2026-11-28T23:05:30\""));
    }

    @Test
    void operatorsAndParentheses() {
        assertTrue(DslMatcher.matches(log(), "(loglevel:\"ERROR\" OR loglevel:\"WARN\") AND subapp:web-service"));
        assertTrue(DslMatcher.matches(log(), "subapp:web-service && !loglevel:ERROR"));
        assertTrue(DslMatcher.matches(log(), "NOT message:\"everything is fine\""));
        assertFalse(DslMatcher.matches(log(), "loglevel:WARN AND NOT message:\"Unable to connect\""));
        // NOT > AND > OR：false OR true 应为 true
        assertTrue(DslMatcher.matches(log(), "loglevel:ERROR AND subapp:web-service OR \"ClosedChannelException\""));
    }

    @Test
    void minusPrefixEqualsNot() {
        // - 前缀与 NOT 完全等价：日志含 error 时应被排除
        Map<String, Object> withError = log();
        withError.put("message", "an error occurred");
        assertFalse(DslMatcher.matches(withError, "-message:\"error\""));
        assertFalse(DslMatcher.matches(withError, "NOT message:\"error\""));
        assertTrue(DslMatcher.matches(log(), "-message:\"error\""));
        assertTrue(DslMatcher.matches(log(), "NOT message:\"error\""));

        // 裸词默认字段同样支持 -
        assertFalse(DslMatcher.matches(withError, "-\"error\""));
        assertTrue(DslMatcher.matches(log(), "-error"));
        // --
        assertTrue(DslMatcher.matches(withError, "--message:\"error\""));
    }

    @Test
    void minusPrefixWithImplicitAnd() {
        // 否定子句前可省略 AND
        assertTrue(DslMatcher.matches(log(), "message:\"Unable to connect\" -subapp:\"admin\""));
        assertFalse(DslMatcher.matches(log(), "message:\"Unable to connect\" -subapp:\"web-service\""));
        assertTrue(DslMatcher.matches(log(), "message:\"Unable to connect\" NOT message:\"nothing\""));
        assertFalse(DslMatcher.matches(log(), "message:\"Unable to connect\" NOT message:\"connect\""));

        // OR 分支中的否定只作用于该分支
        assertTrue(DslMatcher.matches(log(), "loglevel:ERROR OR -subapp:\"admin\""));
        assertFalse(DslMatcher.matches(log(), "loglevel:ERROR OR -subapp:\"web-service\""));

        // AND 后、括号内的 - 也能识别
        assertFalse(DslMatcher.matches(log(), "loglevel:WARN AND (-subapp:\"web-service\")"));
    }

    @Test
    void hyphenInsideValueIsNotOperator() {
        assertTrue(DslMatcher.matches(log(), "subapp:web-service"));
        assertTrue(DslMatcher.matches(log(), "@timestamp:\"2026-11-28T23:05:30\""));
        assertTrue(DslMatcher.matches(log(), "message:\"ioEventLoop-4-3\""));
        assertFalse(DslMatcher.matches(log(), "subapp:admin-service"));
    }

    @Test
    void emptyAndInvalidPatterns() {
        assertTrue(DslMatcher.matches(log(), null));
        assertTrue(DslMatcher.matches(log(), "   "));
        assertFalse(DslMatcher.matches(log(), "message:\"未闭合"));
        assertFalse(DslMatcher.matches(log(), "AND loglevel:WARN"));
        assertFalse(DslMatcher.matches(null, "loglevel:WARN"));
    }

    @Test
    void bufferCapFallsBackToLocalArrays() {
        int old = DslMatcher.getMaxBufferSlots();
        try {
            DslMatcher.setMaxBufferSlots(2);
            Map<String, Object> m = log();
            m.put("message", "alpha beta gamma");
            // 3 个词条超过上限，走临时数组，结果必须仍正确
            assertTrue(DslMatcher.matches(m,
                    "message:\"alpha\" AND message:\"beta\" AND message:\"gamma\""));
            assertFalse(DslMatcher.matches(m,
                    "message:\"alpha\" AND message:\"delta\" AND message:\"gamma\""));
            assertTrue(DslMatcher.matches(m, "message:\"alpha\""));
        } finally {
            DslMatcher.setMaxBufferSlots(old);
        }
    }

    @Test
    void reusedBuffersDoNotLeakResults() {
        Map<String, Object> m = log();
        m.put("message", "alpha beta");
        m.put("subapp", "web");

        // 复用同一线程的缓冲区，交替不同策略、不同日志，结果不能被上一次污染
        assertTrue(DslMatcher.matches(m, "message:\"alpha\" AND subapp:\"web\""));
        assertFalse(DslMatcher.matches(m, "message:\"alpha\" -subapp:\"web\""));
        assertTrue(DslMatcher.matches(m, "message:\"alpha\" OR -subapp:\"web\""));
        assertFalse(DslMatcher.matches(m, "message:\"gamma\""));
        assertTrue(DslMatcher.matches(m, "message:\"beta\""));

        Map<String, Object> other = log();
        other.put("message", "alpha gamma");
        other.put("subapp", "batch");
        assertFalse(DslMatcher.matches(other, "message:\"alpha\" AND subapp:\"web\""));
        assertTrue(DslMatcher.matches(other, "message:\"alpha\" -subapp:\"web\""));
    }

    @Test
    void cachedAstIsSafeAcrossThreads() throws InterruptedException {
        String pattern = "message:\"Unable to connect\" AND loglevel:WARN OR \"ClosedChannelException\"";
        int threads = 8;
        int loops = 2000;
        CountDownLatch start = new CountDownLatch(1);
        CountDownLatch done = new CountDownLatch(threads);
        AtomicInteger ok = new AtomicInteger();
        for (int t = 0; t < threads; t++) {
            new Thread(() -> {
                try {
                    start.await();
                    for (int i = 0; i < loops; i++) {
                        if (DslMatcher.matches(log(), pattern)) {
                            ok.incrementAndGet();
                        }
                    }
                } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                } finally {
                    done.countDown();
                }
            }).start();
        }
        start.countDown();
        done.await();
        assertTrue(ok.get() == threads * loops);
    }
}
