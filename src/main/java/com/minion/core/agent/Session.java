package com.minion.core.agent;

import com.minion.core.llm.ImagePart;
import com.minion.core.llm.Message;
import com.minion.core.llm.UsageTracker;

import java.text.SimpleDateFormat;
import java.util.ArrayList;
import java.util.Date;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicLong;

/** 会话状态：消息、任务清单、统计。可整体序列化落盘（字段即 JSON 结构）。 */
public class Session {

    public String id;
    public String createdAt;
    /** 会话标题（GUI 显示用；新建会话由 LLM 摘要生成，恢复旧会话可能为 null） */
    public String title;
    /** 用户置顶标记（侧栏排序优先；随会话持久化）。 */
    public boolean pinned;
    /** 归档标记（默认隐藏，可从侧栏“显示归档”切换后恢复）。 */
    public boolean archived;
    /** 最近一次用户发起/恢复运行的时间（毫秒）；旧会话为 0，排序时保持原顺序。 */
    public long lastActivityAt;
    public String workDir;
    public String modelName;
    /** 网关 session-id 用会话 UUID：新会话生成并随会话落盘，重启/恢复后不变；
     *  旧会话无此字段（null）→ 不发 session-id 头（不做兼容补生成） */
    public String sessionUuid;
    /** 会话内子代理已分配到的最大编号（0=还没派发过）：持久递增、重启续编不复用；
     *  与网关子代理 session-id 后缀（-sub-N）、界面【子代理N】同源 */
    public int subAgentSeq;
    /** D-01：已持久化到当前快照/增量日志的修订号（旧 JSON 无此字段=0；加载时按它忽略已包含在快照中的旧日志）。 */
    public long persistRevision;
    /** 会话级工作目录(相对路径基准);null/空 = 跟随工作区根 */
    public String cwd;
    public List<Message> messages = new ArrayList<Message>();
    public TodoList todos = new TodoList();
    public UsageTracker usage = new UsageTracker();

    /** 运行中用户补充的挂起队列（尚未入 messages 历史；检查点/下次发送时批量注入后清空）。
     *  随会话落盘：应用退出时未注入的补充不丢。初始化器保证旧文件反序列化后非 null */
    public List<String> pendingSupplements = new ArrayList<String>();

    /** 挂起补充的图片列表（与 pendingSupplements 按索引一一对应；无图 = 空列表）。
     *  随会话落盘：应用退出时未注入的补充图片不丢 */
    public List<List<ImagePart>> pendingSupplementImages = new ArrayList<List<ImagePart>>();

    private static final AtomicLong SEQ = new AtomicLong();

    /** 会话 id 生成：毫秒 + 自增序号。同毫秒内多次生成也唯一且递增（SessionStore 按字符串排序，
     *  需要字典序=时间序且 id 不重复，秒级时间戳在测试中同秒碰撞会导致文件互相覆盖）。
     *  create 与 regenerateId 共用同一机制，保证 id 格式始终一致。 */
    private static String generateId() {
        long seq = SEQ.incrementAndGet() % 10000L;
        return new SimpleDateFormat("yyyyMMdd-HHmmss-SSS").format(new Date())
                + "-" + String.format("%04d", seq);
    }

    public static Session create(String workDir, String modelName) {
        Session s = new Session();
        s.id = generateId();
        s.createdAt = s.id;
        s.workDir = workDir;
        s.modelName = modelName;
        s.sessionUuid = UUID.randomUUID().toString();
        return s;
    }

    /** /new 用：重新生成会话 id/createdAt（机制同 create）。旧 id 会话已随 /new 落盘，
     *  新会话若沿用旧 id，后续自动落盘会覆盖上一个会话文件 */
    public void regenerateId() {
        id = generateId();
        createdAt = id;
        // 新会话身份一并更新：网关 session-id 不复用旧会话；子代理编号从 1 重新开始
        sessionUuid = UUID.randomUUID().toString();
        subAgentSeq = 0;
    }

    /** 恢复时用（Task 18） */
    public static Session resume(String id, String createdAt, String workDir,
                                 String modelName, String title, List<Message> messages) {
        Session s = new Session();
        s.id = id;
        s.createdAt = createdAt;
        s.workDir = workDir;
        s.modelName = modelName;
        s.title = title;
        s.messages = messages;
        return s;
    }

    /** 历史会话列表展示：时间 + 最后用户消息摘要 */
    public String preview() {
        for (int i = messages.size() - 1; i >= 0; i--) {
            Message m = messages.get(i);
            // M-9：技能消息（pinned）不作为会话预览——轮内注入点在用户输入之后，否则污染预览；
            // 结束协议的 nudge 是内部续跑提示，同样不能顶替用户消息成为预览
            if (m.pinned || m.nudge) continue;
            if (m.role == Message.Role.USER) {
                String text = m.content == null ? "" : m.content.replace('\n', ' ');
                return text.length() > 50 ? text.substring(0, 50) + "..." : text;
            }
        }
        return "(空会话)";
    }
}
