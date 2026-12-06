package com.github.kraudy.compiler;

import java.util.Collections;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import com.github.kraudy.compiler.CompilationPattern.Command;
import com.github.kraudy.compiler.CompilationPattern.ParamCmd;
import com.github.kraudy.compiler.CompilationPattern.ValCmd;

/*
 * Handles logic to set param:value pairs per command.
 * Uses a lazily allocated compact HashMap (instead of an eager 297-slot EnumMap)
 * so raw hooks and sparse commands allocate minimal memory.
 */
public class ParamMap {
  private static final Logger logger = LoggerFactory.getLogger(ParamMap.class);

  private Map<ParamCmd, ParamValue> paramMap;

  public ParamMap() {
  }

  public boolean containsKey(ParamCmd param) {
    if (this.paramMap == null) return false;
    ParamValue pv = this.paramMap.get(param);
    return pv != null && !pv.wasRemoved();
  }

  public Set<ParamCmd> keySet() {
    return this.paramMap == null ? Collections.<ParamCmd>emptySet() : this.paramMap.keySet();
  }

  /* Get map of ParamCmd and ParamValue */
  public Map<ParamCmd, ParamValue> get() {
    return this.paramMap == null ? Collections.<ParamCmd, ParamValue>emptyMap() : this.paramMap;
  }

  /* Get specific param value. Note how we don't need the command here. */
  public String get(ParamCmd param) {
    if (this.paramMap == null) return "";
    ParamValue pv = this.paramMap.get(param);
    if (pv == null) return "";
    String current = pv.get();
    return current == null ? "" : current;
  }

  public String getHistory(ParamCmd param) {
    if (this.paramMap == null) return "";
    ParamValue pv = this.paramMap.get(param);
    return pv == null ? "" : pv.getHistory();
  }

  public List<ParamCmd> getPattern(Command cmd) {
    return CompilationPattern.getCommandPattern(cmd);
  }

  public String remove(ParamCmd param) {
    if (this.paramMap == null) return "";
    ParamValue pv = this.paramMap.get(param);
    if (pv == null) return "";
    return pv.remove();
  }

  public String put(ParamCmd param, ValCmd value) {
    return put(param, value.toString());
  }

  public String put(ParamCmd param, String value) {
    value = Utilities.validateParamValue(param, value);

    if (this.paramMap == null) {
      this.paramMap = new HashMap<ParamCmd, ParamValue>(8);
    }

    ParamValue pv = this.paramMap.get(param);

    /* If a previous value exists, just append it and early return */
    if (pv != null) return pv.put(value);

    /* If no previous value, create new */
    pv = new ParamValue(value);
    this.paramMap.put(param, pv);
    return pv.getPrevious();
  }

  public void getChangesSummary(Command cmd) {
    if (!logger.isInfoEnabled() || this.paramMap == null) return;
    List<ParamCmd> compilationPattern = getPattern(cmd);

    StringBuilder history = new StringBuilder();
    history.append("\nCommand ").append(cmd.name()).append(" summary\n");
    for (ParamCmd param : compilationPattern) {
      ParamValue pv = this.paramMap.get(param);
      if (pv == null) continue;
      history.append(param.name()).append(':').append(pv.getHistory()).append('\n');
    }
    logger.info(history.toString());
  }

  public String getCommandString(Command cmd) {
    getChangesSummary(cmd);
    return getCommandStringWithoutSummary(cmd);
  }

  public String getCommandStringWithoutSummary(Command cmd) {
    StringBuilder sb = new StringBuilder(64);
    sb.append(cmd.name());

    if (this.paramMap != null) {
      List<ParamCmd> compilationPattern = getPattern(cmd);
      for (ParamCmd param : compilationPattern) {
        ParamValue pv = this.paramMap.get(param);
        if (pv == null) continue;
        String value = pv.get();
        if (value == null) continue; /* removed; empty is valid (CHGLIBL LIBL()) */
        sb.append(' ').append(param.name()).append('(').append(value).append(')');
      }
    }

    return sb.toString();
  }

  public void getChangesSummary(List<ParamCmd> compilationPattern, String commandName) {
    if (!logger.isInfoEnabled() || this.paramMap == null) return;
    StringBuilder history = new StringBuilder();
    history.append("\nCommand ").append(commandName).append(" summary\n");

    for (ParamCmd param : compilationPattern) {
      String value = get(param);
      if (value.isEmpty()) continue;
      history.append(param.name()).append(':').append(getHistory(param)).append('\n');
    }
    logger.info(history.toString());
  }
}
