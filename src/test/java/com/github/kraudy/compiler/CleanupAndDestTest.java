package com.github.kraudy.compiler;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.io.File;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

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
}
