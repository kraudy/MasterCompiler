package com.github.kraudy.compiler;

import static org.junit.jupiter.api.Assertions.*;

import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import com.github.kraudy.compiler.CompilationPattern.ParamCmd;
import com.github.kraudy.compiler.CompilationPattern.SysCmd;

public class SpecGeneratorTest {

  @TempDir
  Path tempDir;

  @Test
  void scanDiscoversTargetsAndOrdersDependencies() throws Exception {
    // PF
    Path qddssrc = tempDir.resolve("QDDSSRC");
    Files.createDirectories(qddssrc);
    Files.write(qddssrc.resolve("ARTICLE.pf.dds"),
        "     A          R ARTICLER\n".getBytes(StandardCharsets.UTF_8));
    // LF depends on PF via PFILE
    Files.write(qddssrc.resolve("ARTICLE1.lf.dds"),
        "     A          PFILE(ARTICLE)\n".getBytes(StandardCharsets.UTF_8));

    // Module with export
    Path qrpglesrc = tempDir.resolve("QRPGLESRC");
    Files.createDirectories(qrpglesrc);
    Files.write(qrpglesrc.resolve("FAM300.module.rpgle"),
        ("**free\n"
            + "ctl-opt nomain;\n"
            + "dcl-proc GetArtFam export;\n"
            + "  return;\n"
            + "end-proc;\n").getBytes(StandardCharsets.UTF_8));

    // Binder source exports that symbol
    Path qsrvsrc = tempDir.resolve("QSRVSRC");
    Files.createDirectories(qsrvsrc);
    Files.write(qsrvsrc.resolve("FFAMILLY.srvpgm.bnd"),
        ("STRPGMEXP PGMLVL(*CURRENT)\n"
            + "  EXPORT SYMBOL('GETARTFAM')\n"
            + "ENDPGMEXP\n").getBytes(StandardCharsets.UTF_8));

    // Program with F-spec on ARTICLE (file dep) — fixed format col 6 = F
    String fSpec = "     FARTICLE   IF   E           K DISK\n";
    Files.write(qrpglesrc.resolve("ART200.pgm.rpgle"),
        fSpec.getBytes(StandardCharsets.UTF_8));

    SpecGenerator gen = new SpecGenerator(null, false, true);
    BuildSpec spec = gen.generate(tempDir.toString(), "curlib");

    assertTrue(spec.targets.size() >= 4);

    List<String> order = new ArrayList<>();
    for (TargetKey k : spec.targets.keySet()) {
      order.add(k.asString().toUpperCase());
    }

    int pfIdx = indexOfContaining(order, "ARTICLE.PF.DDS");
    int lfIdx = indexOfContaining(order, "ARTICLE1.LF.DDS");
    int modIdx = indexOfContaining(order, "FAM300.MODULE.RPGLE");
    int srvIdx = indexOfContaining(order, "FFAMILLY.SRVPGM.BND");
    int pgmIdx = indexOfContaining(order, "ART200.PGM.RPGLE");

    assertTrue(pfIdx >= 0 && lfIdx >= 0);
    assertTrue(pfIdx < lfIdx, "PF should compile before LF: " + order);

    assertTrue(modIdx >= 0 && srvIdx >= 0);
    assertTrue(modIdx < srvIdx, "Module before srvpgm: " + order);

    assertTrue(pgmIdx >= 0 && pfIdx < pgmIdx, "PF before program: " + order);

    // Srvpgm should have inferred MODULE
    TargetKey srvKey = null;
    for (TargetKey k : spec.targets.keySet()) {
      if (k.getObjectName().equals("FFAMILLY")) {
        srvKey = k;
        break;
      }
    }
    assertNotNull(srvKey);
    BuildSpec.TargetSpec srvSpec = spec.targets.get(srvKey);
    assertTrue(srvSpec.params.containsKey(ParamCmd.MODULE));
    assertTrue(srvSpec.params.get(ParamCmd.MODULE).toUpperCase().contains("FAM300"));

    // Scan injects CHGCURDIR so relative SRCSTMF resolve on IBM i
    assertFalse(spec.before.isEmpty(), "Expected global before with CHGCURDIR");
    assertEquals(SysCmd.CHGCURDIR, spec.before.get(0).getSystemCommand());
    String dir = spec.before.get(0).get(ParamCmd.DIR);
    assertNotNull(dir);
    assertTrue(dir.contains(tempDir.toAbsolutePath().toString())
            || dir.contains(tempDir.toString()),
        "CHGCURDIR should point at scan root: " + dir);
  }

  @Test
  void generatedYamlRoundTrips() throws Exception {
    Path src = tempDir.resolve("QRPGLESRC");
    Files.createDirectories(src);
    Files.write(src.resolve("HELLO.pgm.rpgle"),
        "**free\n".getBytes(StandardCharsets.UTF_8));

    SpecGenerator gen = new SpecGenerator(null, false, false);
    BuildSpec spec = gen.generate(tempDir.toString(), "curlib");

    Path out = tempDir.resolve("generated.yaml");
    SpecWriter.writeToFile(spec, out.toString(), tempDir.toString());

    String yaml = new String(Files.readAllBytes(out), StandardCharsets.UTF_8);
    assertTrue(yaml.contains("before:"), "Generated YAML should include before hooks");
    assertTrue(yaml.toUpperCase().contains("CHGCURDIR"), "Generated YAML should include CHGCURDIR");

    BuildSpec loaded = Utilities.deserializeYaml(out.toString());
    assertEquals(1, loaded.targets.size());
    TargetKey key = loaded.targets.keySet().iterator().next();
    assertEquals("HELLO", key.getObjectName());
    Map<ParamCmd, String> params = loaded.targets.get(key).params;
    assertTrue(params.containsKey(ParamCmd.SRCSTMF));
    assertEquals("*ALL", params.get(ParamCmd.DBGVIEW));
    assertEquals("*EVENTF", params.get(ParamCmd.OPTION));
    assertEquals("*YES", params.get(ParamCmd.REPLACE));
    assertFalse(params.containsKey(ParamCmd.PGM), "identity PGM stays implicit in the target key");
    assertFalse(yaml.contains("\n    command:"), "generated YAML emits params, not command:");
    assertTrue(yaml.contains("# CRTBNDRPG "), "paste-ready command comment");
    assertTrue(yaml.contains("PGM(*CURLIB/HELLO)"));
    assertTrue(yaml.contains("SRCSTMF('") && yaml.contains("HELLO.pgm.rpgle')"));
    assertFalse(yaml.contains("SRCSTMF(''"), "comment uses command-line quotes, not QCMDEXC");

    assertFalse(loaded.before.isEmpty(), "Round-tripped YAML should keep CHGCURDIR before hook");
    assertEquals(SysCmd.CHGCURDIR, loaded.before.get(0).getSystemCommand());
  }

  @Test
  void copyIncludeAttachesToConsumerAndSeedsDiff() throws Exception {
    Path proto = tempDir.resolve("QPROTOSRC");
    Path qrpg = tempDir.resolve("QRPGLESRC");
    Files.createDirectories(proto);
    Files.createDirectories(qrpg);
    Files.write(proto.resolve("ARTICLE.RPGLEINC"),
        ("**free\n"
            + "dcl-pr GetArtDesc varchar(50);\n"
            + "end-pr;\n").getBytes(StandardCharsets.UTF_8));
    Files.write(qrpg.resolve("ART201.pgm.rpgle"),
        ("**free\n"
            + "/copy QPROTOSRC/ARTICLE.RPGLEINC\n"
            + "dsply 'x';\n").getBytes(StandardCharsets.UTF_8));

    BuildSpec spec = new SpecGenerator(null, false, true).generate(tempDir.toString(), "curlib");
    TargetKey art201 = null;
    for (TargetKey k : spec.targets.keySet()) {
      if ("ART201".equals(k.getObjectName())) art201 = k;
    }
    assertNotNull(art201);
    assertEquals(1, spec.targets.size(), "RPGLEINC must not become a target");
    assertFalse(art201.getIncludeFiles().isEmpty(), art201.getIncludeFiles().toString());
    assertTrue(art201.getIncludeFiles().stream()
        .anyMatch(p -> p.toUpperCase().replace('\\', '/').endsWith("/ARTICLE.RPGLEINC")));

    SourceDescriptor des = new SourceDescriptor(null, null, spec.getBaseDirectory(), false, false);
    java.sql.Timestamp baseline = java.sql.Timestamp.valueOf("2099-01-01 00:00:00");
    art201.setLastBuild(baseline);
    art201.setLastEdit(des.latestSourceEdit(art201));
    assertFalse(art201.needsRebuild(), "include older than baseline");

    Path inc = proto.resolve("ARTICLE.RPGLEINC");
    Files.setLastModifiedTime(inc,
        java.nio.file.attribute.FileTime.fromMillis(baseline.getTime() + 5_000L));
    art201.setLastEdit(des.latestSourceEdit(art201));
    assertTrue(art201.needsRebuild(), "newer include must seed ART201");
  }

  @Test
  void emptyTreeThrows() throws Exception {
    SpecGenerator gen = new SpecGenerator(null, false, false);
    assertThrows(IllegalArgumentException.class,
        () -> gen.generate(tempDir.toString(), "curlib"));
  }

  private BuildSpec scanWithDuplicates() throws Exception {
    Path src = tempDir.resolve("QRPGLESRC");
    Files.createDirectories(src);
    for (String file : new String[] { "ORD.pgm.rpgle", "ORD.pgm.sqlrpgle", "INV.pgm.rpgle", "INV.pgm.sqlrpgle", "CUS.pgm.rpgle" }) {
      Files.write(src.resolve(file), "**free\n*inlr = *on;\n".getBytes(StandardCharsets.UTF_8));
    }
    return new SpecGenerator(null, false, false).generate(tempDir.toString(), "curlib");
  }

  @Test
  void duplicateSourcesAreCollectedPerObject() throws Exception {
    BuildSpec spec = scanWithDuplicates();
    assertEquals(2, spec.duplicateSources.size(), spec.duplicateSources.toString());
    assertEquals(2, spec.duplicateSources.get("ORD.PGM").size());
    assertTrue(spec.warnings.stream().noneMatch(w -> w.startsWith("Two sources build")), "not repeated in every report");
  }

  @Test
  void duplicateSourcesAreLoggedOnceNotOnEveryScan() throws Exception {
    BuildSpec first = scanWithDuplicates();
    BuildSpec again = new SpecGenerator(null, false, false).generate(tempDir.toString(), "curlib");
    assertNull(SpecGenerator.logDuplicates(first), "generate already logged them, in one line");
    assertNull(SpecGenerator.logDuplicates(again), "a second scan logs nothing new");
  }

  @Test
  void reportNamesOnlyDuplicatesOfObjectsItBuilt() throws Exception {
    BuildSpec spec = scanWithDuplicates();
    List<BuildReport.TargetResult> targets = java.util.Arrays.asList(
        new BuildReport.TargetResult("ROBKRAUDY1.ORD.PGM.SQLRPGLE", BuildReport.BUILT),
        new BuildReport.TargetResult("ROBKRAUDY1.ORD.PGM.RPGLE", BuildReport.BUILT),
        new BuildReport.TargetResult("ROBKRAUDY1.INV.PGM.RPGLE", BuildReport.SKIPPED),
        new BuildReport.TargetResult("ROBKRAUDY1.CUS.PGM.RPGLE", BuildReport.BUILT));
    List<String> warnings = MasterCompiler.reportWarnings(spec, targets);
    assertEquals(1, warnings.size(), warnings.toString());
    assertTrue(warnings.get(0).startsWith("Two sources build ORD *PGM: "), warnings.get(0));
    assertTrue(MasterCompiler.reportWarnings(spec, new java.util.ArrayList<BuildReport.TargetResult>()).isEmpty(),
        "nothing built: no duplicate warning");
  }

  @Test
  void tobiConverterPrefersExactCaseMatchOverCaseInsensitiveCollision(@TempDir Path dir) throws Exception {
    Path lower = dir.resolve("foo.rpgle");
    Path upper = dir.resolve("FOO.RPGLE");
    Files.write(lower, "**free\nreturn;\n".getBytes(StandardCharsets.UTF_8));
    Files.write(upper, "**free\nreturn;\n".getBytes(StandardCharsets.UTF_8));
    if (Files.isSameFile(lower, upper)) return;  // case-insensitive filesystem: no collision possible

    Files.write(dir.resolve("Rules.mk"), "FOO.PGM: foo.rpgle\n".getBytes(StandardCharsets.UTF_8));
    BuildSpec lowerSpec = new TobiConverter(false).convert(dir.toString(), null);
    TargetKey lowerKey = lowerSpec.targets.keySet().iterator().next();
    assertEquals("foo.rpgle", lowerKey.getStreamFile());

    Files.write(dir.resolve("Rules.mk"), "FOO.PGM: FOO.RPGLE\n".getBytes(StandardCharsets.UTF_8));
    BuildSpec upperSpec = new TobiConverter(false).convert(dir.toString(), null);
    TargetKey upperKey = upperSpec.targets.keySet().iterator().next();
    assertEquals("FOO.RPGLE", upperKey.getStreamFile());
  }

  private static int indexOfContaining(List<String> order, String fragment) {
    for (int i = 0; i < order.size(); i++) {
      if (order.get(i).contains(fragment)) return i;
    }
    return -1;
  }
}
