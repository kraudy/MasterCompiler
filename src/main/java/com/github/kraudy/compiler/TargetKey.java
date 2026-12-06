package com.github.kraudy.compiler;

import java.sql.Timestamp;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.EnumSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.Objects;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import com.github.kraudy.compiler.CompilationPattern.Command;
import com.github.kraudy.compiler.CompilationPattern.CompCmd;
import com.github.kraudy.compiler.CompilationPattern.ObjectType;
import com.github.kraudy.compiler.CompilationPattern.ParamCmd;
import com.github.kraudy.compiler.CompilationPattern.SourceType;
import com.github.kraudy.compiler.CompilationPattern.ValCmd;
import com.ibm.as400.access.ReturnCodeException;

/*
 * Simple POJO for compilation targets
 * A new object is created per each target defined in the spec (Yaml file)
 */
public class TargetKey {
  private static final Logger logger = LoggerFactory.getLogger(TargetKey.class);

  private String library;              // Target object library
  private String objectName;           // Target object name
  private ObjectType objectType;       // Target object type
  private SourceType sourceType;       // Target source type
  private String sourceFile;           // Target Source Phisical File name.
  private String sourceName;           // Target Source member name. Set to object name by default
  private String sourceStmf;           // Target Ifs source stream file
  private CompCmd compilationCommand;  // Compilation command
  private ParamMap ParamCmdSequence;   // Compilation command's Param:Value 

  private Timestamp lastSourceEdit;    // Last time the source was edited
  private Timestamp lastBuild;         // Last time the object was compiled

  private boolean isOpm;               // Is this key opm?
  private boolean objectExists = false;        // Does the compiled object exists?

  private List<TargetKey> childs; // Lazy list of child targets
  private List<TargetKey> fathers; // Lazy list of fathers targets
  /** Resolved /copy|/include files that are not compile targets. */
  private List<String> includeFiles;
  private String cachedString;
  private String upperKey;
  private int cachedHash;
  private boolean curLib;

  public TargetKey(String key) {
    String[] parts = key.split("\\.");
    if (parts.length != 4) {
      throw new IllegalArgumentException("Invalid key: " + key + ". Expected: library.objectName.objectType.sourceType");
    }

    this.library = parts[0].toUpperCase();
    if (this.library.isEmpty()) throw new IllegalArgumentException("Library name is required.");

    this.objectName = parts[1].toUpperCase();
    if (this.objectName.isEmpty()) throw new IllegalArgumentException("Object name is required.");

    try {
      this.objectType = ObjectType.valueOf(parts[2].toUpperCase());
    } catch (IllegalArgumentException e) {
      throw new IllegalArgumentException("Invalid objectType : " + parts[2]);
    }

    try {
      this.sourceType = SourceType.valueOf(parts[3].toUpperCase());
    } catch (IllegalArgumentException e) {
      throw new IllegalArgumentException("Invalid sourceType : " + parts[3]);
    }

    /* Set default source file */
    try {
      this.sourceFile = SourceType.defaultSourcePf(this.sourceType, this.objectType);
    } catch (IllegalArgumentException e){
      throw e;
    }

    /* Set default source name to object name */
    this.sourceName = this.objectName;

    /* Get target key compilation command */
    this.compilationCommand = CompilationPattern.getCompilationCommand(this.sourceType, this.objectType);

    /* Check if target is opm */
    this.isOpm = CompilationPattern.isOpm(this.sourceType);

    /* Init param map for this target */
    this.ParamCmdSequence = new ParamMap();

    /* Set default compilation params */
    refreshKeyCache();
    Utilities.SetDefaultParams(this);
  }

  private void refreshKeyCache() {
    this.cachedString = this.library + "." + this.objectName + "." + this.objectType.name() + "." + this.sourceType.name();
    this.upperKey = this.cachedString.toUpperCase(java.util.Locale.ROOT);
    this.cachedHash = this.upperKey.hashCode();
    this.curLib = ValCmd.CURLIB == ValCmd.tryParse(this.library);
  }

  public void setLibrary(String library){
    this.library = library;
    refreshKeyCache();
  }

  //TODO: Refacto methods to be like this one. It will make the code cooler.
  public TargetKey setStreamSourceFile(String sourcePath){
    this.sourceStmf = sourcePath;
    /* Set SRCSTMF when the compilation command supports it */
    if (Utilities.validateCommandParam(this.compilationCommand, ParamCmd.SRCSTMF)) {
      put(ParamCmd.SRCSTMF, this.sourceStmf);
    }

    return this;
  }

  public TargetKey setLastEdit(Timestamp lastSourceEdit){
    this.lastSourceEdit = lastSourceEdit;
    return this;
  }

  public TargetKey setLastBuild(Timestamp lastBuild){
    this.lastBuild = lastBuild;
    return this;
  }

  public String getQualifiedObject(){
    return this.library + "/" + this.objectName;
  }

  public String getQualifiedObject(ValCmd valcmd){
    return valcmd.toString() + "/" + this.objectName;
  }

  public String getQualifiedSourceFile(){
    return this.library + "/" + getSourceFile();
  }

  public String getQualifiedLiblSourceFile(){
    return ValCmd.LIBL.toString() + "/" + getSourceFile();
  }

  public String getQualifiedTemporarySourceFile(){
    return "QTEMP" + "/" + getSourceFile();
  }

  public boolean containsKey(ParamCmd param) {
    return this.ParamCmdSequence.containsKey(param);
  }

  public boolean containsStreamFile() {
    String sourceStreamFile = get(ParamCmd.SRCSTMF);
    if (!sourceStreamFile.isEmpty()){
      this.sourceStmf = sourceStreamFile;
    }
    return this.sourceStmf != null;
  }

  /* Using curlib as library? */
  public boolean isCurLib() {
    return this.curLib;
  }

  public boolean isSql() {
    return this.sourceType == SourceType.SQL;
  }

  public boolean isDds() {
    return this.sourceType == SourceType.DDS;
  }

  public boolean isFile() {
    return this.objectType.file;
  }

  public boolean isDtaara() {
    return this.objectType == ObjectType.DTAARA;
  }

  public boolean isBndDir() {
    return this.objectType == ObjectType.BNDDIR;
  }

  public boolean isModule() {
    return this.objectType == ObjectType.MODULE;
  }

  public boolean isProgram() {
    return this.objectType == ObjectType.PGM;
  }

  public boolean isServiceProgram() {
    return this.objectType == ObjectType.SRVPGM;
  }

  public boolean isCmd() {
    return this.objectType == ObjectType.CMD;
  }

  /* Used for diff build: missing object, or source newer than object. */
  public boolean needsRebuild() {
    if (this.lastBuild == null) {
      return true;
    }
    if (this.lastSourceEdit == null) {
      return false;
    }
    return this.lastSourceEdit.after(this.lastBuild);
  }

  public String getTimestmaps() {
    if (this.lastSourceEdit == null) return " (source has no previous edit)";
    if (this.lastBuild == null) return " (object has no previous edit)";

    return " (source last edit: " + this.lastSourceEdit + ", object last build: " + this.lastBuild + ")";
  }

  /* Parameters the key keeps when its command takes none: SRCSTMF (an OPM command's source, copied to a member) */
  static final Set<ParamCmd> KEPT_WHEN_REJECTED = EnumSet.of(ParamCmd.SRCSTMF);

  public TargetKey putAll(Map<ParamCmd, String> params) {
    if (params == null) return this;
    /* 
     * If the object is OPM, extract the SRCSTMF param before it is rejected and store its value.
     * This will help us later to do the migration from stream file to source member since OPM commands don't support SRCSTMF.
     */
    if(params.containsKey(ParamCmd.SRCSTMF)){
      setStreamSourceFile(params.get(ParamCmd.SRCSTMF));
    }

    params.forEach((param, value) -> {
      if (!Utilities.validateCommandParam(this.compilationCommand, param)
          || !Utilities.validateParamValue(this.compilationCommand, param, value)) {
        /* Invalid params are just ignored. This is useful because this map has not been previously validated */
        if (!KEPT_WHEN_REJECTED.contains(param)) logger.info("Rejected: Parameter " + param.name() + " not valid for command " + getCompilationCommandName());
        return;
      }
      this.ParamCmdSequence.put(param, value);
    });

    return this;
  }

  public String get(ParamCmd param) {
    return this.ParamCmdSequence.get(param);
  }

  public String getCommandString(){
    ResolveConflicts();
    return this.ParamCmdSequence.getCommandString(this.compilationCommand);
  }

  public TargetKey ResolveConflicts() {
    Utilities.ResolveConflicts(this);
    return this;
  }

  public String getCommandStringWithoutSummary(){
    ResolveConflicts();
    return this.ParamCmdSequence.getCommandStringWithoutSummary(this.compilationCommand);
  }

  public TargetKey remove(ParamCmd param) {
    this.ParamCmdSequence.remove(param);
    return this;
  }

  public TargetKey removeSourceFile() {
    String source = get(ParamCmd.SRCFILE);
    if (!source.isEmpty()){
      String[] sourceList = source.split("/");
      if(sourceList.length < 2){
        this.sourceFile = source;
      } else {
        this.sourceFile = sourceList[1]; // Remove lib and only get source name
      }
    }

    this.ParamCmdSequence.remove(ParamCmd.SRCFILE);

    return this;
  }

  public TargetKey removeStreamFile() {
    String sourceStreamFile = get(ParamCmd.SRCSTMF);
    if (!sourceStreamFile.isEmpty()){
      this.sourceStmf = sourceStreamFile;
    }

    this.ParamCmdSequence.remove(ParamCmd.SRCSTMF);

    return this;
  }

  public TargetKey removeMember() {
    String member = get(ParamCmd.SRCMBR);
    if (!member.isEmpty()){
      this.sourceName = member;
    }
    this.ParamCmdSequence.remove(ParamCmd.SRCMBR);

    return this;
  }

  public TargetKey put(ParamCmd param, String value) {
    /* At this point there should be no invalid command params. If present, an exception is thrown */
    if (!Utilities.validateCommandParam(this.compilationCommand, param)) {
      throw new IllegalArgumentException("Parameters " + param.name() + " not valid for command " + getCompilationCommandName());
    }

    /* Is the provided value acceptable for this command? */
    if (!Utilities.validateParamValue(this.compilationCommand, param, value)) {
      throw new IllegalArgumentException("Value " + value + " for Parameter " + param.name() + " not valid for command " + getCompilationCommandName());
    }

    this.ParamCmdSequence.put(param, value);

    return this;
  }

  public TargetKey put(ParamCmd param, ValCmd value) {
    return put(param, value.toString());
  }

  public void getChangesSummary() {
    List<ParamCmd> compilationPattern = CompilationPattern.getCommandPattern(this.compilationCommand);

    this.ParamCmdSequence.getChangesSummary(compilationPattern, getCompilationCommandName());
  }

  public String asString() {
    return this.cachedString;
  }

  public String asMapKey() {
    /* We use  getObjectType to handle different file types*/
    //return objectName + "." + getObjectType(); // + "." + sourceType.name(); // Should add the source type
    return objectName + "." + getObjectTypeName(); // + "." + sourceType.name(); // Should add the source type
  }

  public String asFileName() {
    return getObjectName() + "." + getSourceType();
  }

  public String getStreamFile() {
    String sourceStreamFile = get(ParamCmd.SRCSTMF);
    if (sourceStreamFile.isEmpty()) return this.sourceStmf;
    this.sourceStmf = Utilities.textOf(sourceStreamFile);  // a path with an apostrophe keeps it
    return this.sourceStmf;
  }

  public String getObjectName() {
    return this.objectName;
  }

  public boolean objectExists() {
    return this.objectExists;
  }

  public void setObjectExists(boolean exists) {
    this.objectExists = exists;
  }

  public ObjectType getObjectTypeEnum() {
    return this.objectType;
  }

  public String getObjectType() {
    return this.objectType.objectTypeValue;
  }

  public String getObjectTypeName() {
    return this.objectType.objectTypeName;
  }

  public Integer getChildsCount() {
    return childs == null ? 0 : childs.size();
  }

  public List<TargetKey> getChildsList() {
    return childs == null ? Collections.<TargetKey>emptyList() : Collections.unmodifiableList(childs);
  }

  public Integer getFathersCount() {
    return fathers == null ? 0 : fathers.size();
  }

  public List<TargetKey> getFathersList() {
    return fathers == null ? Collections.<TargetKey>emptyList() : Collections.unmodifiableList(fathers);
  }

  public boolean isChild() {
    return fathers != null && !fathers.isEmpty();
  }

  public boolean isFather() {
    return childs != null && !childs.isEmpty();
  }

  /* Objects the source uses that the project does not build ("*PGM CUSTSRV"), from the dependency scan */
  private java.util.Set<String> externals;

  /* recreate: true in the spec (binding directories): delete and create it, so the spec's entries are all it holds */
  private boolean recreate;

  public boolean isRecreate() {
    return recreate;
  }

  public void setRecreate(boolean recreate) {
    this.recreate = recreate;
  }

  public synchronized void addExternal(String objectType, String name) {
    if (externals == null) externals = new java.util.TreeSet<String>();
    externals.add(name.toUpperCase() + " " + objectType);
  }

  public synchronized java.util.Set<String> getExternals() {
    return externals == null ? new java.util.TreeSet<String>() : new java.util.TreeSet<String>(externals);
  }

  /* synchronized: dependency scanning runs in parallel and many targets add to the same object's lists */
  public synchronized void addChild(TargetKey child) {
    if (child == null) return; /* Prevents nulls */
    if (child.equals(this)) return; /* Prevents cycles */
    if (childs == null) childs = new ArrayList<TargetKey>(4);
    else if (childs.contains(child)) return; /* Prevents cylces */
    childs.add(child);
  }

  public synchronized void addIncludeFile(String path) {
    if (path == null || path.isEmpty()) return;
    if (includeFiles == null) includeFiles = new ArrayList<String>(4);
    else if (includeFiles.contains(path)) return;
    includeFiles.add(path);
  }

  public List<String> getIncludeFiles() {
    return includeFiles == null ? Collections.<String>emptyList() : Collections.unmodifiableList(includeFiles);
  }

  public synchronized void addFather(TargetKey father) {
    if (father == null) return; /* Prevents nulls */
    if (father.equals(this)) return; /* Prevents cycles */
    if (fathers == null) fathers = new ArrayList<TargetKey>(4);
    else if (fathers.contains(father)) return; /* Prevents cycles */
    fathers.add(father);
  }

  public List<String> getModulesNameList() {
    if (getCompilationCommand() != CompCmd.CRTSRVPGM) throw new IllegalArgumentException("Method not valid for command " + getCompilationCommandName());

    List<String> modList = new ArrayList<>();

    String modules = get(ParamCmd.MODULE);
    if (modules.isEmpty()) return modList;

    for (String mod : Utilities.WHITESPACE.split(modules)) {
      if (mod.isEmpty()) continue;

      int slash = mod.lastIndexOf('/');
      String modName = (slash >= 0 ? mod.substring(slash + 1) : mod).trim(); // strip lib if present
      if (modName.isEmpty()) continue;

      modList.add(modName);
    }

    return modList;
  }

  public String getSourceType() {
    return this.sourceType.name();
  }

  public String getSourceFile() {
    String source = get(ParamCmd.SRCFILE);
    if (source.isEmpty()) return this.sourceFile;

    source = Utilities.removeChar(source, '\'').trim(); // Remove scaping
    int slash = source.indexOf('/');
    this.sourceFile = slash < 0 ? source : source.substring(slash + 1); // Remove lib and only get source name
    return this.sourceFile;
  }

  public String getSourceName() {
    String member = get(ParamCmd.SRCMBR);
    if (member.isEmpty()) return this.sourceName;
    this.sourceName = member;
    return this.sourceName;
  }

  public String getLibrary() {
    return this.library;
  }

  public String getMemberPath() {
    return "/QSYS.lib/" + getLibrary() + ".lib/" + getSourceFile() + ".file/" + getSourceName()+ ".mbr";
  }

  public CompCmd getCompilationCommand() {
    return this.compilationCommand;
  }

  public String getCompilationCommandName() {
    return this.compilationCommand.name();
  }

  public ParamMap getParamMap() {
    return this.ParamCmdSequence;
  }

  @Override
  public boolean equals(Object obj) {
    if (this == obj) return true;
    if (obj == null || getClass() != obj.getClass()) return false;
    TargetKey other = (TargetKey) obj;
    return this.upperKey.equals(other.upperKey);
  }

  @Override
  public int hashCode() {
    return this.cachedHash;
  }

}