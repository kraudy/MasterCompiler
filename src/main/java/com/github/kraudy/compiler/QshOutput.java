package com.github.kraudy.compiler;

import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.util.Arrays;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;

/*
 * run_command's QSH / STRQSH: Qshell writes what the command prints (stdout and stderr: a compiler's, a linker's) to a
 * QPRINT spooled file in a batch job. While it runs, QIBM_QSH_CMD_OUTPUT sends that to a file of MC's instead, read back
 * into the answer (its last lines) with the exit status, then deleted; the job's own value of the variable, if it had
 * one, is put back.
 */
final class QshOutput {
  private static final Logger logger = LoggerFactory.getLogger(QshOutput.class);
  private static final ObjectMapper mapper = new ObjectMapper();

  static final Set<String> COMMANDS = new HashSet<String>(Arrays.asList("QSH", "STRQSH"));
  static final String VARIABLE = "QIBM_QSH_CMD_OUTPUT";
  static final String OWN = "FILE=/tmp/mc-qsh-";  // the value MC sets: a file of its own in /tmp
  static final int LINES = 200;  // the output's last lines in the answer
  /* The messages Qshell ends a command with -> the answer's field: QSH0005 exit status, QSH0006 a signal, QSH0007 an
     exception (its text) */
  static final String EXCEPTION = "exception";
  static final Map<String, String> ENDS = new HashMap<String, String>();
  static {
    ENDS.put("QSH0005", "exitStatus");
    ENDS.put("QSH0006", "signal");
    ENDS.put("QSH0007", EXCEPTION);
  }
  /* The last number in a message's text: the status or signal, whatever the language */
  private static final Pattern LAST_NUMBER = Pattern.compile("(-?\\d+)\\D*$");

  final String file;
  private final String before;  // the job's value of the variable before, null when it had none
  private boolean notFound;     // read found no file (Qshell did not run, or it could not be seen): deleted all the same

  private QshOutput(String file, String before) {
    this.file = file;
    this.before = before;
  }

  static final String PASE_SHELL = "/QOpenSys/usr/bin/sh";
  /* sh started by Qshell has Qshell's PATH: the open source packages (gzip, tar, make from yum) first, then PASE's own */
  static final String PASE_PATH = "PATH=/QOpenSys/pkgs/bin:/QOpenSys/usr/bin:$PATH; export PATH; ";

  /*
   * run_command pase: true: a shell line for PASE's sh, as one CL command (QSH runs sh -c, so the line's pipes are PASE
   * pipes: Qshell's between PASE programs, gzip | tar, can hang). Quoted for sh, then for CL.
   */
  static String pase(String line) {
    String forSh = PASE_SHELL + " -c '" + (PASE_PATH + line).replace("'", "'\"'\"'") + "'";
    return "QSH CMD('" + forSh.replace("'", "''") + "')";
  }

  /* A Qshell command with a pipe that is not run by PASE's sh: what the preview warns of */
  static boolean qshellPipe(String command) {
    return COMMANDS.contains(ReadOnlyCommands.name(command)) && command.contains("|") && !command.contains(PASE_SHELL);
  }

  static final String PIPE_WARNING = "A pipe in Qshell between PASE programs (gzip -dc ... | tar xf -) can hang: Qshell's "
      + "pipes do not mix with PASE's. pase: true runs the line in " + PASE_SHELL + " instead (one PASE pipe), with the same "
      + "output and exitStatus";

  /* A Qshell command whose output MC takes: not one that sets the variable itself */
  static boolean captures(String command) {
    return COMMANDS.contains(ReadOnlyCommands.name(command)) && !command.toUpperCase(Locale.ROOT).contains(VARIABLE);
  }

  /* Sends the job's Qshell output to a new file in /tmp until finish */
  static QshOutput start(Connection connection) throws SQLException {
    String before = null;
    try (PreparedStatement ps = connection.prepareStatement("SELECT ENVIRONMENT_VARIABLE_VALUE FROM "
        + "QSYS2.ENVIRONMENT_VARIABLE_INFO WHERE ENVIRONMENT_VARIABLE_TYPE = 'JOB' AND ENVIRONMENT_VARIABLE_NAME = ?")) {
      ps.setString(1, VARIABLE);
      try (ResultSet rs = ps.executeQuery()) {
        if (rs.next()) before = rs.getString(1);
      }
    }
    if (before != null && before.startsWith(OWN)) before = null;  // left by a run that did not end: not the job's own
    String file = OWN + UUID.randomUUID().toString().substring(0, 12) + ".out";
    cl(connection, set(file));
    return new QshOutput(file.substring("FILE=".length()), before);
  }

  /* value: FILE=path, as Qshell takes it */
  static String set(String value) {
    return "ADDENVVAR ENVVAR(" + VARIABLE + ") VALUE('" + value.replace("'", "''") + "') LEVEL(*JOB) REPLACE(*YES)";
  }

  /* Deletes a file of MC's */
  interface Deleter {
    void delete(String path) throws Exception;
  }

  /*
   * Elsewhere than on the IBM i: the job deletes it while it lives (no other connection), a failure there said by
   * close; 'gone' only when the job no longer answers (a cancel ended it)
   */
  static Deleter byJob(Connection connection, Deleter gone) {
    return path -> {
      try {
        cl(connection, "RMVLNK OBJLNK('" + path.replace("'", "''") + "')");
      } catch (SQLException e) {
        if (connection.isValid(10)) throw e;
        gone.delete(path);
      }
    };
  }

  /* How the command ended into result (ENDS) and the output's last lines */
  void read(Connection connection, IfsFiles.Bytes bytes, List<BuildReport.JoblogMessage> joblog, ObjectNode result) {
    ended(joblog, result);
    try {
      ObjectNode args = mapper.createObjectNode().put("path", file).put("tail", LINES);
      ObjectNode read = IfsFiles.read(connection, args, bytes);
      String text = read.path("text").asText("");
      if (!text.isEmpty()) {
        result.put("output", text);
        int lines = read.path("lines").asInt(0);
        int shown = read.path("tail").asInt(0);
        if (lines > shown) result.put("outputLines", lines + " lines: the last " + shown + " are above");
      }
    } catch (IllegalArgumentException none) {
      notFound = true;  // no file: Qshell did not run, or the file could not be seen
      result.put("outputNotRead", none.getMessage());
    } catch (Exception e) {
      result.put("outputNotRead", e.getMessage());
    }
  }

  /* The file deleted and the variable as it was; false when the variable could not be put back (the job keeps MC's) */
  boolean close(Connection connection, Deleter deleter) {
    try {
      deleter.delete(file);  // always: not finding it does not prove it is not there
    } catch (Exception e) {
      if (notFound) logger.info("{} was not deleted (it was not found either): {}", file, e.getMessage());
      else logger.warn("{} was not deleted: {}", file, e.getMessage());
    }
    try {
      cl(connection, before != null ? set(before) : "RMVENVVAR ENVVAR(" + VARIABLE + ") LEVEL(*JOB)");
      return true;
    } catch (SQLException e) {
      logger.warn("{} was not put back as it was: {}", VARIABLE, e.getMessage());
      return false;
    }
  }

  /* Qshell's end message: its id says how the command ended, its number (any language) the status or the signal */
  static void ended(List<BuildReport.JoblogMessage> joblog, ObjectNode result) {
    for (BuildReport.JoblogMessage m : joblog) {
      String field = ENDS.get(m.id);
      if (field == null) continue;
      Matcher number = LAST_NUMBER.matcher(m.text);
      if (field.equals(EXCEPTION)) result.put(EXCEPTION, m.text);
      else if (number.find()) result.put(field, Integer.parseInt(number.group(1)));
    }
  }

  private static void cl(Connection connection, String command) throws SQLException {
    try (PreparedStatement ps = connection.prepareStatement("CALL QSYS2.QCMDEXC(?)")) {
      ps.setString(1, command);
      ps.execute();
    }
  }
}
