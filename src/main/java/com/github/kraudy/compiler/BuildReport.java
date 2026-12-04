package com.github.kraudy.compiler;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;

import com.fasterxml.jackson.annotation.JsonIgnore;
import com.fasterxml.jackson.annotation.JsonInclude;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.SerializationFeature;

/*
 * Machine-readable build result ({@code --json <file>}): one entry per target with
 * its status, the paste-ready command, joblog messages and EVFEVENT compile errors.
 * Meant for CI and agents; the console log stays for humans.
 */
public class BuildReport {

  public static final String BUILT = "built";
  public static final String FAILED = "failed";
  public static final String SKIPPED = "skipped";     // --diff: unchanged
  public static final String PLANNED = "planned";     // --dry-run
  public static final String NOT_BUILT = "not_built"; // never reached (an earlier target failed)
  /* The statuses of a target this build compiled or tried to (its warnings are worth showing) */
  public static final java.util.Set<String> TOUCHED = new java.util.HashSet<String>(java.util.Arrays.asList(BUILT, FAILED, PLANNED));
  public static final String BLOCKED = "blocked";     // --keep-going: depends on a failed target

  public boolean success = true;
  public boolean dryRun;
  public int built;
  public int failed;
  public int skipped;
  public int blocked;
  public String error;  // failure outside a target (global hooks, connection, ...)
  public List<String> warnings;  // from reading the sources, e.g. two files building the same object
  public String screenSession;   // MCP: programs rebuilt while a 5250 session is open, and how to load the new copy
  public Integer warningsShownEarlier;  // MCP: warnings already in an earlier answer of this session, left out
  public String spec;            // spec files and a short hash of each: which spec this report was built from
  public String currentLibrary;  // after the global hooks ran: where *CURLIB targets go
  public String libraryList;     // after the global hooks ran
  public List<String> summary;   // compact(): one line per target, before the details
  public List<String> hooks;     // hook commands that ran (or would run, in a plan), in order, with their outcome
  public List<TargetResult> targets = new ArrayList<TargetResult>();
  public List<TestRun> tests;   // RPGUnit runs (RUCALLTST hooks), in order; target is null for a global hook
  public List<Timeout> timeouts; // hooks that ran past their timeout: what their job was doing, how it was stopped
  public List<SignatureChange> signatureChanges;  // service programs built whose callers are bound to an old signature
  public String cancelled;       // cancel tool: how the build was stopped
  public String skippedNote;     // compact without showSkipped: the skipped targets are only counted
  public List<String> leftOut;   // deployedOnly: dependents not in the library, not built (status skipped)
  public String leftOutNote;
  public String deployedOnly;    // deployedOnly could not check the library: everything was built
  public List<String> formerTargets;  // objects MC built for targets the spec no longer has (clean formerTargets: true)
  public List<String> wouldReplace;   // plan: objects there now that this project did not build (build noOverwrite refuses them)
  public Integer globalHooksLeftOut;  // globalHooks: false: the spec's global hooks that did not run (library list aside)
  /* Objects the sources use that the project does not build ("CUSTSRV *SRVPGM" -> targets using it):
     find_source / import_source fetch their sources when an agent needs to read them */
  public java.util.Map<String, List<String>> external = new java.util.TreeMap<String, List<String>>();
  public Integer externalCount;  // MCP: how many there are; the list itself only with showExternal: true

  /* The external list only on request: an agent rarely needs it, and it can be long */
  public void hideExternal() {
    external = null;
  }

  /*
   * MCP: a source warning once, while it lasts: those the last answer had ('shown') are only counted. 'shown' becomes
   * this answer's list, so a warning that went away and came back is shown again.
   */
  public void dropShownWarnings(java.util.Set<String> shown) {
    List<String> all = warnings != null ? warnings : new ArrayList<String>();
    List<String> fresh = new ArrayList<String>();
    for (String warning : all) if (!shown.contains(warning)) fresh.add(warning);
    if (fresh.size() < all.size()) warningsShownEarlier = all.size() - fresh.size();
    warnings = fresh.isEmpty() ? null : fresh;
    shown.clear();
    shown.addAll(all);
  }

  public static class TargetResult {
    public String target;
    public String status;
    public String command;
    public String failedCommand;  // when a hook or test failed: that command; command is the compile's
    public String error;
    public String warning;  // destructive step, e.g. an existing PF deleted and created again
    public String reason;   // a skipped target that is not unchanged: why it was left out (deployedOnly)
    public List<String> writes;  // database files the program can change and where they resolve: "CUSTMAST update -> APPLIB"
    public List<String> bindingDirectories;  // BNDDIR param / ctl-opt bnddir and where each resolves: "APPDIR -> APPLIB"
    public List<String> unresolvedSymbols;   // CPD5D02 Definition not found for symbol ...
    public List<String> binderWarnings;      // CPD5D1D and alike: harmless unless a CPD5D02 follows
    public String failedAt;  // compile, hook, tests, timeout, cancelled, protectedLibs: what failed when the status is failed
    public List<CompileError> errors;    // the compile's own (EVFEVENT, its joblog messages), severity 10 and up
    public List<CompileError> messages;  // its informational ones (severity 0, e.g. CPC5D0B Service program created)
    public List<JoblogMessage> joblog;
    public List<JoblogMessage> hookJoblog;  // messages while the target's hooks ran (tests, CPYF, ...): never compile errors
    @JsonIgnore public boolean existed;     // its object was there before (FormerTargets: wouldReplace)
    @JsonIgnore public boolean compiled;    // its compile command ran to the end: the object is this project's now

    public TargetResult(String target, String status) {
      this.target = target;
      this.status = status;
    }

    /*
     * A failed compile in one line: its first most severe error at a source line (file:line:column id text), else the
     * compile's joblog (a binder failure has no source line), else its most severe error; null when nothing says why
     */
    String compileError() {
      CompileError best = null;
      CompileError worst = null;
      int counted = 0;
      for (CompileError e : errors != null ? errors : Collections.<CompileError>emptyList()) {
        if (e.severity == 0) continue;
        counted++;
        if (worst == null || e.severity > worst.severity) worst = e;
        if (e.file != null && e.line > 0 && (best == null || e.severity > best.severity)) best = e;
      }
      String more = counted > 1 ? " (and " + (counted - 1) + " more in errors)" : "";
      if (best != null) return best.file + ":" + best.line + ":" + best.column + " " + best.id + " " + best.message + more;
      boolean logged = false;
      for (JoblogMessage m : joblog != null ? joblog : Collections.<JoblogMessage>emptyList()) logged |= m.severity >= CommandFailure.DIAGNOSTIC;
      if (logged) return CommandFailure.summary(joblog, Collections.<CompileError>emptyList(), null);
      return worst != null ? worst.id + " " + worst.message + more : null;
    }

    /* Severity 0 records are not errors: they move to messages */
    void splitMessages() {
      if (errors == null) return;
      List<CompileError> info = new ArrayList<CompileError>();
      errors.removeIf(e -> e.severity == 0 && info.add(e));
      if (!info.isEmpty()) messages = info;
    }
  }

  /* One EVFEVENT ERROR record, file path relative to the spec base directory when possible */
  public static class CompileError {
    public String file;
    public int line;
    public int column;
    public int endLine;
    public int endColumn;
    public String id;
    public int severity;
    public String message;
  }

  /* One RUCALLTST run: counts and each failing test case (source: xml, or joblog when only the counts were found) */
  public static class TestRun {
    public String target;
    public String suite;
    public String command;
    public String outcome;    // passed, failed, error, unknown
    public Integer run;       // test cases
    public Integer assertions;
    public Integer failures;
    public Integer errors;
    public List<TestCase> failed;
    public String source;
    public String note;
  }

  /* A service program whose signature changed, and the callers to bind again (SignatureCheck) */
  public static class SignatureChange {
    public String serviceProgram;
    public String note;
    public List<String> callers = new ArrayList<String>();
    public List<String> rebind = new ArrayList<String>();
  }

  public static class Timeout {
    public String target;   // null for a global hook
    public String command;
    public int seconds;
    public com.fasterxml.jackson.databind.JsonNode job;  // status, callStack, locksWaitedFor, waitingFor, joblogTail
    public String stopped;  // cancel, then ENDJOB if needed
  }

  public static class TestCase {
    public String test;
    public String kind;     // failure (an assertion) or error (the test ended with an exception)
    public String message;
    public String at;       // call stack: procedure (program->module:statement)
    public String expected; // the values an assertion compared, when RPGUnit wrote them
    public String actual;
  }

  public static class JoblogMessage {
    public String time;
    public String id;
    public int severity;
    public String text;
    @JsonIgnore public String type;  // the joblog's MESSAGE_TYPE: DIAGNOSTIC, ESCAPE, ...
  }

  /*
   * For agents (MCP): a summary line per target first; compile errors below minSeverity dropped and
   * duplicates removed; joblog deduplicated, its severity 30+ messages moved into errors (a binder or
   * authority failure has no EVFEVENT record), the rest kept only at minSeverity+ and only for targets
   * that did not build. Reports went from megabytes to what the agent needs.
   */
  public void compact(int minSeverity) {
    compact(minSeverity, true);
  }

  /* Message text compared without case, extra spaces or a final period: the joblog and EVFEVENT spell it apart */
  private static String plain(String text) {
    return text == null ? "" : text.trim().replaceAll("\\s+", " ").replaceAll("\\.$", "").toLowerCase(java.util.Locale.ROOT);
  }

  /* What a target's compile messages are called in the summary, by its status: a built target's did not stop it
     (e.g. CPF5D04 from CRTSRVPGM), so they are not called errors there */
  static final Map<String, String[]> MESSAGE_WORDS = new HashMap<String, String[]>();
  static {
    MESSAGE_WORDS.put(BUILT, new String[] { "diagnostic", "diagnostics" });
  }
  static final String[] ERROR_WORDS = { "error", "errors" };

  /* "1 diagnostic, max severity 30", "3 errors, max severity 40" */
  static String messageCount(TargetResult t) {
    String[] words = MESSAGE_WORDS.getOrDefault(t.status, ERROR_WORDS);
    int max = 0;
    for (CompileError e : t.errors) max = Math.max(max, e.severity);
    return t.errors.size() + " " + words[t.errors.size() == 1 ? 0 : 1] + ", max severity " + max;
  }

  /* Joblog ids of severity 30 that are not errors when anything else is: CPD000D, a command not marked threadsafe in
     MC's multithreaded job (QMLTTHDACN *MSG: it still runs). Alone in a failed target it is the reason (*NORUN) */
  static final Set<String> ERROR_ONLY_ALONE = new HashSet<String>(Arrays.asList("CPD000D"));

  /* showSkipped false: unchanged targets are only counted (skipped), not listed: small builds stay small */
  public void compact(int minSeverity, boolean showSkipped) {
    int unchanged = skipped - (leftOut != null ? leftOut.size() : 0);  // leftOut lists the others
    if (!showSkipped && skipped > 0) {
      targets.removeIf(t -> SKIPPED.equals(t.status));
      if (unchanged > 0) skippedNote = unchanged + " unchanged target(s) skipped and not listed (showSkipped: true lists them)";
    }
    summary = new ArrayList<String>();
    for (TargetResult t : targets) {
      List<CompileError> errors = new ArrayList<CompileError>();
      java.util.Set<String> seen = new java.util.HashSet<String>();
      java.util.Set<String> seenText = new java.util.HashSet<String>();  // id and text: a joblog copy of an EVFEVENT record is not listed twice
      if (t.errors != null) {
        for (CompileError e : t.errors) {
          if (e.severity < minSeverity || !seen.add(e.file + ":" + e.line + ":" + e.id + ":" + e.message)) continue;
          /* A message about the whole compile (line 0, e.g. RNS9308) once, whichever file record carries it */
          if (!seenText.add(e.id + ":" + plain(e.message)) && e.line <= 0) continue;
          errors.add(e);
        }
      }
      if (t.messages != null && minSeverity == 0) {
        java.util.Set<String> seenInfo = new java.util.HashSet<String>();
        t.messages.removeIf(m -> !seenInfo.add(m.id + ":" + plain(m.message)));
      } else {
        t.messages = null;
      }
      List<JoblogMessage> joblog = new ArrayList<JoblogMessage>();
      List<CompileError> aside = new ArrayList<CompileError>();  // ERROR_ONLY_ALONE's
      java.util.Set<String> seenJoblog = new java.util.HashSet<String>();
      if (t.joblog != null) {
        for (JoblogMessage m : t.joblog) {
          if (!seenJoblog.add(m.id + ":" + m.text)) continue;
          if ("CPD5D09".equals(m.id)) continue;  // ADDBNDDIRE: entry already there
          if ("CPD5D1D".equals(m.id)) {
            if (t.binderWarnings == null) t.binderWarnings = new ArrayList<String>();
            t.binderWarnings.add(m.text);
            continue;
          }
          if ("CPD5D02".equals(m.id)) {
            java.util.regex.Matcher symbol = java.util.regex.Pattern.compile("symbol '?([^' ]+)'?").matcher(m.text);
            if (t.unresolvedSymbols == null) t.unresolvedSymbols = new ArrayList<String>();
            String name = symbol.find() ? symbol.group(1).replaceAll("[.,]$", "") : m.text;
            if (!t.unresolvedSymbols.contains(name)) t.unresolvedSymbols.add(name);
          }
          if (m.severity >= 30) {
            if (seenText.add(m.id + ":" + plain(m.text))) {
              CompileError e = new CompileError();
              e.id = m.id;
              e.severity = m.severity;
              e.message = m.text;
              (ERROR_ONLY_ALONE.contains(m.id) ? aside : errors).add(e);
            }
          } else if (m.severity >= minSeverity && !BUILT.equals(t.status)) {
            joblog.add(m);
          }
        }
      }
      /* Failed with no compile error (e.g. RNS9321, a binder stop): the joblog's own errors are the reason */
      if (errors.isEmpty() && FAILED.equals(t.status)) {
        for (JoblogMessage m : joblog) {
          if (m.severity < 20) continue;
          CompileError e = new CompileError();
          e.id = m.id;
          e.severity = m.severity;
          e.message = m.text;
          errors.add(e);
        }
        if (errors.isEmpty()) {  // nothing else says why: the command was refused (*NORUN)
          errors.addAll(aside);
          aside.clear();
        }
      }
      if (!aside.isEmpty() && minSeverity == 0) {  // not the reason: informational, as the other ones
        if (t.messages == null) t.messages = new ArrayList<CompileError>();
        t.messages.addAll(aside);
      }
      t.errors = errors.isEmpty() ? null : errors;
      t.joblog = joblog.isEmpty() ? null : joblog;
      /* Hook messages (a test run's own runtime messages included) stay apart from the compile's */
      if (t.hookJoblog != null) {
        List<JoblogMessage> hook = new ArrayList<JoblogMessage>();
        java.util.Set<String> seenHook = new java.util.HashSet<String>();
        for (JoblogMessage m : t.hookJoblog) {
          if (m.severity >= Math.max(minSeverity, 20) && seenHook.add(m.id + ":" + m.text) && hook.size() < 30) hook.add(m);
        }
        t.hookJoblog = hook.isEmpty() ? null : hook;
      }
      StringBuilder line = new StringBuilder(t.target + " " + t.status);
      if (t.failedAt != null && FAILED.equals(t.status)) line.append(" at ").append(t.failedAt);
      if (t.errors != null) line.append(" (").append(messageCount(t)).append(")");
      if (tests != null) {
        for (TestRun run : tests) {
          if (!t.target.equals(run.target)) continue;
          line.append(", tests ").append(run.outcome);
          if (run.run != null) line.append(" (").append(run.run).append(" run, ")
              .append((run.failures != null ? run.failures : 0) + (run.errors != null ? run.errors : 0)).append(" failed)");
        }
      }
      if (t.warning != null) line.append(" WARNING");
      summary.add(line.toString());
    }
    if (tests != null) {
      for (TestRun run : tests) {
        if (run.target != null) continue;
        summary.add("tests " + (run.suite != null ? run.suite + " " : "") + run.outcome + (run.run != null ? " (" + run.run
            + " run, " + ((run.failures != null ? run.failures : 0) + (run.errors != null ? run.errors : 0)) + " failed)" : ""));
      }
    }
    if (timeouts != null) {
      for (Timeout t : timeouts) {
        summary.add("timeout after " + t.seconds + " s" + (t.target != null ? " in " + t.target : "") + ": " + t.command
            + (t.job != null && t.job.hasNonNull("status") ? " (job was " + t.job.get("status").asText() + ")" : ""));
      }
    }
    if (cancelled != null) summary.add("cancelled: " + cancelled);
  }

  static final String LEFT_OUT = "not in the library: deployedOnly leaves it out";
  static final String LEFT_OUT_NOTE = "Not in the library: deployedOnly leaves them out; build them by targets, or "
      + "without deployedOnly";
  static final String DEPLOYED_ONLY_IGNORED = "ignored: the library could not be checked";

  /* A dependent deployedOnly left out: skipped, with why, and listed in leftOut */
  void leaveOut(TargetResult skipped) {
    skipped.reason = LEFT_OUT;
    if (leftOut == null) leftOut = new ArrayList<String>();
    leftOut.add(skipped.target);
    leftOutNote = LEFT_OUT_NOTE;
  }

  public TargetResult add(String target, String status) {
    TargetResult result = new TargetResult(target, status);
    targets.add(result);
    if (BUILT.equals(status) || PLANNED.equals(status)) built++;
    if (FAILED.equals(status)) { failed++; success = false; }
    if (SKIPPED.equals(status)) skipped++;
    if (BLOCKED.equals(status)) blocked++;
    return result;
  }

  public void writeToFile(String path) throws Exception {
    ObjectMapper mapper = new ObjectMapper()
        .enable(SerializationFeature.INDENT_OUTPUT)
        .setSerializationInclusion(JsonInclude.Include.NON_NULL);
    mapper.writeValue(Stdio.open(path), this);
  }
}
