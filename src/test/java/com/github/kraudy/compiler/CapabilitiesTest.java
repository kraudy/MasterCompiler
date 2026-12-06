package com.github.kraudy.compiler;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

import org.junit.jupiter.api.Test;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;

/* capabilities.yaml against the real tools and options, and what a need in plain words finds there */
class CapabilitiesTest {
  private static final ObjectMapper mapper = new ObjectMapper();
  private static final McpServer SERVER = new McpServer(new ArgParser(new String[] { "--mcp" }));
  private static final McpServer OVER_SSH = new McpServer(new ArgParser(new String[] { "--mcp", "--ssh" }));
  private static final McpServer READ_ONLY = new McpServer(new ArgParser(new String[] { "--mcp", "--read-only", "--libl", "LIB1" }));
  private static final Path SKILL = Paths.get("skills/mastercompiler/SKILL.md");

  private static JsonNode tools(McpServer server) {
    return server.localResult("tools/list", mapper.createObjectNode()).path("tools");
  }

  private static Map<String, JsonNode> byName() {
    Map<String, JsonNode> tools = new LinkedHashMap<String, JsonNode>();
    for (JsonNode tool : tools(READ_ONLY)) tools.put(tool.path("name").asText(), tool);
    for (JsonNode tool : tools(OVER_SSH)) tools.put(tool.path("name").asText(), tool);  // clean_remote
    for (JsonNode tool : tools(SERVER)) tools.put(tool.path("name").asText(), tool);  // the build server's wins
    return tools;
  }

  private static JsonNode ask(McpServer server, String need) throws Exception {
    ObjectNode params = mapper.createObjectNode().put("name", "capabilities");
    params.putObject("arguments").put("need", need);
    JsonNode result = server.localResult("tools/call", params);
    assertFalse(result.path("isError").asBoolean(), result.toString());
    return mapper.readTree(result.path("content").get(0).path("text").asText());
  }

  private static List<String> ids(JsonNode answer) {
    List<String> ids = new ArrayList<String>();
    for (JsonNode m : answer.path("matches")) ids.add(m.path("id").asText());
    return ids;
  }

  @Test
  void theCatalogNamesRealToolsArgumentsAndOptions() {
    Map<String, JsonNode> tools = byName();
    Set<String> ids = new HashSet<String>();
    Pattern option = Pattern.compile("(?<![\\w-])--([a-z][a-z-]*)");
    for (Capabilities.Area area : Capabilities.load().areas) {
      for (Capabilities.Entry e : area.entries) {
        assertTrue(ids.add(e.id), "id twice: " + e.id);
        assertTrue(Capabilities.COVERAGE.contains(e.coverage), e.id);
        assertTrue(e.coverage.equals("full") || e.limits != null, e.id + ": partial or none says why in limits");
        assertFalse(e.needs.isEmpty(), e.id);
        assertTrue(e.tool != null || e.cli != null || e.spec != null || e.coverage.equals("none"), e.id);
        if (e.tool != null) {
          assertTrue(tools.containsKey(e.tool), e.id + ": no tool " + e.tool);
          JsonNode schema = tools.get(e.tool).path("inputSchema");
          for (String arg : e.args) assertTrue(schema.path("properties").has(arg), e.id + ": " + e.tool + " has no " + arg);
          assertTrue(e.args.containsAll(e.requires), e.id + ": requires names its args");
          if (e.example != null) {
            e.example.fields().forEachRemaining(k -> {
              assertTrue(schema.path("properties").has(k.getKey()), e.id + ": example " + k.getKey());
              assertTrue(fits(k.getValue(), schema.path("properties").path(k.getKey())), e.id + ": example " + k.getKey() + " is not its type");
            });
            for (JsonNode required : schema.path("required")) assertTrue(e.example.has(required.asText()), e.id + ": " + required);
            assertFalse(e.example.path("confirm").asBoolean(false), e.id + ": an example never confirms for the user");
          }
        }
        for (String see : e.see) assertTrue(tools.containsKey(see), e.id + ": no tool " + see);
        if (e.cli != null) {
          Matcher m = option.matcher(e.cli);
          while (m.find()) assertTrue(ArgParser.isOption(m.group(1)), e.id + ": no option --" + m.group(1));
        }
      }
    }
  }

  /* A value as its JSON schema types it (an array's items too) */
  private static boolean fits(JsonNode value, JsonNode schema) {
    switch (schema.path("type").asText("")) {
      case "string":  return value.isTextual();
      case "integer": return value.isIntegralNumber();
      case "boolean": return value.isBoolean();
      case "object":  return value.isObject();
      case "array":
        if (!value.isArray()) return false;
        for (JsonNode item : value) if (!fits(item, schema.path("items"))) return false;
        return true;
      default:        return true;
    }
  }

  /* A confirmed dest replaces a file anywhere on the PC: sql and import_source say so too; a read-only server's sql only reads */
  @Test
  void writersAreMarkedDestructive() {
    Map<String, JsonNode> tools = byName();
    for (String name : new String[] { "sql", "import_source", "download_file", "clean_remote" }) {
      assertTrue(tools.get(name).path("annotations").path("destructiveHint").asBoolean(), name);
      assertFalse(tools.get(name).path("annotations").path("readOnlyHint").asBoolean(true), name);
    }
    for (JsonNode tool : tools(READ_ONLY)) assertFalse(tool.path("annotations").path("destructiveHint").asBoolean(), tool.path("name").asText());
  }

  @Test
  void everyToolIsInTheCatalog() {
    Set<String> catalogued = new HashSet<String>();
    for (Capabilities.Area area : Capabilities.load().areas) {
      for (Capabilities.Entry e : area.entries) {
        if (e.tool != null) catalogued.add(e.tool);
        catalogued.addAll(e.see);
      }
    }
    for (String tool : byName().keySet()) assertTrue(tool.equals("capabilities") || catalogued.contains(tool), tool + " is in no entry");
    assertEquals("capabilities", tools(SERVER).get(0).path("name").asText(), "listed first: seen even when only names are");
    assertEquals("capabilities", tools(READ_ONLY).get(0).path("name").asText());
  }

  /* Needs worded as people ask, not as the catalog says them: what MC already does is in the first three */
  @Test
  void needsFindWhatMcAlreadyDoes() throws Exception {
    Map<String, String> needs = new LinkedHashMap<String, String>();
    needs.put("save MYLIB/ORD100 with its data into a savf on my laptop", "download-object");
    needs.put("DLTF fails with CPF2105 when the file is not there and the batch should go on", "run-command");
    needs.put("get the compiler messages with their line numbers", "compile-errors");
    needs.put("write the downloaded file to a folder I choose", "download-file");
    needs.put("pass the production library names on the command line", "protect");
    needs.put("which programs need recompiling if I change this copybook", "impact");
    needs.put("quiero exportar objetos a un savf", "download-object");
    needs.put("traer los fuentes de una libreria al repositorio", "import-sources");
    needs.put("run a CL command on the IBM i", "run-command");
    needs.put("read the compile listing", "spool");
    needs.put("try a display file program interactively", "screen");
    needs.put("copy a few real customer rows from production into my dev library, names masked", "copy-rows");
    needs.put("set breakpoints and look at variable values", "debug-program");
    needs.put("the build seems stuck waiting on a lock", "follow-build");
    needs.put("upload a zip of SQL scripts and unpack it in the IFS", "upload");
    needs.put("the binder says definition not found for symbol", "find-export");
    needs.put("which library is CUSTMAST in", "find-object");
    needs.put("generate a build yaml from my sources", "scan");
    needs.put("run the RPGUnit tests", "tests");
    needs.put("export a query result to csv", "sql");
    needs.put("a member in QTEMP converted to UTF-8", "download-file");
    needs.put("run MC from a shell script and check the exit code", "scripts");
    needs.put("limit how many times it signs on", "sign-ons");
    needs.put("restore a savf onto the IBM i", "restore-object");
    needs.put("does production run the same version of my program", "compare-object");
    needs.put("untar a bundle into the IFS", "upload");
    needs.put("upload a file from a folder outside the project", "upload");
    needs.put("ver el listado de compilacion", "spool");
    needs.put("verify the cleanup left nothing", "verify-cleanup");
    needs.put("list the files in an IFS folder", "verify-cleanup");
    needs.put("end the trial and remove MC from the IBM i", "clean-remote");
    needs.put("csv without bom for a script", "sql");
    needs.put("write the query result to a folder outside the repo", "sql");
    needs.put("one savf per object in one call", "download-object");
    needs.put("which spec yaml is active", "status");
    needs.put("list a program's imports and who resolves each", "program-bindings");
    needs.put("inventory to csv", "session-clean");
    needs.put("build the same targets into another library", "other-library");
    needs.put("change the current library", "other-library");
    needs.put("objects of a library as csv", "library-to-file");
    needs.put("rebuild into the production library", "other-library");
    needs.put("promote to another library", "promote");
    needs.put("upload without editing the spec", "upload");
    needs.put("inventory before opening the project", "session-clean");
    needs.put("library list of a job", "status");
    needs.put("what is in the current library", "session-clean");
    List<String> missed = new ArrayList<String>();
    for (Map.Entry<String, String> need : needs.entrySet()) {
      List<String> found = ids(ask(SERVER, need.getKey()));
      if (!found.contains(need.getValue())) missed.add(need.getKey() + " -> " + found + ", not " + need.getValue());
    }
    assertTrue(missed.isEmpty(), String.join("\n", missed));
  }

  /* A wishlist in one call: each item with what MC has for it, in short; a need left out of matches is said */
  @Test
  void aWholeWishlistIsCheckedAtOnce() throws Exception {
    ObjectNode params = mapper.createObjectNode().put("name", "capabilities");
    params.putObject("arguments").putArray("needs").add("one savf per object").add("which spec is active").add("teleport to mars");
    JsonNode result = SERVER.localResult("tools/call", params);
    JsonNode answer = mapper.readTree(result.path("content").get(0).path("text").asText());
    JsonNode checked = answer.path("checked");
    assertEquals(3, checked.size(), answer.toString());
    assertEquals("download-object", checked.get(0).path("matches").get(0).path("id").asText());
    assertTrue(checked.get(0).path("matches").get(0).path("how").asText().contains("eachObject"));
    assertFalse(checked.get(0).path("matches").get(0).has("example"), "short: one need at a time has the example");
    assertTrue(checked.get(0).path("matches").get(0).path("limits").asText().contains("eachObject"), "limits even when full");
    assertEquals("status", checked.get(1).path("matches").get(0).path("id").asText());
    assertEquals(0, checked.get(2).path("matches").size());
    assertTrue(answer.path("next").asText().startsWith("2 of 3"), answer.toString());
    params.putObject("arguments").putArray("need").add("one savf per object");
    JsonNode asArray = mapper.readTree(SERVER.localResult("tools/call", params).path("content").get(0).path("text").asText());
    assertEquals(1, asArray.path("checked").size(), "need given as a list is the same");
    String description = byName().get("capabilities").path("description").asText();
    assertTrue(description.contains("writing a wishlist") && description.contains("needs"), description);
  }

  /* Building into another library is not every need that names a library */
  @Test
  void anotherLibraryOnlyForBuilds() throws Exception {
    for (String need : new String[] { "library list of a job", "read production library", "copy rows to a test library",
        "compare two libraries", "objects of a library as csv" }) {
      for (JsonNode m : ask(SERVER, need).path("matches")) assertNotEquals("other-library", m.path("id").asText(), need);
    }
    assertEquals("other-library", ask(SERVER, "set the library list for the build").path("matches").get(0).path("id").asText());
  }

  /* An entry MC does not do brings what MC has instead (related), in the list answer too */
  @Test
  void aNoneBringsWhatMcHasInstead() throws Exception {
    JsonNode promote = ask(SERVER, "promote to production");
    List<String> ids = new ArrayList<String>();
    for (JsonNode m : promote.path("matches")) ids.add(m.path("id").asText());
    assertEquals("promote", ids.get(0), promote.toString());
    assertTrue(ids.indexOf("other-library") == 1 && ids.contains("restore-object"), "right after it: " + ids);
    ObjectNode params = mapper.createObjectNode().put("name", "capabilities");
    params.putObject("arguments").putArray("needs").add("promote to production");
    JsonNode checked = mapper.readTree(SERVER.localResult("tools/call", params).path("content").get(0).path("text").asText());
    assertEquals("other-library", checked.path("checked").get(0).path("matches").get(1).path("id").asText(), checked.toString());
    assertTrue(checked.path("checked").get(0).path("matches").get(1).path("how").asText().contains("curlib"));
  }

  /* Partly, not at all, nothing known: said so, never the nearest tool as if it did it */
  @Test
  void partlyOrNotAtAllIsSaid() throws Exception {
    JsonNode libraries = ask(SERVER, "compare two whole libraries");
    assertEquals("compare-libraries", libraries.path("matches").get(0).path("id").asText());
    assertEquals("partial", libraries.path("matches").get(0).path("coverage").asText());
    JsonNode promote = ask(SERVER, "promote the objects into production");
    assertEquals("none", promote.path("matches").get(0).path("coverage").asText());
    JsonNode nothing = ask(SERVER, "teleport the database to mars");
    assertEquals(0, nothing.path("matches").size());
    assertTrue(nothing.path("note").asText().contains("does not mean MC lacks it"), "no match is not a no");
  }

  /* No project, no connection, a read-only server: it answers, and says what is not here */
  @Test
  void answersAnywhereAndSaysWhatIsHere() throws Exception {
    JsonNode savf = ask(SERVER, "objects into a save file");
    JsonNode first = savf.path("matches").get(0);
    assertEquals("download_object", first.path("tool").asText());
    assertTrue(first.path("args").path("dataCompression").asText().contains("DTACPR"), "the schema's own description");
    assertFalse(first.has("availableHere"));
    assertFalse(ask(READ_ONLY, "objects into a save file").path("matches").get(0).path("availableHere").asBoolean(true));
    JsonNode index = ask(SERVER, "");
    assertTrue(index.path("areas").size() > 5 && index.has("version"));
    for (JsonNode area : index.path("areas")) {
      for (JsonNode e : area.path("entries")) {
        boolean readOnlyOnly = e.path("id").asText().equals("object-info") || e.path("id").asText().equals("export-rows")
            || e.path("id").asText().equals("clean-remote");  // read-only servers' tools, and the SSH server's
        assertEquals(readOnlyOnly, e.has("availableHere"), e.toString());
      }
    }

    /* a read-only server's sql has no connection argument: reading another system is not done from there */
    JsonNode other = ask(READ_ONLY, "read another ibm i read only");
    assertEquals("read-only-connection", other.path("matches").get(0).path("id").asText());
    assertFalse(other.path("matches").get(0).path("availableHere").asBoolean(true));
    String readOnlyIndex = ask(READ_ONLY, "").toString();
    assertTrue(readOnlyIndex.contains("{\"id\":\"build\",\"what\":\"compile what changed and its dependents\",\"how\":"
        + "\"build (since, files, targets, wait)\",\"availableHere\":false}"), readOnlyIndex);
  }

  @Test
  void instructionsOpenWithWhatMcDoesAndHowToAsk() throws Exception {
    String instructions = SERVER.localResult("initialize", mapper.createObjectNode()).path("instructions").asText();
    assertTrue(instructions.substring(0, 512).contains("call capabilities"), instructions.substring(0, 512));
    assertTrue(instructions.substring(0, 512).contains("proposing a new MC feature"), "a wishlist is checked too");
    assertFalse(ask(OVER_SSH, "remove MC from the IBM i").path("matches").get(0).has("availableHere"), "over SSH it is there");
    assertTrue(instructions.contains("download_object (object, objects, eachObject, type, dataCompression, dest)"));
    String readOnly = READ_ONLY.localResult("initialize", mapper.createObjectNode()).path("instructions").asText();
    for (String elsewhere : new String[] { "download_object", "build", "plan", "cancel", "run_command", "--", "connection)" }) {
      assertFalse(readOnly.contains(elsewhere), "a read-only server offers only what it has: " + elsewhere + "\n" + readOnly);
    }
    assertTrue(readOnly.contains("sql (statement, format, maxRows, set)"), readOnly);
  }

  /* SKILL.md's section is the catalog's; -Dcapabilities.write=true writes it */
  @Test
  void skillSectionIsTheCatalogs() throws Exception {
    String skill = new String(Files.readAllBytes(SKILL), StandardCharsets.UTF_8).replace("\r\n", "\n");  // a Windows checkout
    String section = Capabilities.load().skillSection();
    if (Boolean.getBoolean("capabilities.write")) {
      int start = skill.indexOf(Capabilities.SKILL_START);
      int end = skill.indexOf(Capabilities.SKILL_END);
      skill = skill.substring(0, start) + section + skill.substring(end + Capabilities.SKILL_END.length());
      Files.write(SKILL, skill.getBytes(StandardCharsets.UTF_8));
    }
    assertTrue(skill.contains(section), "SKILL.md's capabilities section is old: run with -Dcapabilities.write=true");
  }

  @Test
  void toolWordsCacheRefreshesAtomicallyAcrossToolsNodes() throws Exception {
    Capabilities caps = Capabilities.load();
    JsonNode fullTools = SERVER.localResult("tools/list", mapper.createObjectNode()).path("tools");
    JsonNode readOnlyTools = READ_ONLY.localResult("tools/list", mapper.createObjectNode()).path("tools");

    ObjectNode a = caps.answer("objects into a save file", fullTools, false, mapper);
    ObjectNode b = caps.answer("objects into a save file", readOnlyTools, false, mapper);
    assertFalse(a.path("matches").get(0).has("availableHere"));
    assertFalse(b.path("matches").get(0).path("availableHere").asBoolean(true));

    java.util.concurrent.ExecutorService pool = java.util.concurrent.Executors.newFixedThreadPool(4);
    try {
      List<java.util.concurrent.Future<Boolean>> futures = new ArrayList<java.util.concurrent.Future<Boolean>>();
      for (int i = 0; i < 40; i++) {
        final boolean ro = (i % 2 == 1);
        futures.add(pool.submit(() -> {
          ObjectNode ans = caps.answer("objects into a save file", ro ? readOnlyTools : fullTools, false, mapper);
          JsonNode first = ans.path("matches").get(0);
          return ro ? !first.path("availableHere").asBoolean(true) : !first.has("availableHere");
        }));
      }
      for (java.util.concurrent.Future<Boolean> f : futures) assertTrue(f.get(5, java.util.concurrent.TimeUnit.SECONDS));
    } finally {
      pool.shutdownNow();
    }
  }
}
