package com.omnikit.util;

import java.util.Map;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import javax.swing.SwingUtilities;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * EDT 卡顿监控：定期向 Swing 事件队列投递探针，若探针超过阈值仍未被执行，
 * 说明 EDT 正被耗时操作（同步网络/数据库 I/O 等）阻塞，立即记录 EDT 当前调用栈，
 * 用于定位界面无响应（输入框卡死）的根因。
 */
public final class EdtWatchdog {
    
    private static final Logger logger = LoggerFactory.getLogger(EdtWatchdog.class);
    
    /**
     * 判定 EDT 阻塞的阈值（毫秒）
     */
    private static final long BLOCK_THRESHOLD_MS = 1000L;
    
    /**
     * 正常情况下的采样间隔（毫秒）
     */
    private static final long SAMPLE_INTERVAL_MS = 500L;
    
    /**
     * 阻塞栈最多记录的帧数
     */
    private static final int MAX_STACK_FRAMES = 25;
    
    /**
     * 启动宽限期（毫秒）：冷启动时 EDT 需完成类加载、FlatLaf 原生库初始化等一次性工作，
     * 期间超过阈值不输出 EDT-BLOCK 告警，宽限期结束后恢复正常检测
     */
    private static final long STARTUP_GRACE_MS = 15_000L;
    
    /**
     * 防止重复启动监控线程
     */
    private static final AtomicBoolean STARTED = new AtomicBoolean(false);
    
    private EdtWatchdog() {
    }
    
    /**
     * 启动后台监控线程（守护线程），应用生命周期内常驻；重复调用仅生效一次
     */
    public static void start() {
        if (!STARTED.compareAndSet(false, true)) {
            return;
        }
        Thread watchdog = new Thread(EdtWatchdog::watchLoop, "edt-watchdog");
        watchdog.setDaemon(true);
        watchdog.start();
    }
    
    private static void watchLoop() {
        final long graceDeadline = System.currentTimeMillis() + STARTUP_GRACE_MS;
        while (true) {
            CountDownLatch done = new CountDownLatch(1);
            long startNanos = System.nanoTime();
            SwingUtilities.invokeLater(done::countDown);
            try {
                if (!done.await(BLOCK_THRESHOLD_MS, TimeUnit.MILLISECONDS)) {
                    if (System.currentTimeMillis() < graceDeadline) {
                        // 启动宽限期：等待本次启动初始化结束；若宽限期结束仍未恢复，则进入正常告警流程
                        long remainingGraceMs = Math.max(1L, graceDeadline - System.currentTimeMillis());
                        if (done.await(remainingGraceMs, TimeUnit.MILLISECONDS)) {
                            Thread.sleep(SAMPLE_INTERVAL_MS);
                            continue;
                        }
                    }
                    long elapsedMs = TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - startNanos);
                    logger.warn("[EDT-BLOCK] EDT 已阻塞超过 {} ms（当前 {} ms），调用栈:{}", BLOCK_THRESHOLD_MS, elapsedMs, edtStack());
                    // 等待本次阻塞结束，避免同一卡顿反复刷日志；超过 60 s 继续等待并记录，恢复后仍输出总耗时
                    while (!done.await(60, TimeUnit.SECONDS)) {
                        long blockedMs = TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - startNanos);
                        logger.warn("[EDT-BLOCK] EDT 已持续阻塞约 {} ms，仍未恢复", blockedMs);
                    }
                    long blockedMs = TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - startNanos);
                    logger.warn("[EDT-BLOCK] EDT 已恢复，本次阻塞耗时约 {} ms", blockedMs);
                }
                Thread.sleep(SAMPLE_INTERVAL_MS);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                return;
            }
        }
    }
    
    /**
     * 抓取 EDT 当前调用栈文本（取前 {@link #MAX_STACK_FRAMES} 帧）
     */
    private static String edtStack() {
        StringBuilder sb = new StringBuilder();
        Map<Thread, StackTraceElement[]> stacks = Thread.getAllStackTraces();
        for (Map.Entry<Thread, StackTraceElement[]> entry : stacks.entrySet()) {
            Thread thread = entry.getKey();
            if (thread != null && thread.getName().startsWith("AWT-EventQueue-")) {
                int count = 0;
                for (StackTraceElement frame : entry.getValue()) {
                    if (count >= MAX_STACK_FRAMES) {
                        break;
                    }
                    sb.append("\n\tat ").append(frame);
                    count++;
                }
                break;
            }
        }
        return sb.isEmpty() ? "（未找到 AWT-EventQueue-* 线程栈）" : sb.toString();
    }
}
