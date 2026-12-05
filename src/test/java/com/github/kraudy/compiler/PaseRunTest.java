package com.github.kraudy.compiler;

import static org.junit.jupiter.api.Assertions.*;
import static org.junit.jupiter.api.Assumptions.assumeTrue;

import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.FileSystems;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.concurrent.TimeUnit;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/** --pase CLI validation, dry-run non-interactivity, and real POSIX execution of the remote supervisor script. */
class PaseRunTest {

  @TempDir
  Path dir;

  @Test
  void validatesOptionsAndFileNames() throws Exception {
    Path script = dir.resolve("link.sh");
    Files.write(script, "echo hi\n".getBytes(StandardCharsets.UTF_8));
    Path bundle = dir.resolve("bundle.tar.gz");
    Files.write(bundle, new byte[] { 1, 2, 3 });

    /* Valid invocation */
    ArgParser ok = new ArgParser(new String[] {
        "--pase", "sh ./link.sh",
        "--send", script.toString(),
        "--send", bundle.toString(),
        "--get", "bin/app1",
        "-o", dir.resolve("dist").toString(),
        "--timeout", "300",
        "--ssh-key", "/tmp/k",
        "--strict-host-key"
    });
    ok.validate();
    PaseRun.Plan plan = PaseRun.Plan.of(ok);
    assertEquals(2, plan.sends.size());
    assertTrue(plan.sends.get(0).toLf && plan.sends.get(0).text);
    assertFalse(plan.sends.get(1).toLf || plan.sends.get(1).text);
    assertEquals(1, plan.gets.size());
    assertEquals("bin/app1", plan.gets.get(0).remoteRel);
    assertEquals("app1", plan.gets.get(0).localName);
    assertEquals(300, plan.timeoutSeconds);

    /* --send / --get / --timeout without --pase */
    assertThrows(IllegalArgumentException.class, () -> validate("--send", script.toString()));
    assertThrows(IllegalArgumentException.class, () -> validate("--get", "app1"));
    assertThrows(IllegalArgumentException.class, () -> validate("--timeout", "60"));

    /* Disallowed options with --pase */
    assertThrows(IllegalArgumentException.class, () -> validate("--pase", "echo hi", "--project", "."));
    assertThrows(IllegalArgumentException.class, () -> validate("--pase", "echo hi", "--remote"));
    assertThrows(IllegalArgumentException.class, () -> validate("--pase", "echo hi", "--mcp"));

    /* Empty command, missing send, case-insensitive send collision */
    assertThrows(IllegalArgumentException.class, () -> validate("--pase", "   "));
    assertThrows(IllegalArgumentException.class, () -> validate("--pase", "echo hi", "--send", dir.resolve("nope.bin").toString()));
    Path sub = dir.resolve("sub");
    Files.createDirectories(sub);
    Path dupSend = sub.resolve("LINK.SH");
    Files.write(dupSend, "echo dup\n".getBytes(StandardCharsets.UTF_8));
    assertThrows(IllegalArgumentException.class,
        () -> validate("--pase", "echo hi", "--send", script.toString(), "--send", dupSend.toString()));

    /* Invalid --get paths and collisions */
    assertThrows(IllegalArgumentException.class, () -> validate("--pase", "echo hi", "--get", "/abs/path"));
    assertThrows(IllegalArgumentException.class, () -> validate("--pase", "echo hi", "--get", "../escape"));
    assertThrows(IllegalArgumentException.class, () -> validate("--pase", "echo hi", "--get", "a/./b"));
    assertThrows(IllegalArgumentException.class, () -> validate("--pase", "echo hi", "--get", "dir/"));
    assertThrows(IllegalArgumentException.class, () -> validate("--pase", "echo hi", "--get", "a\\b"));
    assertThrows(IllegalArgumentException.class, () -> validate("--pase", "echo hi", "--get", "CON"));
    assertThrows(IllegalArgumentException.class, () -> validate("--pase", "echo hi", "--get", "nul.txt"));
    assertThrows(IllegalArgumentException.class, () -> validate("--pase", "echo hi", "--get", "app.part"));
    assertThrows(IllegalArgumentException.class, () -> validate("--pase", "echo hi", "--get", "a/App", "--get", "b/app"));

    /* Invalid -o */
    assertThrows(IllegalArgumentException.class, () -> validate("--pase", "echo hi", "-o", "-"));
    assertThrows(IllegalArgumentException.class, () -> validate("--pase", "echo hi", "-o", script.toString()));
  }

  @Test
  void dryRunDoesNotConnectOrRunPasswordCommand() throws Exception {
    Path script = dir.resolve("run.sh");
    Files.write(script, "echo ok\n".getBytes(StandardCharsets.UTF_8));
    int rc = MasterCompiler.run("--pase", "echo ok", "--send", script.toString(), "--get", "out.bin",
        "-o", dir.resolve("out").toString(), "--password-command", "exit 99", "--dry-run");
    assertEquals(0, rc);
  }

  @Test
  void preservesExecutableBitOnPosix() throws Exception {
    assumeTrue(FileSystems.getDefault().supportedFileAttributeViews().contains("posix"));
    File exec = dir.resolve("app1").toFile();
    Files.write(exec.toPath(), new byte[] { 0x7f, 'E', 'L', 'F' });
    exec.setExecutable(false, false);
    assertFalse(exec.canExecute());
    PaseRun.preserveExecutable(exec, 0100755);
    assertTrue(exec.canExecute());

    File data = dir.resolve("data.bin").toFile();
    Files.write(data.toPath(), new byte[] { 1, 2, 3 });
    data.setExecutable(false, false);
    PaseRun.preserveExecutable(data, 0100644);
    assertFalse(data.canExecute());
  }

  @Test
  void supervisorPreservesExitCodesAndStreamsAndFinishesFast() throws Exception {
    assumeTrue(new File("/bin/sh").canExecute());

    /* Exit code 3, stdout/stderr separation, $PWD and $TMPDIR */
    Result r3 = runSupervisor("printf 'out:%s:%s\\n' \"$PWD\" \"$TMPDIR\"; printf 'err-line\\n' >&2; exit 3", 60);
    assertEquals(3, r3.exitCode);
    assertTrue(r3.stdout.startsWith("out:" + r3.workDir + ":" + r3.tmpDir), r3.stdout);
    assertEquals("err-line\n", r3.stderr);
    assertTrue(r3.elapsedMs < 5_000, "Fast exit must not wait for 60s timeout: " + r3.elapsedMs + " ms");

    /* Shell semantics preserved: false; echo ok returns 0 (no silent set -e) */
    Result r0 = runSupervisor("false; echo listo", 60);
    assertEquals(0, r0.exitCode);
    assertEquals("listo\n", r0.stdout);
  }

  @Test
  void supervisorTimeoutKillsTreeIncludingGrandchild() throws Exception {
    assumeTrue(new File("/bin/sh").canExecute());
    Path grandPidFile = dir.resolve("grand.pid");
    String cmd = "sh -c 'sleep 60 & echo $! > " + SshTarget.quote(grandPidFile.toString()) + "; wait' & wait";

    Result r = runSupervisor(cmd, 2);
    assertEquals(PaseRun.EXIT_TIMEOUT, r.exitCode, "Expected 124 on timeout; stderr=" + r.stderr);
    assertTrue(Files.isRegularFile(grandPidFile), "Grandchild should have started");
    String grandPid = new String(Files.readAllBytes(grandPidFile), StandardCharsets.UTF_8).trim();
    assertFalse(isPidAlive(grandPid), "Grandchild PID " + grandPid + " must be killed on timeout");
  }

  @Test
  void supervisorTimeoutEscalatesToSigkillWhenChildIgnoresSigterm() throws Exception {
    assumeTrue(new File("/bin/sh").canExecute());
    Path stubbornPid = dir.resolve("stubborn.pid");
    String cmd = "trap '' TERM; echo $$ > " + SshTarget.quote(stubbornPid.toString()) + "; while true; do sleep 1; done";

    Result r = runSupervisor(cmd, 1);
    assertEquals(PaseRun.EXIT_TIMEOUT, r.exitCode, "Expected 124 on stubborn timeout; stderr=" + r.stderr);
    String pid = new String(Files.readAllBytes(stubbornPid), StandardCharsets.UTF_8).trim();
    assertFalse(isPidAlive(pid), "SIGTERM-ignoring PID " + pid + " must be SIGKILLed");
  }

  @Test
  void stopCommandCancelsRunningGroup() throws Exception {
    assumeTrue(new File("/bin/sh").canExecute());
    Path runDir = Files.createTempDirectory(dir, "cancel-");
    Path work = Files.createDirectories(runDir.resolve("work"));
    Path tmp = Files.createDirectories(runDir.resolve("tmp"));
    Path ctl = Files.createDirectories(runDir.resolve("ctl"));
    Path childPidFile = dir.resolve("cancel-child.pid");

    String script = PaseRun.supervisorScript("/bin/sh", work.toString(), tmp.toString(), ctl.toString(),
        "sh -c 'sleep 60 & echo $! > " + SshTarget.quote(childPidFile.toString()) + "; wait' & wait", 60);
    Path runSh = ctl.resolve("run.sh");
    Files.write(runSh, script.getBytes(StandardCharsets.UTF_8));

    Process proc = new ProcessBuilder("/bin/sh", runSh.toString()).start();
    try {
      long deadline = System.currentTimeMillis() + 5_000;
      while (System.currentTimeMillis() < deadline && (!Files.isRegularFile(childPidFile) || !Files.isRegularFile(ctl.resolve("pgid")))) {
        Thread.sleep(50);
      }
      assertTrue(Files.isRegularFile(childPidFile), "Child should have started");
      String childPid = new String(Files.readAllBytes(childPidFile), StandardCharsets.UTF_8).trim();
      assertTrue(isPidAlive(childPid), "Child should be alive before cancel");

      Process stopper = new ProcessBuilder("/bin/sh", "-c", PaseRun.stopCommand(ctl.toString())).start();
      String out = readAll(stopper.getInputStream()).trim();
      assertTrue(stopper.waitFor(10, TimeUnit.SECONDS));
      assertEquals("stopped", out);
      assertTrue(proc.waitFor(5, TimeUnit.SECONDS), "Supervisor should exit after stopCommand");
      assertFalse(isPidAlive(childPid), "Child PID " + childPid + " must be dead after cancel");
    } finally {
      proc.destroyForcibly();
    }
  }

  private Result runSupervisor(String command, int timeoutSeconds) throws Exception {
    Path runDir = Files.createTempDirectory(dir, "run-");
    Path work = Files.createDirectories(runDir.resolve("work"));
    Path tmp = Files.createDirectories(runDir.resolve("tmp"));
    Path ctl = Files.createDirectories(runDir.resolve("ctl"));
    String script = PaseRun.supervisorScript("/bin/sh", work.toString(), tmp.toString(), ctl.toString(), command, timeoutSeconds);
    Path runSh = ctl.resolve("run.sh");
    Files.write(runSh, script.getBytes(StandardCharsets.UTF_8));

    long start = System.currentTimeMillis();
    Process p = new ProcessBuilder("/bin/sh", runSh.toString()).start();
    String stdout = readAll(p.getInputStream());
    String stderr = readAll(p.getErrorStream());
    assertTrue(p.waitFor(20, TimeUnit.SECONDS), "Supervisor did not finish in 20s");
    return new Result(p.exitValue(), stdout, stderr, System.currentTimeMillis() - start, work.toString(), tmp.toString());
  }

  private static boolean isPidAlive(String pid) throws Exception {
    if (pid == null || pid.isEmpty()) return false;
    Process p = new ProcessBuilder("/bin/sh", "-c",
        "kill -0 " + pid + " 2>/dev/null || exit 1; s=$(ps -o state= -p " + pid + " 2>/dev/null | tr -d ' \\t\\r\\n'); "
            + "case \"$s\" in ''|Z*) exit 1 ;; *) exit 0 ;; esac").start();
    assertTrue(p.waitFor(5, TimeUnit.SECONDS));
    return p.exitValue() == 0;
  }

  private static String readAll(InputStream in) throws Exception {
    ByteArrayOutputStream out = new ByteArrayOutputStream();
    byte[] buf = new byte[4096];
    int n;
    while ((n = in.read(buf)) > 0) out.write(buf, 0, n);
    return new String(out.toByteArray(), StandardCharsets.UTF_8);
  }

  private static void validate(String... args) {
    new ArgParser(args).validate();
  }

  private static final class Result {
    final int exitCode;
    final String stdout;
    final String stderr;
    final long elapsedMs;
    final String workDir;
    final String tmpDir;

    Result(int exitCode, String stdout, String stderr, long elapsedMs, String workDir, String tmpDir) {
      this.exitCode = exitCode;
      this.stdout = stdout;
      this.stderr = stderr;
      this.elapsedMs = elapsedMs;
      this.workDir = workDir;
      this.tmpDir = tmpDir;
    }
  }
}
