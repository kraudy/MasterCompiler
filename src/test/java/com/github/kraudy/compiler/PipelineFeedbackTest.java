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
  void destNeverLeavesTheProjectNorGoesIntoGit() throws Exception {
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

  /* a symbolic link in the project that leads out of it: refused, nothing written out there */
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
    ObjectNode result = FileDownload.handleStaged(args, "/home/USER1/.mc-stage-1.txt", tempDir.toFile(), SOURCE);
    assertEquals("out/APPLIB_APPPGM.savf", result.path("file").asText());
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
