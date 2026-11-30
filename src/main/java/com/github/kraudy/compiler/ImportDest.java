package com.github.kraudy.compiler;

import java.io.File;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.util.HashMap;
import java.util.Locale;
import java.util.Map;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;

/*
 * import_source with dest: the reference copies it wrote under .mc/sources/ go to a folder on this PC too, by the same
 * paths (<LIB>/<SRCPF>/...), or with flat: true by file name alone (a second file of that name is not copied). Checked before anything is imported: outside the project only with confirm: true (else a
 * preview), never into a .git or a key folder. A file already in dest stays unless refresh: true. Done where the files
 * end up: MC on the PC, or the SSH proxy once they came down; MC on the IBM i leaves dest alone.
 */
final class ImportDest {
  static final String SOURCES = ".mc/sources/";
  static final String PLANNED = "destChecked";  // the folder dest was checked as, before the import ran
  private static final ObjectMapper mapper = new ObjectMapper();

  private ImportDest() {}

  /* An error or a preview before the import runs; null when it may run */
  static ObjectNode before(JsonNode args, File project) {
    if (!args.hasNonNull("dest")) return null;
    try {
      if ("repo".equals(args.path("into").asText("reference"))) {
        return result("dest is where the reference copies go too; into: repo writes into the project itself: give one", true);
      }
      Path folder = FileDownload.folderOf(args.get("dest").asText(""), project);
      if (FileDownload.inProject(folder, project) || args.path("confirm").asBoolean(false) || args.path("dryRun").asBoolean(false)) {
        if (args instanceof ObjectNode) ((ObjectNode) args).put(PLANNED, folder.toString());
        return null;
      }
      ObjectNode preview = mapper.createObjectNode();
      preview.put("confirmed", false);
      preview.put("imported", false);
      preview.put("outsideProject", true);
      preview.put("dest", args.get("dest").asText());
      preview.put("wouldWriteInto", folder.toString());
      if (!Files.exists(folder)) preview.put("createsFolder", folder.toString());
      preview.put("next", "Nothing was imported: " + folder + " is outside the project folder " + project.getAbsolutePath()
          + ". Show the user where the sources would go; if they agree, call again with confirm: true.");
      return result(mapper.writerWithDefaultPrettyPrinter().writeValueAsString(preview), false);
    } catch (IllegalArgumentException e) {
      return result(e.getMessage(), true);
    } catch (IOException e) {
      return result("dest: " + e.getMessage(), true);
    }
  }

  /* After the import: its written files copied into dest; the report says what went where */
  static void copy(JsonNode args, ObjectNode report, File project) throws Exception {
    if (!args.hasNonNull("dest") || report.path("dryRun").asBoolean(false)) return;
    Path folder = FileDownload.folderOf(args.get("dest").asText(""), project);
    String planned = args.path(PLANNED).asText("");
    if (!planned.isEmpty() && !folder.toString().equals(planned)) {
      throw new IllegalArgumentException("dest now leads to " + folder + ", not " + planned + " as it was checked (a "
          + "symbolic link changed): nothing was copied there (the import itself is under .mc/sources/)");
    }
    boolean refresh = args.path("refresh").asBoolean(false);
    boolean flat = args.path("flat").asBoolean(false);
    Map<String, String> names = new HashMap<String, String>();  // flat: a name in dest -> the file that took it
    report.put("dest", folder.toString());
    ArrayNode copied = report.putArray("copiedToDest");
    ArrayNode kept = report.putArray("keptInDest");
    ArrayNode notCopied = report.putArray("notCopiedToDest");
    for (JsonNode written : report.path("written")) {
      String path = written.asText();
      if (!path.startsWith(SOURCES)) continue;  // .mc/.gitignore
      String relative = path.substring(SOURCES.length());
      if (flat) {
        String name = relative.substring(relative.lastIndexOf('/') + 1);
        String first = names.putIfAbsent(name.toLowerCase(Locale.ROOT), relative);  // one name on a case-blind PC too
        if (first != null) {
          notCopied.add(relative + ": flat, and " + first + " has the same name");
          continue;
        }
        relative = name;
      }
      Path target = folder.resolve(relative).normalize();
      if (!target.startsWith(folder)) continue;
      if (Files.isDirectory(target)) {  // a folder, or a link to one: never taken for where the file goes
        notCopied.add(relative + ": a folder (or a link to one) is there, not a file");
        continue;
      }
      if (Files.exists(target, LinkOption.NOFOLLOW_LINKS) && !refresh) {
        kept.add(relative);
        continue;
      }
      FileDownload.Destination to = FileDownload.destination(target.toString(), target.getFileName().toString(), project, args);
      if (!to.file.startsWith(folder) || !to.file.getFileName().equals(target.getFileName())) {
        notCopied.add(relative + ": its folder leads to " + to.file.getParent() + " (a symbolic link), outside " + folder);
        continue;
      }
      ObjectNode done = to.write(Files.readAllBytes(new File(project, path).toPath()));
      to.log("source", path, done);
      copied.add(relative);
    }
  }

  private static ObjectNode result(String text, boolean isError) {
    ObjectNode result = mapper.createObjectNode();
    result.putArray("content").addObject().put("type", "text").put("text", text);
    result.put("isError", isError);
    return result;
  }
}
