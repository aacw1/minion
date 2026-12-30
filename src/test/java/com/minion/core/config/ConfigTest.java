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
        // 空间外读写、确认开关与确认白名单已从设置契约移除，首次生成的文件不应再出现旧键。
        assertFalse(generated.contains("confirm."));
        assertFalse(generated.contains("paths.read.allowOutside"));
        assertFalse(generated.contains("paths.write.allowOutside"));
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

    /** 工具空输出占位：无该配置（含旧配置）默认 false；外部文件可覆盖为 true */
    @Test
    public void emptyOutputPlaceholder_defaultsFalseAndOverridable() throws IOException {
        Config c = Config.load(tmp.getRoot().toPath(), TEST_DEFAULTS);
        assertFalse(c.emptyOutputPlaceholder());

        Path root = tmp.getRoot().toPath();
        Config c1 = Config.load(root, TEST_DEFAULTS);
        Files.write(c1.externalFile(), "\nagent.emptyOutput.placeholder=true\n".getBytes(StandardCharsets.UTF_8),
                java.nio.file.StandardOpenOption.APPEND);
        Config c2 = Config.load(root, TEST_DEFAULTS);
        assertTrue(c2.emptyOutputPlaceholder());
    }

    /** 任务结束协议开关：旧配置无键默认 true（产品默认），外部文件显式 false 可关闭并重载保持 */
    @Test
    public void finishProtocol_defaultsTrueAndOverridable() throws IOException {
        Config c = Config.load(tmp.getRoot().toPath(), TEST_DEFAULTS);
        assertTrue(c.finishProtocolEnabled());
        Files.write(c.externalFile(), "\nagent.finishProtocol.enabled=false\n".getBytes(StandardCharsets.UTF_8),
                java.nio.file.StandardOpenOption.APPEND);
        Config c2 = Config.load(tmp.getRoot().toPath(), TEST_DEFAULTS);
        assertFalse(c2.finishProtocolEnabled());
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
        c.set("agent.emptyOutput.placeholder", "true");
        assertTrue(c.emptyOutputPlaceholder());
        Config c2 = Config.load(tmp.getRoot().toPath(), TEST_DEFAULTS);
        assertTrue(c2.emptyOutputPlaceholder());
    }
}
