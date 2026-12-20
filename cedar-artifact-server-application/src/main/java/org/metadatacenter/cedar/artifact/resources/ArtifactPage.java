package org.metadatacenter.cedar.artifact.resources;

import com.fasterxml.jackson.databind.JsonNode;
import io.swagger.v3.oas.annotations.media.ArraySchema;
import io.swagger.v3.oas.annotations.media.Schema;
import org.metadatacenter.util.artifact.InstanceArtifactDocument;
import org.metadatacenter.util.artifact.SchemaArtifactDocument;
import org.metadatacenter.util.http.PagedListResponse;

import java.util.List;
import org.jspecify.annotations.Nullable;

/**
 * A page of one artifact type's stored documents, in CEDAR's body paging envelope.
 *
 * <p>The listing answered a bare array with the count and links in headers. Nothing outside this
 * server read it, so it moved to the envelope every other CEDAR listing answers rather than being
 * introduced beside the old form.
 */
public class ArtifactPage extends PagedListResponse {

  private final List<JsonNode> artifacts;

  public ArtifactPage(List<JsonNode> artifacts, String requestUrl, long totalCount, int limit, int offset) {
    this.artifacts = artifacts;
    page(requestUrl, totalCount, limit, offset, false);
  }

  public List<JsonNode> getArtifacts() {
    return artifacts;
  }

  /** A page of templates, elements or fields, for the API description. */
  @Schema(name = "SchemaArtifactPage")
  static final class OfSchemaArtifacts extends ArtifactPage {
    // Never set: the field only describes the page to the API description.
    @ArraySchema(schema = @Schema(implementation = SchemaArtifactDocument.class))
    private @Nullable List<JsonNode> artifacts;

    private OfSchemaArtifacts() {
      super(List.of(), "", 0, 1, 0);
    }
  }

  /** A page of standalone value constraints, for the API description. */
  @Schema(name = "ValueConstraintPage")
  static final class OfValueConstraints extends ArtifactPage {
    // Never set: the field only describes the page to the API description.
    @ArraySchema(schema = @Schema(implementation = org.metadatacenter.util.artifact.ValueConstraintDocument.class))
    private @Nullable List<JsonNode> artifacts;

    private OfValueConstraints() {
      super(List.of(), "", 0, 1, 0);
    }
  }

  /** A page of template instances, for the API description. */
  @Schema(name = "InstanceArtifactPage")
  static final class OfInstances extends ArtifactPage {
    // Never set: the field only describes the page to the API description.
    @ArraySchema(schema = @Schema(implementation = InstanceArtifactDocument.class))
    private @Nullable List<JsonNode> artifacts;

    private OfInstances() {
      super(List.of(), "", 0, 1, 0);
    }
  }
}
