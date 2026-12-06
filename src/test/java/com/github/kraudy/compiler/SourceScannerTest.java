package com.github.kraudy.compiler;

import static org.junit.jupiter.api.Assertions.*;

import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import com.github.kraudy.compiler.SourceScanner.CandidateSource;

public class SourceScannerTest {

  @TempDir
  Path tempDir;

  @Test
  void findsRecognizedSourcesAndSkipsOthers() throws Exception {
    Path qrpg = tempDir.resolve("QRPGLESRC");
    Files.createDirectories(qrpg);
    Files.write(qrpg.resolve("HELLO.pgm.rpgle"), "x".getBytes(StandardCharsets.UTF_8));
    Files.write(qrpg.resolve("SRV_MSG_P.include.RPGLE"), "dcl-pr x;".getBytes(StandardCharsets.UTF_8));
    Files.write(qrpg.resolve("notes.md"), "skip".getBytes(StandardCharsets.UTF_8));
    Files.write(tempDir.resolve("build.yaml"), "targets: {}".getBytes(StandardCharsets.UTF_8));

    SourceScanner scanner = new SourceScanner(null, false);
    List<CandidateSource> found = scanner.scan(tempDir.toString());

    assertEquals(1, found.size());
    assertEquals("HELLO.pgm.rpgle", found.get(0).fileName);
    assertEquals("QRPGLESRC/HELLO.pgm.rpgle", found.get(0).relativePath);
  }

  @Test
  void followsFileSymlinksButSkipsDirectorySymlinks(@TempDir Path external) throws Exception {
    Path realFile = external.resolve("LINKED.pgm.rpgle");
    Files.write(realFile, "x".getBytes(StandardCharsets.UTF_8));
    Path realSubDir = Files.createDirectories(external.resolve("sub"));
    Files.write(realSubDir.resolve("INDIR.pgm.rpgle"), "x".getBytes(StandardCharsets.UTF_8));

    Path qrpg = Files.createDirectories(tempDir.resolve("QRPGLESRC"));
    try {
      Files.createSymbolicLink(qrpg.resolve("LINKED.pgm.rpgle"), realFile);
      Files.createSymbolicLink(tempDir.resolve("linked_dir"), realSubDir);
    } catch (UnsupportedOperationException | java.io.IOException e) {
      org.junit.jupiter.api.Assumptions.assumeTrue(false, "symlinks unavailable: " + e.getMessage());
    }

    List<CandidateSource> found = new SourceScanner(null, false).scan(tempDir.toString());
    assertEquals(1, found.size(), found.toString());
    assertEquals("QRPGLESRC/LINKED.pgm.rpgle", found.get(0).relativePath);
  }
}
