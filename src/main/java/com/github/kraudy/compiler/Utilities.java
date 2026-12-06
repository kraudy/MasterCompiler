package com.github.kraudy.compiler;

import java.io.File;
import java.io.FileInputStream;
import java.io.IOException;
import java.io.InputStream;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.EnumSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.regex.Pattern;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import com.fasterxml.jackson.databind.JsonMappingException;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.exc.MismatchedInputException;
import com.github.kraudy.compiler.BuildSpec.TargetSpec;
import com.github.kraudy.compiler.CompilationPattern.Command;
import com.github.kraudy.compiler.CompilationPattern.CompCmd;
import com.github.kraudy.compiler.CompilationPattern.ErrMsg;
import com.github.kraudy.compiler.CompilationPattern.ObjectType;
import com.github.kraudy.compiler.CompilationPattern.ParamCmd;
import com.github.kraudy.compiler.CompilationPattern.SysCmd;
import com.github.kraudy.compiler.CompilationPattern.ValCmd;
import com.ibm.as400.access.IFSFile;
import com.ibm.as400.access.IFSFileInputStream;

/*
 * Utility methods
 */
public class Utilities {
  private static final Logger logger = LoggerFactory.getLogger(Utilities.class);

  public static final String CteLibraryList = 
    "Libs (Libraries) As ( " +
      "SELECT DISTINCT(SCHEMA_NAME) FROM QSYS2.LIBRARY_LIST_INFO " + 
      "WHERE TYPE NOT IN ('SYSTEM','PRODUCT') AND SCHEMA_NAME NOT IN ('QGPL', 'GAMES400') " +
    ") "
  ;

  static final Pattern WHITESPACE = Pattern.compile("\\s+");
  static final Pattern LINE_BREAK = Pattern.compile("\\R");
  private static final char[] HEX_LOWER = "0123456789abcdef".toCharArray();
  private static final char[] HEX_UPPER = "0123456789ABCDEF".toCharArray();

  static String hexLower(byte[] bytes) {
    return hex(bytes, bytes.length, HEX_LOWER);
  }

  static String hexLower(byte[] bytes, int count) {
    return hex(bytes, Math.min(bytes.length, count), HEX_LOWER);
  }

  static String hexUpper(byte[] bytes) {
    return hex(bytes, bytes.length, HEX_UPPER);
  }

  private static String hex(byte[] bytes, int count, char[] digits) {
    char[] out = new char[count * 2];
    for (int i = 0; i < count; i++) {
      int v = bytes[i] & 0xFF;
      out[i * 2] = digits[v >>> 4];
      out[i * 2 + 1] = digits[v & 0x0F];
    }
    return new String(out);
  }

  static String sha256Hex(byte[] bytes) throws Exception {
    return hexLower(java.security.MessageDigest.getInstance("SHA-256").digest(bytes));
  }

  static String sha256Hex(File file) throws Exception {
    java.security.MessageDigest digest = java.security.MessageDigest.getInstance("SHA-256");
    byte[] buf = new byte[16384];
    try (InputStream in = new FileInputStream(file)) {
      for (int n; (n = in.read(buf)) > 0;) digest.update(buf, 0, n);
    }
    return hexLower(digest.digest());
  }

  /* Exact equivalent of value.replaceAll("\\s+$", "") (ASCII whitespace class [ \t\n\x0B\f\r]) */
  static String rtrimWhitespace(String value) {
    if (value == null) return null;
    int end = value.length();
    while (end > 0 && isAsciiRegexSpace(value.charAt(end - 1))) end--;
    return end == value.length() ? value : value.substring(0, end);
  }

  private static boolean isAsciiRegexSpace(char c) {
    return c == ' ' || c == '\t' || c == '\n' || c == '\r' || c == '\f' || c == '\u000B';
  }

  /* Java 8 fast literal helpers (avoid JDK 8 String.replace(CharSequence, CharSequence) Pattern.compile) */
  static String removeChar(String s, char ch) {
    if (s == null) return null;
    int first = s.indexOf(ch);
    if (first < 0) return s;
    int len = s.length();
    StringBuilder sb = new StringBuilder(len - 1);
    sb.append(s, 0, first);
    for (int i = first + 1; i < len; i++) {
      char c = s.charAt(i);
      if (c != ch) sb.append(c);
    }
    return sb.toString();
  }

  static String replaceLiteral(String s, String target, String replacement) {
    if (s == null || target.isEmpty()) return s;
    int pos = s.indexOf(target);
    if (pos < 0) return s;
    int tLen = target.length();
    StringBuilder sb = new StringBuilder(s.length() + 16);
    int start = 0;
    do {
      sb.append(s, start, pos).append(replacement);
      start = pos + tLen;
      pos = s.indexOf(target, start);
    } while (pos >= 0);
    sb.append(s, start, s.length());
    return sb.toString();
  }

  static boolean containsIgnoreCase(String haystack, String needle) {
    if (haystack == null || needle == null) return false;
    int nLen = needle.length();
    if (nLen == 0) return true;
    int limit = haystack.length() - nLen;
    if (limit < 0) return false;
    char firstLower = Character.toLowerCase(needle.charAt(0));
    char firstUpper = Character.toUpperCase(needle.charAt(0));
    for (int i = 0; i <= limit; i++) {
      char c = haystack.charAt(i);
      if ((c == firstLower || c == firstUpper) && haystack.regionMatches(true, i, needle, 0, nLen)) {
        return true;
      }
    }
    return false;
  }

  static String resolveFullPath(String baseDir, String streamFile) {
    if (streamFile == null) return baseDir;
    String rel = textOf(streamFile);
    if (rel.startsWith("/") || (rel.length() > 2 && rel.charAt(1) == ':')) {
      return rel;
    }
    if (baseDir == null || baseDir.isEmpty()) return rel;
    if (baseDir.endsWith("/") || baseDir.endsWith("\\")) {
      return baseDir + rel;
    }
    return baseDir + "/" + rel;
  }

  public static void SetDefaultParams(TargetKey targetKey) {
    CompCmd cmd = targetKey.getCompilationCommand();

    /* Set source Pf and source member values */
    if (cmd.takesSourceMember) {
      targetKey.put(ParamCmd.SRCFILE, targetKey.getQualifiedSourceFile())
        .put(ParamCmd.SRCMBR, targetKey.getSourceName());
    }

    /* Set default values */
    switch (cmd) {
      case CRTSQLRPGI:
        targetKey.put(ParamCmd.OBJ, targetKey.getQualifiedObject())
          .put(ParamCmd.OBJ, targetKey.getQualifiedObject(ValCmd.CURLIB))
          .put(ParamCmd.OBJTYPE, targetKey.getObjectType())
          .put(ParamCmd.COMMIT, ValCmd.NONE)
          .put(ParamCmd.DBGVIEW, ValCmd.SOURCE)
          /* Run the RPG preprocessor first so host variables in /COPY members are visible to SQL;
             it needs TGTCCSID(*JOB) to read UTF-8 stream files (RNS9380 otherwise) */
          .put(ParamCmd.RPGPPOPT, "*LVL2")
          .put(ParamCmd.COMPILEOPT, "TGTCCSID(*JOB)");
        break;

      case CRTBNDRPG:
      case CRTBNDCL:
      case CRTBNDC:
        targetKey.put(ParamCmd.DBGVIEW, ValCmd.ALL);
      case CRTRPGPGM:
      case CRTCLPGM:
        targetKey.put(ParamCmd.PGM, targetKey.getQualifiedObject())
          .put(ParamCmd.PGM, targetKey.getQualifiedObject(ValCmd.CURLIB));
        break;

      case CRTDSPF:
      case CRTPF:
      case CRTLF:
      case CRTPRTF:
        targetKey.put(ParamCmd.FILE, targetKey.getQualifiedObject())
          .put(ParamCmd.FILE, targetKey.getQualifiedObject(ValCmd.CURLIB));
        break;

      case CRTSRVPGM:
        targetKey.put(ParamCmd.SRVPGM, targetKey.getQualifiedObject())
          .put(ParamCmd.SRVPGM, targetKey.getQualifiedObject(ValCmd.CURLIB))
          /* the same-named module this build creates, in the service program's own library (not *LIBL) */
          .put(ParamCmd.MODULE, targetKey.isCurLib() ? targetKey.getQualifiedObject(ValCmd.CURLIB) : targetKey.getQualifiedObject())
          .put(ParamCmd.BNDSRVPGM, ValCmd.NONE)
          .put(ParamCmd.EXPORT, ValCmd.ALL);
        break;

      case CRTRPGMOD:
      case CRTCLMOD:
      case CRTCMOD:
        targetKey.put(ParamCmd.DBGVIEW, ValCmd.ALL)
          .put(ParamCmd.MODULE, targetKey.getQualifiedObject())
          .put(ParamCmd.MODULE, targetKey.getQualifiedObject(ValCmd.CURLIB));
        break;

      case RUNSQLSTM:
        targetKey.put(ParamCmd.COMMIT, ValCmd.NONE)
          .put(ParamCmd.DBGVIEW, ValCmd.SOURCE)
          /* DECIMAL(9,2) must not depend on the job's decimal point (a comma in many locales) */
          .put(ParamCmd.DECMPT, ValCmd.PERIOD);
        break;

      case CRTCMD:
        targetKey.put(ParamCmd.CMD, targetKey.getQualifiedObject())
          .put(ParamCmd.CMD, targetKey.getQualifiedObject(ValCmd.CURLIB))
          /* Processing program defaults to the command's name, as in TOBi; PGM in the spec wins */
          .put(ParamCmd.PGM, targetKey.getObjectName());
        break;

      case CRTBNDDIR:
        /* the binding directory MC creates: in its target library (references elsewhere default to *LIBL) */
        targetKey.put(ParamCmd.BNDDIR, (targetKey.isCurLib() ? ValCmd.CURLIB.toString() : targetKey.getLibrary())
            + "/" + targetKey.getObjectName());
        break;

      case CRTDTAARA:
        targetKey.put(ParamCmd.DTAARA, targetKey.getObjectName());
        break;

      case CRTDTAQ:
        targetKey.put(ParamCmd.DTAQ, targetKey.getObjectName());
        break;

      case CRTMSGF:
        targetKey.put(ParamCmd.MSGF, targetKey.getObjectName());
        break;

      default:
        break;
    }

    if (cmd.defaultReplace) {
      targetKey.put(ParamCmd.REPLACE, ValCmd.YES);
    }

    if (cmd.defaultOption != null) {
      targetKey.put(ParamCmd.OPTION, cmd.defaultOption);
      if (cmd.defaultOption == ValCmd.LSTDBG) {
        targetKey.put(ParamCmd.GENOPT, ValCmd.LIST);
      }
    }

    /* ILE C's own default is *NOIFSIO: IFS APIs (fopen, open, ...) then fail at run time. A spec can opt
       out with SYSIFCOPT: "*NOIFSIO"; its params are applied after these defaults. */
    if (cmd == CompCmd.CRTCMOD || cmd == CompCmd.CRTBNDC) {
      targetKey.put(ParamCmd.SYSIFCOPT, "*IFS64IO");
    }
  }

  /**
   * Overload 1: Deserialize from a local file path (used by CLI, unit tests, etc.)
   */
  public static BuildSpec deserializeYaml(String yamlPath) {
    if (yamlPath == null) throw new RuntimeException("YAML build file must be provided");

    File f = new File(yamlPath);

    if (!f.exists()) throw new RuntimeException("YAML file not found: " + yamlPath);

    if (!f.canRead()) throw new RuntimeException("YAML file not readable: " + yamlPath);

    // Optional: enforce extension for local files
    if (!yamlPath.toLowerCase().endsWith(".yaml") && !yamlPath.toLowerCase().endsWith(".yml")) {
        throw new RuntimeException("File does not appear to be a YAML file (missing .yaml/.yml extension): " + yamlPath);
    }

    logger.info("Deserializing local spec: {}", yamlPath);

    // Convert local File → InputStream and delegate to shared InputStream logic
    try (InputStream stream = new FileInputStream(f)) {
      BuildSpec spec = deserializeYaml(stream);

      // Capture absolute base directory (parent of the YAML file)
      String baseDir = f.getAbsoluteFile().getParent();
      if (baseDir == null) {
        baseDir = ".";  // Fallback to current directory
      }
      spec.setBaseDirectory(baseDir);

      return spec;
    } catch (IOException e) {
        throw new RuntimeException("IO error opening local YAML file: " + e.getMessage(), e);
    }
  }

  public static BuildSpec deserializeYaml(IFSFile remoteYamlFile) throws Exception {
    if (remoteYamlFile == null) throw new RuntimeException("Remote YAML build file must be provided");

    if (!remoteYamlFile.exists()) throw new RuntimeException("Remote YAML not found: " + remoteYamlFile.toString());

    if (!remoteYamlFile.canRead()) throw new RuntimeException("YAML file not readable: " + remoteYamlFile.toString());

    // Optional: enforce extension for local files
    if (!remoteYamlFile.toString().toLowerCase().endsWith(".yaml") && !remoteYamlFile.toString().toLowerCase().endsWith(".yml")) {
        throw new RuntimeException("File does not appear to be a YAML file (missing .yaml/.yml extension): " + remoteYamlFile.toString());
    }

    logger.info("Deserializing local spec: {}", remoteYamlFile.toString());

    // Convert local File → InputStream and delegate to shared InputStream logic
    try (InputStream stream = new IFSFileInputStream(remoteYamlFile)) {
      BuildSpec spec = deserializeYaml(stream);

      // Capture absolute base directory (parent of the YAML file)
      String baseDir = remoteYamlFile.getParent();
      if (baseDir == null || baseDir.isEmpty()) {
        baseDir = "/";  // Fallback to root (common on IFS)
      }
      spec.setBaseDirectory(baseDir);

      return spec;
    } catch (IOException e) {
        throw new RuntimeException("IO error opening local YAML file: " + e.getMessage(), e);
    }
  }

  /**
   * Deserialize directly from any InputStream (remote IFS, classpath, etc.)
   */
  public static BuildSpec deserializeYaml(InputStream yamlStream) {
    return deserializeYaml(yamlStream, false);
  }

  /* An overlay (mc-base.yaml) may hold only globals: library settings, defaults, hooks */
  public static BuildSpec deserializeOverlay(String yamlPath) throws Exception {
    try (InputStream stream = new FileInputStream(yamlPath)) {
      return deserializeYaml(stream, true);
    }
  }

  public static BuildSpec deserializeYaml(InputStream yamlStream, boolean overlay) {
    ObjectMapper mapper = Mappers.yaml();
    BuildSpec spec;

    if (yamlStream == null) throw new RuntimeException("YAML InputStream must be provided");

    logger.info("Deserializing spec from InputStream");

    try {
      spec = mapper.readValue(yamlStream, BuildSpec.class);

      // Post-deserialization sanity check
      if (!overlay && (spec.targets == null || spec.targets.isEmpty())) {
        throw new IllegalArgumentException("YAML must define at least one target in 'targets' section.");
      }
      spec.applyLibrarySettings();

      CommandStringParser.applyCommandForms(spec);

      /* Set Targets list */
      spec.setTargetsList(spec.targets.keySet());

    } catch (MismatchedInputException e) {
        throw new RuntimeException("Invalid or empty YAML content" + where(e) + ": " + firstLine(e), e);
    } catch (JsonMappingException e) {
        throw new RuntimeException("YAML schema error" + where(e) + ": " + firstLine(e) +
            "\nCheck required fields like 'targets' or 'params'.", e);
    } catch (com.fasterxml.jackson.core.JsonProcessingException e) {
        String hint = String.valueOf(e.getMessage()).toLowerCase().contains("alias")
            || String.valueOf(e.getMessage()).toLowerCase().contains("anchor")
            ? " YAML anchors and aliases (&name / *name) are not supported: repeat the values instead." : "";
        throw new RuntimeException("YAML syntax error" + where(e) + ": " + firstLine(e) + hint, e);
    } catch (IOException e) {
        throw new RuntimeException("IO error reading YAML: " + e.getMessage(), e);
    } catch (IllegalArgumentException e) {
        throw e;
    } catch (Exception e) {
        throw new RuntimeException("Could not map YAML to BuildSpec: " + e.getMessage(), e);
    }

    return spec;
  }

  private static String where(com.fasterxml.jackson.core.JsonProcessingException e) {
    return e.getLocation() != null ? " at line " + e.getLocation().getLineNr() + ", column " + e.getLocation().getColumnNr() : "";
  }

  private static String firstLine(Exception e) {
    String message = e instanceof com.fasterxml.jackson.core.JsonProcessingException
        ? ((com.fasterxml.jackson.core.JsonProcessingException) e).getOriginalMessage() : e.getMessage();
    return message == null ? e.toString() : LINE_BREAK.split(message, 2)[0];
  }

  public static String nodeToString(JsonNode node) {
    if (node.isNull()) throw new RuntimeException("Node value can not be null");

    if (node.isBoolean()) {
      return node.asBoolean() ? ValCmd.YES.toString() : ValCmd.NO.toString();
    }

    /* Convert list to space separated string */
    if (node.isArray()) {
      StringBuilder sb = new StringBuilder();
      node.elements().forEachRemaining(child -> {
        if (child.isNull()) return;
        String text = child.asText();
        ValCmd val = ValCmd.tryParse(text);
        if (sb.length() > 0) sb.append(' ');
        sb.append(val != null ? val.toString() : text);
      });
      return sb.toString().trim();
    }

    String text = node.asText();
    ValCmd val = ValCmd.tryParse(text);
    return val != null ? val.toString() : text;
  }

  /* 
   * Validates proper value format per param 
   * Called from ParamMap since it is a common point between TargetKey and CommandObject classes
   */
  public static String validateParamValue(ParamCmd param, String value) {
    if (QUOTED_TEXT.contains(param)) return quotedText(value);
    switch (param) {

      /* List of IFS directories: quote each one (special values such as *NONE stay as they are) */
      case INCDIR:
        if (value.contains("'")) return value;
        StringBuilder dirs = new StringBuilder();
        for (String dir : WHITESPACE.split(value.trim())) {
          if (dirs.length() > 0) dirs.append(' ');
          if (dir.startsWith("*")) dirs.append(dir);
          else dirs.append("''").append(dir).append("''");
        }
        return dirs.toString();

      case MODULE:
      case OBJ:
      case TOFILE:
        /* An unqualified object name is *LIBL/NAME; a special value (*ALL, *SRVPGM, *IMMED) or a piece of an entry in
           parentheses ((LIB/X *SRVPGM *IMMED)) stays as written */
        StringBuilder items = new StringBuilder();
        for (String item : WHITESPACE.split(value.trim())) {
          if (items.length() > 0) items.append(' ');
          if (UNQUALIFIED_NAME.matcher(item).matches()) items.append(ValCmd.LIBL.toString()).append('/').append(item);
          else items.append(item);
        }
        return items.toString();

      case SRCFILE:
        /* If not qualified, set to LIBL */
        if (!value.contains("/")) value = ValCmd.LIBL.toString() + "/" + value;
        break;

      case BNDDIR:
        /* A reference (CRTBNDRPG, CRTPGM, ADDBNDDIRE ...): unqualified is *LIBL, like the commands' own default.
           Project binding directories are pointed at their library by MasterCompiler.qualifyProjectObjects. */
        if (value.trim().startsWith("*") && !value.contains("/")) break;  // *NONE
        StringBuilder qualified = new StringBuilder();
        for (String dir : WHITESPACE.split(value.trim())) {
          if (qualified.length() > 0) qualified.append(' ');
          qualified.append(dir.contains("/") ? dir : ValCmd.LIBL.toString() + "/" + dir);
        }
        return qualified.toString();

      case DTAARA:
      case DTAQ:
        /* If not qualified, set to CURLIB */
        if (!value.contains("/")) value = ValCmd.CURLIB.toString() + "/" + value;
        break;

      case CVTOPT:
        String[] cvtoptList = value.split(" ");
        if (cvtoptList.length <= 1) {
          return value; // If just one value, no need to do ValCmd parse because the deserializer already does it.
        }
        StringBuilder cvt = new StringBuilder(value.length() + 16);
        for (String item : cvtoptList) {
          ValCmd v = ValCmd.tryParse(item);
          cvt.append(v != null ? v.toString() : item).append(' ');
        }
        return cvt.toString().trim();

      default:
        break;
    }
    return value;
  }

  public static void ResolveConflicts(TargetKey key){
    switch (key.getCompilationCommand()){
      case CRTBNDRPG:
      case CRTBNDCL:
      case CRTBNDC:
      case CRTRPGMOD:
      case CRTCLMOD:
      case CRTCMOD:
        if (key.containsKey(ParamCmd.SRCSTMF)) {
          key.put(ParamCmd.TGTCCSID, ValCmd.JOB);
        }
        /* If  TGTCCSID is present and no stream file, remove it*/
        if (key.containsKey(ParamCmd.TGTCCSID) && !key.containsKey(ParamCmd.SRCSTMF)) {
          key.remove(ParamCmd.TGTCCSID);
        }
        break;

      default: 
        break;
    }

    switch (key.getCompilationCommand()){
      case CRTBNDRPG:
        if (!key.containsKey(ParamCmd.DFTACTGRP)) {
          key.remove(ParamCmd.STGMDL); 
        }

        /* ACTGRP not allowed with DFTACTGRP(*YES) */
        if (key.containsKey(ParamCmd.ACTGRP) && !key.containsKey(ParamCmd.DFTACTGRP)) {
          key.put(ParamCmd.DFTACTGRP, ValCmd.NO);
        }
        break;

      case CRTSQLRPGI:
        if (key.containsKey(ParamCmd.SRCSTMF)) {
          key.put(ParamCmd.CVTCCSID, ValCmd.JOB);
        }
        /* If  CVTCCSID is present and no stream file, remove it*/
        if (key.containsKey(ParamCmd.CVTCCSID) && !key.containsKey(ParamCmd.SRCSTMF)) {
          key.remove(ParamCmd.CVTCCSID);
        }
        /* OBJ param is used by other commands like AddBndDirE where *LIBL is valid but not here */
        if (key.containsKey(ParamCmd.OBJ)) {
          String obj = key.get(ParamCmd.OBJ);
          int slash = obj.indexOf('/');
          if (slash >= 0 && ValCmd.LIBL == ValCmd.tryParse(obj.substring(0, slash))) {
            key.put(ParamCmd.OBJ, ValCmd.CURLIB.toString() + "/" + obj.substring(slash + 1));
          }
        }

        break;

      case CRTSRVPGM:
        /* SRCSTMF precedence over EXPORT */
        if (key.containsKey(ParamCmd.SRCSTMF) && 
            key.containsKey(ParamCmd.EXPORT)) {
          key.remove(ParamCmd.EXPORT); 
        }
        break;

      case CRTDTAARA:
        if (key.containsKey(ParamCmd.TYPE) && key.containsKey(ParamCmd.VALUE)){
          String type = key.get(ParamCmd.TYPE);
          String value = key.get(ParamCmd.VALUE);
          if (ValCmd.CHAR == ValCmd.tryParse(type)) {
            key.put(ParamCmd.VALUE, "''" + value + "''");
          }
        }
        break;

      default: 
        break;
    }

    /* Migration logic between SRCSTMF and  SRCFILE, SRCMBR */
    switch (key.getCompilationCommand()){
      case CRTRPGMOD:
      case CRTCLMOD:
      case CRTCMOD:
      case CRTBNDC:
      case CRTBNDRPG:
      case CRTBNDCL:
      case CRTSQLRPGI:
      case CRTSRVPGM:
      case RUNSQLSTM:
      case CRTCMD:
        if(key.containsKey(ParamCmd.SRCSTMF) &&
            key.containsKey(ParamCmd.SRCFILE)){
          key.remove(ParamCmd.SRCFILE); 
          key.remove(ParamCmd.SRCMBR); 
        }
        break;

      default:
          break;
    }
  }

  /*
   * Parameters whose value is text in CL quotes, written as the command gets it. A quote in it may be written ' or ''
   * (as typed inside a CL string): either way it is doubled for CL and again for the QCMDEXC('...') literal.
   */
  static final Set<ParamCmd> QUOTED_TEXT = EnumSet.of(ParamCmd.TEXT, ParamCmd.SRCSTMF, ParamCmd.FROMSTMF, ParamCmd.TOMBR,
      ParamCmd.FROMMBR, ParamCmd.TOSTMF, ParamCmd.DIR, ParamCmd.MSG, ParamCmd.COMPILEOPT);
  /* One quote of a text value: ' or '' (CL), or four (doubled for CL and for SQL: how MC stores it) */
  private static final Pattern QUOTE = Pattern.compile("'{1,4}");
  /* An object name without a library: a special value (*ALL) or a piece of a list entry in parentheses is not one */
  private static final Pattern UNQUALIFIED_NAME = Pattern.compile("[^/*()]+");

  /* A QUOTED_TEXT value as it goes into QCMDEXC('...'): in doubled quotes, each quote in it as four */
  static String quotedText(String value) {
    if (value.indexOf('\'') < 0) return "''" + value + "''";
    return "''" + QUOTE.matcher(value).replaceAll("''''") + "''";
  }

  /*
   * A quotedText value written back as a value (spec, re-put): the outer quotes taken off, a lone quote back to one;
   * quotes in a row stay four each, so quotedText gives the same value again
   */
  static String unquotedText(String stored) {
    String s = stored.trim();
    if (s.length() >= 4 && s.startsWith("''") && s.endsWith("''")) s = s.substring(2, s.length() - 2);
    if (s.indexOf('\'') < 0) return s;
    return LONE_QUOTE.matcher(s).replaceAll("'");
  }
  private static final Pattern LONE_QUOTE = Pattern.compile("(?<!')''''(?!')");

  /* The text a quoted value holds, however it is held: MC's stored form, CL's ('it''s') or plain (a path, read as is) */
  static String textOf(String value) {
    String s = value.trim();
    if (s.length() >= 4 && s.startsWith("''") && s.endsWith("''")) return replaceLiteral(s.substring(2, s.length() - 2), "''''", "'");
    if (s.length() >= 2 && s.startsWith("'") && s.endsWith("'")) return replaceLiteral(s.substring(1, s.length() - 1), "''", "'");
    return s;
  }

  /*
   * ADDBNDDIRE's OBJ is a list of entries (object type activation): a *SRVPGM / *MODULE / *IMMED / *DEFER written
   * after a name belongs to that name's entry. "*LIBL/A *SRVPGM *IMMED B" -> "(*LIBL/A *SRVPGM *IMMED) B"; a value
   * with its parentheses already, or with only names, is returned as it is.
   */
  static String bindingEntries(String value) {
    if (value.contains("(")) return value;
    List<List<String>> entries = new ArrayList<>();
    for (String token : WHITESPACE.split(value.trim())) {
      if (token.startsWith("*") && !token.contains("/") && !entries.isEmpty()) entries.get(entries.size() - 1).add(token);
      else entries.add(new ArrayList<>(Arrays.asList(token)));
    }
    List<String> out = new ArrayList<>();
    for (List<String> entry : entries) out.add(entry.size() == 1 ? entry.get(0) : "(" + String.join(" ", entry) + ")");
    return String.join(" ", out);
  }

  public static void ResolveConflicts(CommandObject commandObject){
    switch (commandObject.getSystemCommand()){
      /* Scape command */
      case QSH:
        if (commandObject.containsKey(ParamCmd.CMD)){
          String cmd = commandObject.get(ParamCmd.CMD);
          cmd = "''" + cmd + "''";
          commandObject.put(ParamCmd.CMD, cmd);
        }
        break;

      case ADDBNDDIRE:
        if (commandObject.containsKey(ParamCmd.OBJ)) {
          String entries = commandObject.get(ParamCmd.OBJ);
          String grouped = bindingEntries(entries);
          if (!grouped.equals(entries)) commandObject.put(ParamCmd.OBJ, grouped);
        }
        break;

      default: 
        break;
    }
    return;
  }


  /* Validates param against command pattern in O(1) */
  public static boolean validateCommandParam(Command cmd, ParamCmd param) {
    return CompilationPattern.hasParam(cmd, param);
  }

  public static boolean validateParamValue(CompCmd cmd, ParamCmd param, String value) {
    java.util.EnumMap<ParamCmd, EnumSet<ValCmd>> byParam = CompilationPattern.ALLOWED_PARAM_VALUES.get(cmd);
    if (byParam == null) return true;
    EnumSet<ValCmd> allowed = byParam.get(param);
    if (allowed == null) return true;
    ValCmd valOption = ValCmd.tryParse(value);
    return valOption == null || allowed.contains(valOption);
  }
}