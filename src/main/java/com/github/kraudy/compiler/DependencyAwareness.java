package com.github.kraudy.compiler;

import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.FileInputStream;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.BitSet;
import java.util.Collections;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import com.github.kraudy.compiler.CompilationPattern.CompCmd;
import com.github.kraudy.compiler.CompilationPattern.ObjectType;
import com.github.kraudy.compiler.CompilationPattern.ParamCmd;
import com.github.kraudy.compiler.CompilationPattern.SysCmd;
import com.ibm.as400.access.AS400;
import com.ibm.as400.access.IFSFile;
import com.ibm.as400.access.IFSFileInputStream;

/*
 * Inffer object compilation 
 * We need dependency awareness for diff build
 * For a dependency to be considered, it must be in the spec file, otherwise it is ignored.
 */
public class DependencyAwareness {
  private static final Logger logger = LoggerFactory.getLogger(DependencyAwareness.class);

  /** BNDDIR( … ) body, including colon lists: BndDir('A':'B':'C'). */
  private static final Pattern BNDDIR_BLOCK = Pattern.compile(
      "\\bBNDDIR\\s*\\(([^)]*)\\)", Pattern.CASE_INSENSITIVE | Pattern.DOTALL);

  /** One BNDDIR object name inside the parens (quoted). */
  private static final Pattern BNDDIR_NAME = Pattern.compile(
      "'([^']+)'");

  private static final Pattern DTAARA_PATTERN = Pattern.compile(
    "\\bDTAARA\\s*\\(\\s*'([^']+)'\\s*\\)", Pattern.CASE_INSENSITIVE);

    private static final Pattern EXTNAME_PATTERN = Pattern.compile(
    "\\bEXTNAME\\s*\\(\\s*['\"]?([A-Z0-9$#@_]{1,10})['\"]?\\s*\\)", Pattern.CASE_INSENSITIVE);

  // Pattern for free-format DCL-F (captures the file name, possibly qualified)
  private static final Pattern FREE_DCL_F = Pattern.compile(
      "DCL-F\\s+([A-Z0-9$#@_./]+?)\\s+", Pattern.CASE_INSENSITIVE);

  // Pattern for embedded SQL table references (FROM, JOIN, INTO, UPDATE, DELETE FROM, INSERT INTO)
  private static final Pattern SQL_TABLE = Pattern.compile(
    "\\b(FROM|JOIN|UPDATE|(?:INSERT|MERGE)\\s+INTO)\\s+([\"']?[\\w$#@_./]+[\"']?)",  // a bare INTO names variables
    Pattern.CASE_INSENSITIVE);

  // Improved: captures table + optional implicit alias, stops before comma or explicit join parts
  private static final Pattern SQL_FROM_JOIN_PATTERN = Pattern.compile(
      "\\b(FROM|JOIN)\\s+([\"']?[A-Z0-9$#@_./]+[\"']?)(\\s+[A-Z0-9$#@_]+)?"
      + "(?:\\s+(?:INNER|LEFT|RIGHT|FULL)?\\s*(?:OUTER)?\\s*JOIN|\\s+ON|\\s+AS\\s+[A-Z0-9$#@_]+)?",
      Pattern.CASE_INSENSITIVE | Pattern.DOTALL);

  // New: for additional comma-separated tables (quoted + optional implicit alias)
  private static final Pattern SQL_COMMA_TABLE_PATTERN = Pattern.compile(
      "\\s*,\\s*([\"']?[A-Z0-9$#@_./]+[\"']?)(\\s+[A-Z0-9$#@_]+)?",
      Pattern.CASE_INSENSITIVE);

  // Pattern for REF(filename) in DDS (for PF)
  private static final Pattern DDS_REF_PATTERN = Pattern.compile(
      "\\bREF\\s*\\(\\s*([A-Z0-9$#@_]{1,10})\\s*\\)", Pattern.CASE_INSENSITIVE);
  
  // Pattern for PFILE(basepf) in DDS (for LF)
  private static final Pattern DDS_PFILE_PATTERN = Pattern.compile(
      "\\bPFILE\\s*\\(\\s*([A-Z0-9$#@_]{1,10})\\s*\\)", Pattern.CASE_INSENSITIVE);

  /* Pattern for REFFLD(filename) in DDS (for DSPF, PRTF) */
  private static final Pattern DDS_REFFLD_PATTERN = Pattern.compile(
    "REFFLD\\s*\\(\\s*([A-Z0-9$#@_]{1,10}(?:/[A-Z0-9$#@_]{1,10})?)"
    + "(?:\\s+(?:(?:\\*LIBL|[A-Z0-9$#@_]{1,10})/)?([A-Z0-9$#@_]{1,10}))?\\s*\\)",
    Pattern.CASE_INSENSITIVE);

  /* Pattern for Extpgm(pgm) in  */
  private static final Pattern EXTPGM_PATTERN = Pattern.compile(
    "\\bEXTPGM\\s*\\(\\s*'([^']+)'\\s*\\)", Pattern.CASE_INSENSITIVE);

   // Pattern 1: CALL PGM(ORD100) or CALL PGM('MYLIB/ORD100') 
  private static final Pattern CALL_PGM_PATTERN = Pattern.compile(
    "\\bCALL\\s+PGM\\s*\\(\\s*['\"]?([^'\"\\)]+)['\"]?\\s*\\)",Pattern.CASE_INSENSITIVE);

  // Pattern 2: OPM-style CALL ORD100C or CALL 'ORD100C' (optionally followed by PARM)
  private static final Pattern CALL_DIRECT_PGM_PATTERN = Pattern.compile(
      "\\bCALL\\s+(['\"]?)([A-Z0-9$#@_]{1,10})\\1(?:\\s+PARM|\\s|$)",Pattern.CASE_INSENSITIVE | Pattern.MULTILINE);

  // Binder language: EXPORT SYMBOL('PROCNAME')
  private static final Pattern BND_EXPORT_SYMBOL = Pattern.compile(
      "\\bEXPORT\\s+SYMBOL\\s*\\(\\s*'([^']+)'\\s*\\)", Pattern.CASE_INSENSITIVE);

  /** RPG /copy or /include path (not //commented). */
  private static final Pattern COPY_INCLUDE_DIR = Pattern.compile(
      "^\\s*/\\s*(copy|include)\\s+(\\S+)", Pattern.CASE_INSENSITIVE);

  /** Free-form dcl-pr Name … */
  private static final Pattern DCL_PR_NAME = Pattern.compile(
      "\\bdcl-pr\\s+([A-Z0-9$#@_]+)\\b", Pattern.CASE_INSENSITIVE);

  /**
   * Fixed-format D-spec prototype: col 6 = D, name, then PR or … continuation.
   * e.g. {@code      DGetArtDesc       PR} or {@code      DGetArtRefSalPrice...}
   */
  private static final Pattern FIXED_D_PR = Pattern.compile(
      "^.{5}[Dd]\\s*([A-Z0-9$#@_]+)(?:\\s*\\.\\.\\.|\\s+PR\\b)",
      Pattern.CASE_INSENSITIVE);

  private static final Pattern EXPORT_PROC_PATTERN = Pattern.compile(
      "\\bdcl-proc\\s+([A-Z0-9_]+)\\b.*?\\bexport\\b",
      Pattern.CASE_INSENSITIVE | Pattern.DOTALL);
  private static final Pattern FIXED_EXPORT_PROC_PATTERN = Pattern.compile(
      "^\\s*P\\s*([A-Z0-9]+)\\s+B\\b.*\\bEXPORT\\b",
      Pattern.CASE_INSENSITIVE | Pattern.MULTILINE);
  private static final Pattern IDENT_128 = Pattern.compile("[A-Z0-9$#@_]{1,128}");
  private static final Pattern IDENT_10 = Pattern.compile("[A-Z0-9$#@_]{1,10}");
  private static final Pattern SQL_IDENT_10 = Pattern.compile("[A-Z$#@][A-Z0-9$#@_]{0,9}");
  private static final Pattern SQL_STRING_LITERAL = Pattern.compile("'(?:[^']|'')*'");

  private final AS400 system;
  private final boolean debug;
  private final boolean verbose;
  private final Map<String, TargetKey> keyLookup = new HashMap<>();

  /** Project *CMD targets keyed by upper-case object name (command name). */
  private final Map<String, TargetKey> projectCmds = new HashMap<>();

  /** Statement-leading match for project CMD names; rebuilt each detectDependencies run. */
  private Pattern projectCmdStmtPattern;

  private final ConcurrentHashMap<TargetKey, List<String>> targetLogs = new ConcurrentHashMap<>();
  private final AtomicInteger processed = new AtomicInteger();
  private int totalTargets = 0;

  private final Map<String, String> fileOverrideMap = new HashMap<>();  // overriddenName -> actualToFile

  private final ConcurrentHashMap<String, TargetKey> exportedProcToModule = new ConcurrentHashMap<>();

  /** Upper-case export symbol → *SRVPGM that provides it. */
  private final Map<String, TargetKey> exportToSrvpgm = new HashMap<>();

  /** BNDDIR object name (upper) → *SRVPGM targets registered via ADDBNDDIRE. */
  private final Map<String, Set<TargetKey>> bnddirMembership = new HashMap<>();

  /** *MODULE → BNDDIR names from ctl-opt / H-spec (not compile edges). */
  private final ConcurrentHashMap<TargetKey, Set<String>> moduleBndDirs = new ConcurrentHashMap<>();

  /** Per-run precomputed indexes & caches (cleared in finally at end of detectDependencies). */
  private final Map<TargetKey, Set<String>> srvpgmModulesIndex = new HashMap<TargetKey, Set<String>>();
  private final Map<String, TargetKey> moduleToSrvpgmIndex = new HashMap<String, TargetKey>();
  private final ConcurrentHashMap<String, String> sourceCache = new ConcurrentHashMap<String, String>();
  private final ConcurrentHashMap<String, Set<String>> includeProtoCache = new ConcurrentHashMap<String, Set<String>>();
  private final ConcurrentHashMap<String, Set<String>> includeCopyPathsCache = new ConcurrentHashMap<String, Set<String>>();
  private final ConcurrentHashMap<File, Map<String, File>> dirListingCache = new ConcurrentHashMap<File, Map<String, File>>();

  /** Scan base directory for resolving relative /copy paths. */
  private String includeBaseDir;

  public DependencyAwareness(AS400 system, boolean debug, boolean verbose) {
    this.system = system;
    this.debug = debug;
    this.verbose = verbose;
  }

  public void detectDependencies(BuildSpec globalSpec) throws Exception {
    detectDependencies(globalSpec, null);
  }

  void detectDependencies(BuildSpec globalSpec, Map<String, String> preloadedSources) throws Exception {

    if (verbose) logger.info("Detecting source object dependencies");

    this.totalTargets = globalSpec.targets.size();
    this.processed.set(0);
    this.exportedProcToModule.clear();
    this.exportToSrvpgm.clear();
    this.bnddirMembership.clear();
    this.moduleBndDirs.clear();
    this.fileOverrideMap.clear();
    this.srvpgmModulesIndex.clear();
    this.moduleToSrvpgmIndex.clear();
    this.sourceCache.clear();
    this.cleanedModuleCache.clear();
    this.includeProtoCache.clear();
    this.includeCopyPathsCache.clear();
    this.dirListingCache.clear();
    this.includeBaseDir = null;

    if (preloadedSources != null && !preloadedSources.isEmpty()) {
      this.sourceCache.putAll(preloadedSources);
    }

    try {
      detectDependenciesInternal(globalSpec);
    } finally {
      /* Release per-run source and directory caches so long-lived MCP instances hold zero file text */
      this.sourceCache.clear();
      this.cleanedModuleCache.clear();
      this.includeProtoCache.clear();
      this.includeCopyPathsCache.clear();
      this.dirListingCache.clear();
    }
  }

  private void detectDependenciesInternal(BuildSpec globalSpec) throws Exception {

    keyLookup.clear();
    projectCmds.clear();
    projectCmdStmtPattern = null;
    for (TargetKey k : globalSpec.targets.keySet()) {
      keyLookup.put(k.asMapKey(), k);
      if (k.isCmd()) {
        projectCmds.put(k.getObjectName().toUpperCase(), k);
      }
    }
    if (!projectCmds.isEmpty()) {
      StringBuilder alt = new StringBuilder();
      for (String cmdName : projectCmds.keySet()) {
        if (alt.length() > 0) alt.append('|');
        alt.append(Pattern.quote(cmdName));
      }
      projectCmdStmtPattern = Pattern.compile(
          "^\\s*(?:[A-Z0-9$#@_]{1,10}:\\s*)?(" + alt + ")\\b",
          Pattern.CASE_INSENSITIVE | Pattern.MULTILINE);
    }

    /* Build override map */
    buildFileOverrideMap(globalSpec);

    /* We need the base dir because relative SRCSTMF paths resolve against it */
    String baseDir = globalSpec.getBaseDirectory();
    if (baseDir == null) throw new RuntimeException("Base directory not set in BuildSpec");

    /* Set stream file + apply MODULE from spec params onto TargetKey */
    for (Map.Entry<TargetKey, BuildSpec.TargetSpec> entry : globalSpec.targets.entrySet()) {
      TargetKey target = entry.getKey();
      BuildSpec.TargetSpec targetSpec = entry.getValue();

      if (!target.containsStreamFile() && targetSpec.params.containsKey(ParamCmd.SRCSTMF)) {
        String relPath = targetSpec.params.get(ParamCmd.SRCSTMF);
        if (relPath != null && !relPath.isEmpty()) {
          target.setStreamSourceFile(relPath);
        }
      }

      /* MODULE must be on TargetKey before CRTSRVPGM dep resolution */
      if (targetSpec.params.containsKey(ParamCmd.MODULE)) {
        String modules = targetSpec.params.get(ParamCmd.MODULE);
        if (modules != null && !modules.trim().isEmpty()) {
          try {
            target.put(ParamCmd.MODULE, modules.trim());
          } catch (Exception ignore) {
            /* invalid for non-srvpgm — ignore */
          }
        }
      }

      /* BNDDIR param naming a project binding directory: build it first, as a ctl-opt BNDDIR does */
      if (!target.isModule() && targetSpec.params.containsKey(ParamCmd.BNDDIR)) {
        for (String dir : Utilities.WHITESPACE.split(targetSpec.params.get(ParamCmd.BNDDIR).trim())) {
          String name = dir.substring(dir.indexOf('/') + 1).toUpperCase();
          TargetKey bndDirDep = keyLookup.get(name + "." + ObjectType.BNDDIR.name());
          if (bndDirDep != null && bndDirDep.isBndDir()) {
            target.addChild(bndDirDep);
            bndDirDep.addFather(target);
          } else if (!name.startsWith("*")) {
            target.addExternal("*BNDDIR", name);
          }
        }
      }

      /* Explicit PGM from YAML for CRTCMD (overrides later source inference) */
      if (target.isCmd() && targetSpec.params.containsKey(ParamCmd.PGM)) {
        String pgm = targetSpec.params.get(ParamCmd.PGM);
        if (pgm != null && !pgm.trim().isEmpty()) {
          try {
            target.put(ParamCmd.PGM, pgm.trim());
          } catch (Exception ignore) {
            /* invalid — ignore */
          }
        }
      }
    }

    // Phase 1: Process only modules to populate the export map (deterministic target-order merge)
    List<TargetKey> moduleOrder = new ArrayList<TargetKey>();
    Map<TargetKey, CompletableFuture<Set<String>>> moduleFutures = new LinkedHashMap<TargetKey, CompletableFuture<Set<String>>>();
    for (Map.Entry<TargetKey, BuildSpec.TargetSpec> entry : globalSpec.targets.entrySet()) {
      TargetKey target = entry.getKey();

      if (!target.isModule()) continue;
      if (!target.containsStreamFile()) continue;

      String fullPath = resolveFullPath(baseDir, target.getStreamFile());
      moduleOrder.add(target);
      moduleFutures.put(target, collectExportedProceduresAsync(target, fullPath));
    }
    if (!moduleFutures.isEmpty()) {
      CompletableFuture.allOf(moduleFutures.values().toArray(new CompletableFuture[0])).join();
      for (TargetKey mod : moduleOrder) {
        Set<String> exports = moduleFutures.get(mod).join();
        if (exports != null) {
          for (String export : exports) {
            exportedProcToModule.put(export, mod);
          }
        }
      }
    }
    showLogs(globalSpec);

    globalSpec.setExportedProcedures(exportedProcToModule);

    /* Infer MODULE lists for srvpgms from binder EXPORT symbols + export map */
    inferSrvpgmModules(globalSpec, baseDir);

    /* SRVPGM → its modules, binder source or not (EXPORT(*ALL) has none) */
    applySrvpgmModuleDeps(globalSpec);

    /* Precompute O(1) SRVPGM <-> MODULE membership indexes once for all remaining phases */
    buildSrvpgmModuleIndex(globalSpec);

    this.includeBaseDir = baseDir;
    buildExportToSrvpgmMap(globalSpec, baseDir);
    collectBnddirMembership(globalSpec);

    /* CMD → processing program when PGM param is set (YAML / scan base overlay) */
    applyCmdPgmDeps(globalSpec);

    /* Program → SRVPGM edges from ADDBNDDIRE on consumer targets */
    applyAddBndDirEDeps(globalSpec);

    List<CompletableFuture<Void>> futures = new ArrayList<>();
    for (Map.Entry<TargetKey, BuildSpec.TargetSpec> entry : globalSpec.targets.entrySet()) {
      TargetKey target = entry.getKey();

      if (!target.containsStreamFile()) {
        if (verbose) logger.info("Target " + target.asString() + " does not contains stream file to scan");
        continue;
      }

      /* Commands with no Phase 2 source extractors (CRTSRVPGM already handled in Phase 1 / binder scan) */
      if (PHASE2_SKIPPED.contains(target.getCompilationCommand())) {
        processed.incrementAndGet();
        continue;
      }

      String fullPath = resolveFullPath(baseDir, target.getStreamFile());
      futures.add(processTargetAsync(target, fullPath));
    }

    CompletableFuture.allOf(futures.toArray(new CompletableFuture[0])).join();

    /* Programs with BNDDIR('X') also depend on srvpgms registered into X via ADDBNDDIRE */
    applyBndDirMembershipFanout(globalSpec);

    /* CRTSRVPGM BNDSRVPGM from member modules' foreign *SRVPGM imports */
    applySrvpgmBndSrvPgmFromModules(globalSpec);

    /* CRTSRVPGM BNDDIR from member modules' ctl-opt (not a module compile edge) */
    applySrvpgmBndDirFromModules(globalSpec);

    showLogs(globalSpec);
    globalSpec.setDependenciesDetected(true);
  }

  /**
   * For each SRVPGM without an explicit MODULE list, map binder
   * {@code EXPORT SYMBOL('X')} names to modules via the export map.
   */
  private void inferSrvpgmModules(BuildSpec globalSpec, String baseDir) {
    for (Map.Entry<TargetKey, BuildSpec.TargetSpec> entry : globalSpec.targets.entrySet()) {
      TargetKey target = entry.getKey();
      BuildSpec.TargetSpec targetSpec = entry.getValue();

      if (!target.isServiceProgram()) continue;

      if (targetSpec.params.containsKey(ParamCmd.MODULE)) {
        String existing = targetSpec.params.get(ParamCmd.MODULE);
        if (existing != null && !existing.trim().isEmpty()) {
          try {
            target.put(ParamCmd.MODULE, existing.trim());
          } catch (Exception ignore) {}
          continue;
        }
      }

      if (!target.containsStreamFile()) continue;

      try {
        String fullPath = resolveFullPath(baseDir, target.getStreamFile());
        String sourceCode = readSource(fullPath);

        Set<String> moduleNames = new LinkedHashSet<>();
        Matcher m = BND_EXPORT_SYMBOL.matcher(sourceCode);
        while (m.find()) {
          String symbol = m.group(1).trim().toUpperCase();
          if (symbol.isEmpty()) continue;
          TargetKey mod = exportedProcToModule.get(symbol);
          if (mod != null && mod.isModule()) {
            moduleNames.add(mod.getObjectName());
          }
        }

        if (moduleNames.isEmpty()) {
          if (verbose) {
            logger.info("Could not infer MODULE list for {} (no matching EXPORT symbols)",
                target.asString());
          }
          continue;
        }

        String joined = String.join(" ", moduleNames);
        targetSpec.params.put(ParamCmd.MODULE, joined);
        target.put(ParamCmd.MODULE, joined);
        if (verbose) {
          logger.info("Inferred MODULE for {}: {}", target.asString(), joined);
        }
      } catch (Exception e) {
        logger.warn("Failed to infer MODULE for {}: {}", target.asString(), e.getMessage());
      }
    }
  }

  /*
   * Each *SRVPGM depends on the project modules it binds: its MODULE list, or the module of its own name when the
   * list is empty or *SRVPGM (CRTSRVPGM's default). Every service program, not only those with a binder source, so a
   * changed module also rebuilds a binder-less EXPORT(*ALL) one and what binds that.
   */
  private void applySrvpgmModuleDeps(BuildSpec globalSpec) {
    for (TargetKey target : globalSpec.targets.keySet()) {
      if (!target.isServiceProgram()) continue;
      List<String> modules = new ArrayList<>(target.getModulesNameList());
      if (modules.isEmpty()) modules.add(target.getObjectName());
      for (String mod : modules) {
        String name = mod.equalsIgnoreCase("*SRVPGM") ? target.getObjectName() : mod.toUpperCase();
        TargetKey modDep = keyLookup.get(name + "." + ObjectType.MODULE.name());
        if (modDep == null || !modDep.isModule()) continue;
        target.addChild(modDep);
        modDep.addFather(target);
        if (verbose) logger.info("Dependency: {} depends on {}", target.asString(), modDep.asString());
      }
    }
  }

  /**
   * For each *CMD target with an explicit {@code PGM} param (from YAML or scan
   * base overlay), put it on the TargetKey and add CMD → program when that
   * program is a build target. Does not read CMD definition source — {@code PGM}
   * is not a valid keyword on the CMD statement.
   */
  private void applyCmdPgmDeps(BuildSpec globalSpec) {
    for (Map.Entry<TargetKey, BuildSpec.TargetSpec> entry : globalSpec.targets.entrySet()) {
      TargetKey target = entry.getKey();
      BuildSpec.TargetSpec targetSpec = entry.getValue();

      if (!target.isCmd()) continue;

      /* As written: PGM(DEVLIB/RUNAPP) keeps its library; the name alone finds the target */
      String pgm = null;
      if (targetSpec.params.containsKey(ParamCmd.PGM)) {
        String existing = targetSpec.params.get(ParamCmd.PGM);
        if (existing != null && !existing.trim().isEmpty()) pgm = existing.trim();
      }
      if (pgm == null && target.containsKey(ParamCmd.PGM)) {
        String existing = target.get(ParamCmd.PGM);
        if (existing != null && !existing.trim().isEmpty()) pgm = existing.trim();
      }
      if (pgm == null) continue;
      String pgmName = stripLibQualifier(pgm);
      if (pgmName.isEmpty() || !pgmName.matches("[A-Z0-9$#@_]{1,10}")) continue;

      targetSpec.params.put(ParamCmd.PGM, pgm);
      try {
        target.put(ParamCmd.PGM, pgm);
      } catch (Exception ignore) {}

      TargetKey pgmKey = keyLookup.get(pgmName + "." + ObjectType.PGM.name());
      String library = pgm.contains("/") ? pgm.substring(0, pgm.lastIndexOf('/')).trim().toUpperCase() : null;
      if (pgmKey != null && library != null && !library.startsWith("*") && !pgmKey.isCurLib()
          && !library.equalsIgnoreCase(pgmKey.getLibrary())) {
        if (verbose) logger.info("CRTCMD PGM {} for {} names another library than the target {}: no dependency", pgm,
            target.asString(), pgmKey.asString());
        continue;
      }
      if (pgmKey == null || !pgmKey.isProgram()) {
        if (verbose) {
          logger.info("CRTCMD PGM {} for {} is not a build target (param only)",
              pgmName, target.asString());
        }
        continue;
      }

      target.addChild(pgmKey);
      pgmKey.addFather(target);
      if (verbose) {
        logger.info("CMD PGM dependency: {} depends on processing program {}",
            target.asString(), pgmKey.asString());
      }
    }
  }

  /**
   * Map export symbols to the *SRVPGM that provides them (binder EXPORT and/or
   * module exports for modules listed on the srvpgm).
   */
  private void buildSrvpgmModuleIndex(BuildSpec globalSpec) {
    for (Map.Entry<TargetKey, BuildSpec.TargetSpec> entry : globalSpec.targets.entrySet()) {
      TargetKey srv = entry.getKey();
      if (!srv.isServiceProgram()) continue;
      Set<String> modNames = new LinkedHashSet<String>();
      BuildSpec.TargetSpec ts = entry.getValue();
      if (ts != null && ts.params.containsKey(ParamCmd.MODULE)) {
        String mods = ts.params.get(ParamCmd.MODULE);
        if (mods != null) {
          for (String part : Utilities.WHITESPACE.split(mods.trim())) {
            String n = stripLibQualifier(part);
            if (n != null && !n.isEmpty()) modNames.add(n);
          }
        }
      }
      if (srv.getCompilationCommand() == CompCmd.CRTSRVPGM) {
        for (String mod : srv.getModulesNameList()) {
          String n = stripLibQualifier(mod);
          if (n != null && !n.isEmpty()) modNames.add(n);
        }
      }
      srvpgmModulesIndex.put(srv, modNames);
      for (String modName : modNames) {
        moduleToSrvpgmIndex.putIfAbsent(modName, srv);
      }
    }
  }

  private void buildExportToSrvpgmMap(BuildSpec globalSpec, String baseDir) {
    /* Group exports by module name once: O(E) instead of O(S * E) */
    Map<String, List<String>> exportsByModule = new HashMap<String, List<String>>();
    for (Map.Entry<String, TargetKey> ex : exportedProcToModule.entrySet()) {
      TargetKey mod = ex.getValue();
      if (mod == null || !mod.isModule()) continue;
      exportsByModule.computeIfAbsent(mod.getObjectName().toUpperCase(), k -> new ArrayList<String>())
          .add(ex.getKey().toUpperCase());
    }

    for (Map.Entry<TargetKey, BuildSpec.TargetSpec> entry : globalSpec.targets.entrySet()) {
      TargetKey srv = entry.getKey();
      if (!srv.isServiceProgram()) continue;

      /* Binder EXPORT SYMBOL('X') */
      if (srv.containsStreamFile()) {
        try {
          String code = readSource(resolveFullPath(baseDir, srv.getStreamFile()));
          Matcher m = BND_EXPORT_SYMBOL.matcher(code);
          while (m.find()) {
            String sym = m.group(1).trim().toUpperCase();
            if (sym.isEmpty()) continue;
            putExportSrvpgm(sym, srv);
          }
        } catch (Exception e) {
          if (verbose) {
            logger.warn("Could not read binder source for {}: {}", srv.asString(), e.getMessage());
          }
        }
      }

      /* Module list → exports from those modules */
      Set<String> modNames = srvpgmModulesIndex.getOrDefault(srv, Collections.<String>emptySet());
      for (String modName : modNames) {
        List<String> syms = exportsByModule.get(modName);
        if (syms == null) continue;
        for (String sym : syms) {
          putExportSrvpgm(sym, srv);
        }
      }
    }
    if (verbose) {
      logger.info("Export→SRVPGM map size: {}", exportToSrvpgm.size());
    }
  }

  private void putExportSrvpgm(String symbol, TargetKey srv) {
    TargetKey prev = exportToSrvpgm.putIfAbsent(symbol, srv);
    if (prev != null && !prev.equals(srv) && verbose) {
      logger.info("Export {} claimed by both {} and {} (keeping first)",
          symbol, prev.asString(), srv.asString());
    }
  }

  /** Collect BNDDIR → SRVPGM membership from all ADDBNDDIRE hooks. */
  private void collectBnddirMembership(BuildSpec globalSpec) {
    for (BuildSpec.TargetSpec spec : globalSpec.targets.values()) {
      if (spec == null) continue;
      collectBnddirMembershipFromHooks(spec.before);
      collectBnddirMembershipFromHooks(spec.after);
    }
    collectBnddirMembershipFromHooks(globalSpec.before);
    collectBnddirMembershipFromHooks(globalSpec.after);
  }

  private void collectBnddirMembershipFromHooks(List<CommandObject> hooks) {
    if (hooks == null) return;
    for (CommandObject cmd : hooks) {
      if (cmd == null || cmd.getSystemCommand() != SysCmd.ADDBNDDIRE) continue;
      if (!cmd.containsKey(ParamCmd.BNDDIR) || !cmd.containsKey(ParamCmd.OBJ)) continue;
      String bndName = stripLibQualifier(cmd.get(ParamCmd.BNDDIR));
      if (bndName == null || bndName.isEmpty()) continue;

      for (String token : cmd.get(ParamCmd.OBJ).trim().split("\\s+")) {
        if (token.isEmpty()) continue;
        String objName = stripLibQualifier(token);
        if (objName == null || objName.isEmpty()) continue;
        TargetKey srv = keyLookup.get(objName + "." + ObjectType.SRVPGM.name());
        if (srv == null || !srv.isServiceProgram()) continue;
        bnddirMembership.computeIfAbsent(bndName, k -> new LinkedHashSet<>()).add(srv);
      }
    }
  }

  /**
   * Consumer ADDBNDDIRE (program before/after): program → each OBJ *SRVPGM.
   * Srvpgm-side hooks only contribute membership (see {@link #collectBnddirMembership}).
   */
  private void applyAddBndDirEDeps(BuildSpec globalSpec) {
    for (Map.Entry<TargetKey, BuildSpec.TargetSpec> entry : globalSpec.targets.entrySet()) {
      TargetKey target = entry.getKey();
      BuildSpec.TargetSpec targetSpec = entry.getValue();
      if (targetSpec == null) continue;

      applyConsumerAddBndDirE(target, targetSpec.before);
      applyConsumerAddBndDirE(target, targetSpec.after);
    }
  }

  private void applyConsumerAddBndDirE(TargetKey target, List<CommandObject> hooks) {
    if (hooks == null || hooks.isEmpty()) return;

    for (CommandObject cmd : hooks) {
      if (cmd == null || cmd.getSystemCommand() != SysCmd.ADDBNDDIRE) continue;
      if (!cmd.containsKey(ParamCmd.OBJ)) continue;

      String objs = cmd.get(ParamCmd.OBJ);
      if (objs == null || objs.trim().isEmpty()) continue;

      for (String token : objs.trim().split("\\s+")) {
        if (token.isEmpty()) continue;
        String objName = stripLibQualifier(token.replaceAll("[()]", ""));  // (LIB/SRV *SRVPGM *IMMED): the entry's name
        if (objName == null || objName.isEmpty()) continue;
        if (!objName.matches("[A-Z0-9$#@_]{1,10}")) continue;

        TargetKey srvKey = keyLookup.get(objName + "." + ObjectType.SRVPGM.name());
        if (srvKey == null || !srvKey.isServiceProgram()) {
          if (verbose) {
            logger.info(
                "ADDBNDDIRE OBJ {} for {} is not a build-target SRVPGM (ignored for topo)",
                objName, target.asString());
          }
          continue;
        }

        /* Srvpgm registering itself: membership only (fan-out later) */
        if (target.isServiceProgram() && target.equals(srvKey)) {
          continue;
        }
        /* Srvpgm registering another srvpgm into a BNDDIR: membership only */
        if (target.isServiceProgram()) {
          continue;
        }
        /* Module that is compiled into this srvpgm: edge already exists the other way */
        if (moduleBelongsToSrvpgm(target, srvKey)) {
          if (verbose) {
            logger.info(
                "ADDBNDDIRE dependency skipped: {} is a MODULE of {} (would cycle)",
                target.asString(), srvKey.asString());
          }
          continue;
        }

        target.addChild(srvKey);
        srvKey.addFather(target);
        if (verbose) {
          logger.info(
              "ADDBNDDIRE dependency: {} depends on {} (consumer hook)",
              target.asString(), srvKey.asString());
        }
      }
    }
  }

  /**
   * Lift each member module's foreign *SRVPGM children onto the parent *SRVPGM
   * (bind-time: CRTSRVPGM must resolve those imports). Sets inferred
   * {@code BNDSRVPGM} when the spec did not already name one.
   */
  private void applySrvpgmBndSrvPgmFromModules(BuildSpec globalSpec) {
    for (Map.Entry<TargetKey, BuildSpec.TargetSpec> entry : globalSpec.targets.entrySet()) {
      TargetKey srv = entry.getKey();
      BuildSpec.TargetSpec spec = entry.getValue();
      if (srv == null || spec == null || !srv.isServiceProgram()) continue;

      Set<TargetKey> imported = new LinkedHashSet<TargetKey>();

      for (String modName : srvpgmModuleNames(srv, spec)) {
        TargetKey mod = keyLookup.get(modName + "." + ObjectType.MODULE.name());
        if (mod == null || !mod.isModule()) continue;
        for (TargetKey child : mod.getChildsList()) {
          if (child == null || !child.isServiceProgram() || child.equals(srv)) continue;
          imported.add(child);
        }
      }

      String existing = spec.params.get(ParamCmd.BNDSRVPGM);
      boolean explicit = isExplicitBndSrvPgm(existing);
      if (explicit) {
        for (String token : existing.trim().split("\\s+")) {
          if (token.isEmpty()) continue;
          String name = stripLibQualifier(token);
          if (name == null || name.isEmpty() || name.equals("*NONE") || name.equals("NONE")) {
            continue;
          }
          TargetKey other = keyLookup.get(name + "." + ObjectType.SRVPGM.name());
          if (other == null || !other.isServiceProgram() || other.equals(srv)) continue;
          imported.add(other);
        }
      }

      for (TargetKey other : imported) {
        srv.addChild(other);
        other.addFather(srv);
        if (verbose) {
          logger.info(
              "SRVPGM bind dependency: {} depends on {} (module import / BNDSRVPGM)",
              srv.asString(), other.asString());
        }
      }

      if (explicit || imported.isEmpty()) continue;

      StringBuilder joined = new StringBuilder();
      for (TargetKey other : imported) {
        if (joined.length() > 0) joined.append(' ');
        joined.append(other.getObjectName());
      }
      spec.params.put(ParamCmd.BNDSRVPGM, joined.toString());
      try {
        srv.put(ParamCmd.BNDSRVPGM, joined.toString());
      } catch (Exception ignore) {}
      if (verbose) {
        logger.info("Inferred BNDSRVPGM for {}: {}", srv.asString(), joined);
      }
    }
  }

  private static boolean isExplicitBndSrvPgm(String value) {
    if (value == null) return false;
    String s = value.trim();
    if (s.isEmpty()) return false;
    String upper = s.toUpperCase();
    return !upper.equals("*NONE") && !upper.equals("NONE");
  }

  /**
   * Bind-time: parent *SRVPGM depends on BNDDIRs named in member modules'
   * ctl-opt. Skips D when S is already a member of D (S → D → S).
   */
  private void applySrvpgmBndDirFromModules(BuildSpec globalSpec) {
    if (moduleBndDirs.isEmpty()) return;

    for (Map.Entry<TargetKey, BuildSpec.TargetSpec> entry : globalSpec.targets.entrySet()) {
      TargetKey srv = entry.getKey();
      BuildSpec.TargetSpec spec = entry.getValue();
      if (srv == null || spec == null || !srv.isServiceProgram()) continue;

      Set<TargetKey> dirs = new LinkedHashSet<TargetKey>();
      for (String modName : srvpgmModuleNames(srv, spec)) {
        TargetKey mod = keyLookup.get(modName + "." + ObjectType.MODULE.name());
        if (mod == null) continue;
        Set<String> names = moduleBndDirs.get(mod);
        if (names == null) continue;
        for (String bndName : names) {
          TargetKey dir = keyLookup.get(bndName + "." + ObjectType.BNDDIR.name());
          if (dir == null || !dir.isBndDir()) continue;
          if (srvpgmIsMemberOf(srv, bndName)) {
            if (verbose) {
              logger.info(
                  "SRVPGM BNDDIR lift skipped: {} is a member of {} (would cycle)",
                  srv.asString(), dir.asString());
            }
            continue;
          }
          dirs.add(dir);
        }
      }

      for (TargetKey dir : dirs) {
        srv.addChild(dir);
        dir.addFather(srv);
        if (verbose) {
          logger.info(
              "SRVPGM bind BNDDIR: {} depends on {} (from member module ctl-opt)",
              srv.asString(), dir.asString());
        }
      }

      String existing = spec.params.get(ParamCmd.BNDDIR);
      boolean explicit = existing != null && !existing.trim().isEmpty();
      if (explicit || dirs.isEmpty()) continue;

      StringBuilder joined = new StringBuilder();
      for (TargetKey dir : dirs) {
        if (joined.length() > 0) joined.append(' ');
        joined.append(dir.getObjectName());
      }
      spec.params.put(ParamCmd.BNDDIR, joined.toString());
      try {
        srv.put(ParamCmd.BNDDIR, joined.toString());
      } catch (Exception ignore) {}
      if (verbose) {
        logger.info("Inferred BNDDIR for {}: {}", srv.asString(), joined);
      }
    }
  }

  private boolean srvpgmIsMemberOf(TargetKey srv, String bndName) {
    if (srv == null || bndName == null) return false;
    Set<TargetKey> members = bnddirMembership.get(bndName.toUpperCase());
    if (members == null) return false;
    return members.contains(srv);
  }

  private List<String> srvpgmModuleNames(TargetKey srv, BuildSpec.TargetSpec spec) {
    Set<String> indexed = srvpgmModulesIndex.get(srv);
    if (indexed != null) return new ArrayList<String>(indexed);
    Set<String> names = new LinkedHashSet<String>();
    try {
      for (String m : srv.getModulesNameList()) {
        String n = stripLibQualifier(m);
        if (n != null && !n.isEmpty()) names.add(n);
      }
    } catch (Exception ignore) {}
    String fromSpec = spec.params.get(ParamCmd.MODULE);
    if (fromSpec != null) {
      for (String part : Utilities.WHITESPACE.split(fromSpec.trim())) {
        if (part.isEmpty()) continue;
        String n = stripLibQualifier(part);
        if (n != null && !n.isEmpty()) names.add(n);
      }
    }
    return new ArrayList<String>(names);
  }

  /**
   * After source scan, targets that use BNDDIR(D) also depend on every SRVPGM
   * registered into D via ADDBNDDIRE (srvpgm-side or any membership hooks).
   * A *MODULE does not depend on the *SRVPGM it is compiled into.
   */
  private void applyBndDirMembershipFanout(BuildSpec globalSpec) {
    if (bnddirMembership.isEmpty()) return;

    for (TargetKey target : globalSpec.targets.keySet()) {
      for (TargetKey child : new ArrayList<>(target.getChildsList())) {
        if (child == null || !child.isBndDir()) continue;
        String bndName = child.getObjectName().toUpperCase();
        Set<TargetKey> members = bnddirMembership.get(bndName);
        if (members == null || members.isEmpty()) continue;

        for (TargetKey srv : members) {
          if (srv == null || srv.equals(target)) continue;
          if (moduleBelongsToSrvpgm(target, srv)) continue;
          target.addChild(srv);
          srv.addFather(target);
          if (verbose) {
            logger.info(
                "BNDDIR membership: {} depends on {} (registered in {})",
                target.asString(), srv.asString(), bndName);
          }
        }
      }
    }
  }

  /**
   * Resolve /copy|/include (including nested) onto the consumer. The include
   * is not a compile target; its mtime participates in --diff for this target.
   */
  private void attachCopyIncludes(
      TargetKey target, String sourceCode, String programFullPath, List<String> logs) {
    Set<String> resolved = new LinkedHashSet<>();
    collectIncludes(sourceCode, programFullPath, resolved);
    for (String path : resolved) {
      target.addIncludeFile(path);
      if (verbose) logs.add("Include attachment: " + target.asString() + " <- " + path);
    }
  }

  private void collectIncludes(String sourceCode, String fromPath, Set<String> resolved) {
    Set<String> copyPaths = fromPath != null
        ? includeCopyPathsCache.computeIfAbsent(fromPath, p -> findCopyIncludePaths(sourceCode))
        : findCopyIncludePaths(sourceCode);
    for (String rel : copyPaths) {
      String path = resolveIncludePath(rel, fromPath);
      if (path == null || !resolved.add(path)) continue;
      try {
        collectIncludes(readSource(path), path, resolved);
      } catch (Exception ignore) {
        /* attachment already recorded */
      }
    }
  }

  /**
   * For ILE programs and SQL modules: extract prototypes from attached includes
   * (not EXTPGM), match names to project exports → depender depends
   * on providing *SRVPGM. A *MODULE does not depend on its own parent *SRVPGM.
   */
  private void getIncludeProtoSrvpgmDependencies(TargetKey target, List<String> logs) {
    if (exportToSrvpgm.isEmpty() && exportedProcToModule.isEmpty()) return;
    if (target.getIncludeFiles().isEmpty()) return;

    Set<String> protoNames = new LinkedHashSet<>();
    for (String resolved : target.getIncludeFiles()) {
      Set<String> cached = includeProtoCache.get(resolved);
      if (cached == null) {
        try {
          Set<String> parsed = new LinkedHashSet<String>();
          extractPrototypeNames(readSource(resolved), parsed);
          cached = parsed;
          includeProtoCache.put(resolved, cached);
        } catch (Exception e) {
          if (verbose) logs.add("Could not read include " + resolved + ": " + e.getMessage());
          continue;
        }
      }
      protoNames.addAll(cached);
    }

    for (String proto : protoNames) {
      TargetKey srv = exportToSrvpgm.get(proto);
      if (srv == null) {
        TargetKey mod = exportedProcToModule.get(proto);
        if (mod != null && mod.isModule()) {
          srv = findSrvpgmForModule(mod);
        }
      }
      if (srv == null || !srv.isServiceProgram()) {
        if (verbose) {
          logs.add("Include proto " + proto + " not a project SRVPGM export (ignored)");
        }
        continue;
      }
      if (moduleBelongsToSrvpgm(target, srv)) {
        if (verbose) {
          logs.add("Include-proto " + proto + " is export of parent " + srv.asString()
              + "; skipped to avoid module↔srvpgm cycle");
        }
        continue;
      }
      target.addChild(srv);
      srv.addFather(target);
      if (verbose) {
        logs.add("Include-proto dependency: " + target.asString()
            + " uses " + proto + " from " + srv.asString());
      }
    }
  }

  private TargetKey findSrvpgmForModule(TargetKey mod) {
    if (mod == null || !mod.isModule()) return null;
    return moduleToSrvpgmIndex.get(mod.getObjectName().toUpperCase(java.util.Locale.ROOT));
  }

  /**
   * True when {@code mod} is a *MODULE listed on {@code srv}'s MODULE parameter
   * (explicit or inferred). Used to avoid module → own-parent *SRVPGM edges.
   */
  private boolean moduleBelongsToSrvpgm(TargetKey mod, TargetKey srv) {
    if (mod == null || srv == null || !mod.isModule() || !srv.isServiceProgram()) {
      return false;
    }
    String modName = mod.getObjectName().toUpperCase();
    Set<String> indexed = srvpgmModulesIndex.get(srv);
    if (indexed != null) return indexed.contains(modName);
    try {
      for (String m : srv.getModulesNameList()) {
        if (modName.equals(stripLibQualifier(m))) return true;
      }
    } catch (Exception ignore) {}
    return false;
  }

  private static Set<String> findCopyIncludePaths(String sourceCode) {
    Set<String> paths = new LinkedHashSet<>();
    for (String line : Utilities.LINE_BREAK.split(sourceCode)) {
      if (line.indexOf('/') < 0) continue;
      if (isRpgCommentLine(line)) continue;
      Matcher m = COPY_INCLUDE_DIR.matcher(line);
      if (!m.find()) continue;
      String path = m.group(2);
      /* Strip trailing junk */
      int end = path.length();
      while (end > 0 && (path.charAt(end - 1) == ',' || path.charAt(end - 1) == ';')) end--;
      if (end > 0) paths.add(end == path.length() ? path : path.substring(0, end));
    }
    return paths;
  }

  /** Free-form {@code //} or fixed-form {@code *} in column 7. */
  private static boolean isRpgCommentLine(String line) {
    if (line == null) return false;
    int len = line.length();
    int i = 0;
    while (i < len && line.charAt(i) <= ' ') i++;
    if (i + 1 < len && line.charAt(i) == '/' && line.charAt(i + 1) == '/') return true;
    if (len >= 7 && line.charAt(6) == '*') {
      for (int c = 0; c < 6; c++) {
        if (!Character.isWhitespace(line.charAt(c))) return false;
      }
      return true;
    }
    return false;
  }

  private String resolveIncludePath(String rel, String programFullPath) {
    if (rel == null) return null;
    rel = rel.replace("'", "").trim();
    List<String> candidates = new ArrayList<>();
    if (rel.startsWith("/") || (rel.length() > 2 && rel.charAt(1) == ':')) {
      candidates.add(rel);
    } else {
      if (includeBaseDir != null) {
        candidates.add(resolveFullPath(includeBaseDir, rel));
      }
      if (programFullPath != null) {
        File prog = new File(programFullPath);
        File parent = prog.getParentFile();
        if (parent != null) {
          candidates.add(new File(parent, rel).getPath());
          File grand = parent.getParentFile();
          if (grand != null) {
            candidates.add(new File(grand, rel).getPath());
          }
        }
      }
    }
    for (String c : candidates) {
      File f = new File(c);
      if (f.isFile()) return f.getAbsolutePath();
    }
    /* Case-insensitive basename search under base dir (Copy_mbrs vs Copy_Mbrs) */
    if (includeBaseDir != null && !rel.startsWith("/")) {
      File found = findFileIgnoreCase(new File(includeBaseDir), rel);
      if (found != null) return found.getAbsolutePath();
    }
    return null;
  }

  private File findFileIgnoreCase(File root, String relative) {
    String[] parts = relative.replace('\\', '/').split("/");
    File cur = root;
    for (String part : parts) {
      if (part.isEmpty() || part.equals(".")) continue;
      if (part.equals("..")) {
        cur = cur.getParentFile();
        if (cur == null) return null;
        continue;
      }
      Map<String, File> entries = dirListingCache.get(cur);
      if (entries == null) {
        File[] kids = cur.listFiles();
        if (kids == null) return null;
        entries = new HashMap<String, File>(kids.length * 2);
        for (File k : kids) {
          entries.put(k.getName().toLowerCase(java.util.Locale.ROOT), k);
        }
        dirListingCache.put(cur, entries);
      }
      File next = entries.get(part.toLowerCase(java.util.Locale.ROOT));
      if (next == null) return null;
      cur = next;
    }
    return cur.isFile() ? cur : null;
  }

  private static void extractPrototypeNames(String includeSource, Set<String> out) {
    String[] lines = Utilities.LINE_BREAK.split(includeSource, -1);
    for (int i = 0; i < lines.length; i++) {
      String line = lines[i];
      String trimmed = line.trim();
      if (trimmed.startsWith("//")) continue;

      /* Free-form dcl-pr */
      Matcher dcl = DCL_PR_NAME.matcher(line);
      if (dcl.find()) {
        String name = dcl.group(1).toUpperCase();
        StringBuilder window = new StringBuilder(line);
        int limit = Math.min(i + 15, lines.length);
        for (int j = i; j < limit; j++) {
          String l = lines[j];
          window.append(' ').append(l);
          if (l.toLowerCase(java.util.Locale.ROOT).contains("end-pr")) break;
        }
        String winLow = window.toString().toLowerCase(java.util.Locale.ROOT);
        if (winLow.contains("extpgm") || winLow.contains("extproc(*system")) {
          continue; // dynamic call, not bound export
        }
        if (IDENT_128.matcher(name).matches()) out.add(name);
        continue;
      }

      /* Fixed-format D…PR */
      if (line.length() >= 6) {
        Matcher fix = FIXED_D_PR.matcher(line);
        if (fix.find()) {
          String name = fix.group(1).toUpperCase();
          if (line.toLowerCase(java.util.Locale.ROOT).contains("extpgm")) continue;
          /* continuation name... — still a proto name */
          if (IDENT_128.matcher(name).matches()) out.add(name);
        }
      }
    }
  }

  private static String stripLibQualifier(String qualified) {
    if (qualified == null) return null;
    String s = qualified.trim().toUpperCase();
    while (s.startsWith("''") && s.endsWith("''") && s.length() > 4) {
      s = s.substring(2, s.length() - 2).trim();
    }
    s = s.replace("'", "").trim();
    int sep = Math.max(s.lastIndexOf('/'), s.lastIndexOf('\\'));
    if (sep >= 0) s = s.substring(sep + 1);
    return s;
  }

  private static String stripOuterQuotes(String s) {
    if (s.isEmpty()) return s;
    int start = (s.charAt(0) == '"' || s.charAt(0) == '\'') ? 1 : 0;
    int end = (s.length() > start && (s.charAt(s.length() - 1) == '"' || s.charAt(s.length() - 1) == '\''))
        ? s.length() - 1 : s.length();
    return (start == 0 && end == s.length()) ? s : s.substring(start, end);
  }

  private static String stripSchemaOrLib(String s) {
    int sep = Math.max(s.lastIndexOf('/'), s.lastIndexOf('.'));
    return sep >= 0 ? s.substring(sep + 1) : s;
  }

  private static String resolveFullPath(String baseDir, String streamFile) {
    return Utilities.resolveFullPath(baseDir, streamFile);
  }

  /** Read source from per-run cache, else local filesystem if present, otherwise from IFS. */
  private String readSource(String fullPath) throws Exception {
    String cached = sourceCache.get(fullPath);
    if (cached != null) return cached;

    String content;
    File local = new File(fullPath);
    if (local.isFile()) {
      content = new String(java.nio.file.Files.readAllBytes(local.toPath()), StandardCharsets.UTF_8);
    } else {
      if (system == null) {
        throw new RuntimeException(
            "Source file not found locally and no AS400 connection: " + fullPath);
      }

      IFSFile sourceFile = new IFSFile(system, fullPath);
      if (!sourceFile.exists()) {
        throw new RuntimeException("Source file not found: " + fullPath);
      }
      try (InputStream stream = new IFSFileInputStream(sourceFile)) {
        content = new String(readAllBytes(stream), StandardCharsets.UTF_8);
      }
    }
    sourceCache.putIfAbsent(fullPath, content);
    return content;
  }

  private static byte[] readAllBytes(InputStream stream) throws Exception {
    ByteArrayOutputStream buffer = new ByteArrayOutputStream();
    byte[] chunk = new byte[8192];
    int n;
    while ((n = stream.read(chunk)) != -1) {
      buffer.write(chunk, 0, n);
    }
    return buffer.toByteArray();
  }

  private void showLogs(BuildSpec globalSpec){
    // Print logs in original order
    for (Map.Entry<TargetKey, BuildSpec.TargetSpec> entry : globalSpec.targets.entrySet()) {
      TargetKey target = entry.getKey();
      List<String> logs = targetLogs.getOrDefault(target, Collections.emptyList());
      if (logs.size() == 0) continue;

      for (String log : logs) {
        logger.info(log);
      }
    }

    /* Reset logs after show */
    targetLogs.clear();
  }

  private final ConcurrentHashMap<String, String> cleanedModuleCache = new ConcurrentHashMap<String, String>();

  private static final Set<CompCmd> PHASE2_SKIPPED = java.util.EnumSet.of(
      CompCmd.CRTSRVPGM, CompCmd.CRTCMD, CompCmd.CRTMNU, CompCmd.CRTQMQRY,
      CompCmd.CRTBNDDIR, CompCmd.CRTDTAARA, CompCmd.CRTDTAQ, CompCmd.CRTMSGF,
      CompCmd.CRTCMOD, CompCmd.CRTBNDC);

  private CompletableFuture<Set<String>> collectExportedProceduresAsync(TargetKey target, String fullPath) {
  return CompletableFuture.supplyAsync(() -> {
    boolean logInfo = logger.isInfoEnabled();
    List<String> logs = logInfo ? new ArrayList<String>() : Collections.<String>emptyList();
    Set<String> exportedProcs = new LinkedHashSet<>();

    try {
      if (logInfo && verbose) logs.add("Scannig sources for exports: " + target.asString());

      String sourceCode = withoutComments(readSource(fullPath), target.getCompilationCommand());
      cleanedModuleCache.put(fullPath, sourceCode);

      if (logInfo) logs.add("Dependencies of " + target.asString());

      if (Utilities.containsIgnoreCase(sourceCode, "export")) {
        Matcher matcher = EXPORT_PROC_PATTERN.matcher(sourceCode);
        while (matcher.find()) {
          String procName = matcher.group(1).toUpperCase();
          if (!procName.isEmpty()) exportedProcs.add(procName);
        }

        Matcher fixedMatcher = FIXED_EXPORT_PROC_PATTERN.matcher(sourceCode);
        while (fixedMatcher.find()) {
          String procName = fixedMatcher.group(1).toUpperCase();
          if (!procName.isEmpty()) exportedProcs.add(procName);
        }
      }

      if (exportedProcs.isEmpty()) {
        if (logInfo) logs.add("No Exported procedures found in " + target.asString());
        return exportedProcs;
      }

      if (logInfo) {
        logs.add("Exported procedures found in " + target.asString());
        for (String export : exportedProcs) {
          logs.add("EXPORT " + export);
        }
      }

    } catch (Exception e) {
      if (logInfo) logs.add("ERROR processing exports " + target.asString() + ": " + e.getMessage());
    } finally {
      if (logInfo) targetLogs.put(target, logs);  // Store for later ordered printing
    }
    return exportedProcs;
    });
  }

  private CompletableFuture<Void> processTargetAsync(TargetKey target, String fullPath) {
  return CompletableFuture.runAsync(() -> {
    boolean logInfo = logger.isInfoEnabled();
    List<String> logs = new ArrayList<>();
    try {
      if (logInfo && verbose) logs.add("Scannig sources: " + target.asString());

      /* Comments name objects too ("read from the file"): they are not references */
      String sourceCode = cleanedModuleCache.get(fullPath);
      if (sourceCode == null) {
        sourceCode = withoutComments(readSource(fullPath), target.getCompilationCommand());
      }

      if (logInfo) logs.add("Dependencies of " + target.asString());

      //TODO: Improve this.
      /* Get srvpgm module dependencies */
      switch (target.getCompilationCommand()) {
        case CRTBNDRPG:
        case CRTSQLRPGI:
        case CRTRPGMOD:
          getBndDirDependencies(target, sourceCode, logs);
          break;

        case CRTBNDCL:
        case CRTCLMOD:
          getBndSrvPgmDependencies(target, sourceCode, logs);
          break;
      }

      /* Non-target /copy|/include files attach to the consumer for --diff */
      switch (target.getCompilationCommand()) {
        case CRTBNDRPG:
        case CRTSQLRPGI:
        case CRTRPGMOD:
          attachCopyIncludes(target, sourceCode, fullPath, logs);
          break;
      }

      /* PGM → SRVPGM via /copy|/include prototypes ∩ project exports */
      switch (target.getCompilationCommand()) {
        case CRTBNDRPG:
        case CRTSQLRPGI:
          getIncludeProtoSrvpgmDependencies(target, logs);
          break;
      }

      /* Get extpgm */
      switch (target.getCompilationCommand()) {
        case CRTBNDRPG:
        case CRTSQLRPGI:
        case CRTRPGMOD:
          /* Collect unique external program names referenced via EXTPGM */
          getExtPgmDependencies(target, sourceCode, logs);
          break;
      }

      /* Get dtaara and extname dependencies */
      switch (target.getCompilationCommand()) {
        case CRTBNDRPG:
        case CRTSQLRPGI:
        case CRTRPGMOD:
        case CRTRPGPGM:
          /* Collect dtaara referenced via DTAARA */
          getDtaAraDependencies(target, sourceCode, logs);

          /* Collect EXTNAME */
          getExtNameDependencies(target, sourceCode, logs);
          break;
      }

      /* Get f spec files dependencies */
      switch (target.getCompilationCommand()) {
        case CRTBNDRPG:
        case CRTSQLRPGI:
        case CRTRPGMOD:
          getFixedFormatFilesDependencies(target, sourceCode, logs);

          getFreeFormatFileDependencies(target, sourceCode, logs);    
          break;

        case CRTRPGPGM:
          getFixedFormatFilesDependencies(target, sourceCode, logs);
          break;
      }

      /* Get SQLRPGLE embedded dependencies */
      switch (target.getCompilationCommand()) {
        case CRTSQLRPGI:
          getEmbeddedSqlDependencies(target, sourceCode, logs);          
          break;
      }

      /* Get PF and LF dependencies */
      switch (target.getCompilationCommand()) {
        case CRTLF:
          getLfPFILEDependencies(target, sourceCode, logs);
          break;
      
        case CRTPF:
          getPfREFDependencies(target, sourceCode, logs);
          break;

        case CRTDSPF:
        case CRTPRTF:
          geDdsREFFLDDependencies(target, sourceCode, logs);
          break;
      }

      /* Get CLP, CLLE dependencies (CALL + project user-defined commands) */
      switch (target.getCompilationCommand()) {
        case CRTBNDCL:
        case CRTCLPGM:
        case CRTCLMOD:
          BitSet clQuoted = quoted(sourceCode);
          getClCallDependencies(target, sourceCode, clQuoted, logs);
          getClUserCmdDependencies(target, sourceCode, clQuoted, logs);
          break;
      }

      /* Get SQL dependencies */
      switch (target.getCompilationCommand()) {
        case RUNSQLSTM:
          String sql = sqlForTables(sourceCode);
          Set<String> ctes = sqlCteNames(sql);
          getEmbeddedSqlDependencies(target, sql, ctes, logs);  // Keep for procedures/functions
          getSqlDdlTableDependencies(target, sql, ctes, logs);
          break;
      }

    } catch (Exception e) {
      logs.add("ERROR processing " + target.asString() + ": " + e.getMessage());
    } finally {
      if (target.getChildsCount() == 0) logs.add(target.asString() + ": No dependencies found");
      targetLogs.put(target, logs);  // Store for later ordered printing
      int count = processed.incrementAndGet();
      if (logger.isInfoEnabled()) {
        double percent = count * 100.0 / totalTargets;
        logger.info("Processed {} of {} targets ({}%)", count, totalTargets, String.format("%.1f", percent));
      }
    }
    }
    );
  }

  /* This only works if you have the spec */
  private void buildFileOverrideMap(BuildSpec globalSpec) {
    // Global before hooks
    populateOverrideMap(globalSpec.before);

    // Per-target before hooks
    for (BuildSpec.TargetSpec spec : globalSpec.targets.values()) {
      populateOverrideMap(spec.before);
    }
  }

  private void populateOverrideMap(List<CommandObject> commands) {
    //if (!commands.contains(new CommandObject(SysCmd.OVRDBF))) return;

    for (CommandObject cmd : commands) {
      if (cmd.getSystemCommand() != SysCmd.OVRDBF) continue;
      String overridden = cmd.get(ParamCmd.FILE);     // "tmpdetord"
      String actual = cmd.get(ParamCmd.TOFILE).replaceAll("^.*[\\/]", "");       // "detord"
      if (overridden == null || actual == null) continue; 
      overridden = overridden.toUpperCase();
      actual = actual.toUpperCase();
      this.fileOverrideMap.put(overridden, actual);
      if (verbose) logger.info("Detected OVRDBF: {} -> {}", overridden, actual);
  }
  }

  /* CL DCLPRCOPT BNDSRVPGM((CALLSTACK) (LIB/OTHER *IMMED)): bind-time service programs, built first */
  private void getBndSrvPgmDependencies(TargetKey target, String sourceCode, List<String> logs) {
    Matcher start = BNDSRVPGM_START.matcher(sourceCode);
    while (start.find()) {
      int depth = 1;
      int i = start.end();
      for (; i < sourceCode.length() && depth > 0; i++) {
        char c = sourceCode.charAt(i);
        if (c == '(') depth++;
        if (c == ')') depth--;
      }
      Matcher names = BNDSRVPGM_NAME.matcher(sourceCode.substring(start.end(), Math.max(start.end(), i - 1)));
      while (names.find()) {
        String name = names.group(1).toUpperCase();
        TargetKey srv = keyLookup.get(name + "." + ObjectType.SRVPGM.name());
        if (srv == null || !srv.isServiceProgram()) {
          target.addExternal("*SRVPGM", name);
          if (verbose) logs.add("Referenced BNDSRVPGM not a build target, ignored: " + name + " (in " + target.asString() + ")");
          continue;
        }
        target.addChild(srv);
        srv.addFather(target);
        if (verbose) logs.add("BNDSRVPGM dependency: " + target.asString() + " binds " + srv.asString());
      }
    }
  }

  private static final Pattern BNDSRVPGM_START = Pattern.compile("\\bBNDSRVPGM\\s*\\(", Pattern.CASE_INSENSITIVE);
  /* Object names inside the list; special values (*NONE, *IMMED, *DEFER) are skipped */
  private static final Pattern BNDSRVPGM_NAME = Pattern.compile(
      "(?:^|[\\s(])(?:[A-Z0-9$#@_]+/)?([A-Z$#@][A-Z0-9$#@_]{0,9})(?=[\\s)]|$)", Pattern.CASE_INSENSITIVE);

  private void getBndDirDependencies(TargetKey target, String sourceCode, List<String> logs){
    if (!Utilities.containsIgnoreCase(sourceCode, "bnddir")) return;
    Set<String> bndDirNames = new HashSet<>();
    StringBuilder live = new StringBuilder(sourceCode.length());
    for (String line : Utilities.LINE_BREAK.split(sourceCode)) {
      if (isRpgCommentLine(line)) continue;
      live.append(line).append('\n');
    }
    Matcher block = BNDDIR_BLOCK.matcher(live);
    while (block.find()) {
      Matcher names = BNDDIR_NAME.matcher(block.group(1));
      while (names.find()) {
        String bndDirName = names.group(1).trim().toUpperCase();
        if (bndDirName.isEmpty()) continue;
        bndDirNames.add(bndDirName);
      }
    }

    if (target.isModule()) {
      if (!bndDirNames.isEmpty()) {
        moduleBndDirs.computeIfAbsent(target, k -> ConcurrentHashMap.newKeySet()).addAll(bndDirNames);
        if (verbose) {
          logs.add("Module BNDDIR recorded (bind-time on parent SRVPGM, not a module compile edge): "
              + target.asString() + " ctl-opt " + bndDirNames);
        }
      }
      return;
    }

    for (String bndDirName : bndDirNames) {
      TargetKey bndDirDep = keyLookup.getOrDefault(bndDirName + "." + ObjectType.BNDDIR.name(), null);
      if (bndDirDep == null || !bndDirDep.isBndDir()) {
        target.addExternal("*BNDDIR", bndDirName);
        if (verbose) logs.add("Referenced BNDDIR not a build target, ignored: " + bndDirName + " (in " + target.asString() + ")");
        continue;
      }

      target.addChild(bndDirDep);
      bndDirDep.addFather(target);
      if (verbose) logs.add("BNDDIR dependency: " + target.asString() + " uses BNDDIR('" + bndDirName + "') ");
    }
  }

  private void getExtNameDependencies(TargetKey target, String sourceCode, List<String> logs) {
    Set<String> extNameFiles = new HashSet<>();

    Matcher matcher = EXTNAME_PATTERN.matcher(sourceCode);
    while (matcher.find()) {
      String fileName = matcher.group(1).trim().toUpperCase();
      if (fileName.isEmpty()) continue;
      extNameFiles.add(fileName);
    }

    for (String fileName : extNameFiles) {
      TargetKey fileKey = keyLookup.getOrDefault(fileName + "." + ParamCmd.FILE.name(), null);
      if (fileKey == null || !fileKey.isFile()) {
        target.addExternal("*FILE", fileName);
        if (verbose) logs.add("Referenced EXTNAME file not a build target, ignored: " + fileName + " (in " + target.asString() + ")");
        continue;
      }
      if (verbose) logs.add("EXTNAME dependency: " + target.asString() + " uses record format from file " + fileKey.asString() + " (EXTNAME(" + fileName + "))");
      target.addChild(fileKey);
      fileKey.addFather(target);
    }
  }

  private void getDtaAraDependencies(TargetKey target, String sourceCode, List<String> logs) {
    Set<String> dtaAraNames = new HashSet<>();

    Matcher matcher = DTAARA_PATTERN.matcher(sourceCode);
    while (matcher.find()) {
      String name = matcher.group(1).trim().toUpperCase();
      if (name.isEmpty()) continue;
      dtaAraNames.add(name);
    }

    for (String name : dtaAraNames) {
      TargetKey dtaKey = keyLookup.getOrDefault(name + "." + ObjectType.DTAARA.name(), null);

      if (dtaKey == null || !dtaKey.isDtaara()) {
        target.addExternal("*DTAARA", name);
        if (verbose) logs.add("Referenced DTAARA not a build target, ignored: " + name + " (in " + target.asString() + ")");
        continue;
      }
      if (verbose) logs.add("DTAARA dependency: " + target.asString() + " uses DTAARA('" + name + "')");
      /* Dtaara are child of Target */
      target.addChild(dtaKey);
      /* Target is father of dtaara */
      dtaKey.addFather(target);
    }
  }

  private void getClCallDependencies(TargetKey target, String sourceCode, BitSet text, List<String> logs) {
    Set<String> calledPgms = new HashSet<>();

    Matcher m = CALL_PGM_PATTERN.matcher(sourceCode);
    while (m.find()) {
      if (text.get(m.start())) continue;  // MSGDTA('... CALL X ...'): words of a message, not a call
      String full = m.group(1).trim().toUpperCase();
      // Strip library if qualified (MYLIB/PGM -> PGM)
      int slash = full.lastIndexOf('/');
      String pgm = slash >= 0 ? full.substring(slash + 1) : full;
      if (pgm.isEmpty() || !IDENT_10.matcher(pgm).matches()) continue;
      calledPgms.add(pgm);
    }

    m = CALL_DIRECT_PGM_PATTERN.matcher(sourceCode);
    while (m.find()) {
      if (text.get(m.start())) continue;
      String pgm = m.group(2).toUpperCase();
      if (pgm.isEmpty()) continue;
      calledPgms.add(pgm);
    }

    for (String pgmName : calledPgms) {
      TargetKey pgmKey = keyLookup.getOrDefault(pgmName + "." + ObjectType.PGM.name(), null);
      if (pgmKey == null || !pgmKey.isProgram()) {
        target.addExternal("*PGM", pgmName);
        if (verbose) logs.add("Referenced CALL CL program not a build target, ignored: " + pgmName + " (in " + target.asString() + ")");
        continue;
      }
      if (verbose) logs.add("CL CALL dependency: " + target.asString() + " calls program " + pgmKey.asString() + " (CALL " + pgmName + ")");
      target.addChild(pgmKey);
      pgmKey.addFather(target);
    }
  }

  /**
   * Find project *CMD objects used as free-standing commands in CL source
   * (e.g. {@code CRTORD CUID(&CUID)} when {@code CRTORD} is a build target).
   * Only statement-leading tokens are matched so system commands and mid-line
   * mentions are ignored unless they equal a project CMD name.
   */
  private void getClUserCmdDependencies(TargetKey target, String sourceCode, BitSet text, List<String> logs) {
    if (projectCmdStmtPattern == null || projectCmds.isEmpty()) return;

    Set<String> found = new LinkedHashSet<>();
    Matcher m = projectCmdStmtPattern.matcher(sourceCode);
    while (m.find()) {
      if (text.get(m.start(1))) continue;  // a continuation line of MSGDTA('... +' that starts with the command's name
      String name = m.group(1).trim().toUpperCase();
      if (!name.isEmpty()) found.add(name);
    }

    for (String cmdName : found) {
      TargetKey cmdKey = projectCmds.get(cmdName);
      if (cmdKey == null || !cmdKey.isCmd()) {
        if (verbose) logs.add("Referenced CL command not a build target, ignored: " + cmdName
            + " (in " + target.asString() + ")");
        continue;
      }
      if (verbose) logs.add("CL CMD dependency: " + target.asString() + " uses command "
          + cmdKey.asString() + " (" + cmdName + ")");
      target.addChild(cmdKey);
      cmdKey.addFather(target);
    }
  }

  private void getExtPgmDependencies(TargetKey target, String sourceCode, List<String> logs){
    Set<String> extPgmNames = new HashSet<>();

    Matcher extpgmMatcher = EXTPGM_PATTERN.matcher(sourceCode);
    while (extpgmMatcher.find()) {
      String pgmName = extpgmMatcher.group(1).trim().toUpperCase();
      if (pgmName.isEmpty()) continue;
      extPgmNames.add(pgmName);
    }

    /* Add dependencies for each referenced *PGM that is also a build target */
    for (String pgmName : extPgmNames) {
      TargetKey pgmKey = keyLookup.getOrDefault(pgmName + "." + ObjectType.PGM.name(), null);
      if (pgmKey == null || !pgmKey.isProgram()) { 
        target.addExternal("*PGM", pgmName);
        if (verbose) logs.add("Referenced EXTPGM program not a build target, ignored: " + pgmName + " (in " + target.asString() + ")");
        continue;
      }
      if (verbose) logs.add("EXTPGM dependency: " + target.asString() + " calls program " + pgmKey.asString() + " (EXTPGM('" + pgmName + "'))");
      /* Files are child of Target */
      target.addChild(pgmKey);
      /* Target is father of files */
      pgmKey.addFather(target);
    }
  }

  private void getLfPFILEDependencies(TargetKey target, String sourceCode, List<String> logs){
    if (!Utilities.containsIgnoreCase(sourceCode, "pfile")) return;
    Set<String> basePfNames = new HashSet<>();

    for (String line : Utilities.LINE_BREAK.split(sourceCode)) {
      if (!Utilities.containsIgnoreCase(line, "pfile")) continue;
      Matcher pfileMatcher = DDS_PFILE_PATTERN.matcher(line);
      while (pfileMatcher.find()) {
        String basePfName = pfileMatcher.group(1).trim().toUpperCase();
        if (!basePfName.isEmpty()) {
          basePfNames.add(basePfName);
        }
      }
    }

    for (String basePfName : basePfNames) {
      TargetKey basePfKey = keyLookup.getOrDefault(basePfName + "." + ParamCmd.FILE.name(), null);
      if (basePfKey == null || !basePfKey.isFile()) {
        target.addExternal("*FILE", basePfName);
        if (verbose) logs.add("Base PFILE not a build target: " + basePfName + " (in " + target.asString() + ")");
        continue;
      }
      if (verbose) logs.add("PFILE dependency: " + target.asString() + " depends on base PF " + basePfKey.asString() + " (PFILE(" + basePfName + "))");
      /* Files are child of Target */
      target.addChild(basePfKey);
      /* Target is father of files */
      basePfKey.addFather(target);
    }
  }

  private void getPfREFDependencies(TargetKey target, String sourceCode, List<String> logs){
    if (!Utilities.containsIgnoreCase(sourceCode, "ref")) return;
    Set<String> refFileNames = new HashSet<>();

    for (String line : Utilities.LINE_BREAK.split(sourceCode)) {
      if (!Utilities.containsIgnoreCase(line, "ref")) continue;
      Matcher refMatcher = DDS_REF_PATTERN.matcher(line);
      while (refMatcher.find()) {
        String refFileName = refMatcher.group(1).trim().toUpperCase();
        if (refFileName.isEmpty()) continue;
        refFileNames.add(refFileName);
      }
    }

    for (String refFileName : refFileNames) {
      TargetKey refFileKey = keyLookup.getOrDefault(refFileName + "." + ParamCmd.FILE.name(), null);
      if (refFileKey == null || !refFileKey.isFile()) {
        target.addExternal("*FILE", refFileName);
        if (verbose) logs.add("Referenced REF file not a build target: " + refFileName + " (in " + target.asString() + ")");
        continue;
      }
      if (verbose) logs.add("REF dependency: " + target.asString() + " references file " + refFileKey.asString() + " (REF(" + refFileName + "))");
      /* Files are child of Target */
      target.addChild(refFileKey);
      /* Target is father of files */
      refFileKey.addFather(target);
    }
  }

  private void geDdsREFFLDDependencies(TargetKey target, String sourceCode, List<String> logs){
    if (!Utilities.containsIgnoreCase(sourceCode, "reffld")) return;
    Set<String> reffldFilesNames = new HashSet<>();

    for (String line : Utilities.LINE_BREAK.split(sourceCode)) {
      if (!Utilities.containsIgnoreCase(line, "reffld")) continue;
      Matcher reffldMatcher = DDS_REFFLD_PATTERN.matcher(line);
      while (reffldMatcher.find()) {
        String refFileName = reffldMatcher.group(2);
        if (refFileName != null && !refFileName.trim().isEmpty()) {
          reffldFilesNames.add(refFileName.trim().toUpperCase());
        }
      }
    }

    for (String refFileName : reffldFilesNames) {
      TargetKey refFileKey = keyLookup.getOrDefault(refFileName + "." + ParamCmd.FILE.name(), null);
      if (refFileKey == null || !refFileKey.isFile()) {
        target.addExternal("*FILE", refFileName);
        if (verbose) logs.add("Referenced REFFLD file not a build target: " + refFileName + " (in " + target.asString() + ")");
        continue;
      }
      if (verbose) logs.add("REFFLD dependency: " + target.asString() + " references file " + refFileKey.asString() + " (REFFLD(... " + refFileName + "))");
      /* Files are child of Target */
      target.addChild(refFileKey);
      /* Target is father of files */
      refFileKey.addFather(target);
    }
  }

  /* 1. Fixed-format F-specs: none in a **FREE source */
  private void getFixedFormatFilesDependencies(TargetKey target, String sourceCode, List<String> logs){
    if (isFullyFree(sourceCode)) return;
    Set<String> depFileNames = new HashSet<>();
    boolean rpg3 = target.getCompilationCommand() == CompCmd.CRTRPGPGM;
    for (String line : Utilities.LINE_BREAK.split(sourceCode)) {
      String fileName = fixedFileSpec(line, rpg3);
      if (fileName != null) depFileNames.add(fileName);
    }
    addFileDependencies(target, depFileNames, logs);
  }

  /*
   * The file an F-spec declares: F in column 6, the name from column 7 (no blank before it) and a file type (I, O, U,
   * C) in column 17 (RPG III: 15). A free-form line indented to column 6 ("     First = ...") is not one.
   */
  static String fixedFileSpec(String line, boolean rpg3) {
    int type = rpg3 ? 14 : 16;
    if (line.length() <= type || Character.toUpperCase(line.charAt(5)) != 'F') return null;
    if ("IOUC".indexOf(Character.toUpperCase(line.charAt(type))) < 0) return null;
    String name = Utilities.rtrimWhitespace(line.substring(6, type)).toUpperCase(java.util.Locale.ROOT);  // columns 7-16 (RPG III: 7-14)
    return SQL_IDENT_10.matcher(name).matches() ? name : null;
  }

  static boolean isFullyFree(String sourceCode) {
    int i = 0;
    int len = sourceCode.length();
    while (i < len && sourceCode.charAt(i) <= ' ') i++;
    return i + 6 <= len && sourceCode.regionMatches(true, i, "**FREE", 0, 6);
  }

  /*
   * The source without its comments, by language: RPG // (outside strings) and fixed-format comment lines (* in
   * column 7), CL and SQL slash-star blocks, SQL --, DDS * in column 7. Line breaks stay, so line positions do too.
   */
  static String withoutComments(String code, CompCmd command) {
    switch (command) {
      case CRTBNDRPG: case CRTRPGMOD: case CRTSQLRPGI: case CRTRPGPGM: {
        boolean free = isFullyFree(code);
        StringBuilder out = new StringBuilder(code.length());
        for (String line : Utilities.LINE_BREAK.split(code, -1)) {
          if (!free && line.length() > 6 && line.charAt(6) == '*') line = "";  // fixed-format comment line
          else line = cutOutsideStrings(line, "//", '\'');
          out.append(line).append('\n');
        }
        return out.toString();
      }
      case CRTBNDCL: case CRTCLPGM: case CRTCLMOD:
        return blockComments(code, '\'');
      case RUNSQLSTM:
        return sqlClean(code);
      case CRTPF: case CRTLF: case CRTDSPF: case CRTPRTF: {
        StringBuilder out = new StringBuilder(code.length());
        for (String line : Utilities.LINE_BREAK.split(code, -1)) out.append(line.length() > 6 && line.charAt(6) == '*' ? "" : line).append('\n');
        return out.toString();
      }
      default:
        return code;
    }
  }

  /* The line up to the first marker that is not inside a quote */
  private static String cutOutsideStrings(String line, String marker, char quote) {
    boolean inString = false;
    for (int i = 0; i < line.length(); i++) {
      char c = line.charAt(i);
      if (c == quote) inString = !inString;  // a doubled quote toggles twice: still inside
      else if (!inString && line.startsWith(marker, i)) return line.substring(0, i);
    }
    return line;
  }

  /* The positions inside CL quotes, across continuation lines ('' inside a literal toggles twice: still inside) */
  static BitSet quoted(String code) {
    BitSet inside = new BitSet(code.length());
    boolean inString = false;
    for (int i = 0; i < code.length(); i++) {
      if (code.charAt(i) == '\'') inString = !inString;
      else if (inString) inside.set(i);
    }
    return inside;
  }

  /* Slash-star blocks outside strings blanked; their line breaks kept */
  private static String blockComments(String code, char quote) {
    StringBuilder out = new StringBuilder(code.length());
    boolean inString = false;
    for (int i = 0; i < code.length(); i++) {
      char c = code.charAt(i);
      if (!inString && code.startsWith("/*", i)) {
        int end = code.indexOf("*/", i + 2);
        int stop = end < 0 ? code.length() : end + 2;
        for (int j = i; j < stop; j++) if (code.charAt(j) == '\n') out.append('\n');
        out.append(' ');
        i = stop - 1;
        continue;
      }
      if (c == quote) inString = !inString;
      out.append(c);
    }
    return out.toString();
  }

  /* SQL in one pass: -- and slash-star comments out, string literals emptied (''); a quote in a comment or a comment
     marker in a string is just text. Line breaks stay. */
  static String sqlClean(String sql) {
    StringBuilder out = new StringBuilder(sql.length());
    int i = 0;
    while (i < sql.length()) {
      char c = sql.charAt(i);
      if (c == '\'') {
        int end = i + 1;
        while (end < sql.length() && !(sql.charAt(end) == '\'' && (end + 1 >= sql.length() || sql.charAt(end + 1) != '\''))) {
          end += sql.charAt(end) == '\'' ? 2 : 1;  // '' inside a string
        }
        out.append("''");
        i = end + 1;
      } else if (sql.startsWith("--", i)) {
        int end = sql.indexOf('\n', i);
        i = end < 0 ? sql.length() : end;
      } else if (sql.startsWith("/*", i)) {
        int end = sql.indexOf("*/", i + 2);
        int stop = end < 0 ? sql.length() : end + 2;
        for (int j = i; j < stop; j++) if (sql.charAt(j) == '\n') out.append('\n');
        out.append(' ');
        i = stop;
      } else {
        out.append(c);
        i++;
      }
    }
    return out.toString();
  }

  /* String literals emptied: their words are text, not table names */
  private static String withoutStrings(String sql) {
    return sql.indexOf('\'') < 0 ? sql : SQL_STRING_LITERAL.matcher(sql).replaceAll("''");
  }

  /* Free EXEC SQL ... ; and fixed C/EXEC SQL ... C/END-EXEC */
  private static final Pattern FREE_EXEC_SQL = Pattern.compile("(?<!/)\\bEXEC\\s+SQL\\b", Pattern.CASE_INSENSITIVE);  // not C/EXEC SQL
  /* FETCH ... FROM a cursor, PREPARE ... FROM a variable: statements that name no table. Not FETCH FIRST / FETCH NEXT
     n ROWS, the row limit of a query, whose tables follow */
  private static final Pattern SQL_NO_TABLE_STATEMENT = Pattern.compile(
      "\\b(?:FETCH(?!\\s+(?:FIRST|NEXT\\s+[0-9:]))|PREPARE)\\b[^;]*", Pattern.CASE_INSENSITIVE);
  /* WITH x AS (...), y (a, b) AS (...): common table expressions, not files */
  private static final Pattern SQL_CTE_NAME = Pattern.compile(
      "(?:\\bWITH|,)\\s*([A-Z$#@][A-Z0-9$#@_]*)\\s*(?:\\([^()]*\\))?\\s+AS\\s*\\(", Pattern.CASE_INSENSITIVE);
  /* Words that follow FROM / JOIN / UPDATE without being a table */
  private static final Set<String> SQL_NOT_TABLES = new HashSet<>(Arrays.asList(
      "TABLE", "LATERAL", "FINAL", "NEW", "OLD", "UNNEST", "XMLTABLE", "JSON_TABLE", "SELECT", "VALUES", "DESCRIPTOR", "OF"));

  /* The SQL statements of an RPG source, comments and strings removed: the only text where tables are named */
  static String embeddedSql(String rpg) {
    if (!Utilities.containsIgnoreCase(rpg, "EXEC")) return "";
    boolean freeForm = isFullyFree(rpg);
    rpg = sqlClean(rpg);  // before looking for the ; that ends a statement: a string or an SQL comment may hold one
    StringBuilder sql = new StringBuilder();
    Matcher free = FREE_EXEC_SQL.matcher(rpg);
    while (free.find()) {
      int end = rpg.indexOf(';', free.end());
      sql.append(rpg, free.end(), end < 0 ? rpg.length() : end).append(";\n");
    }
    if (!freeForm) {
      boolean inFixed = false;
      for (String line : Utilities.LINE_BREAK.split(rpg)) {
        if (line.length() > 6 && line.regionMatches(true, 5, "C/EXEC SQL", 0, 10)) {
          inFixed = true;
          sql.append(line.substring(Math.min(line.length(), 16))).append('\n');
        } else if (line.length() > 6 && line.regionMatches(true, 5, "C/END-EXEC", 0, 10)) {
          inFixed = false;
          sql.append(";\n");
        } else if (inFixed && line.length() > 6 && line.regionMatches(true, 5, "C+", 0, 2)) {
          sql.append(line.substring(Math.min(line.length(), 7))).append('\n');
        }
      }
    }
    return sql.toString();
  }

  /* The SQL where a FROM names a table: FETCH and PREPARE statements left out */
  static String sqlForTables(String sql) {
    return SQL_NO_TABLE_STATEMENT.matcher(withoutStrings(sql)).replaceAll(" ");
  }

  private static String sqlForTablesAlreadyClean(String sql) {
    return sql.isEmpty() ? sql : SQL_NO_TABLE_STATEMENT.matcher(sql).replaceAll(" ");
  }

  private static Set<String> sqlCteNames(String sql) {
    Set<String> names = new HashSet<>();
    Matcher m = SQL_CTE_NAME.matcher(sql);
    while (m.find()) names.add(m.group(1).toUpperCase());
    return names;
  }

  /* 2. Free-format DCL-F */
  private void getFreeFormatFileDependencies(TargetKey target, String sourceCode, List<String> logs){
    Set<String> depFileNames = new HashSet<>();

    Matcher freeMatcher = FREE_DCL_F.matcher(sourceCode);
    while (freeMatcher.find()) {
      String rawName = freeMatcher.group(1).trim().toUpperCase();
      if (rawName.isEmpty()) continue;

      // Strip library if qualified (handles MYLIB/MYFILE or rare MYLIB.MYFILE)
      String fileName = stripSchemaOrLib(rawName);
      if (fileName.isEmpty()) continue;
      depFileNames.add(fileName);
    }

    addFileDependencies(target, depFileNames, logs);
  }

  /* 3. Embedded SQL table references: only inside the SQL statements (RUNSQLSTM: the whole source) */
  private void getEmbeddedSqlDependencies(TargetKey target, String sourceCode, List<String> logs) {
    String sql = sqlForTablesAlreadyClean(target.getCompilationCommand() == CompCmd.RUNSQLSTM ? sourceCode : embeddedSql(sourceCode));
    if (sql.isEmpty()) return;
    getEmbeddedSqlDependencies(target, sql, sqlCteNames(sql), logs);
  }

  private void getEmbeddedSqlDependencies(TargetKey target, String sql, Set<String> ctes, List<String> logs) {
    Set<String> depFileNames = new HashSet<>();

    Matcher sqlMatcher = SQL_TABLE.matcher(sql);
    while (sqlMatcher.find()) {
      String rawName = stripOuterQuotes(sqlMatcher.group(2).trim().toUpperCase());
      if (rawName.isEmpty()) continue;

      String tableName = stripSchemaOrLib(rawName);
      if (tableName.isEmpty() || !SQL_IDENT_10.matcher(tableName).matches()) continue;
      if ((ctes.contains(tableName) && tableName.equals(rawName)) || SQL_NOT_TABLES.contains(tableName)) continue;  // MYLIB.X is a table
      depFileNames.add(tableName);
    }

    addFileDependencies(target, depFileNames, logs);
  }

  private void getSqlDdlTableDependencies(TargetKey target, String sql, Set<String> ctes, List<String> logs) {
    Set<String> tableNames = new HashSet<>();
    Set<String> qualified = new HashSet<>();  // named LIB.X somewhere: a table, even with a CTE X

    Matcher fromMatcher = SQL_FROM_JOIN_PATTERN.matcher(sql);
    Matcher commaMatcher = SQL_COMMA_TABLE_PATTERN.matcher(sql);
    while (fromMatcher.find()) {
      String rawTable = stripOuterQuotes(fromMatcher.group(2).trim().toUpperCase());
      String tableName = stripSchemaOrLib(rawTable);
      if (!tableName.isEmpty() && IDENT_10.matcher(tableName).matches()) {
        tableNames.add(tableName);
        if (!tableName.equals(rawTable)) qualified.add(tableName);
      }

      // Chain comma-separated tables from current position
      int pos = fromMatcher.end();
      commaMatcher.region(pos, sql.length());
      while (commaMatcher.lookingAt()) {  // only a list right after FROM t [alias], not every ", x" further on
        String rawCommaTable = stripOuterQuotes(commaMatcher.group(1).trim().toUpperCase());
        String commaTableName = stripSchemaOrLib(rawCommaTable);
        if (!commaTableName.isEmpty() && IDENT_10.matcher(commaTableName).matches()) {
          tableNames.add(commaTableName);
          if (!commaTableName.equals(rawCommaTable)) qualified.add(commaTableName);
        }
        pos = commaMatcher.end();
        commaMatcher.region(pos, sql.length());
      }
    }

    tableNames.removeAll(SQL_NOT_TABLES);
    for (String cte : ctes) if (!qualified.contains(cte)) tableNames.remove(cte);
    // Add as file deps
    for (String tableName : tableNames) {
      TargetKey tableKey = keyLookup.getOrDefault(tableName + "." + ParamCmd.FILE.name(), null);
      // Or if SQL tables: tableName + ".TABLE.SQL" or ".PF.DDS"
      if (tableKey == null || !tableKey.isFile()) {
        target.addExternal("*FILE", tableName);
        if (verbose) logs.add("Referenced SQL table not a build target, ignored: " + tableName + " (in " + target.asString() + ")");
        continue;
      }
      if (verbose) logs.add("SQL TABLE dependency: " + target.asString() + " references table " + tableKey.asString() + " (table " + tableName + ")");
      target.addChild(tableKey);
      tableKey.addFather(target);
    }
  }

  /* Add dependencies for each referenced file that is also a build target */
  private void addFileDependencies(TargetKey target, Set<String> fileNames, List<String> logs) {
    for (String depFileName : fileNames) {
      String override = this.fileOverrideMap.getOrDefault(depFileName, null);
      if (override != null) {
        if (verbose) logs.add("Change override " + depFileName + " for actual file " + override);
        depFileName = override; // Change override name to actual file
      }
      TargetKey fileKey = keyLookup.getOrDefault(depFileName + "." + ParamCmd.FILE.name(), null);
      if (fileKey == null || !fileKey.isFile()) {
        target.addExternal("*FILE", depFileName);
        if (verbose) logs.add("Referenced FILE not a build target, ignored: " + depFileName + " (in " + target.asString() + ")");
        continue;
      }
      if (verbose) logs.add("FILE dependency: " + target.asString() + " depends on file " + fileKey.asString() + " (referenced as " + depFileName + ")");
      /* Files are child of Target */
      target.addChild(fileKey);
      /* Target is father of files */
      fileKey.addFather(target);
    }
  }

}
