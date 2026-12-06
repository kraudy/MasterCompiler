package com.github.kraudy.compiler;

import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Deque;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;

/**
 * Topological sort of build targets.
 * <p>
 * Convention (from {@link DependencyAwareness}): {@code child = dependency}
 * that must be compiled <em>before</em> the depender. Edge direction for Kahn:
 * dependency → depender. Result order is <strong>dependencies first</strong>.
 */
public class BuildTopoSort {
  private static final Logger logger = LoggerFactory.getLogger(BuildTopoSort.class);

  private final boolean verbose;

  public BuildTopoSort(boolean debug, boolean verbose) {
    this.verbose = verbose;
  }

  /**
   * @return build order: dependencies first, dependents last
   * @throws DependencyCycle if a cycle is detected
   */
  public List<TargetKey> topologicalSort(BuildSpec globalSpec) {
    int n = globalSpec.targets.size();
    TargetKey[] nodes = new TargetKey[n];
    Map<TargetKey, Integer> indexOf = new HashMap<TargetKey, Integer>(n * 2);
    int idx = 0;
    for (TargetKey target : globalSpec.targets.keySet()) {
      nodes[idx] = target;
      indexOf.put(target, idx);
      idx++;
    }

    int[] inDegree = new int[n];
    @SuppressWarnings("unchecked")
    List<Integer>[] dependents = new List[n];

    for (int i = 0; i < n; i++) {
      // children = dependencies that must be built before this target
      for (TargetKey dep : nodes[i].getChildsList()) {
        Integer depIdx = indexOf.get(dep);
        if (depIdx == null) continue; // dependency outside the graph
        inDegree[i]++;
        List<Integer> list = dependents[depIdx];
        if (list == null) {
          list = new ArrayList<Integer>(4);
          dependents[depIdx] = list;
        }
        list.add(i);
      }
    }

    // Preserve discovery / YAML insertion order among ready nodes
    int[] queue = new int[n];
    int head = 0;
    int tail = 0;
    for (int i = 0; i < n; i++) {
      if (inDegree[i] == 0) queue[tail++] = i;
    }

    List<TargetKey> order = new ArrayList<TargetKey>(n);
    while (head < tail) {
      int cur = queue[head++];
      order.add(nodes[cur]);

      List<Integer> deps = dependents[cur];
      if (deps != null) {
        for (int i = 0, sz = deps.size(); i < sz; i++) {
          int depIdx = deps.get(i);
          if (--inDegree[depIdx] == 0) {
            queue[tail++] = depIdx;
          }
        }
      }
    }

    if (order.size() != n) {
      Map<TargetKey, Integer> remainingMap = new LinkedHashMap<TargetKey, Integer>();
      List<String> remaining = new ArrayList<String>();
      for (int i = 0; i < n; i++) {
        if (inDegree[i] > 0) {
          remainingMap.put(nodes[i], inDegree[i]);
          remaining.add(nodes[i].asString());
        }
      }
      throw new DependencyCycle(sampleCyclePath(remainingMap), remaining);
    }

    if (verbose) {
      logger.info("Topological build order ({} targets):", order.size());
      for (int i = 0; i < order.size(); i++) {
        logger.info("  {}. {}", i + 1, order.get(i).asString());
      }
    }

    return order;
  }

  /**
   * Walk remaining nodes along child edges and return one closed path
   * ({@code A -> B -> A}) when a cycle exists inside the unresolved set.
   */
  static List<String> sampleCyclePath(Map<TargetKey, Integer> inDegree) {
    Set<TargetKey> remaining = new LinkedHashSet<TargetKey>();
    for (Map.Entry<TargetKey, Integer> e : inDegree.entrySet()) {
      if (e.getValue() > 0) remaining.add(e.getKey());
    }
    List<String> path = new ArrayList<String>();
    Set<TargetKey> visited = new HashSet<TargetKey>();
    for (TargetKey start : remaining) {
      if (visited.contains(start)) continue;
      List<TargetKey> stack = new ArrayList<TargetKey>();
      Set<TargetKey> onStack = new LinkedHashSet<TargetKey>();
      if (walkCycle(start, remaining, visited, stack, onStack)) {
        /* the walk may reach the cycle from outside it (D, A, B, A): the cycle starts where its last node first is */
        TargetKey closing = stack.get(stack.size() - 1);
        for (TargetKey key : stack.subList(stack.indexOf(closing), stack.size())) path.add(key.asString());
        return path;
      }
    }
    return path;
  }

  /*
   * The targets depend on each other in a circle: no order builds them. Its message is the report, as JSON (the
   * agent reads it as it reads a build report): the circle, every target it leaves unbuilt, and what to look at.
   */
  static final class DependencyCycle extends IllegalArgumentException {
    private static final ObjectMapper mapper = Mappers.prettyJson();
    final List<String> cycle;
    final List<String> unresolved;
    private final String formattedMessage;

    DependencyCycle(List<String> cycle, List<String> unresolved) {
      super("Cycle detected in dependency graph: " + (cycle.isEmpty() ? unresolved : String.join(" -> ", cycle)));
      this.cycle = cycle;
      this.unresolved = unresolved;
      this.formattedMessage = formatMessage(cycle, unresolved, super.getMessage());
    }

    private static String formatMessage(List<String> cycle, List<String> unresolved, String fallback) {
      ObjectNode report = mapper.createObjectNode();
      report.put("error", "dependencyCycle");
      report.put("success", false);
      report.putPOJO("cycle", cycle);
      report.putPOJO("unresolved", unresolved);
      report.put("next", "Each target in the cycle needs the next one built first, so nothing was built. MC finds these "
          + "dependencies in the sources (CALL, a project command at the start of a CL statement, /copy, EXTPGM, files, "
          + "SQL tables) and in the spec (a command's PGM, a service program's MODULE): look in the cycle's sources for "
          + "the reference that is not one (impact on one of them lists what depends on it; MC's log with --verbose names each "
          + "dependency it found and why).");
      try {
        return mapper.writeValueAsString(report);
      } catch (Exception e) {
        return fallback;
      }
    }

    @Override public String getMessage() {
      return formattedMessage;
    }

    @Override public String toString() {
      return formattedMessage;
    }
  }

  /* 3-color DFS: check onStack (GRAY) before visited (BLACK) so cycles are found in O(V + E) */
  private static boolean walkCycle(
      TargetKey node, Set<TargetKey> remaining, Set<TargetKey> visited,
      List<TargetKey> stack, Set<TargetKey> onStack) {
    if (!remaining.contains(node)) return false;
    if (onStack.contains(node)) {
      stack.add(node);
      return true;
    }
    if (visited.contains(node)) return false;
    stack.add(node);
    onStack.add(node);
    for (TargetKey dep : node.getChildsList()) {
      if (dep == null || !remaining.contains(dep)) continue;
      if (walkCycle(dep, remaining, visited, stack, onStack)) return true;
    }
    stack.remove(stack.size() - 1);
    onStack.remove(node);
    visited.add(node);
    return false;
  }

  /**
   * Reorder {@link BuildSpec#targets} to match topological order.
   * Also refreshes {@link BuildSpec#setTargetsList}.
   */
  public void reorderSpec(BuildSpec globalSpec) {
    List<TargetKey> order = topologicalSort(globalSpec);
    LinkedHashMap<TargetKey, BuildSpec.TargetSpec> reordered = new LinkedHashMap<TargetKey, BuildSpec.TargetSpec>(order.size() * 2);
    for (TargetKey key : order) {
      reordered.put(key, globalSpec.targets.get(key));
    }
    globalSpec.targets.clear();
    globalSpec.targets.putAll(reordered);

    globalSpec.getTargetsList().clear();
    globalSpec.setTargetsList(reordered.keySet());
  }
}
