package com.github.kraudy.compiler;

import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;
import java.sql.Timestamp;
import java.text.ParseException;
import java.text.SimpleDateFormat;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/*
 * Reads the EVFEVENT member a compile writes with OPTION(*EVENTF) into LIB/EVFEVENT(OBJECT)
 * (a CHAR FOR BIT DATA column, cast to the invariant CCSID to read it as text)
 * and turns its ERROR records into file/line/column errors.
 *
 * Records used (whitespace separated, message text last):
 *   PROCESSOR 0 000 1                                     new processor (e.g. SQL precompiler, then RPG)
 *   FILEID    0 001 000000 026 /path/src.rpgle 20240101120000 0
 *             version, file id, line, name length, name, timestamp, temp flag
 *   ERROR     0 001 1 000042 000042 008 000042 012 RNF7030 S 30 050 The name ...
 *             version, file id, annot class, stmt line, start line, start col,
 *             end line, end col, msg id, sev char, sev num, msg length, msg text
 * File ids restart with every PROCESSOR block.
 *
 * A preprocessor's block names its output in PROCESSOR (output id) and FILEID; the next block compiles that output.
 * SQLRPGLE with RPGPPOPT has two: the RPG pre-pass (source and /COPY members -> QTEMP/QSQLPRE(OBJ)), then the SQL
 * precompiler (QSQLPRE -> QTEMP/QSQLTEMP1(OBJ)); the RPG compiler's errors are against QSQLTEMP1. Records seen:
 *   FILEID    0 002 000003 039 /path/copy.rpgleinc ...      included at line 3 of the file that includes it
 *   EXPANSION 0 001 000010 000010 999 000085 000092         input lines 10-10 of file 001 became output 85-92
 *   EXPANSION 0 000 000000 000000 999 000004 000004         a line the pre-pass added (input 0: none)
 *   FILEEND   0 002 000004                                  the file's last line (on the IBM i: its own lines)
 * Each block's output is walked in order (Output): the file being read gives its lines one by one, an include starts
 * after its line, an expansion's lines map to its statement, a FILEEND gives the rest of the file. A walk that does
 * not add up (a step back, or not the output's own FILEEND count) is not used: then a line is only shifted back by the
 * expansions before it, in the block's main input. An error is mapped from output to input until it reaches a file
 * no block wrote (QSQLTEMP1 -> QSQLPRE -> the source or the copybook).
 */
public final class EventFile {
  private static final Logger logger = LoggerFactory.getLogger(EventFile.class);

  private EventFile() {}

  /**
   * Errors from LIB/EVFEVENT(member), only when its TIMESTAMP record is at or after {@code since}
   * (a stale member from an earlier compile is ignored). Empty when there is no member.
   * Both times come from the IBM i clock (CURRENT_TIMESTAMP and the compiler), so they compare safely.
   */
  public static List<BuildReport.CompileError> read(Connection connection, String library, String member,
      Timestamp since, String baseDir) {
    List<BuildReport.CompileError> errors = new ArrayList<BuildReport.CompileError>();
    if (connection == null || library == null || member == null) return errors;

    String lib = library.trim().toUpperCase();
    String mbr = member.trim().toUpperCase();

    try (Statement stmt = connection.createStatement()) {
      stmt.execute("CREATE OR REPLACE ALIAS QTEMP.MCEVFEVENT FOR " + lib + ".EVFEVENT (" + mbr + ")");

      List<String> records = new ArrayList<String>();
      try (ResultSet rs = stmt.executeQuery("SELECT CAST(E.EVFEVENT AS VARCHAR(400) CCSID " + MasterCompiler.INVARIANT_CCSID + ") " +
          "FROM QTEMP.MCEVFEVENT E ORDER BY RRN(E)")) {
        while (rs.next()) records.add(rs.getString(1));
      }
      if (!isFresh(records, since)) return errors;
      return parse(records, baseDir);

    } catch (SQLException e) {
      logger.info("Could not read event file {}/EVFEVENT({}): {}", lib, mbr, e.getMessage());
      return errors;
    }
  }

  public static List<BuildReport.CompileError> parse(List<String> records, String baseDir) {
    List<BuildReport.CompileError> errors = new ArrayList<BuildReport.CompileError>();
    List<Map<String, String>> errorFiles = new ArrayList<Map<String, String>>();  // each error's block's files
    List<String> errorIds = new ArrayList<String>();
    Map<String, Output> outputs = new HashMap<String, Output>();  // a block's output member -> how it maps back
    Map<String, String> files = new HashMap<String, String>();    // file id -> name, this block's
    Output output = null;
    String outputId = null;
    String[] cut = null;  // a FILEID whose name goes on in FILEIDCONT: {id, length, name so far}

    for (String record : records) {
      if (record == null) continue;
      String line = record.trim();

      if (line.startsWith("PROCESSOR")) {
        String[] t = Utilities.WHITESPACE.split(line);
        if (output != null) output.end();
        files = new HashMap<String, String>();
        outputId = t.length > 2 && toInt(t[2]) != 0 ? t[2] : null;
        output = outputId != null ? new Output(files) : null;
        cut = null;
        continue;
      }

      if (line.startsWith("FILEIDCONT")) {
        if (cut == null) continue;
        String[] t = Utilities.WHITESPACE.split(line);
        if (t.length < 3 || !t[2].equals(cut[0])) continue;
        String more = nameText(record);
        int need = toInt(cut[1]) - cut[2].length();
        cut[2] += more.substring(0, Math.min(need, more.length()));
        if (cut[2].length() >= toInt(cut[1])) {
          files.put(cut[0], cut[2].trim());
          if (cut[0].equals(outputId)) outputs.put(memberName(cut[2]), output);
          cut = null;
        }
        continue;
      }

      if (line.startsWith("FILEID")) {
        String[] f = Utilities.WHITESPACE.split(line, 6);  // FILEID ver id line len rest
        if (f.length < 6) continue;
        int length = toInt(f[4]);
        if (length == 0) continue;  // no name: summary records
        String name = nameText(record);  // as written: a name cut at the record's end may end in a blank
        if (name.length() < length) {
          cut = new String[] { f[2], String.valueOf(length), name };
        } else {
          files.put(f[2], name.substring(0, length).trim());
          if (f[2].equals(outputId)) outputs.put(memberName(files.get(f[2])), output);
        }
        if (output != null && !f[2].equals(outputId)) output.include(f[2], toInt(f[3]));
        continue;
      }

      if (line.startsWith("EXPANSION")) {
        if (output != null) {
          String[] t = Utilities.WHITESPACE.split(line);
          if (t.length >= 8 && t[5].equals(outputId)) output.expansion(t[2], toInt(t[3]), toInt(t[4]), toInt(t[6]), toInt(t[7]));
        }
        continue;
      }

      if (line.startsWith("FILEEND")) {
        if (output != null) {
          String[] t = Utilities.WHITESPACE.split(line);
          if (t.length >= 4) output.fileEnd(t[2], toInt(t[3]), t[2].equals(outputId));
        }
        continue;
      }

      if (line.startsWith("ERROR")) {
        String[] e = Utilities.WHITESPACE.split(line, 14);
        if (e.length < 14) continue;
        BuildReport.CompileError error = new BuildReport.CompileError();
        error.line = toInt(e[5]);
        error.column = toInt(e[6]);
        error.endLine = toInt(e[7]);
        error.endColumn = toInt(e[8]);
        error.id = e[9];
        error.severity = toInt(e[11]);
        error.message = e[13].trim();
        errors.add(error);
        errorFiles.add(files);
        errorIds.add(e[2]);
      }
    }
    if (output != null) output.end();

    /* every block read: an error in an output goes back to the file it came from, through each preprocessor */
    for (int i = 0; i < errors.size(); i++) {
      BuildReport.CompileError error = errors.get(i);
      String file = errorFiles.get(i).get(errorIds.get(i));
      for (int hops = 0; file != null && hops < MAX_HOPS; hops++) {
        Output from = outputs.get(memberName(file));
        if (from == null) break;
        String[] at = from.map(error.line);
        if (at == null) break;
        String[] endAt = error.endLine == error.line ? at : from.map(error.endLine);
        int end = endAt != null && endAt[0].equals(at[0]) ? toInt(endAt[1]) : toInt(at[1]);
        file = at[0];
        error.line = toInt(at[1]);
        error.endLine = end;
      }
      error.file = file != null ? relative(file, baseDir) : null;
    }
    return errors;
  }

  /* A FILEID / FILEIDCONT record's text after its five fields and the one blank after them, blanks kept */
  private static String nameText(String record) {
    int at = 0;
    for (int field = 0; field < 5; field++) {
      while (at < record.length() && record.charAt(at) == ' ') at++;
      while (at < record.length() && record.charAt(at) != ' ') at++;
    }
    return at < record.length() ? record.substring(at + 1) : "";
  }

  private static final int MAX_HOPS = 4;  // source -> pre-pass -> SQL -> compiler, and a guard against a loop

  /* How a preprocessor's output lines map to its input files, read from its block's records */
  private static final class Output {
    final Map<String, String> files;          // the block's: names resolved when mapping (a FILEIDCONT completes them)
    final List<int[]> segments = new ArrayList<int[]>();  // {out start, out end, file id index, first line, fixed 0|1}
    final List<String> ids = new ArrayList<String>();    // file ids the segments name
    final List<int[]> expansions = new ArrayList<int[]>(); // {out start, out end, input line or -1}: the fallback
    final List<String[]> stack = new ArrayList<String[]>(); // {id, line read up to, including file id, its line}
    String main;     // the block's first input file id
    int at;          // the output's last line walked
    Integer total;   // the output's own FILEEND
    boolean adds = true;

    Output(Map<String, String> files) {
      this.files = files;
    }

    void include(String id, int line) {
      if (stack.isEmpty()) {
        if (main == null) main = id;
        stack.add(new String[] { id, "0", null, "0" });
        if (line != 0) adds = false;
        return;
      }
      String[] top = stack.get(stack.size() - 1);
      read(top, line - toInt(top[1]));  // the including file up to (with) the line that includes
      stack.add(new String[] { id, "0", top[0], String.valueOf(line) });
    }

    void expansion(String inputId, int inputStart, int inputEnd, int outStart, int outEnd) {
      expansions.add(new int[] { outStart, outEnd, toInt(inputId) == 0 ? -1 : inputStart });
      if (stack.isEmpty() || outEnd < outStart) {
        adds = false;
        return;
      }
      String[] top = stack.get(stack.size() - 1);
      read(top, outStart - 1 - at);  // the file's own lines up to the expansion
      boolean added = toInt(inputId) == 0;  // the pre-pass added it: it belongs to the line that includes
      String id = added ? (top[2] != null ? top[2] : top[0]) : inputId;
      int line = added ? (top[2] != null ? toInt(top[3]) : toInt(top[1])) : inputStart;
      segment(outStart, outEnd, id, line, true);
      if (!added && inputId.equals(top[0]) && inputEnd > toInt(top[1])) top[1] = String.valueOf(inputEnd);
      at = outEnd;
    }

    void fileEnd(String id, int lines, boolean isOutput) {
      if (isOutput) {
        total = lines;
        return;
      }
      if (stack.isEmpty() || !stack.get(stack.size() - 1)[0].equals(id)) {
        adds = false;
        return;
      }
      String[] top = stack.remove(stack.size() - 1);
      read(top, lines - toInt(top[1]));
    }

    void end() {
      if (!stack.isEmpty() || total != null && total != at) adds = false;
    }

    /* count more lines of the file on top, one output line each */
    private void read(String[] top, int count) {
      if (count < 0) adds = false;
      if (count <= 0) return;
      segment(at + 1, at + count, top[0], toInt(top[1]) + 1, false);
      at += count;
      top[1] = String.valueOf(toInt(top[1]) + count);
    }

    private void segment(int start, int end, String id, int line, boolean fixed) {
      if (start != at + 1) adds = false;  // the walk skipped or went back over output lines
      ids.add(id);
      segments.add(new int[] { start, end, ids.size() - 1, line, fixed ? 1 : 0 });
    }

    /* {file name, line} of an output line; null when the block named no input */
    String[] map(int line) {
      if (adds && line > 0) {
        for (int[] s : segments) {
          if (line >= s[0] && line <= s[1]) {
            String name = files.get(ids.get(s[2]));
            if (name != null) return new String[] { name, String.valueOf(s[4] == 1 ? s[3] : s[3] + line - s[0]) };
          }
        }
      }
      String name = main != null ? files.get(main) : null;
      return name == null ? null : new String[] { name, String.valueOf(shiftBack(line)) };
    }

    /*
     * The fallback: a line inside an expansion is its statement's line (an added one: the line before it), any other
     * moves back by the expanded lines before it
     */
    private int shiftBack(int line) {
      if (line <= 0) return line;
      int inserted = 0;
      for (int[] e : expansions) {
        if (line < e[0]) break;
        if (line <= e[1]) return e[2] >= 0 ? e[2] : e[0] - 1 - inserted;
        inserted += e[1] - e[0] + 1;
      }
      return line - inserted;
    }
  }

  /*
   * Same member in both spellings the compilers use:
   * QTEMP/QSQLTEMP1(ART200) and /QSYS.LIB/QTEMP.LIB/QSQLTEMP1.FILE/ART200.MBR
   */
  private static String memberName(String name) {
    Matcher qsys = QSYS_MEMBER.matcher(name.trim());
    if (qsys.matches()) return (qsys.group(1) + "/" + qsys.group(2) + "(" + qsys.group(3) + ")").toUpperCase();
    return name.trim().toUpperCase();
  }

  private static final Pattern QSYS_MEMBER = Pattern.compile(
      "(?i)/QSYS\\.LIB/([^/]+)\\.LIB/([^/]+)\\.FILE/([^/]+)\\.MBR");

  /*
   * RUNSQLSTM has no event file: its errors are in the listing it spools (OPTION(*LIST)), named
   * after the source, e.g. EMPLOYEE for employee.table. Message lines look like
   *   SQL0104  30      15  Position 27 Token ( was not valid. Valid tokens: ) ,.
   *   msg id, severity, record (= line of the stream file), text
   * The SQL precompilers' listings are named after the object, with the command as user data (CRTSQLCI). They go to
   * the user's QPRTJOB, not the compiling job.
   *
   * The listing named spoolName with that user data, spooled from since to until (null: now), the first one. orOnly:
   * else the one listing of that user data then, whatever its name (RUNSQLSTM spools QSYSPRT on some systems); two or
   * more of other names may be another session's: none is taken.
   */
  public static List<BuildReport.CompileError> readListing(Connection connection, String spoolName, String userData,
      Timestamp since, Timestamp until, boolean orOnly, String sourceFile) {
    if (connection == null || spoolName == null || spoolName.isEmpty()) return new ArrayList<BuildReport.CompileError>();
    String name = spoolName.toUpperCase();
    if (name.length() > 10) name = name.substring(0, 10);
    List<String> lines = new ArrayList<String>();
    try {
      String[] chosen = null;  // job, spooled file name, number
      List<String[]> others = new ArrayList<String[]>();
      try (PreparedStatement stmt = connection.prepareStatement(
             "SELECT QUALIFIED_JOB_NAME, SPOOLED_FILE_NAME, SPOOLED_FILE_NUMBER " +
             "FROM TABLE(QSYS2.SPOOLED_FILE_INFO(USER_NAME => USER, STARTING_TIMESTAMP => ?)) " +
             "WHERE USER_DATA = ?" + (until != null ? " AND CREATION_TIMESTAMP <= ?" : "") +
             " ORDER BY CREATION_TIMESTAMP, SPOOLED_FILE_NUMBER")) {
        stmt.setTimestamp(1, since);
        stmt.setString(2, userData);
        if (until != null) stmt.setTimestamp(3, until);
        try (ResultSet rs = stmt.executeQuery()) {
          while (rs.next() && chosen == null) {
            String[] spool = { rs.getString(1), rs.getString(2).trim(), rs.getString(3) };
            if (spool[1].equalsIgnoreCase(name)) chosen = spool;  // the first of that name only: never two merged
            else others.add(spool);
          }
        }
      }
      if (chosen == null && orOnly && others.size() == 1) chosen = others.get(0);
      if (chosen == null) return new ArrayList<BuildReport.CompileError>();
      try (PreparedStatement stmt = connection.prepareStatement(
             "SELECT SPOOLED_DATA FROM TABLE(SYSTOOLS.SPOOLED_FILE_DATA(JOB_NAME => ?, SPOOLED_FILE_NAME => ?, " +
             "SPOOLED_FILE_NUMBER => ?)) ORDER BY ORDINAL_POSITION")) {
        stmt.setString(1, chosen[0]);
        stmt.setString(2, chosen[1]);
        stmt.setInt(3, Integer.parseInt(chosen[2].trim()));
        try (ResultSet rs = stmt.executeQuery()) {
          while (rs.next()) lines.add(rs.getString(1) == null ? "" : rs.getString(1));
        }
      }
    } catch (SQLException | NumberFormatException e) {
      logger.info("Could not read listing {}: {}", name, e.getMessage());
    }
    return parseListing(lines, sourceFile);
  }

  /* A listing's message lines (id, severity, record, text) with the text lines indented under them */
  static List<BuildReport.CompileError> parseListing(List<String> lines, String sourceFile) {
    List<BuildReport.CompileError> errors = new ArrayList<BuildReport.CompileError>();
    BuildReport.CompileError last = null;
    for (String line : lines) {
      Matcher m = SQL_LISTING_MESSAGE.matcher(line.trim());
      if (m.matches()) {
        last = new BuildReport.CompileError();
        last.file = sourceFile;
        last.id = m.group(1);
        last.severity = toInt(m.group(2));
        last.line = toInt(m.group(3));
        last.endLine = last.line;
        last.message = m.group(4).trim();
        Matcher position = SQL_POSITION.matcher(last.message);
        if (position.find()) last.column = toInt(position.group(1));
        errors.add(last);
      } else if (last != null) {
        Matcher more = LISTING_CONTINUED.matcher(line);
        if (more.matches()) last.message += " " + more.group(1).trim();
        else last = null;
      }
    }
    return errors;
  }

  private static final Pattern SQL_LISTING_MESSAGE = Pattern.compile("^(SQ[A-Z0-9]{5})\\s+(\\d{1,2})\\s+(\\d+)\\s+(.*)$");
  private static final Pattern LISTING_CONTINUED = Pattern.compile("^ {21}(\\S.*)$");  // the TEXT column (21), under the message; "Message Summary" is at 20
  private static final Pattern SQL_POSITION = Pattern.compile("Position (\\d+)");

  /* First record is "TIMESTAMP 0 yyyyMMddHHmmss"; the member must not predate the target build */
  private static boolean isFresh(List<String> records, Timestamp since) {
    if (since == null) return true;
    for (String record : records) {
      if (record == null || !record.trim().startsWith("TIMESTAMP")) continue;
      String[] t = record.trim().split("\\s+");
      if (t.length < 3) return false;
      try {
        long written = new SimpleDateFormat("yyyyMMddHHmmss").parse(t[2]).getTime();
        return written >= since.getTime() - 1000;  // record has second precision
      } catch (ParseException e) {
        return false;
      }
    }
    return false;
  }

  private static String relative(String path, String baseDir) {
    if (baseDir == null || baseDir.isEmpty()) return path;
    String base = baseDir.endsWith("/") ? baseDir : baseDir + "/";
    return path.startsWith(base) ? path.substring(base.length()) : path;
  }

  private static int toInt(String value) {
    try {
      return Integer.parseInt(value.trim());
    } catch (NumberFormatException e) {
      return 0;
    }
  }
}
