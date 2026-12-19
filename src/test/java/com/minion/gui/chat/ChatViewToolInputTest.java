package com.minion.gui.chat;

import com.minion.gui.session.EventList;
import com.minion.gui.session.SessionHandle;
import javafx.application.Platform;
import javafx.embed.swing.JFXPanel;
import javafx.scene.Node;
import javafx.scene.Parent;
import javafx.scene.control.Label;
import org.junit.BeforeClass;
import org.junit.Test;

import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.Callable;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNotNull;
import static org.junit.Assert.assertSame;
import static org.junit.Assert.assertTrue;

/**
 * 工具卡入参完整展示（2026-12-19，JFXPanel 真实 ChatView）：
 * 默认折叠且折叠态不持有正文；展开后入参始终是完整原始 JSON、只读可全选；
 * 结果到达只更新结果分区，不覆盖入参、不清选区、不折叠卡片。
 */
public class ChatViewToolInputTest {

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
        return new SessionHandle("tool-input-test", "ws", null, null, null, "测试", false, null);
    }

    private static EventList.Ev ev(EventList.Kind kind, String text, Object data) {
        return new EventList.Ev(kind, text, data);
    }

    private static CollapsibleText findCollapsible(Node n) {
        if (n instanceof CollapsibleText) return (CollapsibleText) n;
        if (n instanceof Parent) {
            for (Node c : ((Parent) n).getChildrenUnmodifiable()) {
                CollapsibleText found = findCollapsible(c);
                if (found != null) return found;
            }
        }
        return null;
    }

    private static void collectLabels(Node n, List<String> out) {
        if (n instanceof Label) {
            String t = ((Label) n).getText();
            if (t != null) out.add(t);
        }
        if (n instanceof Parent) {
            for (Node c : ((Parent) n).getChildrenUnmodifiable()) collectLabels(c, out);
        }
    }

    private static int countTextAreas(Node n) {
        int count = n instanceof MessageTextArea ? 1 : 0;
        if (n instanceof Parent) {
            for (Node c : ((Parent) n).getChildrenUnmodifiable()) count += countTextAreas(c);
        }
        return count;
    }

    private static String repeat(char c, int n) {
        StringBuilder sb = new StringBuilder(n);
        for (int i = 0; i < n; i++) sb.append(c);
        return sb.toString();
    }

    /** 结果已回的完整入参：默认折叠 → 展开可见完整入参+结果；入参只读、可全选。 */
    @Test
    public void completedToolCall_expandShowsFullInputAndResult_readOnlySelectable() throws Exception {
        onFx(() -> {
            final String args = "{\"command\":\"echo " + repeat('x', 900) + "\",\"timeoutSeconds\":30}";
            EventList events = new EventList();
            events.add(ev(EventList.Kind.TOOL_CALL, "Bash", args));
            events.add(ev(EventList.Kind.TOOL_RESULT, "Bash", "ok\n执行结果-RESULT"));
            ChatView view = new ChatView(events, handle());
            view.bind(true);

            CollapsibleText card = findCollapsible(view);
            assertNotNull("应生成工具卡", card);
            assertFalse("工具卡仍默认折叠", card.isExpanded());
            assertEquals("折叠态不挂载正文分区", 0, countTextAreas(card));
            for (MessageTextArea area : card.contentAreas()) {
                assertEquals("折叠态正文区不得持有文本", "", area.getText());
            }

            card.setExpanded(true);
            assertEquals("展开后挂载入参+结果两个正文区", 2, countTextAreas(card));
            List<MessageTextArea> areas = card.contentAreas();
            MessageTextArea input = areas.get(0);
            MessageTextArea result = areas.get(1);
            assertEquals("长入参完整保留，不被摘要或结果截断", args, input.getText());
            assertEquals("结果分区独立展示", "执行结果-RESULT", result.getText());
            assertFalse("入参区只读", input.isEditable());
            assertFalse("结果区只读", result.isEditable());
            input.selectAll();
            assertEquals("原生全选即可选中完整原始入参", args, input.getSelectedText());

            List<String> labels = new ArrayList<String>();
            collectLabels(card, labels);
            assertTrue("应有入参分区标题", labels.contains("入参"));
            assertTrue("应有结果分区标题", labels.contains("结果"));
            assertFalse("普通工具不应出现变更预览分区", labels.contains("变更预览"));
            return null;
        });
    }

    /** 调用已展开并选中入参时结果到达：只更新结果分区，入参节点/文本/选区与展开态不动。 */
    @Test
    public void resultArrivesLater_preservesInputNodeSelectionAndExpandedState() throws Exception {
        final String args = "{\"command\":\"git status\",\"timeoutSeconds\":30}";
        final EventList events = new EventList();
        final ChatView[] viewHolder = new ChatView[1];
        final CollapsibleText[] cardHolder = new CollapsibleText[1];
        final MessageTextArea[] inputHolder = new MessageTextArea[1];

        onFx(() -> {
            events.add(ev(EventList.Kind.TOOL_CALL, "Bash", args));
            ChatView view = new ChatView(events, handle());
            view.bind(true);
            viewHolder[0] = view;
            CollapsibleText card = findCollapsible(view);
            cardHolder[0] = card;
            card.setExpanded(true);
            MessageTextArea input = card.contentAreas().get(0);
            inputHolder[0] = input;
            assertEquals(args, input.getText());
            assertEquals("运行中占位", ChatView.TOOL_RESULT_RUNNING, card.contentAreas().get(1).getText());
            input.selectAll();
            assertEquals(args, input.getSelectedText());
            return null;
        });

        events.add(ev(EventList.Kind.TOOL_RESULT, "Bash", "ok\n晚到结果-LATE"));
        onFx(() -> {
            CollapsibleText card = cardHolder[0];
            assertTrue("结果到达不折叠用户已展开的卡片", card.isExpanded());
            List<MessageTextArea> areas = card.contentAreas();
            assertSame("入参正文节点不重建", inputHolder[0], areas.get(0));
            assertEquals("入参文本原样保留", args, areas.get(0).getText());
            assertEquals("入参选区未被结果更新清除", args, areas.get(0).getSelectedText());
            assertEquals("结果分区更新为最终输出", "晚到结果-LATE", areas.get(1).getText());
            assertEquals("结果到达仍只有一张工具卡", 1, countCollapsibles(viewHolder[0]));

            card.setExpanded(false);
            assertEquals("收起后正文区清空", "", areas.get(0).getText());
            assertEquals("收起后结果区清空", "", areas.get(1).getText());
            card.setExpanded(true);
            assertEquals("再次展开入参仍在", args, areas.get(0).getText());
            assertEquals("再次展开结果仍在", "晚到结果-LATE", areas.get(1).getText());
            return null;
        });
    }

    /** Edit：完整原始入参 + diff 附加预览 + 结果三分区，原始字段不因 diff 而丢失。 */
    @Test
    public void editTool_expandShowsRawArgumentsDiffPreviewAndResult() throws Exception {
        onFx(() -> {
            final String editArgs = "{\"path\":\"a.java\",\"oldString\":\"旧行1\\n旧行2\","
                    + "\"newString\":\"旧行1\\n新行2\"}";
            EventList events = new EventList();
            events.add(ev(EventList.Kind.TOOL_CALL, "Edit", editArgs));
            events.add(ev(EventList.Kind.TOOL_RESULT, "Edit", "ok\n已修改"));
            ChatView view = new ChatView(events, handle());
            view.bind(true);

            CollapsibleText card = findCollapsible(view);
            assertFalse("Edit 卡仍默认折叠", card.isExpanded());
            card.setExpanded(true);
            List<MessageTextArea> areas = card.contentAreas();
            assertEquals("入参 + 变更预览 + 结果", 3, areas.size());
            assertEquals("入参是完整原始 JSON，含 oldString/newString", editArgs, areas.get(0).getText());
            assertEquals("diff 只作附加预览", "- 旧行2\n+ 新行2", areas.get(1).getText());
            assertEquals("结果独立展示", "已修改", areas.get(2).getText());
            assertEquals("三个分区都挂载到展开详情", 3, countTextAreas(card));

            List<String> labels = new ArrayList<String>();
            collectLabels(card, labels);
            assertTrue(labels.contains("入参"));
            assertTrue(labels.contains("变更预览"));
            assertTrue(labels.contains("结果"));
            return null;
        });
    }

    private static int countCollapsibles(Node n) {
        int count = n instanceof CollapsibleText ? 1 : 0;
        if (n instanceof Parent) {
            for (Node c : ((Parent) n).getChildrenUnmodifiable()) count += countCollapsibles(c);
        }
        return count;
    }
}
