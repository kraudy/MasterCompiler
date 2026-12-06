package com.github.kraudy.compiler;

import com.fasterxml.jackson.annotation.JsonInclude;
import com.fasterxml.jackson.core.JsonGenerator;
import com.fasterxml.jackson.core.json.JsonReadFeature;
import com.fasterxml.jackson.databind.DeserializationFeature;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.SerializationFeature;
import com.fasterxml.jackson.databind.json.JsonMapper;
import com.fasterxml.jackson.dataformat.yaml.YAMLFactory;
import com.fasterxml.jackson.dataformat.yaml.YAMLGenerator;

/*
 * Shared, lazily-initialized, immutable Jackson ObjectMappers.
 * Every configuration used by MasterCompiler lives here once and is never mutated after creation.
 * Each mapper keeps its own JsonFactory so factory-level features (e.g. AUTO_CLOSE_TARGET=false) never bleed.
 */
final class Mappers {

  private Mappers() {}

  private static final class JsonHolder {
    static final ObjectMapper INSTANCE = new ObjectMapper();
  }

  private static final class JsoncHolder {
    static final ObjectMapper INSTANCE = JsonMapper.builder()
        .enable(JsonReadFeature.ALLOW_JAVA_COMMENTS)
        .enable(JsonReadFeature.ALLOW_TRAILING_COMMA)
        .build();
  }

  private static final class PrettyJsonHolder {
    static final ObjectMapper INSTANCE = new ObjectMapper()
        .enable(SerializationFeature.INDENT_OUTPUT);
  }

  private static final class PrettyNonNullJsonHolder {
    static final ObjectMapper INSTANCE = new ObjectMapper()
        .enable(SerializationFeature.INDENT_OUTPUT)
        .setSerializationInclusion(JsonInclude.Include.NON_NULL);
  }

  private static final class StrictJsonHolder {
    static final ObjectMapper INSTANCE = new ObjectMapper()
        .enable(DeserializationFeature.FAIL_ON_TRAILING_TOKENS)
        .disable(JsonGenerator.Feature.AUTO_CLOSE_TARGET);
  }

  private static final class YamlHolder {
    static final ObjectMapper INSTANCE = new ObjectMapper(new YAMLFactory());
  }

  private static final class YamlWriterHolder {
    static final ObjectMapper INSTANCE = new ObjectMapper(new YAMLFactory()
        .disable(YAMLGenerator.Feature.WRITE_DOC_START_MARKER)
        .enable(YAMLGenerator.Feature.MINIMIZE_QUOTES));
  }

  static ObjectMapper json() {
    return JsonHolder.INSTANCE;
  }

  static ObjectMapper jsonc() {
    return JsoncHolder.INSTANCE;
  }

  static ObjectMapper prettyJson() {
    return PrettyJsonHolder.INSTANCE;
  }

  static ObjectMapper prettyNonNullJson() {
    return PrettyNonNullJsonHolder.INSTANCE;
  }

  static ObjectMapper strictJson() {
    return StrictJsonHolder.INSTANCE;
  }

  static ObjectMapper yaml() {
    return YamlHolder.INSTANCE;
  }

  static ObjectMapper yamlWriter() {
    return YamlWriterHolder.INSTANCE;
  }
}
