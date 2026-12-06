package com.github.kraudy.compiler;

import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.FileOutputStream;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.zip.GZIPOutputStream;
import java.util.zip.ZipEntry;
import java.util.zip.ZipOutputStream;

import com.fasterxml.jackson.databind.JsonNode;

/* Shared test helpers and in-memory fakes used across offline unit tests. */
final class TestFakes {

  private TestFakes() {}

  static JsonNode json(String singleQuoted) throws Exception {
    return Mappers.json().readTree(singleQuoted.replace('\'', '"'));
  }

  static BuildSpec deserializeYaml(Path dir, String yamlContent) throws IOException {
    Path file = Files.createTempFile(dir, "spec", ".yaml");
    Files.write(file, yamlContent.getBytes(StandardCharsets.UTF_8));
    return Utilities.deserializeYaml(file.toString());
  }

  /* In-memory FileUpload.Ifs keeping written bytes, folders, UTF-8 tags and symlinks */
  static final class BytesIfs implements FileUpload.Ifs {
    final Map<String, byte[]> files = new LinkedHashMap<String, byte[]>();
    final Set<String> folders = new HashSet<String>();
    final List<String> utf8 = new ArrayList<String>();
    final Map<String, String> links = new HashMap<String, String>();

    private String real(String path) {
      for (Map.Entry<String, String> link : links.entrySet()) {
        if (path.equals(link.getKey()) || path.startsWith(link.getKey() + "/")) {
          return link.getValue() + path.substring(link.getKey().length());
        }
      }
      return path;
    }

    @Override public long[] stat(String path) {
      byte[] bytes = files.get(real(path));
      return bytes == null ? null : new long[] { bytes.length, 0 };
    }

    @Override public boolean isFolder(String path) {
      return folders.contains(real(path));
    }

    @Override public void put(File local, String path) throws Exception {
      files.put(real(path), Files.readAllBytes(local.toPath()));
    }

    @Override public void mkdirs(String path) {
      for (String p = path; p.length() > 1; p = p.substring(0, p.lastIndexOf('/'))) folders.add(p);
    }

    @Override public void utf8(String path) {
      utf8.add(path);
    }

    @Override public String realPath(String path) {
      String real = real(path);
      if (!real.equals(path)) return real;
      return files.containsKey(real) || folders.contains(real) ? real : null;
    }

    @Override public List<String> files(String folder, int max) {
      List<String> under = new ArrayList<String>();
      String root = real(folder);
      for (String path : files.keySet()) {
        if (path.startsWith(root + "/")) under.add(path.substring(root.length() + 1));
      }
      return under;
    }

    @Override public void delete(List<String> paths) {
      for (String path : paths) files.remove(real(path));
    }
  }

  static FileDownload.Source downloadSource(final String expectedPath, final byte[] data, final long reportedSize) {
    return new FileDownload.Source() {
      @Override public long[] stat(String path) {
        return expectedPath == null || expectedPath.equals(path) ? new long[] { reportedSize, 0 } : null;
      }
      @Override public void get(String path, File local) throws Exception {
        Files.write(local.toPath(), data);
      }
    };
  }

  static File zip(Path dir, String name, String... entries) throws Exception {
    File file = dir.resolve(name).toFile();
    try (ZipOutputStream zip = new ZipOutputStream(new FileOutputStream(file))) {
      for (String entry : entries) {
        zip.putNextEntry(new ZipEntry(entry));
        if (!entry.endsWith("/")) zip.write(("-- " + entry + "\n").getBytes(StandardCharsets.UTF_8));
        zip.closeEntry();
      }
    }
    return file;
  }

  static File zipWithContent(Path dir, String name, String... entryAndTextPairs) throws Exception {
    File file = dir.resolve(name).toFile();
    try (ZipOutputStream zip = new ZipOutputStream(new FileOutputStream(file))) {
      for (int i = 0; i < entryAndTextPairs.length; i += 2) {
        zip.putNextEntry(new ZipEntry(entryAndTextPairs[i]));
        zip.write(entryAndTextPairs[i + 1].getBytes(StandardCharsets.UTF_8));
        zip.closeEntry();
      }
    }
    return file;
  }

  /* A ustar header (the reader does not check the checksum) */
  static byte[] tarHeader(String name, long size, char type) {
    byte[] h = new byte[512];
    byte[] n = name.getBytes(StandardCharsets.UTF_8);
    System.arraycopy(n, 0, h, 0, n.length);
    byte[] s = String.format("%011o", size).getBytes(StandardCharsets.US_ASCII);
    System.arraycopy(s, 0, h, 124, s.length);
    h[156] = (byte) type;
    System.arraycopy("ustar".getBytes(StandardCharsets.US_ASCII), 0, h, 257, 5);
    return h;
  }

  static File tgz(Path dir, String name, Object... entries) throws Exception {
    ByteArrayOutputStream tar = new ByteArrayOutputStream();
    for (int i = 0; i < entries.length; i += 2) {
      String entry = (String) entries[i];
      byte[] data = ((String) entries[i + 1]).getBytes(StandardCharsets.UTF_8);
      char type = entry.endsWith("/") ? '5' : entry.startsWith("link:") ? '2' : '0';
      tar.write(tarHeader(entry.replace("link:", ""), type == '0' ? data.length : 0, type));
      if (type == '0') {
        tar.write(data);
        tar.write(new byte[(512 - data.length % 512) % 512]);
      }
    }
    tar.write(new byte[1024]);
    File file = dir.resolve(name).toFile();
    try (GZIPOutputStream out = new GZIPOutputStream(new FileOutputStream(file))) {
      out.write(tar.toByteArray());
    }
    return file;
  }
}
