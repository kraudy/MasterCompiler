package com.github.kraudy.compiler;

import java.io.File;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.util.ArrayList;
import java.util.Collections;
import java.util.EnumSet;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;

/*
 * Simple Unix-style CLI argument parser.
 *
 * Options are defined once in the Option catalog. Parse results land in typed
 * fields. Adding a flag = one enum constant + one field + one getter.
 */
public class ArgParser {

  private enum Kind { FLAG, VALUE }

  /**
   * Single source of truth for every CLI option.
   * shortName / longName may be null when only one form exists.
   */
  private enum Option {
    FILE          ("f", "file",          Kind.VALUE, "YAML build file"),
    SCAN          (null, "scan",         Kind.VALUE, "Scan source root and generate ordered YAML / build"),
    PROJECT       (null, "project",      Kind.VALUE, "Project root: build.yaml if present, else TOBi Rules.mk, else scan. Optional with --mcp: the folder the client starts MC in when it is a repository, else the open_project tool"),
    SPEC          (null, "spec",         Kind.VALUE, "With --project: the YAML spec in the project folder to use instead of build.yaml (also over --remote), e.g. tobi.yaml"),
    CODE4I        (null, "code4i",       Kind.FLAG,  "Connect with the Code for IBM i connection from VS Code settings (password: IBMI_PASSWORD)"),
    CONNECTION    (null, "connection",   Kind.VALUE, "Code for IBM i connection name, when there are several"),
    SETUP_VSCODE  (null, "setup-vscode", Kind.FLAG,  "Write .vscode/mcp.json (MC over SSH) and .github/skills for Copilot in the --project folder (default: current)"),
    LIBL          (null, "libl",         Kind.VALUE, "Library list for the build job (CHGLIBL), space-separated"),
    CURLIB        (null, "curlib",       Kind.VALUE, "Current library for the build job (CHGCURLIB)"),
    PROTECTED_LIBS(null, "protected-libs", Kind.VALUE, "Libraries with production data (comma-separated), added to the spec's protectedLibs: run_command, call_program, copy_rows and builds never touch them; MC_PROTECTED_LIBS is the same"),
    READ_ONLY     (null, "read-only",    Kind.FLAG,  "With --mcp: a read-only server for another IBM i (sql, find_object, find_source, object_info, export_rows); --libl lists the only libraries it reads"),
    SINGLE_CONNECTION (null, "single-connection", Kind.FLAG, "With --mcp: one IBM i connection (the build job's) for sql, checkRows, the job monitor and copy_rows: fewer sign-ons, queries wait for builds"),
    MAX_SIGN_ONS  (null, "max-sign-ons", Kind.VALUE, "With --mcp: at most this many sign-ons to the IBM i over the server's life (SSH, MC's connections there, 5250 sessions); a call that needs one more is refused"),
    NO_OVERWRITE  (null, "no-overwrite", Kind.FLAG,  "With --mcp: build refuses to replace an object this project did not build (noOverwrite: true by default), and over --ssh with --push the sync refuses to replace or delete a file it did not upload"),
    NO_INITIAL_SYNC (null, "no-initial-sync", Kind.FLAG, "With --mcp --ssh: start MC on the IBM i with only the spec files uploaded; the sources go up with the first call that reads them (open_project's sync: false)"),
    MAX_ROWS      (null, "max-rows",     Kind.VALUE, "With --read-only: most rows one query or copy may read"),
    MASK_COLUMNS  (null, "mask-columns", Kind.VALUE, "With --read-only: columns (comma-separated) sql shows masked and copy_rows must replace"),
    SSH           (null, "ssh",          Kind.FLAG,  "With --mcp: reach the IBM i over SSH (like Code for IBM i) and run MC there"),
    SSH_PORT      (null, "ssh-port",     Kind.VALUE, "SSH port; wins over the Code for IBM i connection's port and IBMI_SSH_PORT (default 22). With --mcp or --setup-vscode it implies --ssh"),
    SSH_KEY       (null, "ssh-key",      Kind.VALUE, "SSH private key file (publickey-only, no password fallback; wins over IBMI_SSH_KEY and Code for IBM i's key); IBMI_SSH_KEY is the same"),
    SETUP_SSH_KEY (null, "setup-ssh-key", Kind.FLAG, "Generate (if missing) and install an SSH public key in ~/.ssh/authorized_keys on the IBM i, then verify publickey-only SSH"),
    PASE          (null, "pase",         Kind.VALUE, "Run a PASE shell command on the IBM i over SSH in an exclusive private workspace (no spec or remote Java needed), stream output live and exit with its exit code"),
    SEND          (null, "send",         Kind.VALUE, "With --pase: upload this local file into the workspace before running (repeatable; PASE scripts go with LF line ends, binaries byte for byte)"),
    GET           (null, "get",          Kind.VALUE, "With --pase: after exit 0, download this workspace-relative file to -o <dir> (repeatable; flat by basename, atomic write, preserves execute bit)"),
    TIMEOUT       (null, "timeout",      Kind.VALUE, "With --pase: max run time in seconds enforced on the IBM i (default 900, 0 = none; exits 124 on timeout)"),
    REMOTE        (null, "remote",       Kind.FLAG,  "Build over SSH: upload MC and the --project folder, run the build on the IBM i and stream its output (no host servers needed)"),
    SSH_BUILD     (null, "ssh-build",    Kind.FLAG,  "Same as --remote"),
    DOCTOR        (null, "doctor",       Kind.FLAG,  "Explain and test the connection (where it comes from, SSH, host servers, libraries); never prints the password"),
    EXPLAIN_CONNECTION(null, "explain-connection", Kind.FLAG, "Same as --doctor"),
    PASSWORD_STDIN(null, "password-stdin", Kind.FLAG, "Read the IBM i password from the first line of stdin (not with --mcp); IBMI_PASSWORD_FILE names a chmod 600 file instead"),
    PASSWORD_COMMAND(null, "password-command", Kind.VALUE, "Command whose first output line is the IBM i password (secret-tool lookup ..., pass show ...); IBMI_PASSWORD_COMMAND is the same"),
    CLEAN_REMOTE  (null, "clean-remote", Kind.FLAG,  "With --remote: after a successful build, delete the uploaded project copy and MC's jar from the IBM i"),
    LOCAL_PROJECT (null, "local-project", Kind.VALUE, "Internal, set by --remote and --mcp --ssh: the project folder on the PC that uploaded it; CHGCURDIR hooks naming it point at --project instead"),
    DOWNLOAD      (null, "download",     Kind.VALUE, "Over SSH, save objects (*MODULE, *PGM, *SRVPGM, or the types after LIB/OBJ: MYLIB/CUST:FILE:DTAARA) into a save file each and download them to -o <dir> (default .): LIB/OBJ[:TYPE...], comma-separated"),
    SRVPGM_FROM_EXPORTS(null, "srvpgm-from-exports", Kind.FLAG, "With --scan: a module that exports procedures, and that no service program binds, gets a service program (EXPORT(*ALL))"),
    STRICT_HOST_KEY(null, "strict-host-key", Kind.FLAG, "SSH: refuse a host key that is not in known_hosts (fails with its fingerprint) instead of trusting it; IBMI_SSH_KNOWN_HOSTS names the known_hosts file"),
    HOST_SERVERS  (null, "host-servers", Kind.FLAG,  "With --setup-vscode: connect through the host servers (like ACS) instead of SSH"),
    INSTALL_SKILLS(null, "install-skills", Kind.FLAG, "Install MC's agent skills for every project: ~/.copilot/skills (Copilot in VS Code), or the agents --agent names"),
    AGENT         (null, "agent",        Kind.VALUE, "With --install-skills: where to install, comma-separated: copilot (~/.copilot/skills, the default), claude (~/.claude/skills), agents (~/.agents/skills: Codex, Grok, OpenCode) or all"),
    SKILLS_DIR    (null, "skills-dir",   Kind.VALUE, "With --install-skills: install into this skills folder instead (it gets mastercompiler/, ...), e.g. when the agent's home is not Java's user.home"),
    VERSION       (null, "version",      Kind.FLAG,  "Print the MasterCompiler version"),
    HELP          ("h", "help",          Kind.FLAG,  "Print this help"),
    PRINT         (null, "print",        Kind.FLAG,  "With --setup-vscode: show what would be written, write nothing"),
    NEXT          (null, "next",         Kind.VALUE, "With --setup-vscode: the request to carry on in the repository's window (Copilot Chat: /mastercompiler-continue)"),
    NEXT_FILE     (null, "next-file",    Kind.VALUE, "Like --next, read from a UTF-8 text file (no shell quoting problems)"),
    FROM_TOBI     (null, "from-tobi",    Kind.VALUE, "TOBi / Bob project root: convert its Rules.mk files into an MC spec (and build it)"),
    IMPORT        (null, "import",       Kind.VALUE, "Export source members to -o <dir> as an MC repo + build.yaml: LIB, LIB/SRCPF, LIB/SRCPF/MBR (MBR*), comma-separated"),
    BASE          (null, "base",         Kind.VALUE, "Base overlay YAML for non-inferable params (default: <scan>/mc-base.yaml)"),
    OUTPUT        ("o", "output",        Kind.VALUE, "Write generated YAML to this path"),
    LIB           (null, "lib",          Kind.VALUE, "Default library for scanned targets (default: curlib)"),
    GENERATE_ONLY (null, "generate-only", Kind.FLAG, "Write YAML only, do not compile (--scan or -f, requires -o)"),
    DEBUG         ("x", null,            Kind.FLAG,  "Debug mode"),
    VERBOSE       ("v", null,            Kind.FLAG,  "Verbose output"),
    CLEAN         ("c", "clean",         Kind.FLAG,  "Delete created objects after build"),
    DRY_RUN       (null, "dry-run",      Kind.FLAG,  "Show commands without executing; a build still connects to the IBM i (--scan <dir> --generate-only -o <file> needs no connection)"),
    DIFF          (null, "diff",         Kind.FLAG,  "Only build changed objects"),
    SINCE         (null, "since",        Kind.VALUE, "Only build targets whose sources changed since this git ref, plus dependents"),
    DEPLOYED_ONLY (null, "deployed-only", Kind.FLAG, "With --since or --diff: leave out the dependents whose object is not in the library (the changed targets always build)"),
    PUSH          (null, "push",         Kind.VALUE, "Upload the local git repo's sources to this IFS directory and build from there"),
    KEEP_GOING    ("k", "keep-going", Kind.FLAG,  "After a failed target, keep building everything that does not depend on it"),
    MCP           (null, "mcp",          Kind.FLAG,  "Run as an MCP server on stdio. Its capabilities tool says what MC does for a need, without a connection (--tool capabilities --args-json '{\"need\":\"...\"}'); every tool, without connecting: {\"jsonrpc\":\"2.0\",\"id\":1,\"method\":\"tools/list\"} through --rpc --script - (not with --mcp; --rpc --ssh --script - lists the SSH server's, with clean_remote)"),
    NO_MIGRATE    (null, "no-migrate",   Kind.FLAG,  "Disable automatic source migration"),
    TARGET        (null, "target",       Kind.VALUE, "Build only these targets of the spec (no dependents): NAME or NAME.TYPE (NAME.FILE: any file of that name), comma-separated, e.g. DUMPSTATIC.SRVPGM"),
    CALL          (null, "call",         Kind.VALUE, "Run a program in one job with --libl / --curlib and print its parameters, messages and spooled output: LIB/PGM or PGM"),
    CALL_PARAMS   (null, "call-params",  Kind.VALUE, "With --call: the program's parameters as a JSON array, e.g. '[{\"type\":\"char\",\"length\":10,\"value\":\"A\"}]'"),
    INQMSGRPY     (null, "inqmsgry",     Kind.FLAG,  "With --call: answer the program's inquiry messages with their default reply (CHGJOB INQMSGRPY(*DFT)) instead of waiting for a reply forever"),
    SQL           (null, "sql",          Kind.VALUE, "Run one read-only SELECT / VALUES / WITH query and print the rows (tab-separated; --json <file> writes them as JSON; --max-rows, --libl, --curlib)"),
    FETCH         (null, "fetch",        Kind.VALUE, "Copy an IFS stream file to this PC: /path/file on the IBM i; -o <file or folder> (default: the current folder). Repeat --fetch with -o <folder> to copy several files in one run"),
    JSON          (null, "json",         Kind.VALUE, "Write a JSON build report (status, commands, joblog, compile errors) to this path; - writes it to stdout (then logs and the --sql / --call table go to stderr)"),
    TOOL          (null, "tool",         Kind.VALUE, "Call this MCP tool (capabilities: what MC does for a need; status, sql, plan, build, spool, run_command, download_object, screen_open, ...) and print its result as one JSON line; repeat for several calls over one IBM i connection (implies --batch --rpc; with --ssh over SSH)"),
    ARGS_JSON     (null, "args-json",    Kind.VALUE, "With --tool: the arguments of the --tool before it, a JSON object, e.g. '{\"statement\":\"VALUES 1\"}'"),
    ARGS_FILE     (null, "args-file",    Kind.VALUE, "With --tool: the arguments of the --tool before it, read from this JSON file (- for stdin)"),
    SCRIPT        (null, "script",       Kind.VALUE, "Run the JSON-RPC requests in this file (- for stdin; NDJSON or pretty-printed JSON) over one connection and exit (implies --batch; a method may name a tool, as with --tool)"),
    SOCKET        (null, "socket",       Kind.VALUE, "With --mcp: serve on this Unix domain socket instead of stdio, one client after another, keeping the IBM i connection between them (Java 16+). Without --mcp: send --tool / --script / stdin requests to that server and print the answers"),
    READY_FD      (null, "ready-fd",     Kind.VALUE, "With --mcp --socket: also write the ready notification to this file descriptor once the socket listens"),
    WAIT_READY    (null, "wait-ready",   Kind.FLAG,  "With --socket (a client): first wait until the server's start-up is done (over SSH: 5/5 ready) and print its status; a start-up that failed is a failed call (exit code 1; with --fail-fast nothing else is sent)"),
    SHUTDOWN      (null, "shutdown",     Kind.FLAG,  "With --socket (a client): after the other requests, end the server: it answers, stops listening and closes its IBM i connection"),
    RPC           (null, "rpc",          Kind.FLAG,  "Plain JSON-RPC for scripts: a tool's result is its JSON itself, a failed call a JSON-RPC error with data.errorKind, and a method may name a tool ({\"id\":1,\"method\":\"status\"})"),
    BATCH         (null, "batch",        Kind.FLAG,  "Non-interactive: no dialog, prompt or SSH_ASKPASS; one request at a time in order; a build that answers 'running' is followed to its end; exit code 1 when a call failed"),
    FAIL_FAST     (null, "fail-fast",    Kind.FLAG,  "With --batch: send no request after the first that failed (on a --socket client call: send none after it)"),
    CONFIRM       (null, "confirm",      Kind.FLAG,  "With --batch, --tool / --script, a --socket client call, or on a --mcp --socket server as every client's default: confirm: true for every call to a tool that has confirm and does not set it (no preview round trip); confirm: false stays"),
    EXIT_ON_EOF   (null, "exit-on-eof",  Kind.VALUE, "With --mcp: when the input ends, drain (default: answer every request already read, then exit) or abort (exit at once)"),
    DRAIN_TIMEOUT (null, "drain-timeout", Kind.VALUE, "Seconds a drain waits for the answers (and a build still running over stdio) before it answers them with DRAIN_TIMEOUT (default 900)");

    final String shortName;
    final String longName;
    final Kind kind;
    final String description;

    Option(String shortName, String longName, Kind kind, String description) {
      this.shortName = shortName;
      this.longName = longName;
      this.kind = kind;
      this.description = description;
    }

    boolean isFlag() {
      return kind == Kind.FLAG;
    }
  }

  /*
   * --socket: what goes on the server's start (--mcp --socket <path>) and what on a client call (--socket <path>);
   * the --help lists both. The scripting options in SOCKET_EITHER go on both: on the server they are every client's
   * default, on a client they are that call's.
   */
  private static final Set<Option> SOCKET_SERVER_ONLY = EnumSet.of(Option.SSH, Option.READ_ONLY, Option.PROJECT, Option.PROTECTED_LIBS,
      Option.FILE, Option.REMOTE, Option.SSH_BUILD, Option.SETUP_VSCODE, Option.EXIT_ON_EOF, Option.READY_FD);
  private static final Set<Option> SOCKET_CLIENT_ONLY = EnumSet.of(Option.TOOL, Option.ARGS_JSON, Option.ARGS_FILE,
      Option.SCRIPT, Option.WAIT_READY, Option.SHUTDOWN);
  private static final Set<Option> SOCKET_EITHER = EnumSet.of(Option.RPC, Option.BATCH, Option.FAIL_FAST, Option.CONFIRM,
      Option.DRAIN_TIMEOUT, Option.VERBOSE);  // --fail-fast on the server only with --batch: it reads a request once the last was answered
  /* Only a --socket client sends these (--tool / --script also run in this process) */
  private static final Set<Option> SOCKET_CLIENT_CALL = EnumSet.of(Option.WAIT_READY, Option.SHUTDOWN);

  /* Options whose value may be "-": stdin or stdout (Stdio) */
  private static final Set<Option> DASH_VALUES = EnumSet.of(Option.JSON, Option.SQL, Option.CALL_PARAMS,
      Option.OUTPUT, Option.ARGS_FILE, Option.SCRIPT);
  /* The only options accepted with --pase */
  private static final Set<Option> PASE_ALLOWED = EnumSet.of(Option.PASE, Option.SEND, Option.GET, Option.OUTPUT,
      Option.TIMEOUT, Option.DRY_RUN, Option.CODE4I, Option.CONNECTION, Option.SSH_PORT, Option.SSH_KEY,
      Option.STRICT_HOST_KEY, Option.PASSWORD_STDIN, Option.PASSWORD_COMMAND, Option.VERBOSE);
  /* The only options accepted with --setup-ssh-key */
  private static final Set<Option> SETUP_SSH_KEY_ALLOWED = EnumSet.of(Option.SETUP_SSH_KEY, Option.SSH_KEY,
      Option.DRY_RUN, Option.CODE4I, Option.CONNECTION, Option.SSH_PORT, Option.STRICT_HOST_KEY,
      Option.PASSWORD_STDIN, Option.PASSWORD_COMMAND, Option.VERBOSE);

  private static final Map<String, Option> SHORT_OPTIONS;
  private static final Map<String, Option> LONG_OPTIONS;

  /* Whether --name is an option (capabilities.yaml's CLI examples are checked against it) */
  static boolean isOption(String longName) {
    return LONG_OPTIONS.containsKey(longName);
  }

  static {
    Map<String, Option> shorts = new HashMap<String, Option>(16);
    Map<String, Option> longs = new HashMap<String, Option>(128);
    for (Option opt : Option.values()) {
      if (opt.shortName != null) {
        shorts.put(opt.shortName, opt);
      }
      if (opt.longName != null) {
        longs.put(opt.longName, opt);
      }
    }
    SHORT_OPTIONS = Collections.unmodifiableMap(shorts);
    LONG_OPTIONS = Collections.unmodifiableMap(longs);
  }

  private volatile String yamlFile;
  private volatile String scanRoot;
  private String baseFile;
  private String outputFile;
  private String library = SpecGenerator.DEFAULT_LIBRARY;
  private boolean generateOnly;
  private boolean dryRun;
  private boolean debug;
  private boolean verbose;
  private boolean clean;
  private boolean diff;
  private boolean deployedOnly;
  private boolean noMigrate;
  private String jsonReport;
  private String since;
  private String push;
  private boolean mcp;
  private boolean keepGoing;
  private String importSelection;
  private volatile String tobiRoot;
  private volatile String projectRoot;
  private volatile boolean projectFromWorkingFolder;  // projectRoot is the folder MC started in (--mcp with no project)
  private String specName;
  private boolean code4i;
  private String connection;
  private boolean setupVscode;
  private boolean print;
  private String libl;
  private String curlib;
  private String protectedLibs;  // --protected-libs as typed
  private boolean ssh;
  private int sshPort;  // 0: not given
  private String sshKey;
  private boolean setupSshKey;
  private String pase;
  private final List<String> sends = new ArrayList<String>();
  private final List<String> gets = new ArrayList<String>();
  private int timeout = -1;  // -1: default (900 s)
  private boolean remote;
  private boolean doctor;
  private boolean passwordStdin;
  private String passwordCommand;
  private boolean cleanRemote;
  private String localProject;
  private String download;
  private String target;
  private String call;
  private String callParams;
  private boolean inqmsgry;
  private String sql;
  private final List<String> fetch = new ArrayList<String>();
  private boolean srvpgmFromExports;
  private boolean strictHostKey;
  private boolean readOnly;
  private boolean singleConnection;
  private int maxSignOns = -1;
  private boolean noOverwrite;
  private boolean noInitialSync;
  private int maxRows;
  private String maskColumns;
  private boolean hostServers;
  private boolean installSkills;
  private String agent;
  private String skillsDir;
  private boolean version;
  private boolean help;
  private String next;
  private String nextFile;  // --next-file: removed once setup saved the request
  private final Set<Option> given = EnumSet.noneOf(Option.class);  // every option on the command line
  private final List<String[]> tools = new ArrayList<String[]>();  // --tool name, its --args-json / --args-file (null: none)
  private final List<Boolean> toolArgsFromStdin = new ArrayList<Boolean>();
  private String script;
  private String socket;
  private int readyFd = -1;
  private boolean rpc;
  private boolean batch;
  private boolean failFast;
  private boolean confirm;
  private boolean waitReady;
  private boolean shutdown;
  private String exitOnEof;
  private int drainTimeout = -1;

  private final String[] args;

  public ArgParser(String[] args) {
    this.args = args.clone();
    parse(args);
  }

  private void parse(String[] args) {
    for (int i = 0; i < args.length; i++) {
      String arg = args[i];

      if (!arg.startsWith("-")) {
        throw new IllegalArgumentException(
            "Invalid argument: " + arg + ". Use -short or --long options.");
      }

      if (arg.startsWith("--")) {
        String name = arg.substring(2);
        if (name.isEmpty()) {
          throw new IllegalArgumentException("Empty option: " + arg);
        }
        int equals = name.indexOf('=');  // --name=value
        Option opt = LONG_OPTIONS.get(equals < 0 ? name : name.substring(0, equals));
        if (opt == null) {
          throw new IllegalArgumentException("Unknown option: " + arg);
        }
        if (equals >= 0) {
          if (opt.isFlag()) throw new IllegalArgumentException(arg.substring(0, equals + 2) + " takes no value");
          setValue(opt, name.substring(equals + 1));
          continue;
        }
        i = apply(opt, arg, args, i);
        continue;
      }

      // Short form: -x, -v, -f, or combined flags -xv
      String body = arg.substring(1);
      if (body.isEmpty()) {
        throw new IllegalArgumentException("Empty option: " + arg);
      }

      if (body.length() > 1) {
        applyCombinedShorts(body, arg);
        continue;
      }

      Option opt = SHORT_OPTIONS.get(body);
      if (opt == null) {
        throw new IllegalArgumentException("Unknown option: " + arg);
      }
      i = apply(opt, arg, args, i);
    }
  }

  /** Combined short flags only (e.g. -xv). Value options cannot be clustered. */
  private void applyCombinedShorts(String body, String rawArg) {
    for (int c = 0; c < body.length(); c++) {
      String shortOpt = String.valueOf(body.charAt(c));
      Option opt = SHORT_OPTIONS.get(shortOpt);
      if (opt == null) {
        throw new IllegalArgumentException("Unknown option: -" + shortOpt);
      }
      if (!opt.isFlag()) {
        throw new IllegalArgumentException(
            "Combined short options are only supported for boolean flags: -" + shortOpt);
      }
      setFlag(opt);
    }
  }

  /**
   * Apply a resolved option. For VALUE options, consumes the next argv token.
   * @return updated index into args
   */
  private int apply(Option opt, String rawArg, String[] args, int index) {
    if (opt.isFlag()) {
      setFlag(opt);
      return index;
    }

    if (index + 1 >= args.length) {
      throw new IllegalArgumentException("Missing value for " + rawArg);
    }
    String value = args[index + 1];
    if (value.startsWith("-") && !(Stdio.dash(value) && DASH_VALUES.contains(opt))) {
      throw new IllegalArgumentException(
          "Value for " + rawArg + " cannot start with '-': " + value);
    }
    setValue(opt, value);
    return index + 1;
  }

  private void setFlag(Option opt) {
    given.add(opt);
    switch (opt) {
      case DEBUG:         debug = true; break;
      case VERBOSE:       verbose = true; break;
      case CLEAN:         clean = true; break;
      case DRY_RUN:       dryRun = true; break;
      case DIFF:          diff = true; break;
      case DEPLOYED_ONLY: deployedOnly = true; break;
      case NO_MIGRATE:    noMigrate = true; break;
      case GENERATE_ONLY: generateOnly = true; break;
      case MCP:           mcp = true; break;
      case CODE4I:        code4i = true; break;
      case SETUP_VSCODE:  setupVscode = true; break;
      case PRINT:         print = true; break;
      case SSH:           ssh = true; break;
      case SETUP_SSH_KEY: setupSshKey = true; break;
      case REMOTE:
      case SSH_BUILD:     remote = true; break;
      case DOCTOR:
      case EXPLAIN_CONNECTION: doctor = true; break;
      case PASSWORD_STDIN: passwordStdin = true; break;
      case CLEAN_REMOTE:  cleanRemote = true; break;
      case INQMSGRPY:     inqmsgry = true; break;
      case SRVPGM_FROM_EXPORTS: srvpgmFromExports = true; break;
      case STRICT_HOST_KEY: strictHostKey = true; break;
      case READ_ONLY:     readOnly = true; break;
      case SINGLE_CONNECTION: singleConnection = true; break;
      case NO_OVERWRITE:  noOverwrite = true; break;
      case NO_INITIAL_SYNC: noInitialSync = true; break;
      case HOST_SERVERS:  hostServers = true; break;
      case INSTALL_SKILLS: installSkills = true; break;
      case VERSION:       version = true; break;
      case HELP:          help = true; break;
      case KEEP_GOING:    keepGoing = true; break;
      case RPC:           rpc = true; break;
      case BATCH:         batch = true; break;
      case FAIL_FAST:     failFast = true; break;
      case CONFIRM:       confirm = true; break;
      case WAIT_READY:    waitReady = true; break;
      case SHUTDOWN:      shutdown = true; break;
      default:
        throw new IllegalStateException("Option is not a flag: " + opt);
    }
  }

  private void setValue(Option opt, String value) {
    given.add(opt);
    switch (opt) {
      case FILE:
        yamlFile = value;
        break;
      case SCAN:
        scanRoot = value;
        break;
      case BASE:
        baseFile = value;
        break;
      case OUTPUT:
        outputFile = value;
        break;
      case LIB:
        library = value;
        break;
      case JSON:
        jsonReport = value;
        break;
      case SINCE:
        since = value;
        break;
      case PUSH:
        push = value;
        break;
      case NEXT:          next = value; break;
      case AGENT:         agent = value; break;
      case SKILLS_DIR:    skillsDir = value; break;
      case NEXT_FILE:     next = readNextFile(value); nextFile = value; break;
      case IMPORT:
        importSelection = value;
        break;
      case FROM_TOBI:
        tobiRoot = value;
        break;
      case PROJECT:
        projectRoot = value;
        break;
      case SPEC:
        specName = value;
        break;
      case PASSWORD_COMMAND: passwordCommand = value; break;
      case LOCAL_PROJECT: localProject = value; break;
      case DOWNLOAD:      download = value; break;
      case TARGET:        target = value; break;
      case CALL:          call = value; break;
      case CALL_PARAMS:   callParams = value; break;
      case SQL:           sql = value; break;
      case FETCH:         fetch.add(value); break;
      case TOOL:
        tools.add(new String[] { value, null });
        toolArgsFromStdin.add(false);
        break;
      case ARGS_JSON:
      case ARGS_FILE: {
        if (tools.isEmpty()) throw new IllegalArgumentException("--" + opt.longName + " goes after the --tool it is for");
        String[] last = tools.get(tools.size() - 1);
        if (last[1] != null) throw new IllegalArgumentException("--tool " + last[0] + " has its arguments already");
        if (opt == Option.ARGS_JSON) {
          last[1] = value;
        } else if (Stdio.dash(value)) {
          last[1] = value;
          toolArgsFromStdin.set(tools.size() - 1, true);
        } else {
          try {
            last[1] = new String(Files.readAllBytes(new File(value).toPath()), StandardCharsets.UTF_8);
          } catch (IOException e) {
            throw new IllegalArgumentException("--args-file " + value + " cannot be read: " + e.getMessage());
          }
        }
        break;
      }
      case SCRIPT:        script = value; break;
      case SOCKET:        socket = value; break;
      case EXIT_ON_EOF:
        if (!value.equals("drain") && !value.equals("abort")) throw new IllegalArgumentException("--exit-on-eof is drain or abort: " + value);
        exitOnEof = value;
        break;
      case READY_FD:      readyFd = number(opt, value); break;
      case DRAIN_TIMEOUT: drainTimeout = number(opt, value); break;
      case LIBL:
        libl = value;
        break;
      case CURLIB:
        curlib = value;
        break;
      case PROTECTED_LIBS:
        protectedLibs = value;
        libraryNames(value, "--protected-libs");  // checked now: a wrong name stops before anything connects
        break;
      case MAX_ROWS:
        try {
          maxRows = Integer.parseInt(value.trim());
        } catch (NumberFormatException e) {
          throw new IllegalArgumentException("--max-rows needs a number: " + value);
        }
        break;
      case MASK_COLUMNS:  maskColumns = value; break;
      case MAX_SIGN_ONS:
        try {
          maxSignOns = Integer.parseInt(value.trim());
        } catch (NumberFormatException e) {
          throw new IllegalArgumentException("--max-sign-ons needs a number: " + value);
        }
        if (maxSignOns < 0) throw new IllegalArgumentException("--max-sign-ons needs 0 or more: " + value);
        break;
      case SSH_PORT:
        try {
          sshPort = Integer.parseInt(value.trim());
        } catch (NumberFormatException e) {
          sshPort = -1;
        }
        if (sshPort < 1 || sshPort > 65535) throw new IllegalArgumentException("--ssh-port needs a port from 1 to 65535: " + value);
        break;
      case SSH_KEY:
        if (value.trim().isEmpty()) throw new IllegalArgumentException("--ssh-key needs a key file path");
        sshKey = value;
        break;
      case PASE:
        if (pase != null) throw new IllegalArgumentException("--pase takes one command");
        pase = value;
        break;
      case SEND:
        sends.add(value);
        break;
      case GET:
        gets.add(value);
        break;
      case TIMEOUT:
        timeout = number(opt, value);
        break;
      case CONNECTION:
        connection = value;
        code4i = true;
        break;
      default:
        throw new IllegalStateException("Option does not take a value: " + opt);
    }
  }

  private static int number(Option opt, String value) {
    try {
      int n = Integer.parseInt(value.trim());
      if (n >= 0) return n;
    } catch (NumberFormatException e) { /* the message below */ }
    throw new IllegalArgumentException("--" + opt.longName + " needs a number, 0 or more: " + value);
  }

  /**
   * Validate mutual exclusion / required inputs after parse.
   * Call before using getters that require a mode.
   */
  public void validate() {
    if (validateScripting()) return;  // a --socket client: nothing else to check
    if (pase == null && (!sends.isEmpty() || !gets.isEmpty() || timeout >= 0)) {
      throw new IllegalArgumentException("--send, --get and --timeout go with --pase");
    }
    if (pase != null) {
      Set<Option> extra = EnumSet.copyOf(given);
      extra.removeAll(PASE_ALLOWED);
      if (!extra.isEmpty()) {
        throw new IllegalArgumentException("--pase does not take " + names(extra) + "; allowed options: " + names(PASE_ALLOWED));
      }
      PaseRun.Plan.of(this);
      return;
    }
    if (setupSshKey) {
      Set<Option> extra = EnumSet.copyOf(given);
      extra.removeAll(SETUP_SSH_KEY_ALLOWED);
      if (!extra.isEmpty()) {
        throw new IllegalArgumentException("--setup-ssh-key does not take " + names(extra) + "; allowed options: " + names(SETUP_SSH_KEY_ALLOWED));
      }
      return;
    }
    if (doctor) {
      if (mcp || setupVscode || remote || installSkills || version || importSelection != null || yamlFile != null
          || scanRoot != null || tobiRoot != null || push != null) {
        throw new IllegalArgumentException("--doctor takes only --code4i, --connection, --ssh-port, --ssh-key, --strict-host-key, "
            + "--password-stdin, --password-command, --project, --libl, --curlib, -v");
      }
      return;
    }
    if (download != null) {
      if (mcp || setupVscode || remote || installSkills || version || importSelection != null || yamlFile != null
          || scanRoot != null || tobiRoot != null || push != null || projectRoot != null || generateOnly) {
        throw new IllegalArgumentException("--download takes only LIB/OBJ[:TYPE...][,...], -o <folder>, --code4i, --connection, "
            + "--ssh-port, --ssh-key, --strict-host-key, --password-stdin, --password-command, --curlib, -v");
      }
      /* --download runs first and returns: a --sql, --fetch or --call beside it would be dropped without a word
         (and the --sql read-only check would never run), so it is refused; run them as separate commands */
      if (sql != null || !fetch.isEmpty() || call != null || callParams != null || inqmsgry) {
        throw new IllegalArgumentException("--download cannot be combined with --sql, --fetch or --call "
            + "(they would not run); run them as separate commands");
      }
      ObjectDownload.parse(download);  // names checked now, not after the connection
      return;
    }
    if (ssh && !mcp && !setupVscode && !remote) {
      throw new IllegalArgumentException("--ssh goes with --mcp (or --setup-vscode); to build over SSH use --remote");
    }
    /* --ssh-port / --ssh-key name SSH: with --mcp or --setup-vscode they mean --ssh; elsewhere they are used where SSH is
       (--doctor, --download, --remote, --pase) and ignored otherwise, as IBMI_SSH_PORT is */
    if ((sshPort != 0 || sshKey != null) && !ssh && !remote && (mcp || setupVscode)) {
      if (hostServers) throw new IllegalArgumentException("--ssh-port / --ssh-key are for SSH; they cannot be used with --host-servers");
      ssh = true;
    }
    if (cleanRemote && !remote) {
      throw new IllegalArgumentException("--clean-remote goes with --remote");
    }
    if (passwordStdin && stdinIsProtocol()) {
      throw new IllegalArgumentException("--password-stdin cannot be used with --mcp: stdin is the protocol channel");
    }
    if (inqmsgry && call == null) {
      throw new IllegalArgumentException("--inqmsgry goes with --call");
    }
    if (sql != null || !fetch.isEmpty()) {
      String which = sql != null ? "--sql" : "--fetch";
      if (sql != null && !fetch.isEmpty()) throw new IllegalArgumentException("Use either --sql or --fetch");
      if (mcp || setupVscode || installSkills || version || importSelection != null || yamlFile != null || scanRoot != null
          || tobiRoot != null || push != null || generateOnly || diff || since != null || target != null || clean || keepGoing
          || baseFile != null || srvpgmFromExports || ssh || hostServers || noMigrate || remote || call != null
          || projectRoot != null || (sql != null && outputFile != null)) {
        throw new IllegalArgumentException(which + " takes only " + (sql != null
            ? "--max-rows, --libl, --curlib, --json, " : "-o <file or folder>, ")
            + "--dry-run, --code4i, --connection, --ssh-port, --strict-host-key, --password-stdin, --password-command, -x, -v");
      }
      if (sql != null) {
        SqlTools.checkReadOnly(sql);  // only a query, checked now, not after the connection
        if (libl != null) CallRunner.libraries(libl);
      } else {
        for (String path : fetch) DataFetch.check(path);
        if (fetch.size() > 1) {
          if (outputFile == null) throw new IllegalArgumentException("--fetch with more than one path needs -o <folder>: " + fetch);
          File folder = new File(outputFile);
          boolean namedFolder = outputFile.endsWith("/") || outputFile.endsWith(File.separator);
          if (!folder.isDirectory() && (!namedFolder || folder.exists())) throw new IllegalArgumentException("--fetch with more than one path needs -o <folder>, not a file: " + outputFile);
          List<String> names = new ArrayList<String>();
          for (String path : fetch) {
            String name = DataFetch.fileName(path);
            if (names.contains(name)) throw new IllegalArgumentException("--fetch paths would overwrite each other in " + outputFile + ": " + name);
            names.add(name);
          }
        }
      }
      return;
    }
    if (callParams != null && call == null) {
      throw new IllegalArgumentException("--call-params goes with --call");
    }
    if (call != null) {
      if (mcp || setupVscode || installSkills || version || importSelection != null || yamlFile != null || scanRoot != null
          || tobiRoot != null || push != null || generateOnly || diff || since != null || target != null || clean || keepGoing
          || baseFile != null || outputFile != null || srvpgmFromExports || ssh || hostServers || noMigrate) {
        throw new IllegalArgumentException("--call takes only --call-params, --inqmsgry, --libl, --curlib, --json, --dry-run, --code4i, --connection, "
            + "--ssh-port, --strict-host-key, --password-stdin, --password-command, -x, -v; with --remote also --project <folder> "
            + "(uploaded, it carries MC) and --clean-remote");
      }
      CallRunner.parse(call);  // names, parameters and library list checked now, not after the connection
      CallRunner.parameters(callParams);
      if (libl != null) CallRunner.libraries(libl);
      if (remote) {
        if (projectRoot == null) throw new IllegalArgumentException("--remote needs --project <local folder> to upload");
        if (jsonReport != null) throw new IllegalArgumentException("--json is not available with --call --remote: the output comes back on the screen");
      }
      return;  // --project (MC on the IBM i gets the uploaded copy's) is not used by the call itself
    }
    if (target != null) {
      if (diff || since != null || deployedOnly) {
        throw new IllegalArgumentException("--target names the targets to build; it cannot be combined with --diff, --since or --deployed-only");
      }
      if (mcp || generateOnly) throw new IllegalArgumentException("--target selects targets of a build; it cannot be used with --mcp or --generate-only");
      TargetSelection.parse(target);  // names checked now
    }
    if (deployedOnly && mcp) {
      throw new IllegalArgumentException("--deployed-only goes with a command-line build; over MCP, build and plan take deployedOnly per call");
    }
    if (deployedOnly && since == null && !diff) {
      throw new IllegalArgumentException("--deployed-only goes with --since or --diff: it leaves out the dependents whose object is not in the library");
    }
    if (remote) {
      if (mcp) throw new IllegalArgumentException("--remote builds from the command line; the MCP server over SSH is --mcp --ssh");
      if (projectRoot == null) throw new IllegalArgumentException("--remote needs --project <local folder> to upload");
      if (yamlFile != null || scanRoot != null || tobiRoot != null || importSelection != null || baseFile != null
          || push != null || outputFile != null || generateOnly || since != null) {
        throw new IllegalArgumentException("--remote takes --project and the build options (-x, -v, -c, -k, --dry-run, --diff, "
            + "--deployed-only, --no-migrate, --lib, --libl, --curlib, --json, --clean-remote); the sources come from the --project folder, "
            + "and the IBM i copy has no git history");
      }
      if (hostServers) throw new IllegalArgumentException("Use either --remote or --host-servers");
    }
    if (ssh && mcp && projectRoot == null && (yamlFile != null || scanRoot != null || tobiRoot != null)) {
      throw new IllegalArgumentException("--mcp --ssh takes --project <folder> (the folder it uploads), not -f, --scan or --from-tobi");
    }
    if (agent != null && !installSkills) throw new IllegalArgumentException("--agent goes with --install-skills");
    if (skillsDir != null && !installSkills) throw new IllegalArgumentException("--skills-dir goes with --install-skills");
    if (skillsDir != null && skillsDir.trim().isEmpty()) throw new IllegalArgumentException("--skills-dir needs a folder");
    if (skillsDir != null && agent != null) throw new IllegalArgumentException("Use either --agent or --skills-dir");
    if (installSkills) VscodeSetup.skillDirs(agent, System.getProperty("user.home"));  // rejects an unknown agent here
    if (installSkills || version) return;  // need nothing else
    if (readOnly && !mcp) throw new IllegalArgumentException("--read-only goes with --mcp");
    if (singleConnection && (!mcp || readOnly)) throw new IllegalArgumentException("--single-connection goes with --mcp (not --read-only, which has one connection)");
    if ((maxSignOns >= 0 || noOverwrite) && !mcp) throw new IllegalArgumentException("--max-sign-ons and --no-overwrite go with --mcp");
    if (noInitialSync && !(mcp && ssh)) throw new IllegalArgumentException("--no-initial-sync goes with --mcp --ssh");
    if ((maxRows != 0 || maskColumns != null) && !readOnly) {
      throw new IllegalArgumentException("--max-rows and --mask-columns go with --read-only");
    }

    if (hostServers && !setupVscode) {
      throw new IllegalArgumentException("--host-servers goes with --setup-vscode");
    }
    if (hostServers && ssh) {
      throw new IllegalArgumentException("Use either --ssh or --host-servers");
    }
    if (next != null && !setupVscode) {
      throw new IllegalArgumentException("--next / --next-file go with --setup-vscode");
    }
    if (print && !setupVscode) {
      throw new IllegalArgumentException("--print goes with --setup-vscode");
    }
    if (setupVscode) {
      if (yamlFile != null || scanRoot != null || tobiRoot != null || mcp || importSelection != null) {
        throw new IllegalArgumentException("--setup-vscode takes only --project, --connection, --host-servers, --next, --print, -v");
      }
      return;
    }

    /* --mcp with no project: the client's project folder (Claude Code's CLAUDE_PROJECT_DIR) or the one it started MC in,
       when that is a repository; else none until open_project */
    if (mcp && projectRoot == null && yamlFile == null && scanRoot == null && tobiRoot == null && importSelection == null) {
      for (String folder : new String[] { System.getenv("CLAUDE_PROJECT_DIR"), System.getProperty("user.dir") }) {
        File here = folder != null ? workingProject(new File(folder), System.getProperty("user.home")) : null;
        if (here == null) continue;
        projectRoot = here.getPath();
        projectFromWorkingFolder = true;
        break;
      }
    }
    if (specName != null) {
      if (projectRoot == null) throw new IllegalArgumentException("--spec names a YAML file in the --project folder; give --project");
      if (yamlFile != null || scanRoot != null || tobiRoot != null) {
        throw new IllegalArgumentException("--spec replaces build.yaml for --project; it cannot be combined with -f, --scan or --from-tobi");
      }
    }
    if (projectRoot != null && yamlFile == null && scanRoot == null && tobiRoot == null) resolveProject();

    boolean hasFile = yamlFile != null;
    boolean hasScan = scanRoot != null;

    boolean hasTobi = tobiRoot != null;

    if (importSelection != null) {
      if (hasFile || hasScan || hasTobi || mcp || generateOnly) {
        throw new IllegalArgumentException("--import takes only -o <dir>, --lib, -x, -v");
      }
      if (outputFile == null) {
        throw new IllegalArgumentException("--import requires -o|--output <dir>");
      }
      return;
    }

    int sources = (hasFile ? 1 : 0) + (hasScan ? 1 : 0) + (hasTobi ? 1 : 0);
    if (sources == 0 && !mcp) {
      throw new IllegalArgumentException(
          "Required: -f|--file <YAML>, --scan <source-root> or --from-tobi <project-root>");
    }
    if (sources > 1) {
      throw new IllegalArgumentException(
          "Use only one of -f|--file, --scan or --from-tobi");
    }
    if (generateOnly && outputFile == null) {
      throw new IllegalArgumentException(
          "--generate-only requires -o|--output <file>");
    }
    if (generateOnly && jsonReport != null) {
      throw new IllegalArgumentException(
          "--json reports a build; it cannot be used with --generate-only");
    }
    if (since != null && diff) {
      throw new IllegalArgumentException("Use either --diff or --since, not both");
    }
    if (since != null && generateOnly) {
      throw new IllegalArgumentException("--since selects targets to build; it cannot be used with --generate-only");
    }
    if (mcp && (generateOnly || jsonReport != null || since != null || diff || dryRun || clean)) {
      throw new IllegalArgumentException(
          "--mcp takes -f|--scan, --push, --lib, --base, --no-migrate, -x, -v; builds are chosen per tool call");
    }
    if (push != null && !push.startsWith("/")) {
      throw new IllegalArgumentException("--push needs an absolute IFS directory: " + push);
    }
    if (push != null && generateOnly) {
      throw new IllegalArgumentException("--push uploads sources for a build; it cannot be used with --generate-only");
    }
    if (hasFile && !isValidFile(yamlFile)) {
      throw new IllegalArgumentException(
          "Invalid YAML file: " + yamlFile + " (must exist and be readable)");
    }
    if (srvpgmFromExports && !hasScan) {
      throw new IllegalArgumentException("--srvpgm-from-exports goes with --scan (or a --project that is scanned)");
    }
    if (baseFile != null) {
      if (!hasScan) {
        throw new IllegalArgumentException("--base requires --scan <source-root>");
      }
      if (!isValidFile(baseFile)) {
        throw new IllegalArgumentException(
            "Invalid base overlay: " + baseFile + " (must exist and be readable .yaml)");
      }
    }
  }

  /** Required path: non-null, exists, readable, ends with .yaml */
  private String requireYamlFile() {
    if (yamlFile == null) {
      throw new IllegalArgumentException("Required: -f or --file <YAML build file>");
    }
    if (!isValidFile(yamlFile)) {
      throw new IllegalArgumentException(
          "Invalid YAML file: " + yamlFile + " (must exist and be readable)");
    }
    return yamlFile;
  }

  private boolean isValidFile(String path) {
    File f = new File(path);
    return f.exists() && f.canRead() && path.endsWith(".yaml");
  }

  /* --project: the spec the project already has (or the one --spec names): build.yaml, else Rules.mk, else a scan */
  private void resolveProject() {
    File root = new File(projectRoot);
    if (!root.isDirectory()) throw new IllegalArgumentException("--project is not a directory: " + projectRoot);
    if (specName != null) {
      File spec = new File(root, specName);
      try {
        if (!spec.getCanonicalPath().startsWith(root.getCanonicalPath() + File.separator)) {
          throw new IllegalArgumentException("--spec must name a file inside the --project folder: " + specName);
        }
      } catch (java.io.IOException e) {
        throw new IllegalArgumentException("--spec cannot be resolved: " + specName);
      }
      if (!spec.isFile()) throw new IllegalArgumentException("--spec file not found in the project: " + specName);
      yamlFile = spec.getPath();
    } else if (new File(root, "build.yaml").isFile()) yamlFile = new File(root, "build.yaml").getPath();
    else if (new File(root, "Rules.mk").isFile()) tobiRoot = projectRoot;
    else scanRoot = projectRoot;
  }

  /*
   * The MCP server's working directory as its project: a folder with build.yaml or Rules.mk, else the git repository it
   * is in (a client started in a subfolder); never the home folder or a file system root, so a server started
   * elsewhere does not scan or upload a whole home
   */
  static File workingProject(File dir, String home) {
    try {
      File here = dir.getCanonicalFile();
      File project = new File(here, "build.yaml").isFile() || new File(here, "Rules.mk").isFile() ? here : VscodeSetup.gitRoot(here);
      if (project == null || project.getParentFile() == null) return null;
      if (home != null && project.equals(new File(home).getCanonicalFile())) return null;
      return project;
    } catch (java.io.IOException e) {
      return null;
    }
  }

  /*
   * open_project: the MCP server's project from now on (an existing folder, absolute), resolved as --project is.
   * -f / --scan / --from-tobi given at the start are replaced.
   */
  public synchronized void openProject(String folder) {
    if (folder == null || folder.trim().isEmpty()) throw new IllegalArgumentException("Give 'path': the repository's absolute path");
    File dir = new File(folder.trim());
    if (!dir.isAbsolute()) throw new IllegalArgumentException("'path' must be absolute: " + folder);
    if (!dir.isDirectory()) {
      throw new IllegalArgumentException("Not a folder on this machine: " + folder + ". Clone the repository first, then give its absolute path.");
    }
    String before = projectRoot;
    boolean beforeImplicit = projectFromWorkingFolder;
    String[] spec = { yamlFile, scanRoot, tobiRoot };
    try {
      projectRoot = dir.getCanonicalPath();
      projectFromWorkingFolder = false;
      yamlFile = null;
      scanRoot = null;
      tobiRoot = null;
      resolveProject();
    } catch (Exception e) {
      projectRoot = before;
      projectFromWorkingFolder = beforeImplicit;
      yamlFile = spec[0];
      scanRoot = spec[1];
      tobiRoot = spec[2];
      throw e instanceof IllegalArgumentException ? (IllegalArgumentException) e : new IllegalArgumentException(e.getMessage());
    }
  }

  /** --mcp with no project yet (none given, the working directory is not a repository): open_project sets one. */
  public boolean hasProject() {
    return projectRoot != null || yamlFile != null || scanRoot != null || tobiRoot != null;
  }

  public boolean hasScan() {
    return scanRoot != null;
  }

  public String getLibl() {
    return libl;
  }

  public String getCurlib() {
    return curlib;
  }

  public boolean isSsh() {
    return ssh;
  }

  /** {@code --ssh-port}, or 0 when not given. */
  public int getSshPort() {
    return sshPort;
  }

  /** {@code --ssh-key}, or null when not given. */
  public String getSshKey() {
    return sshKey;
  }

  /** {@code --setup-ssh-key}: generate (if needed) and install an SSH public key on the IBM i. */
  public boolean isSetupSshKey() {
    return setupSshKey;
  }

  /** {@code --pase}: PASE shell command to run over SSH, or null. */
  public String getPase() {
    return pase;
  }

  /** {@code --send}: local files to upload into the --pase workspace. */
  public List<String> getSends() {
    return Collections.unmodifiableList(sends);
  }

  /** {@code --get}: workspace-relative files to download after --pase exits 0. */
  public List<String> getGets() {
    return Collections.unmodifiableList(gets);
  }

  /** {@code --timeout} for --pase (seconds), or -1 for the default (900). */
  public int getTimeout() {
    return timeout;
  }

  /** {@code --remote} / {@code --ssh-build}: build on the IBM i over SSH. */
  public boolean isRemote() {
    return remote;
  }

  /** {@code --doctor} / {@code --explain-connection}. */
  public boolean isDoctor() {
    return doctor;
  }

  public boolean isPasswordStdin() {
    return passwordStdin;
  }

  public boolean isStrictHostKey() {
    return strictHostKey;
  }

  /** {@code --password-command}, or null. */
  public String getPasswordCommand() {
    return passwordCommand;
  }

  /** {@code --clean-remote}: delete the IBM i copy after a successful {@code --remote} build. */
  public boolean isCleanRemote() {
    return cleanRemote;
  }

  /** {@code --local-project}: where the project was on the PC that uploaded it (set by {@code --remote}), or null. */
  public String getLocalProject() {
    return localProject;
  }

  /** {@code --download} selection (LIB/OBJ, comma-separated), or null. */
  public String getDownload() {
    return download;
  }

  /** {@code --target} selection (NAME or NAME.TYPE, comma-separated), or null. */
  public String getTarget() {
    return target;
  }

  /** {@code --call} program (LIB/PGM or PGM), or null. */
  public String getCall() {
    return call;
  }

  /** {@code --call-params}: the parameters as JSON, or null. */
  public String getCallParams() {
    return callParams;
  }

  /** {@code --inqmsgry}. */
  public boolean isInqmsgry() {
    return inqmsgry;
  }

  /** {@code --sql}: the query, or null. */
  public String getSql() {
    return sql;
  }

  /** {@code --fetch}: the IFS files in the order they were given (empty when not used). */
  public List<String> getFetches() {
    return Collections.unmodifiableList(fetch);
  }

  /** {@code --srvpgm-from-exports}. */
  public boolean isSrvpgmFromExports() {
    return srvpgmFromExports;
  }

  private static final java.util.Set<Option> LOCAL_ONLY_OPTIONS = java.util.EnumSet.of(
      Option.CODE4I, Option.CONNECTION, Option.SSH, Option.SSH_PORT,
      Option.SSH_KEY, Option.REMOTE, Option.SSH_BUILD, Option.PASSWORD_STDIN, Option.PASSWORD_COMMAND,
      Option.STRICT_HOST_KEY, Option.PROJECT, Option.CLEAN_REMOTE, Option.JSON, Option.LOCAL_PROJECT);
  private static final java.util.regex.Pattern COMMA_OR_SPACE = java.util.regex.Pattern.compile("[,\\s]+");

  private List<String> cachedProtectedLibs;
  private boolean code4iLoaded;
  private Code4iConfig cachedCode4i;

  Code4iConfig code4iConfig() throws Exception {
    if (!code4i) return null;
    if (!code4iLoaded) {
      cachedCode4i = Code4iConfig.load(connection);
      code4iLoaded = true;
    }
    return cachedCode4i;
  }

  /*
   * The arguments for MC running on the IBM i (--remote): the build options as typed, without the connection ones
   * (they only mean something on this PC), and --project pointing at the uploaded copy.
   */
  public List<String> remoteArgs(String remoteProject) {
    List<String> out = new java.util.ArrayList<String>();
    for (int i = 0; i < args.length; i++) {
      String raw = args[i];
      int eq = raw.startsWith("--") ? raw.indexOf('=') : -1;
      Option opt = raw.startsWith("--") ? LONG_OPTIONS.get(eq < 0 ? raw.substring(2) : raw.substring(2, eq))
          : raw.length() == 2 ? SHORT_OPTIONS.get(raw.substring(1)) : null;
      boolean value = opt != null && !opt.isFlag() && eq < 0;
      if (opt == null || !LOCAL_ONLY_OPTIONS.contains(opt)) {
        out.add(raw);
        if (value && i + 1 < args.length) out.add(args[i + 1]);
      }
      if (value) i++;
    }
    List<String> protectedList = getProtectedLibs();
    if (protectedLibs == null && !protectedList.isEmpty()) {  // from MC_PROTECTED_LIBS: the IBM i does not see this PC's environment
      out.add("--protected-libs");
      out.add(String.join(",", protectedList));
    }
    out.add("--project");
    out.add(remoteProject);
    return out;
  }

  private static final java.util.regex.Pattern LIBRARY = java.util.regex.Pattern.compile("[A-Z#@$][A-Z0-9_#@$]{0,9}");

  /* Library names, upper case, of a comma- or space-separated list; IllegalArgumentException names 'what' */
  static List<String> libraryNames(String text, String what) {
    List<String> names = new java.util.ArrayList<String>();
    for (String name : COMMA_OR_SPACE.split(text.trim().toUpperCase(java.util.Locale.ROOT))) {
      if (name.isEmpty()) continue;
      if (!LIBRARY.matcher(name).matches()) throw new IllegalArgumentException(what + ": '" + name + "' is not a library name");
      if (!names.contains(name)) names.add(name);
    }
    return names;
  }

  /**
   * {@code --protected-libs}, else {@code MC_PROTECTED_LIBS}: libraries added to the spec's protectedLibs (never
   * removed from it). Empty when neither is set; a --socket client has none (the server's are the ones that count).
   */
  public List<String> getProtectedLibs() {
    if (socketClient()) return new java.util.ArrayList<String>();
    if (protectedLibs != null) {
      if (cachedProtectedLibs == null) cachedProtectedLibs = libraryNames(protectedLibs, "--protected-libs");
      return new java.util.ArrayList<String>(cachedProtectedLibs);
    }
    String env = System.getenv("MC_PROTECTED_LIBS");
    return env == null || env.trim().isEmpty() ? new java.util.ArrayList<String>() : libraryNames(env, "MC_PROTECTED_LIBS");
  }

  /** {@code --single-connection}: the MCP server holds only the build connection. */
  public boolean isSingleConnection() {
    return singleConnection;
  }

  /** {@code --max-sign-ons}: the most sign-ons over the server's life; -1 when there is no limit. */
  public int getMaxSignOns() {
    return maxSignOns;
  }

  /** {@code --no-overwrite}: build's noOverwrite by default; over SSH with --push, a sync that replaces nothing foreign. */
  public boolean isNoOverwrite() {
    return noOverwrite;
  }

  /** {@code --no-initial-sync}: the first session starts with the spec files only. */
  public boolean isNoInitialSync() {
    return noInitialSync;
  }

  /** {@code --read-only}: an MCP server that only reads, for a second IBM i. */
  public boolean isReadOnly() {
    return readOnly;
  }

  /** {@code --max-rows}, or 0 when not given. */
  public int getMaxRows() {
    return maxRows;
  }

  /** {@code --mask-columns}, upper case, or an empty list. */
  public List<String> getMaskColumns() {
    List<String> columns = new java.util.ArrayList<String>();
    if (maskColumns == null) return columns;
    for (String c : maskColumns.split("[,\\s]+")) if (!c.trim().isEmpty()) columns.add(c.trim().toUpperCase());
    return columns;
  }

  private static String readNextFile(String path) {
    try {
      String text = new String(java.nio.file.Files.readAllBytes(new File(path).toPath()), java.nio.charset.StandardCharsets.UTF_8).trim();
      if (text.startsWith("\uFEFF")) text = text.substring(1).trim();  // Windows PowerShell 5.1 writes a BOM
      if (text.isEmpty()) throw new IllegalArgumentException("--next-file is empty: " + path);
      return text;
    } catch (java.io.IOException e) {
      throw new IllegalArgumentException("--next-file cannot be read: " + path);
    }
  }

  /** {@code --next} / {@code --next-file}: the request the repository's window carries on with, or null. */
  public String getNext() {
    return next;
  }

  public String getNextFile() {
    return nextFile;
  }

  public boolean isHelp() {
    return help;
  }

  /* -h / --help anywhere: help wins over everything else, including invalid options */
  public static boolean wantsHelp(String[] args) {
    for (String arg : args) if (arg.equals("-h") || arg.equals("--help")) return true;
    return false;
  }

  public boolean isVersion() {
    return version;
  }

  public boolean isInstallSkills() {
    return installSkills;
  }

  /** {@code --agent} with {@code --install-skills}: the agents to install for (comma-separated), or null for Copilot. */
  public String getAgent() {
    return agent;
  }

  /** {@code --skills-dir} with {@code --install-skills}: the one skills folder to install into, or null for the --agent ones. */
  public String getSkillsDir() {
    return skillsDir;
  }

  public boolean isHostServers() {
    return hostServers;
  }

  public boolean isPrint() {
    return print;
  }

  public boolean isSetupVscode() {
    return setupVscode;
  }

  /** {@code --project} folder, or null. */
  /** {@code --spec}: the YAML in the project folder to use instead of build.yaml, or null. */
  public String getSpecName() {
    return specName;
  }

  public String getProjectRoot() {
    return projectRoot;
  }

  /* A --tool / --script run whose project is the folder it started in (no --project, no open_project): what is only
     for a person watching the project in an editor (.mc/screen.txt) stays out of it */
  public boolean isScriptInWorkingFolder() {
    return projectFromWorkingFolder && (!tools.isEmpty() || script != null);
  }

  public boolean isCode4i() {
    return code4i;
  }

  /** {@code --connection} name, or null to use the only Code for IBM i connection. */
  public String getConnection() {
    return connection;
  }

  public boolean hasTobi() {
    return tobiRoot != null;
  }

  public String getTobiRoot() {
    return tobiRoot;
  }

  public boolean hasFile() {
    return yamlFile != null;
  }

  public String getYamlFile() {
    return requireYamlFile();
  }

  public String getScanRoot() {
    if (scanRoot == null) {
      throw new IllegalArgumentException("Required: --scan <source-root>");
    }
    return scanRoot;
  }

  /** Explicit {@code --base} path, or null to use default {@code mc-base.yaml} under scan root. */
  public String getBaseFile() {
    return baseFile;
  }

  public String getOutputFile() {
    return outputFile;
  }

  public String getLibrary() {
    return library != null ? library : SpecGenerator.DEFAULT_LIBRARY;
  }

  public boolean isGenerateOnly() {
    return generateOnly;
  }

  public BuildSpec getSpecFromYamlFile() {
    return Utilities.deserializeYaml(requireYamlFile());
  }

  public boolean isDryRun() {
    return dryRun;
  }

  public boolean isDebug() {
    return debug;
  }

  public boolean isVerbose() {
    return verbose;
  }

  public boolean isClean() {
    return clean;
  }

  public boolean isDiff() {
    return diff;
  }

  public boolean isNoMigrate() {
    return noMigrate;
  }

  /** {@code --deployed-only}: with --since / --diff, dependents whose object is not in the library are left out. */
  public boolean isDeployedOnly() {
    return deployedOnly;
  }

  /** {@code --since} git ref, or null for a full (or --diff) build. */
  public String getSince() {
    return since;
  }

  /** {@code --import} selection (LIB, LIB/SRCPF, LIB/SRCPF/MBR, comma-separated), or null. */
  public String getImportSelection() {
    return importSelection;
  }

  public boolean isKeepGoing() {
    return keepGoing;
  }

  public boolean isMcp() {
    return mcp;
  }

  /*
   * Scripts: --tool / --script run an MCP server in this process over their requests (as --mcp --batch); --socket
   * without --mcp is the client of a --mcp --socket server. "-" values are read here, before the checks that use them.
   */
  private boolean validateScripting() {
    boolean requests = !tools.isEmpty() || script != null;
    if (tools.size() > 0 && script != null) throw new IllegalArgumentException("Use either --tool or --script");
    /* what would read stdin: only one may */
    Map<String, Boolean> stdinUsers = new LinkedHashMap<String, Boolean>();
    stdinUsers.put("--password-stdin", passwordStdin);
    stdinUsers.put("--sql -", Stdio.dash(sql));
    stdinUsers.put("--call-params -", Stdio.dash(callParams));
    stdinUsers.put("--args-file -", toolArgsFromStdin.contains(true));
    stdinUsers.put("--script -", Stdio.dash(script));
    stdinUsers.put("the MCP requests", stdinIsProtocol() || clientReadsStdin());
    stdinUsers.values().removeIf(used -> !used);
    if (stdinUsers.size() > 1 || toolArgsFromStdin.indexOf(true) != toolArgsFromStdin.lastIndexOf(true)) {
      throw new IllegalArgumentException("Only one input can come from stdin: " + String.join(", ", stdinUsers.keySet()));
    }
    if (Stdio.dash(outputFile) && (fetch.size() != 1)) throw new IllegalArgumentException("-o - (stdout) goes with one --fetch path");
    sql = Stdio.text(sql);
    callParams = Stdio.text(callParams);
    for (String[] tool : tools) {
      tool[1] = Stdio.text(tool[1]);
      if (tool[1] == null) continue;
      JsonNode parsed;
      try {
        parsed = Mappers.json().readTree(tool[1]);
      } catch (Exception e) {
        parsed = null;
      }
      if (parsed == null || !parsed.isObject()) throw new IllegalArgumentException("--tool " + tool[0] + ": its arguments are a JSON object, e.g. '{\"statement\":\"VALUES 1\"}'");
    }
    if (requests && mcp && socket != null) throw new IllegalArgumentException("--tool / --script go to a --socket server from a client: leave out --mcp");
    if (requests && socket == null) {
      if (mcp) throw new IllegalArgumentException("--tool / --script run the server themselves: leave out --mcp (or use --mcp --socket and a client)");
      mcp = true;
    }
    if (requests) batch = true;
    if (!tools.isEmpty()) rpc = true;
    if (socketClient()) {
      if (deployedOnly) {
        throw new IllegalArgumentException("--deployed-only goes with a command-line build; to a --socket server, build and "
            + "plan take deployedOnly in --args-json");
      }
      Set<Option> serverOnly = EnumSet.copyOf(given);
      serverOnly.retainAll(SOCKET_SERVER_ONLY);
      if (!serverOnly.isEmpty()) {
        throw new IllegalArgumentException("--socket without --mcp is the client of a running --mcp --socket server: "
            + names(serverOnly) + (serverOnly.size() == 1 ? " goes" : " go") + " on the server's start. A client takes " + names(SOCKET_CLIENT_ONLY) + ", "
            + names(SOCKET_EITHER));
      }
      return true;
    }
    Set<Option> clientCall = EnumSet.copyOf(given);
    clientCall.retainAll(SOCKET_CLIENT_CALL);
    if (!clientCall.isEmpty()) {
      throw new IllegalArgumentException(names(clientCall) + (clientCall.size() == 1 ? " goes" : " go") + " on a client call: --socket <path> without --mcp, to a "
          + "running --mcp --socket server");
    }
    if (readyFd >= 0 && socket == null) throw new IllegalArgumentException("--ready-fd goes with --mcp --socket");
    if ((rpc || batch || exitOnEof != null || drainTimeout >= 0) && !mcp) {
      throw new IllegalArgumentException("--rpc, --batch, --exit-on-eof and --drain-timeout go with --mcp, --tool, --script or --socket");
    }
    if (failFast && !batch) {
      throw new IllegalArgumentException("--fail-fast goes with --batch (or --tool / --script), or on a --socket client "
          + "call: --socket <path> --fail-fast");
    }
    if (confirm && !batch && socket == null) {
      throw new IllegalArgumentException("--confirm goes with --batch (or --tool / --script), or on a --mcp --socket "
          + "server as every client's default");
    }
    return false;
  }

  /* --long names, comma-separated, in the catalog's order */
  private static String names(Set<Option> options) {
    List<String> names = new ArrayList<String>();
    for (Option opt : options) names.add(opt.longName != null ? "--" + opt.longName : "-" + opt.shortName);
    return String.join(", ", names);
  }

  /* stdin carries the MCP requests: a server on stdio that has no --tool / --script requests of its own */
  private boolean stdinIsProtocol() {
    return mcp && socket == null && tools.isEmpty() && (script == null || Stdio.dash(script));
  }

  /* A --socket client with no requests of its own to send (--tool, --script, --wait-ready, --shutdown): it sends stdin's */
  public boolean clientReadsStdin() {
    return socketClient() && tools.isEmpty() && script == null && !waitReady && !shutdown;
  }

  /** {@code --socket} without {@code --mcp}: the client of a running {@code --mcp --socket} server. */
  public boolean socketClient() {
    return socket != null && !mcp;
  }

  /** {@code --tool}: tool names and their arguments as JSON (null: none). */
  public List<String[]> getTools() {
    return tools;
  }

  public String getScript() {
    return script;
  }

  public String getSocket() {
    return socket;
  }

  public int getReadyFd() {
    return readyFd;
  }

  public boolean isRpc() {
    return rpc;
  }

  public boolean isBatch() {
    return batch;
  }

  public boolean isFailFast() {
    return failFast;
  }

  public boolean isConfirm() {
    return confirm;
  }

  /** {@code --wait-ready}: a --socket client first waits for the server's start-up. */
  public boolean isWaitReady() {
    return waitReady;
  }

  /** {@code --shutdown}: a --socket client ends the server after its requests. */
  public boolean isShutdown() {
    return shutdown;
  }

  /** {@code --exit-on-eof}: drain, abort, or null for the default. */
  public String getExitOnEof() {
    return exitOnEof;
  }

  /** {@code --drain-timeout} seconds, -1 for the default. */
  public int getDrainTimeout() {
    return drainTimeout;
  }

  /** {@code --push} IFS directory, or null when sources are already on the IBM i. */
  public String getPush() {
    return push;
  }

  /** {@code --json} report path, or null when no report is requested. */
  public String getJsonReport() {
    return jsonReport;
  }

  public static String getUsage() {
    StringBuilder sb = new StringBuilder();
    sb.append("Usage: java -jar MasterCompiler.jar (-f <YAML> | --scan <root> | --from-tobi <root> | --project <dir> | --mcp --ssh) [options]")
        .append("\n");
    for (Option opt : Option.values()) {
      sb.append("  ");
      if (opt.shortName != null && opt.longName != null) {
        sb.append("-").append(opt.shortName).append(", --").append(opt.longName);
      } else if (opt.shortName != null) {
        sb.append("-").append(opt.shortName);
      } else {
        sb.append("--").append(opt.longName);
      }
      if (opt.kind == Kind.VALUE) {
        sb.append(" <value>");
      }
      sb.append("\t").append(opt.description).append("\n");
    }
    sb.append("--socket server (--mcp --socket <path>) takes ").append(names(SOCKET_SERVER_ONLY))
        .append(" and the connection options (--code4i, --ssh-port, --max-sign-ons, ...)\n");
    sb.append("--socket client (--socket <path>) takes ").append(names(SOCKET_CLIENT_ONLY)).append("\n");
    sb.append("Both take ").append(names(SOCKET_EITHER)).append(": on the server, every client's default (--fail-fast there with --batch)");
    return sb.toString();
  }
}
