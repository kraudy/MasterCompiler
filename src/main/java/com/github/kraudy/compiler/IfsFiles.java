package com.github.kraudy.compiler;

import java.io.ByteArrayOutputStream;
import java.io.RandomAccessFile;
import java.nio.ByteBuffer;
import java.nio.charset.CharacterCodingException;
import java.nio.charset.CodingErrorAction;
import java.nio.charset.StandardCharsets;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.regex.Pattern;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.ibm.as400.access.CharConverter;

/*
 * ifs_read and ifs_list: an IFS stream file's lines and a folder's entries, read-only. What a file or folder is comes
 * from IFS_OBJECT_STATISTICS on the job's own connection (no other sign-on); the bytes are read where MC runs on the
 * IBM i straight from the file (a tail seeks to its end), else through IFS_READ_BINARY. The text is UTF-8 when the bytes
 * are valid UTF-8, whatever the file's CCSID tag says (a PASE redirect writes UTF-8 into a file tagged EBCDIC), else
 * the tag's CCSID.
 */
final class IfsFiles {
  static final int LINES = 200;           // lines in an answer, unless maxLines says otherwise
  static final int MAX_LINES = 2000;
  static final int MAX_CHARS = 64 * 1024; // of text in an answer: the lines after it are left for the next call
  static final int MAX_LINE = 2000;       // characters of one line shown
  static final int WINDOW = 4 * 1024 * 1024;  // bytes read of a larger file: its start, or its end for a tail
  static final int ENTRIES = 200;          // ifs_list entries in an answer, unless limit says otherwise
  static final int MAX_ENTRIES = 5000;
  static final int MAX_LINKS = 8;          // symbolic links followed in a row
  static final int CONTEXT = 4;            // bytes read before a tail's window: a UTF-8 line end cut there stays whole
  /* Line ends: LF (UTF-8, ASCII), CRLF, and EBCDIC's NL as converted (U+0085) */
  private static final Pattern LINE_END = Pattern.compile("\r?\n|\u0085");
  /* FILE_ACCESS's file type bits -> what ifs_list calls it */
  private static final Map<Integer, String> FILE_TYPES = new LinkedHashMap<Integer, String>();
  static {
    FILE_TYPES.put(0x4000, "dir");
    FILE_TYPES.put(0x8000, "file");
    FILE_TYPES.put(0xA000, "link");
  }
  private static final String STATS = "SELECT PATH_NAME, OBJECT_TYPE, DATA_SIZE, CCSID, FILE_ACCESS, OBJECT_OWNER, "
      + "DATA_CHANGE_TIMESTAMP, SYMBOLIC_LINK FROM TABLE(QSYS2.IFS_OBJECT_STATISTICS(START_PATH_NAME => ?, "
      + "SUBTREE_DIRECTORIES => 'NO'))";

  private static final ObjectMapper mapper = new ObjectMapper();

  private IfsFiles() {}

  /* Where a file's bytes come from: 'from' bytes into it, at most 'max' (a file read whole when it fits) */
  interface Bytes {
    byte[] read(String path, long size, long from, int max) throws Exception;
  }

  /* MC on the IBM i: the file itself */
  static final Bytes LOCAL = (path, size, from, max) -> {
    try (RandomAccessFile file = new RandomAccessFile(path, "r")) {
      file.seek(from);
      byte[] bytes = new byte[(int) Math.min(max, Math.max(0, size - from))];
      file.readFully(bytes);
      return bytes;
    }
  };

  static final int PIECE = 1024 * 1024;  // IFS_READ_BINARY's pieces: piece n holds bytes (n-1)*PIECE on
  static final int TIMEOUT_SECONDS = 120;

  /* Elsewhere: IFS_READ_BINARY, in pieces; only the pieces from 'from' on come over the connection */
  static Bytes overSql(Connection connection) {
    return (path, size, from, max) -> {
      ByteArrayOutputStream out = new ByteArrayOutputStream();
      long firstPiece = from / PIECE;
      long lastPiece = (from + max - 1) / PIECE + 1;  // only the window's pieces are selected and ordered
      long at = firstPiece * PIECE;
      try (PreparedStatement ps = connection.prepareStatement("SELECT LINE FROM TABLE(QSYS2.IFS_READ_BINARY("
          + "PATH_NAME => ?, END_OF_LINE => 'NONE', MAXIMUM_LINE_LENGTH => " + PIECE + ")) WHERE LINE_NUMBER > ? "
          + "AND LINE_NUMBER <= ? ORDER BY LINE_NUMBER")) {
        ps.setString(1, path);
        ps.setLong(2, firstPiece);
        ps.setLong(3, lastPiece);
        ps.setQueryTimeout(TIMEOUT_SECONDS);
        try (ResultSet rs = ps.executeQuery()) {
          while (rs.next() && out.size() < max) {
            byte[] piece = rs.getBytes(1);
            if (piece == null) continue;
            long end = at + piece.length;
            if (end > from) {
              int skip = (int) Math.max(0, from - at);
              out.write(piece, skip, Math.min(piece.length - skip, max - out.size()));
            }
            at = end;
          }
        }
      }
      return out.toByteArray();
    };
  }

  /* An entry as IFS_OBJECT_STATISTICS gives it */
  static final class Entry {
    String path;
    String type;       // *STMF, *DIR, *SYMLNK, ...
    long size;
    int ccsid;
    int access;        // FILE_ACCESS: file type and mode bits
    String owner;
    String changed;
    String link;
  }

  static List<Entry> stats(Connection connection, String path, int max) throws SQLException {
    List<Entry> entries = new ArrayList<Entry>();
    try (PreparedStatement ps = connection.prepareStatement(STATS + " FETCH FIRST " + max + " ROWS ONLY")) {
      ps.setString(1, path);
      try (ResultSet rs = ps.executeQuery()) {
        while (rs.next()) {
          Entry e = new Entry();
          e.path = rs.getString(1);
          e.type = trim(rs.getString(2));
          e.size = rs.getLong(3);
          e.ccsid = rs.getInt(4);
          String access = rs.getString(5);
          e.access = access == null ? 0 : (int) Long.parseLong(access.trim(), 16);
          e.owner = trim(rs.getString(6));
          java.sql.Timestamp changed = rs.getTimestamp(7);
          e.changed = changed == null ? null : changed.toString().replaceAll("\\.0+$", "");
          e.link = trim(rs.getString(8));
          entries.add(e);
        }
      }
    }
    return entries;
  }

  /* path's own entry, symbolic links followed (its path is where they lead); null when it is not there */
  static Entry follow(Connection connection, String path) throws SQLException {
    for (int hop = 0; hop <= MAX_LINKS; hop++) {
      List<Entry> found = stats(connection, path, 1);
      if (found.isEmpty()) return null;
      Entry e = found.get(0);
      if (!"*SYMLNK".equals(e.type) || e.link == null) return e;
      /* relative: from the link's folder, as the system resolves it (.. after a linked folder is its target's parent) */
      path = e.link.startsWith("/") ? e.link : path.substring(0, path.lastIndexOf('/') + 1) + e.link;
    }
    throw new IllegalArgumentException(path + ": more than " + MAX_LINKS + " symbolic links in a row");
  }

  private static String trim(String s) {
    return s == null ? null : s.trim();
  }

  /* An absolute IFS path, without a trailing slash; IllegalArgumentException says why not */
  static String path(JsonNode args) {
    String path = args.path("path").asText("").trim();
    if (!path.startsWith("/")) throw new IllegalArgumentException("Give 'path': an absolute IFS path, e.g. /home/USER1/app/app.log");
    while (path.length() > 1 && path.endsWith("/")) path = path.substring(0, path.length() - 1);
    return path;
  }

  /* ifs_list: the folder's entries (name, type, size, CCSID, mode, owner, changed), or the one file asked about */
  static ObjectNode list(Connection connection, JsonNode args) throws SQLException {
    String path = path(args);
    int limit = Math.max(1, Math.min(args.path("limit").asInt(ENTRIES), MAX_ENTRIES));
    Entry self = follow(connection, path);
    if (self == null) throw new IllegalArgumentException(path + " is not there (or this user cannot see it)");
    ObjectNode result = mapper.createObjectNode();
    result.put("path", path);
    if (!self.path.equalsIgnoreCase(path)) result.put("linkTo", self.path);
    if (!"*DIR".equals(self.type)) {
      result.set("file", entry(self, self.path.substring(0, self.path.lastIndexOf('/'))));  // named by its own name
      return result;
    }
    List<Entry> found = stats(connection, self.path, limit + 2);  // the folder itself, its entries and one to tell more
    ArrayNode entries = result.putArray("entries");
    for (Entry e : found.subList(Math.min(1, found.size()), Math.min(found.size(), limit + 1))) entries.add(entry(e, self.path));
    result.put("count", entries.size());
    if (found.size() > limit + 1) result.put("more", "Over " + limit + " entries: limit (up to " + MAX_ENTRIES + ") shows more");
    return result;
  }

  private static ObjectNode entry(Entry e, String folder) {
    ObjectNode node = mapper.createObjectNode();
    String name = e.path.startsWith(folder + "/") ? e.path.substring(folder.length() + 1) : e.path;
    node.put("name", name);
    node.put("type", FILE_TYPES.getOrDefault(e.access & 0xF000, e.type));
    node.put("size", e.size);
    node.put("ccsid", e.ccsid);
    node.put("mode", Integer.toOctalString(e.access & 0777));
    if (e.owner != null) node.put("owner", e.owner);
    if (e.changed != null) node.put("changed", e.changed);
    if (e.link != null) node.put("link", e.link);
    return node;
  }

  /* ifs_read: lines of a stream file (startLine and maxLines, or the last 'tail' lines) as one text */
  static ObjectNode read(Connection connection, JsonNode args, Bytes bytes) throws Exception {
    String path = path(args);
    int tail = args.path("tail").asInt(0);
    int start = args.path("startLine").asInt(1);
    if (tail < 0 || start < 1) throw new IllegalArgumentException("startLine is 1 or more, tail a number of lines");
    if (tail > 0 && args.has("startLine")) throw new IllegalArgumentException("Give startLine or tail, not both");
    int max = Math.max(1, Math.min(args.path("maxLines").asInt(tail > 0 ? tail : LINES), MAX_LINES));
    Entry file = follow(connection, path);
    if (file == null) throw new IllegalArgumentException(path + " is not there (or this user cannot see it)");
    if (!"*STMF".equals(file.type)) {
      throw new IllegalArgumentException(path + " is a " + file.type + ", not a stream file" + ("*DIR".equals(file.type) ? ": ifs_list lists it" : ""));
    }
    boolean whole = file.size <= WINDOW;
    /* A tail of a larger file: its last WINDOW bytes and CONTEXT before them, so a line that starts there is whole */
    boolean widened = !whole && tail > 0;
    long from = widened ? Math.max(0, file.size - WINDOW - CONTEXT) : 0;
    byte[] raw = bytes.read(file.path, file.size, from, widened ? (int) (file.size - from) : WINDOW);
    boolean cutStart = from > 0;  // the read starts inside the file: within a line, maybe within a UTF-8 character
    int skip = 0;  // that character's continuation bytes are left out
    while (cutStart && skip < 3 && skip < raw.length && (raw[skip] & 0xC0) == 0x80) skip++;
    Text text = decode(raw, skip, from + raw.length < file.size, file.ccsid);
    List<String> lines = new ArrayList<String>(Arrays.asList(LINE_END.split(text.text, -1)));
    if (!lines.isEmpty() && lines.get(lines.size() - 1).isEmpty()) lines.remove(lines.size() - 1);  // the last line's end
    /* A tail's window starts within a line, or right after a line end ("" before it): either way not a line of its own */
    if (cutStart && !lines.isEmpty()) lines.remove(0);

    ObjectNode result = mapper.createObjectNode();
    result.put("path", path);
    if (!file.path.equalsIgnoreCase(path)) result.put("linkTo", file.path);
    result.put("size", file.size);
    result.put("ccsid", file.ccsid);
    result.put("decodedAs", text.how);
    if (whole) result.put("lines", lines.size());
    else result.put("window", (tail > 0 ? "the last " : "the first ") + WINDOW / (1024 * 1024) + " MB of the file");
    /* The lines shown: from startLine on, or the last ones, as many as maxLines and MAX_CHARS let in */
    int first = tail > 0 ? lines.size() : start - 1;
    int last = first;  // exclusive
    int chars = 0;
    int want = tail > 0 ? Math.min(tail, max) : max;
    while (tail > 0 ? first > 0 && last - first < want : last < lines.size() && last - first < want) {
      int size = shown(lines.get(tail > 0 ? first - 1 : last)).length() + 1;
      if (chars + size > MAX_CHARS && last > first) break;  // one line always goes
      chars += size;
      if (tail > 0) first--;
      else last++;
    }
    StringBuilder out = new StringBuilder();
    for (int i = first; i < last; i++) out.append(shown(lines.get(i))).append('\n');
    if (tail > 0) {
      result.put("tail", last - first);
      if (last - first < want && first > 0) {
        result.put("cut", "only the last " + (last - first) + " lines fit in " + MAX_CHARS / 1024 + " KB"
            + (whole ? "; the ones before them: startLine " + Math.max(1, first + 1 - (want - (last - first))) : ""));
      }
    } else {
      result.put("startLine", start);
      result.put("endLine", start + last - first - 1);
      if (last < lines.size()) result.put("next", "startLine: " + (last + 1));
    }
    result.put("text", out.toString());
    return result;
  }

  /* A line as an answer shows it: a very long one cut */
  private static String shown(String line) {
    return line.length() > MAX_LINE ? line.substring(0, MAX_LINE) + " ..." : line;
  }

  static final class Text {
    final String text;
    final String how;

    Text(String text, String how) {
      this.text = text;
      this.how = how;
    }
  }

  static Text decode(byte[] bytes, int ccsid) {
    return decode(bytes, 0, false, ccsid);
  }

  /*
   * bytes from 'offset': UTF-8 when they are valid UTF-8, else the tag's CCSID, else Latin-1. cut: the read stopped
   * before the file's end, so a UTF-8 character cut there is left out (only then: a whole file's bytes count, all of them).
   */
  static Text decode(byte[] bytes, int offset, boolean cut, int ccsid) {
    int length = (cut ? whole(bytes) : bytes.length) - offset;
    try {
      return new Text(StandardCharsets.UTF_8.newDecoder().onMalformedInput(CodingErrorAction.REPORT)
          .onUnmappableCharacter(CodingErrorAction.REPORT).decode(ByteBuffer.wrap(bytes, offset, Math.max(0, length))).toString(),
          ccsid == 1208 ? "UTF-8" : "UTF-8 (the bytes are UTF-8; the file is tagged " + ccsid + ")");
    } catch (CharacterCodingException notUtf8) {
      length = bytes.length - offset;  // not UTF-8: every byte
      if (ccsid > 0 && ccsid != 65535) {
        try {
          return new Text(new CharConverter(ccsid).byteArrayToString(bytes, offset, length), "CCSID " + ccsid);
        } catch (Exception unknown) { /* a CCSID the converter does not have */ }
      }
      return new Text(new String(bytes, offset, length, StandardCharsets.ISO_8859_1), "ISO-8859-1 (CCSID " + ccsid + " not known)");
    }
  }

  /* The bytes up to the last whole UTF-8 character: a window may cut one at its end */
  private static int whole(byte[] bytes) {
    int n = bytes.length;
    for (int back = 1; back <= 3 && n - back >= 0; back++) {
      int b = bytes[n - back] & 0xFF;
      if ((b & 0xC0) == 0x80) continue;  // a continuation byte: look further back for its lead
      int length = b >= 0xF0 ? 4 : b >= 0xE0 ? 3 : b >= 0xC0 ? 2 : 1;
      return length > back ? n - back : n;
    }
    return n;
  }
}
