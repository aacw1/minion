package com.minion.core.agent;

import org.junit.Test;

import java.util.Arrays;
import java.util.Collections;

import static org.junit.Assert.*;

/** 系统提示词固定内容、工作目录操作说明与技能目录注入。 */
public class SystemPromptBuilderTest {

    @Test
    public void build_withTmpDir_injectsTmpDirAndDevNullRules() {
        String p = new SystemPromptBuilder("nonexistent.md", "C:/work", "C:/app/.session/tmp/s1")
                .build(Collections.emptyList());
        assertTrue(p.contains("C:/app/.session/tmp/s1"));
        assertTrue(p.contains("临时文件"));
        assertTrue(p.contains("/dev/null"));
        assertTrue(p.contains("nul"));
    }

    @Test
    public void build_withoutTmpDir_noTmpSection() {
        String p = new SystemPromptBuilder("nonexistent.md", "C:/work").build(Collections.emptyList());
        assertFalse(p.contains("/dev/null"));
    }

    /** 提示词固定包含结束协议、TodoWrite 与空输出占位，不再随配置开关变化。 */
    @Test
    public void build_alwaysIncludesFixedRules() {
        String p = new SystemPromptBuilder("nonexistent.md", "C:/work", "C:/tmp")
                .build(Collections.emptyList());
        assertTrue(p, p.contains("思考和回答使用中文"));
        assertTrue(p, p.contains("调用 AskUserQuestion 逐项提问"));
        assertTrue(p, p.contains("复杂任务可用 task 工具派发子 agent"));
        assertTrue(p, p.contains("多步骤任务用 TodoWrite 维护清单：每次提交完整 items，完成项设 done=true"));
        assertTrue(p, p.contains("工具执行成功但无输出时，返回「输出内容为空」"));
        assertTrue(p, p.contains("【重要：必须执行】轮次结束规则"));
        assertTrue(p, p.contains("必须在输出最终答复的同一条回复中调用 FinishTurn 标记结束"));
        assertTrue(p, p.contains("则必须调用 AskUserQuestion 进行提问"));
        assertTrue(p, p.contains("只要是轮次结束，两个工具(FinishTurn、AskUserQuestion)必须调用其中一个"));
        assertTrue(p, p.contains("未调用 FinishTurn 的纯正文会被判定为未结束并自动回复一条提醒要求继续"));
        assertTrue(p, p.contains("任务未完成、还要继续调用工具时，禁止调用 FinishTurn"));
        assertTrue(p, p.contains("文件工具的相对路径以会话当前目录为基准"));
        assertTrue(p, p.contains("Bash 纯 cd 可改变"));
        assertTrue(p, p.contains("绝对路径"));
    }

    /** 已确认删除的旧规则与确认/授权措辞不得残留。 */
    @Test
    public void build_removedOldRulesAndPermissionWording() {
        String p = new SystemPromptBuilder("nonexistent.md", "C:/work", "C:/tmp")
                .build(Collections.emptyList());
        assertFalse(p, p.contains("3.使用工具前先想清楚目标"));
        assertFalse(p, p.contains("Bash 命令在会话当前目录下执行"));
        assertFalse(p, p.contains("4.修改文件前先 Read"));
        assertFalse(p, p.contains("6.任务未完成前必须持续调用工具"));
        assertFalse(p, p.contains("工具调用不会弹出确认框"));
        assertFalse(p, p.contains("用户发送“继续/继续执行”视为授权"));
        assertFalse(p, p.contains("action=mark"));
        assertFalse(p, p.contains("action=create"));
        assertFalse(p, p.contains("工作目录之外"));
        assertFalse(p, p.contains("授权"));
        assertFalse(p, p.contains("可能需确认"));
        assertFalse(p, p.contains("会被拒绝"));
        assertFalse(p, p.contains("FinishTask"));
    }

    private static com.minion.core.skills.Skill skill(String name, String desc, String source) {
        return new com.minion.core.skills.Skill(name, desc, "正文", "C:/x/" + name + "/SKILL.md", source);
    }

    /** 项目技能在前并标 [项目]，内置标 [内置]，段末给出项目技能目录 */
    @Test
    public void build_annotatesSourceAndAppendsProjectDir() {
        String p = new SystemPromptBuilder("nonexistent.md", "C:/work", "C:/tmp", "D:/proj/skills")
                .build(Arrays.asList(
                        skill("deploy", "部署", com.minion.core.skills.Skill.SOURCE_PROJECT),
                        skill("think", "思考", com.minion.core.skills.Skill.SOURCE_GLOBAL)));
        assertTrue(p.contains("- [项目] deploy — 部署（C:/x/deploy/SKILL.md）"));
        assertTrue(p.contains("- [内置] think — 思考（C:/x/think/SKILL.md）"));
        assertTrue(p.contains("项目级技能目录: D:/proj/skills"));
        assertTrue(p.contains("[项目] 来自当前工作空间的项目级技能路径"));
        assertTrue(p.contains("技能源文件可直接用 Read 工具读取"));
    }

    @Test
    public void build_withoutProjectDir_hasNoProjectLines() {
        String p = new SystemPromptBuilder("nonexistent.md", "C:/work", "C:/tmp", null)
                .build(Arrays.asList(
                        skill("think", "思考", com.minion.core.skills.Skill.SOURCE_GLOBAL)));
        assertFalse(p.contains("项目级技能目录:"));
        assertTrue(p.contains("- [内置] think — 思考"));
    }

    @Test
    public void build_noSkills_noCatalogSection() {
        String p = new SystemPromptBuilder("nonexistent.md", "C:/work", "C:/tmp", "D:/proj/skills")
                .build(java.util.Collections.<com.minion.core.skills.Skill>emptyList());
        assertFalse(p.contains("=== 可用技能 ==="));
        assertFalse(p.contains("项目级技能目录:"));
    }

    /**
     * 主说明文件未配置（null/空白）：不抛 NPE、不注入「项目介绍」段；
     * 只有指向真实文件时才注入。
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
