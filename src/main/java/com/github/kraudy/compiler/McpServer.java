package com.github.kraudy.compiler;

import java.io.File;
import java.io.PrintStream;
import java.nio.file.Files;
import java.nio.file.NoSuchFileException;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.SQLException;
import java.sql.Timestamp;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.LinkedHashMap;
import java.util.TreeSet;
import java.util.concurrent.ConcurrentHashMap;
import java.util.function.BiFunction;
import java.util.regex.Pattern;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import com.github.kraudy.compiler.CompilationPattern.ParamCmd;
import com.github.kraudy.compiler.CompilationPattern.SysCmd;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.ibm.as400.access.AS400;
import com.ibm.as400.access.AS400JDBCDataSource;
import com.ibm.as400.access.IFSFile;

import io.github.theprez.dotenv_ibmi.IBMiDotEnv;

/*
 * MCP server over stdio ({@code --mcp}): newline-delimited JSON-RPC on stdin/stdout,
 * logs on stderr. One IBM i connection (one job) stays open across tool calls, so
 * builds skip the connect cost and the library list and joblog carry over.
 * The spec is re-read on every call, so source and spec edits are picked up.
 *
 * Tools: build, plan, impact, clean, joblog.
 */
public class McpServer {
  private static final Logger logger = LoggerFactory.getLogger(McpServer.class);
  private static final String DEFAULT_PROTOCOL = "2025-06-18";
  private static final String DEST_DESCRIPTION = "Instead of name: where on this PC (project-relative or absolute; a "
      + "folder: the file goes in it under its default name), its folders made, e.g. out/app.savf. Replaces a file there "
      + "(replaced: true). Outside the project folder only with confirm: true; never into a .git or ~/.ssh, ~/.gnupg, "
      + "~/.aws, ~/.kube";
  private static final String DOWNLOAD_CONFIRM = "Only for a dest outside the project folder: false (default) shows "
      + "where it would write and what it replaces, nothing downloaded; true writes there, after the user agreed "
      + "(logged in .mc/downloads.log)";

  private final ArgParser parser;
  private final ObjectMapper mapper = Mappers.json();
  private final ObjectMapper pretty = Mappers.prettyNonNullJson();
  private PrintStream protocolOut;
  private volatile RpcChannel channel;  // the client being served: answers go to it

  /* volatile: another call's thread reads them while a run_command's thread holds the lane (ifs_read meanwhile) */
  private volatile AS400 system;
  private volatile Connection connection;
  private Timestamp lastJoblog;
  private final HostConnections connections;  // every connection to the IBM i: status shows them
  /* sql, checkRows and the job monitor: one connection, its library list changed in place (unless routed to the build one) */
  private final ReadConnection read;

  /* --read-only: a server for another IBM i that only reads (ReadOnlyConnections), limited to these libraries */
  private final boolean readOnlyMode;
  private final List<String> readLibs;
  private final int maxRows;
  private final List<String> mask;
  private final java.util.concurrent.Callable<AS400> connector;  // in-process read-only server: its own system
  private ReadOnlyConnections.Router router;  // MC on the PC: calls for read-only connections
  private SignOnGuard.Target signOn;  // the password sign-on this server makes (null on the IBM i: its own job)

  /*
   * Tool calls run on threads of their own, so build_status, whats_running and cancel answer at once, even while a
   * build or another call is busy. Calls that use the build connection take turns (the lane); while a build runs
   * they are refused instead of waiting behind it.
   */
  static final Set<String> NEVER_QUEUED = new HashSet<String>(java.util.Arrays.asList("build_status", "whats_running", "cancel"));
  static final Set<String> READS_ELSEWHERE = new HashSet<String>(java.util.Arrays.asList("sql", "find_object", "find_source"));
  /* With no project open (--mcp started outside a repository), only these answer; the rest say how to open one */
  static final Set<String> WITHOUT_PROJECT = new HashSet<String>(java.util.Arrays.asList("status", "open_project", "sql",
      "find_object", "find_source", "joblog", "spool", "build_status", "whats_running", "cancel", "screen_open", "screen",
      "screen_send", "screen_close", "ifs_read", "ifs_list"));
  /* Tools that change something (the IBM i, or a file a confirmed dest replaces anywhere on this PC): MCP's destructive hint */
  static final Set<String> DESTRUCTIVE = new HashSet<String>(java.util.Arrays.asList("build", "clean", "clean_remote",
      "call_program", "copy_rows", "upload_file", "cancel", "run_command", "debug_program", "screen_open", "screen_send",
      "download_file", "download_object", "sql", "import_source", "inventory"));
  /* The tools whose schema has confirm: --confirm fills a missing one only there (a test keeps this the schemas') */
  static final Set<String> CONFIRMED = new HashSet<String>(Arrays.asList("clean", "clean_remote", "inventory",
      "import_source", "sql", "copy_rows", "call_program", "debug_program", "upload_file", "download_file",
      "download_object", "run_command", "screen_open", "cancel"));
  /* A tool whose file goes on this PC: its dest checked before it runs (an error, or a preview when outside the project) */
  static final Map<String, BiFunction<JsonNode, File, ObjectNode>> BEFORE_ON_PC = new LinkedHashMap<String, BiFunction<JsonNode, File, ObjectNode>>();
  static {
    BEFORE_ON_PC.put("sql", ResultFiles::before);
    BEFORE_ON_PC.put("import_source", ImportDest::before);
    BEFORE_ON_PC.put("inventory", ResultFiles::before);
  }
  static final String NO_PROJECT = "No project is open: MasterCompiler started outside a repository. Clone the repository "
      + "(git clone ...), then call open_project with its absolute path; or start the client in the repository folder.";
  /* What a tool that needs a project says without one: the general text, and why for some */
  static final Map<String, String> NO_PROJECT_WHY = new HashMap<String, String>();
  static {
    NO_PROJECT_WHY.put("inventory", " An inventory is saved in the project's .mc/inventory, where clean and inventory "
        + "since read it: one taken right after open_project is a true before, since MC's own files (its jar, the "
        + "project copy) are never listed.");
  }

  static String noProject(String tool) {
    return NO_PROJECT + NO_PROJECT_WHY.getOrDefault(tool, "");
  }

  static final String CAPABILITIES = "capabilities";
  /* The system property naming MC's own folder on the IBM i (<home>/mc), which inventories leave out */
  static final String OWN_FOLDER = "mc.own";
  static final int DEFAULT_BUILD_WAIT = 20;
  static final int DEFAULT_COMMAND_WAIT = 60;  // a run_command still running then answers running, and goes on
  /* Read on the read-only connection while a build or run_command holds the build job (unless it is the same one) */
  static final Set<String> IFS_READS = new HashSet<String>(Arrays.asList("ifs_read", "ifs_list"));
  static final int MAX_WAIT = 120;
  private final java.util.concurrent.ExecutorService workers = java.util.concurrent.Executors.newCachedThreadPool(r -> {
    Thread t = new Thread(r, "mc-call");
    t.setDaemon(true);
    return t;
  });
  private final java.util.concurrent.Semaphore lane = new java.util.concurrent.Semaphore(1, true);
  private final Object screenLock = new Object();
  private volatile String laneCall;  // the call using the build connection now, and since when
  private volatile long laneSince;
  private volatile BuildProgress lastBuild;
  private volatile BuildProgress commandRun;  // the last run_command: whats_running shows it, cancel stops it
  private volatile BuildProgress startingCommand;  // the one startCommand hands to runCommand on its thread
  private boolean orphansChecked;
  private volatile ArrayNode orphanedJobs;  // OrphanJobs: what an ended MC left running, said by status
  private volatile boolean objectsChanged;  // a build ran since the last call_program: its job may hold old activations
  private final Set<String> shownWarnings = java.util.concurrent.ConcurrentHashMap.newKeySet();  // source warnings already answered
  private final java.util.Map<String, BuildProgress> builds = java.util.Collections.synchronizedMap(
      new java.util.LinkedHashMap<String, BuildProgress>() {
        @Override protected boolean removeEldestEntry(java.util.Map.Entry<String, BuildProgress> eldest) { return size() > 10; }
      });
  private volatile JobWatch jobWatch;     // looks at the build job from a connection of its own
  private volatile String buildJob;       // the build connection's job
  private volatile boolean connectionGone; // ENDJOB ended the build job: reconnect at the next call

  public McpServer(ArgParser parser) {
    this.parser = parser;
    this.readOnlyMode = parser != null && parser.isReadOnly();
    this.readLibs = new java.util.ArrayList<String>();
    if (readOnlyMode && parser.getLibl() != null) {
      for (String lib : parser.getLibl().trim().toUpperCase().split("\\s+")) if (!lib.isEmpty()) readLibs.add(lib);
    }
    if (readOnlyMode && readLibs.isEmpty()) throw new IllegalArgumentException("--read-only needs --libl: the libraries it may read");
    this.maxRows = parser != null ? parser.getMaxRows() : 0;
    this.mask = parser != null ? parser.getMaskColumns() : new java.util.ArrayList<String>();
    this.connector = null;
    this.connections = new HostConnections(readOnlyMode ? HostConnections.Mode.READ_SERVER
        : parser != null && parser.isSingleConnection() ? HostConnections.Mode.SINGLE : HostConnections.Mode.SHARED);
    this.connections.tallyTo(System.getProperty("mc.opens"));  // started by an SSH MCP server: its sign-on count
    this.read = new ReadConnection(() -> SqlTools.readCallConnection(system), connections);
  }

  private McpServer(List<String> libraries, int maxRows, List<String> mask, java.util.concurrent.Callable<AS400> connector) {
    this.parser = null;
    this.readOnlyMode = true;
    this.readLibs = libraries;
    this.maxRows = maxRows;
    this.mask = mask;
    this.connector = connector;
    this.connections = new HostConnections(HostConnections.Mode.READ_SERVER);
    this.read = new ReadConnection(() -> SqlTools.readCallConnection(system), connections);
  }

  /* A read-only server in this process (a read-only connection over the host servers) */
  static McpServer readOnly(List<String> libraries, int maxRows, List<String> mask, java.util.concurrent.Callable<AS400> connector,
      SignOnGuard.Target signOn) {
    McpServer server = new McpServer(libraries, maxRows, mask, connector);
    server.signOn = signOn;
    return server;
  }

  /* One tool call, for the router: the tool result */
  JsonNode call(String tool, JsonNode arguments) throws Exception {
    ObjectNode params = mapper.createObjectNode();
    params.put("name", tool);
    params.set("arguments", arguments);
    return callTool(params);
  }

  private volatile ObjectNode cachedToolsList;
  private String appliedLiblHooks;

  void close() {
    if (router != null) router.close();
    if (!readOnlyMode) ScreenTools.closeAll();
    disconnect();
    workers.shutdown();
  }

  /* Serves its clients (stdin, the --tool / --script requests, or --socket clients) until they end; the exit code */
  public int serve() throws Exception {
    /* stdout is the protocol channel: everything else (logback, libraries) goes to stderr */
    protocolOut = new PrintStream(System.out, true, "UTF-8");
    System.setOut(System.err);
    MasterCompiler.quietLogs(parser.isVerbose());
    /* each connection opened, reopened or kept with a new library list: some systems limit sign-ons */
    for (Class<?> c : new Class<?>[] { HostConnections.class, ReadConnection.class }) {
      McLogging.setLevel(c, org.slf4j.event.Level.INFO);
    }
    SecretPrompt.sender(this::sendLine);
    if (parser.getMaxSignOns() >= 0) SignOnBudget.limit(parser.getMaxSignOns());
    if (SignOnBudget.fromPc()) SignOnBudget.askPc(this::sendLine);  // started by an SSH MCP server that keeps the budget
    if (!readOnlyMode) ScreenTools.systemCcsid(this::screenCcsidForScreens);
    if (!readOnlyMode) ScreenTools.specLibraryList(this::libraryListForScreens);
    if (!readOnlyMode) ScreenTools.jobQuery(this::rowsForScreens);
    if (!IBMiDotEnv.isIBMi()) TrustStores.warnIfNone();
    logger.info("MasterCompiler MCP server ready");
    try {
      return RpcChannel.serve(parser, protocolOut, this::session);
    } finally {
      close();
    }
  }

  /* One client: its requests until its input ends and they are answered */
  private void session(RpcChannel client) throws Exception {
    channel = client;
    SecretPrompt.client(mapper.createObjectNode());  // this client's capabilities come with its initialize
    RpcChannel.Message message;
    while ((message = client.next()) != null) handle(message.node);
    if (client.stdio() || client.shutdownAsked()) awaitWork(client);  // its input ended, or it ends the server: running work first
  }

  /* The input ended (--exit-on-eof drain): a build or run_command still running ends before the connection closes */
  private void awaitWork(RpcChannel client) throws InterruptedException {
    for (BuildProgress work : new BuildProgress[] { lastBuild, commandRun }) {
      long left = client.drainLeft();
      if (work == null || !work.isRunning() || left <= 0) continue;
      logger.info("Input ended: waiting for {} to end before closing the connection (--drain-timeout)", work.id);
      work.awaitFinish(left);
    }
  }

  private void handle(JsonNode request) {
    JsonNode id = request.get("id");
    String method = request.path("method").asText("");
    JsonNode params = request.path("params");

    if (SecretPrompt.answer(request)) return;  // the client's answer to MC's own request (elicitation)
    if (SignOnBudget.answer(request)) return;  // the SSH MCP server's answer: may MC sign on once more
    if (id == null) return;  // notification (notifications/initialized, cancelled, ...)

    /* Each tool call on its own thread: the next request is read at once */
    if ("tools/call".equals(method) && !readOnlyMode) {
      workers.execute(() -> {
        try {
          sendResult(id, callTool(params));
        } catch (Exception e) {
          logger.error("Request failed: " + method, e);
          sendError(id, -32603, e.toString());
        }
      });
      return;
    }
    try {
      switch (method) {
        case "initialize":   sendResult(id, initialize(params)); break;
        case "ping":         sendResult(id, mapper.createObjectNode()); break;
        case "tools/list":   sendResult(id, toolsList()); break;
        case "tools/call":   sendResult(id, callTool(params)); break;
        default:             sendError(id, -32601, "Method not found: " + method + toolHint(method));
      }
    } catch (Exception e) {
      logger.error("Request failed: " + method, e);
      sendError(id, -32603, e.toString());
    }
  }

  /* A method that is one of the tools' names: how to call it (here a method names a tool only with --rpc / --script) */
  private String toolHint(String method) {
    for (JsonNode tool : toolsList().path("tools")) {
      if (tool.path("name").asText().equals(method)) {
        return " (" + method + " is a tool: call it with tools/call {\"name\":\"" + method + "\"}, or pass --rpc, with which "
            + "(as in a --script) a method may name a tool)";
      }
    }
    return "";
  }

  /* Answers that need no IBM i (the SSH proxy gives them while it is still connecting); null for the rest */
  JsonNode localResult(String method, JsonNode params) {
    switch (method) {
      case "initialize": return initialize(params);
      case "ping":       return mapper.createObjectNode();
      case "tools/list": return toolsList();
      case "tools/call": return CAPABILITIES.equals(params.path("name").asText("")) ? capabilities(params.path("arguments")) : null;
      default:           return null;
    }
  }

  /* capabilities: what MC does for a need, from the catalog and these tools; no connection, no project */
  private ObjectNode capabilities(JsonNode args) {
    try {
      List<String> needs = new ArrayList<String>();  // needs, or need given as a list: each one checked
      for (String key : new String[] { "need", "needs" }) {
        if (args.path(key).isArray()) for (JsonNode n : args.get(key)) needs.add(n.asText(""));
        else if (key.equals("needs") && args.hasNonNull(key)) needs.add(args.get(key).asText(""));
      }
      if (!needs.isEmpty() && args.path("need").isTextual()) needs.add(0, args.get("need").asText());
      JsonNode tools = toolsList().path("tools");
      Capabilities catalog = Capabilities.load();
      return toolResult(pretty.writeValueAsString(needs.isEmpty() ? catalog.answer(args.path("need").asText(""), tools, !readOnlyMode, mapper)
          : catalog.answer(needs, tools, !readOnlyMode, mapper)), false);
    } catch (JsonProcessingException e) {
      return toolResult(e.getMessage(), true);
    }
  }

  /* The capabilities tool: the first one listed, so a client that shows only names still sees it */
  private ObjectNode capabilitiesTool() {
    ObjectNode schema = mapper.createObjectNode();
    schema.put("type", "object");
    ObjectNode props = schema.putObject("properties");
    props.putObject("need").put("type", "string").put("description", "What you want to do, "
        + "in plain words (English or Spanish), e.g. \"save objects into a save file and download it\". Left out: the "
        + "whole index");
    props.putObject("needs").put("type", "array").put("description", "Several needs checked in one call, e.g. each item "
        + "of a wishlist or of feedback: each answered in short (what MC has for it, how, coverage, limits)")
        .putObject("items").put("type", "string");
    return tool(CAPABILITIES, "What MasterCompiler already does for a need: the tool and its arguments (or the CLI "
        + "option or spec key), an example, and whether MC covers it fully, partly or not, with its limits. Before "
        + "proposing a feature, writing a wishlist or feedback about MC, check each item here (needs: the whole list in "
        + "one call): an item MC already has is not a wish. Call it too before saying MC lacks something or scripting "
        + "around MC. Answers at once, without an IBM i connection or a project.", schema);
  }

  private ObjectNode initialize(JsonNode params) {
    SecretPrompt.client(params);
    ObjectNode result = mapper.createObjectNode();
    result.put("protocolVersion", params.path("protocolVersion").asText(DEFAULT_PROTOCOL));
    result.putObject("capabilities").putObject("tools");
    ObjectNode info = result.putObject("serverInfo");
    info.put("name", "mastercompiler");
    info.put("version", MasterCompiler.version());
    JsonNode here = toolsList().path("tools");
    Capabilities catalog = Capabilities.load();
    if (readOnlyMode) {
      result.put("instructions", catalog.opening(here) + " This server reads another IBM i, read only: the libraries "
          + readLibs + ". Nothing is built, written or run there. The IBM i password never goes in the chat; after an "
          + "authentication error, do not retry: follow the error's steps.\nWhat it does (capabilities has the arguments "
          + "and an example of each):\n" + catalog.index(here, false));
      return result;
    }
    result.put("instructions", catalog.opening(here) + " " +
        (specName() != null ? "Builds IBM i objects from the MasterCompiler spec " + specName() + ". "
            : "Builds IBM i objects from a repository. " + NO_PROJECT + " ") +
        "Call plan to see what would compile, build to compile (errors come back with file, line, " +
        "column, message id and severity; severity 20 and up stop a compile), impact to see what " +
        "depends on an object. A build that takes longer than its 'wait' returns a buildId: tell the user what runs " +
        "and for how long, follow it with build_status, look at a job that does not move with whats_running, and stop " +
        "it with cancel (after the user agreed). Before a call that can take long, say what it runs and about how long. " +
        "Call joblog for the IBM i job's recent messages. Before the first build of a session, " +
        "call status and plan and show the user the current library and the targets; build once they agree. Tools that " +
        "write or stop (clean, call_program, debug_program, run_command, copy_rows, upload_file, screen_open, cancel) first show a preview: call them with confirm: true only " +
        "after the user agreed. The IBM i password never goes in the chat: in VS Code the user types it in VS Code's prompt; " +
        "in a terminal client it comes from IBMI_PASSWORD_COMMAND or IBMI_PASSWORD_FILE in the server entry's env; after an " +
        "authentication error, do not retry: follow the error's steps." + pendingRequest()
        + "\nWhat MC already does (capabilities has the arguments and an example of each):\n" + catalog.index(here, true));
    return result;
  }

  /* A request saved by --setup-vscode --next in another window: tell the agent it is waiting */
  private String pendingRequest() {
    try {
      File prompt = new File(projectDir(), VscodeSetup.CONTINUE_PROMPT);
      if (!prompt.isFile()) return "";
      return " A request from the MasterCompiler setup is waiting in " + VscodeSetup.CONTINUE_PROMPT
          + " (the user runs it with /mastercompiler-continue): offer to carry it on, and delete that file once done.";
    } catch (Exception e) {
      return "";
    }
  }

  private ObjectNode toolsList() {
    if (cachedToolsList != null) return cachedToolsList;
    if (readOnlyMode) {
      cachedToolsList = readOnlyToolsList();
      return cachedToolsList;
    }
    ObjectNode result = mapper.createObjectNode();
    ArrayNode tools = result.putArray("tools");
    tools.add(capabilitiesTool());

    tools.add(tool("build",
        "Compile targets on the IBM i. With 'files' or 'since' only the targets whose sources " +
        "(or /copy members) changed are built, plus everything that depends on them (deployedOnly: only the dependents " +
        "whose object is in the library); with 'targets' exactly those " +
        "(e.g. the targets and dependents impact listed); with none of them, every target is built. Returns the build report: per target status, command, compile errors " +
        "(file, line, column, id, severity, message) and joblog; hook messages apart (hookJoblog), failedAt " +
        "(compile, hook, tests, timeout, cancelled, protectedLibs), tests: each RUCALLTST hook's RPGUnit result as JSON " +
        "(counts, each failing test with its message and statement), and timeouts: hooks past their timeout with their " +
        "job's status, call stack, locks and messages. A failed target does not stop the build: everything that does " +
        "not depend on it is still built, its dependents are reported as blocked. Waits up to 'wait' seconds (20): a " +
        "build still running then returns its buildId and where it is (stage, target, command, seconds); follow it with " +
        "build_status. One build at a time; while it runs, other tools that use the build job are refused (sql, find_object and find_source " +
        "on a read-only 'connection' still answer).",
        buildSchema()));
    tools.add(tool("plan",
        "Dry run of build: which targets would compile, in order, and with which commands. " +
        "Nothing is compiled. Same 'files' / 'since' / 'targets' selection as build, deployedOnly included (leftOut lists " +
        "what it leaves out).",
        selectionSchema()));

    ObjectNode impact = mapper.createObjectNode();
    impact.put("type", "object");
    ObjectNode object = impact.putObject("properties").putObject("object");
    object.put("type", "string");
    object.put("description", "A target as plan and build name it (ARTICLE, SRV_BASE36.MODULE, LIB/NAME or the full key "
        + "curlib.ARTICLE.pf.dds), or a source or copybook file (BASE36_H, qrpgleref/base36_h.rpgleinc, QRPGLEREF,BASE36_H): "
        + "then the targets that compile it or copy it in, and their dependents");
    ((ObjectNode) impact.get("properties")).putObject("deployedOnly").put("type", "boolean").put("description",
        "true: leave out the targets whose object is not in the library (sourceOnly)");
    impact.putArray("required").add("object");
    tools.add(tool("impact",
        "Everything that would have to be rebuilt if this object changed: the targets that depend " +
        "on it, directly or transitively, in build order. Reads the sources, then checks the library: sourceOnly lists "
        + "the targets whose object is not there (never built, or deleted), presenceUnknown the SQL objects it cannot "
        + "tell. bindingDirectories: the binding directories that list it, apart from dependents (the change does not need them rebuilt; a build by files or since still recreates them). "
        + "build and plan by files or since take deployedOnly too: the same dependents, plus the binding directories in the library. "
        + "Compiles nothing.",
        impact));

    ObjectNode open = mapper.createObjectNode();
    open.put("type", "object");
    ObjectNode openProps = open.putObject("properties");
    openProps.putObject("path").put("type", "string").put("description",
        "Absolute path of the repository on this machine (clone it first)");
    openProps.putObject("sync").put("type", "boolean").put("description", "Over SSH. true (default): MC on the IBM i "
        + "starts with the sources uploaded. false: only the spec files go up at its start, so sql, find_object, inventory, "
        + "run_command and status can check the IBM i first (status: sync.wouldUpload, sync.notOurs); the first call that reads the sources "
        + "uploads the rest");
    open.putArray("required").add("path");
    tools.add(tool("open_project",
        "Open or switch the project (repository) the other tools work on. Needed when MasterCompiler started outside a "
        + "repository (status says 'no project'); with a project open it switches, once no call is running. Over SSH "
        + "the next call uploads the new project's sources (sync: false: the spec files only, the rest with the first "
        + "call that reads them).",
        open));

    ObjectNode clean = mapper.createObjectNode();
    clean.put("type", "object");
    ObjectNode confirm = clean.putObject("properties").putObject("confirm");
    confirm.put("type", "boolean");
    confirm.put("description", "false (default): only list what would be deleted. true: delete, after the user agreed to that list");
    ((ObjectNode) clean.get("properties")).putObject("formerTargets").put("type", "boolean").put("description",
        "true: instead of the current targets, the objects MC built for targets the spec no longer has (plan and build "
        + "list them in formerTargets)");
    tools.add(tool("clean",
        "Delete this project's objects from the current library, e.g. to remove a demo. Only when the user asks. "
        + "First call it without confirm: it lists the target objects that exist there and deletes nothing. Show "
        + "that list to the user (it includes any object with a target's name and type, even one MC did not build) "
        + "and call again with confirm: true only if they agree. Also removes those objects' EVFEVENT members, and the source "
        + "members MC's builds created for them (DDS and OPM sources: membersWouldRemove / membersRemoved; never a member "
        + "MC did not create or that changed since). Only the current library. With "
        + "formerTargets: true it deletes the objects MC built for targets taken out of the spec instead. With since: "
        + "an inventory's name, it deletes what is new in the current library (and the inventory's IFS folder) since that "
        + "inventory instead: objects and source members new or created again (existedBefore names those there before), "
        + "files and empty folders new, only this user's; members there before and rewritten since (EVFEVENT) are listed "
        + "in changedSince, not deleted. Confirmed, stillNewSince lists what is still new after it.",
        clean));
    ((ObjectNode) clean.get("properties")).putObject("since").put("type", "string").put("description",
        "The name of an inventory taken with save: what is new since it (objects created since, also by hooks, called "
        + "programs or a dump; members; files in its IFS folder) instead of the targets");
    ObjectNode keepList = ((ObjectNode) clean.get("properties")).putObject("keep");
    keepList.put("type", "array");
    keepList.putObject("items").put("type", "string");
    keepList.put("description", "With since: entries of the preview to leave alone, as it lists them (\"VATDEF *FILE\", "
        + "\"QRPGSRC(A)\", a path): new since the inventory but not this session's");

    ObjectNode inventory = mapper.createObjectNode();
    inventory.put("type", "object");
    ObjectNode invProps = inventory.putObject("properties");
    invProps.putObject("library").put("type", "string").put("description", "Library to list (default: the current "
        + "library); " + Inventory.NO_LIBRARY + ": only the ifs folder, no library and no sign-on for it");
    invProps.putObject("ifs").put("type", "string").put("description", "An IFS folder to list too (absolute; over SSH: "
        + "MC on the IBM i lists it, without following symbolic links, up to " + Inventory.MAX_FILES + " files and as many folders)");
    invProps.putObject("save").put("type", "string").put("description", "Save it under this name in .mc/inventory/, for clean since");
    invProps.putObject("since").put("type", "string").put("description", "Alone: a saved inventory's name; lists what is "
        + "new since it in what it listed (library, folder) and deletes nothing, e.g. to check a cleanup");
    invProps.putObject("from").put("type", "string").put("description", "Alone (with offset, limit): page through a "
        + "saved inventory as it was saved, without taking a new one");
    invProps.putObject("offset").put("type", "integer").put("description", "Paging: the first entry of each list in the answer (default 0)");
    invProps.putObject("limit").put("type", "integer").put("description", "Paging: entries per list in the answer (default "
        + Inventory.PAGE + "; 0: the counts only); counts has every list's size, more what is left, and save keeps everything");
    ObjectNode invLists = invProps.putObject("lists");
    invLists.put("type", "array").put("description", "Only these lists in the answer (and in the file, with format), "
        + "named as counts names them: objects, members, changedMembers, files, folders (ifs.files / ifs.folders: only "
        + "the folder's), e.g. [\"objects\"] for a library's objects as csv; save still keeps everything");
    invLists.putObject("items").put("type", "string");
    ObjectNode invColumns = invProps.putObject("columns");
    invColumns.put("type", "array").put("description", "With format: only these columns, in this order, some of "
        + Inventory.ROW_COLUMNS + ", e.g. [\"name\", \"type\", \"attribute\"] (default: list, unless one list was "
        + "asked, and the columns some entry has)");
    invColumns.putObject("items").put("type", "string");
    ObjectNode invFormat = invProps.putObject("format");
    invFormat.put("type", "string");
    invFormat.putArray("enum").add("csv").add("json").add("md");
    invFormat.put("description", "Write every entry (not paged) to .mc/results/<file> (or dest) on this PC: a row per "
        + "object, member, file or folder, its list first (not when lists names one), and the columns some entry has "
        + "(or columns); the answer has the counts");
    invProps.putObject("file").put("type", "string").put("description", "With format: the file name in .mc/results (default: inventory and the time)");
    invProps.putObject("dest").put("type", "string").put("description", "With format, instead of file: " + DEST_DESCRIPTION.substring("Instead of name: ".length()));
    invProps.putObject("confirm").put("type", "boolean").put("description", "Only for a dest outside the project folder: "
        + "false (default) shows where it would write; true writes there, after the user agreed");
    invProps.putObject("bom").put("type", "boolean").put("description", "format csv: true (default) starts the file with "
        + "the UTF-8 byte order mark Excel needs; false leaves it out");
    tools.add(tool("inventory",
        "What a library holds now (objects with type, attribute, owner and creation time; source members with their "
        + "creation and change times) and, with ifs, what a folder holds (files and folders); library " + Inventory.NO_LIBRARY
        + " lists only the folder. Take one with save before a session and clean since: that name afterwards deletes only "
        + "what the session added (hooks, called programs and dumps included), after a preview; inventory since: that "
        + "name lists it without deleting. Answers are paged (counts, more, offset); format writes them all to a file. "
        + "MC's own folders (its jar and project copy, the project's .mc) are never listed: they come and go with MC, so "
        + "an inventory taken after MC started is a true before. Reads only on the IBM i (format with a dest writes a file on this PC).",
        inventory));
    if (parser.isSsh()) {
      ObjectNode cleanRemote = mapper.createObjectNode();
      cleanRemote.put("type", "object");
      ObjectNode cleanRemoteProps = cleanRemote.putObject("properties");
      cleanRemoteProps.putObject("confirm").put("type", "boolean").put("description",
          "false (default): only say what would be deleted. true: delete, after the user agreed");
      cleanRemoteProps.putObject("since").put("type", "string").put("description", "An inventory's name (inventory "
          + "save: before the session): first delete what is new since it, as clean since does (objects and members in the "
          + "current library, files in the inventory's IFS folder, only this user's), while MC still runs there; if that "
          + "fails nothing else is deleted");
      ObjectNode cleanRemoteKeep = cleanRemoteProps.putObject("keep");
      cleanRemoteKeep.put("type", "array");
      cleanRemoteKeep.putObject("items").put("type", "string");
      cleanRemoteKeep.put("description", "With since: entries of its preview to leave alone, as it lists them");
      tools.add(tool("clean_remote",
          "Delete MasterCompiler's own files on the IBM i (IFS, not objects): this project's uploaded copy under "
          + "<home>/mc and MC's jar, e.g. at the end of a trial. Only when the user asks. MC there is stopped first; the "
          + "jar stays while another MC server (another project) still runs from it. The next tool that needs the IBM i "
          + "uploads both again (about 10 MB). Objects in the library stay: clean deletes those, or since: an inventory "
          + "name ends the session in one call (what it added, then MC's files). The answer is the check: what is "
          + "still new since the inventory (sinceClean.stillNewSince) and what is left of MC (remains), so no call "
          + "(which would upload MC again) is needed after it. First call without "
          + "confirm and show the user what would go; call again with confirm: true only if they agree.",
          cleanRemote));
    }

    ObjectNode find = mapper.createObjectNode();
    find.put("type", "object");
    ObjectNode findProps = find.putObject("properties");
    objectsProperty(findProps);
    connectionProperty(findProps);
    find.putArray("required").add("objects");
    tools.add(tool("find_source",
        "Where the IBM i says objects were compiled from: source file members (ILE programs: per bound module), "
        + "stream files, binder source, and the /COPY members they include. Use it for programs, service programs "
        + "and files the project uses but does not build (the 'external' list of plan with showExternal: true), e.g. to read the "
        + "parameters of a called program. Flags members changed after the compile (changed_since_compile) and "
        + "missing ones. Reads only.",
        find));

    ObjectNode imp = mapper.createObjectNode();
    imp.put("type", "object");
    ObjectNode impProps = imp.putObject("properties");
    objectsProperty(impProps);
    ObjectNode members = impProps.putObject("members");
    members.put("type", "string");
    members.put("description", "Instead of (or besides) objects: source members, comma-separated: LIB/SRCPF/MBR, "
        + "LIB/SRCPF/PREFIX* or LIB/SRCPF");
    ObjectNode into = impProps.putObject("into");
    into.put("type", "string");
    into.putArray("enum").add("reference").add("repo");
    impProps.putObject("refresh").put("type", "boolean")
        .put("description", "into repo: overwrite files already in the project with the IBM i's current members (default "
        + "false: kept); with dest: the files already in dest too");
    impProps.putObject("dest").put("type", "string").put("description", "A folder on this PC the reference copies go to "
        + "as well, by the same paths (<LIB>/<SRCPF>/...), project-relative or absolute; a file already there stays "
        + "unless refresh: true. Not with into: repo. Outside the project folder only with confirm: true; never into a "
        + ".git or ~/.ssh, ~/.gnupg, ~/.aws, ~/.kube");
    impProps.putObject("flat").put("type", "boolean").put("description", "With dest: true copies the files into dest by "
        + "name alone, without the <LIB>/<SRCPF>/ folders (a second file of a name is not copied: notCopiedToDest)");
    impProps.putObject("confirm").put("type", "boolean").put("description", "Only for a dest outside the project folder: "
        + "false (default) shows where the sources would go, nothing imported; true imports and copies them there, after the user agreed");
    ObjectNode dry = impProps.putObject("dryRun");
    dry.put("type", "boolean");
    dry.put("description", "true: check what exists and list the files it would write (wouldWrite, notImported); write nothing");
    into.put("description", "reference (default): read-only copies under .mc/sources/<LIB>/<SRCPF>/ (git-ignored, "
        + "never built). repo: into the project as <SRCPF>/<OBJECT>.<type>.<srctype>, so the next build compiles "
        + "it into the current library; only when the user wants to change that object. Existing files are kept.");
    ObjectNode sqlSchema = mapper.createObjectNode();
    sqlSchema.put("type", "object");
    ObjectNode sqlProps = sqlSchema.putObject("properties");
    sqlProps.putObject("statement").put("type", "string")
        .put("description", "One SELECT, VALUES or WITH query. Unqualified names resolve through the spec's library list");
    sqlProps.putObject("maxRows").put("type", "integer")
        .put("description", "Rows to return. Without format: default " + SqlTools.DEFAULT_ROWS + ", at most " + SqlTools.MAX_ROWS
        + ". With format: at most " + SqlTools.FILE_MAX_ROWS + ". A read-only connection's maxRows caps both");
    sqlProps.putObject("maxColumns").put("type", "integer")
        .put("description", "Columns to return without format (default " + SqlTools.DEFAULT_COLUMNS + "); with format the file has them all");
    ObjectNode format = sqlProps.putObject("format");
    format.put("type", "string");
    format.putArray("enum").add("csv").add("json").add("md").add("inserts");
    format.put("description", "Write the whole result to .mc/results/<file> instead of the chat (every column, exact values, "
        + "maxRows up to " + SqlTools.FILE_MAX_ROWS + "): csv, json, md (a table), or inserts (INSERT statements with typed "
        + "literals, e.g. for a test's setUp). The answer gives the file and the first rows");
    sqlProps.putObject("file").put("type", "string")
        .put("description", "With format: the file name in .mc/results (default: the table or 'result', and the time)");
    sqlProps.putObject("dest").put("type", "string").put("description", "With format, instead of file: " + DEST_DESCRIPTION.substring("Instead of name: ".length()));
    sqlProps.putObject("confirm").put("type", "boolean").put("description", "Only for a dest outside the project folder: "
        + "false (default) shows where it would write, nothing run; true runs the query and writes there, after the user agreed");
    sqlProps.putObject("bom").put("type", "boolean").put("description", "format csv: true (default) starts the file with "
        + "the UTF-8 byte order mark Excel needs; false leaves it out (scripts, other tools)");
    sqlProps.putObject("table").put("type", "string")
        .put("description", "format inserts: the table the statements insert into (default: the query's only FROM table, unqualified)");
    ObjectNode generated = sqlProps.putObject("generated");
    generated.put("type", "string");
    generated.putArray("enum").add("omit").add("keep");
    generated.put("description", "format inserts: columns Db2 generates (identity, row change timestamp, ROWID, row begin / "
        + "end, generated expressions) are left out (omit, default); keep: identity values kept, with OVERRIDING SYSTEM VALUE");
    sqlProps.putObject("set").put("type", "object")
        .put("description", "With format: columns replaced on the system read, by SQL expressions over the row, e.g. "
        + "{\"COL2\": \"'TEST'\"} (quote strings); for inserts, masked columns must be");
    connectionProperty(sqlProps);
    sqlSchema.putArray("required").add("statement");
    tools.add(tool("sql",
        "Read-only Db2 for i query on the IBM i: table rows, catalog views (QSYS2.SYSCOLUMNS2, SYSTABLES, "
        + "OBJECT_STATISTICS, PROGRAM_INFO, ...). The connection is opened read only, so only SELECT / VALUES / WITH "
        + "run; it has the spec's library list (system naming: LIB/TABLE or LIB.TABLE). Without format, long values are "
        + "cut at " + SqlTools.MAX_VALUE_CHARS + " characters (cutValues names each one: row, column, full length); "
        + "with format, the file has every column and exact values.",
        sqlSchema));

    ObjectNode findObj = mapper.createObjectNode();
    findObj.put("type", "object");
    ObjectNode findObjProps = findObj.putObject("properties");
    findObjProps.putObject("name").put("type", "string").put("description", "Object name, e.g. CUSTMAST");
    findObjProps.putObject("type").put("type", "string").put("description", "Object type, e.g. *FILE, *PGM (default: any)");
    connectionProperty(findObjProps);
    findObj.putArray("required").add("name");
    tools.add(tool("find_object",
        "Every library holding an object (only those you have some authority to), which one the spec's library list "
        + "resolves to (resolvesTo: its system part first, as *LIBL searches), and of a file whether you may read its data "
        + "(authorized). Use it before reading or changing anything named without a library.",
        findObj));

    ObjectNode findExp = mapper.createObjectNode();
    findExp.put("type", "object");
    ObjectNode findExpProps = findExp.putObject("properties");
    findExpProps.putObject("symbol").put("type", "string")
        .put("description", "Exported procedure or data name, e.g. CALCTAX (as in CPD5D02 'Definition not found for symbol')");
    findExpProps.putObject("serviceProgram").put("type", "string")
        .put("description", "Instead of a symbol: list everything this service program (NAME or LIB/NAME) exports");
    findExpProps.putObject("program").put("type", "string").put("description", "Instead: a program or service program "
        + "(NAME, LIB/NAME, or with its type: LIB/NAME *SRVPGM): what it is bound to (modules, service programs with what "
        + "each exports; QSYS's not listed)");
    findExpProps.putObject("symbols").put("type", "array").put("description", "With program: its imports (procedure or "
        + "data names, from the binder listing or the prototypes it calls): which bound service program resolves each")
        .putObject("items").put("type", "string");
    tools.add(tool("find_export",
        "Who exports a symbol: service programs on the spec's library list, the binding directories there that list them, "
        + "and project sources that export it. Use it on binder errors (CPD5D02, CPD5D03). With program: what a program "
        + "is bound to, and with symbols which bound service program resolves each import (the catalog views MC reads "
        + "list exports, not a program's imports).",
        findExp));

    ObjectNode compareSchema = mapper.createObjectNode();
    compareSchema.put("type", "object");
    ObjectNode compareProps = compareSchema.putObject("properties");
    compareProps.putObject("object").put("type", "string").put("description", "Object: NAME (library list) or LIB/NAME");
    compareProps.putObject("type").put("type", "string").put("description", "Object type, e.g. *PGM (default: *PGM *SRVPGM *MODULE *FILE *CMD)");
    compareProps.putObject("connection").put("type", "string")
        .put("description", "The read-only connection to compare with (connections.readOnly in the spec; default: the only one)");
    compareSchema.putArray("required").add("object");
    tools.add(tool("compare",
        "The same object on the build system and on a read-only connection side by side: library, create and change "
        + "timestamps, and per bound module the source member, the source change timestamp its compile recorded and the "
        + "module's create timestamp, with the differences listed. Answers \"does the other system run the source I "
        + "changed?\". Reads only.",
        compareSchema));

    ObjectNode copySchema = mapper.createObjectNode();
    copySchema.put("type", "object");
    ObjectNode copyProps = copySchema.putObject("properties");
    copyProps.putObject("connection").put("type", "string")
        .put("description", "The read-only connection to read from (connections.readOnly in the spec; default: the only one)");
    copyProps.putObject("from").put("type", "string").put("description", "Table there: LIB/TABLE (one of its libraries) or TABLE");
    copyProps.putObject("where").put("type", "string").put("description", "Which rows (SQL condition, run there)");
    copyProps.putObject("set").put("type", "object")
        .put("description", "Columns replaced there by SQL expressions, e.g. {\"COL2\": \"'TEST'\"} (quote strings); masked columns must be");
    copyProps.putObject("to").put("type", "string").put("description", "Table in the current library (default: the same name as from)");
    copyProps.putObject("deleteWhere").put("type", "string")
        .put("description", "Optional: delete these rows from the target first, so copying again gives the same rows");
    copyProps.putObject("confirm").put("type", "boolean")
        .put("description", "false (default): show what would be copied. true: copy, after the user agreed");
    copySchema.putArray("required").add("from");
    tools.add(tool("copy_rows",
        "Copy rows from a table on a read-only connection into a table of the current library on the build system, "
        + "with their exact values (no retyping, no rounding). 'set' replaces columns on the other system, so replaced "
        + "values (e.g. personal data) never leave it; columns the connection masks must be replaced. Never writes to a "
        + "protectedLibs library or outside the current library. First call without confirm and show the user the rows "
        + "and statements; call again with confirm: true only if they agree. Confirmed copies are logged in .mc/copies.log.",
        copySchema));

    ObjectNode statusSchema = mapper.createObjectNode();
    statusSchema.put("type", "object");
    statusSchema.putObject("properties").putObject("wait").put("type", "boolean").put("description",
        "Over SSH: true waits until MasterCompiler started on the IBM i (5/5 ready) and answers its full status, or "
        + "the start-up error; false (default) answers at once with the stage it is at");
    tools.add(tool("status",
        "MasterCompiler's version, the IBM i user, current library and library list the tools use (after the spec's "
        + "library settings), the project folder and spec, protectedLibs; over SSH also the host and the start-up stage. "
        + "hostConnections: every connection to the IBM i (build, read-only, monitor, copy, command, files), its job, "
        + "when it was opened, how often it was opened and why (each open is a sign-on). Call it first when something looks off.",
        statusSchema));

    ObjectNode callSchema = mapper.createObjectNode();
    callSchema.put("type", "object");
    ObjectNode callProps = callSchema.putObject("properties");
    callProps.putObject("program").put("type", "string").put("description", "Program the project builds, in the current library");
    ObjectNode callParams = callProps.putObject("parameters");
    callParams.put("type", "array");
    callParams.putObject("items").put("type", "object");
    callParams.put("description", "In order: {type: char, length, value} | {type: varchar, length (the payload capacity the program declares, in bytes; required), prefix: 2|4 (bytes of the length, default 2), value} "
        + "(an RPG VARCHAR, e.g. a JSON text) | {type: packed|zoned, digits, decimals, value} | "
        + "{type: int, bytes: 2|4|8, value}. No value: blanks / zero are passed in (every parameter is input and output). A data structure (e.g. a fixed-length message) is one char "
        + "parameter of its full length");
    ObjectNode checkRows = callProps.putObject("checkRows");
    checkRows.put("type", "array");
    ObjectNode checkItem = checkRows.putObject("items");
    checkItem.put("type", "object");
    ObjectNode checkProps = checkItem.putObject("properties");
    checkProps.putObject("sql").put("type", "string").put("description", "A SELECT over the rows the call works on (up to 1000 rows)");
    checkProps.putObject("key").put("type", "array").put("description", "Columns that identify a row, e.g. [\"COL1\"]")
        .putObject("items").put("type", "string");
    checkRows.put("description", "Up to 5 queries run before and after the call: the answer lists the rows inserted, deleted "
        + "and changed (column: [before, after]). Without confirm they run once, to check them");
    callProps.putObject("confirm").put("type", "boolean")
        .put("description", "false (default): show what would run and which files the program can change. true: run it, after the user agreed");
    callSchema.putArray("required").add("program");
    tools.add(tool("call_program",
        "Run a program this project builds (in the current library) with typed parameters and return the parameters as the "
        + "program left them, its success and messages, to check logic right after a build. Refused when the program can "
        + "write to a file in a protectedLibs library (or when it writes files and the spec sets no protectedLibs). First "
        + "call without confirm and show the user what it would do; call again with confirm: true only if they agree.",
        callSchema));

    ObjectNode debugSchema = callSchema.deepCopy();
    ObjectNode debugProps = (ObjectNode) debugSchema.get("properties");
    ObjectNode breakpoints = debugProps.putObject("breakpoints");
    breakpoints.put("type", "array");
    ArrayNode breakItem = breakpoints.putObject("items").putArray("anyOf");
    breakItem.addObject().put("type", "integer");
    ObjectNode breakObject = breakItem.addObject();
    breakObject.put("type", "object");
    ObjectNode breakProps = breakObject.putObject("properties");
    breakProps.putObject("line").put("type", "integer");
    breakProps.putObject("module").put("type", "string");
    breakObject.putArray("required").add("line");
    breakpoints.put("description", "Up to " + ProgramDebugger.MAX_BREAKS + " lines of the program's source file to stop at: "
        + "[12, 40], or [{\"line\": 12, \"module\": \"MOD1\"}] for a program of several modules. A line without a "
        + "statement (blank, comment) is reported as not set");
    ObjectNode debugVars = debugProps.putObject("variables");
    debugVars.put("type", "array");
    debugVars.putObject("items").put("type", "string");
    debugVars.put("description", "Up to " + ProgramDebugger.MAX_VARS + " variable names to show at each stop (DS.SUBFIELD and "
        + "ARR(3) too; a data structure shows each subfield)");
    debugProps.putObject("maxHits").put("type", "integer").put("description",
        "Stops per breakpoint (default 10, up to 50); after that the program runs on without stopping there");
    debugSchema.withArray("required").add("breakpoints").add("variables");
    tools.add(tool("debug_program",
        "Run a program this project builds like call_program, stopping at source lines: at each stop the variables are read "
        + "and the program goes on by itself; returns call_program's answer plus stops [{module, line, hit, variables}]. "
        + "Same refusals and preview as call_program; display file programs are refused (debug those with STRDBG in "
        + "screen_open). The program needs a debug view (DBGVIEW *SOURCE or *ALL, MC's default). The values are the "
        + "program's memory, production data too. First call without confirm and show the user; confirm: true only if "
        + "they agree. The first run creates the helper program MCDBG in the current library (refused when it is in "
        + "protectedLibs). A call that times out ends its job and loses its stops.",
        debugSchema));

    ObjectNode spoolSchema = mapper.createObjectNode();
    spoolSchema.put("type", "object");
    ObjectNode spoolProps = spoolSchema.putObject("properties");
    spoolProps.putObject("file").put("type", "string").put("description", "Spooled file name (RPGUNIT, QPJOBLOG, a compile "
        + "listing's name). Left out: list the newest ones");
    spoolProps.putObject("job").put("type", "string").put("description", "Qualified job name 123456/USER/JOBNAME (default: the newest file of that name)");
    spoolProps.putObject("number").put("type", "integer").put("description", "Spooled file number within the job");
    spoolProps.putObject("startLine").put("type", "integer").put("description", "First line to return (1)");
    spoolProps.putObject("maxLines").put("type", "integer").put("description", "Lines to return (300, up to 2000)");
    spoolProps.putObject("list").put("type", "boolean").put("description", "true: list the files of that name / job instead of reading one");
    tools.add(tool("spool",
        "The signed-on user's own spooled files: without 'file' the newest 30 (name, number, job, pages); with 'file' its "
        + "lines, a page at a time. RPGUnit results already come as JSON in the build report's tests: read the RPGUNIT "
        + "file only when those have just the counts.",
        spoolSchema));

    ObjectNode uploadSchema = mapper.createObjectNode();
    uploadSchema.put("type", "object");
    ObjectNode uploadProps = uploadSchema.putObject("properties");
    uploadProps.putObject("file").put("type", "string").put("description", "A file in the project folder on this PC (e.g. "
        + "target/app.jar), or in a folder of the spec's uploadSources (absolute or project-relative: ../shared/sql/ddl.sql)");
    uploadProps.putObject("to").put("type", "string").put("description", "IFS folder: one of the spec's uploadFolders or below it");
    uploadProps.putObject("name").put("type", "string").put("description", "File name there (default: the same name)");
    uploadProps.putObject("extract").put("type", "boolean").put("description", "true: the file is a .zip, .tar, .tar.gz or "
        + ".tgz; its files and folders go into 'to' (only files and folders, names inside the archive, up to "
        + FileUpload.MAX_ENTRIES + " entries and 512 MB unpacked), each written as a single upload is. Not with 'name'. "
        + "Several files in one preview and one confirm: put them in an archive and extract it");
    uploadProps.putObject("clean").put("type", "boolean").put("description", "With extract: true, delete the files under "
        + "'to' the archive does not have (old content-hashed bundles: main-1A2B.js), once every file of the archive is "
        + "in place; the preview lists them in wouldDelete. Not with a folder of more than " + FileUpload.MAX_ENTRIES + " files");
    uploadProps.putObject("eol").put("type", "string").put("description", "Line ends of text files: lf (CRLF taken out), "
        + "keep (as they are). By default the scripts PASE reads line by line (.sh, .bash, .ksh, .awk, .exp, .mk, "
        + "Makefile) go with LF, where a \\r would be part of the line (a file edited on Windows), and the rest as they are");
    uploadProps.putObject("confirm").put("type", "boolean")
        .put("description", "false (default): show what would be uploaded and what it replaces. true: upload, after the user agreed");
    uploadSchema.putArray("required").add("file").add("to");
    tools.add(tool("upload_file",
        "Upload a file of the project folder or of the spec's uploadSources (folders on the PC beside it: a workspace's "
        + "shared sources) to an IFS folder the spec allows (uploadFolders), or with extract: true unpack an archive "
        + "there (a deploy bundle of SQL and scripts). Text files (sources, SQL, scripts, C/C++/Rust, .exp, .toml, Makefile, ...) are tagged UTF-8, others are copied as they are; scripts PASE reads go with LF line ends (eol). First call without confirm and show "
        + "the user the file, its size and SHA-256 and what it replaces; call again with confirm: true only if they agree. "
        + "Confirmed uploads are logged in .mc/uploads.log.",
        uploadSchema));

    ObjectNode downloadSchema = mapper.createObjectNode();
    downloadSchema.put("type", "object");
    ObjectNode downloadProps = downloadSchema.putObject("properties");
    downloadProps.putObject("path").put("type", "string").put("description", "Absolute path of an IFS stream file (e.g. /home/USER1/probe.bin)");
    downloadProps.putObject("member").put("type", "string").put("description", "Instead of path: a source member, "
        + "LIB/FILE/MEMBER or LIB/FILE(MEMBER); QTEMP is the job run_command runs in (e.g. QTEMP/QSQLSRC/ART801, what "
        + "CRTSQLCI left there). Copied as text in CCSID toCcsid (default 1208, UTF-8), lines ending in LF");
    downloadProps.putObject("toCcsid").put("type", "integer").put("description", "Convert the text to this CCSID "
        + "first (a member: default 1208; a path: only when given, else byte for byte)");
    downloadProps.putObject("dest").put("type", "string").put("description", DEST_DESCRIPTION);
    downloadProps.putObject("confirm").put("type", "boolean").put("description", DOWNLOAD_CONFIRM);
    downloadProps.putObject("name").put("type", "string").put("description", "File name in .mc/results/ (default: the same "
        + "name; a member's: its name in lower case with .txt)");
    tools.add(tool("download_file",
        "Copy an IFS stream file to the project's .mc/results/ (or dest) on this PC, byte for byte (no CCSID conversion): a binary "
        + "probe output, a dump, a save file in a stream file. With member (a source member, QTEMP's too) or toCcsid, "
        + "MC's IBM i job first copies it as text into a stream file in that CCSID (CPYTOSTMF / CPY) and deletes that copy "
        + "after the download. Returns bytes, SHA-256 and the local path. Over SSH it uses the open connection (no new "
        + "sign-on). Reads only on the IBM i, besides that copy.",
        downloadSchema));

    ObjectNode readSchema = mapper.createObjectNode();
    readSchema.put("type", "object");
    ObjectNode readProps = readSchema.putObject("properties");
    readProps.putObject("path").put("type", "string").put("description", "Absolute path of an IFS stream file, e.g. "
        + "/home/USER1/app/build.log or /home/USER1/app/include/app.h");
    readProps.putObject("startLine").put("type", "integer").put("description", "First line, from 1 (default 1)");
    readProps.putObject("maxLines").put("type", "integer").put("description", "Lines to return (default " + IfsFiles.LINES
        + ", up to " + IfsFiles.MAX_LINES + "; " + IfsFiles.MAX_CHARS / 1024 + " KB of text at most: next says where to go on)");
    readProps.putObject("tail").put("type", "integer").put("description", "Instead of startLine: the last lines, e.g. 50 "
        + "for the end of a log");
    readSchema.putArray("required").add("path");
    tools.add(tool("ifs_read",
        "Read lines of an IFS stream file as text, in one string: a log, a header, a script, the output a PASE command "
        + "redirected. The bytes are taken as UTF-8 when they are valid UTF-8, whatever CCSID the file is tagged with (a "
        + "PASE > redirect writes UTF-8 into a file tagged EBCDIC), else in the tag's CCSID; decodedAs says which. Files "
        + "over " + IfsFiles.WINDOW / (1024 * 1024) + " MB: their first part, or their last with tail. Symbolic links are followed (linkTo). Reads only; no "
        + "sign-on of its own (download_file brings the whole file to the PC).",
        readSchema));
    ObjectNode listSchema = mapper.createObjectNode();
    listSchema.put("type", "object");
    ObjectNode listProps = listSchema.putObject("properties");
    listProps.putObject("path").put("type", "string").put("description", "Absolute path of an IFS folder (or of one file: "
        + "then that file alone)");
    listProps.putObject("limit").put("type", "integer").put("description", "Entries to return (default " + IfsFiles.ENTRIES
        + ", up to " + IfsFiles.MAX_ENTRIES + ")");
    listSchema.putArray("required").add("path");
    tools.add(tool("ifs_list",
        "List an IFS folder, one level: each entry's name, type (file, dir, link), size, CCSID tag, mode (755), owner "
        + "and when its data changed. Reads only (inventory lists a folder's whole tree, to compare later).",
        listSchema));

    ObjectNode objectSchema = mapper.createObjectNode();
    objectSchema.put("type", "object");
    ObjectNode objectProps = objectSchema.putObject("properties");
    objectProps.putObject("object").put("type", "string").put("description", "LIB/OBJ, e.g. MYLIB/CUSTMAST; a generic "
        + "name (MYLIB/ORD*) or MYLIB/*ALL saves every object of the types that matches");
    objectProps.putObject("objects").put("type", "array").put("description", "Instead of object: several objects of one "
        + "library into one save file, e.g. [\"MYLIB/ORD100\", \"MYLIB/ORDSRV\"] (up to " + ObjectDownload.MAX_OBJECTS + "); "
        + "with " + ObjectDownload.EACH + ": a save file each, of any library")
        .putObject("items").put("type", "string");
    objectProps.putObject("type").put("type", "string").put("description", "Object types to save, e.g. *FILE, *DTAARA, "
        + "or several: \"*FILE *DTAARA\"; *ALL for every object of that name (default " + ObjectDownload.DEFAULT_TYPES + ")");
    objectProps.putObject("dest").put("type", "string").put("description", DEST_DESCRIPTION);
    objectProps.putObject("confirm").put("type", "boolean").put("description", DOWNLOAD_CONFIRM);
    objectProps.putObject(ObjectDownload.EACH).put("type", "boolean").put("description", "With objects: true saves each "
        + "object into its own save file, all into dest (a folder) or .mc/results/, in one call (as the CLI's --download); "
        + "the objects may be of several libraries, a generic name or *ALL is each object it matches. Each file is named by "
        + "the object's own type, looked up first: LIB_OBJ.savf, LIB_OBJ.TYPE.savf when that name is there with several "
        + "of the types; notFound lists what is not there. false (default): all in one save file");
    objectProps.putObject("dataCompression").put("type", "string").put("description", "SAVOBJ DTACPR: one of "
        + ObjectDownload.COMPRESSION + " (default: SAVOBJ's); *NO keeps the save file's bytes the same for the same objects");
    objectProps.putObject("name").put("type", "string").put("description", "File name in .mc/results/ (default "
        + "LIB_OBJ.savf; LIB_A+B.savf for objects, LIB_-ALL.savf for *ALL; with types LIB_OBJ.FILE.savf)");
    tools.add(tool("download_object",
        "Save an object (a program, a file with its data, a data area, ...), several objects of one library, or a "
        + "library's *ALL into one save file and copy that to the project's .mc/results/ (or dest) on this PC: the raw objects as "
        + "the IBM i stores them, restored with RSTOBJ. MC's job saves "
        + "it (SAVOBJ ... UPDHST(*NO): its save history stays as it was) into a save file in QTEMP, copies that into a "
        + "stream file and deletes both after the download. Needs the authority SAVOBJ needs (owner or *OBJEXIST); a "
        + "*FILE in use by another job may be refused, and it cannot be updated while it is saved. Up to 512 MB. Over SSH "
        + "it uses the open connection (no new sign-on). Returns bytes, SHA-256 and the local path. One call does what "
        + "DLTF, CRTSAVF, SAVOBJ, download_file and DLTF would: the save file is MC's own in QTEMP (no name to clear "
        + "first), deleted even when a step fails.",
        objectSchema));

    ObjectNode runSchema = mapper.createObjectNode();
    runSchema.put("type", "object");
    ObjectNode runProps = runSchema.putObject("properties");
    runProps.putObject("command").put("type", "string").put("description", "One CL command as you would type it, e.g. "
        + "SBMJOB CMD(CALL PGM(PGM1)) JOB(JOB1) or ENDJOB JOB(123456/USER1/JOB1) OPTION(*CNTRLD)");
    runProps.putObject("confirm").put("type", "boolean")
        .put("description", "false (default): show what would run. true: run it, after the user agreed");
    runProps.putObject("ignoreErrors").put("type", "array").put("description", "Message ids that end the command as "
        + "expected, like MONMSG: when every escape message it ended with is one of them it succeeds (ignored, "
        + "ignoredError), e.g. [\"CPF2105\"] for DLTF of a file that may not be there. Never a cancel")
        .putObject("items").put("type", "string");
    runProps.putObject("pase").put("type", "boolean").put("description", "true: command is a PASE shell line (e.g. "
        + "cd /home/USER1/app && gzip -dc app.tar.gz | tar xf -), run by " + QshOutput.PASE_SHELL + " -c in MC's job "
        + "through QSH, so its pipes are PASE pipes (Qshell's between PASE programs can hang); output and exitStatus as "
        + "for QSH. No CL quoting needed");
    runProps.putObject("timeout").put("type", "integer").put("description", "Seconds the command may run (default: no "
        + "limit). Past it the job is looked at (status, call stack, locks, joblog: timedOut) and the command stopped "
        + "(cancel, then ENDJOB if it does not end), as a hook's timeout");
    runProps.putObject("wait").put("type", "integer").put("description", "Seconds to wait for the answer (default "
        + DEFAULT_COMMAND_WAIT + ", up to " + MAX_WAIT + "). Still running then: the answer says so with a buildId, the "
        + "command goes on; build_status with it brings the answer, whats_running shows the job, cancel stops it");
    runSchema.putArray("required").add("command");
    tools.add(tool("run_command",
        "Run one CL command in MasterCompiler's IBM i job (the build job: this user, the spec's library list), e.g. to "
        + "start or end an application after a deploy (SBMJOB, ENDJOB). Refused when it names a protectedLibs library, or when "
        + "the spec has none, except the display commands that only read (" + String.join(", ",
        new TreeSet<String>(ReadOnlyCommands.COMMANDS.keySet())) + ") written with keywords: their OUTPUT(*PRINT) goes to spool, an OUTFILE(*CURLIB/NAME) or QTEMP; "
        + "nothing else about its effects is checked. First call without confirm and show the user the command; call "
        + "again with confirm: true only if they agree. Returns success and the job's messages; a failure also error (why, "
        + "in one line: the escape message, its diagnostics and, for CRTSQLCI and the other SQL precompilers, the messages "
        + "of the listing they spool, also in listing). It runs on a thread of its own: past wait seconds the answer is "
        + "running with a buildId (build_status brings the end), and the other tools that use the build job answer busy "
        + "at once instead of waiting (ifs_read and ifs_list still answer). QSH / STRQSH: what the Qshell command prints (stdout and stderr: "
        + "a compiler's, a linker's) comes back in output (its last " + QshOutput.LINES + " lines; outputLines says how many "
        + "there were) with exitStatus (or signal / exception), instead of a QPRINT spool; success is the CL command's, exitStatus "
        + "the Qshell command's. Logged in .mc/commands.log.",
        runSchema));

    tools.add(tool("import_source",
        "Copy sources from the IBM i into the project folder, named with MC's conventions (copybooks as "
        + "*.include.*). Takes the objects (it finds their sources and /COPY members like find_source) or source "
        + "members. SQL tables, views and indexes without a member get generated DDL. Returns the files written.",
        imp));

    screenTools(tools);
    buildTools(tools);

    ObjectNode joblog = mapper.createObjectNode();
    joblog.put("type", "object");
    joblog.putObject("properties");
    tools.add(tool("joblog",
        "Joblog messages of the server's IBM i job since the previous joblog call (or since connecting).",
        joblog));
    cachedToolsList = result;
    return result;
  }

  /* A 5250 session on the build system, run from the PC (ScreenTools) */
  private void screenTools(ArrayNode tools) {
    ObjectNode open = mapper.createObjectNode();
    open.put("type", "object");
    ObjectNode openProps = open.putObject("properties");
    openProps.putObject("confirm").put("type", "boolean")
        .put("description", "false (default): say what would open. true: open and sign on, after the user agreed");
    openProps.putObject("port").put("type", "integer").put("description", "Telnet port (default 992, TLS)");
    openProps.putObject("ccsid").put("type", "integer").put("description", "EBCDIC CCSID of the screens (default 37)");
    openProps.putObject("waitSeconds").put("type", "integer").put("description", "How long to wait for a screen (default 30)");
    openProps.putObject("libraryList").put("type", "boolean").put("description", "true (default): after the sign-on, run "
        + "CHGLIBL with the build job's library list (the spec's: --libl / --curlib, Code for IBM i, the spec's library "
        + "hooks) on the first command line, so programs find what the build used (over SSH it first waits for MC to "
        + "start on the IBM i; when the list is not known, nothing is opened). false: the user profile's own (MC there is not "
        + "waited for)");
    rawProperties(openProps);
    tools.add(tool("screen_open",
        "Open an interactive 5250 session (a green screen) on the build system and sign on as the build connection's "
        + "user, to run and check display file programs. Returns the first screen after sign-on. MasterCompiler types "
        + "the password itself (one attempt); another hidden field on the sign-on display (a PASSCODE) is asked of the "
        + "user in a password box. Every screen is also written to .mc/screen.txt, so the user can watch it in "
        + "VS Code. First call without confirm and show the user what it would do; call again with confirm: true only "
        + "if they agree. Ask the user before running commands or programs that change data.",
        open));

    ObjectNode view = mapper.createObjectNode();
    view.put("type", "object");
    ObjectNode viewProps = view.putObject("properties");
    viewProps.putObject("waitSeconds").put("type", "integer")
        .put("description", "While the IBM i is busy, how long to wait for the next screen (default 30)");
    rawProperties(viewProps);
    tools.add(tool("screen",
        "The 5250 session's current screen: numbered lines, cursor, input fields (number, row, col, length, label, "
        + "value) and state (waiting for input, busy, input error).",
        view));

    ObjectNode send = mapper.createObjectNode();
    send.put("type", "object");
    ObjectNode sendProps = send.putObject("properties");
    sendProps.putObject("fields").put("type", "object")
        .put("description", "Values to type, by field number from 'fields' (\"1\") or \"row,col\" inside the field, e.g. "
        + "{\"1\": \"CALL PGM1\"}. Each is a field exit: the rest of the field is cleared; numbers are right-aligned");
    sendProps.putObject("key").put("type", "string")
        .put("description", "Key to press after typing: Enter (default), F1-F24, PageUp, PageDown, Help, Print, Clear, Attn, Reset");
    ObjectNode cursorProp = sendProps.putObject("cursor");
    cursorProp.put("type", "object");
    cursorProp.put("description", "Optional {row, col} to put the cursor before the key (e.g. on a list line for F4 or F2)");
    sendProps.putObject("waitSeconds").put("type", "integer")
        .put("description", "How long to wait for the next screen (default 30)");
    sendProps.putObject("command").put("type", "string")
        .put("description", "One CL command for the screen's command line (===>), instead of fields: typed there when it "
        + "fits (a menu's takes 153 positions), else on the Command Entry display (MasterCompiler calls QCMD first; its "
        + "line takes " + ScreenTools.COMMAND_ENTRY_ROOM + ", and the answer says so in commandEntry). Longer: run_command. "
        + "Goes only with key, waitSeconds, raw and record");
    ObjectNode askProp = sendProps.putObject("ask");
    askProp.put("type", "array");
    askProp.putObject("items").put("type", "string");
    askProp.put("description", "Hidden fields (a PASSCODE, a password) by number or \"row,col\": MasterCompiler asks the "
        + "user for each in a password box and types it; the value never reaches you");
    rawProperties(sendProps);
    tools.add(tool("screen_send",
        "Type into the 5250 screen's input fields (or one CL command on its command line: 'command') and press a key, "
        + "as a user at the terminal; returns the next screen. "
        + "Never pass a hidden (password) field's value: name it in 'ask' and MasterCompiler asks the user for it in a "
        + "password box. Runs as the signed-on user: ask the user before commands or programs that change data.",
        send));

    ObjectNode close = mapper.createObjectNode();
    close.put("type", "object");
    close.putObject("properties");
    tools.add(tool("screen_close",
        "Close the 5250 session. Sign off first (SIGNOFF on a command line, or the program's exit then SIGNOFF) so the job ends. "
        + "Waits up to 15 s and returns the job (number/user/name) with ended: true, or its status and the ENDJOB that ends it.",
        close));
  }

  /* raw and record, on every screen tool that returns a screen */
  private static void rawProperties(ObjectNode props) {
    props.putObject("raw").put("type", "boolean").put("description", "true: also the 5250 data: hostWrites (each record "
        + "the IBM i sent since the last key, hex: GDS header and data) and allFields (every field the host defined, "
        + "input and output-only: attribute byte and its meaning, FFW, protected, modified, value; hidden values never)");
    props.putObject("record").put("type", "boolean").put("description", "true: from now on write every record in and "
        + "every key out to .mc/results/screen-<time>.jsonl (tn5250-rs recording format; the records in are exact, the keys "
        + "out have hidden values as ***); false: stop");
  }

  /* connections.readOnly in the spec: the call reads that IBM i instead */
  private void connectionProperty(ObjectNode props) {
    props.putObject("connection").put("type", "string").put("description", "Optional: a read-only connection of the "
        + "spec (connections.readOnly) to read instead of the build system; only its listed libraries are read");
  }

  /* --read-only: what another IBM i answers; nothing here writes */
  private ObjectNode readOnlyToolsList() {
    ObjectNode result = mapper.createObjectNode();
    ArrayNode tools = result.putArray("tools");
    tools.add(capabilitiesTool());
    ObjectNode sqlSchema = mapper.createObjectNode();
    sqlSchema.put("type", "object");
    ObjectNode sqlProps = sqlSchema.putObject("properties");
    sqlProps.putObject("statement").put("type", "string");
    sqlProps.putObject("maxRows").put("type", "integer");
    sqlProps.putObject("maxColumns").put("type", "integer");
    sqlProps.putObject("format").put("type", "string");
    sqlProps.putObject("set").put("type", "object");
    tools.add(tool("sql", "Read-only query on " + readLibs, sqlSchema));
    ObjectNode findObj = mapper.createObjectNode();
    findObj.put("type", "object");
    findObj.putObject("properties").putObject("name").put("type", "string");
    tools.add(tool("find_object", "Libraries holding an object", findObj));
    ObjectNode find = mapper.createObjectNode();
    find.put("type", "object");
    objectsProperty(find.putObject("properties"));
    tools.add(tool("find_source", "Where objects were compiled from", find));
    ObjectNode info = mapper.createObjectNode();
    info.put("type", "object");
    info.putObject("properties").putObject("object").put("type", "string");
    tools.add(tool("object_info", "An object's create, change and source timestamps (for compare)", info));
    ObjectNode export = mapper.createObjectNode();
    export.put("type", "object");
    export.putObject("properties").putObject("from").put("type", "string");
    tools.add(tool("export_rows", "Rows of a table, typed, for copy_rows on the build system", export));
    ObjectNode status = mapper.createObjectNode();
    status.put("type", "object");
    status.putObject("properties");
    tools.add(tool("status", "Version, user and the libraries read", status));
    return result;
  }

  private void objectsProperty(ObjectNode props) {
    ObjectNode objects = props.putObject("objects");
    objects.put("type", "array");
    objects.putObject("items").put("type", "string");
    objects.put("description", "Objects: NAME (looked up on the library list) or LIB/NAME, optionally followed "
        + "by the type, e.g. \"CUSTSRV *SRVPGM\" as plan's external list (showExternal: true) names them");
  }

  private ObjectNode buildSchema() {
    ObjectNode schema = selectionSchema();
    ((ObjectNode) schema.get("properties")).putObject("wait").put("type", "integer").put("description",
        "Seconds to wait for the build to end (default " + DEFAULT_BUILD_WAIT + ", up to " + MAX_WAIT + "; 0 returns the "
        + "buildId at once). A build still running after that keeps running: follow it with build_status");
    return schema;
  }

  /* build_status, whats_running, cancel: never queued behind a build */
  private void buildTools(ArrayNode tools) {
    ObjectNode status = mapper.createObjectNode();
    status.put("type", "object");
    ObjectNode statusProps = status.putObject("properties");
    statusProps.putObject("buildId").put("type", "string").put("description", "From build (default: the latest build)");
    statusProps.putObject("wait").put("type", "integer").put("description", "Seconds to wait for it to end (default 0, up to "
        + MAX_WAIT + ")");
    tools.add(tool("build_status",
        "Where a build is: running (stage, target, the command running and for how many seconds, its timeout, the job's "
        + "last joblog lines) or ended (the whole build report, as build returns it). Answers at once, even during a build. "
        + "Between calls tell the user what runs; a command whose seconds keep growing with the same joblog may be stuck: "
        + "look with whats_running.",
        status));
    ObjectNode running = mapper.createObjectNode();
    running.put("type", "object");
    running.putObject("properties");
    tools.add(tool("whats_running",
        "What the build job is doing now, from a connection of its own (never queued): the build's stage and command, the "
        + "job's status (RUN, MSGW: waits for a reply, LCKW: waits for a lock, DEQW, TIMW, ...), its call stack (newest "
        + "first), the locks it waits for and the jobs holding them, the message it waits on, and its last joblog lines. "
        + "Also says which tool call is using the build job. Reads only.",
        running));
    ObjectNode cancel = mapper.createObjectNode();
    cancel.put("type", "object");
    ObjectNode cancelProps = cancel.putObject("properties");
    cancelProps.putObject("buildId").put("type", "string").put("description", "The build to stop (default: the running one)");
    cancelProps.putObject("confirm").put("type", "boolean").put("description",
        "false (default): show what would be stopped. true: stop it, after the user agreed");
    tools.add(tool("cancel",
        "Stop the running build on the IBM i: the running command is cancelled, and if it is still running after "
        + JobWatch.CANCEL_GRACE_SECONDS + " s its job is ended (ENDJOB *IMMED; MC reconnects at the next call). Nothing "
        + "else of the build runs (no failure hooks); the report says cancelled. First call without confirm and show the user "
        + "what runs; call again with confirm: true only if they agree. Stopping the call in VS Code does not stop the "
        + "build on the IBM i: this does. With no build running, it stops a run_command that is (a CALL that hangs, "
        + "a MSGW); whats_running shows it.",
        cancel));
  }

  private ObjectNode selectionSchema() {
    ObjectNode schema = mapper.createObjectNode();
    schema.put("type", "object");
    ObjectNode props = schema.putObject("properties");
    ObjectNode files = props.putObject("files");
    files.put("type", "array");
    files.putObject("items").put("type", "string");
    files.put("description", "Changed source files, relative to the spec's directory (or absolute)");
    ObjectNode since = props.putObject("since");
    since.put("type", "string");
    since.put("description", "Git ref: build what changed since it (committed, uncommitted and untracked)");
    ObjectNode targets = props.putObject("targets");
    targets.put("type", "array");
    targets.putObject("items").put("type", "string");
    targets.put("description", "Build exactly these targets, in build order, and nothing else (no dependents): NAME, "
        + "NAME.TYPE (BASE36.SRVPGM; NAME.FILE: any file of that name, DSPF, PF, LF...) or the target keys impact returns. To rebuild a chain, pass impact's targets and "
        + "dependents. Not with files or since");
    props.putObject("deployedOnly").put("type", "boolean").put("description", "With files or since (default false): "
        + "leave out the dependents whose object is not in the library (never built there, or deleted), as impact's "
        + "deployedOnly; the changed targets always build, and a binding directory in the library is recreated. The "
        + "report lists them in leftOut (status skipped). SQL objects, whose presence cannot be told, stay in");
    props.putObject("curlib").put("type", "string").put("description", "This call's current library (CHGCURLIB in the "
        + "build job, after the server's --curlib and the spec's own library list hooks, so it wins): the targets the "
        + "spec names without a library (*CURLIB) are built into it. Targets with a library of their own stay there. "
        + "The job's library list comes back after the call");
    props.putObject("libl").put("type", "string").put("description", "This call's user library list (CHGLIBL), e.g. "
        + "\"APPLIB UTILLIB\": where the sources' files and service programs resolve. It comes back after the call");
    ObjectNode minSeverity = props.putObject("minSeverity");
    minSeverity.put("type", "integer");
    minSeverity.put("description", "Lowest message severity in the report (default 20: errors that stop a compile). "
        + "0 shows everything, including informational messages");
    ObjectNode keepGoing = props.putObject("keepGoing");
    keepGoing.put("type", "boolean");
    keepGoing.put("description", "build only (default true): false stops at the first failed target");
    props.putObject("showSkipped").put("type", "boolean").put("description",
        "true: list the unchanged (skipped) targets too; by default they are only counted");
    props.putObject("replaceMembers").put("type", "boolean").put("description",
        "build only (default false): DDS and OPM sources compile from a source member; one that exists and this "
        + "project's builds did not write (or that changed since) is not replaced: its target fails with failedAt "
        + "replaceMember, and plan warns first. true replaces every such member of this build: only after the user agreed");
    props.putObject("noOverwrite").put("type", "boolean").put("description",
        "build only (default false, true with --no-overwrite): a plan runs first, and when an object the build would "
        + "replace is there and this project did not build it (not in .mc/built-objects.json), nothing runs: the answer "
        + "lists them. plan lists the same objects in wouldReplace");
    props.putObject("globalHooks").put("type", "boolean").put("description",
        "false: leave out the spec's global hooks (before, after, success, failure) this time, all but CHGLIBL, CHGCURLIB "
        + "and CHGCURDIR; the targets' own hooks run (default true). For a quick rebuild of a few targets once a build "
        + "ran them in this session and nothing undid what they set up (copied files, journaling, overrides). The "
        + "report counts them in globalHooksLeftOut");
    props.putObject("showExternal").put("type", "boolean").put("description",
        "true: list the objects the sources use that the project does not build ('external': \"CUSTSRV *SRVPGM\" -> "
        + "the targets using it); by default only externalCount");
    return schema;
  }

  private ObjectNode tool(String name, String description, ObjectNode inputSchema) {
    ObjectNode tool = mapper.createObjectNode();
    tool.put("name", name);
    tool.put("description", description);
    tool.set("inputSchema", inputSchema);
    /* MCP hints: clients can auto-approve read-only tools and confirm destructive ones */
    boolean destructive = !readOnlyMode && DESTRUCTIVE.contains(name);  // a read-only server's tools only read
    ObjectNode annotations = tool.putObject("annotations");
    annotations.put("readOnlyHint", !destructive);
    annotations.put("destructiveHint", destructive);
    annotations.put("openWorldHint", false);
    return tool;
  }

  private ObjectNode callTool(JsonNode params) throws Exception {
    String name = params.path("name").asText("");
    JsonNode args = params.path("arguments");
    if (name.equals(CAPABILITIES)) return capabilities(args);
    if (readOnlyMode) return callReadOnly(name, args);
    if (!parser.hasProject() && !WITHOUT_PROJECT.contains(name)) return toolResult(noProject(name), true);
    if (BEFORE_ON_PC.containsKey(name) && !IBMiDotEnv.isIBMi()) {  // on the IBM i, the PC's side does it
      ObjectNode before = BEFORE_ON_PC.get(name).apply(args, projectDir());
      if (before != null) return before;
    }
    if (ScreenTools.TOOLS.contains(name)) {
      synchronized (screenLock) {
        return ScreenTools.handle(name, args, screenSignOn(), projectDir(), watchFolder(projectDir()));
      }
    }
    try {
      switch (name) {
        case "build_status":  return buildStatus(args);
        case "whats_running": return whatsRunning();
        case "cancel":        return cancel(args);
        case "build":         return startBuild(args);
        case "run_command":
          if (args.path("confirm").asBoolean(false)) return startCommand(args);
          break;
        default:              break;
      }
    } catch (Exception e) {
      logger.error("Tool failed: " + name, e);
      return toolResult(e instanceof IllegalArgumentException ? e.getMessage() : e.toString(), true);
    }
    /* A read for a read-only connection (sql, find_object, find_source with 'connection') does not touch the build
       job: answered during a build too. copy_rows and compare also use the build job: they wait for it */
    BuildProgress running = busyWork();
    if (running != null && canReadAside(name)) return ifsAside(name, args);
    if (running != null && READS_ELSEWHERE.contains(name) && !args.path("connection").asText("").trim().isEmpty()
        && router() != null) {
      try {
        ObjectNode ready = args.isObject() ? (ObjectNode) args : mapper.createObjectNode();
        ObjectNode routed;
        synchronized (router) {
          routed = router.handle(name, ready);
        }
        if (routed != null) return routed;
      } catch (Exception e) {
        logger.error("Tool failed: " + name, e);
        return toolResult(e.getMessage(), true);
      }
    }
    /* The build connection: one call at a time, none while a build runs */
    String busy = enterLane(name);
    if (busy != null) return canReadAside(name) ? ifsAside(name, args) : toolResult(busy, true);  // it became busy meanwhile
    try {
      return callInLane(name, args);
    } finally {
      laneCall = null;
      lane.release();
    }
  }

  /* ifs_read / ifs_list while the build job is busy: on the read-only connection, when it is its own and MC is connected */
  private boolean canReadAside(String name) {
    return IFS_READS.contains(name) && !connections.onBuild(HostConnections.Purpose.READ_ONLY) && system != null;
  }

  private ObjectNode ifsAside(String name, JsonNode args) {
    try {  // reading a log while the job is busy
      IfsFiles.path(args);
      if (signOn != null) SignOnGuard.check(signOn);
      return read.with(c -> ifsTool(name, args, c));  // held until it ends: open_project's close waits for it
    } catch (Exception e) {
      logger.error("Tool failed: " + name, e);
      return toolResult(e instanceof IllegalArgumentException || e instanceof SignOnGuard.Blocked ? e.getMessage() : e.toString(), true);
    }
  }

  /* What holds the build job now: a running build, else a running run_command; null when neither */
  private BuildProgress busyWork() {
    BuildProgress build = lastBuild;
    if (build != null && build.isRunning()) return build;
    BuildProgress command = commandRun;
    return command != null && command.isRunning() ? command : null;
  }

  /* Waits its turn on the build connection; a message instead while a build or a run_command holds it */
  private String enterLane(String name) throws InterruptedException {
    while (true) {
      BuildProgress running = busyWork();
      if (running != null) return busyMessage(running);
      if (lane.tryAcquire(250, java.util.concurrent.TimeUnit.MILLISECONDS)) {
        running = busyWork();
        if (running != null) {
          lane.release();
          return busyMessage(running);
        }
        laneCall = name;
        laneSince = System.currentTimeMillis();
        return null;
      }
    }
  }

  static String busyMessage(BuildProgress running) {
    if (running.tool != null) {
      return "run_command " + running.id + " has held the build job for " + (System.currentTimeMillis() - running.started) / 1000
          + " s (" + (running.command != null ? running.command : running.stage) + "): this tool uses the build job. Follow it "
          + "with build_status (buildId " + running.id + "), see what the job does with whats_running, or stop it with cancel"
          + " after the user agreed. ifs_read and ifs_list still answer.";
    }
    return "Build " + running.id + " is running (" + running.stage + (running.target != null ? ", " + running.target : "")
        + "): this tool uses the build job and waits for it to end. Follow it with build_status, see what the job does "
        + "with whats_running, or stop it with cancel.";
  }

  private ObjectNode callInLane(String name, JsonNode args) throws Exception {
    /* before the last project's read-only connections and sign-on state: they must not keep another one from opening */
    if (name.equals("open_project")) return openProject(args);
    if (router() != null) {
      ObjectNode ready = args.isObject() ? (ObjectNode) args : mapper.createObjectNode();
      ObjectNode routed;
      synchronized (router) {
        routed = router.handle(name, ready);
      }
      if (routed != null) return routed;
      args = ready;
    }
    try {
      if (signOn != null && !name.equals("status")) SignOnGuard.check(signOn);  // no sign-on after a rejection
      switch (name) {
        case "compare":       return compare(args);
        case "copy_rows":     return copyRows(args);
        case "plan":   return build(args, true, null);
        case "impact": return impact(args);
        case "clean":  return clean(args);
        case "inventory": return inventory(args);
        case "joblog": return joblog();
        case "find_source":   return findSource(args);
        case "sql":           return sql(args);
        case "find_object":   return findObject(args);
        case "find_export":   return findExport(args);
        case "status":        return status();
        case "call_program":  return callProgram(args, false);
        case "debug_program": return callProgram(args, true);
        case "import_source": return importSource(args);
        case "spool":         return spool(args);
        case "upload_file":   return uploadFile(args);
        case "download_file": return downloadFile(args);
        case "ifs_read":      return ifsRead(args);
        case "ifs_list":      return ifsList(args);
        case "download_object": return downloadObject(args);
        case "run_command":   return runCommand(args);
        default:       return toolResult("Unknown tool: " + name, true);
      }
    } catch (Exception e) {
      logger.error("Tool failed: " + name, e);
      if (signOn != null && !(e instanceof SignOnGuard.Blocked) && SignOnGuard.failed(signOn, e)) {
        disconnect();
        try {
          SignOnGuard.check(signOn);
        } catch (SignOnGuard.Blocked blocked) {
          return toolResult(blocked.getMessage(), true);
        }
      }
      if (e instanceof SignOnGuard.Blocked) return toolResult(e.getMessage(), true);
      String message = e instanceof CompilerException ? ((CompilerException) e).getFullContext() : e.toString();
      return toolResult(message, true);
    }
  }

  /* MC on the PC (not on the IBM i, where the SSH proxy routes instead): the router for read-only connections */
  private ReadOnlyConnections.Router router() {
    if (router != null || parser == null || IBMiDotEnv.isIBMi()) return router;
    String connected = null;
    try {
      Code4iConfig code4i = MasterCompiler.code4i(parser);
      if (code4i != null) connected = code4i.name;
    } catch (Exception unknown) { /* no Code for IBM i connection: not checked */ }
    SignOnGuard.project(projectDir());
    router = new ReadOnlyConnections.Router(projectDir(), false, connected);
    return router;
  }

  private ObjectNode callReadOnly(String name, JsonNode args) {
    try {
      if (signOn != null && !name.equals("status")) SignOnGuard.check(signOn);
      switch (name) {
        case "sql":          return sql(args);
        case "find_object":  return findObject(args);
        case "find_source":  return findSource(args);
        case "status":       return status();
        case "object_info":
          connect();
          return toolResult(pretty.writeValueAsString(new SqlTools().objectInfo(connection,
              args.path("object").asText(""), args.path("type").asText(null))), false);
        case "export_rows": {
          connect();
          java.util.Map<String, String> set = new java.util.LinkedHashMap<String, String>();
          java.util.Iterator<java.util.Map.Entry<String, JsonNode>> fields = args.path("set").fields();
          while (fields.hasNext()) {
            java.util.Map.Entry<String, JsonNode> f = fields.next();
            set.put(f.getKey(), f.getValue().asText());
          }
          return toolResult(mapper.writeValueAsString(new SqlTools(maxRows, mask, readLibs).exportRows(connection,
              args.path("from").asText(""), args.path("where").asText(null), set, args.path("maxRows").asInt(0), readLibs)), false);
        }
        default: return toolResult(name + " does not run on a read-only connection (it reads only " + readLibs + ")", true);
      }
    } catch (Exception e) {
      logger.error("Tool failed: " + name, e);
      if (signOn != null && !(e instanceof SignOnGuard.Blocked) && SignOnGuard.failed(signOn, e)) disconnect();
      return toolResult(e instanceof java.sql.SQLException && SignOnGuard.authCode(e) == null
          ? "SQL error " + ((java.sql.SQLException) e).getSQLState() + ": " + e.getMessage() : e.getMessage(), true);
    }
  }

  /* compare: this system's view of the object next to the read-only connection's (otherInfo, from the router) */
  private ObjectNode compare(JsonNode args) throws Exception {
    String object = args.path("object").asText("").trim();
    if (object.isEmpty()) return toolResult("Give the 'object'", true);
    if (!args.has("otherInfo")) {
      return toolResult("compare runs from MasterCompiler on the PC (the mastercompiler MCP server in VS Code), which "
          + "reads the other system; it needs connections.readOnly in the spec", true);
    }
    connectWithLibraryList();
    JsonNode here = new SqlTools().objectInfo(connection, object, args.path("type").asText(null));
    return toolResult(pretty.writeValueAsString(SqlTools.compare(args.path("buildConnection").asText("build"), here,
        args.path("otherConnection").asText("other"), args.get("otherInfo"))), false);
  }

  /* build: started on a thread of its own (it holds the lane until it ends); waits up to 'wait' seconds for it */
  private ObjectNode startBuild(JsonNode args) throws Exception {
    String busy = enterLane("build");
    if (busy != null) return toolResult(busy, true);
    BuildProgress progress;
    try {
      if (signOn != null) SignOnGuard.check(signOn);  // no sign-on after a rejection
      connect();
      progress = new BuildProgress("b" + Long.toString(System.currentTimeMillis() % 100_000_000L, 36));
      progress.jobName = buildJob;
      builds.put(progress.id, progress);
      lastBuild = progress;
      laneCall = "build " + progress.id;
    } catch (Exception e) {
      lane.release();
      laneCall = null;
      logger.error("Tool failed: build", e);
      if (signOn != null && !(e instanceof SignOnGuard.Blocked) && SignOnGuard.failed(signOn, e)) disconnect();
      return toolResult(e instanceof CompilerException ? ((CompilerException) e).getFullContext() : e.getMessage(), true);
    }
    final BuildProgress running = progress;
    Thread thread = new Thread(() -> {
      try {
        running.result = build(args, false, running);  // before finish: a waiting call reads it once the state changes
        BuildReport report = running.report;
        running.finish(running.cancelRequested ? BuildProgress.CANCELLED
            : report != null && report.success ? BuildProgress.SUCCEEDED : BuildProgress.FAILED, report, null);
      } catch (Throwable e) {
        logger.error("Build " + running.id + " failed", e);
        running.finish(running.cancelRequested ? BuildProgress.CANCELLED : BuildProgress.FAILED, null,
            e instanceof CompilerException ? ((CompilerException) e).getFullContext() : e.toString());
      } finally {
        if (running.jobEnded) connectionGone = true;
        laneCall = null;
        lane.release();
      }
    }, "mc-build-" + running.id);
    thread.setDaemon(true);
    thread.start();
    return awaitBuild(running, seconds(args, DEFAULT_BUILD_WAIT));
  }

  private static int seconds(JsonNode args, int fallback) {
    int wait = args.path("wait").isNumber() || args.path("wait").isTextual() ? args.path("wait").asInt(fallback) : fallback;
    return Math.max(0, Math.min(wait, MAX_WAIT));
  }

  /* run_command confirmed: on a thread of its own holding the lane, as a build; waits up to 'wait' seconds for it */
  private ObjectNode startCommand(JsonNode args) throws Exception {
    String refused = commandRefusal(args);  // wrong arguments: refused before any connection
    if (refused != null) return toolResult(refused, true);
    String busy = enterLane("run_command");
    if (busy != null) return toolResult(busy, true);
    try {
      if (signOn != null) SignOnGuard.check(signOn);  // no sign-on after a rejection
      connect();  // before it shows as running: what reads meanwhile (ifs_read) finds the connection there
    } catch (Exception e) {
      lane.release();
      logger.error("Tool failed: run_command", e);
      if (signOn != null && !(e instanceof SignOnGuard.Blocked) && SignOnGuard.failed(signOn, e)) disconnect();
      return toolResult(e instanceof CompilerException ? ((CompilerException) e).getFullContext() : e.getMessage(), true);
    }
    BuildProgress progress = BuildProgress.command("c" + Long.toString(System.currentTimeMillis() % 100_000_000L, 36));
    builds.put(progress.id, progress);  // build_status follows it by its id
    commandRun = progress;
    laneCall = "run_command " + progress.id;
    laneSince = System.currentTimeMillis();
    Thread thread = new Thread(() -> {
      try {
        startingCommand = progress;
        ObjectNode result = callInLane("run_command", args);
        boolean failed = result.path("isError").asBoolean(false);
        progress.result = followed(result, progress, failed);  // before finish: a waiting call reads it once the state changes
        progress.finish(!failed ? BuildProgress.SUCCEEDED : progress.cancelRequested ? BuildProgress.CANCELLED : BuildProgress.FAILED, null, null);
      } catch (Throwable e) {
        logger.error("run_command " + progress.id + " failed", e);
        progress.finish(progress.cancelRequested ? BuildProgress.CANCELLED : BuildProgress.FAILED, null, e.toString());
      } finally {
        startingCommand = null;
        if (progress.jobEnded) connectionGone = true;
        laneCall = null;
        lane.release();
      }
    }, "mc-command-" + progress.id);
    thread.setDaemon(true);
    thread.start();
    return awaitBuild(progress, seconds(args, DEFAULT_COMMAND_WAIT));
  }

  /*
   * A run_command's answer with its buildId: the SSH proxy, which saw it running, sees it end
   */
  private ObjectNode followed(ObjectNode result, BuildProgress progress, boolean failed) throws Exception {
    String text = result.path("content").path(0).path("text").asText("");
    ObjectNode answer;
    try {
      JsonNode parsed = mapper.readTree(text);
      answer = parsed.isObject() ? (ObjectNode) parsed : null;
    } catch (Exception notJson) {
      answer = null;
    }
    if (answer == null) {  // a refusal's text keeps its error kind; _meta says which job ended, for the SSH proxy
      result.with("_meta").put("buildId", progress.id).put("state", failed ? BuildProgress.FAILED : BuildProgress.SUCCEEDED);
      return result;
    }
    ObjectNode ended = mapper.createObjectNode().put("buildId", progress.id).put("tool", BuildProgress.COMMAND);
    ended.setAll(answer);
    return toolResult(pretty.writeValueAsString(ended), failed);
  }

  /* The report when it ended within 'wait' seconds; else where it is now */
  private ObjectNode awaitBuild(BuildProgress build, int wait) throws Exception {
    if (wait > 0) build.awaitFinish(wait * 1000L);
    if (!build.isRunning()) {
      if (build.result != null) return build.result;
      ObjectNode ended = build.toJson();
      ended.put("error", build.error);
      return toolResult(pretty.writeValueAsString(ended), true);
    }
    ObjectNode now = build.toJson();
    JobWatch watch = jobWatch;
    if (watch != null && build.jobName != null) now.set("joblogTail", watch.joblogTail(build.jobName, 8));
    if (build.tool != null) {
      now.put("next", "Still running in MC's job. Tell the user what runs now (command, forSeconds), then call build_status "
          + "with this buildId for its answer (wait up to " + MAX_WAIT + " s per call). If forSeconds keeps growing and the "
          + "joblog does not move, look with whats_running; stop it with cancel only after the user agreed.");
      return toolResult(pretty.writeValueAsString(now), false);
    }
    now.put("next", "Still running on the IBM i. Tell the user what runs now (stage, target, command, forSeconds), then call "
        + "build_status with this buildId (wait up to " + MAX_WAIT + " s per call). If forSeconds keeps growing and the "
        + "joblog does not move, look with whats_running; stop it with cancel only after the user agreed.");
    return toolResult(pretty.writeValueAsString(now), false);
  }

  private BuildProgress findBuild(JsonNode args) {
    String id = args.path("buildId").asText("").trim();
    if (id.isEmpty()) return lastBuild;
    BuildProgress build = builds.get(id);
    if (build == null) throw new IllegalArgumentException("No build " + id + " in this server (it keeps the last 10; a "
        + "restarted server forgets them)");
    return build;
  }

  private ObjectNode buildStatus(JsonNode args) throws Exception {
    BuildProgress build = findBuild(args);
    if (build == null) return toolResult("No build has run in this server yet", false);
    return awaitBuild(build, seconds(args, 0));
  }

  private ObjectNode whatsRunning() throws Exception {
    ObjectNode result = mapper.createObjectNode();
    BuildProgress build = lastBuild;
    if (build != null && build.isRunning()) result.set("build", build.toJson());
    else result.put("build", build == null ? "none run yet" : "none running (the last, " + build.id + ", " + build.state + ")");
    String call = laneCall;
    if (call != null) {
      result.put("callUsingBuildJob", call);
      result.put("forSeconds", (System.currentTimeMillis() - laneSince) / 1000);
    }
    BuildProgress command = commandRun;
    if (command != null && command.isRunning()) {
      result.set("runCommand", command.toJson());
      result.put("next", "cancel (without buildId) stops this run_command after the user agreed");
    }
    JobWatch watch = jobWatch;
    if (watch == null || buildJob == null) {
      result.put("job", "not connected yet: nothing runs on the IBM i");
    } else {
      result.set("job", watch.inspect(buildJob));
    }
    return toolResult(pretty.writeValueAsString(result), false);
  }

  private ObjectNode cancel(JsonNode args) throws Exception {
    BuildProgress lastOrNamed = findBuild(args);
    BuildProgress command = commandRun;
    /* No build running: a run_command that is (no buildId given) */
    BuildProgress build = (lastOrNamed == null || !lastOrNamed.isRunning()) && args.path("buildId").asText("").trim().isEmpty()
        && command != null && command.isRunning() ? command : lastOrNamed;
    if (build == null || !build.isRunning()) {
      return toolResult("No build or run_command is running" + (build != null ? " (the last build, " + build.id + ", "
          + build.state + ")" : "") + ": nothing to cancel", false);
    }
    Stoppable what = build == command ? Stoppable.COMMAND : Stoppable.BUILD;
    ObjectNode result = mapper.createObjectNode();
    result.set(what.key, build.toJson());
    JobWatch watch = jobWatch;
    if (!args.path("confirm").asBoolean(false)) {
      if (watch != null && build.jobName != null) {
        ObjectNode job = watch.inspect(build.jobName);
        result.put("jobStatus", job.path("status").asText(null));
        if (job.has("waitingFor")) result.set("waitingFor", job.get("waitingFor"));
      }
      result.put("next", "Nothing was stopped. Show this to the user; if they agree, call cancel again with confirm: true. "
          + "It cancels the running command, ends job " + build.jobName + " (ENDJOB *IMMED) if it is still running after "
          + JobWatch.CANCEL_GRACE_SECONDS + " s" + what.afterStop + ".");
      return toolResult(pretty.writeValueAsString(result), false);
    }
    build.cancelRequested = true;
    build.cancelSteps = "requested";
    if (build.commandRunning() && watch != null && build.jobName != null) {
      java.sql.Statement running = build.statement;
      build.stopping = true;
      try {
        build.cancelSteps = watch.stop(build.jobName, running, () -> build.statement == running);
        if (JobWatch.jobEnded(build.cancelSteps)) {
          build.jobEnded = true;
          connectionGone = true;
        }
      } finally {
        build.stopping = false;
      }
    } else {
      build.cancelSteps = "stopped between commands";
    }
    build.awaitFinish(15_000L);
    result.set(what.key, build.toJson());
    result.put("stopped", build.cancelSteps);
    result.put("next", build.isRunning() ? what.ending : what.stopped);
    return toolResult(pretty.writeValueAsString(result), false);
  }

  /* What cancel stops: a build, or a run_command when no build runs. The stopping is the same; only the texts differ */
  private enum Stoppable {
    BUILD("build", ", and builds nothing more (no failure hooks)", "Still ending: call build_status with this buildId",
        "Stopped. build_status with this buildId returns its report"),
    COMMAND("runCommand", " (the build job: MC connects again at the next call)",
        "Still ending: run_command answers once it has", "Stopped. run_command answers with its messages");

    final String key;        // the answer's field
    final String afterStop;  // the preview's last words
    final String ending;     // next, still running after the stop
    final String stopped;    // next, ended

    Stoppable(String key, String afterStop, String ending, String stopped) {
      this.key = key;
      this.afterStop = afterStop;
      this.ending = ending;
      this.stopped = stopped;
    }
  }

  private ObjectNode build(JsonNode args, boolean dryRun, BuildProgress progress) throws Exception {
    connect();
    List<CommandObject> libraries = callLibraries(args);  // wrong names: refused before anything runs
    if (libraries.isEmpty()) {
      try {
        return built(args, dryRun, progress, libraries);
      } finally {
        appliedLiblHooks = null;
      }
    }
    /* this call's curlib / libl: the job's own library list comes back after it, for the next call */
    String before = SqlTools.libraryListCommand(connection, true);
    ObjectNode result;
    String notRestored = null;
    try {
      result = built(args, dryRun, progress, libraries);
    } finally {
      appliedLiblHooks = null;
      try (PreparedStatement ps = connection.prepareStatement("CALL QSYS2.QCMDEXC(?)")) {
        ps.setString(1, before);
        ps.execute();
      } catch (SQLException e) {
        notRestored = before + " failed: " + e.getMessage();
        logger.warn(notRestored);
        connectionGone = true;  // the next call gets a new job, with its own library list
      }
    }
    if (notRestored == null) return result;
    String note = notRestored + ". The next call starts a new build job (a sign-on), so this call's curlib / libl stop there";
    String text = result.path("content").path(0).path("text").asText("");
    boolean error = result.path("isError").asBoolean(false);
    if (!text.trim().startsWith("{")) return toolResult(text + "\n\nlibraryListNotRestored: " + note, error);  // a refusal
    ObjectNode report = (ObjectNode) mapper.readTree(text);
    report.put("libraryListNotRestored", note);
    return toolResult(pretty.writeValueAsString(report), error);
  }

  /* NAME, up to 10 letters, digits, _ # @ $ */
  private static final Pattern LIBRARY = Pattern.compile("[A-Z0-9_#@$]{1,10}");

  /*
   * build / plan's curlib and libl: a CHGLIBL / CHGCURLIB after the server's own (--libl / --curlib, Code for IBM i's)
   * and the spec's, so they win for this call; empty without them
   */
  static List<CommandObject> callLibraries(JsonNode args) {
    List<CommandObject> hooks = new ArrayList<CommandObject>();
    if (args.hasNonNull("libl")) {
      List<String> libl = new ArrayList<String>();
      for (String lib : args.get("libl").asText("").trim().toUpperCase(Locale.ROOT).split("[\\s,]+")) if (!lib.isEmpty()) libl.add(lib);
      for (String lib : libl) if (!LIBRARY.matcher(lib).matches()) throw new IllegalArgumentException("'libl' holds library names: " + lib);
      if (libl.isEmpty() || libl.size() > 250) throw new IllegalArgumentException("'libl' is 1 to 250 library names, e.g. \"APPLIB UTILLIB\"");
      hooks.add(new CommandObject(SysCmd.CHGLIBL).put(ParamCmd.LIBL, String.join(" ", libl)));
    }
    if (args.hasNonNull("curlib")) {
      String curlib = args.get("curlib").asText("").trim().toUpperCase(Locale.ROOT);
      if (!LIBRARY.matcher(curlib).matches()) throw new IllegalArgumentException("'curlib' is a library name: " + curlib);
      hooks.add(new CommandObject(SysCmd.CHGCURLIB).put(ParamCmd.CURLIB, curlib));
    }
    return hooks;
  }

  private ObjectNode built(JsonNode args, boolean dryRun, BuildProgress progress, List<CommandObject> libraries) throws Exception {
    BuildSpec spec = loadSpec();
    int hooksLeftOut = args.path("globalHooks").asBoolean(true) ? 0 : spec.leaveOutGlobalHooks();
    /* noOverwrite: a plan first; an object there that this project did not build stops it before anything runs */
    if (!dryRun && args.path("noOverwrite").asBoolean(parser.isNoOverwrite())) {
      MasterCompiler check = compiler(args, spec, true, null, libraries);
      check.build();
      List<String> foreign = FormerTargets.foreign(projectDir(), check.getReport());
      if (!foreign.isEmpty()) {
        return toolResult("Refused (noOverwrite): this build would replace " + foreign.size() + " object(s) this project "
            + "did not build (not in " + FormerTargets.FILE + "): " + String.join(", ", foreign) + ". Nothing ran. Show "
            + "this to the user; build with noOverwrite: false replaces them once they agree.", true);
      }
    }
    MasterCompiler compiler = compiler(args, spec, dryRun, progress, libraries);
    if (!dryRun) objectsChanged = true;  // also when it fails: what it compiled before is replaced
    compiler.build();
    BuildReport report = compiler.getReport();
    if (hooksLeftOut > 0) report.globalHooksLeftOut = hooksLeftOut;
    if (dryRun) {
      List<String> foreign = FormerTargets.foreign(projectDir(), report);
      if (!foreign.isEmpty()) report.wouldReplace = foreign;
    }
    FormerTargets.update(projectDir(), report);  // before compact: every current target is still listed
    if (!dryRun && ScreenTools.hasOpenSession()) {
      report.screenSession = ScreenTools.sessionHint(ScreenTools.built(pretty.valueToTree(report.targets)));
    }
    report.compact(args.path("minSeverity").asInt(20), args.path("showSkipped").asBoolean(false));
    report.externalCount = report.external.size();
    if (!args.path("showExternal").asBoolean(false)) report.hideExternal();
    report.dropShownWarnings(shownWarnings);
    if (progress == null) return toolResult(pretty.writeValueAsString(report), !report.success);
    progress.report = report;
    ObjectNode text = mapper.createObjectNode();
    text.put("buildId", progress.id);
    text.put("elapsedSeconds", (System.currentTimeMillis() - progress.started) / 1000);
    text.setAll((ObjectNode) pretty.valueToTree(report));
    return toolResult(pretty.writeValueAsString(text), !report.success);
  }

  /* A MasterCompiler for this call's selection (targets, files or since) */
  private MasterCompiler compiler(JsonNode args, BuildSpec spec, boolean dryRun, BuildProgress progress,
      List<CommandObject> libraries) throws Exception {
    MasterCompiler compiler = new MasterCompiler(system, connection, spec, dryRun,
        parser.isDebug(), parser.isVerbose(), false, false, parser.isNoMigrate());
    compiler.setCollectReport(true);
    compiler.setProgress(progress, jobWatch);
    Code4iConfig code4i = MasterCompiler.code4i(parser);
    compiler.setLibraryHooks(MasterCompiler.libraryHooks(parser, code4i));
    compiler.setCallLibraries(libraries);  // after the spec's own library list commands: this call's win
    compiler.setPush(MasterCompiler.pushDir(parser, code4i, spec));
    /* One round trip should show every error: keep going unless the agent asks otherwise */
    compiler.setKeepGoing(!dryRun && args.path("keepGoing").asBoolean(true));
    /* A source member this project did not write is replaced only once the user agreed */
    compiler.setReplaceMembers(args.path("replaceMembers").asBoolean(false));

    Set<String> files = files(args, spec);
    List<String> targets = new ArrayList<String>();
    for (JsonNode target : args.path("targets")) if (!target.asText("").trim().isEmpty()) targets.add(target.asText().trim());
    if (!targets.isEmpty()) {
      if (files != null || args.hasNonNull("since")) throw new IllegalArgumentException("'targets' names what to build: leave out 'files' and 'since'");
      compiler.setOnlyTargets(String.join(",", targets));
    } else if (files != null) compiler.setChangedFiles(files);
    else if (args.hasNonNull("since")) compiler.setSince(args.get("since").asText());
    compiler.setDeployedOnly(deployedOnly(args, !targets.isEmpty(), files != null || args.hasNonNull("since")));
    return compiler;
  }

  /* A build or plan's deployedOnly: it filters the dependents of files or since, so it goes with them only */
  static boolean deployedOnly(JsonNode args, boolean byTargets, boolean byChanges) {
    if (!args.path("deployedOnly").asBoolean(false)) return false;
    if (byTargets) throw new IllegalArgumentException("'targets' names what to build: deployedOnly goes with files or since");
    if (!byChanges) {
      throw new IllegalArgumentException("deployedOnly goes with files or since: it leaves out their dependents that are not in the library");
    }
    return true;
  }

  private ObjectNode impact(JsonNode args) throws Exception {
    String object = args.path("object").asText("").trim();
    if (object.isEmpty()) return toolResult("'object' is required", true);

    BuildSpec spec = loadSpec();
    new DependencyAwareness(system, parser.isDebug(), parser.isVerbose()).detectDependencies(spec);

    /* A target as plan and build name it (NAME, NAME.TYPE, LIB/NAME, the full key), else a source or copybook file */
    Set<TargetKey> seeds = new HashSet<TargetKey>();
    Set<String> sources = new java.util.TreeSet<String>();
    String notTarget = null;
    try {
      seeds.addAll(TargetSelection.select(spec.targets.keySet(), TargetSelection.parse(object)));
    } catch (IllegalArgumentException e) {
      notTarget = e.getMessage().replace("--target ", "");
      for (TargetKey key : spec.targets.keySet()) {
        List<String> files = new java.util.ArrayList<String>(key.getIncludeFiles());
        if (key.containsStreamFile()) files.add(SourceDescriptor.resolveFullPath(spec.getBaseDirectory(), key.getStreamFile()));
        for (String file : files) {
          if (!SourceNaming.namesFile(object, file)) continue;
          seeds.add(key);
          sources.add(file);
        }
      }
    }
    if (seeds.isEmpty()) {
      return toolResult(notTarget + ". No source or copybook (/copy, /include) of a target is named " + object + " either", true);
    }

    Set<TargetKey> rebuild = DiffPlanner.expand(spec, seeds);
    ObjectNode result = mapper.createObjectNode();
    result.put("object", object.toUpperCase());
    if (!sources.isEmpty()) {
      ArrayNode files = result.putArray("sources");  // the files it named: the targets below compile them or copy them in
      for (String file : sources) files.add(file);
    }
    result.putArray("targets");
    result.putArray("dependents");
    List<TargetKey> listed = new java.util.ArrayList<TargetKey>();
    for (TargetKey key : spec.targets.keySet()) if (rebuild.contains(key)) listed.add(key);  // spec order = build order

    /* Which of them exist in the library: after the graph, so a failed check leaves the answer as it was (unknown) */
    Set<TargetKey> sourceOnly = new HashSet<TargetKey>();
    boolean checked = false;
    try {
      connectWithLibraryList();
      result.put("library", currentLibrary());
      ObjectDescriptor objects = new ObjectDescriptor(connection, parser.isDebug(), parser.isVerbose());
      ArrayNode notThere = result.putArray("sourceOnly");    // built from the sources, never in the library (or deleted)
      ArrayNode unknown = result.putArray("presenceUnknown"); // SQL objects: their SQL name need not be the object's
      for (TargetKey key : listed) {
        if (!PRESENCE_CHECKED.contains(key.getObjectTypeEnum())) {
          unknown.add(key.asString());
          continue;
        }
        objects.objectExists(key);
        if (key.objectExists()) continue;
        sourceOnly.add(key);
        notThere.add(key.asString());
      }
      checked = true;
    } catch (Exception e) {
      result.remove(java.util.Arrays.asList("library", "sourceOnly", "presenceUnknown"));
      result.put("presence", "Not checked on the IBM i (" + e.getMessage() + "): the lists are the sources' only");
    }
    boolean deployedOnly = args.path("deployedOnly").asBoolean(false);
    if (deployedOnly && !checked) result.put("deployedOnly", "ignored: the library could not be checked");
    for (TargetKey key : listed) {
      if (deployedOnly && checked && sourceOnly.contains(key)) continue;
      result.withArray(impactList(key, seeds.contains(key))).add(key.asString());
    }
    for (String holder : NOT_REBUILT.values()) {
      if (result.has(holder)) result.put(holder + "Note", NOT_REBUILT_NOTE);
    }
    return toolResult(pretty.writeValueAsString(result), false);
  }

  /* Dependents a change does not need rebuilt, listed apart under their own name: a binding directory only lists the
     service program (its entry stays valid); the build plan still orders them after it */
  static final java.util.Map<CompilationPattern.ObjectType, String> NOT_REBUILT =
      new java.util.EnumMap<CompilationPattern.ObjectType, String>(CompilationPattern.ObjectType.class);
  static {
    NOT_REBUILT.put(CompilationPattern.ObjectType.BNDDIR, "bindingDirectories");
  }
  /* Where impact lists a target: the object asked about, a dependent to rebuild, or a NOT_REBUILT list */
  static String impactList(TargetKey key, boolean asked) {
    if (asked) return "targets";
    String apart = NOT_REBUILT.get(key.getObjectTypeEnum());
    return apart != null ? apart : "dependents";
  }

  static final String NOT_REBUILT_NOTE = "Listed apart from dependents: a binding directory names the object, it does not "
      + "compile it in, so this change does not need it rebuilt (its entry stays valid). Build the dependents without it; "
      + "a build by files or since still recreates it, with the same entries.";

  /* Types whose object name is the target's name: impact can tell whether they are in the library */
  static final Set<CompilationPattern.ObjectType> PRESENCE_CHECKED = ObjectDescriptor.PRESENCE_CHECKED;

  /* Lists (confirm false) or deletes (confirm true) the targets that exist in the current library, dependents first */
  private ObjectNode clean(JsonNode args) throws Exception {
    if (args.hasNonNull("since")) return cleanSince(args);
    connect();
    BuildSpec spec = loadSpec();
    connectWithLibraryList(spec);  // the build's current library, also as a session's first call: DLTOBJ uses *CURLIB
    CommandExecutor executor = new CommandExecutor(connection, parser.isDebug(), parser.isVerbose(), false);

    ObjectDescriptor objects = new ObjectDescriptor(connection, parser.isDebug(), parser.isVerbose());
    List<TargetKey> existing = new java.util.ArrayList<TargetKey>();
    boolean former = args.path("formerTargets").asBoolean(false);
    String curlib = currentLibrary();
    if (spec.protectedLibs.stream().anyMatch(p -> p != null && p.trim().equalsIgnoreCase(curlib.trim()))) {  // the spec read once
      return toolResult("clean deletes only in the current library (" + curlib + "), and it is in protectedLibs: nothing was "
          + "deleted", true);
    }
    ObjectNode result = mapper.createObjectNode();
    ArrayNode elsewhere = mapper.createArrayNode();
    List<TargetKey> targets = new java.util.ArrayList<TargetKey>();
    if (former) {
      /* objects MC built for targets the spec no longer has (FormerTargets), in the current library */
      java.util.Set<String> current = new java.util.HashSet<String>();
      for (TargetKey key : spec.targets.keySet()) {
        current.add(FormerTargets.object((key.isCurLib() ? curlib : key.getLibrary()) + "." + key.getObjectName() + "."
            + key.getObjectTypeEnum().name()));
      }
      for (String target : FormerTargets.former(projectDir(), current)) {
        TargetKey key = new TargetKey(target);
        if (!key.getLibrary().equalsIgnoreCase(curlib)) {
          elsewhere.add(target + ": in " + key.getLibrary() + ", not the current library (" + curlib + "): not deleted here");
          continue;
        }
        targets.add(key);
      }
    } else {
      /* the current library only, as the tool says: a target with a library of its own is left alone */
      for (TargetKey key : spec.targets.keySet()) {
        if (key.isCurLib() || key.getLibrary().equalsIgnoreCase(curlib)) targets.add(key);
        else elsewhere.add(key.asString() + ": in " + key.getLibrary() + ", not the current library (" + curlib + "): not deleted here");
      }
      java.util.Collections.reverse(targets);  // dependents first
    }
    /* Source members the builds created for these targets (DDS, OPM sources), as they left them: also when the object
       is gone already, so a member a lock kept the last time is removed now */
    Migrator migrator = new Migrator(connection, parser.isDebug(), parser.isVerbose(), null, executor);
    migrator.setProject(projectDir());
    java.util.Map<TargetKey, List<String>> members = new java.util.LinkedHashMap<TargetKey, List<String>>();
    List<TargetKey> forgetFormer = new java.util.ArrayList<TargetKey>();  // forgotten once nothing of theirs is left
    Set<TargetKey> membersLeft = new HashSet<TargetKey>();
    for (TargetKey key : targets) {
      objects.objectExists(key);
      if (key.objectExists()) existing.add(key);
      else if (former) forgetFormer.add(key);  // already gone
      String resolved = key.asString();
      if (key.isCurLib()) resolved = curlib + resolved.substring(resolved.indexOf('.'));
      List<String> own = migrator.createdMembers(curlib, resolved);
      if (!own.isEmpty()) members.put(key, own);
    }

    boolean confirmed = args.path("confirm").asBoolean(false);
    result.put("library", curlib);
    if (former) result.put("formerTargets", true);
    result.put("confirmed", confirmed);
    ArrayNode listed = result.putArray(confirmed ? "deleted" : "wouldDelete");
    ArrayNode failed = result.putArray("notDeleted");
    failed.addAll(elsewhere);
    Set<TargetKey> deleted = new HashSet<TargetKey>();
    for (TargetKey key : existing) {
      String name = key.getObjectName() + " *" + key.getObjectTypeEnum().name();
      if (!confirmed) {
        listed.add(name);
        continue;
      }
      try {
        executor.deleteObject(key);
        deleted.add(key);
        listed.add(name);
        removeEventMember(key.getObjectName());
        if (former) forgetFormer.add(key);
      } catch (Exception e) {
        failed.add(name + ": " + e.getMessage());
      }
    }
    ArrayNode memberList = result.putArray(confirmed ? "membersRemoved" : "membersWouldRemove");
    for (java.util.Map.Entry<TargetKey, List<String>> own : members.entrySet()) {
      if (!confirmed || (existing.contains(own.getKey()) && !deleted.contains(own.getKey()))) membersLeft.add(own.getKey());
      if (confirmed && existing.contains(own.getKey()) && !deleted.contains(own.getKey())) continue;  // its object stays
      for (String member : own.getValue()) {
        if (!confirmed) {
          memberList.add(member);
          continue;
        }
        try {
          migrator.removeMember(member);
          memberList.add(member);
        } catch (Exception e) {
          membersLeft.add(own.getKey());
          failed.add(member + ": " + e.getMessage() + " (kept in .mc/members.json: the next clean tries again)");
        }
      }
    }
    /* a former target stays recorded while a member of its is left, so the next clean formerTargets finds it again */
    for (TargetKey key : forgetFormer) if (!membersLeft.contains(key)) FormerTargets.forget(projectDir(), key.asString());
    if (!confirmed) {
      result.put("next", existing.isEmpty() && members.isEmpty() ? "Nothing to delete."
          : "Nothing deleted yet. Show this list to the user; if they agree, call clean again with confirm: true.");
    }
    return toolResult(pretty.writeValueAsString(result), false);
  }

  /*
   * inventory: a library's objects and source members, and an IFS folder's files and folders; saved by name for clean
   * since. library *NONE: only the folder (no sign-on for it). since: what is new since a saved one, deleting nothing.
   * The answer is paged (offset, limit per list); the saved file has everything.
   */
  private ObjectNode inventory(JsonNode args) throws Exception {
    String given = args.path("library").asText("").trim().toUpperCase(Locale.ROOT);
    String folder = args.hasNonNull("ifs") ? args.get("ifs").asText().trim() : null;
    String since = args.path("since").asText("").trim();
    String name = args.path("save").asText("").trim();
    String from = args.path("from").asText("").trim();
    int offset = Math.max(0, args.path("offset").asInt(0));
    int limit = Math.max(0, Math.min(Inventory.MAX_FILES, args.path("limit").asInt(Inventory.PAGE)));
    boolean toFile = ResultFiles.wanted(args);
    if (toFile && (args.has("offset") || args.has("limit"))) {
      return toolResult("format writes every entry to the file: leave out offset and limit", true);
    }
    if (!name.isEmpty() && offset > 0) {
      return toolResult("save takes a new inventory: page through the saved one with from: \"" + name + "\" and offset", true);
    }
    ObjectNode answer;
    Set<String> lists;
    List<String> columns;
    try {
      /* checked before a save replaces one */
      lists = args.hasNonNull("lists") ? Inventory.lists(args.get("lists")) : null;
      columns = args.hasNonNull("columns") ? Inventory.columns(args.get("columns")) : null;
      if (columns != null && !toFile) return toolResult("columns is for the file: give format too", true);
      if (!from.isEmpty()) {
        if (!name.isEmpty() || !since.isEmpty() || !given.isEmpty() || folder != null) {
          return toolResult("from reads a saved inventory as it is: give it alone (with offset, limit)", true);
        }
        answer = (ObjectNode) Inventory.load(projectDir(), from);
        answer.put("saved", Inventory.FOLDER + "/" + from + ".json");
      } else if (!since.isEmpty()) {
        if (!name.isEmpty() || !given.isEmpty() || folder != null) {
          return toolResult("since compares with what that inventory listed: give it alone (save, library and ifs take a new one)", true);
        }
        JsonNode before = Inventory.load(projectDir(), since);
        String library = before.path("library").asText(null);
        String listed = before.path("ifs").path("folder").asText(null);
        answer = mapper.createObjectNode();
        answer.put("since", since + " (" + before.path("taken").asText() + ")");
        if (library != null) answer.put("library", library);
        if (listed != null) answer.put("folder", listed);
        answer.setAll(Inventory.diff(before, Inventory.takeAgain(library != null ? reads() : null, library, listed, ownFolders())));
        answer.put("next", "Nothing was deleted: this is what is new since " + since + " (existedBefore: there before, "
            + "created again; changedMembers: there before, changed). clean with since: \"" + since + "\" deletes it, after a preview.");
      } else {
        boolean noLibrary = given.equals(Inventory.NO_LIBRARY);
        if (noLibrary && folder == null) return toolResult("library " + Inventory.NO_LIBRARY + " lists only the IFS folder: give ifs too", true);
        Connection reads = noLibrary ? null : reads();
        String library = noLibrary ? null : given.isEmpty() ? currentLibrary() : given;
        if (library != null && !library.matches("[A-Z0-9#$@_]{1,10}")) return toolResult("'library' is a library name or " + Inventory.NO_LIBRARY, true);
        try {
          answer = Inventory.take(reads, library, folder, ownFolders());
        } catch (NoSuchFileException e) {
          return toolResult("No folder " + e.getMessage() + " on the IBM i (or this user cannot see it)", true);
        }
        if (!name.isEmpty()) {
          Inventory.save(projectDir(), name, answer);
          answer.put("saved", Inventory.FOLDER + "/" + name + ".json");
          answer.put("next", "clean with since: \"" + name + "\" lists what is new since this one, to delete it; inventory "
              + "with since: \"" + name + "\" only lists it");
        }
      }
      if (lists != null) Inventory.only(answer, lists);  // after save: that keeps everything
    } catch (IllegalArgumentException | NoSuchFileException e) {
      return toolResult(e.getMessage(), true);
    }
    if (toFile) {
      ObjectNode result = toolResult(pretty.writeValueAsString(Inventory.rows(answer, lists, columns)), false);
      return IBMiDotEnv.isIBMi() ? result : ResultFiles.finish(args, result, projectDir());  // over SSH, the PC side writes it
    }
    return toolResult(pretty.writeValueAsString(Inventory.page(answer, offset, limit)), false);
  }

  /*
   * What an inventory leaves out: MC's own folders, which come and go with MC (on the IBM i over SSH, <home>/mc with
   * its jar and project copies: mc.own, set by the PC's side), and the project's .mc
   */
  private List<Path> ownFolders() {
    return Inventory.own(System.getProperty(OWN_FOLDER), new File(projectDir(), ".mc").getPath());
  }

  /* The read-only connection, the library list set */
  private Connection reads() throws Exception {
    connectWithLibraryList();
    return readOnlyConnection();
  }

  /* clean since: the entries each preview listed, by inventory name; a confirm deletes only those */
  private final Map<String, Set<String>> cleanPreviews = new ConcurrentHashMap<String, Set<String>>();

  /*
   * clean since: what is new in the current library (and the inventory's folder) since an inventory; an inventory of
   * only a folder (library *NONE) cleans only there, without a sign-on. Confirmed, it lists what is still new after.
   */
  private ObjectNode cleanSince(JsonNode args) throws Exception {
    String name = args.path("since").asText("").trim();
    JsonNode before;
    try {
      before = Inventory.load(projectDir(), name);
    } catch (IllegalArgumentException e) {
      return toolResult(e.getMessage(), true);
    }
    String library = before.path("library").asText(null);
    String user = System.getProperty("user.name");  // the IBM i job's user, where folders are cleaned
    if (library != null) {
      connectWithLibraryList();
      String curlib = currentLibrary();
      if (!library.equalsIgnoreCase(curlib) || protectedLibs().stream().anyMatch(p -> p.trim().equalsIgnoreCase(library))) {
        return toolResult("clean since deletes only in the current library (" + curlib + "), when it is not in protectedLibs: "
            + "inventory " + name + " is of " + library, true);
      }
      user = system.getUserId();
    }
    String folder = before.path("ifs").path("folder").asText(null);
    ObjectNode now = Inventory.takeAgain(connection, library, folder, ownFolders());
    JsonNode added = Inventory.diff(before, now);
    Map<String, String> fileOwners = new LinkedHashMap<String, String>();
    for (JsonNode o : now.path("objects")) if ("*FILE".equals(o.path("type").asText())) fileOwners.put(o.path("name").asText(), o.path("owner").asText());
    boolean truncated = before.path("ifs").path("truncated").asBoolean(false) || now.path("ifs").path("truncated").asBoolean(false);
    boolean confirmed = args.path("confirm").asBoolean(false);
    ObjectNode result = mapper.createObjectNode();
    if (library != null) result.put("library", library);
    if (folder != null) result.put("folder", folder);
    result.put("since", name + " (" + before.path("taken").asText() + ")");
    result.put("confirmed", confirmed);
    ArrayNode objects = result.putArray(confirmed ? "deleted" : "wouldDelete");
    ArrayNode members = result.putArray(confirmed ? "membersRemoved" : "membersWouldRemove");
    ArrayNode files = result.putArray(confirmed ? "filesDeleted" : "filesWouldDelete");
    ArrayNode folders = result.putArray(confirmed ? "foldersDeleted" : "foldersWouldDelete");
    ArrayNode existed = result.putArray("existedBefore");  // in the lists above: there before, created again since
    ArrayNode failed = result.putArray("notDeleted");
    Set<String> keep = new HashSet<String>();  // what the user keeps (another session's, say): as the preview names it
    for (JsonNode k : args.path("keep")) keep.add(k.asText().trim().toUpperCase(Locale.ROOT));
    String own = projectDir().getCanonicalPath() + "/.mc/";  // MC's working files (this inventory among them) stay
    Set<String> previewed = confirmed ? cleanPreviews.get(name) : null;
    if (confirmed && previewed == null) {
      return toolResult("Call clean with since: \"" + name + "\" without confirm first: confirm deletes only what that "
          + "preview listed", true);
    }
    Set<String> listed = new HashSet<String>();  // this preview's entries
    Set<String> newFiles = new HashSet<String>();
    for (JsonNode o : Inventory.deleteOrder(added.path("objects"))) {
      String label = o.path("name").asText() + " " + o.path("type").asText();
      String command = Inventory.deleteCommand(library, o);
      if ("*FILE".equals(o.path("type").asText())) newFiles.add(o.path("name").asText());  // its members go (or stay) with it
      if (keep.contains(label.toUpperCase(Locale.ROOT))) failed.add(label + ": kept (keep)");
      else if (confirmed && !previewed.contains(label)) failed.add(label + ": new since the preview, not in it");
      else if (!o.path("owner").asText().equalsIgnoreCase(user)) failed.add(label + ": owned by " + o.path("owner").asText());
      else if (command == null) failed.add(label + ": no delete command for its type here");
      else if (!confirmed || runCl(command, failed, label)) {
        objects.add(label);
        listed.add(label);
        if (o.has("existedBefore")) existed.add(label + " (created " + o.path("existedBefore").asText() + ")");
      }
    }
    for (JsonNode m : added.path("members")) {
      if (newFiles.contains(m.path("file").asText())) continue;  // a new file's: with it
      String label = m.path("file").asText() + "(" + m.path("member").asText() + ")";
      String fileOwner = fileOwners.getOrDefault(m.path("file").asText(), "");
      if (keep.contains(label.toUpperCase(Locale.ROOT))) failed.add(label + ": kept (keep)");
      else if (!fileOwner.equalsIgnoreCase(user)) failed.add(label + ": its file is owned by " + fileOwner);
      else if (confirmed && !previewed.contains(label)) failed.add(label + ": new since the preview, not in it");
      else if (!confirmed || runCl("RMVM FILE(" + library + "/" + m.path("file").asText() + ") MBR(" + m.path("member").asText() + ")", failed, label)) {
        members.add(label);
        listed.add(label);
        if (m.has("existedBefore")) existed.add(label + " (created " + m.path("existedBefore").asText() + ")");
      }
    }
    /* There before, rewritten in place (a compile's EVFEVENT member): said, never deleted */
    ArrayNode changed = result.putArray("changedSince");
    for (JsonNode m : added.path("changedMembers")) changed.add(m.path("file").asText() + "(" + m.path("member").asText() + ") changed " + m.path("changed").asText());
    if (truncated) {
      failed.add("files in " + folder + ": " + String.join("; ", Inventory.texts(added.path("incomplete")))
          + ", so what is new there cannot be told apart: none deleted");
    }
    for (JsonNode f : truncated ? mapper.createArrayNode() : added.path("files")) {
      String path = f.path("path").asText();
      if (path.startsWith(own)) continue;
      if (keep.contains(path.toUpperCase(Locale.ROOT))) {
        failed.add(path + ": kept (keep)");
        continue;
      }
      if (!Inventory.deletable(f, folder, user, false)) {
        failed.add(path + ": not this user's, or not inside " + folder);
        continue;
      }
      if (confirmed && !previewed.contains(path)) {
        failed.add(path + ": new since the preview, not in it");
        continue;
      }
      listed.add(path);
      try {
        if (confirmed) Files.delete(Paths.get(path));
        files.add(path);
      } catch (Exception e) {
        failed.add(path + ": " + e.getMessage());
      }
    }
    /* New folders, deepest first, each only when all it holds goes too (a folder is deleted only empty) */
    Set<String> going = new HashSet<String>();
    for (JsonNode f : files) going.add(f.asText());
    List<JsonNode> newFolders = new ArrayList<JsonNode>();
    if (!truncated) for (JsonNode f : added.path("folders")) newFolders.add(f);
    newFolders.sort((x, y) -> y.path("path").asText().length() - x.path("path").asText().length());
    /* Pre-index current IFS entries by ancestor directory once: O(Files + F) instead of O(F * (Files + F)) */
    java.util.Map<String, List<String>> entriesByAncestor = new java.util.HashMap<String, List<String>>();
    for (String list : new String[] { "files", "folders" }) {
      for (JsonNode e : now.path("ifs").path(list)) {
        String p = e.path("path").asText();
        for (int slash = p.lastIndexOf('/'); slash > 0; slash = p.lastIndexOf('/', slash - 1)) {
          String anc = p.substring(0, slash);
          entriesByAncestor.computeIfAbsent(anc, k -> new ArrayList<String>()).add(p);
        }
      }
    }
    for (JsonNode f : newFolders) {
      String path = f.path("path").asText();
      if ((path + "/").startsWith(own)) continue;
      String holds = heldBack(path, entriesByAncestor, going);
      if (keep.contains(path.toUpperCase(Locale.ROOT))) failed.add(path + ": kept (keep)");
      else if (holds != null) failed.add(path + ": stays, it holds " + holds);
      else if (!Inventory.deletable(f, folder, user, true)) failed.add(path + ": not this user's, or not inside " + folder);
      else if (confirmed && !previewed.contains(path)) failed.add(path + ": new since the preview, not in it");
      else {
        try {
          if (confirmed) Files.delete(Paths.get(path));
          folders.add(path);
          listed.add(path);
          going.add(path);
        } catch (Exception e) {
          failed.add(path + ": " + e.getMessage());
        }
      }
    }
    if (added.has("foldersNotCompared")) result.put("foldersNotCompared", added.path("foldersNotCompared").asText());
    if (confirmed) {
      cleanPreviews.remove(name);
      /* What is still new now: the check after the clean, nothing to call for it; what was deleted stays said if it fails */
      try {
        JsonNode after = Inventory.diff(before, Inventory.takeAgain(connection, library, folder, ownFolders()));
        ObjectNode still = result.putObject("stillNewSince");
        for (String list : new String[] { "objects", "members", "files", "folders" }) {
          ArrayNode labels = still.putArray(list);
          for (JsonNode e : after.path(list)) labels.add(e.has("path") ? e.path("path").asText()
              : e.has("member") ? e.path("file").asText() + "(" + e.path("member").asText() + ")" : e.path("name").asText() + " " + e.path("type").asText());
        }
        if (after.has("incomplete")) still.set("incomplete", after.get("incomplete"));
      } catch (Exception e) {
        result.put("verificationError", "the check after the clean did not run, so what is still new is not known: " + e.getMessage());
      }
    } else {
      cleanPreviews.put(name, listed);
      result.put("next", objects.size() + members.size() + files.size() + folders.size() == 0 ? "Nothing to delete."
          : "Nothing deleted yet. Show this list to the user: what is new may also be another session's or job's (same "
            + "user, same library), and existedBefore names what was there before the session and was created again (a "
            + "rebuilt object, a rewritten EVFEVENT member): deleting removes it. If they agree, call clean again with "
            + "since and confirm: true, and keep: [the entries as listed here] for what stays.");
    }
    return toolResult(pretty.writeValueAsString(result), false);
  }

  /* A file or folder below a folder that is not going with it, named; null when everything in it goes */
  private static String heldBack(String folder, java.util.Map<String, List<String>> entriesByAncestor, Set<String> going) {
    List<String> descendants = entriesByAncestor.get(folder);
    if (descendants == null) return null;
    for (String path : descendants) {
      if (!going.contains(path)) return path;
    }
    return null;
  }

  /* One CL command on the build connection; false (and why in 'failed') when it failed */
  private boolean runCl(String command, ArrayNode failed, String label) {
    try (PreparedStatement ps = connection.prepareStatement("CALL QSYS2.QCMDEXC(?)")) {
      ps.setString(1, command);
      ps.execute();
      return true;
    } catch (SQLException e) {
      failed.add(label + ": " + e.getMessage());
      return false;
    }
  }

  /* Its compile's EVFEVENT member, when there is one (not every command writes it; same-named targets share it) */
  private void removeEventMember(String name) {
    try (PreparedStatement stmt = connection.prepareStatement(
           "SELECT 1 FROM QSYS2.SYSPARTITIONSTAT WHERE TABLE_NAME = 'EVFEVENT' AND SYSTEM_TABLE_MEMBER = ?" +
           " AND TABLE_SCHEMA = (SELECT SCHEMA_NAME FROM QSYS2.LIBRARY_LIST_INFO WHERE TYPE = 'CURRENT')")) {
      stmt.setString(1, name);
      try (java.sql.ResultSet rs = stmt.executeQuery()) {
        if (!rs.next()) return;
      }
    } catch (Exception e) {
      return;
    }
    try (PreparedStatement stmt = connection.prepareStatement("CALL QSYS2.QCMDEXC(?)")) {
      stmt.setString(1, "RMVM FILE(*CURLIB/EVFEVENT) MBR(" + name + ")");
      stmt.execute();
    } catch (Exception e) {
      logger.info("EVFEVENT member {} not removed: {}", name, e.getMessage());
    }
  }

  /* Connected, with the developer's library list (unqualified names resolve as in their compiles) */
  /* The connection's library list, then the spec's own CHGLIBL / CHGCURLIB hooks, as a build applies them */
  private void connectWithLibraryList() throws Exception {
    connectWithLibraryList(null);
  }

  /* loaded: the spec the caller read already (with --scan reading it scans the sources), null to read it here */
  private void connectWithLibraryList(BuildSpec loaded) throws Exception {
    connect();
    if (readOnlyMode) return;  // its library list is the libraries it reads
    List<CommandObject> toApply = new ArrayList<CommandObject>(
        MasterCompiler.libraryHooks(parser, MasterCompiler.code4i(parser)));
    BuildSpec spec = loaded;
    if (spec == null) {
      try {
        spec = loadSpecOrSettings();
      } catch (Exception noSpecYet) {
        File settings = specSettingsFile();
        if (settings != null && settings.isFile()) throw noSpecYet;
        spec = null;  // e.g. an empty repository import_source is filling
      }
    }
    if (spec != null) {
      for (CommandObject hook : spec.before) {
        if (CommandExecutor.isLibraryListCommand(hook)) toApply.add(hook);
      }
    }
    StringBuilder key = new StringBuilder();
    for (CommandObject hook : toApply) {
      if (key.length() > 0) key.append('\n');
      key.append(hook.getCommandStringWithoutSummary());
    }
    String signature = key.toString();
    if (signature.equals(appliedLiblHooks)) return;
    appliedLiblHooks = null;
    if (!toApply.isEmpty()) {
      CommandExecutor executor = new CommandExecutor(connection, parser.isDebug(), parser.isVerbose(), false);
      for (CommandObject hook : toApply) executor.executeCommand(hook);
    }
    appliedLiblHooks = signature;
  }

  private List<String> objectsArg(JsonNode args) {
    List<String> objects = new java.util.ArrayList<String>();
    for (JsonNode object : args.path("objects")) {
      if (!object.asText("").trim().isEmpty()) objects.add(object.asText().trim());
    }
    return objects;
  }

  /* The connection for queries (sql, checkRows), with the build connection's library list */
  private Connection readOnlyConnection() throws Exception {
    if (connections.onBuild(HostConnections.Purpose.READ_ONLY)) return connection;
    return read.get(SqlTools.libraryListCommand(connection));
  }

  /* SqlTools for queries on that connection: in a read-only transaction when it can write (--single-connection) */
  private SqlTools queryTools(List<String> allowed) {
    return new SqlTools(maxRows, mask, allowed).guarded(connections.mode.guardsQueries);
  }

  private ObjectNode sql(JsonNode args) throws Exception {
    String statement = args.path("statement").asText("").trim();
    if (statement.isEmpty()) return toolResult("Give the query in 'statement'", true);
    try {
      SqlTools.checkReadOnly(statement);
    } catch (IllegalArgumentException e) {
      return toolResult(e.getMessage() + ". The sql tool is read only.", true);
    }
    if (readOnlyMode) {
      try {
        SqlTools.checkLibraries(statement, readLibs);
      } catch (IllegalArgumentException e) {
        return toolResult(e.getMessage(), true);
      }
    }
    connectWithLibraryList();
    Connection reader = readOnlyConnection();
    try {
      if (ResultFiles.wanted(args)) {
        java.util.Map<String, String> set = new java.util.LinkedHashMap<String, String>();
        for (java.util.Iterator<java.util.Map.Entry<String, JsonNode>> it = args.path("set").fields(); it.hasNext();) {
          java.util.Map.Entry<String, JsonNode> e = it.next();
          set.put(e.getKey(), e.getValue().asText());
        }
        ObjectNode full = queryTools(readOnlyMode ? readLibs : null).queryForFile(reader, statement, args.path("maxRows").asInt(0), set,
            "inserts".equalsIgnoreCase(args.path("format").asText()));
        ObjectNode result = toolResult(pretty.writeValueAsString(full), false);
        /* MC on the PC writes the file here; on the IBM i (behind SSH) or as a read-only server, the PC side does */
        return readOnlyMode || IBMiDotEnv.isIBMi() ? result : ResultFiles.finish(args, result, projectDir());
      }
      ObjectNode result = queryTools(readOnlyMode ? readLibs : null).query(reader, statement, args.path("maxRows").asInt(0), args.path("maxColumns").asInt(0));
      return toolResult(pretty.writeValueAsString(result), false);
    } catch (java.sql.SQLException e) {
      String hint = "42703".equals(e.getSQLState()) ? columnsHint(reader, statement)  // a column the tables do not have
          : "4274K".equals(e.getSQLState()) ? SqlTools.routineParameters(reader, statement)  // a named argument a routine does not have
          : "";
      for (Map.Entry<Pattern, String> route : SQL_ROUTES.entrySet()) {
        if (route.getKey().matcher(statement).find() && String.valueOf(e.getMessage()).toUpperCase().contains("QTEMP")) {
          hint += route.getValue();
        }
      }
      return toolResult("SQL error " + e.getSQLState() + " (" + e.getErrorCode() + "): " + e.getMessage() + hint, true);
    }
  }

  /* Functions sql cannot run (they write a work file in QTEMP, which its read-only guard refuses: the error names QTEMP),
     and the tool that reads the same */
  static final Map<Pattern, String> SQL_ROUTES = new LinkedHashMap<Pattern, String>();
  static {
    SQL_ROUTES.put(Pattern.compile("\\bSPOOLED_FILE_DATA\\b", Pattern.CASE_INSENSITIVE),
        ". SYSTOOLS.SPOOLED_FILE_DATA writes a work file in QTEMP, which sql's read-only connection or transaction refuses: "
        + "read the spooled file with the spool tool instead (this user's files, e.g. QPJOBLOG of a submitted job or the "
        + "QPRTJOB output of MC's server jobs: list them, then give file, job and number)");
  }

  private static final java.util.regex.Pattern QUERY_TABLE = java.util.regex.Pattern.compile(
      "\\b(?:FROM|JOIN)\\s+(?:([A-Z$#@][A-Z0-9_$#@]*)\\s*[./]\\s*)?([A-Z$#@][A-Z0-9_$#@]*)", java.util.regex.Pattern.CASE_INSENSITIVE);

  /* SQL0206 (column not found): the columns of the query's tables, so the right name is one call away */
  private String columnsHint(Connection readOnly, String statement) {
    StringBuilder hint = new StringBuilder();
    java.util.Set<String> seen = new java.util.LinkedHashSet<String>();
    int tables = 0;
    java.util.regex.Matcher m = QUERY_TABLE.matcher(statement);
    while (m.find() && tables < 5) {
      String lib = m.group(1) != null ? m.group(1).toUpperCase() : null;
      String table = m.group(2).toUpperCase();
      if (table.equals("TABLE") || table.equals("LATERAL") || !seen.add((lib != null ? lib + "." : "") + table)) continue;
      tables++;
      String where = lib != null ? "C.TABLE_SCHEMA = ?" : "C.TABLE_SCHEMA = (SELECT L.SCHEMA_NAME FROM QSYS2.LIBRARY_LIST_INFO L "
          + "WHERE L.ORDINAL_POSITION = (SELECT MIN(L2.ORDINAL_POSITION) FROM QSYS2.LIBRARY_LIST_INFO L2 JOIN QSYS2.SYSTABLES T "
          + "ON T.TABLE_SCHEMA = L2.SCHEMA_NAME AND (T.TABLE_NAME = ? OR T.SYSTEM_TABLE_NAME = ?)))";
      try (java.sql.PreparedStatement stmt = readOnly.prepareStatement("SELECT C.TABLE_SCHEMA, C.COLUMN_NAME, C.SYSTEM_COLUMN_NAME "
          + "FROM QSYS2.SYSCOLUMNS2 C WHERE " + where + " AND (C.TABLE_NAME = ? OR C.SYSTEM_TABLE_NAME = ?) "
          + "FETCH FIRST 120 ROWS ONLY")) {
        int p = 1;
        if (lib != null) stmt.setString(p++, lib);
        else { stmt.setString(p++, table); stmt.setString(p++, table); }
        stmt.setString(p++, table);
        stmt.setString(p, table);
        stmt.setQueryTimeout(30);
        StringBuilder columns = new StringBuilder();
        String schema = null;
        try (java.sql.ResultSet rs = stmt.executeQuery()) {
          while (rs.next()) {
            schema = rs.getString(1).trim();
            String name = rs.getString(2).trim();
            String system = rs.getString(3) != null ? rs.getString(3).trim() : name;
            columns.append(columns.length() > 0 ? ", " : "").append(name).append(system.equals(name) ? "" : " (" + system + ")");
          }
        }
        if (schema != null && seen.add("=" + schema + "." + table)) {
          hint.append("\nColumns of ").append(schema).append('.').append(table).append(": ").append(columns);
        }
      } catch (Exception e) {
        logger.info("No column list for {}: {}", table, e.getMessage());
      }
    }
    return hint.toString();
  }

  /* ifs_read: MC on the IBM i reads the file itself, elsewhere through SQL; what it is from SQL either way */
  private ObjectNode ifsRead(JsonNode args) throws Exception {
    return ifsOnBuildJob("ifs_read", args);
  }

  private ObjectNode ifsList(JsonNode args) throws Exception {
    return ifsOnBuildJob("ifs_list", args);
  }

  private ObjectNode ifsOnBuildJob(String name, JsonNode args) throws Exception {
    try {
      IfsFiles.path(args);  // refused before connecting
    } catch (IllegalArgumentException e) {
      return toolResult(e.getMessage(), true);
    }
    connect();
    return ifsTool(name, args, connection);
  }

  /* ifs_read / ifs_list on a connection: the build job's, or the read-only one while that job is busy */
  private ObjectNode ifsTool(String name, JsonNode args, Connection on) throws Exception {
    try {
      ObjectNode answer = name.equals("ifs_list") ? IfsFiles.list(on, args)
          : IfsFiles.read(on, args, IBMiDotEnv.isIBMi() ? IfsFiles.LOCAL : IfsFiles.overSql(on));
      return toolResult(pretty.writeValueAsString(answer), false);
    } catch (IllegalArgumentException e) {
      return toolResult(e.getMessage(), true);
    }
  }

  private ObjectNode findObject(JsonNode args) throws Exception {
    String name = args.path("name").asText("").trim();
    if (name.isEmpty()) return toolResult("Give the object 'name'", true);
    connectWithLibraryList();
    return toolResult(pretty.writeValueAsString(new SqlTools().findObject(connection, name, args.path("type").asText(null))), false);
  }

  private ObjectNode status() throws Exception {
    ObjectNode result = mapper.createObjectNode();
    result.put("version", MasterCompiler.version());
    if (readOnlyMode) {
      try {
        connect();
      } catch (Exception e) {
        result.put("state", "failed");
        result.put("readOnly", true);
        result.put("error", e.getMessage());
        return toolResult(pretty.writeValueAsString(result), false);
      }
      result.put("state", "ready");
      result.put("readOnly", true);
      result.put("user", system.getUserId());
      result.put("system", system.getSystemName());
      result.put("libraries", String.join(" ", readLibs));
      if (!mask.isEmpty()) result.put("maskColumns", String.join(" ", mask));
      result.set("hostConnections", connections.toJson());
      return toolResult(pretty.writeValueAsString(result), false);
    }
    if (parser.hasProject()) {
      result.put("projectFolder", projectDir().getAbsolutePath());
      result.put("spec", specName());
    } else {
      result.put("project", "none");
      result.put("note", NO_PROJECT);
    }
    ArrayNode prot = result.putArray("protectedLibs");
    for (String lib : protectedLibs()) prot.add(lib);
    BuildSpec loadedSpec = null;
    try {
      loadedSpec = loadSpecOrSettings();
      ArrayNode up = result.putArray("uploadFolders");  // where upload_file may write on the IBM i
      for (String f : loadedSpec.uploadFolders) up.add(f);
      ArrayNode from = result.putArray("uploadSources");  // folders on the PC it may take files from, besides the project
      for (String f : loadedSpec.uploadSources) from.add(f);
    } catch (Exception noSpec) { /* shown without them */ }
    if (signOn == null) signOn = buildSignOn();
    if (signOn != null) SignOnGuard.known(signOn);
    /* Not connected (a rejected password, a network error): status still answers, with why */
    /* One answer to "can I use it": ready (signed on, the tools work) or failed (error says why) */
    try {
      connectWithLibraryList(loadedSpec);
      result.put("state", "ready");
      result.put("user", system.getUserId());
      result.put("system", system.getSystemName());
      SqlTools.LibraryListState libState = SqlTools.libraryListState(connection);
      result.put("currentLibrary", libState.currentLibrary);
      result.put("libraryList", String.join(" ", libState.libraryList));
      result.put("libraryListCommand", libState.command);  // the same for another job (screen_open)
      Integer screens = screenCcsid();
      if (screens != null) result.put("screenCcsid", screens);
      ArrayNode orphans = orphanedJobs;
      if (orphans != null) {
        result.set("orphanedJobs", orphans);
        result.put("orphanedJobsNote", OrphanJobs.NOTE);
      }
    } catch (Exception e) {
      result.put("state", "failed");
      result.put("error", e.getMessage());
    }
    if (!IBMiDotEnv.isIBMi() && TrustStores.caStore() == null) result.put("tls", TrustStores.NO_CA);
    result.set("hostConnections", connections.toJson());
    if (SignOnBudget.status() != null) result.set("signOnBudget", SignOnBudget.status());
    if (router() != null) result.set("connections", router.connectionsStatus());
    return toolResult(pretty.writeValueAsString(result), false);
  }

  /* copy_rows: the rows the router read on the other system, inserted into the current library */
  private ObjectNode copyRows(JsonNode args) throws Exception {
    if (!args.has("fetched")) {
      return toolResult("copy_rows runs from MasterCompiler on the PC (the mastercompiler MCP server in VS Code), which "
          + "reads the other system; it needs connections.readOnly in the spec", true);
    }
    connectWithLibraryList();
    String from = args.path("from").asText("").trim();
    String to = args.path("to").asText("").trim();
    if (to.isEmpty()) to = from.substring(from.replace('.', '/').lastIndexOf('/') + 1);
    String target = RowCopier.target(to, currentLibrary(), protectedLibs());
    boolean confirm = args.path("confirm").asBoolean(false);
    Connection writer = !confirm ? null : connections.onBuild(HostConnections.Purpose.COPY) ? connection
        : connections.open(HostConnections.Purpose.COPY, "copy_rows", () -> RowCopier.writeConnection(system, SqlTools.libraryList(connection)));
    try {
      ObjectNode result = RowCopier.copy(args.get("fetched"), args.path("fromConnection").asText(), target,
          args.path("deleteWhere").asText(null), connection, writer);
      return toolResult(pretty.writeValueAsString(result), false);
    } finally {
      if (writer != null && writer != connection) {
        writer.close();
        connections.closed(HostConnections.Purpose.COPY, "copy_rows done");
      }
    }
  }

  /* The file holding protectedLibs and overlay settings: --base, the scan's mc-base.yaml, or the -f / build.yaml spec */
  private File specSettingsFile() {
    if (!parser.hasProject()) return null;
    if (parser.getBaseFile() != null) return new File(parser.getBaseFile());
    if (parser.hasScan()) return new File(parser.getScanRoot(), SpecGenerator.DEFAULT_BASE_NAME);
    if (parser.hasFile()) return new File(parser.getYamlFile());
    return null;
  }

  /* Reads spec settings (before library-list hooks, uploadFolders) without scanning sources in --scan / --from-tobi */
  private BuildSpec loadSpecOrSettings() throws Exception {
    if (!parser.hasProject()) return new BuildSpec();
    if (parser.hasScan()) {
      File base = specSettingsFile();
      return base != null && base.isFile() ? Utilities.deserializeOverlay(base.getPath()) : new BuildSpec();
    }
    if (parser.hasTobi()) {
      return new BuildSpec();
    }
    return loadSpec();
  }

  /* What a refusal for missing protectedLibs asks for: the line, and the file on the user's PC it goes in */
  private String protectedLibsHint() {
    File file = specSettingsFile();
    if (file == null) return ProtectedLibs.howToSet(null);
    boolean exists = file.isFile();
    String path = file.getAbsolutePath();
    /* --mcp --ssh: this runs on the IBM i, in the uploaded copy; the user edits the file in the project on the PC */
    String local = parser.getLocalProject();
    String copy = projectDir().getAbsolutePath();
    if (local != null && path.startsWith(copy)) {
      String rest = path.substring(copy.length());
      path = local + (local.contains("\\") ? rest.replace('/', '\\') : rest);  // a Windows PC keeps its separators
    }
    return ProtectedLibs.howToSet(path, exists);
  }

  /* The spec's protectedLibs and --protected-libs / MC_PROTECTED_LIBS (those even without a spec file) */
  private List<String> protectedLibs() {
    List<String> libs = new ArrayList<String>();
    try {
      File file = specSettingsFile();
      if (file != null && file.isFile()) {
        BuildSpec spec = parser.hasScan() ? Utilities.deserializeOverlay(file.getPath()) : loadSpec();
        for (String lib : spec.protectedLibs) if (lib != null && !lib.trim().isEmpty()) libs.add(lib.trim().toUpperCase());
      }
    } catch (Exception invalidOrNoSpec) {
      // the flag's still count
    }
    return ProtectedLibs.add(libs, parser.getProtectedLibs());
  }

  private ObjectNode callProgram(JsonNode args, boolean debug) throws Exception {
    String tool = debug ? "debug_program" : "call_program";
    String requested = args.path("program").asText("").trim().toUpperCase();
    if (requested.isEmpty()) return toolResult("Give the 'program'", true);
    connectWithLibraryList();
    String curlib = currentLibrary();
    String library = requested.contains("/") ? requested.substring(0, requested.indexOf('/')) : curlib;
    String program = requested.substring(requested.indexOf('/') + 1);
    if (!library.equalsIgnoreCase(curlib)) {
      return toolResult(tool + " runs only programs in the current library (" + curlib + "), not " + library + ".", true);
    }

    /* A program the project builds, so its source can be checked */
    BuildSpec spec = loadSpec();
    TargetKey target = null;
    for (TargetKey key : spec.targets.keySet()) {
      if (key.getObjectName().equalsIgnoreCase(program) && key.getObjectTypeEnum() == CompilationPattern.ObjectType.PGM) target = key;
    }
    if (target == null || !target.containsStreamFile()) {
      return toolResult(program + " is not a program this project builds from a source file: " + tool + " only runs those "
          + "(their source is checked for writes to protected libraries first).", true);
    }
    File source = new File(target.getStreamFile());
    if (!source.isAbsolute()) source = new File(spec.getBaseDirectory() != null ? spec.getBaseDirectory() : projectDir().getPath(), target.getStreamFile());

    List<String> sourceLines = java.nio.file.Files.readAllLines(source.toPath(), java.nio.charset.StandardCharsets.UTF_8);
    ObjectNode result = mapper.createObjectNode();
    result.put("program", curlib + "/" + program);
    ArrayNode writes = result.putArray("writes");
    List<String> forbidden = new java.util.ArrayList<String>();
    for (java.util.Map.Entry<String, java.util.TreeSet<String>> file : FileWrites.parse(sourceLines).entrySet()) {
      String name = file.getKey();
      String lib = name.contains("/") ? name.substring(0, name.indexOf('/')) : SqlTools.libraryOf(connection, name, "*FILE");
      if (lib == null) lib = SqlTools.NOT_ON_LIST;
      String line = name.substring(name.indexOf('/') + 1) + " " + String.join("/", file.getValue()) + " -> " + (lib.isEmpty() ? "?" : lib);
      writes.add(line);
      final String l = lib;
      if (spec.protectedLibs.stream().anyMatch(p -> p.trim().equalsIgnoreCase(l))) forbidden.add(line);
    }
    if (!forbidden.isEmpty()) {
      return toolResult("Refused: " + program + " can write to a protected library: " + String.join("; ", forbidden), true);
    }
    if (writes.size() > 0 && spec.protectedLibs.isEmpty()) {
      return toolResult("Refused: " + program + " can change files (" + writes + ") and the spec sets no protectedLibs, so "
          + "nothing keeps it from production data. " + protectedLibsHint(), true);
    }
    /* Database writes are checked; other effects (jobs, the IFS, commands run by text) are only listed */
    String debugLines = null;
    List<String> debugVariables = null;
    int maxHits = Math.max(1, Math.min(args.path("maxHits").asInt(10), 50));
    /* A batch job has no display: a WORKSTN program stops at the open of its display file (RNX1217) */
    if (!debug && ProgramDebugger.usesDisplay(sourceLines)) {
      result.put("displayFile", program + " seems to use a display file (WORKSTN, EXFMT, SNDRCVF or a CL DCLF): call_program "
          + "runs it in a batch job with no display, where it stops at the open of that file (RNX1217). Run it with "
          + "screen_open / screen_send instead. A CL DCLF of a database file is fine.");
    }
    if (debug) {
      if (spec.protectedLibs.stream().anyMatch(p -> p.trim().equalsIgnoreCase(curlib))) {
        return toolResult("Refused: debug_program creates its helper " + ProgramDebugger.HELPER + " in the current library "
            + curlib + ", which is in protectedLibs.", true);
      }
      if (ProgramDebugger.usesDisplay(sourceLines)) {
        return toolResult(program + " uses a display file: at a screen it waits for a key, so it cannot be debugged without "
            + "a terminal. Use screen_open (STRDBG in that session).", true);
      }
      try {
        debugLines = ProgramDebugger.lines(args.path("breakpoints"));
        debugVariables = ProgramDebugger.variables(args.path("variables"));
      } catch (IllegalArgumentException e) {
        return toolResult(e.getMessage(), true);
      }
      result.put("breakpoints", debugLines);
      result.set("variables", mapper.valueToTree(debugVariables));
      result.put("maxHits", maxHits);
      result.put("debugNote", ProgramDebugger.note() + " The debug helper " + ProgramDebugger.HELPER + " is created in "
          + curlib + " the first time.");
    }
    ArrayNode effects = result.putArray("otherEffects");
    for (String effect : FileWrites.otherEffects(sourceLines)) effects.add(effect);
    result.put("notChecked", "Only database file writes are checked against protectedLibs. otherEffects lists what the "
        + "source names besides them (submitted jobs, ended jobs, Qshell, IFS files, commands run by text, programs it "
        + "calls); none of those is checked, and a CALLed program's own effects are not seen" + (effects.size() == 0
        ? ". None was found in this source, which does not mean there are none" : ""));
    result.set("parameters", args.path("parameters"));
    /* checkRows: the same queries before and after the call */
    List<RowChanges> checks;
    try {
      checks = RowChanges.parse(args.path("checkRows"));
    } catch (IllegalArgumentException e) {
      return toolResult(e.getMessage(), true);
    }
    SqlTools rowTools = queryTools(null);
    List<java.util.Map<String, java.util.Map<String, String>>> before = new java.util.ArrayList<java.util.Map<String, java.util.Map<String, String>>>();
    if (!checks.isEmpty()) {
      try {
        Connection reader = readOnlyConnection();
        for (RowChanges check : checks) before.add(check.snapshot(rowTools, reader));
      } catch (IllegalArgumentException e) {
        return toolResult("checkRows: " + e.getMessage(), true);
      } catch (java.sql.SQLException e) {
        return toolResult("checkRows: SQL error " + e.getSQLState() + " (" + e.getErrorCode() + "): " + e.getMessage(), true);
      }
    }
    if (!args.path("confirm").asBoolean(false)) {
      if (!checks.isEmpty()) {
        ArrayNode counts = result.putArray("checkRows");
        for (int i = 0; i < checks.size(); i++) counts.addObject().put("sql", checks.get(i).sql).put("rowsNow", before.get(i).size());
      }
      result.put("next", "Nothing ran. Show this to the user; if they agree, call again with confirm: true.");
      return toolResult(pretty.writeValueAsString(result), false);
    }
    /* The calls' job (the COMMAND host server) keeps the service programs it activated: after a build, a new job */
    if (objectsChanged) {
      objectsChanged = false;
      connections.nextReason(HostConnections.Purpose.COMMAND, "a build ran since the last call: a new job activates the objects as they are now");
      system.disconnectService(AS400.COMMAND);
      result.put("newJob", "A build ran since the last call: this call starts a new job, so it activates the objects as they "
          + "are now (unless the system reuses its remote command jobs)");
    }
    connections.beforeService(HostConnections.Purpose.COMMAND);  // --max-sign-ons: its command job signs on
    if (debug && !IBMiDotEnv.isIBMi()) connections.beforeService(HostConnections.Purpose.FILES);  // the helper's source
    ProgramCaller.Around around = null;
    if (debug) {
      String helper = ProgramDebugger.ensureHelper(system, connection, curlib);
      around = ProgramDebugger.around(system, curlib, program, debugLines, debugVariables, maxHits);
      result.put("debugHelper", helper);
    }
    Timestamp started = CallRunner.serverTime(connection);
    ObjectNode ran = ProgramCaller.call(system, curlib, program, args.path("parameters").isArray()
        ? args.path("parameters") : mapper.createArrayNode(), SqlTools.libraryList(connection), curlib, around);
    if (debug) ran.put("debugHelper", result.path("debugHelper").asText());
    /* What it printed (QPRINT): the call's batch job has no display, so DSPLY shows nothing */
    else CallRunner.collectSpool(system, connection, ran, started);
    if (result.has("newJob")) ran.set("newJob", result.get("newJob"));
    ran.set("writes", writes);
    ran.set("otherEffects", effects);
    if (!checks.isEmpty()) {
      ArrayNode changes = ran.putArray("rowChanges");
      List<String> masked = new java.util.ArrayList<String>();
      for (String m : mask) masked.add(m.toUpperCase(java.util.Locale.ROOT));
      for (int i = 0; i < checks.size(); i++) {
        try {
          changes.add(checks.get(i).compare(before.get(i), checks.get(i).snapshot(rowTools, readOnlyConnection()), masked));
        } catch (Exception e) {
          changes.addObject().put("sql", checks.get(i).sql).put("error", "Could not read the rows after the call: " + e.getMessage());
        }
      }
    }
    return toolResult(pretty.writeValueAsString(ran), !ran.path("success").asBoolean(false));
  }

  private ObjectNode spool(JsonNode args) throws Exception {
    connect();
    try {
      return toolResult(pretty.writeValueAsString(SpoolFiles.handle(connection, args)), false);
    } catch (IllegalArgumentException e) {
      return toolResult(e.getMessage(), true);
    }
  }

  /* run_command: one CL command in the build job, after a preview the user agreed to; logged in .mc/commands.log */
  /* What run_command refuses from its arguments alone (no connection needed); null when they are right */
  static String commandRefusal(JsonNode args) {
    String command = args.path("command").asText("").trim();
    if (command.isEmpty()) return "Give the CL 'command', e.g. SBMJOB CMD(CALL PGM(PGM1)) JOB(JOB1)";
    if (args.path("pase").asBoolean(false)) command = QshOutput.pase(command);
    if (command.contains("\n") || command.contains("\r") || command.length() > 5000) {
      return "'command' is one CL command on one line (up to 5000 characters)";
    }
    if (args.path("timeout").asInt(0) < 0) return "timeout is a number of seconds (0: none)";
    if (args.has("ignoreErrors") && !args.get("ignoreErrors").isArray()) return "ignoreErrors is a list of message ids, e.g. [\"CPF2105\"]";
    try {
      List<String> given = new ArrayList<String>();
      for (JsonNode id : args.path("ignoreErrors")) given.add(id.asText(""));
      CommandExecutor.messageIds(given, "ignoreErrors");
    } catch (IllegalArgumentException e) {
      return e.getMessage();
    }
    return null;
  }

  private ObjectNode runCommand(JsonNode args) throws Exception {
    String wrong = commandRefusal(args);
    if (wrong != null) return toolResult(wrong, true);
    String command = args.path("command").asText("").trim();
    if (args.path("pase").asBoolean(false)) command = QshOutput.pase(command);  // a PASE shell line, run by sh in MC's job
    int timeout = args.path("timeout").asInt(0);
    List<String> given = new ArrayList<String>();
    for (JsonNode id : args.path("ignoreErrors")) given.add(id.asText(""));
    /* ignoreErrors: escape messages that end it as expected (DLTF of a file not there: CPF2105); checked above */
    List<String> ignorable = CommandExecutor.messageIds(given, "ignoreErrors");
    String upper = command.toUpperCase(java.util.Locale.ROOT);
    boolean display = ReadOnlyCommands.isOne(command);  // reads only: protectedLibs may be named
    List<String> protLibs = protectedLibs();
    if (display) {
      connectWithLibraryList();
      String refused = ReadOnlyCommands.check(command, currentLibrary(), protLibs);
      if (refused != null) return toolResult("Refused: " + refused, true);
      command = ReadOnlyCommands.fromQsys(command);
    } else if (protLibs.isEmpty()) {
      return toolResult("Refused: the spec sets no protectedLibs, so nothing keeps a command from production data. "
          + protectedLibsHint(), true);
    }
    for (String lib : display ? Collections.<String>emptyList() : protLibs) {
      if (java.util.regex.Pattern.compile("(?<![A-Z0-9_$#@])" + java.util.regex.Pattern.quote(lib.trim().toUpperCase(java.util.Locale.ROOT))
          + "(?![A-Z0-9_$#@])").matcher(upper).find()) {
        return toolResult("Refused: the command names " + lib.trim().toUpperCase() + ", a protectedLibs library", true);
      }
    }
    connectWithLibraryList();
    ObjectNode result = mapper.createObjectNode();
    result.put("command", command);
    result.put("job", buildJob);
    result.put("user", system.getUserId());
    result.put("currentLibrary", currentLibrary());
    if (!ignorable.isEmpty()) result.set("ignoreErrors", mapper.valueToTree(ignorable));
    if (timeout > 0) result.put("timeout", timeout + " s: then the job is looked at and the command stopped (cancel, then ENDJOB)");
    if (QshOutput.qshellPipe(command)) result.put("warning", QshOutput.PIPE_WARNING);
    if (display) {
      result.put("readsOnly", ReadOnlyCommands.name(command) + " only displays: it may name protectedLibs libraries. Its "
          + "output is a spooled file (OUTPUT(*PRINT): read it with spool) or the outfile it names in the current library "
          + "or QTEMP (read it with sql)");
    } else {
      result.put("notChecked", "It runs as written in MasterCompiler's job, as this user, with the spec's library list. "
          + "Only the protectedLibs names are checked (as words in the command); what the command or the programs it "
          + "calls or submits do is not");
    }
    if (!args.path("confirm").asBoolean(false)) {
      result.put("next", "Nothing ran. Show this to the user; if they agree, call again with confirm: true.");
      return toolResult(pretty.writeValueAsString(result), false);
    }
    CommandExecutor executor = new CommandExecutor(connection, parser.isDebug(), parser.isVerbose(), false)
        .ignoreMessages(ProtectedLibs.list(specSettingsFile(), "ignoreMessages"));
    /* Followed like a build's command: whats_running shows it, cancel stops it (a CALL that hangs, a MSGW) */
    BuildProgress progress = startingCommand != null ? startingCommand : BuildProgress.command("c" + System.currentTimeMillis());
    progress.stage("running the command");
    progress.jobName = buildJob;
    executor.watch(progress, jobWatch, null);
    QshOutput qsh = null;  // Qshell: what the command prints comes back in the answer, not in a QPRINT spool
    if (QshOutput.captures(command)) {
      try {
        qsh = QshOutput.start(connection);
      } catch (SQLException e) {
        result.put("outputNotCaptured", e.getMessage());
      }
    }
    try {
      return runConfirmed(command, ignorable, timeout, executor, progress, qsh, result);
    } finally {
      appliedLiblHooks = null;  // any CL command may change the job's library list
      /* whatever happened: the file goes (through the file system, also when the job was ended), the variable back */
      if (qsh != null && !qsh.close(connection, ifsDeleter())) connectionGone = true;  // the next call: a new job
    }
  }

  /* run_command once confirmed: runs it, then the answer (Qshell's output with it) and the log line */
  private ObjectNode runConfirmed(String command, List<String> ignorable, int timeout, CommandExecutor executor,
      BuildProgress progress, QshOutput qsh, ObjectNode result) throws Exception {
    Timestamp since = executor.getCurrentTime();
    commandRun = progress;
    boolean ok = true;
    List<String> ignored = null;  // the escape messages of a failure ignoreErrors accepts
    String failure = null;  // the failed call's own text, when the joblog has no message that says why
    try {
      executor.executeCommand(command.replace("'", "''"), since, timeout);  // inside QCMDEXC('...'): quotes doubled
    } catch (CompilerException e) {
      ok = false;
      failure = e.getCause() != null && e.getCause().getMessage() != null ? e.getCause().getMessage() : e.getMessage();
      if (progress.cancelRequested) result.put("cancelled", progress.cancelSteps);
      /* ended by escape messages that are all expected; never a cancel, nor a job whose joblog is gone */
      if (!ignorable.isEmpty() && !progress.cancelRequested && !progress.jobEnded && executor.getTimeouts().isEmpty()) {
        try {
          List<String> escapes = executor.escapeMessages(since);
          if (!escapes.isEmpty() && ignorable.containsAll(escapes)) ignored = escapes;
        } catch (CompilerException lost) {
          logger.info("No joblog to check ignoreErrors against: {}", lost.getMessage());
        }
      }
    }
    if (!executor.getTimeouts().isEmpty()) result.set("timedOut", mapper.valueToTree(executor.getTimeouts().get(0)));
    if (progress.jobEnded) {  // ENDJOB ended it (a timeout, a cancel): no joblog to read, the next call gets a new job
      connectionGone = true;
      result.put("success", false);
      result.put("error", "The job was ended " + (result.has("timedOut") ? "after the timeout: " + executor.getTimeouts().get(0).stopped
          : "by the cancel: " + progress.cancelSteps));
      logCommand(command, "ended");
      return toolResult(pretty.writeValueAsString(result), true);
    }
    result.put("success", ok || ignored != null);
    List<BuildReport.JoblogMessage> joblog = executor.getJoblogMessages(since);
    if (ignored != null) {
      result.set("ignored", mapper.valueToTree(new ArrayList<String>(new LinkedHashSet<String>(ignored))));
      result.put("ignoredError", CommandFailure.summary(joblog, Collections.<BuildReport.CompileError>emptyList(), failure));
    } else if (!ok) {
      /* why, in one line (also the --rpc error's message); an SQL precompiler's errors are in its listing */
      List<BuildReport.CompileError> listing = CommandFailure.listingName(command) == null
          ? Collections.<BuildReport.CompileError>emptyList()
          : CommandFailure.listing(connection, command, since, executor.getCurrentTime());
      result.put("error", CommandFailure.summary(joblog, listing, failure));
      if (!listing.isEmpty()) {
        ArrayNode listed = result.putArray("listing");
        for (BuildReport.CompileError e : listing) {
          listed.addObject().put("id", e.id).put("severity", e.severity).put("record", e.line).put("text", e.message);
        }
      }
    }
    if (qsh != null) qsh.read(connection, IBMiDotEnv.isIBMi() ? IfsFiles.LOCAL : IfsFiles.overSql(connection), joblog, result);
    ArrayNode messages = result.putArray("messages");
    for (BuildReport.JoblogMessage m : joblog) {
      messages.addObject().put("id", m.id).put("severity", m.severity).put("text", m.text);
    }
    logCommand(command, ok ? "ok" : ignored != null ? "ignored " + String.join(" ", ignored) : "failed");
    return toolResult(pretty.writeValueAsString(result), !ok && ignored == null);
  }

  /* .mc/commands.log: every confirmed command and how it ended */
  private void logCommand(String command, String outcome) {
    try {
      File log = new File(projectDir(), ".mc/commands.log");
      log.getParentFile().mkdirs();
      java.nio.file.Files.write(log.toPath(), (java.time.OffsetDateTime.now().withNano(0) + " " + system.getUserId() + " "
          + outcome + ": " + command + System.lineSeparator()).getBytes(java.nio.charset.StandardCharsets.UTF_8),
          java.nio.file.StandardOpenOption.CREATE, java.nio.file.StandardOpenOption.APPEND);
    } catch (Exception e) {
      logger.warn("Could not log the command: {}", e.getMessage());
    }
  }

  /*
   * Where a file of MC's is deleted from: MC on the IBM i deletes it itself; elsewhere the job (QshOutput.byJob), and
   * the host servers' IFS access only when the job is gone, within the sign-ons
   */
  private QshOutput.Deleter ifsDeleter() {
    if (IBMiDotEnv.isIBMi()) return path -> java.nio.file.Files.deleteIfExists(java.nio.file.Paths.get(path));
    return QshOutput.byJob(connection, path -> {
      connections.beforeService(HostConnections.Purpose.FILES);
      IFSFile file = new IFSFile(system, path);
      if (!file.delete() && file.exists()) throw new java.io.IOException("the IFS access did not delete " + path);
    });
  }

  /* The file is on the PC: MC on the PC uploads (over SSH the proxy does, before this server sees the call) */
  private ObjectNode uploadFile(JsonNode args) throws Exception {
    if (IBMiDotEnv.isIBMi()) {
      return toolResult("upload_file runs where the project's files are: MasterCompiler on the PC (VS Code) uploads them", true);
    }
    connect();
    connections.beforeService(HostConnections.Purpose.FILES);
    try {
      return toolResult(pretty.writeValueAsString(FileUpload.handle(args, projectDir(), FileUpload.over(system))), false);
    } catch (IllegalArgumentException e) {
      return toolResult(e.getMessage(), true);
    }
  }

  /*
   * Into the project's .mc/results/ (over SSH the proxy downloads with SFTP, before this server sees the call). A
   * member or toCcsid: this job copies it into a stream file first. On the IBM i that copy is the whole answer (in
   * the project's .mc/results/ there): the proxy on the PC downloads and deletes it.
   */
  /*
   * download_object; eachObject: a save file per object, each its own download. On the IBM i the answer is the objects
   * there (found): MasterCompiler on the PC saves and downloads each
   */
  private ObjectNode downloadObject(JsonNode args) throws Exception {
    try {
      ObjectDownload.Each request = ObjectDownload.each(args);
      if (request == null) return downloadFile(args);
      connectWithLibraryList();
      ObjectNode found = ObjectDownload.found(connection, request);
      if (IBMiDotEnv.isIBMi()) {
        found.put("next", "MasterCompiler on the PC saves and downloads each of these objects into its own save file");
        return toolResult(pretty.writeValueAsString(found), false);
      }
      return ObjectDownload.each(ObjectDownload.parts(request, found), found.get("notFound"), projectDir(), this::downloadFile);
    } catch (IllegalArgumentException e) {
      return toolResult(e.getMessage(), true);
    }
  }

  private ObjectNode downloadFile(JsonNode args) throws Exception {
    boolean staged = FileDownload.stageKind(args) != null;
    if (IBMiDotEnv.isIBMi()) {
      if (!staged) {
        return toolResult("download_file brings a file to the PC: MasterCompiler on the PC (over SSH, or with the host servers) "
            + "runs it", true);
      }
      ObjectNode copy = mapper.createObjectNode();
      try {
        File results = FileDownload.resultsFolder(projectDir());
        FileDownload.deleteStale(results);
        copy.put("staged", stageDownload(args, results.getPath()));
      } catch (IllegalArgumentException e) {
        return toolResult(e.getMessage(), true);
      }
      return toolResult(pretty.writeValueAsString(copy), false);
    }
    FileDownload.Destination to;
    try {
      to = FileDownload.destination(args, projectDir());  // every argument checked before connecting
    } catch (IllegalArgumentException e) {
      return toolResult(e.getMessage(), true);
    }
    ObjectNode preview = to.preview();
    if (preview != null) return toolResult(pretty.writeValueAsString(preview), false);
    connect();
    connections.beforeService(HostConnections.Purpose.FILES);
    try {
      if (!staged) return toolResult(pretty.writeValueAsString(FileDownload.handle(args, to, FileDownload.over(system))), false);
      String home = "/home/" + system.getUserId();  // a folder of this user's: the copy is not readable by all meanwhile
      if (!new IFSFile(system, home).isDirectory()) return toolResult("A download with 'object', 'member' or 'toCcsid' copies into " + home + ", which does not exist", true);
      String copy = stageDownload(args, home);
      try {
        return toolResult(pretty.writeValueAsString(FileDownload.handleStaged(args, copy, to, FileDownload.over(system))), false);
      } finally {
        new IFSFile(system, copy).delete();
      }
    } catch (IllegalArgumentException e) {
      return toolResult(e.getMessage(), true);
    }
  }

  /*
   * Why a command run through QCMDEXC since 'since' failed: its escape message and the diagnostics before it (CPF3770
   * 'no objects saved' says why only in its CPF3760s), as run_command says it; the call's own text without them
   */
  static String whyFailed(CommandExecutor executor, Timestamp since, SQLException e) {
    try {
      return CommandFailure.summary(executor.getJoblogMessages(since), Collections.<BuildReport.CompileError>emptyList(), e.getMessage());
    } catch (RuntimeException unread) {
      return e.getMessage();
    }
  }

  /* A download's copy into a stream file in folder, by this job (it sees its QTEMP); returns the copy's path */
  private String stageDownload(JsonNode args, String folder) throws Exception {
    String copy = FileDownload.stagedPath(folder);
    FileDownload.Staging how = FileDownload.staging(args, copy);  // wrong arguments: refused before anything runs
    connectWithLibraryList();
    CommandExecutor executor = new CommandExecutor(connection, false, false, false);
    Timestamp since = executor.getCurrentTime();  // the joblog says why a command failed (SAVOBJ: a diagnostic per object)
    int done = 0;
    try (PreparedStatement ps = connection.prepareStatement("CALL QSYS2.QCMDEXC(?)")) {
      try {
        for (String command : how.commands) {
          ps.setString(1, command);
          ps.execute();
          done++;
        }
      } catch (SQLException e) {
        /* a copy cut off half way (a conversion error, the disk full) is not left there */
        if (IBMiDotEnv.isIBMi()) java.nio.file.Files.deleteIfExists(java.nio.file.Paths.get(copy));
        else new IFSFile(system, copy).delete();
        throw new IllegalArgumentException("The copy for the download failed: " + how.commands.get(done) + ": "
            + whyFailed(executor, since, e));
      } finally {
        if (how.cleanup != null && done > 0) {
          try {
            ps.setString(1, how.cleanup);
            ps.execute();
          } catch (SQLException e) {
            logger.warn("{} failed: {}", how.cleanup, e.getMessage());
          }
        }
      }
    }
    return copy;
  }

  private ObjectNode findExport(JsonNode args) throws Exception {
    String symbol = args.path("symbol").asText("").trim();
    String serviceProgram = args.path("serviceProgram").asText("").trim();
    String program = args.path("program").asText("").trim();
    if (!program.isEmpty()) {
      if (!symbol.isEmpty() || !serviceProgram.isEmpty()) return toolResult("Give 'program' (with symbols), 'symbol' or 'serviceProgram': one of them", true);
      connectWithLibraryList();
      try {
        return toolResult(pretty.writeValueAsString(new SqlTools().bindings(connection, program, Inventory.texts(args.path("symbols")))), false);
      } catch (IllegalArgumentException e) {
        return toolResult(e.getMessage(), true);
      }
    }
    if (args.has("symbols")) return toolResult("symbols go with program: its imports, each resolved among what it is bound to", true);
    if (symbol.isEmpty() && serviceProgram.isEmpty()) return toolResult("Give the 'symbol' (or a 'serviceProgram' to list, or a 'program')", true);
    connectWithLibraryList();
    if (symbol.isEmpty()) {
      try {
        return toolResult(pretty.writeValueAsString(new SqlTools().exportsOf(connection, serviceProgram)), false);
      } catch (IllegalArgumentException e) {
        return toolResult(e.getMessage(), true);
      }
    }
    java.util.Map<String, String> sources = new java.util.LinkedHashMap<String, String>();
    try {
      BuildSpec spec = loadSpec();
      File base = spec.getBaseDirectory() != null ? new File(spec.getBaseDirectory()) : projectDir();
      for (TargetKey key : spec.targets.keySet()) {
        if (!key.containsStreamFile()) continue;
        File file = new File(key.getStreamFile());
        if (!file.isAbsolute()) file = new File(base, key.getStreamFile());
        if (file.isFile()) sources.put(key.getStreamFile(), new String(java.nio.file.Files.readAllBytes(file.toPath()),
            java.nio.charset.StandardCharsets.UTF_8));
      }
    } catch (Exception noSpec) {
      /* only the IBM i side */
    }
    return toolResult(pretty.writeValueAsString(new SqlTools().findExport(connection, symbol, sources)), false);
  }

  private ObjectNode findSource(JsonNode args) throws Exception {
    List<String> objects = objectsArg(args);
    if (objects.isEmpty()) return toolResult("Give at least one object in 'objects'", true);
    connectWithLibraryList();
    List<SourceLocator.Located> found = new SourceLocator(connection).locate(objects, true);
    return toolResult(pretty.writeValueAsString(found), false);
  }

  private ObjectNode importSource(JsonNode args) throws Exception {
    List<String> objects = objectsArg(args);
    String members = args.path("members").asText("").trim();
    if (objects.isEmpty() && members.isEmpty()) return toolResult("Give 'objects' or 'members'", true);
    boolean intoRepo = "repo".equals(args.path("into").asText("reference"));
    boolean dryRun = args.path("dryRun").asBoolean(false);
    connectWithLibraryList();

    List<SourceLocator.SourceRef> sources = new java.util.ArrayList<SourceLocator.SourceRef>();
    java.util.Set<String> seen = new java.util.HashSet<String>();
    ObjectNode result = mapper.createObjectNode();
    File project = projectDir();
    result.put("projectFolder", project.getAbsolutePath());  // the SSH proxy puts the PC's folder here
    result.put("into", intoRepo ? "repo" : "reference");
    if (dryRun) result.put("dryRun", true);
    ArrayNode notImported = result.putArray("notImported");
    int copybooksFound = 0;
    if (!objects.isEmpty()) {
      for (SourceLocator.Located located : new SourceLocator(connection).locate(objects, true)) {
        if (located.sources.isEmpty()) notImported.add(located.request + ": " + located.note);
        copybooksFound += located.copybooks.size();
        List<SourceLocator.SourceRef> refs = new java.util.ArrayList<SourceLocator.SourceRef>(located.sources);
        refs.addAll(located.copybooks);
        for (SourceLocator.SourceRef ref : refs) {
          if (SourceLocator.MISSING.equals(ref.status) || "stream_file".equals(ref.status)) {
            notImported.add((ref.streamFile != null ? ref.streamFile : ref.key()) + ": " + ref.note);
          } else if (seen.add(ref.key())) {
            sources.add(ref);
          }
        }
      }
    }

    String outDir = (intoRepo ? project.getPath() : new File(project, ".mc/sources").getPath()).replace(File.separatorChar, '/');
    if (!IBMiDotEnv.isIBMi()) connections.beforeService(HostConnections.Purpose.FILES);
    LibraryImporter importer = new LibraryImporter(system, connection, parser.isVerbose());
    importer.setKeepExisting(intoRepo && !args.path("refresh").asBoolean(false));
    importer.setWriteReportFile(false);
    importer.setDryRun(dryRun);
    if (!intoRepo && !dryRun) importer.writeFile(new File(project, ".mc/.gitignore").getPath(), "# MasterCompiler working files\n*");

    List<LibraryImporter.ImportedMember> files = new java.util.ArrayList<LibraryImporter.ImportedMember>(
        importer.importSources(sources, outDir, !intoRepo).files);
    /* Members: the library importer names them from the objects built from them (reference copies per library).
       One selection that matches nothing is reported, the others are still imported. */
    for (String item : members.split(",")) {
      String selection = item.trim().toUpperCase();
      if (selection.isEmpty()) continue;
      String library = selection.contains("/") ? selection.substring(0, selection.indexOf('/')) : selection;
      try {
        for (LibraryImporter.ImportedMember file : importer.run(selection, intoRepo ? outDir : outDir + "/" + library).files) {
          if (!intoRepo) file.file = library + "/" + file.file;
          files.add(file);
        }
      } catch (CompilerException e) {
        notImported.add(selection + ": " + e.getMessage());
      }
    }

    /* Project-relative paths: written now, already there (kept), and each file's own path */
    String prefix = intoRepo ? "" : ".mc/sources/";
    ArrayNode written = result.putArray(dryRun ? "wouldWrite" : "written");
    ArrayNode kept = result.putArray("kept");
    if (!intoRepo && !dryRun) written.add(".mc/.gitignore");
    /* A note shared by several files is given once (notes) and referred to by number */
    java.util.Map<String, Integer> noteCount = new java.util.HashMap<String, Integer>();
    for (LibraryImporter.ImportedMember file : files) if (file.note != null) noteCount.merge(file.note, 1, Integer::sum);
    ArrayNode notes = mapper.createArrayNode();
    java.util.Map<String, Integer> noteIndex = new java.util.HashMap<String, Integer>();
    ArrayNode fileList = mapper.createArrayNode();
    for (LibraryImporter.ImportedMember file : files) {
      if ("copybook".equals(file.how)) copybooksFound++;
      ObjectNode entry = pretty.valueToTree(file);
      if (file.note != null && noteCount.get(file.note) > 1) {
        if (!noteIndex.containsKey(file.note)) {
          noteIndex.put(file.note, notes.size() + 1);
          notes.add(file.note);
        }
        entry.put("note", "see notes[" + noteIndex.get(file.note) + "]");
      }
      if (!"error".equals(file.how)) {
        entry.put("path", prefix + file.file);
        (file.kept != null ? kept : written).add(prefix + file.file);
      } else {
        notImported.add(file.library + "/" + file.sourceFile + "/" + file.member + ": " + file.note);
      }
      fileList.add(entry);
    }
    result.put("copybooks", copybooksFound);
    if (copybooksFound == 0) {
      result.put("copybookNote", "No /COPY, /INCLUDE or EXEC SQL INCLUDE member was found in these sources (or none is in this selection)");
    }
    if (notes.size() > 0) result.set("notes", notes);
    result.set("files", fileList);
    result.put("next", dryRun ? "Nothing written. Call again without dryRun to import."
        : notImported.size() > 0 ? "Some sources were not imported: see notImported. The rest was imported."
        : intoRepo ? "The imported sources are build targets now; plan shows what a build would compile."
        : "Read the copies under .mc/sources/.");
    if (!IBMiDotEnv.isIBMi()) ImportDest.copy(args, result, project);  // over SSH the PC's side copies them
    return toolResult(pretty.writeValueAsString(result), false);
  }

  /* The project folder: --project, else the scanned folder, the spec's folder or the TOBi root */
  private File projectDir() {
    if (!parser.hasProject()) return folderOf(null);
    if (parser.getProjectRoot() != null) return new File(parser.getProjectRoot());
    if (parser.hasTobi()) return new File(parser.getTobiRoot());
    if (parser.hasScan()) return new File(parser.getScanRoot());
    File spec = new File(parser.getYamlFile()).getAbsoluteFile();
    return spec.getParentFile();
  }

  /*
   * Where MC keeps its own files (.mc: rejected sign-ons, 5250 watch file) for a project, or with none open yet, a
   * folder of its own in the home folder
   */
  /* Where .mc/screen.txt goes: the project, but not one a --tool / --script run took from the folder it started in */
  File watchFolder(File project) {
    return folderOf(parser.isScriptInWorkingFolder() ? null : project);
  }

  static File folderOf(File project) {
    return project != null ? project : new File(System.getProperty("user.home"), ".mastercompiler");
  }

  /* open_project's answer */
  static String projectOpened(File project, boolean same) {
    return (same ? "Already the project: " : "Project open: ") + project + ". Call status, then plan to see its targets"
        + " (over SSH the first call uploads its sources).";
  }

  /*
   * open_project (in the lane, so never during a build or another call): the project from now on. What belonged to the
   * last one goes: its connection (a spec hook may have changed its library list), read-only connections, warnings shown
   */
  private ObjectNode openProject(JsonNode args) throws Exception {
    File before = parser.hasProject() ? projectDir().getCanonicalFile() : null;
    if (before != null && parser.getPush() != null) {
      return toolResult("This server pushes the sources to --push " + parser.getPush() + ": another project would be "
          + "pushed over this one. Register another server entry for it.", true);
    }
    try {
      parser.openProject(args.path("path").asText(""));
    } catch (IllegalArgumentException e) {
      return toolResult(e.getMessage(), true);
    }
    File now = projectDir().getCanonicalFile();
    boolean same = now.equals(before);
    if (!same) {
      disconnect();
      if (router != null) router.close();
      router = null;
      signOn = null;
      shownWarnings.clear();
      SignOnGuard.project(now);
    }
    return toolResult(projectOpened(now, same), false);
  }

  private String currentLibrary() throws Exception {
    try (java.sql.Statement stmt = connection.createStatement();
         java.sql.ResultSet rs = stmt.executeQuery(
           "SELECT TRIM(SCHEMA_NAME) FROM QSYS2.LIBRARY_LIST_INFO WHERE TYPE = 'CURRENT'")) {
      return rs.next() ? rs.getString(1) : "*CURLIB";
    }
  }

  private ObjectNode joblog() throws Exception {
    connect();
    CommandExecutor executor = new CommandExecutor(connection, parser.isDebug(), parser.isVerbose(), false)
        .ignoreMessages(ProtectedLibs.list(specSettingsFile(), "ignoreMessages"));
    Timestamp now = executor.getCurrentTime();
    List<BuildReport.JoblogMessage> messages = executor.getJoblogMessages(lastJoblog);
    lastJoblog = now;
    return toolResult(pretty.writeValueAsString(messages), false);
  }

  /* 'files' argument → canonical absolute paths, or null when not given */
  private Set<String> files(JsonNode args, BuildSpec spec) {
    if (!args.has("files") || !args.get("files").isArray()) return null;
    Set<String> files = new LinkedHashSet<String>();
    for (JsonNode file : args.get("files")) {
      String path = file.asText().trim();
      if (path.isEmpty()) continue;
      File f = new File(path);
      if (!f.isAbsolute()) f = new File(spec.getBaseDirectory(), path);
      files.add(GitChanges.canonical(f.getPath()));
    }
    return files;
  }

  private BuildSpec loadSpec() throws Exception {
    BuildSpec spec = readSpec();
    /* --mcp --ssh runs this on the IBM i: a spec (or mc-base.yaml) written on the PC names the PC's project folder in CHGCURDIR */
    if (parser.getLocalProject() != null && spec.getBaseDirectory() != null) {
      MasterCompiler.moveCurDir(spec, parser.getLocalProject(), spec.getBaseDirectory());
    }
    ProtectedLibs.add(spec.protectedLibs, parser.getProtectedLibs());
    return spec;
  }

  private BuildSpec readSpec() throws Exception {
    if (parser.hasTobi()) {
      return new TobiConverter(parser.isVerbose()).convert(parser.getTobiRoot(), parser.getLibrary());
    }
    if (parser.hasScan()) {
      /* no object inspection: builds use the sources and MC's defaults, not whatever object exists */
      SpecGenerator generator = new SpecGenerator(system, null, parser.isDebug(), parser.isVerbose());
      generator.setServiceProgramsFromExports(parser.isSrvpgmFromExports());
      return generator.generate(parser.getScanRoot(), parser.getLibrary(), parser.getBaseFile());
    }
    BuildSpec spec = parser.getSpecFromYamlFile();
    /* call_program/debug_program look for the target's SRCSTMF; apply the YAML
       target params before that, as the build path does. */
    SpecResolver.resolveAll(spec, null);
    for (Map.Entry<TargetKey, BuildSpec.TargetSpec> entry : spec.targets.entrySet()) {
      String stmf = entry.getValue().params.get(CompilationPattern.ParamCmd.SRCSTMF);
      if (stmf != null && !stmf.isEmpty()) entry.getKey().setStreamSourceFile(stmf);
    }
    return spec;
  }

  private String specName() {
    if (!parser.hasProject()) return null;
    if (parser.hasTobi()) return parser.getTobiRoot();
    return parser.hasScan() ? parser.getScanRoot() : parser.getYamlFile();
  }

  /* One connection for the server's lifetime; reconnect if it dropped */
  private void connect() throws Exception {
    String reason = connection == null ? "first call" : "the connection was closed";
    if (connectionGone) {  // ENDJOB ended the build job: a new one
      connectionGone = false;
      reason = "ENDJOB ended the build job";
      disconnect();
    }
    if (connection != null && !connection.isClosed()) return;
    disconnect();
    if (readOnlyMode) {
      AS400 readSystem = connector != null ? connector.call() : MasterCompiler.connect(parser);
      connection = signedOn(() -> SqlTools.readOnlyConnection(readSystem, readLibs));
      system = readSystem;
      connections.opened(HostConnections.Purpose.BUILD, JobWatch.jobName(connection), reason + " (read only: " + readLibs + ")");
      logger.info("Connected read only to {} as {}, reading {}", system.getSystemName(), system.getUserId(), readLibs);
      return;
    }
    /* An MCP server cannot prompt: without credentials, say how to provide them */
    if (!parser.isCode4i() && !IBMiDotEnv.isIBMi() && Passwords.source() == null && !new File(".env").isFile()) {
      throw new IllegalArgumentException("No IBM i credentials. In VS Code the password comes from the password prompt "
          + "in .vscode/mcp.json (--setup-vscode writes it): ask the user to run MasterCompiler's setup or start the server "
          + "from VS Code. In a terminal client (Claude Code, Codex, Grok, OpenCode) the server entry's env names "
          + "IBMI_HOSTNAME, IBMI_USERNAME and IBMI_PASSWORD_COMMAND or IBMI_PASSWORD_FILE (the mastercompiler-setup skill): "
          + "ask the user to add them and restart the server. Never ask for the password in the chat or put it in a file "
          + "yourself. A .env (IBMI_HOSTNAME, IBMI_USERNAME, IBMI_PASSWORD) is only for a person running the jar in a terminal or CI.");
    }
    if (signOn == null) signOn = buildSignOn();
    SignOnBudget.take("the build connection (" + reason + ")");
    connection = signedOn(() -> {
      system = MasterCompiler.connect(parser);
      system.addConnectionListener(connections.listener());
      AS400JDBCDataSource ds = new AS400JDBCDataSource(system);
      /* Queries run on it too (--single-connection): names resolve and dates read as on the read connection
         (MC's own SQL here is qualified, which system naming takes; SQL sources build with RUNSQLSTM's NAMING) */
      if (connections.onBuild(HostConnections.Purpose.READ_ONLY)) SqlTools.readSettings(ds);
      return ds.getConnection();
    });
    lastJoblog = new CommandExecutor(connection, false, false, false).getCurrentTime();
    buildJob = JobWatch.jobName(connection);
    connections.opened(HostConnections.Purpose.BUILD, buildJob, reason);
    jobWatch = connections.onBuild(HostConnections.Purpose.MONITOR) ? JobWatch.stopOnly(system, connections)
        : JobWatch.shared(system, connections, read::get);
    logger.info("Connected to IBM i as {} (job {})", system.getUserId(), buildJob);
    /* MC on the IBM i: what an earlier MC that did not end well left running, once per server */
    if (orphansChecked || connections.jobsFile() == null) return;
    orphansChecked = true;
    orphanedJobs = OrphanJobs.find(connection, connections.jobsFile(), system.getUserId(), connections.jobs());
  }

  /* One sign-on attempt through SignOnGuard: none after IBM i rejected the password */
  private <T> T signedOn(java.util.concurrent.Callable<T> attempt) throws Exception {
    return signOn != null ? SignOnGuard.signOn(signOn, attempt) : attempt.call();
  }

  /* QCHRID's code page: the 5250 screens' CCSID (ScreenTools); read once, on the build connection (in the lane) */
  private volatile Integer screenCcsid;

  private Integer screenCcsid() {
    if (screenCcsid != null || connection == null) return screenCcsid;
    try (java.sql.Statement stmt = connection.createStatement();
         java.sql.ResultSet rs = stmt.executeQuery("SELECT SYSTEM_VALUE_NAME, CURRENT_NUMERIC_VALUE, CURRENT_CHARACTER_VALUE "
             + "FROM QSYS2.SYSTEM_VALUE_INFO WHERE SYSTEM_VALUE_NAME IN ('QCHRID', 'QCCSID')")) {
      Integer chrid = null;
      Integer ccsid = null;
      while (rs.next()) {
        if ("QCHRID".equals(rs.getString(1).trim())) {
          chrid = ScreenTools.codePage(rs.getString(3) != null ? rs.getString(3) : String.valueOf(rs.getLong(2)));
        } else if (rs.getLong(2) > 0 && rs.getLong(2) != 65535) {
          ccsid = (int) rs.getLong(2);
        }
      }
      screenCcsid = chrid != null && chrid > 0 ? chrid : ccsid;  // QCHRID's code page, else QCCSID
      if (screenCcsid == null) logger.warn("Neither QCHRID nor QCCSID gives the screens' CCSID: 37 is used");
    } catch (Exception e) {
      logger.warn("Could not read QCHRID: {}", e.getMessage());
    }
    return screenCcsid;
  }

  /* For screen_open without a ccsid: the cached value, else read now if the build job is free */
  private Integer screenCcsidForScreens() {
    if (screenCcsid != null) return screenCcsid;
    try {
      BuildProgress running = lastBuild;
      if ((running != null && running.isRunning()) || !lane.tryAcquire(5, java.util.concurrent.TimeUnit.SECONDS)) return null;
      try {
        connect();
        return screenCcsid();
      } finally {
        lane.release();
      }
    } catch (Exception e) {
      return null;
    }
  }

  /* For screen_open: the CHGLIBL with the build job's library list, read now if the build job is free */
  /* The 5250 job's state for ScreenTools: only on the connection already open, between calls (no sign-on) */
  private List<String> rowsForScreens(String sql) {
    try {
      BuildProgress running = lastBuild;
      Connection open = connection;
      if (open == null || open.isClosed() || (running != null && running.isRunning())
          || !lane.tryAcquire(5, java.util.concurrent.TimeUnit.SECONDS)) return null;
      try (java.sql.Statement stmt = open.createStatement(); java.sql.ResultSet rs = stmt.executeQuery(sql)) {
        List<String> rows = new ArrayList<String>();
        while (rs.next()) rows.add(rs.getString(1));
        return rows;
      } finally {
        lane.release();
      }
    } catch (Exception e) {
      return null;
    }
  }

  private String libraryListForScreens() {
    try {
      BuildProgress running = lastBuild;
      if ((running != null && running.isRunning()) || !lane.tryAcquire(5, java.util.concurrent.TimeUnit.SECONDS)) return null;
      try {
        connectWithLibraryList();
        return SqlTools.libraryListCommand(connection);
      } finally {
        lane.release();
      }
    } catch (Exception e) {
      return null;
    }
  }

  /* The 5250 session signs on as the build connection does: null on the IBM i (no password there) */
  private SignOnGuard.Target screenSignOn() {
    try {
      return signOn != null ? signOn : buildSignOn();
    } catch (Exception e) {
      logger.warn("No sign-on for a 5250 session: {}", e.getMessage());
      return null;
    }
  }

  /* The build connection's sign-on on the PC: the Code for IBM i connection, else .env / IBMI_* */
  private SignOnGuard.Target buildSignOn() throws Exception {
    return parser == null ? null : MasterCompiler.signOnTarget(parser, projectDir());
  }

  private void disconnect() {
    appliedLiblHooks = null;
    if (jobWatch != null) jobWatch.close();
    jobWatch = null;
    buildJob = null;
    read.close();
    try {
      if (connection != null && !connection.isClosed()) connection.close();
    } catch (Exception ignored) {}
    if (connection != null) connections.closed(HostConnections.Purpose.BUILD, "disconnected");
    if (system != null) system.disconnectAllServices();
    connection = null;
    system = null;
  }

  private ObjectNode toolResult(String text, boolean isError) {
    ObjectNode result = mapper.createObjectNode();
    ObjectNode content = result.putArray("content").addObject();
    content.put("type", "text");
    content.put("text", text);
    result.put("isError", isError);
    return result;
  }

  private void sendResult(JsonNode id, JsonNode result) {
    ObjectNode response = mapper.createObjectNode();
    response.put("jsonrpc", "2.0");
    response.set("id", id);
    response.set("result", result);
    send(response);
  }

  private void sendError(JsonNode id, int code, String message) {
    ObjectNode response = mapper.createObjectNode();
    response.put("jsonrpc", "2.0");
    response.set("id", id);
    ObjectNode error = response.putObject("error");
    error.put("code", code);
    error.put("message", message);
    send(response);
  }

  private void sendLine(String line) {
    try {
      send(mapper.readTree(line));
    } catch (Exception e) {
      logger.error("Could not send MCP message", e);
    }
  }

  private void send(JsonNode message) {
    channel.write(message);
  }
}
