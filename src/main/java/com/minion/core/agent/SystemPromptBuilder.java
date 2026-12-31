package com.minion.core.agent;

import com.minion.core.skills.Skill;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.util.List;
import java.util.function.BooleanSupplier;

/** 系统提示词组装：内置提示 → 项目介绍(project.md) → 技能目录（路由引导，正文经 Skill 工具按需注入） */
public class SystemPromptBuilder {

    private static final String BUILTIN =
            "你是运行在用户电脑里的代码开发助手minion。你可以调用工具读写文件、执行命令、搜索代码。\n"
          + "规则：\n"
          + "1.语言要求(重要):思考和回答使用中文，回答要简洁。\n"
          + "2.用户指令不明确、信息不足或存在多种可能理解时，不要猜测用户意图直接行动，先列出需要补充的问题，调用 AskUserQuestion 工具向用户提问，等待用户回答后再行动；" +
             "逐一提问，每次只问一个问题，用选择题优先，选项最后有个其他请补充。\n"
          + "3.使用工具前先想清楚目标，避免无谓调用；Bash 命令在会话当前目录下执行。\n"
          + "4.修改文件前先 Read 确认当前内容；Edit 必须同时提供 path（文件路径）、oldString（原文片段）、"
          + "newString（替换文本）三个参数，且 oldString 须与原文精确匹配（含空白/缩进）。\n"
          + "5.复杂任务可用 task 工具派发子 agent 并行处理；子 agent 报告会自动落盘并只返回正文（超 8000 字符截断）"
          + "与完整报告的绝对路径——不要重复落盘，需要细节时用 Read 读取该路径。\n"
          + "6.任务未完成前必须持续调用工具推进，不能只输出计划、承诺或进度说明就结束回复；"
          + "“接下来/我将/现在开始/下一步……”等后续动作必须在同一条回复里立即调用工具执行。"
          + "工具调用不会弹出确认框，删除、覆盖等操作也一样，直接执行，不要等待或请求用户确认。"
          + "需要用户决策、补充信息，或用户明确要求先审查时，调用 AskUserQuestion 工具，不能只用正文提问后结束回复；"
          + "技能中要求等待用户回复/审查/批准的步骤也必须实际调用 AskUserQuestion 工具。"
          + "用户发送“继续/继续执行”视为授权继续当前任务：直接执行剩余步骤，不要复述计划或再次请求确认。";
    /** 结束协议重要规则块：仅开启任务结束协议时拼接；关闭/回退后系统提示与旧版一致。
     *  独立成段并标【重要：必须执行】，避免埋在很长的规则 6 里被弱模型忽略。 */
    private static final String FINISH_RULE =
            "\n\n【重要：必须执行】任务结束规则：任务全部完成后，必须在输出最终答复的同一条回复中调用 FinishTask（无参数）结束；"
          + "未调用 FinishTask 的纯正文会被判定为未完成并自动要求继续。"
          + "任务未完成、还要继续调用工具或等待用户处理时，禁止调用 FinishTask。";
    private static final String BUILTIN_REST =
              "\n7.处理需要多个步骤的任务时，优先用 TodoWrite 工具维护任务清单："
          + "开始时用 items 列出具体步骤；每完成一项，用 action=mark（index 从 0 开始）标记完成；"
          + "步骤有增减或调整时，用 action=create/update 更新 items。预计需要多次工具调用时更应使用，简单单步操作不必使用。";

    private final String projectMdPath;
    /** 工作目录（可空=不注入；模型必须知道当前目录，否则会猜测/编造路径，曾实测编造出旧项目目录） */
    private final String workDir;
    /** 会话临时目录（可空=不注入；模型需要知道临时文件位置与读写权限） */
    private final String tmpDir;
    /** 工具空输出占位开关：开启时追加第 8 条规则，告知模型「输出内容为空」占位含义（与配置联动） */
    private final boolean emptyOutputPlaceholder;
    /** 项目级技能目录绝对路径（可空=未配置，不输出目录说明行） */
    private final String projectSkillsDir;
    /** 工作区外读/写是否放行（每轮 build 时实时读取；null 视为不允许）——权限提示随配置变化 */
    private final BooleanSupplier readAllowOutside;
    private final BooleanSupplier writeAllowOutside;
    /** 任务结束协议（FinishTask + 纯正文自动续跑）：关闭时不输出结束工具规则，完全退回旧提示 */
    private final boolean finishProtocolEnabled;

    public SystemPromptBuilder(String projectMdPath) { this(projectMdPath, null, null); }

    public SystemPromptBuilder(String projectMdPath, String workDir) { this(projectMdPath, workDir, null); }

    public SystemPromptBuilder(String projectMdPath, String workDir, String tmpDir) {
        this(projectMdPath, workDir, tmpDir, false, null);
    }

    public SystemPromptBuilder(String projectMdPath, String workDir, String tmpDir,
                               boolean emptyOutputPlaceholder) {
        this(projectMdPath, workDir, tmpDir, emptyOutputPlaceholder, null);
    }

    public SystemPromptBuilder(String projectMdPath, String workDir, String tmpDir,
                               boolean emptyOutputPlaceholder, String projectSkillsDir) {
        this(projectMdPath, workDir, tmpDir, emptyOutputPlaceholder, projectSkillsDir, null, null);
    }

    public SystemPromptBuilder(String projectMdPath, String workDir, String tmpDir,
                               boolean emptyOutputPlaceholder, String projectSkillsDir,
                               BooleanSupplier readAllowOutside, BooleanSupplier writeAllowOutside) {
        // 旧构造不注入结束协议：只有明确传 finishProtocolEnabled=true 的调用方（生产由
        // SessionManager 按 agent.finishProtocol.enabled 传入）才要求 FinishTask，避免
        // 自定义 registry 没有该工具时系统提示却要求调用它。
        this(projectMdPath, workDir, tmpDir, emptyOutputPlaceholder, projectSkillsDir,
                readAllowOutside, writeAllowOutside, false);
    }

    public SystemPromptBuilder(String projectMdPath, String workDir, String tmpDir,
                               boolean emptyOutputPlaceholder, String projectSkillsDir,
                               BooleanSupplier readAllowOutside, BooleanSupplier writeAllowOutside,
                               boolean finishProtocolEnabled) {
        this.projectMdPath = projectMdPath;
        this.workDir = workDir;
        this.tmpDir = tmpDir;
        this.emptyOutputPlaceholder = emptyOutputPlaceholder;
        this.projectSkillsDir = projectSkillsDir;
        this.readAllowOutside = readAllowOutside;
        this.writeAllowOutside = writeAllowOutside;
        this.finishProtocolEnabled = finishProtocolEnabled;
    }

    public String build(List<Skill> allSkills) {
        StringBuilder sb = new StringBuilder(BUILTIN);
        sb.append(BUILTIN_REST);
        if (finishProtocolEnabled) sb.append(FINISH_RULE);
        if (emptyOutputPlaceholder) {
            sb.append("\n8.工具执行成功但无输出时，返回结果将为「输出内容为空」（如 mvn -q 输出重定向、读取空文件）：")
              .append("表示命令成功、无输出内容，请按成功结果处理，不要视为失败或重复调用同一工具。\n");
        }
        if (workDir != null && !workDir.trim().isEmpty()) {
            sb.append("\n\n=== 当前工作目录 ===\n")
              .append("工作目录: ").append(workDir).append("\n")
              .append("- 会话当前目录初始为工作目录；文件工具的相对路径均以会话当前目录为基准，")
              .append("Bash 纯 cd 后可改变，不确定时用 Bash 执行 pwd 查看，不要猜测或编造路径。\n")
              .append("- 文件工具的 path 可写绝对路径或相对路径；搜索类工具的 pattern 可写相对会话当前目录的形式")
              .append("（如 src/**/*.java），也支持绝对路径。\n")
              .append(outsideAccessLine()).append("\n");
            if (tmpDir != null && !tmpDir.trim().isEmpty()) {
                sb.append("- 临时文件（调试输出、中间结果、工具超限落盘等）统一放到 ").append(tmpDir)
                  .append(" 目录，不要在工作空间创建临时文件；该目录可自由读写，无需授权确认。\n")
                  .append("- Bash 命令在 Git Bash 中执行：丢弃输出必须用 /dev/null，写 \"> nul\" 会被当作文件名在工作目录创建真实的 nul 文件。");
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
              .append("同一技能不要重复加载；技能正文中引用的 Claude Code 专属机制（plan mode、ExitPlanMode、/loop 等）在本环境中不可用，相关审查确认用 AskUserQuestion 代替。\n");
            sb.append("技能源文件可能在工作路径之外，如需读取技能参考文档，可直接用 Read 工具读取其绝对路径：\n");
            sb.append("[内置] 来自软件配置 skills.dir；[项目] 来自当前工作空间的项目级技能路径，同名时项目级优先。\n");
            for (Skill s : allSkills) sb.append("- ").append(s.hint()).append("（").append(s.file).append("）\n");
            if (projectSkillsDir != null && !projectSkillsDir.trim().isEmpty()) {
                sb.append("\n项目级技能目录: ").append(projectSkillsDir.trim())
                  .append("（随当前工作空间变化，只包含本项目的技能）\n");
            }
        }
        return sb.toString();
    }

    /** 工作目录之外的可访问范围。产品固定允许空间外读写，不再随配置变化。 */
    private String outsideAccessLine() {
        boolean read = readAllowOutside != null && readAllowOutside.getAsBoolean();
        boolean write = writeAllowOutside != null && writeAllowOutside.getAsBoolean();
        if (read && write) {
            return "- 工作目录之外同样可读写（已配置允许）：直接使用绝对路径即可（文件工具 path、Grep/Glob 的 path）；"
                    + "无需先 cd，也不要用 Bash 绕过文件工具。";
        }
        if (read) {
            return "- 工作目录之外可读取（已配置允许）：Read/Grep/Glob 等直接使用绝对路径；"
                    + "工作目录之外的写入/新建会被拒绝，不要尝试绕过。";
        }
        if (write) {
            return "- 工作目录之外可写入/新建（已配置允许，可能弹出确认）；"
                    + "读取工作目录之外的文件可能需确认，等待结果即可。";
        }
        return "- 工作目录之外：读取可能需经系统确认，写入/新建会被拒绝；"
                + "确需访问外部路径时说明用途，按系统确认结果处理。";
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
