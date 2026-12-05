package com.github.kraudy.compiler;

import static org.junit.jupiter.api.Assertions.*;

import java.io.File;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Arrays;
import java.util.Base64;
import java.util.Collections;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import com.jcraft.jsch.JSch;
import com.jcraft.jsch.JSchException;
import com.jcraft.jsch.KeyPair;

/** Explicit SSH keys (--ssh-key / IBMI_SSH_KEY), SignOnGuard key vs password separation, and remoteArgs filtering. */
class SshKeyAndAuthTest {

  @TempDir
  Path dir;

  @AfterEach
  void resetGuard() {
    SignOnGuard.resetForTest();
  }

  @Test
  void keyPrecedenceAndExplicitFlag() throws Exception {
    File settings = dir.resolve("settings.json").toFile();
    Files.write(settings.toPath(), ("{ \"code-for-ibmi.connections\": ["
        + "{ \"name\": \"DEV\", \"host\": \"host.example\", \"username\": \"USER1\", \"privateKeyPath\": \"/code4i/key\" }"
        + "] }").getBytes(StandardCharsets.UTF_8));
    Code4iConfig code4i = Code4iConfig.load(settings, "DEV");

    SshTarget.Key cli = SshTarget.Key.of("/cli/key", "/env/key", code4i);
    assertEquals("/cli/key", cli.path);
    assertEquals("--ssh-key", cli.origin);
    assertTrue(cli.explicit);

    SshTarget.Key env = SshTarget.Key.of(null, "/env/key", code4i);
    assertEquals("/env/key", env.path);
    assertEquals("IBMI_SSH_KEY", env.origin);
    assertTrue(env.explicit);

    SshTarget.Key fromCode4i = SshTarget.Key.of(null, "", code4i);
    assertEquals("/code4i/key", fromCode4i.path);
    assertFalse(fromCode4i.explicit);

    SshTarget.Key none = SshTarget.Key.of(null, null, null);
    assertFalse(none.present());
    assertFalse(none.explicit);
  }

  @Test
  void explicitKeyFailsFastWhenMissingCorruptOrEncrypted() throws Exception {
    SshTarget.Key missing = new SshTarget.Key(dir.resolve("does-not-exist").toString(), "--ssh-key", true);
    IllegalArgumentException missingErr = assertThrows(IllegalArgumentException.class, missing::validateExplicit);
    assertTrue(missingErr.getMessage().contains("--ssh-key"));

    Path corrupt = dir.resolve("corrupt_key");
    Files.write(corrupt, "not a key at all\n".getBytes(StandardCharsets.UTF_8));
    SshTarget.Key bad = new SshTarget.Key(corrupt.toString(), "IBMI_SSH_KEY", true);
    assertThrows(IllegalArgumentException.class, bad::validateExplicit);

    Path encrypted = dir.resolve("enc_rsa");
    KeyPair encPair = KeyPair.genKeyPair(new JSch(), KeyPair.RSA, 2048);
    try {
      encPair.writePrivateKey(encrypted.toString(), "secret-passphrase".getBytes(StandardCharsets.UTF_8));
    } finally {
      encPair.dispose();
    }
    SshTarget.Key encKey = new SshTarget.Key(encrypted.toString(), "--ssh-key", true);
    IllegalArgumentException encErr = assertThrows(IllegalArgumentException.class, encKey::validateExplicit);
    assertTrue(encErr.getMessage().toLowerCase().contains("passphrase") || encErr.getMessage().toLowerCase().contains("encrypted"),
        encErr.getMessage());

    Path plain = dir.resolve("plain_rsa");
    KeyPair plainPair = KeyPair.genKeyPair(new JSch(), KeyPair.RSA, 2048);
    try {
      plainPair.writePrivateKey(plain.toString());
    } finally {
      plainPair.dispose();
    }
    new SshTarget.Key(plain.toString(), "--ssh-key", true).validateExplicit();
  }

  @Test
  void signOnGuardKeepsKeyOnlyAndPasswordSeparate() throws Exception {
    File project = dir.resolve("proj").toFile();
    project.mkdirs();
    SignOnGuard.project(project);

    SignOnGuard.Target badPw = new SignOnGuard.Target("DEV", "ibmi.example", "USER1", "wrong-pw");
    SignOnGuard.Target keyOnly = new SignOnGuard.Target("DEV", "ibmi.example", "USER1", "");

    /* 1. Rejected password blocks retrying that same password */
    assertThrows(SignOnGuard.Blocked.class, () -> SignOnGuard.signOn(badPw, () -> {
      throw new JSchException("Auth fail for methods 'password'");
    }));
    assertThrows(SignOnGuard.Blocked.class, () -> SignOnGuard.signOn(badPw, () -> "should-not-run"));

    /* 2. Key-only SSH sign-on is NOT blocked by the password rejection, and succeeding does NOT clear the password block */
    assertEquals("ok-key", SignOnGuard.signOn(keyOnly, () -> "ok-key"));
    assertThrows(SignOnGuard.Blocked.class, () -> SignOnGuard.signOn(badPw, () -> "still-blocked"));

    /* 3. Key-only auth failure never blocks a password */
    SignOnGuard.Target otherHostKey = new SignOnGuard.Target("DEV2", "other.example", "USER2", "");
    SignOnGuard.Target otherHostPw = new SignOnGuard.Target("DEV2", "other.example", "USER2", "real-pw");
    assertThrows(JSchException.class, () -> SignOnGuard.signOn(otherHostKey, () -> {
      throw new JSchException("Auth fail for methods 'publickey'");
    }));
    assertEquals("ok-pw", SignOnGuard.signOn(otherHostPw, () -> "ok-pw"));

    /* 4. Hard disabled profile (CPF22E3) STILL blocks key-only sign-on */
    SignOnGuard.Target disabledPw = new SignOnGuard.Target("DIS", "dis.example", "LOCKED", "pw");
    SignOnGuard.Target disabledKey = new SignOnGuard.Target("DIS", "dis.example", "LOCKED", "");
    assertThrows(SignOnGuard.Blocked.class, () -> SignOnGuard.signOn(disabledPw, () -> {
      throw new SignOnGuard.Refused("CPF22E3", "User profile LOCKED is disabled");
    }));
    assertThrows(SignOnGuard.Blocked.class, () -> SignOnGuard.signOn(disabledKey, () -> "must-be-blocked"));
  }

  @Test
  void sshKeyOptionImpliesSshAndIsDroppedFromRemoteArgs() {
    ArgParser mcp = new ArgParser(new String[] { "--mcp", "--ssh-key", "/tmp/k", "--project", "." });
    mcp.validate();
    assertTrue(mcp.isSsh());
    assertEquals("/tmp/k", mcp.getSshKey());

    assertThrows(IllegalArgumentException.class,
        () -> new ArgParser(new String[] { "--setup-vscode", "--host-servers", "--ssh-key", "/tmp/k" }).validate());

    ArgParser remote = new ArgParser(new String[] { "--remote", "--project", "/home/me/app",
        "--ssh-key", "/tmp/k", "--ssh-port=2222", "-v" });
    assertEquals(Arrays.asList("-v", "--project", "/home/u/mc/app"), remote.remoteArgs("/home/u/mc/app"));

    ArgParser remoteEq = new ArgParser(new String[] { "--remote", "--project", "/home/me/app",
        "--ssh-key=/tmp/k", "-v" });
    assertEquals(Arrays.asList("-v", "--project", "/home/u/mc/app"), remoteEq.remoteArgs("/home/u/mc/app"));
  }

  @Test
  void passwordRecommendationContainsKeySetupSteps() {
    String tip = SshTarget.passwordRecommendation("pub400.com", 2222, "USER1");
    assertTrue(tip.contains("--setup-ssh-key"), tip);
    assertTrue(tip.contains("ssh-keygen"), tip);
    assertTrue(tip.contains("authorized_keys"), tip);
    assertTrue(tip.contains("755") && tip.contains("700") && tip.contains("600"), tip);
    assertTrue(tip.contains("IBMI_SSH_KEY"), tip);
    assertTrue(tip.contains("Java 15+"), tip);
  }

  @Test
  void setupSshKeyCliValidationAndDryRun() throws Exception {
    new ArgParser(new String[] { "--setup-ssh-key" }).validate();
    new ArgParser(new String[] { "--setup-ssh-key", "--ssh-key", dir.resolve("k").toString(), "--ssh-port", "2222", "--strict-host-key" }).validate();
    assertThrows(IllegalArgumentException.class, () -> new ArgParser(new String[] { "--setup-ssh-key", "--remote" }).validate());
    assertThrows(IllegalArgumentException.class, () -> new ArgParser(new String[] { "--setup-ssh-key", "--pase", "echo hi" }).validate());
    assertThrows(IllegalArgumentException.class, () -> new ArgParser(new String[] { "--setup-ssh-key", "--project", "." }).validate());

    Path target = dir.resolve("dryrun_key");
    int rc = MasterCompiler.run("--setup-ssh-key", "--ssh-key", target.toString(), "--password-command", "exit 99", "--dry-run");
    assertEquals(0, rc);
    assertFalse(Files.exists(target), "--dry-run must not generate a key");
    assertTrue(SshMcpProxy.isSecret("mc_ibmi_ed25519"));
    assertTrue(SshMcpProxy.isSecret("keys/mc_ibmi_ci"));
  }

  @Test
  void generateKeyAndDeriveMissingPubWithSshKeygen() throws Exception {
    org.junit.jupiter.api.Assumptions.assumeTrue(SshKeySetup.supportsEd25519());
    Process check = new ProcessBuilder("ssh-keygen", "-V").redirectErrorStream(true).start();
    check.waitFor();

    File keyFile = dir.resolve("sub").resolve("mc_ibmi_ed25519").toFile();
    SshKeySetup.generateKey(keyFile, "pub400.com");
    assertTrue(keyFile.isFile());
    assertTrue(new File(keyFile.getPath() + ".pub").isFile());

    new SshTarget.Key(keyFile.getPath(), "--ssh-key", true).validateExplicit();
    SshKeySetup.PublicKey fromPub = SshKeySetup.loadOrDerivePublicKey(keyFile);
    assertEquals("ssh-ed25519", fromPub.type);
    assertTrue(fromPub.fingerprint.startsWith("SHA256:"), fromPub.fingerprint);

    /* Delete .pub and verify derivation via ssh-keygen -y produces the same key without touching private key */
    byte[] privateBefore = Files.readAllBytes(keyFile.toPath());
    assertTrue(new File(keyFile.getPath() + ".pub").delete());
    SshKeySetup.PublicKey derived = SshKeySetup.loadOrDerivePublicKey(keyFile);
    assertEquals(fromPub.identity(), derived.identity());
    assertEquals(fromPub.fingerprint, derived.fingerprint);
    assertArrayEquals(privateBefore, Files.readAllBytes(keyFile.toPath()));
  }

  @Test
  void mergeAuthorizedKeysPreservesContentOptionsAndMissingLf() {
    String blob = Base64.getEncoder().encodeToString("0123456789abcdef0123456789abcdef".getBytes(StandardCharsets.UTF_8));
    String otherBlob = Base64.getEncoder().encodeToString("fedcba9876543210fedcba9876543210".getBytes(StandardCharsets.UTF_8));
    SshKeySetup.PublicKey pub = SshKeySetup.parsePublicKeyLine("ssh-ed25519 " + blob + " mc@pub400");
    assertNotNull(pub);

    /* Empty authorized_keys */
    SshKeySetup.MergeResult empty = SshKeySetup.mergeAuthorizedKeys("", pub);
    assertFalse(empty.alreadyPresent);
    assertEquals("ssh-ed25519 " + blob + " mc@pub400\n", empty.content);

    /* Existing content without trailing LF and with comment + other key */
    String existingNoLf = "# keep this comment\nssh-ed25519 " + otherBlob + " other@host";
    SshKeySetup.MergeResult appended = SshKeySetup.mergeAuthorizedKeys(existingNoLf, pub);
    assertFalse(appended.alreadyPresent);
    assertEquals(existingNoLf + "\nssh-ed25519 " + blob + " mc@pub400\n", appended.content);

    /* Duplicate with different comment */
    String sameKeyDiffComment = "ssh-ed25519 " + blob + " old-comment\n";
    SshKeySetup.MergeResult dup = SshKeySetup.mergeAuthorizedKeys(sameKeyDiffComment, pub);
    assertTrue(dup.alreadyPresent);
    assertFalse(dup.hadOptions);
    assertEquals(sameKeyDiffComment, dup.content);

    /* Duplicate with OpenSSH restrictions (quoted spaces in command=) must NOT add an unrestricted copy */
    String restricted = "from=\"10.0.0.1\",command=\"/bin/echo \\\"hi there\\\"\",no-pty ssh-ed25519 " + blob + " restricted-ci\n";
    SshKeySetup.MergeResult dupRestricted = SshKeySetup.mergeAuthorizedKeys(restricted, pub);
    assertTrue(dupRestricted.alreadyPresent);
    assertTrue(dupRestricted.hadOptions);
    assertEquals(restricted, dupRestricted.content);
  }

  @Test
  void decodeAuthorizedKeysRejectsEbcdicBomAndBinary() {
    assertEquals("", SshKeySetup.decodeAuthorizedKeys(new byte[0], "authorized_keys"));
    assertEquals("ssh-ed25519 AAAA\n",
        SshKeySetup.decodeAuthorizedKeys("ssh-ed25519 AAAA\n".getBytes(StandardCharsets.UTF_8), "authorized_keys"));

    /* UTF-8 BOM refused */
    assertThrows(IllegalStateException.class, () -> SshKeySetup.decodeAuthorizedKeys(
        new byte[] { (byte) 0xEF, (byte) 0xBB, (byte) 0xBF, 'a', '\n' }, "authorized_keys"));

    /* EBCDIC bytes (e.g. CCSID 37 "ssh-ed25519\n" with 0xA2 0xA2 0x88 ... 0x15) refused */
    assertThrows(IllegalStateException.class, () -> SshKeySetup.decodeAuthorizedKeys(
        new byte[] { (byte) 0xA2, (byte) 0xA2, (byte) 0x88, 0x60, (byte) 0x85, (byte) 0x84, 0x15 }, "authorized_keys"));

    /* NUL byte refused */
    assertThrows(IllegalStateException.class, () -> SshKeySetup.decodeAuthorizedKeys(
        new byte[] { 'a', 0, 'b' }, "authorized_keys"));
  }
}
