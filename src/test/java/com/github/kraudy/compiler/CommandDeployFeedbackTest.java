package com.github.kraudy.compiler;

import static org.junit.jupiter.api.Assertions.*;

import java.io.FileOutputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.Connection;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.HashSet;
import java.util.List;
import java.util.zip.ZipEntry;
import java.util.zip.ZipOutputStream;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;

/* A hung command, PASE pipes, a busy job, jobs an ended MC left, web bundles and routine parameters */
class CommandDeployFeedbackTest {
  private static final ObjectMapper mapper = new ObjectMapper();

  @TempDir
  Path dir;

  @Test
  void aPaseLineIsQuotedForShThenForCl() {
    assertEquals("QSH CMD('/QOpenSys/usr/bin/sh -c ''" + QshOutput.PASE_PATH + "gzip -dc a.tar.gz | tar xf -''')", QshOutput.pase("gzip -dc a.tar.gz | tar xf -"));
    /* a quote in the line: '"'"' for sh, each ' doubled for CL */
    assertEquals("QSH CMD('/QOpenSys/usr/bin/sh -c ''" + QshOutput.PASE_PATH + "echo ''\"''\"''x''\"''\"''''')", QshOutput.pase("echo 'x'"));
    assertTrue(QshOutput.qshellPipe("QSH CMD('gzip -dc a.tar.gz | tar xf -')"));
    assertFalse(QshOutput.qshellPipe(QshOutput.pase("gzip -dc a.tar.gz | tar xf -")), "PASE's sh runs the pipe");
    assertFalse(QshOutput.qshellPipe("QSH CMD('ls')"));
  }

  @Test
  void aRunningCommandIsFollowedByItsIdAndKeepsTheJobBusy() {
    BuildProgress command = BuildProgress.command("c1");
    command.command = "QSH CMD('make')";
    ObjectNode json = command.toJson();
    assertEquals("c1", json.path("buildId").asText(), "build_status follows it, and the SSH proxy keeps its sources");
    assertEquals("run_command", json.path("tool").asText());
    String busy = McpServer.busyMessage(command);
    assertTrue(busy.startsWith("run_command c1 has held the build job"), busy);
    assertTrue(busy.contains("ifs_read"), busy);
    assertTrue(McpServer.busyMessage(new BuildProgress("b1")).startsWith("Build b1"));
    assertEquals("BUILD_BUSY", RpcChannel.errorKind(null, busy), "a script tells it from a failure");
    ObjectNode failed = mapper.createObjectNode().put("buildId", "c1").put("tool", "run_command").put("success", false);
    assertEquals("TOOL_FAILED", RpcChannel.errorKind(failed, ""), "a failed command is not a failed build");
    assertEquals("BUILD_FAILED", RpcChannel.errorKind(mapper.createObjectNode().put("buildId", "b1"), ""));
  }

  @Test
  void wrongArgumentsAreRefusedBeforeAnyConnection() {
    assertNotNull(McpServer.commandRefusal(mapper.createObjectNode().put("command", " ")));
    assertNotNull(McpServer.commandRefusal(mapper.createObjectNode().put("command", "DSPLIBL").put("timeout", -1)));
    assertNotNull(McpServer.commandRefusal(mapper.createObjectNode().put("command", "DSPLIBL").put("ignoreErrors", "CPF2105")));
    ObjectNode badId = mapper.createObjectNode().put("command", "DSPLIBL");
    badId.putArray("ignoreErrors").add("NOT AN ID");
    assertNotNull(McpServer.commandRefusal(badId));
    assertNull(McpServer.commandRefusal(mapper.createObjectNode().put("command", "ls | wc -l").put("pase", true).put("timeout", 30)));
  }

  private static ObjectNode answer(String text, boolean error) {
    ObjectNode response = mapper.createObjectNode();
    response.putObject("result").put("isError", error).putArray("content").addObject().put("type", "text").put("text", text);
    return response;
  }

  /* The SSH proxy keeps a running run_command's sources until an answer about that one says it ended */
  @Test
  void theProxyFollowsARunningCommandToItsEnd() {
    SshMcpProxy proxy = new SshMcpProxy(new ArgParser(new String[] { "--mcp", "--ssh" }));
    proxy.noteBuild(answer("{\"buildId\":\"c1\",\"tool\":\"run_command\",\"state\":\"running\"}", false));
    assertEquals("c1", proxy.remoteBuild());
    ObjectNode rpcError = mapper.createObjectNode();
    rpcError.putObject("error").put("code", -32603).put("message", "internal");
    proxy.noteBuild(rpcError);
    assertEquals("c1", proxy.remoteBuild(), "an answer that does not say it ended: still running");
    proxy.noteBuild(answer("Refused: the command names LIB9, a protectedLibs library", true));
    assertEquals("c1", proxy.remoteBuild(), "a text with no id: not known to be that one");
    ObjectNode refusal = answer("Refused: the command names LIB9, a protectedLibs library", true);
    ((ObjectNode) refusal.get("result")).putObject("_meta").put("buildId", "c1").put("state", "failed");
    proxy.noteBuild(refusal);
    assertNull(proxy.remoteBuild(), "its refusal, with its id in _meta: ended");
    proxy.noteBuild(answer("{\"buildId\":\"c2\",\"tool\":\"run_command\",\"state\":\"running\"}", false));
    proxy.noteBuild(answer("{\"buildId\":\"c2\",\"tool\":\"run_command\",\"success\":true}", false));
    assertNull(proxy.remoteBuild(), "its answer: ended");
  }

  /* A read outside the build lane holds the read-only connection: closing it (open_project, a reconnect) waits */
  @Test
  void aReadAsideIsNotClosedUnderIt() throws Exception {
    boolean[] closed = { false };
    Connection fake = (Connection) java.lang.reflect.Proxy.newProxyInstance(Connection.class.getClassLoader(),
        new Class<?>[] { Connection.class }, (p, m, a) -> {
          if (m.getName().equals("close")) closed[0] = true;
          if (m.getName().equals("isClosed")) return closed[0];
          if (m.getName().equals("createStatement")) throw new java.sql.SQLException("no job name here");
          return null;
        });
    ReadConnection read = new ReadConnection(() -> fake, new HostConnections(HostConnections.Mode.SHARED));
    java.util.concurrent.CountDownLatch inside = new java.util.concurrent.CountDownLatch(1);
    java.util.concurrent.CountDownLatch finish = new java.util.concurrent.CountDownLatch(1);
    boolean[] closedDuring = { true };
    Thread reader = new Thread(() -> {
      try {
        read.with(c -> {
          inside.countDown();
          finish.await();
          closedDuring[0] = c.isClosed();
          return null;
        });
      } catch (Exception e) {
        throw new IllegalStateException(e);
      }
    });
    reader.setDaemon(true);
    reader.start();
    assertTrue(inside.await(10, java.util.concurrent.TimeUnit.SECONDS), "the read started");
    Thread closer = new Thread(read::close);
    closer.setDaemon(true);
    closer.start();
    closer.join(300);
    assertTrue(closer.isAlive(), "close waits for the read");
    finish.countDown();
    reader.join(10_000);
    closer.join(10_000);
    assertFalse(closedDuring[0], "the read had its connection to its end");
    assertTrue(closed[0]);
  }

  private void zip(String name, String... entries) throws Exception {
    try (ZipOutputStream out = new ZipOutputStream(new FileOutputStream(dir.resolve(name).toFile()))) {
      for (String entry : entries) {
        out.putNextEntry(new ZipEntry(entry));
        out.write(("/* " + entry + " */\n").getBytes(StandardCharsets.UTF_8));
      }
    }
  }

  private ObjectNode extract(boolean confirm) {
    return mapper.createObjectNode().put("file", "site.zip").put("to", "/home/u/site").put("extract", true)
        .put("clean", true).put("confirm", confirm);
  }

  @Test
  void cleanDeletesWhatTheArchiveNoLongerHasOnceItIsInPlace() throws Exception {
    Files.write(dir.resolve("build.yaml"), "uploadFolders: [/home/u/site]\ntargets: {}\n".getBytes(StandardCharsets.UTF_8));
    zip("site.zip", "index.html", "main-NEW1.js", "styles-NEW1.css", "assets/logo.svg", "main-NEW1.js.map");
    PaseDeployFeedbackTest.BytesIfs ifs = new PaseDeployFeedbackTest.BytesIfs();
    ifs.folders.add("/home/u/site");
    for (String old : Arrays.asList("Index.html", "main-OLD1.js", "styles-OLD1.css", "assets/old.png")) {
      ifs.files.put("/home/u/site/" + old, new byte[] { 1 });
    }
    ObjectNode preview = FileUpload.handle(extract(false), dir.toFile(), ifs);
    String would = preview.path("wouldDelete").asText();
    assertTrue(would.startsWith("3 file(s)"), would);
    assertTrue(would.contains("main-OLD1.js") && would.contains("assets/old.png") && !would.contains("Index.html"),
        "/home does not tell Index.html from index.html: the archive's");
    assertEquals(4, ifs.files.size(), "a preview deletes nothing");

    ObjectNode done = FileUpload.handle(extract(true), dir.toFile(), ifs);
    assertTrue(done.path("deleted").asText().startsWith("3 file(s)"), done.toString());
    assertFalse(ifs.files.containsKey("/home/u/site/main-OLD1.js") || ifs.files.containsKey("/home/u/site/assets/old.png"));
    assertTrue(ifs.files.containsKey("/home/u/site/main-NEW1.js"));
    for (String text : Arrays.asList("styles-NEW1.css", "assets/logo.svg", "main-NEW1.js.map")) {
      assertTrue(ifs.utf8.contains("/home/u/site/" + text), text + " is text: UTF-8");
    }

    /* 'to' a link from /QOpenSys (exact case) to /home (any case): the archive's index.html is Index.html there, kept */
    Files.write(dir.resolve("build.yaml"), "uploadFolders: [/QOpenSys/site]\ntargets: {}\n".getBytes(StandardCharsets.UTF_8));
    PaseDeployFeedbackTest.BytesIfs linked = new PaseDeployFeedbackTest.BytesIfs();
    linked.folders.add("/home/u/site");
    linked.links.put("/QOpenSys/site", "/home/u/site");
    linked.files.put("/home/u/site/Index.html", new byte[] { 1 });
    linked.files.put("/home/u/site/main-OLD1.js", new byte[] { 1 });
    ObjectNode across = mapper.createObjectNode().put("file", "site.zip").put("to", "/QOpenSys/site").put("extract", true)
        .put("clean", true).put("confirm", true);
    ObjectNode crossed = FileUpload.handle(across, dir.toFile(), linked);
    assertTrue(crossed.path("deleted").asText().startsWith("1 file(s)"), crossed.toString());
    assertFalse(linked.files.containsKey("/home/u/site/main-OLD1.js"));
    Files.write(dir.resolve("build.yaml"), "uploadFolders: [/home/u/site]\ntargets: {}\n".getBytes(StandardCharsets.UTF_8));

    Files.write(dir.resolve("one.css"), "a{}".getBytes(StandardCharsets.UTF_8));
    ObjectNode single = mapper.createObjectNode().put("file", "one.css").put("to", "/home/u/site").put("clean", true);
    assertThrows(IllegalArgumentException.class, () -> FileUpload.handle(single, dir.toFile(), ifs), "clean goes with extract");
  }

  @Test
  void aNamedArgumentARoutineDoesNotHaveBringsItsParameters() {
    List<String> asked = new ArrayList<String>();
    Connection c = PaseDeployFeedbackTest.connection(sql -> {
      asked.add(sql);
      return Arrays.asList(new Object[] { "QSYS2", "QSQX1", "RESET_STATISTICS", 1 }, new Object[] { "QSYS2", "QSQX1", "USER_FILTER", 2 },
          new Object[] { "QSYS2", "QSQX2", null, 1 });
    }, new ArrayList<String>());
    String hint = SqlTools.routineParameters(c, "SELECT * FROM TABLE(QSYS2.JOB_LIST(BAD_FILTER => 'X')) J");
    assertEquals("\nParameters of QSYS2.JOB_LIST (QSQX1): RESET_STATISTICS, USER_FILTER\nParameters of QSYS2.JOB_LIST (QSQX2): #1",
        hint, "an overload's parameter without a name: its position");
    assertTrue(asked.get(0).endsWith(" JOB_LIST"), asked.get(0));
    assertEquals("", SqlTools.routineParameters(c, "SELECT * FROM T1 WHERE A = 1"), "no named arguments: nothing asked");
    assertEquals(1, asked.size());
  }

  private static Connection jobs(List<Object[]> rows, List<String> asked) {
    return PaseDeployFeedbackTest.connection(sql -> {
      asked.add(sql);
      return rows;
    }, new ArrayList<String>());
  }

  @Test
  void jobsAnEndedSessionLeftAreListed() throws Exception {
    Path own = dir.resolve("mcp-own.jobs");
    Files.write(dir.resolve("mcp-live.jobs"), "9/QUSER/QZDASOINIT".getBytes(StandardCharsets.UTF_8));
    Files.write(dir.resolve("mcp-live.pid"), "123".getBytes(StandardCharsets.UTF_8));  // still running: not looked at
    Path ended = dir.resolve("mcp-ended.jobs");
    Files.write(ended, "1/QUSER/QZDASOINIT\n2/QUSER/QZDASOINIT\n4/QUSER/QZDASOINIT".getBytes(StandardCharsets.UTF_8));
    List<String> asked = new ArrayList<String>();
    ArrayNode orphans = OrphanJobs.find(jobs(Arrays.asList(
        new Object[] { "1/QUSER/QZDASOINIT", "TIMW" },
        new Object[] { "2/QUSER/QZDASOINIT", "PSRW" },   // back in its pool: anyone's
        new Object[] { "4/QUSER/QZDASOINIT", "RUN" },    // given to this server since: its own
        new Object[] { "9/QUSER/QZDASOINIT", "RUN" }), asked), own, "USER1",  // a running session's
        new HashSet<String>(Arrays.asList("4/QUSER/QZDASOINIT")));
    assertEquals(1, orphans.size(), orphans.toString());
    assertEquals("1/QUSER/QZDASOINIT", orphans.get(0).path("job").asText());
    assertEquals("TIMW", orphans.get(0).path("status").asText());
    assertTrue(Files.exists(ended), "said again until its jobs are gone");

    assertNull(OrphanJobs.find(jobs(Collections.singletonList(new Object[] { "1/QUSER/QZDASOINIT", "PSRW" }),
        asked), own, "USER1", Collections.<String>emptySet()));
    assertFalse(Files.exists(ended), "its jobs are gone: the file too");
    asked.clear();
    assertNull(OrphanJobs.find(jobs(Collections.<Object[]>emptyList(), asked), own, "USER1", Collections.<String>emptySet()));
    assertTrue(asked.isEmpty(), "no ended session: nothing asked");
    assertEquals(dir.resolve("mcp-1.jobs"), OrphanJobs.jobsFile(dir.resolve("mcp-1.opens")));
  }
}
