package com.github.kraudy.compiler;

import java.util.ArrayList;
import java.util.EnumMap;
import java.util.HashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

import com.github.kraudy.compiler.CompilationPattern.ObjectType;
import com.github.kraudy.compiler.CompilationPattern.SourceType;

/**
 * Parses source filenames into target identity using the MC naming contract:
 * <pre>
 *   {objectName}.{objectType}.{sourceType}   preferred
 *   {objectName}.{sourceType}                objectType defaulted
 * </pre>
 * Extra descriptive middle tokens (e.g. {@code hello2.nomain.module.rpgle})
 * are ignored; the object name is the first segment. A TOBi-style description after a
 * dash is ignored too ({@code ART200-Work_with_article.pgm.sqlrpgle} is ART200).
 */
public final class SourceNaming {

  private static final Pattern MEMBER_FORM = Pattern.compile("^[^,(/]*[,(]([^,()]+)\\)?$");

  private static boolean isObjectName(String s) {
    int len = s.length();
    if (len < 1 || len > 10) return false;
    for (int i = 0; i < len; i++) {
      char c = s.charAt(i);
      boolean ok = (c >= 'A' && c <= 'Z') || (c >= '0' && c <= '9') || c == '$' || c == '#' || c == '@' || c == '_';
      if (!ok) return false;
    }
    return true;
  }

  private static final class TypePair {
    final ObjectType objectType;
    final SourceType sourceType;

    TypePair(ObjectType objectType, SourceType sourceType) {
      this.objectType = objectType;
      this.sourceType = sourceType;
    }
  }

  /* Extensions TOBi / Code for IBM i use that imply the object type */
  private static final Map<String, TypePair> TOBI_EXTENSIONS = new HashMap<String, TypePair>();
  static {
    TOBI_EXTENSIONS.put("PF",     new TypePair(ObjectType.PF,        SourceType.DDS));
    TOBI_EXTENSIONS.put("LF",     new TypePair(ObjectType.LF,        SourceType.DDS));
    TOBI_EXTENSIONS.put("DSPF",   new TypePair(ObjectType.DSPF,      SourceType.DDS));
    TOBI_EXTENSIONS.put("PRTF",   new TypePair(ObjectType.PRTF,      SourceType.DDS));
    TOBI_EXTENSIONS.put("TABLE",  new TypePair(ObjectType.TABLE,     SourceType.SQL));
    TOBI_EXTENSIONS.put("VIEW",   new TypePair(ObjectType.VIEW,      SourceType.SQL));
    TOBI_EXTENSIONS.put("INDEX",  new TypePair(ObjectType.INDEX,     SourceType.SQL));
    TOBI_EXTENSIONS.put("SQLPRC", new TypePair(ObjectType.PROCEDURE, SourceType.SQL));
    TOBI_EXTENSIONS.put("SQLUDF", new TypePair(ObjectType.FUNCTION,  SourceType.SQL));
    TOBI_EXTENSIONS.put("SQLTRG", new TypePair(ObjectType.TRIGGER,   SourceType.SQL));
    TOBI_EXTENSIONS.put("SQLSEQ", new TypePair(ObjectType.SEQUENCE,  SourceType.SQL));
  }

  private static final EnumMap<SourceType, ObjectType> DEFAULT_OBJECT_TYPES =
      new EnumMap<SourceType, ObjectType>(SourceType.class);
  static {
    DEFAULT_OBJECT_TYPES.put(SourceType.RPG,      ObjectType.PGM);
    DEFAULT_OBJECT_TYPES.put(SourceType.RPGLE,    ObjectType.PGM);
    DEFAULT_OBJECT_TYPES.put(SourceType.SQLRPGLE, ObjectType.PGM);
    DEFAULT_OBJECT_TYPES.put(SourceType.CLP,      ObjectType.PGM);
    DEFAULT_OBJECT_TYPES.put(SourceType.CLLE,     ObjectType.PGM);
    DEFAULT_OBJECT_TYPES.put(SourceType.BND,      ObjectType.SRVPGM);
    DEFAULT_OBJECT_TYPES.put(SourceType.CMD,      ObjectType.CMD);
    DEFAULT_OBJECT_TYPES.put(SourceType.MNU,      ObjectType.MNU);
    DEFAULT_OBJECT_TYPES.put(SourceType.QMQRY,    ObjectType.QMQRY);
    DEFAULT_OBJECT_TYPES.put(SourceType.BNDDIR,   ObjectType.BNDDIR);
    DEFAULT_OBJECT_TYPES.put(SourceType.DTAARA,   ObjectType.DTAARA);
    DEFAULT_OBJECT_TYPES.put(SourceType.DTAQ,     ObjectType.DTAQ);
    DEFAULT_OBJECT_TYPES.put(SourceType.MSGF,     ObjectType.MSGF);
  }

  private SourceNaming() {}

  /**
   * Result of parsing a source file name (not the full path).
   */
  public static final class ParsedName {
    public final String objectName;
    public final ObjectType objectType;
    public final SourceType sourceType;
    /* NAME.srvpgm.rpgle: a NOMAIN module that is also its own service program (EXPORT(*ALL)) */
    public final boolean ownServiceProgram;

    public ParsedName(String objectName, ObjectType objectType, SourceType sourceType) {
      this(objectName, objectType, sourceType, false);
    }

    public ParsedName(String objectName, ObjectType objectType, SourceType sourceType, boolean ownServiceProgram) {
      this.objectName = objectName;
      this.objectType = objectType;
      this.sourceType = sourceType;
      this.ownServiceProgram = ownServiceProgram;
    }

    public String toTargetKey(String library) {
      return library + "." + objectName + "." + objectType.name() + "." + sourceType.name();
    }
  }

  /* Unified single-pass outcome: either a target ParsedName, or a non-target reason (or neither if not a source). */
  static final class ParseResult {
    static final ParseResult NOT_A_SOURCE = new ParseResult(null, null);
    final ParsedName parsed;
    final String notTargetReason;

    private ParseResult(ParsedName parsed, String notTargetReason) {
      this.parsed = parsed;
      this.notTargetReason = notTargetReason;
    }
  }

  static ParseResult parse(String fileName) {
    if (fileName == null || fileName.isEmpty()) return ParseResult.NOT_A_SOURCE;

    // Strip directory if a path was passed by mistake
    String base = fileName;
    int slash = Math.max(base.lastIndexOf('/'), base.lastIndexOf('\\'));
    if (slash >= 0) base = base.substring(slash + 1);
    if (base.isEmpty()) return ParseResult.NOT_A_SOURCE;

    // Fast extension check before splitting (zero array allocation for non-source files)
    int lastDot = base.lastIndexOf('.');
    if (lastDot <= 0 || lastDot == base.length() - 1) return ParseResult.NOT_A_SOURCE;
    String extension = base.substring(lastDot + 1);
    String extUpper = extension.toUpperCase(Locale.ROOT);
    TypePair tobi = TOBI_EXTENSIONS.get(extUpper);
    SourceType sourceType;
    ObjectType objectType = null;
    if (tobi != null) {
      sourceType = tobi.sourceType;
      objectType = tobi.objectType;
    } else {
      sourceType = SourceType.tryParse(extUpper);
      if (sourceType == null) return ParseResult.NOT_A_SOURCE;
    }

    String[] parts = base.split("\\.");
    if (parts.length < 2) return ParseResult.NOT_A_SOURCE;

    /* Copy/include members (Copy_Mbrs/FOO.include.RPGLE), not compile targets */
    for (int i = 1; i < parts.length - 1; i++) {
      if ("include".equalsIgnoreCase(parts[i])) return ParseResult.NOT_A_SOURCE;
    }

    /* NAME.srvpgm.rpgle: build it as a module, the scan adds the service program */
    boolean ownServiceProgram = false;
    ObjectType typedCandidate = null;
    if (objectType == null && parts.length >= 3) {
      String secondLast = parts[parts.length - 2];
      if ("srvpgm".equalsIgnoreCase(secondLast) && isValidCombination(sourceType, ObjectType.MODULE)) {
        objectType = ObjectType.MODULE;
        ownServiceProgram = true;
      } else {
        typedCandidate = ObjectType.tryParse(secondLast);
        if (typedCandidate != null && isValidCombination(sourceType, typedCandidate)) {
          objectType = typedCandidate;
        }
      }
    }

    if (objectType == null) {
      ObjectType def = defaultObjectType(sourceType);
      if (def != null && isValidCombination(sourceType, def)) {
        objectType = def;
      }
    }

    // Object name = first segment (IBM i 10-char limit), without a "-description" suffix
    String objectName = parts[0].toUpperCase(Locale.ROOT);
    int dash = objectName.indexOf('-');
    if (dash > 0) objectName = objectName.substring(0, dash);
    if (!isObjectName(objectName)) {
      return new ParseResult(null, parts[0] + " is not an object name (1 to 10 of A-Z 0-9 $ # @ _)");
    }

    if (objectType != null) {
      return new ParseResult(new ParsedName(objectName, objectType, sourceType, ownServiceProgram), null);
    }

    /* Valid source extension and valid object name, but object type is missing or incompatible */
    List<String> names = new ArrayList<String>();
    Set<ObjectType> valid = CompilationPattern.validObjectTypes(sourceType);
    for (ObjectType type : ObjectType.values()) {
      if (valid.contains(type)) names.add(objectName + "." + type.name().toLowerCase(Locale.ROOT) + "." + extension);
    }
    if (tobi != null || names.isEmpty()) {
      return new ParseResult(null, "no object is built from ." + extension + " source");
    }
    String reason = (typedCandidate != null
        ? "a " + typedCandidate + " is not built from ." + extension + " source"
        : "its name lacks the object type")
        + ": name it " + String.join(" or ", names);
    return new ParseResult(null, reason);
  }

  /**
   * @param fileName basename only (e.g. {@code FAM300.module.RPGLE})
   * @return empty if the file is not a recognized MC source
   */
  public static Optional<ParsedName> parseFileName(String fileName) {
    return Optional.ofNullable(parse(fileName).parsed);
  }

  /*
   * Why a file named as a source (its extension is a source type) is not a target, and the names that would make it
   * one (from the object types that source builds); null when it is a target, or no source (another extension, a copy
   * member)
   */
  static String notTarget(String fileName) {
    return parse(fileName).notTargetReason;
  }

  /**
   * Default object type when the filename omits it (e.g. {@code ADDNUM.RPGLE} → PGM).
   */
  public static ObjectType defaultObjectType(SourceType sourceType) {
    return sourceType == null ? null : DEFAULT_OBJECT_TYPES.get(sourceType);
  }

  public static boolean isValidCombination(SourceType sourceType, ObjectType objectType) {
    return CompilationPattern.getCompilationCommand(sourceType, objectType) != null;
  }

  /*
   * Does what an agent typed name this file: its path (or the end of it), its file name, or that name without the
   * extensions; a member form FILE,MBR or FILE(MBR) is its member. Case does not matter.
   */
  static boolean namesFile(String typed, String path) {
    String want = typed.trim().replace('\\', '/').toLowerCase(Locale.ROOT);
    Matcher member = MEMBER_FORM.matcher(want);
    if (member.matches()) want = member.group(1).trim();
    if (want.isEmpty()) return false;
    String file = path.replace('\\', '/').toLowerCase(Locale.ROOT);
    String name = file.substring(file.lastIndexOf('/') + 1);
    String stem = name.indexOf('.') > 0 ? name.substring(0, name.indexOf('.')) : name;
    return file.equals(want) || file.endsWith("/" + want) || name.equals(want) || stem.equals(want);
  }
}
