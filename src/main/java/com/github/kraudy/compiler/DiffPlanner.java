package com.github.kraudy.compiler;

import java.sql.SQLException;
import java.util.ArrayDeque;
import java.util.Collections;
import java.util.Deque;
import java.util.HashSet;
import java.util.LinkedHashSet;
import java.util.Set;

/**
 * Incremental rebuild set: seeds plus every father (dependent), transitively.
 * Child = compile first. No IBM i, no files.
 */
public final class DiffPlanner {

  private DiffPlanner() {}

  /* Whether a target's object is in its library */
  interface Presence {
    boolean in(TargetKey key) throws SQLException;
  }

  /*
   * deployedOnly: the dependents in the rebuild set (not the seeds: they always build) whose object 'presence' does
   * not find. Types whose presence cannot be told (SQL objects) stay in; a binding directory is a dependent like any.
   */
  static Set<TargetKey> undeployed(BuildSpec spec, Set<TargetKey> rebuild, Set<TargetKey> seeds, Presence presence)
      throws SQLException {
    Set<TargetKey> missing = new HashSet<TargetKey>();
    for (TargetKey key : spec.targets.keySet()) {
      if (!rebuild.contains(key) || seeds.contains(key)) continue;
      if (!ObjectDescriptor.PRESENCE_CHECKED.contains(key.getObjectTypeEnum())) continue;
      if (!presence.in(key)) missing.add(key);
    }
    return missing;
  }

  public static Set<TargetKey> expand(BuildSpec spec, Set<TargetKey> seeds) {
    if (seeds == null || seeds.isEmpty()) {
      return Collections.emptySet();
    }

    Set<TargetKey> rebuild = new LinkedHashSet<TargetKey>();
    Deque<TargetKey> queue = new ArrayDeque<TargetKey>();

    for (TargetKey seed : seeds) {
      if (seed == null) continue;
      TargetKey node = resolve(spec, seed);
      if (rebuild.add(node)) {
        queue.add(node);
      }
    }

    while (!queue.isEmpty()) {
      TargetKey node = queue.removeFirst();
      for (TargetKey father : node.getFathersList()) {
        if (father == null) continue;
        TargetKey canon = resolve(spec, father);
        if (rebuild.add(canon)) {
          queue.add(canon);
        }
      }
    }

    return rebuild;
  }

  private static TargetKey resolve(BuildSpec spec, TargetKey key) {
    if (spec == null || spec.targets == null) return key;
    if (spec.targets.containsKey(key)) {
      for (TargetKey t : spec.targets.keySet()) {
        if (key.equals(t)) return t;
      }
    }
    TargetKey fromList = spec.getTargetKey(key);
    return fromList != null ? fromList : key;
  }
}
