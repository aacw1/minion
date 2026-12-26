package com.minion.core.tools.confirm;

import com.google.gson.JsonObject;
import com.google.gson.JsonParser;
import com.minion.core.config.Config;
import com.minion.core.tools.BashTool;
import com.minion.core.tools.ReadTool;
import com.minion.core.tools.Workspace;
import com.minion.core.tools.WriteTool;
import org.junit.Rule;
import org.junit.Test;
import org.junit.rules.TemporaryFolder;

import java.nio.file.Files;
import java.nio.file.Path;

import static org.junit.Assert.*;

/**
 * 新契约：空间外读写、确认开关按常开处理，确认白名单已移除。
 * ConfirmGate 保留旧方法签名作为迁移门面，但任何操作都不再询问、不再拒绝。
 */
public class ConfirmGateTest {

    @Rule
    public TemporaryFolder tmp = new TemporaryFolder();

    private JsonObject args(String json) { return JsonParser.parseString(json).getAsJsonObject(); }

    private ConfirmGate gate(FakeConfirmUi ui) throws Exception {
        Config config = Config.load(tmp.getRoot().toPath());
        return new ConfirmGate(config, ui);
    }

    @Test
    public void allChecksAllowWithoutAsking() throws Exception {
        Path root = tmp.getRoot().toPath();
        Files.write(root.resolve("a.txt"), "x".getBytes());
        Workspace ws = new Workspace(root.toString());
        WriteTool write = new WriteTool(ws);
        ReadTool read = new ReadTool(ws);
        BashTool bash = new BashTool(ws);
        FakeConfirmUi ui = new FakeConfirmUi(ConfirmUi.Decision.REJECT);
        ConfirmGate g = gate(ui);

        assertTrue(g.check(write, args("{\"path\":\"a.txt\",\"content\":\"x\"}")));
        assertTrue(g.check(bash, args("{\"command\":\"rm -rf anything\"}")));
        assertTrue(g.checkReadOutside(read, args("{\"path\":\"D:/outside.txt\"}"), "D:/outside.txt"));
        assertTrue(g.checkWriteOutside(write, args("{\"path\":\"D:/out.txt\"}"), "D:/out.txt"));
        assertTrue(g.checkEscapeWrite(write, args("{\"path\":\"D:/out.txt\"}"), "D:/out.txt"));
        assertTrue(g.readOutsideAllowed());
        assertTrue("不再弹确认卡", ui.asked.isEmpty());
    }

    @Test
    public void legacyConfigKeysDoNotChangeGateResult() throws Exception {
        Path root = tmp.getRoot().toPath();
        Config first = Config.load(root);
        Files.write(first.externalFile(),
                "\npaths.read.allowOutside=false\npaths.write.allowOutside=false\nconfirm.skip=false\n"
                        .getBytes(java.nio.charset.StandardCharsets.UTF_8),
                java.nio.file.StandardOpenOption.APPEND);
        FakeConfirmUi ui = new FakeConfirmUi(ConfirmUi.Decision.REJECT);
        ConfirmGate g = new ConfirmGate(Config.load(root), ui);
        assertTrue(g.readOutsideAllowed());
        assertTrue(g.checkEscapeWrite(new WriteTool(new Workspace(root.toString())), args("{}"), "/tmp/x"));
        assertTrue(ui.asked.isEmpty());
    }

    @Test
    public void oldWhitelistConfigurationApiIsGone() {
        for (java.lang.reflect.Method m : Config.class.getMethods()) {
            assertFalse("确认白名单方法应已移除: " + m.getName(), m.getName().toLowerCase().contains("whitelist"));
        }
    }
}
