package com.github.kraudy.compiler;

import static org.junit.jupiter.api.Assertions.*;

import java.lang.reflect.Proxy;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;
import java.sql.Timestamp;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.function.Function;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

import org.junit.jupiter.api.Test;

import com.fasterxml.jackson.databind.JsonNode;

/**
 * find_object's authority check (typed, of a file only, prepared once), *LIBL resolution with the system part,
 * download_object's diagnostics, import_source's DDL for a table whose recorded member is gone. No IBM i.
 */
public class CatalogFeedbackTest {

  /* A ResultSet over rows, read by position (1-based) or by the column names given */
  private static ResultSet results(List<Object[]> rows, List<String> names) {
    int[] at = { -1 };
    return (ResultSet) Proxy.newProxyInstance(ResultSet.class.getClassLoader(), new Class<?>[] { ResultSet.class }, (r, m, a) -> {
      if (m.getName().equals("next")) return ++at[0] < rows.size();
      if (m.getName().equals("close")) return null;
      int column = a[0] instanceof Integer ? (Integer) a[0] - 1 : names.indexOf(a[0]);
      Object value = rows.get(at[0])[column];
      switch (m.getName()) {
        case "getInt": return ((Number) value).intValue();
        case "getString": return value == null ? null : value.toString();
        default: return value;
      }
    });
  }

  /*
   * A connection whose every query answers rows(sql + " " + its string parameters); prepared counts the statements
   * prepared, by their SQL
   */
  private static Connection connection(Function<String, List<Object[]>> rows, List<String> prepared, List<String> names) {
    return (Connection) Proxy.newProxyInstance(Connection.class.getClassLoader(), new Class<?>[] { Connection.class }, (c, m, a) -> {
      if (m.getName().equals("createStatement")) {
        return Proxy.newProxyInstance(Statement.class.getClassLoader(), new Class<?>[] { Statement.class }, (s, n, b) ->
            n.getName().equals("executeQuery") ? results(rows.apply((String) b[0]), names) : null);
      }
      if (!m.getName().equals("prepareStatement")) return null;
      String sql = (String) a[0];
      prepared.add(sql);
      Map<Integer, Object> params = new HashMap<Integer, Object>();
      return Proxy.newProxyInstance(PreparedStatement.class.getClassLoader(), new Class<?>[] { PreparedStatement.class }, (p, n, b) -> {
        switch (n.getName()) {
          case "setString": params.put((Integer) b[0], b[1]); return null;
          case "executeQuery":
            StringBuilder asked = new StringBuilder(sql);
            for (int i = 1; params.containsKey(i); i++) asked.append(' ').append(params.get(i));
            return results(rows.apply(asked.toString()), names);
          default: return null;
        }
      });
    });
  }

  private static final Pattern MARKER = Pattern.compile("\\?");

  @Test
  void theAuthorityCheckTypesItsMarkersAndAsksOfAFileOnly() {
    Matcher markers = MARKER.matcher(SqlTools.Authority.CHECK);
    int count = 0;
    while (markers.find()) count++;
    assertEquals(2, count, "SQL_CHECK_AUTHORITY takes a library and a file, nothing else: " + SqlTools.Authority.CHECK);
    assertEquals(2, SqlTools.Authority.CHECK.split("CAST\\(\\? AS VARCHAR\\(10\\)\\)", -1).length - 1,
        "each marker typed: an untyped one is SQL0418 in the joblog");

    List<String> prepared = new ArrayList<String>();
    Connection c = connection(sql -> Collections.singletonList(new Object[] { sql.endsWith("LIB1 FILE1") ? 1 : 0 }), prepared,
        Collections.<String>emptyList());
    try (SqlTools.Authority authority = new SqlTools.Authority(c)) {
      assertNull(authority.of("LIB1", "PGM1", "*PGM"), "a program: no SQL check answers it");
      assertTrue(prepared.isEmpty(), "nothing prepared until a file is asked");
      assertEquals("yes", authority.of("LIB1", "FILE1", "*FILE"));
      assertEquals("no", authority.of("LIB2", "FILE2", "*FILE"));
    }
    assertEquals(1, prepared.size(), "prepared once for every file of the answer");
  }

  /* LIBRARY_LIST_INFO in order (QTEMP among them), and OBJECT_STATISTICS of a *SRVPGM in QSYS and a *FILE in LIB2 */
  private static List<Object[]> catalog(String sql) {
    if (sql.startsWith("SELECT TRIM(SYSTEM_SCHEMA_NAME) FROM QSYS2.LIBRARY_LIST_INFO")) {
      return Arrays.asList(new Object[] { "QSYS" }, new Object[] { "QSYS2" }, new Object[] { "QTEMP" }, new Object[] { "LIB1" },
          new Object[] { "LIB2" });
    }
    if (sql.contains("SQL_CHECK_AUTHORITY")) return Collections.singletonList(new Object[] { 1 });
    if (sql.contains("OBJECT_STATISTICS")) {
      List<Object[]> rows = new ArrayList<Object[]>();
      if (sql.contains("SRVPGM1")) rows.add(new Object[] { "QSYS", "*SRVPGM", "", "", "", "SRVPGM1", "" });
      if (sql.contains("FILE1")) rows.add(new Object[] { "LIB2", "*FILE", "PF", "", "TABLE", "FILE1", "" });
      return rows;
    }
    return Collections.emptyList();
  }

  @Test
  void findObjectResolvesTheSystemPartAndChecksAFileOnly() throws Exception {
    List<String> prepared = new ArrayList<String>();
    JsonNode srvpgm = new SqlTools().findObject(connection(CatalogFeedbackTest::catalog, prepared, Collections.<String>emptyList()),
        "srvpgm1", "*SRVPGM");
    assertEquals("QSYS/SRVPGM1 *SRVPGM", srvpgm.path("resolvesTo").asText(), "QSYS is on *SYSLIBL: " + srvpgm);
    assertEquals(1, srvpgm.path("libraries").get(0).path("libraryListPosition").asInt());
    assertFalse(srvpgm.path("libraries").get(0).has("authorized"), "no check answers of a service program: " + srvpgm);
    assertEquals("QSYS QSYS2 LIB1 LIB2", srvpgm.path("libraryList").asText(), "the whole list, QTEMP left out");
    assertTrue(prepared.stream().noneMatch(s -> s.contains("SQL_CHECK_AUTHORITY")), "no authority statement for it");

    JsonNode file = new SqlTools().findObject(connection(CatalogFeedbackTest::catalog, prepared, Collections.<String>emptyList()),
        "FILE1", "*FILE");
    assertEquals("yes", file.path("libraries").get(0).path("authorized").asText(), file.toString());
    assertEquals(4, file.path("libraries").get(0).path("libraryListPosition").asInt());
  }

  @Test
  void aNameIsResolvedOnTheLibraryListInOneStatement() throws Exception {
    List<String> prepared = new ArrayList<String>();
    Connection c = connection(sql -> sql.endsWith("*SRVPGM SRVPGM1") ? Collections.singletonList(new Object[] { "QSYS" })
        : Collections.<Object[]>emptyList(), prepared, Collections.<String>emptyList());
    assertEquals("QSYS", SqlTools.libraryOf(c, "srvpgm1", "*SRVPGM"));
    assertNull(SqlTools.libraryOf(c, "OTHER1", "*SRVPGM"));
    assertEquals(2, prepared.size(), "one statement a name");
    String sql = prepared.get(0);
    assertTrue(sql.contains("OBJECT_STATISTICS('*LIBL'") && sql.contains("ORDER BY L.ORDINAL_POSITION")
        && sql.contains("FETCH FIRST 1 ROW ONLY"), "*LIBL in the list's own order: " + sql);
  }

  private static final List<String> JOBLOG = Arrays.asList("MESSAGE_TIMESTAMP", "MESSAGE_ID", "SEVERITY", "MESSAGE_TEXT",
      "MESSAGE_TYPE");

  @Test
  void aFailedSaveSaysWhichObjectsItCouldNotSave() {
    Timestamp at = Timestamp.valueOf("2026-12-04 10:00:00");
    /* as the IBM i sends them: each CPF3760 a diagnostic of severity 20, the escape 30 */
    List<Object[]> joblog = Arrays.asList(new Object[] { at, "CPC7301", 0, "File SAVF1 created in library QTEMP.", "COMPLETION" },
        new Object[] { at, "CPF3760", 20, "Not authorized to save object FILE1.", "DIAGNOSTIC" },
        new Object[] { at, "CPF3760", 20, "Not authorized to save object FILE2.", "DIAGNOSTIC" },
        new Object[] { at, "CPI0001", 20, "An informational message of the same severity.", "INFORMATIONAL" },
        new Object[] { at, "CPF3770", 30, "No objects saved or restored for library LIB1.", "ESCAPE" });
    List<String> asked = new ArrayList<String>();
    Connection c = connection(sql -> {
      asked.add(sql);
      return joblog;
    }, new ArrayList<String>(), JOBLOG);
    String why = McpServer.whyFailed(new CommandExecutor(c, false, false, false), at, new SQLException("SQL0443 CPF3770"));
    assertTrue(why.startsWith("CPF3770 No objects saved"), why);
    assertTrue(why.contains("CPF3760 Not authorized to save object FILE1. (and 1 more CPF3760)"), "the diagnostics before it: " + why);
    assertFalse(why.contains("CPI0001") || why.contains("CPC7301"), "a diagnostic by its type, not any message of severity 20: " + why);
    assertTrue(asked.get(0).contains("MESSAGE_TIMESTAMP > '" + at + "'"), "only the messages since the copy started");

    Connection unread = connection(sql -> {
      throw new IllegalStateException("joblog not there");
    }, new ArrayList<String>(), JOBLOG);
    assertEquals("SQL0443 CPF3770", McpServer.whyFailed(new CommandExecutor(unread, false, false, false), at,
        new SQLException("SQL0443 CPF3770")), "the call's own text when the joblog cannot be read");
  }

  /* OBJECT_STATISTICS's row as SourceLocator reads it: lib, name, type, attribute, SQL type, source lib/file/member */
  private static Object[] object(String type, String attribute, String sqlType, String srcLib, String srcFile, String srcMbr) {
    return new Object[] { "LIB1", "OBJ1", type, attribute, sqlType, srcLib, srcFile, srcMbr, null, "LONG_OBJECT_1", 3 };
  }

  private static SourceLocator.SourceRef locate(Object[] row, List<String> asked) throws Exception {
    Connection c = connection(sql -> {
      asked.add(sql);
      return sql.contains("OBJECT_STATISTICS") ? Collections.singletonList(row) : Collections.<Object[]>emptyList();
    }, new ArrayList<String>(), Collections.<String>emptyList());
    List<SourceLocator.Located> found = new SourceLocator(c).locate(Collections.singletonList("LIB1/OBJ1"), true);
    assertEquals(1, found.get(0).sources.size(), found.get(0).note);
    return found.get(0).sources.get(0);
  }

  @Test
  void aTableBuiltFromQtempGetsItsDdl() throws Exception {
    List<String> asked = new ArrayList<String>();
    SourceLocator.SourceRef qtemp = locate(object("*FILE", "PF", "TABLE", "QTEMP", "QSQLSRC", "MBR1"), asked);
    assertEquals("ddl", qtemp.status, qtemp.note);
    assertEquals("TABLE", qtemp.ddlType);
    assertEquals("LONG_OBJECT_1", qtemp.ddlName, "GENERATE_SQL names the object");
    assertTrue(qtemp.recordedSource.startsWith("QTEMP/QSQLSRC/MBR1"), qtemp.recordedSource);
    assertTrue(asked.stream().noneMatch(s -> s.contains("SYSPARTITIONSTAT")), "MC's own QTEMP is not looked in");

    SourceLocator.SourceRef deleted = locate(object("*FILE", "PF", "TABLE", "LIB1", "QSQLSRC", "MBR1"), new ArrayList<String>());
    assertEquals("ddl", deleted.status, "a member deleted since: its DDL too");
    assertTrue(deleted.note.contains("The member no longer exists"), deleted.note);

    SourceLocator.SourceRef program = locate(object("*CMD", "", "", "LIB1", "QCMDSRC", "CMD1"), new ArrayList<String>());
    assertEquals(SourceLocator.MISSING, program.status, "no DDL for a command: still missing");
    assertNull(program.recordedSource);

    SourceLocator.SourceRef none = locate(object("*FILE", "PF", "TABLE", "", "", ""), new ArrayList<String>());
    assertEquals("ddl", none.status);
    assertNull(none.recordedSource, "no member recorded");
    assertTrue(none.note.startsWith("No source member recorded"), none.note);
  }
}
