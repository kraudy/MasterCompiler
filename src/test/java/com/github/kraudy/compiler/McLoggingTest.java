package com.github.kraudy.compiler;

import static org.junit.jupiter.api.Assertions.*;

import java.io.ByteArrayOutputStream;
import java.io.PrintStream;
import java.nio.charset.StandardCharsets;

import org.junit.jupiter.api.Test;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.slf4j.event.Level;

/* Lightweight SLF4J provider: hierarchical levels, dynamic System.out redirection, formatting */
class McLoggingTest {

  @Test
  void hierarchicalLevelsAndDynamicUpdate() {
    String parent = "com.github.kraudy.compiler.mclogtest";
    String child = parent + ".Leaf";
    Logger logger = LoggerFactory.getLogger(child);

    McLogging.setLevel(parent, Level.WARN);
    assertFalse(logger.isInfoEnabled());
    assertTrue(logger.isWarnEnabled());
    assertTrue(logger.isErrorEnabled());

    McLogging.setLevel(child, Level.DEBUG);
    assertTrue(logger.isDebugEnabled());
    assertFalse(logger.isTraceEnabled());

    McLogging.setLevel(child, Level.ERROR);
    assertFalse(logger.isWarnEnabled());
    assertTrue(logger.isErrorEnabled());
  }

  @Test
  void formatsArgumentsAndFollowsRedirectedStdout() {
    String name = "com.github.kraudy.compiler.mclogtest.Redirect";
    McLogging.setLevel(name, Level.INFO);
    Logger logger = LoggerFactory.getLogger(name);

    PrintStream original = System.out;
    ByteArrayOutputStream captured = new ByteArrayOutputStream();
    try {
      System.setOut(new PrintStream(captured, true));
      logger.debug("suppressed {}", 1);
      logger.info("built {} in {}ms", "HELLO", 42);
      logger.error("boom {}", "X", new IllegalStateException("bad"));
    } finally {
      System.setOut(original);
    }

    String out = new String(captured.toByteArray(), StandardCharsets.UTF_8);
    assertFalse(out.contains("suppressed"), out);
    assertTrue(out.contains("INFO  "), out);
    assertTrue(out.contains("built HELLO in 42ms"), out);
    assertTrue(out.contains("ERROR "), out);
    assertTrue(out.contains("boom X"), out);
    assertTrue(out.contains("IllegalStateException: bad"), out);
  }
}
