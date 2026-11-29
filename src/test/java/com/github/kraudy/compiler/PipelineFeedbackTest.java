package com.github.kraudy.compiler;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.junit.jupiter.api.Assumptions.assumeTrue;

import java.io.File;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.List;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;

/* A --rpc --batch --ssh pipeline's feedback: what a script needs to run without wrappers around MC, offline */
class PipelineFeedbackTest {
  private static final ObjectMapper mapper = new ObjectMapper();

  @TempDir
  Path tempDir;

  private static final byte[] DATA = { 1, 2, 3 };
  private static final FileDownload.Source SOURCE = new FileDownload.Source() {
    @Override public long[] stat(String path) { return new long[] { DATA.length, 0 }; }
    @Override public void get(String path, File local) throws Exception { Files.write(local.toPath(), DATA); }
  };

  /* dest: anywhere in the project, its folders made, a folder takes the default name; replaced is said */
  @Test
  void downloadGoesToDestInsideTheProject() throws Exception {
    File project = tempDir.toFile();
    ObjectNode args = mapper.createObjectNode().put("path", "/home/USER1/app.savf").put("dest", "out/oracle/app.savf");
    ObjectNode result = FileDownload.handle(args, project, SOURCE);
    assertEquals("out/oracle/app.savf", result.path("file").asText());
    assertTrue(Arrays.equals(DATA, Files.readAllBytes(tempDir.resolve("out/oracle/app.savf"))));
    assertTrue(!result.has("replaced"));
    assertTrue(FileDownload.handle(args, project, SOURCE).path("replaced").asBoolean());

    args.put("dest", "out/");
    assertEquals("out/app.savf", FileDownload.handle(args, project, SOURCE).path("file").asText());
    args.put("dest", tempDir.resolve("out").toString());  // absolute, an existing folder
    assertEquals("out/app.savf", FileDownload.handle(args, project, SOURCE).path("file").asText());
  }

  @Test
  void destOutsideUnconfirmedOrInGitIsRefused() throws Exception {
    File project = Files.createDirectories(tempDir.resolve("proj")).toFile();
    for (String dest : Arrays.asList("../outside.savf", tempDir.resolve("outside.savf").toString(), ".git/hooks/pre-commit",
        "sub/.GIT/x", "")) {
      ObjectNode args = mapper.createObjectNode().put("path", "/home/USER1/app.savf").put("dest", dest);
      assertThrows(IllegalArgumentException.class, () -> FileDownload.handle(args, project, SOURCE), dest);
    }
    assertTrue(!Files.exists(tempDir.resolve("outside.savf")));
    assertTrue(!Files.exists(project.toPath().resolve(".git")), "nothing made before the refusal");
    ObjectNode both = mapper.createObjectNode().put("path", "/home/USER1/app.savf").put("dest", "a.savf").put("name", "b.savf");
    assertThrows(IllegalArgumentException.class, () -> FileDownload.handle(both, project, SOURCE));
  }

  /* a symbolic link in the project that leads out of it, unconfirmed: refused, nothing written out there */
  @Test
  void destThroughALinkOutIsRefused() throws Exception {
    File project = Files.createDirectories(tempDir.resolve("proj")).toFile();
    Path outside = Files.createDirectories(tempDir.resolve("elsewhere"));
    try {
      Files.createSymbolicLink(project.toPath().resolve("link"), outside);
    } catch (UnsupportedOperationException | java.io.IOException noLinks) {
      assumeTrue(false, "no symbolic links here");
    }
    ObjectNode args = mapper.createObjectNode().put("path", "/home/USER1/app.savf").put("dest", "link/sub/app.savf");
    assertThrows(IllegalArgumentException.class, () -> FileDownload.handle(args, project, SOURCE));
    assertTrue(!Files.exists(outside.resolve("sub")));
  }

  /* a staged download (object, member) keeps dest: the copy's own name is never the file's */
  @Test
  void stagedDownloadKeepsDest() throws Exception {
    ObjectNode args = mapper.createObjectNode().put("object", "APPLIB/APPPGM").put("dest", "out/");
    ObjectNode result = FileDownload.handleStaged(args, "/home/USER1/.mc-stage-1.txt", FileDownload.destination(args, tempDir.toFile()), SOURCE);
    assertEquals("out/APPLIB_APPPGM.savf", result.path("file").asText());
  }

  /* outside the project: a preview first (nothing written, no folder made), then with confirm written and logged */
  @Test
  void outsideTheProjectAfterAConfirm() throws Exception {
    File project = Files.createDirectories(tempDir.resolve("proj")).toFile();
    Path real = tempDir.toRealPath();  // where the download goes: the folders' links followed
    Path outside = real.resolve("pipeline/out/app.savf");
    ObjectNode args = mapper.createObjectNode().put("path", "/home/USER1/app.savf").put("dest", outside.toString());
    ObjectNode preview = FileDownload.destination(args, project).preview();
    assertNotNull(preview);
    assertEquals(outside.toString(), preview.path("wouldWrite").asText());
    assertEquals(real.resolve("pipeline").toString(), preview.path("createsFolder").asText());
    assertTrue(!Files.exists(tempDir.resolve("pipeline")), "the preview makes nothing");
    assertThrows(IllegalArgumentException.class, () -> FileDownload.handle(args, project, SOURCE));

    args.put("confirm", true);
    assertNull(FileDownload.destination(args, project).preview());
    ObjectNode result = FileDownload.handle(args, project, SOURCE);
    assertTrue(result.path("outsideProject").asBoolean() && result.path("downloaded").asBoolean() && !result.has("file"));
    assertEquals(outside.toString(), result.path("localPath").asText());
    assertTrue(Arrays.equals(DATA, Files.readAllBytes(outside)));
    List<String> log = Files.readAllLines(project.toPath().resolve(".mc/downloads.log"), StandardCharsets.UTF_8);
    assertEquals(1, log.size());
    assertEquals("/home/USER1/app.savf", mapper.readTree(log.get(0)).path("path").asText());
    assertEquals(outside.toString(), mapper.readTree(log.get(0)).path("localPath").asText());

    args.remove("confirm");
    assertEquals(DATA.length, FileDownload.destination(args, project).preview().path("replaces").path("bytes").asInt());

    ObjectNode staged = mapper.createObjectNode().put("object", "APPLIB/APPPGM").put("dest", real.resolve("pipeline/out").toString())
        .put("confirm", true);
    assertEquals(real.resolve("pipeline/out/APPLIB_APPPGM.savf").toString(),
        FileDownload.handleStaged(staged, "/home/USER1/.mc-stage-1.txt", FileDownload.destination(staged, project), SOURCE).path("localPath").asText());
    assertEquals("APPLIB/APPPGM *MODULE *PGM *SRVPGM", mapper.readTree(Files.readAllLines(project.toPath().resolve(".mc/downloads.log"),
        StandardCharsets.UTF_8).get(1)).path("object").asText());
  }

  /* confirm never opens a .git (a folder or a worktree's file) nor the user's key folders, also through a link */
  @Test
  void neverIntoGitNorKeysEvenConfirmed() throws Exception {
    File project = Files.createDirectories(tempDir.resolve("proj")).toFile();
    Path home = Files.createDirectories(tempDir.resolve("home/.ssh")).getParent();
    String realHome = System.getProperty("user.home");
    System.setProperty("user.home", home.toString());
    try {
      List<String> refused = new ArrayList<String>(Arrays.asList(tempDir.resolve("other/.git/hooks/pre-commit").toString(),
          tempDir.resolve("other/.git").toString(), home.resolve(".ssh/authorized_keys").toString(), home.resolve(".gnupg/x").toString()));
      try {
        Files.createSymbolicLink(tempDir.resolve("keys"), home.resolve(".ssh"));
        refused.add(tempDir.resolve("keys/authorized_keys").toString());
      } catch (UnsupportedOperationException | java.io.IOException noLinks) {
        // the named paths are still checked
      }
      for (String dest : refused) {
        ObjectNode args = mapper.createObjectNode().put("path", "/home/USER1/app.savf").put("dest", dest).put("confirm", true);
        assertThrows(IllegalArgumentException.class, () -> FileDownload.destination(args, project), dest);
      }
      assertTrue(!Files.exists(home.resolve(".ssh/authorized_keys")) && !Files.exists(tempDir.resolve("other")));
    } finally {
      System.setProperty("user.home", realHome);
    }
  }

  /* a folder link that leads out: outside, so a preview, then written where the link leads; a file link: replaced */
  @Test
  void linksOutAreOutside() throws Exception {
    File project = Files.createDirectories(tempDir.resolve("proj")).toFile();
    Path elsewhere = Files.createDirectories(tempDir.resolve("elsewhere"));
    Path original = Files.write(elsewhere.resolve("original.savf"), new byte[] { 9 });
    try {
      Files.createSymbolicLink(project.toPath().resolve("link"), elsewhere);
      Files.createSymbolicLink(project.toPath().resolve("file.savf"), original);
    } catch (UnsupportedOperationException | java.io.IOException noLinks) {
      assumeTrue(false, "no symbolic links here");
    }
    ObjectNode args = mapper.createObjectNode().put("path", "/home/USER1/app.savf").put("dest", "link/sub/app.savf");
    assertNotNull(FileDownload.destination(args, project).preview());
    args.put("confirm", true);
    FileDownload.handle(args, project, SOURCE);
    assertTrue(Arrays.equals(DATA, Files.readAllBytes(elsewhere.toRealPath().resolve("sub/app.savf"))));

    ObjectNode overLink = mapper.createObjectNode().put("path", "/home/USER1/app.savf").put("dest", "file.savf");
    assertNull(FileDownload.destination(overLink, project).preview(), "the link is in the project: it is what is replaced");
    assertTrue(FileDownload.handle(overLink, project, SOURCE).path("replaced").asBoolean());
    assertTrue(!Files.isSymbolicLink(project.toPath().resolve("file.savf")));
    assertTrue(Arrays.equals(new byte[] { 9 }, Files.readAllBytes(original)), "what it pointed to stays");
  }

  /* the default .mc/results led into .git, a dotted .git (Windows drops the dot), or the log a link: nothing changes */
  @Test
  void noWayIntoGitByResultsDotsOrTheLog() throws Exception {
    File project = Files.createDirectories(tempDir.resolve("proj")).toFile();
    Path git = Files.createDirectories(project.toPath().resolve(".git"));
    Path config = Files.write(git.resolve("config"), new byte[] { 7 });
    Files.write(Files.createDirectories(tempDir.resolve("wt")).resolve(".git"), "gitdir: x\n".getBytes(StandardCharsets.UTF_8));
    for (String dest : Arrays.asList(".git./config", tempDir.resolve("wt/.git.").toString(), tempDir.resolve("wt/.git .").toString())) {
      ObjectNode args = mapper.createObjectNode().put("path", "/home/USER1/app.savf").put("dest", dest).put("confirm", true);
      assertThrows(IllegalArgumentException.class, () -> FileDownload.destination(args, project), dest);
    }
    Path outsideLog = Files.write(tempDir.resolve("other.log"), new byte[] { 5 });
    try {
      Files.createDirectories(project.toPath().resolve(".mc"));
      Files.createSymbolicLink(project.toPath().resolve(".mc/results"), git);
      Files.createSymbolicLink(project.toPath().resolve(".mc/downloads.log"), outsideLog);
    } catch (UnsupportedOperationException | java.io.IOException noLinks) {
      assumeTrue(false, "no symbolic links here");
    }
    ObjectNode byName = mapper.createObjectNode().put("path", "/home/USER1/app.savf").put("name", "config");
    assertThrows(IllegalArgumentException.class, () -> FileDownload.handle(byName, project, SOURCE));
    assertTrue(Arrays.equals(new byte[] { 7 }, Files.readAllBytes(config)), ".git/config stays");

    ObjectNode out = mapper.createObjectNode().put("path", "/home/USER1/app.savf").put("dest", tempDir.resolve("drop/app.savf").toString())
        .put("confirm", true);
    assertTrue(FileDownload.handle(out, project, SOURCE).path("downloaded").asBoolean(), "the download itself goes fine");
    assertTrue(Arrays.equals(new byte[] { 5 }, Files.readAllBytes(outsideLog)), "a linked log is not followed");
  }

  /* the whole .mc a link out or into .git, no results folder yet: refused, and none is made there */
  @Test
  void aLinkedMcMakesNothing() throws Exception {
    for (String to : Arrays.asList("elsewhere", "proj/.git")) {
      Path root = Files.createDirectories(tempDir.resolve(to.replace('/', '_')));
      File project = Files.createDirectories(root.resolve("proj")).toFile();
      Path target = Files.createDirectories(root.resolve(to));
      try {
        Files.createSymbolicLink(project.toPath().resolve(".mc"), target);
      } catch (UnsupportedOperationException | java.io.IOException noLinks) {
        assumeTrue(false, "no symbolic links here");
      }
      ObjectNode args = mapper.createObjectNode().put("path", "/home/USER1/app.savf").put("confirm", true);
      assertThrows(Exception.class, () -> FileDownload.handle(args, project, SOURCE), to);
      assertTrue(!Files.exists(target.resolve("results")), to);
    }
  }

  /* what is there changing while the download waits: a folder that becomes a link out, a file that becomes a folder */
  @Test
  void checkedAgainBeforeWriting() throws Exception {
    File project = Files.createDirectories(tempDir.resolve("proj")).toFile();
    Path elsewhere = Files.createDirectories(tempDir.resolve("elsewhere"));
    FileDownload.Source linking = new FileDownload.Source() {
      @Override public long[] stat(String path) throws Exception {
        Files.createSymbolicLink(project.toPath().resolve("late"), elsewhere);
        return new long[] { DATA.length, 0 };
      }
      @Override public void get(String path, File local) throws Exception { Files.write(local.toPath(), DATA); }
    };
    ObjectNode args = mapper.createObjectNode().put("path", "/home/USER1/app.savf").put("dest", "late/sub/app.savf");
    FileDownload.Destination to = FileDownload.destination(args, project);
    try {
      assertThrows(java.io.IOException.class, () -> FileDownload.handle(args, to, linking));
    } catch (UnsupportedOperationException noLinks) {
      assumeTrue(false, "no symbolic links here");
    }
    assertTrue(!Files.exists(elsewhere.resolve("sub")), "no folder made out there");

    FileDownload.Source folding = new FileDownload.Source() {
      @Override public long[] stat(String path) { return new long[] { DATA.length, 0 }; }
      @Override public void get(String path, File local) throws Exception {
        Files.write(local.toPath(), DATA);
        Files.createDirectories(project.toPath().resolve("x.savf"));
      }
    };
    ObjectNode file = mapper.createObjectNode().put("path", "/home/USER1/app.savf").put("dest", "x.savf");
    assertThrows(IllegalArgumentException.class, () -> FileDownload.handle(file, project, folding));
    assertTrue(Files.isDirectory(project.toPath().resolve("x.savf")), "the folder stays a folder");
  }

  @Test
  void dataCompressionGoesIntoSavobj() {
    ObjectNode args = mapper.createObjectNode().put("object", "APPLIB/APPPGM").put("dataCompression", "no");
    assertTrue(ObjectDownload.staging(args, "/home/USER1/x").commands.get(1).endsWith(" DTACPR(*NO)"));
    args.remove("dataCompression");
    assertTrue(!ObjectDownload.staging(args, "/home/USER1/x").commands.get(1).contains("DTACPR"));
    args.put("dataCompression", "*FAST");
    assertThrows(IllegalArgumentException.class, () -> ObjectDownload.staging(args, "/home/USER1/x"));
  }

  /* the compile's own error, at its source line, says why a target failed; the binder's from the joblog */
  @Test
  void aFailedCompileSaysWhyInOneLine() {
    BuildReport.TargetResult target = new BuildReport.TargetResult("APPLIB.APPPGM.PGM.RPGLE", BuildReport.FAILED);
    target.errors = new ArrayList<BuildReport.CompileError>(Arrays.asList(
        error(null, 0, "RNS9310", 50, "Compilation failed."), error("app.pgm.rpgle", 7, "RNF0637", 30, "An operand was expected."),
        error("app.pgm.rpgle", 0, "RNS9308", 50, "Compilation stopped.")));
    assertEquals("app.pgm.rpgle:7:5 RNF0637 An operand was expected. (and 2 more in errors)", target.compileError());

    BuildReport.TargetResult binder = new BuildReport.TargetResult("APPLIB.APPPGM.PGM.RPGLE", BuildReport.FAILED);
    BuildReport.JoblogMessage m = new BuildReport.JoblogMessage();
    m.id = "CPF5D02";
    m.severity = 40;
    m.text = "Program APPPGM not created.";
    binder.joblog = Collections.singletonList(m);
    assertEquals("CPF5D02 Program APPPGM not created.", binder.compileError());
    assertNull(new BuildReport.TargetResult("X", BuildReport.FAILED).compileError());

    ObjectNode report = mapper.createObjectNode().put("success", false);
    report.putArray("targets").addObject().put("target", "APPLIB.APPPGM.PGM.RPGLE").put("status", "failed")
        .put("error", "app.pgm.rpgle:7:5 RNF0637 An operand was expected.");
    assertEquals(": APPLIB.APPPGM.PGM.RPGLE: app.pgm.rpgle:7:5 RNF0637 An operand was expected.", RpcChannel.reason(report));
  }

  private static BuildReport.CompileError error(String file, int line, String id, int severity, String message) {
    BuildReport.CompileError e = new BuildReport.CompileError();
    e.file = file;
    e.line = line;
    e.column = line > 0 ? 5 : 0;
    e.id = id;
    e.severity = severity;
    e.message = message;
    return e;
  }

  @Test
  void protectedLibsFromTheFlagOnlyAdd() {
    assertEquals(Arrays.asList("PROD1", "PROD2"), new ArgParser(new String[] { "--protected-libs", "prod1, prod2,PROD1" }).getProtectedLibs());
    assertThrows(IllegalArgumentException.class, () -> new ArgParser(new String[] { "--protected-libs", "PROD1,TOO-LONG-NAME" }));
    List<String> spec = new ArrayList<String>(Arrays.asList("prod1"));
    assertEquals(Arrays.asList("prod1", "PROD2"), ProtectedLibs.add(spec, Arrays.asList("PROD1", "PROD2")));
    List<String> forwarded = new ArgParser(new String[] { "--remote", "--protected-libs", "PROD1" }).remoteArgs("/r");
    assertTrue(forwarded.containsAll(Arrays.asList("--protected-libs", "PROD1")));
  }

  /* --script: a run_command that would be refused stops MC before SSH; a display command, open_project first, or the flag: not */
  @Test
  void aScriptWhoseRunCommandWouldBeRefusedStopsBeforeConnecting() throws Exception {
    File project = Files.createDirectories(tempDir.resolve("scratch")).toFile();
    File script = tempDir.resolve("steps.ndjson").toFile();
    write(script, "{\"jsonrpc\":\"2.0\",\"id\":1,\"method\":\"build\",\"params\":{}}",
        "{\"jsonrpc\":\"2.0\",\"id\":2,\"method\":\"run_command\",\"params\":{\"command\":\"DLTF FILE(APPLIB/APPSAVF)\"}}");
    ArgParser parser = new ArgParser(new String[] { "--script", script.getPath(), "--project", project.getPath() });
    String refused = RpcChannel.preflight(parser, ProtectedLibs.file(parser));
    assertNotNull(refused);
    assertTrue(refused.contains("request 2") && refused.contains("--protected-libs"), refused);

    assertNull(RpcChannel.preflight(new ArgParser(new String[] { "--script", script.getPath(), "--project", project.getPath(),
        "--protected-libs", "PROD1" }), ProtectedLibs.file(parser)));
    Files.write(new File(project, SpecGenerator.DEFAULT_BASE_NAME).toPath(), "protectedLibs: [PROD1]\n".getBytes(StandardCharsets.UTF_8));
    assertNull(RpcChannel.preflight(parser, ProtectedLibs.file(parser)));
    Files.delete(new File(project, SpecGenerator.DEFAULT_BASE_NAME).toPath());

    write(script, "{\"jsonrpc\":\"2.0\",\"id\":1,\"method\":\"tools/call\",\"params\":{\"name\":\"run_command\",\"arguments\":{\"command\":\"DSPOBJD OBJ(APPLIB/X) OBJTYPE(*FILE) OUTPUT(*PRINT)\"}}}");
    assertNull(RpcChannel.preflight(parser, ProtectedLibs.file(parser)), "a display command needs no protectedLibs");
    write(script, "{\"jsonrpc\":\"2.0\",\"id\":1,\"method\":\"open_project\",\"params\":{\"folder\":\"/elsewhere\"}}",
        "{\"jsonrpc\":\"2.0\",\"id\":2,\"method\":\"run_command\",\"params\":{\"command\":\"DLTF FILE(APPLIB/APPSAVF)\"}}");
    assertNull(RpcChannel.preflight(parser, ProtectedLibs.file(parser)), "that project's spec counts: the server checks");
    write(script, "{\"jsonrpc\": \"2.0\", \"id\": 1,", "  \"method\": \"open_project\",", "  \"params\": {\"folder\": \"/elsewhere\"}}",
        "{\"jsonrpc\":\"2.0\",\"id\":2,\"method\":\"run_command\",\"params\":{\"command\":\"DLTF FILE(APPLIB/APPSAVF)\"}}");
    assertNull(RpcChannel.preflight(parser, ProtectedLibs.file(parser)), "JSON over several lines is read as the server reads it");

    File spec = tempDir.resolve("other.yaml").toFile();
    write(spec, "targets: {}");
    assertEquals(spec, ProtectedLibs.file(new ArgParser(new String[] { "-f", spec.getPath() })), "-f without --project");
  }

  @Test
  void ignoreErrorsTakesMessageIds() {
    assertEquals(Arrays.asList("CPF2105"), CommandExecutor.messageIds(Arrays.asList("cpf2105", "CPF2105"), "ignoreErrors"));
    assertThrows(IllegalArgumentException.class, () -> CommandExecutor.messageIds(Arrays.asList("CPF2105'--"), "ignoreErrors"));
  }

  private static void write(File file, String... lines) throws Exception {
    Files.write(file.toPath(), (String.join("\n", lines) + "\n").getBytes(StandardCharsets.UTF_8));
  }
}
