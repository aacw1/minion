package com.minion.core.agent;

import com.minion.core.skills.Skill;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.util.List;

/** 系统提示词组装：内置提示 → 项目介绍(project.md) → 技能目录（路由引导，正文经 Skill 工具按需注入） */
public class SystemPromptBuilder {

    private static final String RULES =
            "你是运行在用户电脑里的代码开发助手minion。你可以调用工具读写文件、执行命令、搜索代码。\n"
          + "规则：\n"
          + "1.语言要求(重要):思考和回答使用中文，回答要简洁。\n"
          + "2.需要用户补充信息或做选择，且无法自行查证或合理推断时，"
          + "调用 AskUserQuestion（不要只在正文提问）；每次只问一个问题，得到回答后再行动。\n"
          + "3.复杂任务，或需要干净的上下文时，可用 task 工具派发子 agent 并行处理。子 agent 报告会自动落盘，并返回报告正文。\n"
          + "4.多步骤任务用 TodoWrite 维护清单并及时更新；简单单步任务不用。\n"
          + "5.工具结果为「输出内容为空」时，表示执行成功但无输出，不要视为失败或重试。\n";

    private final String projectMdPath;
    /** 初始工作目录（可空=不注入） */
    private final String workDir;
    /** 会话临时目录（可空=不注入） */
    private final String tmpDir;
    /** 项目级技能目录绝对路径（可空=未配置，不输出目录说明行） */
    private final String projectSkillsDir;

    public SystemPromptBuilder(String projectMdPath) { this(projectMdPath, null, null, null); }

    public SystemPromptBuilder(String projectMdPath, String workDir) {
        this(projectMdPath, workDir, null, null);
    }

    public SystemPromptBuilder(String projectMdPath, String workDir, String tmpDir) {
        this(projectMdPath, workDir, tmpDir, null);
    }

    public SystemPromptBuilder(String projectMdPath, String workDir, String tmpDir, String projectSkillsDir) {
        this.projectMdPath = projectMdPath;
        this.workDir = workDir;
        this.tmpDir = tmpDir;
        this.projectSkillsDir = projectSkillsDir;
    }

    public String build(List<Skill> allSkills) {
        StringBuilder sb = new StringBuilder(RULES);
        if (workDir != null && !workDir.trim().isEmpty()) {
            sb.append("\n=== 初始工作目录 ===\n")
              .append("初始工作目录: ").append(workDir).append("\n")
              .append("- 会话当前目录初始为此目录，Bash 纯 cd 可改变；文件工具的相对路径以会话当前目录为基准，也可直接使用绝对路径。\n");
            if (tmpDir != null && !tmpDir.trim().isEmpty()) {
                sb.append("- 临时文件统一放到 ").append(tmpDir).append(" 目录。\n");
            }
            sb.append("- Bash 在 Git Bash 中执行：丢弃输出用 /dev/null，不要写 \"> nul\"（会创建名为 nul 的文件）。\n");
        }
        String projectMd = loadProjectMd(projectMdPath);
        if (!projectMd.isEmpty()) {
            sb.append("\n\n=== 项目介绍 ===\n").append(projectMd.trim());
        }
        if (allSkills != null && !allSkills.isEmpty()) {
            sb.append("\n\n=== 可用技能 ===\n");
            sb.append("当任务与某技能描述匹配时，调用 Skill 工具加载并完整遵循其正文（正文作为用户消息立即注入并生效）。")
              .append("技能描述是路由条件：匹配才加载，不匹配不要加载；同一技能不要重复加载。\n");
            sb.append("技能正文若要求本环境不存在的工具或机制，改用当前可用工具完成。技能源文件可直接用 Read 读取：\n");
            sb.append("[内置] 来自软件配置 skills.dir；[项目] 来自当前工作空间的项目级技能路径，同名时项目级优先。\n");
            for (Skill s : allSkills) sb.append("- ").append(s.hint()).append("（").append(s.file).append("）\n");
            if (projectSkillsDir != null && !projectSkillsDir.trim().isEmpty()) {
                sb.append("\n项目级技能目录: ").append(projectSkillsDir.trim())
                  .append("（随当前工作空间变化，只包含本项目的技能）\n");
            }
        }
        return sb.toString();
    }

    static String loadProjectMd(String path) {
        if (path == null || path.trim().isEmpty()) return ""; // 未配置主说明文件：整段不注入
        try {
            Path p = Paths.get(path);
            if (Files.exists(p) && Files.isRegularFile(p)) {
                byte[] bytes = Files.readAllBytes(p);
                return new String(bytes, StandardCharsets.UTF_8);
            }
        } catch (IOException e) {
            System.err.println("[minion] 读取 project.md 失败: " + e.getMessage());
        }
        return "";
    }
}
