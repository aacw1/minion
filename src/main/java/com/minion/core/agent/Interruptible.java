package com.minion.core.agent;

import com.minion.core.tools.ToolResult;

import java.util.concurrent.CancellationException;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import java.util.function.BooleanSupplier;

/** 可中断等待：主循环、子循环、压缩共用一份实现，避免三份 sleep/await 语义漂移。 */
final class Interruptible {

    private Interruptible() { }

    /** 100ms 小片轮询停止标志（停止按钮只置标志，不中断工作线程）。
     *  返回 false 表示已停止；线程被中断时抛 InterruptedException 由调用方处理。 */
    static boolean sleep(long ms, BooleanSupplier stopped) throws InterruptedException {
        long end = System.currentTimeMillis() + ms;
        while (System.currentTimeMillis() < end) {
            if (stopped.getAsBoolean()) return false;
            // Math.max(0, …)：跨毫秒边界/GC 停顿时差值可能为负，Thread.sleep 负值会抛 IllegalArgumentException
            Thread.sleep(Math.max(0, Math.min(100, end - System.currentTimeMillis())));
        }
        return !stopped.getAsBoolean();
    }

    /** 分段等待工具结果：返回 null 只表示「已停止/已取消」。
     *  Future 正常完成但值为 null 时兜底为错误结果，不得被误读为「已停止」。 */
    static ToolResult await(Future<ToolResult> future, BooleanSupplier stopped, long sliceMs)
            throws InterruptedException {
        while (true) {
            try {
                ToolResult result = future.get(sliceMs, TimeUnit.MILLISECONDS);
                return result != null ? result : ToolResult.error("工具执行失败");
            } catch (TimeoutException e) {
                if (stopped.getAsBoolean()) return null;
            } catch (ExecutionException e) {
                return ToolResult.error("工具执行异常: " + text(e));
            } catch (CancellationException e) {
                return null;
            }
        }
    }

    private static String text(Throwable e) {
        String m = e.getMessage();
        return m == null || m.trim().isEmpty() ? e.getClass().getSimpleName() : m;
    }
}
