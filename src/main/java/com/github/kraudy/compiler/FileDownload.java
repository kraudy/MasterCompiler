package com.github.kraudy.compiler;

import java.io.File;
import java.io.FileOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.nio.file.DirectoryStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.nio.file.StandardCopyOption;
import java.nio.file.StandardOpenOption;
import java.security.SecureRandom;
import java.sql.Timestamp;
import java.time.OffsetDateTime;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.function.BiFunction;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.ibm.as400.access.AS400;
import com.ibm.as400.access.IFSFile;
import com.ibm.as400.access.IFSFileInputStream;
import com.jcraft.jsch.SftpATTRS;

/*
 * download_file: one IFS stream file to this PC byte for byte (no CCSID conversion), into the project's .mc/results/.
 * Over SSH through the session's SFTP channel (no new sign-on); otherwise through the file host server, as --fetch.
 * A member, a stream file wanted in another CCSID (toCcsid), or an object (download_object: a save file of it), is
 * first copied into a stream file by MC's IBM i job (the one run_command runs in, so QTEMP is that job's), with the
 * commands STAGES has for it; that copy is downloaded and deleted. In the project folder (.mc/results/ or a 'dest'
 * there) it needs no confirm; a 'dest' outside it does, and is logged in .mc/downloads.log.
 */
final class FileDownload {

  /* Where the file comes from: SFTP over SSH, or the host servers' IFS access */
  interface Source {
    long[] stat(String path) throws Exception;   // {size, modified epoch seconds}, null when no stream file is there
    void get(String path, File local) throws Exception;
  }

  static final long MAX_BYTES = 512L * 1024 * 1024;
  private static final ObjectMapper mapper = Mappers.json();
  private static final Logger logger = LoggerFactory.getLogger(FileDownload.class);

  /*
   * How a copy is made in MC's job: its commands, in order; the command that removes what the first one made, run
   * afterwards whatever happened but only once that first one succeeded (never something that was there before); and
   * for the answer what was copied (under fromKey), the default file name and a note
   */
  static final class Staging {
    final List<String> commands;
    final String cleanup;
    final String fromKey;
    final String from;
    final String name;
    final String note;

    Staging(List<String> commands, String cleanup, String fromKey, String from, String name, String note) {
      this.commands = commands;
      this.cleanup = cleanup;
      this.fromKey = fromKey;
      this.from = from;
      this.name = name;
      this.note = note;
    }
  }

  /* What is copied into a stream file before the download -> how, from args and the copy's path ('into') */
  static final Map<String, BiFunction<JsonNode, String, Staging>> STAGES = new LinkedHashMap<String, BiFunction<JsonNode, String, Staging>>();
  static {
    STAGES.put("object", ObjectDownload::staging);
    STAGES.put("member", (args, into) -> asText(args, "CPYTOSTMF FROMMBR('%s') TOSTMF('%s') STMFOPT(*REPLACE) STMFCCSID(%d) ENDLINFMT(*LF)",
        into, DataFetch.fileName(source(args)).replaceAll("\\.MBR$", "").toLowerCase(Locale.ROOT) + ".txt", "CPYTOSTMF"));
    STAGES.put("path", (args, into) -> asText(args, "CPY OBJ('%s') TOOBJ('%s') TOCCSID(%d) DTAFMT(*TEXT) REPLACE(*YES)",
        into, DataFetch.fileName(source(args)), "CPY"));
  }
  static final int TEXT_CCSID = 1208;  // a member arrives as UTF-8 unless toCcsid says otherwise
  static final String STAGED_PREFIX = ".mc-stage-";
  static final long STALE_STAGED_MILLIS = 3600 * 1000L;  // a copy whose download was given up (the proxy's wait ran out)
  private static final String NAME = "[A-Z$#@][A-Z0-9$#@_]{0,9}";
  private static final Pattern MEMBER = Pattern.compile("(?i)(" + NAME + ")/(" + NAME + ")(?:/(" + NAME + ")|\\((" + NAME + ")\\))");

  /* A member or a stream file copied as text in a CCSID, by one command (from, into, CCSID) */
  private static Staging asText(JsonNode args, String command, String into, String name, String how) {
    String from = source(args);
    return new Staging(Collections.singletonList(String.format(command, clText(from), clText(into), ccsid(args))), null,
        "path", from, name, "Copied on the IBM i into CCSID " + ccsid(args) + " (" + how + ", as text), then downloaded "
        + "byte for byte; that copy was deleted");
  }

  /* The STAGES key when args ask for a copy first (an object, a member, or toCcsid), null when the file comes as it is */
  static String stageKind(JsonNode args) {
    return args.hasNonNull("object") || args.hasNonNull("objects") ? "object" : args.hasNonNull("member") ? "member" : args.hasNonNull("toCcsid") ? "path" : null;
  }

  /* How what args name is copied into the stream file 'into'; IllegalArgumentException when args are wrong */
  static Staging staging(JsonNode args, String into) {
    Staging how = STAGES.get(stageKind(args)).apply(args, into);
    checkName(args.path("name").asText(how.name));  // a wrong name is refused before the copy, not after it
    return how;
  }

  /*
   * Copies left in folder by downloads given up over an hour ago, deleted (a local folder: MC on the IBM i); looked
   * for at most once an hour, the folder's other files are not read
   */
  static void deleteStale(File folder) {
    long now = System.currentTimeMillis();
    if (now - lastStaleSweep < STALE_STAGED_MILLIS) return;
    lastStaleSweep = now;
    try (DirectoryStream<Path> copies = Files.newDirectoryStream(folder.toPath(), STAGED_PREFIX + "*")) {
      for (Path copy : copies) if (now - Files.getLastModifiedTime(copy).toMillis() > STALE_STAGED_MILLIS) Files.deleteIfExists(copy);
    } catch (IOException e) {
      // the next sweep tries again
    }
  }
  private static volatile long lastStaleSweep;

  /* The IFS path of what is copied: the member's /QSYS.LIB path (QTEMP: the job's own), or 'path' */
  static String source(JsonNode args) {
    if (!args.hasNonNull("member")) {
      String path = args.path("path").asText("").trim();
      checkPath(path);
      return path;
    }
    if (args.hasNonNull("path")) throw new IllegalArgumentException("Give 'member' or 'path', not both");
    Matcher m = MEMBER.matcher(args.get("member").asText("").trim());
    if (!m.matches()) {
      throw new IllegalArgumentException("'member' is LIB/FILE/MEMBER or LIB/FILE(MEMBER), e.g. QTEMP/QSQLSRC/ART801");
    }
    return ("/QSYS.LIB/" + m.group(1) + ".LIB/" + m.group(2) + ".FILE/" + (m.group(3) != null ? m.group(3) : m.group(4))
        + ".MBR").toUpperCase(Locale.ROOT);
  }

  /* toCcsid, else UTF-8 */
  static int ccsid(JsonNode args) {
    JsonNode given = args.get("toCcsid");
    if (given == null || given.isNull()) return TEXT_CCSID;
    if (!given.canConvertToInt() || given.asInt() < 1 || given.asInt() > 65533) {
      throw new IllegalArgumentException("'toCcsid' is a CCSID number, e.g. 1208 (UTF-8) or 819 (ISO 8859-1)");
    }
    return given.asInt();
  }

  /* A CL quoted literal's text: apostrophes doubled (the command goes to QCMDEXC as a parameter, not inside SQL) */
  static String clText(String text) {
    return text.replace("'", "''");
  }

  private static void checkPath(String path) {
    try {
      DataFetch.check(path);
    } catch (IllegalArgumentException e) {
      throw new IllegalArgumentException("'path' is the absolute path of an IFS stream file, e.g. /home/USER/probe.bin");
    }
  }

  private static final class RandomHolder {
    static final SecureRandom INSTANCE = new SecureRandom();
  }

  /* The copy's path in folder on the IBM i: a name of MC's own, deleted after the download */
  static String stagedPath(String folder) {
    return folder + "/" + STAGED_PREFIX + Long.toHexString(RandomHolder.INSTANCE.nextLong() & Long.MAX_VALUE) + ".txt";
  }

  /* The copy made at 'staged', downloaded to 'to' */
  static ObjectNode handleStaged(JsonNode args, String staged, Destination to, Source source) throws Exception {
    Staging how = staging(args, staged);
    ObjectNode result = download(staged, to, source);
    if (!how.fromKey.equals("path")) result.remove("path");  // the copy's path: what was copied replaces it
    result.put(how.fromKey, how.from);
    result.put("note", how.note);
    to.log(how.fromKey, how.from, result);
    return result;
  }

  private FileDownload() {}

  /* The local file's name, trimmed; IllegalArgumentException when it is not a plain file name */
  static String checkName(String given) {
    String name = given.trim();
    if (name.isEmpty() || !name.equals(DataFetch.fileName(name)) || name.startsWith(".")) {
      throw new IllegalArgumentException("'name' is a file name, without folders");
    }
    return name;
  }

  static ObjectNode handle(JsonNode args, File project, Source source) throws Exception {
    return handle(args, destination(args, project), source);
  }

  static ObjectNode handle(JsonNode args, Destination to, Source source) throws Exception {
    String path = args.path("path").asText("").trim();
    checkPath(path);
    ObjectNode result = download(path, to, source);
    to.log("path", path, result);
    return result;
  }

  /* The local file's default name: what the copy is called, or the stream file's own name; args checked here */
  static String defaultName(JsonNode args) {
    if (stageKind(args) != null) return staging(args, "/check").name;
    String path = args.path("path").asText("").trim();
    checkPath(path);
    return DataFetch.fileName(path);
  }

  /* Folders below the user's home a download never goes into, even confirmed: keys and credentials */
  static final List<String> NEVER_INTO = Arrays.asList(".ssh", ".gnupg", ".aws", ".kube");

  /*
   * Where a download goes on this PC, worked out (and every argument checked) before anything runs or connects:
   * .mc/results/<name>; or 'dest' (a file, or a folder it goes into under its default name), project-relative or
   * absolute. The folders' symbolic links are followed once, here, and the file goes to that path; its own name is
   * not followed (a link there is replaced, as any file). Outside the project folder only with confirm: true (else a
   * preview); never into a .git, nor the user's NEVER_INTO folders, nor over what is not a file. Checked again
   * before its folders are made, after, and before the file is put there.
   */
  static Destination destination(JsonNode args, File project) throws IOException {
    String defaultName = defaultName(args);
    if (!args.hasNonNull("dest")) return inResults(project, checkName(args.path("name").asText(defaultName)), args);
    if (args.hasNonNull("name")) throw new IllegalArgumentException("Give 'name' (a file in .mc/results/) or 'dest' (a path), not both");
    return destination(args.get("dest").asText(""), defaultName, project, args);
  }

  /* .mc/results/<name> in the project */
  static Destination inResults(File project, String name, JsonNode args) throws IOException {
    Destination to = new Destination(project, null, new File(resultsFolder(project), name).toPath(), false, args);
    to.check();
    return to;
  }

  /* 'dest' as given (a file, or a folder: defaultName in it), project-relative or absolute; args' confirm counts */
  static Destination destination(String dest, String defaultName, File project, JsonNode args) throws IOException {
    String given = dest.trim();
    if (given.isEmpty() || given.indexOf('\0') >= 0) throw new IllegalArgumentException("'dest' is a path on this PC, e.g. out/app.savf");
    File named = new File(given).isAbsolute() ? new File(given) : new File(project, given);
    if (named.isDirectory() || given.endsWith("/") || given.endsWith("\\")) named = new File(named, checkName(defaultName));
    Path normal = named.getAbsoluteFile().toPath().normalize();
    Path folder = resolved(normal.getParent());
    if (folder == null) throw new IllegalArgumentException("'dest' has no folder on this PC: " + given);
    refuseUnsafe(normal);
    Destination to = new Destination(project, given, folder.resolve(normal.getFileName()), !folder.startsWith(real(project)), args);
    to.check();
    return to;
  }

  /* dest as a folder (it may not exist yet): its path with links followed; never a .git, a key folder or a file */
  static Path folderOf(String dest, File project) throws IOException {
    String given = dest.trim();
    if (given.isEmpty() || given.indexOf('\0') >= 0) throw new IllegalArgumentException("'dest' is a folder on this PC, e.g. out/sources");
    Path normal = (new File(given).isAbsolute() ? new File(given) : new File(project, given)).getAbsoluteFile().toPath().normalize();
    refuseUnsafe(normal);
    Path folder = resolved(normal);
    if (folder == null) throw new IllegalArgumentException("'dest' has no folder on this PC: " + given);
    refuseUnsafe(folder);
    if (Files.exists(folder) && !Files.isDirectory(folder)) throw new IllegalArgumentException("'dest' is a file, not a folder: " + given);
    return folder;
  }

  static boolean inProject(Path path, File project) throws IOException {
    return path.startsWith(real(project));
  }

  /* A folder with its symbolic links followed: the nearest one that exists, real, and the rest as named; null when none */
  private static Path resolved(Path folder) throws IOException {
    Path existing = folder;
    while (existing != null && !Files.exists(existing)) existing = existing.getParent();
    return existing == null ? null : existing.toRealPath().resolve(existing.relativize(folder)).normalize();
  }

  /*
   * Never a .git (a folder, or a worktree's .git file) nor the user's key folders. A name's trailing dots and blanks
   * do not count: Windows drops them (.git. is .git there)
   */
  private static void refuseUnsafe(Path path) {
    for (Path part : path) {
      if (part.toString().replaceAll("[. ]+$", "").equalsIgnoreCase(".git")) throw new IllegalArgumentException("Refused: MC never writes into a .git: " + path);
    }
    for (Path never : neverInto()) {
      if (path.startsWith(never)) throw new IllegalArgumentException("Refused: MC never writes into " + never + ": " + path);
    }
  }

  /* NEVER_INTO below the home folder, as named and with links followed */
  private static List<Path> neverInto() {
    List<Path> folders = new ArrayList<Path>();
    Path home = Paths.get(System.getProperty("user.home")).toAbsolutePath().normalize();
    for (String name : NEVER_INTO) {
      Path folder = home.resolve(name);
      folders.add(folder);
      try {
        if (Files.exists(folder)) folders.add(folder.toRealPath());
      } catch (IOException e) {
        // the named path is still refused
      }
    }
    return folders;
  }

  /* Where a download goes: the file (folders' links followed), whether that is outside the project, and its log */
  static final class Destination {
    private final File project;
    private final String given;
    final Path file;
    final boolean outside;
    private final boolean confirmed;

    Destination(File project, String given, Path file, boolean outside, JsonNode args) {
      this.project = project;
      this.given = given;
      this.file = file;
      this.outside = outside;
      this.confirmed = args.path("confirm").asBoolean(false);
    }

    /* Outside the project without confirm: what it would write, nothing downloaded nor copied for it; else null */
    ObjectNode preview() throws IOException {
      ObjectNode preview = preview("Nothing was downloaded and no copy was made for it");
      if (preview != null) preview.put("downloaded", false);
      return preview;
    }

    /* The same for another tool: what was not done yet, in its words */
    ObjectNode preview(String nothingDone) throws IOException {
      if (!outside || confirmed) return null;
      ObjectNode preview = mapper.createObjectNode();
      preview.put("confirmed", false);
      preview.put("outsideProject", true);
      preview.put("dest", given);
      preview.put("wouldWrite", file.toString());
      if (Files.isSymbolicLink(file)) {
        preview.put("replacesLink", file + " -> " + Files.readSymbolicLink(file) + " (the link is replaced, not what it points to)");
      } else if (Files.exists(file)) {
        preview.putObject("replaces").put("bytes", Files.size(file))
            .put("modified", new Timestamp(Files.getLastModifiedTime(file).toMillis()).toString().replaceAll("\\.\\d+$", ""));
      }
      Path missing = file.getParent();
      while (missing.getParent() != null && !Files.exists(missing.getParent())) missing = missing.getParent();
      if (!Files.exists(missing)) preview.put("createsFolder", missing.toString());
      preview.put("next", nothingDone + ": " + file + " is outside the project folder "
          + project.getAbsolutePath() + ". Show the user where it would write (and what it replaces); if they agree, call "
          + "again with confirm: true.");
      return preview;
    }

    /*
     * Still as it was worked out: its folder the same with links followed, no .git or key folder (also by the real name
     * of a file there: Windows' short and dotted names), and a file or nothing there
     */
    private void check() throws IOException {
      if (!file.getParent().equals(resolved(file.getParent()))) {
        throw new IOException(file.getParent() + " changed since it was checked: nothing is written there");
      }
      refuseUnsafe(file);
      if (!Files.exists(file, LinkOption.NOFOLLOW_LINKS)) return;
      refuseUnsafe(file.toRealPath(LinkOption.NOFOLLOW_LINKS));
      if (Files.isDirectory(file)) throw new IllegalArgumentException("Refused: a folder is there, not a file: " + file);
      if (!Files.isRegularFile(file, LinkOption.NOFOLLOW_LINKS) && !Files.isSymbolicLink(file)) {
        throw new IllegalArgumentException("Refused: what is there is not a file: " + file);
      }
    }

    /* Its folders made, checked before and after: outside unconfirmed, or links changed since, write nothing */
    private void prepare() throws IOException {
      if (outside && !confirmed) {
        throw new IllegalArgumentException("'dest' is outside the project folder " + project.getAbsolutePath() + ": " + given
            + " (confirm: true writes there, after the user agreed)");
      }
      check();
      File folder = file.getParent().toFile();
      if (!folder.isDirectory() && !folder.mkdirs()) throw new IOException("Cannot create " + folder);
      check();
    }

    /* content into the file, through a new file next to it moved over it: never half a file under its name */
    ObjectNode write(byte[] content) throws Exception {
      prepare();
      boolean replaced = Files.exists(file, LinkOption.NOFOLLOW_LINKS);
      File partial = DataFetch.partialFile(file.getParent().toFile(), ".mc-write-");
      try {
        Files.write(partial.toPath(), content);
        check();
        Files.move(partial.toPath(), file, StandardCopyOption.REPLACE_EXISTING);
      } finally {
        partial.delete();
      }
      ObjectNode result = mapper.createObjectNode();
      where(result);
      result.put("bytes", content.length);
      result.put("sha256", Utilities.sha256Hex(content));
      if (replaced) result.put("replaced", true);
      return result;
    }

    /* Where it went: localPath, and the project-relative file or outsideProject */
    void where(ObjectNode result) throws IOException {
      result.put("localPath", file.toString());
      if (outside) result.put("outsideProject", true);
      else result.put("file", real(project).relativize(file).toString().replace('\\', '/'));
    }

    /*
     * A confirmed download outside the project: one JSON line in .mc/downloads.log, only when .mc is in the project
     * and that file is no link (a link there is not followed into another file)
     */
    void log(String fromKey, String from, ObjectNode result) {
      if (!outside) return;
      try {
        ObjectNode line = mapper.createObjectNode();
        line.put("time", OffsetDateTime.now().withNano(0).toString());
        line.put(fromKey, from);
        line.put("localPath", result.path("localPath").asText());
        line.put("bytes", result.path("bytes").asLong());
        line.put("sha256", result.path("sha256").asText());
        Path mc = project.toPath().resolve(".mc");
        if (!Files.exists(mc, LinkOption.NOFOLLOW_LINKS)) Files.createDirectories(mc);
        Path log = mc.toRealPath().resolve("downloads.log");
        if (!log.startsWith(real(project))) throw new IOException(mc + " leads out of the project");
        refuseUnsafe(log);
        Files.write(log, (mapper.writeValueAsString(line) + System.lineSeparator()).getBytes(StandardCharsets.UTF_8),
            StandardOpenOption.CREATE, StandardOpenOption.APPEND, LinkOption.NOFOLLOW_LINKS);
      } catch (IOException | IllegalArgumentException e) {
        logger.warn("The download to {} went fine; .mc/downloads.log could not be written: {}", file, e.getMessage());
      }
    }
  }

  /* path on the IBM i into to's file on this PC, its folders made */
  private static ObjectNode download(String path, Destination to, Source source) throws Exception {
    long[] remote = source.stat(path);
    if (remote == null) throw new IllegalArgumentException(path + " is not a stream file on the IBM i (or this user cannot see it)");
    if (remote[0] > MAX_BYTES) throw new IllegalArgumentException(path + " is larger than 512 MB");

    to.prepare();
    File target = to.file.toFile();
    boolean replaced = Files.exists(to.file, LinkOption.NOFOLLOW_LINKS);
    /* into a new file next to the target, then moved over it: a failed copy never leaves half a file under its name */
    File partial = DataFetch.partialFile(target.getParentFile(), ".mc-download-");
    try {
      source.get(path, partial);
      if (partial.length() != remote[0]) {
        throw new IllegalStateException("The download of " + path + " did not complete: " + partial.length() + " of "
            + remote[0] + " bytes");
      }
      to.check();  // what is there may have changed during the download
      Files.move(partial.toPath(), to.file, StandardCopyOption.REPLACE_EXISTING);
    } finally {
      partial.delete();
    }
    ObjectNode result = mapper.createObjectNode();
    result.put("downloaded", true);
    result.put("path", path);
    result.put("bytes", target.length());
    result.put("sha256", FileUpload.sha256(target));
    result.put("modified", new Timestamp(remote[1] * 1000L).toString().replaceAll("\\.0$", ""));
    if (to.outside) result.put("outsideProject", true);
    else result.put("file", real(to.project).relativize(to.file).toString().replace('\\', '/'));
    result.put("localPath", to.file.toString());
    if (replaced) result.put("replaced", true);
    result.put("note", "Byte for byte: no CCSID conversion (an EBCDIC file stays EBCDIC)");
    return result;
  }

  /* The path with every symbolic link followed (getCanonicalFile does not follow them on Windows) */
  private static Path real(File file) throws IOException {
    return file.toPath().toAbsolutePath().toRealPath();
  }

  /*
   * <project>/.mc/results, created if needed; refused, before anything is made, when a symbolic link leads it out of
   * the project or into a .git or a key folder
   */
  static File resultsFolder(File project) throws IOException {
    File results = new File(project, ".mc/results");
    Path planned = resolved(results.getAbsoluteFile().toPath());
    if (planned == null || !planned.startsWith(real(project))) {
      throw new IOException(results + " leads out of the project (to " + planned + "): nothing is written there");
    }
    refuseUnsafe(planned);
    if (!results.isDirectory() && !results.mkdirs()) throw new IOException("Cannot create " + results);
    File real = real(results).toFile();
    if (!real.toPath().startsWith(real(project))) {
      throw new IOException(results + " leads out of the project (to " + real + "): nothing is written there");
    }
    return real;
  }

  /* Over SSH: the session's SFTP channel */
  static Source over(SshTarget ssh) {
    return new Source() {
      @Override public long[] stat(String path) throws Exception {
        SftpATTRS a = ssh.stat(path);
        return a == null || a.isDir() ? null : new long[] { a.getSize(), a.getMTime() };
      }
      @Override public void get(String path, File local) throws Exception {
        ssh.download(path, local);
      }
    };
  }

  /* Over the host servers (JT400): the file server, read without conversion */
  static Source over(AS400 system) {
    return new Source() {
      @Override public long[] stat(String path) throws Exception {
        IFSFile f = new IFSFile(system, path);
        return f.exists() && f.isFile() ? new long[] { f.length(), f.lastModified() / 1000 } : null;
      }
      @Override public void get(String path, File local) throws Exception {
        try (InputStream in = new IFSFileInputStream(system, path, IFSFileInputStream.SHARE_ALL);
             OutputStream out = new FileOutputStream(local)) {
          byte[] buffer = new byte[64 * 1024];
          int n;
          while ((n = in.read(buffer)) > 0) out.write(buffer, 0, n);
        }
      }
    };
  }
}
