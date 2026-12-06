package com.github.kraudy.compiler;

import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.ResultSetMetaData;
import java.sql.SQLException;
import java.sql.Statement;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.ibm.as400.access.AS400;
import com.ibm.as400.access.AS400JDBCDataSource;

/*
 * The sql and find_object MCP tools.
 *
 * sql: one SELECT / VALUES / WITH statement (checkReadOnly, checkWithDb2) on a connection the driver keeps read only
 * (JT400 access "read only", or "read call" for the MCP server's ReadConnection, which changes its library list with
 * CHGLIBL; with --single-connection the build connection, inside a READ ONLY transaction: reading()), with the spec's
 * library list (system naming, so unqualified names resolve as the programs see them), a row and a column limit and a
 * timeout.
 *
 * find_object: every library holding NAME (of a type), the one the library list picks, and whether
 * the user is authorized to use it.
 */
final class SqlTools {
  private static final org.slf4j.Logger logger = org.slf4j.LoggerFactory.getLogger(SqlTools.class);
  static final int DEFAULT_ROWS = 100;
  static final int MAX_ROWS = 1000;
  static final int DEFAULT_COLUMNS = 40;
  static final int MAX_VALUE_CHARS = 500;
  private static final int TIMEOUT_SECONDS = 60;

  private final ObjectMapper mapper = Mappers.json();
  private final int rowCap;            // a read-only connection's maxRows (0: MAX_ROWS)
  private final List<String> mask;     // its maskColumns: values shown as MASKED
  private final List<String> allowed;  // its libraries: the only ones read (null: the build system, any)

  SqlTools() {
    this(0, new ArrayList<String>(), null);
  }

  SqlTools(int rowCap, List<String> mask, List<String> allowed) {
    this.rowCap = rowCap;
    this.mask = mask;
    this.allowed = allowed;
  }

  private boolean guarded;  // queries on a connection that can write (--single-connection: the build connection)

  /* Queries in a read-only transaction (READ_ONLY_TRANSACTION), for a connection the driver does not keep read only */
  SqlTools guarded(boolean guarded) {
    this.guarded = guarded;
    return this;
  }

  interface SqlWork<T> {
    T run() throws SQLException;
  }

  /*
   * The server-side guard of a query on a connection that can write. Db2 refuses every SQL data change and DDL in a
   * READ ONLY transaction (SQL0817, SQLSTATE 25006; checked on PUB400). It needs commitment control: under NO COMMIT
   * Db2 ignores READ ONLY, so READ COMMITTED is set for the query and the connection's own settings come back after
   * the rollback. Not covered: what is not SQL data, e.g. a CL command or program a function runs (the SIDE_EFFECTS
   * list refuses the known ones). A failed rollback closes the connection: it may hold the transaction.
   */
  static final String READ_ONLY_TRANSACTION = "SET TRANSACTION ISOLATION LEVEL READ COMMITTED, READ ONLY";

  <T> T reading(Connection connection, SqlWork<T> work) throws SQLException {
    if (!guarded) return work.run();
    boolean autoCommit = connection.getAutoCommit();
    int isolation = connection.getTransactionIsolation();
    T result;
    try {
      connection.setAutoCommit(false);
      connection.setTransactionIsolation(Connection.TRANSACTION_READ_COMMITTED);
      try (Statement stmt = connection.createStatement()) {
        stmt.execute(READ_ONLY_TRANSACTION);
      }
      result = work.run();
    } finally {
      try {
        connection.rollback();
        connection.setTransactionIsolation(isolation);
        connection.setAutoCommit(autoCommit);
      } catch (SQLException e) {
        logger.warn("Could not end the read-only transaction ({}): closing the connection", e.getMessage());
        connection.close();
        throw e;  // no answer from a connection left in an unknown state
      }
    }
    return result;
  }

  static final String MASKED = "(masked)";
  /* Catalogs any connection may read besides its own libraries */
  static final List<String> CATALOGS = java.util.Arrays.asList("QSYS2", "SYSIBM", "SYSIBMADM", "SYSTOOLS", "QSYS");
  private static final java.util.Set<String> CATALOG_SET = new java.util.HashSet<String>(CATALOGS);
  private static final String SQL_NAME = "[A-Z$#@][A-Z0-9_$#@]*";
  private static final Pattern SLASH_QUALIFIED = Pattern.compile("(?<![A-Z0-9_$#@])(" + SQL_NAME + ")/[A-Z$#@\"]",
      Pattern.CASE_INSENSITIVE);
  private static final Pattern DOT_QUALIFIED = Pattern.compile("\\b(?:(?:FROM|JOIN)\\s+|TABLE\\s*\\(\\s*)(" + SQL_NAME
      + ")\\s*\\.\\s*[A-Z$#@\"]", Pattern.CASE_INSENSITIVE);
  private static final Pattern[] QUALIFIED_PATTERNS = { SLASH_QUALIFIED, DOT_QUALIFIED };
  private static final Pattern FROM_KEYWORD = Pattern.compile("\\bFROM\\b", Pattern.CASE_INSENSITIVE);

  /*
   * A read-only connection reads only its libraries (and the catalogs): LIB/NAME anywhere, LIB.NAME after
   * FROM / JOIN / TABLE(. A guard against reading the wrong library by mistake; the user's authority on that
   * IBM i is what really limits it.
   */
  static void checkLibraries(String sql, List<String> allowed) {
    String text = namesOnly(sql);
    List<String> refused = new ArrayList<String>();
    for (Pattern p : QUALIFIED_PATTERNS) {
      java.util.regex.Matcher m = p.matcher(text);
      while (m.find()) {
        String lib = m.group(1).toUpperCase(Locale.ROOT);
        if (!allowed.contains(lib) && !CATALOG_SET.contains(lib) && !refused.contains(lib)) refused.add(lib);
      }
    }
    if (!refused.isEmpty()) {
      throw new IllegalArgumentException("This connection reads only " + allowed + " (and the catalogs " + CATALOGS
          + "), not " + refused + ". For a division write it with spaces (A / B)");
    }
  }

  private static final Pattern WRITES = Pattern.compile(
      "\\b(INSERT|UPDATE|DELETE|MERGE|TRUNCATE|CREATE|DROP|ALTER|CALL|GRANT|REVOKE|RENAME|COMMENT|LABEL|SET|REFRESH|LOCK)\\b");
  /* Functions a SELECT can call that change the system (run a command, write a stream file, print). A list of known ones:
     the profile's authority is the real limit, a read-only server should use a profile that has no more than it needs */
  private static final Pattern SIDE_EFFECTS = Pattern.compile(
      "(?<![A-Z0-9_$#@])(QCMDEXC|QSYS_QCMDEXC|IFS_WRITE|IFS_WRITE_UTF8|IFS_WRITE_BINARY|LPRINTF)(?![A-Z0-9_$#@])", Pattern.CASE_INSENSITIVE);
  private static final Pattern DATA_CHANGE = Pattern.compile("\\b(FINAL|NEW|OLD)\\s+TABLE\\s*\\(", Pattern.CASE_INSENSITIVE);

  /*
   * Right before a query runs: Db2's own parse of it (QSYS2.PARSE_STATEMENT, which sees through comments, quoted names
   * and both namings) must show no table it would change (an INSERT inside FINAL TABLE) and, on a read-only
   * connection, no object outside its libraries and the catalogs. When Db2 cannot parse it (no rows: a syntax error, or
   * no names at all) the text checks above still apply.
   */
  void checkWithDb2(Connection connection, String statement) throws SQLException {
    checkWithDb2(connection, statement, this.allowed);
  }

  private void checkWithDb2(Connection connection, String statement, List<String> allowedLibs) throws SQLException {
    if (DATA_CHANGE.matcher(outsideQuotes(statement)).find()) {
      throw new IllegalArgumentException("The query changes data (FINAL / NEW / OLD TABLE): the sql tool only reads");
    }
    if (allowedLibs != null) checkLibraries(statement, allowedLibs);
    List<String> refused = new ArrayList<String>();
    PreparedStatement stmt;
    try {
      stmt = connection.prepareStatement(
          "SELECT NAME_TYPE, SCHEMA, NAME, USAGE_TYPE, SQL_STATEMENT_TYPE FROM TABLE(QSYS2.PARSE_STATEMENT(?, '*SYS'))");
    } catch (SQLException noParser) {
      return;  // a release without PARSE_STATEMENT: the text checks above (comments and quotes seen through) are left
    }
    try {
      stmt.setString(1, statement);
      try (ResultSet rs = stmt.executeQuery()) {
        boolean parsed = false;
        while (rs.next()) {
          parsed = true;
          String usage = String.valueOf(rs.getString(4)).trim();
          String type = String.valueOf(rs.getString(5)).trim();
          if (usage.equals("TARGET TABLE") || WRITES.matcher(type).find()) {
            throw new IllegalArgumentException("The query changes data (" + type + " " + rs.getString(3) + "): the sql tool only reads");
          }
          String schema = rs.getString(2);
          if (allowedLibs == null || schema == null) continue;  // unqualified: the connection's library list, its libraries
          schema = schema.trim().toUpperCase(Locale.ROOT);
          if (!allowedLibs.contains(schema) && !CATALOG_SET.contains(schema) && !refused.contains(schema)) refused.add(schema);
        }
        if (!parsed && allowedLibs != null && FROM_KEYWORD.matcher(namesOnly(statement)).find()) {
          throw new IllegalArgumentException("Db2 could not check which libraries this query reads (QSYS2.PARSE_STATEMENT "
              + "returned nothing: usually a syntax error), so it does not run on a read-only connection. Check the statement");
        }
      }
    } finally {
      stmt.close();
    }
    if (!refused.isEmpty()) {
      throw new IllegalArgumentException("This connection reads only " + allowedLibs + " (and the catalogs " + CATALOGS
          + "), not " + refused);
    }
  }

  /* A set expression is one expression: no comments, no ';', its parentheses closed inside it */
  static void checkExpression(String column, String expression) {
    String text = outsideQuotes(expression);
    int depth = 0;
    for (char c : text.toCharArray()) {
      if (c == '(') depth++;
      if (c == ')' && --depth < 0) break;
    }
    if (depth != 0 || text.contains("--") || text.contains("/*") || text.contains(";")) {
      throw new IllegalArgumentException(column + ": one SQL expression, without comments, ';' or unbalanced "
          + "parentheses, not: " + expression);
    }
  }

  /* Leading comments removed, then it must start with SELECT, VALUES or WITH and be one statement */
  static String checkReadOnly(String sql) {
    String text = sql.trim();
    while (true) {
      if (text.startsWith("--")) {
        int nl = text.indexOf('\n');
        text = nl < 0 ? "" : text.substring(nl + 1).trim();
      } else if (text.startsWith("/*")) {
        int end = text.indexOf("*/");
        text = end < 0 ? "" : text.substring(end + 2).trim();
      } else {
        break;
      }
    }
    while (text.endsWith(";")) text = text.substring(0, text.length() - 1).trim();
    int endFirst = 0;
    while (endFirst < text.length() && !Character.isWhitespace(text.charAt(endFirst)) && text.charAt(endFirst) != '(') {
      endFirst++;
    }
    String first = text.substring(0, endFirst).toUpperCase(Locale.ROOT);
    if (!first.equals("SELECT") && !first.equals("VALUES") && !first.equals("WITH")) {
      throw new IllegalArgumentException("Only SELECT, VALUES or WITH queries are allowed (got " + first + ")");
    }
    if (outsideQuotes(text).contains(";")) {
      throw new IllegalArgumentException("One statement per call");
    }
    /* On the raw text, not the names-only form: comments nest in Db2, so a text filter that skips them can be walked around.
       A harmless mention of the name in a string is refused too; that is the price of not parsing SQL here */
    java.util.regex.Matcher effect = SIDE_EFFECTS.matcher(text);
    if (effect.find()) {
      throw new IllegalArgumentException(effect.group(1).toUpperCase(Locale.ROOT) + " changes the system (runs a command, writes a file "
          + "or prints) and cannot be called from a read-only query");
    }
    return text;
  }

  /* For the library check: comments and string literals blanked, quoted names kept without their quotes */
  static String namesOnly(String sql) {
    StringBuilder out = new StringBuilder();
    int i = 0;
    while (i < sql.length()) {
      char c = sql.charAt(i);
      if (c == '\'') {
        int end = i + 1;
        while (end < sql.length() && !(sql.charAt(end) == '\'' && (end + 1 >= sql.length() || sql.charAt(end + 1) != '\''))) {
          end += sql.charAt(end) == '\'' ? 2 : 1;
        }
        for (; i <= end && i < sql.length(); i++) out.append(' ');
      } else if (c == '"') {
        int end = sql.indexOf('"', i + 1);
        if (end < 0) end = sql.length();
        out.append(' ').append(sql, i + 1, end).append(' ');
        i = end + 1;
      } else if (sql.startsWith("--", i)) {
        int end = sql.indexOf('\n', i);
        if (end < 0) end = sql.length();
        for (; i < end; i++) out.append(' ');
      } else if (sql.startsWith("/*", i)) {
        int end = sql.indexOf("*/", i + 2);
        end = end < 0 ? sql.length() : end + 2;
        for (; i < end; i++) out.append(' ');
      } else {
        out.append(c);
        i++;
      }
    }
    return DOT_SPACES.matcher(out.toString()).replaceAll(".");  // "LIB"."NAME" as LIB.NAME (A / B stays a division)
  }

  private static final Pattern DOT_SPACES = Pattern.compile("\\s*\\.\\s*");

  /* The statement with string literals and quoted names blanked, to look for ';' */
  static String outsideQuotes(String sql) {
    StringBuilder out = new StringBuilder();
    char quote = 0;
    for (char c : sql.toCharArray()) {
      if (quote != 0) {
        if (c == quote) quote = 0;
        out.append(' ');
      } else if (c == '\'' || c == '"') {
        quote = c;
        out.append(' ');
      } else {
        out.append(c);
      }
    }
    return out.toString();
  }

  /* A read-only connection with this library list (current library first) */
  static Connection readOnlyConnection(AS400 system, List<String> libraryList) throws SQLException {
    return readOnlyConnection(system, libraryList, "read only");
  }

  /* How queries read: system naming (unqualified names through the library list, as programs see them), dates and times
     as text that inserts back unchanged (copy_rows) */
  static void readSettings(AS400JDBCDataSource ds) {
    ds.setNaming("system");
    ds.setDateFormat("iso");
    ds.setTimeFormat("iso");
  }

  /* The MCP server's read connection (ReadConnection): "read call", so CHGLIBL can run on it; its library list comes after */
  static Connection readCallConnection(AS400 system) throws SQLException {
    return readOnlyConnection(system, new ArrayList<String>(), "read call");
  }

  private static Connection readOnlyConnection(AS400 system, List<String> libraryList, String access) throws SQLException {
    AS400JDBCDataSource ds = new AS400JDBCDataSource(system);
    ds.setAccess(access);
    readSettings(ds);
    if (!libraryList.isEmpty()) ds.setLibraries(String.join(",", libraryList));
    Connection connection = ds.getConnection();
    connection.setReadOnly(true);
    return connection;
  }

  /* The job's current library and user library list, in order */
  static List<String> libraryList(Connection connection) throws SQLException {
    List<String> libs = new ArrayList<String>();
    java.util.TreeMap<Integer, String> byPosition = new java.util.TreeMap<Integer, String>();
    try (Statement stmt = connection.createStatement();
         ResultSet rs = stmt.executeQuery(
           "SELECT TRIM(SYSTEM_SCHEMA_NAME), ORDINAL_POSITION FROM QSYS2.LIBRARY_LIST_INFO WHERE TYPE IN ('CURRENT', 'USER')")) {
      while (rs.next()) {
        if (!"QTEMP".equals(rs.getString(1))) byPosition.put(rs.getInt(2), rs.getString(1));
      }
    }
    libs.addAll(byPosition.values());
    return libs;
  }

  /* The job's whole library list as *LIBL searches it: system part, product libraries, current library, user part (QTEMP left out) */
  static List<String> searchOrder(Connection connection) throws SQLException {
    List<String> libs = new ArrayList<String>();
    try (Statement stmt = connection.createStatement();
         ResultSet rs = stmt.executeQuery("SELECT TRIM(SYSTEM_SCHEMA_NAME) FROM QSYS2.LIBRARY_LIST_INFO ORDER BY ORDINAL_POSITION")) {
      while (rs.next()) {
        if (!"QTEMP".equals(rs.getString(1))) libs.add(rs.getString(1));
      }
    }
    return libs;
  }

  /* The CHGLIBL that gives another job this job's current library and user library list (QTEMP left out) */
  static String libraryListCommand(Connection connection) throws SQLException {
    return libraryListCommand(connection, false);
  }

  static final class LibraryListState {
    final String currentLibrary;
    final List<String> libraryList;
    final String command;

    LibraryListState(String currentLibrary, List<String> libraryList, String command) {
      this.currentLibrary = currentLibrary;
      this.libraryList = libraryList;
      this.command = command;
    }
  }

  /* Single LIBRARY_LIST_INFO query for status: currentLibrary (SCHEMA_NAME), ordered list & CHGLIBL (SYSTEM_SCHEMA_NAME, no QTEMP) */
  static LibraryListState libraryListState(Connection connection) throws SQLException {
    String curlib = null;
    String curlibSys = null;
    List<String> libs = new ArrayList<String>();
    List<String> user = new ArrayList<String>();
    try (Statement stmt = connection.createStatement();
         ResultSet rs = stmt.executeQuery("SELECT TYPE, TRIM(SCHEMA_NAME), TRIM(SYSTEM_SCHEMA_NAME) FROM QSYS2.LIBRARY_LIST_INFO "
             + "WHERE TYPE IN ('CURRENT', 'USER') ORDER BY ORDINAL_POSITION")) {
      while (rs.next()) {
        String type = rs.getString(1).trim();
        String schema = rs.getString(2);
        String sysName = rs.getString(3);
        if ("CURRENT".equals(type)) {
          curlib = schema;
          curlibSys = sysName;
          if (!"QTEMP".equals(sysName)) libs.add(sysName);
        } else if (!"QTEMP".equals(sysName)) {
          libs.add(sysName);
          user.add(sysName);
        }
      }
    }
    String cmd = "CHGLIBL LIBL(" + (user.isEmpty() ? "*NONE" : String.join(" ", user))
        + ") CURLIB(" + (curlibSys != null ? curlibSys : "*CRTDFT") + ")";
    return new LibraryListState(curlib != null ? curlib : "*CURLIB", libs, cmd);
  }

  /* withQtemp: the CHGLIBL that gives this job back its own (a CHGLIBL without QTEMP takes it off the list) */
  static String libraryListCommand(Connection connection, boolean withQtemp) throws SQLException {
    String curlib = "*CRTDFT";
    List<String> user = new ArrayList<String>();
    try (Statement stmt = connection.createStatement();
         ResultSet rs = stmt.executeQuery("SELECT TYPE, TRIM(SYSTEM_SCHEMA_NAME) FROM QSYS2.LIBRARY_LIST_INFO "
             + "WHERE TYPE IN ('CURRENT', 'USER') ORDER BY ORDINAL_POSITION")) {
      while (rs.next()) {
        if ("CURRENT".equals(rs.getString(1).trim())) curlib = rs.getString(2);
        else if (withQtemp || !"QTEMP".equals(rs.getString(2))) user.add(rs.getString(2));
      }
    }
    return "CHGLIBL LIBL(" + (user.isEmpty() ? "*NONE" : String.join(" ", user)) + ") CURLIB(" + curlib + ")";
  }

  ObjectNode query(Connection readOnly, String sql, int maxRows, int maxColumns) throws SQLException {
    String statement = checkReadOnly(sql);
    return reading(readOnly, () -> queryChecked(readOnly, statement, maxRows, maxColumns));
  }

  private ObjectNode queryChecked(Connection readOnly, String statement, int maxRows, int maxColumns) throws SQLException {
    int cap = rowCap > 0 ? Math.min(rowCap, MAX_ROWS) : MAX_ROWS;
    int rows = Math.max(1, Math.min(maxRows <= 0 ? Math.min(DEFAULT_ROWS, cap) : maxRows, cap));
    int columns = Math.max(1, maxColumns <= 0 ? DEFAULT_COLUMNS : maxColumns);
    checkWithDb2(readOnly, statement);
    ObjectNode result = mapper.createObjectNode();
    try (Statement stmt = readOnly.createStatement()) {
      stmt.setMaxRows(rows + 1);  // one more tells whether there were more
      stmt.setQueryTimeout(TIMEOUT_SECONDS);
      try (ResultSet rs = stmt.executeQuery(statement)) {
        ResultSetMetaData meta = rs.getMetaData();
        int shown = Math.min(columns, meta.getColumnCount());
        ArrayNode names = result.putArray("columns");
        String[] colLabels = new String[shown + 1];
        boolean[] masked = new boolean[shown + 1];
        for (int c = 1; c <= shown; c++) {
          String label = meta.getColumnLabel(c);
          colLabels[c] = label;
          names.add(label);
          masked[c] = mask.contains(label.toUpperCase(Locale.ROOT))
              || mask.contains(String.valueOf(meta.getColumnName(c)).toUpperCase(Locale.ROOT));
          if (masked[c]) result.withArray("maskedColumns").add(label);
        }
        if (shown < meta.getColumnCount()) {
          result.put("columnsOmitted", meta.getColumnCount() - shown);
          /* which ones, so a query can name the columns it needs */
          ArrayNode omitted = result.putArray("omittedColumns");
          for (int c = shown + 1; c <= meta.getColumnCount(); c++) omitted.add(meta.getColumnLabel(c));
        }
        ArrayNode data = result.putArray("rows");
        int count = 0;
        boolean more = false;
        while (rs.next()) {
          if (count == rows) {
            more = true;
            break;
          }
          ArrayNode row = data.addArray();
          for (int c = 1; c <= shown; c++) {
            String value = rs.getString(c);
            if (value == null) row.addNull();
            else if (masked[c]) row.add(MASKED);
            else {
              value = Utilities.rtrimWhitespace(value);
              if (value.length() > MAX_VALUE_CHARS) {
                /* said in the answer, as omittedColumns says it for columns: a cut value is never taken for the whole */
                result.withArray("cutValues").addObject().put("row", count + 1).put("column", colLabels[c])
                    .put("length", value.length());
                value = value.substring(0, MAX_VALUE_CHARS) + "...";
              }
              row.add(value);
            }
          }
          count++;
        }
        result.put("rowCount", count);
        if (more) result.put("moreRows", "Only the first " + rows + " rows are shown: add a WHERE or raise maxRows (up to " + cap + ")");
      }
    }
    return result;
  }

  static final int FILE_MAX_ROWS = 10000;

  /*
   * The query for a results file (ResultFiles writes it on the PC): every column with its type, exact values (no
   * cut, CHAR without trailing blanks, binary as hex), up to FILE_MAX_ROWS (a read-only connection's maxRows still
   * caps it). 'set' replaces columns here, on the system read, by SQL expressions over the query's row; for INSERT
   * statements a masked column must be replaced, so its real values never leave this system.
   */
  ObjectNode queryForFile(Connection readOnly, String sql, int maxRows, java.util.Map<String, String> set, boolean inserts)
      throws SQLException {
    String statement = checkReadOnly(sql);
    return reading(readOnly, () -> queryForFileChecked(readOnly, sql, statement, maxRows, set, inserts));
  }

  private ObjectNode queryForFileChecked(Connection readOnly, String sql, String statement, int maxRows,
      java.util.Map<String, String> set, boolean inserts) throws SQLException {
    int cap = rowCap > 0 ? Math.min(rowCap, FILE_MAX_ROWS) : FILE_MAX_ROWS;
    int rows = Math.max(1, Math.min(maxRows <= 0 ? Math.min(MAX_ROWS, cap) : maxRows, cap));
    java.util.Map<String, String> replace = java.util.Collections.emptyMap();
    if (!set.isEmpty() || !mask.isEmpty()) {
      List<String> labels = new ArrayList<String>();  // upper case, for matching
      List<String> exact = new ArrayList<String>();   // as Db2 names them, for the wrapping SELECT
      try (PreparedStatement prepared = readOnly.prepareStatement(statement)) {
        ResultSetMetaData meta = prepared.getMetaData();
        if (meta == null) throw new IllegalArgumentException("The statement returns no rows");
        for (int c = 1; c <= meta.getColumnCount(); c++) {
          exact.add(meta.getColumnLabel(c));
          labels.add(meta.getColumnLabel(c).toUpperCase(Locale.ROOT));
        }
      }
      replace = new java.util.LinkedHashMap<String, String>();
      for (java.util.Map.Entry<String, String> e : set.entrySet()) {
        String col = e.getKey().trim().toUpperCase(Locale.ROOT);
        if (!labels.contains(col)) throw new IllegalArgumentException("set: the query has no column " + col + " (it has " + labels + ")");
        checkExpression("set " + col, e.getValue());
        replace.put(col, e.getValue());
      }
      List<String> unmasked = new ArrayList<String>();
      for (String col : labels) if (mask.contains(col) && !replace.containsKey(col)) unmasked.add(col);
      if (inserts && !unmasked.isEmpty()) {
        throw new IllegalArgumentException("This connection masks " + unmasked + ": give each a replacement in set "
            + "(e.g. " + unmasked.get(0) + ": \"'TEST'\"), so the INSERT statements do not carry the real values");
      }
      if (!replace.isEmpty()) {
        List<String> select = new ArrayList<String>();
        for (int c = 0; c < labels.size(); c++) {
          String quoted = "\"" + exact.get(c).replace("\"", "\"\"") + "\"";
          select.add(replace.containsKey(labels.get(c)) ? "(" + replace.get(labels.get(c)) + ") AS " + quoted : "MC_ROW." + quoted);
        }
        statement = checkReadOnly("SELECT " + String.join(", ", select) + " FROM (" + statement + ") AS MC_ROW");
      }
    }

    checkWithDb2(readOnly, statement);  // the final one, with the set expressions in it
    ObjectNode result = mapper.createObjectNode();
    result.put("statement", statement);
    java.util.Map<String, String> generated = inserts ? generatedColumns(readOnly, sql, result)
        : new java.util.HashMap<String, String>();
    try (Statement stmt = readOnly.createStatement()) {
      stmt.setMaxRows(rows + 1);
      stmt.setQueryTimeout(TIMEOUT_SECONDS);
      try (ResultSet rs = stmt.executeQuery(statement)) {
        ResultSetMetaData meta = rs.getMetaData();
        int n = meta.getColumnCount();
        int[] colTypes = new int[n + 1];
        boolean[] masked = new boolean[n + 1];
        ArrayNode cols = result.putArray("columns");
        for (int c = 1; c <= n; c++) {
          ObjectNode col = cols.addObject();
          String colLabel = meta.getColumnLabel(c);
          int jdbcType = meta.getColumnType(c);
          colTypes[c] = jdbcType;
          col.put("name", colLabel);
          col.put("jdbcType", jdbcType);
          col.put("typeName", meta.getColumnTypeName(c));
          String label = colLabel.toUpperCase(Locale.ROOT);
          masked[c] = mask.contains(label) && !replace.containsKey(label);
          if (generated.containsKey(label) && !replace.containsKey(label)) col.put("generated", generated.get(label));
          if (masked[c]) result.withArray("maskedColumns").add(colLabel);
        }
        ArrayNode data = result.putArray("rows");
        boolean more = false;
        while (rs.next()) {
          if (data.size() == rows) {
            more = true;
            break;
          }
          ArrayNode row = data.addArray();
          for (int c = 1; c <= n; c++) {
            appendTypedCell(rs, c, colTypes[c], masked[c], row);
          }
        }
        result.put("rowCount", data.size());
        if (more) result.put("moreRows", "Only the first " + rows + " rows were read: add a WHERE or raise maxRows (up to " + cap + ")");
      }
    }
    if (!replace.isEmpty()) result.set("replaced", mapper.valueToTree(replace.keySet()));
    return result;
  }

  /*
   * Columns of the query's only table that Db2 generates (QSYS2.SYSCOLUMNS2 HAS_DEFAULT): "identity" (GENERATED
   * ALWAYS AS IDENTITY, which OVERRIDING SYSTEM VALUE can set) or "always" (ROWID, row change timestamp, row begin /
   * end, transaction start id, generated expressions). GENERATED BY DEFAULT columns take values and are not listed.
   */
  private java.util.Map<String, String> generatedColumns(Connection connection, String sql, ObjectNode result) {
    java.util.Map<String, String> generated = new java.util.HashMap<String, String>();
    String table = ResultFiles.onlyTable(sql);
    if (table == null) {
      result.put("generatedColumns", "not checked: the query does not read just one table");
      return generated;
    }
    try {
      String name = table.toUpperCase(Locale.ROOT).replace('.', '/').replace(" ", "");
      String lib = null;
      if (name.contains("/")) {
        lib = name.substring(0, name.indexOf('/'));
        name = name.substring(name.indexOf('/') + 1);
      } else {
        lib = libraryOf(connection, name, "*FILE");
      }
      if (lib == null) {
        result.put("generatedColumns", "not checked: " + name + " is not on the library list");
        return generated;
      }
      try (PreparedStatement stmt = connection.prepareStatement(
          "SELECT TRIM(COLUMN_NAME), HAS_DEFAULT FROM QSYS2.SYSCOLUMNS2 WHERE TABLE_SCHEMA = ? "
          + "AND (TABLE_NAME = ? OR SYSTEM_TABLE_NAME = ?) AND HAS_DEFAULT IN ('A', 'E', 'I', 'Q', 'R', 'X', 'a', 'c', 'd')")) {
        stmt.setString(1, lib);
        stmt.setString(2, name);
        stmt.setString(3, name);
        try (ResultSet rs = stmt.executeQuery()) {
          while (rs.next()) generated.put(rs.getString(1).toUpperCase(Locale.ROOT), "I".equals(rs.getString(2)) ? "identity" : "always");
        }
      }
    } catch (Exception e) {
      result.put("generatedColumns", "not checked: " + e.getMessage());
    }
    return generated;
  }

  /* Libraries holding the object, the one the library list resolves to, and authority to use it */
  private static final String LIBRARY = "*LIB";

  /*
   * find_object's OBJECT_STATISTICS calls, as {library, types}: a *LIB in QSYS, where libraries are (of every
   * library it lists every library, whatever the name); the other types in every library
   */
  static List<String[]> searches(String types) {
    List<String> others = new ArrayList<String>(Arrays.asList(types.trim().split("\\s+")));
    List<String[]> searches = new ArrayList<String[]>();
    if (others.remove(LIBRARY)) searches.add(new String[] { "QSYS", LIBRARY });
    if (!others.isEmpty()) searches.add(new String[] { "*ALL", String.join(" ", others) });
    return searches;
  }

  /* name is the object asked, or starts with prefix (a generic name's) */
  private static boolean isNamed(String name, String object, String prefix) {
    return prefix != null ? name.toUpperCase(Locale.ROOT).startsWith(prefix) : name.equalsIgnoreCase(object);
  }

  ObjectNode findObject(Connection connection, String name, String type) throws SQLException {
    String object = name.trim().toUpperCase(Locale.ROOT);
    String types = type == null || type.trim().isEmpty() ? "*ALL" : type.trim().toUpperCase(Locale.ROOT);
    List<String> libl = searchOrder(connection);
    ObjectNode result = mapper.createObjectNode();
    result.put("object", object);
    result.put("type", types);
    ArrayNode found = result.putArray("libraries");
    String winner = null;
    int best = Integer.MAX_VALUE;
    String prefix = object.endsWith("*") && !object.equals("*ALL") ? object.substring(0, object.length() - 1) : null;
    try (Authority authority = new Authority(connection); PreparedStatement stmt = connection.prepareStatement(
        "SELECT TRIM(OBJLIB), TRIM(OBJTYPE), COALESCE(TRIM(OBJATTRIBUTE), ''), COALESCE(TRIM(OBJTEXT), ''), " +
        "COALESCE(TRIM(SQL_OBJECT_TYPE), ''), TRIM(OBJNAME), COALESCE(TRIM(OBJLONGNAME), '') " +
        "FROM TABLE(QSYS2.OBJECT_STATISTICS(?, ?, OBJECT_NAME => ?)) X")) {
      stmt.setQueryTimeout(TIMEOUT_SECONDS);
      for (String[] where : searches(types)) {
        stmt.setString(1, where[0]);
        stmt.setString(2, where[1]);
        stmt.setString(3, object);
        try (ResultSet rs = stmt.executeQuery()) {
          while (rs.next()) {
            String named = rs.getString(6);
            String sqlName = rs.getString(7);
            /* its own name, system or SQL (CUSTO00001, CUSTOMER_ORDERS): OBJECT_STATISTICS of every library lists every *LIB */
            if (!object.equals("*ALL") && !isNamed(named, object, prefix) && !isNamed(sqlName, object, prefix)) continue;
            ObjectNode entry = found.addObject();
            String lib = rs.getString(1);
            String objectType = rs.getString(2);
            entry.put("library", lib);
            entry.put("name", named);
            if (!sqlName.isEmpty() && !sqlName.equals(named)) entry.put("sqlName", sqlName);
            entry.put("type", objectType);
            String attr = rs.getString(3);
            String text = rs.getString(4);
            String sqlType = rs.getString(5);
            if (!attr.isEmpty()) entry.put("attribute", attr);
            if (!sqlType.isEmpty()) entry.put("sqlType", sqlType);
            if (!text.isEmpty()) entry.put("text", text);
            /* a library is on the library list itself; another object through its library */
            int position = libl.indexOf(objectType.equals(LIBRARY) ? named : lib);
            if (position >= 0) {
              entry.put("libraryListPosition", position + 1);
              if (position < best) {
                best = position;
                winner = lib + "/" + named + " " + objectType;
              }
            }
            String readable = authority.of(lib, named, objectType);
            if (readable != null) entry.put("authorized", readable);
          }
        }
      }
    }
    result.put("resolvesTo", winner != null ? winner : NOT_ON_LIST);
    result.put("libraryList", String.join(" ", libl));
    result.put("note", found.size() == 0 ? "No such object in any library you can see (an object you have no authority "
        + "to is not listed)" : AUTHORITY_NOTE);
    return result;
  }

  static final String AUTHORITY_NOTE = "Only objects you have some authority to are listed; authorized (of a file): whether "
      + "you may read its data";
  static final String NOT_ON_LIST = "not on the library list";

  /*
   * The library NAME (of one of types; its system or SQL name) is found in on the job's library list, the system
   * part first, as *LIBL finds it; null when it is not there (QTEMP is not looked in). One statement
   */
  static String libraryOf(Connection connection, String name, String types) throws SQLException {
    try (PreparedStatement stmt = connection.prepareStatement("SELECT TRIM(X.OBJLIB) "
        + "FROM TABLE(QSYS2.OBJECT_STATISTICS('*LIBL', ?, OBJECT_NAME => ?)) X "
        + "JOIN QSYS2.LIBRARY_LIST_INFO L ON L.SYSTEM_SCHEMA_NAME = X.OBJLIB WHERE L.SYSTEM_SCHEMA_NAME <> 'QTEMP' "
        + "ORDER BY L.ORDINAL_POSITION FETCH FIRST 1 ROW ONLY")) {
      stmt.setString(1, types);
      stmt.setString(2, name.trim().toUpperCase(Locale.ROOT));
      stmt.setQueryTimeout(TIMEOUT_SECONDS);
      try (ResultSet rs = stmt.executeQuery()) {
        return rs.next() ? rs.getString(1) : null;
      }
    }
  }

  /*
   * Who exports a procedure or data symbol: service programs on the library list (and the binding
   * directories there that list them), and project sources that export it (dcl-proc ... export, P ... B EXPORT)
   */
  ObjectNode findExport(Connection connection, String symbol, java.util.Map<String, String> projectSources) throws SQLException {
    List<String> libl = libraryList(connection);
    ObjectNode result = mapper.createObjectNode();
    result.put("symbol", symbol);
    ArrayNode exporters = result.putArray("servicePrograms");
    List<String> srvpgms = new ArrayList<String>();
    if (!libl.isEmpty()) {
      String in = "'" + String.join("','", libl) + "'";
      try (PreparedStatement stmt = connection.prepareStatement(
          "SELECT TRIM(PROGRAM_LIBRARY), TRIM(PROGRAM_NAME), TRIM(SYMBOL_NAME), TRIM(SYMBOL_USAGE) " +
          "FROM QSYS2.PROGRAM_EXPORT_IMPORT_INFO WHERE PROGRAM_LIBRARY IN (" + in + ") AND OBJECT_TYPE = '*SRVPGM' " +
          "AND UPPER(SYMBOL_NAME) = UPPER(?) AND SYMBOL_USAGE IN " + EXPORTS)) {
        stmt.setString(1, symbol.trim());
        stmt.setQueryTimeout(TIMEOUT_SECONDS);
        try (ResultSet rs = stmt.executeQuery()) {
          while (rs.next()) {
            ObjectNode e = exporters.addObject();
            e.put("serviceProgram", rs.getString(1) + "/" + rs.getString(2));
            e.put("symbol", rs.getString(3));
            e.put("kind", "*PROCEXP".equals(rs.getString(4)) ? "procedure" : "data");
            int position = libl.indexOf(rs.getString(1));
            if (position >= 0) e.put("libraryListPosition", position + 1);
            srvpgms.add(rs.getString(2));
          }
        }
      }
      if (!srvpgms.isEmpty()) {
        ArrayNode dirs = result.putArray("bindingDirectories");
        try (PreparedStatement stmt = connection.prepareStatement(
            "SELECT TRIM(BINDING_DIRECTORY_LIBRARY), TRIM(BINDING_DIRECTORY), TRIM(ENTRY_LIBRARY), TRIM(ENTRY) " +
            "FROM QSYS2.BINDING_DIRECTORY_INFO WHERE BINDING_DIRECTORY_LIBRARY IN (" + in + ") AND ENTRY_TYPE = '*SRVPGM' " +
            "AND ENTRY IN ('" + String.join("','", srvpgms) + "')")) {
          try (ResultSet rs = stmt.executeQuery()) {
            while (rs.next()) dirs.add(rs.getString(1) + "/" + rs.getString(2) + " lists " + rs.getString(3) + "/" + rs.getString(4));
          }
        } catch (SQLException e) {
          result.put("bindingDirectoriesNote", "Not read: " + e.getMessage());
        }
      }
    }
    ArrayNode project = result.putArray("projectSources");
    Pattern free = Pattern.compile("^\\s*DCL-PROC\\s+" + Pattern.quote(symbol.trim()) + "\\b[^;]*\\bEXPORT\\b", Pattern.CASE_INSENSITIVE);
    Pattern fixed = Pattern.compile("^.{5}P" + Pattern.quote(symbol.trim().toUpperCase(Locale.ROOT)) + "\\s+B\\b.*\\bEXPORT\\b",
        Pattern.CASE_INSENSITIVE);
    for (java.util.Map.Entry<String, String> source : projectSources.entrySet()) {
      for (String line : source.getValue().split("\\R")) {
        if (free.matcher(line).find() || fixed.matcher(line).find()) {
          project.add(source.getKey());
          break;
        }
      }
    }
    if (exporters.size() == 0 && project.size() == 0) {
      result.put("note", "No service program on the library list and no project source exports it: a CPD5D02 "
          + "'Definition not found' means the module or service program is missing from the bind");
    }
    return result;
  }

  /* PROGRAM_EXPORT_IMPORT_INFO's export kinds: the IBM i says *DTAEXP for data (*DATAEXP kept for others) */
  static final String EXPORTS = "('*PROCEXP', '*DTAEXP', '*DATAEXP')";
  static final int MAX_EXPORTS_LISTED = 200;  // per bound service program in an answer

  /*
   * What a program or service program is bound to (LIB/NAME, or NAME on the library list): its modules and service
   * programs, and for each symbol (its imports, as the binder listing or the source's prototypes name them) the bound
   * service programs that export it. The catalog views read here list exports, not a program's imports: those come
   * in symbols. A *PGM and a *SRVPGM of one name are told apart by the type after it.
   */
  ObjectNode bindings(Connection connection, String program, List<String> symbols) throws SQLException {
    Matcher typed = PROGRAM_TYPE.matcher(program.trim().toUpperCase(Locale.ROOT));
    if (!typed.matches()) {
      throw new IllegalArgumentException("'program' is NAME or LIB/NAME, with *PGM or *SRVPGM after it when both exist: " + program.trim());
    }
    String name = typed.group(1).replace('.', '/');
    String type = typed.group(2) != null ? "*" + typed.group(2) : null;
    String lib;
    if (name.contains("/")) {
      lib = name.substring(0, name.indexOf('/'));
      name = name.substring(name.indexOf('/') + 1);
    } else {
      lib = libraryOf(connection, name, type != null ? type : "*PGM *SRVPGM");
      if (lib == null) throw new IllegalArgumentException("Program " + name + " is " + NOT_ON_LIST);
    }
    List<String> types = programTypes(connection, lib, name);
    if (type == null && types.size() > 1) {
      throw new IllegalArgumentException(lib + "/" + name + " is both a *PGM and a *SRVPGM: give program as \"" + lib + "/" + name
          + " *PGM\" or \"" + lib + "/" + name + " *SRVPGM\"");
    }
    if (type == null) type = types.isEmpty() ? null : types.get(0);
    if (type == null || !types.contains(type)) {
      throw new IllegalArgumentException("No " + (type != null ? type : "program or service program") + " " + lib + "/" + name + " that this user can see");
    }
    ObjectNode result = mapper.createObjectNode();
    result.put("program", lib + "/" + name + " " + type);
    ArrayNode modules = result.putArray("modules");
    try (PreparedStatement stmt = connection.prepareStatement("SELECT TRIM(BOUND_MODULE_LIBRARY), TRIM(BOUND_MODULE), "
        + "COALESCE(TRIM(MODULE_ATTRIBUTE), '') FROM QSYS2.BOUND_MODULE_INFO WHERE PROGRAM_LIBRARY = ? AND PROGRAM_NAME = ? "
        + "AND OBJECT_TYPE = ?")) {
      stmt.setString(1, lib);
      stmt.setString(2, name);
      stmt.setString(3, type);
      stmt.setQueryTimeout(TIMEOUT_SECONDS);
      try (ResultSet rs = stmt.executeQuery()) {
        while (rs.next()) modules.add(rs.getString(1) + "/" + rs.getString(2) + (rs.getString(3).isEmpty() ? "" : " " + rs.getString(3)));
      }
    }
    ArrayNode bound = result.putArray("servicePrograms");
    List<String[]> srvpgms = new ArrayList<String[]>();
    try (PreparedStatement stmt = connection.prepareStatement("SELECT TRIM(BOUND_SERVICE_PROGRAM_LIBRARY), "
        + "TRIM(BOUND_SERVICE_PROGRAM), COALESCE(TRIM(BOUND_SERVICE_PROGRAM_ACTIVATION), '') FROM QSYS2.BOUND_SRVPGM_INFO "
        + "WHERE PROGRAM_LIBRARY = ? AND PROGRAM_NAME = ? AND OBJECT_TYPE = ?")) {
      stmt.setString(1, lib);
      stmt.setString(2, name);
      stmt.setString(3, type);
      stmt.setQueryTimeout(TIMEOUT_SECONDS);
      try (ResultSet rs = stmt.executeQuery()) {
        while (rs.next()) {
          srvpgms.add(new String[] { rs.getString(1), rs.getString(2) });
          bound.addObject().put("serviceProgram", rs.getString(1) + "/" + rs.getString(2)).put("activation", rs.getString(3));
        }
      }
    }
    /* Bound with *LIBL: the one the library list finds (MC's job's, as the program's job may have another) */
    for (int i = 0; i < srvpgms.size(); i++) {
      String[] s = srvpgms.get(i);
      if (!s[0].startsWith("*")) continue;
      ObjectNode entry = (ObjectNode) bound.get(i);
      String resolved = libraryOf(connection, s[1], "*SRVPGM");
      entry.put("boundAs", s[0] + "/" + s[1]);
      if (resolved != null) {
        s[0] = resolved;
        entry.put("serviceProgram", s[0] + "/" + s[1]).put("resolvedOn", "MC's library list");
      } else {
        entry.put("serviceProgram", "not on MC's library list");
        s[0] = null;
      }
    }
    if (modules.size() == 0 && srvpgms.isEmpty()) {
      result.put("note", "No bound modules or service programs: not an ILE program or service program, or not one this user can read");
      return result;
    }
    /* Each bound service program's exports: listed for those outside QSYS (the system's have thousands), matched to symbols */
    Map<String, ArrayNode> resolvedBy = new LinkedHashMap<String, ArrayNode>();  // by the name in upper case
    Map<String, String> given = new LinkedHashMap<String, String>();  // that name as given
    for (String symbol : symbols) {
      String key = symbol.trim().toUpperCase(Locale.ROOT);
      if (key.isEmpty() || resolvedBy.containsKey(key)) continue;
      resolvedBy.put(key, mapper.createArrayNode());
      given.put(key, symbol.trim());
    }
    try (PreparedStatement stmt = connection.prepareStatement("SELECT TRIM(SYMBOL_NAME) FROM QSYS2.PROGRAM_EXPORT_IMPORT_INFO "
        + "WHERE PROGRAM_LIBRARY = ? AND PROGRAM_NAME = ? AND OBJECT_TYPE = '*SRVPGM' AND SYMBOL_USAGE IN " + EXPORTS)) {
      stmt.setQueryTimeout(TIMEOUT_SECONDS);
      for (int i = 0; i < srvpgms.size(); i++) {
        String[] s = srvpgms.get(i);
        if (s[0] == null) continue;  // *LIBL, not found: its exports are not known
        boolean system = s[0].equals("QSYS");
        if (system && resolvedBy.isEmpty()) continue;
        ObjectNode entry = (ObjectNode) bound.get(i);
        ArrayNode exports = system ? null : entry.putArray("exports");
        int count = 0;
        stmt.setString(1, s[0]);
        stmt.setString(2, s[1]);
        try (ResultSet rs = stmt.executeQuery()) {
          while (rs.next()) {
            String symbol = rs.getString(1);
            count++;
            if (exports != null && exports.size() < MAX_EXPORTS_LISTED) exports.add(symbol);
            ArrayNode by = resolvedBy.get(symbol.toUpperCase(Locale.ROOT));
            if (by != null) by.add(s[0] + "/" + s[1]);
          }
        }
        if (exports != null && count > exports.size()) entry.put("exportsNotListed", count - exports.size());
      }
    }
    if (!resolvedBy.isEmpty()) {
      ObjectNode symbolsNode = result.putObject("symbols");
      for (Map.Entry<String, ArrayNode> e : resolvedBy.entrySet()) {
        if (e.getValue().size() > 0) symbolsNode.set(given.get(e.getKey()), e.getValue());
        else symbolsNode.put(given.get(e.getKey()), "no bound service program exports it: a bound module's own procedure, or (a binder "
            + "error) its module or service program is missing from the bind (find_export with symbol looks on the library list)");
      }
    } else {
      result.put("note", "The catalog views read here list exports, not a program's imports: give them in symbols (from "
          + "the binder listing, a CPD5D02, or the prototypes the source calls) to see which bound service program resolves each");
    }
    return result;
  }

  /* find_export's program: NAME or LIB/NAME, and *PGM or *SRVPGM after it */
  private static final Pattern PROGRAM_TYPE = Pattern.compile("([A-Z0-9_#@$]{1,10}(?:[/.][A-Z0-9_#@$]{1,10})?)(?:\\s+\\*?(PGM|SRVPGM))?");

  /* The program types (*PGM, *SRVPGM) an object of that name has in the library */
  private static List<String> programTypes(Connection connection, String lib, String name) throws SQLException {
    List<String> types = new ArrayList<String>();
    try (PreparedStatement stmt = connection.prepareStatement("SELECT TRIM(OBJTYPE) FROM "
        + "TABLE(QSYS2.OBJECT_STATISTICS(?, '*PGM *SRVPGM', OBJECT_NAME => ?)) X ORDER BY OBJTYPE")) {
      stmt.setString(1, lib);
      stmt.setString(2, name);
      stmt.setQueryTimeout(TIMEOUT_SECONDS);
      try (ResultSet rs = stmt.executeQuery()) {
        while (rs.next()) types.add(rs.getString(1));
      }
    }
    return types;
  }

  /* What one service program exports (LIB/NAME, or NAME resolved on the library list) */
  ObjectNode exportsOf(Connection connection, String serviceProgram) throws SQLException {
    String name = serviceProgram.trim().toUpperCase(Locale.ROOT).replace('.', '/');
    String lib;
    if (name.contains("/")) {
      lib = name.substring(0, name.indexOf('/'));
      name = name.substring(name.indexOf('/') + 1);
    } else {
      lib = libraryOf(connection, name, "*SRVPGM");
      if (lib == null) throw new IllegalArgumentException("Service program " + name + " is " + NOT_ON_LIST);
    }
    ObjectNode result = mapper.createObjectNode();
    result.put("serviceProgram", lib + "/" + name);
    ArrayNode procedures = result.putArray("procedures");
    ArrayNode data = result.putArray("data");
    try (PreparedStatement stmt = connection.prepareStatement(
        "SELECT TRIM(SYMBOL_NAME), TRIM(SYMBOL_USAGE) FROM QSYS2.PROGRAM_EXPORT_IMPORT_INFO " +
        "WHERE PROGRAM_LIBRARY = ? AND PROGRAM_NAME = ? AND OBJECT_TYPE = '*SRVPGM' AND SYMBOL_USAGE IN " + EXPORTS)) {
      stmt.setString(1, lib);
      stmt.setString(2, name);
      try (ResultSet rs = stmt.executeQuery()) {
        while (rs.next()) ("*PROCEXP".equals(rs.getString(2)) ? procedures : data).add(rs.getString(1));
      }
    }
    return result;
  }

  /* ---- compare: one object as this IBM i has it ---- */

  /* The object (LIB/NAME, or NAME on the library list) with its create, change and source timestamps; ILE per module */
  ObjectNode objectInfo(Connection connection, String object, String type) throws SQLException {
    String name = object.trim().toUpperCase(Locale.ROOT).replace('.', '/');
    String lib = name.contains("/") ? name.substring(0, name.indexOf('/')) : "*LIBL";
    name = name.substring(name.indexOf('/') + 1);
    String types = type == null || type.trim().isEmpty() ? "*PGM *SRVPGM *MODULE *FILE *CMD" : type.trim().toUpperCase(Locale.ROOT);
    ObjectNode result = mapper.createObjectNode();
    result.put("request", (lib.equals("*LIBL") ? "" : lib + "/") + name + " " + types);
    result.put("libraryList", String.join(" ", libraryList(connection)));
    ArrayNode objects = result.putArray("objects");
    List<Object[]> rows = new ArrayList<Object[]>();
    int first = Integer.MAX_VALUE;
    try (PreparedStatement stmt = connection.prepareStatement(
        "SELECT TRIM(O.OBJLIB), TRIM(O.OBJTYPE), COALESCE(TRIM(O.OBJATTRIBUTE), ''), O.OBJCREATED, O.CHANGE_TIMESTAMP, " +
        "COALESCE(TRIM(O.SOURCE_LIBRARY), ''), COALESCE(TRIM(O.SOURCE_FILE), ''), COALESCE(TRIM(O.SOURCE_MEMBER), ''), " +
        "O.SOURCE_TIMESTAMP, COALESCE(TRIM(O.CREATED_SYSTEM), ''), COALESCE(L.ORDINAL_POSITION, 0) " +
        "FROM TABLE(QSYS2.OBJECT_STATISTICS(?, ?, OBJECT_NAME => ?)) O " +
        "LEFT JOIN QSYS2.LIBRARY_LIST_INFO L ON L.SYSTEM_SCHEMA_NAME = O.OBJLIB")) {
      stmt.setString(1, lib);
      stmt.setString(2, types);
      stmt.setString(3, name);
      stmt.setQueryTimeout(TIMEOUT_SECONDS);
      try (ResultSet rs = stmt.executeQuery()) {
        while (rs.next()) {
          Object[] row = new Object[11];
          for (int i = 0; i < 11; i++) row[i] = rs.getObject(i + 1);
          rows.add(row);
          first = Math.min(first, ((Number) row[10]).intValue());
        }
      }
    } catch (SQLException e) {
      if ("42704".equals(e.getSQLState()) || e.getErrorCode() == -443) {
        result.put("note", "Library " + lib + " not found");
        return result;
      }
      throw e;
    }
    for (Object[] row : rows) {
      if (((Number) row[10]).intValue() != first) continue;  // a same-named object later in the library list
      String objLib = (String) row[0], objType = (String) row[1];
      ObjectNode entry = objects.addObject();
      entry.put("object", objLib + "/" + name + " " + objType);
      if (!((String) row[2]).isEmpty()) entry.put("attribute", (String) row[2]);
      entry.put("created", text(row[3]));
      entry.put("changed", text(row[4]));
      if (!((String) row[9]).isEmpty()) entry.put("createdOnSystem", (String) row[9]);
      if (!((String) row[7]).isEmpty()) {
        entry.set("source", member((String) row[5], (String) row[6], (String) row[7], text(row[8]), connection));
      }
      if (objType.equals("*PGM") || objType.equals("*SRVPGM")) modules(connection, objLib, name, objType, entry);
    }
    if (objects.size() == 0) result.put("note", "Not found" + (lib.equals("*LIBL") ? " on the library list" : " in " + lib));
    return result;
  }

  private void modules(Connection connection, String lib, String name, String type, ObjectNode entry) {
    ArrayNode modules = entry.putArray("modules");
    try (PreparedStatement stmt = connection.prepareStatement(
        "SELECT TRIM(BOUND_MODULE), COALESCE(TRIM(SOURCE_FILE_LIBRARY), ''), COALESCE(TRIM(SOURCE_FILE), ''), " +
        "COALESCE(TRIM(SOURCE_FILE_MEMBER), ''), COALESCE(SOURCE_STREAM_FILE_PATH, ''), SOURCE_CHANGE_TIMESTAMP, " +
        "MODULE_CREATE_TIMESTAMP FROM QSYS2.BOUND_MODULE_INFO WHERE PROGRAM_LIBRARY = ? AND PROGRAM_NAME = ? AND OBJECT_TYPE = ?")) {
      stmt.setString(1, lib);
      stmt.setString(2, name);
      stmt.setString(3, type);
      PreparedStatement memberStmt = null;
      String memberPrepareError = null;
      try (ResultSet rs = stmt.executeQuery()) {
        while (rs.next()) {
          ObjectNode module = modules.addObject();
          module.put("module", rs.getString(1));
          module.put("moduleCreated", text(rs.getTimestamp(7)));
          String mbr = rs.getString(4);
          String stmf = rs.getString(5).trim();
          if (!mbr.isEmpty()) {
            String srcLib = rs.getString(2);
            String srcFile = rs.getString(3);
            String recorded = text(rs.getTimestamp(6));
            if (memberStmt == null && memberPrepareError == null) {
              try {
                memberStmt = connection.prepareStatement(
                    "SELECT LAST_SOURCE_UPDATE_TIMESTAMP, NUMBER_ROWS FROM QSYS2.SYSPARTITIONSTAT " +
                    "WHERE SYSTEM_TABLE_SCHEMA = ? AND SYSTEM_TABLE_NAME = ? AND SYSTEM_TABLE_MEMBER = ?");
              } catch (SQLException e) {
                memberPrepareError = e.getMessage();
              }
            }
            if (memberStmt != null) {
              module.set("source", member(srcLib, srcFile, mbr, recorded, memberStmt));
            } else {
              ObjectNode source = mapper.createObjectNode();
              source.put("member", srcLib + "/" + srcFile + "/" + mbr);
              source.put("changeRecordedAtCompile", recorded);
              source.put("memberNow", "not read: " + memberPrepareError);
              module.set("source", source);
            }
          } else if (!stmf.isEmpty()) {
            ObjectNode source = module.putObject("source");
            source.put("streamFile", stmf);
            source.put("changeRecordedAtCompile", text(rs.getTimestamp(6)));
          }
        }
      } finally {
        if (memberStmt != null) {
          try { memberStmt.close(); } catch (SQLException ignored) {}
        }
      }
    } catch (SQLException e) {
      entry.put("modulesNote", "Not read: " + e.getMessage());
    }
  }

  /* A source member: the change timestamp the compile recorded, and the member as it is now */
  private ObjectNode member(String lib, String file, String member, String recorded, Connection connection) {
    try (PreparedStatement stmt = connection.prepareStatement(
        "SELECT LAST_SOURCE_UPDATE_TIMESTAMP, NUMBER_ROWS FROM QSYS2.SYSPARTITIONSTAT " +
        "WHERE SYSTEM_TABLE_SCHEMA = ? AND SYSTEM_TABLE_NAME = ? AND SYSTEM_TABLE_MEMBER = ?")) {
      return member(lib, file, member, recorded, stmt);
    } catch (SQLException e) {
      ObjectNode source = mapper.createObjectNode();
      source.put("member", lib + "/" + file + "/" + member);
      source.put("changeRecordedAtCompile", recorded);
      source.put("memberNow", "not read: " + e.getMessage());
      return source;
    }
  }

  private ObjectNode member(String lib, String file, String member, String recorded, PreparedStatement stmt) {
    ObjectNode source = mapper.createObjectNode();
    source.put("member", lib + "/" + file + "/" + member);
    source.put("changeRecordedAtCompile", recorded);
    try {
      stmt.setString(1, lib);
      stmt.setString(2, file);
      stmt.setString(3, member);
      try (ResultSet rs = stmt.executeQuery()) {
        if (rs.next()) {
          source.put("memberChangedNow", text(rs.getTimestamp(1)));
          source.put("lines", rs.getLong(2));
        } else {
          source.put("memberNow", "missing");
        }
      }
    } catch (SQLException e) {
      source.put("memberNow", "not read: " + e.getMessage());
    }
    return source;
  }

  private static String text(Object value) {
    return value == null ? null : value.toString();
  }

  /* Both systems' objectInfo side by side, with what differs */
  static ObjectNode compare(String buildName, JsonNode build, String otherName, JsonNode other) {
    ObjectMapper mapper = Mappers.json();
    ObjectNode result = mapper.createObjectNode();
    ArrayNode differences = mapper.createArrayNode();
    java.util.Map<String, JsonNode> buildByType = byType(build), otherByType = byType(other);
    java.util.Set<String> types = new java.util.LinkedHashSet<String>(buildByType.keySet());
    types.addAll(otherByType.keySet());
    boolean sameSource = !types.isEmpty();
    for (String type : types) {
      JsonNode a = buildByType.get(type), b = otherByType.get(type);
      if (a == null || b == null) {
        differences.add(type + ": only on " + (a == null ? otherName : buildName));
        sameSource = false;
        continue;
      }
      if (!a.path("attribute").asText().equals(b.path("attribute").asText())) {
        differences.add(type + " attribute: " + a.path("attribute").asText() + " vs " + b.path("attribute").asText());
      }
      if (!a.path("created").asText().equals(b.path("created").asText())) {
        differences.add(type + " created: " + a.path("created").asText() + " on " + buildName + ", "
            + b.path("created").asText() + " on " + otherName);
      }
      sameSource &= sameSource(type, "", a.path("source"), b.path("source"), buildName, otherName, differences);
      java.util.Map<String, JsonNode> am = new java.util.LinkedHashMap<String, JsonNode>(), bm = new java.util.LinkedHashMap<String, JsonNode>();
      for (JsonNode m : a.path("modules")) am.put(m.path("module").asText(), m);
      for (JsonNode m : b.path("modules")) bm.put(m.path("module").asText(), m);
      java.util.Set<String> names = new java.util.LinkedHashSet<String>(am.keySet());
      names.addAll(bm.keySet());
      for (String module : names) {
        JsonNode x = am.get(module), y = bm.get(module);
        if (x == null || y == null) {
          differences.add(type + " module " + module + ": only on " + (x == null ? otherName : buildName));
          sameSource = false;
          continue;
        }
        sameSource &= sameSource(type, " module " + module, x.path("source"), y.path("source"), buildName, otherName, differences);
        if (!x.path("moduleCreated").asText().equals(y.path("moduleCreated").asText())) {
          differences.add(type + " module " + module + " created: " + x.path("moduleCreated").asText() + " on " + buildName
              + ", " + y.path("moduleCreated").asText() + " on " + otherName);
        }
      }
    }
    result.put("sameRecordedSource", sameSource);
    result.set("differences", differences);
    result.put("note", "sameRecordedSource: every compile recorded the same source member and change timestamp on both "
        + "systems, which usually means the same source version (a saved and restored object keeps them). Source "
        + "changed after the compile shows as memberChangedNow later than changeRecordedAtCompile.");
    result.set(buildName, build);
    result.set(otherName, other);
    return result;
  }

  private static boolean sameSource(String type, String what, JsonNode a, JsonNode b, String buildName, String otherName,
      ArrayNode differences) {
    if (a.isMissingNode() && b.isMissingNode()) return true;
    String recordedA = a.path("changeRecordedAtCompile").asText(), recordedB = b.path("changeRecordedAtCompile").asText();
    String whereA = a.path("member").asText(a.path("streamFile").asText()), whereB = b.path("member").asText(b.path("streamFile").asText());
    boolean same = recordedA.equals(recordedB) && !recordedA.isEmpty();
    if (!same) {
      differences.add(type + what + " source change recorded at compile: " + (recordedA.isEmpty() ? "none" : recordedA) + " ("
          + whereA + ") on " + buildName + ", " + (recordedB.isEmpty() ? "none" : recordedB) + " (" + whereB + ") on " + otherName);
    }
    if (a.has("lines") && b.has("lines") && a.path("lines").asLong() != b.path("lines").asLong()) {
      differences.add(type + what + " source lines now: " + a.path("lines").asLong() + " on " + buildName + ", "
          + b.path("lines").asLong() + " on " + otherName);
    }
    return same;
  }

  private static java.util.Map<String, JsonNode> byType(JsonNode info) {
    java.util.Map<String, JsonNode> map = new java.util.LinkedHashMap<String, JsonNode>();
    for (JsonNode o : info.path("objects")) {
      String object = o.path("object").asText();
      map.put(object.substring(object.lastIndexOf(' ') + 1), o);
    }
    return map;
  }

  /* ---- copy_rows: the rows, typed, as the other IBM i has them ---- */

  /*
   * SELECT the rows of LIB/TABLE (one of the allowed libraries) WHERE ..., with the 'set' columns replaced by
   * SQL expressions there, so masked values never leave this system. Columns in 'mask' must be replaced.
   * More rows than maxRows is an error, not a cut: a copy takes all it selects or nothing.
   */
  ObjectNode exportRows(Connection connection, String from, String where, java.util.Map<String, String> set, int maxRows,
      List<String> allowed) throws SQLException {
    String name = from.trim().toUpperCase(Locale.ROOT).replace('.', '/');
    String lib;
    if (name.contains("/")) {
      lib = name.substring(0, name.indexOf('/'));
      name = name.substring(name.indexOf('/') + 1);
    } else {
      lib = libraryOf(connection, name, "*FILE");
      if (lib == null) throw new IllegalArgumentException(name + " is not in the libraries this connection reads " + allowed);
    }
    if (!allowed.contains(lib)) throw new IllegalArgumentException(lib + "/" + name + ": this connection reads only " + allowed);
    List<String> columns = RowCopier.columns(connection, lib + "/" + name);
    java.util.Map<String, String> replace = new java.util.LinkedHashMap<String, String>();
    for (java.util.Map.Entry<String, String> e : set.entrySet()) {
      String col = e.getKey().trim().toUpperCase(Locale.ROOT);
      if (!columns.contains(col)) throw new IllegalArgumentException("set: " + lib + "/" + name + " has no column " + col);
      checkExpression("set " + col, e.getValue());
      replace.put(col, e.getValue());
    }
    List<String> unmasked = new ArrayList<String>();
    for (String col : mask) if (columns.contains(col) && !replace.containsKey(col)) unmasked.add(col);
    if (!unmasked.isEmpty()) {
      throw new IllegalArgumentException("This connection masks " + unmasked + ": give each a replacement in set "
          + "(e.g. " + unmasked.get(0) + ": \"'TEST'\"), so the real values are not copied");
    }
    List<String> select = new ArrayList<String>();
    for (String col : columns) select.add(replace.containsKey(col) ? "(" + replace.get(col) + ") AS " + col : col);
    if (where != null && !where.trim().isEmpty()) checkExpression("where", where);
    String statement = "SELECT " + String.join(", ", select) + " FROM " + lib + "/" + name
        + (where != null && !where.trim().isEmpty() ? " WHERE " + where : "");
    checkReadOnly(statement);
    checkWithDb2(connection, statement, allowed);

    int cap = Math.max(1, Math.min(maxRows > 0 ? maxRows : MAX_ROWS, rowCap > 0 ? rowCap : MAX_ROWS));
    ObjectNode result = mapper.createObjectNode();
    result.put("from", lib + "/" + name);
    result.put("statement", statement);
    try (Statement stmt = connection.createStatement()) {
      stmt.setMaxRows(cap + 1);
      stmt.setQueryTimeout(TIMEOUT_SECONDS);
      try (ResultSet rs = stmt.executeQuery(statement)) {
        ResultSetMetaData meta = rs.getMetaData();
        int n = meta.getColumnCount();
        int[] colTypes = new int[n + 1];
        ArrayNode cols = result.putArray("columns");
        for (int c = 1; c <= n; c++) {
          ObjectNode col = cols.addObject();
          int jdbcType = meta.getColumnType(c);
          colTypes[c] = jdbcType;
          col.put("name", meta.getColumnLabel(c).toUpperCase(Locale.ROOT));
          col.put("jdbcType", jdbcType);
          col.put("typeName", meta.getColumnTypeName(c));
        }
        ArrayNode data = result.putArray("rows");
        while (rs.next()) {
          if (data.size() == cap) {
            throw new IllegalArgumentException("More than " + cap + " rows match: narrow where (a copy takes all its rows or none)");
          }
          ArrayNode row = data.addArray();
          for (int c = 1; c <= n; c++) {
            appendTypedCell(rs, c, colTypes[c], false, row);
          }
        }
        result.put("rowCount", data.size());
      }
    }
    if (!replace.isEmpty()) result.set("replaced", mapper.valueToTree(replace.keySet()));
    return result;
  }

  private static void appendTypedCell(ResultSet rs, int colIndex, int jdbcType, boolean masked, ArrayNode row)
      throws SQLException {
    if (jdbcType == java.sql.Types.BINARY || jdbcType == java.sql.Types.VARBINARY
        || jdbcType == java.sql.Types.LONGVARBINARY || jdbcType == java.sql.Types.BLOB) {
      byte[] bytes = rs.getBytes(colIndex);
      if (bytes == null) row.addNull();
      else row.add(masked ? MASKED : hex(bytes));
      return;
    }
    String value = rs.getString(colIndex);
    if (value == null) row.addNull();
    else if (masked) row.add(MASKED);
    else row.add(jdbcType == java.sql.Types.CHAR || jdbcType == java.sql.Types.NCHAR
        ? Utilities.rtrimWhitespace(value) : value);
  }

  static String hex(byte[] bytes) {
    return Utilities.hexUpper(bytes);
  }

  static byte[] unhex(String text) {
    byte[] bytes = new byte[text.length() / 2];
    for (int i = 0; i < bytes.length; i++) {
      int hi = Character.digit(text.charAt(2 * i), 16);
      int lo = Character.digit(text.charAt(2 * i + 1), 16);
      if (hi < 0 || lo < 0) throw new NumberFormatException("Invalid hex at index " + (2 * i));
      bytes[i] = (byte) ((hi << 4) | lo);
    }
    return bytes;
  }

  /* *USE-like authority (QSYS2.SQL_CHECK_AUTHORITY); null text when the system cannot tell */
  /*
   * Whether this user may read a file's data: QSYS2.SQL_CHECK_AUTHORITY(library, file), both system names, which
   * answers of a *FILE only (0 for any other type, a program anyone may call too). Its markers are typed: an untyped
   * one is SQL0418, in the joblog each time. Prepared once, at the first file; of() is null for another type
   */
  static final class Authority implements AutoCloseable {
    static final String CHECK = "VALUES QSYS2.SQL_CHECK_AUTHORITY(CAST(? AS VARCHAR(10)), CAST(? AS VARCHAR(10)))";
    static final String CHECKED_TYPE = "*FILE";
    static final String YES = "yes", NO = "no", UNKNOWN = "unknown";
    private final Connection connection;
    private PreparedStatement check;

    Authority(Connection connection) {
      this.connection = connection;
    }

    String of(String lib, String object, String type) {
      if (!CHECKED_TYPE.equals(type)) return null;
      try {
        if (check == null) check = connection.prepareStatement(CHECK);
        check.setString(1, lib);
        check.setString(2, object);
        try (ResultSet rs = check.executeQuery()) {
          return rs.next() ? (rs.getInt(1) == 1 ? YES : NO) : UNKNOWN;
        }
      } catch (SQLException e) {
        return UNKNOWN;
      }
    }

    @Override
    public void close() {
      try {
        if (check != null) check.close();
      } catch (SQLException e) {
        /* closed with its connection */
      }
    }
  }

  /* A routine called with named arguments (NAME => value): its schema (null when not written) and name */
  private static final Pattern NAMED_CALL = Pattern.compile(
      "(?:([A-Z$#@][A-Z0-9_$#@]*)\\s*[./]\\s*)?([A-Z$#@][A-Z0-9_$#@]*)\\s*\\(([^()]*=>)", Pattern.CASE_INSENSITIVE);
  static final int MAX_ROUTINES = 3;

  /*
   * 4274K (SQ20483, a named argument a routine does not have): the parameter names of the routines the statement calls
   * with named arguments (LIB1.FUNC1(FILTER1 => ...)), one line each, overloads apart
   */
  static String routineParameters(Connection connection, String statement) {
    StringBuilder hint = new StringBuilder();
    java.util.Set<String> seen = new java.util.HashSet<String>();
    Matcher call = NAMED_CALL.matcher(statement);
    while (call.find() && seen.size() < MAX_ROUTINES) {
      String schema = call.group(1) != null ? call.group(1).toUpperCase(Locale.ROOT) : null;
      String routine = call.group(2).toUpperCase(Locale.ROOT);
      if (!seen.add(schema + "." + routine)) continue;
      try (PreparedStatement ps = connection.prepareStatement("SELECT R.ROUTINE_SCHEMA, R.SPECIFIC_NAME, P.PARAMETER_NAME, "
          + "P.ORDINAL_POSITION "
          + "FROM QSYS2.SYSROUTINES R JOIN QSYS2.SYSPARMS P ON P.SPECIFIC_SCHEMA = R.SPECIFIC_SCHEMA AND P.SPECIFIC_NAME = "
          + "R.SPECIFIC_NAME WHERE R.ROUTINE_NAME = ?" + (schema != null ? " AND R.ROUTINE_SCHEMA = ?" : "")
          + " AND P.ROW_TYPE = 'P' ORDER BY R.ROUTINE_SCHEMA, R.SPECIFIC_NAME, P.ORDINAL_POSITION FETCH FIRST 200 ROWS ONLY")) {
        ps.setString(1, routine);
        if (schema != null) ps.setString(2, schema);
        ps.setQueryTimeout(30);
        Map<String, List<String>> bySpecific = new LinkedHashMap<String, List<String>>();
        try (ResultSet rs = ps.executeQuery()) {
          while (rs.next()) {
            String key = rs.getString(1).trim() + "." + routine + " (" + rs.getString(2).trim() + ")";
            String name = rs.getString(3);  // a parameter without a name: its position
            bySpecific.computeIfAbsent(key, k -> new ArrayList<String>()).add(name != null ? name.trim() : "#" + rs.getInt(4));
          }
        }
        for (Map.Entry<String, List<String>> e : bySpecific.entrySet()) {
          hint.append("\nParameters of ").append(e.getKey()).append(": ").append(String.join(", ", e.getValue()));
        }
      } catch (SQLException | RuntimeException e) {
        /* no hint: the error stands as it is */
      }
    }
    return hint.toString();
  }
}
