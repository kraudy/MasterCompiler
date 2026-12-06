package com.github.kraudy.compiler;

import static org.junit.jupiter.api.Assertions.*;

import org.junit.jupiter.api.Test;

import com.fasterxml.jackson.databind.JsonNode;

public class MigratorTest {

  @Test
  void theSourceFileIsLookedForInItsOwnLibrary() {
    TargetKey key = new TargetKey("ROBKRAUDY2.COU200.PGM.RPG");
    assertEquals("ROBKRAUDY2/QRPGSRC", key.getQualifiedSourceFile());
    assertEquals("AND SYSTEM_TABLE_SCHEMA = 'ROBKRAUDY2' ", Migrator.sourceLibraryFilter(key));
  }

  @Test
  void theSourceFileIsLookedForWhereIbmIResolvesIt() {
    TargetKey explicit = new TargetKey("ROBKRAUDYB.BTID.DSPF.DDS");
    assertEquals("'ROBKRAUDYB'", Migrator.sourceFileSchema(explicit), "a library named: only there, on the list or not");

    TargetKey curlib = new TargetKey("curlib.btid.dspf.dds");
    assertTrue(Migrator.sourceFileSchema(curlib).contains("TYPE = 'CURRENT'"), "*CURLIB: the current library only");

    TargetKey libl = new TargetKey("ROBKRAUDYB.BTID.DSPF.DDS");
    libl.setLibrary("*LIBL");
    String first = Migrator.sourceFileSchema(libl);
    assertTrue(first.contains("ORDER BY L.ORDINAL_POSITION FETCH FIRST 1 ROW ONLY"), "*LIBL: the first library that has it");
    assertTrue(first.contains("'" + libl.getSourceFile() + "'"), first);
  }

  @Test
  void cleanRemovesOnlyMembersMcCreatedForThatTarget() throws Exception {
    String id = "PUB400 ROBKRAUDY1/QDSPFSRC(BTID)";
    String target = "ROBKRAUDY1.BTID.DSPF.DDS";
    JsonNode created = TestFakes.json("{'changed':'a','sourceUpdated':'b','created':true,'target':'" + target + "'}");
    assertTrue(Migrator.cleanable(id, created, "PUB400", "robkraudy1", target));
    assertFalse(Migrator.cleanable(id, created, "PUB400", "ROBKRAUDY1", "ROBKRAUDY1.BTID.PGM.CLP"));
    assertFalse(Migrator.cleanable(id, created, "OTHER", "ROBKRAUDY1", target));
    assertFalse(Migrator.cleanable(id, created, "PUB400", "ROBKRAUDY2", target));
    JsonNode replaced = TestFakes.json("{'changed':'a','sourceUpdated':'b','target':'" + target + "'}");
    assertFalse(Migrator.cleanable(id, replaced, "PUB400", "ROBKRAUDY1", target));
    JsonNode older = TestFakes.json("{'changed':'a','sourceUpdated':'b'}");
    assertFalse(Migrator.cleanable(id, older, "PUB400", "ROBKRAUDY1", target));
  }
}
