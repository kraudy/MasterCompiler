package com.github.kraudy.compiler;

import static org.junit.jupiter.api.Assertions.*;

import java.nio.file.Files;
import java.nio.file.Path;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import com.fasterxml.jackson.databind.node.ObjectNode;

public class FileDownloadTest {

  @Test
  void downloadIsExactAndStaysInResults(@TempDir Path tempDir) throws Exception {
    byte[] data = { 0x00, (byte) 0xC1, (byte) 0xFF, 0x0A, 0x25 };
    FileDownload.Source source = TestFakes.downloadSource("/home/U/probe.bin", data, data.length);
    ObjectNode args = Mappers.json().createObjectNode().put("path", "/home/U/probe.bin");
    ObjectNode result = FileDownload.handle(args, tempDir.toFile(), source);
    assertArrayEquals(data, Files.readAllBytes(tempDir.resolve(".mc/results/probe.bin")));
    assertEquals(".mc/results/probe.bin", result.path("file").asText());
    assertEquals(5, result.path("bytes").asLong());

    args.put("name", "../escape.bin");
    assertThrows(IllegalArgumentException.class, () -> FileDownload.handle(args, tempDir.toFile(), source));
    args.remove("name");
    args.put("path", "/home/U/missing.bin");
    assertThrows(IllegalArgumentException.class, () -> FileDownload.handle(args, tempDir.toFile(), source));

    FileDownload.Source shortCopy = TestFakes.downloadSource(null, data, 99);
    args.put("path", "/home/U/other.bin");
    assertThrows(IllegalStateException.class, () -> FileDownload.handle(args, tempDir.toFile(), shortCopy));
    assertFalse(Files.exists(tempDir.resolve(".mc/results/other.bin")), "nothing under its name");
  }
}
