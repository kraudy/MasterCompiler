package com.github.kraudy.compiler;

import static org.junit.jupiter.api.Assertions.*;

import java.io.File;
import java.io.FileOutputStream;
import java.lang.reflect.Proxy;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.Timestamp;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.function.Function;
import java.util.zip.ZipEntry;
import java.util.zip.ZipOutputStream;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.ibm.as400.access.CharConverter;

/* PASE / IFS deploy feedback: Qshell output in run_command, ifs_read and ifs_list, upload_file's text files and LF */
class PaseDeployFeedbackTest {
  private static final ObjectMapper mapper = new ObjectMapper();

  @TempDir
  Path dir;

  /* A connection whose answers come from 'rows' by the statement's text; every QCMDEXC command is kept in 'commands' */
  static Connection connection(Function<String, List<Object[]>> rows, List<String> commands) {
    return (Connection) Proxy.newProxyInstance(Connection.class.getClassLoader(), new Class<?>[] { Connection.class }, (c, m, a) -> {
      if (!m.getName().equals("prepareStatement")) return null;
      String sql = (String) a[0];
      Map<Integer, Object> params = new HashMap<Integer, Object>();
      return Proxy.newProxyInstance(PreparedStatement.class.getClassLoader(), new Class<?>[] { PreparedStatement.class }, (p, n, b) -> {
        switch (n.getName()) {
          case "setString": params.put((Integer) b[0], b[1]); return null;
          case "execute":
            if (sql.contains("QCMDEXC")) commands.add((String) params.get(1));
            return false;
          case "executeQuery": return results(rows.apply(sql + " " + params.get(1)));
          default: return null;
        }
      });
    });
  }

  static ResultSet results(List<Object[]> rows) {
    int[] at = { -1 };
    return (ResultSet) Proxy.newProxyInstance(ResultSet.class.getClassLoader(), new Class<?>[] { ResultSet.class }, (r, m, a) -> {
      switch (m.getName()) {
        case "next": return ++at[0] < rows.size();
        case "getString": return (String) rows.get(at[0])[(Integer) a[0] - 1];
        case "getLong": return ((Number) rows.get(at[0])[(Integer) a[0] - 1]).longValue();
        case "getInt": return ((Number) rows.get(at[0])[(Integer) a[0] - 1]).intValue();
        case "getTimestamp": return (Timestamp) rows.get(at[0])[(Integer) a[0] - 1];
        default: return null;
      }
    });
  }

  /* IFS_OBJECT_STATISTICS's row: path, type, size, CCSID, FILE_ACCESS, owner, changed, link */
  private static Object[] stat(String path, String type, long size, int ccsid, String access) {
    return new Object[] { path, type, size, ccsid, access, "USER1", Timestamp.valueOf("2026-12-01 10:00:00"), null };
  }

  private static IfsFiles.Bytes bytes(byte[] file) {
    return (path, size, from, max) -> Arrays.copyOfRange(file, (int) from, (int) Math.min(file.length, from + max));
  }

  @Test
  void utf8BytesAreReadAsUtf8WhateverTheTagSays() throws Exception {
    IfsFiles.Text text = IfsFiles.decode("año: ñandú\n".getBytes(StandardCharsets.UTF_8), 284);
    assertEquals("año: ñandú\n", text.text);
    assertTrue(text.how.contains("tagged 284"), text.how);
    IfsFiles.Text ebcdic = IfsFiles.decode(new CharConverter(37).stringToByteArray("HELLO WORLD"), 37);
    assertEquals("HELLO WORLD", ebcdic.text);
    assertEquals("CCSID 37", ebcdic.how);
    byte[] cut = Arrays.copyOf("ab ñ".getBytes(StandardCharsets.UTF_8), 4);  // a window that ends inside the ñ
    assertEquals("ab ", IfsFiles.decode(cut, 0, true, 819).text);
    /* a whole file: every byte counts, none taken for a cut character */
    assertEquals("A", IfsFiles.decode(new CharConverter(37).stringToByteArray("A"), 37).text);
    IfsFiles.Text latin = IfsFiles.decode("café".getBytes(StandardCharsets.ISO_8859_1), 819);
    assertEquals("café", latin.text);
    assertEquals("CCSID 819", latin.how);
  }

  @Test
  void aFileIsReadByLinesOrByItsTail() throws Exception {
    byte[] file = "one\r\ntwo\nthree\nfour\nfive\n".getBytes(StandardCharsets.UTF_8);
    Connection c = connection(sql -> Collections.singletonList(stat("/home/u/app/run.log", "*STMF", file.length, 819, "000081A4")),
        new ArrayList<String>());
    ObjectNode first = IfsFiles.read(c, mapper.createObjectNode().put("path", "/home/u/app/run.log").put("maxLines", 2), bytes(file));
    assertEquals("one\ntwo\n", first.path("text").asText());
    assertEquals(5, first.path("lines").asInt());
    assertEquals("startLine: 3", first.path("next").asText());
    ObjectNode tail = IfsFiles.read(c, mapper.createObjectNode().put("path", "/home/u/app/run.log").put("tail", 2), bytes(file));
    assertEquals("four\nfive\n", tail.path("text").asText());
    assertFalse(tail.has("next"));
    assertThrows(IllegalArgumentException.class, () -> IfsFiles.read(c, mapper.createObjectNode().put("path", "run.log"), bytes(file)));

    Connection folder = connection(sql -> Collections.singletonList(stat("/home/u/app", "*DIR", 8192, 37, "000041ED")),
        new ArrayList<String>());
    IllegalArgumentException e = assertThrows(IllegalArgumentException.class,
        () -> IfsFiles.read(folder, mapper.createObjectNode().put("path", "/home/u/app"), bytes(file)));
    assertTrue(e.getMessage().contains("ifs_list"), e.getMessage());
  }

  @Test
  void symbolicLinksAreFollowed() throws Exception {
    byte[] file = "int x;\n".getBytes(StandardCharsets.UTF_8);
    Map<String, Object[]> ifs = new HashMap<String, Object[]>();
    Object[] link = stat("/usr/include/a.h", "*SYMLNK", 0, 37, "0000A1FF");
    link[7] = "../real/./a.h";
    ifs.put("/usr/include/a.h", link);
    ifs.put("/usr/include/../real/./a.h", stat("/usr/include/../real/./a.h", "*STMF", file.length, 819, "000081A4"));
    Connection c = connection(sql -> {
      Object[] row = ifs.get(sql.substring(sql.lastIndexOf(' ') + 1));
      return row == null ? Collections.<Object[]>emptyList() : Collections.singletonList(row);
    }, new ArrayList<String>());
    ObjectNode read = IfsFiles.read(c, mapper.createObjectNode().put("path", "/usr/include/a.h"), bytes(file));
    assertEquals("/usr/include/../real/./a.h", read.path("linkTo").asText(), "the system resolves .. (a linked folder's)");
    assertEquals("int x;\n", read.path("text").asText());
  }

  /* A file larger than the window: a tail reads its end, from a line's start even when the window cuts a character */
  @Test
  void aTailOfALargeFileStartsAtALine() throws Exception {
    StringBuilder text = new StringBuilder();
    while (text.length() < IfsFiles.WINDOW + 100) text.append("línea ñ ").append(text.length()).append('\n');
    text.append("last one\n");
    byte[] file = text.toString().getBytes(StandardCharsets.UTF_8);
    Connection c = connection(sql -> Collections.singletonList(stat("/home/u/app/big.log", "*STMF", file.length, 37, "000081A4")),
        new ArrayList<String>());
    ObjectNode tail = IfsFiles.read(c, mapper.createObjectNode().put("path", "/home/u/app/big.log").put("tail", 2), bytes(file));
    assertTrue(tail.path("decodedAs").asText().startsWith("UTF-8"), tail.path("decodedAs").asText());
    assertTrue(tail.path("text").asText().endsWith("\nlast one\n"), tail.path("text").asText());
    assertTrue(tail.path("text").asText().startsWith("línea ñ "), tail.path("text").asText());
    assertTrue(tail.has("window"));
  }

  /* A file one byte over the window: its last byte is read too */
  @Test
  void aTailOfAFileOneByteOverTheWindowHasItsLastLine() throws Exception {
    byte[] file = new byte[IfsFiles.WINDOW + 1];
    Arrays.fill(file, (byte) 'x');
    file[file.length - 2] = '\n';
    file[file.length - 1] = 'Z';
    Connection c = connection(sql -> Collections.singletonList(stat("/home/u/app/edge.log", "*STMF", file.length, 1208, "000081A4")),
        new ArrayList<String>());
    ObjectNode tail = IfsFiles.read(c, mapper.createObjectNode().put("path", "/home/u/app/edge.log").put("tail", 1), bytes(file));
    assertEquals("Z\n", tail.path("text").asText());
  }

  /* A UTF-8 NEL (C2 85) just before the window: the line after it is whole, not taken for a fragment */
  @Test
  void aLineEndCutByTheWindowStaysALineEnd() throws Exception {
    byte[] file = new byte[3 + 2 + IfsFiles.WINDOW];
    Arrays.fill(file, (byte) 'y');
    file[0] = 'a';
    file[1] = 'b';
    file[2] = 'c';
    file[3] = (byte) 0xC2;
    file[4] = (byte) 0x85;
    Connection c = connection(sql -> Collections.singletonList(stat("/home/u/app/nel.log", "*STMF", file.length, 1208, "000081A4")),
        new ArrayList<String>());
    ObjectNode tail = IfsFiles.read(c, mapper.createObjectNode().put("path", "/home/u/app/nel.log").put("tail", 1), bytes(file));
    assertEquals(1, tail.path("tail").asInt());
    assertTrue(tail.path("text").asText().startsWith("yyyy"), tail.toString().substring(0, 200));
  }

  /* A connection for QshOutput.byJob: RMVLNK fails or not, the job answers or not */
  private static Connection job(boolean rmvlnkFails, boolean valid) {
    return (Connection) Proxy.newProxyInstance(Connection.class.getClassLoader(), new Class<?>[] { Connection.class }, (c, m, a) -> {
      if (m.getName().equals("isValid")) return valid;
      if (!m.getName().equals("prepareStatement")) return null;
      return Proxy.newProxyInstance(PreparedStatement.class.getClassLoader(), new Class<?>[] { PreparedStatement.class }, (p, n, b) -> {
        if (n.getName().equals("execute")) {
          if (rmvlnkFails) throw new java.sql.SQLException("CPFA0A9 or another failure");
          return false;
        }
        return null;
      });
    });
  }

  @Test
  void theJobDeletesTheFileAndAFailureIsSaid() throws Exception {
    List<String> fallback = new ArrayList<String>();
    QshOutput.byJob(job(false, true), fallback::add).delete("/tmp/x");
    assertThrows(java.sql.SQLException.class, () -> QshOutput.byJob(job(true, true), fallback::add).delete("/tmp/x"),
        "not deleted while the job answers: an error close says");
    assertTrue(fallback.isEmpty(), "no other connection while the job answers");
    QshOutput.byJob(job(true, false), fallback::add).delete("/tmp/x");
    assertEquals(Arrays.asList("/tmp/x"), fallback, "the job is gone: the IFS access");

    /* no file found to read (Qshell did not run, or the file could not be seen): it is deleted all the same */
    List<String> deleted = new ArrayList<String>();
    List<String> commands = new ArrayList<String>();
    Connection none = connection(sql -> Collections.<Object[]>emptyList(), commands);
    QshOutput qsh = QshOutput.start(none);
    ObjectNode unread = mapper.createObjectNode();
    qsh.read(none, bytes(new byte[0]), Collections.<BuildReport.JoblogMessage>emptyList(), unread);
    assertTrue(unread.path("outputNotRead").asText().contains(qsh.file), unread.toString());
    assertTrue(qsh.close(none, deleted::add));
    assertEquals(Arrays.asList(qsh.file), deleted);
  }

  /* tail with lines too long for the answer: the last ones, not the first ones of those asked */
  @Test
  void aTailThatDoesNotFitKeepsTheEnd() throws Exception {
    StringBuilder text = new StringBuilder();
    char[] wide = new char[1500];
    Arrays.fill(wide, 'x');
    for (int i = 1; i <= 100; i++) text.append(i).append(' ').append(wide).append('\n');
    byte[] file = text.toString().getBytes(StandardCharsets.UTF_8);
    Connection c = connection(sql -> Collections.singletonList(stat("/home/u/app/wide.log", "*STMF", file.length, 1208, "000081A4")),
        new ArrayList<String>());
    ObjectNode tail = IfsFiles.read(c, mapper.createObjectNode().put("path", "/home/u/app/wide.log").put("tail", 100), bytes(file));
    String shown = tail.path("text").asText();
    int n = tail.path("tail").asInt();
    assertTrue(n > 0 && n < 100, tail.toString().substring(0, 100));
    assertTrue(shown.startsWith((101 - n) + " "), "the last " + n + " lines: " + shown.substring(0, 10));
    assertTrue(shown.contains("\n100 "), "the last line is there");
    assertTrue(tail.path("cut").asText().contains("startLine"), tail.toString().substring(0, 200));
  }

  @Test
  void aFolderIsListedWithSizeCcsidAndMode() throws Exception {
    Connection c = connection(sql -> Arrays.asList(stat("/home/u/app", "*DIR", 8192, 37, "000041ED"),
        stat("/home/u/app/run.sh", "*STMF", 120, 1208, "000081ED"), stat("/home/u/app/lib", "*DIR", 8192, 37, "000041C0")),
        new ArrayList<String>());
    ObjectNode list = IfsFiles.list(c, mapper.createObjectNode().put("path", "/home/u/app/"));
    assertEquals(2, list.path("count").asInt());
    ObjectNode script = (ObjectNode) list.path("entries").get(0);
    assertEquals("run.sh", script.path("name").asText());
    assertEquals("file", script.path("type").asText());
    assertEquals("755", script.path("mode").asText());
    assertEquals(1208, script.path("ccsid").asInt());
    assertEquals("dir", list.path("entries").get(1).path("type").asText());
    assertEquals("700", list.path("entries").get(1).path("mode").asText());
    Connection file = connection(sql -> Collections.singletonList(stat("/home/u/app/run.sh", "*STMF", 120, 1208, "000081ED")),
        new ArrayList<String>());
    assertEquals("run.sh", IfsFiles.list(file, mapper.createObjectNode().put("path", "/home/u/app/run.sh")).path("file").path("name").asText());
    ObjectNode one = IfsFiles.list(c, mapper.createObjectNode().put("path", "/home/u/app").put("limit", 1));
    assertTrue(one.has("more"));
  }

  @Test
  void qshellCommandsAreTheOnesWhoseOutputComesBack() {
    assertTrue(QshOutput.captures("QSH CMD('ls -l /home/u')"));
    assertTrue(QshOutput.captures("qsys/strqsh cmd('make')"));
    assertFalse(QshOutput.captures("CALL PGM(LIB1/PGM1)"));
    assertFalse(QshOutput.captures("QSH CMD('export QIBM_QSH_CMD_OUTPUT=STDOUT; ls')"), "it sets the variable itself");
    ObjectNode ended = mapper.createObjectNode();
    QshOutput.ended(Arrays.asList(message("QSH0005", "El comando ha finalizado normalmente con el estado de salida 2.")), ended);
    assertEquals(2, ended.path("exitStatus").asInt(), "any language: the message's number");
    ObjectNode signal = mapper.createObjectNode();
    QshOutput.ended(Arrays.asList(message("QSH0006", "Command ended due to signal 9.")), signal);
    assertEquals(9, signal.path("signal").asInt());
    assertFalse(signal.has("exitStatus"));
    ObjectNode none = mapper.createObjectNode();
    QshOutput.ended(Collections.<BuildReport.JoblogMessage>emptyList(), none);
    assertEquals(0, none.size());
  }

  private static BuildReport.JoblogMessage message(String id, String text) {
    BuildReport.JoblogMessage m = new BuildReport.JoblogMessage();
    m.id = id;
    m.text = text;
    return m;
  }

  @Test
  void qshellOutputIsReadBackAndTheVariablePutBack() throws Exception {
    List<String> commands = new ArrayList<String>();
    String[] before = { "FILE=/home/u/own.out" };
    byte[] printed = "cc: error: x.c:3: missing ;\n".getBytes(StandardCharsets.UTF_8);
    Connection c = connection(sql -> sql.contains("ENVIRONMENT_VARIABLE_INFO")
        ? (before[0] == null ? Collections.<Object[]>emptyList() : Collections.singletonList(new Object[] { before[0] }))
        : Collections.singletonList(stat("/tmp/x", "*STMF", printed.length, 37, "000081A4")), commands);
    QshOutput qsh = QshOutput.start(c);
    assertTrue(commands.get(0).startsWith("ADDENVVAR ENVVAR(QIBM_QSH_CMD_OUTPUT) VALUE('FILE=/tmp/mc-qsh-"), commands.get(0));
    ObjectNode result = mapper.createObjectNode();
    qsh.read(c, bytes(printed), Arrays.asList(message("QSH0005", "Command ended normally with exit status 1.")), result);
    assertEquals(1, result.path("exitStatus").asInt());
    assertEquals("cc: error: x.c:3: missing ;\n", result.path("output").asText());
    List<String> deleted = new ArrayList<String>();
    assertTrue(qsh.close(c, deleted::add));
    assertEquals(Arrays.asList(qsh.file), deleted, "through the file system, not the job");
    assertEquals(QshOutput.set("FILE=/home/u/own.out"), commands.get(1), "the job's own value is put back");

    commands.clear();
    before[0] = QshOutput.OWN + "left.out";  // MC's own, from a run that did not end: not put back
    assertTrue(QshOutput.start(c).close(c, path -> { throw new java.io.IOException("gone"); }), "a file not deleted does not stop it");
    assertEquals("RMVENVVAR ENVVAR(QIBM_QSH_CMD_OUTPUT) LEVEL(*JOB)", commands.get(1));
  }

  /* An IFS in memory that keeps the bytes written */
  static final class BytesIfs implements FileUpload.Ifs {
    final Map<String, byte[]> files = new LinkedHashMap<String, byte[]>();
    final Set<String> folders = new HashSet<String>();
    final List<String> utf8 = new ArrayList<String>();
    final Map<String, String> links = new HashMap<String, String>();  // a folder that is a symbolic link -> where it leads

    private String real(String path) {
      for (Map.Entry<String, String> link : links.entrySet()) {
        if (path.equals(link.getKey()) || path.startsWith(link.getKey() + "/")) return link.getValue() + path.substring(link.getKey().length());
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
      return files.containsKey(real) || folders.contains(real) ? real : null;
    }
    @Override public List<String> files(String folder, int max) {
      List<String> under = new ArrayList<String>();
      String root = real(folder);
      for (String path : files.keySet()) if (path.startsWith(root + "/")) under.add(path.substring(root.length() + 1));
      return under;
    }
    @Override public void delete(List<String> paths) {
      for (String path : paths) files.remove(real(path));
    }
  }

  private void write(String name, String text) throws Exception {
    Files.write(dir.resolve(name), text.getBytes(StandardCharsets.UTF_8));
  }

  private ObjectNode upload(String file, boolean confirm) {
    return mapper.createObjectNode().put("file", file).put("to", "/home/u/app").put("confirm", confirm);
  }

  @Test
  void aScriptGoesWithLfAndPaseSourcesAreText() throws Exception {
    write("build.yaml", "uploadFolders: [/home/u/app]\ntargets: {}\n");
    write("build-tool.sh", "#!/bin/sh\r\necho one\r\necho two\r\n");
    write("tool.exp", "#!\r\nsym1\r\n");
    write("main.rs", "fn main() {}\r\n");
    write("Makefile", "all:\r\n\tcc x.c\r\n");
    BytesIfs ifs = new BytesIfs();
    ifs.folders.add("/home/u/app");

    ObjectNode preview = FileUpload.handle(upload("build-tool.sh", false), dir.toFile(), ifs);
    assertTrue(preview.path("eol").asText().startsWith("CRLF to LF: 3 line ends"), preview.toString());
    assertTrue(ifs.files.isEmpty(), "a preview writes nothing");
    FileUpload.handle(upload("build-tool.sh", true), dir.toFile(), ifs);
    assertEquals("#!/bin/sh\necho one\necho two\n", new String(ifs.files.get("/home/u/app/build-tool.sh"), StandardCharsets.UTF_8));
    assertTrue(ifs.utf8.contains("/home/u/app/build-tool.sh"));

    FileUpload.handle(upload("tool.exp", true), dir.toFile(), ifs);
    FileUpload.handle(upload("Makefile", true), dir.toFile(), ifs);
    FileUpload.handle(upload("main.rs", true), dir.toFile(), ifs);
    assertEquals("#!\nsym1\n", new String(ifs.files.get("/home/u/app/tool.exp"), StandardCharsets.UTF_8));
    assertEquals("all:\n\tcc x.c\n", new String(ifs.files.get("/home/u/app/Makefile"), StandardCharsets.UTF_8));
    assertEquals("fn main() {}\r\n", new String(ifs.files.get("/home/u/app/main.rs"), StandardCharsets.UTF_8), "not a script: as it is");
    assertTrue(ifs.utf8.containsAll(Arrays.asList("/home/u/app/tool.exp", "/home/u/app/Makefile", "/home/u/app/main.rs")));

    FileUpload.handle(upload("build-tool.sh", true).put("eol", "keep"), dir.toFile(), ifs);
    assertEquals("#!/bin/sh\r\necho one\r\necho two\r\n", new String(ifs.files.get("/home/u/app/build-tool.sh"), StandardCharsets.UTF_8));
    FileUpload.handle(upload("main.rs", true).put("eol", "lf"), dir.toFile(), ifs);
    assertEquals("fn main() {}\n", new String(ifs.files.get("/home/u/app/main.rs"), StandardCharsets.UTF_8));
    assertThrows(IllegalArgumentException.class, () -> FileUpload.handle(upload("main.rs", false).put("eol", "crlf"), dir.toFile(), ifs));
  }

  @Test
  void onlyACrBeforeAnLfIsTakenOut() throws Exception {
    File from = dir.resolve("in.sh").toFile();
    File to = dir.resolve("out.sh").toFile();
    Files.write(from.toPath(), "a\rb\r\nc\r\r\n\r".getBytes(StandardCharsets.UTF_8));
    assertEquals(2, FileUpload.crlf(from));
    assertEquals(2, FileUpload.lf(from, to));
    assertEquals("a\rb\nc\r\n\r", new String(Files.readAllBytes(to.toPath()), StandardCharsets.UTF_8));
  }

  @Test
  void anArchivesScriptsGoWithLfToo() throws Exception {
    write("build.yaml", "uploadFolders: [/home/u/app]\ntargets: {}\n");
    File zip = dir.resolve("bundle.zip").toFile();
    try (ZipOutputStream out = new ZipOutputStream(new FileOutputStream(zip))) {
      out.putNextEntry(new ZipEntry("scripts/run.sh"));
      out.write("echo hi\r\n".getBytes(StandardCharsets.UTF_8));
      out.putNextEntry(new ZipEntry("notes.txt"));
      out.write("line\r\n".getBytes(StandardCharsets.UTF_8));
    }
    BytesIfs ifs = new BytesIfs();
    ObjectNode preview = FileUpload.handle(upload("bundle.zip", false).put("extract", true), dir.toFile(), ifs);
    assertTrue(preview.path("eol").asText().startsWith("1 file(s) go with LF"), preview.toString());
    FileUpload.handle(upload("bundle.zip", true).put("extract", true), dir.toFile(), ifs);
    assertEquals("echo hi\n", new String(ifs.files.get("/home/u/app/scripts/run.sh"), StandardCharsets.UTF_8));
    assertEquals("line\r\n", new String(ifs.files.get("/home/u/app/notes.txt"), StandardCharsets.UTF_8));
  }

  @Test
  void theNewToolsReadOnlyAndNeedNoProject() {
    assertTrue(McpServer.WITHOUT_PROJECT.containsAll(Arrays.asList("ifs_read", "ifs_list")));
    assertFalse(McpServer.DESTRUCTIVE.contains("ifs_read") || McpServer.DESTRUCTIVE.contains("ifs_list"));
    assertFalse(McpServer.CONFIRMED.contains("ifs_read"));
  }
}
