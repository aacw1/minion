package com.minion.gui.chat;

import com.minion.gui.session.EventList;
import com.minion.gui.session.SessionController;
import com.minion.gui.session.SessionHandle;
import javafx.application.Platform;
import javafx.embed.swing.JFXPanel;
import javafx.event.Event;
import javafx.scene.Node;
import javafx.scene.Parent;
import javafx.scene.control.Label;
import javafx.scene.control.TextInputControl;
import javafx.scene.input.MouseButton;
import javafx.scene.input.MouseEvent;
import org.junit.BeforeClass;
import org.junit.Test;

import java.util.concurrent.Callable;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;

import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNotNull;
import static org.junit.Assert.assertTrue;

/** 轮末「工作过程」折叠摘要的真实点击展开回归（JFXPanel 真实组件）。 */
public class ChatViewFoldTest {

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

    private static SessionHandle handle() {
        return new SessionHandle("fold-test", "ws", null, null, null, "测试", false, null);
    }

    private static EventList.Ev ev(EventList.Kind kind, String text, Object data) {
        return new EventList.Ev(kind, text, data);
    }

    private static String textOf(Node n) {
        StringBuilder sb = new StringBuilder();
        collectText(n, sb);
        return sb.toString();
    }

    private static void collectText(Node n, StringBuilder sb) {
        if (n instanceof TextInputControl) {
            String t = ((TextInputControl) n).getText();
            if (t != null) sb.append(t).append('\n');
        } else if (n instanceof Label) {
            String t = ((Label) n).getText();
            if (t != null) sb.append(t).append('\n');
        }
        if (n instanceof Parent) {
            for (Node c : ((Parent) n).getChildrenUnmodifiable()) collectText(c, sb);
        }
    }

    private static Node find(Node n, String style) {
        if (n.getStyleClass() != null && n.getStyleClass().contains(style)) return n;
        if (n instanceof Parent) {
            for (Node c : ((Parent) n).getChildrenUnmodifiable()) {
                Node hit = find(c, style);
                if (hit != null) return hit;
            }
        }
        return null;
    }

    private static Node rowContaining(ChatView view, String needle) {
        for (Node row : view.getChildren()) {
            if (textOf(row).contains(needle)) return row;
        }
        throw new AssertionError("找不到包含文本的段行: " + needle);
    }

    private static void click(Node target) {
        Event.fireEvent(target, new MouseEvent(MouseEvent.MOUSE_CLICKED,
                1, 1, 1, 1, MouseButton.PRIMARY, 1,
                false, false, false, false, true, false, false, false, false, false, null));
    }

    @Test
    public void clickWorkProcessSummary_expandsAndCollapses() throws Exception {
        onFx(() -> {
            EventList events = new EventList();
            events.add(ev(EventList.Kind.USER_MESSAGE, "任务", null));
            events.add(ev(EventList.Kind.THINKING, "思考内容-THINK", null));
            events.add(ev(EventList.Kind.TOOL_CALL, "Bash", "{\"command\":\"echo hi\"}"));
            events.add(ev(EventList.Kind.TOOL_RESULT, "Bash", "ok\n执行结果"));
            events.add(ev(EventList.Kind.CONTENT, "最终回答-ANSWER", null));
            events.add(ev(EventList.Kind.STATS, "⏱ 1s · 10 tokens", null));
            ChatView view = new ChatView(events, handle());
            view.bind(true);

            Node summaryRow = find(view, "turn-fold-summary");
            assertNotNull("应生成工作过程折叠摘要", summaryRow);
            assertTrue(textOf(summaryRow).contains("工作过程"));
            assertTrue("轮末过程卡应已折叠", textOf(view).contains("最终回答-ANSWER"));
            Node thinkRow = rowContaining(view, "思考内容-THINK");
            Node toolRow = rowContaining(view, "echo hi");
            assertFalse(thinkRow.isVisible());
            assertFalse(thinkRow.isManaged());
            assertFalse(toolRow.isVisible());
            assertFalse(toolRow.isManaged());

            Node text = find(summaryRow, "msg-textarea");
            assertNotNull("摘要行包含可点击正文", text);
            click(text);
            assertTrue("点击摘要正文应能展开被折叠的过程卡：\n" + textOf(summaryRow),
                    textOf(summaryRow).contains("点击收起"));
            assertTrue("展开后过程卡可见", thinkRow.isVisible() && thinkRow.isManaged());
            assertTrue("展开后工具卡可见", toolRow.isVisible() && toolRow.isManaged());

            click(text);
            assertFalse("再次点击应能收起：\n" + textOf(summaryRow),
                    textOf(summaryRow).contains("点击收起"));
            assertFalse("收起后过程卡隐藏", thinkRow.isVisible() || thinkRow.isManaged());
            assertFalse("收起后工具卡隐藏", toolRow.isVisible() || toolRow.isManaged());
            return null;
        });
    }

    @Test
    public void subagentFlood_recreatedViewStillShowsMainConversation() throws Exception {
        onFx(() -> {
            SessionController c = new SessionController();
            c.onUserMessage("主任务-USER");
            c.onContent("主回答-ANSWER");
            for (int i = 0; i < 6000; i++) c.onSubAgentDelta(1, "子代理流式增量-" + i);
            ChatView view = new ChatView(c.eventList(), handle());
            view.bind(true);
            String text = textOf(view);
            assertTrue("子代理大量流式事件不得挤掉主会话正文：\n" + text,
                    text.contains("主任务-USER"));
            assertTrue(text.contains("主回答-ANSWER"));
            return null;
        });
    }
}
