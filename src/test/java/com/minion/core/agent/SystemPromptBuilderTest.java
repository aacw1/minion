package com.minion.core.agent;

import org.junit.Test;

import java.util.Arrays;
import java.util.Collections;

import static org.junit.Assert.*;

/** 系统提示词：临时文件目录注入 + Git Bash 规则说明 + 技能来源标注（[项目]/[内置]）与项目级技能目录行 */
public class SystemPromptBuilderTest {

    @Test
    public void build_withTmpDir_injectsTmpDirAndDevNullRules() {
        String p = new SystemPromptBuilder("nonexistent.md", "C:/work", "C:/app/.session/tmp/s1")
                .build(Collections.emptyList());
        assertTrue(p.contains("C:/app/.session/tmp/s1"));
        assertTrue(p.contains("不要在工作空间创建临时文件"));
        assertTrue(p.contains("/dev/null"));
        assertTrue(p.contains("nul"));
    }

    @Test
    public void build_withoutTmpDir_noTmpSection() {
        String p = new SystemPromptBuilder("nonexistent.md", "C:/work").build(Collections.emptyList());
        assertFalse(p.contains("/dev/null"));
    }

    /** 工作目录之外的权限说明随配置（每轮 supplier 实时读取）变化：全开时明确可读写，不再声称越界被拒 */
    @Test
    public void build_outsideAccessHint_followsConfigEachBuild() {
        final boolean[] flags = new boolean[2];
        SystemPromptBuilder b = new SystemPromptBuilder("nonexistent.md", "C:/work", "C:/tmp",
                false, null, () -> flags[0], () -> flags[1]);

        flags[0] = true;
        flags[1] = true;
        String both = b.build(Collections.emptyList());
        assertTrue(both, both.contains("工作目录之外同样可读写"));
        assertTrue(both, both.contains("直接使用绝对路径"));
        assertFalse(both, both.contains("写入/新建会被拒绝"));
        assertFalse(both, both.contains("修改/新建将被拒绝"));

        flags[0] = true;
        flags[1] = false;
        String readOnly = b.build(Collections.emptyList());
        assertTrue(readOnly, readOnly.contains("工作目录之外可读取"));
        assertTrue(readOnly, readOnly.contains("工作目录之外的写入/新建会被拒绝"));
        assertFalse(readOnly, readOnly.contains("同样可读写"));

        flags[0] = false;
        flags[1] = true;
        String writeOnly = b.build(Collections.emptyList());
        assertTrue(writeOnly, writeOnly.contains("工作目录之外可写入/新建"));
        assertTrue(writeOnly, writeOnly.contains("可能弹出确认"));

        flags[0] = false;
        flags[1] = false;
        String none = b.build(Collections.emptyList());
        assertTrue(none, none.contains("读取可能需经系统确认"));
        assertTrue(none, none.contains("写入/新建会被拒绝"));
        assertFalse(none, none.contains("已配置允许"));
    }

    /** Edit 必填三个参数写进系统规则；路径基准澄清为会话当前目录（Bash 纯 cd 后可变） */
    @Test
    public void build_editRuleRequiresThreeParams_andCwdSemantics() {
        String p = new SystemPromptBuilder("nonexistent.md", "C:/work", "C:/tmp")
                .build(Collections.emptyList());
        assertTrue(p, p.contains("Edit 必须同时提供 path（文件路径）、oldString（原文片段）、newString（替换文本）三个参数"));
        assertTrue(p, p.contains("含空白/缩进"));
        assertTrue(p, p.contains("会话当前目录初始为工作目录"));
        assertTrue(p, p.contains("Bash 纯 cd 后可改变"));
        assertTrue(p, p.contains("文件工具的 path 可写绝对路径或相对路径"));
    }

    /** 规则6/7：执行纪律（禁止只说不做/等确认；继续=授权）与 TodoWrite 提示；旧审查/确认/编译规则已删除 */
    @Test
    public void build_executionDisciplineAndTodoWriteRules() {
        String p = new SystemPromptBuilder("nonexistent.md", "C:/work", "C:/tmp")
                .build(Collections.emptyList());
        // 已删除的旧规则不得残留
        assertFalse(p, p.contains("等待用户确认（系统会拦截）"));
        assertFalse(p, p.contains("任何代码修改都需要检查"));
        assertFalse(p, p.contains("完成需要用户审查的产出"));
        assertFalse(p, p.contains("未获批准不得继续下一步"));
        // 删除规则3 后，原规则4～8 顺延为 3～7；规则2 结尾补换行，保证每条规则独立成行
        assertTrue(p, p.contains("其他请补充。\n3.使用工具前先想清楚目标"));
        assertTrue(p, p.contains("3.使用工具前先想清楚目标，避免无谓调用；Bash 命令在会话当前目录下执行"));
        assertTrue(p, p.contains("4.修改文件前先 Read 确认当前内容"));
        assertTrue(p, p.contains("5.复杂任务可用 task 工具派发子 agent 并行处理"));
        // 规则6：执行纪律
        assertTrue(p, p.contains("6.任务未完成前必须持续调用工具推进，不能只输出计划、承诺或进度说明就结束回复"));
        assertTrue(p, p.contains("“接下来/我将/现在开始/下一步……”等后续动作必须在同一条回复里立即调用工具执行"));
        assertTrue(p, p.contains("工具调用不会弹出确认框，删除、覆盖等操作也一样，直接执行，不要等待或请求用户确认"));
        assertTrue(p, p.contains("需要用户决策、补充信息，或用户明确要求先审查时，调用 AskUserQuestion 工具，不能只用正文提问后结束回复"));
        assertFalse(p, p.contains("按规则 2/3"));
        assertTrue(p, p.contains("技能中要求等待用户回复/审查/批准的步骤也必须实际调用 AskUserQuestion 工具"));
        assertTrue(p, p.contains("用户发送“继续/继续执行”视为授权继续当前任务：直接执行剩余步骤，不要复述计划或再次请求确认"));
        // 规则7：TodoWrite 提示，且排在规则6之后
        assertTrue(p, p.contains("7.处理需要多个步骤的任务时，优先用 TodoWrite 工具维护任务清单"));
        assertTrue(p, p.contains("开始时用 items 列出具体步骤"));
        assertTrue(p, p.contains("action=mark（index 从 0 开始）"));
        assertTrue(p, p.contains("action=create/update"));
        assertTrue(p, p.contains("简单单步操作不必使用"));
        assertTrue(p.indexOf("6.任务未完成前") < p.indexOf("7.处理需要多个步骤"));
    }

    /** 空输出占位开关：开启时追加第 8 条规则（占位含义说明），关闭时不追加 */
    @Test
    public void build_emptyOutputPlaceholder_togglesRule() {
        String on = new SystemPromptBuilder("nonexistent.md", "C:/work", "C:/tmp", true)
                .build(Collections.emptyList());
        assertTrue(on.contains("8.工具执行成功但无输出时"));
        assertTrue(on.contains("「输出内容为空」"));
        assertTrue(on.contains("不要视为失败或重复调用同一工具"));

        String off = new SystemPromptBuilder("nonexistent.md", "C:/work", "C:/tmp", false)
                .build(Collections.emptyList());
        assertFalse(off.contains("8.工具执行成功但无输出时"));
        assertFalse(off.contains("「输出内容为空」"));

        // 旧 3 参构造默认关闭（无该配置行为一致）
        String legacy = new SystemPromptBuilder("nonexistent.md", "C:/work", "C:/tmp")
                .build(Collections.emptyList());
        assertFalse(legacy.contains("「输出内容为空」"));
    }

    /** 任务结束协议开关：开启时追加独立的【重要：必须执行】结束规则块；关闭后完全回到旧提示且不丢规则 7 */
    @Test
    public void build_finishProtocol_addsImportantRule() {
        String on = new SystemPromptBuilder("nonexistent.md", "C:/work", "C:/tmp",
                false, null, null, null, true).build(Collections.emptyList());
        assertTrue(on, on.contains("【重要：必须执行】任务结束规则"));
        assertTrue(on, on.contains("必须在输出最终答复的同一条回复中调用 FinishTask（无参数）结束"));
        assertTrue(on, on.contains("未调用 FinishTask 的纯正文会被判定为未完成并自动要求继续"));
        assertFalse("无参结束标记不应再提 summary: " + on, on.contains("summary"));
        assertTrue(on, on.contains("任务未完成、还要继续调用工具或等待用户处理时，禁止调用 FinishTask"));
        assertTrue(on, on.contains("7.处理需要多个步骤的任务时"));

        String off = new SystemPromptBuilder("nonexistent.md", "C:/work", "C:/tmp",
                false, null, null, null, false).build(Collections.emptyList());
        assertFalse(off, off.contains("FinishTask"));
        assertTrue(off, off.contains("6.任务未完成前必须持续调用工具推进"));
        assertTrue(off, off.contains("“接下来/我将/现在开始/下一步……”等后续动作必须在同一条回复里立即调用工具执行"));
        assertTrue(off, off.contains("7.处理需要多个步骤的任务时"));
    }

    private static com.minion.core.skills.Skill skill(String name, String desc, String source) {
        return new com.minion.core.skills.Skill(name, desc, "正文", "C:/x/" + name + "/SKILL.md", source);
    }

    /** 项目技能在前并标 [项目]，内置标 [内置]，段末给出项目技能目录（模型据此知道去哪儿找） */
    @Test
    public void build_annotatesSourceAndAppendsProjectDir() {
        String p = new SystemPromptBuilder("nonexistent.md", "C:/work", "C:/tmp", false, "D:/proj/skills")
                .build(Arrays.asList(
                        skill("deploy", "部署", com.minion.core.skills.Skill.SOURCE_PROJECT),
                        skill("think", "思考", com.minion.core.skills.Skill.SOURCE_GLOBAL)));
        assertTrue(p.contains("- [项目] deploy — 部署（C:/x/deploy/SKILL.md）"));
        assertTrue(p.contains("- [内置] think — 思考（C:/x/think/SKILL.md）"));
        assertTrue(p.contains("项目级技能目录: D:/proj/skills"));
        assertTrue(p.contains("[项目] 来自当前工作空间的项目级技能路径"));
    }

    /** 未配置项目目录：不输出目录末行（来源说明行始终存在，它只是解释标注含义） */
    @Test
    public void build_withoutProjectDir_hasNoProjectLines() {
        String p = new SystemPromptBuilder("nonexistent.md", "C:/work", "C:/tmp", false, null)
                .build(Arrays.asList(
                        skill("think", "思考", com.minion.core.skills.Skill.SOURCE_GLOBAL)));
        assertFalse(p.contains("项目级技能目录:"));
        assertTrue(p.contains("- [内置] think — 思考"));
    }

    /** 无技能时整段缺席（含项目目录也不应单独输出） */
    @Test
    public void build_noSkills_noCatalogSection() {
        String p = new SystemPromptBuilder("nonexistent.md", "C:/work", "C:/tmp", false, "D:/proj/skills")
                .build(java.util.Collections.<com.minion.core.skills.Skill>emptyList());
        assertFalse(p.contains("=== 可用技能 ==="));
        assertFalse(p.contains("项目级技能目录:"));
    }

    /**
     * 主说明文件未配置（null/空白）：不抛 NPE、不注入「项目介绍」段；
     * 只有指向真实文件时才注入（留空即彻底不用主说明文件，不再隐式回落 <项目路径>/project.md）。
     */
    @Test
    public void build_projectMdSection_followsConfig() throws Exception {
        assertFalse("projectMd 为 null 不得抛 NPE",
                new SystemPromptBuilder(null, "C:/work").build(Collections.<com.minion.core.skills.Skill>emptyList())
                        .contains("=== 项目介绍 ==="));
        assertFalse(new SystemPromptBuilder("   ", "C:/work")
                .build(Collections.<com.minion.core.skills.Skill>emptyList()).contains("=== 项目介绍 ==="));

        java.nio.file.Path dir = java.nio.file.Files.createTempDirectory("mdcase");
        java.nio.file.Path md = dir.resolve("CLAUDE.md");
        java.nio.file.Files.write(md, "中文注释约定".getBytes(java.nio.charset.StandardCharsets.UTF_8));
        String p = new SystemPromptBuilder(md.toString(), dir.toString())
                .build(Collections.<com.minion.core.skills.Skill>emptyList());
        assertTrue(p.contains("=== 项目介绍 ==="));
        assertTrue(p.contains("中文注释约定"));
    }
}
