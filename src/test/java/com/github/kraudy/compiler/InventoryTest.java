package com.github.kraudy.compiler;

import static org.junit.jupiter.api.Assertions.*;

import java.io.File;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import com.fasterxml.jackson.databind.JsonNode;

public class InventoryTest {

  @Test
  void inventoryDifferenceIsWhatIsNewOrCreatedAgain(@TempDir File project) throws Exception {
    JsonNode before = Mappers.json().readTree("{\"objects\":[{\"name\":\"A\",\"type\":\"*PGM\",\"created\":\"1\"},"
        + "{\"name\":\"B\",\"type\":\"*FILE\",\"created\":\"1\"}],\"members\":[{\"file\":\"QRPGSRC\",\"member\":\"A\",\"created\":\"1\"}],"
        + "\"ifs\":{\"files\":[{\"path\":\"/tmp/x/old\"}]}}");
    JsonNode now = Mappers.json().readTree("{\"objects\":[{\"name\":\"A\",\"type\":\"*PGM\",\"created\":\"1\"},"
        + "{\"name\":\"B\",\"type\":\"*FILE\",\"created\":\"2\"},{\"name\":\"C\",\"type\":\"*DTAARA\",\"created\":\"3\"},"
        + "{\"name\":\"V\",\"type\":\"*FILE\",\"attribute\":\"LF\",\"created\":\"3\"}],"
        + "\"members\":[{\"file\":\"QRPGSRC\",\"member\":\"A\",\"created\":\"1\"},{\"file\":\"QRPGSRC\",\"member\":\"B\",\"created\":\"2\"}],"
        + "\"ifs\":{\"files\":[{\"path\":\"/tmp/x/old\"},{\"path\":\"/tmp/x/dump.bin\"}]}}");
    JsonNode added = Inventory.diff(before, now);
    assertEquals(3, added.path("objects").size(), "B created again, C and V new");
    assertEquals("V", Inventory.deleteOrder(added.path("objects")).get(0).path("name").asText(), "the logical file first");
    assertEquals(1, added.path("members").size());
    assertEquals("/tmp/x/dump.bin", added.path("files").path(0).path("path").asText());
    assertEquals("DLTDTAARA DTAARA(DEVLIB/C)", Inventory.deleteCommand("DEVLIB", added.path("objects").path(1)));
    assertNull(Inventory.deleteCommand("DEVLIB", Mappers.json().readTree("{\"name\":\"J\",\"type\":\"*JRN\"}")), "no command: kept");
    assertThrows(IllegalArgumentException.class, () -> Inventory.file(project, "../x"));
  }
}
