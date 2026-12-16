package org.metadatacenter.cedar.artifact.resources;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import org.jspecify.annotations.Nullable;
import org.metadatacenter.artifacts.model.reader.ArtifactParseException;
import org.metadatacenter.artifacts.model.reader.ArtifactSourceParser;
import org.metadatacenter.artifacts.model.reader.JsonValueConstraintReader;
import org.metadatacenter.artifacts.model.reader.YamlValueConstraintReader;
import org.metadatacenter.artifacts.model.renderer.JsonValueConstraintRenderer;
import org.metadatacenter.artifacts.model.tools.YamlSerializer;
import org.metadatacenter.artifacts.model.valueconstraint.ValueConstraintArtifact;
import org.metadatacenter.artifacts.model.valueconstraint.ValueConstraintDiagnostic;

import java.io.IOException;
import java.util.LinkedHashMap;
import java.util.List;

/**
 * Reads and writes standalone value constraints with the artifact library's value-constraint reader and renderers.
 *
 * <p>Keep the reader diagnostics for rejected writes and use the common serializer for public and
 * internal responses, so a revision has one full YAML rendering and one compact rendering.
 *
 * <p>A request body can be JSON, the full YAML form or the minimal YAML authoring form. The compact YAML form keeps
 * the identifier but drops the lifecycle and provenance, so storing it would silently regenerate them; it is
 * refused, as it is for the other kinds.
 */
final class ValueConstraintCodec {

  /** The keys the system records about a stored artifact; an identifier without any of them marks compact YAML. */
  private static final List<String> SYSTEM_RECORDED_KEYS =
      List.of("modelVersion", "version", "status", "createdOn", "createdBy", "modifiedOn", "modifiedBy");

  private ValueConstraintCodec() {
  }

  /** A refusal of a value-constraint document, with the reader's stable reason and path where it gave them. */
  static final class InvalidValueConstraintException extends Exception {
    private final @Nullable String reason;
    private final @Nullable String path;

    InvalidValueConstraintException(String message, @Nullable String reason, @Nullable String path) {
      super(message);
      this.reason = reason;
      this.path = path;
    }

    @Nullable String reason() {
      return reason;
    }

    @Nullable String path() {
      return path;
    }
  }

  /** The value-constraint JSON a request body states, read with the reader its form calls for. */
  static ObjectNode requestBodyToJson(String body, boolean yaml) throws InvalidValueConstraintException {
    if (!yaml) {
      try {
        return ArtifactSourceParser.json(body);
      } catch (IOException e) {
        throw new InvalidValueConstraintException("The request body is not a single JSON object: " + e.getMessage(),
            "malformedJson", null);
      }
    }
    LinkedHashMap<String, Object> source;
    try {
      source = ArtifactSourceParser.yaml(body);
    } catch (IOException e) {
      throw new InvalidValueConstraintException("The request body is not a single YAML mapping: " + e.getMessage(),
          "malformedYaml", null);
    }
    if (source.get("id") != null && SYSTEM_RECORDED_KEYS.stream().noneMatch(source::containsKey)) {
      throw new InvalidValueConstraintException("The YAML body appears to be the compact form: it carries an id but "
          + "none of the system-recorded keys. The compact form is a lossy read-time convenience and can not be "
          + "stored. Submit the full form, or omit the id to author minimally.", "compactBody", "/id");
    }
    // A document naming no identifier is being authored, so the reader for the minimal form accepts the
    // absent model version. A document naming one must be the full form.
    ValueConstraintArtifact artifact = guard(() -> new YamlValueConstraintReader(source.get("id") == null)
        .readValueConstraintArtifact(source));
    return renderJson(artifact);
  }

  /** The model of a value-constraint JSON document. */
  static ValueConstraintArtifact read(ObjectNode json) throws InvalidValueConstraintException {
    return guard(() -> new JsonValueConstraintReader().readValueConstraintArtifact(json.deepCopy()));
  }

  static ObjectNode renderJson(ValueConstraintArtifact artifact) {
    return new JsonValueConstraintRenderer().renderValueConstraintArtifact(artifact);
  }

  /** The YAML text of a value constraint, every string quoted, as the server writes the other kinds. */
  static String renderYaml(ValueConstraintArtifact artifact, boolean compact) {
    return YamlSerializer.getYAML(artifact, compact, true);
  }

  /** The YAML text of a stored value constraint. */
  static String jsonToYaml(JsonNode stored, boolean compact) throws InvalidValueConstraintException {
    if (!(stored instanceof ObjectNode object)) {
      throw new InvalidValueConstraintException("The stored document is not a JSON object", null, null);
    }
    return renderYaml(read(object), compact);
  }

  /**
   * The model of a full YAML rendering, read back as a client reading the server's YAML would read it. Used to prove
   * that a document about to be stored survives the trip.
   */
  static ValueConstraintArtifact readFullYaml(String yaml) throws InvalidValueConstraintException {
    LinkedHashMap<String, Object> source;
    try {
      source = ArtifactSourceParser.yaml(yaml);
    } catch (IOException e) {
      throw new InvalidValueConstraintException("The YAML rendering can not be parsed: " + e.getMessage(), null, null);
    }
    return guard(() -> new YamlValueConstraintReader(false).readValueConstraintArtifact(source));
  }

  @FunctionalInterface
  private interface Reading {
    ValueConstraintArtifact read();
  }

  private static ValueConstraintArtifact guard(Reading reading) throws InvalidValueConstraintException {
    try {
      return reading.read();
    } catch (ArtifactParseException e) {
      String reason = e instanceof ValueConstraintDiagnostic diagnostic ? diagnostic.failure().code() : null;
      String path = e instanceof ValueConstraintDiagnostic diagnostic ? diagnostic.path() : pointer(e);
      throw new InvalidValueConstraintException(e.getParseErrorMessage(), reason, path);
    } catch (RuntimeException e) {
      String reason = e instanceof ValueConstraintDiagnostic diagnostic ? diagnostic.failure().code() : null;
      String path = e instanceof ValueConstraintDiagnostic diagnostic ? diagnostic.path() : null;
      throw new InvalidValueConstraintException(String.valueOf(e.getMessage()), reason, path);
    }
  }

  private static String pointer(ArtifactParseException e) {
    String container = e.getPath() == null ? "/" : e.getPath();
    String key = e.getFieldKey();
    if (key == null || key.isEmpty()) {
      return container;
    }
    return (container.endsWith("/") ? container : container + "/") + key.replace("~", "~0").replace("/", "~1");
  }
}
