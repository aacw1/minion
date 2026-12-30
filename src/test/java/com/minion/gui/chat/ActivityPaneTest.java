package com.minion.gui.chat;

import com.google.gson.JsonObject;
import com.minion.core.tools.ToolResult;
import com.minion.gui.session.SessionController;
import javafx.application.Platform;
import javafx.embed.swing.JFXPanel;
import javafx.scene.Node;
import javafx.scene.Parent;
import javafx.scene.control.Button;
import javafx.scene.control.Label;
import javafx.scene.control.ScrollPane;
import javafx.scene.control.Tooltip;
import javafx.scene.text.Text;
import org.junit.BeforeClass;
import org.junit.Test;

import java.util.concurrent.Callable;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;

/** 子代理活动面板（对齐 HTML 效果图）：卡片默认全部收起，展开区只显示最近日志/最终报告/失败详情。 */
public class ActivityPaneTest {

    private static JFXPanel fxHost;

    @BeforeClass
    public static void initFx() throws Exception {
        if (fxHost == null) {
            final CountDownLatch latch = new CountDownLatch(1);
            javax.swing.SwingUtilities.invokeAndWait(new Runnable() {
                @Override public void run() {
                    fxHost = new JFXPanel();
                    latch.countDown();
                }
            });
            assertTrue("JavaFX toolkit 启动超时", latch.await(20, TimeUnit.SECONDS));
            Platform.setImplicitExit(false);
        }
    }

    private static <T> T onFx(Callable<T> body) throws Exception {
        final Object[] result = new Object[1];
        final Throwable[] error = new Throwable[1];
        final CountDownLatch done = new CountDownLatch(1);
        Platform.runLater(new Runnable() {
            @Override public void run() {
                try {
                    result[0] = body.call();
                } catch (Throwable t) {
                    error[0] = t;
                } finally {
                    done.countDown();
                }
            }
        });
        assertTrue("FX 任务超时", done.await(20, TimeUnit.SECONDS));
        if (error[0] != null) throw new AssertionError(error[0]);
        @SuppressWarnings("unchecked") T out = (T) result[0];
        return out;
    }

    private static String textOf(Node n) {
        StringBuilder sb = new StringBuilder();
        collectText(n, sb);
        return sb.toString();
    }

    private static void collectText(Node n, StringBuilder sb) {
        if (n instanceof Label) {
            String t = ((Label) n).getText();
            if (t != null) sb.append(t).append('\n');
        }
        if (n instanceof Text) {
            String t = ((Text) n).getText();
            if (t != null) sb.append(t).append('\n');
        }
        if (n instanceof Button && ((Button) n).getGraphic() != null) {
            collectText(((Button) n).getGraphic(), sb);
        }
        // 测试不把面板挂进 Scene：ScrollPane 的 content 可能尚未进入 skin 的 children，直接取 content 遍历
        if (n instanceof ScrollPane) {
            Node content = ((ScrollPane) n).getContent();
            if (content != null) collectText(content, sb);
        }
        if (n instanceof Parent) {
            for (Node c : ((Parent) n).getChildrenUnmodifiable()) collectText(c, sb);
        }
    }

    /** 卡片摘要按钮上的完整任务说明 Tooltip（信息不因去掉“初始任务”段而丢失）。 */
    private static String tooltipOf(Node n) {
        if (n instanceof Button) {
            Tooltip tip = ((Button) n).getTooltip();
            if (tip != null) return tip.getText();
        }
        if (n instanceof Parent) {
            for (Node c : ((Parent) n).getChildrenUnmodifiable()) {
                String t = tooltipOf(c);
                if (t != null && !t.isEmpty()) return t;
            }
        }
        return "";
    }

    private static String repeat(String s, int n) {
        StringBuilder sb = new StringBuilder(s.length() * n);
        for (int i = 0; i < n; i++) sb.append(s);
        return sb.toString();
    }

    @Test
    public void doneCard_collapsedByDefault_openShowsFullReportWithoutProcessOrInitialTaskSection() throws Exception {
        onFx(() -> {
            String task = "完整任务入参-HEAD " + repeat("任务说明", 30)
                    + "\n第二行：必须保留的交付要求-TAIL";
            String report = "最终报告-HEAD " + repeat("报告内容", 1200) + " -最终报告-TAIL";
            SessionController c = new SessionController();
            c.onSubAgentStart(7, task);
            c.onSubAgentThinking(7, "过程思考-不应展示");
            c.onSubAgentDelta(7, "过程正文-不应展示");
            c.onSubAgentToolCall(7, "call-1", "Bash", new JsonObject());
            c.onSubAgentToolResult(7, "call-1", "Bash", ToolResult.success("ok"));
            c.onSubAgentNotice(7, "服务异常，正在重试");
            c.onSubAgentDone(7, report, "报告摘要-含落盘路径");
            SessionController.Activity a = c.activities().get(0);

            ActivityPane pane = new ActivityPane(null);
            assertFalse("所有卡片默认收起", pane.isOpen(a, "done"));
            String closed = textOf(pane.card(a, "done"));
            assertFalse("收起时不显示报告", closed.contains(report));

            assertTrue("点击展开", pane.toggleOpen(a, "done"));
            String text = textOf(pane.card(a, "done"));
            assertTrue("应显示最终报告标签", text.contains("最终报告"));
            assertTrue("终态右侧应显示“已结束”", text.contains("已结束"));
            assertTrue("报告开头不得被尾部截断吞掉", text.contains("最终报告-HEAD"));
            assertTrue("报告结尾必须完整显示", text.contains("-最终报告-TAIL"));
            assertTrue("报告全文应完整展示，而非只留 3000 字尾部", text.contains(report));
            assertFalse("效果图没有“初始任务”段", text.contains("初始任务"));
            assertFalse("完成后不得显示思考过程", text.contains("过程思考-不应展示"));
            assertFalse("完成后不得显示正文过程", text.contains("过程正文-不应展示"));
            assertFalse("完成后不得显示重试提示日志", text.contains("服务异常，正在重试"));
            assertFalse("完成卡片不混入带落盘路径的摘要", text.contains("报告摘要-含落盘路径"));
            assertTrue("卡片摘要显示任务标题", text.contains("完整任务入参-HEAD"));
            assertTrue("完整任务说明挂在卡片 Tooltip", tooltipOf(pane.card(a, "done")).contains(task));

            assertFalse("再次点击收起", pane.toggleOpen(a, "done"));
            String collapsed = textOf(pane.card(a, "done"));
            assertFalse("收起后不再显示完整报告", collapsed.contains(report));
            assertTrue("再次点击恢复展开", pane.toggleOpen(a, "done"));
            assertTrue("重新展开后报告仍在", textOf(pane.card(a, "done")).contains(report));
            return null;
        });
    }

    @Test
    public void failedCard_collapsedByDefault_openShowsErrorBoxWithoutProcess() throws Exception {
        onFx(() -> {
            SessionController c = new SessionController();
            c.onSubAgentStart(3, "失败任务初始入参");
            c.onSubAgentThinking(3, "失败前过程日志-不应展示");
            c.onSubAgentNotice(3, "普通重试提示");
            c.onSubAgentFailed(3, "失败原因：灵豆达到限额");
            SessionController.Activity a = c.activities().get(0);
            ActivityPane pane = new ActivityPane(null);

            assertFalse("所有卡片默认收起", pane.isOpen(a, "failed"));
            assertTrue("点击展开", pane.toggleOpen(a, "failed"));
            String text = textOf(pane.card(a, "failed"));
            assertTrue(text.contains("失败详情"));
            assertTrue("失败终态右侧应显示“已结束”", text.contains("已结束"));
            assertTrue(text.contains("执行失败："));
            assertTrue(text.contains("失败原因：灵豆达到限额"));
            assertFalse("失败终态不得混入过程日志", text.contains("失败前过程日志-不应展示"));
            assertFalse("失败终态不得显示最终报告标签", text.contains("最终报告"));
            assertFalse("效果图没有“初始任务”段", text.contains("初始任务"));
            return null;
        });
    }

    @Test
    public void runningCard_collapsedByDefault_openShowsStructuredRecentLogOnly() throws Exception {
        onFx(() -> {
            SessionController c = new SessionController();
            c.onSubAgentStart(5, "运行任务入参-" + repeat("很长", 30));
            c.onSubAgentThinking(5, "过程日志-可见");
            c.onSubAgentToolCall(5, "call-1", "Bash", new JsonObject());
            c.onSubAgentToolResult(5, "call-1", "Bash", ToolResult.success("执行输出"));
            SessionController.Activity a = c.activities().get(0);
            ActivityPane pane = new ActivityPane(null);

            assertFalse("运行中默认收起", pane.isOpen(a, "running"));
            String closed = textOf(pane.card(a, "running"));
            assertFalse("收起时不显示过程日志", closed.contains("过程日志-可见"));
            assertFalse("收起时不显示任务正文块", closed.contains("初始任务"));

            assertTrue("点击运行中条目展开", pane.toggleOpen(a, "running"));
            String open = textOf(pane.card(a, "running"));
            assertTrue("展开区应显示最近日志标签", open.contains("最近日志"));
            assertTrue("运行中应显示实时更新", open.contains("实时更新"));
            assertTrue("运行中不显示已结束", !open.contains("已结束"));
            assertTrue("运行中显示过程日志", open.contains("过程日志-可见"));
            assertTrue("运行中显示工具调用行", open.contains("Bash"));
            assertTrue("运行中显示工具结果行", open.contains("执行输出"));
            assertFalse("运行中不显示最终报告", open.contains("最终报告"));
            assertFalse("效果图没有“初始任务”段", open.contains("初始任务"));
            assertFalse("再次点击收起", pane.toggleOpen(a, "running"));
            return null;
        });
    }

    @Test
    public void taskSummaryAndSubtitle_splitDescriptionWithoutDuplication() {
        assertEquals("第一行标题", ActivityPane.taskSummary("第一行标题\n第二行说明"));
        assertEquals("第二行说明", ActivityPane.taskSubtitle("第一行标题\n第二行说明"));
        assertEquals("子代理任务", ActivityPane.taskSummary("  "));
        assertEquals("", ActivityPane.taskSubtitle("短任务"));
        String longLine = repeat("很长", 30);
        String title = ActivityPane.taskSummary(longLine);
        String subtitle = ActivityPane.taskSubtitle(longLine);
        assertTrue("标题超长截断加省略号", title.endsWith("…"));
        assertTrue("副标题承接标题截断后的剩余文字", subtitle.startsWith("很长"));
        assertTrue("标题与副标题不重复整段原文", subtitle.length() <= 81);
    }
}
