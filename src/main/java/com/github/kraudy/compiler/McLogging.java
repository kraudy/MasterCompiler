package com.github.kraudy.compiler;

import java.io.PrintStream;
import java.time.LocalTime;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicLong;

import org.slf4j.ILoggerFactory;
import org.slf4j.IMarkerFactory;
import org.slf4j.Logger;
import org.slf4j.Marker;
import org.slf4j.event.Level;
import org.slf4j.helpers.BasicMarkerFactory;
import org.slf4j.helpers.LegacyAbstractLogger;
import org.slf4j.helpers.MessageFormatter;
import org.slf4j.helpers.NOPMDCAdapter;
import org.slf4j.spi.MDCAdapter;
import org.slf4j.spi.SLF4JServiceProvider;

/*
 * Lightweight SLF4J 2.0 provider for MasterCompiler: zero XML parsing, fast cold start on PASE Java 8,
 * hierarchical per-package/class levels, and dynamic System.out resolution so Stdio/MCP stdout redirection works.
 */
public final class McLogging implements SLF4JServiceProvider {

  private static final ConcurrentHashMap<String, Level> LEVELS = new ConcurrentHashMap<String, Level>();
  private static final AtomicLong LEVEL_EPOCH = new AtomicLong(1L);

  static {
    LEVELS.put(Logger.ROOT_LOGGER_NAME, Level.INFO);
    LEVELS.put("com.github.kraudy.compiler", Level.DEBUG);
  }

  private ILoggerFactory loggerFactory;
  private IMarkerFactory markerFactory;
  private MDCAdapter mdcAdapter;

  public static void setLevel(Class<?> type, Level level) {
    setLevel(type.getName(), level);
  }

  public static void setLevel(String name, Level level) {
    if (name == null || level == null) return;
    LEVELS.put(name, level);
    LEVEL_EPOCH.incrementAndGet();
  }

  static Level resolveLevel(String name) {
    if (name != null) {
      String current = name;
      while (true) {
        Level found = LEVELS.get(current);
        if (found != null) return found;
        int dot = current.lastIndexOf('.');
        if (dot < 0) break;
        current = current.substring(0, dot);
      }
    }
    Level root = LEVELS.get(Logger.ROOT_LOGGER_NAME);
    return root != null ? root : Level.INFO;
  }

  @Override
  public ILoggerFactory getLoggerFactory() {
    return loggerFactory;
  }

  @Override
  public IMarkerFactory getMarkerFactory() {
    return markerFactory;
  }

  @Override
  public MDCAdapter getMDCAdapter() {
    return mdcAdapter;
  }

  @Override
  public String getRequestedApiVersion() {
    return "2.0.99";
  }

  @Override
  public void initialize() {
    loggerFactory = new Factory();
    markerFactory = new BasicMarkerFactory();
    mdcAdapter = new NOPMDCAdapter();
  }

  private static final class Factory implements ILoggerFactory {
    private final ConcurrentHashMap<String, Logger> loggers = new ConcurrentHashMap<String, Logger>();

    @Override
    public Logger getLogger(String name) {
      String key = name == null ? Logger.ROOT_LOGGER_NAME : name;
      Logger existing = loggers.get(key);
      if (existing != null) return existing;
      Logger created = new McLogger(key);
      Logger prev = loggers.putIfAbsent(key, created);
      return prev != null ? prev : created;
    }
  }

  private static final class McLogger extends LegacyAbstractLogger {
    private static final long serialVersionUID = 1L;
    private final String shortName;
    private volatile long cachedEpoch = -1L;
    private volatile int threshold = Level.INFO.toInt();

    McLogger(String name) {
      this.name = name;
      this.shortName = abbreviate(name, 36);
    }

    private int threshold() {
      long epoch = LEVEL_EPOCH.get();
      if (cachedEpoch != epoch) {
        threshold = resolveLevel(name).toInt();
        cachedEpoch = epoch;
      }
      return threshold;
    }

    @Override public boolean isTraceEnabled() { return threshold() <= Level.TRACE.toInt(); }
    @Override public boolean isDebugEnabled() { return threshold() <= Level.DEBUG.toInt(); }
    @Override public boolean isInfoEnabled()  { return threshold() <= Level.INFO.toInt(); }
    @Override public boolean isWarnEnabled()  { return threshold() <= Level.WARN.toInt(); }
    @Override public boolean isErrorEnabled() { return threshold() <= Level.ERROR.toInt(); }

    @Override
    protected String getFullyQualifiedCallerName() {
      return null;
    }

    @Override
    protected void handleNormalizedLoggingCall(Level level, Marker marker, String messagePattern,
        Object[] arguments, Throwable throwable) {
      if (level.toInt() < threshold()) return;
      String msg = arguments != null && arguments.length > 0
          ? MessageFormatter.basicArrayFormat(messagePattern, arguments)
          : (messagePattern == null ? "null" : messagePattern);
      String lvl = level.name();
      StringBuilder line = new StringBuilder(msg.length() + 80);
      appendTime(line, LocalTime.now());
      line.append(" [").append(Thread.currentThread().getName()).append("] ")
          .append(lvl);
      for (int i = lvl.length(); i < 5; i++) line.append(' ');
      line.append(' ').append(shortName).append(" - ").append(msg);

      PrintStream out = System.out;
      synchronized (out) {
        out.println(line.toString());
        if (throwable != null) throwable.printStackTrace(out);
      }
    }

    private static void appendTime(StringBuilder sb, LocalTime t) {
      int h = t.getHour();
      int m = t.getMinute();
      int s = t.getSecond();
      int ms = t.getNano() / 1_000_000;
      sb.append((char) ('0' + h / 10)).append((char) ('0' + h % 10)).append(':')
          .append((char) ('0' + m / 10)).append((char) ('0' + m % 10)).append(':')
          .append((char) ('0' + s / 10)).append((char) ('0' + s % 10)).append('.')
          .append((char) ('0' + ms / 100)).append((char) ('0' + (ms / 10) % 10)).append((char) ('0' + ms % 10));
    }

    private static String abbreviate(String name, int maxLen) {
      if (name == null || name.length() <= maxLen) return name == null ? "" : name;
      String[] parts = name.split("\\.");
      int len = name.length();
      StringBuilder sb = new StringBuilder(maxLen + 16);
      for (int i = 0; i < parts.length; i++) {
        if (i > 0) sb.append('.');
        if (i < parts.length - 1 && len > maxLen && parts[i].length() > 1) {
          sb.append(parts[i].charAt(0));
          len -= (parts[i].length() - 1);
        } else {
          sb.append(parts[i]);
        }
      }
      return sb.toString();
    }
  }
}
