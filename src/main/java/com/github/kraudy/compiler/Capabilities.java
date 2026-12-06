package com.github.kraudy.compiler;

import java.io.IOException;
import java.io.InputStream;
import java.io.UncheckedIOException;
import java.text.Normalizer;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;

import com.fasterxml.jackson.annotation.JsonIgnore;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;

/*
 * What MasterCompiler already does, by need (capabilities.yaml): the capabilities tool's answers, the MCP
 * instructions' opening and index, and SKILL.md's "What MC already does". A need in plain words is matched against
 * each entry's needs (and the tools' own descriptions), without a connection: a model asks before it says MC lacks
 * something or writes a workaround.
 */
final class Capabilities {

  static final class Area {
    public String name;
    public String summary;
    public List<Entry> entries;
  }

  static final class Entry {
    public String id;
    public String what;
    public List<String> needs = Collections.emptyList();
    public String tool;
    public List<String> args = Collections.emptyList();
    public List<String> requires = Collections.emptyList();  // the args that are the capability: without them it is not here
    public List<String> see = Collections.emptyList();
    public List<String> related = Collections.emptyList();  // entries shown with it: what MC has instead, or in steps
    public JsonNode example;
    public String cli;
    public String spec;
    public String coverage = "full";
    public String limits;
    @JsonIgnore Area area;
    @JsonIgnore Set<String> needWords;  // its needs, what and id
    @JsonIgnore List<Set<String>> phrases;  // each need's words, and what's
    @JsonIgnore Set<String> nameWords;  // its tools, arguments, CLI options and spec keys
  }

  static final class Catalog {
    public List<Area> areas;
  }

  static final Set<String> COVERAGE = new HashSet<String>(Arrays.asList("full", "partial", "none"));
  static final int MAX_MATCHES = 3;
  static final int MIN_SCORE = 3;  // one word of a need, or two of the tools' names
  static final String SKILL_START = "<!-- capabilities:start: generated from src/main/resources/capabilities.yaml -->";
  static final String SKILL_END = "<!-- capabilities:end -->";

  /* Words that say nothing about the need, English and Spanish */
  private static final Set<String> STOP = new HashSet<String>(Arrays.asList(("a an the to of in on for with and or is it "
      + "my i we want way be by from as into how can do does this that there what which when it's me use using get make "
      + "un una el la los las de del en con por para y o que como mi quiero hacer se al lo es").split(" ")));

  private static final java.util.regex.Pattern COMBINING_MARKS = java.util.regex.Pattern.compile("\\p{M}");
  private static final java.util.regex.Pattern NON_WORD = java.util.regex.Pattern.compile("[^a-z0-9*]+");

  private static final class ToolWordsCache {
    final JsonNode tools;
    final Map<String, Set<String>> words;
    final Map<String, JsonNode> schemas;
    ToolWordsCache(JsonNode tools, Map<String, Set<String>> words, Map<String, JsonNode> schemas) {
      this.tools = tools;
      this.words = words;
      this.schemas = schemas;
    }
  }

  private static volatile Capabilities loaded;
  private volatile ToolWordsCache toolWordsCache;

  final List<Area> areas;
  private final Map<String, Entry> byId = new HashMap<String, Entry>();
  /* Words of the needs of more than COMMON entries (library, file, object): they tell entries apart less */
  private final Set<String> common = new HashSet<String>();
  static final int COMMON = 6;

  private Capabilities(List<Area> areas) {
    this.areas = areas;
    for (Area area : areas) for (Entry e : area.entries) byId.put(e.id, e);
    for (Area area : areas) {
      for (Entry e : area.entries) {
        for (String id : e.related) if (!byId.containsKey(id)) throw new IllegalStateException(e.id + ": no entry " + id);
        e.area = area;
        e.needWords = words(String.join(" ", e.needs) + " " + e.what + " " + e.id);
        e.phrases = new ArrayList<Set<String>>();
        for (String need : e.needs) e.phrases.add(words(need));
        e.phrases.add(words(e.what));
        List<String> names = new ArrayList<String>(e.args);
        names.addAll(e.see);
        names.add(e.tool == null ? "" : e.tool);
        names.add(e.cli == null ? "" : e.cli);
        names.add(e.spec == null ? "" : e.spec);
        e.nameWords = words(String.join(" ", names));
      }
    }
    Map<String, Integer> entries = new HashMap<String, Integer>();
    for (Area area : areas) for (Entry e : area.entries) for (String word : e.needWords) entries.merge(word, 1, Integer::sum);
    for (Map.Entry<String, Integer> w : entries.entrySet()) if (w.getValue() > COMMON) common.add(w.getKey());
  }

  /* The catalog in the jar, read once */
  static Capabilities load() {
    Capabilities c = loaded;
    if (c == null) {
      synchronized (Capabilities.class) {
        c = loaded;
        if (c == null) {
          try (InputStream in = Capabilities.class.getResourceAsStream("/capabilities.yaml")) {
            c = new Capabilities(Mappers.yaml().readValue(in, Catalog.class).areas);
            loaded = c;
          } catch (IOException e) {
            throw new UncheckedIOException("capabilities.yaml is not readable", e);
          }
        }
      }
    }
    return c;
  }

  /* A text's words, accents off, lower case, cut to a stem: plurals and verb forms meet */
  static Set<String> words(String text) {
    Set<String> words = new LinkedHashSet<String>();
    String plain = COMBINING_MARKS.matcher(Normalizer.normalize(text, Normalizer.Form.NFD)).replaceAll("").toLowerCase(Locale.ROOT);
    for (String word : NON_WORD.split(plain)) {
      if (word.length() < 2 || STOP.contains(word)) continue;
      if (word.length() > 3 && word.endsWith("s")) word = word.substring(0, word.length() - 1);
      words.add(word.length() > 5 ? word.substring(0, 5) : word);
    }
    return words;
  }

  /* Each tool's words and argument schemas, cached atomically by tools instance */
  private ToolWordsCache toolCache(JsonNode tools) {
    ToolWordsCache cached = this.toolWordsCache;
    if (tools != null && cached != null && cached.tools == tools) {
      return cached;
    }
    Map<String, Set<String>> words = new HashMap<String, Set<String>>();
    Map<String, JsonNode> schemas = new HashMap<String, JsonNode>();
    for (JsonNode tool : tools) {
      String name = tool.path("name").asText();
      JsonNode props = tool.path("inputSchema").path("properties");
      schemas.put(name, props);
      StringBuilder text = new StringBuilder(name).append(' ').append(tool.path("description").asText());
      props.fields().forEachRemaining(p ->
          text.append(' ').append(p.getKey()).append(' ').append(p.getValue().path("description").asText()));
      words.put(name, words(text.toString()));
    }
    ToolWordsCache built = new ToolWordsCache(tools, words, schemas);
    if (tools != null) this.toolWordsCache = built;
    return built;
  }

  private Map<String, Set<String>> toolWords(JsonNode tools) {
    return toolCache(tools).words;
  }

  /*
   * How well an entry answers a need: 3 a word of its needs, 2 of its names, 1 of its tool's description; and 2 more
   * for each word of the need that one of its needs also has beyond the first (words asked together beat words
   * found apart), and 3 more when the need is one of its needs as written.
   * Computes unweighed (match check) and weighed (ranking: common words count 1) scores in one pass.
   */
  private int scoreIfMatching(Entry e, Set<String> need, Map<String, Set<String>> toolWords) {
    Set<String> described = e.tool == null || !toolWords.containsKey(e.tool) ? Collections.<String>emptySet() : toolWords.get(e.tool);
    int unweighed = 0;
    int weighed = 0;
    for (String word : need) {
      if (e.needWords.contains(word)) {
        unweighed += 3;
        weighed += common.contains(word) ? 1 : 3;
      } else if (e.nameWords.contains(word)) {
        unweighed += 2;
        weighed += 2;
      } else if (described.contains(word)) {
        unweighed += 1;
        weighed += 1;
      }
    }
    int together = 0;
    boolean asWritten = false;
    for (Set<String> phrase : e.phrases) {
      int shared = 0;
      for (String word : need) if (phrase.contains(word)) shared++;
      together = Math.max(together, shared);
      asWritten |= shared == need.size() && shared == phrase.size();
    }
    int bonus = 2 * Math.max(0, together - 1) + (asWritten ? 3 : 0);
    return (unweighed + bonus) < MIN_SCORE ? -1 : (weighed + bonus);
  }

  /*
   * The capabilities tool's answer: for a need, the entries that answer it best (up to MAX_MATCHES, those at least
   * half as good as the best), with the arguments' descriptions from 'tools' (the server's tools/list) and whether
   * the tool is here; no need: the whole index
   */
  ObjectNode answer(String need, JsonNode tools, boolean withCli, ObjectMapper mapper) {
    ObjectNode answer = mapper.createObjectNode();
    ToolWordsCache cache = toolCache(tools);
    Map<String, JsonNode> here = cache.schemas;
    if (need == null || need.trim().isEmpty()) {
      answer.put("version", MasterCompiler.version());
      ArrayNode list = answer.putArray("areas");
      for (Area area : areas) {
        ObjectNode a = list.addObject().put("area", area.name);
        ArrayNode entries = a.putArray("entries");
        for (Entry e : area.entries) {
          ObjectNode o = entries.addObject().put("id", e.id).put("what", e.what).put("how", how(e, here));
          if (!e.coverage.equals("full")) o.put("coverage", e.coverage);
          if (!available(e, here, withCli)) o.put("availableHere", false);
        }
      }
      answer.put("next", "Call capabilities with a need, in plain words, for the tool, its arguments and an example");
      return answer;
    }
    answer.put("need", need.trim());
    ArrayNode matches = answer.putArray("matches");
    for (Entry e : matches(need, cache.words)) matches.add(describe(e, here, withCli, mapper));
    if (matches.size() == 0) {
      answer.put("note", "No catalogued capability matched these words. That does not mean MC lacks it: do not say MC "
          + "does or does not do it yet. Reword the need (other words, the CL command or object type), or call "
          + "capabilities without need for the whole index and read the tools' descriptions.");
    } else {
      answer.put("note", "coverage is the found capability's: full (MC does it), partial (some of it, or in steps: see "
          + "limits), none (MC does not: say so); a need of several parts may need more than one. Whether a call "
          + "previews first is in its tool's description: clean, call_program, debug_program, run_command, copy_rows, "
          + "upload_file, screen_open, cancel and a download outside the project need confirm: true after the user "
          + "agreed; build compiles at once.");
    }
    return answer;
  }

  /*
   * The entries that answer a need best: up to MAX_MATCHES, those at least half as good as the best, each followed by
   * its related entries (what MC has instead of one it does not do, whatever their own score)
   */
  private List<Entry> matches(String need, Map<String, Set<String>> toolWords) {
    List<Entry> best = best(need, toolWords);
    List<Entry> matches = new ArrayList<Entry>();
    for (Entry e : best) {
      if (!matches.contains(e)) matches.add(e);
      for (String id : e.related) if (!matches.contains(byId.get(id))) matches.add(byId.get(id));
    }
    return matches;
  }

  private List<Entry> best(String need, Map<String, Set<String>> toolWords) {
    Set<String> words = words(need);
    List<Entry> ranked = new ArrayList<Entry>();
    Map<Entry, Integer> scores = new HashMap<Entry, Integer>();  // weighed: the ranking
    for (Area area : areas) {
      for (Entry e : area.entries) {
        int s = scoreIfMatching(e, words, toolWords);
        if (s < 0) continue;  // no match, however common its words
        scores.put(e, s);
        ranked.add(e);
      }
    }
    ranked.sort((x, y) -> scores.get(y) - scores.get(x));  // stable: the catalog's order between equals
    int best = ranked.isEmpty() ? 0 : scores.get(ranked.get(0));
    List<Entry> matches = new ArrayList<Entry>();
    for (Entry e : ranked) {
      if (matches.size() == MAX_MATCHES || scores.get(e) * 2 < best) break;
      matches.add(e);
    }
    return matches;
  }

  /*
   * A list of needs (a wishlist, feedback) checked in one call: each with its matches in short (what, how, coverage,
   * limits when not full); one need at a time gives the arguments and an example
   */
  ObjectNode answer(List<String> needs, JsonNode tools, boolean withCli, ObjectMapper mapper) {
    ObjectNode answer = mapper.createObjectNode();
    ToolWordsCache cache = toolCache(tools);
    Map<String, JsonNode> here = cache.schemas;
    Map<String, Set<String>> toolWords = cache.words;
    ArrayNode checked = answer.putArray("checked");
    int found = 0;
    for (String need : needs) {
      if (need == null || need.trim().isEmpty()) continue;
      ObjectNode one = checked.addObject().put("need", need.trim());
      ArrayNode matches = one.putArray("matches");
      for (Entry e : matches(need, toolWords)) {
        ObjectNode m = matches.addObject().put("id", e.id).put("what", e.what).put("how", how(e, here)).put("coverage", e.coverage);
        if (!available(e, here, withCli)) m.put("availableHere", false);
        if (e.limits != null) m.put("limits", e.limits);
      }
      if (matches.size() > 0) found++;
      else one.put("note", "nothing catalogued matched: reword it before saying MC lacks it");
    }
    answer.put("next", found + " of " + checked.size() + " needs matched something MC has. Read each match before "
        + "proposing it as new (coverage full: MC does it already; partial: see limits). capabilities with one need "
        + "gives the arguments and an example.");
    return answer;
  }

  /* Each tool's argument schemas (inputSchema.properties), by name */
  static Map<String, JsonNode> schemas(JsonNode tools) {
    Map<String, JsonNode> schemas = new HashMap<String, JsonNode>();
    for (JsonNode tool : tools) schemas.put(tool.path("name").asText(), tool.path("inputSchema").path("properties"));
    return schemas;
  }

  /* Whether a client of this server can do it: its tool here with the arguments it requires, or (withCli) CLI and spec */
  static boolean available(Entry e, Map<String, JsonNode> here, boolean withCli) {
    if (e.tool == null) return withCli;
    if (!here.containsKey(e.tool)) return false;
    for (String arg : e.requires) if (!here.get(e.tool).has(arg)) return false;
    return true;
  }

  /* The entry's arguments this server's tool has (all of them when the tool is not here) */
  private static List<String> args(Entry e, Map<String, JsonNode> here) {
    JsonNode props = e.tool == null ? null : here.get(e.tool);
    if (props == null) return e.args;
    List<String> args = new ArrayList<String>();
    for (String arg : e.args) if (props.has(arg)) args.add(arg);
    return args;
  }

  private static ObjectNode describe(Entry e, Map<String, JsonNode> here, boolean withCli, ObjectMapper mapper) {
    ObjectNode o = mapper.createObjectNode();
    o.put("id", e.id).put("area", e.area.name).put("what", e.what).put("coverage", e.coverage);
    if (!available(e, here, withCli)) o.put("availableHere", false);
    if (e.tool != null) {
      o.put("tool", e.tool);
      JsonNode props = here.get(e.tool);
      List<String> names = args(e, here);
      if (!names.isEmpty()) {
        ObjectNode args = o.putObject("args");
        for (String arg : names) args.put(arg, props == null ? "" : props.path(arg).path("description").asText(""));
      }
    }
    if (!e.see.isEmpty()) o.set("see", mapper.valueToTree(e.see));
    if (e.example != null) o.set("example", e.example);
    if (e.cli != null) o.put("cli", e.cli);
    if (e.spec != null) o.put("spec", e.spec);
    if (e.limits != null) o.put("limits", e.limits);
    return o;
  }

  /* An entry in a few words: its tool and the arguments it has here, else its CLI options, else its spec keys */
  static String how(Entry e, Map<String, JsonNode> here) {
    List<String> args = args(e, here);
    if (e.tool != null) return e.tool + (args.isEmpty() ? "" : " (" + String.join(", ", args) + ")");
    return e.cli != null ? e.cli : e.spec != null ? e.spec : "";
  }

  /*
   * The instructions' opening, on its own enough to know what MC is for and how to find the rest: each area with its
   * own tools that are here (a tool named once, in its first area)
   */
  String opening(JsonNode toolList) {
    Map<String, JsonNode> here = toolCache(toolList).schemas;
    List<String> parts = new ArrayList<String>();
    Set<String> named = new HashSet<String>();
    for (Area area : areas) {
      Set<String> tools = new LinkedHashSet<String>();
      for (Entry e : area.entries) {
        if (e.coverage.equals("full") && e.tool != null && available(e, here, false) && named.add(e.tool)) tools.add(e.tool);
      }
      if (!tools.isEmpty()) parts.add(area.summary + " (" + String.join(", ", tools) + ")");
    }
    return "MasterCompiler (MC) works with an IBM i from this repository. Before saying MC cannot do something, "
        + "scripting around it, or proposing a new MC feature (feedback, a wishlist), call capabilities: need for one, "
        + "needs: [...] for a whole list in one call. It answers without a connection, with the tool, its arguments, an "
        + "example and whether MC covers it. MC does: " + String.join("; ", parts) + ".";
  }

  /* One line per area: what each entry does and how, for the entries a client here can use (no 'none') */
  String index(JsonNode toolList, boolean withCli) {
    Map<String, JsonNode> here = toolCache(toolList).schemas;
    StringBuilder index = new StringBuilder();
    for (Area area : areas) {
      List<String> items = new ArrayList<String>();
      for (Entry e : area.entries) {
        if (e.coverage.equals("none") || !available(e, here, withCli)) continue;
        items.add(e.what + ": " + how(e, here) + (e.coverage.equals("partial") ? " (partly)" : ""));
      }
      if (!items.isEmpty()) index.append("- ").append(area.name).append(": ").append(String.join("; ", items)).append('\n');
    }
    return index.toString();
  }

  /* SKILL.md's section, between SKILL_START and SKILL_END */
  String skillSection() {
    StringBuilder md = new StringBuilder(SKILL_START).append("\n## What MC already does\n\n")
        .append("Before proposing a new MC feature or scripting around MC, look here or call the `capabilities` tool with the\n")
        .append("need in plain words (it needs no connection, also `--tool capabilities --args-json '{\"need\":\"...\"}'`):\n")
        .append("it answers with the tool, its arguments, an example and whether MC covers the need fully, partly or not.\n\n")
        .append("| Area | Need | How |\n|---|---|---|\n");
    for (Area area : areas) {
      for (Entry e : area.entries) {
        List<String> how = new ArrayList<String>();
        if (e.tool != null) how.add("`" + e.tool + "`" + (e.args.isEmpty() ? "" : " (" + String.join(", ", e.args) + ")"));
        for (String see : e.see) how.add("`" + see + "`");
        if (e.cli != null) how.add("CLI `" + e.cli + "`");
        if (e.spec != null) how.add("spec `" + e.spec + "`");
        String cell = e.coverage.equals("none") ? "not in MC: " + e.limits : String.join("; ", how)
            + (e.coverage.equals("partial") ? ". Partly: " + e.limits : "");
        md.append("| ").append(area.name).append(" | ").append(e.what).append(" | ").append(cell.replace("|", "\\|")).append(" |\n");
      }
    }
    return md.append(SKILL_END).toString();
  }
}
