package com.github.kraudy.compiler;

import static org.junit.jupiter.api.Assertions.*;

import java.io.File;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.List;
import java.util.Map;
import java.util.regex.Pattern;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import com.fasterxml.jackson.databind.node.ObjectNode;
import com.github.kraudy.compiler.CompilationPattern.ObjectType;

/* MCP server tool guards, routing rules, build progress/report summaries, and signature checks. */
public class McpServerTest {

  @Test
  void impactChecksPresenceOnlyWhereTheObjectNameIsTheTargetName() {
    for (ObjectType type : Arrays.asList(ObjectType.PGM, ObjectType.SRVPGM, ObjectType.MODULE, ObjectType.DSPF, ObjectType.BNDDIR)) {
      assertTrue(McpServer.PRESENCE_CHECKED.contains(type), type.name());
    }
    for (ObjectType type : Arrays.asList(ObjectType.FUNCTION, ObjectType.PROCEDURE, ObjectType.ALIAS, ObjectType.TABLE)) {
      assertFalse(McpServer.PRESENCE_CHECKED.contains(type), type.name());
    }
  }

  @Test
  void bindingDirectoriesAreNotImpactedDependents() {
    assertEquals("bindingDirectories", McpServer.impactList(new TargetKey("CURLIB.MCDDEMO.BNDDIR.BNDDIR"), false));
    assertEquals("dependents", McpServer.impactList(new TargetKey("CURLIB.MCDHELLO.PGM.SQLRPGLE"), false));
    assertEquals("targets", McpServer.impactList(new TargetKey("CURLIB.MCDDEMO.BNDDIR.BNDDIR"), true), "asked about it");
  }

  @Test
  void spooledFileDataPointsAtTheSpoolTool() {
    boolean routed = false;
    for (Map.Entry<Pattern, String> route : McpServer.SQL_ROUTES.entrySet()) {
      if (route.getKey().matcher("select * from table(systools.spooled_file_data(job_name => 'x'))").find()) {
        routed = route.getValue().contains("spool tool");
      }
    }
    assertTrue(routed);
  }

  @Test
  void runCommandProgressIsFollowedByItsId() {
    BuildProgress command = BuildProgress.command("c1");
    command.running("CALL PGM(HANGS)", "command", null, 0);
    ObjectNode json = command.toJson();
    assertEquals("c1", json.path("buildId").asText(), json.toString());
    assertEquals("run_command", json.path("tool").asText());
    assertEquals("CALL PGM(HANGS)", json.path("running").path("command").asText());
  }

  @Test
  void aBuiltTargetsMessagesAreDiagnosticsNotErrors() {
    BuildReport.TargetResult built = result(BuildReport.BUILT, 30);
    assertEquals("1 diagnostic, max severity 30", BuildReport.messageCount(built));

    BuildReport.TargetResult failed = result(BuildReport.FAILED, 30, 40);
    assertEquals("2 errors, max severity 40", BuildReport.messageCount(failed));
  }

  @Test
  void theLedgerKnowsWhatThisProjectBuiltAlsoWhenAHookFailedAfter(@TempDir File project) {
    BuildReport built = new BuildReport();
    BuildReport.TargetResult ok = built.add("DEVLIB.A.PGM.RPGLE", BuildReport.BUILT);
    ok.compiled = true;
    BuildReport.TargetResult hook = built.add("DEVLIB.B.PGM.RPGLE", BuildReport.FAILED);
    hook.compiled = true;
    FormerTargets.update(project, built);

    BuildReport plan = new BuildReport();
    plan.dryRun = true;
    plan.add("DEVLIB.A.PGM.RPGLE", BuildReport.PLANNED).existed = true;
    plan.add("DEVLIB.B.PGM.RPGLE", BuildReport.PLANNED).existed = true;
    plan.add("DEVLIB.C.PGM.RPGLE", BuildReport.PLANNED).existed = true;
    plan.add("DEVLIB.D.PGM.RPGLE", BuildReport.PLANNED).existed = false;
    assertEquals(Collections.singletonList("DEVLIB.C.PGM"), FormerTargets.foreign(project, plan));
  }

  @Test
  void callersOnAnOldSignatureAreFound() {
    for (int separator : new int[] { 0, 1 }) {
      byte[] current = sigBytes(separator, 0x11, 0x22);
      assertTrue(SignatureCheck.bound(current, 2, sig(0x11)));
      assertTrue(SignatureCheck.bound(current, 2, sig(0x22)), "a signature the binder source kept is still valid");
      assertFalse(SignatureCheck.bound(current, 2, sig(0x33)), "bound to a signature it no longer has");
      assertFalse(SignatureCheck.bound(current, 2, shifted(0x11, 0x22)), "not a window across two signatures");
    }
    assertTrue(SignatureCheck.bound(sigBytes(0, 0x11), 1, sig(0x11)));
    assertEquals("UPDPGM PGM(LIB1/MCDHELLO) MODULE(*NONE)", String.format(SignatureCheck.REBIND.get("*PGM"), "LIB1", "MCDHELLO"));
    assertEquals("UPDSRVPGM SRVPGM(LIB1/X) MODULE(*NONE)", String.format(SignatureCheck.REBIND.get("*SRVPGM"), "LIB1", "X"));
  }

  @Test
  void onlyBuiltServiceProgramsAreChecked() {
    List<BuildReport.TargetResult> targets = Arrays.asList(
        new BuildReport.TargetResult("LIB1.MCDHELLO.PGM.SQLRPGLE", BuildReport.BUILT),
        new BuildReport.TargetResult("LIB1.MCDCALC.SRVPGM.RPGLE", BuildReport.FAILED));
    assertTrue(SignatureCheck.check(null, targets).isEmpty(), "no service program built: no query at all");
  }

  private static BuildReport.TargetResult result(String status, int... severities) {
    BuildReport.TargetResult t = new BuildReport.TargetResult("ROBKRAUDYB.SRV_MSG.SRVPGM.BND", status);
    t.errors = new ArrayList<BuildReport.CompileError>();
    for (int severity : severities) {
      BuildReport.CompileError e = new BuildReport.CompileError();
      e.severity = severity;
      t.errors.add(e);
    }
    return t;
  }

  private static byte[] sig(int fill) {
    byte[] s = new byte[SignatureCheck.SIGNATURE_BYTES];
    Arrays.fill(s, (byte) fill);
    return s;
  }

  private static byte[] sigBytes(int separator, int... fills) {
    int stride = SignatureCheck.SIGNATURE_BYTES + separator;
    byte[] all = new byte[fills.length * stride - separator];
    for (int i = 0; i < fills.length; i++) System.arraycopy(sig(fills[i]), 0, all, i * stride, SignatureCheck.SIGNATURE_BYTES);
    return all;
  }

  private static byte[] shifted(int first, int second) {
    byte[] s = sig(second);
    s[0] = (byte) first;
    return s;
  }
}
