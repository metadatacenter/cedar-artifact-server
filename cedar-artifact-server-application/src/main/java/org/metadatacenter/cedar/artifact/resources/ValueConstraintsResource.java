package org.metadatacenter.cedar.artifact.resources;

import org.metadatacenter.util.http.ValueConstraintQuery;
import org.metadatacenter.http.CedarResponseStatus;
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
import org.metadatacenter.artifacts.model.core.fields.constraints.VersionSpec;
import org.metadatacenter.artifacts.model.valueconstraint.ValueConstraintArtifact;
import org.metadatacenter.artifacts.model.valueconstraint.ValueConstraintException;
import org.metadatacenter.artifacts.model.valueconstraint.ValueConstraintFailure;
import org.metadatacenter.artifacts.util.ControlledTermVersionFreezer;
import org.metadatacenter.artifacts.util.StrictValueConstraintFreezer;
import org.metadatacenter.cedar.util.dw.ratelimit.UserRateLimits;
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
import org.metadatacenter.server.dao.mongodb.ValueConstraintDocuments;
import org.metadatacenter.server.dao.mongodb.ValueConstraintReferenceGuard;
import org.metadatacenter.server.model.provenance.ProvenanceInfo;
import org.metadatacenter.server.security.model.auth.CedarPermission;
import org.metadatacenter.server.service.FieldNameInEx;
import org.metadatacenter.server.service.ValueConstraintService;
import org.metadatacenter.util.artifact.ArtifactYamlTranscoder;
import org.metadatacenter.util.artifact.ValueConstraintComposition;
import org.metadatacenter.util.artifact.ValueConstraintDocument;
import org.metadatacenter.util.http.CedarError;
import org.metadatacenter.util.http.CedarResponse;
import org.metadatacenter.util.http.CedarUrlUtil;
import org.metadatacenter.util.http.RevisionPreconditionParser;
import org.metadatacenter.util.mongo.MongoUtils;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.io.IOException;
import java.math.BigInteger;
import java.net.URI;
import java.util.Iterator;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;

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
 * <p>A draft can be created with POST or PUT and replaced with PUT while the deployment enables definition writes, which
 * it does by default. A definition stating a composite rule is written only while the deployment also enables
 * composition, which it does by default. A write reads the body with the artifact library's value-constraint reader and stores
 * the library's rendering of that model, and only once the validator accepts the rendering and it reads back to
 * itself from JSON and from YAML. A create is always a new draft at {@code 0.0.1}. A replacement restates the
 * stored version, status and predecessor links, and a published revision can not be replaced.
 *
 * <p>The lifecycle changes only through internal transitions, which the public resource server requests and
 * {@link ValueConstraintWriteGate} admits. Publication is a conditional PUT on a draft. Its body must be the draft
 * with the published status, a valid version and new terminology pins, and nothing else changed; the artifact
 * library's {@link StrictValueConstraintFreezer} decides that before the server stamps provenance. A successor is a
 * new draft whose {@code pav:previousVersion} names the exact identifier of a published revision with a lower version
 * that has no successor yet. A POST has the server mint the successor's identity. A PUT without If-Match creates it at
 * the unused identity of the path, which the caller chose so that it can read the identity back when an answer is
 * lost. A published revision is never replaced, restored or returned to draft.
 *
 * <p>Deletion requires a fenced reference check. Direct changes of predecessor links are refused. Every route needs the
 * internal service key, which the service filter checks first, and the caller's value-constraint permission, which
 * is checked before the switch.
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

  /** The predecessor links, which a publication restates exactly as the draft stores them. */
  private static final List<String> LINK_KEYS = List.of(PAV_PREVIOUS_VERSION, PAV_DERIVED_FROM);

  /**
   * The top-level keys a publication may change or the server sets itself: the publication lifecycle and the
   * provenance. Every other value the draft stores must reappear unchanged in the publication.
   */
  private static final Set<String> PUBLICATION_MANAGED_KEYS = Set.of(BIBO_STATUS, PAV_VERSION, "pav:createdOn",
      "pav:createdBy", "pav:lastUpdatedOn", "oslc:modifiedBy", "_id");

  /** The top-level keys a draft renumber may change or the server sets itself. */
  private static final Set<String> RENUMBER_MANAGED_KEYS = Set.of(PAV_VERSION, "pav:createdOn",
      "pav:createdBy", "pav:lastUpdatedOn", "oslc:modifiedBy", "_id");

  /**
   * The publishing service has already checked release availability. Accept only the two explicit
   * reviewed keys here. Never convert an ordinary floating BioPortal operand at the storage boundary.
   */
  private static final ControlledTermVersionFreezer.VersionResolver NO_RESOLUTION =
      new ControlledTermVersionFreezer.VersionResolver() {
        @Override
        public boolean servesUnversioned(String system, String acronym) {
          return ControlledTermVersionFreezer.CURRENT_SOURCE.equals(system)
              && ControlledTermVersionFreezer.reviewedSource(system, acronym);
        }

        @Override
        public Optional<VersionSpec> currentVersionByAcronym(String acronym) {
          return Optional.empty();
        }

        @Override
        public Optional<VersionSpec> currentVersionByClassUri(URI classUri) {
          return Optional.empty();
        }

      };

  /**
   * The release check this server applies to a pin. The publisher's strict freeze verified every release against
   * the terminology service before it sent the publication, and this server has no terminology client of its own.
   * The check here proves only that nothing is left floating and that no stored pin changed.
   */
  private static final StrictValueConstraintFreezer.PinVerifier RELEASES_VERIFIED_BY_PUBLISHER =
      (system, acronym, versionId) -> !ControlledTermVersionFreezer.CURRENT_SOURCE.equals(system);

  private static final String YAML = HttpConstants.CONTENT_TYPE_APPLICATION_YAML;
  private static final String YAML_ALIAS = "application/yaml";

  private static final String WRITE_DOCS = " The write is refused with 403 when the deployment disables definition "
      + "writes (definitionWritesDisabled), or when it disables composition and the body states an intersection, a "
      + "reference to another value constraint or an exclusion (compositionDisabled); both are enabled by default. "
      + "The body is read with the artifact library's value-constraint reader and stored as the library renders it, "
      + "once the validator accepts it.";

  private final ValueConstraintService<String, JsonNode> valueConstraintService;

  private final ValueConstraintReferenceGuard referenceGuard;

  public ValueConstraintsResource(CedarConfig cedarConfig,
                                  ValueConstraintService<String, JsonNode> valueConstraintService,
                                  ValueConstraintReferenceGuard referenceGuard) {
    super(cedarConfig, CedarResourceType.VALUE_CONSTRAINT, logger, "value constraint", "value constraints",
        summaryFields(cedarConfig), false);
    this.valueConstraintService = valueConstraintService;
    this.referenceGuard = java.util.Objects.requireNonNull(referenceGuard);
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
          + "exact_version, answer only the published revision with exactly that identifier and version, as JSON. A "
          + "draft, another version and an unknown identifier all answer 404.")
  @ApiResponses({
      @ApiResponse(responseCode = "200", description = "The stored value constraint",
          content = {
              @Content(mediaType = MediaType.APPLICATION_JSON,
                  schema = @Schema(implementation = ValueConstraintDocument.class)),
              @Content(mediaType = YAML, schema = @Schema(implementation = ValueConstraintDocument.class)),
              @Content(mediaType = YAML_ALIAS, schema = @Schema(implementation = ValueConstraintDocument.class))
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
      @QueryParam(ValueConstraintQuery.EXACT_VERSION) @Nullable String versionParam,
      @Parameter(description = ArtifactApiDocs.COMPACT_ON_READ)
      @QueryParam(QP_COMPACT) Optional<Boolean> compactParam) throws CedarException {
    // Jersey can collapse blank selectors. Check presence and multiplicity before choosing the ordinary read.
    // An invalid selector uses the same authorized, non-disclosing 404 as a missing published version.
    var query = uriInfo == null ? null : uriInfo.getQueryParameters();
    if (query != null && (query.containsKey(QP_VERSION)
        || (query.containsKey(ValueConstraintQuery.EXACT_VERSION)
        && (versionParam == null || query.get(ValueConstraintQuery.EXACT_VERSION).size() != 1)))) {
      return findPublishedValueConstraint(id, "");
    }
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
              schema = @Schema(implementation = ArtifactPage.OfValueConstraints.class))),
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
              schema = @Schema(implementation = ValueConstraintDocument.class)),
          @Content(mediaType = YAML, schema = @Schema(implementation = ValueConstraintDocument.class)),
          @Content(mediaType = YAML_ALIAS, schema = @Schema(implementation = ValueConstraintDocument.class))
      })
  @ApiResponses({
      @ApiResponse(responseCode = "201", description = "The stored value constraint",
          content = {
              @Content(mediaType = MediaType.APPLICATION_JSON,
                  schema = @Schema(implementation = ValueConstraintDocument.class)),
              @Content(mediaType = YAML, schema = @Schema(implementation = ValueConstraintDocument.class)),
              @Content(mediaType = YAML_ALIAS, schema = @Schema(implementation = ValueConstraintDocument.class))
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
      @ApiResponse(responseCode = "403", content = @Content(schema = @Schema(implementation = CedarError.class)), description = "Forbidden or definition writes disabled"),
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
    ValueConstraintWriteGate.TransitionRequest transition = transitionRequest("POST");
    if (transition.refusal() != null) {
      return transitionRefusal(transition.refusal(), CedarErrorKey.VALUE_CONSTRAINT_NOT_CREATED, null);
    }
    Response refusal = refuseWhenWritesDisabled(CedarErrorKey.VALUE_CONSTRAINT_NOT_CREATED);
    if (refusal != null) {
      return refusal;
    }
    rejectCompactOnWriteOperations(compactParam);
    if (transition.transition() == ValueConstraintWriteGate.Transition.SUCCESSOR) {
      return createSuccessor(c, requestBody, null);
    }

    return createInitialDraft(c, requestBody, transition.transition() == ValueConstraintWriteGate.Transition.COPY, null);
  }

  private Response createInitialDraft(CedarRequestContext c, String requestBody, boolean copy,
                                      @Nullable String requestedId) throws CedarException {
    if (copy) {
      c.must(c.user()).have(CedarPermission.VALUE_CONSTRAINT_READ);
      Response refusal = refuseNonJsonTransitionBody(CedarErrorKey.VALUE_CONSTRAINT_NOT_CREATED, requestedId);
      if (refusal != null) {
        return refusal;
      }
    }
    ObjectNode document;
    try {
      document = parseBody(requestBody);
    } catch (ValueConstraintCodec.InvalidValueConstraintException e) {
      return invalidDocument(CedarErrorKey.VALUE_CONSTRAINT_NOT_CREATED, null, e);
    }
    if (requestedId == null) {
      enforceMandatoryNullOrMissingId(document, CedarResourceType.VALUE_CONSTRAINT,
          CedarErrorKey.VALUE_CONSTRAINT_NOT_CREATED);
    } else {
      enforceMandatoryFieldsInPut(requestedId, document, CedarResourceType.VALUE_CONSTRAINT,
          CedarErrorKey.VALUE_CONSTRAINT_NOT_CREATED);
    }
    // Only a verified copy can carry source provenance. In particular, this is never a predecessor link.
    String sourceId = copy ? document.path(PAV_DERIVED_FROM).asText(null) : null;
    if (copy && (sourceId == null || !ValueConstraintDocuments.isValueConstraintIri(sourceId)
        || sourceId.equals(requestedId))) {
      return lifecycleRefusal("invalidCopySource", PAV_DERIVED_FROM, "A copy requires a distinct source revision");
    }
    Response refusal = refuseOtherThanNewDraft(document, copy);
    if (refusal != null) {
      return refusal;
    }

    ProvenanceInfo pi = provenanceUtil.build(c.requireCedarUser());
    provenanceUtil.addProvenanceInfo(document, pi);
    String id = requestedId != null ? requestedId
        : linkedDataUtil.buildNewLinkedDataId(CedarResourceType.VALUE_CONSTRAINT);
    document.put(LinkedData.ID, id);

    ObjectNode canonical;
    try {
      canonical = prepare(document, CedarErrorKey.VALUE_CONSTRAINT_NOT_CREATED, id);
    } catch (Refused e) {
      return e.response;
    }
    if (!id.equals(canonical.path(LinkedData.ID).asText()) || !isNewDraft(canonical, sourceId)) {
      throw new IllegalStateException("The rendering of a new value constraint changed its identity or lifecycle");
    }

    ArtifactWithRevision<JsonNode> created;
    try {
      created = guardedWrite(canonical, -1L,
          () -> valueConstraintService.createValueConstraintWithRevision(canonical.deepCopy()));
    } catch (ReferencedRevisionUnavailable e) {
      return referencedRevisionUnavailable(CedarErrorKey.VALUE_CONSTRAINT_NOT_CREATED, id);
    } catch (ArtifactRevisionConflictException | ArtifactServerResourceNotFoundException e) {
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
    URI location = requestedId == null ? CedarUrlUtil.getIdURI(uriInfo,
        linkedDataUtil.resourcePathId(CedarResourceType.VALUE_CONSTRAINT, id)) : uriInfo.getAbsolutePath();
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
  @Parameter(name = "If-Match", in = ParameterIn.HEADER,
      description = ArtifactApiDocs.IF_MATCH_FOR_CREATE_OR_REPLACE, schema = @Schema(type = "string"))
  @Operation(summary = "Create or replace a value constraint draft",
      description = "Create a 0.0.1 draft at an unused matching ID without If-Match, or replace a stored draft. " + ArtifactApiDocs.BODY_FORMAT + " The replacement "
          + "is conditional, so the current ETag must be supplied in If-Match. The body restates the stored version, "
          + "status and predecessor links unchanged, since a replacement changes no lifecycle. A published revision "
          + "can not be replaced. The resource server also creates a successor draft here, at the unused identity "
          + "its caller chose, with its internal successor transition and without If-Match; an identity already in "
          + "use, or a predecessor that already has a successor, answers 409." + WRITE_DOCS)
  @RequestBody(required = true, description = "The value constraint to store at that identifier.",
      content = {
          @Content(mediaType = MediaType.APPLICATION_JSON,
              schema = @Schema(implementation = ValueConstraintDocument.class)),
          @Content(mediaType = YAML, schema = @Schema(implementation = ValueConstraintDocument.class)),
          @Content(mediaType = YAML_ALIAS, schema = @Schema(implementation = ValueConstraintDocument.class))
      })
  @ApiResponses({
      @ApiResponse(responseCode = "200", description = "The replaced value constraint",
          content = {
              @Content(mediaType = MediaType.APPLICATION_JSON,
                  schema = @Schema(implementation = ValueConstraintDocument.class)),
              @Content(mediaType = YAML, schema = @Schema(implementation = ValueConstraintDocument.class)),
              @Content(mediaType = YAML_ALIAS, schema = @Schema(implementation = ValueConstraintDocument.class))
          },
          headers = {
              @Header(name = "ETag", description = ArtifactApiDocs.ETAG, schema = @Schema(type = "string")),
              @Header(name = "CEDAR-Validation-Status", description = ArtifactApiDocs.VALIDATION_STATUS,
                  schema = @Schema(type = "string"))
          }),
      @ApiResponse(responseCode = "201", description = "Created initial draft",
          content = @Content(schema = @Schema(implementation = ValueConstraintDocument.class)),
          headers = @Header(name = "ETag", description = ArtifactApiDocs.ETAG, schema = @Schema(type = "string"))),
      @ApiResponse(responseCode = "400", content = @Content(schema = @Schema(implementation = CedarError.class)),
          description = "The body is empty or malformed, names another identifier or changes the lifecycle, the "
              + "stored revision is published, or the body failed validation"),
      @ApiResponse(responseCode = "401", content = @Content(schema = @Schema(implementation = CedarError.class)), description = "Unauthorized"),
      @ApiResponse(responseCode = "403", content = @Content(schema = @Schema(implementation = CedarError.class)), description = "Forbidden or definition writes disabled"),
      @ApiResponse(responseCode = "404", content = @Content(schema = @Schema(implementation = CedarError.class)), description = "No value constraint has this identifier"),
      @ApiResponse(responseCode = "409", content = @Content(schema = @Schema(implementation = CedarError.class)),
          description = "A successor's identity is already in use (nodeAlreadyPresent), its predecessor already has a "
              + "successor (successorExists), or a revision it references is no longer published; nothing was written"),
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
    ValueConstraintWriteGate.TransitionRequest transition = transitionRequest("PUT");
    if (transition.transition() == ValueConstraintWriteGate.Transition.COPY) {
      c.must(c.user()).have(CedarPermission.VALUE_CONSTRAINT_CREATE);
      Response refusal = refuseWhenWritesDisabled(CedarErrorKey.VALUE_CONSTRAINT_NOT_CREATED);
      if (refusal != null) {
        return refusal;
      }
      rejectCompactOnWriteOperations(compactParam);
      if (verbatimParam.orElse(false) || c.getIfMatchHeader() != null) {
        return lifecycleRefusal("invalidCopy", PAV_DERIVED_FROM, "A copy only creates a new draft");
      }
      String collection = linkedDataUtil.getLinkedDataId(CedarResourceType.VALUE_CONSTRAINT, "");
      if (!id.startsWith(collection)
          || !id.substring(collection.length()).matches("(?i)[a-f0-9]{8}(?:-[a-f0-9]{4}){3}-[a-f0-9]{12}")) {
        return CedarResponse.badRequest().errorKey(CedarErrorKey.INVALID_INPUT).message("Invalid identifier").build();
      }
      // Always insert, never update. A race for this identity is refused by the unique index.
      return createInitialDraft(c, requestBody, true, id);
    }
    if (transition.transition() == ValueConstraintWriteGate.Transition.SUCCESSOR) {
      c.must(c.user()).have(CedarPermission.VALUE_CONSTRAINT_CREATE);
      Response refusal = refuseWhenWritesDisabled(CedarErrorKey.VALUE_CONSTRAINT_NOT_CREATED);
      if (refusal != null) {
        return refusal;
      }
      rejectCompactOnWriteOperations(compactParam);
      if (verbatimParam.orElse(false)) {
        return verbatimRefusal(id);
      }
      // A successor at a chosen identity asserts that nothing is stored there yet, so it names no revision.
      if (c.getIfMatchHeader() != null && !c.getIfMatchHeader().isBlank()) {
        return movedOnResponse(id, null);
      }
      if (!isMintableIdentity(id)) {
        return CedarResponse.badRequest().errorKey(CedarErrorKey.INVALID_INPUT).message("Invalid identifier").build();
      }
      // Always insert, never update. A race for this identity is refused by the unique index.
      return createSuccessor(c, requestBody, id);
    }
    if (!transition.ordinary()) {
      c.must(c.user()).have(CedarPermission.VALUE_CONSTRAINT_UPDATE);
      if (transition.refusal() != null) {
        return transitionRefusal(transition.refusal(), CedarErrorKey.VALUE_CONSTRAINT_NOT_UPDATED, id);
      }
      if (transition.transition() == ValueConstraintWriteGate.Transition.RENUMBER) {
        return renumberValueConstraint(c, id, compactParam, verbatimParam, requestBody);
      }
      return publishValueConstraint(c, id, compactParam, verbatimParam, requestBody);
    }

    ArtifactWithRevision<JsonNode> snapshot;
    try {
      snapshot = valueConstraintService.findValueConstraintWithRevision(id);
    } catch (IOException e) {
      throw new CedarProcessingException(e);
    }
    if (snapshot == null) {
      c.must(c.user()).have(CedarPermission.VALUE_CONSTRAINT_CREATE);
      Response refusal = refuseWhenWritesDisabled(CedarErrorKey.VALUE_CONSTRAINT_NOT_CREATED);
      if (refusal != null) {
        return refusal;
      }
      rejectCompactOnWriteOperations(compactParam);
      if (verbatimParam.orElse(false)) return verbatimRefusal(id);
      if (c.getIfMatchHeader() != null && !c.getIfMatchHeader().isBlank()) return movedOnResponse(id, null);
      String collection = linkedDataUtil.getLinkedDataId(CedarResourceType.VALUE_CONSTRAINT, "");
      if (!id.startsWith(collection)
          || !id.substring(collection.length()).matches("(?i)[a-f0-9]{8}(?:-[a-f0-9]{4}){3}-[a-f0-9]{12}")) {
        return CedarResponse.badRequest().errorKey(CedarErrorKey.INVALID_INPUT).message("Invalid identifier").build();
      }
      return createInitialDraft(c, requestBody, false, id);
    }
    c.must(c.user()).have(CedarPermission.VALUE_CONSTRAINT_UPDATE);
    Response refusal = refuseWhenWritesDisabled(CedarErrorKey.VALUE_CONSTRAINT_NOT_UPDATED);
    if (refusal != null) {
      return refusal;
    }
    rejectCompactOnWriteOperations(compactParam);
    if (verbatimParam.orElse(false)) {
      return verbatimRefusal(id);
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

    String target = id;
    try {
      guardedWrite(canonical, currentRevision,
          () -> valueConstraintService.updateValueConstraint(target, canonical.deepCopy(), currentRevision));
    } catch (ReferencedRevisionUnavailable e) {
      return referencedRevisionUnavailable(CedarErrorKey.VALUE_CONSTRAINT_NOT_UPDATED, id);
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

  /**
   * Internal read-only usage inventory returning stored referrer {@code @id}s for one value constraint.
   * The resource server filters these by the caller's read permissions and counts restricted dependents.
   */
  @GET
  @Timed
  @Path("/{id}/references")
  @Operation(hidden = true)
  public Response findValueConstraintReferences(@PathParam(PP_ID) String id) throws CedarException {
    CedarRequestContext c = buildRequestContext();
    c.must(c.user()).be(LoggedIn);
    c.must(c.user()).have(CedarPermission.VALUE_CONSTRAINT_READ);
    CedarErrorKey error = CedarErrorKey.VALUE_CONSTRAINT_NOT_FOUND;
    if (!verifiedInternalService()) {
      return transitionRefusal(ValueConstraintWriteGate.Refusal.TRUSTED_SERVICE_REQUIRED, error, id);
    }
    String resolved = linkedDataUtil.resolveResourceId(CedarResourceType.VALUE_CONSTRAINT, id);
    try {
      List<String> references = referenceGuard.findReferrers(resolved);
      return Response.ok(Map.of("references", references)).header("Cache-Control", "no-store").build();
    } catch (IllegalArgumentException e) {
      return CedarResponse.badRequest().errorKey(error).message("Invalid value constraint identifier").build();
    } catch (ArtifactServerResourceNotFoundException e) {
      return notFound(id);
    } catch (IOException e) {
      logger.warn("Unable to complete value constraint reference lookup for {}", resolved, e);
      return CedarResponse.status(CedarResponseStatus.SERVICE_UNAVAILABLE)
          .errorKey(error)
          .message("Unable to verify value constraint references")
          .build();
    }
  }

  /**
   * Internal only. The folder service needs all actual referrers, including ones the caller cannot read.
   * This is an optimistic inventory. Each final DELETE must still fence and recheck the target.
   */
  @POST
  @Path("/deletion-references")
  @Consumes(MediaType.APPLICATION_JSON)
  @Operation(hidden = true)
  public Response deletionReferences(List<String> selectors) throws CedarException {
    CedarRequestContext c = buildRequestContext();
    c.must(c.user()).be(LoggedIn);
    c.must(c.user()).have(CedarPermission.VALUE_CONSTRAINT_DELETE);
    CedarErrorKey error = CedarErrorKey.VALUE_CONSTRAINT_NOT_DELETED;
    if (!verifiedInternalService()) {
      return transitionRefusal(ValueConstraintWriteGate.Refusal.TRUSTED_SERVICE_REQUIRED, error, null);
    }
    Response refusal = refuseWhenWritesDisabled(error);
    if (refusal != null) return refusal;
    if (selectors == null || selectors.isEmpty() || selectors.size() > 1000
        || selectors.stream().anyMatch(s -> s == null || s.isBlank())) {
      return CedarResponse.badRequest().errorKey(error).message("Supply 1 to 1000 value constraint identifiers").build();
    }
    List<String> ids = selectors.stream()
        .map(id -> linkedDataUtil.resolveResourceId(CedarResourceType.VALUE_CONSTRAINT, id)).toList();
    try {
      return Response.ok(referenceGuard.deletionReferences(ids)).header("Cache-Control", "no-store").build();
    } catch (IllegalArgumentException e) {
      return CedarResponse.badRequest().errorKey(error).message("Invalid value constraint identifiers").build();
    } catch (IOException e) {
      logger.warn("Unable to complete the value constraint deletion inventory", e);
      return CedarResponse.conflict().errorKey(error).message("Unable to verify all value constraint references").build();
    }
  }

  public record DeletionReservation(java.util.UUID operation, List<String> ids, boolean release) {}

  /** Private companion to deletion-references. Only the resource service creates these operation IDs. */
  @POST
  @Path("/deletion-reservations")
  @Consumes(MediaType.APPLICATION_JSON)
  @Operation(hidden = true)
  public Response reserveDeletion(DeletionReservation reservation) throws CedarException {
    CedarRequestContext c = buildRequestContext();
    c.must(c.user()).be(LoggedIn);
    c.must(c.user()).have(CedarPermission.VALUE_CONSTRAINT_DELETE);
    CedarErrorKey error = CedarErrorKey.VALUE_CONSTRAINT_NOT_DELETED;
    if (!verifiedInternalService()) {
      return transitionRefusal(ValueConstraintWriteGate.Refusal.TRUSTED_SERVICE_REQUIRED, error, null);
    }
    if (reservation == null || reservation.operation() == null || reservation.ids() == null
        || reservation.ids().size() > 1000 || reservation.release() != reservation.ids().isEmpty()) {
      return CedarResponse.badRequest().errorKey(error).message("Invalid deletion reservation").build();
    }
    try {
      if (reservation.release()) {
        // Cleanup must still work after the deployment switch has been turned off.
        referenceGuard.releaseDeletion(reservation.operation());
      } else {
        Response refusal = refuseWhenWritesDisabled(error);
        if (refusal != null) return refusal;
        referenceGuard.reserveDeletion(reservation.operation(), reservation.ids());
      }
      return Response.noContent().build();
    } catch (IllegalArgumentException e) {
      return CedarResponse.badRequest().errorKey(error).message("Invalid deletion reservation").build();
    } catch (IOException e) {
      logger.warn("Value constraint deletion reservation failed", e);
      return CedarResponse.conflict().errorKey(error).message("Unable to reserve value constraints for deletion").build();
    }
  }

  @DELETE
  @Path("/{id}")
  @Operation(hidden = true)
  public Response deleteValueConstraint(@PathParam(PP_ID) String id) throws CedarException {
    CedarRequestContext c = buildRequestContext();
    c.must(c.user()).be(LoggedIn);
    c.must(c.user()).have(CedarPermission.VALUE_CONSTRAINT_DELETE);
    CedarErrorKey error = CedarErrorKey.VALUE_CONSTRAINT_NOT_DELETED;
    if (!verifiedInternalService()) {
      return transitionRefusal(ValueConstraintWriteGate.Refusal.TRUSTED_SERVICE_REQUIRED, error, id);
    }
    var transition = transitionRequest("DELETE");
    if (transition.refusal() != null) {
      return transitionRefusal(transition.refusal(), error, id);
    }
    Response refusal = refuseWhenWritesDisabled(error);
    if (refusal != null) {
      return refusal;
    }
    id = linkedDataUtil.resolveResourceId(CedarResourceType.VALUE_CONSTRAINT, id);
    c.must(id).be(ValidUrl);
    return deleteArtifactFromDatabase(c, id, CedarErrorKey.VALUE_CONSTRAINT_NOT_FOUND, error);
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

  // ---------------------------------------------------------------------------------------------- transitions

  /**
   * Publishes a draft. The request is a trusted transition whose If-Match names the draft's current revision and
   * whose JSON body is the draft as the publisher froze it: the published status, a version no lower than the
   * draft's and above its predecessor's, a pin for every term the draft left floating, and nothing else changed.
   * The body is judged as sent, before the server stamps provenance, and the rendering is judged again before it is
   * stored. The store replaces the draft only if the revision is still the one named and still a draft.
   */
  private Response publishValueConstraint(CedarRequestContext c, String id, Optional<Boolean> compactParam,
                                          Optional<Boolean> verbatimParam, String requestBody)
      throws CedarException {
    CedarErrorKey errorKey = CedarErrorKey.VALUE_CONSTRAINT_NOT_UPDATED;
    Response refusal = refuseWhenWritesDisabled(errorKey);
    if (refusal != null) {
      return refusal;
    }
    rejectCompactOnWriteOperations(compactParam);
    if (verbatimParam.orElse(false)) {
      return verbatimRefusal(id);
    }
    refusal = refuseNonJsonTransitionBody(errorKey, id);
    if (refusal != null) {
      return refusal;
    }

    ArtifactWithRevision<JsonNode> snapshot;
    try {
      snapshot = valueConstraintService.findValueConstraintWithRevision(id);
    } catch (IOException e) {
      throw new CedarProcessingException(e);
    }
    if (snapshot == null) {
      return notFound(id);
    }
    JsonNode current = snapshot.content();
    MongoUtils.removeIdField(current);
    long currentRevision = snapshot.revision();
    if (PUBLISHED_STATUS.equals(current.path(BIBO_STATUS).asText(null))) {
      return alreadyPublished(id, current, currentRevision);
    }
    if (!DRAFT_STATUS.equals(current.path(BIBO_STATUS).asText(null))) {
      return transitionBodyRefusal(errorKey, id, "draftRequired", BIBO_STATUS,
          "Only a stored draft can be published");
    }
    Response preconditionFailure = enforceIfMatch(c.getIfMatchHeader(), currentRevision, id);
    if (preconditionFailure != null) {
      return preconditionFailure;
    }

    ObjectNode document;
    try {
      document = parseBody(requestBody);
    } catch (ValueConstraintCodec.InvalidValueConstraintException e) {
      return invalidDocument(errorKey, id, e);
    }
    enforceMandatoryFieldsInPut(id, document, CedarResourceType.VALUE_CONSTRAINT, errorKey);
    refusal = refusePublicationLifecycle(id, document, current);
    if (refusal == null) {
      refusal = refuseUnfrozenPublication(id, document, current);
    }
    if (refusal != null) {
      return refusal;
    }

    ProvenanceInfo pi = provenanceUtil.build(c.requireCedarUser());
    provenanceUtil.patchProvenanceInfo(document, pi);
    provenanceUtil.preserveCreationProvenance(document, current);

    ObjectNode canonical;
    try {
      canonical = prepare(document, errorKey, id);
    } catch (Refused e) {
      return e.response;
    }
    if (!id.equals(canonical.path(LinkedData.ID).asText())
        || !PUBLISHED_STATUS.equals(canonical.path(BIBO_STATUS).asText(null))
        || !document.path(PAV_VERSION).equals(canonical.path(PAV_VERSION))
        || refuseLinkChange(errorKey, id, canonical, current) != null
        || !isFrozenPublication(current, canonical)) {
      throw new IllegalStateException("The rendering of a value constraint publication changed its identity, "
          + "lifecycle or content");
    }

    try {
      guardedWrite(canonical, currentRevision,
          () -> valueConstraintService.updateValueConstraint(id, canonical.deepCopy(), currentRevision));
    } catch (ReferencedRevisionUnavailable e) {
      return referencedRevisionUnavailable(errorKey, id);
    } catch (PublishedArtifactImmutableException e) {
      return publishedSinceRead(id);
    } catch (ArtifactRevisionConflictException e) {
      return movedOnSinceRead(id);
    } catch (ArtifactServerResourceNotFoundException e) {
      return disappearedDuringConditionalUpdate(id);
    } catch (IllegalArgumentException e) {
      return storeRefusal(errorKey, id, e);
    } catch (IOException e) {
      return CedarResponse.internalServerError()
          .id(id)
          .errorKey(errorKey)
          .message("The value constraint can not be published")
          .exception(e)
          .build();
    }
    return negotiateWriteResponse(CedarResponse.ok()
        .header(HttpHeaders.ETAG, etag(currentRevision + 1L))
        .header(CustomHttpConstants.HEADER_CEDAR_VALIDATION_STATUS, CedarValidationReport.IS_VALID)
        .entity(canonical)
        .build());
  }

  /**
   * Renumbers a draft. The request is a trusted transition whose If-Match names the draft's current revision and
   * whose JSON body is the draft with only its {@code pav:version} changed to a valid version strictly above its
   * published predecessor (if any). Status, links and rules remain unchanged.
   */
  private Response renumberValueConstraint(CedarRequestContext c, String id, Optional<Boolean> compactParam,
                                           Optional<Boolean> verbatimParam, String requestBody)
      throws CedarException {
    CedarErrorKey errorKey = CedarErrorKey.VALUE_CONSTRAINT_NOT_UPDATED;
    Response refusal = refuseWhenWritesDisabled(errorKey);
    if (refusal != null) {
      return refusal;
    }
    rejectCompactOnWriteOperations(compactParam);
    if (verbatimParam.orElse(false)) {
      return verbatimRefusal(id);
    }
    refusal = refuseNonJsonTransitionBody(errorKey, id);
    if (refusal != null) {
      return refusal;
    }

    ArtifactWithRevision<JsonNode> snapshot;
    try {
      snapshot = valueConstraintService.findValueConstraintWithRevision(id);
    } catch (IOException e) {
      throw new CedarProcessingException(e);
    }
    if (snapshot == null) {
      return notFound(id);
    }
    JsonNode current = snapshot.content();
    MongoUtils.removeIdField(current);
    long currentRevision = snapshot.revision();
    if (PUBLISHED_STATUS.equals(current.path(BIBO_STATUS).asText(null))) {
      return publishedRefusal(id);
    }
    if (!DRAFT_STATUS.equals(current.path(BIBO_STATUS).asText(null))) {
      return transitionBodyRefusal(errorKey, id, "draftRequired", BIBO_STATUS,
          "Only a stored draft can be renumbered");
    }
    Response preconditionFailure = enforceIfMatch(c.getIfMatchHeader(), currentRevision, id);
    if (preconditionFailure != null) {
      return preconditionFailure;
    }

    ObjectNode document;
    try {
      document = parseBody(requestBody);
    } catch (ValueConstraintCodec.InvalidValueConstraintException e) {
      return invalidDocument(errorKey, id, e);
    }
    enforceMandatoryFieldsInPut(id, document, CedarResourceType.VALUE_CONSTRAINT, errorKey);
    refusal = refuseRenumberLifecycle(id, document, current);
    if (refusal != null) {
      return refusal;
    }

    ProvenanceInfo pi = provenanceUtil.build(c.requireCedarUser());
    provenanceUtil.patchProvenanceInfo(document, pi);
    provenanceUtil.preserveCreationProvenance(document, current);

    ObjectNode canonical;
    try {
      canonical = prepare(document, errorKey, id);
    } catch (Refused e) {
      return e.response;
    }
    if (!id.equals(canonical.path(LinkedData.ID).asText())
        || !DRAFT_STATUS.equals(canonical.path(BIBO_STATUS).asText(null))
        || !document.path(PAV_VERSION).equals(canonical.path(PAV_VERSION))
        || refuseLinkChange(errorKey, id, canonical, current) != null
        || !sameExcluding(current, canonical, RENUMBER_MANAGED_KEYS)) {
      throw new IllegalStateException("The rendering of a value constraint renumber changed its identity, "
          + "lifecycle or content");
    }

    try {
      guardedWrite(canonical, currentRevision,
          () -> valueConstraintService.updateValueConstraint(id, canonical.deepCopy(), currentRevision));
    } catch (ReferencedRevisionUnavailable e) {
      return referencedRevisionUnavailable(errorKey, id);
    } catch (PublishedArtifactImmutableException e) {
      return publishedSinceRead(id);
    } catch (ArtifactRevisionConflictException e) {
      return movedOnSinceRead(id);
    } catch (ArtifactServerResourceNotFoundException e) {
      return disappearedDuringConditionalUpdate(id);
    } catch (IllegalArgumentException e) {
      return storeRefusal(errorKey, id, e);
    } catch (IOException e) {
      return CedarResponse.internalServerError()
          .id(id)
          .errorKey(errorKey)
          .message("The value constraint can not be renumbered")
          .exception(e)
          .build();
    }
    return negotiateWriteResponse(CedarResponse.ok()
        .header(HttpHeaders.ETAG, etag(currentRevision + 1L))
        .header(CustomHttpConstants.HEADER_CEDAR_VALIDATION_STATUS, CedarValidationReport.IS_VALID)
        .entity(canonical)
        .build());
  }

  private @Nullable Response refuseRenumberLifecycle(String id, ObjectNode document, JsonNode current)
      throws CedarException {
    CedarErrorKey errorKey = CedarErrorKey.VALUE_CONSTRAINT_NOT_UPDATED;
    JsonNode status = document.get(BIBO_STATUS);
    if (status == null || !status.isTextual() || !DRAFT_STATUS.equals(status.textValue())) {
      return transitionBodyRefusal(errorKey, id, "draftRequired", BIBO_STATUS,
          "Renumbering a draft must keep status " + DRAFT_STATUS);
    }
    JsonNode version = document.get(PAV_VERSION);
    if (version == null || !version.isTextual()
        || !ValueConstraintDocuments.isScalarVersion(version.textValue())
        || compareVersions(version.textValue(), "0.0.0") <= 0) {
      return transitionBodyRefusal(errorKey, id, "invalidVersion", PAV_VERSION,
          "A version is three dot-separated numbers above 0.0.0, such as 1.2.2, not " + version);
    }
    Response refusal = refuseLinkChange(errorKey, id, document, current);
    if (refusal != null) {
      return refusal;
    }
    if (!sameExcluding(current, document, RENUMBER_MANAGED_KEYS)) {
      return transitionBodyRefusal(errorKey, id, "existingContentChanged", "",
          "Renumbering a draft changes only " + PAV_VERSION + "; all other content must remain unchanged");
    }
    JsonNode previous = current.get(PAV_PREVIOUS_VERSION);
    if (!isAbsent(previous)) {
      return refusePredecessor(errorKey, id, previous.asText(), version.textValue(), id);
    }
    return null;
  }

  private static boolean sameExcluding(JsonNode stored, JsonNode candidate, Set<String> excludedKeys) {
    if (!stored.isObject() || !candidate.isObject()) {
      return false;
    }
    ObjectNode left = (ObjectNode) stored.deepCopy();
    ObjectNode right = (ObjectNode) candidate.deepCopy();
    excludedKeys.forEach(left::remove);
    excludedKeys.forEach(right::remove);
    return left.equals(right);
  }

  /**
   * Creates a successor draft. The request is a trusted transition whose JSON body states the draft status or none, a
   * version, and a {@code pav:previousVersion} naming the exact identifier of a published revision. The version must
   * be above the predecessor's, and the predecessor must have no successor yet.
   *
   * <p>Without {@code requestedId}, the body states no identifier and the server mints a fresh one. With it, the body
   * states that identifier, and the successor is created there only if nothing is stored there yet: an occupied
   * identity answers 409 before anything else is checked, so a caller repeating a request whose answer was lost
   * learns that the identity is taken and reads it. Either way the successor never shares an identity with its
   * predecessor, and the unique predecessor index lets only one of two concurrent successors be stored.
   */
  private Response createSuccessor(CedarRequestContext c, String requestBody, @Nullable String requestedId)
      throws CedarException {
    CedarErrorKey errorKey = CedarErrorKey.VALUE_CONSTRAINT_NOT_CREATED;
    Response refusal = refuseNonJsonTransitionBody(errorKey, requestedId);
    if (refusal != null) {
      return refusal;
    }
    ObjectNode document;
    try {
      document = parseBody(requestBody);
    } catch (ValueConstraintCodec.InvalidValueConstraintException e) {
      return invalidDocument(errorKey, requestedId, e);
    }
    if (requestedId == null) {
      enforceMandatoryNullOrMissingId(document, CedarResourceType.VALUE_CONSTRAINT, errorKey);
    } else {
      enforceMandatoryFieldsInPut(requestedId, document, CedarResourceType.VALUE_CONSTRAINT, errorKey);
      refusal = occupiedIdentityRefusal(requestedId);
      if (refusal != null) {
        return refusal;
      }
    }

    JsonNode status = document.get(BIBO_STATUS);
    if (isAbsent(status)) {
      document.put(BIBO_STATUS, DRAFT_STATUS);
    } else if (!status.isTextual() || !DRAFT_STATUS.equals(status.textValue())) {
      return transitionBodyRefusal(errorKey, null, "publicationRefused", BIBO_STATUS,
          "A successor is a draft. It is published by the publication transition.");
    }
    if (!isAbsent(document.get(PAV_DERIVED_FROM))) {
      return transitionBodyRefusal(errorKey, null, "lifecycleLinkRefused", PAV_DERIVED_FROM,
          "A successor follows its predecessor through " + PAV_PREVIOUS_VERSION + " only, so it has no "
              + PAV_DERIVED_FROM);
    }
    JsonNode version = document.get(PAV_VERSION);
    if (isAbsent(version)) {
      return transitionBodyRefusal(errorKey, null, "successorVersionRequired", PAV_VERSION,
          "A successor states its own version, above its predecessor's");
    }
    if (!version.isTextual() || !ValueConstraintDocuments.isScalarVersion(version.textValue())) {
      return transitionBodyRefusal(errorKey, null, "invalidVersion", PAV_VERSION,
          "A version is three dot-separated numbers, such as 1.2.2, not " + version);
    }
    JsonNode previous = document.get(PAV_PREVIOUS_VERSION);
    if (isAbsent(previous) || !previous.isTextual()) {
      return transitionBodyRefusal(errorKey, null, "predecessorRequired", PAV_PREVIOUS_VERSION,
          "A successor names the exact identifier of its published predecessor in " + PAV_PREVIOUS_VERSION);
    }
    String previousId = previous.textValue();
    refusal = refusePredecessor(errorKey, requestedId, previousId, version.textValue(), null);
    if (refusal != null) {
      return refusal;
    }

    ProvenanceInfo pi = provenanceUtil.build(c.requireCedarUser());
    provenanceUtil.addProvenanceInfo(document, pi);
    String id = requestedId != null ? requestedId : linkedDataUtil.buildNewLinkedDataId(CedarResourceType.VALUE_CONSTRAINT);
    if (id.equals(previousId)) {
      throw new IllegalStateException("A successor's identity repeated its predecessor's");
    }
    document.put(LinkedData.ID, id);

    ObjectNode canonical;
    try {
      canonical = prepare(document, errorKey, id);
    } catch (Refused e) {
      return e.response;
    }
    if (!id.equals(canonical.path(LinkedData.ID).asText())
        || !DRAFT_STATUS.equals(canonical.path(BIBO_STATUS).asText(null))
        || !version.equals(canonical.get(PAV_VERSION))
        || !previous.equals(canonical.get(PAV_PREVIOUS_VERSION))
        || !isAbsent(canonical.get(PAV_DERIVED_FROM))) {
      throw new IllegalStateException("The rendering of a successor value constraint changed its identity or "
          + "lifecycle");
    }

    ArtifactWithRevision<JsonNode> created;
    try {
      created = referenceGuard.write(ValueConstraintReferenceGuard.Referrer.VALUE_CONSTRAINT, canonical, -1L,
          () -> valueConstraintService.createValueConstraintWithRevision(canonical.deepCopy()));
    } catch (ArtifactServerResourceNotFoundException e) {
      return movedOnResponse(id, null);
    } catch (ArtifactRevisionConflictException e) {
      return requestedId == null ? movedOnResponse(id, null) : successorConflict(errorKey, id, previousId);
    } catch (IllegalArgumentException e) {
      return storeRefusal(errorKey, id, e);
    } catch (IOException e) {
      return CedarResponse.internalServerError()
          .errorKey(errorKey)
          .message("The successor value constraint can not be created")
          .exception(e)
          .build();
    }
    JsonNode stored = created.content();
    MongoUtils.removeIdField(stored);
    URI location = requestedId == null ? CedarUrlUtil.getIdURI(uriInfo,
        linkedDataUtil.resourcePathId(CedarResourceType.VALUE_CONSTRAINT, id)) : uriInfo.getAbsolutePath();
    return negotiateWriteResponse(CedarResponse.created(location)
        .header(HttpHeaders.ETAG, etag(created.revision()))
        .header(CustomHttpConstants.HEADER_CEDAR_VALIDATION_STATUS, CedarValidationReport.IS_VALID)
        .entity(stored)
        .build());
  }

  /**
   * The refusal of a create at an identity something is already stored at, or null when it is free. It is the same
   * answer the resource server gives before it forwards a create, so a retry reads the same outcome from either.
   */
  private @Nullable Response occupiedIdentityRefusal(String id) throws CedarException {
    try {
      if (valueConstraintService.findValueConstraintWithRevision(id) == null) {
        return null;
      }
    } catch (IOException e) {
      throw new CedarProcessingException(e);
    }
    return CedarResponse.conflict()
        .id(id)
        .errorKey(CedarErrorKey.NODE_ALREADY_PRESENT)
        .message("The identifier already names an artifact; nothing was written")
        .parameter("@id", id)
        .build();
  }

  /**
   * Why the store refused a successor at a chosen identity after every check before it passed: a concurrent create
   * took the identity, or a concurrent successor took the predecessor, or the revision moved on in another way.
   */
  private Response successorConflict(CedarErrorKey errorKey, String id, String previousId) throws CedarException {
    Response occupied = occupiedIdentityRefusal(id);
    if (occupied != null) {
      return occupied;
    }
    try {
      if (valueConstraintService.hasSuccessor(previousId)) {
        return CedarResponse.conflict()
            .id(id)
            .errorKey(errorKey)
            .errorReasonKey(CedarErrorReasonKey.SUCCESSOR_EXISTS)
            .parameter("path", "/" + PAV_PREVIOUS_VERSION)
            .message("The value constraint " + previousId + " already has a successor")
            .build();
      }
    } catch (IOException e) {
      throw new CedarProcessingException(e);
    }
    return movedOnResponse(id, null);
  }

  /** Whether an identity is one this deployment mints for value constraints. */
  private boolean isMintableIdentity(String id) {
    String collection = linkedDataUtil.getLinkedDataId(CedarResourceType.VALUE_CONSTRAINT, "");
    return id.startsWith(collection)
        && id.substring(collection.length()).matches("(?i)[a-f0-9]{8}(?:-[a-f0-9]{4}){3}-[a-f0-9]{12}");
  }

  /** What the write asks for, from every value of the transition parameter and the service filter's verdict. */
  private ValueConstraintWriteGate.TransitionRequest transitionRequest(String method) {
    List<String> values = uriInfo == null ? null
        : uriInfo.getQueryParameters().get(ValueConstraintWriteGate.TRANSITION_PARAMETER);
    if (uriInfo != null && (uriInfo.getQueryParameters().containsKey(ValueConstraintQuery.OLD_TRANSITION)
        || uriInfo.getQueryParameters().containsKey(ValueConstraintQuery.EXACT_VERSION)
        || uriInfo.getQueryParameters().containsKey(QP_VERSION)
        || uriInfo.getQueryParameters().containsKey(ValueConstraintQuery.OLD_RESOLVE)
        || uriInfo.getQueryParameters().containsKey(ValueConstraintQuery.RESOLVE))) {
      return new ValueConstraintWriteGate.TransitionRequest(null, ValueConstraintWriteGate.Refusal.UNEXPECTED_TRANSITION);
    }
    return ValueConstraintWriteGate.transition(method, values, verifiedInternalService());
  }

  /**
   * Whether the internal service filter authenticated this request. The filter refuses every other request before
   * it reaches a resource; checking its mark again keeps a transition closed if a route is ever exempted.
   */
  private boolean verifiedInternalService() {
    return request != null
        && Boolean.TRUE.equals(request.getAttribute(UserRateLimits.VERIFIED_INTERNAL_SERVICE));
  }

  /** Sets the identifier of a refusal when the request carries one. A create refusal has none to report. */
  private static CedarResponse.CedarResponseBuilder withId(CedarResponse.CedarResponseBuilder builder,
                                                           @Nullable String id) {
    return id == null ? builder : builder.id(id);
  }

  private static Response transitionRefusal(ValueConstraintWriteGate.Refusal refusal, CedarErrorKey errorKey,
                                            @Nullable String id) {
    CedarResponse.CedarResponseBuilder builder =
        refusal == ValueConstraintWriteGate.Refusal.TRUSTED_SERVICE_REQUIRED
            ? CedarResponse.forbidden() : CedarResponse.badRequest();
    return withId(builder, id)
        .errorKey(errorKey)
        .errorReasonKey(CedarErrorReasonKey.fromCode(refusal.code()))
        .parameter("path", ValueConstraintWriteGate.TRANSITION_PARAMETER)
        .message(refusal.message())
        .build();
  }

  /** 415 unless the body is JSON: the publisher sends a transition as JSON, the form the store keeps. */
  private @Nullable Response refuseNonJsonTransitionBody(CedarErrorKey errorKey, @Nullable String id) {
    MediaType bodyType = httpHeaders == null ? null : httpHeaders.getMediaType();
    if (bodyType != null && bodyType.isCompatible(MediaType.APPLICATION_JSON_TYPE)
        && !ArtifactYamlTranscoder.isYaml(bodyType)) {
      return null;
    }
    return withId(CedarResponse.unsupportedMediaType(), id)
        .errorKey(errorKey)
        .errorReasonKey(CedarErrorReasonKey.JSON_BODY_REQUIRED)
        .parameter("allowed media types", MediaType.APPLICATION_JSON)
        .message("A lifecycle transition carries a JSON body")
        .build();
  }

  /**
   * Refuses a publication whose lifecycle is not the draft's published revision: a status other than published, a
   * version that is not scalar or is below the draft's, changed predecessor links, or a version not above a
   * predecessor that is still published.
   */
  private @Nullable Response refusePublicationLifecycle(String id, ObjectNode document, JsonNode current)
      throws CedarException {
    CedarErrorKey errorKey = CedarErrorKey.VALUE_CONSTRAINT_NOT_UPDATED;
    JsonNode status = document.get(BIBO_STATUS);
    if (status == null || !status.isTextual() || !PUBLISHED_STATUS.equals(status.textValue())) {
      return transitionBodyRefusal(errorKey, id, "publishedStatusRequired", BIBO_STATUS,
          "A publication states the status " + PUBLISHED_STATUS);
    }
    JsonNode version = document.get(PAV_VERSION);
    if (version == null || !version.isTextual() || !ValueConstraintDocuments.isScalarVersion(version.textValue())) {
      return transitionBodyRefusal(errorKey, id, "invalidVersion", PAV_VERSION,
          "A version is three dot-separated numbers, such as 1.2.2, not " + version);
    }
    String draftVersion = current.path(PAV_VERSION).asText(null);
    if (ValueConstraintDocuments.isScalarVersion(draftVersion)
        && compareVersions(version.textValue(), draftVersion) < 0) {
      return transitionBodyRefusal(errorKey, id, "versionBelowDraft", PAV_VERSION,
          "A publication can not lower the draft's version " + draftVersion + " to " + version.textValue());
    }
    Response refusal = refuseLinkChange(errorKey, id, document, current);
    if (refusal != null) {
      return refusal;
    }
    JsonNode previous = current.get(PAV_PREVIOUS_VERSION);
    if (!isAbsent(previous)) {
      return refusePredecessor(errorKey, id, previous.asText(), version.textValue(), id);
    }
    return null;
  }

  /** Refuses a document whose predecessor links differ from the stored draft's. */
  private static @Nullable Response refuseLinkChange(CedarErrorKey errorKey, String id, JsonNode document,
                                                     JsonNode current) {
    for (String key : LINK_KEYS) {
      JsonNode stated = document.get(key);
      JsonNode stored = current.get(key);
      boolean same = isAbsent(stated) ? isAbsent(stored) : stated.equals(stored);
      if (!same) {
        return transitionBodyRefusal(errorKey, id, "lifecycleLinkChanged", key,
            "A publication restates " + key + " as the draft stores it: "
                + (isAbsent(stored) ? "(none)" : stored.toString()));
      }
    }
    return null;
  }

  /**
   * Refuses a predecessor that is not the exact identifier of a stored, published value constraint with a version
   * below {@code version}. A new successor, which {@code successorId} null marks, also needs a predecessor with no
   * successor yet; a draft that already follows the predecessor is excluded by its own identifier.
   */
  private @Nullable Response refusePredecessor(CedarErrorKey errorKey, @Nullable String id, String previousId,
                                               String version, @Nullable String successorId)
      throws CedarException {
    if (!ValueConstraintDocuments.isValueConstraintIri(previousId)) {
      return transitionBodyRefusal(errorKey, id, "predecessorInvalid", PAV_PREVIOUS_VERSION,
          "The predecessor must be named by its full value-constraint identifier");
    }
    ArtifactWithRevision<JsonNode> predecessor;
    try {
      predecessor = valueConstraintService.findValueConstraintWithRevision(previousId);
    } catch (IOException e) {
      throw new CedarProcessingException(e);
    }
    if (predecessor == null || !previousId.equals(predecessor.content().path(LinkedData.ID).asText(null))) {
      return transitionBodyRefusal(errorKey, id, "predecessorNotFound", PAV_PREVIOUS_VERSION,
          "No value constraint has the identifier " + previousId);
    }
    JsonNode stored = predecessor.content();
    if (!PUBLISHED_STATUS.equals(stored.path(BIBO_STATUS).asText(null))) {
      return transitionBodyRefusal(errorKey, id, "predecessorNotPublished", PAV_PREVIOUS_VERSION,
          "Only a published revision can have a successor, and " + previousId + " is a draft");
    }
    String predecessorVersion = stored.path(PAV_VERSION).asText(null);
    if (!ValueConstraintDocuments.isScalarVersion(predecessorVersion)
        || compareVersions(version, predecessorVersion) <= 0) {
      return transitionBodyRefusal(errorKey, id, "versionNotAbovePredecessor", PAV_VERSION,
          "The version " + version + " must be above the predecessor's version " + predecessorVersion);
    }
    if (successorId == null) {
      boolean exists;
      try {
        exists = valueConstraintService.hasSuccessor(previousId);
      } catch (IOException e) {
        throw new CedarProcessingException(e);
      }
      if (exists) {
        return withId(CedarResponse.conflict(), id)
            .errorKey(errorKey)
            .errorReasonKey(CedarErrorReasonKey.SUCCESSOR_EXISTS)
            .parameter("path", "/" + PAV_PREVIOUS_VERSION)
            .message("The value constraint " + previousId + " already has a successor")
            .build();
      }
    }
    return null;
  }

  /**
   * Refuses a publication that is not the draft frozen. Three checks apply, in order. Every value the draft stores,
   * other than the publication lifecycle and provenance, must reappear unchanged, so no stored pin or rule changes.
   * The artifact library checks each operand, including any transition to an explicit unversioned key.
   * The strict freezer, given no way to resolve a release, must find nothing left floating.
   */
  private static @Nullable Response refuseUnfrozenPublication(String id, ObjectNode document, JsonNode current) {
    CedarErrorKey errorKey = CedarErrorKey.VALUE_CONSTRAINT_NOT_UPDATED;
    String changed = firstChange(current, document, "", true);
    if (changed != null) {
      return transitionBodyRefusal(errorKey, id, "existingContentChanged", changed.isEmpty() ? "" : changed.substring(1),
          "A publication changes nothing the draft stores except its status and version. It may only add "
              + "terminology pins, and the value at " + (changed.isEmpty() ? "/" : changed) + " differs.");
    }
    if (!isFrozenPublication(current, document)) {
      return transitionBodyRefusal(errorKey, id, "notAFrozenPublication", "",
          "The publication changed the draft beyond its lifecycle and permitted terminology changes");
    }
    ObjectNode probe = document.deepCopy();
    try {
      StrictValueConstraintFreezer.freeze(probe, NO_RESOLUTION, RELEASES_VERIFIED_BY_PUBLISHER);
    } catch (IllegalStateException e) {
      return transitionBodyRefusal(errorKey, id, "unpinnedTerminology", "_valueConstraints",
          "Publication requires a verified release or an explicitly approved unversioned source: "
              + e.getMessage());
    }
    if (!probe.equals(document)) {
      return transitionBodyRefusal(errorKey, id, "unpinnedTerminology", "_valueConstraints",
          "Publication requires a verified release or an explicitly approved unversioned source");
    }
    return null;
  }

  /** The library's verdict, with a document it can not judge counted as not frozen. */
  private static boolean isFrozenPublication(JsonNode currentDraft, JsonNode candidate) {
    try {
      return StrictValueConstraintFreezer.isFrozenPublication(currentDraft, candidate);
    } catch (RuntimeException e) {
      logger.warn("The artifact library could not compare a publication with its draft: {}", e.getMessage());
      return false;
    }
  }

  /**
   * The JSON pointer of the first value {@code stored} holds that {@code candidate} does not hold unchanged, or
   * null when there is none. A null or absent stored value counts as absent and may be filled; an object may gain
   * keys; an array keeps its length. At the top level the publication lifecycle and provenance are skipped.
   */
  static @Nullable String firstChange(JsonNode stored, @Nullable JsonNode candidate, String path, boolean root) {
    if (stored.isNull()) {
      return null;
    }
    if (candidate == null || candidate.isNull()) {
      return path;
    }
    if (stored.isObject()) {
      if (!candidate.isObject()) {
        return path;
      }
      for (Iterator<Map.Entry<String, JsonNode>> it = stored.fields(); it.hasNext(); ) {
        Map.Entry<String, JsonNode> entry = it.next();
        if (root && PUBLICATION_MANAGED_KEYS.contains(entry.getKey())) {
          continue;
        }
        // The library subsequently checks the complete operand, including type, acronym, source
        // identity and absence of any previous pin. A stored release or other provider cannot move.
        if ("sourceSystem".equals(entry.getKey()) && "bioportal".equalsIgnoreCase(entry.getValue().asText())
            && ControlledTermVersionFreezer.CURRENT_SOURCE.equals(candidate.path("sourceSystem").textValue())
            && ControlledTermVersionFreezer.reviewedSource("bioportal", stored.path("sourceAcronym").asText())
            && stored.path("sourceAcronym").equals(candidate.path("sourceAcronym"))
            && !stored.hasNonNull("version") && !candidate.has("version")) continue;
        String change = firstChange(entry.getValue(), candidate.get(entry.getKey()),
            path + "/" + entry.getKey().replace("~", "~0").replace("/", "~1"), false);
        if (change != null) {
          return change;
        }
      }
      return null;
    }
    if (stored.isArray()) {
      if (!candidate.isArray() || candidate.size() != stored.size()) {
        return path;
      }
      for (int i = 0; i < stored.size(); i++) {
        String change = firstChange(stored.get(i), candidate.get(i), path + "/" + i, false);
        if (change != null) {
          return change;
        }
      }
      return null;
    }
    return stored.equals(candidate) ? null : path;
  }

  /** Compares two scalar versions numerically, part by part. */
  static int compareVersions(String a, String b) {
    String[] left = a.split("\\.");
    String[] right = b.split("\\.");
    for (int i = 0; i < 3; i++) {
      int comparison = new BigInteger(left[i]).compareTo(new BigInteger(right[i]));
      if (comparison != 0) {
        return comparison;
      }
    }
    return 0;
  }

  private static Response transitionBodyRefusal(CedarErrorKey errorKey, @Nullable String id, String reason,
                                                String key, String message) {
    return withId(CedarResponse.badRequest(), id)
        .errorKey(errorKey)
        .errorReasonKey(CedarErrorReasonKey.fromCode(reason))
        .parameter("path", "/" + key)
        .message(message)
        .build();
  }

  /**
   * The refusal of a publication of a revision that is already published. It names the published version and
   * carries the revision's ETag, so a publisher whose earlier attempt stored the publication but failed afterwards,
   * for instance in its graph update, can recognise the outcome and repair its own records. The published revision
   * itself is never replaced or returned to draft.
   */
  private Response alreadyPublished(String id, JsonNode current, long revision) {
    return CedarResponse.badRequest()
        .id(id)
        .header(HttpHeaders.ETAG, etag(revision))
        .errorKey(CedarErrorKey.PUBLISHED_ARTIFACT_CAN_NOT_BE_CHANGED)
        .errorReasonKey(CedarErrorReasonKey.ALREADY_PUBLISHED)
        .parameter("version", current.path(PAV_VERSION).asText(null))
        .message("The value constraint revision is already published and can not be changed. A publisher whose "
            + "earlier attempt may have succeeded reads this revision to reconcile its own records.")
        .build();
  }

  /** The refusal of a publication that another writer completed between the read and the store's replacement. */
  private Response publishedSinceRead(String id) {
    try {
      ArtifactWithRevision<JsonNode> current = valueConstraintService.findValueConstraintWithRevision(id);
      if (current != null) {
        JsonNode content = current.content();
        MongoUtils.removeIdField(content);
        return alreadyPublished(id, content, current.revision());
      }
    } catch (IOException | RuntimeException e) {
      logger.warn("Could not read {} after the store refused to publish it", id, e);
    }
    return publishedRefusal(id);
  }

  private static Response verbatimRefusal(String id) {
    return CedarResponse.badRequest()
        .id(id)
        .errorKey(CedarErrorKey.VERBATIM_WRITE_REFUSED)
        .message("A value constraint is always stored as the artifact library renders it, so a verbatim write is "
            + "not supported")
        .build();
  }

  // ---------------------------------------------------------------------------------------------- write steps

  /** Whether the deployment accepts composite rules; a configuration without the block keeps the default. */
  private boolean compositionEnabled() {
    return cedarConfig.getValueConstraintFeatures() == null || cedarConfig.getValueConstraintFeatures().isComposition();
  }

  /** 403 when the deployment has not enabled definition writes. Called only after authorization. */
  private @Nullable Response refuseWhenWritesDisabled(CedarErrorKey errorKey) {
    ValueConstraintWriteGate.Refusal refusal = ValueConstraintWriteGate.refusal(cedarConfig.getValueConstraintFeatures());
    return refusal == null ? null : CedarResponse.status(CedarResponseStatus.FORBIDDEN)
        .errorKey(errorKey).errorReasonKey(CedarErrorReasonKey.fromCode(refusal.code()))
        .message(refusal.message()).build();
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
        .errorReasonKey(CedarErrorReasonKey.fromCode(refusal.code()))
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
  private @Nullable Response refuseOtherThanNewDraft(ObjectNode document, boolean copy) {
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
          "A new value constraint is a draft. It is published by the separate publication transition.");
    }
    for (String link : copy ? List.of(PAV_PREVIOUS_VERSION) : LINK_KEYS) {
      if (!isAbsent(document.get(link))) {
        return lifecycleRefusal("lifecycleLinkRefused", link,
            "A new value constraint starts its own series, so it has no " + link + ". A successor draft is "
                + "created by the separate successor transition.");
      }
    }
    return null;
  }

  private static boolean isNewDraft(JsonNode document, @Nullable String sourceId) {
    return NEW_DRAFT_VERSION.equals(document.path(PAV_VERSION).asText(null))
        && DRAFT_STATUS.equals(document.path(BIBO_STATUS).asText(null))
        && isAbsent(document.get(PAV_PREVIOUS_VERSION))
        && (sourceId == null ? isAbsent(document.get(PAV_DERIVED_FROM))
            : sourceId.equals(document.path(PAV_DERIVED_FROM).asText(null)));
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
            .errorReasonKey(CedarErrorReasonKey.LIFECYCLE_CHANGE_REFUSED)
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
    Response compositionRefusal = ValueConstraintComposition.refusal(compositionEnabled(), document, errorKey);
    if (compositionRefusal != null) {
      throw new Refused(compositionRefusal);
    }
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
          .errorReasonKey(CedarErrorReasonKey.ROUND_TRIP_FAILED)
          .message(roundTripFailure)
          .build());
    }
    try {
      ValueConstraintDependencyCheck.verify(model, valueConstraintService::findValueConstraint);
    } catch (ValueConstraintException e) {
      throw new Refused(dependencyRefusal(errorKey, id, e));
    } catch (IOException e) {
      throw new CedarProcessingException(e);
    }
    return canonical;
  }

  /** The refusal of a definition whose references do not resolve to published coded revisions. */
  private static Response dependencyRefusal(CedarErrorKey errorKey, @Nullable String id, ValueConstraintException e) {
    return withId(CedarResponse.badRequest(), id)
        .header(CustomHttpConstants.HEADER_CEDAR_VALIDATION_STATUS, CedarValidationReport.IS_INVALID)
        .errorKey(errorKey)
        .errorReasonKey(ValueConstraintDependencyCheck.reason(e.failure()))
        .parameter("path", e.path())
        .parameter("failure", e.failure().code())
        .message("Invalid value constraint reference: " + e.detail())
        .build();
  }

  /**
   * A refusal the store gave a write the reference guard ran. The guard settles its reservation on any
   * {@link ArtifactRevisionConflictException}, so the store's own refusals travel through it in this wrapper and are
   * told apart from the guard's refusal of a referenced revision.
   */
  private static final class StoreRefusal extends ArtifactRevisionConflictException {
    private final transient RuntimeException refusal;

    StoreRefusal(RuntimeException refusal) {
      super("The store refused the write", refusal);
      this.refusal = refusal;
    }
  }

  /** A revision the definition references stopped being published, or is being deleted. Nothing was written. */
  private static final class ReferencedRevisionUnavailable extends Exception {
    ReferencedRevisionUnavailable(Throwable cause) {
      super(cause.getMessage(), cause);
    }
  }

  /**
   * Runs the write of a definition under the reference guard. The guard reserves every revision the definition
   * references against deletion, requires each to be published, and only then lets the write run. A definition
   * without references is written directly.
   *
   * @param expectedRevision the revision a replacement names, or -1 for a create
   * @throws ReferencedRevisionUnavailable when the guard refuses a referenced revision
   */
  private <T> T guardedWrite(ObjectNode canonical, long expectedRevision,
                             ValueConstraintReferenceGuard.ReferrerWrite<T> write)
      throws IOException, ArtifactServerResourceNotFoundException, ReferencedRevisionUnavailable {
    try {
      return referenceGuard.write(ValueConstraintReferenceGuard.Referrer.VALUE_CONSTRAINT, canonical,
          expectedRevision, () -> {
            try {
              return write.run();
            } catch (ArtifactRevisionConflictException | IllegalArgumentException refused) {
              throw new StoreRefusal(refused);
            }
          });
    } catch (StoreRefusal e) {
      throw e.refusal;
    } catch (ArtifactRevisionConflictException e) {
      throw new ReferencedRevisionUnavailable(e);
    }
  }

  /** The refusal of a write whose referenced revision was withdrawn or fenced for deletion while it ran. */
  private static Response referencedRevisionUnavailable(CedarErrorKey errorKey, @Nullable String id) {
    return withId(CedarResponse.conflict(), id)
        .errorKey(errorKey)
        .errorReasonKey(CedarErrorReasonKey.DEPENDENCY_UNAVAILABLE)
        .message("A value constraint this one references is no longer published, or is being deleted; nothing "
            + "was written")
        .build();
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
    CedarResponse.CedarResponseBuilder refusal = withId(CedarResponse.badRequest(), id)
        .header(CustomHttpConstants.HEADER_CEDAR_VALIDATION_STATUS, CedarValidationReport.IS_INVALID)
        .errorKey(errorKey)
        .errorReasonKey(ValueConstraintDependencyCheck.reason(e.reason()))
        .parameter("path", e.path())
        .message(e.getMessage());
    if (ValueConstraintFailure.DEPENDENCY_CYCLE.code().equals(e.reason())) {
      refusal.parameter("failure", e.reason());
    }
    return refusal.build();
  }

  private static Response lifecycleRefusal(String reason, String key, String message) {
    return CedarResponse.badRequest()
        .errorKey(CedarErrorKey.VALUE_CONSTRAINT_NOT_CREATED)
        .errorReasonKey(CedarErrorReasonKey.fromCode(reason))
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
                .header(HttpHeaders.ETAG, RevisionPreconditionParser.format(revision,
                    ArtifactYamlTranscoder.representation(false)));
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
    throw new UnsupportedOperationException("Value constraint deletion requires a concrete revision");
  }

  @Override
  protected void deleteArtifactInService(String id, long expectedRevision)
      throws IOException, ArtifactServerResourceNotFoundException {
    valueConstraintService.deleteValueConstraint(id, expectedRevision, referenceGuard);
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
