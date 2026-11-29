package com.github.kraudy.compiler;

import java.io.File;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.nio.file.attribute.BasicFileAttributes;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.time.LocalDateTime;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.stream.Stream;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.SerializationFeature;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;

import io.github.theprez.dotenv_ibmi.IBMiDotEnv;

/*
 * inventory: what a library holds (objects with their creation time and owner, source members with their creation
 * and change times) and what an IFS folder holds (files and folders), saved by name in .mc/inventory/. clean since:
 * that name deletes only what is new (or created again) since: what hooks (CRTDUPOBJ, CRTDTAARA), called programs and
 * dumps left, not only what MC's builds made. What existed before and was created again or changed (an EVFEVENT
 * member a compile rewrote) is said as such. Folders are listed where MC runs on the IBM i (over SSH), without
 * following symbolic links.
 */
final class Inventory {
  static final String FOLDER = ".mc/inventory";
  static final int MAX_FILES = 5000;
  static final String NO_LIBRARY = "*NONE";  // library: only the IFS folder
  static final int PAGE = 200;               // entries per list in an answer (the saved inventory has all)
  /* The lists of an inventory or a diff, and where each is in it */
  static final String[][] LISTS = { { "objects" }, { "members" }, { "changedMembers" }, { "ifs", "files" }, { "ifs", "folders" },
      { "files" }, { "folders" } };
  private static final ObjectMapper mapper = new ObjectMapper().enable(SerializationFeature.INDENT_OUTPUT);

  /* object type -> the command that deletes it (%s: LIB/NAME); a type without one is listed, not deleted */
  static final Map<String, String> DELETE = new HashMap<String, String>();
  static {
    String[][] commands = {
      { "*PGM", "DLTPGM PGM(%s)" }, { "*SRVPGM", "DLTSRVPGM SRVPGM(%s)" }, { "*MODULE", "DLTMOD MODULE(%s)" },
      { "*FILE", "DLTF FILE(%s)" }, { "*DTAARA", "DLTDTAARA DTAARA(%s)" }, { "*DTAQ", "DLTDTAQ DTAQ(%s)" },
      { "*USRSPC", "DLTUSRSPC USRSPC(%s)" }, { "*USRIDX", "DLTUSRIDX USRIDX(%s)" }, { "*USRQ", "DLTUSRQ USRQ(%s)" },
      { "*BNDDIR", "DLTBNDDIR BNDDIR(%s)" }, { "*CMD", "DLTCMD CMD(%s)" }, { "*MSGF", "DLTMSGF MSGF(%s)" },
      { "*PNLGRP", "DLTPNLGRP PNLGRP(%s)" }, { "*MENU", "DLTMNU MENU(%s)" }, { "*SQLPKG", "DLTSQLPKG SQLPKG(%s)" },
      { "*JOBD", "DLTJOBD JOBD(%s)" }, { "*OUTQ", "DLTOUTQ OUTQ(%s)" }, { "*DTADCT", "DLTDTADCT DTADCT(%s)" },
      { "*SRCF", "DLTF FILE(%s)" }, { "*QRYDFN", "DLTQRY QRY(%s)" }, { "*CRQD", "DLTCRQD CRQD(%s)" },
    };
    for (String[] c : commands) DELETE.put(c[0], c[1]);
  }

  private Inventory() {}

  /* Now: the library's objects and source members (none for a null library), and the folder's files when one is given */
  static ObjectNode take(Connection c, String library, String folder) throws Exception {
    ObjectNode inv = mapper.createObjectNode();
    inv.put("taken", LocalDateTime.now().withNano(0).toString());
    if (library == null) {
      if (folder != null) inv.set("ifs", files(folder));
      return inv;
    }
    inv.put("library", library);
    ArrayNode objects = inv.putArray("objects");
    try (PreparedStatement ps = c.prepareStatement("SELECT OBJNAME, OBJTYPE, COALESCE(OBJATTRIBUTE, ''), OBJOWNER, "
        + "VARCHAR(OBJCREATED) FROM TABLE(QSYS2.OBJECT_STATISTICS(?, '*ALL')) X ORDER BY OBJTYPE, OBJNAME")) {
      ps.setString(1, library);
      try (ResultSet rs = ps.executeQuery()) {
        while (rs.next()) {
          objects.addObject().put("name", rs.getString(1).trim()).put("type", rs.getString(2).trim())
              .put("attribute", rs.getString(3).trim()).put("owner", rs.getString(4).trim()).put("created", rs.getString(5));
        }
      }
    }
    ArrayNode members = inv.putArray("members");
    try (PreparedStatement ps = c.prepareStatement("SELECT P.SYSTEM_TABLE_NAME, P.SYSTEM_TABLE_MEMBER, "
        + "VARCHAR(P.CREATE_TIMESTAMP), VARCHAR(P.LAST_CHANGE_TIMESTAMP) FROM QSYS2.SYSPARTITIONSTAT P JOIN QSYS2.SYSTABLES T ON T.SYSTEM_TABLE_SCHEMA = "
        + "P.SYSTEM_TABLE_SCHEMA AND T.SYSTEM_TABLE_NAME = P.SYSTEM_TABLE_NAME WHERE P.SYSTEM_TABLE_SCHEMA = ? AND "
        + "T.FILE_TYPE = 'S' ORDER BY 1, 2")) {
      ps.setString(1, library);
      try (ResultSet rs = ps.executeQuery()) {
        while (rs.next()) {
          members.addObject().put("file", rs.getString(1).trim()).put("member", rs.getString(2).trim()).put("created", rs.getString(3))
              .put("changed", rs.getString(4));
        }
      }
    }
    if (folder != null) inv.set("ifs", files(folder));
    return inv;
  }

  /* The folder's files and folders below it (not following symbolic links), at most MAX_FILES of each; only where MC runs on the IBM i */
  static ObjectNode files(String folder) throws IOException {
    if (!IBMiDotEnv.isIBMi()) {
      throw new IllegalArgumentException("'ifs' is listed by MasterCompiler on the IBM i (the server with --ssh): this "
          + "one runs on the PC");
    }
    if (!folder.startsWith("/") || folder.trim().equals("/")) throw new IllegalArgumentException("'ifs' is an absolute folder, not /");
    Path root = Paths.get(folder).toRealPath();
    ObjectNode ifs = mapper.createObjectNode();
    ifs.put("folder", root.toString());
    ArrayNode files = ifs.putArray("files");
    ArrayNode folders = ifs.putArray("folders");
    try (Stream<Path> walk = Files.walk(root)) {  // walk does not follow links unless asked
      for (Path p : (Iterable<Path>) walk::iterator) {
        BasicFileAttributes a = Files.readAttributes(p, BasicFileAttributes.class, LinkOption.NOFOLLOW_LINKS);
        if (p.equals(root)) continue;
        ArrayNode list = a.isDirectory() ? folders : files;
        if (list.size() >= MAX_FILES) {
          ifs.put("truncated", true);
          break;
        }
        ObjectNode f = list.addObject().put("path", p.toString());
        if (!a.isDirectory()) f.put("size", a.size());
        f.put("modified", a.lastModifiedTime().toInstant().getEpochSecond());
        if (!a.isDirectory()) f.put("link", a.isSymbolicLink());
        try {
          f.put("owner", Files.getOwner(p, LinkOption.NOFOLLOW_LINKS).getName());
        } catch (Exception unknown) { /* no owner on this file system */ }
      }
    }
    return ifs;
  }

  /*
   * What is in 'now' and not in 'before', or there again with another creation time (existedBefore: that time);
   * members there before that changed since (changedMembers); folders, when 'before' listed them
   */
  static ObjectNode diff(JsonNode before, JsonNode now) {
    ObjectNode d = mapper.createObjectNode();
    ArrayNode incomplete = mapper.createArrayNode();  // why an empty list may not mean nothing is new
    if (before.path("ifs").path("truncated").asBoolean(false)) incomplete.add("the inventory's folder listing stopped at " + MAX_FILES);
    if (now.path("ifs").path("truncated").asBoolean(false) && !now.has("rootChanged")) incomplete.add("the folder now has over " + MAX_FILES + " files or folders");
    if (now.has("rootChanged")) incomplete.add(now.path("rootChanged").asText());
    if (incomplete.size() > 0) d.set("incomplete", incomplete);
    d.set("objects", added(before.path("objects"), now.path("objects"), "name", "type"));
    d.set("members", added(before.path("members"), now.path("members"), "file", "member"));
    d.set("changedMembers", changed(before.path("members"), now.path("members")));
    d.set("files", added(before.path("ifs").path("files"), now.path("ifs").path("files"), "path", null));
    if (before.path("ifs").has("folders")) d.set("folders", added(before.path("ifs").path("folders"), now.path("ifs").path("folders"), "path", null));
    else if (now.path("ifs").has("folders")) d.put("foldersNotCompared", "the inventory was taken by an MC that did not list folders");
    return d;
  }

  private static ArrayNode added(JsonNode before, JsonNode now, String key, String key2) {
    Map<String, String> created = new HashMap<String, String>();
    for (JsonNode e : before) created.put(id(e, key, key2), e.path("created").asText(""));
    ArrayNode added = mapper.createArrayNode();
    for (JsonNode e : now) {
      String was = created.get(id(e, key, key2));
      if (was == null) added.add(e);
      else if (!was.equals(e.path("created").asText(""))) added.add(((ObjectNode) e.deepCopy()).put("existedBefore", was.isEmpty() ? "yes" : was));
    }
    return added;
  }

  /* Members with the creation time they had, changed since (rewritten in place, e.g. EVFEVENT by a compile) */
  private static ArrayNode changed(JsonNode before, JsonNode now) {
    Map<String, JsonNode> was = new HashMap<String, JsonNode>();
    for (JsonNode e : before) if (e.has("changed")) was.put(id(e, "file", "member"), e);
    ArrayNode changed = mapper.createArrayNode();
    for (JsonNode e : now) {
      JsonNode b = was.get(id(e, "file", "member"));
      if (b != null && b.path("created").asText("").equals(e.path("created").asText(""))
          && !b.path("changed").asText("").equals(e.path("changed").asText(""))) {
        changed.add(e);
      }
    }
    return changed;
  }

  private static String id(JsonNode e, String key, String key2) {
    return e.path(key).asText() + (key2 != null ? " " + e.path(key2).asText() : "");
  }

  /* An answer's copy: each list cut to [offset, offset + limit), with how many there are (count) and what is left (more) */
  static ObjectNode page(JsonNode whole, int offset, int limit) {
    ObjectNode page = whole.deepCopy();
    ObjectNode counts = mapper.createObjectNode();
    ObjectNode more = mapper.createObjectNode();
    for (String[] where : LISTS) {
      JsonNode parent = where.length == 1 ? page : page.path(where[0]);
      String name = where[where.length - 1];
      if (!parent.path(name).isArray()) continue;
      ArrayNode list = (ArrayNode) parent.get(name);
      String label = String.join(".", where);
      counts.put(label, list.size());
      ArrayNode cut = mapper.createArrayNode();
      for (int i = offset; i < Math.min(list.size(), offset + limit); i++) cut.add(list.get(i));
      if (list.size() > offset + limit) more.put(label, list.size() - offset - limit);
      ((ObjectNode) parent).set(name, cut);
    }
    page.set("counts", counts);
    if (more.size() > 0) {
      page.set("more", more);
      String saved = page.path("saved").asText("");
      String name = saved.isEmpty() ? null : saved.substring(saved.lastIndexOf('/') + 1).replaceAll("\\.json$", "");
      page.put("nextPage", name != null ? "from: \"" + name + "\", offset: " + (offset + limit) + " lists the next " + limit
          + " of each from the saved one (" + saved + "), as it was saved"
          : "offset: " + (offset + limit) + " lists the next " + limit + " of each, taken again (save: a name keeps one "
            + "inventory to page through with from)");
    }
    return page;
  }

  static List<String> texts(JsonNode array) {
    List<String> texts = new ArrayList<String>();
    for (JsonNode t : array) texts.add(t.asText());
    return texts;
  }

  /* The deleting command for a new object; null when its type has none */
  static String deleteCommand(String library, JsonNode object) {
    String command = DELETE.get(object.path("type").asText().toUpperCase(Locale.ROOT));
    return command == null ? null : String.format(command, library + "/" + object.path("name").asText());
  }

  /* Logical files (views, indexes) before the physical ones they are over */
  static List<JsonNode> deleteOrder(JsonNode objects) {
    List<JsonNode> first = new ArrayList<JsonNode>();
    List<JsonNode> then = new ArrayList<JsonNode>();
    for (JsonNode o : objects) ("LF".equals(o.path("attribute").asText()) ? first : then).add(o);
    first.addAll(then);
    return first;
  }

  static File file(File project, String name) {
    if (!name.matches("[A-Za-z0-9_-]{1,64}")) throw new IllegalArgumentException("'save' / 'since' is a name: letters, digits, - and _");
    return new File(project, FOLDER + "/" + name + ".json");
  }

  static void save(File project, String name, ObjectNode inventory) throws IOException {
    File f = file(project, name);
    f.getParentFile().mkdirs();
    mapper.writeValue(f, inventory);
  }

  static JsonNode load(File project, String name) throws IOException {
    File f = file(project, name);
    if (!f.isFile()) throw new IllegalArgumentException("No inventory named " + name + " (inventory with save: \"" + name + "\" takes one)");
    return mapper.readTree(f);
  }

  /*
   * The inventory's folder as it listed it (its real path then) still that real folder: not replaced by a link, nor a
   * folder on its way. Else its listing now would be of another tree.
   */
  static boolean sameRoot(String folder) {
    try {
      Path p = Paths.get(folder);
      return Files.isDirectory(p, LinkOption.NOFOLLOW_LINKS) && p.toRealPath().equals(p);
    } catch (IOException | SecurityException e) {
      return false;
    }
  }

  /* Now, for a diff with an earlier inventory: its folder only while it is the same one (rootChanged says why not) */
  static ObjectNode takeAgain(Connection c, String library, String folder) throws Exception {
    boolean same = folder == null || sameRoot(folder);
    ObjectNode now = take(c, library, same ? folder : null);
    if (!same) {
      now.put("rootChanged", folder + " is no longer the folder the inventory listed (gone, or a symbolic link now): its files are not compared");
      now.putObject("ifs").put("truncated", true);  // nothing there is deleted
    }
    return now;
  }

  /* A file (or, with folder true, a folder) the clean may delete: in a folder whose real path is inside the
     inventory's (its real path when listed, not resolved again), owned by this user. A symbolic link is deleted itself, never what it points to (Files.delete does
     not follow it); a folder only when empty (Files.delete refuses another). */
  static boolean deletable(JsonNode file, String folder, String user, boolean isFolder) {
    try {
      Path p = Paths.get(file.path("path").asText());
      Path parent = p.getParent();
      if (parent == null || !parent.toRealPath().startsWith(Paths.get(folder))) return false;
      BasicFileAttributes a = Files.readAttributes(p, BasicFileAttributes.class, LinkOption.NOFOLLOW_LINKS);
      return a.isDirectory() == isFolder && Files.getOwner(p, LinkOption.NOFOLLOW_LINKS).getName().equalsIgnoreCase(user);
    } catch (IOException | SecurityException e) {
      return false;
    }
  }
}
