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
          + "2.用户指令不明确、信息不足或存在多种可能理解时，先列出需要补充的问题，"
          + "调用 AskUserQuestion 逐项提问：每次只问一个问题，优先给选择题，最后一项为“其他，请补充”；得到回答后再行动。\n"
          + "3.复杂任务可用 task 工具派发子 agent 并行处理；子 agent 报告会自动落盘并只返回正文（超 8000 字符截断）"
          + "与完整报告的绝对路径——不要重复落盘，需要细节时用 Read 读取该路径。\n"
          + "4.多步骤任务用 TodoWrite 维护清单：每次提交完整 items，完成项设 done=true；简单单步任务不用。\n"
          + "5.工具执行成功但无输出时，返回「输出内容为空」表示成功、无输出内容，不要视为失败或重复调用。\n";

    private static final String FINISH_RULE =
            "\n【重要：必须执行】轮次结束规则：轮次完成后，必须在输出最终答复的同一条回复中调用 FinishTurn 标记结束；如果是需要提问澄清，则必须调用 AskUserQuestion 进行提问"
                    + "只要是轮次结束，两个工具(FinishTurn、AskUserQuestion)必须调用其中一个。未调用 FinishTurn 的纯正文会被判定为未结束并自动回复一条提醒要求继续。"
                    + "任务未完成、还要继续调用工具时，禁止调用 FinishTurn。\n";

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
        sb.append(FINISH_RULE);
        if (workDir != null && !workDir.trim().isEmpty()) {
            sb.append("\n=== 当前工作目录 ===\n")
              .append("工作目录: ").append(workDir).append("\n")
              .append("- 会话当前目录初始为此目录，Bash 纯 cd 可改变；文件工具的相对路径以会话当前目录为基准，也可直接使用绝对路径。\n");
            if (tmpDir != null && !tmpDir.trim().isEmpty()) {
                sb.append("- 临时文件（调试输出、中间结果、工具超限落盘等）统一放到 ").append(tmpDir)
                  .append(" 目录。\n")
                  .append("- Bash 命令在 Git Bash 中执行：丢弃输出必须用 /dev/null，写 \"> nul\" 会被当作文件名在工作目录创建真实的 nul 文件。\n");
            }
        }
        String projectMd = loadProjectMd(projectMdPath);
        if (!projectMd.isEmpty()) {
            sb.append("\n\n=== 项目介绍 ===\n").append(projectMd.trim());
        }
        if (allSkills != null && !allSkills.isEmpty()) {
            sb.append("\n\n=== 可用技能 ===\n");
            sb.append("当任务与某技能描述匹配时，调用 Skill 工具加载（正文将作为一条用户消息注入由<skill name=\"技能名\">技能内容</skill>包裹，立即生效，必须完整遵循其全部指令）。")
              .append("技能描述是路由条件——先看\"何时用/何时不用\"，匹配才加载，不匹配不要加载。")
              .append("同一技能不要重复加载；技能正文中引用的 Claude Code 专属机制（plan mode、ExitPlanMode、/loop 等）在本环境中不可用。\n");
            sb.append("技能源文件可直接用 Read 工具读取：\n");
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
