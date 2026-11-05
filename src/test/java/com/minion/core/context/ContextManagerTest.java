package com.minion.core.context;

import com.minion.core.llm.FakeLlmClient;
import com.minion.core.llm.LlmException;
import com.minion.core.llm.Message;
import com.minion.core.llm.ToolCall;
import org.junit.Test;

import java.util.ArrayList;
import java.util.List;

import static org.junit.Assert.*;

public class ContextManagerTest {

    private static Message assistantWithTools(String... names) {
        Message m = Message.assistant(null);
        List<ToolCall> tcs = new ArrayList<ToolCall>();
        for (String n : names) {
            ToolCall tc = new ToolCall();
            tc.id = "c_" + n;
            tc.name = n;
            tc.arguments = "{}";
            tcs.add(tc);
        }
        m.toolCalls = tcs;
        return m;
    }

    /** 每链 2 个原子组（user 组 6 token + assistant 组 12 token，共 18 token），供保留预算/可压量计算断言。
     *  实测口径：assistant 正文 10 个中文逐字符累加 0.7 得 7.000000000000001 → 向上取整 8（+4 开销 = 12），
     *  故按 7+4=11 的推演值一律不成立，本文件断言以实测为准。 */
    private static List<Message> chains(int chainCount, String prefix) {
        List<Message> msgs = new ArrayList<Message>();
        String base = "一二三四五六七八九十";
        for (int i = 0; i < chainCount; i++) {
            msgs.add(Message.user(prefix + i));
            msgs.add(Message.assistant(base));
        }
        return msgs;
    }

    private static List<Message> sampleHistory() {
        List<Message> msgs = new ArrayList<Message>();
        msgs.add(Message.user("任务1"));
        msgs.add(assistantWithTools("Read"));
        msgs.add(Message.toolResult("c_Read", "Read", "内容1"));
        msgs.add(Message.assistant("任务1完成"));
        msgs.add(Message.user("任务2"));
        msgs.add(Message.assistant("直接完成"));
        return msgs;
    }

    /** 输入末尾 n 条消息（用于"保留区 = 原消息连续后缀（组边界切割）"断言） */
    private static List<Message> lastN(List<Message> msgs, int n) {
        return new ArrayList<Message>(msgs.subList(msgs.size() - n, msgs.size()));
    }

    /** 逐条引用相等断言（Message 未重写 equals，按引用比较即可） */
    private static void assertSameSequence(List<Message> expected, List<Message> actual) {
        assertEquals(expected.size(), actual.size());
        for (int i = 0; i < expected.size(); i++) assertSame("第 " + i + " 条不一致", expected.get(i), actual.get(i));
    }

    @Test
    public void chunkGroups_keepsToolPairingAsOneGroup() {
        List<List<Message>> groups = ContextManager.chunkGroups(sampleHistory());
        assertEquals("user / 工具组 / assistant / user / assistant = 5 组", 5, groups.size());
        assertEquals(1, groups.get(0).size());
        assertEquals("assistant(tool_calls)+tool 结果同组", 2, groups.get(1).size());
        assertSame(Message.Role.TOOL, groups.get(1).get(1).role);
        assertEquals(1, groups.get(2).size());
        assertEquals(1, groups.get(3).size());
        assertEquals(1, groups.get(4).size());
    }

    @Test
    public void chunkGroups_skipsSummaryPinnedAndSystem() {
        List<Message> msgs = new ArrayList<Message>();
        msgs.add(Message.system("sys"));
        Message summary = Message.user("【摘要】旧");
        summary.summary = true;
        msgs.add(summary);
        msgs.add(Message.skill("<skill name=\"r\">正文</skill>"));
        msgs.add(Message.user("问题"));
        msgs.add(Message.assistant("回答"));
        List<List<Message>> groups = ContextManager.chunkGroups(msgs);
        assertEquals("summary/pinned/system 不入组：user、assistant 各一组", 2, groups.size());
        assertEquals(Message.Role.USER, groups.get(0).get(0).role);
        assertEquals(Message.Role.ASSISTANT, groups.get(1).get(0).role);
    }

    @Test
    public void hardcoded_metrics() {
        ContextManager cm = new ContextManager(100, new FakeLlmClient(), 0);
        assertEquals(0.69, cm.threshold(), 1e-9);
        assertEquals("保留区预算比例（0.20×max）", 0.29, ContextManager.KEEP_BUDGET_RATIO, 1e-9);
        assertEquals("常态保底保留最近 4 组", 4, ContextManager.KEEP_MIN_GROUPS);
        assertEquals("危险区保底降为最新 1 组", 1, ContextManager.KEEP_CRITICAL_GROUPS);
        assertEquals("事前收益门槛", 0.05, ContextManager.MIN_COMPRESSIBLE_RATIO, 1e-9);
        assertEquals("危险区豁免", 0.85, ContextManager.FORCE_COMPRESS_RATIO, 1e-9);
        assertTrue(cm.shouldCompress(chains(5, "问题")));   // 5 链（90 token）> 100×0.69
        assertFalse(cm.shouldCompress(chains(2, "问题")));  // 2 链（36 token）< 69
    }

    /** systemTokens 计入 estimate（差值断言，不依赖具体 token 精度） */
    @Test
    public void estimate_includesSystemTokens() {
        ContextManager cm0 = new ContextManager(100, new FakeLlmClient(), 0);
        ContextManager cm50 = new ContextManager(100, new FakeLlmClient(), 50);
        assertEquals(50, cm50.estimate(chains(2, "问题")) - cm0.estimate(chains(2, "问题")));
    }

    /** 常态保底最近 4 组（超预算仍保）：max=300（阈值 207、保留预算 60、危险区 255），
     *  5 链 × 46 token（user「问题N」6 + assistant 51 个汉字 40）= 230 token ∈ [207, 255) → 常态；
     *  从最新往前累加 40/6 交替 → 4 组 92 > 预算 60，但保底未满 4 组不许 break → keep=4、take=6 */
    @Test
    public void compress_keepsNewestFourGroupsEvenOverBudget() throws Exception {
        FakeLlmClient llm = new FakeLlmClient();
        llm.compressResult = "【摘要】要点";
        ContextManager cm = new ContextManager(300, llm, 0);
        List<Message> input = chainsOf(5, 51); // 5 链 10 组 230 token
        assertTrue("场景前提：超阈值且未进危险区（230 ∈ [207, 255)）",
                cm.shouldCompress(input) && cm.estimate(input) < 255);
        List<Message> result = cm.compress(input);
        assertTrue(result.get(0).summary);
        List<Message> kept = result.subList(1, result.size());
        assertEquals("常态保底：最近 4 组（4 条消息）", 4, kept.size());
        assertTrue("保底组自身超预算 60（92 token）也不压",
                TokenCounter.estimateMessages(kept) > 60);
        assertSameSequence(lastN(input, kept.size()), kept); // 原消息连续后缀（组边界切割）
        assertTrue("早期组已压缩", llm.completeChatRequests.get(0).contains("[USER] 问题0"));
    }

    /** 每链 2 组（user「问题N」6 token + assistant 指定个数的汉字），大组场景用 */
    private static List<Message> chainsOf(int chainCount, int assistantCjkChars) {
        StringBuilder body = new StringBuilder();
        for (int i = 0; i < assistantCjkChars; i++) body.append('一');
        List<Message> msgs = new ArrayList<Message>();
        for (int i = 0; i < chainCount; i++) {
            msgs.add(Message.user("问题" + i));
            msgs.add(Message.assistant(body.toString()));
        }
        return msgs;
    }

    /** 预算能装下最近多组时尽量多留（K>1）：max=1000（阈值 690、预算 200），chains(40) 80 组 720 token */
    @Test
    public void compress_keepsMultipleGroupsWithinBudget() throws Exception {
        FakeLlmClient llm = new FakeLlmClient();
        llm.compressResult = "【摘要】要点";
        ContextManager cm = new ContextManager(1000, llm, 0);
        List<Message> input = chains(40, "问题");
        assertTrue(cm.shouldCompress(input));
        List<Message> result = cm.compress(input);
        List<Message> kept = result.subList(1, result.size());
        assertTrue("保留区不得超预算 200", TokenCounter.estimateMessages(kept) <= 200);
        assertTrue("应保留多组（不是保底 1 组）: " + kept.size(), kept.size() >= 2);
        assertSameSequence(lastN(input, kept.size()), kept);
    }

    /** 全部组都在保留预算内 → 无可压缩：返回同一引用、不调 LLM */
    @Test
    public void compress_allGroupsWithinBudget_returnsSameInstance() throws Exception {
        FakeLlmClient llm = new FakeLlmClient();
        ContextManager cm = new ContextManager(10000, llm, 0); // 预算 2001 >> 全部组 216 token
        List<Message> input = chains(12, "问题");
        assertSame(input, cm.compress(input));
        assertTrue(llm.completeChatRequests.isEmpty());
    }

    /** 常态（未进危险区）：最新组自身超预算也保底 4 组：max=70（阈值 48.3、保留预算 14、危险区 59.5），
     *  chains(3) = 6 组 54 token ∈ [48.3, 59.5) → keep=4（后 4 条消息），take=2、可压量 = 前 2 组 18 */
    @Test
    public void compress_keepsNewestFourGroupsWhenNewestOverBudget() throws Exception {
        FakeLlmClient llm = new FakeLlmClient();
        llm.compressResult = "【摘要】要点";
        ContextManager cm = new ContextManager(70, llm, 0);
        List<Message> input = chains(3, "问题"); // 6 组 54 token（实测）
        assertTrue("场景前提：超阈值且未进危险区（54 < 59.5）",
                cm.shouldCompress(input) && cm.estimate(input) < 59.5);
        List<Message> result = cm.compress(input);
        assertEquals("摘要 + 最近 4 组（4 条消息）", 5, result.size());
        assertSameSequence(lastN(input, 4), result.subList(1, result.size()));
        assertEquals("可压量 = 6 组 − 4 组 = 前 2 组 18 token", 18L, cm.compressibleTokens(input));
    }

    /** 危险区（≥85%×max）保底降为最新 1 组：同一历史常态保 4 组、危险区只保 1 组 */
    @Test
    public void compress_dangerZone_downgradesKeepToOneGroup() throws Exception {
        List<Message> input = chains(4, "问题"); // 8 组 72 token（实测）
        FakeLlmClient normalLlm = new FakeLlmClient();
        normalLlm.compressResult = "【摘要】要点";
        ContextManager normal = new ContextManager(100, normalLlm, 0); // 阈值 69、危险区 85
        assertTrue(normal.shouldCompress(input));
        assertEquals("常态：72 < 危险区 85 → 保底 4 组", 4, normal.compress(input).size() - 1);
        FakeLlmClient dangerLlm = new FakeLlmClient();
        dangerLlm.compressResult = "【摘要】要点";
        ContextManager danger = new ContextManager(60, dangerLlm, 0); // 阈值 41.4、危险区 51：72 ≥ 51
        assertTrue("场景前提：危险区（72 ≥ 51）", danger.estimate(input) >= 51);
        List<Message> result = danger.compress(input);
        assertEquals("危险区：降为保底最新 1 组", 2, result.size());
        assertSame(input.get(input.size() - 1), result.get(1));
        assertEquals("危险区可压量 = 总 72 − 最新组 12", 60L, danger.compressibleTokens(input));
    }

    /** 可压量 = take 组合计 = 压缩前总量 − 保留区总量 */
    @Test
    public void compressibleTokens_matchesCompressedVolume() throws Exception {
        FakeLlmClient llm = new FakeLlmClient();
        llm.compressResult = "【摘要】要点";
        ContextManager cm = new ContextManager(100, llm, 0); // 预算 20
        List<Message> input = chains(12, "问题");
        int total = TokenCounter.estimateMessages(input);
        long compressible = cm.compressibleTokens(input);
        assertTrue("可压量 > 0", compressible > 0);
        List<Message> result = cm.compress(input);
        int kept = TokenCounter.estimateMessages(result.subList(1, result.size()));
        assertEquals("可压量 = 压缩前总量 − 保留区总量", total - kept, compressible);
    }

    /** 组数 ≤ 保底 4 组：即使超阈值也无可压缩量 → 同一引用返回、不调 LLM */
    @Test
    public void compress_groupCountAtOrBelowMinKeep_returnsSameInstance() throws Exception {
        FakeLlmClient llm = new FakeLlmClient();
        ContextManager cm = new ContextManager(50, llm, 0); // max=50：阈值 34.5、危险区 42.5
        List<Message> input = chains(2, "问题"); // 4 组 36 token ∈ [34.5, 42.5)
        assertTrue("场景前提：超阈值且未进危险区",
                cm.shouldCompress(input) && cm.estimate(input) < 42.5);
        assertEquals("组数 ≤ 4：可压量 0", 0L, cm.compressibleTokens(input));
        assertSame("无可压缩：同一引用返回", input, cm.compress(input));
        assertTrue("不调 LLM", llm.completeChatRequests.isEmpty());
    }

    /** 全部组在保留预算内 → 可压量 0 */
    @Test
    public void compressibleTokens_zeroWhenAllGroupsWithinBudget() {
        ContextManager cm = new ContextManager(10000, new FakeLlmClient(), 0);
        assertEquals(0L, cm.compressibleTokens(chains(12, "问题")));
    }

    /** worthCompressing：可压量达门槛（5%×max）→ true */
    @Test
    public void worthCompressing_trueWhenYieldReachesThreshold() {
        ContextManager cm = new ContextManager(100, new FakeLlmClient(), 0); // 门槛 5
        long yield = cm.compressibleTokens(chains(12, "问题"));
        assertTrue("可压量应远超门槛 5: " + yield, yield > 5);
        assertTrue(cm.worthCompressing(chains(12, "问题")));
    }

    /** worthCompressing：可压量不足门槛且未进危险区 → false；进入危险区（≥85%×max）→ true */
    @Test
    public void worthCompressing_dangerZoneForcesEvenIfYieldIsLow() {
        // pinned 2800 字符 = 700 token（+4 overhead = 704）；46 组「问题N」= 276 → 总量 980；
        // max=1300：阈值 897、门槛 65、危险区 1105、保留预算 260 → keep=43 组 258、可压量 18（< 65，未进危险区）
        List<Message> input = new ArrayList<Message>();
        input.add(pinned(2800));
        for (int i = 0; i < 46; i++) input.add(Message.user("问题" + i));
        ContextManager low = new ContextManager(1300, new FakeLlmClient(), 0);
        assertTrue("场景前提：超阈值", low.shouldCompress(input));
        assertEquals("场景前提：可压量仅 18", 18L, low.compressibleTokens(input));
        assertFalse("危险区外不压", low.worthCompressing(input));
        ContextManager high = new ContextManager(1100, new FakeLlmClient(), 0); // 危险区 935
        assertTrue("危险区（≥85%）强制压", high.worthCompressing(input));
    }

    /** 测试辅助：pinned 大消息（ASCII 字符 n 个 ≈ n×0.25 token） */
    private static Message pinned(int chars) {
        StringBuilder sb = new StringBuilder();
        for (int i = 0; i < chars; i++) sb.append('x');
        Message m = Message.user(sb.toString());
        m.pinned = true;
        return m;
    }

    /** system/pinned 原样保留在摘要后，且不进压缩批次 */
    @Test
    public void compress_keepsSystemAndPinned() throws Exception {
        FakeLlmClient llm = new FakeLlmClient();
        llm.compressResult = "【摘要】要点";
        ContextManager cm = new ContextManager(100, llm, 0);
        List<Message> msgs = new ArrayList<Message>();
        msgs.add(Message.system("你是 minion"));
        for (int i = 0; i < 12; i++) {
            msgs.add(Message.user("问题" + i));
            if (i == 2) msgs.add(Message.skill("<skill>正文</skill>"));
            msgs.add(Message.assistant("一二三四五六七八九十"));
        }
        List<Message> result = cm.compress(msgs);
        assertEquals(Message.Role.SYSTEM, result.get(0).role);
        assertTrue(result.get(1).summary);
        assertTrue("pinned 技能正文常驻于摘要后", result.get(2).pinned);
        assertFalse(llm.completeChatRequests.get(0).contains("<skill>正文</skill>"));
    }

    /** 二次压缩：旧摘要并入输入置前，新摘要取代旧摘要（不丢信息） */
    @Test
    public void compress_secondRun_feedsOldSummaryBack() throws Exception {
        FakeLlmClient llm = new FakeLlmClient();
        llm.compressResult = "【摘要】第一轮";
        ContextManager cm = new ContextManager(100, llm, 0);
        List<Message> first = cm.compress(chains(12, "问题"));
        assertTrue(first.get(0).summary);
        // 再追加消息后二次压缩
        List<Message> second = new ArrayList<Message>(first);
        for (int i = 0; i < 4; i++) {
            second.add(Message.user("新" + i));
            second.add(Message.assistant("一二三四五六七八九十"));
        }
        cm.compress(second);
        assertTrue(llm.completeChatRequests.get(1).contains("【摘要】第一轮"));
    }

    /** 历史遗留多条摘要（旧降级路径产物）：全部摘要文本都要并入压缩输入，不得只取首条 */
    @Test
    public void compress_joinsAllOldSummaries() throws Exception {
        FakeLlmClient llm = new FakeLlmClient();
        llm.compressResult = "【摘要】新";
        ContextManager cm = new ContextManager(100, llm, 0);
        List<Message> msgs = new ArrayList<Message>();
        Message s1 = Message.user("【旧摘要甲】");
        s1.summary = true;
        msgs.add(s1);
        msgs.addAll(chains(12, "问题"));
        Message s2 = Message.user("【旧摘要乙】");
        s2.summary = true;
        msgs.add(s2);
        cm.compress(msgs);
        String sent = llm.completeChatRequests.get(0);
        assertTrue("第一条旧摘要并入输入", sent.contains("【旧摘要甲】"));
        assertTrue("第二条旧摘要并入输入（不丢信息）", sent.contains("【旧摘要乙】"));
    }

    /** 切割边界只落在原子组边界：保留区是原消息的连续后缀，且 assistant(tool_calls) 的工具结果紧随其后。
     *  8 链（每链 3 组：user 12 token / 工具组[assistant 6 + tool 12] 18 token / 终答 12 token）共 24 组 336 token，
     *  max=400（阈值 276、保留预算 80、门槛 20）：从最新往前累计 12+18+12+12+18 = 72 ≤ 80 → 下一组 12 → 84 > 80
     *  → keep=5（组 19..23）、take=19 */
    @Test
    public void compress_boundaryFallsOnGroupBoundary_keepsToolPairing() throws Exception {
        FakeLlmClient llm = new FakeLlmClient();
        llm.compressResult = "【摘要】要点";
        ContextManager cm = new ContextManager(400, llm, 0);
        List<Message> msgs = new ArrayList<Message>();
        for (int i = 0; i < 8; i++) {
            msgs.add(Message.user("一二三四五六七八九十"));                        // 12 token
            msgs.add(assistantWithTools("Read"));                                // 6 token
            msgs.add(Message.toolResult("c_Read", "Read", "一二三四五六七八九十")); // 12 token
            msgs.add(Message.assistant("一二三四五六七八九十"));                   // 12 token
        }
        assertEquals("每链 3 组（user / 工具组 / 终答），共 24 组",
                24, ContextManager.chunkGroups(msgs).size());
        assertTrue(cm.shouldCompress(msgs));
        List<Message> result = cm.compress(msgs);
        assertTrue(result.get(0).summary);
        List<Message> kept = result.subList(1, result.size());
        assertNotEquals("保留区首条必须是组首，不能是孤立 TOOL", Message.Role.TOOL, kept.get(0).role);
        assertSameSequence(lastN(msgs, kept.size()), kept); // 保留区 = 原消息连续后缀（组边界切割）
        for (int i = 0; i < kept.size(); i++) {
            Message m = kept.get(i);
            if (m.role == Message.Role.ASSISTANT && m.toolCalls != null && !m.toolCalls.isEmpty()) {
                for (int j = 0; j < m.toolCalls.size(); j++) {
                    assertEquals("工具组的 tool 结果必须紧随 assistant", Message.Role.TOOL,
                            kept.get(i + 1 + j).role);
                }
            }
        }
    }

    /** 无可压缩（无原子组）→ 返回同一引用，不抛错 */
    @Test
    public void compress_noGroups_returnsSameInstance() throws Exception {
        FakeLlmClient llm = new FakeLlmClient();
        ContextManager cm = new ContextManager(100, llm, 0);
        List<Message> msgs = new ArrayList<Message>();
        msgs.add(Message.system("sys"));
        msgs.add(Message.skill("<skill>正文</skill>"));
        assertSame(msgs, cm.compress(msgs));
    }

    /** 压缩请求抛异常 → 原样上抛（不再降级/静默返回） */
    @Test
    public void compress_llmThrows_propagates() {
        FakeLlmClient llm = new FakeLlmClient();
        llm.throwOnCompleteChat = true;
        ContextManager cm = new ContextManager(100, llm, 0);
        try {
            cm.compress(chains(12, "问题"));
            fail("应抛 LlmException");
        } catch (LlmException e) {
            assertEquals(LlmException.Type.OTHER, e.type);
        }
    }

    /** 空摘要 → EMPTY_RESPONSE（可重试，按 500 类） */
    @Test
    public void compress_emptySummary_throwsEmptyResponse() {
        FakeLlmClient llm = new FakeLlmClient();
        llm.compressResult = "  ";
        ContextManager cm = new ContextManager(100, llm, 0);
        try {
            cm.compress(chains(12, "问题"));
            fail("应抛 EMPTY_RESPONSE");
        } catch (LlmException e) {
            assertEquals(LlmException.Type.EMPTY_RESPONSE, e.type);
            assertTrue(e.retryable);
        }
    }

    /** 压缩 system 提示词携带固定小节骨架（结构化交接摘要；不再有字数上限） */
    @Test
    public void compress_prompt_carriesSectionSkeleton() throws Exception {
        FakeLlmClient llm = new FakeLlmClient();
        llm.compressResult = "【摘要】要点";
        ContextManager cm = new ContextManager(100, llm, 0);
        cm.compress(chains(12, "问题"));
        String systemPrompt = llm.lastRequestMessages.get(0).content;
        String[] titles = {
                "## 目标与约束", "## 已完成与决策", "## 关键文件与命令",
                "## 错误与修复", "## 待办", "## 当前进行中与下一步"
        };
        for (String title : titles) {
            assertTrue("提示词缺少固定小节标题: " + title, systemPrompt.contains(title));
        }
        assertTrue("提示词应要求旧摘要合并时不整段照抄", systemPrompt.contains("不要整段照抄"));
        assertTrue("提示词应要求空节写 (none)", systemPrompt.contains("(none)"));
        assertTrue("提示词应要求原样保留路径与命令", systemPrompt.contains("原样保留"));
        assertFalse("已删除字数上限", systemPrompt.contains("字以内"));
    }

    /** 摘要包装语：声明为既定背景、要求不复述（对齐 harness 的 checkpoint 包装段） */
    @Test
    public void compress_summaryMessageCarriesBackgroundWrapper() throws Exception {
        FakeLlmClient llm = new FakeLlmClient();
        llm.compressResult = "【摘要】要点";
        ContextManager cm = new ContextManager(100, llm, 0);
        List<Message> result = cm.compress(chains(12, "问题"));
        assertTrue(result.get(0).summary);
        assertTrue("摘要消息以固定标记开头",
                result.get(0).content.startsWith("【历史对话摘要】"));
        assertTrue("摘要消息声明为既定背景", result.get(0).content.contains("视为既定背景"));
    }

    @Test
    public void update_changesMaxTokens() {
        ContextManager cm = new ContextManager(1000, new FakeLlmClient(), 10);
        cm.update(100);
        assertEquals(100, cm.maxTokens());
    }

    /** 定制压缩指令：压缩请求的 system 使用构造时注入的指令（子代理版），默认构造仍用主代理版 */
    @Test
    public void compress_customSystemPrompt_usedInRequest() throws Exception {
        FakeLlmClient llm = new FakeLlmClient();
        ContextManager cm = new ContextManager(50, llm, 0, "【子代理压缩指令】保留任务目标与落盘路径");
        List<Message> msgs = new ArrayList<Message>();
        for (int i = 0; i < 4; i++) {
            msgs.add(Message.user("历史" + i));
            msgs.add(Message.assistant("回复" + i));
        }
        cm.compress(msgs);
        assertEquals("【子代理压缩指令】保留任务目标与落盘路径",
                llm.lastRequestMessages.get(0).content);
    }

    /** 默认构造：system 仍是主代理版指令（前缀校验，防止抽取时误改） */
    @Test
    public void compress_defaultSystemPrompt_isMainPrompt() throws Exception {
        FakeLlmClient llm = new FakeLlmClient();
        ContextManager cm = new ContextManager(50, llm, 0);
        List<Message> msgs = new ArrayList<Message>();
        for (int i = 0; i < 4; i++) {
            msgs.add(Message.user("历史" + i));
            msgs.add(Message.assistant("回复" + i));
        }
        cm.compress(msgs);
        assertTrue(llm.lastRequestMessages.get(0).content.startsWith("你是 minion 的上下文压缩器"));
    }

    /** 子代理定制指令：访问器返回构造时注入的指令，且文案携带子代理小节骨架与落盘路径要求 */
    @Test
    public void subAgentCompressSystem_carriesSectionSkeleton() {
        ContextManager cm = new ContextManager(50, new FakeLlmClient(), 0,
                ContextManager.SUB_AGENT_COMPRESS_SYSTEM);
        assertEquals(ContextManager.SUB_AGENT_COMPRESS_SYSTEM, cm.compressSystem());
        String[] titles = {
                "## 任务目标与验收标准", "## 已完成步骤与结论", "## 已落盘文件的完整路径",
                "## 错误与未完成项", "## 下一步"
        };
        for (String title : titles) {
            assertTrue("子代理指令缺少固定小节标题: " + title,
                    ContextManager.SUB_AGENT_COMPRESS_SYSTEM.contains(title));
        }
        assertTrue("子代理指令应要求旧摘要合并不整段照抄",
                ContextManager.SUB_AGENT_COMPRESS_SYSTEM.contains("不要整段照抄"));
        assertTrue("指令应强调已落盘路径（后续汇报要引用）",
                ContextManager.SUB_AGENT_COMPRESS_SYSTEM.contains("落盘"));
        assertFalse("子代理版同样不设字数上限",
                ContextManager.SUB_AGENT_COMPRESS_SYSTEM.contains("字以内"));
    }

    // ---------------- P1-3：单次扫描评估 / usage 校准 / 硬闸 ----------------

    /** evaluate 与各兼容入口结果完全一致（一次扫描替代多次全量扫描，语义不变） */
    @Test
    public void evaluate_matchesCompatMethods() {
        ContextManager cm = new ContextManager(100, new FakeLlmClient(), 0);
        List<Message> input = chains(12, "问题"); // 24 组 216 token
        ContextManager.Evaluation e = cm.evaluate(input);
        assertEquals(cm.estimate(input), e.used);
        assertEquals(ContextManager.chunkGroups(input).size(), e.groups);
        assertEquals("take = 组数 − 保留组数", e.groups - e.keep, e.take);
        assertEquals(cm.compressibleTokens(input), e.compressible);
        assertEquals(cm.shouldCompress(input), e.shouldCompress);
        assertEquals(cm.worthCompressing(input), e.worthCompressing);
        assertEquals(cm.maxTokens(), e.max);
        assertEquals((int) Math.round(e.used * 100.0 / e.max), e.percent());
        assertTrue(e.canCompress());
    }

    /** 全部组都在保留预算内：take=0、可压量 0、canCompress=false */
    @Test
    public void evaluate_noCompressibleWhenAllWithinBudget() {
        ContextManager cm = new ContextManager(10000, new FakeLlmClient(), 0);
        ContextManager.Evaluation e = cm.evaluate(chains(12, "问题"));
        assertEquals(0, e.take);
        assertEquals(0L, e.compressible);
        assertFalse(e.canCompress());
    }

    /** 单次扫描的分组必须与 chunkGroups 完全一致（含 system/pinned/summary 穿插、多工具组、孤立 tool） */
    @Test
    public void evaluate_groupingMatchesChunkGroupsOnMixedHistory() {
        List<Message> msgs = new ArrayList<Message>();
        msgs.add(Message.system("sys"));
        msgs.add(Message.user("u1"));
        msgs.add(assistantWithTools("Read", "Grep")); // 一条 assistant 两个 tool call
        msgs.add(Message.toolResult("c_Read", "Read", "内容1"));
        msgs.add(Message.toolResult("c_Grep", "Grep", "内容2"));
        msgs.add(Message.toolResult("orphan", "Read", "孤立 tool"));
        Message pin = Message.user("技能正文");
        pin.pinned = true;
        msgs.add(pin);
        Message sum = Message.user("【旧摘要】");
        sum.summary = true;
        msgs.add(sum);
        msgs.add(Message.assistant("一二三四五六七八九十"));
        msgs.add(Message.user("u2"));
        ContextManager cm = new ContextManager(30, new FakeLlmClient(), 0);
        List<List<Message>> groups = ContextManager.chunkGroups(msgs);
        ContextManager.Evaluation e = cm.evaluate(msgs);
        assertEquals("组数必须与 chunkGroups 一致", groups.size(), e.groups);
        assertTrue("场景前提：有可压组（take=" + e.take + "）", e.take > 0);
        long expected = 0;
        for (int i = 0; i < e.take; i++) expected += TokenCounter.estimateMessages(groups.get(i));
        assertEquals("可压量必须是前 take 组的合计（组边界对齐）", expected, e.compressible);
    }

    /** 硬闸口径：估算 ≥95%×max 且无组可压（常驻 pinned 占满）→ hardLimit */
    @Test
    public void evaluate_hardLimitOnPinnedOnlyContent() {
        ContextManager cm = new ContextManager(100, new FakeLlmClient(), 0); // 硬闸 95
        List<Message> input = new ArrayList<Message>();
        input.add(pinned(400)); // 400 ASCII = 100 token（+4 开销）→ 104 ≥ 95
        ContextManager.Evaluation e = cm.evaluate(input);
        assertTrue("104/100 应进硬闸", e.hardLimit);
        assertTrue("同时处于危险区", e.forceZone);
        assertEquals(104, e.used);
        assertEquals(104, e.percent());
        assertEquals("pinned 不入组：无组可压", 0, e.groups);
        assertFalse("无组可压 → 无法靠压缩自救", e.canCompress());
    }

    /** 校准：真实用量是估算的 1.75 倍 → 系数 EMA 抬到 1.25，估算按系数放大 */
    @Test
    public void calibrate_raisesEstimateWhenUnderestimated() {
        ContextManager cm = new ContextManager(1000, new FakeLlmClient(), 0);
        List<Message> input = new ArrayList<Message>();
        input.add(Message.user(ascii(2400))); // 2400 × 0.25 = 600 → +4 = 604
        int raw = cm.estimate(input);
        assertEquals(604, raw);
        assertTrue("1.75 倍观测应被采纳", cm.calibrate((int) (raw * 1.75), raw));
        assertEquals("EMA 0.5：0.5×1.0 + 0.5×1.5", 1.25, cm.calibration(), 1e-9);
        assertEquals((int) Math.ceil(raw * 1.25), cm.estimate(input));
    }

    /** 校准：真实用量低于估算 → 系数下压（0.5 观测 → 目标 0.8，EMA 后 0.9） */
    @Test
    public void calibrate_lowersEstimateWhenOverestimated() {
        ContextManager cm = new ContextManager(1000, new FakeLlmClient(), 0);
        assertTrue(cm.calibrate(300, 600)); // ratio 0.5 → target 0.8
        assertEquals(0.9, cm.calibration(), 1e-9);
        // 持续观测后逼近下限 0.8（EMA 逐步收敛；估算取整会让比值略高于 0.5，收敛在 0.8 附近）
        for (int i = 0; i < 20; i++) cm.calibrate(300, (int) Math.ceil(600 * cm.calibration()));
        assertTrue("应压到下限附近（实际 " + cm.calibration() + "）",
                cm.calibration() <= 0.9 && cm.calibration() >= ContextManager.CALIBRATION_MIN - 1e-9);
    }

    /** 不可信观测不采纳：真实值过小（噪声/测试桩）、比值越界（usage 缺失或被改写）、非法参数 */
    @Test
    public void calibrate_ignoresTinyAndBogusObservations() {
        ContextManager cm = new ContextManager(1000, new FakeLlmClient(), 0);
        assertFalse("过小真实值", cm.calibrate(10, 600));
        assertFalse("比值过大", cm.calibrate(100000, 600));
        assertFalse("比值过小", cm.calibrate(200, 100000));
        assertFalse("估算为 0", cm.calibrate(5000, 0));
        assertEquals("全部忽略后系数仍为 1.0", 1.0, cm.calibration(), 1e-9);
    }

    /** 校准系数始终夹在 0.8~1.5（单次异常不会让估算失控） */
    @Test
    public void calibrate_clampedToRange() {
        ContextManager cm = new ContextManager(1000, new FakeLlmClient(), 0);
        for (int i = 0; i < 20; i++) cm.calibrate(1500, (int) Math.ceil(600 * cm.calibration()));
        assertTrue("上限 1.5", cm.calibration() <= ContextManager.CALIBRATION_MAX + 1e-9);
        cm.resetCalibration();
        assertEquals(1.0, cm.calibration(), 1e-9);
        for (int i = 0; i < 20; i++) cm.calibrate(300, (int) Math.ceil(600 * cm.calibration()));
        assertTrue("下限 0.8", cm.calibration() >= ContextManager.CALIBRATION_MIN - 1e-9);
    }

    /** 测试辅助：ASCII 串（0.25 token/字符） */
    private static String ascii(int n) {
        StringBuilder sb = new StringBuilder(n);
        for (int i = 0; i < n; i++) sb.append('x');
        return sb.toString();
    }
}
