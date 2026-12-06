package com.github.kraudy.compiler;

import static org.junit.jupiter.api.Assertions.*;

import java.io.File;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Arrays;
import java.util.Collections;
import java.util.List;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.TimeUnit;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.ObjectNode;

/* Protected libraries, read-only CL commands, and sign-on budget guards. */
public class ProtectedLibsTest {
  private static final List<String> PROTECTED = Arrays.asList("PRODLIB");

  @AfterEach
  void noBudget() {
    SignOnBudget.reset();
  }

  @Test
  void protectedLibsGoInTheSpecElseMcBase(@TempDir Path dir) throws Exception {
    Path scanned = Files.createDirectories(dir.resolve("scanned"));
    File base = ProtectedLibs.file(scanned.toFile(), null);
    assertEquals(new File(scanned.toFile(), "mc-base.yaml"), base);
    assertTrue(ProtectedLibs.read(base).isEmpty());
    String how = ProtectedLibs.howToSet(base);
    assertTrue(how.contains(base.getAbsolutePath()) && how.contains("(create the file)"), how);
    assertTrue(how.contains("protectedLibs: [PRODLIB1, PRODLIB2]"), how);
    assertTrue(how.contains("run_command refuses until the list is set"), how);

    Files.write(scanned.resolve("mc-base.yaml"), "curlib: DEVLIB\nprotectedLibs: [prod1, PROD2]\n".getBytes());
    assertEquals(Arrays.asList("PROD1", "PROD2"), ProtectedLibs.read(base));
    assertFalse(ProtectedLibs.howToSet(base).contains("create the file"));

    Path spec = Files.createDirectories(dir.resolve("spec"));
    Files.write(spec.resolve("build.yaml"), "targets: {}\n".getBytes());
    assertEquals(new File(spec.toFile(), "build.yaml"), ProtectedLibs.file(spec.toFile(), null));
    assertEquals(new File(spec.toFile(), "tobi.yaml"), ProtectedLibs.file(spec.toFile(), "tobi.yaml"));
    Path tobi = Files.createDirectories(dir.resolve("tobi"));
    Files.write(tobi.resolve("Rules.mk"), new byte[0]);
    assertNull(ProtectedLibs.file(tobi.toFile(), null));
    assertTrue(ProtectedLibs.howToSet(null).contains("--generate-only"));
    String pc = ProtectedLibs.howToSet("C:\\repos\\lennon\\mc-base.yaml", true);
    assertTrue(pc.contains("to C:\\repos\\lennon\\mc-base.yaml: protectedLibs"), pc);
  }

  @Test
  void protectedLibsReadsBaseOverlayWithoutSources(@TempDir Path dir) throws Exception {
    Path base = dir.resolve("mc-base.yaml");
    Files.write(base, "protectedLibs: [PRODLIB]\nbefore:\n  - Cmd: ADDLIBLE LIB(DEVLIB)\n".getBytes(StandardCharsets.UTF_8));
    assertEquals(Collections.singletonList("PRODLIB"), ProtectedLibs.read(ProtectedLibs.file(dir.toFile(), null)));
    BuildSpec overlay = Utilities.deserializeOverlay(base.toString());
    assertEquals(Collections.singletonList("PRODLIB"), overlay.protectedLibs);
    assertEquals(1, overlay.before.size());

    Path broken = dir.resolve("broken-base.yaml");
    Files.write(broken, "protectedLibs: [PRODLIB]\nbefore:\n  - NOT_A_COMMAND\n".getBytes(StandardCharsets.UTF_8));
    assertThrows(RuntimeException.class, () -> Utilities.deserializeOverlay(broken.toString()));
  }

  @Test
  void doctorAndNextStepsMentionProtectedLibs(@TempDir Path project) throws Exception {
    Files.write(project.resolve("build.yaml"), "protectedLibs: [PRODLIB]\ntargets: {}\n".getBytes());
    ArgParser parser = new ArgParser(new String[] { "--doctor", "--project", project.toString() });
    parser.validate();
    assertTrue(ConnectionDoctor.protectedLibs(parser).startsWith("PRODLIB ("), ConnectionDoctor.protectedLibs(parser));
    Files.write(project.resolve("build.yaml"), "targets: {}\n".getBytes());
    assertTrue(ConnectionDoctor.protectedLibs(parser).startsWith("NOT SET"), ConnectionDoctor.protectedLibs(parser));
    assertTrue(NextSteps.text(null).contains("protectedLibs: [PRODLIB1, PRODLIB2]"));
  }

  @Test
  void displayCommandsMayNameProtectedLibraries() {
    assertNull(ReadOnlyCommands.check("DSPFFD FILE(PRODLIB/ARTICLE) OUTPUT(*PRINT)", "DEVLIB", PROTECTED));
    assertNull(ReadOnlyCommands.check("QSYS/DSPDBR FILE(PRODLIB/ARTICLE) OUTPUT(*OUTFILE) OUTFILE(*CURLIB/DBR)", "DEVLIB", PROTECTED));
    assertNull(ReadOnlyCommands.check("DSPFD FILE(PRODLIB/X) TYPE(*ATR) OUTPUT(*OUTFILE) OUTFILE(devlib/fd)", "DEVLIB", PROTECTED));
    assertNull(ReadOnlyCommands.check("DSPPGMREF PGM(PRODLIB/*ALL) OUTPUT(*OUTFILE) OUTFILE(QTEMP/REFS)", "DEVLIB", PROTECTED));
    assertNull(ReadOnlyCommands.check("DSPOBJD OBJ(PRODLIB/*ALL) OBJTYPE(*ALL) DETAIL(*FULL) OUTPUT(*PRINT)", "DEVLIB", PROTECTED));
  }

  @Test
  void anOutfileOutsideTheCurrentLibraryOrAPositionalParameterIsRefused() {
    assertNotNull(ReadOnlyCommands.check("DSPFFD FILE(PRODLIB/A) OUTPUT(*OUTFILE) OUTFILE(PRODLIB/X)", "DEVLIB", PROTECTED));
    assertNotNull(ReadOnlyCommands.check("DSPFFD FILE(PRODLIB/A) OUTPUT(*OUTFILE) OUTFILE(X)", "DEVLIB", PROTECTED), "unqualified: *LIBL");
    assertNotNull(ReadOnlyCommands.check("DSPFFD PRODLIB/A *OUTFILE PRODLIB/X", "DEVLIB", PROTECTED), "positional");
    assertNotNull(ReadOnlyCommands.check("DSPFFD FILE(PRODLIB/A) OUTFILE(*CURLIB/X) OUTFILE(PRODLIB/X)", "DEVLIB", PROTECTED), "twice");
    assertNotNull(ReadOnlyCommands.check("DSPFFD FILE(PRODLIB/A) OUTPUT(*OUTFILE) OUTFILE(*CURLIB/X)", "PRODLIB", PROTECTED),
        "the current library is protected");
    assertFalse(ReadOnlyCommands.isOne("CLRPFM FILE(PRODLIB/A)"));
    assertFalse(ReadOnlyCommands.isOne("MYLIB/DSPFFD FILE(PRODLIB/A)"), "a command of that name in another library");
    assertTrue(ReadOnlyCommands.isOne("dspffd file(PRODLIB/A)"));
    assertFalse(ReadOnlyCommands.isOne("*LIBL/DSPFFD FILE(PRODLIB/A)"), "the library list could find another DSPFFD");
    assertEquals("QSYS/DSPFFD FILE(PRODLIB/A)", ReadOnlyCommands.fromQsys("dspffd FILE(PRODLIB/A)"));
  }

  @Test
  void keywordsKeepQuotesAndNestedParentheses() {
    assertEquals("'A (B)' C", ReadOnlyCommands.keywords(" TEXT('A (B)' C) X(1)").get("TEXT"));
    assertNull(ReadOnlyCommands.keywords(" TEXT('A"));
  }

  @Test
  void theBudgetRefusesTheSignOnAfterTheLast() {
    SignOnBudget.limit(2);
    SignOnBudget.take("SSH");
    SignOnBudget.take("the build connection");
    SignOnBudget.Exhausted e = assertThrows(SignOnBudget.Exhausted.class, () -> SignOnBudget.take("a 5250 sign-on"));
    assertTrue(e.getMessage().contains("SSH; the build connection"), e.getMessage());
    assertEquals(0, SignOnBudget.status().path("left").asInt());
  }

  @Test
  void mcOnTheIbmiAsksThePcThatKeepsTheCount() throws Exception {
    SignOnBudget.limit(1);
    CompletableFuture<String> sent = new CompletableFuture<String>();
    SignOnBudget.askPc(sent::complete);
    CompletableFuture<Void> asked = CompletableFuture.runAsync(() -> SignOnBudget.take("build connection"));
    JsonNode request = Mappers.json().readTree(sent.get(5, TimeUnit.SECONDS));
    assertEquals(SignOnBudget.METHOD, request.path("method").asText());
    SignOnBudget.askPc(null);
    ObjectNode answer = SignOnBudget.decide(request);
    assertTrue(answer.path("result").path("allowed").asBoolean());
    assertTrue(SignOnBudget.isAnswerId(answer), "a client's message with this id is never passed on to MC");
    assertTrue(SignOnBudget.answer(answer));
    asked.get(5, TimeUnit.SECONDS);
    assertFalse(SignOnBudget.decide(request).path("result").path("allowed").asBoolean(), "the budget is spent");
  }
}
