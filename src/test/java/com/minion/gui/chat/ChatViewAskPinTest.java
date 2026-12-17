package com.minion.gui.chat;

import com.minion.gui.session.EventList;
import com.minion.gui.session.SessionHandle;
import javafx.application.Platform;
import javafx.embed.swing.JFXPanel;
import javafx.scene.Node;
import javafx.scene.Parent;
import javafx.scene.control.Label;
import javafx.scene.control.TextInputControl;
import org.junit.BeforeClass;
import org.junit.Test;

import java.util.concurrent.Callable;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;

/**
 * 提问挂起期间置底（2026-12-17）：AskUserQuestion 等待回答时，后到的并行工具卡/工具结果/
 * 子代理输出等消息必须排在提问卡上面，提问卡始终是消息区最后一条；回答/工具结果到达后释放，
 * 回答紧跟提问卡、后续正文恢复正常追加顺序。
 */
public class ChatViewAskPinTest {

    private static final String ASK_JSON = "{\"question\":\"请选择方案？\",\"header\":\"方案选择\","
            + "\"options\":[{\"label\":\"A方案\",\"description\":\"说明A\"},{\"label\":\"B方案\",\"description\":\"说明B\"}]}";

    private static JFXPanel fxHost; // 强引用：防 JFXPanel 被回收导致 toolkit 退出

    @BeforeClass
    public static void initFx() throws Exception {
        if (fxHost == null) {
            final CountDownLatch latch = new CountDownLatch(1);
            javax.swing.SwingUtilities.invokeAndWait(new Runnable() {
                @Override public void run() {
                    fxHost = new JFXPanel(); // 构造即启动 JavaFX toolkit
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
        return new SessionHandle("ask-pin-test", "ws", null, null, null, "测试", false, null);
    }

    private static EventList.Ev ev(EventList.Kind kind, String text, Object data) {
        return new EventList.Ev(kind, text, data);
    }

    private static EventList.Ev ev(EventList.Kind kind, String text, Object data, int subAgentId) {
        return new EventList.Ev(kind, text, data, subAgentId);
    }

    /** 节点树内所有 Label / 文本输入控件的文字拼接（子串匹配定位某一行） */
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

    private static int indexOfRow(ChatView view, String needle) {
        for (int i = 0; i < view.getChildren().size(); i++) {
            if (textOf(view.getChildren().get(i)).contains(needle)) return i;
        }
        return -1;
    }

    @Test
    public void releaseRules_answerResultAndTurnBoundaryOnly() {
        assertTrue(ChatView.releasesPinnedAsk(EventList.Kind.USER_SUPPLEMENT, "【输入】"));
        assertTrue(ChatView.releasesPinnedAsk(EventList.Kind.USER_MESSAGE, "【输入】"));
        assertTrue(ChatView.releasesPinnedAsk(EventList.Kind.TOOL_RESULT, "AskUserQuestion"));
        assertTrue(ChatView.releasesPinnedAsk(EventList.Kind.ERROR, "【系统】"));
        assertTrue(ChatView.releasesPinnedAsk(EventList.Kind.STATS, "【系统】"));
        assertFalse(ChatView.releasesPinnedAsk(EventList.Kind.TOOL_CALL, "AskUserQuestion"));
        assertFalse("其它工具结果不解除置底", ChatView.releasesPinnedAsk(EventList.Kind.TOOL_RESULT, "Bash"));
        assertFalse(ChatView.releasesPinnedAsk(EventList.Kind.TOOL_RESULT, null));
        assertFalse(ChatView.releasesPinnedAsk(EventList.Kind.CONTENT, "【回复】"));
        assertFalse(ChatView.releasesPinnedAsk(EventList.Kind.WARNING, "【系统】"));
        assertFalse(ChatView.releasesPinnedAsk(EventList.Kind.SUB_AGENT_DONE, "【工具】"));
    }

    /** 挂起期间并行工具卡/工具结果/子代理正文/思考都排在提问卡上面，提问卡是最后一个子节点 */
    @Test
    public void pendingAsk_staysLastWhileOtherEventsArrive() throws Exception {
        onFx(() -> {
            EventList events = new EventList();
            events.add(ev(EventList.Kind.USER_MESSAGE, "给我方案", null));
            events.add(ev(EventList.Kind.CONTENT, "正文内容-BODY", null));
            events.add(ev(EventList.Kind.TOOL_CALL, "AskUserQuestion", ASK_JSON));
            // 提问挂起后，同批并行工具与子代理仍在产出
            events.add(ev(EventList.Kind.TOOL_CALL, "Bash", "{\"command\":\"ls\"}"));
            events.add(ev(EventList.Kind.TOOL_RESULT, "Bash", "ok\n文件列表"));
            events.add(ev(EventList.Kind.THINKING, "子代理思考过程", null, 1));
            events.add(ev(EventList.Kind.CONTENT, "并行子代理正文-SUB", null, 1));

            ChatView view = new ChatView(events, handle());
            view.bind(true); // 事件数 <12：同步全量重放，末尾 flushStreams 落地流式段

            int n = view.getChildren().size();
            assertEquals("置底提问卡必须是最后一条：\n" + dump(view), n - 1, indexOfRow(view, "模型向你提问"));
            int bash = indexOfRow(view, "Bash");
            int sub = indexOfRow(view, "并行子代理正文-SUB");
            int think = indexOfRow(view, "子代理思考过程");
            int body = indexOfRow(view, "正文内容-BODY");
            assertTrue("正文在提问之前", body >= 0 && body < indexOfRow(view, "模型向你提问"));
            assertTrue("并行工具卡排在提问卡上面", bash >= 0 && bash < n - 1);
            assertTrue("子代理正文排在提问卡上面", sub >= 0 && sub < n - 1);
            assertTrue("子代理思考排在提问卡上面", think >= 0 && think < n - 1);
            return null;
        });
    }

    /** 回答到达即释放：回答紧跟提问卡，随后成功行/后续正文按正常顺序追加 */
    @Test
    public void answer_releasesPinAndFollowsAskCard() throws Exception {
        onFx(() -> {
            EventList events = new EventList();
            events.add(ev(EventList.Kind.USER_MESSAGE, "给我方案", null));
            events.add(ev(EventList.Kind.CONTENT, "正文内容-BODY", null));
            events.add(ev(EventList.Kind.TOOL_CALL, "AskUserQuestion", ASK_JSON));
            events.add(ev(EventList.Kind.TOOL_CALL, "Bash", "{\"command\":\"ls\"}"));
            events.add(ev(EventList.Kind.TOOL_RESULT, "Bash", "ok\n文件列表"));
            events.add(ev(EventList.Kind.USER_SUPPLEMENT, "我的回答-ANSWER-XYZ", null));
            events.add(ev(EventList.Kind.TOOL_RESULT, "AskUserQuestion", "ok\n我的回答-ANSWER-XYZ"));
            events.add(ev(EventList.Kind.CONTENT, "最终回复-END", null));
            events.add(ev(EventList.Kind.STATS, "⏱ 12s · 200 tokens", null));

            ChatView view = new ChatView(events, handle());
            view.bind(true);

            int n = view.getChildren().size();
            int ask = indexOfRow(view, "模型向你提问");
            int answer = indexOfRow(view, "我的回答-ANSWER-XYZ");
            int bash = indexOfRow(view, "Bash");
            int success = indexOfRow(view, "AskUserQuestion 成功");
            int end = indexOfRow(view, "最终回复-END");
            int stats = indexOfRow(view, "12s · 200 tokens");
            assertTrue("提问卡存在", ask >= 0);
            assertEquals("回答紧跟提问卡之后（置底已释放）", ask + 1, answer);
            assertTrue("并行工具卡仍在提问卡上面", bash >= 0 && bash < ask);
            assertTrue("回答后的成功行按正常顺序追加", success > answer);
            assertTrue("后续正文在成功行之后", end > success);
            assertTrue("统计行在轮末", stats > end);
            assertEquals("轮末统计行是最后一条", n - 1, stats);
            return null;
        });
    }

    /** 终止/失败路径：AskUserQuestion 的工具结果（非 ok）到达即释放，后续警告/统计正常排在其后 */
    @Test
    public void askToolResultWithoutAnswer_releasesPin() throws Exception {
        onFx(() -> {
            EventList events = new EventList();
            events.add(ev(EventList.Kind.USER_MESSAGE, "给我方案", null));
            events.add(ev(EventList.Kind.TOOL_CALL, "AskUserQuestion", ASK_JSON));
            events.add(ev(EventList.Kind.TOOL_RESULT, "AskUserQuestion", "error:已取消（用户停止）"));
            events.add(ev(EventList.Kind.WARNING, "本轮已被中断", null));
            events.add(ev(EventList.Kind.STATS, "⏱ 1s · 10 tokens", null));

            ChatView view = new ChatView(events, handle());
            view.bind(true);

            int n = view.getChildren().size();
            int ask = indexOfRow(view, "模型向你提问");
            int result = indexOfRow(view, "AskUserQuestion 失败");
            int warn = indexOfRow(view, "本轮已被中断");
            int stats = indexOfRow(view, "1s · 10 tokens");
            assertTrue(ask >= 0 && result > ask);
            assertTrue(warn > result);
            assertTrue(stats > warn);
            assertEquals("终止后统计行正常在最后", n - 1, stats);
            return null;
        });
    }

    /** 测试失败时 dump 子节点摘要，便于定位顺序 */
    private static String dump(ChatView view) {
        StringBuilder sb = new StringBuilder();
        for (int i = 0; i < view.getChildren().size(); i++) {
            String t = textOf(view.getChildren().get(i)).replace('\n', ' ');
            sb.append(i).append(": ").append(t.length() > 80 ? t.substring(0, 80) : t).append('\n');
        }
        return sb.toString();
    }
}
