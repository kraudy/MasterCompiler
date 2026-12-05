package com.github.kraudy.compiler;

import java.io.File;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.security.SecureRandom;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.SQLTimeoutException;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.HashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.TreeSet;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.SerializationFeature;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;

/*
 * --download LIB/OBJ[+OBJ...][:TYPE...][,...] -o <folder>: each item (its objects' *MODULE, *PGM and *SRVPGM, or the
 * types named; OBJ may be a generic name ORD* or *ALL) goes into a save file on the IBM i (SAVOBJ, the objects' save
 * history left as it is), the save file comes down over SFTP as <folder>/<LIB>_<OBJ>.savf and is deleted there. The save file is the raw object as IBM i stores it, for offline
 * analysis or a CI artifact; it restores with RSTOBJ. The download_object tool saves the same way in MC's job, into
 * QTEMP (staging).
 */
final class ObjectDownload {
  private static final Logger logger = LoggerFactory.getLogger(ObjectDownload.class);
  private static final Pattern NAME = Pattern.compile("[A-Z0-9_#@$]{1,10}");
  /* What SAVOBJ's OBJ takes: a name, a generic name (ORD*) or *ALL */
  private static final Pattern OBJECT = Pattern.compile("\\*ALL|[A-Z0-9_#@$]{1,9}\\*|[A-Z0-9_#@$]{1,10}");
  /* LIB/OBJ[+OBJ...], then object types: :FILE:DTAARA (the * is optional); SAVOBJ refuses a type it does not know */
  private static final Pattern ITEM = Pattern.compile("([^/:]*)/([^/:]*)((?::\\*?[A-Z]{3,9})*)");
  static final int MAX_OBJECTS = 300;  // SAVOBJ's OBJ list
  private static final int MAX_NAME_PART = 60;  // of the file name: a longer object list is cut and told apart by a hash
  private static final String WORK_LIBRARY = "QGPL";
  static final String DEFAULT_TYPES = "*MODULE *PGM *SRVPGM";
  static final int SAVF_RECORD_BYTES = 528;
  /* download_object's dataCompression: SAVOBJ's DTACPR values (*NO: the same bytes for the same objects) */
  static final List<String> COMPRESSION = Arrays.asList("*NO", "*YES", "*LOW", "*MEDIUM", "*HIGH", "*DEV");

  static final class Item {
    final String library;
    final List<String> objects;
    final Set<String> types;  // sorted, without the *; empty: DEFAULT_TYPES

    Item(String library, List<String> objects, Set<String> types) {
      this.library = library;
      this.objects = objects;
      this.types = types;
    }

    /* LIB/OBJ, LIB/A+B */
    String label() {
      return library + "/" + String.join("+", objects);
    }

    String objectTypes() {
      if (types.isEmpty()) return DEFAULT_TYPES;
      StringBuilder list = new StringBuilder();
      for (String type : types) list.append(list.length() == 0 ? "*" : " *").append(type);
      return list.toString();
    }

    /*
     * LIB_OBJ.savf, LIB_A+B.savf, LIB_-ALL.savf / LIB_ORD-.savf (a * is - in a file name); with types
     * LIB_OBJ.DTAARA.FILE.savf: '.', '+' and '-' are in no name MC takes, so no other item gets this name
     */
    String fileName() {
      String part = String.join("+", objects).replace('*', '-');
      if (part.length() > MAX_NAME_PART) {
        part = part.substring(0, MAX_NAME_PART - 20) + "-" + objects.size() + "-" + sha256Prefix(part);
      }
      StringBuilder name = new StringBuilder(library).append('_').append(part);
      for (String type : types) name.append('.').append(type);
      return name.append(".savf").toString();
    }

    /* Into the save file, leaving the object's save history (last save date) as it is */
    String saveCommand(String saveFile) {
      return "SAVOBJ OBJ(" + String.join(" ", objects) + ") LIB(" + library + ") DEV(*SAVF) SAVF(" + saveFile + ") OBJTYPE(" + objectTypes()
          + ") UPDHST(*NO) CLEAR(*ALL)";
    }
  }

  private ObjectDownload() {}

  /* download_object's eachObject: every entry of 'objects' into its own save file, as --download does */
  static final String EACH = "eachObject";
  private static final ObjectMapper mapper = new ObjectMapper().enable(SerializationFeature.INDENT_OUTPUT);

  /* One download_object call, as the server runs it: a tool result */
  interface Call {
    ObjectNode run(ObjectNode args) throws Exception;
  }

  /* eachObject's request: the entries as given (names checked) and what every part is besides its object */
  static final class Each {
    final List<Item> entries;
    final ObjectNode template;  // the arguments without objects, type and eachObject; dest a folder
    final String folder;        // dest, a folder ending in /, or null: .mc/results/

    Each(List<Item> entries, ObjectNode template, String folder) {
      this.entries = entries;
      this.template = template;
      this.folder = folder;
    }
  }

  /*
   * eachObject: true: every object the entries of 'objects' name (LIB/OBJ, any library; a generic name or *ALL is
   * each of its objects) of the types asked (default DEFAULT_TYPES) into its own save file, all into dest (a folder)
   * or .mc/results/; null without it. Names are checked here, before anything runs; found() says which objects there are.
   */
  static Each each(JsonNode args) {
    if (!args.path(EACH).asBoolean(false)) return null;
    if (!args.path("objects").isArray() || args.get("objects").size() == 0 || args.has("object") || args.has("name")) {
      throw new IllegalArgumentException("eachObject: true takes 'objects' (LIB/OBJ each, of any library), each object saved into "
          + "its own save file LIB_OBJ.savf; not 'object' nor 'name'");
    }
    if (args.get("objects").size() > MAX_OBJECTS) throw new IllegalArgumentException("eachObject takes up to " + MAX_OBJECTS + " objects");
    String types = args.path("type").asText("").trim().replaceAll("[\\s,:]+", ":");
    Set<String> seen = new LinkedHashSet<String>();
    List<Item> entries = new ArrayList<Item>();
    for (JsonNode entry : args.get("objects")) {
      String object = entry.asText("").trim().toUpperCase(Locale.ROOT);
      if (seen.add(object)) entries.add(item(object + (types.isEmpty() ? "" : ":" + types), "'objects'"));
    }
    ObjectNode template = (ObjectNode) args.deepCopy();
    template.remove(Arrays.asList(EACH, "objects", "type"));
    String folder = null;
    if (template.hasNonNull("dest")) {
      String dest = template.remove("dest").asText("");
      folder = dest.endsWith("/") || dest.endsWith("\\") ? dest : dest + "/";
    }
    return new Each(entries, template, folder);
  }

  /*
   * The objects there are of each entry, as "LIB/OBJ *TYPE" (OBJECT_STATISTICS: a generic name or *ALL is each object
   * it matches), and the entries with none in notFound (with why); throws when there are more than MAX_OBJECTS
   */
  static ObjectNode found(Connection connection, Each request) throws SQLException {
    ObjectNode answer = mapper.createObjectNode();
    Set<String> objects = new LinkedHashSet<String>();  // one object once, though two entries name it
    ArrayNode notFound = mapper.createArrayNode();
    try (PreparedStatement ps = connection.prepareStatement("SELECT TRIM(OBJNAME), TRIM(OBJTYPE) FROM "
        + "TABLE(QSYS2.OBJECT_STATISTICS(?, ?, OBJECT_NAME => ?)) X ORDER BY OBJNAME, OBJTYPE")) {
      ps.setQueryTimeout(60);
      for (Item entry : request.entries) {
        String types = entry.types.contains("ALL") ? "*ALL" : entry.objectTypes();
        for (String name : entry.objects) {
          int matched;
          try {
            matched = objects(ps, entry.library, types, name, objects);
          } catch (SQLException e) {
            notFound.add(entry.library + "/" + name + " " + types + ": " + e.getMessage());
            continue;
          }
          if (matched == 0) notFound.add(entry.library + "/" + name + " " + types + ": no such object");
        }
      }
    }
    ArrayNode list = answer.putArray("objects");
    for (String object : objects) list.add(object);
    answer.set("notFound", notFound);
    return answer;
  }

  /*
   * The objects a name (generic ORD* and *ALL too: OBJECT_STATISTICS takes them) has of the types, added to objects as
   * "LIB/OBJ *TYPE"; how many matched. Where it does not take a generic name (an error that is not a timeout, a
   * cancel or a lost connection): the library's objects that start so. Reading stops past MAX_OBJECTS
   */
  private static int objects(PreparedStatement ps, String library, String types, String name, Set<String> objects)
      throws SQLException {
    String prefix = name.endsWith("*") && !name.equals("*ALL") ? name.substring(0, name.length() - 1) : null;
    try {
      return objects(ps, library, types, name, null, objects);
    } catch (SQLException e) {
      if (prefix == null || !notTaken(e)) throw e;
      return objects(ps, library, types, "*ALL", prefix, objects);
    }
  }

  /* An error that a retry with *ALL would not help: a timeout (57014), a cancel or a lost connection (08...) */
  private static boolean notTaken(SQLException e) {
    String state = e.getSQLState() == null ? "" : e.getSQLState();
    return !(e instanceof SQLTimeoutException) && !state.startsWith("57") && !state.startsWith("08") && !state.equals("HY008");
  }

  private static int objects(PreparedStatement ps, String library, String types, String name, String prefix,
      Set<String> objects) throws SQLException {
    ps.setString(1, library);
    ps.setString(2, types);
    ps.setString(3, name);
    int matched = 0;
    List<String> added = new ArrayList<String>();  // taken back when the query fails half way
    try (ResultSet rs = ps.executeQuery()) {
      while (rs.next()) {
        if (prefix != null && !rs.getString(1).startsWith(prefix)) continue;
        matched++;
        String object = library + "/" + rs.getString(1) + " " + rs.getString(2);
        if (objects.add(object)) added.add(object);
        if (objects.size() > MAX_OBJECTS) {
          throw new IllegalArgumentException("eachObject saves up to " + MAX_OBJECTS + " objects, a save file each; "
              + library + "/" + name + " makes more: give fewer, or download them in one save file without eachObject");
        }
      }
    } catch (SQLException e) {
      objects.removeAll(added);  // only this query's: what another entry found stays
      throw e;
    }
    return matched;
  }

  /*
   * A download_object call per object found ("LIB/OBJ *TYPE"), with its own type: LIB_OBJ.savf, or LIB_OBJ.TYPE.savf
   * when that name is there with several of the types; two objects that would get one file name (any case: Windows)
   * are refused before anything runs
   */
  static List<ObjectNode> parts(Each request, JsonNode found) {
    Map<String, Integer> types = new HashMap<String, Integer>();  // LIB/OBJ -> how many of its types are asked
    for (JsonNode object : found.path("objects")) types.merge(object.asText().split(" ")[0], 1, Integer::sum);
    Map<String, String> files = new HashMap<String, String>();  // a file name (any case) -> the object it is for
    List<ObjectNode> parts = new ArrayList<ObjectNode>();
    for (JsonNode object : found.path("objects")) {
      String[] named = object.asText().split(" ");
      String[] lib = named[0].split("/");
      String type = named[1].replace("*", "");
      Set<String> own = types.get(named[0]) > 1 ? Collections.singleton(type) : Collections.<String>emptySet();
      String file = new Item(lib[0], Collections.singletonList(lib[1]), new TreeSet<String>(own)).fileName();
      String other = files.put(file.toLowerCase(Locale.ROOT), object.asText());
      if (other != null) {
        throw new IllegalArgumentException(other + " and " + object.asText() + " would both be " + file + ": download one of them "
            + "on its own call with name");
      }
      ObjectNode one = request.template.deepCopy();
      one.put("object", named[0]).put("type", named[1]);
      if (request.folder != null) one.put("dest", request.folder + file);
      else one.put("name", file);
      parts.add(one);
    }
    return parts;
  }

  /*
   * The parts of an eachObject call, one after the other over the same connection: outside the project unconfirmed,
   * one preview of every file and nothing run; else each saved, and the ones that failed said (isError when none came)
   */
  static ObjectNode each(List<ObjectNode> parts, JsonNode notFound, File project, Call one) throws Exception {
    ArrayNode would = mapper.createArrayNode();
    ArrayNode replaces = mapper.createArrayNode();
    String outside = null;
    for (ObjectNode part : parts) {
      FileDownload.Destination to = FileDownload.destination(part, project);
      if (to.preview() == null) continue;
      outside = to.file.getParent().toString();
      would.add(to.file.toString());
      if (Files.exists(to.file, LinkOption.NOFOLLOW_LINKS)) replaces.add(to.file.toString());
    }
    ObjectNode answer = mapper.createObjectNode();
    if (notFound.size() > 0) answer.set("notFound", notFound);
    if (outside != null) {
      answer.put("confirmed", false).put("downloaded", false).put("outsideProject", true);
      answer.set("wouldWrite", would);
      if (replaces.size() > 0) answer.set("replaces", replaces);
      answer.put("next", "Nothing was saved nor downloaded: " + outside + " is outside the project folder " + project.getAbsolutePath()
          + ". Show the user where the save files would go (and what they replace); if they agree, call again with confirm: true.");
      return result(answer, false);
    }
    ArrayNode saved = answer.putArray("saved");
    ArrayNode failed = answer.putArray("failed");
    for (ObjectNode part : parts) {
      ObjectNode r = one.run(part);
      String text = r.path("content").path(0).path("text").asText("");
      if (r.path("isError").asBoolean(false)) failed.add(part.path("object").asText() + ": " + text);
      else saved.add(mapper.readTree(text));
    }
    answer.put("next", saved.size() + " of " + parts.size() + " save files came down, one per object"
        + (failed.size() > 0 ? "; failed lists the others with why" : "")
        + (notFound.size() > 0 ? "; notFound: what is not there (nothing was saved for it)" : "") + ".");
    return result(answer, saved.size() == 0);
  }

  private static ObjectNode result(ObjectNode answer, boolean isError) throws Exception {
    ObjectNode result = mapper.createObjectNode();
    result.putArray("content").addObject().put("type", "text").put("text", mapper.writeValueAsString(answer));
    result.put("isError", isError);
    return result;
  }

  /* LIB/OBJ[:TYPE...] items, names checked (they end up in a command); throws IllegalArgumentException */
  static List<Item> parse(String selection) {
    List<Item> items = new ArrayList<Item>();
    for (String part : selection.split(",")) items.add(item(part, "--download"));
    return items;
  }

  static Item item(String text, String what) {
    Matcher m = ITEM.matcher(text.trim().toUpperCase(Locale.ROOT));
    List<String> objects = m.matches() ? new ArrayList<String>(new LinkedHashSet<String>(Arrays.asList(m.group(2).split("\\+", -1))))
        : Collections.<String>emptyList();
    boolean named = !objects.isEmpty() && objects.size() <= MAX_OBJECTS;
    for (String object : objects) named &= OBJECT.matcher(object).matches();
    if (!named || !NAME.matcher(m.group(1)).matches()) {
      throw new IllegalArgumentException(what + " needs LIB/OBJ (names of up to 10 letters, digits, _ # @ $; a generic "
          + "name ORD* or *ALL; up to " + MAX_OBJECTS + " joined by +), optionally with object types, e.g. "
          + "MYLIB/CUST:FILE:DTAARA or MYLIB/A+B: " + text.trim());
    }
    Set<String> types = new TreeSet<String>();
    for (String type : m.group(3).split(":")) if (!type.isEmpty()) types.add(type.replace("*", ""));
    return new Item(m.group(1), objects, types);
  }

  /*
   * download_object's 'object' (LIB/OBJ, LIB/ORD*, LIB/*ALL) or 'objects' (LIB/OBJ each, one library: they go into
   * one save file), and 'type' ("*FILE", or several: "*FILE *DTAARA")
   */
  static Item item(JsonNode args) {
    String types = args.path("type").asText("").trim().replaceAll("[\\s,:]+", ":");
    return item(objectText(args) + (types.isEmpty() ? "" : ":" + types), args.has("objects") ? "'objects'" : "'object'");
  }

  /* 'object' as it is, or 'objects' as LIB/A+B */
  private static String objectText(JsonNode args) {
    if (!args.has("objects")) return args.path("object").asText("");
    if (args.has("object") || !args.get("objects").isArray() || args.get("objects").size() == 0) {
      throw new IllegalArgumentException("Give 'object' (LIB/OBJ) or 'objects' (a list of LIB/OBJ in one library), not both");
    }
    String library = null;
    List<String> names = new ArrayList<String>();
    for (JsonNode entry : args.get("objects")) {
      String[] parts = entry.asText("").trim().toUpperCase(Locale.ROOT).split("/", -1);
      if (parts.length != 2) throw new IllegalArgumentException("'objects' holds LIB/OBJ names: " + entry.asText(""));
      if (library != null && !library.equals(parts[0])) {
        throw new IllegalArgumentException("'objects' are saved from one library into one save file: " + library + " and " + parts[0]);
      }
      library = parts[0];
      names.add(parts[1]);
    }
    return library + "/" + String.join("+", names);
  }

  /*
   * download_object, in MC's job: saved into a save file in QTEMP (no library of the user's is written; it goes with
   * the job), sized so that it stops at the download limit, then copied byte for byte into the stream file 'into'
   */
  static FileDownload.Staging staging(JsonNode args, String into) {
    Item item = item(args);
    String saveFile = saveFileName();
    String qualified = "QTEMP/" + saveFile;
    return new FileDownload.Staging(Arrays.asList(
        "CRTSAVF FILE(" + qualified + ") MAXRCDS(" + FileDownload.MAX_BYTES / SAVF_RECORD_BYTES + ")",
        item.saveCommand(qualified) + compression(args),
        "CPYTOSTMF FROMMBR('/QSYS.LIB/QTEMP.LIB/" + saveFile + ".FILE') TOSTMF('" + FileDownload.clText(into) + "') STMFOPT(*REPLACE)"),
        "DLTF FILE(" + qualified + ")",
        "object", item.label() + " " + item.objectTypes(), item.fileName(),
        "Saved on the IBM i with SAVOBJ ... UPDHST(*NO) (the object's save history is unchanged) into a save file in "
        + "QTEMP, copied into a stream file and downloaded byte for byte; both copies were deleted. RSTOBJ restores it "
        + "(on the IBM i: CPYFRMSTMF into a save file first)");
  }

  /* " DTACPR(*NO)" for dataCompression, empty without it (SAVOBJ's default) */
  static String compression(JsonNode args) {
    if (!args.hasNonNull("dataCompression")) return "";
    String value = args.get("dataCompression").asText("").trim().toUpperCase(Locale.ROOT);
    if (!value.startsWith("*")) value = "*" + value;
    if (!COMPRESSION.contains(value)) throw new IllegalArgumentException("'dataCompression' is one of " + COMPRESSION + " (SAVOBJ DTACPR)");
    return " DTACPR(" + value + ")";
  }

  /* The first 12 hex digits of the text's SHA-256: tells two long object lists apart in a file name */
  static String sha256Prefix(String text) {
    try {
      byte[] digest = MessageDigest.getInstance("SHA-256").digest(text.getBytes(StandardCharsets.UTF_8));
      StringBuilder hex = new StringBuilder();
      for (int i = 0; i < 6; i++) hex.append(String.format("%02x", digest[i]));
      return hex.toString();
    } catch (NoSuchAlgorithmException e) {
      throw new IllegalStateException(e);
    }
  }

  /* MC plus 8 random hex digits: a save file name no one else uses */
  static String saveFileName() {
    byte[] random = new byte[4];
    new SecureRandom().nextBytes(random);
    StringBuilder hex = new StringBuilder("MC");
    for (byte b : random) hex.append(String.format("%02X", b));
    return hex.toString();
  }

  /* Exit code: 0 when every object came down */
  static int run(ArgParser parser) throws Exception {
    List<Item> items = parse(parser.getDownload());
    Code4iConfig code4i = MasterCompiler.code4i(parser);
    SshTarget.Key key = SshTarget.Key.of(parser, code4i);
    key.validateExplicit();
    SignOnGuard.Target target = MasterCompiler.sshSignOnTarget(parser, new File("."), code4i, key);
    if (target == null) throw new IllegalArgumentException("--download brings objects to this PC over SSH; on the IBM i itself use SAVOBJ");
    SshTarget.Port port = SshTarget.Port.of(parser, code4i);
    String workLibrary = parser.getCurlib() != null ? parser.getCurlib().trim().toUpperCase(Locale.ROOT)
        : code4i != null && code4i.currentLibrary != null ? code4i.currentLibrary.toUpperCase(Locale.ROOT) : WORK_LIBRARY;
    if (!NAME.matcher(workLibrary).matches()) throw new IllegalArgumentException("--curlib is not a library name: " + workLibrary);
    File folder = new File(parser.getOutputFile() != null ? parser.getOutputFile() : ".");

    SshTarget ssh;
    try {
      ssh = SignOnGuard.signOn(target, () -> SshTarget.connect(target.host, port.number, target.user, target.password, key));
    } catch (SignOnGuard.Blocked blocked) {
      logger.error(blocked.getMessage());
      return 1;
    }
    ssh.warnIfPassword();
    int failed = 0;
    try {
      for (Item item : items) {
        try {
          File saved = download(ssh, item, workLibrary, folder);
          logger.info("{} saved in {} ({} bytes)", item.label(), saved.getPath(), saved.length());
        } catch (Exception e) {
          failed++;
          logger.error("{} was not downloaded: {}", item.label(), oneLine(e.getMessage()));
        }
      }
    } finally {
      ssh.close();
    }
    return failed == 0 ? 0 : 1;
  }

  private static File download(SshTarget ssh, Item item, String workLibrary, File folder) throws Exception {
    String savf = saveFileName();
    String qualified = workLibrary + "/" + savf;
    File local = new File(folder, item.fileName());
    ssh.exec("system " + SshTarget.quote("CRTSAVF FILE(" + qualified + ")"));
    try {
      ssh.exec("system " + SshTarget.quote(item.saveCommand(qualified)));
      ssh.download("/QSYS.LIB/" + workLibrary + ".LIB/" + savf + ".FILE", local);
    } finally {
      ssh.execQuiet("system " + SshTarget.quote("DLTF FILE(" + qualified + ")"));
    }
    return local;
  }

  private static String oneLine(String message) {
    if (message == null) return "no message";
    int end = message.indexOf('\n');
    return end < 0 ? message : message.substring(0, end) + " | " + message.substring(end + 1).trim().replace('\n', ' ');
  }
}
