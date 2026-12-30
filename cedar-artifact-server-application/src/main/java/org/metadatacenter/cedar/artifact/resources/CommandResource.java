package org.metadatacenter.cedar.artifact.resources;

import org.metadatacenter.error.CedarErrorReasonKey;
import com.codahale.metrics.annotation.Timed;
import io.swagger.v3.oas.annotations.Operation;
import io.swagger.v3.oas.annotations.Parameter;
import io.swagger.v3.oas.annotations.media.Content;
import io.swagger.v3.oas.annotations.media.Schema;
import io.swagger.v3.oas.annotations.parameters.RequestBody;
import io.swagger.v3.oas.annotations.responses.ApiResponse;
import io.swagger.v3.oas.annotations.responses.ApiResponses;
import io.swagger.v3.oas.annotations.tags.Tag;
import io.swagger.v3.oas.annotations.security.SecurityRequirement;
import io.swagger.v3.oas.annotations.security.SecurityRequirementEntry;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import org.jspecify.annotations.Nullable;
import org.metadatacenter.artifacts.model.reader.ArtifactParseException;
import org.metadatacenter.artifacts.model.reader.ArtifactSourceParser;
import org.metadatacenter.artifacts.model.reader.JsonValueConstraintReader;
import org.metadatacenter.artifacts.model.renderer.JsonValueConstraintRenderer;
import org.metadatacenter.artifacts.model.tools.YamlSerializer;
import org.metadatacenter.artifacts.model.valueconstraint.ValueConstraintArtifact;
import org.metadatacenter.artifacts.model.valueconstraint.ValueConstraintDiagnostic;
import org.metadatacenter.error.CedarErrorKey;
import org.metadatacenter.error.CedarErrorPack;
import org.metadatacenter.exception.CedarBadRequestException;
import org.metadatacenter.util.artifact.ArtifactDocument;
import org.metadatacenter.util.artifact.SchemaArtifactDocument;
import org.metadatacenter.util.http.CedarError;
import org.metadatacenter.config.CedarConfig;
import org.metadatacenter.exception.CedarException;
import org.metadatacenter.exception.CedarProcessingException;
import org.metadatacenter.constant.HttpConstants;
import org.metadatacenter.constant.LinkedData;
import org.metadatacenter.model.CedarResourceType;
import org.metadatacenter.util.artifact.ArtifactYamlTranscoder;
import org.metadatacenter.model.request.ResourceType;
import org.metadatacenter.model.request.ResourceTypeDetector;
import org.metadatacenter.model.validation.CedarValidator;
import org.metadatacenter.model.validation.ValidationFinding;
import org.metadatacenter.model.validation.report.CedarValidationReport;
import org.metadatacenter.model.validation.report.ErrorItem;
import org.metadatacenter.model.validation.report.ValidationReport;
import org.metadatacenter.rest.context.CedarRequestContext;
import org.metadatacenter.rest.exception.CedarAssertionException;
import org.metadatacenter.server.service.TemplateService;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import jakarta.ws.rs.Consumes;
import jakarta.ws.rs.POST;
import jakarta.ws.rs.Path;
import jakarta.ws.rs.Produces;
import jakarta.ws.rs.PathParam;
import jakarta.ws.rs.core.MediaType;
import jakarta.ws.rs.core.Response;
import java.io.IOException;
import java.util.List;
import java.util.function.Function;

import static com.google.common.base.Preconditions.checkNotNull;
import static org.metadatacenter.constant.CedarQueryParameters.QP_RESOURCE_TYPE;
import static org.metadatacenter.rest.assertion.GenericAssertions.LoggedIn;

@Path("/artifact-validations")
@Produces(MediaType.APPLICATION_JSON)
@Tag(name = "Command")
@SecurityRequirement(name = "", combine = {
    @SecurityRequirementEntry(name = "api_key"), @SecurityRequirementEntry(name = "artifact_service")})
public class CommandResource extends AbstractArtifactServerResource {

  private static final Logger log = LoggerFactory.getLogger(CommandResource.class);

  private final TemplateService<String, JsonNode> templateService;

  public CommandResource(CedarConfig cedarConfig, TemplateService<String, JsonNode> templateService) {
    super(cedarConfig);
    this.templateService = checkNotNull(templateService);
  }

  /**
   * Validates a standalone value constraint given in canonical JSON without storing it.
   *
   * <p>The public resource server handles caller authorization and YAML transcoding before forwarding
   * normalized JSON here. This internal route accepts canonical JSON only, runs the real
   * {@link CedarValidator#validateValueConstraint} and {@link JsonValueConstraintReader} checks plus
   * JSON/YAML renderability, and performs no persistence, repository lookup or terminology call.
   */
  @POST
  @Timed
  @Path("/" + CedarResourceType.Types.VALUE_CONSTRAINT)
  @Consumes(MediaType.APPLICATION_JSON)
  @Operation(summary = "Validate a value constraint",
      description = "Validate a standalone value constraint in canonical JSON against the CEDAR model "
          + "without storing it. YAML transcoding and caller authorization belong to the public resource "
          + "server; this internal route accepts canonical JSON only. Validation checks structural and "
          + "model-level validity (meta-schema, semantic rule checks, model reader and JSON/YAML "
          + "renderability) without persistence, repository lookup or terminology verification. "
          + "The report is returned with 200 whether or not the value constraint is valid: an invalid "
          + "artifact is an answer, not a failed request. While the deployment disables composition, a definition "
          + "stating an intersection, a reference to another value constraint or an exclusion is refused with 403 "
          + "(compositionDisabled), as its write would be.")
  @RequestBody(required = true, description = "The canonical JSON value constraint to validate.",
      content = @Content(mediaType = MediaType.APPLICATION_JSON,
          schema = @Schema(implementation = org.metadatacenter.util.artifact.ValueConstraintDocument.class)))
  @ApiResponses({
      @ApiResponse(responseCode = "200", description = "The validation report",
          content = @Content(schema = @Schema(implementation = CedarValidationReport.class))),
      @ApiResponse(responseCode = "400", content = @Content(schema = @Schema(implementation = CedarError.class)),
          description = "The body is empty or is not a single JSON object"),
      @ApiResponse(responseCode = "401", content = @Content(schema = @Schema(implementation = CedarError.class)),
          description = "Unauthorized"),
      @ApiResponse(responseCode = "403", content = @Content(schema = @Schema(implementation = CedarError.class)),
          description = "The deployment disables composition and the definition states a composite rule "
              + "(compositionDisabled)"),
      @ApiResponse(responseCode = "415", content = @Content(schema = @Schema(implementation = CedarError.class)),
          description = "Unsupported media type"),
      @ApiResponse(responseCode = "500", content = @Content(schema = @Schema(implementation = CedarError.class)),
          description = "The validation could not be run")
  })
  public Response validateValueConstraint(@Nullable String requestBody) throws CedarException {
    CedarRequestContext c = buildRequestContext();
    c.must(c.user()).be(LoggedIn);

    ObjectNode document = parseValueConstraintBody(requestBody);
    // A definition the write would refuse for its composite rules is not reported as saveable.
    Response compositionRefusal = org.metadatacenter.util.artifact.ValueConstraintComposition.refusal(
        cedarConfig.getValueConstraintFeatures() == null || cedarConfig.getValueConstraintFeatures().isComposition(),
        document, CedarErrorKey.CONTENT_NOT_VALID);
    if (compositionRefusal != null) {
      return compositionRefusal;
    }
    ValidationReport validationReport = validateValueConstraintDocument(document);
    return Response.ok().entity(validationReport).build();
  }

  /** A form the server serves a value constraint in, and how the model is written in it. */
  record ValueConstraintRendering(String format, Function<ValueConstraintArtifact, @Nullable Object> render) {
  }

  static final List<ValueConstraintRendering> VALUE_CONSTRAINT_RENDERINGS = List.of(
      new ValueConstraintRendering("JSON",
          model -> new JsonValueConstraintRenderer().renderValueConstraintArtifact(model)),
      new ValueConstraintRendering("YAML", model -> YamlSerializer.getYAML(model, false, true)));

  static ObjectNode parseValueConstraintBody(@Nullable String requestBody) throws CedarBadRequestException {
    if (requestBody == null || requestBody.isBlank()) {
      throw new CedarBadRequestException(new CedarErrorPack()
          .errorKey(CedarErrorKey.INVALID_INPUT)
          .errorReasonKey(CedarErrorReasonKey.EMPTY_BODY)
          .message("The request body is empty"));
    }
    try {
      return ArtifactSourceParser.json(requestBody);
    } catch (IOException e) {
      throw new CedarBadRequestException(new CedarErrorPack()
          .errorKey(CedarErrorKey.MALFORMED_JSON_REQUEST_BODY)
          .errorReasonKey(CedarErrorReasonKey.MALFORMED_JSON)
          .message("The request body is not a single JSON object"));
    }
  }

  static ValidationReport validateValueConstraintDocument(ObjectNode document) throws CedarException {
    return validateValueConstraintDocument(document, VALUE_CONSTRAINT_RENDERINGS);
  }

  static ValidationReport validateValueConstraintDocument(ObjectNode document,
                                                          List<ValueConstraintRendering> renderings)
      throws CedarException {
    ValidationReport report;
    try {
      report = new CedarValidator().validateValueConstraint(document.deepCopy());
    } catch (IOException e) {
      throw new CedarProcessingException(e);
    }
    return withValueConstraintModelVerdict(report, document, renderings);
  }

  static ValidationReport withValueConstraintModelVerdict(ValidationReport report, ObjectNode document,
                                                          List<ValueConstraintRendering> renderings) {
    if (!report.canSave()) {
      return report;
    }
    ValueConstraintArtifact model;
    try {
      model = new JsonValueConstraintReader().readValueConstraintArtifact(document.deepCopy());
    } catch (ArtifactParseException e) {
      String code = e instanceof ValueConstraintDiagnostic diagnostic ? diagnostic.failure().code() : "valueShape";
      String path = normalizePath(e instanceof ValueConstraintDiagnostic diagnostic ? diagnostic.path() : pointer(e));
      String message = nonBlankMessage(e.getParseErrorMessage(), "Invalid value constraint");
      return withStructuralFinding(report, code, path, message);
    } catch (RuntimeException e) {
      String code = e instanceof ValueConstraintDiagnostic diagnostic ? diagnostic.failure().code() : "valueShape";
      String path = normalizePath(e instanceof ValueConstraintDiagnostic diagnostic ? diagnostic.path() : "/");
      String message = nonBlankMessage(e.getMessage(), "Invalid value constraint");
      return withStructuralFinding(report, code, path, message);
    }
    for (ValueConstraintRendering rendering : renderings) {
      try {
        if (rendering.render().apply(model) == null) {
          return withStructuralFinding(report, "valueShape", "/",
              "The value constraint can not be rendered as " + rendering.format() + ": renderer returned null");
        }
      } catch (RuntimeException e) {
        return withStructuralFinding(report, "valueShape", "/",
            "The value constraint can not be rendered as " + rendering.format() + ": "
                + nonBlankMessage(e.getMessage(), "rendering failed"));
      }
    }
    return report;
  }

  private static ValidationReport withStructuralFinding(ValidationReport report, String code, String path,
                                                        String message) {
    ValidationFinding finding = new ValidationFinding(code, ValidationFinding.Category.STRUCTURAL, path, message);
    ErrorItem error = new ErrorItem(message, path);
    if (report instanceof CedarValidationReport cedarReport) {
      cedarReport.addFinding(finding, error);
      return cedarReport;
    }
    CedarValidationReport combined = CedarValidationReport.newEmptyReport();
    report.getWarnings().forEach(combined::addWarning);
    report.getErrors().forEach(combined::addError);
    combined.addFinding(finding, error);
    return combined;
  }

  private static String pointer(ArtifactParseException e) {
    String container = e.getPath() == null ? "/" : e.getPath();
    String key = e.getFieldKey();
    if (key == null || key.isEmpty()) {
      return container;
    }
    return (container.endsWith("/") ? container : container + "/") + key.replace("~", "~0").replace("/", "~1");
  }

  private static String normalizePath(@Nullable String path) {
    return path == null || path.isEmpty() ? "/" : path;
  }

  private static String nonBlankMessage(@Nullable String message, String fallback) {
    return message == null || message.isBlank() ? fallback : message;
  }

  /**
   * Validates an artifact given in the request body, in either serialization CEDAR speaks.
   *
   * <p>YAML is transcoded by the same path create and update use, so a client that authors in YAML can
   * ask whether its work is valid before sending it. This route was JSON only, and a YAML body reached
   * Jackson and failed to deserialize — a 500 for what is a client's business, and the one
   * write-adjacent route that did not negotiate what the write routes accept.
   *
   * <p>An instance may also be validated against a template supplied alongside it, as
   * {@code {"schema": …, "instance": …}}. That composite is a JSON convenience rather than an artifact,
   * so it has no YAML form: a YAML body is read as the artifact itself.
   */
  @POST
  @Timed
  @Path("/{resource_type}")
  @Consumes({MediaType.APPLICATION_JSON, HttpConstants.CONTENT_TYPE_APPLICATION_YAML, "application/yaml"})
  @Operation(summary = "Validate an artifact",
      description = "Validate an artifact against the CEDAR model without storing it. The body may be "
          + "JSON or YAML, selected by the Content-Type header, so a client that authors in YAML can "
          + "ask whether its work is valid before sending it. An instance may instead be validated "
          + "against a template supplied alongside it, as `{\"schema\": …, \"instance\": …}`; that "
          + "composite is a JSON convenience rather than an artifact, so it has no YAML form and a "
          + "YAML body is read as the artifact itself. A JSON-LD instance keeps its ordinary fields named "
          + "instance or schema; those keys are wrapper keys only on the surrounding composite object. "
          + "The report is returned with 200 whether or not "
          + "the artifact is valid: an invalid artifact is an answer, not a failed request.")
  @RequestBody(required = true, description = "The artifact to validate, or an instance and the "
      + "template to validate it against.",
      content = {
          @Content(mediaType = MediaType.APPLICATION_JSON,
              schema = @Schema(ref = "#/components/schemas/ValidationTarget")),
          @Content(mediaType = HttpConstants.CONTENT_TYPE_APPLICATION_YAML,
              schema = @Schema(implementation = ArtifactDocument.class)),
          @Content(mediaType = "application/yaml",
              schema = @Schema(implementation = ArtifactDocument.class))
      })
  @ApiResponses({
      @ApiResponse(responseCode = "200", description = "The validation report",
          content = @Content(schema = @Schema(implementation = CedarValidationReport.class))),
      @ApiResponse(responseCode = "400", content = @Content(schema = @Schema(implementation = CedarError.class)), description = "The body could not be read as the named artifact type"),
      @ApiResponse(responseCode = "401", content = @Content(schema = @Schema(implementation = CedarError.class)), description = "Unauthorized"),
      @ApiResponse(responseCode = "415", content = @Content(schema = @Schema(implementation = CedarError.class)), description = "Unsupported media type"),
      @ApiResponse(responseCode = "500", content = @Content(schema = @Schema(implementation = CedarError.class)), description = "The validation could not be run")
  })
  public Response validateResource(
      @Parameter(description = "Artifact type to validate against: `template`, `element`, `field`, "
          + "or `instance`.", required = true,
          schema = @Schema(type = "string", allowableValues = {"template", "element", "field", "instance"}))
      @PathParam(QP_RESOURCE_TYPE) String type,
      String requestBody) throws CedarException {
    CedarRequestContext c = buildRequestContext();
    c.must(c.user()).be(LoggedIn);

    ResourceType resourceType = ResourceTypeDetector.detectType(type == null ? "" : type);
    CedarResourceType kind = CedarResourceType.forValue(resourceType.getValue());
    if (kind == null) {
      throw new IllegalStateException("The type " + resourceType + " has no resource type");
    }
    // A YAML instance is completed against its template, as a write of it is, so that this reports
    // what the write would decide rather than every field the YAML could not express. Likewise, a
    // minimal YAML template or element omits child property IRIs that a write mints before validating.
    ArtifactYamlTranscoder.TemplateResolver templates =
        kind == CedarResourceType.INSTANCE ? templateService::findTemplate : null;
    JsonNode resourceNode = artifactRequestBody(requestBody, kind, templates).requireJson();
    if (ArtifactYamlTranscoder.isYaml(httpHeaders.getMediaType())
        && (kind == CedarResourceType.TEMPLATE || kind == CedarResourceType.ELEMENT)
        && resourceNode.path(LinkedData.ID).isNull()) {
      linkedDataUtil.addChildPropertyIris(resourceNode, kind);
    }
    ValidationReport validationReport = validateResource(resourceNode, resourceType);
    return Response.ok().entity(validationReport).build();
  }

  private ValidationReport validateResource(JsonNode resource, ResourceType type) throws CedarException {
    // A switch expression over the enum, with no default: a type this cannot validate is a compile
    // error, not a runtime 500 with an error key and no status.
    return switch (type) {
      case TEMPLATE -> validateTemplate(resource);
      case ELEMENT -> validateTemplateElement(resource);
      case FIELD -> validateTemplateField(resource);
      case INSTANCE -> validateTemplateInstance(resource);
    };
  }

  private ValidationReport validateTemplateInstance(JsonNode payload) throws CedarException {
    try {
      boolean composite = isCompositeRequest(payload);
      JsonNode instanceObject = composite ? payload.path("instance") : payload;
      if (!instanceObject.isObject()) {
        throw new CedarAssertionException("The instance to validate must be a JSON object.");
      }
      if (composite && payload.hasNonNull("schema")) {
        if (!payload.path("schema").isObject()) {
          throw new CedarAssertionException("The composite request's schema must be a template JSON object.");
        }
        return validateUsingUserSpecifiedSchema(payload, instanceObject);
      }
      return validateUsingInstanceSpecifiedSchema(instanceObject);
    } catch (IOException e) {
      throw new CedarProcessingException(e);
    }
  }

  private static boolean isCompositeRequest(JsonNode payload) {
    // A raw instance identifies itself with its JSON-LD context or template reference, even when
    // one is malformed or missing. Its ordinary child values must never select a different document.
    return payload.isObject() && !payload.has("@context") && !payload.has("schema:isBasedOn")
        && (payload.has("instance") || payload.has("schema"));
  }

  private ValidationReport validateUsingUserSpecifiedSchema(JsonNode payload, JsonNode instanceObject) throws CedarException {
    JsonNode instanceSchema = payload.get("schema");
    ValidationReport schemaValidationReport = validateTemplate(instanceSchema); // validate the input schema
    if (schemaValidationReport.getValidationStatus().equals("false")) {
      return schemaValidationReport; // return schema validation report instead
    }
    return validateTemplateInstance(instanceObject, instanceSchema);
  }

  private ValidationReport validateUsingInstanceSpecifiedSchema(JsonNode instanceObject) throws IOException, CedarException {
    JsonNode instanceSchema = getSchemaSource(templateService, instanceObject);
    return validateTemplateInstance(instanceObject, instanceSchema);
  }

}
