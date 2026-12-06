package com.github.kraudy.compiler;

import java.io.File;
import java.io.IOException;
import java.nio.file.FileVisitResult;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.SimpleFileVisitor;
import java.nio.file.attribute.BasicFileAttributes;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import com.ibm.as400.access.AS400;
import com.ibm.as400.access.IFSFile;

/**
 * Discovers compileable source files under a root directory.
 * Prefers the local filesystem when the path exists locally; otherwise walks IFS.
 */
public class SourceScanner {
  private static final Logger logger = LoggerFactory.getLogger(SourceScanner.class);

  private static final Set<String> SKIP_DIRS = new HashSet<String>(
      Arrays.asList(".git", ".mc", "target", "node_modules"));
  private static final Set<String> SKIP_EXTENSIONS = new HashSet<String>(
      Arrays.asList(".yaml", ".yml", ".md", ".txt", ".class", ".jar", ".png", ".jpg", ".gif"));

  private final AS400 system; // may be null when scanning local only
  private final boolean verbose;

  public SourceScanner(AS400 system, boolean verbose) {
    this.system = system;
    this.verbose = verbose;
  }

  public static final class CandidateSource {
    /** Absolute path usable for reading (local or IFS). */
    public final String absolutePath;
    /** Path relative to scan root, using forward slashes (for SRCSTMF). */
    public final String relativePath;
    public final String fileName;
    /** Pre-parsed target identity (may be null if constructed directly outside scan). */
    final SourceNaming.ParsedName parsed;

    public CandidateSource(String absolutePath, String relativePath, String fileName) {
      this(absolutePath, relativePath, fileName, null);
    }

    CandidateSource(String absolutePath, String relativePath, String fileName, SourceNaming.ParsedName parsed) {
      this.absolutePath = absolutePath;
      this.relativePath = relativePath;
      this.fileName = fileName;
      this.parsed = parsed;
    }
  }

  /**
   * Walk {@code root} and return candidates whose basename parses as an MC source.
   */
  public List<CandidateSource> scan(String root) throws Exception {
    if (root == null || root.trim().isEmpty()) {
      throw new IllegalArgumentException("Scan root path is required");
    }
    notTargets.clear();

    String normalizedRoot = root.trim();
    // Strip trailing slashes except root "/"
    while (normalizedRoot.length() > 1
        && (normalizedRoot.endsWith("/") || normalizedRoot.endsWith("\\"))) {
      normalizedRoot = normalizedRoot.substring(0, normalizedRoot.length() - 1);
    }

    File localRoot = new File(normalizedRoot);
    if (localRoot.isDirectory()) {
      if (verbose) logger.info("Scanning local directory: {}", localRoot.getAbsolutePath());
      return scanLocal(localRoot.toPath());
    }

    if (system == null) {
      throw new IllegalArgumentException(
          "Scan root not found locally and no AS400 connection for IFS: " + normalizedRoot);
    }

    IFSFile ifsRoot = new IFSFile(system, normalizedRoot);
    if (!ifsRoot.exists() || !ifsRoot.isDirectory()) {
      throw new IllegalArgumentException("Scan root not found (local or IFS): " + normalizedRoot);
    }
    if (verbose) logger.info("Scanning IFS directory: {}", normalizedRoot);
    return scanIfs(ifsRoot, normalizedRoot);
  }

  private static final class LocalEntry {
    final Path file;
    final String fileName;
    final String relativePath;
    LocalEntry(Path file, String fileName, String relativePath) {
      this.file = file;
      this.fileName = fileName;
      this.relativePath = relativePath;
    }
  }

  private List<CandidateSource> scanLocal(final Path root) throws IOException {
    final List<LocalEntry> entries = new ArrayList<LocalEntry>();
    Files.walkFileTree(root, new SimpleFileVisitor<Path>() {
      @Override
      public FileVisitResult preVisitDirectory(Path dir, BasicFileAttributes attrs) {
        if (!dir.equals(root)) {
          Path name = dir.getFileName();
          if (name != null && SKIP_DIRS.contains(name.toString().toLowerCase(Locale.ROOT))) {
            return FileVisitResult.SKIP_SUBTREE;
          }
        }
        return FileVisitResult.CONTINUE;
      }

      @Override
      public FileVisitResult visitFile(Path file, BasicFileAttributes attrs) {
        if (!attrs.isRegularFile() && !(attrs.isSymbolicLink() && Files.isRegularFile(file))) {
          return FileVisitResult.CONTINUE;
        }
        String fileName = file.getFileName().toString();
        if (shouldSkipFileName(fileName)) return FileVisitResult.CONTINUE;
        entries.add(new LocalEntry(file, fileName, root.relativize(file).toString().replace('\\', '/')));
        return FileVisitResult.CONTINUE;
      }
    });

    /* Same order on every OS (Path order is case-insensitive on Windows): it decides which of two
       same-named sources is kept and the order of independent targets */
    Collections.sort(entries, (a, b) -> a.relativePath.compareTo(b.relativePath));

    List<CandidateSource> result = new ArrayList<CandidateSource>(entries.size());
    for (LocalEntry entry : entries) {
      SourceNaming.ParsedName parsed = acceptOrSkip(entry.fileName, entry.relativePath);
      if (parsed != null) {
        result.add(new CandidateSource(entry.file.toAbsolutePath().toString(), entry.relativePath, entry.fileName, parsed));
      }
    }
    if (verbose) logger.info("Found {} source candidates under {}", result.size(), root);
    return result;
  }

  private List<CandidateSource> scanIfs(IFSFile dir, String rootPath) throws Exception {
    List<CandidateSource> result = new ArrayList<CandidateSource>();
    scanIfsRecursive(dir, rootPath, result);
    Collections.sort(result, (a, b) -> a.relativePath.compareTo(b.relativePath));  // same order as a local scan
    if (verbose) logger.info("Found {} source candidates under {}", result.size(), rootPath);
    return result;
  }

  private void scanIfsRecursive(IFSFile dir, String rootPath, List<CandidateSource> out)
      throws Exception {
    IFSFile[] children = dir.listFiles();
    if (children == null) return;

    for (IFSFile child : children) {
      String fileName = child.getName();
      if (child.isDirectory()) {
        if (SKIP_DIRS.contains(fileName.toLowerCase(Locale.ROOT))) continue;
        scanIfsRecursive(child, rootPath, out);
        continue;
      }
      if (!child.isFile()) continue;
      if (shouldSkipFileName(fileName)) continue;

      String path = child.getPath();
      String relativePath = toRelative(rootPath, path);
      SourceNaming.ParsedName parsed = acceptOrSkip(fileName, relativePath);
      if (parsed != null) {
        out.add(new CandidateSource(path, relativePath, fileName, parsed));
      }
    }
  }

  /* Files named as sources that are not targets: relative path -> why, and the names that would be (SourceNaming.notTarget) */
  private final Map<String, String> notTargets = new LinkedHashMap<String, String>();

  public Map<String, String> notTargets() {
    return notTargets;
  }

  /* Single-pass parse: returns ParsedName when accepted, else records why in notTargets when named as a source */
  private SourceNaming.ParsedName acceptOrSkip(String fileName, String relativePath) {
    SourceNaming.ParseResult parsed = SourceNaming.parse(fileName);
    if (parsed.parsed != null) return parsed.parsed;
    if (parsed.notTargetReason != null) notTargets.put(relativePath, parsed.notTargetReason);
    if (verbose) logger.info("Skipping unrecognized source name: {}", fileName);
    return null;
  }

  private static String toRelative(String root, String absolute) {
    String r = root.endsWith("/") ? root : root + "/";
    if (absolute.startsWith(r)) {
      return absolute.substring(r.length());
    }
    if (absolute.startsWith(root) && absolute.length() > root.length()
        && absolute.charAt(root.length()) == '/') {
      return absolute.substring(root.length() + 1);
    }
    return absolute;
  }

  private static boolean shouldSkipFileName(String fileName) {
    int dot = fileName.lastIndexOf('.');
    if (dot < 0) return false;
    return SKIP_EXTENSIONS.contains(fileName.substring(dot).toLowerCase(Locale.ROOT));
  }
}
