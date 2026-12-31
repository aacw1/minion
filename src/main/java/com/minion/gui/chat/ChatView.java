package com.minion.gui.chat;

import com.google.gson.JsonObject;
import com.google.gson.JsonParser;
import com.minion.gui.CoalescingQueue;
import com.minion.gui.icon.IconFactory;
import com.minion.gui.session.EventList;
import com.minion.gui.session.EventList.Ev;
import com.minion.gui.session.SessionHandle;
import javafx.application.Platform;
import javafx.animation.PauseTransition;
import javafx.geometry.Pos;
import javafx.scene.Node;
import javafx.scene.control.Label;
import javafx.scene.control.OverrunStyle;
import javafx.scene.layout.HBox;
import javafx.scene.layout.Priority;
import javafx.scene.layout.Region;
import javafx.scene.layout.StackPane;
import javafx.scene.layout.VBox;
import javafx.scene.shape.SVGPath;
import javafx.util.Duration;

import java.util.ArrayList;
import java.util.Collections;
import java.util.IdentityHashMap;
import java.util.List;
import java.util.Set;
import java.util.function.DoubleConsumer;

/**
 * 会话消息区：按事件类型渲染为用户气泡 / AI 回复 / 思考卡 / 工具卡 / 错误横幅 / 系统脚注；
 * 正文列最大 740px 居中，行内仍是只读 MessageTextArea（原生选择复制）。
 * 订阅 EventList（事件来自后台线程，Listener 内 Platform.runLater 包装）。
 *
 * 流式身份 = (StreamKind, subAgentId)：THINK/REPLY 按活跃段引用就地更新正文（并发交错不串台、不起重复段），
 * NONE 静态行（输入/工具/系统等）永不参与就地更新；
 * 按 subAgentId 隔离——并发子代理与主代理的思考/正文交错时不串台（子代理段显示【子代理N】）。
 * 所有视觉容器共享同一个 body 引用，折叠/焦点治理/截断/选择复制的既有语义不变。
 */
public class ChatView extends VBox {

    /** 正文列最大宽度：与输入区同宽（窗口变窄时随视口收缩） */
    static final double CONTENT_WIDTH = 740;
    /** 用户气泡最大宽度 */
    static final double USER_BUBBLE_MAX = 600;

    /** 截断保活上限：段数超限即移除头部旧段（200 段 ≈ 2000+ 行，长会话滚动不卡） */
    private static final int MAX_SEGS = 200;

    private final EventList events;
    private final SessionHandle handle;
    /** 流式缓冲（按主人 subAgentId 分组）：THINKING/CONTENT 增量累积，轮次边界只清对应主人（纯逻辑，见 StreamBuffers） */
    private final StreamBuffers streams = new StreamBuffers();

    /** 活跃流段引用（按主人+流身份定位最近段）：并发交错下就地更新原段，不重复起段/重复前缀（纯逻辑，见 ActiveStreams） */
    private final ActiveStreams<Seg> activeStreams = new ActiveStreams<Seg>();

    /** 用户消息到达时的"滚动到底"回调（MainWindow 注入：强制贴底 + 布局完成后置底） */
    private Runnable scrollBottomRequest;

    /** MainWindow 注入：USER_MESSAGE 事件时请求滚动到底 */
    public void setScrollBottomRequest(Runnable r) { this.scrollBottomRequest = r; }

    /** 截断回调（MainWindow 注入：vvalue 补偿防历史区视口跳动；null 表示不补偿） */
    private DoubleConsumer trimListener;

    /** MainWindow 注入：头部段被截断时回调，参数 = 被删段高度合计（像素，补偿 vvalue 用） */
    public void setTrimListener(DoubleConsumer listener) { this.trimListener = listener; }

    /** 增量重放游标：已渲染到缓冲第几个事件（仅 FX 线程读写；直通渲染完成才推进，下次 bind 不重复） */
    private int replayed = 0;

    /** 上次展示结束时的滚动位置（MainWindow 切走时记、切回恢复；缓存视图内容连续，vvalue 语义保留） */
    private double savedVvalue = 1.0;

    /** 视图清理代数：clear() 递增，使清空前排队的 runLater 事件失效（事件仍在 EventList，重建时重放）。
     *  P1-5 起后台线程在入队时读取它（事件携带代数），故为 volatile */
    private volatile int clearGen = 0;

    /** 重放分批闸门：首次绑定/切回时历史按批渲染，期间直通事件入队，重放完再按序处理（见 ReplayGate） */
    private final ReplayGate replayGate = new ReplayGate();
    /** v3：重放历史时工具调用的耗时不可测（事件是同时回放的），不伪造成 0ms/1ms 展示 */
    private boolean replayingEvents;

    /** 每批渲染的历史事件条数：16 条/帧可把长会话首屏从"冻结数百 ms"摊到多帧，界面保持可响应 */
    private static final int REPLAY_BATCH = 12;

    /** 流式合并刷新时间窗（THINKING/CONTENT 增量按 80ms 合并，见 StreamFlushPolicy） */
    private final StreamFlushPolicy flushPolicy = new StreamFlushPolicy();

    /** 待渲染的流主人（只记录最新缓冲；flush 时每主人每流只做一次全量转换/一次 setText） */
    private final java.util.Set<Integer> dirtyThinkOwners = new java.util.HashSet<Integer>();
    private final java.util.Set<Integer> dirtyReplyOwners = new java.util.HashSet<Integer>();

    /** 合并窗口定时器（到点统一 flush；延迟取 flushPolicy.remainingMillis） */
    private PauseTransition flushTimer;
    private boolean flushScheduled = false;

    public void rememberVvalue(double v) { this.savedVvalue = v; }

    public double savedVvalue() { return savedVvalue; }

    /** 流身份：THINK=思考流、REPLY=回复流（流式就地更新末段正文），NONE=静态行（永不参与就地更新）。
     *  package-private 供单测（段身份判等 = (kind, subAgentId)，见 sameStream） */
    enum StreamKind { THINK, REPLY, NONE }

    /** 子代理事件标签：0=主代理保持原标签；>0=【子代理N】（与主代理输出区分，编号=会话内派发序号） */
    static String tagOf(int subAgentId, String mainTag) {
        return subAgentId > 0 ? "【子代理" + subAgentId + "】" : mainTag;
    }

    /** 流式段身份判等（纯逻辑供单测）：kind 相同且同属一个主人（subAgentId）才就地更新；
     *  并发子代理思考/正文若共用末段判断会互相覆盖（"一个子代理输出进另一个的段"），必须按主人隔离 */
    static boolean sameStream(StreamKind aKind, int aId, StreamKind bKind, int bId) {
        return aKind == bKind && aId == bId && aKind != StreamKind.NONE;
    }

    /** 消息段：可视化行 + 正文（普通 MessageTextArea 或 CollapsibleText）+ 流身份 kind。
     *  行形态按类别分型：用户气泡 / AI 回复 / 思考卡 / 工具卡 / 错误横幅 / 系统脚注。
     *  所有形态共用同一个 body 引用，流式更新、焦点治理、折叠逻辑不变。 */
    private static class Seg {
        final Label tag;
        final MessageTextArea body;      // 焦点治理目标（collapsible 段 = 内部内容体）
        final CollapsibleText collapsible; // null = 普通段
        final StreamKind kind;
        final int subAgentId;
        final HBox row;                  // 挂到 ChatView 的整行
        /** 主代理最终回答的富文本视图（定稿后非 null）；出现后 activeStreams 已移除，不再走纯文本定稿 */
        MarkdownAnswerView finalAnswerView;
        /** 主代理回复行里承载正文的容器：流式时装 body，最终回答定稿后换成 MarkdownAnswerView */
        VBox answerHost;
        boolean thinkFinalized; // THINK 段已按最终长度定稿（防 CONTENT 增量重复折叠覆盖手动展开）
        // v3 工具卡：调用到达先建卡，结果按 (subAgentId, 工具名) 配对后就地更新，不新增第二张卡
        VBox card;              // tool-card 外层 VBox（失败态加 tool-card-error）
        String toolName;
        String toolArg;
        String toolCallId;
        boolean toolPending;
        long toolStartedNanos;

        Seg(String tagText, String tagColorClass, String text, StreamKind kind, int subAgentId) {
            this(tagText, tagColorClass, null, (CollapsibleText) null, text, kind, subAgentId);
        }

        Seg(String tagText, String tagColorClass, Node summary, String text,
            boolean defaultExpanded, StreamKind kind, int subAgentId) {
            this(tagText, tagColorClass, summary,
                    summary == null ? null : new CollapsibleText(summary, text, defaultExpanded),
                    text, kind, subAgentId);
        }

        /** v3 补丁：工具卡多分区（入参/变更预览/结果），默认折叠；详情容器加 tool-detail 样式 */
        Seg(String tagText, String tagColorClass, Node summary, List<CollapsibleText.SectionSpec> sections,
            int subAgentId) {
            this(tagText, tagColorClass, summary,
                    new CollapsibleText(summary, sections, false, "tool-detail"),
                    "", StreamKind.NONE, subAgentId);
        }

        /** 统一构造：summary=null 为普通正文段；否则用传入的 CollapsibleText（单正文或多分区）。 */
        private Seg(String tagText, String tagColorClass, Node summary, CollapsibleText collapsible,
                    String text, StreamKind kind, int subAgentId) {
            tag = new Label(tagText);
            tag.getStyleClass().addAll("log-tag", tagColorClass);
            this.collapsible = collapsible;
            if (collapsible == null) {
                body = new MessageTextArea(text);
            } else {
                body = collapsible.contentArea();
            }
            // 正文 = 默认白（.log-body）+ 浅色调类别色（log-body-* 定义于 CSS；系统行无定义自动回退白）
            if (collapsible == null) {
                body.getStyleClass().addAll("log-body", "log-body-" + tagColorClass.substring(4));
            } else {
                for (MessageTextArea area : collapsible.contentAreas()) {
                    area.getStyleClass().addAll("log-body", "log-body-" + tagColorClass.substring(4));
                }
            }
            HBox.setHgrow(node(), Priority.ALWAYS);
            this.kind = kind;
            this.subAgentId = subAgentId;
            this.row = buildRow(tagText, tagColorClass, summary, text);
        }

        /** v3：主代理每轮只出现一次的助手身份头（头像 + minion）；不承载正文，不打断截断/选区治理 */
        Seg() {
            tag = new Label("minion");
            tag.getStyleClass().addAll("log-tag", "log-reply");
            collapsible = null;
            body = new MessageTextArea("");
            body.getStyleClass().addAll("log-body", "log-body-reply");
            body.setVisible(false);
            body.setManaged(false);
            kind = StreamKind.NONE;
            subAgentId = 0;
            StackPane avatar = new StackPane();
            avatar.getStyleClass().add("ai-avatar");
            SVGPath spark = IconFactory.spark();
            IconFactory.size(spark, 14);
            avatar.getChildren().add(spark);
            Label name = new Label("minion");
            name.getStyleClass().add("ai-name");
            HBox head = new HBox(8, avatar, name);
            head.setAlignment(Pos.CENTER_LEFT);
            head.setMaxWidth(CONTENT_WIDTH);
            head.getStyleClass().add("ai-head-row");
            this.row = head;
        }

        /** 加入段行的节点：折叠段为 CollapsibleText 整体，普通段为正文 */
        Node node() { return collapsible != null ? collapsible : body; }

        /** 本段所有可被选举/复制的正文区（工具卡每个分区各一个只读 TextArea） */
        List<MessageTextArea> allBodies() {
            return collapsible != null ? collapsible.contentAreas() : Collections.singletonList(body);
        }

        /** 行分型（所有分支共享 body；视觉容器只包一层，不复制正文节点） */
        private HBox buildRow(String tagText, String colorClass, Node summary, String text) {
            if ("log-input".equals(colorClass)) return userRow(text);
            if ("log-reply".equals(colorClass)) return replyRow(tagText);
            if ("log-think".equals(colorClass) && collapsible != null) return cardRow("think-card");
            if ("log-tool".equals(colorClass) && collapsible != null) return cardRow("tool-card");
            if ("log-subagent".equals(colorClass) && collapsible != null) return cardRow("subagent-card");
            if ("log-error".equals(colorClass)) {
                if (summary != null && collapsible != null) return cardRow("tool-card tool-card-error");
                return alertRow("error");
            }
            if ("log-warn".equals(colorClass)) return alertRow("warn");
            if ("log-sys".equals(colorClass)) {
                if (summary != null && (text == null || text.trim().isEmpty())) return statsRow(summary);
                return systemRow();
            }
            return defaultRow();
        }

        /** 用户消息：右对齐气泡；宽度按最长行估算并夹在 180~600 之间 */
        private HBox userRow(String text) {
            VBox bubble = new VBox(body);
            bubble.getStyleClass().add("user-bubble");
            double w = userBubbleWidth(text);
            bubble.setPrefWidth(w);
            bubble.setMaxWidth(USER_BUBBLE_MAX);
            body.setPrefWidth(w - 32);
            body.setMaxWidth(w - 32);
            HBox row = new HBox(bubble);
            row.setAlignment(Pos.TOP_RIGHT);
            row.setMaxWidth(CONTENT_WIDTH);
            row.getStyleClass().add("msg-user-row");
            return row;
        }

        /** AI 回复（v3）：主代理身份头已独立一行，正文不再重复头像/名称；子代理仍保留自身标识行 */
        private HBox replyRow(String tagText) {
            if (subAgentId == 0) {
                VBox content = new VBox(body);
                this.answerHost = content;
                content.getStyleClass().add("ai-body");
                HBox.setHgrow(content, Priority.ALWAYS);
                HBox row = new HBox(content);
                row.setAlignment(Pos.TOP_LEFT);
                row.setMaxWidth(CONTENT_WIDTH);
                row.getStyleClass().add("msg-ai-row");
                return row;
            }
            StackPane avatar = new StackPane();
            avatar.getStyleClass().add("ai-avatar");
            SVGPath spark = IconFactory.spark();
            IconFactory.size(spark, 12);
            avatar.getChildren().add(spark);

            Label name = new Label(subAgentId > 0 ? tagText : "minion");
            name.getStyleClass().add("ai-name");
            HBox meta = new HBox(7, name);
            meta.setAlignment(Pos.CENTER_LEFT);
            meta.getStyleClass().add("ai-meta");

            VBox content = new VBox(3, meta, body);
            content.getStyleClass().add("ai-body");
            HBox.setHgrow(content, Priority.ALWAYS);

            HBox row = new HBox(10, avatar, content);
            row.setAlignment(Pos.TOP_LEFT);
            row.setMaxWidth(CONTENT_WIDTH);
            row.getStyleClass().add("msg-ai-row");
            return row;
        }

        /** 折叠卡片行：思考 / 工具 / 子任务共用，仅样式类不同 */
        private HBox cardRow(String classes) {
            VBox card = new VBox();
            for (String c : classes.split(" ")) card.getStyleClass().add(c);
            card.getChildren().add(collapsible);
            this.card = card;
            HBox row = new HBox(card);
            row.setAlignment(Pos.TOP_LEFT);
            row.setMaxWidth(CONTENT_WIDTH);
            HBox.setHgrow(card, Priority.ALWAYS);
            row.getStyleClass().add("card-row");
            return row;
        }

        /** 错误/警告横幅：图标 + 可选中正文（子代理事件补徽标） */
        private HBox alertRow(String kind) {
            SVGPath icon = "error".equals(kind) ? IconFactory.error() : IconFactory.alert();
            IconFactory.size(icon, 14);
            HBox banner = new HBox(8, icon, body);
            if (subAgentId > 0) {
                Label badge = new Label("子代理" + subAgentId);
                badge.getStyleClass().add("subagent-badge");
                banner.getChildren().add(0, badge);
            }
            banner.setAlignment(Pos.TOP_LEFT);
            banner.getStyleClass().addAll("alert-banner", kind);
            HBox.setHgrow(body, Priority.ALWAYS);
            HBox row = new HBox(banner);
            row.setAlignment(Pos.TOP_LEFT);
            row.setMaxWidth(CONTENT_WIDTH);
            HBox.setHgrow(banner, Priority.ALWAYS);
            row.getStyleClass().add("card-row");
            return row;
        }

        /** 统计脚注：直接复用 statusSummary（timer 图标 + 文本），弱化到脚注层级 */
        private HBox statsRow(Node summary) {
            HBox row = new HBox(summary);
            row.setAlignment(Pos.CENTER_LEFT);
            row.setMaxWidth(CONTENT_WIDTH);
            HBox.setHgrow(summary, Priority.ALWAYS);
            row.getStyleClass().add("stats-row");
            return row;
        }

        /** 系统行：弱化的只读文本（斜杠命令结果、切空间提示等） */
        private HBox systemRow() {
            HBox row = new HBox(body);
            row.setAlignment(Pos.TOP_LEFT);
            row.setMaxWidth(CONTENT_WIDTH);
            HBox.setHgrow(body, Priority.ALWAYS);
            row.getStyleClass().add("sys-row");
            return row;
        }

        /** 未知类型兜底：保留原标签 + 正文，不丢内容 */
        private HBox defaultRow() {
            HBox row = new HBox(8, tag, node());
            row.setAlignment(Pos.TOP_LEFT);
            row.setMaxWidth(CONTENT_WIDTH);
            HBox.setHgrow(node(), Priority.ALWAYS);
            row.getStyleClass().add("msg-default-row");
            return row;
        }

        /** 用户气泡宽度估算：按最长行字符数（CJK 16px/字符）夹在 220~600 */
        static double userBubbleWidth(String text) {
            int longest = 0;
            if (text != null) {
                for (String line : text.split("\n", -1)) {
                    if (line.length() > longest) longest = line.length();
                }
            }
            return Math.max(220, Math.min(USER_BUBBLE_MAX, 44 + longest * 16.0));
        }
    }

    private final List<Seg> segs = new ArrayList<Seg>();
    /** 本轮用户输入前的 seg 索引；轮末把中间过程折叠为一条摘要。 */
    private int turnStartSeg = -1;
    /** v3：主代理本轮是否已显示身份头（USER_MESSAGE/USER_SUPPLEMENT 后复位，下一段主代理输出前补一次） */
    private boolean mainHeadShown = false;
    /** v3：等待结果的工具调用卡（按 subAgentId + 工具名配对；结果到达后就地更新，不新增卡） */
    private final List<Seg> pendingToolCalls = new ArrayList<Seg>();
    /** 等待回答的提问卡（置底锚点）：AskUserQuestion 挂起期间新消息都排到它上面，它始终是消息区最后一条。
     *  回答/提问工具结果/新一轮输入/轮末事件到达时解除（见 releasesPinnedAsk / pinAsk / releasePinnedAsk） */
    private Seg pinnedAsk;
    private boolean empty = true; // 无任何消息段（新会话正文留空，不显示占位提示）

    public ChatView(EventList events, SessionHandle handle) {
        this.events = events;
        this.handle = handle;
        getStyleClass().add("panel-dark"); // 背景 #0B0F15，随 ScrollPane fitToHeight 铺满正文窗口
        setAlignment(Pos.TOP_CENTER);      // 行最大 740px：宽窗口居中，窄窗口随视口收缩
        setSpacing(0);
        // 左右 24px 是窄窗口的呼吸位；宽窗口由行 maxWidth=740 居中；底部 54px 给运行胶囊 Dock 留出安全间距
        setStyle("-fx-padding: 22 24 54 24;");
        clear();
    }

    /**
     * minHeight = prefHeight（防 ScrollPane 压缩，探针 19-20 实证根因）：
     * ScrollPane fitToHeight 布局用 boundedSize(视口高, content.minH, content.maxH) 定 content 高度。
     * VBox 默认 minH = 各段最小值之和（TextArea minH≈1-2 行），内容多时 content 被压到视口高，
     * VBox 空间不足再压缩各段 → 长消息被压矮、段内出现滚动条。
     * minH=prefH 后：内容多时 boundedSize 取 prefH 自然展开，内容少时取视口高保持铺满（fitToHeight 语义不变）。
     */
    @Override
    protected double computeMinHeight(double width) {
        return computePrefHeight(width);
    }

    public static ChatView forSession(SessionHandle h) {
        return new ChatView(h.controller.eventList(), h);
    }

    /** 本视图绑定的会话句柄（MainWindow 判断「删除的是当前展示会话」用） */
    public SessionHandle handle() { return handle; }

    /** 直通监听器：渲染完成才推进游标（下次 bind 不重复渲染直通过的事件）。
     *  重放分批期间新到的直通事件先入队（不能插到未重放的历史之前），由最后一批统一处理。
     *  P1-5：事件只入合并队列，由一次 FX 排空任务批量渲染（不再逐 chunk 一个 runLater）；
     *  入队时记录视图代数（clear 后旧事件丢弃，EventList 仍保存，切回按游标重放）。 */
    private final CoalescingQueue<PendingFx> fxQueue = new CoalescingQueue<PendingFx>();

    /** 待渲染事件 + 入队时的视图代数（代数变化 = 视图已清空，该事件交给重放） */
    private static final class PendingFx {
        final int gen;
        final Ev ev;

        PendingFx(int gen, Ev ev) {
            this.gen = gen;
            this.ev = ev;
        }
    }

    private final EventList.Listener fxListener = new EventList.Listener() {
        @Override public void onEvent(Ev e) {
            if (fxQueue.offer(new PendingFx(clearGen, e))) {
                Platform.runLater(ChatView.this::drainFxEvents);
            }
        }
    };

    /** FX 线程排空合并队列：一次任务处理整批事件（顺序 = 入队顺序） */
    private void drainFxEvents() {
        for (PendingFx p : fxQueue.drain()) {
            if (p.gen != clearGen) continue; // 视图已清空：事件仍在 EventList，切回时按游标重放
            if (replayGate.enqueueIfReplaying(p.ev)) continue; // 重放中：按序入队
            replayed++;
            onEventFx(p.ev);
        }
    }

    /**
     * 绑定/解绑事件流：active=true 增量重放自上次游标起的新事件 + 后续直通（视图缓存场景不 clear，
     * 流式合并状态与 segs 连续，切走再切回输出无缝）；active=false 解绑直通，事件只入缓冲。
     * 首次绑定游标=0 全量重放（语义与旧 clear+重放一致）；重放按 REPLAY_BATCH 分批，
     * 长会话首屏不再冻结 FX 线程（P1：切会话卡顿）。
     */
    public void bind(boolean active) {
        if (active) {
            // rebind 锁内原子：快照 [replayed, size) + 注册直通；间隙 add 既不丢也不重复
            List<Ev> tail = events.rebind(fxListener, replayed);
            // 游标随"实际渲染"逐条推进（不预先设到快照末尾）：分批重放中途切走时，
            // 切回从已渲染位置继续，未渲染的历史不会丢（原同步重放可一次设到末尾）
            int gen = replayGate.begin();
            replayBatch(tail, 0, gen); // 分批同步/异步渲染，批次间让出 FX 线程
        } else {
            replayGate.abort(); // 未完成的批次立即失效；队列事件由 EventList 保存，切回重放
            events.setActive(false, null);
        }
    }

    /** 分批重放：每批 REPLAY_BATCH 条同步渲染后 runLater 下一批（让出 FX 线程使界面可响应）。
     *  gen 用于识别重放已被 bind(false)/新的 bind/clear 作废，旧批次立即停止。
     *  replayed 逐条推进（与逐事件直通同一语义），中途切走/清理时游标只落在已渲染位置。 */
    private void replayBatch(final List<Ev> tail, final int from, final int gen) {
        if (!replayGate.isCurrent(gen)) return;
        int to = Math.min(tail.size(), from + REPLAY_BATCH);
        for (int i = from; i < to; i++) {
            replayOne(tail.get(i));
        }
        if (to < tail.size()) {
            Platform.runLater(() -> replayBatch(tail, to, gen));
            return;
        }
        // 重放完成：按到达顺序处理重放期间入队的直通事件（游标在这里推进）
        for (Ev e : replayGate.finish()) {
            replayOne(e);
        }
        flushStreams(); // 历史末尾的流式增量立即落地，不等合并窗口（首屏不应有 80ms 空白）
    }

    /** 重放单条事件：打上 replayingEvents 标记，使工具耗时等实时信息不把回放速度当结果。 */
    private void replayOne(Ev e) {
        replayed++;
        boolean old = replayingEvents;
        replayingEvents = true;
        try {
            onEventFx(e);
        } finally {
            replayingEvents = old;
        }
    }

    public void clear() {
        clearGen++;              // 作废清空前排队的事件（防止 replayed 游标错位）
        fxQueue.clear();         // 丢弃未排空事件（EventList 保留，切回重放）
        replayGate.abort();      // 作废未完成的重放批次
        if (flushTimer != null) flushTimer.stop();
        flushScheduled = false;
        dirtyThinkOwners.clear();
        dirtyReplyOwners.clear();
        flushPolicy.reset();
        getChildren().clear();
        segs.clear();
        turnStartSeg = -1;
        pendingToolCalls.clear();
        pinnedAsk = null;
        mainHeadShown = false;
        streams.clear();
        activeStreams.clear();
        empty = true;
        replayed = 0; // 清空后游标归零：下次 bind 从 0 全量重放（clear 仅删除会话回收路径调用）
        // 新会话正文留空：不插入任何占位提示（用户确认的边界）
    }

    private void onEventFx(Ev e) {
        int id = e.subAgentId; // 0=主代理，>0=子代理编号
        // C-10：子代理的思考/正文/工具细节只进入右侧活动摘要，不再淹没主线；
        // 主消息流仅保留开始/结束摘要及子代理的警告、错误、提问（提问永不可隐藏）。
        if (id > 0 && (e.kind == EventList.Kind.THINKING || e.kind == EventList.Kind.CONTENT
                || e.kind == EventList.Kind.TOOL_RESULT
                || (e.kind == EventList.Kind.TOOL_CALL && !"AskUserQuestion".equals(e.text)))) {
            return;
        }
        // 挂起提问的置底职责在本事件到达时结束（回答 / 提问工具结果 / 新一轮输入 / 错误或统计行）：
        // 先释放再渲染本事件，保证回答气泡与后续正文正常排在提问卡之后。
        // 其余事件（并行工具卡/结果、子代理输出、警告等）不释放，渲染时会排到置底提问卡上面。
        if (releasesPinnedAsk(e.kind, e.text)) releasePinnedAsk();
        // 任何非流式事件到达前先落地待渲染的流式增量：保证思考定稿（finalizeThinking 需要段已存在）、
        // 轮次边界清缓冲、工具/统计行与回复段的先后顺序，与逐事件渲染时代完全一致。
        // CONTENT 只落地思考（到达即思考结束，需先建段再定稿）；回复增量继续在合并窗口内累积。
        if (e.kind == EventList.Kind.CONTENT) {
            flushThinking();
        } else if (e.kind != EventList.Kind.THINKING) {
            flushStreams();
        }
        // 轮次边界（用户消息/补充/工具调用到达）先行重置该主人的流式缓冲：AgentLoop 一轮 runUserTurn 内
        // 多轮 agent 回合间无 USER_MESSAGE，若不清零则多轮回复文本跨轮累积进同一段，
        // 每轮内容越滚越长，表现为"一直在回复同一段内容"（线上实证，用户误判上下文错乱）；
        // 按 id 只清对应主人：子代理工具调用不得清掉主代理/其他子代理正在累积的段
        if (StreamBuffer.isRoundBoundary(e.kind)) {
            finalizeReplies(id); // 正文定稿（缓冲此刻尚未清零）：流式近似 → 精确展平
            streams.onRoundBoundary(id);
            // 缓冲清零 = 该主人本轮流结束：断开流段引用，下一次增量另起新段（不合并进边界前的旧段）
            activeStreams.clearOwner(id);
        }
        // 思考段定稿：任何非思考事件到达即该主人思考结束，按最终长度折叠（≥阈值折叠、短展开）；
        // 按 id 隔离：主代理事件不得把并发子代理的思考段提前折叠（反之亦然）
        if (e.kind != EventList.Kind.THINKING) finalizeThinking(id);
        // v3：主代理每轮只在第一段有效输出前出现一次头像 + minion（思考/工具/正文共用，不再逐段重复）
        if (id == 0 && !mainHeadShown && beginsMainAssistantOutput(e)) {
            appendAssistantHead();
            mainHeadShown = true;
        }
        switch (e.kind) {
            case USER_MESSAGE:
                if (id == 0) turnStartSeg = segs.size();
                if (id == 0) mainHeadShown = false;
                append(tagOf(id, "【输入】"), "log-input", e.text, StreamKind.NONE, id);
                if (scrollBottomRequest != null) scrollBottomRequest.run(); // 发送消息后强制滚动到底
                break;
            case USER_SUPPLEMENT:
                if (id == 0) mainHeadShown = false;
                append(tagOf(id, "【输入】"), "log-input", e.text, StreamKind.NONE, id);
                break;
            case THINKING: {
                // 空思考增量不渲染（与 CONTENT 分支空防御对称）：qwen 流式每 chunk 带
                // reasoning_content 空字符串字段（非 null），若空增量也走 stream()，
                // 正文阶段每 chunk 追加一段【思考】+【回复】，表现为"同一段回复不停重复"
                if (e.text == null || e.text.isEmpty()) break;
                StreamBuffer buf = streams.of(id);
                buf.onThinking(e.text);
                markStreamDirty(id, StreamKind.THINK);
                break;
            }
            case CONTENT: {
                StreamBuffer buf = streams.of(id);
                buf.onContent(e.text);
                // 纯文本展示（Label 不可选问题之解）：markdown 展平去语法记号——
                // 转换延迟到合并窗口 flush：每主人每窗口只转换/渲染一次（原先每 chunk 一次全量 parse）
                markStreamDirty(id, StreamKind.REPLY);
                break;
            }
            case TOOL_CALL: {
                if ("AskUserQuestion".equals(e.text)) {
                    // 提问段无视长度阈值恒展开（长选项被折叠 = 「看不见提问内容」的第二类成因）
                    String askBody = askQuestionOf(e.data);
                    Seg ask = appendCollapsible(tagOf(id, "【工具】"), "log-tool",
                            withSubAgentBadge(statusSummary(IconFactory.help(), askSummaryText(e.data)), id),
                            askBody, StreamKind.NONE, askExpanded(askBody), id);
                    if (ask.card != null) ask.card.getStyleClass().add("ask-card");
                    pinAsk(ask); // 挂起期间固定在消息区末尾：后到的并行工具/子代理等消息都排在它上面
                    // 提问必须可见：模型在等回答，滚出视口会静默卡住整个流程
                    if (scrollBottomRequest != null) scrollBottomRequest.run();
                } else {
                    String arg = toolArgSummary(e.text, e.data);
                    Node header = withSubAgentBadge(toolHeader(e.text, arg, -1), id);
                    Seg call = appendToolSections(tagOf(id, "【工具】"), "log-tool",
                            header, toolCallSections(e.text, e.data), id);
                    call.toolName = e.text == null ? "" : e.text;
                    call.toolArg = arg;
                    call.toolCallId = e.callId;
                    call.toolPending = true;
                    call.toolStartedNanos = replayingEvents ? 0L : System.nanoTime();
                    pendingToolCalls.add(call);
                }
                break;
            }
            case TOOL_RESULT: {
                String data = e.data == null ? "" : e.data.toString();
                boolean unknown = e.toolOk == null && data.startsWith("unknown");
                boolean ok = e.toolOk != null ? e.toolOk : data.startsWith("ok");
                int status = unknown ? -2 : (ok ? 1 : 0);
                Seg pending = takePendingToolCall(id, e.callId, e.text);
                if (pending != null) {
                    long elapsedMs = pending.toolStartedNanos > 0L
                            ? Math.max(1L, (System.nanoTime() - pending.toolStartedNanos) / 1000000L) : -1L;
                    completeToolCall(pending, toolResultBody(e.text, data), status, elapsedMs);
                } else {
                    // 找不到配对调用（残缺历史/AskUserQuestion 成功态等）：保留原独立结果行行为
                    appendToolSections(tagOf(id, status >= 0 ? "【工具】" : "【系统】"),
                            status == 1 ? "log-tool" : (status == 0 ? "log-error" : "log-sys"),
                            withSubAgentBadge(statusSummary(
                                    status == -2 ? IconFactory.help() : (ok ? IconFactory.success() : IconFactory.error()),
                                    e.text + (status == -2 ? " 历史结果（状态未知）" : (ok ? " 成功" : " 失败"))), id),
                            toolResultSections(toolResultBody(e.text, data)), id);
                }
                break;
            }
            case ERROR:
                append(tagOf(id, "【系统】"), "log-error", e.text, StreamKind.NONE, id);
                break;
            case WARNING:
                append(tagOf(id, "【系统】"), "log-warn", e.text, StreamKind.NONE, id);
                break;
            case NUDGE:
                // 未调工具的纯正文停轮已被判为中途回复：上一段正文在轮次边界处定稿，
                // nudge 作为【系统】提示保留（不折叠），下一轮模型输出另起新段
                append(tagOf(id, "【系统】"), "log-warn", e.text, StreamKind.NONE, id);
                break;
            case ANSWER_FINAL:
                // 仅历史重放（见 SessionController.replayHistory）：运行中由轮末 STATS 触发
                if (id == 0) { renderFinalAnswer(0); foldCompletedTurn(); }
                break;
            case STATS: {
                // 统计行 "⏱ " 前缀由 GUI 剥离展示（core StatsLine 保持原样；不匹配则原样展示）
                String stats = e.text != null && e.text.startsWith("⏱ ") ? e.text.substring(2) : e.text;
                appendCollapsible(tagOf(id, "【系统】"), "log-sys",
                        statusSummary(IconFactory.timer(), stats), null, StreamKind.NONE, id);
                // 轮末最终回答：STATS 时仍活跃的主代理 REPLY 段（最后一段回答）→ Markdown 富文本；
                // 只渲染一次，随后 renderFinalAnswer 移除主代理流引用，下一轮 USER_MESSAGE 的
                // finalizeReplies 不会再把这个段覆盖回纯文本。工具调用前的中间回答已在
                // TOOL_CALL 边界按原有纯文本定稿，不进入这里。
                if (activeStreams.get(StreamKind.REPLY, 0) != null) renderFinalAnswer(0);
                // 轮末正文定稿（P1-4）：仍在活跃的子代理正文各用一次精确展平覆盖（主代理已转富文本）
                for (Integer owner : activeStreams.owners(StreamKind.REPLY)) finalizeReplies(owner);
                // 轮次结束（AgentLoop 末尾发统计行）：渲染完成后再强制回到底部，让回复末尾与统计行可见
                if (scrollBottomRequest != null) scrollBottomRequest.run();
                // 轮末兜底回收子代理流式资源（终审 P3）：失败/中断的子代理不发 SUB_AGENT_DONE
                // （只有成功路径发），若仅靠 DONE 回收，其缓冲/段引用会随失败派发数无界增长；
                // 轮末所有工具（含子代理）必已结束，统一清非主代理条目——成功态已被 DONE 提前回收，此处幂等
                streams.clearSubAgents();
                activeStreams.clearSubAgents();
                if (id == 0) foldCompletedTurn();
                break;
            }
            case SYSTEM: // 斜杠命令结果等 GUI 本地事件（不入 LLM 历史）
                append(tagOf(id, "【系统】"), "log-sys", e.text, StreamKind.NONE, id);
                break;
            case SUB_AGENT_START:
                appendCollapsible(tagOf(id, "【工具】"), "log-subagent",
                        withSubAgentBadge(statusSummary(IconFactory.play(), "子任务: " + e.text), id),
                        null, StreamKind.NONE, false, id);
                break;
            case SUB_AGENT_DONE:
                // 报告全文进可折叠正文（长报告沿用既有折叠机制，展开可见全文与落盘路径）；
                // 摘要只留「完成」——原实现把 8000+ 字符报告塞进单个不可换行/不可选中的 Label，
                // 超宽截断且路径在末尾最易被裁掉（Fix Round 1 P1，对齐 spec:156-157）
                appendCollapsible(tagOf(id, "【工具】"), "log-subagent",
                        withSubAgentBadge(statusSummary(IconFactory.check(), "完成"), id),
                        e.text, StreamKind.NONE, false, id);
                // 完成后回收缓冲与流段引用（子代理不再发事件；防会话内条目随派发数增长，Fix Round 1 P3）
                finalizeReplies(id); // 子代理正文定稿（回收前缓冲仍在）
                streams.remove(id);
                activeStreams.clearOwner(id);
                break;
            default:
                break;
        }
    }

    /** v3：哪些主代理事件需要保证本轮已有身份头（空流式增量不算，避免空思考/空 content 留下孤立头像） */
    private static boolean beginsMainAssistantOutput(Ev e) {
        switch (e.kind) {
            case THINKING:
            case CONTENT:
                return e.text != null && !e.text.isEmpty();
            case TOOL_CALL:
            case TOOL_RESULT:
                return true;
            default:
                return false;
        }
    }

    /** v3：插入一次主代理身份头行；作为普通 Seg 参与截断和焦点治理，不改变事件游标。 */
    private void appendAssistantHead() {
        if (empty) {
            getChildren().clear();
            empty = false;
        }
        Seg head = new Seg();
        attachFocusGovernance(head);
        segs.add(head);
        getChildren().add(head.row);
        keepPinnedAskLast(head);
        trimHead();
    }

    /** 轮末折叠：最终答复与最近 6 个主代理工具调用卡始终可见；更早的工具/思考/子代理卡及所有中间回复
     *  折叠到一个“工作过程”摘要下。错误、警告、提问与系统统计永不隐藏。 */
    private void foldCompletedTurn() {
        if (turnStartSeg < 0 || turnStartSeg >= segs.size()) return;
        final Seg finalAnswer = finalAnswerSeg();
        final Set<Seg> keepTools = Collections.newSetFromMap(new IdentityHashMap<Seg, Boolean>());
        int kept = 0;
        for (int i = segs.size() - 1; i >= turnStartSeg && kept < 6; i--) {
            Seg s = segs.get(i);
            if (isToolCallCard(s)) {
                keepTools.add(s);
                kept++;
            }
        }
        final List<Seg> hidden = new ArrayList<Seg>();
        for (int i = turnStartSeg; i < segs.size(); i++) {
            Seg s = segs.get(i);
            if (s == finalAnswer || keepTools.contains(s)) continue;
            if (!isFoldableProcess(s)) continue;
            hidden.add(s);
        }
        turnStartSeg = -1;
        if (hidden.isEmpty()) return;
        int at = segs.indexOf(hidden.get(0));
        if (at < 0) return;
        final Seg summary = new Seg("【系统】", "log-sys", "", StreamKind.NONE, 0);
        summary.row.getStyleClass().add("turn-fold-summary");
        summary.row.setCursor(javafx.scene.Cursor.HAND);
        attachFocusGovernance(summary);
        summary.body.setText("▸ 工作过程 · " + hidden.size() + " 步（点击展开）");
        final boolean[] expanded = new boolean[] { false };
        // 用捕获阶段事件过滤器：摘要正文是 MessageTextArea，真实皮肤会先消费鼠标点击，
        // 导致挂在 row 上的冒泡 onMouseClicked 收不到（历史会话/带皮肤场景点击无法展开）。
        summary.row.addEventFilter(javafx.scene.input.MouseEvent.MOUSE_CLICKED, e -> {
            expanded[0] = !expanded[0];
            for (Seg h : hidden) {
                h.row.setVisible(expanded[0]);
                h.row.setManaged(expanded[0]);
            }
            summary.body.setText((expanded[0] ? "▾" : "▸") + " 工作过程 · " + hidden.size()
                    + " 步（点击" + (expanded[0] ? "收起" : "展开") + "）");
        });
        for (Seg h : hidden) { h.row.setVisible(false); h.row.setManaged(false); }
        segs.add(at, summary);
        getChildren().add(at, summary.row);
    }

    /** 本轮最终答复（主代理已渲染为 Markdown 的回复段）。 */
    private Seg finalAnswerSeg() {
        for (int i = segs.size() - 1; i >= turnStartSeg; i--) {
            Seg s = segs.get(i);
            if (s.subAgentId == 0 && s.finalAnswerView != null) return s;
        }
        return null;
    }

    /** 主代理正常工具调用卡（不含提问卡；调用与结果同一张卡）。 */
    private static boolean isToolCallCard(Seg s) {
        if (s == null || s.subAgentId != 0 || s.collapsible == null) return false;
        if (s.toolName == null || s.toolName.trim().isEmpty()) return false;
        if (!s.tag.getStyleClass().contains("log-tool")) return false;
        return s.card == null || !s.card.getStyleClass().contains("ask-card");
    }

    /** 可作为“工作过程”折叠的过程段：工具/思考/子代理卡与中间回复正文。 */
    private static boolean isFoldableProcess(Seg s) {
        if (s == null) return false;
        if (s.row.getStyleClass().contains("ai-head-row")) return false; // 助手身份头不是过程内容
        if (s.card != null && s.card.getStyleClass().contains("ask-card")) return false;
        List<String> cls = s.tag.getStyleClass();
        if (cls.contains("log-error") || cls.contains("log-warn")
                || cls.contains("log-sys") || cls.contains("log-input")) return false;
        if (cls.contains("log-tool") || cls.contains("log-think")
                || cls.contains("log-subagent")) return true;
        return cls.contains("log-reply") && s.finalAnswerView == null;
    }

    /** 挂起提问卡置底：等待回答期间它始终是消息区最后一条（之后到达的其它消息都排到它上面） */
    private void pinAsk(Seg ask) {
        pinnedAsk = ask;
        movePinnedAskToEnd();
    }

    /** 把置底提问卡同步移到 segs 与子节点列表末尾（两表顺序始终一致，供截断/焦点治理使用）。
     *  引用已失效（被截断/清理）→ 丢弃锚点。 */
    private void movePinnedAskToEnd() {
        Seg ask = pinnedAsk;
        if (ask == null) return;
        if (!segs.remove(ask)) {
            pinnedAsk = null;
            return;
        }
        segs.add(ask);
        getChildren().remove(ask.row);
        getChildren().add(ask.row);
    }

    /** 解除置底：此后的新段按到达顺序正常追加（回答气泡紧跟在提问卡后面） */
    private void releasePinnedAsk() {
        pinnedAsk = null;
    }

    /** 新段已按追加顺序加到末尾后，把置底提问卡挪回末尾 → 新段落在提问卡上面。
     *  仅当新段不是提问卡自身且存在置底锚点时处理。 */
    private void keepPinnedAskLast(Seg added) {
        if (pinnedAsk == null || pinnedAsk == added) return;
        movePinnedAskToEnd();
    }

    /** 置底提问卡的释放规则（纯逻辑，可单测）：USER_SUPPLEMENT=回答（onAskUserDone 投递）；
     *  TOOL_RESULT AskUserQuestion=提问成功/失败/取消结果；USER_MESSAGE=新一轮输入；
     *  ERROR/STATS=轮末保底。其余事件（并行工具、子代理、警告等）在挂起期间排到提问卡上面。 */
    static boolean releasesPinnedAsk(EventList.Kind kind, String toolName) {
        if (kind == EventList.Kind.USER_SUPPLEMENT || kind == EventList.Kind.USER_MESSAGE
                || kind == EventList.Kind.ERROR || kind == EventList.Kind.STATS) {
            return true;
        }
        return kind == EventList.Kind.TOOL_RESULT && "AskUserQuestion".equals(toolName);
    }

    /** 优先按 (subAgentId, callId) 精确配对；无 id 的旧事件/测试回退按工具名 LIFO。 */
    private Seg takePendingToolCall(int subAgentId, String callId, String toolName) {
        if (callId != null) {
            for (int i = pendingToolCalls.size() - 1; i >= 0; i--) {
                Seg s = pendingToolCalls.get(i);
                if (s.subAgentId == subAgentId && s.toolPending && callId.equals(s.toolCallId)) {
                    s.toolPending = false;
                    pendingToolCalls.remove(i);
                    return s;
                }
            }
        }
        if (toolName == null) return null;
        for (int i = pendingToolCalls.size() - 1; i >= 0; i--) {
            Seg s = pendingToolCalls.get(i);
            if (s.subAgentId == subAgentId && s.toolPending && toolName.equals(s.toolName)) {
                s.toolPending = false;
                pendingToolCalls.remove(i);
                return s;
            }
        }
        return null;
    }

    /** v3：工具结果到达后就地完成调用卡：只更新「结果」分区/头部、加失败态与耗时；
     *  入参/变更预览的文本、节点和选区保持不变（2026-12-19 修复入参被结果覆盖）。 */
    private static void completeToolCall(Seg seg, String body, int status, long elapsedMs) {
        if (seg == null || seg.collapsible == null) return;
        seg.collapsible.setSectionText(TOOL_SECTION_RESULT, toolResultDisplay(body, status != 0));
        seg.collapsible.setSummary(toolHeader(seg.toolName, seg.toolArg, status));
        if (elapsedMs >= 0L) {
            Label time = new Label(formatDurationMs(elapsedMs));
            time.getStyleClass().add("tool-time");
            seg.collapsible.setTrailing(time);
        }
        if (status == 0 && seg.card != null && !seg.card.getStyleClass().contains("tool-card-error")) {
            seg.card.getStyleClass().add("tool-card-error");
        }
    }

    /** 工具卡头部：status=-1 进行中，1 成功，0 失败，-2 历史结果状态未知。 */
    static Node toolHeader(String name, String arg, int status) {
        SVGPath icon = status == -2 ? IconFactory.help()
                : (status < 0 ? IconFactory.build() : (status == 1 ? IconFactory.success() : IconFactory.error()));
        IconFactory.size(icon, 14);
        icon.getStyleClass().add("tool-status-icon");
        Label nameLabel = new Label(name == null || name.isEmpty() ? "工具" : name);
        nameLabel.getStyleClass().add("tool-name");
        nameLabel.setMinWidth(Region.USE_PREF_SIZE); // 工具名绝不被长参数挤成省略号；压缩时只截参数
        Label argLabel = new Label(arg == null ? "" : arg);
        argLabel.getStyleClass().add("tool-arg");
        argLabel.setMinWidth(0);
        argLabel.setTextOverrun(OverrunStyle.ELLIPSIS);
        boolean hasArg = arg != null && !arg.trim().isEmpty();
        argLabel.setVisible(hasArg);
        argLabel.setManaged(hasArg);
        HBox box = new HBox(7, icon, nameLabel, argLabel);
        box.setAlignment(Pos.CENTER_LEFT);
        box.setMinWidth(0);
        box.setMaxWidth(Double.MAX_VALUE);
        HBox.setHgrow(argLabel, Priority.ALWAYS);
        return box;
    }

    /** v3：工具参数摘要（与工具名分列显示，纯函数供单测）。无法识别参数键时回退单行 JSON。 */
    static String toolArgSummary(String name, Object data) {
        if (data == null) return "";
        String raw = data.toString();
        if (raw.trim().isEmpty()) return "";
        try {
            JsonObject o = JsonParser.parseString(raw).getAsJsonObject();
            String[] keys;
            if ("Grep".equals(name) || "Glob".equals(name)) {
                keys = new String[]{"pattern", "glob", "path"};
            } else if ("Bash".equals(name)) {
                keys = new String[]{"command"};
            } else if ("Skill".equals(name)) {
                keys = new String[]{"skill", "name"};
            } else if ("task".equals(name) || "Task".equals(name)) {
                keys = new String[]{"description", "prompt"};
            } else {
                keys = new String[]{"path", "file_path", "command", "pattern", "query", "url", "skill", "description"};
            }
            for (String key : keys) {
                if (o.has(key) && !o.get(key).isJsonNull() && o.get(key).isJsonPrimitive()) {
                    String v = o.get(key).getAsString().replaceAll("\\s+", " ").trim();
                    if (!v.isEmpty()) return v;
                }
            }
            return "";
        } catch (Exception e) {
            return raw.replaceAll("\\s+", " ").trim();
        }
    }

    /** v3：工具耗时展示（纯函数供单测）：<1s 用 ms，<60s 用 1 位小数秒，否则 m s。 */
    static String formatDurationMs(long elapsedMs) {
        long ms = Math.max(0L, elapsedMs);
        if (ms < 1000L) return ms + "ms";
        if (ms < 60000L) return String.format(java.util.Locale.ROOT, "%.1fs", ms / 1000.0);
        long seconds = ms / 1000L;
        return (seconds / 60L) + "m " + (seconds % 60L) + "s";
    }

    /** 系统行（错误横幅等，MainWindow.showError 入口） */
    public void appendSystemLine(String text) {
        append("【系统】", "log-error", text, StreamKind.NONE, 0);
    }

    /** 追加一段输出（首段先清空占位；kind 仅记录流身份，NONE 静态行恒新起一段）；
     *  subAgentId=段主人（0=主代理，>0=子代理编号，用于流式判等与思考定稿隔离）；返回新段供流式引用登记 */
    private Seg append(String tagText, String tagColorClass, String text, StreamKind kind, int subAgentId) {
        boolean hadSegs = !segs.isEmpty();
        if (empty) {
            getChildren().clear();
            empty = false;
        }
        Seg seg = new Seg(tagText, tagColorClass, text, kind, subAgentId);
        if ("log-input".equals(tagColorClass) && hadSegs) {
            seg.row.getStyleClass().add("msg-user-row-follow"); // v3：轮与轮之间额外上留白（28px 呼吸感）
        }
        attachFocusGovernance(seg);
        segs.add(seg);
        getChildren().add(seg.row);
        keepPinnedAskLast(seg);
        trimHead();
        return seg;
    }

    /** 焦点治理：任一段获得焦点即清除其他段选区（选区是 TextInputControl 私有状态，多块同时显示选中
     *  但 Ctrl+C 只复制焦点块——用户反馈"只有最后的块选中才有复制效果"）；排除自身保留本段选区 */
    private void attachFocusGovernance(Seg seg) {
        for (MessageTextArea area : seg.allBodies()) {
            area.focusedProperty().addListener((obs, ov, nv) -> {
                if (!Boolean.TRUE.equals(nv)) return;
                for (Seg other : segs) {
                    for (MessageTextArea b : other.allBodies()) {
                        if (b != area) b.deselect();
                    }
                }
            });
        }
    }

    /** 折叠段默认展开判定：长内容（≥阈值）默认折叠、短内容默认展开；
     *  与 shouldCollapse 语义相反（package-private 供单测） */
    static boolean defaultExpanded(String text) {
        return !CollapsibleText.shouldCollapse(text);
    }

    /** v3 默认展开判定：工具/失败结果默认只留一行摘要（答案优先）；提问段强制展开；思考流式先展开；
     *  其余（子代理报告/系统行）沿用长度阈值。纯函数供单测。 */
    static boolean initiallyExpanded(String colorClass, StreamKind kind, boolean forcedExpanded, String text) {
        if (forcedExpanded || kind == StreamKind.THINK) return true;
        if ("log-tool".equals(colorClass) || "log-error".equals(colorClass)) return false;
        return defaultExpanded(text);
    }

    /** 追加可折叠段（Node 摘要：图标+文本组合行）；正文为空则只渲染摘要行；返回新段供流式引用登记 */
    private Seg appendCollapsible(String tagText, String tagColorClass, Node summary, String text, int subAgentId) {
        return appendCollapsible(tagText, tagColorClass, summary, text, StreamKind.NONE, false, subAgentId);
    }

    /** 追加可折叠段（含流式身份）：THINK 流式段未知最终长度，先默认展开，定稿时按长度折叠 */
    private Seg appendCollapsible(String tagText, String tagColorClass, Node summary, String text,
                                   StreamKind kind, int subAgentId) {
        return appendCollapsible(tagText, tagColorClass, summary, text, kind, false, subAgentId);
    }

    /** forcedExpanded=true：无视长度阈值默认展开（提问段——折叠成一行即「看不见提问内容」） */
    private Seg appendCollapsible(String tagText, String tagColorClass, Node summary, String text,
                                   StreamKind kind, boolean forcedExpanded, int subAgentId) {
        if (text == null || text.trim().isEmpty()) {
            // 无正文（子任务行/统计行）：CollapsibleText 空内容 → 只渲染摘要行
            if (empty) {
                getChildren().clear(); // 占位提示随首段出现清除
                empty = false;
            }
            Seg seg = new Seg(tagText, tagColorClass, summary, "", false, kind, subAgentId);
            attachFocusGovernance(seg);
            segs.add(seg);
            getChildren().add(seg.row);
            keepPinnedAskLast(seg);
            trimHead();
            return seg;
        }
        if (empty) {
            getChildren().clear();
            empty = false;
        }
        boolean expanded = initiallyExpanded(tagColorClass, kind, forcedExpanded, text);
        Seg seg = new Seg(tagText, tagColorClass, summary, text, expanded, kind, subAgentId);
        attachFocusGovernance(seg);
        segs.add(seg);
        getChildren().add(seg.row);
        keepPinnedAskLast(seg);
        trimHead();
        return seg;
    }

    /** 追加多分区工具卡（默认折叠）：入参 +（可选）变更预览 + 结果；折叠懒挂载由 CollapsibleText 统一处理 */
    private Seg appendToolSections(String tagText, String tagColorClass, Node summary,
                                   List<CollapsibleText.SectionSpec> sections, int subAgentId) {
        if (empty) {
            getChildren().clear();
            empty = false;
        }
        Seg seg = new Seg(tagText, tagColorClass, summary, sections, subAgentId);
        attachFocusGovernance(seg);
        segs.add(seg);
        getChildren().add(seg.row);
        keepPinnedAskLast(seg);
        trimHead();
        return seg;
    }

    /** 思考段定稿：从尾部找指定主人最后一个 THINK 段，未定稿则按最终长度设置折叠态（≥阈值折叠、短展开）。
     *  只定稿一次——CONTENT 流式增量重复到达不会覆盖用户手动展开状态；
     *  按 subAgentId 隔离：主代理事件不得把并发子代理的思考段提前折叠（反之亦然）；
     *  新一轮思考流式更新（setStreamText）会重置标志，结束后重新定稿 */
    private void finalizeThinking(int subAgentId) {
        for (int i = segs.size() - 1; i >= 0; i--) {
            Seg s = segs.get(i);
            if (s.kind == StreamKind.THINK && s.subAgentId == subAgentId && s.collapsible != null) {
                if (!s.thinkFinalized) {
                    s.collapsible.finalizeLength();
                    s.thinkFinalized = true;
                }
                // 思考流已结束：断开引用，后续 THINKING 增量另起新段（与旧的末段判等语义一致）
                activeStreams.remove(StreamKind.THINK, subAgentId);
                return;
            }
        }
    }

    /** 截断保活：段数超 MAX_SEGS 时移除头部多余段（segs 与节点树同步删），并回调注入的 trim 监听。
     *  只动头部——流式段（THINK/REPLY）恒在尾部就地更新，不会被误删。 */
    private void trimHead() {
        int excess = segs.size() - MAX_SEGS;
        if (excess <= 0) return;
        double removedH = 0;
        for (int i = 0; i < excess; i++) {
            // 头部段早已布局（新段只加在尾部），layoutBounds 高度准确
            removedH += getChildren().get(i).getLayoutBounds().getHeight();
            activeStreams.removeValue(segs.get(i)); // 被截断段同步失效流引用（防增量写进已移除的段）
            pendingToolCalls.remove(segs.get(i)); // 待结果工具卡被截断：移除登记，防持有已移除节点
        }
        segs.subList(0, excess).clear();
        getChildren().remove(0, excess); // ObservableList.remove(from, to)：与 segs 同步删
        if (pinnedAsk != null && !segs.contains(pinnedAsk)) pinnedAsk = null; // 防御：锚点已被截断则失效
        if (trimListener != null) trimListener.accept(removedH);
    }

    /** 流式增量：命中该 (kind, subAgentId) 的活跃段 → 就地更新正文不重建节点；NONE 静态行永不参与就地更新，恒新起一段。
     *  Fix Round 1：并发交错（A 的增量被 B 的段隔开）时按引用表定位原段——只与末段判等会把 A 的下一次增量
     *  误判为新流并新建段，整段累积文本重复注入（同一子代理正文/思考出现重复前缀，4 路并发下为常态）；
     *  引用表在轮次边界/思考定稿/子代理完成/段被截断时同步清理，保证同主人新回合不误合并旧段。 */
    private void stream(String tagText, String tagColorClass, String text, StreamKind kind, int subAgentId) {
        Seg target = kind == StreamKind.NONE ? null : activeStreams.get(kind, subAgentId);
        if (target != null && sameStream(target.kind, target.subAgentId, kind, subAgentId)) {
            if (target.collapsible != null) {
                // 思考段：流式更新强制展开（内容增长需实时可见），并重置定稿标志——
                // 新一轮思考复用同一段时，结束后需按新长度重新定稿折叠
                target.collapsible.setStreamText(text);
                target.thinkFinalized = false;
            } else {
                target.body.setStreamText(text);
            }
            return;
        }
        // 思考段用可折叠结构：流式未知最终长度先默认展开，结束定稿（finalizeThinking）按长度折叠
        Seg seg;
        if (kind == StreamKind.THINK) {
            seg = appendCollapsible(tagText, tagColorClass, thinkSummary(subAgentId), text, kind, subAgentId);
        } else {
            seg = append(tagText, tagColorClass, text, kind, subAgentId);
        }
        activeStreams.put(kind, subAgentId, seg);
    }

    /** 流式增量标记脏：leading——距上次刷新超过窗口立即渲染（首段/稀疏流不延迟）；
     *  窗口内则合并到定时器（trailing），后续增量只更新缓冲、不再逐 chunk 全量重排界面。 */
    private void markStreamDirty(int subAgentId, StreamKind kind) {
        if (kind == StreamKind.THINK) dirtyThinkOwners.add(subAgentId);
        else dirtyReplyOwners.add(subAgentId);
        long now = System.nanoTime();
        if (flushPolicy.shouldFlushNow(now)) {
            flushStreams();
        } else {
            scheduleFlush(flushPolicy.remainingMillis(now));
        }
    }

    /** 调度合并窗口刷新（已在调度中则不重复；延迟取剩余窗口，到点统一覆盖最新缓冲） */
    private void scheduleFlush(long delayMs) {
        if (flushScheduled) return;
        flushScheduled = true;
        if (flushTimer == null) {
            flushTimer = new PauseTransition();
            flushTimer.setOnFinished(ev -> {
                flushScheduled = false;
                flushStreams();
            });
        }
        flushTimer.stop();
        flushTimer.setDuration(Duration.millis(Math.max(1, delayMs)));
        flushTimer.playFromStart();
    }

    /** 只落地思考增量（CONTENT 到达 = 该主人思考结束）：finalizeThinking 依赖段已创建，
     *  否则长思考段错过定稿折叠；回复增量不在此落地，继续在合并窗口内累积。 */
    private void flushThinking() {
        if (dirtyThinkOwners.isEmpty()) return;
        List<Integer> think = new ArrayList<Integer>(dirtyThinkOwners);
        dirtyThinkOwners.clear();
        flushPolicy.markFlushed(System.nanoTime(), maxChars(think, null));
        for (Integer id : think) {
            String text = streams.of(id).thinking();
            if (text.isEmpty()) continue;
            stream(tagOf(id, "【思考】"), "log-think", text, StreamKind.THINK, id);
        }
    }

    /** 落地窗口内累积的流式增量：每个脏主人每流只渲染一次（思考先于正文，保持段出现顺序）。
     *  非流式事件到达/重放结束/思考定稿/轮次边界前调用，保证事件顺序与段顺序一致。
     *  P1-4：回复正文走 StreamBuffer 的增量展平（每帧只处理新增行），不再每帧 flexmark 全文解析；
     *  段定稿（轮次边界/STATS/子代理完成）时再用一次精确转换覆盖，最终显示与旧实现逐字一致。 */
    private void flushStreams() {
        if (flushScheduled && flushTimer != null) {
            flushTimer.stop();
            flushScheduled = false;
        }
        if (dirtyThinkOwners.isEmpty() && dirtyReplyOwners.isEmpty()) return;
        List<Integer> think = new ArrayList<Integer>(dirtyThinkOwners);
        List<Integer> reply = new ArrayList<Integer>(dirtyReplyOwners);
        dirtyThinkOwners.clear();
        dirtyReplyOwners.clear();
        // 合并窗口按累计长度自适应放大（>20k 字符时 150~250ms），末段全文重排不再每 80ms 一次
        flushPolicy.markFlushed(System.nanoTime(), maxChars(think, reply));
        for (Integer id : think) {
            String text = streams.of(id).thinking();
            if (text.isEmpty()) continue;
            stream(tagOf(id, "【思考】"), "log-think", text, StreamKind.THINK, id);
        }
        for (Integer id : reply) {
            // 纯文本展示（Label 不可选问题之解）：增量展平去语法记号，段内原生拖选复制
            String plain = streams.of(id).plainText();
            // 回复内容仍为空（思考后直接调工具等场景，LLM 空 content chunk 增量）：
            // 不打印【回复】标签——空标签+空白正文的"幽灵段"
            if (plain.trim().isEmpty()) continue;
            stream(tagOf(id, "【回复】"), "log-reply", plain, StreamKind.REPLY, id);
        }
    }

    /** 本批待渲染主人的最大累计字符数（自适应合并窗口输入；think/reply 可为 null） */
    private int maxChars(List<Integer> think, List<Integer> reply) {
        int max = 0;
        if (think != null) for (Integer id : think) max = Math.max(max, streams.of(id).length());
        if (reply != null) for (Integer id : reply) max = Math.max(max, streams.of(id).length());
        return max;
    }

    /** 正文段定稿（P1-4）：流式期用行级近似展平，定稿时用一次精确 MarkdownRenderer.toPlainText
     *  覆盖（此时缓冲尚未清零），保证最终显示与逐帧全量解析的旧实现逐字一致。
     *  仅在段仍活跃（有流式引用）时生效；已定稿/无正文不做事。 */
    private void finalizeReplies(int subAgentId) {
        Seg seg = activeStreams.get(StreamKind.REPLY, subAgentId);
        if (seg == null) return;
        String md = streams.of(subAgentId).content();
        if (md == null || md.trim().isEmpty()) return;
        String exact = MarkdownRenderer.toPlainText(md);
        if (exact.isEmpty() || exact.equals(seg.body.getText())) return;
        seg.body.setDisplayText(exact); // 定稿：完整测量 + 布局后精校（每轮一次，非每帧）
    }

    /** 轮末最终回答渲染（仅主代理、仅一次）：把仍活跃的 REPLY 段从纯文本 TextArea 换成
     *  MarkdownAnswerView（富文本块 + 复制回答 + 纯文本切换）。
     *
     *  只由轮末 STATS（运行中）或 ANSWER_FINAL（历史重放）调用；工具调用前的中间回答已由
     *  TOOL_CALL 边界按原有纯文本路径收尾，不进入这里。渲染后移除主代理 REPLY 流引用，
     *  下一轮 USER_MESSAGE 的 finalizeReplies 不会再把富文本覆盖回纯文本；原始 Markdown
     *  保存在 MarkdownAnswerView 内，流式缓冲随后清空也不影响「复制回答」。 */
    private void renderFinalAnswer(int subAgentId) {
        if (subAgentId != 0) return;
        Seg seg = activeStreams.get(StreamKind.REPLY, 0);
        if (seg == null || seg.finalAnswerView != null || seg.answerHost == null) return;
        String md = streams.of(0).content();
        if (md == null || md.trim().isEmpty()) return;
        // 「纯文本」切换视图用精确展平文本（流式期间是增量近似，这里只覆盖一次）
        String exact = MarkdownRenderer.toPlainText(md);
        if (!exact.equals(seg.body.getText())) seg.body.setDisplayText(exact);
        // 先把原 body 从容器摘下，再交给 MarkdownAnswerView 作为隐藏的纯文本视图
        seg.answerHost.getChildren().clear();
        MarkdownAnswerView view = new MarkdownAnswerView(md, seg.body);
        seg.finalAnswerView = view;
        seg.answerHost.getChildren().add(view);
        // 最终回答已渲染：断开流引用（防止后续 USER_MESSAGE 的纯文本定稿覆盖）
        activeStreams.remove(StreamKind.REPLY, 0);
    }

    /** 工具卡分区 key（CollapsibleText.setSectionText 按 key 更新，结果到达只动 result） */
    static final String TOOL_SECTION_INPUT = "input";
    static final String TOOL_SECTION_DIFF = "diff";
    static final String TOOL_SECTION_RESULT = "result";
    static final String TOOL_RESULT_RUNNING = "运行中…";

    /** 工具入参：模型实际传入的完整原始文本（不重排、不截断）；null 沿用 "{}" 兜底。
     *  package-private 纯函数供单测。 */
    static String toolArgsRaw(Object data) {
        return data == null ? "{}" : data.toString();
    }

    /** Edit/Write 的变更预览（只含变更行，作为入参之外的附加分区）；其它工具、解析失败或
     *  无变更返回 null（不显示该分区）。绝不替代原始入参。package-private 纯函数供单测。 */
    static String toolDiffPreview(String name, Object data) {
        if (!"Edit".equals(name) && !"Write".equals(name)) return null;
        try {
            JsonObject o = JsonParser.parseString(toolArgsRaw(data)).getAsJsonObject();
            String oldS = o.has("oldString") && !o.get("oldString").isJsonNull()
                    ? o.get("oldString").getAsString() : "";
            String newS = o.has("newString") && !o.get("newString").isJsonNull()
                    ? o.get("newString").getAsString() : "";
            StringBuilder sb = new StringBuilder();
            for (SimpleDiff.Line ln : SimpleDiff.diff(oldS, newS)) {
                if (ln.mark == SimpleDiff.COMMON) continue; // 只显示变更行
                sb.append(ln.mark).append(' ').append(ln.text).append('\n');
            }
            String body = sb.toString().trim();
            return body.isEmpty() ? null : body;
        } catch (Exception e) {
            return null;
        }
    }

    /** 工具调用卡初始分区：入参（恒有）→ 变更预览（仅 Edit/Write 有差异）→ 结果（运行中占位）。
     *  结果到达后由 completeToolCall 只更新 result 分区，入参/预览文本与节点保持不变。 */
    static List<CollapsibleText.SectionSpec> toolCallSections(String name, Object data) {
        List<CollapsibleText.SectionSpec> sections = new ArrayList<CollapsibleText.SectionSpec>(3);
        sections.add(new CollapsibleText.SectionSpec(TOOL_SECTION_INPUT, "入参", toolArgsRaw(data)));
        String diff = toolDiffPreview(name, data);
        if (diff != null) {
            sections.add(new CollapsibleText.SectionSpec(TOOL_SECTION_DIFF, "变更预览", diff));
        }
        sections.add(new CollapsibleText.SectionSpec(TOOL_SECTION_RESULT, "结果", TOOL_RESULT_RUNNING));
        return sections;
    }

    /** 配对失败的历史残留结果卡：只有结果分区（空结果时分区自动隐藏，仅保留摘要头）。 */
    static List<CollapsibleText.SectionSpec> toolResultSections(String body) {
        List<CollapsibleText.SectionSpec> sections = new ArrayList<CollapsibleText.SectionSpec>(1);
        sections.add(new CollapsibleText.SectionSpec(TOOL_SECTION_RESULT, "结果", body == null ? "" : body));
        return sections;
    }

    /** 结果到达后的展示文本：成功空输出 / 失败无详情用既有中文占位，其余原样。 */
    static String toolResultDisplay(String body, boolean ok) {
        if (body == null || body.trim().isEmpty()) return ok ? "（无输出）" : "（无错误详情）";
        return body;
    }

    /** 工具调用摘要行：Edit/Write 附带路径，其余仅名称（package-private 供单测）；
     *  返回纯文本（无前缀标记——前缀图标由 toolSummary 的 SVG 扳手承担） */
    static String toolCallSummary(String name, Object data) {
        if ("Edit".equals(name) || "Write".equals(name)) {
            try {
                JsonObject o = JsonParser.parseString(data == null ? "{}" : data.toString()).getAsJsonObject();
                if (o.has("path") && !o.get("path").isJsonNull()) {
                    return name + " → " + o.get("path").getAsString();
                }
            } catch (Exception ignored) { }
        }
        return name;
    }

    /** 状态摘要行（正文段摘要）：图标(14px) + 文本，左对齐（替代原 ✅/❌/▶/✓ 等 Unicode 前缀，不依赖字体） */
    private static Node statusSummary(SVGPath icon, String text) {
        IconFactory.size(icon, 14);
        Label label = new Label(text);
        label.getStyleClass().add("log-summary-text");
        // 允许收缩：长工具路径/长提问摘要不能把右侧「展开（N 字符）」和箭头挤出卡片
        label.setMinWidth(0);
        label.setTextOverrun(OverrunStyle.ELLIPSIS);
        HBox box = new HBox(6);
        box.setAlignment(Pos.CENTER_LEFT);
        box.setMaxWidth(Double.MAX_VALUE);
        HBox.setHgrow(label, Priority.ALWAYS);
        box.getChildren().addAll(icon, label);
        return box;
    }

    /** 思考卡摘要：spark + 「思考过程」（子代理带编号） */
    private static Node thinkSummary(int subAgentId) {
        return statusSummary(IconFactory.spark(),
                subAgentId > 0 ? "【子代理" + subAgentId + "】思考过程" : "思考过程");
    }

    /** 子代理工具/子任务卡：摘要前加小徽标；主代理原样返回。
     *  卡片形态隐藏了旧「【子代理N】」标签，必须把主人身份补回头部，否则并发子代理无法区分。 */
    private static Node withSubAgentBadge(Node summary, int subAgentId) {
        if (subAgentId <= 0) return summary;
        Label badge = new Label("子代理" + subAgentId);
        badge.getStyleClass().add("subagent-badge");
        badge.setMinWidth(Region.USE_PREF_SIZE);
        HBox box = new HBox(6, badge, summary);
        box.setAlignment(Pos.CENTER_LEFT);
        box.setMaxWidth(Double.MAX_VALUE);
        return box;
    }

    /** 工具调用摘要行：扳手图标 + 纯文本摘要（原 "⛭ " 前缀） */
    private static Node toolSummary(String text) {
        return statusSummary(IconFactory.build(), text);
    }

    /** TOOL_RESULT 数据 → 展示正文："ok\n" 前缀后为成功输出，"error:" 前缀后为失败原因；
     *  旧格式裸 "ok"（无输出）返回空串（package-private 供单测） */
    static String toolResultBody(String data) {
        if (data == null) return "";
        if (data.startsWith("unknown\n")) return data.substring("unknown\n".length());
        if (data.startsWith("ok\n")) return data.substring(3);
        if (data.startsWith("error:")) return data.substring("error:".length());
        return "";
    }

    /** 带工具名的正文判定：AskUserQuestion 的回答已由 onAskUserDone 投递 USER_SUPPLEMENT
     *  （【输入】段）渲染，成功态再渲染一遍会让同一段回答出现两次 → 只留状态摘要行；
     *  失败态（空参数快速失败等）无其他渲染路径，正文必须原样显示
     *  （package-private 供单测） */
    static String toolResultBody(String name, String data) {
        if ("AskUserQuestion".equals(name) && data != null && data.startsWith("ok")) return "";
        return toolResultBody(data);
    }

    /**
     * 流式缓冲（纯逻辑，无 JavaFX 依赖，可单测）：THINKING/CONTENT 增量累积；
     * 轮次边界事件（用户消息/补充/工具调用到达）整清空——AgentLoop 一轮 runUserTurn 内
     * 多轮 agent 回合（assistant→工具→assistant…）之间无 USER_MESSAGE，
     * 边界不清零会导致多轮回复文本跨轮累积，显示为"一直在回复同一段内容"。
     */
    static class StreamBuffer {
        private final StringBuilder content = new StringBuilder();
        private final StringBuilder thinking = new StringBuilder();
        /** 回复正文的增量展平器（P1-4）：缓存已完成行的展平结果，每帧只处理新增行 */
        private final StreamingPlainText plain = new StreamingPlainText();

        /** 事件种类是否标志新一轮开始（上轮流式缓冲作废） */
        static boolean isRoundBoundary(EventList.Kind kind) {
            return kind == EventList.Kind.USER_MESSAGE
                    || kind == EventList.Kind.USER_SUPPLEMENT
                    || kind == EventList.Kind.TOOL_CALL
                    || kind == EventList.Kind.NUDGE;
        }

        void onThinking(String delta) { thinking.append(delta); }

        void onContent(String delta) { content.append(delta); }

        /** 轮次边界：清空累积，下一轮回复/思考另起新段 */
        void onRoundBoundary() {
            content.setLength(0);
            thinking.setLength(0);
            plain.reset();
        }

        String content() { return content.toString(); }

        String thinking() { return thinking.toString(); }

        /** 增量展平的回复正文（渲染用；每帧只处理新增行，不再全文 flexmark 解析） */
        String plainText() { return plain.render(content); }

        /** 累计字符数（自适应合并窗口输入） */
        int length() { return content.length() + thinking.length(); }
    }

    /** 按主人（subAgentId）分组的流式缓冲：并发子代理各自的思考/正文增量独立累积，
     *  轮次边界只清对应主人（子代理工具调用不得清掉主代理正在累积的回复）；
     *  主代理 = 0。纯逻辑、无 JavaFX 依赖，可单测。 */
    static class StreamBuffers {
        private final java.util.Map<Integer, StreamBuffer> map = new java.util.HashMap<Integer, StreamBuffer>();

        /** 取该主人的缓冲（首次访问时创建） */
        StreamBuffer of(int subAgentId) {
            StreamBuffer b = map.get(subAgentId);
            if (b == null) {
                b = new StreamBuffer();
                map.put(subAgentId, b);
            }
            return b;
        }

        /** 该主人的轮次边界：只清对应缓冲（其余主人不受影响） */
        void onRoundBoundary(int subAgentId) { of(subAgentId).onRoundBoundary(); }

        /** 子代理完成（SUB_AGENT_DONE）：回收该主人缓冲条目，防会话内条目随派发数无界增长 */
        void remove(int subAgentId) { map.remove(subAgentId); }

        /** 轮末兜底回收全部子代理（id>0）缓冲，主代理（0）保留：失败/中断的子代理不发
         *  SUB_AGENT_DONE，只靠 remove(id) 会漏回收（终审 P3）；轮末工具已全部结束，幂等安全 */
        void clearSubAgents() {
            java.util.Iterator<Integer> it = map.keySet().iterator();
            while (it.hasNext()) {
                if (it.next() > 0) it.remove();
            }
        }

        /** 清空（删会话/重建视图）：所有主人缓冲一并释放 */
        void clear() { map.clear(); }

        /** 当前持有缓冲的主人数（package-private 供单测断言回收效果） */
        int size() { return map.size(); }
    }

    /** 活跃流段引用表（纯逻辑、无 JavaFX 依赖，可单测）：owner→kind→最近一次流式段。
     *  并发交错（A 的增量、B 的增量交替到达）时，A 的段被 B 的段隔开，只与"末段"判等会把 A 的
     *  下一次增量误判为新流并另起一段（整段累积文本重复注入 → 重复前缀/重复段，4 路并发下为常态）；
     *  按 (owner, kind) 记住原段即可原地持续更新。清引用时机与缓冲清零对齐：
     *  轮次边界清对应主人、思考定稿清 THINK、子代理完成/删会话全清、段被截断时同步失效。 */
    static class ActiveStreams<T> {
        private final java.util.Map<Integer, java.util.Map<StreamKind, T>> map =
                new java.util.HashMap<Integer, java.util.Map<StreamKind, T>>();

        /** 取该主人该流身份的当前段（无则 null） */
        T get(StreamKind kind, int subAgentId) {
            java.util.Map<StreamKind, T> m = map.get(subAgentId);
            return m == null ? null : m.get(kind);
        }

        /** 记录该主人该流身份的当前段（新段创建时调用） */
        void put(StreamKind kind, int subAgentId, T seg) {
            java.util.Map<StreamKind, T> m = map.get(subAgentId);
            if (m == null) {
                m = new java.util.HashMap<StreamKind, T>();
                map.put(subAgentId, m);
            }
            m.put(kind, seg);
        }

        /** 移除单个流身份引用（思考流定稿后：后续 THINKING 增量另起新段） */
        void remove(StreamKind kind, int subAgentId) {
            java.util.Map<StreamKind, T> m = map.get(subAgentId);
            if (m == null) return;
            m.remove(kind);
            if (m.isEmpty()) map.remove(subAgentId);
        }

        /** 段被截断移除时同步失效引用（防流式更新写进已不在场景中的段） */
        void removeValue(T seg) {
            java.util.Iterator<java.util.Map<StreamKind, T>> it = map.values().iterator();
            while (it.hasNext()) {
                java.util.Map<StreamKind, T> m = it.next();
                m.values().remove(seg);
                if (m.isEmpty()) it.remove();
            }
        }

        /** 该流身份下当前仍有活跃段的主人编号快照（正文定稿/资源回收遍历用） */
        java.util.Set<Integer> owners(StreamKind kind) {
            java.util.Set<Integer> out = new java.util.HashSet<Integer>();
            for (java.util.Map.Entry<Integer, java.util.Map<StreamKind, T>> e : map.entrySet()) {
                if (e.getValue().containsKey(kind)) out.add(e.getKey());
            }
            return out;
        }

        /** 断开某主人的全部流引用（轮次边界/子代理完成：该主人缓冲已清零，下一次增量另起新段） */
        void clearOwner(int subAgentId) { map.remove(subAgentId); }

        /** 轮末兜底回收全部子代理（id>0）流引用（与 StreamBuffers.clearSubAgents 同步调用；
         *  失败/中断子代理不会收到 SUB_AGENT_DONE，此处兜底防引用无界增长——终审 P3） */
        void clearSubAgents() {
            java.util.Iterator<Integer> it = map.keySet().iterator();
            while (it.hasNext()) {
                if (it.next() > 0) it.remove();
            }
        }

        /** 清空（删会话/重建视图）：所有主人引用一并释放 */
        void clear() { map.clear(); }
    }

    /** 提问段强制展开上限：超此长度仍折叠（异常超长兜底原文防爆屏） */
    static final int ASK_FORCE_EXPAND_MAX = 4000;

    /** AskUserQuestion 工具调用参数 → 展示正文。委托 core AskUserQuestionTool.normalize：
     *  容错提取（键名写错/数组退化成字符串/标签泄漏吞掉 question）+ 提不出内容时回退原始参数，
     *  永不产出空白（旧实现在此静默 return "" → 消息区只剩「模型向你提问」一行，用户无从作答）。
     *  package-private 供单测 */
    static String askQuestionOf(Object data) {
        return com.minion.core.tools.AskUserQuestionTool
                .normalize(data == null ? "{}" : data.toString()).renderText();
    }

    /** 提问摘要行文本：「模型向你提问」+ header（header 是模型给的问题主题，此前从未渲染；超 20 字截断） */
    static String askSummaryText(Object data) {
        com.minion.core.tools.AskUserQuestionTool.Ask ask =
                com.minion.core.tools.AskUserQuestionTool
                        .normalize(data == null ? "{}" : data.toString());
        String header = ask.header;
        if (header == null || header.trim().isEmpty()) return "模型向你提问";
        String h = header.trim();
        // 只有 header 的畸形提问：normalize 已把 header 当问题正文，摘要再带一遍就重复两行
        if (ask.question != null && h.equals(ask.question.trim())) return "模型向你提问";
        if (h.length() > 20) h = h.substring(0, 20) + "…";
        return "模型向你提问：" + h;
    }

    /** 提问段默认展开判定：无视 COLLAPSE_THRESHOLD（3 个长 description 的选项轻易超 500 字被折叠，
     *  即「看不见提问内容」的第二类成因），仅超 ASK_FORCE_EXPAND_MAX 才折叠（package-private 供单测） */
    static boolean askExpanded(String body) {
        return body == null || body.length() < ASK_FORCE_EXPAND_MAX;
    }

    /** 流式渲染合并时间窗（纯逻辑、无 JavaFX 依赖，可单测）：leading + trailing——
     *  距上次刷新超过窗口（或从未刷新）立即渲染（首段/稀疏流不延迟），窗口内的增量只累积，
     *  由 ChatView 的定时器到点统一渲染一次（高频 SSE 不再逐 chunk 全量重排）。
     *  P1-4：窗口按累计字符自适应放大——长回复末段每次全文 setText + 文本测量都是 O(n)，
     *  80ms 一帧在 10 万字符时等于每秒做 12 次全文重排；放大窗口把同样内容摊到更少帧。 */
    static class StreamFlushPolicy {
        /** 合并窗口（ms）：低端机软件渲染下 80ms 约 2~3 帧，肉眼无感 */
        static final long INTERVAL_MILLIS = 80;
        /** 长文本窗口（≥ 2 万字符） */
        static final long INTERVAL_LONG_MILLIS = 150;
        /** 超长文本窗口（≥ 5 万字符） */
        static final long INTERVAL_HUGE_MILLIS = 250;
        static final int LONG_TEXT_CHARS = 20_000;
        static final int HUGE_TEXT_CHARS = 50_000;
        static final long INTERVAL_NANOS = INTERVAL_MILLIS * 1000000L;

        private boolean flushed;
        private long lastFlushNanos;
        /** 当前生效窗口（ms）：由最近一次刷新时的累计长度决定 */
        private long windowMillis = INTERVAL_MILLIS;

        /** 按累计字符数选择窗口（纯函数，可单测） */
        static long windowFor(int chars) {
            if (chars >= HUGE_TEXT_CHARS) return INTERVAL_HUGE_MILLIS;
            if (chars >= LONG_TEXT_CHARS) return INTERVAL_LONG_MILLIS;
            return INTERVAL_MILLIS;
        }

        /** 现在是否可以立即刷新 */
        boolean shouldFlushNow(long nowNanos) {
            return !flushed || nowNanos - lastFlushNanos >= windowMillis * 1000000L;
        }

        /** 记录一次刷新（窗口从这里重新计时；沿用最近一次长度对应的窗口） */
        void markFlushed(long nowNanos) {
            markFlushed(nowNanos, 0);
        }

        /** 记录一次刷新并按本次累计字符数更新窗口（0 = 短文本默认窗口） */
        void markFlushed(long nowNanos, int chars) {
            flushed = true;
            lastFlushNanos = nowNanos;
            windowMillis = windowFor(chars);
        }

        /** 距下次可刷新的剩余毫秒（向上取整至少 1ms，防 0ms 定时器忙转；可刷新时返回 0） */
        long remainingMillis(long nowNanos) {
            if (!flushed) return 0;
            long remain = windowMillis * 1000000L - (nowNanos - lastFlushNanos);
            if (remain <= 0) return 0;
            long ms = (remain + 999999L) / 1000000L;
            return Math.max(1, ms);
        }

        /** 当前生效窗口（ms，诊断/测试断言用） */
        long windowMillis() { return windowMillis; }

        /** 重置（clear 后新会话首段立即渲染，不继承上个会话的窗口状态） */
        void reset() {
            flushed = false;
            lastFlushNanos = 0;
            windowMillis = INTERVAL_MILLIS;
        }
    }

    /** 重放分批闸门（纯逻辑、无 JavaFX 依赖，可单测）：bind 全量重放期间，
     *  新到的直通事件不能插队渲染（否则会排在未重放的历史之前），先按序入队，
     *  最后一批重放完成后再统一处理。解绑/清理 abort 使旧批次代数失效，
     *  旧批次回调不得再向已切换/已清空的视图渲染。 */
    static class ReplayGate {
        private boolean replaying;
        private int generation;
        private final java.util.ArrayDeque<Ev> pending = new java.util.ArrayDeque<Ev>();

        /** 开始一轮重放，返回本轮代数（批次回调凭代数判断是否仍然有效） */
        int begin() {
            replaying = true;
            pending.clear();
            return ++generation;
        }

        /** 中止本轮重放（解绑/清理）：旧代数立即失效，队列事件丢弃（EventList 仍保存，切回重放） */
        void abort() {
            replaying = false;
            pending.clear();
            generation++;
        }

        /** 该代数是否仍是当前有效重放（旧批次回调据此停止） */
        boolean isCurrent(int gen) {
            return replaying && gen == generation;
        }

        /** 重放期间直通事件入队；非重放期返回 false（调用方立即渲染） */
        boolean enqueueIfReplaying(Ev e) {
            if (!replaying) return false;
            pending.add(e);
            return true;
        }

        /** 重放结束：返回按到达顺序排队的直通事件（调用方逐条渲染），并复位状态 */
        java.util.List<Ev> finish() {
            replaying = false;
            if (pending.isEmpty()) return new java.util.ArrayList<Ev>();
            java.util.List<Ev> out = new java.util.ArrayList<Ev>(pending);
            pending.clear();
            return out;
        }
    }
}
