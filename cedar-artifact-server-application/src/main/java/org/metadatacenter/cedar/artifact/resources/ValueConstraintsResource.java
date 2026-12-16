package org.metadatacenter.cedar.artifact.resources;

import com.codahale.metrics.annotation.Timed;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import io.swagger.v3.oas.annotations.Operation;
import io.swagger.v3.oas.annotations.Parameter;
import io.swagger.v3.oas.annotations.enums.ParameterIn;
import io.swagger.v3.oas.annotations.headers.Header;
import io.swagger.v3.oas.annotations.media.Content;
import io.swagger.v3.oas.annotations.media.Schema;
import io.swagger.v3.oas.annotations.parameters.RequestBody;
import io.swagger.v3.oas.annotations.responses.ApiResponse;
import io.swagger.v3.oas.annotations.responses.ApiResponses;
import io.swagger.v3.oas.annotations.security.SecurityRequirement;
import io.swagger.v3.oas.annotations.security.SecurityRequirementEntry;
import io.swagger.v3.oas.annotations.tags.Tag;
import jakarta.ws.rs.Consumes;
import jakarta.ws.rs.DELETE;
import jakarta.ws.rs.GET;
import jakarta.ws.rs.POST;
import jakarta.ws.rs.PUT;
import jakarta.ws.rs.Path;
import jakarta.ws.rs.PathParam;
import jakarta.ws.rs.Produces;
import jakarta.ws.rs.QueryParam;
import jakarta.ws.rs.core.HttpHeaders;
import jakarta.ws.rs.core.MediaType;
import jakarta.ws.rs.core.Response;
import org.jspecify.annotations.Nullable;
import org.metadatacenter.artifacts.model.valueconstraint.ValueConstraintArtifact;
import org.metadatacenter.config.ArtifactRESTAPISummary;
import org.metadatacenter.config.CedarConfig;
import org.metadatacenter.constant.CustomHttpConstants;
import org.metadatacenter.constant.HttpConstants;
import org.metadatacenter.constant.LinkedData;
import org.metadatacenter.error.CedarErrorKey;
import org.metadatacenter.error.CedarErrorReasonKey;
import org.metadatacenter.exception.ArtifactServerResourceNotFoundException;
import org.metadatacenter.exception.CedarException;
import org.metadatacenter.exception.CedarProcessingException;
import org.metadatacenter.model.CedarResourceType;
import org.metadatacenter.model.request.OutputFormatType;
import org.metadatacenter.model.validation.CedarValidator;
import org.metadatacenter.model.validation.report.CedarValidationReport;
import org.metadatacenter.model.validation.report.ValidationReport;
import org.metadatacenter.rest.context.CedarRequestContext;
import org.metadatacenter.server.RevisionPrecondition;
import org.metadatacenter.server.dao.ArtifactRevisionConflictException;
import org.metadatacenter.server.dao.ArtifactWithRevision;
import org.metadatacenter.server.dao.PublishedArtifactImmutableException;
import org.metadatacenter.server.model.provenance.ProvenanceInfo;
import org.metadatacenter.server.security.model.auth.CedarPermission;
import org.metadatacenter.server.service.FieldNameInEx;
import org.metadatacenter.server.service.ValueConstraintService;
import org.metadatacenter.util.artifact.ArtifactYamlTranscoder;
import org.metadatacenter.util.artifact.SchemaArtifactDocument;
import org.metadatacenter.util.http.CedarError;
import org.metadatacenter.util.http.CedarResponse;
import org.metadatacenter.util.http.CedarUrlUtil;
import org.metadatacenter.util.http.RevisionPreconditionParser;
import org.metadatacenter.util.mongo.MongoUtils;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.io.IOException;
import java.net.URI;
import java.util.List;
import java.util.Optional;

import static org.metadatacenter.constant.CedarPathParameters.PP_ID;
import static org.metadatacenter.constant.CedarQueryParameters.QP_COMPACT;
import static org.metadatacenter.constant.CedarQueryParameters.QP_FIELD_NAMES;
import static org.metadatacenter.constant.CedarQueryParameters.QP_LIMIT;
import static org.metadatacenter.constant.CedarQueryParameters.QP_OFFSET;
import static org.metadatacenter.constant.CedarQueryParameters.QP_SUMMARY;
import static org.metadatacenter.constant.CedarQueryParameters.QP_VERBATIM;
import static org.metadatacenter.constant.CedarQueryParameters.QP_VERSION;
import static org.metadatacenter.rest.assertion.GenericAssertions.LoggedIn;
import static org.metadatacenter.rest.assertion.GenericAssertions.ValidUrl;

/**
 * Internal persistence of standalone value constraints, in their own collection and on their own typed route.
 *
 * <p>Reads follow the field resource: a revision by identifier, as JSON or as full or compact YAML, and a paged
 * listing. A read can also name an exact version, which answers only the published revision with that identity
 * and version and never a draft, a sibling or the latest. Every read carries the representation's ETag and
 * answers 304 when If-None-Match names it.
 *
 * <p>A draft can be created with POST and replaced with PUT when the deployment enables definition writes, which
 * it does not by default. A write reads the body with the artifact library's value-constraint reader and stores
 * the library's rendering of that model, and only once the validator accepts the rendering and it reads back to
 * itself from JSON and from YAML. A create is always a new draft at {@code 0.0.1}. A replacement restates the
 * stored version, status and predecessor links, and a published revision can not be replaced.
 *
 * <p>Deletion and lifecycle changes are refused whatever the switch says, for the reasons
 * {@link ValueConstraintWriteGate} gives. Every route needs the internal service key, which the service filter
 * checks first, and the caller's value-constraint permission, which is checked before the switch.
 */
@Path("/value-constraints")
@Produces(MediaType.APPLICATION_JSON)
@Tag(name = "Value constraints")
@SecurityRequirement(name = "", combine = {
    @SecurityRequirementEntry(name = "api_key"), @SecurityRequirementEntry(name = "artifact_service")})
public class ValueConstraintsResource extends AbstractArtifactCrudResource {

  private static final Logger logger = LoggerFactory.getLogger(ValueConstraintsResource.class);

  /** The summary a listing returns when the configuration names none, which is the packaged summary. */
  private static final List<String> DEFAULT_SUMMARY_FIELDS = List.of("@id", "schema:name", "schema:description");

  static final String NEW_DRAFT_VERSION = "0.0.1";
  static final String DRAFT_STATUS = "bibo:draft";
  static final String PUBLISHED_STATUS = "bibo:published";
  private static final String PAV_VERSION = "pav:version";
  private static final String BIBO_STATUS = "bibo:status";
  private static final String PAV_PREVIOUS_VERSION = "pav:previousVersion";
  private static final String PAV_DERIVED_FROM = "pav:derivedFrom";

  /** The lifecycle a replacement must restate exactly as stored. */
  private static final List<String> LIFECYCLE_KEYS =
      List.of(PAV_VERSION, BIBO_STATUS, PAV_PREVIOUS_VERSION, PAV_DERIVED_FROM);

  private static final String YAML = HttpConstants.CONTENT_TYPE_APPLICATION_YAML;
  private static final String YAML_ALIAS = "application/yaml";

  private static final String WRITE_DOCS = " The write is refused with 405 unless the deployment enables definition "
      + "writes, which it does not by default. The body is read with the artifact library's value-constraint reader "
      + "and stored as the library renders it, once the validator accepts it.";

  private final ValueConstraintService<String, JsonNode> valueConstraintService;

  public ValueConstraintsResource(CedarConfig cedarConfig,
                                  ValueConstraintService<String, JsonNode> valueConstraintService) {
    super(cedarConfig, CedarResourceType.VALUE_CONSTRAINT, logger, "value constraint", "value constraints",
        summaryFields(cedarConfig), false);
    this.valueConstraintService = valueConstraintService;
  }

  private static List<String> summaryFields(CedarConfig cedarConfig) {
    ArtifactRESTAPISummary summary = cedarConfig.getArtifactRESTAPI().getSummaries().getValueConstraint();
    return summary == null || summary.getFields() == null ? DEFAULT_SUMMARY_FIELDS : summary.getFields();
  }

  // --------------------------------------------------------------------------------------------------- reads

  @GET
  @Timed
  @Path("/{id}")
  @Parameter(name = "format", in = ParameterIn.QUERY, description = ArtifactApiDocs.SCHEMA_READ_FORMAT,
      schema = @Schema(type = "string", allowableValues = {"jsonld", "json", "yaml"}))
  @Parameter(name = "If-None-Match", in = ParameterIn.HEADER,
      description = "ETags the client holds. A match with the representation's current ETag answers 304.",
      schema = @Schema(type = "string"))
  @Produces({MediaType.APPLICATION_JSON, YAML, YAML_ALIAS})
  @Operation(summary = "Get a value constraint",
      description = "Get a value constraint revision by identifier. " + ArtifactApiDocs.READ_FORMAT + " With "
          + "version, answer only the published revision with exactly that identifier and version, as JSON. A "
          + "draft, another version and an unknown identifier all answer 404.")
  @ApiResponses({
      @ApiResponse(responseCode = "200", description = "The stored value constraint",
          content = {
              @Content(mediaType = MediaType.APPLICATION_JSON,
                  schema = @Schema(implementation = SchemaArtifactDocument.class)),
              @Content(mediaType = YAML, schema = @Schema(implementation = SchemaArtifactDocument.class)),
              @Content(mediaType = YAML_ALIAS, schema = @Schema(implementation = SchemaArtifactDocument.class))
          },
          headers = {
              @Header(name = "ETag", description = ArtifactApiDocs.ETAG, schema = @Schema(type = "string")),
              @Header(name = "Vary", description = "Accept, since the representation is negotiated.",
                  schema = @Schema(type = "string"))
          }),
      @ApiResponse(responseCode = "304", description = "The representation the client holds is current",
          headers = @Header(name = "ETag", description = ArtifactApiDocs.ETAG, schema = @Schema(type = "string"))),
      @ApiResponse(responseCode = "400", content = @Content(schema = @Schema(implementation = CedarError.class)), description = "The identifier is not a valid URL"),
      @ApiResponse(responseCode = "401", content = @Content(schema = @Schema(implementation = CedarError.class)), description = "Unauthorized"),
      @ApiResponse(responseCode = "403", content = @Content(schema = @Schema(implementation = CedarError.class)), description = "Forbidden"),
      @ApiResponse(responseCode = "404", content = @Content(schema = @Schema(implementation = CedarError.class)), description = "No such value constraint, or no published revision with that version"),
      @ApiResponse(responseCode = "406", content = @Content(schema = @Schema(implementation = CedarError.class)), description = ArtifactApiDocs.NOT_ACCEPTABLE),
      @ApiResponse(responseCode = "500", content = @Content(schema = @Schema(implementation = CedarError.class)), description = "Internal server error")
  })
  public Response findValueConstraint(
      @Parameter(description = "Artifact UUID on this typed route, or a percent-encoded full IRI.", required = true,
          schema = @Schema(type = "string", pattern = ArtifactApiDocs.ID_PATTERN))
      @PathParam(PP_ID) String id,
      @Parameter(description = "The exact published version to read, such as 1.2.2.")
      @QueryParam(QP_VERSION) @Nullable String versionParam,
      @Parameter(description = ArtifactApiDocs.COMPACT_ON_READ)
      @QueryParam(QP_COMPACT) Optional<Boolean> compactParam) throws CedarException {
    // A plain String, not an Optional: Jersey turns an empty value into an empty Optional, which would answer
    // "?version=" with the latest revision. Any version parameter, even an empty one, asks for an exact revision.
    if (versionParam != null) {
      return findPublishedValueConstraint(id, versionParam);
    }
    return findValueConstraintRevision(id, compactParam.orElse(false));
  }

  /** The latest revision of an identifier, in the representation the request negotiates. */
  private Response findValueConstraintRevision(String id, boolean compact) throws CedarException {
    CedarRequestContext c = buildRequestContext();
    c.must(c.user()).be(LoggedIn);
    c.must(c.user()).have(CedarPermission.VALUE_CONSTRAINT_READ);
    id = linkedDataUtil.resolveResourceId(CedarResourceType.VALUE_CONSTRAINT, id);
    c.must(id).be(ValidUrl);

    ArtifactWithRevision<JsonNode> snapshot;
    try {
      snapshot = valueConstraintService.findValueConstraintWithRevision(id);
    } catch (IOException e) {
      return unreadable(id, e);
    }
    if (snapshot == null) {
      return notFound(id);
    }
    JsonNode artifact = snapshot.content();
    MongoUtils.removeIdField(artifact);
    long revision = snapshot.revision();

    if ("json".equals(uriInfo.getQueryParameters().getFirst("format"))) {
      String etag = etag(revision, OutputFormatType.JSON);
      return notModified(etag).orElseGet(() -> Response.ok(
              new org.metadatacenter.model.trimmer.JsonLdDocument(artifact).asJson(), MediaType.APPLICATION_JSON)
          .header(HttpHeaders.ETAG, etag)
          .build());
    }
    Optional<MediaType> responseType = negotiatedArtifactResponseType();
    if (responseType.isPresent() && ArtifactYamlTranscoder.isYaml(responseType.get())) {
      try {
        String yaml = ValueConstraintCodec.jsonToYaml(artifact, compact);
        String etag = etag(revision, responseType.get(), compact);
        return notModified(etag).orElseGet(() -> Response.ok(yaml, responseType.get())
            .header(HttpHeaders.ETAG, etag)
            .header(HttpHeaders.VARY, HttpHeaders.ACCEPT)
            .build());
      } catch (ValueConstraintCodec.InvalidValueConstraintException | RuntimeException e) {
        logger.warn("The stored value constraint {} has no YAML form: {}", id, e.getMessage());
        if (!acceptsJson()) {
          return CedarResponse.notAcceptable()
              .id(id)
              .message("The value constraint has no YAML form, because the artifact library can not read the "
                  + "JSON it is stored as. It can still be read as JSON.")
              .parameter("allowed media types", MediaType.APPLICATION_JSON)
              .header(HttpHeaders.VARY, HttpHeaders.ACCEPT)
              .build();
        }
      }
    }
    String etag = etag(revision);
    return notModified(etag).orElseGet(() -> Response.ok(artifact, MediaType.APPLICATION_JSON_TYPE)
        .header(HttpHeaders.ETAG, etag)
        .header(HttpHeaders.VARY, HttpHeaders.ACCEPT)
        .build());
  }

  /**
   * The exact published revision. Every revision that is not it answers the same 404, so the answer does not
   * say whether the identifier exists as a draft or at another version.
   */
  private Response findPublishedValueConstraint(String id, String version) throws CedarException {
    CedarRequestContext c = buildRequestContext();
    c.must(c.user()).be(LoggedIn);
    c.must(c.user()).have(CedarPermission.VALUE_CONSTRAINT_READ);
    id = linkedDataUtil.resolveResourceId(CedarResourceType.VALUE_CONSTRAINT, id);
    c.must(id).be(ValidUrl);
    if (!acceptsJson()) {
      return CedarResponse.notAcceptable()
          .id(id)
          .message("An exact value constraint revision is served as JSON only")
          .parameter("allowed media types", MediaType.APPLICATION_JSON)
          .build();
    }
    ArtifactWithRevision<JsonNode> snapshot;
    try {
      snapshot = valueConstraintService.findPublishedValueConstraint(id, version);
    } catch (IOException e) {
      return unreadable(id, e);
    }
    if (snapshot == null) {
      return CedarResponse.notFound()
          .id(id)
          .errorKey(CedarErrorKey.VALUE_CONSTRAINT_NOT_FOUND)
          .message("No published value constraint revision has this identifier and version")
          .parameter("version", version)
          .build();
    }
    JsonNode artifact = snapshot.content();
    MongoUtils.removeIdField(artifact);
    String etag = etag(snapshot.revision());
    return notModified(etag).orElseGet(() -> Response.ok(artifact, MediaType.APPLICATION_JSON_TYPE)
        .header(HttpHeaders.ETAG, etag)
        .header(HttpHeaders.VARY, HttpHeaders.ACCEPT)
        .build());
  }

  /** 304 when If-None-Match names the current ETag, or any ETag with {@code *}; comparison is weak. */
  private Optional<Response> notModified(String currentEtag) {
    String ifNoneMatch = httpHeaders == null ? null : httpHeaders.getHeaderString(HttpHeaders.IF_NONE_MATCH);
    if (ifNoneMatch == null || ifNoneMatch.isBlank()) {
      return Optional.empty();
    }
    String current = opaqueTag(currentEtag);
    for (String candidate : ifNoneMatch.split(",")) {
      String tag = candidate.trim();
      if (tag.equals("*") || opaqueTag(tag).equals(current)) {
        return Optional.of(Response.notModified()
            .header(HttpHeaders.ETAG, currentEtag)
            .header(HttpHeaders.VARY, HttpHeaders.ACCEPT)
            .build());
      }
    }
    return Optional.empty();
  }

  private static String opaqueTag(String tag) {
    String trimmed = tag.trim();
    return trimmed.startsWith("W/") ? trimmed.substring(2) : trimmed;
  }

  @GET
  @Timed
  @Operation(summary = "List value constraints",
      description = "List value constraints, one page at a time. The body carries the page's artifacts beside the "
          + "size of the whole collection and links to the neighbouring pages. An offset past the end answers an "
          + "empty page.")
  @ApiResponses({
      @ApiResponse(responseCode = "200", description = "A page of value constraints",
          content = @Content(mediaType = MediaType.APPLICATION_JSON,
              schema = @Schema(implementation = ArtifactPage.OfSchemaArtifacts.class))),
      @ApiResponse(responseCode = "400", content = @Content(schema = @Schema(implementation = CedarError.class)), description = "The limit or offset is out of range, a field name can not be selected, or field_names is combined with summary=true"),
      @ApiResponse(responseCode = "401", content = @Content(schema = @Schema(implementation = CedarError.class)), description = "Unauthorized"),
      @ApiResponse(responseCode = "403", content = @Content(schema = @Schema(implementation = CedarError.class)), description = "Forbidden"),
      @ApiResponse(responseCode = "500", content = @Content(schema = @Schema(implementation = CedarError.class)), description = "Internal server error")
  })
  public Response findAllValueConstraints(
      @Parameter(description = ArtifactApiDocs.LIMIT, schema = @Schema(minimum = "1", maximum = "500", defaultValue = "100"))
      @QueryParam(QP_LIMIT) Optional<Integer> limitParam,
      @Parameter(description = ArtifactApiDocs.OFFSET, schema = @Schema(minimum = "0", defaultValue = "0"))
      @QueryParam(QP_OFFSET) Optional<Integer> offsetParam,
      @Parameter(description = ArtifactApiDocs.SUMMARY)
      @QueryParam(QP_SUMMARY) Optional<Boolean> summaryParam,
      @Parameter(description = ArtifactApiDocs.FIELD_NAMES)
      @QueryParam(QP_FIELD_NAMES) Optional<String> fieldNamesParam) throws CedarException {
    return findAllArtifacts(limitParam, offsetParam, summaryParam, fieldNamesParam,
        CedarPermission.VALUE_CONSTRAINT_READ, CedarErrorKey.VALUE_CONSTRAINTS_NOT_LISTED);
  }

  // -------------------------------------------------------------------------------------------------- writes

  @POST
  @Timed
  @Produces({MediaType.APPLICATION_JSON, YAML, YAML_ALIAS})
  @Consumes({MediaType.APPLICATION_JSON, YAML, YAML_ALIAS})
  @Operation(summary = "Create a value constraint draft",
      description = "Create a value constraint as a new draft at version 0.0.1. " + ArtifactApiDocs.BODY_FORMAT
          + " The server mints the identifier, so a JSON body states \"@id\": null and a YAML body states no id. A "
          + "body stating another version, the published status or a predecessor is refused." + WRITE_DOCS)
  @RequestBody(required = true, description = "The value constraint to store.",
      content = {
          @Content(mediaType = MediaType.APPLICATION_JSON,
              schema = @Schema(implementation = SchemaArtifactDocument.class)),
          @Content(mediaType = YAML, schema = @Schema(implementation = SchemaArtifactDocument.class)),
          @Content(mediaType = YAML_ALIAS, schema = @Schema(implementation = SchemaArtifactDocument.class))
      })
  @ApiResponses({
      @ApiResponse(responseCode = "201", description = "The stored value constraint",
          content = {
              @Content(mediaType = MediaType.APPLICATION_JSON,
                  schema = @Schema(implementation = SchemaArtifactDocument.class)),
              @Content(mediaType = YAML, schema = @Schema(implementation = SchemaArtifactDocument.class)),
              @Content(mediaType = YAML_ALIAS, schema = @Schema(implementation = SchemaArtifactDocument.class))
          },
          headers = {
              @Header(name = "Location", description = "URL of the created artifact.",
                  schema = @Schema(type = "string")),
              @Header(name = "ETag", description = ArtifactApiDocs.ETAG, schema = @Schema(type = "string")),
              @Header(name = "CEDAR-Validation-Status", description = ArtifactApiDocs.VALIDATION_STATUS,
                  schema = @Schema(type = "string"))
          }),
      @ApiResponse(responseCode = "400", content = @Content(schema = @Schema(implementation = CedarError.class)),
          description = "The body is empty or malformed, carries an identifier, states a lifecycle other than a new "
              + "draft, or failed validation"),
      @ApiResponse(responseCode = "401", content = @Content(schema = @Schema(implementation = CedarError.class)), description = "Unauthorized"),
      @ApiResponse(responseCode = "403", content = @Content(schema = @Schema(implementation = CedarError.class)), description = "Forbidden"),
      @ApiResponse(responseCode = "405", content = @Content(schema = @Schema(implementation = CedarError.class)), description = "Definition writes are disabled in this deployment"),
      @ApiResponse(responseCode = "415", content = @Content(schema = @Schema(implementation = CedarError.class)), description = "Unsupported media type"),
      @ApiResponse(responseCode = "500", content = @Content(schema = @Schema(implementation = CedarError.class)), description = "Internal server error")
  })
  public Response createValueConstraint(
      @Parameter(description = ArtifactApiDocs.COMPACT_ON_WRITE)
      @QueryParam(QP_COMPACT) Optional<Boolean> compactParam,
      String requestBody) throws CedarException {
    CedarRequestContext c = buildRequestContext();
    c.must(c.user()).be(LoggedIn);
    c.must(c.user()).have(CedarPermission.VALUE_CONSTRAINT_CREATE);
    Response refusal = refuseWhenWritesDisabled(CedarErrorKey.VALUE_CONSTRAINT_NOT_CREATED);
    if (refusal != null) {
      return refusal;
    }
    rejectCompactOnWriteOperations(compactParam);

    ObjectNode document;
    try {
      document = parseBody(requestBody);
    } catch (ValueConstraintCodec.InvalidValueConstraintException e) {
      return invalidDocument(CedarErrorKey.VALUE_CONSTRAINT_NOT_CREATED, null, e);
    }
    enforceMandatoryNullOrMissingId(document, CedarResourceType.VALUE_CONSTRAINT,
        CedarErrorKey.VALUE_CONSTRAINT_NOT_CREATED);
    refusal = refuseOtherThanNewDraft(document);
    if (refusal != null) {
      return refusal;
    }

    ProvenanceInfo pi = provenanceUtil.build(c.requireCedarUser());
    provenanceUtil.addProvenanceInfo(document, pi);
    String id = linkedDataUtil.buildNewLinkedDataId(CedarResourceType.VALUE_CONSTRAINT);
    document.put(LinkedData.ID, id);

    ObjectNode canonical;
    try {
      canonical = prepare(document, CedarErrorKey.VALUE_CONSTRAINT_NOT_CREATED, id);
    } catch (Refused e) {
      return e.response;
    }
    if (!id.equals(canonical.path(LinkedData.ID).asText()) || !isNewDraft(canonical)) {
      throw new IllegalStateException("The rendering of a new value constraint changed its identity or lifecycle");
    }

    ArtifactWithRevision<JsonNode> created;
    try {
      created = valueConstraintService.createValueConstraintWithRevision(canonical.deepCopy());
    } catch (ArtifactRevisionConflictException e) {
      return movedOnResponse(id, null);
    } catch (IllegalArgumentException e) {
      return storeRefusal(CedarErrorKey.VALUE_CONSTRAINT_NOT_CREATED, id, e);
    } catch (IOException e) {
      return CedarResponse.internalServerError()
          .errorKey(CedarErrorKey.VALUE_CONSTRAINT_NOT_CREATED)
          .message("The value constraint can not be created")
          .exception(e)
          .build();
    }
    JsonNode stored = created.content();
    MongoUtils.removeIdField(stored);
    URI location = CedarUrlUtil.getIdURI(uriInfo,
        linkedDataUtil.resourcePathId(CedarResourceType.VALUE_CONSTRAINT, id));
    return negotiateWriteResponse(CedarResponse.created(location)
        .header(HttpHeaders.ETAG, etag(created.revision()))
        .header(CustomHttpConstants.HEADER_CEDAR_VALIDATION_STATUS, CedarValidationReport.IS_VALID)
        .entity(stored)
        .build());
  }

  @PUT
  @Timed
  @Path("/{id}")
  @Produces({MediaType.APPLICATION_JSON, YAML, YAML_ALIAS})
  @Consumes({MediaType.APPLICATION_JSON, YAML, YAML_ALIAS})
  @Parameter(name = "If-Match", in = ParameterIn.HEADER, required = true,
      description = ArtifactApiDocs.IF_MATCH_REQUIRED, schema = @Schema(type = "string"))
  @Operation(summary = "Replace a value constraint draft",
      description = "Replace a stored value constraint draft. " + ArtifactApiDocs.BODY_FORMAT + " The replacement "
          + "is conditional, so the current ETag must be supplied in If-Match. The body restates the stored version, "
          + "status and predecessor links unchanged, since a replacement changes no lifecycle. A published revision "
          + "can not be replaced. A value constraint is created with POST, not at a supplied identifier." + WRITE_DOCS)
  @RequestBody(required = true, description = "The value constraint to store at that identifier.",
      content = {
          @Content(mediaType = MediaType.APPLICATION_JSON,
              schema = @Schema(implementation = SchemaArtifactDocument.class)),
          @Content(mediaType = YAML, schema = @Schema(implementation = SchemaArtifactDocument.class)),
          @Content(mediaType = YAML_ALIAS, schema = @Schema(implementation = SchemaArtifactDocument.class))
      })
  @ApiResponses({
      @ApiResponse(responseCode = "200", description = "The replaced value constraint",
          content = {
              @Content(mediaType = MediaType.APPLICATION_JSON,
                  schema = @Schema(implementation = SchemaArtifactDocument.class)),
              @Content(mediaType = YAML, schema = @Schema(implementation = SchemaArtifactDocument.class)),
              @Content(mediaType = YAML_ALIAS, schema = @Schema(implementation = SchemaArtifactDocument.class))
          },
          headers = {
              @Header(name = "ETag", description = ArtifactApiDocs.ETAG, schema = @Schema(type = "string")),
              @Header(name = "CEDAR-Validation-Status", description = ArtifactApiDocs.VALIDATION_STATUS,
                  schema = @Schema(type = "string"))
          }),
      @ApiResponse(responseCode = "400", content = @Content(schema = @Schema(implementation = CedarError.class)),
          description = "The body is empty or malformed, names another identifier or changes the lifecycle, the "
              + "stored revision is published, or the body failed validation"),
      @ApiResponse(responseCode = "401", content = @Content(schema = @Schema(implementation = CedarError.class)), description = "Unauthorized"),
      @ApiResponse(responseCode = "403", content = @Content(schema = @Schema(implementation = CedarError.class)), description = "Forbidden"),
      @ApiResponse(responseCode = "404", content = @Content(schema = @Schema(implementation = CedarError.class)), description = "No value constraint has this identifier"),
      @ApiResponse(responseCode = "405", content = @Content(schema = @Schema(implementation = CedarError.class)), description = "Definition writes are disabled in this deployment"),
      @ApiResponse(responseCode = "412", content = @Content(schema = @Schema(implementation = CedarError.class)), description = ArtifactApiDocs.PRECONDITION_FAILED),
      @ApiResponse(responseCode = "415", content = @Content(schema = @Schema(implementation = CedarError.class)), description = "Unsupported media type"),
      @ApiResponse(responseCode = "428", content = @Content(schema = @Schema(implementation = CedarError.class)), description = ArtifactApiDocs.PRECONDITION_REQUIRED),
      @ApiResponse(responseCode = "500", content = @Content(schema = @Schema(implementation = CedarError.class)), description = "Internal server error")
  })
  public Response updateValueConstraint(
      @Parameter(description = "Artifact UUID on this typed route, or a percent-encoded full IRI.", required = true,
          schema = @Schema(type = "string", pattern = ArtifactApiDocs.ID_PATTERN))
      @PathParam(PP_ID) String id,
      @Parameter(description = ArtifactApiDocs.COMPACT_ON_WRITE)
      @QueryParam(QP_COMPACT) Optional<Boolean> compactParam,
      @Parameter(description = "Not supported for value constraints, and refused with 400.")
      @QueryParam(QP_VERBATIM) Optional<Boolean> verbatimParam,
      String requestBody) throws CedarException {
    CedarRequestContext c = buildRequestContext();
    c.must(c.user()).be(LoggedIn);
    id = linkedDataUtil.resolveResourceId(CedarResourceType.VALUE_CONSTRAINT, id);
    c.must(id).be(ValidUrl);

    ArtifactWithRevision<JsonNode> snapshot;
    try {
      snapshot = valueConstraintService.findValueConstraintWithRevision(id);
    } catch (IOException e) {
      throw new CedarProcessingException(e);
    }
    if (snapshot == null) {
      // A PUT to an absent identifier would create: authorize and gate it as a create, then refuse it, because
      // only POST mints a value-constraint identifier and starts a series.
      c.must(c.user()).have(CedarPermission.VALUE_CONSTRAINT_CREATE);
      Response refusal = refuseWhenWritesDisabled(CedarErrorKey.VALUE_CONSTRAINT_NOT_CREATED);
      if (refusal != null) {
        return refusal;
      }
      return CedarResponse.notFound()
          .id(id)
          .errorKey(CedarErrorKey.VALUE_CONSTRAINT_NOT_FOUND)
          .message("No value constraint has this identifier. A value constraint is created with POST, which mints "
              + "its identifier, and PUT replaces an existing draft.")
          .build();
    }
    c.must(c.user()).have(CedarPermission.VALUE_CONSTRAINT_UPDATE);
    Response refusal = refuseWhenWritesDisabled(CedarErrorKey.VALUE_CONSTRAINT_NOT_UPDATED);
    if (refusal != null) {
      return refusal;
    }
    rejectCompactOnWriteOperations(compactParam);
    if (verbatimParam.orElse(false)) {
      return CedarResponse.badRequest()
          .id(id)
          .errorKey(CedarErrorKey.VERBATIM_WRITE_REFUSED)
          .message("A value constraint is always stored as the artifact library renders it, so a verbatim write is "
              + "not supported")
          .build();
    }

    JsonNode current = snapshot.content();
    MongoUtils.removeIdField(current);
    long currentRevision = snapshot.revision();
    if (PUBLISHED_STATUS.equals(current.path(BIBO_STATUS).asText(null))) {
      return publishedRefusal(id);
    }
    Response preconditionFailure = enforceIfMatch(c.getIfMatchHeader(), currentRevision, id);
    if (preconditionFailure != null) {
      return preconditionFailure;
    }

    ObjectNode document;
    try {
      document = parseBody(requestBody);
    } catch (ValueConstraintCodec.InvalidValueConstraintException e) {
      return invalidDocument(CedarErrorKey.VALUE_CONSTRAINT_NOT_UPDATED, id, e);
    }
    enforceMandatoryFieldsInPut(id, document, CedarResourceType.VALUE_CONSTRAINT,
        CedarErrorKey.VALUE_CONSTRAINT_NOT_UPDATED);
    refusal = refuseLifecycleChange(id, document, current);
    if (refusal != null) {
      return refusal;
    }

    ProvenanceInfo pi = provenanceUtil.build(c.requireCedarUser());
    provenanceUtil.patchProvenanceInfo(document, pi);
    provenanceUtil.preserveCreationProvenance(document, current);

    ObjectNode canonical;
    try {
      canonical = prepare(document, CedarErrorKey.VALUE_CONSTRAINT_NOT_UPDATED, id);
    } catch (Refused e) {
      return e.response;
    }
    if (!id.equals(canonical.path(LinkedData.ID).asText()) || refuseLifecycleChange(id, canonical, current) != null) {
      throw new IllegalStateException("The rendering of a value constraint changed its identity or lifecycle");
    }

    try {
      valueConstraintService.updateValueConstraint(id, canonical.deepCopy(), currentRevision);
    } catch (PublishedArtifactImmutableException e) {
      return publishedRefusal(id);
    } catch (ArtifactRevisionConflictException e) {
      return movedOnSinceRead(id);
    } catch (ArtifactServerResourceNotFoundException e) {
      return disappearedDuringConditionalUpdate(id);
    } catch (IllegalArgumentException e) {
      return storeRefusal(CedarErrorKey.VALUE_CONSTRAINT_NOT_UPDATED, id, e);
    } catch (IOException e) {
      return CedarResponse.internalServerError()
          .id(id)
          .errorKey(CedarErrorKey.VALUE_CONSTRAINT_NOT_UPDATED)
          .message("The value constraint can not be updated")
          .exception(e)
          .build();
    }
    return negotiateWriteResponse(CedarResponse.ok()
        .header(HttpHeaders.ETAG, etag(currentRevision + 1L))
        .header(CustomHttpConstants.HEADER_CEDAR_VALIDATION_STATUS, CedarValidationReport.IS_VALID)
        .entity(canonical)
        .build());
  }

  @DELETE
  @Path("/{id}")
  @Operation(hidden = true)
  public Response deleteValueConstraint(@PathParam(PP_ID) String id) throws CedarException {
    CedarRequestContext c = buildRequestContext();
    c.must(c.user()).be(LoggedIn);
    c.must(c.user()).have(CedarPermission.VALUE_CONSTRAINT_DELETE);
    return methodNotAllowed(ValueConstraintWriteGate.deletionRefusal(), CedarErrorKey.VALUE_CONSTRAINT_NOT_DELETED,
        "GET, HEAD, PUT");
  }

  @PUT
  @Path("/{id}/version-predecessor")
  @Consumes(MediaType.APPLICATION_JSON)
  @Operation(hidden = true)
  public Response projectVersionPredecessor(@PathParam(PP_ID) String id, String body) throws CedarException {
    CedarRequestContext c = buildRequestContext();
    c.must(c.user()).be(LoggedIn);
    // The same administrative authority the field route requires for this lifecycle projection.
    c.must(c.user()).have(CedarPermission.WRITE_NOT_WRITABLE_NODE);
    return methodNotAllowed(ValueConstraintWriteGate.lifecycleRefusal(), CedarErrorKey.VALUE_CONSTRAINT_NOT_UPDATED,
        "");
  }

  // ---------------------------------------------------------------------------------------------- write steps

  /** 405 when the deployment has not enabled definition writes. Called only after authorization. */
  private @Nullable Response refuseWhenWritesDisabled(CedarErrorKey errorKey) {
    ValueConstraintWriteGate.Refusal refusal = ValueConstraintWriteGate.refusal(cedarConfig.getValueConstraintFeatures());
    return refusal == null ? null : methodNotAllowed(refusal, errorKey, "");
  }

  /**
   * A refusal of the method. {@code Allow} names the reads, and {@code writeMethods} as well when the deployment
   * enables definition writes; a disabled deployment allows only the reads.
   */
  private Response methodNotAllowed(ValueConstraintWriteGate.Refusal refusal, CedarErrorKey errorKey,
                                    String writeMethods) {
    boolean writable = ValueConstraintWriteGate.refusal(cedarConfig.getValueConstraintFeatures()) == null;
    String allowed = writable && !writeMethods.isEmpty() ? writeMethods : "GET, HEAD";
    return CedarResponse.methodNotAllowed()
        .header(HttpHeaders.ALLOW, allowed)
        .errorKey(errorKey)
        .parameter("reason", refusal.code())
        .message(refusal.message())
        .build();
  }

  /** The value-constraint JSON the body states, read from JSON or from minimal or full YAML. */
  private ObjectNode parseBody(@Nullable String requestBody)
      throws ValueConstraintCodec.InvalidValueConstraintException {
    if (requestBody == null || requestBody.isBlank()) {
      throw new ValueConstraintCodec.InvalidValueConstraintException("The request body is empty", "emptyBody", null);
    }
    MediaType bodyType = httpHeaders == null ? null : httpHeaders.getMediaType();
    return ValueConstraintCodec.requestBodyToJson(requestBody, bodyType != null && ArtifactYamlTranscoder.isYaml(bodyType));
  }

  /**
   * Refuses a create stating anything but a new draft: a version other than {@code 0.0.1}, a status other than
   * draft, or a predecessor. An absent version or status is the new draft's, and is stated before validation.
   */
  private @Nullable Response refuseOtherThanNewDraft(ObjectNode document) {
    JsonNode version = document.get(PAV_VERSION);
    if (isAbsent(version)) {
      document.put(PAV_VERSION, NEW_DRAFT_VERSION);
    } else if (!version.isTextual() || !NEW_DRAFT_VERSION.equals(version.textValue())) {
      return lifecycleRefusal("newDraftVersionRequired", PAV_VERSION,
          "A new value constraint is a draft at version " + NEW_DRAFT_VERSION + ", not " + version);
    }
    JsonNode status = document.get(BIBO_STATUS);
    if (isAbsent(status)) {
      document.put(BIBO_STATUS, DRAFT_STATUS);
    } else if (!status.isTextual() || !DRAFT_STATUS.equals(status.textValue())) {
      return lifecycleRefusal("publicationRefused", BIBO_STATUS,
          "A new value constraint is a draft. Publication is a separate lifecycle operation, which this server "
              + "does not perform yet.");
    }
    for (String link : List.of(PAV_PREVIOUS_VERSION, PAV_DERIVED_FROM)) {
      if (!isAbsent(document.get(link))) {
        return lifecycleRefusal("lifecycleLinkRefused", link,
            "A new value constraint starts its own series, so it has no " + link + ". A successor draft is "
                + "created by a lifecycle operation, which this server does not perform yet.");
      }
    }
    return null;
  }

  private static boolean isNewDraft(JsonNode document) {
    return NEW_DRAFT_VERSION.equals(document.path(PAV_VERSION).asText(null))
        && DRAFT_STATUS.equals(document.path(BIBO_STATUS).asText(null))
        && isAbsent(document.get(PAV_PREVIOUS_VERSION)) && isAbsent(document.get(PAV_DERIVED_FROM));
  }

  /** Refuses a replacement whose version, status or predecessor links differ from the stored revision's. */
  private static @Nullable Response refuseLifecycleChange(String id, JsonNode document, JsonNode current) {
    for (String key : LIFECYCLE_KEYS) {
      JsonNode stated = document.get(key);
      JsonNode stored = current.get(key);
      boolean same = isAbsent(stated) ? isAbsent(stored) : stated.equals(stored);
      if (!same) {
        return CedarResponse.badRequest()
            .id(id)
            .errorKey(CedarErrorKey.VALUE_CONSTRAINT_NOT_UPDATED)
            .parameter("reason", "lifecycleChangeRefused")
            .parameter("path", "/" + key)
            .message("A replacement changes no lifecycle, so " + key + " must restate the stored value "
                + (isAbsent(stored) ? "(none)" : stored.toString()))
            .build();
      }
    }
    return null;
  }

  private static boolean isAbsent(@Nullable JsonNode value) {
    return value == null || value.isNull();
  }

  /** The refusal of a write, carried out of the step that prepares its document. */
  private static final class Refused extends Exception {
    private final transient Response response;

    Refused(Response response) {
      super(null, null, false, false);
      this.response = response;
    }
  }

  /**
   * The artifact library's rendering of the model the request states, once the validator accepts it and it reads
   * back to the same rendering from its JSON and from its full YAML.
   */
  private ObjectNode prepare(ObjectNode document, CedarErrorKey errorKey, String id)
      throws CedarException, Refused {
    ValueConstraintArtifact model;
    try {
      model = ValueConstraintCodec.read(document);
    } catch (ValueConstraintCodec.InvalidValueConstraintException e) {
      throw new Refused(invalidDocument(errorKey, id, e));
    }
    ObjectNode canonical = ValueConstraintCodec.renderJson(model);

    ValidationReport report;
    try {
      report = new CedarValidator().validateValueConstraint(canonical);
    } catch (IOException e) {
      throw new CedarProcessingException(e);
    }
    ValidationReportLog.write(logger, report);
    if (!report.canSave()) {
      throw new Refused(CedarResponse.badRequest()
          .id(id)
          .header(CustomHttpConstants.HEADER_CEDAR_VALIDATION_STATUS, CedarValidationReport.IS_INVALID)
          .errorKey(CedarErrorKey.INVALID_DATA)
          .errorReasonKey(CedarErrorReasonKey.VALIDATION_ERROR)
          .message(concatenateValidationMessages(report))
          .object("validationReport", report)
          .build());
    }
    String roundTripFailure = roundTripFailure(model, canonical);
    if (roundTripFailure != null) {
      throw new Refused(CedarResponse.badRequest()
          .id(id)
          .header(CustomHttpConstants.HEADER_CEDAR_VALIDATION_STATUS, CedarValidationReport.IS_INVALID)
          .errorKey(CedarErrorKey.INVALID_DATA)
          .parameter("reason", "roundTripFailed")
          .message(roundTripFailure)
          .build());
    }
    return canonical;
  }

  /** Why the rendering would not survive a reader, or null when it reads back to itself from JSON and YAML. */
  private static @Nullable String roundTripFailure(ValueConstraintArtifact model, ObjectNode canonical) {
    try {
      if (!ValueConstraintCodec.renderJson(ValueConstraintCodec.read(canonical)).equals(canonical)) {
        return "The value constraint does not read back to the same document from its JSON rendering";
      }
      String yaml = ValueConstraintCodec.renderYaml(model, false);
      if (!ValueConstraintCodec.renderJson(ValueConstraintCodec.readFullYaml(yaml)).equals(canonical)) {
        return "The value constraint does not read back to the same document from its YAML rendering";
      }
      return null;
    } catch (ValueConstraintCodec.InvalidValueConstraintException | RuntimeException e) {
      return "The value constraint can not be read back from its rendering: " + e.getMessage();
    }
  }

  private static Response invalidDocument(CedarErrorKey errorKey, @Nullable String id,
                                          ValueConstraintCodec.InvalidValueConstraintException e) {
    return CedarResponse.badRequest()
        .id(id)
        .header(CustomHttpConstants.HEADER_CEDAR_VALIDATION_STATUS, CedarValidationReport.IS_INVALID)
        .errorKey(errorKey)
        .parameter("reason", e.reason())
        .parameter("path", e.path())
        .message(e.getMessage())
        .build();
  }

  private static Response lifecycleRefusal(String reason, String key, String message) {
    return CedarResponse.badRequest()
        .errorKey(CedarErrorKey.VALUE_CONSTRAINT_NOT_CREATED)
        .parameter("reason", reason)
        .parameter("path", "/" + key)
        .message(message)
        .build();
  }

  private static Response publishedRefusal(String id) {
    return CedarResponse.badRequest()
        .id(id)
        .errorKey(CedarErrorKey.PUBLISHED_ARTIFACT_CAN_NOT_BE_CHANGED)
        .message("The value constraint revision is published and can not be changed")
        .build();
  }

  /** The store's own invariant check refused a document that the checks before it accepted. */
  private static Response storeRefusal(CedarErrorKey errorKey, String id, IllegalArgumentException e) {
    logger.warn("The value-constraint store refused a document the resource accepted: {}", e.getMessage());
    return CedarResponse.badRequest()
        .id(id)
        .errorKey(errorKey)
        .message(e.getMessage())
        .build();
  }

  private static Response notFound(String id) {
    return CedarResponse.notFound()
        .id(id)
        .errorKey(CedarErrorKey.VALUE_CONSTRAINT_NOT_FOUND)
        .message("The value constraint can not be found by id:" + id)
        .build();
  }

  private static Response unreadable(String id, IOException e) {
    return CedarResponse.internalServerError()
        .id(id)
        .errorKey(CedarErrorKey.VALUE_CONSTRAINT_NOT_FOUND)
        .message("The value constraint can not be read")
        .exception(e)
        .build();
  }

  /** The refusal of a write whose revision moved on, naming the revision that is current now. */
  private Response movedOnSinceRead(String id) {
    try {
      ArtifactWithRevision<JsonNode> current = valueConstraintService.findValueConstraintWithRevision(id);
      return current == null ? disappearedDuringConditionalUpdate(id) : movedOnResponse(id, current.revision());
    } catch (IOException | RuntimeException e) {
      logger.warn("Could not read the current revision of {} after the store refused a write to it", id, e);
      return movedOnResponse(id, null);
    }
  }

  /**
   * A successful write's artifact as YAML, with the YAML ETag, when the request negotiates YAML. Any other
   * response keeps the JSON it was built as.
   */
  private Response negotiateWriteResponse(Response jsonResponse) {
    Optional<MediaType> responseType = negotiatedArtifactResponseType();
    if (responseType.isPresent() && ArtifactYamlTranscoder.isYaml(responseType.get())
        && jsonResponse.getEntity() instanceof JsonNode artifact) {
      try {
        String yaml = ValueConstraintCodec.jsonToYaml(artifact, false);
        Response.ResponseBuilder builder = Response.fromResponse(jsonResponse)
            .entity(yaml)
            .type(responseType.get())
            .header(HttpHeaders.VARY, HttpHeaders.ACCEPT);
        String jsonEtag = jsonResponse.getHeaderString(HttpHeaders.ETAG);
        if (jsonEtag != null) {
          RevisionPrecondition precondition = RevisionPreconditionParser.parse(jsonEtag);
          if (precondition.revisions().size() == 1) {
            long revision = precondition.revisions().iterator().next();
            builder.header(HttpHeaders.ETAG, null)
                .header(HttpHeaders.ETAG, RevisionPreconditionParser.format(revision, "yaml"));
          }
        }
        return builder.build();
      } catch (ValueConstraintCodec.InvalidValueConstraintException | RuntimeException e) {
        logger.warn("The stored value constraint could not be rendered as YAML, so the response is JSON", e);
      }
    }
    return Response.fromResponse(jsonResponse)
        .type(MediaType.APPLICATION_JSON_TYPE)
        .header(HttpHeaders.VARY, HttpHeaders.ACCEPT)
        .build();
  }

  // ---------------------------------------------------------------------------- AbstractArtifactCrudResource

  @Override
  protected ArtifactWithRevision<JsonNode> createArtifactWithRevisionInService(JsonNode artifact) {
    throw new UnsupportedOperationException("Value constraints are written only through their own write path");
  }

  @Override
  protected @Nullable ArtifactWithRevision<JsonNode> findArtifactWithRevisionInService(String id) throws IOException {
    return valueConstraintService.findValueConstraintWithRevision(id);
  }

  @Override
  protected JsonNode updateArtifactInService(String id, JsonNode content, long expectedRevision) {
    throw new UnsupportedOperationException("Value constraints are written only through their own write path");
  }

  @Override
  protected void deleteArtifactInService(String id) {
    throw new UnsupportedOperationException("Value constraints are not deleted through this server");
  }

  @Override
  protected void deleteArtifactInService(String id, long expectedRevision) {
    throw new UnsupportedOperationException("Value constraints are not deleted through this server");
  }

  @Override
  protected List<JsonNode> findAllArtifactsInService(Integer limit, Integer offset, @Nullable List<String> fieldNames,
                                                     FieldNameInEx includeExclude) throws IOException {
    return valueConstraintService.findAllValueConstraints(limit, offset, fieldNames, includeExclude);
  }

  @Override
  protected long countArtifactsInService() {
    return valueConstraintService.count();
  }

  @Override
  protected ValidationReport validateArtifact(JsonNode artifact, boolean verbatim) {
    throw new UnsupportedOperationException("Value constraints are validated only through their own write path");
  }
}
