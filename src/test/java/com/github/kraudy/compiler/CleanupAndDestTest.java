package com.github.kraudy.compiler;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.io.File;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.lang.reflect.InvocationHandler;
import java.lang.reflect.Method;
import java.lang.reflect.Proxy;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.SQLTimeoutException;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.List;
import java.util.Set;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import com.github.kraudy.compiler.CompilationPattern.ParamCmd;
import com.github.kraudy.compiler.CompilationPattern.SysCmd;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;

/* inventory's diff and paging, clean since's words for what was there before; dest for sql files and imported sources */
class CleanupAndDestTest {
  private static final ObjectMapper mapper = new ObjectMapper();

  @TempDir
  Path temp;

  private static JsonNode json(String text) throws Exception {
    return mapper.readTree(text.replace('\'', '"'));
  }

  @Test
  void diffSaysWhatIsNewWhatWasThereAndFolders() throws Exception {
    JsonNode before = json("{'library':'LIB1','objects':[{'name':'PGM1','type':'*PGM','created':'t1'}],"
        + "'members':[{'file':'EVFEVENT','member':'PGM1','created':'t1','changed':'t1'},"
        + "{'file':'EVFEVENT','member':'PGM2','created':'t1','changed':'t1'}],"
        + "'ifs':{'folder':'/home/u/app','files':[],'folders':[{'path':'/home/u/app/old'}]}}");
    JsonNode now = json("{'library':'LIB1','objects':[{'name':'PGM1','type':'*PGM','created':'t2'},{'name':'PGM3','type':'*PGM','created':'t2'}],"
        + "'members':[{'file':'EVFEVENT','member':'PGM1','created':'t1','changed':'t2'},"
        + "{'file':'EVFEVENT','member':'PGM2','created':'t2','changed':'t2'}],"
        + "'ifs':{'folder':'/home/u/app','files':[{'path':'/home/u/app/new/a.txt'}],'folders':[{'path':'/home/u/app/old'},{'path':'/home/u/app/new'}]}}");
    JsonNode d = Inventory.diff(before, now);
    assertEquals(2, d.path("objects").size());
    assertEquals("t1", d.path("objects").get(0).path("existedBefore").asText(), "PGM1 was there: created again");
    assertFalse(d.path("objects").get(1).has("existedBefore"), "PGM3 is new");
    assertFalse(now.path("objects").get(0).has("existedBefore"), "the inventory itself is not marked");
    assertEquals("PGM2", d.path("members").get(0).path("member").asText());
    assertEquals("PGM1", d.path("changedMembers").get(0).path("member").asText(), "rewritten in place: changed, not new");
    assertEquals(1, d.path("folders").size());
    assertEquals("/home/u/app/new", d.path("folders").get(0).path("path").asText());

    /* an inventory from before folders were listed: they are not all taken for new */
    ((ObjectNode) before.path("ifs")).remove("folders");
    JsonNode old = Inventory.diff(before, now);
    assertFalse(old.has("folders"));
    assertTrue(old.has("foldersNotCompared"));
  }

  /* A folder replaced by a link after the inventory: not the same folder, and nothing reached through it is deletable */
  @Test
  void aFolderThatBecameALinkIsNotCleaned() throws Exception {
    Path a = Files.createDirectories(temp.resolve("a"));
    Path b = Files.createDirectories(temp.resolve("b"));
    Files.write(b.resolve("keep.txt"), "x".getBytes(StandardCharsets.UTF_8));
    String listed = a.toRealPath().toString();
    assertTrue(Inventory.sameRoot(listed));
    Files.delete(a);
    Files.createSymbolicLink(a, b);
    assertFalse(Inventory.sameRoot(listed), "a link now");
    JsonNode file = mapper.createObjectNode().put("path", a.resolve("keep.txt").toString());
    assertFalse(Inventory.deletable(file, listed, System.getProperty("user.name"), false), "B's file through A is not A's");
    JsonNode d = Inventory.diff(json("{'ifs':{'folder':'/x','files':[],'folders':[]}}"),
        json("{'rootChanged':'gone','ifs':{'truncated':true}}"));
    assertEquals(1, d.path("incomplete").size(), d.toString());
    assertTrue(d.path("incomplete").get(0).asText().contains("gone"));
  }

  @Test
  void answersArePaged() throws Exception {
    ObjectNode inv = mapper.createObjectNode().put("saved", ".mc/inventory/x.json");
    ArrayNode files = inv.putObject("ifs").putArray("files");
    for (int i = 0; i < 450; i++) files.addObject().put("path", "/f" + i);
    inv.putArray("objects").addObject().put("name", "A");
    JsonNode first = Inventory.page(inv, 0, 200);
    assertEquals(200, first.path("ifs").path("files").size());
    assertEquals(450, first.path("counts").path("ifs.files").asInt());
    assertEquals(250, first.path("more").path("ifs.files").asInt());
    assertTrue(first.path("nextPage").asText().contains("from: \"x\", offset: 200"), first.path("nextPage").asText());
    JsonNode last = Inventory.page(inv, 400, 200);
    assertEquals(50, last.path("ifs").path("files").size());
    assertEquals("/f400", last.path("ifs").path("files").get(0).path("path").asText());
    assertFalse(last.has("more"));
    assertEquals(450, inv.path("ifs").path("files").size(), "the whole one stays as it was");
  }

  private static ObjectNode queryResult() throws Exception {
    ObjectNode full = (ObjectNode) json("{'statement':'SELECT * FROM T1','columns':[{'name':'C1'}],'rows':[['á']],'rowCount':1}");
    ObjectNode result = mapper.createObjectNode();
    result.putArray("content").addObject().put("type", "text").put("text", mapper.writeValueAsString(full));
    result.put("isError", false);
    return result;
  }

  private static JsonNode text(ObjectNode result) throws Exception {
    assertFalse(result.path("isError").asBoolean(), result.toString());
    return mapper.readTree(result.path("content").get(0).path("text").asText());
  }

  @Test
  void sqlFileGoesToDestAndCsvWithoutBom() throws Exception {
    File project = Files.createDirectories(temp.resolve("proj")).toFile();
    JsonNode args = json("{'statement':'SELECT * FROM T1','format':'csv','dest':'out/rows.csv','bom':false}");
    assertNull(ResultFiles.before(args, project), "inside the project: no preview");
    JsonNode answer = text(ResultFiles.finish(args, queryResult(), project));
    assertEquals("out/rows.csv", answer.path("projectPath").asText());
    assertFalse(answer.path("bom").asBoolean(true));
    byte[] bytes = Files.readAllBytes(new File(project, "out/rows.csv").toPath());
    assertEquals('"', bytes[0], "no byte order mark");
    assertEquals("\"C1\"\r\n\"á\"\r\n", new String(bytes, StandardCharsets.UTF_8));

    JsonNode excel = text(ResultFiles.finish(json("{'statement':'SELECT * FROM T1','format':'csv'}"), queryResult(), project));
    assertTrue(excel.path("bom").asBoolean());
    assertTrue(new String(Files.readAllBytes(new File(excel.path("file").asText()).toPath()), StandardCharsets.UTF_8).startsWith("﻿"));

    /* outside: a preview before the query runs, then written with confirm */
    String outside = temp.resolve("elsewhere").resolve("rows.json").toString();
    ObjectNode outsideArgs = (ObjectNode) json("{'statement':'SELECT * FROM T1','format':'json'}");
    outsideArgs.put("dest", outside);
    JsonNode preview = text(ResultFiles.before(outsideArgs, project));
    assertFalse(preview.path("confirmed").asBoolean(true));
    assertEquals(temp.toRealPath().resolve("elsewhere").resolve("rows.json").toString(), preview.path("confirmWith").path("dest").asText(),
        "the exact file to confirm, its folders' real path (Windows: not the short name)");
    assertTrue(preview.path("next").asText().startsWith("Nothing was run"), preview.toString());
    assertFalse(new File(outside).exists());
    outsideArgs.put("confirm", true);
    assertNull(ResultFiles.before(outsideArgs, project));
    JsonNode written = text(ResultFiles.finish(outsideArgs, queryResult(), project));
    assertTrue(written.path("outsideProject").asBoolean());
    assertTrue(new File(outside).isFile());

    /* checked before the query; a link that changes during it is not followed */
    Path real = Files.createDirectories(project.toPath().resolve("out2"));
    ObjectNode planned = (ObjectNode) json("{'statement':'SELECT * FROM T1','format':'csv','dest':'out2/'}");
    assertNull(ResultFiles.before(planned, project));
    assertTrue(planned.path(ResultFiles.PLANNED).asText().startsWith(real.toRealPath().toString()));
    Files.delete(real);
    Files.createSymbolicLink(real, Files.createDirectories(temp.resolve("moved")));
    ObjectNode changed = ResultFiles.finish(planned, queryResult(), project);
    assertTrue(changed.path("isError").asBoolean(), changed.toString());
    assertFalse(Files.list(temp.resolve("moved")).findAny().isPresent(), "nothing written where the link leads now");

    assertTrue(ResultFiles.before(json("{'statement':'x','dest':'a.csv'}"), project).path("isError").asBoolean(), "dest without format");
    assertTrue(ResultFiles.before(json("{'statement':'x','format':'csv','dest':'a.csv','file':'b'}"), project).path("isError").asBoolean());
    assertTrue(ResultFiles.before(json("{'statement':'x','format':'csv','dest':'.git/a.csv'}"), project).path("isError").asBoolean());
  }

  @Test
  void importedSourcesGoToDest() throws Exception {
    File project = Files.createDirectories(temp.resolve("proj")).toFile();
    Path source = project.toPath().resolve(".mc/sources/LIB1/QRPGLESRC/PGM1.rpgle");
    Files.createDirectories(source.getParent());
    Files.write(source, "**free\n".getBytes(StandardCharsets.UTF_8));
    JsonNode report = json("{'written':['.mc/.gitignore','.mc/sources/LIB1/QRPGLESRC/PGM1.rpgle']}");

    assertTrue(ImportDest.before(json("{'objects':['PGM1'],'into':'repo','dest':'out'}"), project).path("isError").asBoolean());
    assertNull(ImportDest.before(json("{'objects':['PGM1'],'dest':'out'}"), project));
    ObjectNode first = report.deepCopy();
    ImportDest.copy(json("{'dest':'out'}"), first, project);
    assertEquals("LIB1/QRPGLESRC/PGM1.rpgle", first.path("copiedToDest").get(0).asText());
    assertTrue(new File(project, "out/LIB1/QRPGLESRC/PGM1.rpgle").isFile());
    ObjectNode again = report.deepCopy();
    ImportDest.copy(json("{'dest':'out'}"), again, project);
    assertEquals(1, again.path("keptInDest").size(), "a file already in dest stays");
    ObjectNode refreshed = report.deepCopy();
    ImportDest.copy(json("{'dest':'out','refresh':true}"), refreshed, project);
    assertEquals(1, refreshed.path("copiedToDest").size());

    ObjectNode outside = (ObjectNode) json("{'objects':['PGM1']}");
    outside.put("dest", temp.resolve("elsewhere").toString());
    JsonNode preview = text(ImportDest.before(outside, project));
    assertTrue(preview.path("next").asText().startsWith("Nothing was imported"), preview.toString());
    outside.put("confirm", true);
    assertNull(ImportDest.before(outside, project));
    ObjectNode copied = report.deepCopy();
    ImportDest.copy(outside, copied, project);
    assertTrue(temp.resolve("elsewhere/LIB1/QRPGLESRC/PGM1.rpgle").toFile().isFile());

    /* a folder where the file goes, or a folder of dest that leads out of it: not copied, said */
    Files.createDirectories(project.toPath().resolve("out3/LIB1/QRPGLESRC/PGM1.rpgle"));
    ObjectNode folderThere = report.deepCopy();
    ImportDest.copy(json("{'dest':'out3','refresh':true}"), folderThere, project);
    assertTrue(folderThere.path("notCopiedToDest").get(0).asText().contains("a folder (or a link to one) is there"), folderThere.toString());
    Path out5 = Files.createDirectories(project.toPath().resolve("out5/LIB1/QRPGLESRC"));
    Files.createSymbolicLink(out5.resolve("PGM1.rpgle"), Files.createDirectories(project.toPath().resolve("out5/inside")));
    for (String refresh : new String[] { "false", "true" }) {
      ObjectNode linkToFolder = report.deepCopy();
      ImportDest.copy(json("{'dest':'out5','refresh':" + refresh + "}"), linkToFolder, project);
      assertTrue(linkToFolder.path("notCopiedToDest").get(0).asText().contains("a link to one"), linkToFolder.toString());
      assertEquals(0, linkToFolder.path("copiedToDest").size() + linkToFolder.path("keptInDest").size());
    }
    assertFalse(Files.list(project.toPath().resolve("out5/inside")).findAny().isPresent());
    Path out4 = Files.createDirectories(project.toPath().resolve("out4"));
    Files.createSymbolicLink(out4.resolve("LIB1"), Files.createDirectories(temp.resolve("other")));
    ObjectNode linked = report.deepCopy();
    ImportDest.copy(json("{'dest':'out4'}"), linked, project);
    assertTrue(linked.path("notCopiedToDest").get(0).asText().contains("symbolic link"), linked.toString());
    assertFalse(Files.list(temp.resolve("other")).findAny().isPresent());
  }

  /* MC's own folders are never listed: an inventory after MC's upload is as good as one before it */
  @Test
  void ownFoldersAreLeftOut() throws Exception {
    Path home = Files.createDirectories(temp.resolve("home"));
    Files.createDirectories(home.resolve("mc/.mc"));
    Files.write(home.resolve("mc/.mc/MasterCompiler-0123456789ab.jar"), new byte[] { 1 });
    Files.createDirectories(home.resolve("app"));
    Files.write(home.resolve("app/a.txt"), new byte[] { 2 });
    String folder = home.toRealPath().toString();
    List<Path> own = Inventory.own(home.resolve("mc").toString(), home.resolve("nothing").toString(), null);
    assertEquals(1, own.size(), "only what exists");
    JsonNode listed = Inventory.listed(folder, own);
    assertEquals(1, listed.path("files").size(), listed.toString());
    assertEquals(home.toRealPath().resolve("app").resolve("a.txt").toString(), listed.path("files").get(0).path("path").asText());
    assertEquals(1, listed.path("folders").size(), "app, not mc nor .mc");
    assertEquals(home.resolve("mc").toRealPath().toString(), listed.path("notListed").get(0).asText());
    try {
      Inventory.listed(home.resolve("mc").toString(), own);
      throw new AssertionError("MC's own folder is never inventoried, nor one inside it");
    } catch (IllegalArgumentException expected) {
      assertTrue(expected.getMessage().contains("MC's own folder"));
    }
    JsonNode all = Inventory.listed(folder, Collections.<Path>emptyList());
    assertEquals(2, all.path("files").size());
    assertFalse(all.has("notListed"));

    /* taken before MC came, compared after: MC's folder is not new */
    JsonNode before = mapper.createObjectNode().set("ifs", Inventory.listed(folder, own));
    Files.write(home.resolve("mc/.mc/session.pid"), new byte[] { 3 });
    JsonNode d = Inventory.diff(before, mapper.createObjectNode().set("ifs", Inventory.listed(folder, own)));
    assertEquals(0, d.path("files").size() + d.path("folders").size(), d.toString());
  }

  @Test
  void limitZeroGivesCountsAndRowsGiveEveryEntry() throws Exception {
    JsonNode inv = json("{'library':'LIB1','objects':[{'name':'PGM1','type':'*PGM','owner':'U1','created':'t1'}],"
        + "'members':[{'file':'QRPGSRC','member':'A','created':'t1','changed':'t2'}],"
        + "'ifs':{'folder':'/home/u','files':[{'path':'/home/u/a','size':3,'link':false}],'folders':[{'path':'/home/u/d'}]}}");
    JsonNode counts = Inventory.page(inv, 0, 0);
    assertFalse(counts.has("objects"));
    assertFalse(counts.path("ifs").has("files"));
    assertEquals(1, counts.path("counts").path("ifs.files").asInt());
    assertEquals("/home/u", counts.path("ifs").path("folder").asText(), "what it is of stays");
    assertFalse(counts.has("more"));

    JsonNode rows = Inventory.rows(inv, null, null);
    assertEquals("list", rows.path("columns").get(0).path("name").asText());
    assertEquals(4, rows.path("rows").size());
    assertEquals("objects", rows.path("rows").get(0).get(0).asText());
    assertEquals("folders", rows.path("rows").get(3).get(0).asText());
    assertEquals(1, rows.path("about").path("counts").path("members").asInt());

    /* the file, through sql's writer: every entry, and the counts in the answer */
    File project = Files.createDirectories(temp.resolve("proj")).toFile();
    ObjectNode result = mapper.createObjectNode();
    result.putArray("content").addObject().put("type", "text").put("text", mapper.writeValueAsString(rows));
    result.put("isError", false);
    JsonNode args = json("{'format':'csv','dest':'out/','bom':false}");
    assertNull(ResultFiles.before(args, project));
    JsonNode answer = text(ResultFiles.finish(args, result, project));
    assertTrue(answer.path("projectPath").asText().matches("out/inventory-\\d{8}-\\d{6}\\.csv"), answer.toString());
    assertEquals(1, answer.path("about").path("counts").path("objects").asInt());
    List<String> lines = Files.readAllLines(new File(project, answer.path("projectPath").asText()).toPath());
    assertEquals(5, lines.size(), "the header and a line each");
    assertTrue(lines.get(1).startsWith("\"objects\",\"PGM1\",\"*PGM\""), lines.get(1));
  }

  @Test
  void eachObjectIsItsOwnSaveFile() throws Exception {
    File project = Files.createDirectories(temp.resolve("proj")).toFile();
    ObjectDownload.Each request = ObjectDownload.each(json("{'objects':['lib1/pgm1','LIB2/SRV1','LIB1/PGM1','LIB1/ORD*'],"
        + "'eachObject':true,'dest':'out','type':'*PGM *FILE'}"));
    assertEquals(3, request.entries.size(), "a repeated entry once");
    assertEquals("*FILE *PGM", request.entries.get(0).objectTypes(), "the types asked, to look each object up with");
    assertNull(ObjectDownload.each(json("{'objects':['LIB1/A']}")), "without it: one save file");
    for (String wrong : new String[] { "{'eachObject':true,'object':'LIB1/A'}", "{'eachObject':true,'objects':['LIB1/A'],'name':'x.savf'}",
        "{'eachObject':true,'objects':['LIB1/A B']}" }) {
      try {
        ObjectDownload.each(json(wrong));
        throw new AssertionError("refused: " + wrong);
      } catch (IllegalArgumentException expected) { /* said before anything runs */ }
    }

    /* what OBJECT_STATISTICS found: PGM1 is a program only, ORDF is a file and a program, ORD1 (from ORD*) a program */
    JsonNode found = json("{'objects':['LIB1/PGM1 *PGM','LIB2/SRV1 *PGM','LIB1/ORDF *FILE','LIB1/ORDF *PGM','LIB1/ORD1 *PGM'],"
        + "'notFound':['LIB1/GONE *FILE *PGM: no such object']}");
    List<ObjectNode> parts = ObjectDownload.parts(request, found);
    assertEquals(5, parts.size());
    assertEquals("LIB1/PGM1", parts.get(0).path("object").asText());
    assertEquals("*PGM", parts.get(0).path("type").asText(), "the object's own type, not the list asked");
    assertEquals("out/LIB1_PGM1.savf", parts.get(0).path("dest").asText(), "one type of that name: no type in the file name");
    assertEquals("out/LIB1_ORDF.FILE.savf", parts.get(2).path("dest").asText(), "several: the type tells them apart");
    assertEquals("out/LIB1_ORDF.PGM.savf", parts.get(3).path("dest").asText());
    assertFalse(parts.get(0).has("objects") || parts.get(0).has(ObjectDownload.EACH));
    assertEquals("LIB1_PGM1.savf", ObjectDownload.parts(ObjectDownload.each(json("{'objects':['LIB1/PGM1'],'eachObject':true}")),
        json("{'objects':['LIB1/PGM1 *PGM']}")).get(0).path("name").asText(), "no dest: that name in .mc/results/");
    try {
      ObjectDownload.parts(request, json("{'objects':['LIB_A/OBJ *PGM','LIB/A_OBJ *PGM']}"));
      throw new AssertionError("two objects, one file name");
    } catch (IllegalArgumentException expected) { /* said before anything runs */ }

    List<String> ran = new ArrayList<String>();
    ObjectDownload.Call one = part -> {
      ran.add(part.path("object").asText());
      ObjectNode r = mapper.createObjectNode();
      boolean fails = part.path("object").asText().startsWith("LIB2");
      r.putArray("content").addObject().put("type", "text").put("text", fails ? "CPF3781 library not found"
          : mapper.writeValueAsString(FileDownload.destination(part, project).file.getFileName().toString()));
      r.put("isError", fails);
      return r;
    };
    JsonNode done = text(ObjectDownload.each(parts.subList(0, 3), found.get("notFound"), project, one));
    assertEquals(Arrays.asList("LIB1/PGM1", "LIB2/SRV1", "LIB1/ORDF"), ran);
    assertEquals("LIB1_PGM1.savf", done.path("saved").get(0).asText());
    assertTrue(done.path("failed").get(0).asText().startsWith("LIB2/SRV1: CPF3781"));
    assertEquals(1, done.path("notFound").size(), "what is not there is said");

    /* outside the project: one preview of every file, nothing run */
    ObjectNode outside = (ObjectNode) json("{'objects':['LIB1/A','LIB1/B'],'eachObject':true}");
    outside.put("dest", temp.resolve("elsewhere").toString());
    ran.clear();
    JsonNode preview = text(ObjectDownload.each(ObjectDownload.parts(ObjectDownload.each(outside),
        json("{'objects':['LIB1/A *PGM','LIB1/B *SRVPGM']}")), mapper.createArrayNode(), project, one));
    assertTrue(ran.isEmpty(), "nothing saved before the user agreed");
    assertEquals(2, preview.path("wouldWrite").size());
    assertTrue(preview.path("wouldWrite").get(1).asText().endsWith("LIB1_B.savf"));
  }

  private static List<String> names(JsonNode rows) {
    List<String> names = new ArrayList<String>();
    for (JsonNode c : rows.path("columns")) names.add(c.path("name").asText());
    return names;
  }

  @Test
  void listsLeaveTheOthersOutAndColumnsAreThoseUsed() throws Exception {
    ObjectNode inv = (ObjectNode) json("{'library':'LIB1','objects':[{'name':'PGM1','type':'*PGM','attribute':'RPGLE','owner':'U1','created':'t1'}],"
        + "'members':[{'file':'QRPGSRC','member':'A','created':'t1','changed':'t2'}],"
        + "'ifs':{'folder':'/home/u','files':[{'path':'/home/u/a','size':3,'link':false}],'folders':[{'path':'/home/u/d'}]}}");
    ObjectNode objects = inv.deepCopy();
    Set<String> one = Inventory.lists(json("['objects']"));
    Inventory.only(objects, one);
    assertFalse(objects.has("members") || objects.path("ifs").has("files") || objects.path("ifs").has("folders"));
    JsonNode rows = Inventory.rows(objects, one, null);
    assertEquals(Arrays.asList("name", "type", "attribute", "owner", "created"), names(rows),
        "one list asked: no list column, and only the columns objects have");
    assertEquals(1, rows.path("rows").size());
    assertEquals("PGM1", rows.path("rows").get(0).get(0).asText());
    JsonNode chosen = Inventory.rows(objects, one, Inventory.columns(json("['type','name','list']")));
    assertEquals(Arrays.asList("type", "name", "list"), names(chosen), "columns: those, in that order");
    assertEquals(Arrays.asList("*PGM", "PGM1", "objects"), Inventory.texts(chosen.path("rows").get(0)));
    assertEquals("list", names(Inventory.rows(inv, Inventory.lists(json("['objects','members']")), null)).get(0), "two lists: list first");
    for (String wrong : new String[] { "['owner','size2']", "[]" }) {
      try {
        Inventory.columns(json(wrong));
        throw new AssertionError("refused: " + wrong);
      } catch (IllegalArgumentException expected) { /* before anything is taken or saved */ }
    }

    ObjectNode files = inv.deepCopy();
    Inventory.only(files, Inventory.lists(json("'files'")));
    assertEquals(1, files.path("ifs").path("files").size(), "files: the folder's");
    assertFalse(files.has("objects") || files.path("ifs").has("folders"));
    try {
      Inventory.lists(json("['programs']"));
      throw new AssertionError("an unknown list is refused, before anything is taken or saved");
    } catch (IllegalArgumentException expected) {
      assertTrue(expected.getMessage().contains("ifs.files"), expected.getMessage());
    }
  }

  @Test
  void aCallsCurlibAndLiblComeAfterTheServers() throws Exception {
    List<CommandObject> hooks = McpServer.callLibraries(json("{'libl':'applib, utillib','curlib':'testlib'}"));
    assertEquals(2, hooks.size());
    assertEquals(SysCmd.CHGLIBL, hooks.get(0).getSystemCommand());
    assertEquals("APPLIB UTILLIB", hooks.get(0).get(ParamCmd.LIBL));
    assertEquals("TESTLIB", hooks.get(1).get(ParamCmd.CURLIB));
    assertTrue(McpServer.callLibraries(json("{'since':'HEAD'}")).isEmpty(), "without them: the server's own only");
    /* they go after the spec's last library list command, a Cmd's (qualified) too */
    assertTrue(BuildSpec.changesLibraryList(CommandObject.raw("QSYS/CHGCURLIB CURLIB(LIBA)")));
    assertTrue(BuildSpec.changesLibraryList(CommandObject.raw("addlible lib(LIBA)")));
    assertFalse(BuildSpec.changesLibraryList(CommandObject.raw("CHGCURDIR DIR('/home')")));
    for (String wrong : new String[] { "{'curlib':'A B'}", "{'curlib':'TOOLONGNAME1'}", "{'libl':''}", "{'libl':'A;B'}" }) {
      try {
        McpServer.callLibraries(json(wrong));
        throw new AssertionError("refused: " + wrong);
      } catch (IllegalArgumentException expected) { /* before anything runs */ }
    }
  }

  /* A connection whose OBJECT_STATISTICS has LIB1's ORD1 *PGM, ORD1 *FILE and ORD2 *PGM; generic names refused */
  private static Connection objectStatistics(List<String> asked) {
    return objectStatistics(asked, new SQLException("generic name not taken", "42704"), 0, new int[1]);
  }

  /* generic: what a generic name gets; many: that many more LIB1 programs (MANYn *PGM); read: rows read */
  private static Connection objectStatistics(List<String> asked, SQLException generic, int many, int[] read) {
    List<String[]> there = new ArrayList<String[]>(Arrays.asList(new String[][] { { "ORD1", "*FILE" }, { "ORD1", "*PGM" }, { "ORD2", "*PGM" } }));
    for (int i = 0; i < Math.max(0, many); i++) there.add(new String[] { "MANY" + i, "*PGM" });
    String[] params = new String[3];
    InvocationHandler rows = new InvocationHandler() {
      List<String[]> left;
      String[] row;
      public Object invoke(Object proxy, Method m, Object[] a) throws SQLException {
        switch (m.getName()) {
          case "setString": params[(Integer) a[0] - 1] = (String) a[1]; return null;
          case "setQueryTimeout": case "close": return null;
          case "executeQuery":
            asked.add(String.join(" ", params));
            if (params[2].endsWith("*") && !params[2].equals("*ALL")) throw generic;
            left = new ArrayList<String[]>();
            for (String[] t : there) if (params[0].equals("LIB1") && (params[2].equals("*ALL") || params[2].equals(t[0])) && params[1].contains(t[1])) left.add(t);
            return Proxy.newProxyInstance(ResultSet.class.getClassLoader(), new Class<?>[] { ResultSet.class }, this);
          case "next":
            if (many < 0 && read[0] == 1) throw new SQLException("read failed", "58004");
            row = left.isEmpty() ? null : left.remove(0); if (row != null) read[0]++; return row != null;
          case "getString": return row[(Integer) a[0] - 1];
          default: throw new UnsupportedOperationException(m.getName());
        }
      }
    };
    return (Connection) Proxy.newProxyInstance(Connection.class.getClassLoader(), new Class<?>[] { Connection.class },
        (proxy, m, a) -> m.getName().equals("prepareStatement")
            ? Proxy.newProxyInstance(PreparedStatement.class.getClassLoader(), new Class<?>[] { PreparedStatement.class }, rows) : null);
  }

  @Test
  void eachObjectLooksUpEachObjectsOwnType() throws Exception {
    List<String> asked = new ArrayList<String>();
    for (String order : new String[] { "'LIB1/ORD*','LIB1/ORD1'", "'LIB1/ORD1','LIB1/ORD*'" }) {
      JsonNode found = ObjectDownload.found(objectStatistics(asked),
          ObjectDownload.each(json("{'objects':[" + order + ",'LIB1/NONE','LIB9/ORD1'],'eachObject':true,'type':'*PGM *FILE'}")));
      assertEquals(Arrays.asList("LIB1/ORD1 *FILE", "LIB1/ORD1 *PGM", "LIB1/ORD2 *PGM"), Inventory.texts(found.path("objects")), order);
      assertEquals(2, found.path("notFound").size(), "an entry another one also found is found: " + found);
      assertTrue(found.path("notFound").get(0).asText().startsWith("LIB1/NONE *FILE *PGM: no such object"), found.toString());
    }
    assertTrue(asked.contains("LIB1 *FILE *PGM ORD*") && asked.contains("LIB1 *FILE *PGM *ALL"),
        "a generic name is given to OBJECT_STATISTICS first, the library's objects where it is refused: " + asked);
    List<ObjectNode> parts = ObjectDownload.parts(ObjectDownload.each(json("{'objects':['LIB1/ORD*'],'eachObject':true,'type':'*PGM *FILE'}")),
        ObjectDownload.found(objectStatistics(asked), ObjectDownload.each(json("{'objects':['LIB1/ORD*'],'eachObject':true,'type':'*PGM *FILE'}"))));
    assertEquals(Arrays.asList("LIB1_ORD1.FILE.savf", "LIB1_ORD1.PGM.savf", "LIB1_ORD2.savf"),
        Arrays.asList(parts.get(0).path("name").asText(), parts.get(1).path("name").asText(), parts.get(2).path("name").asText()));

    /* a timeout is not a generic name refused: no wider query after it */
    asked.clear();
    JsonNode timedOut = ObjectDownload.found(objectStatistics(asked, new SQLTimeoutException("timed out"), 0, new int[1]),
        ObjectDownload.each(json("{'objects':['LIB1/ORD*'],'eachObject':true}")));
    assertEquals(1, asked.size(), "asked once: " + asked);
    assertTrue(timedOut.path("notFound").get(0).asText().contains("timed out"), timedOut.toString());

    /* a query that fails half way: what it had added is taken back, what another entry found stays */
    JsonNode half = ObjectDownload.found(objectStatistics(asked, null, -1, new int[1]),
        ObjectDownload.each(json("{'objects':['LIB1/ORD1'],'eachObject':true,'type':'*PGM *FILE'}")));
    assertEquals(0, half.path("objects").size(), half.toString());
    assertTrue(half.path("notFound").get(0).asText().contains("read failed"), half.toString());

    /* past the limit: refused while reading, not after the whole library came */
    int[] read = new int[1];
    try {
      ObjectDownload.found(objectStatistics(asked, null, 5000, read), ObjectDownload.each(json("{'objects':['LIB1/*ALL'],'eachObject':true,'type':'*PGM'}")));
      throw new AssertionError("more than " + ObjectDownload.MAX_OBJECTS + " objects");
    } catch (IllegalArgumentException expected) {
      assertEquals(ObjectDownload.MAX_OBJECTS + 1, read[0], "read up to one past the limit");
    }
  }

  @Test
  void theCurlibAHookSetsIsReadFromACmdToo() {
    assertEquals("LIBA", BuildSpec.curlibSet(CommandObject.raw("QSYS/CHGCURLIB CURLIB(LIBA)")));
    assertEquals("LIBB", BuildSpec.curlibSet(CommandObject.raw("chglibl libl(X Y) curlib( libb )")).toUpperCase());
    assertNull(BuildSpec.curlibSet(CommandObject.raw("CHGLIBL LIBL(X Y)")), "no CURLIB: *SAME");
    assertNull(BuildSpec.curlibSet(CommandObject.raw("CHGLIBL LIBL(X) CURLIB(*SAME)")));
    assertNull(BuildSpec.curlibSet(CommandObject.raw("ADDLIBLE LIB(CURLIB)")));
    assertEquals("LIBC", BuildSpec.curlibSet(new CommandObject(SysCmd.CHGCURLIB).put(ParamCmd.CURLIB, "LIBC")));
    assertEquals("LIBD", BuildSpec.curlibSet(CommandObject.raw("QSYS/CHGCURLIB LIBD")), "by position");
    assertEquals("LIBE", BuildSpec.curlibSet(CommandObject.raw("CHGLIBL (X Y) LIBE")));
    assertNull(BuildSpec.curlibSet(CommandObject.raw("CHGLIBL (X Y)")));
  }

  @Test
  void flatDestHasNoLibraryFolders() throws Exception {
    File project = Files.createDirectories(temp.resolve("proj")).toFile();
    for (String member : new String[] { "LIB1/QRPGLESRC/PGM1.rpgle", "LIB1/QCLSRC/PGM1.RPGLE", "LIB1/QCLSRC/CL1.clle" }) {
      Path source = project.toPath().resolve(".mc/sources/" + member);
      Files.createDirectories(source.getParent());
      Files.write(source, member.getBytes(StandardCharsets.UTF_8));
    }
    ObjectNode report = (ObjectNode) json("{'written':['.mc/sources/LIB1/QRPGLESRC/PGM1.rpgle','.mc/sources/LIB1/QCLSRC/PGM1.RPGLE',"
        + "'.mc/sources/LIB1/QCLSRC/CL1.clle']}");
    ImportDest.copy(json("{'dest':'flat','flat':true}"), report, project);
    assertEquals(Arrays.asList("PGM1.rpgle", "CL1.clle"), Inventory.texts(report.path("copiedToDest")));
    assertTrue(report.path("notCopiedToDest").get(0).asText().contains("same name"), report.toString());
    assertTrue(new File(project, "flat/CL1.clle").isFile());
    assertFalse(new File(project, "flat/LIB1").exists());
  }

  @Test
  void jarsSayWhoUploadedThem() {
    String jar = "/home/u/mc/.mc/MasterCompiler-0123456789ab.jar";
    assertTrue(SshMcpProxy.jarOrigin("U1@HOST1:22", jar).startsWith("not uploaded by this MC server"));
    SshMcpProxy.UPLOADED_JARS.add("U1@HOST1:22 " + jar);
    try {
      assertEquals("uploaded by this MC server", SshMcpProxy.jarOrigin("U1@HOST1:22", jar));
      assertTrue(SshMcpProxy.jarOrigin("U1@HOST2:22", jar).startsWith("not uploaded"), "the same path on another IBM i");
    } finally {
      SshMcpProxy.UPLOADED_JARS.remove("U1@HOST1:22 " + jar);
    }
    assertTrue(SshMcpProxy.JAR.matcher("MasterCompiler-0123456789ab.jar").matches());
  }
}
