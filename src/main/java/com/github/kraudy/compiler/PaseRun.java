package com.github.kraudy.compiler;

import java.io.ByteArrayInputStream;
import java.io.File;
import java.io.FilterOutputStream;
import java.io.IOException;
import java.io.OutputStream;
import java.io.PrintStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.security.SecureRandom;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.atomic.AtomicBoolean;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import com.jcraft.jsch.ChannelExec;
import com.jcraft.jsch.SftpATTRS;

/*
 * --pase <cmd> [--send <file>...] [--get <relpath>...] [-o <dir>] [--timeout <sec>]:
 * Run a PASE shell command on the IBM i over SSH in an exclusive private workspace (no project, spec or remote Java
 * needed). Streams stdout/stderr live as raw bytes, enforces the timeout on the IBM i itself in an isolated process
 * group when available, downloads --get outputs atomically on exit 0, and cleans up the workspace once stopped.
 */
final class PaseRun {
  private static final Logger logger = LoggerFactory.getLogger(PaseRun.class);
  static final int DEFAULT_TIMEOUT_SECONDS = 900;
  static final int EXIT_TIMEOUT = 124;
  static final String PASE_SHELL = QshOutput.PASE_SHELL;
  private static final Set<String> WINDOWS_RESERVED = new HashSet<String>(Arrays.asList(
      "CON", "PRN", "AUX", "NUL",
      "COM1", "COM2", "COM3", "COM4", "COM5", "COM6", "COM7", "COM8", "COM9",
      "LPT1", "LPT2", "LPT3", "LPT4", "LPT5", "LPT6", "LPT7", "LPT8", "LPT9"));

  private PaseRun() {}

  static final class Send {
    final File local;
    final String remoteName;
    final boolean text;
    final boolean toLf;

    Send(File local, String remoteName, boolean text, boolean toLf) {
      this.local = local;
      this.remoteName = remoteName;
      this.text = text;
      this.toLf = toLf;
    }
  }

  static final class Get {
    final String remoteRel;
    final String localName;

    Get(String remoteRel, String localName) {
      this.remoteRel = remoteRel;
      this.localName = localName;
    }
  }

  static final class Plan {
    final String command;
    final List<Send> sends;
    final List<Get> gets;
    final File outputDir;
    final int timeoutSeconds;

    Plan(String command, List<Send> sends, List<Get> gets, File outputDir, int timeoutSeconds) {
      this.command = command;
      this.sends = Collections.unmodifiableList(sends);
      this.gets = Collections.unmodifiableList(gets);
      this.outputDir = outputDir;
      this.timeoutSeconds = timeoutSeconds;
    }

    static Plan of(ArgParser parser) {
      String command = parser.getPase();
      if (command == null || command.trim().isEmpty()) {
        throw new IllegalArgumentException("--pase needs a non-empty PASE command");
      }
      if (command.indexOf('\0') >= 0) {
        throw new IllegalArgumentException("--pase command cannot contain a NUL byte");
      }
      int timeout = parser.getTimeout() >= 0 ? parser.getTimeout() : DEFAULT_TIMEOUT_SECONDS;

      List<Send> sends = new ArrayList<Send>();
      Map<String, String> sendNames = new HashMap<String, String>();
      for (String raw : parser.getSends()) {
        if (raw == null || raw.trim().isEmpty() || raw.indexOf('\0') >= 0) {
          throw new IllegalArgumentException("--send needs a local file path");
        }
        File file = new File(raw);
        if (!file.isFile()) {
          throw new IllegalArgumentException("--send file does not exist or is not a regular file: " + raw);
        }
        if (!file.canRead()) {
          throw new IllegalArgumentException("--send file cannot be read: " + raw);
        }
        if (file.length() > FileUpload.MAX_BYTES) {
          throw new IllegalArgumentException("--send file is larger than 512 MB: " + raw);
        }
        String name = file.getName();
        checkFileName(name, "--send");
        String lower = name.toLowerCase(Locale.ROOT);
        String prev = sendNames.put(lower, raw);
        if (prev != null) {
          throw new IllegalArgumentException("--send files collide in the workspace (case-insensitive IFS): " + prev + " and " + raw);
        }
        sends.add(new Send(file, name, FileUpload.isText(name), FileUpload.toLf(name, null)));
      }

      List<Get> gets = new ArrayList<Get>();
      Map<String, String> getNames = new HashMap<String, String>();
      for (String raw : parser.getGets()) {
        String rel = normalizeRelativePath(raw);
        String name = rel.contains("/") ? rel.substring(rel.lastIndexOf('/') + 1) : rel;
        checkFileName(name, "--get");
        String lower = name.toLowerCase(Locale.ROOT);
        String prev = getNames.put(lower, raw);
        if (prev != null) {
          throw new IllegalArgumentException("--get files collide in the output folder: " + prev + " and " + raw);
        }
        gets.add(new Get(rel, name));
      }

      File outputDir = new File(parser.getOutputFile() != null ? parser.getOutputFile() : ".");
      if (parser.getOutputFile() != null) {
        if (Stdio.dash(parser.getOutputFile())) {
          throw new IllegalArgumentException("--pase does not support -o - (stdout carries the remote command output)");
        }
        if (outputDir.exists() && !outputDir.isDirectory()) {
          throw new IllegalArgumentException("-o must be a folder for --pase --get: " + parser.getOutputFile());
        }
      }
      return new Plan(command, sends, gets, outputDir, timeout);
    }
  }

  /* Validate a workspace-relative --get path: no absolute path, no backslash, no . or .. segments */
  static String normalizeRelativePath(String raw) {
    if (raw == null || raw.trim().isEmpty()) {
      throw new IllegalArgumentException("--get needs a workspace-relative file path, e.g. app1 or bin/app1");
    }
    String rel = raw.trim();
    if (rel.indexOf('\0') >= 0 || rel.contains("\n") || rel.contains("\r")) {
      throw new IllegalArgumentException("--get path contains an invalid character: " + raw);
    }
    if (rel.startsWith("/") || rel.endsWith("/") || rel.contains("\\") || rel.contains("//")) {
      throw new IllegalArgumentException("--get must be a relative POSIX file path inside the workspace: " + raw);
    }
    for (String part : rel.split("/")) {
      if (part.isEmpty() || part.equals(".") || part.equals("..")) {
        throw new IllegalArgumentException("--get cannot contain '.' or '..': " + raw);
      }
    }
    return rel;
  }

  /* Safe across POSIX, IFS (/home) and Windows: no separators, reserved names, trailing dots/spaces, or MC temp suffixes */
  static void checkFileName(String name, String where) {
    if (name == null || name.isEmpty() || name.equals(".") || name.equals("..")
        || name.contains("/") || name.contains("\\") || name.endsWith(" ") || name.endsWith(".")) {
      throw new IllegalArgumentException(where + ": invalid file name '" + name + "'");
    }
    for (int i = 0; i < name.length(); i++) {
      char c = name.charAt(i);
      if (c < 0x20 || c == ':' || c == '*' || c == '?' || c == '"' || c == '<' || c == '>' || c == '|') {
        throw new IllegalArgumentException(where + ": file name '" + name + "' contains an unsupported character");
      }
    }
    String lower = name.toLowerCase(Locale.ROOT);
    if (lower.endsWith(".part") || lower.endsWith(".old")) {
      throw new IllegalArgumentException(where + ": file name '" + name + "' uses a suffix reserved for MC transfers (.part, .old)");
    }
    int dot = name.indexOf('.');
    String stem = (dot < 0 ? name : name.substring(0, dot)).toUpperCase(Locale.ROOT);
    if (WINDOWS_RESERVED.contains(stem)) {
      throw new IllegalArgumentException(where + ": file name '" + name + "' is reserved on Windows");
    }
  }

  /* Dry run: describe the plan without connecting, prompting or running --password-command */
  static String dryRun(ArgParser parser) {
    Plan plan = Plan.of(parser);
    StringBuilder out = new StringBuilder();
    out.append("Dry run (--pase): nothing was uploaded or run.\n");
    out.append("  command : ").append(plan.command).append('\n');
    out.append("  timeout : ").append(plan.timeoutSeconds == 0 ? "none (0 s)" : plan.timeoutSeconds + " s (enforced on IBM i)").append('\n');
    if (!plan.sends.isEmpty()) {
      out.append("  send    :\n");
      for (Send s : plan.sends) {
        out.append("    ").append(s.local.getPath()).append(" -> $PWD/").append(s.remoteName)
            .append(s.toLf ? " (LF, UTF-8)" : s.text ? " (UTF-8)" : " (binary)").append('\n');
      }
    }
    if (!plan.gets.isEmpty()) {
      out.append("  get     :\n");
      for (Get g : plan.gets) {
        out.append("    $PWD/").append(g.remoteRel).append(" -> ").append(new File(plan.outputDir, g.localName).getPath()).append('\n');
      }
    }
    return out.toString();
  }

  /* Run --pase end to end: returns remote exit code, 124 on timeout, 1 on MC/transfer/cleanup failure */
  static int run(ArgParser parser) throws Exception {
    Plan plan = Plan.of(parser);
    /* Remote stdout owns fd 1 (raw bytes); MC logs and diagnostics go to stderr */
    PrintStream realStdout = Stdio.takeStdout();

    Code4iConfig code4i = MasterCompiler.code4i(parser);
    SshTarget.Key key = SshTarget.Key.of(parser, code4i);
    key.validateExplicit();
    SignOnGuard.Target target = MasterCompiler.sshSignOnTarget(parser, new File("."), code4i, key);
    if (target == null) {
      throw new IllegalArgumentException("--pase runs a PASE command on the IBM i over SSH from another machine");
    }
    SshTarget.Port port = SshTarget.Port.of(parser, code4i);

    SshTarget ssh;
    try {
      ssh = SignOnGuard.signOn(target, () -> SshTarget.connect(target.host, port.number, target.user, target.password, key));
    } catch (SignOnGuard.Blocked blocked) {
      logger.error(blocked.getMessage());
      return 1;
    }
    ssh.warnIfPassword();

    final AtomicBoolean finalized = new AtomicBoolean(false);
    final SshTarget session = ssh;
    final String[] runPaths = new String[4]; // [0]=realBase, [1]=realRunDir, [2]=ctlDir, [3]=workDir
    final ChannelExec[] activeChannel = new ChannelExec[1];
    final AtomicBoolean remoteCompleted = new AtomicBoolean(false);

    Thread shutdownHook = new Thread(() -> {
      if (runPaths[1] != null) {
        cleanup(session, runPaths[0], runPaths[1], runPaths[2], activeChannel[0], false, finalized);
      }
      session.close();
    }, "mc-pase-cleanup");

    try {
      /* 1. Reserve exclusive private workspace: <home>/mc/pase/run-<32hex>/{work,tmp,ctl} */
      String home = ssh.exec("echo $HOME").trim();
      if (!home.startsWith("/")) throw new IllegalStateException("Remote $HOME is not an absolute path: " + home);
      home = home.replaceAll("/+$", "");
      String mcDir = home + "/mc";
      String paseBase = mcDir + "/pase";
      ssh.exec("umask 077 && mkdir -p " + SshTarget.quote(paseBase) + " && chmod 700 "
          + SshTarget.quote(mcDir) + " " + SshTarget.quote(paseBase));
      String realBase = ssh.realPath(paseBase);
      if (realBase == null || !realBase.startsWith("/")) {
        throw new IllegalStateException("Could not resolve remote workspace parent: " + paseBase);
      }
      String runDir = reserveWorkspace(ssh, realBase);
      String realRunDir = ssh.realPath(runDir);
      if (realRunDir == null || !FileUpload.within(realRunDir, realBase) || realRunDir.equals(realBase)) {
        throw new IllegalStateException("Refused: created workspace resolved outside " + realBase + ": " + realRunDir);
      }
      String workDir = realRunDir + "/work";
      String tmpDir = realRunDir + "/tmp";
      String ctlDir = realRunDir + "/ctl";
      runPaths[0] = realBase;
      runPaths[1] = realRunDir;
      runPaths[2] = ctlDir;
      runPaths[3] = workDir;
      Runtime.getRuntime().addShutdownHook(shutdownHook);

      /* 2. Upload --send files (LF normalization for PASE scripts, UTF-8 tag for text, raw bytes for binaries) */
      List<String> textPaths = new ArrayList<String>();
      for (Send s : plan.sends) {
        String remote = workDir + "/" + s.remoteName;
        uploadSend(ssh, s, remote);
        if (s.text) textPaths.add(remote);
      }
      if (!textPaths.isEmpty()) ssh.setUtf8(textPaths);

      /* 3. Upload supervisor script into ctl/run.sh and execute via ChannelExec (no PTY, EOF stdin, live raw streams) */
      String script = supervisorScript(PASE_SHELL, workDir, tmpDir, ctlDir, plan.command, plan.timeoutSeconds);
      String remoteScript = ctlDir + "/run.sh";
      ssh.upload(script.getBytes(StandardCharsets.UTF_8), remoteScript);
      ssh.setUtf8(Collections.singletonList(remoteScript));

      ChannelExec channel = ssh.start(PASE_SHELL + " " + SshTarget.quote(remoteScript));
      activeChannel[0] = channel;
      channel.setPty(false);
      channel.setInputStream(new ByteArrayInputStream(new byte[0]));
      channel.setOutputStream(nonClosing(realStdout), true);
      channel.setErrStream(nonClosing(System.err), true);
      channel.connect(30_000);

      while (!channel.isClosed()) {
        if (!ssh.isConnected()) break;
        Thread.sleep(50);
      }
      int status = channel.isClosed() ? channel.getExitStatus() : -1;
      channel.disconnect();
      realStdout.flush();
      System.err.flush();
      if (status < 0) {
        logger.error("Remote PASE command ended without an exit status (connection lost or interrupted)");
        return 1;
      }
      remoteCompleted.set(true);

      /* 4. Collect --get outputs only when the command exited 0 */
      if (status == 0 && !plan.gets.isEmpty()) {
        String realWorkDir = ssh.realPath(workDir);
        Map<Get, String> verified = new HashMap<Get, String>();
        for (Get g : plan.gets) {
          String remote = workDir + "/" + g.remoteRel;
          SftpATTRS attrs = ssh.stat(remote);
          if (attrs == null || attrs.isDir()) {
            logger.error("--get file not found (or is a directory) in workspace: {}", g.remoteRel);
            return 1;
          }
          if (attrs.getSize() > FileDownload.MAX_BYTES) {
            logger.error("--get file exceeds 512 MB limit: {} ({} bytes)", g.remoteRel, attrs.getSize());
            return 1;
          }
          String real = ssh.realPath(remote);
          if (real == null || !FileUpload.within(real, realWorkDir)) {
            logger.error("--get path resolves outside the workspace (refused): {} -> {}", g.remoteRel, real);
            return 1;
          }
          verified.put(g, real);
        }
        if (!plan.outputDir.isDirectory() && !plan.outputDir.mkdirs()) {
          logger.error("Cannot create output directory: {}", plan.outputDir.getPath());
          return 1;
        }
        for (Get g : plan.gets) {
          File dest = new File(plan.outputDir, g.localName);
          SftpATTRS attrs = ssh.download(verified.get(g), dest);
          preserveExecutable(dest, attrs.getPermissions());
        }
      }

      /* 5. Clean up workspace; if cleanup fails after exit 0, report failure */
      boolean cleaned = cleanup(ssh, realBase, realRunDir, ctlDir, null, true, finalized);
      if (status == 0 && !cleaned) return 1;
      return status;
    } finally {
      try {
        Runtime.getRuntime().removeShutdownHook(shutdownHook);
      } catch (IllegalStateException shuttingDown) { /* already shutting down */ }
      if (runPaths[1] != null && !finalized.get()) {
        cleanup(ssh, runPaths[0], runPaths[1], runPaths[2], activeChannel[0], remoteCompleted.get(), finalized);
      }
      ssh.close();
    }
  }

  /* Reserve <base>/run-<32hex> atomically with umask 077 and chmod 700 (never reuses an existing directory) */
  private static String reserveWorkspace(SshTarget ssh, String realBase) throws Exception {
    SecureRandom rng = new SecureRandom();
    for (int attempt = 0; attempt < 3; attempt++) {
      byte[] bytes = new byte[16];
      rng.nextBytes(bytes);
      StringBuilder hex = new StringBuilder("run-");
      for (byte b : bytes) hex.append(String.format("%02x", b));
      String runDir = realBase + "/" + hex;
      String cmd = "umask 077 && mkdir -- " + SshTarget.quote(runDir)
          + " && mkdir -- " + SshTarget.quote(runDir + "/work") + " " + SshTarget.quote(runDir + "/tmp")
          + " " + SshTarget.quote(runDir + "/ctl")
          + " && chmod 700 -- " + SshTarget.quote(runDir) + " " + SshTarget.quote(runDir + "/work")
          + " " + SshTarget.quote(runDir + "/tmp") + " " + SshTarget.quote(runDir + "/ctl");
      try {
        ssh.exec(cmd);
        return runDir;
      } catch (Exception e) {
        if (attempt == 2) throw e;
      }
    }
    throw new IllegalStateException("Could not create exclusive remote workspace under " + realBase);
  }

  /* Reuse FileUpload's LF normalization and SshTarget's watched .part upload */
  private static void uploadSend(SshTarget ssh, Send send, String remote) throws Exception {
    File toSend = send.local;
    try {
      if (send.toLf && FileUpload.crlf(send.local) > 0) {
        toSend = Files.createTempFile("mc-pase-", ".lf").toFile();
        FileUpload.lf(send.local, toSend);
      }
      ssh.upload(toSend, remote);
    } finally {
      if (toSend != send.local) Files.deleteIfExists(toSend.toPath());
    }
  }

  /* Preserve owner/all execute bit on POSIX when the remote file is executable */
  static void preserveExecutable(File local, int remoteMode) {
    if ((remoteMode & 0100) != 0) {
      local.setExecutable(true, (remoteMode & 0011) == 0);
    }
  }

  /*
   * Build the POSIX supervisor script run on the IBM i (also unit-tested directly on Linux with /bin/sh):
   *  - sets PATH (PASE packages first) and TMPDIR inside the private run folder
   *  - isolates the command in its own session/PGID via python3/perl setsid() (race-free pgid file), else setsid,
   *    else set -m verified against the supervisor's PGID (never signals an unisolated PGID!)
   *  - enforces timeoutSeconds remotely (TERM -> 5s grace -> KILL to the whole process group) and exits 124
   *  - kills its own watchdog immediately when the command finishes so the SSH channel closes right away
   */
  static String supervisorScript(String shellBin, String workDir, String tmpDir, String ctlDir, String command, int timeoutSeconds) {
    String qShell = SshTarget.quote(shellBin);
    String qWork = SshTarget.quote(workDir);
    String qTmp = SshTarget.quote(tmpDir);
    String qCtl = SshTarget.quote(ctlDir);
    String qCmd = SshTarget.quote(command);
    return "PATH=/QOpenSys/pkgs/bin:/QOpenSys/usr/bin:$PATH\n"
        + "export PATH\n"
        + "TMPDIR=" + qTmp + "\n"
        + "export TMPDIR\n"
        + "cd " + qWork + " || exit 1\n"
        + "ctl=" + qCtl + "\n"
        + "sup_pgid=$(ps -o pgid= -p $$ 2>/dev/null | tr -d ' \\t\\r\\n')\n"
        + "used_setsid=0\n"
        + "if command -v python3 >/dev/null 2>&1; then\n"
        + "  python3 -c 'import os,sys\n"
        + "os.setsid()\n"
        + "with open(sys.argv[1], \"w\") as f: f.write(str(os.getpid()) + \"\\n\")\n"
        + "os.execv(sys.argv[2], sys.argv[2:])' \"$ctl/pgid\" " + qShell + " -c " + qCmd + " </dev/null &\n"
        + "  cpid=$!\n"
        + "  used_setsid=1\n"
        + "elif command -v perl >/dev/null 2>&1; then\n"
        + "  perl -e 'use POSIX qw(setsid); setsid() or die; my $f=shift; open(my $fh,\">\",$f) or die; print $fh \"$$\\n\"; close($fh); exec @ARGV or die' \"$ctl/pgid\" " + qShell + " -c " + qCmd + " </dev/null &\n"
        + "  cpid=$!\n"
        + "  used_setsid=1\n"
        + "elif command -v setsid >/dev/null 2>&1; then\n"
        + "  setsid " + qShell + " -c " + qCmd + " </dev/null &\n"
        + "  cpid=$!\n"
        + "  used_setsid=1\n"
        + "else\n"
        + "  set -m 2>/dev/null\n"
        + "  " + qShell + " -c " + qCmd + " </dev/null &\n"
        + "  cpid=$!\n"
        + "fi\n"
        + "printf '%s\\n' \"$cpid\" > \"$ctl/pid\"\n"
        + "if [ \"$used_setsid\" = \"1\" ]; then\n"
        + "  i=0\n"
        + "  while [ ! -s \"$ctl/pgid\" ] && kill -0 \"$cpid\" 2>/dev/null && [ \"$i\" -lt 20 ]; do\n"
        + "    sleep 0.05 2>/dev/null || sleep 1\n"
        + "    i=$((i + 1))\n"
        + "  done\n"
        + "fi\n"
        + "cpgid=''\n"
        + "if [ -s \"$ctl/pgid\" ]; then\n"
        + "  cpgid=$(cat \"$ctl/pgid\" 2>/dev/null | tr -d ' \\t\\r\\n')\n"
        + "else\n"
        + "  cand=$(ps -o pgid= -p \"$cpid\" 2>/dev/null | tr -d ' \\t\\r\\n')\n"
        + "  if [ -n \"$cand\" ] && [ -n \"$sup_pgid\" ] && [ \"$cand\" != \"$sup_pgid\" ]; then\n"
        + "    cpgid=\"$cand\"\n"
        + "    printf '%s\\n' \"$cpgid\" > \"$ctl/pgid\"\n"
        + "  fi\n"
        + "fi\n"
        + "pg_alive() {\n"
        + "  kill -0 -\"$1\" 2>/dev/null || return 1\n"
        + "  out=$(ps -eo pgid=,state= 2>/dev/null) || return 0\n"
        + "  printf '%s\\n' \"$out\" | {\n"
        + "    while read g s; do\n"
        + "      if [ \"$g\" = \"$1\" ]; then\n"
        + "        case \"$s\" in Z*) ;; *) exit 0 ;; esac\n"
        + "      fi\n"
        + "    done\n"
        + "    exit 1\n"
        + "  }\n"
        + "}\n"
        + "pid_alive() {\n"
        + "  kill -0 \"$1\" 2>/dev/null || return 1\n"
        + "  s=$(ps -o state= -p \"$1\" 2>/dev/null | tr -d ' \\t\\r\\n') || return 0\n"
        + "  case \"$s\" in ''|Z*) return 1 ;; *) return 0 ;; esac\n"
        + "}\n"
        + "wpid=''\n"
        + "if [ " + timeoutSeconds + " -gt 0 ]; then\n"
        + "  (\n"
        + "    sleep " + timeoutSeconds + " &\n"
        + "    spid=$!\n"
        + "    trap 'kill \"$spid\" 2>/dev/null; exit 0' TERM INT\n"
        + "    wait \"$spid\" 2>/dev/null\n"
        + "    alive=0\n"
        + "    if [ -n \"$cpgid\" ]; then\n"
        + "      pg_alive \"$cpgid\" && alive=1\n"
        + "    else\n"
        + "      pid_alive \"$cpid\" && alive=1\n"
        + "    fi\n"
        + "    if [ \"$alive\" = \"1\" ]; then\n"
        + "      echo 1 > \"$ctl/timedout\"\n"
        + "      if [ -n \"$cpgid\" ]; then\n"
        + "        kill -TERM -\"$cpgid\" 2>/dev/null\n"
        + "      else\n"
        + "        kill -TERM \"$cpid\" 2>/dev/null\n"
        + "      fi\n"
        + "      i=0\n"
        + "      while [ \"$i\" -lt 5 ]; do\n"
        + "        if [ -n \"$cpgid\" ]; then\n"
        + "          pg_alive \"$cpgid\" || break\n"
        + "        else\n"
        + "          pid_alive \"$cpid\" || break\n"
        + "        fi\n"
        + "        sleep 1\n"
        + "        i=$((i + 1))\n"
        + "      done\n"
        + "      if [ -n \"$cpgid\" ]; then\n"
        + "        kill -KILL -\"$cpgid\" 2>/dev/null\n"
        + "      else\n"
        + "        kill -KILL \"$cpid\" 2>/dev/null\n"
        + "      fi\n"
        + "    fi\n"
        + "  ) </dev/null >/dev/null 2>&1 &\n"
        + "  wpid=$!\n"
        + "fi\n"
        + "wait \"$cpid\"\n"
        + "rc=$?\n"
        + "if [ -n \"$wpid\" ]; then\n"
        + "  kill -TERM \"$wpid\" 2>/dev/null\n"
        + "  wait \"$wpid\" 2>/dev/null\n"
        + "fi\n"
        + "if [ -f \"$ctl/timedout\" ]; then\n"
        + "  echo 124 > \"$ctl/done\"\n"
        + "  exit 124\n"
        + "fi\n"
        + "echo \"$rc\" > \"$ctl/done\"\n"
        + "exit \"$rc\"\n";
  }

  /*
   * Stop the remote process group if still running (fast, within CI's cancel grace window) and report "stopped" or
   * "running". Never deletes the workspace while a process may still be using it.
   */
  static String stopCommand(String ctlDir) {
    String qCtl = SshTarget.quote(ctlDir);
    return "ctl=" + qCtl + "; "
        + "pg_alive() { kill -0 -\"$1\" 2>/dev/null || return 1; out=$(ps -eo pgid=,state= 2>/dev/null) || return 0; "
        + "printf '%s\\n' \"$out\" | { while read g s; do if [ \"$g\" = \"$1\" ]; then case \"$s\" in Z*) ;; *) exit 0 ;; esac; fi; done; exit 1; }; }; "
        + "pid_alive() { kill -0 \"$1\" 2>/dev/null || return 1; s=$(ps -o state= -p \"$1\" 2>/dev/null | tr -d ' \\t\\r\\n') || return 0; "
        + "case \"$s\" in ''|Z*) return 1 ;; *) return 0 ;; esac; }; "
        + "pgid=$(cat \"$ctl/pgid\" 2>/dev/null | tr -d ' \\t\\r\\n'); "
        + "pid=$(cat \"$ctl/pid\" 2>/dev/null | tr -d ' \\t\\r\\n'); "
        + "if [ -n \"$pgid\" ]; then "
        + "  if pg_alive \"$pgid\"; then "
        + "    kill -TERM -\"$pgid\" 2>/dev/null; "
        + "    for i in 1 2; do pg_alive \"$pgid\" || break; sleep 1; done; "
        + "    pg_alive \"$pgid\" && kill -KILL -\"$pgid\" 2>/dev/null && sleep 1; "
        + "  fi; "
        + "  if pg_alive \"$pgid\"; then echo running; else echo stopped; fi; "
        + "elif [ -n \"$pid\" ]; then "
        + "  if pid_alive \"$pid\"; then "
        + "    kill -TERM \"$pid\" 2>/dev/null; "
        + "    for i in 1 2; do pid_alive \"$pid\" || break; sleep 1; done; "
        + "    pid_alive \"$pid\" && kill -KILL \"$pid\" 2>/dev/null && sleep 1; "
        + "  fi; "
        + "  if pid_alive \"$pid\"; then echo running; else echo stopped; fi; "
        + "else "
        + "  echo stopped; "
        + "fi";
  }

  /* Idempotent cancel + cleanup: deletes realRunDir only once confirmed stopped and inside realBase */
  private static boolean cleanup(SshTarget ssh, String realBase, String realRunDir, String ctlDir,
      ChannelExec channel, boolean normalEnd, AtomicBoolean finalized) {
    if (!finalized.compareAndSet(false, true)) return true;
    if (channel != null && !channel.isClosed()) {
      try { channel.disconnect(); } catch (Exception ignored) { /* best effort */ }
    }
    if (!ssh.isConnected()) {
      logger.warn("SSH connection closed before cleanup; remote workspace kept at {} (its remote timeout will stop any running process)", realRunDir);
      return false;
    }
    try {
      String state = ssh.exec(stopCommand(ctlDir), normalEnd ? 15 : 5, normalEnd ? 10_000 : 3_000).trim();
      if (!state.endsWith("stopped")) {
        logger.warn("Remote PASE process could not be confirmed stopped ({}); workspace kept at {}", state, realRunDir);
        return false;
      }
      if (realBase == null || realRunDir == null || !FileUpload.within(realRunDir, realBase) || realRunDir.equals(realBase)) {
        logger.warn("Refusing to delete unexpected workspace path: {}", realRunDir);
        return false;
      }
      ssh.exec("/QOpenSys/usr/bin/rm -rf -- " + SshTarget.quote(realRunDir), normalEnd ? 30 : 5, normalEnd ? 10_000 : 3_000);
      return true;
    } catch (Exception e) {
      logger.warn("Cleanup did not finish (workspace kept at {}): {}", realRunDir, e.getMessage());
      return false;
    }
  }

  /* Wrapper so JSch's ChannelExec can never close System.out / System.err */
  private static OutputStream nonClosing(OutputStream target) {
    return new FilterOutputStream(target) {
      @Override public void write(byte[] b, int off, int len) throws IOException {
        out.write(b, off, len);
      }
      @Override public void close() throws IOException {
        out.flush();
      }
    };
  }
}
