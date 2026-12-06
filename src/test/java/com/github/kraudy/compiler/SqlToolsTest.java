package com.github.kraudy.compiler;

import static org.junit.jupiter.api.Assertions.*;

import java.lang.reflect.InvocationHandler;
import java.lang.reflect.Method;
import java.lang.reflect.Proxy;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.Statement;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;

import org.junit.jupiter.api.Test;

import com.fasterxml.jackson.databind.JsonNode;

/** The sql tool's statement check (the connection itself is read only too). No IBM i. */
public class SqlToolsTest {

  @Test
  void test_Read_Only_Statements_Pass() {
    assertEquals("select * from CUSTMAST", SqlTools.checkReadOnly("  select * from CUSTMAST;"));
    assertEquals("VALUES CURRENT DATE", SqlTools.checkReadOnly("-- today\nVALUES CURRENT DATE"));
    assertTrue(SqlTools.checkReadOnly("/* recent */ WITH X AS (SELECT 1 FROM SYSIBM.SYSDUMMY1) SELECT * FROM X").startsWith("WITH"));
    assertTrue(SqlTools.checkReadOnly("SELECT ';' FROM SYSIBM.SYSDUMMY1").contains("';'"), "a ; inside a literal is fine");
  }

  @Test
  void test_Writes_And_Several_Statements_Refused() {
    assertThrows(IllegalArgumentException.class, () -> SqlTools.checkReadOnly("DELETE FROM CUSTMAST"));
    assertThrows(IllegalArgumentException.class, () -> SqlTools.checkReadOnly("update CUSTMAST set X = 1"));
    assertThrows(IllegalArgumentException.class, () -> SqlTools.checkReadOnly("CALL QSYS2.QCMDEXC('DLTLIB X')"));
    assertThrows(IllegalArgumentException.class, () -> SqlTools.checkReadOnly("SELECT 1 FROM SYSIBM.SYSDUMMY1; DROP TABLE X"));
    assertThrows(IllegalArgumentException.class, () -> SqlTools.checkReadOnly("-- just a comment"));
  }

  /* A ResultSet over these rows (strings; getInt reads one as a number) */
  private static ResultSet rows(List<String[]> rows) {
    int[] at = { -1 };
    return (ResultSet) Proxy.newProxyInstance(ResultSet.class.getClassLoader(), new Class<?>[] { ResultSet.class }, (p, m, a) -> {
      switch (m.getName()) {
        case "next": return ++at[0] < rows.size();
        case "getString": return rows.get(at[0])[(Integer) a[0] - 1];
        case "getInt": return Integer.parseInt(rows.get(at[0])[(Integer) a[0] - 1]);
        case "close": return null;
        default: throw new UnsupportedOperationException(m.getName());
      }
    });
  }

  /*
   * A system's OBJECT_STATISTICS: libraries LIBA, LIBB (on the library list), LIBC; LIBB holds a *PGM LIBA. Of every
   * library it lists every *LIB whatever the name, as the real one does; of QSYS only the one named
   */
  private static Connection system(List<String> asked) {
    return (Connection) Proxy.newProxyInstance(Connection.class.getClassLoader(), new Class<?>[] { Connection.class }, (p, m, a) -> {
      if (m.getName().equals("createStatement")) {  // the library list
        return Proxy.newProxyInstance(Statement.class.getClassLoader(), new Class<?>[] { Statement.class }, (q, n, b) ->
            n.getName().equals("executeQuery") ? rows(Arrays.asList(new String[] { "LIBB", "1" }, new String[] { "LIBA", "2" })) : null);
      }
      if (m.getName().equals("prepareStatement")) {
        return Proxy.newProxyInstance(PreparedStatement.class.getClassLoader(), new Class<?>[] { PreparedStatement.class },
            new Prepared((String) a[0], asked));
      }
      return null;
    });
  }

  private static final class Prepared implements InvocationHandler {
    /* name, library, type, SQL name */
    private static final String[][] LIBRARIES = { { "LIBA", "QSYS", "*LIB", "" }, { "LIBB", "QSYS", "*LIB", "" },
        { "LIBC", "QSYS", "*LIB", "" }, { "APPDA00001", "QSYS", "*LIB", "APP_DATA" } };
    private static final String[][] OTHERS = { { "LIBA", "LIBB", "*PGM", "" }, { "CUSTO00001", "LIBA", "*FILE", "CUSTOMER_ORDERS" } };
    private final String sql;
    private final List<String> asked;
    private final String[] params = new String[3];

    Prepared(String sql, List<String> asked) {
      this.sql = sql;
      this.asked = asked;
    }

    public Object invoke(Object proxy, Method m, Object[] a) {
      switch (m.getName()) {
        case "setString": params[(Integer) a[0] - 1] = (String) a[1]; return null;
        case "setQueryTimeout": case "close": return null;
        case "executeQuery":
          if (sql.contains("SQL_CHECK_AUTHORITY")) return rows(Arrays.<String[]>asList(new String[] { "1" }));
          asked.add(params[0] + " " + params[1]);
          List<String[]> out = new ArrayList<String[]>();
          if (params[1].contains("*LIB")) {
            for (String[] l : LIBRARIES) {
              if (params[0].equals("*ALL") || l[0].equals(params[2]) || l[3].equals(params[2])) out.add(new String[] { l[1], l[2], "PROD", "", "", l[0], l[3] });
            }
          }
          if (params[0].equals("*ALL")) {  // OBJECT_STATISTICS takes the system name or the SQL name
            for (String[] o : OTHERS) {
              if (params[1].contains(o[2]) && (o[0].equals(params[2]) || o[3].equals(params[2]))) out.add(new String[] { o[1], o[2], "", "", "", o[0], o[3] });
            }
          }
          return rows(out);
        default: throw new UnsupportedOperationException(m.getName());
      }
    }
  }

  @Test
  void aLibraryIsFoundByItsName() throws Exception {
    List<String> asked = new ArrayList<String>();
    JsonNode lib = new SqlTools().findObject(system(asked), "liba", "*LIB");
    assertEquals(1, lib.path("libraries").size(), "the library named, not every library: " + lib);
    assertEquals("LIBA", lib.path("libraries").get(0).path("name").asText());
    assertEquals("QSYS", lib.path("libraries").get(0).path("library").asText());
    assertEquals(2, lib.path("libraries").get(0).path("libraryListPosition").asInt(), "a library's own place on the list");
    assertEquals("QSYS/LIBA *LIB", lib.path("resolvesTo").asText());
    assertEquals(Arrays.asList("QSYS *LIB"), asked, "libraries are looked up in QSYS");

    asked.clear();
    JsonNode both = new SqlTools().findObject(system(asked), "LIBA", "*LIB *PGM");
    assertEquals(Arrays.asList("QSYS *LIB", "*ALL *PGM"), asked);
    assertEquals(2, both.path("libraries").size(), both.toString());
    assertEquals("LIBB/LIBA *PGM", both.path("resolvesTo").asText(), "the program's library is first on the list");
    assertEquals(1, new SqlTools().findObject(system(asked), "LIBC", "*LIB").path("libraries").size());
    assertEquals(0, new SqlTools().findObject(system(asked), "NOPE", "*LIB").path("libraries").size());

    /* by its SQL name: OBJNAME is the system name */
    JsonNode file = new SqlTools().findObject(system(asked), "customer_orders", "*FILE");
    assertEquals(1, file.path("libraries").size(), file.toString());
    assertEquals("CUSTO00001", file.path("libraries").get(0).path("name").asText());
    assertEquals("CUSTOMER_ORDERS", file.path("libraries").get(0).path("sqlName").asText());
    assertEquals("LIBA/CUSTO00001 *FILE", file.path("resolvesTo").asText(), "the system name, as commands take it");
    JsonNode schema = new SqlTools().findObject(system(asked), "APP_DATA", "*LIB");
    assertEquals("APPDA00001", schema.path("libraries").get(0).path("name").asText(), schema.toString());
  }

  @Test
  void omittedColumnsAreNamedOnTheCommandLine() {
    com.fasterxml.jackson.databind.node.ObjectNode result = Mappers.json().createObjectNode();
    result.putArray("columns").add("A");
    result.putArray("rows");
    result.put("rowCount", 0);
    result.put("columnsOmitted", 2);
    result.putArray("omittedColumns").add("B").add("C");
    assertTrue(SqlQuery.format(result).endsWith("2 more columns not shown: B C"), SqlQuery.format(result));
  }

  private static Connection queryConnection(List<String[]> data) {
    return (Connection) Proxy.newProxyInstance(Connection.class.getClassLoader(), new Class<?>[] { Connection.class }, (p, m, a) -> {
      if ("createStatement".equals(m.getName())) {
        return Proxy.newProxyInstance(Statement.class.getClassLoader(), new Class<?>[] { Statement.class }, (q, n, b) ->
            "executeQuery".equals(n.getName()) ? rows(data) : null);
      }
      return null;
    });
  }

  @Test
  void libraryListStatePreservesLongSchemaFiltersQtempAndHandlesMissingCurrent() throws Exception {
    SqlTools.LibraryListState state = SqlTools.libraryListState(queryConnection(Arrays.asList(
        new String[] { "CURRENT", "LONG_CURRENT_SCHEMA", "LONGC00001" },
        new String[] { "USER", "QTEMP", "QTEMP" },
        new String[] { "USER", "QGPL", "QGPL" })));
    assertEquals("LONG_CURRENT_SCHEMA", state.currentLibrary);
    assertEquals(Arrays.asList("LONGC00001", "QGPL"), state.libraryList);
    assertEquals("CHGLIBL LIBL(QGPL) CURLIB(LONGC00001)", state.command);

    SqlTools.LibraryListState noCurrent = SqlTools.libraryListState(queryConnection(
        Arrays.<String[]>asList(new String[] { "USER", "QTEMP", "QTEMP" })));
    assertEquals("*CURLIB", noCurrent.currentLibrary);
    assertTrue(noCurrent.libraryList.isEmpty());
    assertEquals("CHGLIBL LIBL(*NONE) CURLIB(*CRTDFT)", noCurrent.command);
  }

  private static Connection spoolConnection(List<String[]> dataRows) {
    return (Connection) Proxy.newProxyInstance(Connection.class.getClassLoader(), new Class<?>[] { Connection.class }, (p, m, a) -> {
      if ("prepareStatement".equals(m.getName())) {
        String sql = (String) a[0];
        return Proxy.newProxyInstance(PreparedStatement.class.getClassLoader(), new Class<?>[] { PreparedStatement.class }, (q, n, b) -> {
          switch (n.getName()) {
            case "setString": case "setInt": case "setLong": case "setQueryTimeout": case "close": return null;
            case "executeQuery":
              if (sql.contains("SPOOLED_FILE_INFO")) {
                int[] at = { -1 };
                return Proxy.newProxyInstance(ResultSet.class.getClassLoader(), new Class<?>[] { ResultSet.class }, (r, rm, ra) -> {
                  switch (rm.getName()) {
                    case "next": return ++at[0] == 0;
                    case "getString": return "123456/USER/JOB";
                    case "getInt": return 1;
                    case "getTimestamp": return java.sql.Timestamp.valueOf("2026-01-01 00:00:00");
                    case "close": return null;
                    default: throw new UnsupportedOperationException(rm.getName());
                  }
                });
              }
              int[] at = { -1 };
              return Proxy.newProxyInstance(ResultSet.class.getClassLoader(), new Class<?>[] { ResultSet.class }, (r, rm, ra) -> {
                switch (rm.getName()) {
                  case "next": return ++at[0] < dataRows.size();
                  case "getInt": return Integer.parseInt(dataRows.get(at[0])[(Integer) ra[0] - 1]);
                  case "getLong": return Long.parseLong(dataRows.get(at[0])[(Integer) ra[0] - 1]);
                  case "getString": return dataRows.get(at[0])[(Integer) ra[0] - 1];
                  case "close": return null;
                  default: throw new UnsupportedOperationException(rm.getName());
                }
              });
            default: throw new UnsupportedOperationException(n.getName());
          }
        });
      }
      return null;
    });
  }

  @Test
  void spoolReadHandlesEmptySpoolAndStartLinePastEnd() throws Exception {
    JsonNode empty = SpoolFiles.read(spoolConnection(new ArrayList<String[]>()), "QPRINT", "", 0, 1, 50);
    assertEquals(0, empty.path("totalLines").asInt());
    assertEquals(0, empty.path("lines").size());
    assertFalse(empty.has("more"));

    /* When startLine > totalLines, the Db2 query still returns RN=1 so totalLines is preserved while lines stays empty */
    JsonNode pastEnd = SpoolFiles.read(
        spoolConnection(Arrays.<String[]>asList(new String[] { "3", "1", "first line   " })),
        "QPRINT", "", 0, 10, 50);
    assertEquals(3, pastEnd.path("totalLines").asInt());
    assertEquals(10, pastEnd.path("startLine").asInt());
    assertEquals(0, pastEnd.path("lines").size());
    assertFalse(pastEnd.has("more"));
  }
}
