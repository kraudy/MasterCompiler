package com.github.kraudy.compiler;

import java.io.File;
import java.sql.Connection;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;
import java.sql.Timestamp;
import java.util.ArrayList;
import java.util.Collections;
import java.util.Arrays;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;

import com.github.kraudy.compiler.CompilationPattern.ParamCmd;
import com.github.kraudy.compiler.CompilationPattern.SysCmd;
import com.github.kraudy.compiler.CompilationPattern.ValCmd;
import com.ibm.as400.access.AS400;
import com.ibm.as400.access.AS400JDBCDataSource;
import com.ibm.as400.access.User;

import io.github.theprez.dotenv_ibmi.IBMiDotEnv;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/*
 * Master compiler for the IBM I platform.
 */
public class MasterCompiler{
  /* Lazy holder so --version and --help skip SLF4J ServiceLoader initialization */
  private static final class Log {
    static final Logger INSTANCE = LoggerFactory.getLogger(MasterCompiler.class);
  }
  private static Logger logger() { return Log.INSTANCE; }

  static String jarPath() {
    try {
      File location = new File(MasterCompiler.class.getProtectionDomain().getCodeSource().getLocation().toURI());
      if (location.isFile()) return location.getAbsolutePath();
    } catch (Exception ignored) {
      /* fall through */
    }
    return "MasterCompiler.jar";
  }

  public static final String INVARIANT_CCSID = "37"; // EBCDIC
  public static final String UTF8_CCSID = "1208";
  private final AS400 system;
  private final Connection connection;
  private final User currentUser;
  private CommandExecutor commandExec;
  private Migrator migrator;
  private ObjectDescriptor odes;
  private SourceDescriptor sourceDes;
  private DependencyAwareness depAwareness;

  private BuildSpec globalSpec;     // global build spec
  private boolean dryRun = false;   // Compile commands without executing 
  private boolean debug = false;    // Debug flag
  private boolean verbose = false;  // Verbose output flag
  private boolean clean = false;  // Delete spec objects after compilation
  private boolean diff = false;     // Diff build flag
  private boolean noMigrate = false;  // Source migration
  private String jsonReport = null;   // --json <file>: machine-readable build report
  private String since = null;        // --since <git-ref>: build what git says changed, plus dependents
  private String push = null;         // --push <ifs-dir>: upload local sources there before building
  private String compileBaseDir = null; // where the IBM i job resolves relative SRCSTMF (spec dir or pushed dir)
  private boolean collectReport = false; // keep the report in memory (MCP) even without --json
  private Set<String> changedFiles = null; // explicit changed sources (MCP build/plan files), like --since
  private Boolean replaceMembers = null;   // MCP: false refuses to replace a source member the project did not write
  private List<TargetSelection> onlyTargets = null;  // --target: build just these, no dependents
  private boolean keepGoing = false;  // --keep-going: after a failure, build everything that does not depend on it
  private List<CommandObject> libraryHooks = new ArrayList<CommandObject>(); // --code4i / --libl / --curlib
  private List<CommandObject> callLibraries = new ArrayList<CommandObject>(); // an MCP build / plan's curlib / libl

  private boolean compilationError = false;
  private int builtCount = 0;
  private int skippedCount = 0;
  private Set<TargetKey> rebuildSet = new HashSet<TargetKey>();
  private Set<TargetKey> seeds = new HashSet<TargetKey>();  // --since / --diff / changed files: the changed targets
  private boolean hooksMerged = false;  // build() put libraryHooks and callLibraries into globalSpec.before
  private boolean deployedOnly = false;  // leave out the dependents (not seeds) whose object is not in the library
  private Set<TargetKey> leftOut = new HashSet<TargetKey>();  // what deployedOnly left out
  private BuildReport report = new BuildReport();
  private BuildProgress progress;  // where the build is now (build_status, whats_running, cancel)
  private JobWatch watch;          // looks at / stops the build job from another connection
  private boolean ownWatch;
  private HostConnections connections = new HostConnections(HostConnections.Mode.SHARED);  // the command line's: --verbose prints them

  public MasterCompiler(AS400 system) throws Exception {
    this(system, new AS400JDBCDataSource(system).getConnection());
  }

  public MasterCompiler(AS400 system, Connection connection) throws Exception {
    this.system = system;

    // Database
    this.connection = connection;
    this.connection.setAutoCommit(true);

    /* User: loaded only when a migration needs its home directory; loading calls an API through the command host
       server, a QZRCSRVS job and one more sign-on that every plan and build would pay */
    this.currentUser = new User(system, system.getUserId());

  }

  public MasterCompiler(AS400 system, Connection connection, BuildSpec globalSpec, boolean dryRun, boolean debug, 
        boolean verbose, boolean clean, boolean diff, boolean noMigrate) throws Exception {
    this(system, connection);

    /* Set params */
    this.globalSpec = globalSpec;
    this.dryRun = dryRun;
    this.debug = debug;
    this.verbose = verbose;
    this.clean = clean;
    this.diff = diff;
    this.noMigrate = noMigrate;
  }

  public void setJsonReport(String jsonReport) {
    this.jsonReport = jsonReport;
  }

  public void setSince(String since) {
    this.since = since;
  }

  public void setDeployedOnly(boolean deployedOnly) {
    this.deployedOnly = deployedOnly;
  }

  /* --target NAME[,NAME.TYPE...]: only those targets; throws IllegalArgumentException when one names no target */
  public void setOnlyTargets(String selection) {
    if (selection == null) {
      onlyTargets = null;
      return;
    }
    onlyTargets = TargetSelection.parse(selection);
    TargetSelection.select(globalSpec.targets.keySet(), onlyTargets);  // a name the spec does not have fails before any connection work
  }

  public void setPush(String push) {
    this.push = push;
  }

  public void setCollectReport(boolean collectReport) {
    this.collectReport = collectReport;
  }

  /* Canonical absolute paths of changed sources; targets built = those + dependents */
  public void setReplaceMembers(Boolean replaceMembers) {
    this.replaceMembers = replaceMembers;
  }

  public void setChangedFiles(Set<String> changedFiles) {
    this.changedFiles = changedFiles;
  }

  public void setLibraryHooks(List<CommandObject> libraryHooks) {
    this.libraryHooks = libraryHooks;
  }

  public void setCallLibraries(List<CommandObject> callLibraries) {
    this.callLibraries = callLibraries;
  }

  /*
   * The global before hooks as the job runs them: the developer's library list (--libl / --curlib, Code for IBM i's),
   * the spec's, and this call's curlib / libl right after the last library list command among them (CHGLIBL,
   * CHGCURLIB, ADDLIBLE, RMVLIBLE; a Cmd's too), so they win and the hooks after it see them
   */
  private List<CommandObject> beforeHooks() {
    if (hooksMerged) return globalSpec.before;  // build() merged them into it: the call's are there already
    List<CommandObject> hooks = new ArrayList<CommandObject>(libraryHooks);
    hooks.addAll(globalSpec.before);
    int at = 0;
    for (int i = 0; i < hooks.size(); i++) if (BuildSpec.changesLibraryList(hooks.get(i))) at = i + 1;  // a Cmd's too
    hooks.addAll(at, callLibraries);
    return hooks;
  }

  public void setKeepGoing(boolean keepGoing) {
    this.keepGoing = keepGoing;
  }

  public void setConnections(HostConnections connections) {
    this.connections = connections;
  }

  /* MCP: the progress other threads read, and the watch the server shares with whats_running */
  public void setProgress(BuildProgress progress, JobWatch watch) {
    this.progress = progress;
    this.watch = watch;
  }

  public BuildReport getReport() {
    return report;
  }

  private boolean reporting() {
    return jsonReport != null || collectReport;
  }

  /* --diff and --since both build a rebuild set and skip the rest */
  private boolean isIncremental() {
    return diff || since != null || changedFiles != null || onlyTargets != null;
  }

  /* The dependency graph is read for what depends on what: --diff, --since, changed files and keep-going (not --target) */
  private boolean needsDependencies() {
    return diff || since != null || changedFiles != null || keepGoing;
  }

  public void build() {

    /* Init command executor */
    commandExec = new CommandExecutor(connection, debug, verbose, dryRun)
        .ignoreMessages(globalSpec != null ? globalSpec.ignoreMessages : Collections.<String>emptyList());
    if (progress == null) progress = new BuildProgress("cli");
    if (watch == null) {
      watch = JobWatch.own(system, connections);  // opens its connection only if a hook times out
      ownWatch = true;
    }
    progress.jobName = JobWatch.jobName(connection);
    commandExec.watch(progress, watch, globalSpec != null ? globalSpec.hookTimeout : null);

    /* Init migrator */
    if (!noMigrate) {
      migrator = new Migrator(connection, debug, verbose, currentUser, commandExec);
      if (globalSpec.getBaseDirectory() != null) migrator.setProject(new java.io.File(globalSpec.getBaseDirectory()));
      migrator.setReplaceMembers(replaceMembers);
    }

    /* Init dependency awareness */
    if (needsDependencies()) depAwareness = new DependencyAwareness(system, debug, verbose);


    /* Init source descriptor */
    String baseDir = globalSpec != null ? globalSpec.getBaseDirectory() : null;
    sourceDes = new SourceDescriptor(system, connection, baseDir, debug, verbose);

    /* Init object descriptor */
    odes = new ObjectDescriptor(connection, debug, verbose);

    compileBaseDir = baseDir;

    qualifyProjectObjects();

    try {
      /* The build job gets the developer's library list (spec hooks run after it, then a call's curlib / libl) */
      List<CommandObject> before = beforeHooks();
      globalSpec.before.clear();
      globalSpec.before.addAll(before);
      hooksMerged = true;

      /* Push local sources to the IFS; the job then compiles from that copy */
      if (push != null) {
        progress.stage("pushing the sources to " + push);
        compileBaseDir = SourcePusher.push(system, baseDir, push, since, changedFiles, dryRun, verbose);
        /* A scanned spec's CHGCURDIR names the folder on this PC: the job works in the pushed copy instead */
        if (baseDir != null) moveCurDir(globalSpec, baseDir, compileBaseDir);
        globalSpec.before.add(0, new CommandObject(SysCmd.CHGCURDIR).put(ParamCmd.DIR, compileBaseDir));
      } else if (runsInProjectCopy(baseDir) && !hasCurDir(globalSpec)) {
        /* MC on the IBM i (--mcp --ssh, --remote): relative stream files resolve from the project, as the spec meant
           (the build job starts in the user's home), unless the spec says where with a CHGCURDIR of its own */
        globalSpec.before.add(0, new CommandObject(SysCmd.CHGCURDIR).put(ParamCmd.DIR, baseDir));
      }

      /* Inquiry messages get their default reply (*DFT): a hook fails instead of waiting in MSGW */
      if (!dryRun) commandExec.executeCommand("CHGJOB INQMSGRPY(" + globalSpec.inquiryReply() + ")", commandExec.getCurrentTime());

      /* Global before */
      progress.stage("global before hooks");
      if(!globalSpec.before.isEmpty()){
        if (verbose) logger().info("Executing global before: " + globalSpec.before.size() + " commands found");
        executeHooks(globalSpec.before);
      }

      if(verbose) logger().info(showLibraryList());
      if (reporting()) {
        try {
          report.currentLibrary = getCurLIb();
          report.libraryList = String.join(" ", SqlTools.libraryList(connection));
        } catch (Exception ignored) { /* reported without it */ }
      }

      /* The dependency graph drives incremental selection and, with keep-going, what a failure blocks */
      if (needsDependencies() && !globalSpec.isDependenciesDetected()) depAwareness.detectDependencies(globalSpec);
      if (since != null || changedFiles != null) collectSinceRebuildSet();
      else if (diff) collectDiffRebuildSet();
      else if (onlyTargets != null) rebuildSet.addAll(TargetSelection.select(globalSpec.targets.keySet(), onlyTargets));
      if (deployedOnly && (since != null || changedFiles != null || diff)) leaveOutUndeployed();

      /* Build each target */
      buildTargets(globalSpec.targets);

      /* Execute global success */
      progress.target = null;
      progress.stage("global after hooks");
      if(!globalSpec.success.isEmpty()){
        if (verbose) logger().info("Executing global success: " + globalSpec.success.size() + " commands found");
        executeHooks(globalSpec.success);
      }

      /* Execute global after */
      if(!globalSpec.after.isEmpty()){
        if (verbose) logger().info("Executing global after: " + globalSpec.after.size() + " commands found");
        executeHooks(globalSpec.after);
      }
      
    } catch (CompilerException e){
      compilationError = true;
      if (verbose) logger().error("Compilation failed");

      /* Get full compiler exception context */
      logger().error(e.getFullContext());
      if (report.failed == 0 && report.error == null) report.error = CommandFailure.withListing(connection, describe(e), e);

      /* Global compiler failure: not after a cancel or an ENDJOB (they are meant to stop everything) */
      try{
        if(!globalSpec.failure.isEmpty() && !progress.cancelRequested && !progress.jobEnded){
          if (verbose) logger().error("Executing global failure");
          executeHooks(globalSpec.failure);
        }
      } catch (Exception failureErr) {
          throw new CompilerException("Target failure hook also failed", failureErr);
      }

    } catch (Exception e) {
      compilationError = true;
      /* Unhandled Exception. Fail loudly */
      logger().error("Unhandled Exception. Fail loudly", e);
      if (report.failed == 0 && report.error == null) report.error = e.toString();

    } finally {
      if (clean) {
        if (verbose) logger().info("Cleaning built objects");
        clenBuiltObjects();
      }
      /* Show chain of commands */
      if (verbose) logger().info("Chain of commands: {}", commandExec.getExecutionChain());

      if (reporting()) finishReport();
      if (ownWatch) watch.close();
    }

  }

  private void buildTargets(LinkedHashMap<TargetKey, BuildSpec.TargetSpec> targets) throws Exception{
    /* This is intended for a YAML file with multiple objects in a toposort order */
    Set<TargetKey> blocked = new HashSet<TargetKey>();  // keep-going: dependents of failed targets
    List<String> failedTargets = new ArrayList<String>();
    /* Hooks that run before each target's compile, in order: a protectedLibs refusal names the ones that touch the file */
    priorHooks.clear();
    priorHooks.addAll(globalSpec.before);
    indexProjectTargets(targets);
    progress.targetsTotal = targets.size();
    int position = 0;

    for (Map.Entry<TargetKey, BuildSpec.TargetSpec> entry : targets.entrySet()) {
      TargetKey key = entry.getKey();
      BuildSpec.TargetSpec targetSpec = entry.getValue();
      progress.targetsDone = position++;
      if (progress.cancelRequested || progress.jobEnded) {
        throw new CompilerException(progress.cancelRequested ? "Cancelled by the user: the rest was not built"
            : "The build job was ended after a timeout: the rest was not built");
      }
      progress.target = key.asString();

      /* Skip target if incremental and not in the rebuild set (seed + fathers) */
      if (isIncremental()) {
        if (!rebuildSet.contains(key)) {
          this.skippedCount++;
          if (reporting()) {
            boolean out = leftOut.contains(key);  // before resolveLibrary: a *CURLIB key's hash changes with it
            resolveLibrary(key);
            BuildReport.TargetResult skipped = report.add(key.asString(), BuildReport.SKIPPED);
            if (out) report.leaveOut(skipped);
          }
          if (verbose) logger().info((onlyTargets != null ? "Skipping target not selected: " : "Skipping unchanged target: ") + key.asString() + (diff ? key.getTimestmaps() : ""));
          continue;
        }
      }

      if (blocked.contains(key)) {
        if (verbose) logger().info("Blocked by a failed dependency: " + key.asString());
        if (reporting()) {
          resolveLibrary(key);
          report.add(key.asString(), BuildReport.BLOCKED).error = "Depends on a failed target";
        }
        continue;
      }

      this.builtCount++;
      if (verbose) logger().info("Building: " + key.asString());

      Timestamp targetStart = reporting() && !dryRun ? commandExec.getCurrentTime() : null;
      compileStart = null;
      compileEnd = null;
      compiled = false;
      String stage = "hook";  // where a failure happens: hook (before / after the compile), compile
      int testsBefore = commandExec.getTestRuns().size();
      String command = null;
      boolean existed = false;  // before its compile: the compile marks it there (a plan's too)

      try{

        /* Resolve curlib */
        if(key.isCurLib()){
          if (verbose) logger().info("Resolving curlib");
          key.setLibrary(getCurLIb());
          progress.target = key.asString();
        }

        /* Per target before */
        progress.stage("target before hooks");
        if(!targetSpec.before.isEmpty()){
          if (verbose) logger().info("Executing target before: " + targetSpec.before.size() + " commands found");
          executeHooks(targetSpec.before);
        }
        priorHooks.addAll(targetSpec.before);
        stage = "compile";
        progress.stage("compile");

        key.setRecreate(Boolean.TRUE.equals(targetSpec.recreate));

        /* Files the program can change, resolved like at run time; one in a protected library fails the target */
        checkWrites(key);

        /* Only whether it exists: compile params come from the spec and MC's defaults, never from the
           existing object (that would carry over whatever someone compiled by hand: TGTRLS, TEXT, ...) */
        odes.objectExists(key);
        existed = key.objectExists();

        /* Set global defaults params per target */
        key.putAll(globalSpec.defaults);

        /* Set target specific params */
        key.putAll(targetSpec.params);

        /* CRTSQLRPGI has no BNDDIR: it goes to the RPG compiler through COMPILEOPT */
        String bndDir = targetSpec.params.containsKey(ParamCmd.BNDDIR) ? targetSpec.params.get(ParamCmd.BNDDIR)
            : globalSpec.defaults.get(ParamCmd.BNDDIR);
        if (bndDir != null && key.getCompilationCommand() == CompilationPattern.CompCmd.CRTSQLRPGI) {
          key.put(ParamCmd.COMPILEOPT, compileOptWithBndDir(key.containsKey(ParamCmd.COMPILEOPT) ? key.get(ParamCmd.COMPILEOPT) : "", bndDir));
        }


        /* --no-migrate: a stream file its command does not take is not copied, the command compiles the member */
        if (noMigrate && key.containsStreamFile() && !key.containsKey(ParamCmd.SRCSTMF)) {
          logger().warn("{}: {} takes no stream file and --no-migrate does not copy {} to a member: it compiles {}({}) as it is",
              key.asString(), key.getCompilationCommandName(), key.getStreamFile(), key.containsKey(ParamCmd.SRCFILE) ? key.get(ParamCmd.SRCFILE) : key.getQualifiedSourceFile(),
              key.getSourceName());
        }

        /* Migrate source file */
        if (!noMigrate) {
          try {
            migrator.migrateSource(key);
          } finally {
            String replaced = migrator.takeReplacedMember();
            if (replaced != null) replacedMembers.put(key, replaced);
          }
        }

        /* EXPORT(*ALL) takes no binder source: SRCFILE / SRCMBR would only be noise (or a wrong library) */
        if (key.getCompilationCommand() == CompilationPattern.CompCmd.CRTSRVPGM && key.get(ParamCmd.EXPORT).contains("ALL")
            && !key.containsStreamFile()) {
          key.removeSourceFile().removeMember();
        }

        /* Execute compilation command */
        if (reporting()) command = CommandStringParser.toPasteableCommand(key);
        if (reporting() && !dryRun) compileStart = commandExec.getCurrentTime();
        try {
          commandExec.executeCommand(key);
        } finally {
          if (!dryRun) {
            if (key.getCompilationCommand() == CompilationPattern.CompCmd.RUNSQLSTM) {
              invalidateBuildState();
            } else if (key.isFile() || key.isBndDir()) {
              fileLibrary.clear();
            }
          }
        }
        if (!dryRun) {
          compiled = true;
          if (reporting() && (!targetSpec.success.isEmpty() || !targetSpec.after.isEmpty())) {
            compileEnd = commandExec.getCurrentTime();
          }
        }
        stage = "hook";
        progress.stage("target after hooks");

        /* Per target success */
        if(!targetSpec.success.isEmpty()){
          if (verbose) logger().info("Executing target success: " + targetSpec.success.size() + " commands found");
          executeHooks(targetSpec.success);
        } 

        /* Per target after */
        if(!targetSpec.after.isEmpty()){
          if (verbose) logger().info("Executing target after: " + targetSpec.after.size() + " commands found");
          executeHooks(targetSpec.after);
        } 

        priorHooks.addAll(targetSpec.success);
        priorHooks.addAll(targetSpec.after);
        if (reporting()) reportTarget(key, existed, dryRun ? BuildReport.PLANNED : BuildReport.BUILT, command, null, targetStart);
        if (reporting()) assignTests(key, testsBefore);

      } catch (CompilerException e){
        compilationError = true;
        if (verbose) logger().error("Target compilation failed: " + key.asString());
        if (reporting()) {
          /* Compiled, then a hook failed (tests among them): say which, apart from compile errors */
          String failedAt = String.valueOf(e.getMessage()).startsWith(PROTECTED_REFUSAL) ? "protectedLibs"
              : String.valueOf(e.getMessage()).startsWith(Migrator.MEMBER_REFUSAL) ? "replaceMember" : stage;
          boolean testsFailed = assignTests(key, testsBefore);
          if ("hook".equals(failedAt) && testsFailed) failedAt = "tests";
          if (commandExec.timedOut()) failedAt = "timeout";
          if (progress.cancelRequested) failedAt = "cancelled";
          String error = "hook".equals(failedAt) || "tests".equals(failedAt) || "timeout".equals(failedAt)
              || "cancelled".equals(failedAt) ? CommandFailure.withListing(connection, describe(e), e) : e.getMessage();
          if ("tests".equals(failedAt)) error = (compiled ? "Compiled; the" : "The") + " tests failed (see tests). " + error;
          reportTarget(key, existed, BuildReport.FAILED, command, error, targetStart);
          BuildReport.TargetResult result = report.targets.get(report.targets.size() - 1);
          result.failedAt = failedAt;
          String why = "compile".equals(failedAt) ? result.compileError() : null;
          if (why != null) result.error = why;  // what failed, not "Target compilation failed"
          if ("hook".equals(failedAt) || "tests".equals(failedAt)) result.failedCommand = failedCommand(e);
        }

        /* After a cancel or an ENDJOB nothing more runs: no failure hooks, no other targets */
        if (progress.cancelRequested || progress.jobEnded) throw e;

        /* Per target failure */
        if(!targetSpec.failure.isEmpty()){
          if (verbose) logger().error("Executing target failure: " + targetSpec.failure.size() + " commands found");
          executeHooks(targetSpec.failure);
          if (reporting()) assignTests(key, testsBefore);  // a test run in a failure hook is this target's too
        } 

        if (!keepGoing) throw e; // Raise
        failedTargets.add(key.asString());
        blocked.addAll(DiffPlanner.expand(globalSpec, Collections.singleton(key)));

      } catch (Exception e){
        compilationError = true;
        if (verbose) logger().error("Unhandled exception in Target: " + key.asString());
        if (reporting()) {
          assignTests(key, testsBefore);
          reportTarget(key, existed, BuildReport.FAILED, command, e.toString(), targetStart);
          report.targets.get(report.targets.size() - 1).failedAt = progress.cancelRequested ? "cancelled" : stage;
        }
        if (progress.cancelRequested || progress.jobEnded) throw e;

        if (!keepGoing) throw e; // Raise
        failedTargets.add(key.asString());
        blocked.addAll(DiffPlanner.expand(globalSpec, Collections.singleton(key)));

      } finally {
        //TODO: Do something cool here.
      }
    }


    progress.targetsDone = targets.size();

    /* Keep-going ran every buildable target; the build still fails (global failure hooks, exit 1) */
    if (!failedTargets.isEmpty()) {
      throw new CompilerException(failedTargets.size() + " target(s) failed: " + String.join(", ", failedTargets));
    }
  }

  /* COMPILEOPT for CRTSQLRPGI with BNDDIR(...) added (unless it has one); unqualified directories are *LIBL.
     The stored value is quoted for QCMDEXC (''TGTCCSID(*JOB)''): the quotes are taken off first. */
  static String compileOptWithBndDir(String compileOpt, String bndDir) {
    String opt = compileOpt == null ? "" : Utilities.unquotedText(compileOpt);
    if (opt.toUpperCase().contains("BNDDIR(")) return opt;
    StringBuilder dirs = new StringBuilder();
    for (String dir : bndDir.trim().split("\\s+")) {
      if (dirs.length() > 0) dirs.append(' ');
      dirs.append(dir.contains("/") || dir.startsWith("*") ? dir : "*LIBL/" + dir);
    }
    return (opt + " BNDDIR(" + dirs + ")").trim();
  }

  private static final String PROTECTED_REFUSAL = "Writes to a protected library";

  /* The current target's compile command ran between these (null: it did not start / did not end) */
  private Timestamp compileStart;
  private Timestamp compileEnd;
  private boolean compiled;
  private String cachedCurLib;
  private final Map<String, TargetKey> projectFiles = new java.util.HashMap<String, TargetKey>();
  private final Map<String, TargetKey> projectBndDirs = new java.util.HashMap<String, TargetKey>();
  private Set<String> protectedLibsUpper = Collections.emptySet();

  private void invalidateBuildState() {
    cachedCurLib = null;
    fileLibrary.clear();
  }

  private void executeHooks(List<CommandObject> hooks) throws Exception {
    try {
      commandExec.executeCommand(hooks);
    } finally {
      invalidateBuildState();
    }
  }

  private void indexProjectTargets(LinkedHashMap<TargetKey, BuildSpec.TargetSpec> targets) {
    projectFiles.clear();
    projectBndDirs.clear();
    for (TargetKey target : targets.keySet()) {
      String upper = target.getObjectName().toUpperCase(java.util.Locale.ROOT);
      if (target.isFile()) projectFiles.putIfAbsent(upper, target);
      if (target.isBndDir()) projectBndDirs.putIfAbsent(upper, target);
    }
    if (globalSpec.protectedLibs == null || globalSpec.protectedLibs.isEmpty()) {
      protectedLibsUpper = Collections.emptySet();
    } else {
      Set<String> set = new HashSet<String>(globalSpec.protectedLibs.size() * 2);
      for (String p : globalSpec.protectedLibs) {
        if (p != null) set.add(p.trim().toUpperCase(java.util.Locale.ROOT));
      }
      protectedLibsUpper = set;
    }
  }
  /* Hooks run so far, this target's before hooks included */
  private final List<CommandObject> priorHooks = new ArrayList<CommandObject>();
  private final Set<BuildReport.TestRun> testsReported = java.util.Collections.newSetFromMap(
      new java.util.IdentityHashMap<BuildReport.TestRun, Boolean>());

  /* RPGUnit runs of this target's hooks into the report; true when one of them failed */
  private boolean assignTests(TargetKey key, int from) {
    boolean failed = false;
    List<BuildReport.TestRun> runs = commandExec.getTestRuns();
    for (int i = from; i < runs.size(); i++) {
      BuildReport.TestRun run = runs.get(i);
      if (!testsReported.add(run)) continue;
      run.target = key.asString();
      if (report.tests == null) report.tests = new ArrayList<BuildReport.TestRun>();
      report.tests.add(run);
      failed |= !"passed".equals(run.outcome);
    }
    return failed;
  }

  private final Map<TargetKey, List<String>> targetWrites = new java.util.HashMap<TargetKey, List<String>>();
  private final Map<String, String> fileLibrary = new java.util.HashMap<String, String>();  // FILE -> library on the library list

  private final Map<TargetKey, List<String>> targetBndDirs = new java.util.HashMap<TargetKey, List<String>>();
  private final Map<TargetKey, String> replacedMembers = new java.util.HashMap<TargetKey, String>();  // someone else's source member, copied over
  private static final class WritePatterns {
    static final java.util.regex.Pattern BNDDIR_KEYWORD =
        java.util.regex.Pattern.compile("\\bBNDDIR\\s*\\(([^)]*)\\)", java.util.regex.Pattern.CASE_INSENSITIVE);
    static final java.util.regex.Pattern SINGLE_QUOTED =
        java.util.regex.Pattern.compile("'([^']+)'");
    static final Set<String> WRITE_CHECKED = new HashSet<String>(
        Arrays.asList("RPGLE", "SQLRPGLE", "RPG", "SQLRPG", "CBLLE", "SQLCBLLE"));
  }

  /* RPG / COBOL sources: report the files they can change; fail when one resolves into a protectedLibs library */
  private void checkWrites(TargetKey key) throws Exception {
    if (!key.containsStreamFile()) return;
    String stmf = key.getStreamFile();
    String ext = stmf.substring(stmf.lastIndexOf('.') + 1).toUpperCase(java.util.Locale.ROOT);
    if (!WritePatterns.WRITE_CHECKED.contains(ext)) return;
    java.io.File source = new java.io.File(stmf);
    if (!source.isAbsolute()) {
      java.io.File local = new java.io.File(globalSpec.getBaseDirectory() != null ? globalSpec.getBaseDirectory() : ".", stmf);
      source = local.isFile() || compileBaseDir == null ? local : new java.io.File(compileBaseDir, stmf);
    }
    if (!source.isFile()) return;

    List<String> sourceLines = java.nio.file.Files.readAllLines(source.toPath(), java.nio.charset.StandardCharsets.UTF_8);
    List<String> writes = new ArrayList<String>();
    List<String> forbidden = new ArrayList<String>();
    for (Map.Entry<String, java.util.TreeSet<String>> file : FileWrites.parse(sourceLines).entrySet()) {
      String name = file.getKey();
      int slash = name.indexOf('/');
      String library = slash >= 0 ? name.substring(0, slash) : libraryOf(name);
      String object = slash >= 0 ? name.substring(slash + 1) : name;
      String line = object + " " + String.join("/", file.getValue()) + " -> " + (library != null ? library : "(not found on the library list)");
      if (library != null && protectedLibsUpper.contains(library.trim().toUpperCase(java.util.Locale.ROOT))) {
        /* A hook that copies the file into the development library runs before the compile: a plan, which runs no
           hook, cannot tell where it will resolve; the build checks again once the hooks ran */
        List<String> naming = hooksNaming(slash >= 0 ? null : object);
        if (dryRun && !naming.isEmpty()) {
          line += " now; a hook before it names the file (" + String.join("; ", naming) + "): checked again after the "
              + "hooks when the build runs";
        } else {
          forbidden.add(naming.isEmpty() ? line : line + " even after the hook that names it ran (" + String.join("; ", naming)
              + "): the copy must be in a library before " + library + " in the library list");
        }
      }
      writes.add(line);
    }
    if (!writes.isEmpty()) targetWrites.put(key, writes);

    /* Binding directories it binds with (ctl-opt / H-spec bnddir, the BNDDIR param) and where each resolves */
    java.util.LinkedHashSet<String> dirs = new java.util.LinkedHashSet<String>();
    boolean hasBndDirKeyword = false;
    for (String srcLine : sourceLines) {
      if (Utilities.containsIgnoreCase(srcLine, "bnddir")) {
        hasBndDirKeyword = true;
        break;
      }
    }
    if (hasBndDirKeyword) {
      java.util.regex.Matcher block = WritePatterns.BNDDIR_KEYWORD.matcher(String.join("\n", sourceLines));
      while (block.find()) {
        java.util.regex.Matcher name = WritePatterns.SINGLE_QUOTED.matcher(block.group(1));
        while (name.find()) dirs.add(name.group(1).trim().toUpperCase(java.util.Locale.ROOT));
      }
    }
    String param = globalSpec.targets.get(key) != null ? globalSpec.targets.get(key).params.get(ParamCmd.BNDDIR) : null;
    if (param == null) param = globalSpec.defaults.get(ParamCmd.BNDDIR);
    if (param != null) for (String d : Utilities.WHITESPACE.split(param.trim())) if (!d.startsWith("*")) dirs.add(d.toUpperCase());
    List<String> resolved = new ArrayList<String>();
    for (String dir : dirs) {
      String lib = dir.contains("/") && !dir.startsWith("*") ? dir.substring(0, dir.indexOf('/')) : null;
      String name = dir.substring(dir.indexOf('/') + 1);
      if (lib == null || lib.startsWith("*")) lib = libraryOf(name, "*BNDDIR");
      resolved.add(name + " -> " + (lib != null ? lib : "(not found on the library list)"));
    }
    if (!resolved.isEmpty()) targetBndDirs.put(key, resolved);
    if (!forbidden.isEmpty()) {
      throw new CompilerException(PROTECTED_REFUSAL + " (protectedLibs " + globalSpec.protectedLibs + "): "
          + String.join("; ", forbidden) + ". Point those files at a development library (library list, EXTFILE, "
          + "qualified SQL names) before building.");
    }
  }

  /* The hooks run before this compile whose command names the file (CRTDUPOBJ, CPYF, CREATE TABLE ... LIKE ...) */
  private List<String> hooksNaming(String file) {
    List<String> naming = new ArrayList<String>();
    if (file == null) return naming;  // qualified in the source: no hook changes where it resolves
    java.util.regex.Pattern word = java.util.regex.Pattern.compile("(?<![A-Z0-9$#@_])" + java.util.regex.Pattern.quote(file.toUpperCase())
        + "(?![A-Z0-9$#@_])");
    for (CommandObject hook : priorHooks) {
      String text = CommandStringParser.toPasteable(hook.getCommandStringWithoutSummary());
      if (word.matcher(text.toUpperCase()).find() && !naming.contains(text)) naming.add(text);
    }
    return naming;
  }

  private String libraryOf(String file) {
    return libraryOf(file, "*FILE");
  }

  /* Where NAME (of a type) resolves: a project target (its library), else the first library-list library holding it */
  private String libraryOf(String file, String type) {
    String cacheKey = type.equals("*FILE") ? file : file + " " + type;
    if (fileLibrary.containsKey(cacheKey)) return fileLibrary.get(cacheKey);
    String library = null;
    TargetKey projectTarget = (type.equals("*FILE") ? projectFiles : projectBndDirs)
        .get(file.toUpperCase(java.util.Locale.ROOT));
    if (projectTarget != null) {
      try {
        library = projectTarget.isCurLib() ? getCurLIb() : projectTarget.getLibrary();
      } catch (Exception ignored) { /* falls back to the library list */ }
    }
    if (library == null) {
      try (java.sql.PreparedStatement stmt = connection.prepareStatement(
          "SELECT TRIM(O.OBJLIB), COALESCE(L.ORDINAL_POSITION, 99999) FROM TABLE(QSYS2.OBJECT_STATISTICS('*LIBL', '" + type + "', OBJECT_NAME => ?)) O " +
          "LEFT JOIN QSYS2.LIBRARY_LIST_INFO L ON L.SYSTEM_SCHEMA_NAME = O.OBJLIB")) {
        stmt.setString(1, file);
        int best = Integer.MAX_VALUE;
        try (ResultSet rs = stmt.executeQuery()) {
          while (rs.next()) {
            if (rs.getInt(2) < best) {
              best = rs.getInt(2);
              library = rs.getString(1);
            }
          }
        }
      } catch (SQLException e) {
        logger().info("Could not resolve file {}: {}", file, e.getMessage());
      }
    }
    fileLibrary.put(cacheKey, library);
    return library;
  }

  /* The command that failed, from the exception chain, as it can be pasted back; null when none is named */
  static String failedCommand(Throwable e) {
    for (Throwable t = e; t != null; t = t.getCause()) {
      if (!(t instanceof CompilerException)) continue;
      String command = ((CompilerException) t).getFailedCommand();
      if (command != null) return CommandStringParser.toPasteable(command);
    }
    return null;
  }

  /* A failure outside the targets (a global hook): the command and its own escape / diagnostic messages */
  static String describe(CompilerException e) {
    String command = null;
    String joblog = null;
    for (Throwable t = e; t != null; t = t.getCause()) {
      if (!(t instanceof CompilerException)) continue;
      CompilerException c = (CompilerException) t;
      if (command == null && c.getFailedCommand() != null) command = c.getFailedCommand();
      if (joblog == null && c.getExtraContext() != null) joblog = c.getExtraContext();
    }
    /* Why it stopped, when MC stopped it (timeout, cancel) */
    String stopped = null;
    for (Throwable t = e; t != null && stopped == null; t = t.getCause()) {
      String why = t instanceof CompilerException ? t.getMessage() : null;
      if (why != null && (why.startsWith("Timed out") || why.startsWith("Cancelled") || why.startsWith("The build"))) stopped = why;
    }
    if (command == null && stopped != null) return stopped;
    StringBuilder text = new StringBuilder(command != null ? "Hook failed: " + CommandStringParser.toPasteable(command) : e.getMessage());
    if (stopped != null) text.append(" | ").append(stopped);
    if (joblog != null) {
      for (String line : joblog.split("\\R")) {
        String[] cols = line.split("\\|");
        if (cols.length < 4) continue;
        String id = cols[1].trim();
        int severity;
        try { severity = Integer.parseInt(cols[2].trim()); } catch (NumberFormatException notARow) { continue; }
        if (severity >= 20 && !id.isEmpty()) text.append(" | ").append(id).append(' ').append(cols[3].trim());
      }
    }
    return text.toString();
  }

  /* Adds the target to the report with its joblog and, when compiled, its EVFEVENT errors */
  private void reportTarget(TargetKey key, boolean existed, String status, String command, String error, Timestamp since) {
    BuildReport.TargetResult result = report.add(key.asString(), status);
    result.command = command;
    result.error = error;
    result.writes = targetWrites.get(key);
    result.bindingDirectories = targetBndDirs.get(key);
    result.existed = existed;
    result.compiled = !dryRun && compiled;  // also when a hook after it failed
    if (existed && key.isRecreate() && key.getObjectTypeEnum() == CompilationPattern.ObjectType.BNDDIR) {
      result.warning = (dryRun ? "Would delete" : "Deleted") + " the existing *BNDDIR and create it again (recreate: true): "
          + "only the spec's entries remain";
    }
    if (existed && CommandExecutor.RECREATED.contains(key.getObjectTypeEnum())) {
      result.warning = (dryRun ? "Would delete" : "Deleted") + " the existing *" + key.getObjectTypeEnum().name()
          + " and create it again" + (key.getObjectTypeEnum() == CompilationPattern.ObjectType.PF ? ": its data is lost" : "");
    }
    String replaced = replacedMembers.get(key);
    if (replaced != null) result.warning = result.warning == null ? replaced : result.warning + "; " + replaced;
    if (dryRun || since == null) return;

    try {
      /* The compile's messages are the target's joblog; the hooks' (a test run's runtime messages) are kept apart */
      List<BuildReport.JoblogMessage> hooks = new ArrayList<BuildReport.JoblogMessage>();
      if (compileStart != null) {
        result.joblog = new ArrayList<BuildReport.JoblogMessage>();
        commandExec.collectTargetJoblog(since, compileStart, compileEnd, result.joblog, hooks);
      } else {
        hooks.addAll(commandExec.getJoblogMessages(since));
      }
      result.hookJoblog = hooks.isEmpty() ? null : hooks;
      if (command != null && writesEventFile(key)) {
        if (key.getCompilationCommand() == CompilationPattern.CompCmd.RUNSQLSTM) {
          /* The listing also carries warnings (e.g. SQL7905 not journaled): read it only on failure */
          if (!BuildReport.FAILED.equals(status)) return;
          String stmf = key.containsStreamFile() ? key.getStreamFile() : null;
          String spool = stmf != null ? CommandFailure.spoolName(stmf) : key.getObjectName();
          result.errors = EventFile.readListing(connection, spool, "SQL", compileStart != null ? compileStart : since, compileEnd,
              true, stmf);
        } else {
          result.errors = EventFile.read(connection, key.getLibrary(), key.getObjectName(), since, compileBaseDir);
        }
        result.splitMessages();
      }
    } catch (Exception e) {
      logger().info("Could not collect report details for {}: {}", key.asString(), e.getMessage());
    }
  }

  /*
   * Modules and service programs this build creates are referred to in their own library (*CURLIB for
   * curlib targets), not *LIBL: a same-named object earlier in the library list must not be bound instead.
   * Covers MODULE / BNDSRVPGM params and ADDBNDDIRE OBJ in hooks; external objects keep *LIBL.
   * ADDBNDDIRE OBJ and CRTSRVPGM / CRTPGM BNDSRVPGM do not take *CURLIB (CPD0078, "Value '*CURLIB' for parameter
   * BNDSRVPGM not a valid name"): there it is the current library's name.
   */
  private void qualifyProjectObjects() {
    java.util.Map<String, String> modules = new java.util.HashMap<String, String>();
    java.util.Map<String, String> entries = new java.util.HashMap<String, String>();
    java.util.Map<String, String> bnddirs = new java.util.HashMap<String, String>();
    String curlib = null;
    for (TargetKey key : globalSpec.targets.keySet()) {
      String lib = key.isCurLib() ? ValCmd.CURLIB.toString() : key.getLibrary();
      if (key.isModule()) modules.put(key.getObjectName().toUpperCase(), lib);
      if (key.isBndDir()) bnddirs.put(key.getObjectName().toUpperCase(), lib);
      if (key.isServiceProgram()) {
        if (key.isCurLib() && curlib == null) curlib = buildCurLib();
        entries.put(key.getObjectName().toUpperCase(), key.isCurLib() ? curlib : lib);
      }
    }
    for (BuildSpec.TargetSpec spec : globalSpec.targets.values()) {
      if (spec == null) continue;
      qualify(spec.params, ParamCmd.MODULE, modules);
      qualify(spec.params, ParamCmd.BNDSRVPGM, entries);
      qualify(spec.params, ParamCmd.BNDDIR, bnddirs);
      for (List<CommandObject> hooks : Arrays.asList(spec.before, spec.after, spec.success, spec.failure)) qualifyHooks(hooks, entries);
    }
    for (List<CommandObject> hooks : Arrays.asList(globalSpec.before, globalSpec.after, globalSpec.success, globalSpec.failure)) {
      qualifyHooks(hooks, entries);
    }
  }

  /* What *CURLIB will be once the job's hooks ran: the last CURLIB a CHGCURLIB / CHGLIBL among them sets, else the job's own */
  private String buildCurLib() {
    String lib = null;
    for (CommandObject hook : beforeHooks()) {
      String value = BuildSpec.curlibSet(hook);  // a Cmd: CHGCURLIB's too
      if (value != null) lib = value;
    }
    if (lib != null && !lib.startsWith("*")) return lib.toUpperCase();
    try {
      return getCurLIb();
    } catch (Exception e) {
      return ValCmd.LIBL.toString();  // no current library: *LIBL still finds it
    }
  }

  private static void qualify(Map<ParamCmd, String> params, ParamCmd param, Map<String, String> libs) {
    if (params == null || params.get(param) == null) return;
    params.put(param, qualifyNames(params.get(param), libs));
  }

  private static void qualifyHooks(List<CommandObject> hooks, Map<String, String> srvpgms) {
    if (hooks == null) return;
    for (CommandObject hook : hooks) {
      if (hook.getSystemCommand() == SysCmd.ADDBNDDIRE && hook.containsKey(ParamCmd.OBJ)) {
        hook.put(ParamCmd.OBJ, qualifyNames(hook.get(ParamCmd.OBJ), srvpgms));
      }
    }
  }

  /* "A *LIBL/B LIB/C (*LIBL/D *SRVPGM)" -> project names get their library, others are left as they are */
  static String qualifyNames(String value, Map<String, String> libs) {
    if (libs.isEmpty()) return value;
    StringBuilder out = new StringBuilder(value.length() + 16);
    for (String token : Utilities.WHITESPACE.split(value.trim())) {
      /* a binding entry's name: (NAME *SRVPGM ...) -> NAME, its parentheses put back around it */
      String open = token.startsWith("(") ? "(" : "";
      String close = token.endsWith(")") ? ")" : "";
      String core = token.substring(open.length(), Math.max(open.length(), token.length() - close.length()));
      String name = core.startsWith("*LIBL/") ? core.substring(6) : core;
      if (name.indexOf('/') < 0) {
        String lib = libs.get(name.toUpperCase(java.util.Locale.ROOT));
        if (lib != null) token = open + lib + "/" + name + close;
      }
      if (out.length() > 0) out.append(' ');
      out.append(token);
    }
    return out.toString();
  }

  /* Report entries of targets that were not built use the same library naming as the built ones */
  private void resolveLibrary(TargetKey key) {
    try {
      if (key.isCurLib()) key.setLibrary(getCurLIb());
    } catch (Exception ignored) {}
  }

  /* Commands that report compile errors (EVFEVENT, or RUNSQLSTM's listing); CRTBNDDIR, CRTDTAARA, ... do not */
  private static boolean writesEventFile(TargetKey key) {
    return key.getCompilationCommand().writesEventFile;
  }

  /*
   * MCP mode: stderr shows as warnings in VS Code, so keep it to warnings and errors unless -v,
   * except the commands MC runs (compiles included), one copy-pasteable line each
   */
  static void quietLogs(boolean verbose) {
    if (verbose) return;
    McLogging.setLevel(org.slf4j.Logger.ROOT_LOGGER_NAME, org.slf4j.event.Level.WARN);
    McLogging.setLevel("com.github.kraudy.compiler", org.slf4j.event.Level.WARN);
    McLogging.setLevel(CommandExecutor.class, org.slf4j.event.Level.INFO);
    /* SSH start-up stages, upload progress and stalls: the first thing to read when the server hangs */
    McLogging.setLevel(SshMcpProxy.class, org.slf4j.event.Level.INFO);
    McLogging.setLevel(SshTarget.class, org.slf4j.event.Level.INFO);
  }

  /*
   * CHGCURDIR hooks that name the folder from (or one under it) name the same place under to: a spec scanned or
   * written on the PC runs on a copy elsewhere (the --push folder, the --remote copy on the IBM i)
   */
  static void moveCurDir(BuildSpec spec, String from, String to) {
    List<List<CommandObject>> lists = new ArrayList<List<CommandObject>>();
    lists.add(spec.before);
    lists.add(spec.after);
    lists.add(spec.success);
    lists.add(spec.failure);
    for (BuildSpec.TargetSpec target : spec.targets.values()) {
      lists.add(target.before);
      lists.add(target.after);
      lists.add(target.success);
      lists.add(target.failure);
    }
    List<String> root = segments(from);
    boolean windows = from.matches("^[A-Za-z]:.*");  // a drive letter: the folder was written on a Windows PC
    for (List<CommandObject> hooks : lists) {
      for (CommandObject hook : hooks) {
        if (hook.getSystemCommand() != SysCmd.CHGCURDIR || hook.get(ParamCmd.DIR) == null) continue;
        List<String> dir = segments(Utilities.textOf(hook.get(ParamCmd.DIR)));
        if (dir.size() < root.size()) continue;
        boolean inside = true;
        for (int i = 0; i < root.size() && inside; i++) inside = windows ? root.get(i).equalsIgnoreCase(dir.get(i)) : root.get(i).equals(dir.get(i));
        if (!inside) continue;
        StringBuilder moved = new StringBuilder(to.endsWith("/") ? to.substring(0, to.length() - 1) : to);
        for (String below : dir.subList(root.size(), dir.size())) moved.append('/').append(below);
        hook.put(ParamCmd.DIR, moved.toString());
      }
    }
  }

  /* The parts of a path with / or \\, without "." and with ".." applied; a relative path is taken from the current folder */
  private static List<String> segments(String path) {
    String full = path;
    boolean rooted = path.startsWith("/") || path.startsWith("\\") || path.matches("^[A-Za-z]:.*");
    if (!rooted) full = new java.io.File(path).getAbsolutePath();
    List<String> parts = new ArrayList<String>();
    for (String part : full.split("[/\\\\]")) {
      if (part.isEmpty() || part.equals(".")) continue;
      if (part.equals("..")) {
        if (!parts.isEmpty()) parts.remove(parts.size() - 1);
      } else {
        parts.add(part);
      }
    }
    return parts;
  }

  /* The spec's warnings, and "two sources build X" only for the objects this build compiled (or tried to), once each */
  static List<String> reportWarnings(BuildSpec spec, List<BuildReport.TargetResult> targets) {
    List<String> warnings = new ArrayList<String>(spec.warnings);
    for (BuildReport.TargetResult result : targets) {
      if (!BuildReport.TOUCHED.contains(result.status)) continue;
      String object = BuildSpec.objectOf(result.target);
      List<String> files = spec.duplicateSources.get(object);
      String warning = files != null ? BuildSpec.duplicateWarning(object, files) : null;
      if (warning != null && !warnings.contains(warning)) warnings.add(warning);
    }
    return warnings;
  }

  /* Targets never reached are listed as not built, then the report is written (--json) */
  private void finishReport() {
    if (compilationError) report.success = false;
    List<String> warnings = reportWarnings(globalSpec, report.targets);
    if (!warnings.isEmpty()) report.warnings = warnings;
    /* a service program's new exports: callers outside this build still bound to its old signature */
    if (!dryRun && connection != null) {
      List<BuildReport.SignatureChange> changes = SignatureCheck.check(connection, report.targets);
      for (BuildReport.SignatureChange change : changes) {
        logger().warn("{}: {} {}", change.serviceProgram, change.note, change.rebind.isEmpty() ? "" : String.join("; ", change.rebind));
      }
      if (!changes.isEmpty()) report.signatureChanges = changes;
    }
    report.spec = specFingerprint();
    if (commandExec != null && !commandExec.getHooksRun().isEmpty()) report.hooks = new ArrayList<String>(commandExec.getHooksRun());
    if (commandExec != null && !commandExec.getTimeouts().isEmpty()) report.timeouts = new ArrayList<BuildReport.Timeout>(commandExec.getTimeouts());
    if (progress != null && progress.cancelRequested) report.cancelled = progress.cancelSteps != null ? progress.cancelSteps : "requested";
    /* Test runs of the global hooks */
    if (commandExec != null) {
      for (BuildReport.TestRun run : commandExec.getTestRuns()) {
        if (!testsReported.add(run)) continue;
        if (report.tests == null) report.tests = new ArrayList<BuildReport.TestRun>();
        report.tests.add(run);
      }
    }
    report.dryRun = dryRun;

    Set<String> reported = new HashSet<String>();
    for (BuildReport.TargetResult result : report.targets) reported.add(result.target);
    for (TargetKey key : globalSpec.targets.keySet()) {
      if (reported.contains(key.asString())) continue;
      resolveLibrary(key);
      report.add(key.asString(), BuildReport.NOT_BUILT);
    }
    for (TargetKey key : globalSpec.targets.keySet()) {
      for (String object : key.getExternals()) {
        report.external.computeIfAbsent(object, k -> new ArrayList<String>()).add(key.asString());
      }
    }

    if (jsonReport == null) return;
    try {
      report.writeToFile(jsonReport);
      logger().info("Build report: {}", jsonReport);
    } catch (Exception e) {
      logger().error("Could not write build report " + jsonReport, e);
    }
  }

  public boolean foundCompilationError(){
    return this.compilationError;
  }

  public int getBuiltCount() {
    return this.builtCount;
  }

  public int getSkippedCount() {
    return this.skippedCount;
  }

  public BuildSpec getGlobalSpec(){
    return this.globalSpec;
  }

  private void clenBuiltObjects(){
    List<TargetKey> objectsToDelete = globalSpec.getTargetsList();

    // Delete compiled objects in reverse creation order (dependents first)
    for (int i = objectsToDelete.size() - 1; i >= 0; i--) {
      TargetKey key = objectsToDelete.get(i);
      /* If object does not exists, omit */
      if (!key.objectExists()) continue;
      try {
        commandExec.deleteObject(key);
      } catch (Exception ignored) {} // This prevents breaking the loop
    }
  }

  /*
   * deployedOnly: the dependents (not the seeds) whose object is not in its library are left out, one existence check
   * each; a *CURLIB target is looked for in this build's current library. Types whose presence cannot be told (SQL
   * objects) stay in. When the library cannot be checked, everything builds and the report says so.
   */
  private void leaveOutUndeployed() {
    Set<TargetKey> missing;
    try {
      /* Where *CURLIB targets go, also in a plan, whose hooks did not run (asked only when one is there) */
      String curlib = rebuildSet.stream().anyMatch(TargetKey::isCurLib) ? buildCurLib() : null;
      missing = DiffPlanner.undeployed(globalSpec, rebuildSet, seeds,
          key -> odes.inLibrary(key, key.isCurLib() ? curlib : key.getLibrary()));
    } catch (SQLException e) {
      logger().warn("deployedOnly: the library could not be checked ({}): building every dependent", e.getMessage());
      if (reporting()) report.deployedOnly = BuildReport.DEPLOYED_ONLY_IGNORED;
      return;
    }
    rebuildSet.removeAll(missing);
    leftOut = missing;
    if (verbose) logger().info("deployedOnly: {} dependent(s) not in the library left out", missing.size());
  }

  private void collectDiffRebuildSet() throws SQLException {
    seeds = new HashSet<TargetKey>();
    sourceDes.beginEditCache();
    try {
      for (TargetKey key : globalSpec.targets.keySet()) {
        sourceDes.getObjectTimestamps(key);
        if (key.needsRebuild()) {
          seeds.add(key);
          if (verbose) logger().info("Diff seed: " + key.asString() + key.getTimestmaps());
        }
      }
    } finally {
      sourceDes.endEditCache();
    }
    rebuildSet = DiffPlanner.expand(globalSpec, seeds);
    if (verbose) {
      logger().info("Diff rebuild set: " + rebuildSet.size() + " of " + globalSpec.targets.size());
    }
  }

  /* Seeds: targets whose source stream file or any attached /copy|/include changed since the git ref */
  private void collectSinceRebuildSet() {
    Set<String> changed = changedFiles != null
        ? changedFiles
        : GitChanges.changedFiles(globalSpec.getBaseDirectory(), since);
    seeds = new HashSet<TargetKey>();
    /* The spec itself changed: targets that exist only there (binding directories, data areas, ...) are rebuilt */
    boolean specChanged = false;
    for (String file : changed) {
      String name = new java.io.File(file).getName();
      specChanged |= SPEC_FILES.contains(name) || name.endsWith(".yaml") || name.endsWith(".yml");
    }
    Map<String, String> canonicalCache = new java.util.HashMap<String, String>();
    for (TargetKey key : globalSpec.targets.keySet()) {
      if (specChanged && !key.containsStreamFile()) {
        seeds.add(key);
        continue;
      }
      if (sourceChanged(key, changed, canonicalCache)) {
        seeds.add(key);
        if (verbose) logger().info("Since seed: " + key.asString());
      }
    }
    rebuildSet = DiffPlanner.expand(globalSpec, seeds);
    logger().info("{}: {} changed files, rebuilding {} of {} targets",
        since != null ? "Since " + since : "Changed files", changed.size(), rebuildSet.size(), globalSpec.targets.size());
  }

  static final List<String> SPEC_FILES = Arrays.asList("build.yaml", "mc-base.yaml", "Rules.mk", "Rules.mk.json");

  /* "build.yaml 3f2a9c1b04de" for the spec files in the base directory: which spec a report was built from */
  private String specFingerprint() {
    if (globalSpec.getBaseDirectory() == null) return null;
    List<String> parts = new ArrayList<String>();
    for (String name : SPEC_FILES) {
      java.io.File file = new java.io.File(globalSpec.getBaseDirectory(), name);
      if (!file.isFile()) continue;
      try {
        parts.add(name + " " + Utilities.sha256Hex(file).substring(0, 12));
      } catch (Exception ignored) { /* no fingerprint for it */ }
    }
    return parts.isEmpty() ? "scanned sources, no spec file" : String.join(", ", parts);
  }

  private boolean sourceChanged(TargetKey key, Set<String> changed, Map<String, String> canonicalCache) {
    if (key.containsStreamFile()) {
      String source = SourceDescriptor.resolveFullPath(globalSpec.getBaseDirectory(), key.getStreamFile());
      if (changed.contains(cachedCanonical(source, canonicalCache))) return true;
    }
    for (String include : key.getIncludeFiles()) {
      if (changed.contains(cachedCanonical(include, canonicalCache))) return true;
    }
    return false;
  }

  private static String cachedCanonical(String path, Map<String, String> cache) {
    String c = cache.get(path);
    if (c == null) {
      c = GitChanges.canonical(path);
      cache.put(path, c);
    }
    return c;
  }

  private String showLibraryList() throws SQLException{
    StringBuilder sb = new StringBuilder();;
    sb.append("\nLibrary list: \n");
    try(Statement stmt = connection.createStatement();
        ResultSet rsLibList = stmt.executeQuery(
          "SELECT DISTINCT(SCHEMA_NAME) As Libraries FROM QSYS2.LIBRARY_LIST_INFO " + 
          "WHERE TYPE NOT IN ('SYSTEM','PRODUCT') AND SCHEMA_NAME NOT IN ('QGPL', 'GAMES400')"
          
        )){
      while (rsLibList.next()) {
        sb.append(rsLibList.getString("Libraries")).append("\n");
      }
      return sb.toString();

    } catch (SQLException e){
      logger().error("Error retrieving library list");
      throw e;
    }
  }

  private String getCurLIb() throws SQLException{
    if (cachedCurLib != null) return cachedCurLib;
    try(Statement stmt = connection.createStatement();
        ResultSet rsCurLib = stmt.executeQuery(
          "SELECT TRIM(SCHEMA_NAME) As SCHEMA_NAME FROM QSYS2.LIBRARY_LIST_INFO WHERE TYPE = 'CURRENT'" 
        )){
      if (!rsCurLib.next()) {
        throw new CompilerException("Error retrieving current library");
      }
      cachedCurLib = rsCurLib.getString("SCHEMA_NAME");
      return cachedCurLib;


    } catch (SQLException e){
      throw new CompilerException("Error retrieving current library", e);
    }
  }

  /* Shared Tobi / Scan / YAML spec loader used by both --generate-only and full builds */
  private static BuildSpec loadSpec(ArgParser parser, AS400 system, Connection inspectConnection,
      boolean inspectExisting, boolean alwaysWriteOutput) throws Exception {
    BuildSpec spec;
    String scanRootComment = null;
    if (parser.hasTobi()) {
      spec = new TobiConverter(parser.isVerbose()).convert(parser.getTobiRoot(), parser.getLibrary());
      scanRootComment = parser.getTobiRoot();
    } else if (parser.hasScan()) {
      SpecGenerator generator = new SpecGenerator(
          system, inspectExisting ? inspectConnection : null, parser.isDebug(), parser.isVerbose());
      generator.setServiceProgramsFromExports(parser.isSrvpgmFromExports());
      spec = generator.generate(parser.getScanRoot(), parser.getLibrary(), parser.getBaseFile());
      scanRootComment = parser.getScanRoot();
    } else {
      spec = parser.getSpecFromYamlFile();
      if (alwaysWriteOutput || parser.getOutputFile() != null) {
        ObjectDescriptor descriptor = inspectExisting && inspectConnection != null
            ? new ObjectDescriptor(inspectConnection, parser.isDebug(), parser.isVerbose()) : null;
        SpecResolver.resolveAll(spec, descriptor);
      }
    }
    if (alwaysWriteOutput || parser.getOutputFile() != null) {
      SpecWriter.writeToFile(spec, parser.getOutputFile(), scanRootComment);
      logger().info("Generated YAML: {}", parser.getOutputFile());
    }
    return spec;
  }

  public static void main(String... args ){
    System.exit(run(args));
  }

  /* Release tag stamped into the jar by the release workflow; "dev" for local builds */
  public static String version() {
    String version = MasterCompiler.class.getPackage().getImplementationVersion();
    return version != null ? version : "dev";
  }

  /* IBM i connection: the Code for IBM i one (--code4i), else .env / IBMI_* variables (or the local system on IBM i) */
  static AS400 connect(ArgParser parser) throws Exception {
    Code4iConfig code4i = code4i(parser);
    if (code4i != null) return code4i.connect();
    if (IBMiDotEnv.isIBMi()) return IBMiDotEnv.getNewSystemConnection(true);
    /* A password from --password-stdin, IBMI_PASSWORD_FILE, --password-command, SSH_ASKPASS or the terminal: IBMiDotEnv only knows IBMI_PASSWORD */
    io.github.cdimascio.dotenv.Dotenv env = IBMiDotEnv.getDotEnv();
    requireHostAndUser(env);
    String password = dotenvPassword(env);
    if (password.isEmpty() || (Passwords.provided() == null && !env.get("IBMI_PASSWORD", "").isEmpty())) {
      return IBMiDotEnv.getNewSystemConnection(true);
    }
    AS400 system = new AS400(env.get("IBMI_HOSTNAME", ""), env.get("IBMI_USERNAME", ""), password.toCharArray());
    system.setGuiAvailable(false);
    return system;
  }

  /* The command line's AS400 object, its services (command, files) counted as they connect */
  private static AS400 counted(AS400 system, HostConnections connections) {
    system.addConnectionListener(connections.listener());
    return system;
  }

  /* The command line's build job */
  private static Connection buildConnection(AS400 system, HostConnections connections) throws Exception {
    return connections.open(HostConnections.Purpose.BUILD, "the build job", () -> new AS400JDBCDataSource(system).getConnection());
  }

  /* --password-stdin / IBMI_PASSWORD_FILE / the password command, else IBMI_PASSWORD of the environment or .env, else SSH_ASKPASS or the terminal */
  private static String dotenvPassword(io.github.cdimascio.dotenv.Dotenv env) {
    String provided = Passwords.provided();
    if (provided != null) return provided;
    String fromEnv = env.get("IBMI_PASSWORD", "");
    if (!fromEnv.isEmpty()) return fromEnv;
    String typed = Passwords.interactive(env.get("IBMI_USERNAME", "") + "@" + env.get("IBMI_HOSTNAME", ""));
    return typed != null ? typed : "";
  }

  /* Who signs on over SSH: skips password lookup when an explicit SSH key (--ssh-key / IBMI_SSH_KEY) is configured */
  static SignOnGuard.Target sshSignOnTarget(ArgParser parser, java.io.File project, Code4iConfig code4i, SshTarget.Key key) throws Exception {
    if (IBMiDotEnv.isIBMi()) return null;
    SignOnGuard.project(project);
    if (code4i != null) {
      String password = key != null && key.explicit ? "" : Passwords.get(code4i.username + "@" + code4i.host);
      return new SignOnGuard.Target(code4i.name, code4i.host, code4i.username, password);
    }
    io.github.cdimascio.dotenv.Dotenv env = IBMiDotEnv.getDotEnv();
    requireHostAndUser(env);
    String password = key != null && key.explicit ? "" : dotenvPassword(env);
    return new SignOnGuard.Target(null, env.get("IBMI_HOSTNAME", ""), env.get("IBMI_USERNAME", ""), password);
  }

  /* Who signs on with a password, for SignOnGuard: the Code for IBM i connection, else .env / IBMI_*; null on the IBM i itself */
  static SignOnGuard.Target signOnTarget(ArgParser parser, java.io.File project) throws Exception {
    return sshSignOnTarget(parser, project, code4i(parser), SshTarget.Key.NONE);
  }

  /* Neither --code4i nor IBMI_HOSTNAME / IBMI_USERNAME: one line, as --doctor says it, before any password is asked */
  private static void requireHostAndUser(io.github.cdimascio.dotenv.Dotenv env) {
    if (env.get("IBMI_HOSTNAME", "").isEmpty() || env.get("IBMI_USERNAME", "").isEmpty()) {
      throw new IllegalArgumentException("No IBM i connection. Use --code4i [--connection <name>], or set IBMI_HOSTNAME and "
          + "IBMI_USERNAME (environment or .env); --doctor shows what MC finds.");
    }
  }

  /*
   * The command-line builds sign on through SignOnGuard like the MCP server: a rejected password costs one attempt
   * (validateSignon, before the JDBC connection would send it again) and is remembered in .mc/auth-blocked.json
   */
  static AS400 signOn(ArgParser parser) throws Exception {
    SignOnGuard.Target target = signOnTarget(parser, new java.io.File(parser.getProjectRoot() != null ? parser.getProjectRoot() : "."));
    if (target == null) return connect(parser);
    try {
      return SignOnGuard.signOn(target, () -> {
        AS400 system = connect(parser);
        if (!target.password.isEmpty() && !system.validateSignon()) {
          throw new SignOnGuard.Refused("CPF22E2", "IBM i rejected the user profile or password");
        }
        return system;
      });
    } catch (SignOnGuard.Blocked blocked) {
      /* SignOnGuard's text goes on with steps for VS Code's password prompts: a terminal user needs the first part only */
      String message = blocked.getMessage();
      int steps = message.indexOf(" Do not retry");
      throw new SignOnGuard.Blocked((steps > 0 ? message.substring(0, steps) : message)
          + " Run again with the right password (a different one gets one attempt). A disabled or expired profile needs "
          + "the security administrator; then delete .mc/auth-blocked.json.");
    }
  }

  static Code4iConfig code4i(ArgParser parser) throws Exception {
    return parser.code4iConfig();
  }

  /* CHGLIBL / CHGCURLIB for the build job: --libl / --curlib, else the Code for IBM i connection's */
  static List<CommandObject> libraryHooks(ArgParser parser, Code4iConfig code4i) {
    List<CommandObject> hooks = new ArrayList<CommandObject>();
    if (parser.getLibl() != null || parser.getCurlib() != null) {
      if (parser.getLibl() != null) {
        hooks.add(new CommandObject(SysCmd.CHGLIBL).put(ParamCmd.LIBL, parser.getLibl().trim().toUpperCase()));
      }
      if (parser.getCurlib() != null) {
        hooks.add(new CommandObject(SysCmd.CHGCURLIB).put(ParamCmd.CURLIB, parser.getCurlib().trim().toUpperCase()));
      }
      return hooks;
    }
    return code4i != null ? code4i.libraryHooks() : hooks;
  }

  /* A global CHGCURDIR of the spec's own (a scanned spec has one): it says where the job works */
  private static boolean hasCurDir(BuildSpec spec) {
    for (CommandObject hook : spec.before) if (hook.getSystemCommand() == SysCmd.CHGCURDIR) return true;
    return false;
  }

  /* The spec's folder is on the IBM i itself: MC runs there, so the build job can work in it */
  static boolean runsInProjectCopy(String baseDir) {
    return IBMiDotEnv.isIBMi() && baseDir != null && new File(baseDir).isAbsolute();
  }

  /* --push, or with --code4i off the IBM i: <home>/mc/<project folder> */
  static String pushDir(ArgParser parser, Code4iConfig code4i, BuildSpec spec) {
    if (parser.getPush() != null) return parser.getPush();
    if (code4i == null || IBMiDotEnv.isIBMi() || spec.getBaseDirectory() == null) return null;
    return code4i.defaultPushDir(new java.io.File(spec.getBaseDirectory()));
  }

  /* Exit code: 0 success, 1 build failed, 2 invalid arguments */
  public static int run(String... args){
    AS400 system = null;
    MasterCompiler compiler = null;
    Connection connection = null;
    int exitCode = 0;
    boolean debug = false;
    boolean verbose = false;
    HostConnections connections = null;  // created only on paths that open host-server connections
    try {
      /* Invalid arguments: one line saying what is wrong, then the usage (no stack trace) */
      if (ArgParser.wantsHelp(args)) {
        System.out.println(ArgParser.getUsage());
        System.out.println();
        System.out.println(NextSteps.text(null));
        return 0;
      }
      if (args.length == 1 && "--version".equals(args[0])) {
        System.out.println("MasterCompiler " + version());
        return 0;
      }
      ArgParser parser;
      try {
        if (args.length == 0) throw new IllegalArgumentException("Params are required");
        parser = new ArgParser(args);
        parser.validate();
      } catch (IllegalArgumentException e) {
        /* plain text: no logger timestamps on the usage lines */
        System.err.println("Error: " + e.getMessage());
        System.err.println();
        System.err.println(ArgParser.getUsage());
        return 2;
      }
      debug = parser.isDebug();
      verbose = parser.isVerbose() && !parser.isMcp();  // the MCP server shows its own in status
      /* --batch / --pase: nobody to answer a dialog or a prompt; "-" outputs: stdout carries the data alone, logs go to stderr */
      if (parser.isBatch() || parser.getPase() != null) {
        System.setProperty("java.awt.headless", "true");
        SecretPrompt.noPrompts();
      }
      if (Stdio.dash(parser.getJsonReport()) || Stdio.dash(parser.getOutputFile())) Stdio.takeStdout();

      if (parser.isVersion()) {
        System.out.println("MasterCompiler " + version());
        return exitCode;
      }

      /* VS Code + Copilot setup: .vscode/mcp.json and .github/skills in the project */
      if (parser.isSetupVscode()) {
        return VscodeSetup.run(parser);
      }

      /* Personal skills: Copilot in VS Code loads ~/.copilot/skills in every workspace; --agent adds the CLI agents */
      if (parser.isInstallSkills()) {
        java.util.List<java.io.File> dirs = parser.getSkillsDir() != null
            ? java.util.Collections.singletonList(new java.io.File(parser.getSkillsDir()))
            : VscodeSetup.skillDirs(parser.getAgent(), System.getProperty("user.home"));
        for (java.io.File dir : dirs) {
          try {
            int installed = VscodeSetup.installSkills(dir);
            logger().info("Installed {} MasterCompiler skills in {}.", installed, dir);
          } catch (VscodeSetup.SkillsFolderException e) {
            System.err.println("Error: " + e.getMessage());  // the other folders are still installed
            exitCode = 1;
          }
        }
        if (exitCode == 0) {
          logger().info("In any repository, ask your agent: \"set up MasterCompiler for this repository\" "
              + "(Copilot: Agent mode; terminal agents: see docs/Agents.md).");
        }
        System.out.println();
        System.out.println(NextSteps.text(null));
        return exitCode;
      }

      /* --socket without --mcp: the client of a running --mcp --socket server (it signs on to nothing itself) */
      if (parser.socketClient()) {
        quietLogs(parser.isVerbose());
        return RpcChannel.client(parser);
      }

      /* --pase --dry-run and --setup-ssh-key --dry-run end before touching stdin, password commands or SSH */
      if (parser.getPase() != null && parser.isDryRun()) {
        System.out.print(PaseRun.dryRun(parser));
        return exitCode;
      }
      if (parser.isSetupSshKey() && parser.isDryRun()) {
        System.out.print(SshKeySetup.dryRun(parser));
        return exitCode;
      }

      SshTarget.strictHostKey = parser.isStrictHostKey();
      Passwords.init(parser);

      /* Explicitly generate (if missing), install and verify an SSH key on the IBM i */
      if (parser.isSetupSshKey()) {
        quietLogs(parser.isVerbose());
        return SshKeySetup.run(parser);
      }

      /* One PASE shell command over SSH in an exclusive private workspace (no spec or remote Java needed) */
      if (parser.getPase() != null) {
        quietLogs(parser.isVerbose());
        return PaseRun.run(parser);
      }

      /* What the connection is, and what works: SSH, host servers (no password printed) */
      if (parser.isDoctor()) {
        quietLogs(parser.isVerbose());
        return ConnectionDoctor.run(parser);
      }

      /* Build on the IBM i over SSH: MC and the project are uploaded, the output comes back */
      if (parser.isRemote()) {
        return new SshMcpProxy(parser).build();
      }

      /* Objects as save files, down to this PC over SSH */
      if (parser.getDownload() != null) {
        return ObjectDownload.run(parser);
      }

      /* One read-only query, or one IFS file down to this PC: what a probe wrote instead of the spool */
      if (parser.getSql() != null || !parser.getFetches().isEmpty()) {
        if (parser.isDryRun() && parser.getSql() != null) {
          System.out.println("Dry run: would run read-only: " + SqlTools.checkReadOnly(parser.getSql()) + "; nothing was run.");
          return exitCode;
        }
        if (parser.isDryRun()) {
          for (String path : parser.getFetches()) {
            System.out.println("Dry run: would copy " + path + " to "
                + DataFetch.destination(path, parser.getOutputFile()) + "; nothing was fetched.");
          }
          return exitCode;
        }
        quietLogs(parser.isVerbose());
        connections = new HostConnections(HostConnections.Mode.SHARED);
        system = counted(signOn(parser), connections);
        return parser.getSql() != null ? SqlQuery.run(system, parser, code4i(parser), connections) : DataFetch.run(system, parser);
      }

      /* Run a program in one job and print what it gave back (its output is the answer: no logger lines around it) */
      if (parser.getCall() != null) {
        if (parser.isDryRun()) {
          System.out.println(CallRunner.dryRun(parser));
          return exitCode;
        }
        quietLogs(parser.isVerbose());
        connections = new HostConnections(HostConnections.Mode.SHARED);
        system = counted(signOn(parser), connections);
        connection = buildConnection(system, connections);
        return CallRunner.run(system, connection, parser, code4i(parser));
      }

      /* Import: source members -> MC repository (stream files, report, scanned build.yaml) */
      if (parser.getImportSelection() != null) {
        connections = new HostConnections(HostConnections.Mode.SHARED);
        system = counted(signOn(parser), connections);
        connection = buildConnection(system, connections);
        String outDir = parser.getOutputFile();
        LibraryImporter.ImportReport imported = new LibraryImporter(system, connection, parser.isVerbose())
            .run(parser.getImportSelection(), outDir);

        BuildSpec spec = new SpecGenerator(system, connection, parser.isDebug(), parser.isVerbose())
            .generate(outDir, parser.getLibrary(), null);
        SpecWriter.writeToFile(spec, outDir + "/build.yaml", outDir);
        logger().info("Generated YAML: {}/build.yaml", outDir);
        return imported.errors > 0 ? 1 : exitCode;
      }

      /* MCP server: one IBM i job kept across tool calls; stdout becomes the protocol channel */
      /* --tool / --script: the same server over their requests; the exit code says whether a call failed */
      if (parser.isMcp()) {
        String refused = RpcChannel.preflight(parser, ProtectedLibs.file(parser));
        if (refused != null) {
          logger().error(refused);
          return 1;
        }
        if (parser.isSsh()) return new SshMcpProxy(parser).serve();  // MC runs on the IBM i, reached over SSH
        return new McpServer(parser).serve();
      }

      /* Generate-only can run without IBMi when scanning a local tree or rewriting a spec */
      if (parser.isGenerateOnly()) {
        if (!parser.hasTobi()) {
          connections = new HostConnections(HostConnections.Mode.SHARED);
          system = null;
          try {
            system = counted(signOn(parser), connections);
          } catch (Exception ignore) {
            /* local-only generation */
            if (parser.isVerbose()) {
              logger().info("No IBMi connection; generating from local filesystem only");
            }
          }
          if (system != null) {
            try {
              connection = buildConnection(system, connections);
            } catch (Exception ignore) {
              if (parser.isVerbose()) {
                logger().info("No JDBC connection; generating without object inspection");
              }
            }
          }
        }

        loadSpec(parser, system, connection, true, true);
        return exitCode;
      }

      connections = new HostConnections(HostConnections.Mode.SHARED);
      system = counted(signOn(parser), connections);
      connection = buildConnection(system, connections);

      /* no object inspection: a build uses the sources and MC's defaults, not the existing objects */
      BuildSpec spec = loadSpec(parser, system, null, false, false);

      /* --remote runs this on the IBM i: a spec written on the PC names the PC's project folder in CHGCURDIR */
      if (parser.getLocalProject() != null && spec.getBaseDirectory() != null) {
        moveCurDir(spec, parser.getLocalProject(), spec.getBaseDirectory());
      }
      ProtectedLibs.add(spec.protectedLibs, parser.getProtectedLibs());

      compiler = new MasterCompiler(
            system,
            connection,
            spec,
            parser.isDryRun(),
            parser.isDebug(),
            parser.isVerbose(),
            parser.isClean(),
            parser.isDiff(),
            parser.isNoMigrate()
        );
      compiler.setJsonReport(parser.getJsonReport());
      compiler.setSince(parser.getSince());
      compiler.setDeployedOnly(parser.isDeployedOnly());
      compiler.setOnlyTargets(parser.getTarget());
      Code4iConfig code4i = code4i(parser);
      compiler.setLibraryHooks(libraryHooks(parser, code4i));
      compiler.setPush(pushDir(parser, code4i, spec));
      compiler.setKeepGoing(parser.isKeepGoing());
      compiler.setConnections(connections);
      compiler.build();
      if (compiler.foundCompilationError()) exitCode = 1;

    } catch (IllegalArgumentException e) {
      /* configuration problems found while running (connection, settings, ...): the message says it all */
      logger().error(e.getMessage());
      exitCode = 1;
      
    } catch (CompilerException e){
      logger().error(e.getFullContext());
      exitCode = 1;

    } catch (Exception e) {
      /* the stack trace only with -x */
      if (debug) logger().error("Unhandled exception", e);
      else logger().error("Unhandled exception: {}{} (run again with -x for the stack trace)", e.getClass().getSimpleName(),
          e.getMessage() != null ? ": " + e.getMessage().split("\\R", 2)[0] : "");
      exitCode = 1;
    } finally {
       try {
        if (connection != null && !connection.isClosed()) {
          connection.close();
        }
        if (system != null) {
          system.disconnectAllServices();
        }

      } catch (SQLException e) {
        logger().error("Error cleaning up", e);
      }
      if (verbose) logger().info(connections != null ? connections.summary() : "IBM i connections opened: 0");
    }
    return exitCode;
  }
}
