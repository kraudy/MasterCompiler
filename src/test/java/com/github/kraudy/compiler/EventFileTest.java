package com.github.kraudy.compiler;

import static org.junit.jupiter.api.Assertions.assertEquals;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;

import org.junit.jupiter.api.Test;

/* EVFEVENT records as the IBM i writes them for SQLRPGLE (RPG pre-pass, SQL precompiler, RPG compiler), names generic */
class EventFileTest {
  private static final String BASE = "/home/USER1/app";
  private static final String MAIN = BASE + "/APPSQL.pgm.sqlrpgle";
  private static final String COPY = BASE + "/appcopy.rpgleinc";
  private static final String PRE = "QTEMP/QSQLPRE(APPSQL)";
  private static final String TEMP = "QTEMP/QSQLTEMP1(APPSQL)";
  private static final String COMPILED = "/QSYS.LIB/QTEMP.LIB/QSQLTEMP1.FILE/APPSQL.MBR";

  private static String fileId(String id, int line, String name) {
    return String.format("FILEID     0 %s %06d %03d %s 20260101120000 0", id, line, name.length(), name);
  }

  private static String error(int line, String id, String text) {
    return String.format("ERROR      0 001 1 %06d %06d 005 %06d 005 %s S 30 %03d %s", line, line, line, id, text.length(), text);
  }

  /* The compiler's block: its errors against the SQL precompiler's output */
  private static List<String> compiled(String... errors) {
    List<String> records = new ArrayList<String>(Arrays.asList("PROCESSOR  0 000 1", fileId("001", 0, COMPILED)));
    records.addAll(Arrays.asList(errors));
    records.add("ERROR      0 001 0 000000 000000 000 000000 000 RNS9308 T 50 018 Compilation stops");
    return records;
  }

  private static String where(BuildReport.CompileError e) {
    return e.file + ":" + e.line;
  }

  /* /COPY of a **free member: the pre-pass adds **END-FREE (line 4), the copybook is QSQLPRE 5-8 */
  @Test
  void copybookErrorsGoBackToTheCopybookThroughBothPreprocessors() {
    List<String> records = new ArrayList<String>(Arrays.asList(
        "TIMESTAMP  0 20260101120001",
        "PROCESSOR  0 999 1", fileId("999", 0, PRE), fileId("001", 0, MAIN), fileId("002", 3, COPY),
        "EXPANSION  0 000 000000 000000 999 000004 000004",
        "FILEEND    0 002 000004", "FILEEND    0 001 000008", "FILEEND    0 999 000013",
        "PROCESSOR  0 999 1", fileId("999", 0, TEMP), fileId("001", 0, PRE),
        "EXPANSION  0 001 000000 000000 999 000007 000080",
        "EXPANSION  0 001 000010 000010 999 000085 000092",
        "FILEEND    0 001 000013", "FILEEND    0 999 000095"));
    records.addAll(compiled(error(81, "RNF5358", "The EVAL operation is missing an expression."),
        error(82, "RNF0724", "The statement type is out of sequence."),
        error(93, "RNF0637", "An operand was expected but was not found."),
        error(88, "RNF7030", "In the code the precompiler wrote."),
        error(40, "RNF7031", "In the SQLCA it added.")));
    List<BuildReport.CompileError> errors = EventFile.parse(records, BASE);
    assertEquals("appcopy.rpgleinc:3", where(errors.get(0)));
    assertEquals("appcopy.rpgleinc:4", where(errors.get(1)));
    assertEquals("APPSQL.pgm.sqlrpgle:6", where(errors.get(2)));
    assertEquals("APPSQL.pgm.sqlrpgle:5", where(errors.get(3)));  // the EXEC SQL statement's line
    assertEquals("APPSQL.pgm.sqlrpgle:0", where(errors.get(4)));  // added code: the top of the source
    assertEquals("APPSQL.pgm.sqlrpgle:0", where(errors.get(5)));
    assertEquals(errors.get(2).line, errors.get(2).endLine);
  }

  /* A walk that does not add up (here a copybook the pre-pass did not copy line by line): only shifted back */
  @Test
  void aWalkThatDoesNotAddUpFallsBackToTheShift() {
    List<String> records = new ArrayList<String>(Arrays.asList(
        "PROCESSOR  0 999 1", fileId("999", 0, PRE), fileId("001", 0, MAIN), fileId("002", 3, COPY),
        "FILEEND    0 002 000003",
        "EXPANSION  0 000 000000 000000 999 000004 000005",
        "FILEEND    0 001 000008", "FILEEND    0 999 000010",
        "PROCESSOR  0 999 1", fileId("999", 0, TEMP), fileId("001", 0, PRE),
        "EXPANSION  0 001 000000 000000 999 000006 000079",
        "EXPANSION  0 001 000007 000007 999 000082 000089",
        "FILEEND    0 001 000010", "FILEEND    0 999 000092"));
    records.addAll(compiled(error(90, "RNF0637", "An operand was expected but was not found.")));
    assertEquals("APPSQL.pgm.sqlrpgle:6", where(EventFile.parse(records, BASE).get(0)));
  }

  /* No RPGPPOPT: the SQL precompiler reads the source itself; a statement on lines 4-6, no FILEEND for the output */
  @Test
  void oneSqlPassWithAMultiLineStatement() {
    List<String> records = new ArrayList<String>(Arrays.asList(
        "PROCESSOR  0 999 1", fileId("999", 0, TEMP), fileId("001", 0, MAIN),
        "EXPANSION  0 001 000000 000000 999 000003 000012",
        "EXPANSION  0 001 000004 000006 999 000017 000021",
        "FILEEND    0 001 000009"));
    records.addAll(compiled(error(13, "RNF0001", "Line 3."), error(18, "RNF0002", "In the statement."),
        error(22, "RNF0003", "Line 7."), error(24, "RNF0004", "Line 9.")));
    List<BuildReport.CompileError> errors = EventFile.parse(records, BASE);
    assertEquals("APPSQL.pgm.sqlrpgle:3", where(errors.get(0)));
    assertEquals("APPSQL.pgm.sqlrpgle:4", where(errors.get(1)));
    assertEquals("APPSQL.pgm.sqlrpgle:7", where(errors.get(2)));
    assertEquals("APPSQL.pgm.sqlrpgle:9", where(errors.get(3)));
  }

  /* main includes A at line 2, A includes B at its line 1; the pre-pass adds nothing */
  @Test
  void nestedIncludes() {
    String a = BASE + "/a.rpgleinc";
    String b = BASE + "/b.rpgleinc";
    List<String> records = new ArrayList<String>(Arrays.asList(
        "PROCESSOR  0 999 1", fileId("999", 0, PRE), fileId("001", 0, MAIN), fileId("002", 2, a), fileId("003", 1, b),
        "FILEEND    0 003 000002", "FILEEND    0 002 000003", "FILEEND    0 001 000004", "FILEEND    0 999 000009",
        "PROCESSOR  0 999 1", fileId("999", 0, TEMP), fileId("001", 0, PRE), "FILEEND    0 001 000009", "FILEEND    0 999 000009"));
    records.addAll(compiled(error(2, "RNF0001", "main 2"), error(3, "RNF0002", "a 1"), error(4, "RNF0003", "b 1"),
        error(5, "RNF0004", "b 2"), error(6, "RNF0005", "a 2"), error(8, "RNF0006", "main 3")));
    List<BuildReport.CompileError> errors = EventFile.parse(records, BASE);
    assertEquals(Arrays.asList("APPSQL.pgm.sqlrpgle:2", "a.rpgleinc:1", "b.rpgleinc:1", "b.rpgleinc:2", "a.rpgleinc:2",
        "APPSQL.pgm.sqlrpgle:3"), Arrays.asList(where(errors.get(0)), where(errors.get(1)), where(errors.get(2)),
        where(errors.get(3)), where(errors.get(4)), where(errors.get(5))));
  }

  /* A long IFS name goes on in FILEIDCONT; the length gives where it ends, blanks at either side of the cut kept */
  @Test
  void fileIdContinuation() {
    String longName = BASE + "/a folder with spaces/APPSQL.pgm.sqlrpgle";
    int blank = longName.indexOf(' ');
    for (int cutAt : new int[] { 20, blank, blank + 1 }) {
      List<String> records = new ArrayList<String>(Arrays.asList(
          "PROCESSOR  0 000 1",
          String.format("FILEID     0 001 000000 %03d %s", longName.length(), longName.substring(0, cutAt)),
          "FILEIDCONT 0 001 000000 000 " + longName.substring(cutAt) + " 20260101120000 0",
          error(7, "RNF0637", "An operand was expected but was not found.")));
      assertEquals("a folder with spaces/APPSQL.pgm.sqlrpgle:7", where(EventFile.parse(records, BASE).get(0)), "cut at " + cutAt);
    }
  }

  /* An output that names itself as input: mapped a few times, then left */
  @Test
  void aLoopEnds() {
    List<String> records = new ArrayList<String>(Arrays.asList(
        "PROCESSOR  0 999 1", fileId("999", 0, TEMP), fileId("001", 0, TEMP), "FILEEND    0 001 000005", "FILEEND    0 999 000005"));
    records.addAll(compiled(error(3, "RNF0637", "An operand was expected but was not found.")));
    assertEquals(TEMP + ":3", where(EventFile.parse(records, BASE).get(0)));
  }
}
