package com.minion.core.config;

import org.junit.Rule;
import org.junit.Test;
import org.junit.rules.TemporaryFolder;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;

import static org.junit.Assert.*;

public class ConfigTest {

    @Rule
    public TemporaryFolder tmp = new TemporaryFolder();

    /** 测试用纯净默认值资源：本机 src/resource/config.properties 含真实配置，直接 load 会漂移 */
    private static final String TEST_DEFAULTS = "/config-test.properties";

    /** 外部文件缺失时，从 classpath 加载默认值，并生成外部文件 */
    @Test
    public void load_createsExternalFileWithDefaults() throws IOException {
        Config c = Config.load(tmp.getRoot().toPath(), TEST_DEFAULTS);
        assertEquals("./skills", c.skillsDir());
        Path external = c.externalFile();
        assertTrue(Files.exists(external));
        String generated = new String(Files.readAllBytes(external), StandardCharsets.UTF_8);
        assertTrue(generated.contains("skills.dir"));
        // 权限确认、工作区外开关与旧提示开关均已移除，首次生成的文件不得再出现旧键。
        assertFalse(generated.contains("confirm."));
        assertFalse(generated.contains("paths.read.allowOutside"));
        assertFalse(generated.contains("paths.write.allowOutside"));
        assertFalse(generated.contains("agent.emptyOutput.placeholder"));
        assertFalse(generated.contains("agent.finishProtocol.enabled"));
    }

    /** 外部文件覆盖默认值 */
    @Test
    public void load_externalOverridesDefault() throws IOException {
        Path root = tmp.getRoot().toPath();
        Config c1 = Config.load(root, TEST_DEFAULTS);
        Path ext = c1.externalFile();
        Files.write(ext, ("skills.dir=/my/skills\n")
                        .getBytes(StandardCharsets.UTF_8),
                java.nio.file.StandardOpenOption.APPEND);
        Config c2 = Config.load(root, TEST_DEFAULTS);
        assertEquals("/my/skills", c2.skillsDir());
    }

    /** 输入发送键：无键（空/旧配置）回落默认 true（Enter 发送） */
    @Test
    public void enterSends_defaultsTrueWhenKeyMissing() throws IOException {
        Config c = Config.load(tmp.getRoot().toPath(), TEST_DEFAULTS);
        assertTrue(c.enterSends());
    }

    /** 输入发送键：外部文件显式 false 覆盖默认（用户选择优先，保护旧默认用户），重载后保持 */
    @Test
    public void enterSends_explicitFalseOverridesDefault() throws IOException {
        Path root = tmp.getRoot().toPath();
        Config c1 = Config.load(root, TEST_DEFAULTS);
        Files.write(c1.externalFile(), "\ninput.enterSends=false\n".getBytes(StandardCharsets.UTF_8),
                java.nio.file.StandardOpenOption.APPEND);
        Config c2 = Config.load(root, TEST_DEFAULTS);
        assertFalse(c2.enterSends());
    }

    /** 输入发送键：外部文件显式 true 覆盖默认，重载后保持 */
    @Test
    public void enterSends_explicitTrueOverridesDefault() throws IOException {
        Path root = tmp.getRoot().toPath();
        Config c1 = Config.load(root, TEST_DEFAULTS);
        Files.write(c1.externalFile(), "\ninput.enterSends=true\n".getBytes(StandardCharsets.UTF_8),
                java.nio.file.StandardOpenOption.APPEND);
        Config c2 = Config.load(root, TEST_DEFAULTS);
        assertTrue(c2.enterSends());
    }

    /** Config.set 更新内存并写回外部文件；重载后仍保留 */
    @Test
    public void set_updatesMemoryAndPersists() throws IOException {
        Config c = Config.load(tmp.getRoot().toPath(), TEST_DEFAULTS);
        c.set("skills.dir", "/my/skills");
        assertEquals("/my/skills", c.skillsDir());
        Config c2 = Config.load(tmp.getRoot().toPath(), TEST_DEFAULTS);
        assertEquals("/my/skills", c2.skillsDir());
    }
}
