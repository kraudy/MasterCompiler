package com.github.kraudy.compiler;

import static org.junit.jupiter.api.Assertions.*;

import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.regex.Pattern;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/** SSH proxy project upload selection, process-use checks, and remote start-up pruning rules. No IBM i. */
public class SshProxyTest {

  @Test
  void test_Ignored_Project_Files_Are_Uploaded(@TempDir Path dir) throws Exception {
    Path repo = Files.createDirectories(dir.resolve("repo"));
    git(repo, "init", "-q");
    Files.write(repo.resolve("README.md"), "readme\n".getBytes(StandardCharsets.UTF_8));
    git(repo, "add", "README.md");
    Path exclude = repo.resolve(".git/info/exclude");
    Files.createDirectories(exclude.getParent());
    Files.write(exclude, "work/\n".getBytes(StandardCharsets.UTF_8));

    Path project = Files.createDirectories(repo.resolve("work/task6"));
    Files.write(project.resolve("build.yaml"), "targets: {}\n".getBytes(StandardCharsets.UTF_8));
    Path source = Files.createDirectories(project.resolve("qsrpglesrc"));
    Files.write(source.resolve("A.rpgle"), "**free\n".getBytes(StandardCharsets.UTF_8));

    Set<String> files = canonical(SshMcpProxy.projectFiles(project.toFile()));
    assertTrue(files.contains(project.resolve("build.yaml").toFile().getCanonicalPath()),
        "the enclosing repo ignores the project: its files must be uploaded");
    assertTrue(files.contains(source.resolve("A.rpgle").toFile().getCanonicalPath()),
        "the enclosing repo ignores the project: its files must be uploaded");
  }

  @Test
  void test_Untracked_File_In_A_Git_Project_Is_Uploaded(@TempDir Path dir) throws Exception {
    Path repo = Files.createDirectories(dir.resolve("repo"));
    git(repo, "init", "-q");
    Files.write(repo.resolve("README.md"), "readme\n".getBytes(StandardCharsets.UTF_8));
    git(repo, "add", "README.md");

    Path project = Files.createDirectories(repo.resolve("project"));
    Files.write(project.resolve("build.yaml"), "targets: {}\n".getBytes(StandardCharsets.UTF_8));
    Path source = Files.createDirectories(project.resolve("src"));
    Files.write(source.resolve("B.rpgle"), "**free\n".getBytes(StandardCharsets.UTF_8));

    Set<String> files = canonical(SshMcpProxy.projectFiles(project.toFile()));
    assertTrue(files.contains(project.resolve("build.yaml").toFile().getCanonicalPath()),
        "an untracked file that git does not ignore is uploaded");
    assertTrue(files.contains(source.resolve("B.rpgle").toFile().getCanonicalPath()),
        "an untracked file that git does not ignore is uploaded");
  }

  @Test
  void aRemotePathStaysWhileAnMcRunsFromItOrNobodyKnows() {
    String ps = "/QOpenSys/usr/bin/sh -c ps\n"
        + "java -jar /home/ME/mc/.mc/MasterCompiler-abc.jar --mcp --project /home/ME/mc/shop\n"
        + "vi /home/ME/mc/other/notes.txt\n";
    assertEquals(SshMcpProxy.Use.RUNNING, SshMcpProxy.use(ps, "/home/ME/mc/.mc/MasterCompiler-abc.jar"));
    assertEquals(SshMcpProxy.Use.RUNNING, SshMcpProxy.use(ps, "/home/ME/mc/shop"));
    assertEquals(SshMcpProxy.Use.FREE, SshMcpProxy.use(ps, "/home/ME/mc/sh"), "a prefix of another name is not that path");
    assertEquals(SshMcpProxy.Use.FREE, SshMcpProxy.use(ps, "/home/ME/mc/other"), "no java -jar there");
    assertNotNull(SshMcpProxy.Use.UNKNOWN.why, "not knowing keeps the path, and says why");
    assertNull(SshMcpProxy.Use.FREE.why);
  }

  @Test
  void startUpPrunesOnlyOtherJarsNobodyUsesAndStaleParts() {
    long now = System.currentTimeMillis() / 1000;
    long[] old = { 1, now - SshMcpProxy.UNUSED_JAR_SECONDS - 5 };
    long[] recent = { 1, now - 10 };

    SshMcpProxy.PruneWhen part = rule("MasterCompiler-abc.jar.part");
    assertTrue(part.test("/x", new long[] { 1, now - SshMcpProxy.STALE_PART_SECONDS - 5 }, null), "a cut upload's piece");
    assertFalse(part.test("/x", recent, null), "an upload still running keeps its piece");

    String jar = "/home/ME/mc/.mc/MasterCompiler-0123abcd.jar";
    SshMcpProxy.PruneWhen other = rule("MasterCompiler-0123abcd.jar");
    assertTrue(other.test(jar, old, "sshd: ME\n"), "not taken for a day and no MC runs from it");
    assertFalse(other.test(jar, recent, "sshd: ME\n"), "taken lately (claim touches it): a client may be about to start it");
    assertFalse(other.test(jar, old, "java -jar " + jar + " --mcp\n"), "an MC runs from it");
    assertFalse(other.test(jar, old, null), "ps could not be listed: kept");
    assertNull(rule("notes.txt"), "anything else stays");
  }

  @Test
  void tarWriterFinishStreamMatchesFinishBytesAndSize(@TempDir Path dir) throws Exception {
    Path file = dir.resolve("hello.rpgle");
    Files.write(file, "**free\nreturn;\n".getBytes(StandardCharsets.UTF_8));
    TarWriter tar = new TarWriter(0600);
    tar.add("src/hello.rpgle", file.toFile());
    long expectedSize = tar.size();  // valid even before finishStream()
    java.io.ByteArrayOutputStream streamed = new java.io.ByteArrayOutputStream();
    try (java.io.InputStream in = tar.finishStream()) {
      byte[] buf = new byte[1024];
      int n;
      while ((n = in.read(buf)) > 0) streamed.write(buf, 0, n);
    }
    byte[] bytes = tar.finish();
    assertEquals(expectedSize, tar.size());
    assertEquals(tar.size(), bytes.length);
    assertArrayEquals(bytes, streamed.toByteArray());
    assertThrows(IllegalStateException.class, () -> tar.add("src/late.rpgle", file.toFile()));
  }

  private static SshMcpProxy.PruneWhen rule(String name) {
    for (Map.Entry<Pattern, SshMcpProxy.Prune> r : SshMcpProxy.PRUNED.entrySet()) {
      if (r.getKey().matcher(name).matches()) return r.getValue().when;
    }
    return null;
  }

  private static Set<String> canonical(Set<String> files) throws Exception {
    Set<String> paths = new LinkedHashSet<String>();
    for (String file : files) paths.add(new java.io.File(file).getCanonicalPath());
    return paths;
  }

  private static void git(Path dir, String... args) throws Exception {
    List<String> command = new ArrayList<String>();
    command.add("git");
    for (String arg : args) command.add(arg);
    Process process = new ProcessBuilder(command).directory(dir.toFile()).redirectErrorStream(true).start();
    StringBuilder output = new StringBuilder();
    byte[] buffer = new byte[1024];
    int read;
    while ((read = process.getInputStream().read(buffer)) > 0) output.append(new String(buffer, 0, read, StandardCharsets.UTF_8));
    assertEquals(0, process.waitFor(), "git " + String.join(" ", args) + " in " + dir + ":\n" + output);
  }
}
