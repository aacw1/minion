package com.minion.core.tools;

import org.junit.Before;
import org.junit.Rule;
import org.junit.Test;
import org.junit.rules.TemporaryFolder;

import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;

import static org.junit.Assert.*;

/** Workspace：workDir 为初始目录，cwd 可变（纯 cd 可切到任意存在的本地目录）。 */
public class WorkspaceTest {

    @Rule
    public TemporaryFolder tmp = new TemporaryFolder();

    private String workDir;
    private Workspace ws;

    @Before
    public void setUp() {
        workDir = tmp.getRoot().getAbsolutePath();
        ws = new Workspace(workDir);
    }

    @Test
    public void initialCwdIsWorkDir() {
        assertEquals(Paths.get(workDir).toAbsolutePath().normalize(), ws.cwd());
    }

    @Test
    public void cdIntoSubdir() throws Exception {
        Files.createDirectories(Paths.get(workDir, "sub"));
        Path target = ws.cd("sub");
        assertNotNull(target);
        assertTrue(target.endsWith("sub"));
        assertEquals(target, ws.cwd());
    }

    @Test
    public void cdOutside_allowed() throws Exception {
        Path outside = tmp.newFolder("outside").toPath();
        Path target = ws.cd(outside.toString());
        assertNotNull(target);
        assertEquals(outside.toAbsolutePath().normalize(), ws.cwd());
    }

    @Test
    public void cdParent_allowed() throws Exception {
        Path sub = tmp.newFolder("child").toPath();
        Workspace w = new Workspace(sub.toString());
        Path target = w.cd("..");
        assertNotNull(target);
        assertEquals(sub.getParent().toAbsolutePath().normalize(), w.cwd());
    }

    @Test
    public void cdUnknownDirRejected() {
        assertNull(ws.cd("不存在"));
        assertEquals(Paths.get(workDir).toAbsolutePath().normalize(), ws.cwd());
    }

    @Test
    public void cdEmptyReturnsToWorkDir() throws Exception {
        Files.createDirectories(Paths.get(workDir, "sub"));
        ws.cd("sub");
        ws.cd("");
        assertEquals(Paths.get(workDir).toAbsolutePath().normalize(), ws.cwd());
    }

    @Test
    public void cdAbsoluteInsideWorkDir() throws Exception {
        Files.createDirectories(Paths.get(workDir, "sub"));
        Path target = ws.cd(Paths.get(workDir, "sub").toAbsolutePath().toString());
        assertNotNull(target);
    }

    @Test
    public void cdRelativeFromCurrentCwd() throws Exception {
        Files.createDirectories(Paths.get(workDir, "a", "b"));
        ws.cd("a");
        Path target = ws.cd("b");
        assertNotNull(target);
        assertTrue(target.endsWith("b"));
    }

    @Test
    public void restoreValidCwd() throws Exception {
        Files.createDirectories(Paths.get(workDir, "sub"));
        ws.restore(Paths.get(workDir, "sub").toAbsolutePath().toString());
        assertTrue(ws.cwd().endsWith("sub"));
    }

    @Test
    public void restoreOutsideCwdAllowed() throws Exception {
        Path outside = tmp.newFolder("restored-outside").toPath();
        ws.restore(outside.toString());
        assertEquals(outside.toAbsolutePath().normalize(), ws.cwd());
    }

    @Test
    public void restoreInvalidCwdIgnored() {
        ws.restore(Paths.get(workDir, "不存在").toAbsolutePath().toString());
        assertEquals(Paths.get(workDir).toAbsolutePath().normalize(), ws.cwd());
        ws.restore(null);
        assertEquals(Paths.get(workDir).toAbsolutePath().normalize(), ws.cwd());
    }

    @Test
    public void resetCwdReturnsToWorkDir() throws Exception {
        Files.createDirectories(Paths.get(workDir, "sub"));
        ws.cd("sub");
        ws.resetCwd();
        assertEquals(Paths.get(workDir).toAbsolutePath().normalize(), ws.cwd());
    }

    @Test
    public void setWorkDir_hotUpdatesAndResetsCwd() throws Exception {
        Files.createDirectories(Paths.get(workDir, "sub"));
        ws.cd("sub");
        Path newDir = tmp.newFolder("new-root").toPath();

        ws.setWorkDir(newDir.toString());

        assertEquals(newDir.toAbsolutePath().normalize(), ws.cwd());
        assertEquals(newDir.toString(), ws.workDir());
        assertNotNull(ws.cd(".."));
    }

    @Test
    public void setWorkDir_ignoresBlank() {
        ws.setWorkDir("  ");
        assertEquals(Paths.get(workDir).toAbsolutePath().normalize(), ws.cwd());
    }

    @Test
    public void resolve_relativeAndAbsolute() throws Exception {
        Path sub = tmp.newFolder("resolve-sub").toPath();
        Workspace w = new Workspace(sub.toString());
        assertEquals(sub.resolve("a.txt").toAbsolutePath().normalize(), w.resolve("a.txt"));
        Path outside = tmp.newFolder("resolve-outside").toPath().resolve("b.txt");
        assertEquals(outside.toAbsolutePath().normalize(), w.resolve(outside.toString()));
    }
}
