package com.minion.core.agent;

import org.junit.Test;

import java.util.Arrays;
import java.util.Collections;

import static org.junit.Assert.*;

/** 系统提示词组装：可选工作目录、技能目录与项目介绍注入。 */
public class SystemPromptBuilderTest {

    @Test
    public void build_tmpDirInjectionIsOptional() {
        String withTmp = new SystemPromptBuilder("nonexistent.md", "C:/work", "C:/app/.session/tmp/s1")
                .build(Collections.emptyList());
        String withoutTmp = new SystemPromptBuilder("nonexistent.md", "C:/work")
                .build(Collections.emptyList());
        assertTrue(withTmp.contains("C:/app/.session/tmp/s1"));
        assertTrue(withTmp.length() > withoutTmp.length());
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

    /** 工作目录是会话初始值（纯 cd 会改变当前目录）；Bash 平台提醒不得依赖 tmpDir 是否注入 */
    @Test
    public void build_initialWorkDirAndBashGuidanceWithoutTmpDir() {
        String p = new SystemPromptBuilder("nonexistent.md", "C:/work").build(Collections.emptyList());
        assertTrue(p.contains("=== 初始工作目录 ==="));
        assertFalse(p.contains("=== 当前工作目录 ==="));
        assertTrue("即使未注入 tmpDir，也要提示 Bash 在 Git Bash 中执行", p.contains("Git Bash"));
        assertTrue(p.contains("/dev/null"));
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
