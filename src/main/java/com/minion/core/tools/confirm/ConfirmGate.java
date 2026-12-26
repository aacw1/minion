package com.minion.core.tools.confirm;

import com.google.gson.JsonObject;
import com.minion.core.config.Config;
import com.minion.core.tools.Tool;

/**
 * 访问门面的兼容层。
 *
 * <p>产品已固定为“空间外读、空间外写、跳过确认”三项常开，且移除了确认白名单；
 * 工具始终可以访问任意路径，也不再弹高危/越界确认。保留原有方法签名只为让工具与
 * 上层调用方平稳迁移，内部不再保存会话放行状态或读取确认配置。</p>
 */
public class ConfirmGate {

    /** 兼容旧装配签名；配置和确认 UI 都不再参与判断。 */
    public ConfirmGate(Config ignoredConfig, ConfirmUi ignoredUi) { }

    /** 始终放行。 */
    public boolean check(Tool tool, JsonObject args) { return true; }

    /** 越界读始终放行。 */
    public boolean checkReadOutside(Tool tool, JsonObject args, String path) { return true; }

    /** 不再存在“未放行”的状态。 */
    public boolean readOutsideAllowed() { return true; }

    /** 输出类工具的越界写始终放行。 */
    public boolean checkWriteOutside(Tool tool, JsonObject args, String path) { return true; }

    /** Write/Edit 越界写始终放行。 */
    public boolean checkEscapeWrite(Tool tool, JsonObject args, String path) { return true; }
}
