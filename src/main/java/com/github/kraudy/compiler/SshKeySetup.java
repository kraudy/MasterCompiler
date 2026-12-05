package com.github.kraudy.compiler;

import java.io.BufferedReader;
import java.io.File;
import java.io.IOException;
import java.io.InputStreamReader;
import java.nio.ByteBuffer;
import java.nio.charset.CharacterCodingException;
import java.nio.charset.CodingErrorAction;
import java.nio.charset.StandardCharsets;
import java.nio.file.FileSystems;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.attribute.PosixFilePermission;
import java.nio.file.attribute.PosixFilePermissions;
import java.security.KeyFactory;
import java.security.MessageDigest;
import java.security.SecureRandom;
import java.util.ArrayList;
import java.util.Base64;
import java.util.Collections;
import java.util.List;
import java.util.Set;
import java.util.concurrent.TimeUnit;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import com.jcraft.jsch.JSchException;
import com.jcraft.jsch.SftpATTRS;

/*
 * --setup-ssh-key [--ssh-key <path>] [--dry-run]:
 * Explicitly prepare an SSH key for IBM i PASE publickey authentication:
 *   1. Use the existing private key at <path> (never overwrites) or generate a new dedicated Ed25519 key via ssh-keygen;
 *   2. Validate the private key locally (readable, unencrypted, supported by this JVM) and read/derive its .pub line;
 *   3. If the key already existed, test one publickey-only login first (idempotent: needs no password if already installed);
 *   4. Otherwise sign on with password, verify $HOME ownership/StrictModes permissions, merge the public key into
 *      ~/.ssh/authorized_keys without losing existing lines/restrictions/encoding, and lock against concurrent installs;
 *   5. Verify publickey-only SSH (exec + SFTP) on a fresh session, then print the key path, fingerprint, and usage.
 */
final class SshKeySetup {
  private static final Logger logger = LoggerFactory.getLogger(SshKeySetup.class);
  static final String DEFAULT_KEY_NAME = "mc_ibmi_ed25519";

  private SshKeySetup() {}

  /* Parsed OpenSSH public key line: type, base64 blob, canonical "type blob" identity, and SHA256 fingerprint */
  static final class PublicKey {
    final String type;
    final String blob;
    final String line;
    final String fingerprint;

    PublicKey(String type, String blob, String line, String fingerprint) {
      this.type = type;
      this.blob = blob;
      this.line = line;
      this.fingerprint = fingerprint;
    }

    String identity() {
      return type + " " + blob;
    }
  }

  /* Result of merging a public key into existing authorized_keys content */
  static final class MergeResult {
    final String content;
    final boolean alreadyPresent;
    final boolean hadOptions;

    MergeResult(String content, boolean alreadyPresent, boolean hadOptions) {
      this.content = content;
      this.alreadyPresent = alreadyPresent;
      this.hadOptions = hadOptions;
    }
  }

  /* Default or chosen private key path (--ssh-key > IBMI_SSH_KEY > ~/.ssh/mc_ibmi_ed25519) */
  static File keyPath(ArgParser parser) {
    String cli = parser.getSshKey();
    if (cli != null && !cli.trim().isEmpty()) return new File(cli.trim());
    String env = System.getenv("IBMI_SSH_KEY");
    if (env != null && !env.trim().isEmpty()) return new File(env.trim());
    return new File(new File(System.getProperty("user.home"), ".ssh"), DEFAULT_KEY_NAME);
  }

  /* Dry run: show what would happen without generating keys, connecting, or prompting */
  static String dryRun(ArgParser parser) {
    File keyFile = keyPath(parser);
    boolean exists = keyFile.isFile();
    StringBuilder out = new StringBuilder();
    out.append("Dry run (--setup-ssh-key): no key was generated and nothing was changed on the IBM i.\n");
    out.append("  local key : ").append(keyFile.getPath()).append(exists ? " (exists: will reuse, never overwrite)" : " (missing: would generate Ed25519 via ssh-keygen)").append('\n');
    out.append("  remote    : check $HOME ownership/StrictModes, ensure ~/.ssh (700), merge public key into ~/.ssh/authorized_keys (600, UTF-8/LF)\n");
    out.append("  verify    : open a fresh publickey-only SSH session (exec + SFTP)\n");
    return out.toString();
  }

  static int run(ArgParser parser) throws Exception {
    File keyFile = keyPath(parser);
    Code4iConfig code4i = MasterCompiler.code4i(parser);
    String host;
    String user;
    String name;
    if (code4i != null) {
      host = code4i.host;
      user = code4i.username;
      name = code4i.name;
    } else if (io.github.theprez.dotenv_ibmi.IBMiDotEnv.isIBMi()) {
      throw new IllegalArgumentException("--setup-ssh-key runs from your PC to install an SSH key on the IBM i");
    } else {
      io.github.cdimascio.dotenv.Dotenv env = io.github.theprez.dotenv_ibmi.IBMiDotEnv.getDotEnv();
      host = env.get("IBMI_HOSTNAME", "");
      user = env.get("IBMI_USERNAME", "");
      if (host.isEmpty() || user.isEmpty()) {
        throw new IllegalArgumentException("No IBM i connection. Use --code4i [--connection <name>], or set IBMI_HOSTNAME and "
            + "IBMI_USERNAME (environment or .env); --doctor shows what MC finds.");
      }
      name = host;
    }
    SshTarget.Port port = SshTarget.Port.of(parser, code4i);

    /* 1. Select existing key or generate a new dedicated Ed25519 key (never overwrite an existing key) */
    boolean existed = keyFile.exists();
    if (existed && !keyFile.isFile()) {
      throw new IllegalArgumentException("SSH key path exists and is not a regular file: " + keyFile.getPath());
    }
    if (!existed) {
      generateKey(keyFile, host);
    }
    SshTarget.Key explicitKey = new SshTarget.Key(keyFile.getPath(), "--ssh-key", true);
    explicitKey.validateExplicit();
    PublicKey pub = loadOrDerivePublicKey(keyFile);

    SignOnGuard.project(new File("."));

    /* 2. If the key already existed locally, test one publickey-only login first (idempotent, no password needed if already installed) */
    if (existed) {
      try {
        verifyPublicKey(name, host, port.number, user, explicitKey);
        System.out.println("SSH key already works on " + user.toUpperCase() + "@" + host + ":" + port.number + " (publickey exec + SFTP verified).");
        printUsage(keyFile, pub);
        return 0;
      } catch (SignOnGuard.Blocked blocked) {
        logger.error(blocked.getMessage());
        return 1;
      } catch (JSchException authRejected) {
        String msg = String.valueOf(authRejected.getMessage()).toLowerCase(java.util.Locale.ROOT);
        if (!msg.contains("auth")) throw authRejected;  // host key / network error: stop now
        System.out.println("Key " + keyFile.getPath() + " is not yet authorized on " + host + "; installing public key using password sign-on...");
      }
    }

    /* 3. Connect with password to install the public key */
    SignOnGuard.Target pwTarget = MasterCompiler.sshSignOnTarget(parser, new File("."), code4i, SshTarget.Key.NONE);
    if (pwTarget == null || pwTarget.password.isEmpty()) {
      throw new IllegalArgumentException("A password is needed once to install the SSH public key on the IBM i "
          + "(provide --password-stdin, IBMI_PASSWORD_FILE, --password-command, IBMI_PASSWORD, or run in an interactive terminal)");
    }

    SshTarget ssh;
    try {
      ssh = SignOnGuard.signOn(pwTarget, () -> SshTarget.connect(host, port.number, user, pwTarget.password, SshTarget.Key.NONE));
    } catch (SignOnGuard.Blocked blocked) {
      logger.error(blocked.getMessage());
      return 1;
    }

    MergeResult merged;
    try {
      merged = installPublicKey(ssh, pub);
    } finally {
      ssh.close();
    }

    /* 4. Verify on a fresh publickey-only SSH session (exec + SFTP) */
    try {
      verifyPublicKey(name, host, port.number, user, explicitKey);
    } catch (Exception e) {
      logger.error("Public key was written to ~/.ssh/authorized_keys, but publickey-only verification failed: {}. "
          + "MasterCompiler did NOT modify or remove authorized_keys. Check IBM i sshd StrictModes, user profile HOMEDIR, "
          + "and AuthorizedKeysFile in /QOpenSys/QIBM/UserData/SC1/OpenSSH/etc/sshd_config.", e.getMessage());
      return 1;
    }

    if (merged.alreadyPresent) {
      System.out.println("SSH public key was already present in ~/.ssh/authorized_keys"
          + (merged.hadOptions ? " (existing options preserved)" : "") + "; publickey-only login (exec + SFTP) verified.");
    } else {
      System.out.println("SSH public key installed on " + user.toUpperCase() + "@" + host + ":" + port.number
          + " and verified (publickey-only exec + SFTP).");
    }
    printUsage(keyFile, pub);
    return 0;
  }

  /* Verify publickey-only SSH (no password fallback) supports both exec and SFTP */
  private static void verifyPublicKey(String name, String host, int port, String user, SshTarget.Key explicitKey) throws Exception {
    SignOnGuard.Target keyTarget = new SignOnGuard.Target(name, host, user, "");
    SshTarget verified = SignOnGuard.signOn(keyTarget, () -> SshTarget.connect(host, port, user, null, explicitKey));
    try {
      if (verified.usedPassword()) {
        throw new IllegalStateException("Verification unexpectedly used a password instead of publickey authentication");
      }
      String ok = verified.exec("echo mc-key-ok").trim();
      if (!"mc-key-ok".equals(ok)) {
        throw new IllegalStateException("SSH exec verification returned unexpected output: " + ok);
      }
      String home = verified.exec("echo $HOME").trim().replaceAll("/+$", "");
      if (verified.stat(home + "/.ssh/authorized_keys") == null) {
        throw new IllegalStateException("SFTP could not stat " + home + "/.ssh/authorized_keys");
      }
    } finally {
      verified.close();
    }
  }

  /* Check $HOME StrictModes permissions, create ~/.ssh (700), lock, read/validate/merge authorized_keys atomically */
  private static MergeResult installPublicKey(SshTarget ssh, PublicKey pub) throws Exception {
    String home = ssh.exec("echo $HOME").trim();
    if (!home.startsWith("/")) {
      throw new IllegalStateException("Remote $HOME is not an absolute path: " + home);
    }
    home = home.replaceAll("/+$", "");
    String realHome = ssh.realPath(home);
    if (realHome == null) {
      throw new IllegalStateException("Remote $HOME does not exist on the IBM i: " + home
          + " (check the user profile's HOMEDIR and create the home folder first)");
    }

    /* Check $HOME ownership and StrictModes write bits without silently altering shared home permissions */
    SftpATTRS homeAttrs = ssh.stat(realHome);
    if (homeAttrs == null || !homeAttrs.isDir()) {
      throw new IllegalStateException("Remote $HOME is not a directory: " + realHome);
    }
    int homeMode = homeAttrs.getPermissions() & 07777;
    if ((homeMode & 0022) != 0) {
      throw new IllegalStateException(String.format(
          "Remote home directory %s has mode %04o (group/world writable), which IBM i sshd StrictModes refuses. "
              + "Fix it first (e.g. chmod go-w %s) and re-run --setup-ssh-key.",
          realHome, homeMode, realHome));
    }
    String uidStr = ssh.exec("id -u").trim();
    try {
      int uid = Integer.parseInt(uidStr);
      if (homeAttrs.getUId() >= 0 && homeAttrs.getUId() != uid) {
        throw new IllegalStateException("Remote home directory " + realHome + " is owned by UID " + homeAttrs.getUId()
            + ", not the SSH user (UID " + uid + "): IBM i sshd StrictModes requires the user to own their home directory");
      }
    } catch (NumberFormatException ignored) { /* proceed if id -u output is non-numeric */ }

    String dotSsh = realHome + "/.ssh";
    SftpATTRS sshAttrs = ssh.lstat(dotSsh);
    if (sshAttrs != null) {
      if (sshAttrs.isLink() || !sshAttrs.isDir()) {
        throw new IllegalStateException("Refused: " + dotSsh + " is a symbolic link or not a directory");
      }
      if ((sshAttrs.getPermissions() & 0077) != 0) {
        ssh.exec("chmod 700 -- " + SshTarget.quote(dotSsh));
      }
    } else {
      ssh.exec("umask 077 && mkdir -- " + SshTarget.quote(dotSsh) + " && chmod 700 -- " + SshTarget.quote(dotSsh));
    }

    String authKeys = dotSsh + "/authorized_keys";
    String lockDir = dotSsh + "/.mc-authkeys.lock";
    try {
      ssh.exec("umask 077 && mkdir -- " + SshTarget.quote(lockDir));
    } catch (Exception e) {
      throw new IllegalStateException("Could not acquire lock " + lockDir + " (another SSH key setup may be running): " + e.getMessage(), e);
    }

    try {
      SftpATTRS akAttrs = ssh.lstat(authKeys);
      byte[] existingBytes = new byte[0];
      if (akAttrs != null) {
        if (akAttrs.isLink() || akAttrs.isDir()) {
          throw new IllegalStateException("Refused: " + authKeys + " is a symbolic link or directory");
        }
        File localCopy = Files.createTempFile("mc-authkeys-", ".tmp").toFile();
        try {
          ssh.download(authKeys, localCopy);
          existingBytes = Files.readAllBytes(localCopy.toPath());
        } finally {
          Files.deleteIfExists(localCopy.toPath());
        }
      }

      String existingText = decodeAuthorizedKeys(existingBytes, authKeys);
      MergeResult merged = mergeAuthorizedKeys(existingText, pub);
      if (!merged.alreadyPresent) {
        byte[] outBytes = merged.content.getBytes(StandardCharsets.UTF_8);
        String tmpRemote = dotSsh + "/.mc-authkeys-" + randomHex(8) + ".tmp";
        try {
          ssh.upload(outBytes, tmpRemote);
          ssh.setUtf8(Collections.singletonList(tmpRemote));
          ssh.exec("chmod 600 -- " + SshTarget.quote(tmpRemote) + " && mv -f -- "
              + SshTarget.quote(tmpRemote) + " " + SshTarget.quote(authKeys)
              + " && chmod 600 -- " + SshTarget.quote(authKeys));
        } catch (Exception e) {
          ssh.execQuiet("rm -f -- " + SshTarget.quote(tmpRemote));
          throw e;
        }
      } else if (akAttrs != null && (akAttrs.getPermissions() & 0077) != 0) {
        ssh.exec("chmod 600 -- " + SshTarget.quote(authKeys));
      }
      return merged;
    } finally {
      ssh.execQuiet("rmdir -- " + SshTarget.quote(lockDir));
    }
  }

  /* Generate an unencrypted Ed25519 key via ssh-keygen (ProcessBuilder, no shell); fails cleanly on Java < 15 */
  static void generateKey(File keyFile, String host) throws Exception {
    if (!supportsEd25519()) {
      throw new IllegalArgumentException("Generating an Ed25519 key for MasterCompiler requires Java 15+ (this JVM is Java "
          + System.getProperty("java.version") + "). Run with Java 17/21, or generate an ECDSA/RSA key manually "
          + "(ssh-keygen -t ecdsa -f ~/.ssh/mc_ibmi_ecdsa -N '') and pass --ssh-key ~/.ssh/mc_ibmi_ecdsa.");
    }
    File parent = keyFile.getAbsoluteFile().getParentFile();
    if (parent != null && !parent.exists()) {
      if (!parent.mkdirs()) throw new IOException("Cannot create directory " + parent);
      restrictPosix(parent.toPath(), "rwx------");
    }
    List<String> cmd = new ArrayList<String>();
    cmd.add("ssh-keygen");
    cmd.add("-t");
    cmd.add("ed25519");
    cmd.add("-N");
    cmd.add("");
    cmd.add("-C");
    cmd.add("mc@" + (host != null && !host.isEmpty() ? host : "ibmi"));
    cmd.add("-f");
    cmd.add(keyFile.getPath());
    runProcess(cmd, "ssh-keygen is required to generate an SSH key (install OpenSSH client or generate a key manually and pass --ssh-key <path>)");
    restrictPosix(keyFile.toPath(), "rw-------");
  }

  /* Read <key>.pub if present, otherwise derive the public key from the private key using ssh-keygen -y */
  static PublicKey loadOrDerivePublicKey(File keyFile) throws Exception {
    File pubFile = new File(keyFile.getPath() + ".pub");
    String line;
    if (pubFile.isFile() && pubFile.canRead()) {
      String raw = new String(Files.readAllBytes(pubFile.toPath()), StandardCharsets.UTF_8);
      line = firstNonEmptyLine(raw);
    } else {
      List<String> cmd = new ArrayList<String>();
      cmd.add("ssh-keygen");
      cmd.add("-y");
      cmd.add("-f");
      cmd.add(keyFile.getPath());
      line = firstNonEmptyLine(runProcess(cmd, "Public key " + pubFile.getPath() + " is missing and ssh-keygen is not available to derive it"));
    }
    PublicKey parsed = parsePublicKeyLine(line);
    if (parsed == null) {
      throw new IllegalArgumentException("Could not parse OpenSSH public key for " + keyFile.getPath());
    }
    return parsed;
  }

  /* Check strict UTF-8 / ASCII text (refuses EBCDIC or binary files so existing authorized_keys is never corrupted) */
  static String decodeAuthorizedKeys(byte[] bytes, String path) {
    if (bytes == null || bytes.length == 0) return "";
    if (bytes.length >= 3 && (bytes[0] & 0xFF) == 0xEF && (bytes[1] & 0xFF) == 0xBB && (bytes[2] & 0xFF) == 0xBF) {
      throw new IllegalStateException(path + " starts with a UTF-8 BOM: fix its encoding manually so MasterCompiler does not corrupt it");
    }
    String text;
    try {
      text = StandardCharsets.UTF_8.newDecoder()
          .onMalformedInput(CodingErrorAction.REPORT)
          .onUnmappableCharacter(CodingErrorAction.REPORT)
          .decode(ByteBuffer.wrap(bytes)).toString();
    } catch (CharacterCodingException e) {
      throw new IllegalStateException(path + " is not valid ASCII/UTF-8 (it may be EBCDIC): refusing to modify it. "
          + "Convert or recreate it as ASCII/UTF-8 (CCSID 819/1208) with LF line endings first.", e);
    }
    for (int i = 0; i < text.length(); i++) {
      char c = text.charAt(i);
      if (c < 0x20 && c != '\n' && c != '\r' && c != '\t') {
        throw new IllegalStateException(path + " contains control/non-text bytes (it may be EBCDIC): refusing to modify it");
      }
    }
    return text;
  }

  /*
   * Merge pub into existing authorized_keys content:
   *  - matches duplicates by (key type, base64 blob) even when the existing line has options (from=, command=, restrict)
   *  - preserves all existing lines, comments, and options untouched
   *  - ensures LF termination before appending the new line
   */
  static MergeResult mergeAuthorizedKeys(String existing, PublicKey pub) {
    String normalized = existing == null ? "" : existing;
    String targetId = pub.identity();
    if (!normalized.isEmpty()) {
      for (String rawLine : normalized.split("\r?\n", -1)) {
        ParsedAuthLine parsed = parseAuthorizedKeysLine(rawLine);
        if (parsed != null && parsed.identity.equals(targetId)) {
          return new MergeResult(normalized, true, parsed.hasOptions);
        }
      }
    }
    StringBuilder out = new StringBuilder(normalized);
    if (out.length() > 0 && out.charAt(out.length() - 1) != '\n') {
      out.append('\n');
    }
    out.append(pub.line).append('\n');
    return new MergeResult(out.toString(), false, false);
  }

  /* Parse a standalone OpenSSH public key line: <type> <base64-blob> [comment] */
  static PublicKey parsePublicKeyLine(String rawLine) {
    if (rawLine == null) return null;
    String line = rawLine.trim();
    if (line.isEmpty() || line.startsWith("#")) return null;
    String[] parts = line.split("\\s+", 3);
    if (parts.length < 2 || !isKeyType(parts[0])) return null;
    byte[] decoded;
    try {
      decoded = Base64.getDecoder().decode(parts[1]);
    } catch (IllegalArgumentException e) {
      return null;
    }
    if (decoded.length < 16) return null;
    String fp = sha256Fingerprint(decoded);
    String cleanLine = parts.length == 3 ? parts[0] + " " + parts[1] + " " + parts[2].trim() : parts[0] + " " + parts[1];
    return new PublicKey(parts[0], parts[1], cleanLine, fp);
  }

  private static final class ParsedAuthLine {
    final String identity;
    final boolean hasOptions;

    ParsedAuthLine(String identity, boolean hasOptions) {
      this.identity = identity;
      this.hasOptions = hasOptions;
    }
  }

  /* Parse one line of authorized_keys, handling optional quoted OpenSSH options before <type> <blob> */
  private static ParsedAuthLine parseAuthorizedKeysLine(String rawLine) {
    if (rawLine == null) return null;
    String line = rawLine.trim();
    if (line.isEmpty() || line.startsWith("#")) return null;
    int pos = 0;
    String first = nextToken(line, pos, false);
    if (first == null) return null;
    if (isKeyType(first)) {
      pos = skipWhitespace(line, pos + first.length());
      String blob = nextToken(line, pos, false);
      return blob != null ? new ParsedAuthLine(first + " " + blob, false) : null;
    }
    /* First field is OpenSSH options (may contain quoted spaces, e.g. command="foo bar",from="1.2.3.4") */
    String opts = nextToken(line, pos, true);
    if (opts == null) return null;
    pos = skipWhitespace(line, pos + opts.length());
    String type = nextToken(line, pos, false);
    if (type == null || !isKeyType(type)) return null;
    pos = skipWhitespace(line, pos + type.length());
    String blob = nextToken(line, pos, false);
    return blob != null ? new ParsedAuthLine(type + " " + blob, true) : null;
  }

  private static int skipWhitespace(String s, int i) {
    while (i < s.length() && (s.charAt(i) == ' ' || s.charAt(i) == '\t')) i++;
    return i;
  }

  private static String nextToken(String s, int start, boolean allowQuotedSpaces) {
    if (start >= s.length()) return null;
    int i = start;
    boolean inQuotes = false;
    while (i < s.length()) {
      char c = s.charAt(i);
      if (allowQuotedSpaces) {
        if (c == '\\' && inQuotes && i + 1 < s.length()) {
          i += 2;
          continue;
        }
        if (c == '"') {
          inQuotes = !inQuotes;
          i++;
          continue;
        }
      }
      if (!inQuotes && (c == ' ' || c == '\t')) break;
      i++;
    }
    return i > start ? s.substring(start, i) : null;
  }

  private static boolean isKeyType(String token) {
    return token.equals("ssh-ed25519") || token.equals("ssh-rsa") || token.equals("ssh-dss")
        || token.startsWith("ecdsa-sha2-") || token.startsWith("sk-ssh-ed25519@") || token.startsWith("sk-ecdsa-sha2-");
  }

  static String sha256Fingerprint(byte[] publicKeyBlob) {
    try {
      byte[] digest = MessageDigest.getInstance("SHA-256").digest(publicKeyBlob);
      return "SHA256:" + Base64.getEncoder().withoutPadding().encodeToString(digest);
    } catch (Exception e) {
      throw new IllegalStateException(e);
    }
  }

  static boolean supportsEd25519() {
    try {
      KeyFactory.getInstance("Ed25519");
      return true;
    } catch (Exception e) {
      return false;
    }
  }

  private static void restrictPosix(Path path, String perms) throws IOException {
    if (!FileSystems.getDefault().supportedFileAttributeViews().contains("posix")) return;
    Set<PosixFilePermission> mode = PosixFilePermissions.fromString(perms);
    Files.setPosixFilePermissions(path, mode);
  }

  private static String runProcess(List<String> cmd, String missingMessage) throws Exception {
    ProcessBuilder pb = new ProcessBuilder(cmd);
    pb.redirectErrorStream(true);
    Process p;
    try {
      p = pb.start();
    } catch (IOException e) {
      throw new IllegalArgumentException(missingMessage + " (" + e.getMessage() + ")", e);
    }
    p.getOutputStream().close();
    StringBuilder out = new StringBuilder();
    try (BufferedReader reader = new BufferedReader(new InputStreamReader(p.getInputStream(), StandardCharsets.UTF_8))) {
      String line;
      while ((line = reader.readLine()) != null) out.append(line).append('\n');
    }
    if (!p.waitFor(30, TimeUnit.SECONDS)) {
      p.destroyForcibly();
      throw new IllegalStateException(cmd.get(0) + " timed out after 30 s");
    }
    if (p.exitValue() != 0) {
      throw new IllegalStateException(cmd.get(0) + " failed (exit " + p.exitValue() + "): " + out.toString().trim());
    }
    return out.toString();
  }

  private static String firstNonEmptyLine(String text) {
    for (String line : text.split("\r?\n")) {
      if (!line.trim().isEmpty()) return line.trim();
    }
    return "";
  }

  private static String randomHex(int bytes) {
    byte[] buf = new byte[bytes];
    new SecureRandom().nextBytes(buf);
    StringBuilder sb = new StringBuilder();
    for (byte b : buf) sb.append(String.format("%02x", b));
    return sb.toString();
  }

  private static void printUsage(File keyFile, PublicKey pub) {
    System.out.println("  Private key : " + keyFile.getPath());
    System.out.println("  Fingerprint : " + pub.fingerprint);
    System.out.println("  Use with MC : --ssh-key " + keyFile.getPath());
    System.out.println("  Or set env  : export IBMI_SSH_KEY=" + keyFile.getPath());
    System.out.println("  For CI      : generate a separate dedicated key (--setup-ssh-key --ssh-key ~/.ssh/ibmi_ci_ed25519) and store its contents in a CI secret.");
  }
}
