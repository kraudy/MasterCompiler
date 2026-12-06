package com.github.kraudy.compiler;

import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.FileOutputStream;
import java.io.OutputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.StandardCopyOption;
import java.util.ArrayList;
import java.util.Collections;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.Vector;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import com.jcraft.jsch.ChannelExec;
import com.jcraft.jsch.ChannelSftp;
import com.jcraft.jsch.JSch;
import com.jcraft.jsch.JSchException;
import com.jcraft.jsch.KeyPair;
import com.jcraft.jsch.Session;
import com.jcraft.jsch.SftpATTRS;
import com.jcraft.jsch.SftpException;
import com.jcraft.jsch.UIKeyboardInteractive;
import com.jcraft.jsch.UserInfo;

/*
 * --ssh: the IBM i over SSH, the way Code for IBM i reaches it (port 22 instead of the host servers).
 * Authentication: the connection's private key, else ~/.ssh/id_ed25519 / id_ecdsa / id_rsa, else IBMI_PASSWORD.
 * Host keys follow OpenSSH's accept-new: an unknown host is trusted and recorded in ~/.ssh/known_hosts,
 * a changed key is refused. --strict-host-key (or IBMI_SSH_KNOWN_HOSTS, a known_hosts file of your own) refuses an
 * unknown one too and says its fingerprint, for CI.
 */
/* The SFTP methods are synchronized: the proxy's call thread syncs while its response thread downloads */
public final class SshTarget implements AutoCloseable {
  private static final Logger logger = LoggerFactory.getLogger(SshTarget.class);

  private final Session session;
  private final boolean passwordUsed;
  private ChannelSftp sftp;
  private final Set<String> knownDirs = new HashSet<String>();  // created or seen: no need to check again
  private volatile boolean privateDirs;  // folders MC creates are 700: MC's own copy, not a --push folder the user chose

  private SshTarget(Session session, boolean passwordUsed) {
    this.session = session;
    this.passwordUsed = passwordUsed;
  }

  /* True when this SSH session actually authenticated by sending a password (not publickey) */
  boolean usedPassword() {
    return passwordUsed;
  }

  /* One-time setup hint when SSH signed on with a password instead of an SSH key */
  static String passwordRecommendation(String host, int port, String user) {
    return "SSH signed on with a password. For CI and unattended runs, prefer a dedicated SSH key:\n"
        + "  Quick setup: java -jar MasterCompiler.jar --setup-ssh-key   (add --ssh-key <path> for a dedicated CI key)\n"
        + "  Or manually:\n"
        + "  1. Create a key: ssh-keygen -t ed25519 -f ~/.ssh/ibmi_ed25519   (on Java 8-14 use -t ecdsa or -t rsa; Ed25519 needs Java 15+)\n"
        + "  2. Append ~/.ssh/ibmi_ed25519.pub to ~/.ssh/authorized_keys on the IBM i (ASCII/UTF-8, LF)\n"
        + "  3. Permissions on the IBM i (StrictModes): home not group/world-writable (e.g. 755), ~/.ssh 700, ~/.ssh/authorized_keys 600\n"
        + "  4. Pass --ssh-key ~/.ssh/ibmi_ed25519 or set IBMI_SSH_KEY=~/.ssh/ibmi_ed25519 (in GitHub Actions, write the secret to $RUNNER_TEMP/ibmi_key with chmod 600; use a dedicated key for CI).";
  }

  /* Log the SSH key tip once per password-authenticated connection */
  void warnIfPassword() {
    if (passwordUsed) logger.warn(passwordRecommendation(session.getHost(), session.getPort(), session.getUserName()));
  }

  /* The SSH key and where it came from: --ssh-key, IBMI_SSH_KEY (both publickey-only), else Code for IBM i's key */
  static final class Key {
    static final Key NONE = new Key(null, null, false);

    final String path;
    final String origin;
    final boolean explicit;  // --ssh-key or IBMI_SSH_KEY: publickey-only, never falls back to password

    Key(String path, String origin, boolean explicit) {
      this.path = path;
      this.origin = origin;
      this.explicit = explicit;
    }

    static Key of(ArgParser parser, Code4iConfig code4i) {
      return of(parser != null ? parser.getSshKey() : null, System.getenv("IBMI_SSH_KEY"), code4i);
    }

    static Key of(String cliKey, String envKey, Code4iConfig code4i) {
      if (cliKey != null && !cliKey.trim().isEmpty()) return new Key(cliKey.trim(), "--ssh-key", true);
      if (envKey != null && !envKey.trim().isEmpty()) return new Key(envKey.trim(), "IBMI_SSH_KEY", true);
      if (code4i != null && code4i.privateKeyPath != null && !code4i.privateKeyPath.trim().isEmpty()) {
        return new Key(code4i.privateKeyPath.trim(), "Code for IBM i connection '" + code4i.name + "'", false);
      }
      return NONE;
    }

    boolean present() {
      return path != null && !path.isEmpty();
    }

    /* Validate an explicit key locally before connecting: missing, unreadable, encrypted, or unsupported on this Java */
    void validateExplicit() {
      if (!explicit) return;
      File file = new File(path);
      if (!file.isFile() || !file.canRead()) {
        throw new IllegalArgumentException("SSH key from " + origin + " does not exist or cannot be read: " + path);
      }
      KeyPair pair = null;
      try {
        JSch jsch = new JSch();
        pair = KeyPair.load(jsch, file.getPath());
        if (pair.isEncrypted()) {
          throw new IllegalArgumentException("SSH key from " + origin + " is encrypted with a passphrase (" + path
              + "): MasterCompiler does not yet support passphrase-protected keys. Use a dedicated unencrypted key for CI/MC.");
        }
        jsch.addIdentity(file.getPath());
      } catch (IllegalArgumentException e) {
        throw e;
      } catch (Exception e) {
        String msg = String.valueOf(e.getMessage());
        if (msg.toLowerCase(Locale.ROOT).contains("ed25519") || msg.toLowerCase(Locale.ROOT).contains("eddsa")
            || e.getCause() instanceof java.security.NoSuchAlgorithmException) {
          throw new IllegalArgumentException("SSH key from " + origin + " (" + path + ") cannot be loaded on Java "
              + System.getProperty("java.version") + " (Ed25519 requires Java 15+; use Java 17/21 or an ECDSA/RSA key): " + msg, e);
        }
        throw new IllegalArgumentException("SSH key from " + origin + " is not usable (" + path + "): " + msg, e);
      } finally {
        if (pair != null) pair.dispose();
      }
    }
  }

  /* user@host:port: which IBM i and profile this connection is */
  String where() {
    return session.getUserName() + "@" + session.getHost() + ":" + session.getPort();
  }

  /* The SSH port and where it came from: --ssh-port, the Code for IBM i connection's, IBMI_SSH_PORT, else 22 */
  static final class Port {
    final int number;
    final String origin;

    private Port(int number, String origin) {
      this.number = number;
      this.origin = origin;
    }

    static Port of(ArgParser parser, Code4iConfig code4i) {
      if (parser.getSshPort() != 0) return new Port(parser.getSshPort(), "--ssh-port");
      if (code4i != null && code4i.portSet) return new Port(code4i.port, "Code for IBM i connection '" + code4i.name + "'");
      String env = System.getenv("IBMI_SSH_PORT");
      if (env != null && !env.trim().isEmpty()) {
        try {
          int number = Integer.parseInt(env.trim());
          if (number >= 1 && number <= 65535) return new Port(number, "IBMI_SSH_PORT");
        } catch (NumberFormatException ignored) { /* the error below */ }
        throw new IllegalArgumentException("IBMI_SSH_PORT is not a port from 1 to 65535: " + env);
      }
      return new Port(22, "default");
    }
  }

  /* --strict-host-key: set once by run(); an IBMI_SSH_KNOWN_HOSTS file also makes it strict */
  static volatile boolean strictHostKey;

  /*
   * A busy sshd drops connections before any sign-on (PUB400: "Exceeded MaxStartups", "connection is closed by foreign
   * host"): tried again a few times, 2, 5 and 10 s apart. No password was sent on such a try, so this costs no
   * attempt against the profile; anything else (a rejected password, a host key) fails at once.
   */
  private static final int[] RETRY_SECONDS = { 2, 5, 10 };

  /*
   * Silence the connection survives: a keep-alive every 15 s, and after MC_SSH_ALIVE_SECONDS (default 60, at least 30)
   * without any answer from the IBM i the connection counts as lost. A host that goes quiet while it compiles can be
   * given longer; a real drop is then noticed that much later.
   */
  static final int ALIVE_INTERVAL_SECONDS = 15;

  static int aliveSeconds() {
    try {
      return Math.max(30, Integer.parseInt(System.getenv().getOrDefault("MC_SSH_ALIVE_SECONDS", "60").trim()));
    } catch (NumberFormatException e) {
      return 60;
    }
  }

  public static SshTarget connect(String host, int port, String user, String password, String privateKeyPath) throws Exception {
    Key key = privateKeyPath != null && !privateKeyPath.trim().isEmpty() ? new Key(privateKeyPath.trim(), "SSH key", false) : Key.NONE;
    return connect(host, port, user, password, key);
  }

  public static SshTarget connect(String host, int port, String user, String password, Key key) throws Exception {
    Key resolved = key != null ? key : Key.NONE;
    resolved.validateExplicit();
    for (int attempt = 0; ; attempt++) {
      try {
        return connectOnce(host, port, user, resolved.explicit ? null : password, resolved);
      } catch (JSchException e) {
        if (!beforeSignOn(e)) throw e;
        if (attempt == RETRY_SECONDS.length) {
          throw new IllegalStateException("SSH to " + host + ":" + port + " failed " + (attempt + 1) + " times: the IBM i "
              + "closed the connection before the sign-on (" + e.getMessage() + "). Its SSH server is busy or limits new "
              + "connections (sshd MaxStartups; common on PUB400): try again in a minute", e);
        }
        logger.warn("SSH to {}:{} closed before the sign-on ({}): trying again in {} s", host, port, e.getMessage(), RETRY_SECONDS[attempt]);
        Thread.sleep(RETRY_SECONDS[attempt] * 1000L);
      }
    }
  }

  /* The server closed or reset the connection during the key exchange: nothing about the user was checked yet */
  static boolean beforeSignOn(JSchException e) {
    String text = String.valueOf(e.getMessage()).toLowerCase(java.util.Locale.ROOT);
    if (text.contains("auth") || text.contains("hostkey") || text.contains("host key")) return false;
    return text.contains("closed by foreign host") || text.contains("connection reset") || text.contains("maxstartups")
        || text.contains("invalid server's version string") || text.contains("end of io stream");
  }

  private static SshTarget connectOnce(String host, int port, String user, String password, Key key) throws Exception {
    JSch jsch = new JSch();
    File sshDir = new File(System.getProperty("user.home"), ".ssh");
    String own = System.getenv("IBMI_SSH_KNOWN_HOSTS");
    boolean strict = strictHostKey || (own != null && !own.isEmpty());
    File knownHosts = own != null && !own.isEmpty() ? new File(own) : new File(sshDir, "known_hosts");
    if (!knownHosts.isFile()) {
      if (strict) throw new IllegalArgumentException("Strict host keys need a known_hosts file with " + host + " in it: "
          + knownHosts + " does not exist (add the host with ssh-keyscan or a first ssh login, and check its fingerprint)");
      sshDir.mkdirs();
      knownHosts.createNewFile();
    }
    jsch.setKnownHosts(knownHosts.getPath());

    /*
     * Explicit key (--ssh-key / IBMI_SSH_KEY): publickey-only, never falls back to password or ~/.ssh keys.
     * Otherwise, one sign-on per try (SignOnGuard): with a password and no key configured for the connection, no key
     * from ~/.ssh is offered; without a password, ~/.ssh keys are tried.
     */
    boolean hasPassword = !key.explicit && password != null && !password.isEmpty();
    boolean configuredKey = key.present() && (key.explicit || new File(key.path).isFile());
    int keys = 0;
    if (key.explicit) {
      jsch.addIdentity(key.path);
      keys = 1;
    } else {
      for (String candidate : configuredKey || !hasPassword ? keyCandidates(sshDir, key.path) : new ArrayList<String>()) {
        try {
          jsch.addIdentity(candidate);
          keys++;
        } catch (Exception e) {
          logger.info("SSH key not usable, skipped: {} ({})", candidate, e.getMessage());
        }
        if (configuredKey) break;  // only the connection's own key
      }
    }
    if (keys == 0 && !hasPassword) {
      throw new IllegalArgumentException("No SSH key found and IBMI_PASSWORD is not set: provide --ssh-key / IBMI_SSH_KEY or a password");
    }

    Session session = jsch.getSession(user, host, port);
    session.setConfig("StrictHostKeyChecking", "ask");
    session.setConfig("FingerprintHash", "SHA256");
    session.setConfig("PreferredAuthentications", key.explicit ? "publickey"
        : keys == 0 ? "password,keyboard-interactive"
        : hasPassword ? "publickey,password,keyboard-interactive" : "publickey");
    AcceptNewHosts userInfo = new AcceptNewHosts(hasPassword ? password : null, strict);
    session.setUserInfo(userInfo);
    /* A link that stops answering (VPN drop, stuck firewall) ends the session after aliveSeconds() instead of hanging */
    session.setServerAliveInterval(ALIVE_INTERVAL_SECONDS * 1000);
    session.setServerAliveCountMax(aliveSeconds() / ALIVE_INTERVAL_SECONDS - 1);
    session.connect(30_000);
    logger.info("SSH connected to {}@{}:{} ({})", user, host, port, userInfo.sent ? "password" : "publickey");
    return new SshTarget(session, userInfo.sent);
  }

  private static List<String> keyCandidates(File sshDir, String explicit) {
    List<String> keys = new ArrayList<String>();
    if (explicit != null && new File(explicit).isFile()) keys.add(explicit);
    for (String name : new String[] { "id_ed25519", "id_ecdsa", "id_rsa" }) {
      File key = new File(sshDir, name);
      if (key.isFile() && !keys.contains(key.getPath())) keys.add(key.getPath());
    }
    return keys;
  }

  /* Run a PASE command, return its stdout; non-zero exit fails with its stderr; a hung command fails too */
  public String exec(String command) throws Exception {
    return exec(command, seconds("MC_REMOTE_TIMEOUT", 600), 30_000);
  }

  /* Run a PASE command with explicit command timeout (seconds) and channel connect timeout (ms) */
  public String exec(String command, int timeoutSeconds, int connectMs) throws Exception {
    ChannelExec channel = (ChannelExec) session.openChannel("exec");
    channel.setCommand(command);
    ByteArrayOutputStream out = new ByteArrayOutputStream();
    ByteArrayOutputStream err = new ByteArrayOutputStream();
    channel.setOutputStream(out);
    channel.setErrStream(err);
    channel.connect(connectMs);
    long limit = timeoutSeconds * 1000L;
    long start = System.currentTimeMillis();
    long sleepMs = 5;
    while (!channel.isClosed()) {
      if (System.currentTimeMillis() - start > limit) {
        channel.disconnect();
        throw new IllegalStateException("Remote command did not finish in " + timeoutSeconds + " s: " + command);
      }
      Thread.sleep(sleepMs);
      if (sleepMs < 50) sleepMs = Math.min(50, sleepMs * 2);
    }
    int status = channel.getExitStatus();
    channel.disconnect();
    if (status != 0) {
      throw new IllegalStateException("Remote command failed (" + status + "): " + command + "\n"
          + new String(err.toByteArray(), StandardCharsets.UTF_8).trim());
    }
    return new String(out.toByteArray(), StandardCharsets.UTF_8);
  }

  /* Like exec, merged stderr, and the status instead of an exception: null when it could not even run */
  public String execQuiet(String command) {
    try {
      return exec("(" + command + ") 2>&1");
    } catch (Exception e) {
      return null;
    }
  }

  public void privateDirs(boolean on) {
    privateDirs = on;
  }

  private static final int MAX_BATCH_CMD_BYTES = 16 * 1024;

  private void execBatched(String prefix, List<String> remotePaths) throws Exception {
    if (remotePaths.isEmpty()) return;
    StringBuilder command = new StringBuilder(Math.min(MAX_BATCH_CMD_BYTES, prefix.length() + remotePaths.size() * 48));
    command.append(prefix);
    int inBatch = 0;
    for (String path : remotePaths) {
      String quoted = quote(path);
      if (inBatch > 0 && command.length() + 1 + quoted.length() > MAX_BATCH_CMD_BYTES) {
        exec(command.toString());
        command.setLength(0);
        command.append(prefix);
        inBatch = 0;
      }
      command.append(' ').append(quoted);
      inBatch++;
    }
    if (inBatch > 0) exec(command.toString());
  }

  /* Only the owner reads the copy of the project on the IBM i: files 600 (directories are 700 through umask 077) */
  public void restrict(List<String> remotePaths) throws Exception {
    execBatched("chmod 600", remotePaths);
  }

  /* A file this server uses from now: only the owner reads it, and its time says it is in use (one round trip) */
  public void claim(String remotePath) throws Exception {
    exec("chmod 600 " + quote(remotePath) + " && touch " + quote(remotePath));
  }

  /* A long-running remote process whose stdin/stdout the caller drives (the remote MCP server) */
  public ChannelExec start(String command) throws Exception {
    ChannelExec channel = (ChannelExec) session.openChannel("exec");
    channel.setCommand(command);
    return channel;
  }

  /* Size and modification time of a remote file, or null when it does not exist */
  public synchronized SftpATTRS stat(String remote) throws Exception {
    try {
      return sftp().stat(remote);
    } catch (SftpException e) {
      if (e.id == ChannelSftp.SSH_FX_NO_SUCH_FILE) return null;
      throw e;
    }
  }

  /* Like stat, without following symbolic links */
  public synchronized SftpATTRS lstat(String remote) throws Exception {
    try {
      return sftp().lstat(remote);
    } catch (SftpException e) {
      if (e.id == ChannelSftp.SSH_FX_NO_SUCH_FILE) return null;
      throw e;
    }
  }

  /* Upload, creating parent directories, and keep the local modification time (to skip it next time) */
  public synchronized void upload(File local, String remote) throws Exception {
    watchedPut(new java.io.FileInputStream(local), local.length(), remote, "Upload of " + local.getName());
    sftp().setMtime(remote, (int) (local.lastModified() / 1000));
  }

  public synchronized void upload(byte[] data, String remote) throws Exception {
    watchedPut(new java.io.ByteArrayInputStream(data), data.length, remote,
        "Upload of " + remote.substring(remote.lastIndexOf('/') + 1));
  }

  public synchronized void upload(java.io.InputStream in, long size, String remote) throws Exception {
    watchedPut(in, size, remote, "Upload of " + remote.substring(remote.lastIndexOf('/') + 1));
  }

  /*
   * Every upload: progress in the log (large files), aborted when no byte moves for MC_STALL_SECONDS
   * (default 60), written to <name>.part, checked for its full size, then renamed. A cut or stuck
   * transfer never leaves a truncated file under the real name, and its error says how far it got.
   */
  private void watchedPut(java.io.InputStream in, long size, String remote, String what) throws Exception {
    mkdirs(remote.substring(0, remote.lastIndexOf('/')));
    String part = remote + ".part";
    long stallMs = seconds("MC_STALL_SECONDS", 60) * 1000L;
    Transfer transfer = new Transfer(what, size);
    ChannelSftp channel = sftp();
    java.util.concurrent.ScheduledFuture<?> watch = WATCHDOG.scheduleAtFixedRate(() -> {
      if (System.currentTimeMillis() - transfer.lastMove > stallMs) {
        transfer.stalled = true;
        channel.disconnect();  // makes the blocked put() fail
      }
    }, 2, 2, java.util.concurrent.TimeUnit.SECONDS);
    try {
      channel.put(in, part, transfer, ChannelSftp.OVERWRITE);
    } catch (Exception e) {
      if (transfer.stalled) {
        throw new java.io.IOException(what + " stalled: no data moved for " + stallMs / 1000 + " s after "
            + mb(transfer.done) + " of " + mb(size) + ". The connection to the IBM i is stuck (network, VPN or "
            + "firewall); start the server again. MC_STALL_SECONDS changes the limit.");
      }
      throw new java.io.IOException(what + " failed after " + mb(transfer.done) + " of " + mb(size) + ": " + e.getMessage(), e);
    } finally {
      watch.cancel(false);
      in.close();
    }
    SftpATTRS arrived = sftp().stat(part);
    if (arrived.getSize() != size) {
      try { sftp().rm(part); } catch (SftpException ignored) { /* already gone */ }
      throw new java.io.IOException(what + " is incomplete on the IBM i: " + arrived.getSize() + " of " + size
          + " bytes arrived. Start the server again to retry.");
    }
    /* The old file is set aside until the new one is in place: a failed rename puts it back */
    String old = remote + ".old";
    boolean replacing = stat(remote) != null;
    if (replacing) {
      try {
        sftp().rename(remote, old);
      } catch (SftpException leftOver) {  // an .old from an earlier, cut upload
        sftp().rm(old);
        sftp().rename(remote, old);
      }
    }
    try {
      sftp().rename(part, remote);
    } catch (SftpException e) {
      if (replacing) sftp().rename(old, remote);
      throw e;
    }
    if (replacing) try { sftp().rm(old); } catch (SftpException ignored) { /* the new file is in place */ }
    if (size >= LOG_FROM) logger.info("{}: done, {} in {} s", what, mb(size), (System.currentTimeMillis() - transfer.start) / 1000);
  }

  private static final long LOG_FROM = 1024 * 1024;  // progress lines for files of 1 MB and more
  private static final java.util.concurrent.ScheduledExecutorService WATCHDOG =
      java.util.concurrent.Executors.newSingleThreadScheduledExecutor(r -> {
        Thread t = new Thread(r, "mc-ssh-watchdog");
        t.setDaemon(true);
        return t;
      });

  /* Bytes moved so far; a progress line every 5 s for large files */
  private static final class Transfer implements com.jcraft.jsch.SftpProgressMonitor {
    final String what;
    final long size;
    final long start = System.currentTimeMillis();
    volatile long done;
    volatile long lastMove = start;
    volatile boolean stalled;
    private long lastLog = start;

    Transfer(String what, long size) {
      this.what = what;
      this.size = size;
    }

    @Override public void init(int op, String src, String dest, long max) {
      if (size >= LOG_FROM) logger.info("{}: starting, {}", what, mb(size));
    }

    @Override public boolean count(long bytes) {
      done += bytes;
      long now = System.currentTimeMillis();
      lastMove = now;
      if (size >= LOG_FROM && now - lastLog >= 5000) {
        lastLog = now;
        long kbPerSecond = done / 1024 / Math.max(1, (now - start) / 1000);
        logger.info("{}: {} of {} ({}%, {} KB/s)", what, mb(done), mb(size), done * 100 / Math.max(1, size), kbPerSecond);
      }
      return !stalled;
    }

    @Override public void end() { }
  }

  static String mb(long bytes) {
    return bytes < 1048576 ? (bytes + 1023) / 1024 + " KB"
        : String.format(java.util.Locale.ROOT, "%.1f MB", bytes / 1048576.0);
  }

  private static int seconds(String env, int fallback) {
    try {
      return Integer.parseInt(System.getenv(env).trim());
    } catch (Exception e) {
      return fallback;
    }
  }

  /* The path with symbolic links resolved (the server's realpath); null when it does not exist */
  public synchronized String realPath(String path) throws Exception {
    if (stat(path) == null) return null;  // OpenSSH realpath may succeed when the final component is missing
    try {
      return sftp().realpath(path);
    } catch (SftpException e) {
      if (e.id == ChannelSftp.SSH_FX_NO_SUCH_FILE) return null;
      throw e;
    }
  }

  public synchronized void mkdirs(String dir) throws Exception {
    if (dir.isEmpty() || knownDirs.contains(dir)) return;
    if (stat(dir) == null) {
      mkdirs(dir.substring(0, Math.max(0, dir.lastIndexOf('/'))));
      sftp().mkdir(dir);
      if (privateDirs) {
        try { sftp().chmod(0700, dir); } catch (SftpException ignored) { /* the owner's umask stays */ }
      }
    }
    knownDirs.add(dir);
  }

  /*
   * Download into a temp file beside local with a stall watchdog (MC_STALL_SECONDS), verify size (for IFS stream files),
   * keep mtime, then atomically rename into place so a failed transfer never truncates an existing file. Returns the
   * remote attributes (including permissions).
   */
  public synchronized SftpATTRS download(String remote, File local) throws Exception {
    File parent = local.getAbsoluteFile().getParentFile();
    if (parent != null && !parent.isDirectory() && !parent.mkdirs()) {
      throw new java.io.IOException("Cannot create folder " + parent);
    }
    ChannelSftp channel = sftp();
    SftpATTRS attrs = channel.stat(remote);
    long expectedSize = attrs.getSize();
    long stallMs = seconds("MC_STALL_SECONDS", 60) * 1000L;
    String what = "Download of " + local.getName();
    Transfer transfer = new Transfer(what, expectedSize);
    File partial = DataFetch.partialFile(parent, ".mc-sftp-");
    java.util.concurrent.ScheduledFuture<?> watch = WATCHDOG.scheduleAtFixedRate(() -> {
      if (System.currentTimeMillis() - transfer.lastMove > stallMs) {
        transfer.stalled = true;
        channel.disconnect();
      }
    }, 2, 2, java.util.concurrent.TimeUnit.SECONDS);
    try {
      try (OutputStream out = new FileOutputStream(partial)) {
        channel.get(remote, out, transfer);
      }
      if (expectedSize > 0 && !remote.toUpperCase(Locale.ROOT).startsWith("/QSYS.LIB/") && partial.length() != expectedSize) {
        throw new java.io.IOException(what + " is incomplete: " + partial.length() + " of " + expectedSize + " bytes arrived");
      }
      partial.setLastModified(attrs.getMTime() * 1000L);
      Files.move(partial.toPath(), local.toPath(), StandardCopyOption.REPLACE_EXISTING);
      if (expectedSize >= LOG_FROM) logger.info("{}: done, {} in {} s", what, mb(expectedSize), (System.currentTimeMillis() - transfer.start) / 1000);
      return attrs;
    } catch (Exception e) {
      Files.deleteIfExists(partial.toPath());
      if (transfer.stalled) {
        throw new java.io.IOException(what + " stalled: no data moved for " + stallMs / 1000 + " s after "
            + mb(transfer.done) + " of " + mb(expectedSize) + ". MC_STALL_SECONDS changes the limit.", e);
      }
      if (e instanceof java.io.IOException) throw e;
      throw new java.io.IOException(what + " failed after " + mb(transfer.done) + " of " + mb(expectedSize) + ": " + e.getMessage(), e);
    } finally {
      watch.cancel(false);
    }
  }

  /*
   * Every file under a remote directory as relative path -> {size, mtime}: one listing per directory
   * instead of one round trip per file (that matters at 150+ ms per round trip). Empty when it does not exist.
   */
  public synchronized Map<String, long[]> listTree(String dir) throws Exception {
    return listTree(dir, Collections.<String>emptySet());
  }

  /* notWalked: folders directly under dir left out, with all they hold */
  public synchronized Map<String, long[]> listTree(String dir, Set<String> notWalked) throws Exception {
    Map<String, long[]> files = new HashMap<String, long[]>();
    if (stat(dir) == null) return files;
    listInto(dir, "", files, notWalked);
    return files;
  }

  @SuppressWarnings("unchecked")
  private void listInto(String dir, String prefix, Map<String, long[]> files, Set<String> notWalked) throws Exception {
    knownDirs.add(dir);
    for (ChannelSftp.LsEntry entry : (Vector<ChannelSftp.LsEntry>) sftp().ls(dir)) {
      String name = entry.getFilename();
      if (name.equals(".") || name.equals("..")) continue;
      SftpATTRS attrs = entry.getAttrs();
      if (attrs.isDir() && prefix.isEmpty() && notWalked.contains(name)) continue;
      if (attrs.isDir()) listInto(dir + "/" + name, prefix + name + "/", files, Collections.<String>emptySet());
      else files.put(prefix + name, new long[] { attrs.getSize(), attrs.getMTime() });
    }
  }

  /*
   * The regular files under dir, relative to it, one SFTP listing per folder: symbolic links neither followed nor
   * listed, names as they are (a newline in one is one name); stops once it has max. A failure is an error, never a
   * partial list.
   */
  @SuppressWarnings("unchecked")
  public synchronized List<String> regularFiles(String dir, int max) throws Exception {
    List<String> files = new java.util.ArrayList<String>();
    java.util.Deque<String> folders = new java.util.ArrayDeque<String>();
    folders.add("");
    while (!folders.isEmpty() && files.size() < max) {
      String prefix = folders.poll();
      for (ChannelSftp.LsEntry entry : (Vector<ChannelSftp.LsEntry>) sftp().ls(prefix.isEmpty() ? dir : dir + "/" + prefix)) {
        String name = entry.getFilename();
        SftpATTRS attrs = entry.getAttrs();
        if (name.equals(".") || name.equals("..") || attrs.isLink()) continue;
        String path = prefix.isEmpty() ? name : prefix + "/" + name;
        if (attrs.isDir()) folders.add(path);
        else if (attrs.isReg() && files.size() < max) files.add(path);
      }
    }
    return files;
  }

  /* Tag stream files as UTF-8 so the compilers read them right (SFTP leaves the default CCSID) */
  public void setUtf8(List<String> remotePaths) throws Exception {
    String setccsid = System.getenv("MC_REMOTE_SETCCSID");  // other PASE layouts
    String prefix = (setccsid != null && !setccsid.isEmpty() ? setccsid : "/QOpenSys/usr/bin/setccsid") + " 1208";
    execBatched(prefix, remotePaths);
  }

  /* Single-quoted for the PASE shell */
  public static String quote(String value) {
    return "'" + value.replace("'", "'\\''") + "'";
  }

  private ChannelSftp sftp() throws Exception {
    if (sftp == null || sftp.isClosed()) {
      sftp = (ChannelSftp) session.openChannel("sftp");
      sftp.connect(30_000);
    }
    return sftp;
  }

  public boolean isConnected() {
    return session.isConnected();
  }

  @Override
  public void close() {
    if (sftp != null) sftp.disconnect();
    session.disconnect();
  }

  /*
   * accept-new: yes for an unknown host (recorded in known_hosts), no when a known host's key changed.
   * Keyboard-interactive logins (many IBM i systems ask "Enter your password") get IBMI_PASSWORD.
   */
  private static final class AcceptNewHosts implements UserInfo, UIKeyboardInteractive {
    private final String password;
    private final boolean strict;

    AcceptNewHosts(String password, boolean strict) {
      this.password = password;
      this.strict = strict;
    }

    @Override public boolean promptYesNo(String message) {
      boolean changed = message.toUpperCase().contains("CHANGED");
      if (strict && !changed) {
        logger.error("SSH host key not in known_hosts, refusing to connect (strict host keys). Check this fingerprint with "
            + "your administrator and add it to known_hosts: {}", message.replace('\n', ' '));
        return false;
      }
      if (changed) logger.error("SSH host key changed, refusing to connect: {}", message);
      /* JSch's message names the host and the key fingerprint: show it so the user can check it */
      else logger.warn("Trusting a new SSH host key, added to known_hosts. Check the fingerprint with your administrator: {}",
          message.replace('\n', ' '));
      return !changed;
    }
    @Override public String getPassphrase() { return null; }
    /* The password goes out once per connect: JSch would ask again after a failure */
    private boolean sent;

    @Override public String getPassword() { return password; }
    @Override public boolean promptPassword(String message) {
      if (sent || password == null || password.isEmpty()) return false;
      sent = true;
      return true;
    }
    @Override public boolean promptPassphrase(String message) { return false; }
    @Override public void showMessage(String message) { logger.info("SSH: {}", message); }

    /* The password goes to one prompt that asks for it; a one-time code or any other question cancels the login */
    @Override
    public String[] promptKeyboardInteractive(String destination, String name, String instruction,
        String[] prompts, boolean[] echo) {
      if (prompts == null || prompts.length == 0) return new String[0];  // only information to show
      if (sent || password == null || password.isEmpty()) return null;  // cancel: no password, or it was already sent
      if (prompts.length != 1 || !isPasswordPrompt(prompts[0], echo != null && echo.length > 0 && echo[0])) {
        logger.error("SSH asks for something other than the password (a one-time code or several questions: \"{}\"): "
            + "MasterCompiler cancels the login instead of sending the password to it", String.join(" / ", prompts));
        return null;
      }
      sent = true;
      return new String[] { password };
    }

    /* A prompt that says "password", or a hidden-input one in the server's own language, unless it asks for a code */
    static boolean isPasswordPrompt(String prompt, boolean echo) {
      String text = prompt == null ? "" : prompt.toLowerCase(java.util.Locale.ROOT);
      for (String other : new String[] { "otp", "one-time", "one time", "passcode", "token", "verification", "code", "pin" }) {
        if (text.contains(other)) return false;
      }
      return text.contains("password") || !echo;
    }
  }
}
