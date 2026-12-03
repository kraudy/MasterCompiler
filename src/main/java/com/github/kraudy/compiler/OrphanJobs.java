package com.github.kraudy.compiler;

import java.nio.charset.StandardCharsets;
import java.nio.file.DirectoryStream;
import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.util.ArrayList;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Set;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ArrayNode;

/*
 * Database jobs an MC on the IBM i that did not end well (a hung command, a killed server) left working for this user.
 * Each MC there writes its jobs in <session>.jobs beside its <session>.pid; a .jobs whose .pid is gone is an ended
 * session's. Its jobs still serving this user (one back in its pool waits in PSRW for anyone: not one), and not this
 * server's nor a running session's, are listed by status; nothing is ended here. The Qshell and PASE jobs such a
 * command started are not listed: MC's own process on the IBM i is a PASE job too, and cannot be told from them. A
 * .jobs whose jobs are all gone is deleted. No ended session's file: no query at all.
 */
final class OrphanJobs {
  private static final Logger logger = LoggerFactory.getLogger(OrphanJobs.class);
  private static final ObjectMapper mapper = new ObjectMapper();

  static final String SUFFIX = ".jobs";
  static final String DATABASE_JOB = "QZDASOINIT";
  static final String POOLED = "PSRW";  // a prestart job waiting for its next user
  static final String NOTE = "Database jobs an MC that did not end well left serving this user (a command that hung, a "
      + "server that was killed). One can serve another connection of this user since: look at what it runs (its joblog) "
      + "first. Show them to the user; to end one after they agree: run_command ENDJOB JOB(number/user/name) "
      + "OPTION(*IMMED). The Qshell (QZSHSH) and PASE (QP0ZSPWP) jobs its command started may still run: this user's "
      + "active jobs list them (sql on the active job information)";

  private OrphanJobs() {}

  /* The jobs file of a session: its sign-on count's path with .jobs */
  static Path jobsFile(Path opens) {
    String name = opens.getFileName().toString();
    return opens.resolveSibling((name.endsWith(".opens") ? name.substring(0, name.length() - ".opens".length()) : name) + SUFFIX);
  }

  /* The sessions' jobs files beside 'own' (not own): ended (no .pid) or still running */
  static final class Sessions {
    final List<Path> ended = new ArrayList<Path>();
    final Set<String> running = new LinkedHashSet<String>();  // the jobs of sessions that still run
  }

  static Sessions sessions(Path own) throws Exception {
    Sessions sessions = new Sessions();
    Path folder = own.getParent();
    if (folder == null || !Files.isDirectory(folder)) return sessions;
    try (DirectoryStream<Path> all = Files.newDirectoryStream(folder, "*" + SUFFIX)) {
      for (Path f : all) {
        String name = f.getFileName().toString();
        if (f.equals(own)) continue;
        if (Files.exists(f.resolveSibling(name.substring(0, name.length() - SUFFIX.length()) + ".pid"))) sessions.running.addAll(jobs(f));
        else sessions.ended.add(f);
      }
    }
    return sessions;
  }

  private static Set<String> jobs(Path file) throws Exception {
    Set<String> jobs = new LinkedHashSet<String>();
    for (String line : new String(Files.readAllBytes(file), StandardCharsets.UTF_8).split("\n")) {
      if (!line.trim().isEmpty()) jobs.add(line.trim());
    }
    return jobs;
  }

  /*
   * What ended sessions may have left; null when there is no ended session (nothing asked) or nothing is left. ownJobs:
   * this server's (a pooled job it was given may be in an ended session's file), never listed
   */
  static ArrayNode find(Connection connection, Path own, String user, Set<String> ownJobs) {
    try {
      Sessions sessions = sessions(own);
      if (sessions.ended.isEmpty()) return null;
      Set<String> recorded = new LinkedHashSet<String>();
      for (Path f : sessions.ended) recorded.addAll(jobs(f));
      recorded.removeAll(sessions.running);
      recorded.removeAll(ownJobs);
      ArrayNode left = mapper.createArrayNode();
      try (PreparedStatement ps = connection.prepareStatement("SELECT JOB_NAME, JOB_STATUS FROM TABLE(QSYS2.ACTIVE_JOB_INFO("
          + "JOB_NAME_FILTER => ?, CURRENT_USER_LIST_FILTER => ?, DETAILED_INFO => 'NONE'))")) {
        ps.setString(1, DATABASE_JOB);
        ps.setString(2, user);
        ps.setQueryTimeout(30);
        try (ResultSet rs = ps.executeQuery()) {
          while (rs.next()) {
            String job = rs.getString(1).trim();
            String status = rs.getString(2) == null ? "" : rs.getString(2).trim();
            if (recorded.contains(job) && !POOLED.equals(status)) left.add(mapper.createObjectNode().put("job", job).put("status", status));
          }
        }
      }
      if (left.size() == 0) {
        for (Path f : sessions.ended) Files.deleteIfExists(f);  // nothing left: nothing to say again
        return null;
      }
      return left;
    } catch (Exception e) {
      logger.info("Jobs of ended sessions not checked: {}", e.getMessage());
      return null;
    }
  }

  /* This session's jobs, written whole each time one opens (a new file renamed over the old) */
  static void write(Path file, Set<String> jobs) {
    try {
      Path next = file.resolveSibling(file.getFileName() + ".new");
      Files.write(next, String.join("\n", jobs).getBytes(StandardCharsets.UTF_8));
      Files.move(next, file, java.nio.file.StandardCopyOption.REPLACE_EXISTING, java.nio.file.StandardCopyOption.ATOMIC_MOVE);
    } catch (Exception e) {
      logger.debug("Jobs not written to {}: {}", file, e.getMessage());
    }
  }
}
