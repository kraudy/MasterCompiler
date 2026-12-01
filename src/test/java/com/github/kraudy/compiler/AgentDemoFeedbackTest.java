package com.github.kraudy.compiler;

import static org.junit.jupiter.api.Assertions.*;

import java.io.ByteArrayOutputStream;
import java.io.PrintStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.util.Arrays;
import java.util.HashSet;
import java.util.Set;

import org.junit.jupiter.api.Test;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;

/* Feedback from the v0.3.54 agent demo: screen_send on a --confirm server, CPD000D, the socket server's note, deployedOnly */
class AgentDemoFeedbackTest {
  private static final ObjectMapper JSON = new ObjectMapper();

  private static JsonNode json(String text) throws Exception {
    return JSON.readTree(text.replace('\'', '"'));
  }

  /* An older --confirm server still fills confirm in every call: screen_send lets it pass, and still refuses fields */
  @Test
  void aCommandTakesAConfirmItDoesNotUse() throws Exception {
    ScreenTools.withCommand(json("{'command':'DSPLIBL','confirm':false}"));
    ScreenTools.withCommand(json("{'command':'DSPLIBL','confirm':true,'key':'Enter'}"));
    IllegalArgumentException e = assertThrows(IllegalArgumentException.class,
        () -> ScreenTools.withCommand(json("{'command':'DSPLIBL','fields':[]}")));
    assertTrue(e.getMessage().contains("'fields'"), e.getMessage());
  }

  /* --confirm fills confirm only where the schema has it: the set is the schemas' */
  @Test
  void confirmedToolsAreThoseWhoseSchemaHasConfirm() {
    Set<String> withConfirm = new HashSet<String>();
    for (String[] args : Arrays.asList(new String[] { "--mcp" }, new String[] { "--mcp", "--ssh" })) {
      McpServer server = new McpServer(new ArgParser(args));
      for (JsonNode tool : server.localResult("tools/list", JSON.createObjectNode()).path("tools")) {
        if (tool.path("inputSchema").path("properties").has("confirm")) withConfirm.add(tool.path("name").asText());
      }
    }
    assertEquals(withConfirm, McpServer.CONFIRMED);
    assertFalse(McpServer.CONFIRMED.contains("screen_send"));
  }

  private static BuildReport.TargetResult target(String status) {
    return new BuildReport.TargetResult("LIB1.PGMA.PGM.RPGLE", status);
  }

  private static BuildReport.CompileError error(String id, int severity, int line, String message) {
    BuildReport.CompileError e = new BuildReport.CompileError();
    e.id = id;
    e.severity = severity;
    e.line = line;
    e.file = line > 0 ? "src/pgma.pgm.rpgle" : null;
    e.message = message;
    return e;
  }

  private static BuildReport.JoblogMessage joblog(String id, int severity, String text) {
    BuildReport.JoblogMessage m = new BuildReport.JoblogMessage();
    m.id = id;
    m.severity = severity;
    m.text = text;
    return m;
  }

  private static final String NOT_THREADSAFE = "Command QSYS/CRTBNDRPG not safe for a multithreaded job.";

  private static BuildReport report(BuildReport.TargetResult t) {
    BuildReport report = new BuildReport();
    report.targets.add(t);
    return report;
  }

  /* CPD000D is a diagnostic of MC's multithreaded job, not a compile error, unless it is all a failed target has */
  @Test
  void notThreadsafeIsNotACompileError() {
    BuildReport.TargetResult failed = target(BuildReport.FAILED);
    failed.errors = new java.util.ArrayList<BuildReport.CompileError>(Arrays.asList(error("RNF7030", 30, 81, "The name is not defined.")));
    failed.joblog = Arrays.asList(joblog("CPD000D", 30, NOT_THREADSAFE), joblog("RNS9310", 50, "Compilation stopped."));
    report(failed).compact(20, false);
    for (BuildReport.CompileError e : failed.errors) assertNotEquals("CPD000D", e.id);
    assertEquals(2, failed.errors.size());
    assertTrue(failed.compileError().startsWith("src/pgma.pgm.rpgle:81:0 RNF7030"), failed.compileError());
    assertTrue(failed.compileError().endsWith("(and 1 more in errors)"), failed.compileError());

    BuildReport.TargetResult alone = target(BuildReport.FAILED);
    alone.joblog = Arrays.asList(joblog("CPD000D", 30, NOT_THREADSAFE));
    report(alone).compact(20, false);
    assertEquals("CPD000D", alone.errors.get(0).id, "alone in a failed target it is the reason (*NORUN)");

    BuildReport.TargetResult mixed = target(BuildReport.FAILED);
    mixed.joblog = Arrays.asList(joblog("CPD000D", 30, NOT_THREADSAFE), joblog("CPD5D02", 20, "Definition not found for symbol 'PROC1'."));
    report(mixed).compact(20, false);
    assertEquals(1, mixed.errors.size(), "the severity-20 message says why: CPD000D is not the reason then");
    assertEquals("CPD5D02", mixed.errors.get(0).id);

    BuildReport.TargetResult built = target(BuildReport.BUILT);
    built.joblog = Arrays.asList(joblog("CPD000D", 30, NOT_THREADSAFE));
    BuildReport report = report(built);
    report.compact(20, false);
    assertNull(built.errors);
    assertFalse(report.summary.get(0).contains("diagnostic"), report.summary.get(0));

    BuildReport.TargetResult everything = target(BuildReport.BUILT);
    everything.joblog = Arrays.asList(joblog("CPD000D", 30, NOT_THREADSAFE));
    report(everything).compact(0, false);
    assertEquals("CPD000D", everything.messages.get(0).id, "minSeverity 0 keeps it, as an informational message");
  }

  /* The socket server's ready line goes alone on stdout; the note for agents on stderr */
  @Test
  void theSocketServerSaysOnStderrItIsForScripts() throws Exception {
    ByteArrayOutputStream out = new ByteArrayOutputStream();
    ByteArrayOutputStream err = new ByteArrayOutputStream();
    Path socket = Paths.get("mc.sock").toAbsolutePath();
    RpcChannel.ready(new ArgParser(new String[] { "--mcp" }), new PrintStream(out, true, "UTF-8"),
        new PrintStream(err, true, "UTF-8"), socket);
    String[] lines = new String(out.toByteArray(), StandardCharsets.UTF_8).split("\n");
    assertEquals(1, lines.length);
    assertEquals("notifications/ready", JSON.readTree(lines[0]).path("method").asText());
    assertEquals(RpcChannel.SOCKET_NOTE, new String(err.toByteArray(), StandardCharsets.UTF_8).trim());
  }

  @Test
  void nextStepsSayAnAgentAsksForTheRestart() {
    assertTrue(NextSteps.text(null).contains(NextSteps.NO_RESTART));
    assertTrue(NextSteps.NO_RESTART.contains("claude --continue"));
  }

  /* module -> service program -> binding directory -> two programs */
  private static final class Chain {
    final TargetKey module = new TargetKey("curlib.MOD1.module.rpgle");
    final TargetKey srvpgm = new TargetKey("curlib.SRV1.srvpgm.bnd");
    final TargetKey bnddir = new TargetKey("curlib.DIR1.bnddir.bnddir");
    final TargetKey there = new TargetKey("curlib.PGMA.pgm.rpgle");
    final TargetKey never = new TargetKey("curlib.PGMB.pgm.rpgle");
    final TargetKey view = new TargetKey("curlib.VIEW1.view.sql");
    final BuildSpec spec = new BuildSpec();

    Chain() {
      link(srvpgm, module);
      link(bnddir, srvpgm);
      link(there, bnddir);
      link(never, bnddir);
      link(view, module);
      for (TargetKey key : Arrays.asList(module, srvpgm, bnddir, there, never, view)) spec.targets.put(key, new BuildSpec.TargetSpec());
    }

    private static void link(TargetKey parent, TargetKey child) {
      parent.addChild(child);
      child.addFather(parent);
    }

    Set<TargetKey> rebuild() {
      return DiffPlanner.expand(spec, seeds());
    }

    Set<TargetKey> seeds() {
      return new HashSet<TargetKey>(Arrays.asList(module));
    }
  }

  @Test
  void deployedOnlyLeavesOutTheDependentsNotInTheLibrary() throws Exception {
    Chain c = new Chain();
    assertEquals(6, c.rebuild().size(), "without deployedOnly: all of them, as before");
    Set<TargetKey> inLibrary = new HashSet<TargetKey>(Arrays.asList(c.srvpgm, c.bnddir, c.there));
    Set<TargetKey> missing = DiffPlanner.undeployed(c.spec, c.rebuild(), c.seeds(), inLibrary::contains);
    assertEquals(new HashSet<TargetKey>(Arrays.asList(c.never)), missing, "the seed always builds, SQL objects stay in");

    inLibrary.remove(c.bnddir);
    missing = DiffPlanner.undeployed(c.spec, c.rebuild(), c.seeds(), inLibrary::contains);
    assertEquals(new HashSet<TargetKey>(Arrays.asList(c.bnddir, c.never)), missing, "a binding directory not there is left out");
  }

  @Test
  void leftOutTargetsAreSkippedWithWhyAndListed() {
    BuildReport report = new BuildReport();
    report.add("LIB1.MOD1.MODULE.RPGLE", BuildReport.PLANNED);
    report.leaveOut(report.add("LIB1.PGMB.PGM.RPGLE", BuildReport.SKIPPED));
    report.add("LIB1.OTHER.PGM.RPGLE", BuildReport.SKIPPED);
    assertEquals(BuildReport.LEFT_OUT, report.targets.get(1).reason);
    report.compact(20, false);
    assertEquals(Arrays.asList("LIB1.PGMB.PGM.RPGLE"), report.leftOut);
    assertEquals(BuildReport.LEFT_OUT_NOTE, report.leftOutNote);
    assertTrue(report.skippedNote.startsWith("1 unchanged"), report.skippedNote);
  }

  @Test
  void deployedOnlyGoesWithFilesOrSince() throws Exception {
    assertTrue(McpServer.deployedOnly(json("{'files':['a.rpgle'],'deployedOnly':true}"), false, true));
    assertFalse(McpServer.deployedOnly(json("{'targets':['PGMA']}"), true, false));
    IllegalArgumentException e = assertThrows(IllegalArgumentException.class,
        () -> McpServer.deployedOnly(json("{'targets':['PGMA'],'deployedOnly':true}"), true, false));
    assertTrue(e.getMessage().contains("goes with files or since"), e.getMessage());
    assertThrows(IllegalArgumentException.class, () -> McpServer.deployedOnly(json("{'deployedOnly':true}"), false, false));
  }

  @Test
  void deployedOnlyFlagGoesWithSinceOrDiff() throws Exception {
    Path spec = java.nio.file.Files.createTempFile("mcspec", ".yaml");
    String file = spec.toString();
    ArgParser since = new ArgParser(new String[] { "-f", file, "--since", "HEAD", "--deployed-only" });
    since.validate();
    assertTrue(since.isDeployedOnly());
    new ArgParser(new String[] { "-f", file, "--diff", "--deployed-only" }).validate();
    for (String[] refused : Arrays.asList(new String[] { "-f", file, "--deployed-only" },
        new String[] { "-f", file, "--target", "PGMA", "--deployed-only" },
        new String[] { "--mcp", "-f", file, "--deployed-only" })) {
      assertThrows(IllegalArgumentException.class, () -> new ArgParser(refused).validate(), String.join(" ", refused));
    }
    IllegalArgumentException client = assertThrows(IllegalArgumentException.class, () -> new ArgParser(new String[] {
        "--socket", "mc.sock", "--tool", "build", "--args-json", "{\"files\":[\"a.rpgle\"]}", "--deployed-only" }).validate());
    assertTrue(client.getMessage().contains("--args-json"), client.getMessage());
    Path project = java.nio.file.Files.createTempDirectory("mcproj");
    ArgParser remote = new ArgParser(new String[] { "--project", project.toString(), "--remote", "--diff", "--deployed-only" });
    remote.validate();
    assertTrue(remote.remoteArgs("/home/u/mc/p").contains("--deployed-only"), "it reaches the IBM i's command line");
  }
}
