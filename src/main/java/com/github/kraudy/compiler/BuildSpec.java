package com.github.kraudy.compiler;

import com.fasterxml.jackson.annotation.JsonAnySetter;
import com.fasterxml.jackson.annotation.JsonProperty;
import com.fasterxml.jackson.databind.annotation.JsonDeserialize;
import com.github.kraudy.compiler.CompilationPattern.ParamCmd;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/*  
 *  Commmands patterns to be extracted from the build spec (YAML file )
 */
public class BuildSpec {
  private String baseDirectory;  // Absolute path to the directory containing the YAML
  private List<TargetKey> targetsList = new ArrayList<>();
  private ConcurrentHashMap<String, TargetKey> exportedProcToModule = new ConcurrentHashMap<>();

  public String getBaseDirectory() { return baseDirectory; }

  /* Problems found while reading the sources (e.g. two files building the same object), shown in the build report */
  @com.fasterxml.jackson.annotation.JsonIgnore
  public final java.util.List<String> warnings = java.util.Collections.synchronizedList(new java.util.ArrayList<String>());

  /* Objects more than one source builds: NAME.TYPE -> the files. A report names only those its build touched */
  @com.fasterxml.jackson.annotation.JsonIgnore
  public final java.util.Map<String, java.util.List<String>> duplicateSources =
      java.util.Collections.synchronizedMap(new java.util.LinkedHashMap<String, java.util.List<String>>());

  /* The object of a target (NAME.TYPE: a scan builds into one library), the key of duplicateSources */
  public static String objectOf(TargetKey key) {
    return key.getObjectName() + "." + key.getObjectTypeEnum();
  }

  /* The same from a report's target, LIB.NAME.TYPE.SOURCETYPE */
  public static String objectOf(String target) {
    String[] parts = target.split("\\.");
    return parts.length >= 3 ? parts[1] + "." + parts[2] : target;
  }

  /* The warning for one object with several sources */
  public static String duplicateWarning(String object, java.util.List<String> files) {
    String[] parts = object.split("\\.");
    return "Two sources build " + parts[0] + " *" + parts[1] + ": " + String.join(" and ", files)
        + "; the one built last wins. Delete or rename the one that is not in use.";
  }

  /* Set once the dependency graph is built, so a build does not scan the sources a second time */
  private boolean dependenciesDetected;
  public boolean isDependenciesDetected() { return dependenciesDetected; }
  public void setDependenciesDetected(boolean detected) { this.dependenciesDetected = detected; }
  public void setBaseDirectory(String baseDirectory) { this.baseDirectory = baseDirectory; }

  public void setExportedProcedures(ConcurrentHashMap<String, TargetKey> exportedProcToModule) { 
    this.exportedProcToModule = exportedProcToModule; 
  }

  public boolean containsExport(String procedure, TargetKey target){
    TargetKey procTarget = this.exportedProcToModule.getOrDefault(procedure, null);
    if (procTarget == null) return false;
    /* Validate target */
    return procTarget.equals(target);
  }

  //TODO: Add getTargetByMap()
  public void setTargetsList(Set<TargetKey> targetsSet) { this.targetsList.addAll(targetsSet);}
  public List<TargetKey> getTargetsList() { return this.targetsList;}

  public TargetKey getTargetKey(TargetKey key){
    if (!contains(key)) return null;
    int index = targetsList.indexOf(key);
    
    if (index == -1) return null;
    
    return targetsList.get(index);
  }

  public boolean contains(TargetKey key){
    if (this.targetsList.contains(key)) return true;
    return false;
  }

  /* Library settings for the build job, so a spec (or mc-base.yaml) need not spell out the hooks:
     curlib: DEVLIB / libl: [DEVLIB, APPLIB] become CHGLIBL / CHGCURLIB before every other hook */
  @JsonProperty(value = "curlib", required = false)
  public String curlib;

  @JsonProperty(value = "libl", required = false)
  @JsonDeserialize(using = LibraryListDeserializer.class)
  public String libl;

  public void applyLibrarySettings() {
    if (libl != null && !libl.trim().isEmpty()) {
      CommandObject chglibl = new CommandObject(CompilationPattern.SysCmd.CHGLIBL).put(ParamCmd.LIBL, libl.trim().toUpperCase());
      if (curlib != null && !curlib.trim().isEmpty()) chglibl.put(ParamCmd.CURLIB, curlib.trim().toUpperCase());
      before.add(0, chglibl);
    } else if (curlib != null && !curlib.trim().isEmpty()) {
      before.add(0, new CommandObject(CompilationPattern.SysCmd.CHGCURLIB).put(ParamCmd.CURLIB, curlib.trim().toUpperCase()));
    }
    curlib = null;  // applied once
    libl = null;
  }

  /* libl as a YAML list or a space-separated string */
  public static final class LibraryListDeserializer extends com.fasterxml.jackson.databind.JsonDeserializer<String> {
    @Override
    public String deserialize(com.fasterxml.jackson.core.JsonParser p, com.fasterxml.jackson.databind.DeserializationContext c)
        throws java.io.IOException {
      com.fasterxml.jackson.databind.JsonNode node = p.getCodec().readTree(p);
      if (!node.isArray()) return node.asText();
      StringBuilder libs = new StringBuilder();
      for (com.fasterxml.jackson.databind.JsonNode lib : node) libs.append(libs.length() > 0 ? " " : "").append(lib.asText());
      return libs.toString();
    }
  }

  /* Libraries no project program may write to (files it opens for update / output, SQL INSERT / UPDATE / DELETE
     resolving there): such a target fails before it is compiled */
  @JsonProperty(value = "protectedLibs", required = false)
  public final List<String> protectedLibs = new ArrayList<>();

  /* IFS folders upload_file may write to (and below them); none: upload_file is refused */
  @JsonProperty(value = "uploadFolders", required = false)
  public final List<String> uploadFolders = new ArrayList<>();

  /*
   * globalHooks: false (build, plan): the global hooks are left out of this build, all but what puts the job where the
   * spec builds (its library list and current folder), also written as a Cmd (Cmd: QSYS/CHGCURLIB ...). How many.
   */
  public int leaveOutGlobalHooks() {
    int left = 0;
    for (List<CommandObject> hooks : Arrays.asList(before, after, success, failure)) {
      int had = hooks.size();
      hooks.removeIf(hook -> !PLACES_THE_JOB.contains(commandName(hook)));
      left += had - hooks.size();
    }
    return left;
  }

  private static final Set<String> PLACES_THE_JOB = new HashSet<>(Arrays.asList(
      "CHGLIBL", "CHGCURLIB", "ADDLIBLE", "RMVLIBLE", "CHGCURDIR", "CD", "CHDIR"));
  private static final Set<String> CHANGES_LIBRARY_LIST = new HashSet<>(Arrays.asList("CHGLIBL", "CHGCURLIB", "ADDLIBLE", "RMVLIBLE"));

  /* A hook's command name, a Cmd's too (QSYS/CHGLIBL is CHGLIBL) */
  static String commandName(CommandObject hook) {
    return hook.getSystemCommand() != null ? hook.getSystemCommand().name()
        : ReadOnlyCommands.name(CommandStringParser.toPasteable(hook.getCommandStringWithoutSummary()));
  }

  private static final Pattern KEYWORD = Pattern.compile("(?s)([A-Za-z]\\w*)\\((.*)\\)");
  /* where CURLIB is when it is given without its keyword: CHGCURLIB LIBA, CHGLIBL (A B) LIBA */
  private static final Map<String, Integer> CURLIB_POSITION = new HashMap<>();
  static {
    CURLIB_POSITION.put("CHGCURLIB", 0);
    CURLIB_POSITION.put("CHGLIBL", 1);
  }

  /* The CURLIB a CHGCURLIB or CHGLIBL sets (a Cmd's too, by keyword or position); null when it sets none or *SAME */
  static String curlibSet(CommandObject hook) {
    String name = commandName(hook);
    Integer position = CURLIB_POSITION.get(name);
    if (position == null) return null;
    String value = null;
    if (!hook.isRaw()) {
      if (hook.containsKey(ParamCmd.CURLIB)) value = hook.get(ParamCmd.CURLIB);
    } else {
      List<String> words = words(hook.getCommandStringWithoutSummary());
      int positional = 0;
      for (String word : words.subList(Math.min(1, words.size()), words.size())) {
        Matcher m = KEYWORD.matcher(word);
        if (m.matches()) {
          if (m.group(1).equalsIgnoreCase("CURLIB")) value = m.group(2);
        } else if (positional++ == position) {
          value = word;
        }
      }
    }
    return value == null || value.trim().isEmpty() || value.trim().equalsIgnoreCase("*SAME") ? null : value.trim();
  }

  /* A command's words, a parenthesized list one word: CHGLIBL LIBL(A B) LIBC -> CHGLIBL, LIBL(A B), LIBC */
  private static List<String> words(String command) {
    List<String> words = new ArrayList<>();
    StringBuilder word = new StringBuilder();
    int depth = 0;
    for (char c : command.trim().toCharArray()) {
      if (Character.isWhitespace(c) && depth == 0) {
        if (word.length() > 0) words.add(word.toString());
        word.setLength(0);
        continue;
      }
      if (c == '(') depth++;
      else if (c == ')' && depth > 0) depth--;
      word.append(c);
    }
    if (word.length() > 0) words.add(word.toString());
    return words;
  }

  /* CHGLIBL, CHGCURLIB, ADDLIBLE, RMVLIBLE, as a command of its own or a Cmd */
  static boolean changesLibraryList(CommandObject hook) {
    return CHANGES_LIBRARY_LIST.contains(commandName(hook));
  }

  /* Message ids left out of every joblog MC reports (build report, run_command, joblog): another program's messages
     in MC's job, e.g. a host server exit program's on every request (CPF9898, CPF9897) */
  @JsonProperty(value = "ignoreMessages", required = false)
  public final List<String> ignoreMessages = new ArrayList<>();

  /* Folders on the PC upload_file may also take files from, besides the project (absolute or project-relative) */
  @JsonProperty(value = "uploadSources", required = false)
  public final List<String> uploadSources = new ArrayList<>();

  /* Seconds any hook may run unless it sets its own timeout: then its job is looked at (status, call stack,
     locks, messages: the report's timeouts) and stopped. None: hooks run as long as they take */
  @JsonProperty(value = "hookTimeout", required = false)
  public Integer hookTimeout;

  /* INQMSGRPY for the build job: *DFT (default) answers inquiry messages with their default reply, so a hook
     fails instead of waiting in MSGW; *SYSRPYL uses the system reply list; *RQD waits for a reply */
  @JsonProperty(value = "inquiryReply", required = false)
  public String inquiryReply;

  public String inquiryReply() {
    String reply = inquiryReply == null ? "*DFT" : inquiryReply.trim().toUpperCase();
    if (!reply.startsWith("*")) reply = "*" + reply;
    if (!reply.equals("*DFT") && !reply.equals("*SYSRPYL") && !reply.equals("*RQD")) {
      throw new IllegalArgumentException("inquiryReply is *DFT, *SYSRPYL or *RQD (got: " + inquiryReply + ")");
    }
    return reply;
  }

  /* Which Code for IBM i connection builds, and other IBM i systems the tools may read (ReadOnlyConnections) */
  @JsonProperty(value = "connections", required = false)
  public com.fasterxml.jackson.databind.JsonNode connections;

  /* Global compilation command params */
  @JsonProperty(value = "defaults", required = false)
  @JsonDeserialize(using = ParamMapDeserializer.class)
  public final Map<ParamCmd, String> defaults = new HashMap<>();

  /* Global pre-compilation system commands */
  @JsonProperty(value = "before", required = false)
  @JsonDeserialize(using = CommandMapDeserializer.class)
  public final List<CommandObject> before = new ArrayList<>();

  /* Global post-compilation system commands */
  @JsonProperty(value = "after", required = false)
  @JsonDeserialize(using = CommandMapDeserializer.class)
  public final List<CommandObject> after = new ArrayList<>();


  /* Global on success system commands */
  @JsonProperty(value = "success", required = false)
  @JsonDeserialize(using = CommandMapDeserializer.class)
  public final List<CommandObject> success = new ArrayList<>();

  /* Global on failure system commands */
  @JsonProperty(value = "failure", required = false)
  @JsonDeserialize(using = CommandMapDeserializer.class)
  public final List<CommandObject> failure = new ArrayList<>();

  /* Ordered sequence of targets and their spec */
  @JsonProperty(value = "targets", required = false) // required in a spec, optional in an mc-base.yaml overlay
  public final LinkedHashMap<TargetKey, TargetSpec> targets = new LinkedHashMap<>();

  public BuildSpec() {

  }

  public static class TargetSpec {
    /* Optional full compile command (array or CL string); folded into params on load */
    @JsonProperty(value = "command", required = false)
    @JsonDeserialize(using = CommandStringParser.CommandFormDeserializer.class)
    public CommandStringParser.CommandForm command;

    /* Binding directories: true deletes an existing one and creates it again (only the spec's entries remain) */
    @JsonProperty(value = "recreate", required = false)
    public Boolean recreate;

    /* Per-target compilation command params */
    @JsonProperty(value = "params", required = false)
    @JsonDeserialize(using = ParamMapDeserializer.class)
    public final Map<ParamCmd, String> params = new HashMap<>();

    /* Per-target pre-compilation system commands */
    @JsonProperty(value = "before", required = false)
    @JsonDeserialize(using = CommandMapDeserializer.class)
    public final List<CommandObject> before = new ArrayList<>();

    /* Per-target post-compilation system commands */
    @JsonProperty(value = "after", required = false)
    @JsonDeserialize(using = CommandMapDeserializer.class)
    public final List<CommandObject> after = new ArrayList<>();

    /* Per-target on success system commands */
    @JsonProperty(value = "success", required = false)
    @JsonDeserialize(using = CommandMapDeserializer.class)
    public final List<CommandObject> success  = new ArrayList<>();

    /* Per-target on failure system commands */
    @JsonProperty(value = "failure", required = false)
    @JsonDeserialize(using = CommandMapDeserializer.class)
    public final List<CommandObject> failure  = new ArrayList<>();

    @JsonAnySetter
    public void unknown(String name, Object value) {
      throw new IllegalArgumentException(
          "Unknown field in target '" + name + "'. Valid fields: params, command, recreate, before, after, success, failure.");
    }
  }
}