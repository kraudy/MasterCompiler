package com.github.kraudy.compiler;

import java.io.BufferedReader;
import java.io.File;
import java.io.FileInputStream;
import java.io.InputStream;
import java.io.InputStreamReader;
import java.io.OutputStream;
import java.io.PrintStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.security.MessageDigest;
import java.time.Instant;
import java.time.ZoneId;
import java.time.format.DateTimeFormatter;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.BiFunction;
import java.util.regex.Pattern;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.SerializationFeature;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.jcraft.jsch.ChannelExec;

/*
 * --mcp --ssh --project <local folder>: MCP server on the PC that runs MC on the IBM i over SSH,
 * the same way Code for IBM i reaches the system (port 22, not the host servers).
 *
 *   1. SSH in (Code for IBM i host / port / user; SSH key or IBMI_PASSWORD)
 *   2. upload this jar once per version to <home>/mc/.mc/
 *   3. sync the project's sources to <home>/mc/<folder> (only files whose size or time changed),
 *      tagged UTF-8 (CCSID 1208)
 *   4. start "java -jar MC.jar --mcp --project <remote folder>" there: it builds as the SSH user's own job
 *   5. relay MCP messages; before build / plan / impact, upload what changed. A git "since" becomes an
 *      explicit file list, since the remote copy has no git history.
 * initialize and tools/list are answered here at once while steps 1-4 run in the background.
 */
public class SshMcpProxy {
  private static final Logger logger = LoggerFactory.getLogger(SshMcpProxy.class);
  private static final String REMOTE_JAVA = "/QOpenSys/usr/bin/java";
  static final int TAR_FROM = 10;  // changed files from which one tar beats file by file

  private final ArgParser parser;
  private final ObjectMapper mapper = Mappers.json();
  private PrintStream protocolOut;
  private volatile SshTarget ssh;
  private volatile File project;  // null until open_project when the server started with none
  private volatile boolean setupStarted;
  private volatile String remoteDir;
  private volatile boolean syncPending;  // --no-initial-sync / open_project sync: false: only the spec files are up yet
  private volatile JsonNode syncPreview;  // for the status being answered
  private volatile String host;  // set once connected (the home directory may come from the IBM i)

  /*
   * One SSH session running MC on the IBM i. When it ends (the SSH connection or MC there stops), the calls it had
   * not answered get an error and the next call that needs the IBM i starts a new one: the server keeps running.
   */
  private static final class Session {
    final CompletableFuture<OutputStream> ready = new CompletableFuture<OutputStream>();
    final Map<String, String> inFlight = new java.util.concurrent.ConcurrentHashMap<String, String>();  // id -> request sent, not answered yet
    volatile SshTarget ssh;
    volatile ChannelExec remote;
    volatile String ending;  // why it ends: set first, so no call is written to it any more
    volatile String lost;    // the same, set once its cleanup is done: only then may a new session start

    boolean usable() {
      return ready.isDone() && !ready.isCompletedExceptionally() && ending == null;
    }
  }

  private volatile Session session = new Session();
  private Code4iConfig code4i;
  private final String token = "mcp-" + randomHex(8);  // this server's MC on the IBM i: its pid file and -Dmc.session
  private volatile boolean startedOnce;
  private volatile String remoteJar;  // MC's jar on the IBM i, once a session started
  static final int STARTUP_WAIT = 600;  // seconds a screen_open waits for MC to start on the IBM i
  private final ExecutorService calls = Executors.newSingleThreadExecutor(r -> {
    Thread t = new Thread(r, "mc-ssh-calls");
    t.setDaemon(true);
    return t;
  });
  private volatile boolean closing;
  private final ExecutorService screenCalls = Executors.newSingleThreadExecutor(r -> {
    Thread t = new Thread(r, "mc-ssh-screen");
    t.setDaemon(true);
    return t;
  });
  private volatile ReadOnlyConnections.Router router;  // calls for the spec's read-only connections
  private SignOnGuard.Target buildTarget;      // the build connection's sign-on
  private final Map<String, JsonNode> pendingImports = new java.util.concurrent.ConcurrentHashMap<String, JsonNode>();  // import_source arguments, by call id  // VS Code closed the session: the remote end stopping is expected

  public SshMcpProxy(ArgParser parser) {
    this.parser = parser;
  }

  /* Serves its clients (stdin, the --tool / --script requests, or --socket clients) until they end; the exit code */
  public int serve() throws Exception {
    protocolOut = new PrintStream(System.out, true, "UTF-8");
    System.setOut(System.err);  // stdout is the protocol channel
    MasterCompiler.quietLogs(parser.isVerbose());

    code4i = MasterCompiler.code4i(parser);
    configure(code4i);
    if (parser.getMaxSignOns() >= 0) SignOnBudget.limit(parser.getMaxSignOns());  // MC on the IBM i asks this server
    TrustStores.warnIfNone();  // screen_open runs from here
    router = new ReadOnlyConnections.Router(McpServer.folderOf(project), true, code4i != null ? code4i.name : null);
    SignOnGuard.known(buildTarget);

    /*
     * initialize and tools/list are answered here right away; connecting, the first jar upload and the
     * first sync run meanwhile, so a slow link does not hit VS Code's start timeout. Tool calls wait for them.
     * With no project yet that waits for open_project.
     */
    if (project != null) startSetup();

    local = new McpServer(parser);
    SecretPrompt.sender(this::send);
    ScreenTools.systemCcsid(this::remoteScreenCcsid);
    ScreenTools.specLibraryList(() -> remoteStatus().path("libraryListCommand").asText(null));
    ScreenTools.jobQuery(this::rowsOverSsh);
    try {
      return RpcChannel.serve(parser, protocolOut, this::session);
    } finally {
      closing = true;  // no new session from here on
      calls.shutdownNow();
      screenCalls.shutdownNow();
      close(session);
      if (ssh != null) ssh.close();
      router.close();
      ScreenTools.closeAll();
    }
  }

  private McpServer local;  // answers initialize and tools/list here
  private volatile RpcChannel channel;  // the client being served: answers go to it

  /* One client: its requests until its input ends and they are answered (the channel waits for them) */
  private void session(RpcChannel client) throws Exception {
    channel = client;
    SecretPrompt.client(mapper.createObjectNode());  // this client's capabilities come with its initialize
    RpcChannel.Message message;
    while ((message = client.next()) != null) {
      String line = message.line();
      JsonNode request = message.node;
      if (SecretPrompt.answer(request)) continue;  // the client's answer to a 5250 secret request from here
      if (SignOnBudget.isAnswerId(request)) continue;  // only this server answers MC's sign-on requests
      JsonNode id = request.get("id");
      if (id == null) continue;  // notifications: the remote server ignores them as well
      String method = request.path("method").asText("");
      JsonNode reqParams = request.path("params");
      String tool = "tools/call".equals(method) ? reqParams.path("name").asText("") : "";
      /* open_project after the calls already queued, so none of them meets a half-changed project */
      if (tool.equals("open_project")) {
        String open = line;
        calls.execute(() -> openProject(open));
        continue;
      }
      JsonNode result = local.localResult(method, reqParams);
      /* status before MC runs on the IBM i: answered here, with the stage it is at; with wait: true it is queued
         like any call, which waits for the start-up (or fails with it) */
      if (result == null && "status".equals(tool)
          && !reqParams.path("arguments").path("wait").asBoolean(false)
          && !session.usable()) {
        sendResult(id, statusHere());
        continue;
      }
      if ("status".equals(tool)) {
        pendingStatus.add(id.toString());
      }
      if (result != null) {
        sendResult(id, result);
        continue;
      }
      /* build_status, whats_running, cancel: straight to the IBM i, never behind a sync or another call */
      if (McpServer.NEVER_QUEUED.contains(tool)) {
        Session s = session;
        if (!s.usable()) {
          sendToolError(line, "MasterCompiler is not running on the IBM i (stage " + stage + "): no build to follow or cancel "
              + "from here. The next call that needs the IBM i (plan, build, ...) connects again, and first stops the MC "
              + "this server left running there.");
          continue;
        }
        if (tool.equals("cancel") && queuedBuilds.get() > 0 && remoteBuild == null) {
          boolean confirm = reqParams.path("arguments").path("confirm").asBoolean(false);
          if (confirm) dropQueuedBuilds = true;
          ObjectNode answer = mapper.createObjectNode();
          answer.putArray("content").addObject().put("type", "text").put("text", confirm
              ? "The build had not started on the IBM i yet (its sources were being uploaded): it will not start."
              : "A build is waiting for its sources to be uploaded and has not started on the IBM i. Show this to the "
                + "user; with confirm: true it will not start.");
          answer.put("isError", false);
          sendResult(id, answer);
          continue;
        }
        if (!tool.equals("whats_running")) buildCalls.add(id.toString());
        forwardTo(s, line);
        continue;
      }
      /* 5250 tools on a thread of their own: one waiting for the user (a PASSCODE) does not hold up the rest */
      if (ScreenTools.TOOLS.contains(tool)) {
        String screenCall = line;
        screenCalls.execute(() -> forward(screenCall));
        continue;
      }
      if (tool.equals("build")) {
        buildCalls.add(id.toString());
        queuedBuilds.incrementAndGet();
      }
      /* a run_command that answers running goes on there, as a build: its buildId is followed the same way */
      if (tool.equals("run_command") && request.path("params").path("arguments").path("confirm").asBoolean(false)) {
        buildCalls.add(id.toString());
      }
      String call = line;
      calls.execute(() -> forward(call));  // one at a time, in order
    }
    if (client.stdio() || client.shutdownAsked()) awaitRemoteBuild(client);  // shutdown: a running build ends first
  }

  /* The input ended (--exit-on-eof drain): a build still running on the IBM i ends before the SSH session closes */
  private void awaitRemoteBuild(RpcChannel client) throws InterruptedException {
    if (remoteBuild == null || client.drainLeft() == 0) return;
    logger.info("Input ended: waiting for build {} on the IBM i to end before closing (--drain-timeout)", remoteBuild);
    try {
      while (client.drainLeft() > 0 && remoteBuildRunning(client.drainLeft())) Thread.sleep(Math.min(2000, client.drainLeft()));
    } catch (InterruptedException e) {
      throw e;
    } catch (Exception e) {
      logger.warn("Could not follow build {}: {}", remoteBuild, e.getMessage());
    }
  }

  private volatile String user;
  private volatile int port;
  private volatile SshTarget.Key sshKey = SshTarget.Key.NONE;
  private volatile String remoteHome;
  private volatile String ownerId;  // the hash in .mc/local-project of this project's copy

  /* Who and where: the Code for IBM i connection, else IBMI_HOSTNAME / IBMI_USERNAME (environment or .env); the SSH port rule is in SshTarget.Port */
  private void configure(Code4iConfig code4i) throws Exception {
    host = code4i != null ? code4i.host : required("IBMI_HOSTNAME");
    user = code4i != null ? code4i.username : required("IBMI_USERNAME");
    SshTarget.Port sshPort = SshTarget.Port.of(parser, code4i);
    port = sshPort.number;
    logger.info("SSH port {} ({})", port, sshPort.origin);
    sshKey = SshTarget.Key.of(parser, code4i);
    sshKey.validateExplicit();
    project = parser.getProjectRoot() != null ? new File(parser.getProjectRoot()).getCanonicalFile() : null;
    syncPending = parser.isNoInitialSync();
    SignOnGuard.project(McpServer.folderOf(project));
    String password = sshKey.explicit ? "" : Passwords.get(user + "@" + host);
    buildTarget = new SignOnGuard.Target(code4i != null ? code4i.name : host, host, user, password);
  }

  /* Stages 1 to 3: SSH in, MC on the IBM i (this version), the project's sources; returns the remote jar */
  private String prepareRemote(Code4iConfig code4i) throws Exception {
    long start = System.currentTimeMillis();
    stage("1/5 connecting to " + user + "@" + host + ":" + port + " over SSH");
    /* A rejected password: no further try in this run (or at a restart with the same one); the server stays up */
    ssh = signOnSsh();
    /* Home: Code for IBM i's when it has one, else the SSH user's own */
    String home = code4i != null && code4i.homeKnown ? code4i.homeDirectory : ssh.exec("echo $HOME").trim();
    home = home.startsWith("/") ? trimSlash(home) : "/home/" + user.toUpperCase();
    remoteHome = home;
    if (parser.getPush() != null) {
      remoteDir = trimSlash(parser.getPush());
    } else {
      /* MC's own folders are private to the SSH user */
      ssh.privateDirs(true);
      ssh.exec("umask 077 && mkdir -p " + SshTarget.quote(home + "/mc/.mc") + " && chmod 700 "
          + SshTarget.quote(home + "/mc") + " " + SshTarget.quote(home + "/mc/.mc"));
      remoteDir = ownDirectory(home);
    }
    if (startedOnce) {
      stopEarlier();
      collectOpens();
    } else {
      /* pid files (and sign-on counts) of MC servers that ended (each start writes one): only a pid whose process is
         gone; an empty or unreadable one stays (being written) */
      ssh.execQuiet("for f in " + SshTarget.quote(remoteHome + "/mc/.mc") + "/mcp-*.pid; do [ -f \"$f\" ] || continue; "
          + "p=$(cat \"$f\" 2>/dev/null); [ -n \"$p\" ] && ! kill -0 \"$p\" 2>/dev/null && rm -f \"$f\" \"${f%.pid}.opens\"; done");
    }

    stage("2/5 checking MasterCompiler on the IBM i");
    String jar = ensureRemoteJar(ssh, home);
    long jarDone = System.currentTimeMillis();
    stage(syncPending ? "3/5 uploading the spec files only to " + remoteDir + " (the sources go with the first call that reads them)"
        : "3/5 syncing the sources to " + remoteDir);
    int uploaded = syncPending ? upload(specFiles(), false) : sync(projectFiles(project), true);
    logger.info("Sources synced: {} files uploaded ({} s for MC, {} s for sources)", uploaded,
        (jarDone - start) / 1000, (System.currentTimeMillis() - jarDone) / 1000);
    return jar;
  }

  /*
   * <home>/mc/<project folder>, unless another project with that folder name already owns it there (the marker
   * .mc/local-project holds a hash of the owner's path): two projects must not mirror over each other
   */
  private String ownDirectory(String home) throws Exception {
    String base = home + "/mc/" + project.getName();
    String id = sha256(project.getCanonicalPath().getBytes(StandardCharsets.UTF_8)).substring(0, 12);
    ownerId = id;
    String marker = "/.mc/local-project";
    String owner = ssh.execQuiet("cat " + SshTarget.quote(base + marker));  // null: no marker yet
    String dir = base;
    if (owner != null && !owner.trim().isEmpty() && !owner.trim().equals(id)) {
      dir = base + "-" + id;
      logger.warn("{} on the IBM i belongs to another project with the same folder name: this one uses {}", base, dir);
      owner = ssh.execQuiet("cat " + SshTarget.quote(dir + marker));
    }
    if (owner == null || !owner.trim().equals(id)) ssh.upload(id.getBytes(StandardCharsets.UTF_8), dir + marker);
    return dir;
  }

  /* The first session, in the background */
  private void startSetup() {
    setupStarted = true;
    Session first = session;
    Thread setup = new Thread(() -> start(first), "mc-ssh-setup");
    setup.setDaemon(true);
    setup.start();
  }

  /*
   * open_project, on the calls thread (after the calls sent before it): the first project starts MC on the IBM i; another
   * one ends the session of the last (its MC there is stopped at the next start, which syncs the new folder). Refused
   * while anything of the last project is still on its way, so no answer of one project lands in the other.
   */
  private void openProject(String line) {
    String text;
    boolean error = true;
    try {
      JsonNode arguments = mapper.readTree(line).path("params").path("arguments");
      String path = arguments.path("path").asText("");
      Session s = session;
      /* builds still queued were sent after open_project (the calls thread runs in order): they run in the new project */
      boolean busy = !s.inFlight.isEmpty() || remoteBuild != null || !pendingImports.isEmpty()
          || !pendingResults.isEmpty();  // a status queued after it only reads
      if (project != null && parser.getPush() != null) {
        text = "This server uploads to --push " + parser.getPush() + ": another project would be synced over this one there. "
            + "Register another server entry for it.";
      } else if (project != null && (busy || (setupStarted && !s.ready.isDone()))) {
        text = "Calls of " + project + " are still running on the IBM i (or MC is still starting there): call open_project "
            + "again once they answered.";
      } else {
        parser.openProject(path);
        File next = new File(parser.getProjectRoot()).getCanonicalFile();
        boolean same = next.equals(project);
        if (!same) {
          if (project != null && setupStarted && s.ready.isDone()) lost(s, "the project changed to " + next, true);
          project = next;
          syncPending = !arguments.path("sync").asBoolean(!parser.isNoInitialSync());
          SignOnGuard.project(next);
          router.close();
          router = new ReadOnlyConnections.Router(next, true, code4i != null ? code4i.name : null);
          if (!setupStarted) startSetup();
        }
        text = McpServer.projectOpened(next, same);
        error = false;
      }
    } catch (Exception e) {
      text = e.getMessage();
    }
    ObjectNode result = mapper.createObjectNode();
    result.putArray("content").addObject().put("type", "text").put("text", text);
    result.put("isError", error);
    try {
      sendResult(mapper.readTree(line).get("id"), result);
    } catch (Exception ignored) { /* not JSON: no id to answer */ }
  }

  /* Starts session s; a failed start leaves nothing open and the next call tries again */
  private void start(Session s) {
    try {
      s.ready.complete(startRemote(s));
    } catch (Throwable e) {
      logger.error("Could not start MasterCompiler on " + host, e);
      close(s);
      if (ssh != null) ssh.close();  // signed on before the failure (the last session's is closed already)
      s.ready.completeExceptionally(e);  // only now may the next call start another session
    }
  }

  /*
   * The running session, or a new one when the last one ended or did not start. Only the calls thread starts one,
   * so a start-up never overlaps a sync; status and the other helpers only look at the current session.
   */
  private Session connected() throws Exception {
    Session s = session;
    while (s.ending != null && s.lost == null) Thread.sleep(20);  // still closing: never sync next to its cleanup
    if (!closing && s.ready.isDone() && (s.ready.isCompletedExceptionally() || s.lost != null)) {
      s = new Session();
      session = s;
      logger.info("Connecting to the IBM i again");
      start(s);
    }
    s.ready.get();  // the first start-up may still run; throws when it failed
    return s;
  }

  /* SSH in, upload MC when this version is new, sync the sources and start MC there; returns its stdin */
  private OutputStream startRemote(Session s) throws Exception {
    long start = System.currentTimeMillis();
    String jar = prepareRemote(code4i);
    remoteJar = jar;
    s.ssh = ssh;

    stage("4/5 starting MasterCompiler on the IBM i");
    ChannelExec remote = ssh.start(remoteCommand(jar, code4i));
    s.remote = remote;
    remote.setErrStream(System.err, true);
    InputStream fromRemote = remote.getInputStream();
    OutputStream toRemote = remote.getOutputStream();
    remote.connect(30_000);
    startedOnce = true;
    opensPending = true;
    stage("5/5 ready: MasterCompiler running on " + host + " in " + remoteDir + " ("
        + (System.currentTimeMillis() - start) / 1000 + " s)");

    Thread pump = new Thread(() -> relayResponses(s, fromRemote), "mc-ssh-responses");
    pump.setDaemon(true);
    pump.start();
    return toRemote;
  }

  /* Where MC started by this server writes its process id on the IBM i */
  private String pidPath() {
    return remoteHome + "/mc/.mc/" + token + ".pid";
  }

  /*
   * Sign-ons over this server's life (status: signOns). MC on the IBM i counts its own connections, but a new session
   * starts a new MC there: each one keeps its count in this file (-Dmc.opens), read here once it has stopped. SSH
   * sign-ons are counted here.
   */
  private final AtomicInteger sshSignOns = new AtomicInteger();
  private volatile int earlierOpens;          // connections MC opened in sessions that ended
  private volatile boolean earlierUnknown;    // one of them left no count
  private volatile boolean opensPending;      // an MC started since the last count was read

  private String opensPath() {
    return remoteHome + "/mc/.mc/" + token + ".opens";
  }

  private SshTarget signOnSsh() throws Exception {
    SignOnBudget.take("SSH to " + host);
    SshTarget connected = SignOnGuard.signOn(buildTarget, () -> SshTarget.connect(host, port, user, buildTarget.password, sshKey));
    sshSignOns.incrementAndGet();
    connected.warnIfPassword();
    return connected;
  }

  /* After stopEarlier: the stopped MC's count, read once and deleted */
  private void collectOpens() {
    if (!opensPending) return;
    opensPending = false;
    String file = SshTarget.quote(opensPath());
    String count = ssh.execQuiet("cat " + file + " 2>/dev/null; rm -f " + file);
    try {
      earlierOpens += Integer.parseInt(count.trim());
    } catch (Exception none) {
      earlierUnknown = true;
    }
  }

  /*
   * MC from the session that was lost may still run on the IBM i (sshd has not noticed the drop, a build goes on):
   * stopped before the sources change under it. Only this server's own MC: the pid in its file, and only while that
   * process's command line has this server's -Dmc.session token (a reused pid is someone else's). When it cannot be
   * stopped, nothing is synced: the start fails and the next call tries again.
   */
  private void stopEarlier() throws Exception {
    String pid = SshTarget.quote(pidPath());
    String alive = "kill -0 \"$p\" 2>/dev/null";
    String out = ssh.exec("if [ ! -e " + pid + " ]; then echo gone; exit 0; fi; "
        + "p=$(cat " + pid + ") || { echo unknown; exit 0; }; "
        + "if [ -z \"$p\" ] || ! " + alive + "; then rm -f " + pid + "; echo gone; exit 0; fi; "
        + "a=$(ps -p \"$p\" -o args=) || { echo unknown; exit 0; }; "
        + "case \"$a\" in *-Dmc.session=" + token + "*) ;; '') echo unknown; exit 0 ;; *) rm -f " + pid + "; echo gone; exit 0 ;; esac; "
        + "kill \"$p\"; for i in 1 2 3 4 5 6 7 8 9 10; do " + alive + " || break; sleep 1; done; "
        + "if " + alive + "; then kill -9 \"$p\"; sleep 2; fi; "
        + "if " + alive + "; then echo running; else rm -f " + pid + "; echo stopped; fi").trim();
    if (out.endsWith("stopped")) {
      logger.warn("MasterCompiler from the lost session was still running on the IBM i: stopped it before syncing. "
          + "A compile its job had started on the IBM i finishes that command first.");
    } else if (!out.endsWith("gone")) {
      throw new IllegalStateException("MasterCompiler from the lost session " + (out.endsWith("running")
          ? "still runs on the IBM i and did not stop" : "may still run on the IBM i (its process could not be checked)")
          + ": the sources are not synced under it");
    }
  }

  /* Closes what session s holds: its MC channel and its SSH connection */
  private static void close(Session s) {
    if (s.remote != null) s.remote.disconnect();
    if (s.ssh != null) s.ssh.close();
  }

  /* --remote: the same start-up, then MC builds on the IBM i and its output comes back here; returns its exit code */
  public int build() throws Exception {
    Code4iConfig code4i = MasterCompiler.code4i(parser);
    configure(code4i);
    try {
      String jar = prepareRemote(code4i);
      stage("4/5 building on the IBM i");
      List<String> args = parser.remoteArgs(remoteDir);
      args.addAll(libraryArgs(code4i, false));
      /* --call prints its answer (parameters, messages, spooled output): no build report to bring back */
      boolean call = parser.getCall() != null;
      String remoteReport = null;
      if (!call) {
        /* The spec may name this PC's project folder (a scanned CHGCURDIR): MC there points it at the uploaded copy */
        args.add("--local-project");
        args.add(project.getPath());
        /* The build report comes back for the summary (and for --json); a file in MC's private folder, deleted after */
        String reportDir = remoteHome + "/mc/.mc";
        ssh.exec("umask 077 && mkdir -p " + SshTarget.quote(reportDir));
        remoteReport = reportDir + "/report-" + randomHex(8) + ".json";
        args.add("--json");
        args.add(remoteReport);
      }
      StringBuilder command = new StringBuilder(startCommand(jar));
      for (String arg : args) command.append(' ').append(SshTarget.quote(arg));
      ChannelExec channel = ssh.start(command.toString());
      channel.setOutputStream(System.out, true);
      channel.setErrStream(System.err, true);
      channel.connect(30_000);
      Thread stop = new Thread(channel::disconnect, "mc-ssh-stop");
      Runtime.getRuntime().addShutdownHook(stop);  // Ctrl+C here ends the build there too
      while (!channel.isClosed()) Thread.sleep(100);
      try { Runtime.getRuntime().removeShutdownHook(stop); } catch (IllegalStateException shuttingDown) { /* too late: fine */ }
      int status = channel.getExitStatus();
      channel.disconnect();
      status = status < 0 ? 1 : status;
      if (!call && !summarize(remoteReport, status) && parser.getJsonReport() != null) {
        logger.error("--json: the build report could not be copied from the IBM i, so {} is not written", parser.getJsonReport());
        if (status == 0) status = 1;
      }
      if (parser.isCleanRemote()) {
        if (status == 0) logger.info("--clean-remote: {}", cleanRemote(jar));
        else logger.warn("--clean-remote: the build failed, so {} and the MC jar stay on the IBM i for inspection", remoteDir);
      }
      return status;
    } finally {
      if (ssh != null) ssh.close();
    }
  }

  /* The report MC wrote on the IBM i: to --json when given, and a short summary of the result printed last */
  private boolean summarize(String remoteReport, int status) {
    File local = null;
    try {
      boolean toFile = parser.getJsonReport() != null && !Stdio.dash(parser.getJsonReport());
      local = toFile ? new File(parser.getJsonReport()) : File.createTempFile("mc-report", ".json");
      ssh.download(remoteReport, local);
      if (Stdio.dash(parser.getJsonReport())) {  // --json -: the report to stdout
        try (OutputStream out = Stdio.open(Stdio.DASH)) {
          Files.copy(local.toPath(), out);
        }
      }
      System.out.println(RemoteSummary.format(mapper.readTree(local), status, host));
      return true;
    } catch (Exception e) {
      System.out.println("Build summary: no report came back from the IBM i (" + e.getClass().getSimpleName()
          + "); the exit code is " + status);
      logger.debug("Remote report not read", e);
      return false;
    } finally {
      if (local != null && (parser.getJsonReport() == null || Stdio.dash(parser.getJsonReport()))) local.delete();
      ssh.execQuiet("rm -f " + SshTarget.quote(remoteReport));
    }
  }

  /*
   * --clean-remote after a successful build, and the clean_remote tool: the uploaded project copy and this MC version's
   * jar; returns what was done. Only MC's own copy is deleted: never a --push folder, and only when its real path
   * (symbolic links resolved) is below <home>/mc and its marker .mc/local-project holds this project's id. Neither is
   * deleted while an MC process on the IBM i still runs from it (an MCP server's: deleting its jar breaks it). The
   * next --remote uploads again.
   */
  private String cleanRemote(String jar) {
    List<String> done = new ArrayList<String>();
    try {
      String mc = ssh.realPath(remoteHome + "/mc");
      String real = ssh.realPath(remoteDir);
      String marker = ssh.execQuiet("cat " + SshTarget.quote(remoteDir + "/.mc/local-project"));
      Use copyUse = runsFrom(ssh, remoteDir);
      if (parser.getPush() != null || mc == null || real == null || !real.startsWith(mc + "/") || real.length() <= mc.length() + 1
          || marker == null || !marker.trim().equals(ownerId)) {
        done.add(remoteDir + " is not an MC copy of this project (inside " + remoteHome + "/mc, with its marker), so it stays");
      } else if (copyUse != Use.FREE) {
        done.add(remoteDir + " stays: " + copyUse.why);
      } else {
        ssh.exec("rm -rf " + SshTarget.quote(real));
        SyncManifest manifest = SyncManifest.load(project, host + ":" + remoteDir);
        manifest.clear();
        manifest.save();
        done.add(remoteDir + " deleted from the IBM i");
      }
      Use jarUse = runsFrom(ssh, jar);
      if (jarUse != Use.FREE) {
        done.add("MC's jar " + jar + " (" + jarOrigin(ssh.where(), jar) + ") stays: " + jarUse.why);
      } else {
        ssh.exec("rm -f " + SshTarget.quote(jar));
        ssh.execQuiet("rmdir " + SshTarget.quote(remoteHome + "/mc/.mc") + " " + SshTarget.quote(remoteHome + "/mc"));  // only when empty
        done.add("MC's jar " + jar + " (" + jarOrigin(ssh.where(), jar) + ") deleted from the IBM i");
      }
    } catch (Exception e) {
      done.add("did not finish: " + e.getMessage());
      logger.warn("--clean-remote did not finish: {}", e.getMessage());
    }
    return String.join("; ", done);
  }

  /* Whether an MC process on the IBM i runs from a path, and why the path then stays: not knowing keeps it too */
  enum Use {
    FREE(null),
    RUNNING("an MC server still runs from it (an MCP server with --mcp --ssh for this project: use its clean_remote tool, "
        + "or close that client first); deleting it would break that server until it is restarted"),
    UNKNOWN("the processes on the IBM i could not be listed (ps), so whether an MC server runs from it is not known");

    final String why;

    Use(String why) {
      this.why = why;
    }
  }

  /* An MC process (java -jar) whose command line names this path: the jar, or the copy as its --project */
  static Use runsFrom(SshTarget ssh, String path) {
    return use(processes(ssh), path);
  }

  /* ps's command lines on the IBM i; null when they could not be listed */
  static String processes(SshTarget ssh) {
    try {
      return ssh.exec("ps -e -o args=");
    } catch (Exception e) {
      return null;
    }
  }

  /* From ps's command lines (null: not listed): a java -jar whose line names the path (itself, or a file below it) */
  static Use use(String processes, String path) {
    if (processes == null) return Use.UNKNOWN;
    Pattern named = Pattern.compile(Pattern.quote(path) + "(?:/|\\s|$)");
    for (String line : processes.split("\\R")) {
      if (line.contains("-jar") && named.matcher(line).find()) return Use.RUNNING;
    }
    return Use.FREE;
  }

  /* Start-up stage, logged and kept for tool calls that wait or fail */
  private volatile String stage = "not started";

  private void stage(String now) {
    stage = now;
    logger.info("MC start-up {}", now);
  }

  /* A call the remote MC answers: wait until it runs, upload what changed, pass it on */
  private void forward(String line) {
    boolean build = isBuild(line);
    try {
      forwardCall(line);
    } finally {
      if (build && queuedBuilds.decrementAndGet() == 0) dropQueuedBuilds = false;
    }
  }

  private String toolName(String line) {
    try {
      return mapper.readTree(line).path("params").path("name").asText("");
    } catch (Exception e) {
      return "";
    }
  }

  private boolean isBuild(String line) {
    try {
      JsonNode request = mapper.readTree(line);
      return "tools/call".equals(request.path("method").asText()) && "build".equals(request.path("params").path("name").asText());
    } catch (Exception e) {
      return false;
    }
  }

  /* Builds waiting here for the upload; a cancel meanwhile drops them */
  private final java.util.concurrent.atomic.AtomicInteger queuedBuilds = new java.util.concurrent.atomic.AtomicInteger();
  private volatile boolean dropQueuedBuilds;

  private void forwardCall(String line) {
    /* on the calls thread, after an open_project sent before it: every call MC on the IBM i answers needs a project */
    if (project == null && !ScreenTools.TOOLS.contains(toolName(line))) {  // 5250 sessions run from this PC, project or not
      sendToolError(line, McpServer.noProject(toolName(line)));
      return;
    }
    line = routed(line);
    if (line == null) return;  // answered by a read-only connection
    Session s;
    try {
      if (!session.ready.isDone()) logger.info("Tool call waiting for the start-up, now at stage {}", stage);
      s = connected();
    } catch (Exception e) {
      Throwable cause = e instanceof ExecutionException && e.getCause() != null ? e.getCause() : e;
      sendToolError(line, cause instanceof SignOnBudget.Exhausted ? cause.getMessage()
          : "Could not start MasterCompiler on the IBM i (stage " + stage + "): " + cause.getMessage() + ". The next call tries again.");
      return;
    }
    String forward = beforeForwarding(line);
    if (forward != null && dropQueuedBuilds && isBuild(forward)) {
      sendToolError(line, "Cancelled before it started on the IBM i: nothing was built");
      forward = null;
    }
    if (forward == null) {  // answered here (sync failed, a build running, cancelled)
      try {
        buildCalls.remove(mapper.readTree(line).path("id").toString());
      } catch (Exception ignored) { /* not JSON: no id kept */ }
      return;
    }
    forwardTo(s, forward);
  }

  private final Object writing = new Object();

  private void writeRemote(Session s, String line) throws java.io.IOException {
    synchronized (writing) {
      OutputStream toRemote = s.ready.join();
      toRemote.write((line + "\n").getBytes(StandardCharsets.UTF_8));
      toRemote.flush();
    }
  }

  /*
   * A client call to MC on the IBM i, kept until it answers: each call gets exactly one answer, from MC there or,
   * when the session ends first, the error from lost()
   */
  private void forwardTo(Session s, String line) {
    String id;
    try {
      id = mapper.readTree(line).path("id").toString();
    } catch (Exception e) {
      sendToolError(line, "Could not read the call: " + e.getMessage());
      return;
    }
    s.inFlight.put(id, line);
    if (s.ending != null) {  // ending meanwhile: lost() may have answered its calls already
      if (s.inFlight.remove(id) != null) sendToolError(line, lostMessage(s.ending));
      return;
    }
    try {
      writeRemote(s, line);
    } catch (Exception e) {
      lost(s, "the call could not be sent (" + e.getMessage() + ")");
    }
  }

  /*
   * Session s ended: the calls it had not answered get an error (they may have run there: the result is unknown, so
   * nothing is sent again), MC's own questions to it fail, and its connection is closed. The next call starts a new one.
   */
  private void lost(Session s, String why) {
    lost(s, why, false);
  }

  /* intended: this server ended it (clean_remote, another project): said at INFO, not as an error */
  private void lost(Session s, String why, boolean intended) {
    synchronized (s) {
      if (s.ending != null) return;
      s.ending = why;
    }
    stage("disconnected: " + why);
    if (intended) logger.info("MasterCompiler on the IBM i ended: {}. The next call that needs the IBM i connects again.", why);
    else logger.error("Lost MasterCompiler on the IBM i: {}. The next call that needs the IBM i connects again.", why);
    for (String id : new ArrayList<String>(s.inFlight.keySet())) {
      String line = s.inFlight.remove(id);
      if (line == null) continue;  // answered meanwhile
      buildCalls.remove(id);
      pendingStatus.remove(id);
      pendingResults.remove(id);
      pendingImports.remove(id);
      sendToolError(line, lostMessage(why));
    }
    for (CompletableFuture<JsonNode> own : ownCalls.values()) own.completeExceptionally(new java.io.IOException(why));
    remoteBuild = null;  // a build still running there is stopped before the next session syncs (stopEarlier)
    close(s);
    s.lost = why;  // cleaned up: the next call may start a new session
  }

  /* Why a session ended when the link went quiet; MC_SSH_ALIVE_SECONDS gives a host that is quiet while compiling longer */
  private static String linkLost() {
    return "the SSH connection to the IBM i stopped answering for " + SshTarget.aliveSeconds() + " s (network, VPN or the "
        + "IBM i itself; MC_SSH_ALIVE_SECONDS sets how long a silence is tolerated)";
  }

  private static String lostMessage(String why) {
    return "Lost MasterCompiler on the IBM i before it answered (" + why + "). The result is unknown: the call may have "
        + "run there. The next call that needs the IBM i connects again and first stops the MC this server left running "
        + "there (a compile command its job already started still finishes); check with plan or joblog before repeating "
        + "anything that changes the IBM i.";
  }

  /*
   * The build running on the IBM i, from the build / build_status / cancel answers. While it runs, calls that would
   * sync the sources first (build, plan, impact, call_program, ...) are answered here: a sync would change the
   * sources under the build.
   */
  private final Set<String> buildCalls = java.util.concurrent.ConcurrentHashMap.newKeySet();
  private volatile String remoteBuild;

  /* The build or run_command it saw running on the IBM i and not end yet; null when none */
  String remoteBuild() {
    return remoteBuild;
  }
  private final Map<String, CompletableFuture<JsonNode>> ownCalls = new java.util.concurrent.ConcurrentHashMap<String, CompletableFuture<JsonNode>>();
  private final java.util.concurrent.atomic.AtomicInteger ownIds = new java.util.concurrent.atomic.AtomicInteger();

  private final Set<String> finishedBuilds = java.util.Collections.newSetFromMap(
      java.util.Collections.synchronizedMap(new java.util.LinkedHashMap<String, Boolean>(64, 0.75f, false) {
        @Override protected boolean removeEldestEntry(Map.Entry<String, Boolean> eldest) { return size() > 64; }
      }));
  /* buildId -> its screenSession line: every answer about that build carries it (also after this server's own probe) */
  private final Map<String, String> screenHints = java.util.Collections.synchronizedMap(
      new java.util.LinkedHashMap<String, String>(64, 0.75f, false) {
        @Override protected boolean removeEldestEntry(Map.Entry<String, String> eldest) { return size() > 64; }
      });

  /* A build or build_status answer: its screenSession line, from this PC where the 5250 session runs */
  String withScreenHint(String line) {
    if (screenHints.isEmpty()) return line;
    try {
      JsonNode response = mapper.readTree(line);
      ObjectNode content = (ObjectNode) response.path("result").path("content").path(0);
      JsonNode text = mapper.readTree(content.path("text").asText("{}"));
      ObjectNode build = !text.isObject() ? null : text.has("buildId") ? (ObjectNode) text
          : text.path("build").isObject() ? (ObjectNode) text.get("build") : null;
      String hint = build != null ? screenHints.get(build.path("buildId").asText()) : null;
      if (hint == null) return line;
      build.put("screenSession", hint);
      content.put("text", text.toPrettyString());
      return mapper.writeValueAsString(response);
    } catch (Exception e) {
      return line;
    }
  }

  void noteBuild(JsonNode response) {
    try {
      JsonNode meta = response.path("result").path("_meta");
      JsonNode text;
      try {
        text = mapper.readTree(response.path("result").path("content").path(0).path("text").asText("{}"));
      } catch (Exception notJson) {
        text = mapper.createObjectNode();
      }
      if (!text.isObject() || !text.has("buildId") && meta.has("buildId")) text = meta;  // a run_command's refusal text: its _meta
      if (!text.isObject()) return;
      JsonNode build = text.has("buildId") ? text : text.path("build");
      if (!build.isObject() || !build.has("buildId")) return;
      if ("running".equals(build.path("state").asText())) remoteBuild = build.get("buildId").asText();
      else if (build.get("buildId").asText().equals(remoteBuild)) remoteBuild = null;
      /* 5250 runs on this PC: a finished build's service programs, once (build_status may repeat it later) */
      /* a cancel answer may end it without the report: the build_status that brings the targets counts */
      if (!"running".equals(build.path("state").asText()) && build.path("targets").isArray()
          && finishedBuilds.add(build.get("buildId").asText())) {
        String hint = ScreenTools.sessionHint(ScreenTools.built(build.path("targets")));
        if (hint != null) screenHints.put(build.get("buildId").asText(), hint);
      }
    } catch (Exception notJson) { /* an error text: no build state in it */ }
  }

  /* Asks the IBM i (build_status, not seen by VS Code) whether the build it ran last is still running */
  private boolean remoteBuildRunning() throws Exception {
    return remoteBuildRunning(60_000);
  }

  /* The same, waiting at most this many milliseconds for the answer */
  private boolean remoteBuildRunning(long waitMillis) throws Exception {
    Session s = session;
    String id = remoteBuild;
    if (id == null) return false;
    String own = "mc-proxy-" + ownIds.incrementAndGet();
    CompletableFuture<JsonNode> answer = new CompletableFuture<JsonNode>();
    ownCalls.put(own, answer);
    ObjectNode request = mapper.createObjectNode();
    request.put("jsonrpc", "2.0");
    request.put("id", own);
    request.put("method", "tools/call");
    ObjectNode params = request.putObject("params");
    params.put("name", "build_status");
    params.putObject("arguments").put("buildId", id);
    try {
      writeRemote(s, mapper.writeValueAsString(request));
      JsonNode response = answer.get(Math.max(1, waitMillis), TimeUnit.MILLISECONDS);
      synchronized (s) {
        if (s.ending == null) noteBuild(response);  // an ended session's build state is not the next one's
      }
    } catch (java.util.concurrent.TimeoutException e) {
      return true;  // no answer: taken as still running (the caller says so)
    } finally {
      ownCalls.remove(own);
    }
    return remoteBuild != null;
  }

  /* The screens' CCSID from MC on the IBM i (its status says screenCcsid), asked once */
  private volatile Integer screenCcsid;

  private Integer remoteScreenCcsid() {
    if (screenCcsid != null) return screenCcsid;
    JsonNode text = remoteStatus();
    if (text.path("screenCcsid").isInt()) screenCcsid = text.get("screenCcsid").asInt();
    return screenCcsid;
  }

  /* The 5250 calls that sign on with the build job's library list -> the arguments (and defaults) that must all be true */
  static final Map<String, Map<String, Boolean>> BUILD_JOB_SIGN_ONS = new LinkedHashMap<String, Map<String, Boolean>>();
  static {
    Map<String, Boolean> open = new LinkedHashMap<String, Boolean>();
    open.put("confirm", false);
    open.put("libraryList", true);
    BUILD_JOB_SIGN_ONS.put("screen_open", open);
  }

  /* Why MC on the IBM i is not there for a sign-on, by what the wait for it ended with (else that failure's message) */
  static final Map<Class<?>, String> NOT_STARTED = new LinkedHashMap<Class<?>, String>();
  static {
    NOT_STARTED.put(TimeoutException.class, "still starting after " + STARTUP_WAIT + " s");
    NOT_STARTED.put(InterruptedException.class, "this server is closing");
    NOT_STARTED.put(RejectedExecutionException.class, "this server is closing");
  }

  /*
   * A sign-on with the build job's library list (BUILD_JOB_SIGN_ONS) and a project: MC on the IBM i is started first (on
   * the calls thread, which alone starts a session), so a script's first call can be screen_open, and its CHGLIBL must be
   * known, or nothing is opened. Null to go on, else why not.
   */
  private String startedForScreen(String tool, JsonNode args) {
    Map<String, Boolean> needs = BUILD_JOB_SIGN_ONS.get(tool);
    if (needs == null || project == null) return null;
    for (Map.Entry<String, Boolean> arg : needs.entrySet()) if (!args.path(arg.getKey()).asBoolean(arg.getValue())) return null;
    Future<Session> started = null;
    String why = "it did not answer status";
    try {
      if (!session.usable()) logger.info("{} waiting for the start-up, now at stage {}", tool, stage);
      started = calls.submit(this::connected);
      started.get(STARTUP_WAIT, TimeUnit.SECONDS);
      if (!remoteStatus().path("libraryListCommand").asText("").isEmpty()) return null;
    } catch (Exception e) {
      if (e instanceof InterruptedException) Thread.currentThread().interrupt();
      Throwable cause = e instanceof ExecutionException && e.getCause() != null ? e.getCause() : e;
      why = NOT_STARTED.getOrDefault(e.getClass(), cause.getMessage()) + ", stage " + stage;
    } finally {
      if (started != null) started.cancel(false);  // still queued: it never starts a session after this answer
    }
    return "The build job's library list is not known (MasterCompiler on the IBM i: " + why + "): no 5250 session was "
        + "opened. Call " + tool + " again, or with libraryList: false for the user profile's own.";
  }

  /* MC's status on the IBM i, asked of the running session only (never a reason to connect); empty when unknown */
  private JsonNode remoteStatus() {
    return ownCall("status", mapper.createObjectNode(), 30);
  }

  /* A tool call of this server's own to MC on the IBM i, in the running session only: its answer's text as JSON,
     empty when there is no session, no answer in time, or the answer is not JSON (an error text) */
  private JsonNode ownCall(String tool, ObjectNode arguments, int seconds) {
    try {
      JsonNode text = mapper.readTree(ownResult(tool, arguments, seconds).path("content").path(0).path("text").asText("{}"));
      return text.isObject() ? text : mapper.createObjectNode();
    } catch (Exception e) {
      logger.info("No answer to {} from MC on the IBM i: {}", tool, e.getMessage());
      return mapper.createObjectNode();
    }
  }

  /* The same, the whole tool result (isError and its text); throws when there is no session or no answer in time */
  private JsonNode ownResult(String tool, ObjectNode arguments, int seconds) throws Exception {
    Session s = session;
    if (!s.usable()) throw new IllegalStateException("MasterCompiler is not running on the IBM i (stage " + stage + ")");
    String own = "mc-proxy-" + ownIds.incrementAndGet();
    CompletableFuture<JsonNode> answer = new CompletableFuture<JsonNode>();
    ownCalls.put(own, answer);
    try {
      ObjectNode request = mapper.createObjectNode();
      request.put("jsonrpc", "2.0");
      request.put("id", own);
      request.put("method", "tools/call");
      request.putObject("params").put("name", tool).set("arguments", arguments);
      writeRemote(s, mapper.writeValueAsString(request));
      JsonNode result = answer.get(seconds, TimeUnit.SECONDS).path("result");
      if (!result.path("content").isArray()) throw new IllegalStateException(tool + " on the IBM i did not answer a tool result");
      return result;
    } catch (TimeoutException e) {
      throw new IllegalStateException(tool + " on the IBM i did not answer in " + seconds + " s");
    } catch (ExecutionException e) {  // the session ended first
      throw new IllegalStateException(tool + " on the IBM i got no answer: " + e.getCause().getMessage());
    } finally {
      ownCalls.remove(own);
    }
  }

  /* An ownResult's text; IllegalArgumentException with that text when the call failed there */
  private static String ownText(JsonNode result) {
    String text = result.path("content").path(0).path("text").asText("");
    if (result.path("isError").asBoolean(false)) throw new IllegalArgumentException(text);
    return text;
  }

  /* Calls for a read-only connection are answered here; compare gets what the other system holds */
  private String routed(String line) {
    try {
      JsonNode request = mapper.readTree(line);
      if (!"tools/call".equals(request.path("method").asText())) return line;
      ObjectNode params = (ObjectNode) request.path("params");
      if (ScreenTools.TOOLS.contains(params.path("name").asText())) {  // a 5250 session from this PC
        String notStarted = startedForScreen(params.path("name").asText(), params.path("arguments"));
        if (notStarted != null) {
          sendToolError(line, notStarted);
          return null;
        }
        sendResult(request.get("id"), ScreenTools.handle(params.path("name").asText(), params.path("arguments"),
            buildTarget, McpServer.folderOf(project), local.watchFolder(project)));
        return null;
      }
      if ("upload_file".equals(params.path("name").asText())) {  // the file is on this PC: SFTP from here
        sendResult(request.get("id"), upload(params.path("arguments")));
        return null;
      }
      if (DOWNLOADS.contains(params.path("name").asText())) {  // the file comes to this PC: SFTP on the open connection
        sendResult(request.get("id"), download(params.path("name").asText(), params.path("arguments")));
        return null;
      }
      if ("clean_remote".equals(params.path("name").asText())) {  // ends MC there: run here, on the calls thread
        sendResult(request.get("id"), cleanRemoteTool(params.path("arguments")));
        return null;
      }
      ObjectNode args = params.has("arguments") && params.get("arguments").isObject()
          ? (ObjectNode) params.get("arguments") : params.putObject("arguments");
      BiFunction<JsonNode, File, ObjectNode> before = McpServer.BEFORE_ON_PC.get(params.path("name").asText());
      ObjectNode refused = before != null ? before.apply(args, McpServer.folderOf(project)) : null;  // dest: an error or a preview
      if (refused != null) {
        sendResult(request.get("id"), refused);
        return null;
      }
      ObjectNode answer = router.handle(params.path("name").asText(), args);
      if (answer != null) {
        sendResult(request.get("id"), answer);
        return null;
      }
      return mapper.writeValueAsString(request);
    } catch (Exception e) {
      sendToolError(line, "Could not prepare the call: " + e.getMessage());
      return null;
    }
  }

  /*
   * clean_remote: --clean-remote from the MCP server. MC there runs from the copy and the jar, so its session ends
   * first (lost), its process is stopped over a new SSH connection, and only then are the files deleted. The next
   * call starts a new session, which uploads both again.
   */
  private ObjectNode cleanRemoteTool(JsonNode args) {
    boolean confirm = args.path("confirm").asBoolean(false);
    String since = args.path("since").asText("").trim();
    String text;
    boolean error = false;
    try {
      Session s = connected();  // where the copy and the jar are: known once MC started there
      String jar = remoteJar;
      if (!confirm) {
        text = "Nothing was deleted. On " + host + " clean_remote would " + (since.isEmpty() ? ""
                : "first delete what is new since inventory " + since + " (sinceClean below: clean since, by MC there), then ")
            + "stop MasterCompiler there and delete "
            + (parser.getPush() != null ? "MC's jar " + jar + " (" + jarOrigin(ssh.where(), jar) + "; the --push folder " + remoteDir + " stays)"
                : "the project copy " + remoteDir + " and MC's jar " + jar + " (" + jarOrigin(ssh.where(), jar) + "; kept while another MC server runs from it)")
            + ". " + (since.isEmpty() ? "Library objects stay (clean deletes those; since: an inventory's name deletes "
                + "what the session added, here too). " : "")
            + "The next tool that needs the IBM i uploads both again. Show this to the user; if they agree, call again "
            + "with confirm: true" + (since.isEmpty() ? "." : " (and the same since, with keep: for what stays).");
        if (!since.isEmpty()) text += "\n\nsinceClean:\n" + ownText(ownResult("clean", sinceArgs(args, false), 600));
      } else if (remoteBuildRunning()) {
        text = "Build " + remoteBuild + " is running on the IBM i from this copy: nothing was deleted. Wait for it "
            + "(build_status) or stop it with cancel, then call clean_remote again.";
        error = true;
      } else if (!s.inFlight.isEmpty()) {  // e.g. a run_command still running: stopping MC would end it
        text = s.inFlight.size() + " call(s) still running on the IBM i: nothing was deleted. Call clean_remote again "
            + "once they answered (a run_command that hangs: whats_running, then cancel).";
        error = true;
      } else {
        /* What the session added (inventory since), by MC there while it runs: a failure stops here, nothing else goes */
        JsonNode sinceClean = since.isEmpty() ? null : mapper.readTree(ownText(ownResult("clean", sinceArgs(args, true), 600)));
        List<String> left = new ArrayList<String>();  // not deleted, and not kept on purpose: the inventory stays for a retry
        if (sinceClean != null) for (JsonNode n : sinceClean.path("notDeleted")) if (!n.asText().endsWith(": kept (keep)")) left.add(n.asText());
        if (!left.isEmpty()) {
          throw new IllegalArgumentException("clean since " + since + " did not delete everything, so MC's files on the IBM i "
              + "stay (the inventory with them, to try again): " + String.join("; ", left) + "\n\nsinceClean:\n"
              + sinceClean.toPrettyString());
        }
        /* The current library as MC there sees it, while it still runs: only on a connection already open */
        JsonNode library = libraryBeforeClean();
        /* The session's own SSH connection stops MC and deletes the files: no new sign-on while it is up */
        SshTarget kept = s.ssh;
        s.ssh = null;  // lost() ends MC's channel only
        lost(s, "clean_remote deleted MasterCompiler's files on the IBM i", true);
        ssh = kept != null && kept.isConnected() ? kept : signOnSsh();
        if (kept != null && kept != ssh) kept.close();
        try {
          stopEarlier();
          collectOpens();
          ObjectNode done = mapper.createObjectNode();
          String cleaned = cleanRemote(jar);
          error = cleaned.contains("did not finish");
          if (sinceClean != null) done.set("sinceClean", sinceClean);
          done.put("done", cleaned);
          done.set("remains", remains(library));
          done.put("next", "The next tool that needs the IBM i signs on again and uploads MasterCompiler and the sources: "
              + "everything left is listed in remains, so no call is needed to check it.");
          text = done.toPrettyString();
        } finally {
          ssh.close();
        }
      }
    } catch (ExecutionException e) {
      text = "Could not start MasterCompiler on the IBM i (stage " + stage + "): " + e.getCause().getMessage()
          + ". Nothing was deleted; --clean-remote with --remote cleans up from a shell.";
      error = true;
    } catch (IllegalArgumentException e) {  // said by MC there, or clean since left something
      text = e.getMessage();
      error = true;
    } catch (Exception e) {
      text = "clean_remote did not finish: " + e.getMessage();
      error = true;
    }
    ObjectNode result = mapper.createObjectNode();
    result.putArray("content").addObject().put("type", "text").put("text", text);
    result.put("isError", error);
    return result;
  }

  /* clean_remote since: the clean call for MC there (its preview, or the confirmed delete of what that preview listed) */
  private ObjectNode sinceArgs(JsonNode args, boolean confirm) {
    ObjectNode clean = mapper.createObjectNode();
    clean.put("since", args.path("since").asText("").trim());
    if (args.path("keep").isArray()) clean.set("keep", args.get("keep"));
    clean.put("confirm", confirm);
    return clean;
  }

  /* One query through QShell's db2 in the SSH job (no sign-on); null when SSH is not up or it failed */
  private List<String> rowsOverSsh(String sql) {
    SshTarget open = ssh;
    if (open == null || !open.isConnected()) return null;
    String out = open.execQuiet(env("MC_REMOTE_QSH", "/QOpenSys/usr/bin/qsh") + " -c " + SshTarget.quote("db2 \"" + sql + "\""));
    if (out == null) return null;
    List<String> rows = new ArrayList<String>();
    for (String line : out.split("\\R")) rows.add(line);
    return rows;
  }

  /* clean_remote: MC's inventory of the current library, when the connection it reads on is open (no sign-on) */
  private JsonNode libraryBeforeClean() {
    JsonNode status = remoteStatus();
    for (JsonNode c : status.path("hostConnections").path("connections")) {
      String purpose = c.path("purpose").asText();
      String reads = status.path("hostConnections").path("sharing").path("read-only").asText("read-only");
      if (c.path("open").asBoolean(false) && purpose.equals(reads)) return ownCall("inventory", mapper.createObjectNode(), 120);
    }
    return null;
  }

  /* clean_remote: what is still on the IBM i, over the SSH connection that cleaned (no sign-on) */
  private ObjectNode remains(JsonNode library) {
    ObjectNode remains = mapper.createObjectNode();
    String mc = remoteHome + "/mc";
    ArrayNode folder = remains.putArray("mcFolder");
    String left = ssh.execQuiet("ls -A " + SshTarget.quote(mc) + " 2>/dev/null");
    if (left != null) for (String name : left.split("\\R")) if (!name.trim().isEmpty()) folder.add(mc + "/" + name.trim());
    ArrayNode jars = remains.putArray("jars");  // other versions' jars, each said whether this server uploaded it
    try {
      for (Map.Entry<String, long[]> f : ssh.listTree(mc + "/.mc").entrySet()) {
        if (!JAR.matcher(f.getKey()).matches()) continue;
        String path = mc + "/.mc/" + f.getKey();
        jars.addObject().put("path", path).put("uploadedByThisServer", UPLOADED_JARS.contains(ssh.where() + " " + path))
            .put("lastUsed", LOCAL_TIME.format(Instant.ofEpochSecond(f.getValue()[1])))
            .put("note", jarOrigin(ssh.where(), path) + "; lastUsed: a start-up that takes a jar touches it");
      }
    } catch (Exception e) {
      remains.put("jarsNote", "not listed: " + e.getMessage());
    }
    ArrayNode running = remains.putArray("mcProcesses");
    String ps = ssh.execQuiet("ps -e -o pid=,args= | grep -F -e " + SshTarget.quote(mc + "/") + " | grep -v grep");
    if (ps != null) for (String line : ps.split("\\R")) if (line.contains("-jar")) running.add(line.trim());
    if (library != null && library.has("objects")) {
      remains.set("currentLibrary", library);
    } else {
      remains.put("currentLibrary", "not listed: MC there had no open connection to read it on (that would have been a "
          + "sign-on). Call inventory before clean_remote to have it here.");
    }
    remains.set("signOns", signOns(mapper.missingNode()));
    if (SignOnBudget.status() != null) remains.set("signOnBudget", SignOnBudget.status());
    return remains;
  }

  /* download_file and download_object over this server's SSH session, once it is up: no sign-on of its own */
  private ObjectNode download(String tool, JsonNode args) {
    ObjectNode result = mapper.createObjectNode();
    String text;
    boolean error = false;
    try {
      ObjectDownload.Each request = tool.equals("download_object") ? ObjectDownload.each(args) : null;  // eachObject: one each
      if (request != null) {
        connected();  // MC there says which objects there are, then each comes down as its own save file
        JsonNode found = mapper.readTree(ownText(ownResult(tool, (ObjectNode) args, 600)));
        if (!found.has("objects")) throw new IllegalStateException("MC on the IBM i did not say which objects there are");
        return ObjectDownload.each(ObjectDownload.parts(request, found), found.get("notFound"), project, part -> download(tool, part));
      }
      /* wrong arguments or a refused dest: refused here, before the connection is waited for; outside: a preview */
      FileDownload.Destination to = FileDownload.destination(args, project);
      ObjectNode preview = to.preview();
      ObjectNode done;
      if (preview != null) {
        done = preview;
      } else if (FileDownload.stageKind(args) == null) {
        connected();
        done = FileDownload.handle(args, to, FileDownload.over(ssh));
      } else {
        /* MC there copies it in its job (QTEMP is that job's); the copy comes over SFTP and is deleted */
        connected();
        String copy = mapper.readTree(ownText(ownResult(tool, (ObjectNode) args, 600))).path("staged").asText("");
        if (!copy.contains("/" + FileDownload.STAGED_PREFIX)) throw new IllegalStateException("MC on the IBM i named no copy");
        try {
          done = FileDownload.handleStaged(args, copy, to, FileDownload.over(ssh));
        } finally {
          ssh.execQuiet("rm -f " + SshTarget.quote(copy));
        }
      }
      text = Mappers.prettyJson().writeValueAsString(done);
    } catch (ExecutionException e) {
      text = "Could not start MasterCompiler on the IBM i (stage " + stage + "): " + e.getCause().getMessage() + ". The next call tries again.";
      error = true;
    } catch (Exception e) {
      text = e instanceof IllegalArgumentException ? e.getMessage() : "Download failed: " + e.getMessage();
      error = true;
    }
    result.putArray("content").addObject().put("type", "text").put("text", text);
    result.put("isError", error);
    return result;
  }

  /* upload_file over this server's SSH session, once it is up */
  private ObjectNode upload(JsonNode args) {
    ObjectNode result = mapper.createObjectNode();
    String text;
    boolean error = false;
    try {
      connected();  // signed on (or refused) first
      text = Mappers.prettyJson()
          .writeValueAsString(FileUpload.handle(args, project, FileUpload.over(ssh)));
    } catch (ExecutionException e) {
      text = "Could not start MasterCompiler on the IBM i (stage " + stage + "): " + e.getCause().getMessage() + ". The next call tries again.";
      error = true;
    } catch (Exception e) {
      text = e instanceof IllegalArgumentException ? e.getMessage() : "Upload failed: " + e.getMessage();
      error = true;
    }
    result.putArray("content").addObject().put("type", "text").put("text", text);
    result.put("isError", error);
    return result;
  }

  /* Remote MC answers go straight back to the client; when session s ends, its calls get an error (lost) */
  private void relayResponses(Session s, InputStream fromRemote) {
    try (BufferedReader reader = new BufferedReader(new InputStreamReader(fromRemote, StandardCharsets.UTF_8))) {
      String line;
      while ((line = reader.readLine()) != null) {
        JsonNode response;
        try {
          response = mapper.readTree(line);
        } catch (Exception notJson) {
          send(line);
          continue;
        }
        if (SignOnBudget.METHOD.equals(response.path("method").asText())) {  // MC there asks before it signs on
          try {
            writeRemote(s, mapper.writeValueAsString(SignOnBudget.decide(response)));
          } catch (Exception e) {
            logger.warn("Could not answer MC's sign-on request: {}", e.getMessage());  // it refuses after its wait
          }
          continue;
        }
        String id = response.path("id").asText();
        CompletableFuture<JsonNode> own = ownCalls.get(id);
        if (own != null || id.startsWith("mc-proxy-")) {  // this server's own build_status (a late one is dropped)
          synchronized (s) {
            if (own != null && s.ending == null) own.complete(response);  // once it ends, lost() fails them
          }
          continue;
        }
        /*
         * Under the session's lock, which lost() takes to end it: once it ends, a late answer changes nothing (no build
         * state for the next session) and is not sent, since lost() answers every call still waiting
         */
        synchronized (s) {
          if (s.ending != null) continue;
          String respId = response.path("id").toString();
          if (!response.has("method")) s.inFlight.remove(respId);  // an answer, not MC's own request
          boolean mutated = false;
          if (buildCalls.remove(respId)) {
            noteBuild(response);
            String hinted = withScreenHint(line);
            if (hinted != line) { line = hinted; mutated = true; }
          }
          if (!pendingStatus.isEmpty() && pendingStatus.contains(respId)) {
            line = afterStatus(line);
            mutated = true;
          }
          if (!pendingResults.isEmpty() && pendingResults.containsKey(respId)) {
            line = afterResults(line);
            mutated = true;
          }
          if (!pendingImports.isEmpty() && pendingImports.containsKey(respId)) {
            line = afterImport(line);
            mutated = true;
          }
          if (mutated) send(line);
          else channel.write(response);
        }
      }
    } catch (Exception e) {
      if (!closing && s.ending == null) logger.error("Lost the remote MasterCompiler", e);  // else ended on purpose
    }
    if (closing || s.ending != null) return;
    ChannelExec remote = s.remote;
    for (int i = 0; i < 20 && remote != null && !remote.isClosed(); i++) {
      try { Thread.sleep(100); } catch (InterruptedException ignored) { break; }
    }
    int status = remote != null ? remote.getExitStatus() : -1;
    /*
     * The link or MC? JSch closes the session when the link stops answering, a moment after the channel; MC ending
     * (killed, or a start-up problem) leaves the session up. No exit status: ended by a signal.
     */
    boolean linkDown = s.ssh != null && !s.ssh.isConnected();
    for (int i = 0; i < 20 && !linkDown && status < 0; i++) {
      try { Thread.sleep(100); } catch (InterruptedException ignored) { break; }
      linkDown = s.ssh != null && !s.ssh.isConnected();
      status = remote != null ? remote.getExitStatus() : -1;
    }
    if (linkDown) {
      lost(s, linkLost());
      return;
    }
    /* Usually a start-up problem on the IBM i (Java, the folder, authority): its own messages are just above */
    lost(s, "MasterCompiler stopped on the IBM i (" + (status < 0 ? "ended by a signal" : "exit status " + status) + ") in "
        + remoteDir + "; the lines from the IBM i in this server's log say why: check that " + env("MC_REMOTE_JAVA", REMOTE_JAVA)
        + " works there and that you can create " + remoteDir);
  }

  /* Upload what a build / plan / impact call needs; null when this server answered it itself */
  String beforeForwarding(String line) {
    try {
      JsonNode request = mapper.readTree(line);
      if (!"tools/call".equals(request.path("method").asText())) return line;
      String tool = request.path("params").path("name").asText();
      if ((tool.equals("call_program") || tool.equals("debug_program") || tool.equals("find_export") || tool.equals("import_source") || tool.equals("build")
          || tool.equals("plan") || tool.equals("impact") || tool.equals("run_command")) && remoteBuildRunning()) {
        sendToolError(line, "Build " + remoteBuild + " is running on the IBM i (or did not say within 60 s that it ended): "
            + tool + " would upload the sources under it. Follow it with build_status, see what the job does with "
            + "whats_running, or stop it with cancel.");
        return null;
      }
      if (tool.equals("status")) syncPreview = syncPending ? syncPreview() : null;  // what the first sync would do
      if ((tool.equals("sql") || tool.equals("inventory")) && ResultFiles.wanted(request.path("params").path("arguments"))) {
        pendingResults.put(request.path("id").toString(), request.path("params").path("arguments"));  // the file is written here
        return line;
      }
      if (tool.equals("run_command") && syncPending) {
        upload(specFiles(), false);  // it reads only the spec (protectedLibs): the sources may stay off the IBM i
        return line;
      }
      if (tool.equals("call_program") || tool.equals("debug_program") || tool.equals("find_export") || tool.equals("run_command")) {
        sync(projectFiles(project), true);  // they read the sources (run_command: protectedLibs in the spec) in the IBM i copy
        return line;
      }
      if (tool.equals("import_source")) {
        sync(projectFiles(project), true);  // "repo" keeps files already there: the IBM i copy must be current
        pendingImports.put(request.path("id").toString(), request.path("params").path("arguments"));
        return line;
      }
      if (!tool.equals("build") && !tool.equals("plan") && !tool.equals("impact")) return line;

      ObjectNode args = request.path("params").has("arguments") && request.path("params").get("arguments").isObject()
          ? (ObjectNode) request.path("params").get("arguments")
          : ((ObjectNode) request.path("params")).putObject("arguments");

      int uploaded;
      if (args.hasNonNull("since")) {
        List<String> changed = relativeToProject(GitChanges.changedFiles(project.getPath(), args.get("since").asText()));
        uploaded = sync(absolute(changed));
        args.remove("since");
        ArrayNode files = args.putArray("files");  // no git on the remote copy: say which files changed
        for (String file : changed) {
          if (new File(project, file).isFile()) files.add(file);
        }
      } else if (args.has("files") && args.get("files").isArray()) {
        /* the whole copy, not only the files named: a changed spec (mc-base.yaml, build.yaml) must go up too */
        uploaded = sync(projectFiles(project), true);
      } else {
        uploaded = sync(projectFiles(project), true);
      }
      if (uploaded > 0) logger.info("Uploaded {} changed files before {}", uploaded, tool);
      return mapper.writeValueAsString(request);
    } catch (Exception e) {
      logger.error("Could not prepare tool call", e);
      boolean dropped = ssh != null && !ssh.isConnected();
      sendToolError(line, dropped
          ? "The SSH connection to the IBM i was lost (no answer for " + SshTarget.aliveSeconds() + " s), so this call did not run there: the next "
            + "call connects again. " + e.getMessage()
          : "Could not upload the sources to the IBM i: " + e.getMessage());
      if (dropped) lost(session, linkLost());
      return null;
    }
  }

  private final Set<String> pendingStatus = java.util.concurrent.ConcurrentHashMap.newKeySet();
  private final Map<String, JsonNode> pendingResults = new java.util.concurrent.ConcurrentHashMap<String, JsonNode>();  // sql with format, by call id

  /* sql with format: the IBM i sent the whole result; the file goes into the project on this PC */
  String afterResults(String line) {
    try {
      JsonNode response = mapper.readTree(line);
      JsonNode args = pendingResults.remove(response.path("id").toString());
      if (args == null || !response.path("result").isObject()) return line;
      ((ObjectNode) response).set("result", ResultFiles.finish(args, (ObjectNode) response.get("result"), project));
      return mapper.writeValueAsString(response);
    } catch (Exception e) {
      logger.error("Could not write the results file", e);
      return line;
    }
  }

  /* The PC side of status: version, host, folders, start-up stage */
  private ObjectNode statusFields(ObjectNode into) {
    into.put("pcVersion", MasterCompiler.version());
    into.put("connection", "SSH " + host);
    if (into.has("system")) into.put("system", host);  // MC there names its own system localhost
    if (TrustStores.caStore() == null) into.put("tls", TrustStores.NO_CA);
    into.put("startup", stage);
    into.put("localProjectFolder", project != null ? project.getAbsolutePath() : null);
    into.put("ibmiProjectFolder", remoteDir);
    JsonNode preview = syncPreview;
    if (syncPending) into.set("sync", preview != null ? preview : mapper.createObjectNode().put("pending", true));
    into.set("connections", router.connectionsStatus());
    into.set("signOns", signOns(into.path("hostConnections").path("totalOpens")));
    if (SignOnBudget.status() != null) into.set("signOnBudget", SignOnBudget.status());
    return into;
  }

  /*
   * Every sign-on to the IBM i host over this server's life: SSH, plus the connections MC opened there in every
   * session (hostConnections only counts the MC running now). Connections opened, not attempts; the PC's own read-only
   * connections and 5250 sessions are not in it (connections, screen tools).
   */
  private ObjectNode signOns(JsonNode thisProcess) {
    ObjectNode node = mapper.createObjectNode();
    int total = sshSignOns.get() + earlierOpens;
    node.put("ssh", sshSignOns.get());
    node.put("ibmiEarlierSessions", earlierOpens);
    if (thisProcess.isInt()) {
      node.put("ibmiThisSession", thisProcess.asInt());
      total += thisProcess.asInt();
    }
    node.put("total", total);
    List<String> missing = new ArrayList<String>();
    if (earlierUnknown) missing.add("an earlier MC on the IBM i left no count");
    if (opensPending && !thisProcess.isInt()) missing.add("the last MC's count is read when the next session starts");
    if (!missing.isEmpty()) {
      node.put("complete", false);
      node.put("note", String.join("; ", missing) + ": total is at least this");
    }
    return node;
  }

  private ObjectNode statusHere() {
    ObjectNode result = mapper.createObjectNode();
    ObjectNode text = statusFields(mapper.createObjectNode());
    Session s = session;
    String failed = s.ending;
    if (failed == null && s.ready.isCompletedExceptionally()) {
      try {
        s.ready.get();
      } catch (Exception e) {
        failed = "could not start: " + (e.getCause() != null ? e.getCause() : e).getMessage();
      }
    }
    if (project == null) {
      text.put("state", "no project");
      text.put("note", McpServer.NO_PROJECT);
      result.putArray("content").addObject().put("type", "text").put("text", text.toPrettyString());
      result.put("isError", false);
      return result;
    }
    text.put("state", failed != null ? "failed" : "starting");
    text.put("ibmi", failed != null ? "disconnected" : "connecting");
    text.put("note", failed != null ? "MasterCompiler is not running on the IBM i (" + failed + "). The next tool that needs "
        + "the IBM i (plan, build, ...) connects again; status itself does not."
        : "MasterCompiler is not running on the IBM i yet: the user, current library and library list come once it is");
    /* An estimate: services MC opens later (call_program's command job) come on top */
    if (failed != null) text.put("reconnectCost", "1 SSH sign-on, then MC there opens the build connection at its first "
        + "call" + (parser.isSingleConnection() ? "" : " and the read-only one when a query needs it")
        + " (call_program / debug_program also start a command server job)");
    result.putArray("content").addObject().put("type", "text").put("text", text.toPrettyString());
    result.put("isError", false);
    return result;
  }

  String afterStatus(String line) {
    try {
      JsonNode response = mapper.readTree(line);
      if (!pendingStatus.remove(response.path("id").toString())) return line;
      ObjectNode content = (ObjectNode) response.path("result").path("content").path(0);
      JsonNode report = mapper.readTree(content.path("text").asText("{}"));
      if (!report.isObject()) return line;
      content.put("text", statusFields((ObjectNode) report).toPrettyString());
      return mapper.writeValueAsString(response);
    } catch (Exception e) {
      return line;
    }
  }

  /* import_source wrote the sources on the IBM i: bring them into the local project before answering */
  String afterImport(String line) {
    try {
      JsonNode response = mapper.readTree(line);
      JsonNode args = pendingImports.remove(response.path("id").toString());
      if (args == null) return line;
      JsonNode result = response.path("result");
      if (result.path("isError").asBoolean(false)) return line;
      JsonNode report = mapper.readTree(result.path("content").path(0).path("text").asText("{}"));
      if (!report.isObject() || report.path("dryRun").asBoolean(false)) return line;  // a dry run writes and downloads nothing
      /* Written now, plus files kept on the IBM i that this PC does not have (e.g. from a call that failed before) */
      int downloaded = 0;
      for (String list : new String[] { "written", "kept" }) {
        for (JsonNode path : report.path(list)) {
          File local = new File(project, path.asText());
          if (list.equals("kept") && local.isFile()) continue;
          ssh.download(remoteDir + "/" + path.asText(), local);
          downloaded++;
        }
      }
      if (downloaded > 0) logger.info("Downloaded {} imported files into {}", downloaded, project);
      /* Paths in the report are the PC's: that is where the agent reads them */
      ((ObjectNode) report).put("projectFolder", project.getAbsolutePath());
      ((ObjectNode) report).put("downloadedToThisPC", downloaded);
      ImportDest.copy(args, (ObjectNode) report, project);  // dest: a folder on this PC too
      ((ObjectNode) result.path("content").path(0)).put("text",
          Mappers.prettyJson().writeValueAsString(report));
      return mapper.writeValueAsString(response);
    } catch (Exception e) {
      logger.error("Could not download the imported sources", e);
      try {
        JsonNode id = mapper.readTree(line).get("id");
        ObjectNode error = mapper.createObjectNode();
        error.put("jsonrpc", "2.0");
        error.set("id", id);
        ObjectNode result = error.putObject("result");
        result.putArray("content").addObject().put("type", "text")
            .put("text", "Imported on the IBM i but the download to this PC failed: " + e.getMessage());
        result.put("isError", true);
        return mapper.writeValueAsString(error);
      } catch (Exception ignored) {
        return line;
      }
    }
  }

  /*
   * Uploads files whose size or modification time differs on the IBM i; removes deleted ones there.
   * Many files go as one tar (one upload and one command instead of a few round trips per file).
   */
  int sync(Set<String> localFiles) throws Exception {
    return sync(localFiles, false);
  }

  /*
   * mirror (a full sync): files in the IBM i copy that the project no longer has (renamed, moved, deleted)
   * are removed too, so they cannot become a second target. Only in MC's own folder (<home>/mc/...),
   * never in a --push folder the user chose; MC's .mc/ working files stay. While the first sync is still to come
   * (--no-initial-sync, open_project sync: false) any sync is that whole one.
   */
  int sync(Set<String> localFiles, boolean mirror) throws Exception {
    boolean whole = mirror || syncPending;
    int uploaded = upload(syncPending ? projectFiles(project) : localFiles, whole);
    if (whole) syncPending = false;
    return uploaded;
  }

  /* Top-level folders of the IBM i copy that are MC's own working files there, never synced (nor walked: on a slow link
     each folder is a round trip) */
  static final Set<String> NOT_SYNCED = Collections.singleton(".mc");
  /* Tools that bring a file to this PC: SFTP here, on the open connection */
  static final Set<String> DOWNLOADS = new HashSet<String>(Arrays.asList("download_file", "download_object"));

  /* What a sync would change on the IBM i, worked out before anything is written there */
  static final class SyncPlan {
    final Map<String, File> upload = new LinkedHashMap<String, File>();  // relative path -> the local file
    final List<String> remove = new ArrayList<String>();   // deleted here (a since list) or, mirroring, not in the project
    final List<String> notOurs = new ArrayList<String>();  // --push: there now, replaced or removed, never uploaded from here
  }

  private SyncPlan plan(Set<String> localFiles, boolean mirror, Map<String, long[]> remoteFiles, SyncManifest manifest)
      throws Exception {
    SyncPlan plan = new SyncPlan();
    Set<String> localRel = new java.util.HashSet<String>();
    for (String path : localFiles) {
      File local = new File(path);
      String rel = relative(local);
      if (rel == null || NOT_SYNCED.contains(rel.split("/")[0])) continue;  // outside the project, or MC's own folder
      localRel.add(rel);
      long[] attrs = remoteFiles.get(rel);
      if (!local.isFile()) {
        if (attrs != null) plan.remove.add(rel);
        else manifest.remove(rel);
        continue;
      }
      if (attrs != null && unchanged(manifest, rel, local, attrs, parser.getPush() == null)) continue;
      plan.upload.put(rel, local);
    }
    if (mirror && parser.getPush() == null) {
      for (String rel : remoteFiles.keySet()) {
        if (!localRel.contains(rel) && !rel.startsWith(".mc/") && !rel.equals(".mc-sync.tar")) plan.remove.add(rel);
      }
    }
    /* MC's own copy (its marker names this project) holds only what this project put there */
    if (parser.getPush() != null) {
      for (String rel : plan.upload.keySet()) if (remoteFiles.containsKey(rel) && manifest.get(rel) == null) plan.notOurs.add(rel);
      for (String rel : plan.remove) if (manifest.get(rel) == null) plan.notOurs.add(rel);
    }
    return plan;
  }

  /* status while the first sync is still to come: what it would do, nothing written */
  private JsonNode syncPreview() {
    ObjectNode preview = mapper.createObjectNode();
    preview.put("pending", true);
    try {
      SyncPlan plan = plan(withoutSecrets(projectFiles(project)), true, ssh.listTree(remoteDir, NOT_SYNCED), SyncManifest.load(project, host + ":" + remoteDir));
      preview.put("wouldUpload", plan.upload.size());
      preview.put("wouldRemove", plan.remove.size());
      plan.notOurs.forEach(preview.putArray("notOurs")::add);
    } catch (Exception e) {
      preview.put("error", "could not compare with " + remoteDir + ": " + e.getMessage());
    }
    preview.put("note", "Only the spec files are on the IBM i yet: the first call that reads the sources (plan, build, "
        + "impact, call_program, ...) uploads the rest. sql, find_object, inventory, run_command and status run before it.");
    return preview;
  }

  /* --no-initial-sync / sync: false: the spec files only (plus any uploaded spec file deleted locally) */
  private Set<String> specFiles() {
    Set<String> files = new LinkedHashSet<String>();
    File[] top = project.listFiles();
    if (top != null) {
      for (File f : top) {
        if (f.isFile() && isSpecFile(f.getName())) files.add(f.getPath());
      }
    }
    if (parser.getSpecName() != null) files.add(new File(project, parser.getSpecName()).getPath());
    for (String rel : SyncManifest.load(project, host + ":" + remoteDir).names()) {
      if (isSpecFile(rel)) files.add(new File(project, rel).getPath());
    }
    return files;
  }

  private boolean isSpecFile(String rel) {
    if (rel.equals(parser.getSpecName())) return true;
    return !rel.contains("/") && (rel.equals("Rules.mk") || rel.endsWith(".yaml") || rel.endsWith(".yml"));
  }

  private int upload(Set<String> localFiles, boolean mirror) throws Exception {
    localFiles = withoutSecrets(localFiles);
    logger.info("Comparing {} local files with the copy on the IBM i", localFiles.size());
    Map<String, long[]> remoteFiles = ssh.listTree(remoteDir, NOT_SYNCED);  // a round trip per folder: MC's .mc/ not walked
    SyncManifest manifest = SyncManifest.load(project, host + ":" + remoteDir);
    SyncPlan plan = plan(localFiles, mirror, remoteFiles, manifest);
    if (parser.isNoOverwrite() && !plan.notOurs.isEmpty()) {
      throw new IllegalStateException("--no-overwrite: the sync would replace or delete " + plan.notOurs.size() + " file(s) in "
          + remoteDir + " that this project did not upload (" + String.join(", ", plan.notOurs.subList(0,
          Math.min(10, plan.notOurs.size()))) + (plan.notOurs.size() > 10 ? ", ..." : "") + "). Nothing was synced.");
    }
    Map<String, File> changed = plan.upload;
    for (String rel : plan.remove) manifest.remove(rel);
    if (!plan.remove.isEmpty()) {
      logger.info("Removing {} files from the IBM i copy that the project no longer has: {}", plan.remove.size(),
          plan.remove.size() <= 10 ? String.join(", ", plan.remove) : String.join(", ", plan.remove.subList(0, 10)) + ", ...");
      for (int i = 0; i < plan.remove.size(); i += 50) {
        StringBuilder rm = new StringBuilder("rm -f");
        for (String rel : plan.remove.subList(i, Math.min(plan.remove.size(), i + 50))) rm.append(' ').append(SshTarget.quote(remoteDir + "/" + rel));
        ssh.exec(rm.toString());
      }
    }

    List<String> uploaded = new ArrayList<String>();
    long bytes = 0;
    for (File file : changed.values()) bytes += file.length();
    if (!changed.isEmpty()) {
      logger.info("{} changed files ({}) to upload {}", changed.size(), SshTarget.mb(bytes),
          changed.size() >= TAR_FROM ? "as one tar" : "one by one");
    }
    if (changed.size() >= TAR_FROM) {
      boolean own = parser.getPush() == null;
      TarWriter tar = new TarWriter(own ? 0600 : 0644);  // MC's own copy is private to the SSH user
      for (Map.Entry<String, File> file : changed.entrySet()) tar.add(file.getKey(), file.getValue());
      String archive = remoteDir + "/.mc-sync.tar";
      java.io.InputStream archiveStream = tar.finishStream();
      ssh.upload(archiveStream, tar.size(), archive);
      logger.info("Unpacking the tar on the IBM i");
      ssh.exec("cd " + SshTarget.quote(remoteDir) + " && " + (own ? "umask 077 && " : "") + env("MC_REMOTE_TAR", "/QOpenSys/usr/bin/tar")
          + " -xf .mc-sync.tar; status=$?; rm -f .mc-sync.tar; exit $status");
    } else {
      for (Map.Entry<String, File> file : changed.entrySet()) ssh.upload(file.getValue(), remoteDir + "/" + file.getKey());
    }
    for (String rel : changed.keySet()) uploaded.add(remoteDir + "/" + rel);
    if (!uploaded.isEmpty()) {
      /* Only text is UTF-8: a binary file tagged 1208 would be converted when read */
      List<String> text = new ArrayList<String>();
      for (Map.Entry<String, File> file : changed.entrySet()) {
        if (isText(file.getValue())) text.add(remoteDir + "/" + file.getKey());
      }
      if (!text.isEmpty()) {
        logger.info("Tagging {} uploaded text files as UTF-8 (CCSID 1208)", text.size());
        ssh.setUtf8(text);
      }
      if (parser.getPush() == null && changed.size() < TAR_FROM) ssh.restrict(uploaded);  // the tar already set 600
      for (Map.Entry<String, File> file : changed.entrySet()) {
        File local = file.getValue();
        /* over 1 MB without its hash, but recorded: this project uploaded it (--no-overwrite) */
        manifest.put(file.getKey(), local.length(), local.lastModified() / 1000,
            local.length() <= SyncManifest.HASH_UP_TO ? sha256(local) : null);
      }
    }
    manifest.save();
    return uploaded.size();
  }

  /*
   * Same size and time on the IBM i, and the same SHA-256 when the last sync recorded one (an edit of the same size
   * within the same second looks identical otherwise). When the IBM i did not keep the time but this file is exactly
   * what the last sync uploaded, it is unchanged too. Files over 1 MB are compared by size and time only.
   */
  private static boolean unchanged(SyncManifest manifest, String rel, File local, long[] remote, boolean adopt) throws Exception {
    long size = local.length();
    long mtime = local.lastModified() / 1000;
    if (remote[0] != size) return false;
    String sha = size <= SyncManifest.HASH_UP_TO ? sha256(local) : null;
    com.fasterxml.jackson.databind.JsonNode known = manifest.get(rel);
    boolean sameAsUploaded = known != null && sha != null && known.path("size").asLong(-1) == size
        && sha.equals(known.path("sha256").asText());
    if (remote[1] == mtime) {
      if (known != null && sha != null && !sameAsUploaded) return false;  // same size and time, other content
      /* recorded as this project's only in MC's own copy: in a --push folder it may be someone else's (--no-overwrite) */
      if (known == null && sha != null && adopt) manifest.put(rel, size, mtime, sha);
      return true;
    }
    return sameAsUploaded && known.path("mtime").asLong(-1) == mtime;
  }

  /* Secrets never go to the IBM i copy, tracked by git or not */
  private Set<String> withoutSecrets(Set<String> files) throws Exception {
    String keyCanonical = sshKey != null && sshKey.present() ? new File(sshKey.path).getCanonicalPath() : null;
    Set<String> kept = new LinkedHashSet<String>();
    List<String> secrets = new ArrayList<String>();
    for (String path : files) {
      String rel = relative(new File(path));
      if ((rel != null && isSecret(rel)) || (keyCanonical != null && new File(path).getCanonicalPath().equals(keyCanonical))) {
        secrets.add(rel != null ? rel : path);
      } else {
        kept.add(path);
      }
    }
    if (!secrets.isEmpty()) {
      logger.warn("Not uploading {} files that look like secrets or MC's own working files: {}", secrets.size(),
          secrets.size() <= 10 ? String.join(", ", secrets) : String.join(", ", secrets.subList(0, 10)) + ", ...");
    }
    return kept;
  }

  private static final String[] SECRET_EXTENSIONS = { ".pem", ".key", ".p12", ".pfx", ".jks", ".keystore", ".ppk" };
  private static final Pattern SHA256_HEX = Pattern.compile("\\b([0-9a-fA-F]{64})\\b");
  private static final Pattern JAVA_VERSION = Pattern.compile("version \"(\\d+)(?:\\.(\\d+))?");
  private static final java.security.SecureRandom SECURE_RANDOM = new java.security.SecureRandom();

  /* .env and .env.*, SSH keys, certificates, credentials files, and the .mc / .ssh / .gnupg folders */
  static boolean isSecret(String rel) {
    String[] parts = rel.replace('\\', '/').split("/");
    for (int i = 0; i < parts.length - 1; i++) {
      if (parts[i].equals(".mc") || parts[i].equals(".ssh") || parts[i].equals(".gnupg")) return true;
    }
    String name = parts[parts.length - 1].toLowerCase(java.util.Locale.ROOT);
    if (name.equals(".env") || name.startsWith(".env.") || name.equals(".netrc") || name.equals("known_hosts")
        || name.startsWith("id_rsa") || name.startsWith("id_dsa") || name.startsWith("id_ecdsa")
        || name.startsWith("id_ed25519") || name.startsWith("mc_ibmi_")) return true;
    for (String extension : SECRET_EXTENSIONS) {
      if (name.endsWith(extension)) return true;
    }
    return false;
  }

  /* No NUL byte in the first 8 KB: a source or text file, not a binary */
  static boolean isText(File file) {
    try (InputStream in = new FileInputStream(file)) {
      byte[] head = new byte[8192];
      int read = in.read(head);
      for (int i = 0; i < read; i++) if (head[i] == 0) return false;
      return true;
    } catch (java.io.IOException e) {
      return true;
    }
  }

  /* The jar running here, uploaded once per version (named by its hash) and checked there by SHA-256 */
  /* The jars this MC server uploaded, as user@host:port and path (a start-up touches a jar it finds, so its time does not tell) */
  static final Set<String> UPLOADED_JARS = ConcurrentHashMap.newKeySet();
  static final Instant STARTED = Instant.now();
  private static final DateTimeFormatter LOCAL_TIME = DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm:ss").withZone(ZoneId.systemDefault());

  /* Whether this server uploaded the jar on that IBM i (where: SshTarget.where), in words */
  static String jarOrigin(String where, String jar) {
    return UPLOADED_JARS.contains(where + " " + jar) ? "uploaded by this MC server" : "not uploaded by this MC server (there "
        + "when it started at " + LOCAL_TIME.format(STARTED) + ", or put there by another one since)";
  }

  static String ensureRemoteJar(SshTarget ssh, String home) throws Exception {
    File local = new File(VscodeSetup.jarPath());
    if (!local.isFile()) throw new IllegalStateException("Run MasterCompiler from its jar to use --ssh");
    String hash = sha256(local);
    String remote = home + "/mc/.mc/MasterCompiler-" + hash.substring(0, 12) + ".jar";
    com.jcraft.jsch.SftpATTRS there = ssh.stat(remote);
    if (there != null && there.getSize() == local.length()) {
      String actual = remoteSha256(ssh, remote);  // null: the IBM i has no checksum tool, the size has to do
      if (actual == null || actual.equals(hash)) {
        logger.info("MasterCompiler {} already on the IBM i: {}", MasterCompiler.version(), remote);
        ssh.claim(remote);  // in use from now: another version's start-up does not prune it (PRUNED)
        checkRemoteJava(ssh);
        return remote;
      }
      logger.warn("The MasterCompiler jar on the IBM i has the right size but another content (SHA-256 differs): "
          + "uploading it again");
    } else if (there != null) {
      logger.warn("The MasterCompiler jar on the IBM i is broken ({} of {} bytes, an earlier upload was cut): "
          + "uploading it again", there.getSize(), local.length());
    } else {
      logger.warn("First start of this MasterCompiler version: uploading it ({}) to {}", SshTarget.mb(local.length()), remote);
    }
    ssh.upload(local, remote);
    UPLOADED_JARS.add(ssh.where() + " " + remote);
    String actual = remoteSha256(ssh, remote);
    if (actual != null && !actual.equals(hash)) {
      throw new IllegalStateException("The MasterCompiler jar arrived damaged on the IBM i (SHA-256 " + actual
          + " instead of " + hash + "): start again to upload it once more");
    }
    ssh.claim(remote);  // the upload kept the local file's time: now it says this jar is in use
    prune(ssh, remote);
    checkRemoteJava(ssh);
    return remote;
  }

  /* Beside the jar in use, start-up removes from its folder: name -> when (path, {size, mtime}, ps's lines or null) */
  interface PruneWhen {
    boolean test(String path, long[] attrs, String processes);
  }

  /* One rule: when a file goes, and the command that removes it (%s: the quoted path) */
  static final class Prune {
    final PruneWhen when;
    final String remove;

    Prune(PruneWhen when, String remove) {
      this.when = when;
      this.remove = remove;
    }
  }

  static final long STALE_PART_SECONDS = 3600;   // a .part this old is a cut upload; a running upload's is younger
  static final long UNUSED_JAR_SECONDS = 86400;  // a jar is touched when a start-up takes it (claim): one not taken for a day
  static final Pattern JAR = Pattern.compile("MasterCompiler-[0-9a-f]+\\.jar");
  static final Map<Pattern, Prune> PRUNED = new LinkedHashMap<Pattern, Prune>();
  static {
    /* the age is checked again by find as it removes: a claim since the listing keeps the jar */
    PRUNED.put(JAR, new Prune(
        (path, attrs, processes) -> age(attrs) > UNUSED_JAR_SECONDS && use(processes, path) == Use.FREE,
        "find %s -mtime +0 -exec rm -f {} \\;"));
    PRUNED.put(Pattern.compile(".+\\.part"), new Prune((path, attrs, processes) -> age(attrs) > STALE_PART_SECONDS, "rm -f %s"));
  }

  static long age(long[] attrs) {
    return System.currentTimeMillis() / 1000 - attrs[1];
  }

  /* Other versions' jars no MC uses, and pieces of cut uploads: ps is listed once, and only when something may go */
  static void prune(SshTarget ssh, String inUse) throws Exception {
    String dir = inUse.substring(0, inUse.lastIndexOf('/'));
    Map<String, long[]> files = ssh.listTree(dir);
    Map<String, Prune> candidates = new LinkedHashMap<String, Prune>();
    for (Map.Entry<String, long[]> file : files.entrySet()) {
      String path = dir + "/" + file.getKey();
      if (path.equals(inUse)) continue;
      for (Map.Entry<Pattern, Prune> rule : PRUNED.entrySet()) {
        if (rule.getKey().matcher(file.getKey()).matches()) candidates.put(file.getKey(), rule.getValue());
      }
    }
    if (candidates.isEmpty()) return;
    String processes = processes(ssh);
    for (Map.Entry<String, Prune> file : candidates.entrySet()) {
      String path = dir + "/" + file.getKey();
      Prune rule = file.getValue();
      if (rule.when.test(path, files.get(file.getKey()), processes)) ssh.execQuiet(String.format(rule.remove, SshTarget.quote(path)));
    }
  }

  /* SHA-256 of a file on the IBM i (sha256sum, else PASE's csum); null when neither can run */
  static String remoteSha256(SshTarget ssh, String path) {
    String q = SshTarget.quote(path);
    String out = ssh.execQuiet("sha256sum " + q + " || /QOpenSys/pkgs/bin/sha256sum " + q
        + " || /QOpenSys/usr/bin/csum -h SHA256 " + q);
    java.util.regex.Matcher found = out == null ? null : SHA256_HEX.matcher(out);
    return found != null && found.find() ? found.group(1).toLowerCase(java.util.Locale.ROOT) : null;
  }

  /* Tries of java -version: a first start on a busy IBM i can fail once (a slow JVM, a channel refused) */
  static final int JAVA_TRIES = 3;
  static final long JAVA_RETRY_MILLIS = 2000;

  /* MC is compiled for Java 8: say clearly when java is missing or older on the IBM i; returns its version line */
  static String checkRemoteJava(SshTarget ssh) {
    String javaCommand = env("MC_REMOTE_JAVA", REMOTE_JAVA);
    String out = null;
    java.util.regex.Matcher found = null;
    for (int attempt = 1; attempt <= JAVA_TRIES; attempt++) {
      out = ssh.execQuiet(javaCommand + " -version");
      found = out == null ? null : JAVA_VERSION.matcher(out);
      if (found != null && found.find()) break;
      found = null;
      if (attempt < JAVA_TRIES) {
        logger.info("{} -version did not answer on the IBM i (try {} of {}): trying again", javaCommand, attempt, JAVA_TRIES);
        try {
          Thread.sleep(JAVA_RETRY_MILLIS);
        } catch (InterruptedException e) {
          Thread.currentThread().interrupt();
          break;
        }
      }
    }
    if (found == null) {
      throw new IllegalStateException("Java does not run on the IBM i at " + javaCommand + " (" + JAVA_TRIES + " tries; MC_REMOTE_JAVA changes the path). "
          + "Install an OpenJDK 8 or newer for PASE (or IBM Java, 5733-SC1) and start again.");
    }
    int first = Integer.parseInt(found.group(1));
    int major = first == 1 && found.group(2) != null ? Integer.parseInt(found.group(2)) : first;
    if (major < 8) {
      throw new IllegalStateException("Java " + major + " on the IBM i (" + javaCommand + ") is too old: MasterCompiler needs Java 8 "
          + "or newer. Install a newer OpenJDK for PASE or point MC_REMOTE_JAVA at it.");
    }
    return out.trim().split("\n")[0];
  }

  /* umask 077 (the owner only) in MC's own folder, the folder, and the java call without arguments */
  private String startCommand(String jar) {
    return startCommand(jar, "", "");
  }

  private String startCommand(String jar, String beforeJava, String javaOptions) {
    /* mkdir -p: an empty repository (import_source fills it) uploads nothing, so the folder may not exist yet */
    return (parser.getPush() == null ? "umask 077 && " : "") + "mkdir -p " + SshTarget.quote(remoteDir)
        + " && cd " + SshTarget.quote(remoteDir)
        + " && " + beforeJava + env("MC_REMOTE_JAVA", REMOTE_JAVA) + javaOptions + " -jar " + SshTarget.quote(jar);
  }

  private String remoteCommand(String jar, Code4iConfig code4i) {
    /* exec: java keeps the shell's pid, written where a later session finds it (stopEarlier) */
    String pids = SshTarget.quote(remoteHome + "/mc/.mc");
    StringBuilder command = new StringBuilder(startCommand(jar, "(umask 077 && mkdir -p " + pids + ") && echo $$ > "
        + SshTarget.quote(pidPath()) + " && exec ", " -Dmc.session=" + token + " -Dmc.opens=" + SshTarget.quote(opensPath())
        + " -D" + McpServer.OWN_FOLDER + "=" + SshTarget.quote(remoteHome + "/mc")
        + (SignOnBudget.limited() ? " -D" + SignOnBudget.FROM_PC + "=true" : "")))
        .append(" --mcp --project ").append(SshTarget.quote(remoteDir));
    /* the same spec as on the PC: --spec names a file inside the uploaded copy */
    if (parser.getSpecName() != null) command.append(" --spec ").append(SshTarget.quote(parser.getSpecName()));
    /* The spec may name this PC's project folder (a scanned CHGCURDIR): MC there points it at the uploaded copy */
    command.append(" --local-project ").append(SshTarget.quote(project.getPath()));
    List<String> libraries = libraryArgs(code4i, true);
    for (int i = 0; i < libraries.size(); i++) command.append(' ').append(i % 2 == 0 ? libraries.get(i) : SshTarget.quote(libraries.get(i)));
    if (parser.isVerbose()) command.append(" -v");
    if (parser.isSingleConnection()) command.append(" --single-connection");
    if (parser.isNoOverwrite()) command.append(" --no-overwrite");  // build's noOverwrite default there
    /* --protected-libs or MC_PROTECTED_LIBS here: MC there gets the list (this PC's environment does not reach it) */
    if (!parser.getProtectedLibs().isEmpty()) command.append(" --protected-libs ").append(SshTarget.quote(String.join(",", parser.getProtectedLibs())));
    return command.toString();
  }

  /* --libl / --curlib pairs: as typed (when typed is true), else the Code for IBM i connection's */
  private List<String> libraryArgs(Code4iConfig code4i, boolean typed) {
    List<String> out = new ArrayList<String>();
    String libl = typed && parser.getLibl() != null ? parser.getLibl()
        : parser.getLibl() == null && code4i != null && !code4i.libraryList.isEmpty() ? String.join(" ", code4i.libraryList) : null;
    String curlib = typed && parser.getCurlib() != null ? parser.getCurlib()
        : parser.getCurlib() == null && code4i != null ? code4i.currentLibrary : null;
    if (libl != null) { out.add("--libl"); out.add(libl); }
    if (curlib != null) { out.add("--curlib"); out.add(curlib); }
    return out;
  }

  /*
   * Every file git knows in the project (tracked and not ignored), else every file under it. A project
   * that sits ignored or untracked inside an enclosing repository has no files in git's list: the list
   * is the whole repository's, so walking the project is the only way to upload what it actually has.
   */
  static Set<String> projectFiles(File project) {
    try {
      Set<String> known = GitChanges.allFiles(project.getPath());
      if (containsProjectFile(project, known)) return known;
      logger.info("Git has no files in {}: uploading every file under it", project);
    } catch (Exception notGit) {
      logger.info("{} is not in a git repository: uploading every file under it", project);
    }
    Set<String> files = new LinkedHashSet<String>();
    collect(project, files);
    return files;
  }

  private static boolean containsProjectFile(File project, Set<String> files) throws Exception {
    String root = project.getCanonicalPath() + File.separator;
    for (String path : files) {
      File file = new File(path);
      if (file.isFile() && file.getCanonicalPath().startsWith(root)) return true;
    }
    return false;
  }

  private static void collect(File dir, Set<String> out) {
    File[] kids = dir.listFiles();
    if (kids == null) return;
    for (File kid : kids) {
      if (kid.getName().startsWith(".") || kid.getName().equals("target") || kid.getName().equals("node_modules")) continue;
      if (kid.isDirectory()) collect(kid, out);
      else out.add(kid.getAbsolutePath());
    }
  }

  private File cachedProjectRef;
  private String cachedProjectRoot;

  /* Path relative to the project with "/" separators, or null when outside it */
  String relative(File file) throws Exception {
    File p = project;
    String root;
    if (p == cachedProjectRef && cachedProjectRoot != null) {
      root = cachedProjectRoot;
    } else {
      root = p.getCanonicalPath() + File.separator;
      cachedProjectRef = p;
      cachedProjectRoot = root;
    }
    String path = file.getCanonicalPath();
    return path.startsWith(root) ? path.substring(root.length()).replace(File.separatorChar, '/') : null;
  }

  private List<String> relativeToProject(Set<String> absolute) throws Exception {
    List<String> rel = new ArrayList<String>();
    for (String path : absolute) {
      String r = relative(new File(path));
      if (r != null) rel.add(r);
    }
    return rel;
  }

  private Set<String> absolute(List<String> files) {
    Set<String> abs = new LinkedHashSet<String>();
    for (String file : files) {
      File f = new File(file);
      abs.add((f.isAbsolute() ? f : new File(project, file)).getAbsolutePath());
    }
    return abs;
  }

  private void send(String line) {
    channel.write(line);
  }

  private void sendResult(JsonNode id, JsonNode result) {
    ObjectNode response = mapper.createObjectNode();
    response.put("jsonrpc", "2.0");
    response.set("id", id);
    response.set("result", result);
    channel.write(response);
  }

  private void sendToolError(String requestLine, String message) {
    try {
      JsonNode id = mapper.readTree(requestLine).get("id");
      ObjectNode response = mapper.createObjectNode();
      response.put("jsonrpc", "2.0");
      response.set("id", id);
      ObjectNode result = response.putObject("result");
      result.putArray("content").addObject().put("type", "text").put("text", message);
      result.put("isError", true);
      channel.write(response);
    } catch (Exception e) {
      logger.error("Could not answer the tool call", e);
    }
  }

  private static String sha256(File file) throws Exception {
    return Utilities.sha256Hex(file);
  }

  private static String randomHex(int bytes) {
    byte[] random = new byte[bytes];
    SECURE_RANDOM.nextBytes(random);
    return Utilities.hexLower(random);
  }

  private static String sha256(byte[] data) throws Exception {
    return Utilities.sha256Hex(data);
  }

  private static String required(String name) {
    String value = System.getenv(name);
    if (value == null || value.isEmpty()) {
      try {
        value = io.github.theprez.dotenv_ibmi.IBMiDotEnv.getDotEnv().get(name);  // the .env of the folder MC runs in
      } catch (Exception noDotEnv) { /* the message below */ }
    }
    if (value == null || value.isEmpty()) {
      throw new IllegalArgumentException(name + " is not set: use --code4i or set IBMI_HOSTNAME and IBMI_USERNAME");
    }
    return value;
  }

  static String env(String name, String fallback) {
    String value = System.getenv(name);
    return value == null || value.isEmpty() ? fallback : value;
  }

  private static String trimSlash(String dir) {
    return dir.length() > 1 && dir.endsWith("/") ? dir.substring(0, dir.length() - 1) : dir;
  }
}
