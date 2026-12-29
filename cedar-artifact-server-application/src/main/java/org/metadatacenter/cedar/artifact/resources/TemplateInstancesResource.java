package org.metadatacenter.cedar.artifact.resources;

import com.codahale.metrics.annotation.Timed;
import io.swagger.v3.oas.annotations.Operation;
import io.swagger.v3.oas.annotations.Parameter;
import io.swagger.v3.oas.annotations.enums.ParameterIn;
import io.swagger.v3.oas.annotations.headers.Header;
import io.swagger.v3.oas.annotations.media.Content;
import io.swagger.v3.oas.annotations.media.Schema;
import io.swagger.v3.oas.annotations.parameters.RequestBody;
import io.swagger.v3.oas.annotations.responses.ApiResponse;
import io.swagger.v3.oas.annotations.responses.ApiResponses;
import io.swagger.v3.oas.annotations.tags.Tag;
import io.swagger.v3.oas.annotations.security.SecurityRequirement;
import io.swagger.v3.oas.annotations.security.SecurityRequirementEntry;
import com.fasterxml.jackson.databind.JsonNode;
import org.metadatacenter.util.http.CedarError;
import org.metadatacenter.util.artifact.InstanceArtifactDocument;
import org.metadatacenter.config.CedarConfig;
import org.metadatacenter.constant.CustomHttpConstants;
import org.metadatacenter.constant.HttpConstants;
import org.metadatacenter.error.CedarErrorKey;
import org.metadatacenter.error.CedarErrorReasonKey;
import org.metadatacenter.error.CedarErrorPack;
import org.metadatacenter.exception.ArtifactServerResourceNotFoundException;
import org.metadatacenter.exception.CedarBadRequestException;
import org.metadatacenter.exception.CedarException;
import org.metadatacenter.exception.CedarProcessingException;
import org.metadatacenter.model.CedarResourceType;
import org.metadatacenter.model.request.OutputFormatType;
import org.metadatacenter.model.request.OutputFormatTypeDetector;
import org.metadatacenter.model.rdf.RdfConversionException;
import org.metadatacenter.model.trimmer.JsonLdDocument;
import org.metadatacenter.model.validation.report.CedarValidationReport;
import org.metadatacenter.model.validation.report.ValidationReport;
import org.metadatacenter.rest.assertion.noun.CedarRequestBody;
import org.metadatacenter.rest.context.CedarRequestContext;
import org.metadatacenter.server.dao.ArtifactWithRevision;
import org.metadatacenter.server.model.provenance.ProvenanceInfo;
import org.metadatacenter.server.security.model.auth.CedarPermission;
import org.metadatacenter.server.service.FieldNameInEx;
import org.metadatacenter.server.service.TemplateInstanceService;
import org.metadatacenter.server.service.TemplateService;
import org.metadatacenter.util.artifact.ArtifactYamlTranscoder;
import org.metadatacenter.util.http.CedarResponse;
import org.metadatacenter.util.mongo.MongoUtils;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import jakarta.ws.rs.*;
import jakarta.ws.rs.core.HttpHeaders;
import jakarta.ws.rs.core.MediaType;
import jakarta.ws.rs.core.Response;
import java.io.IOException;
import java.util.List;
import java.util.Optional;

import static org.metadatacenter.constant.CedarPathParameters.PP_ID;
import static org.metadatacenter.constant.CedarQueryParameters.*;
import static org.metadatacenter.rest.assertion.GenericAssertions.*;
import org.jspecify.annotations.Nullable;

@Path("/template-instances")
@Produces(MediaType.APPLICATION_JSON)
@Tag(name = "Template instances")
@SecurityRequirement(name = "", combine = {
    @SecurityRequirementEntry(name = "api_key"), @SecurityRequirementEntry(name = "artifact_service")})
public class TemplateInstancesResource extends AbstractArtifactCrudResource {

  private static final Logger logger = LoggerFactory.getLogger(TemplateInstancesResource.class);

  private final TemplateInstanceService<String, JsonNode> templateInstanceService;
  private final TemplateService<String, JsonNode> templateService;
  @jakarta.ws.rs.core.Context
  private jakarta.servlet.http.HttpServletRequest servletRequest;
  private static final String VALIDATED_TEMPLATE_REVISION = TemplateInstancesResource.class.getName() + ".templateRevision";

  private Long validatedTemplateRevision() {
    return java.util.Objects.requireNonNull((Long) servletRequest.getAttribute(VALIDATED_TEMPLATE_REVISION),
        "Instance writes must use the template revision validated by this request");
  }


  public TemplateInstancesResource(CedarConfig cedarConfig, TemplateInstanceService<String, JsonNode> templateInstanceService,
                                   TemplateService<String, JsonNode> templateService) {
    super(cedarConfig, CedarResourceType.INSTANCE, logger, "artifact instance", "artifact instances",
        cedarConfig.getArtifactRESTAPI().getSummaries().getInstance().getFields(), false);
    this.templateInstanceService = templateInstanceService;
    this.templateService = templateService;
  }

  @POST
  @Timed
  @Produces({MediaType.APPLICATION_JSON, HttpConstants.CONTENT_TYPE_APPLICATION_YAML, "application/yaml"})
  @Consumes({MediaType.APPLICATION_JSON, HttpConstants.CONTENT_TYPE_APPLICATION_YAML, "application/yaml"})
  @Operation(summary = "Create a template instance",
      description = "Create a template instance. " + ArtifactApiDocs.BODY_FORMAT + " The instance is validated "
          + "against the template it names in `schema:isBasedOn`; an invalid one is refused rather "
          + "than stored. The server mints the identifier, so the body must carry none, and must "
          + "carry a name.")
  @RequestBody(required = true, description = "The instance to store.",
      content = {
          @Content(mediaType = MediaType.APPLICATION_JSON,
              schema = @Schema(implementation = InstanceArtifactDocument.class)),
          @Content(mediaType = HttpConstants.CONTENT_TYPE_APPLICATION_YAML,
              schema = @Schema(implementation = InstanceArtifactDocument.class)),
          @Content(mediaType = "application/yaml",
              schema = @Schema(implementation = InstanceArtifactDocument.class))
      })
  @ApiResponses({
      @ApiResponse(responseCode = "201", description = "The stored instance",
          content = {
              @Content(mediaType = MediaType.APPLICATION_JSON,
                  schema = @Schema(implementation = InstanceArtifactDocument.class)),
              @Content(mediaType = HttpConstants.CONTENT_TYPE_APPLICATION_YAML,
                  schema = @Schema(implementation = InstanceArtifactDocument.class)),
              @Content(mediaType = "application/yaml",
                  schema = @Schema(implementation = InstanceArtifactDocument.class))
          },
          headers = {
              @Header(name = "Location", description = "URL of the created instance.",
                  schema = @Schema(type = "string")),
              @Header(name = "ETag", description = ArtifactApiDocs.ETAG, schema = @Schema(type = "string")),
              @Header(name = "CEDAR-Validation-Status", description = ArtifactApiDocs.VALIDATION_STATUS,
                  schema = @Schema(type = "string"))
          }),
      @ApiResponse(responseCode = "400", content = @Content(schema = @Schema(implementation = CedarError.class)),
          description = "The body is empty, carries an identifier, has no name, or failed validation"),
      @ApiResponse(responseCode = "401", content = @Content(schema = @Schema(implementation = CedarError.class)), description = "Unauthorized"),
      @ApiResponse(responseCode = "403", content = @Content(schema = @Schema(implementation = CedarError.class)), description = "Forbidden"),
      @ApiResponse(responseCode = "406", content = @Content(schema = @Schema(implementation = CedarError.class)), description = ArtifactApiDocs.NOT_ACCEPTABLE),
      @ApiResponse(responseCode = "415", content = @Content(schema = @Schema(implementation = CedarError.class)), description = "Unsupported media type"),
      @ApiResponse(responseCode = "500", content = @Content(schema = @Schema(implementation = CedarError.class)), description = "Internal server error")
  })
  public Response createTemplateInstance(
      @Parameter(description = "Accepted for wire compatibility and ignored: every write is validated.")
      @QueryParam(QP_SKIP_VALIDATION) Optional<Boolean> skipValidation,
      @Parameter(description = ArtifactApiDocs.COMPACT_ON_WRITE)
      @QueryParam(QP_COMPACT) Optional<Boolean> compactParam,
      String requestBody) throws CedarException {
    CedarRequestContext c = buildRequestContext();
    c.must(c.user()).be(LoggedIn);
    c.must(c.user()).have(CedarPermission.TEMPLATE_INSTANCE_CREATE);
    rejectCompactOnWriteOperations(compactParam);

    CedarRequestBody body = artifactRequestBody(requestBody, CedarResourceType.INSTANCE, templateService::findTemplate);
    c.must(body).be(NonEmpty);
    JsonNode templateInstance = body.requireJson();

    enforceMandatoryNullOrMissingId(templateInstance, CedarResourceType.INSTANCE, CedarErrorKey.TEMPLATE_INSTANCE_NOT_CREATED);
    enforceMandatoryName(templateInstance, CedarResourceType.INSTANCE, CedarErrorKey.TEMPLATE_INSTANCE_NOT_CREATED);

    ProvenanceInfo pi = provenanceUtil.build(c.requireCedarUser());
    setProvenanceAndId(CedarResourceType.INSTANCE, templateInstance, pi);

    // Kept in the signature for wire compatibility only. Artifact validation
    // is unconditional; honoring this legacy switch would reopen a path for an
    // unchecked instance to enter the repository. It previously also left the
    // response null when true, so it neither skipped nor stored coherently.
    ValidationReport validationReport = validateArtifact(templateInstance, false);
    ValidationReportLog.write(logger, validationReport);
    boolean canSave = validationReport.canSave();
    Response response;
    if (canSave) {
      response = storeArtifactInDatabase(templateInstance, pi, CedarErrorKey.TEMPLATE_INSTANCE_NOT_CREATED);
    } else {
      response = CedarResponse.badRequest()
          .message(concatenateValidationMessages(validationReport))
          .header(CustomHttpConstants.HEADER_CEDAR_VALIDATION_STATUS, CedarValidationReport.IS_INVALID)
          .errorKey(CedarErrorKey.INVALID_DATA)
          .errorReasonKey(CedarErrorReasonKey.VALIDATION_ERROR)
          .message("There was an error while validating the artifact")
          .object("validationReport", validationReport)
          .build();
    }
    return negotiateArtifactResponse(response, CedarResourceType.INSTANCE);
  }

  @GET
  @Timed
  @Path("/{id}")
  @Produces({MediaType.APPLICATION_JSON, HttpConstants.CONTENT_TYPE_APPLICATION_YAML, "application/yaml",
      "application/n-quads"})
  @Operation(summary = "Get a template instance",
      description = "Get a template instance by identifier. " + ArtifactApiDocs.READ_FORMAT + " An explicit `format` "
          + "names the representation directly and wins over Accept negotiation.")
  @ApiResponses({
      @ApiResponse(responseCode = "200", description = "The stored instance",
          content = {
              @Content(mediaType = MediaType.APPLICATION_JSON,
                  schema = @Schema(implementation = InstanceArtifactDocument.class)),
              @Content(mediaType = HttpConstants.CONTENT_TYPE_APPLICATION_YAML,
                  schema = @Schema(implementation = InstanceArtifactDocument.class)),
              @Content(mediaType = "application/yaml",
                  schema = @Schema(implementation = InstanceArtifactDocument.class)),
              @Content(mediaType = "application/n-quads", schema = @Schema(type = "string"))
          },
          headers = {
              @Header(name = "ETag", description = ArtifactApiDocs.ETAG, schema = @Schema(type = "string")),
              @Header(name = "Vary", description = "Accept, where the representation was negotiated "
                  + "rather than named by `format`.", schema = @Schema(type = "string"))
          }),
      @ApiResponse(responseCode = "400", content = @Content(schema = @Schema(implementation = CedarError.class)), description = "The identifier is invalid or the instance cannot be represented as RDF"),
      @ApiResponse(responseCode = "401", content = @Content(schema = @Schema(implementation = CedarError.class)), description = "Unauthorized"),
      @ApiResponse(responseCode = "403", content = @Content(schema = @Schema(implementation = CedarError.class)), description = "Forbidden"),
      @ApiResponse(responseCode = "404", content = @Content(schema = @Schema(implementation = CedarError.class)), description = "No such instance"),
      @ApiResponse(responseCode = "406", content = @Content(schema = @Schema(implementation = CedarError.class)), description = ArtifactApiDocs.NOT_ACCEPTABLE),
      @ApiResponse(responseCode = "500", content = @Content(schema = @Schema(implementation = CedarError.class)), description = "Internal server error")
  })
  public Response findTemplateInstance(
      @Parameter(description = "Instance identifier, as a bare UUID or a percent-encoded absolute IRI.", required = true,
          schema = @Schema(type = "string", pattern = ArtifactApiDocs.ID_PATTERN))
      @PathParam(PP_ID) String id,
      @Parameter(description = "Output representation; overrides Accept. Unknown or repeated values return 400.",
          schema = @Schema(type = "string", allowableValues = {"jsonld", "json", "yaml", "rdf-nquad"}))
      @QueryParam(QP_FORMAT) Optional<String> format,
      @Parameter(description = ArtifactApiDocs.COMPACT_ON_READ)
      @QueryParam(QP_COMPACT) Optional<Boolean> compactParam) throws CedarException {
    CedarRequestContext c = buildRequestContext();
    c.must(c.user()).be(LoggedIn);
    id = linkedDataUtil.resolveResourceId(CedarResourceType.INSTANCE, id);
    c.must(id).be(ValidUrl);
    c.must(c.user()).have(CedarPermission.TEMPLATE_INSTANCE_READ);

    // An explicit format names the representation, so it wins over Accept negotiation. Accept may
    // name N-Quads too, which is the representation that format=rdf-nquad selects.
    boolean negotiated = format.isEmpty();
    boolean explicitYaml = format.filter("yaml"::equals).isPresent();
    Optional<MediaType> responseType = Optional.empty();
    if (negotiated || explicitYaml) {
      responseType = ArtifactYamlTranscoder.negotiateInstanceResponseType(httpHeaders.getAcceptableMediaTypes());
      if (ArtifactYamlTranscoder.APPLICATION_NQUADS_TYPE.equals(responseType.get())) {
        format = Optional.of(OutputFormatType.RDF_NQUAD.getValue());
      }
    }

    ArtifactWithRevision<JsonNode> snapshot;
    try {
      snapshot = findArtifactWithRevisionInService(id);
    } catch (IOException e) {
      return CedarResponse.internalServerError()
          .id(id)
          .errorKey(CedarErrorKey.TEMPLATE_INSTANCE_NOT_FOUND)
          .message("The artifact instance can not be found by id:" + id)
          .exception(e)
          .build();
    }
    if (snapshot == null) {
      return CedarResponse.notFound()
          .id(id)
          .errorKey(CedarErrorKey.TEMPLATE_INSTANCE_NOT_FOUND)
          .message("The artifact instance can not be found by id:" + id)
          .build();
    } else {
      JsonNode templateInstance = snapshot.content();
      MongoUtils.removeIdField(templateInstance);
      long revision = snapshot.revision();
      boolean compact = compactParam.isPresent() && compactParam.get();
      if ((format.isEmpty() || explicitYaml) && ArtifactYamlTranscoder.isYaml(responseType.get())) {
        try {
          String yaml = ArtifactYamlTranscoder.jsonToYaml(templateInstance, CedarResourceType.INSTANCE, compact);
          return Response.ok()
              .header(HttpHeaders.ETAG, etag(revision, responseType.get(), compact))
              .header(HttpHeaders.VARY, HttpHeaders.ACCEPT)
              .entity(yaml)
              .type(responseType.get())
              .build();
        } catch (ArtifactYamlTranscoder.UnreadableArtifactException e) {
          if (!acceptsJson()) {
            return noYamlFormResponse(id, CedarResourceType.INSTANCE, e);
          }
        }
      }
      OutputFormatType formatType = OutputFormatTypeDetector.detectFormat(format);
      Response.ResponseBuilder responseBuilder = Response.fromResponse(
          sendFormattedTemplateInstance(templateInstance, formatType))
          .header(HttpHeaders.ETAG, etag(revision, formatType));
      if (negotiated) {
        responseBuilder.header(HttpHeaders.VARY, HttpHeaders.ACCEPT);
      }
      return responseBuilder.build();
    }
  }

  @GET
  @Timed
  @Operation(summary = "List template instances",
      description = "List template instances, one page at a time. The body carries the page's artifacts "
          + "beside the size of the whole collection and links to the neighbouring pages. An offset past "
          + "the end answers an empty page.")
  @ApiResponses({
      @ApiResponse(responseCode = "200", description = "A page of instances",
          content = @Content(mediaType = MediaType.APPLICATION_JSON,
              schema = @Schema(implementation = ArtifactPage.OfInstances.class))),
      @ApiResponse(responseCode = "400", content = @Content(schema = @Schema(implementation = CedarError.class)), description = "The limit or offset is out of range, a field name can not be selected, or field_names is combined with summary=true"),
      @ApiResponse(responseCode = "401", content = @Content(schema = @Schema(implementation = CedarError.class)), description = "Unauthorized"),
      @ApiResponse(responseCode = "403", content = @Content(schema = @Schema(implementation = CedarError.class)), description = "Forbidden"),
      @ApiResponse(responseCode = "500", content = @Content(schema = @Schema(implementation = CedarError.class)), description = "Internal server error")
  })
  public Response findAllTemplateInstances(
      @Parameter(description = ArtifactApiDocs.LIMIT, schema = @Schema(minimum = "1", maximum = "500", defaultValue = "100"))
      @QueryParam(QP_LIMIT) Optional<Integer> limitParam,
      @Parameter(description = ArtifactApiDocs.OFFSET, schema = @Schema(minimum = "0", defaultValue = "0"))
      @QueryParam(QP_OFFSET) Optional<Integer> offsetParam,
      @Parameter(description = ArtifactApiDocs.SUMMARY)
      @QueryParam(QP_SUMMARY) Optional<Boolean> summaryParam,
      @Parameter(description = ArtifactApiDocs.FIELD_NAMES)
      @QueryParam(QP_FIELD_NAMES) Optional<String> fieldNamesParam) throws CedarException {
    return findAllArtifacts(limitParam, offsetParam, summaryParam, fieldNamesParam,
        CedarPermission.TEMPLATE_INSTANCE_READ, CedarErrorKey.TEMPLATE_INSTANCES_NOT_LISTED);
  }

  @PUT
  @Timed
  @Path("/{id}")
  @Produces({MediaType.APPLICATION_JSON, HttpConstants.CONTENT_TYPE_APPLICATION_YAML, "application/yaml"})
  @Consumes({MediaType.APPLICATION_JSON, HttpConstants.CONTENT_TYPE_APPLICATION_YAML, "application/yaml"})
  @Operation(summary = "Replace a template instance",
      description = "Replace a template instance, or create one at a client-supplied identifier that "
          + "does not yet exist. " + ArtifactApiDocs.BODY_FORMAT + " Replacing an instance that exists is "
          + "conditional: the current ETag must be supplied in If-Match, so a write can not silently "
          + "overwrite one that landed since the instance was read.",
      parameters = @Parameter(in = ParameterIn.HEADER, name = "If-Match",
          description = ArtifactApiDocs.IF_MATCH_FOR_CREATE_OR_REPLACE, schema = @Schema(type = "string")))
  @RequestBody(required = true, description = "The instance to store at that identifier.",
      content = {
          @Content(mediaType = MediaType.APPLICATION_JSON,
              schema = @Schema(implementation = InstanceArtifactDocument.class)),
          @Content(mediaType = HttpConstants.CONTENT_TYPE_APPLICATION_YAML,
              schema = @Schema(implementation = InstanceArtifactDocument.class)),
          @Content(mediaType = "application/yaml",
              schema = @Schema(implementation = InstanceArtifactDocument.class))
      })
  @ApiResponses({
      @ApiResponse(responseCode = "200", description = "The replaced instance",
          content = {
              @Content(mediaType = MediaType.APPLICATION_JSON,
                  schema = @Schema(implementation = InstanceArtifactDocument.class)),
              @Content(mediaType = HttpConstants.CONTENT_TYPE_APPLICATION_YAML,
                  schema = @Schema(implementation = InstanceArtifactDocument.class)),
              @Content(mediaType = "application/yaml",
                  schema = @Schema(implementation = InstanceArtifactDocument.class))
          },
          headers = {
              @Header(name = "ETag", description = ArtifactApiDocs.ETAG, schema = @Schema(type = "string")),
              @Header(name = "CEDAR-Validation-Status", description = ArtifactApiDocs.VALIDATION_STATUS,
                  schema = @Schema(type = "string"))
          }),
      @ApiResponse(responseCode = "201", description = "An instance created at the supplied identifier",
          content = {
              @Content(mediaType = MediaType.APPLICATION_JSON,
                  schema = @Schema(implementation = InstanceArtifactDocument.class)),
              @Content(mediaType = HttpConstants.CONTENT_TYPE_APPLICATION_YAML,
                  schema = @Schema(implementation = InstanceArtifactDocument.class)),
              @Content(mediaType = "application/yaml",
                  schema = @Schema(implementation = InstanceArtifactDocument.class))
          },
          headers = @Header(name = "ETag", description = ArtifactApiDocs.ETAG, schema = @Schema(type = "string"))),
      @ApiResponse(responseCode = "400", content = @Content(schema = @Schema(implementation = CedarError.class)), description = "The body is empty, has no name, or failed validation"),
      @ApiResponse(responseCode = "401", content = @Content(schema = @Schema(implementation = CedarError.class)), description = "Unauthorized"),
      @ApiResponse(responseCode = "403", content = @Content(schema = @Schema(implementation = CedarError.class)), description = "Forbidden"),
      @ApiResponse(responseCode = "406", content = @Content(schema = @Schema(implementation = CedarError.class)), description = ArtifactApiDocs.NOT_ACCEPTABLE),
      @ApiResponse(responseCode = "412", content = @Content(schema = @Schema(implementation = CedarError.class)), description = ArtifactApiDocs.PRECONDITION_FAILED),
      @ApiResponse(responseCode = "415", content = @Content(schema = @Schema(implementation = CedarError.class)), description = "Unsupported media type"),
      @ApiResponse(responseCode = "428", content = @Content(schema = @Schema(implementation = CedarError.class)), description = ArtifactApiDocs.PRECONDITION_REQUIRED),
      @ApiResponse(responseCode = "500", content = @Content(schema = @Schema(implementation = CedarError.class)), description = "Internal server error")
  })
  public Response updateTemplateInstance(
      @Parameter(description = "Instance identifier, as a bare UUID or a percent-encoded absolute IRI.", required = true,
          schema = @Schema(type = "string", pattern = ArtifactApiDocs.ID_PATTERN))
      @PathParam(PP_ID) String id,
      @Parameter(description = ArtifactApiDocs.COMPACT_ON_WRITE)
      @QueryParam(QP_COMPACT) Optional<Boolean> compactParam,
      @Parameter(description = ArtifactApiDocs.VERBATIM)
      @QueryParam(QP_VERBATIM) Optional<Boolean> verbatimParam,
      String requestBody) throws CedarException {
    CedarRequestContext c = buildRequestContext();
    c.must(c.user()).be(LoggedIn);
    id = linkedDataUtil.resolveResourceId(CedarResourceType.INSTANCE, id);
    c.must(id).be(ValidUrl);
    rejectCompactOnWriteOperations(compactParam);

    JsonNode currentTemplateInstance;
    Long currentRevision = null;
    try {
      ArtifactWithRevision<JsonNode> snapshot = findArtifactWithRevisionInService(id);
      if (snapshot == null) {
        currentTemplateInstance = null;
        c.must(c.user()).have(CedarPermission.TEMPLATE_INSTANCE_CREATE);
        if (c.getIfMatchHeader() != null && !c.getIfMatchHeader().isBlank()) {
          return movedOnResponse(id, null);
        }
      } else {
        currentTemplateInstance = snapshot.content();
        c.must(c.user()).have(CedarPermission.TEMPLATE_INSTANCE_UPDATE);
        currentRevision = snapshot.revision();
        Response preconditionFailure = enforceIfMatch(c.getIfMatchHeader(), currentRevision, id);
        if (preconditionFailure != null) {
          return preconditionFailure;
        }
      }
    } catch (IOException e) {
      throw new CedarProcessingException(e);
    }

    boolean verbatim = verbatimParam != null && verbatimParam.isPresent() && verbatimParam.get();
    if (verbatim) {
      c.must(c.user()).have(CedarPermission.WRITE_ARTIFACT_VERBATIM);
      Response refusal = refuseVerbatimWriteWeCannotHonour(id, currentTemplateInstance);
      if (refusal != null) {
        return refusal;
      }
    }

    CedarRequestBody body = artifactRequestBody(requestBody, CedarResourceType.INSTANCE, templateService::findTemplate);
    c.must(body).be(NonEmpty);
    JsonNode newInstance = body.requireJson();

    enforceMandatoryFieldsInPut(id, newInstance, CedarResourceType.INSTANCE, CedarErrorKey.TEMPLATE_INSTANCE_NOT_UPDATED);
    enforceMandatoryName(newInstance, CedarResourceType.INSTANCE, CedarErrorKey.TEMPLATE_INSTANCE_NOT_UPDATED);

    if (verbatim) {
      Response refusal = refuseVerbatimChildIdentifiers(newInstance, CedarResourceType.INSTANCE);
      if (refusal != null) {
        return refusal;
      }
    }

    ProvenanceInfo pi = provenanceUtil.build(c.requireCedarUser());
    if (!verbatim) {
      stampProvenanceForPut(newInstance, currentTemplateInstance, pi);

      // add template-element-instance ids if needed. For instance, this may be needed if new items are added to an
      // array
      // of template-element instances
      linkedDataUtil.addElementInstanceIds(newInstance, CedarResourceType.INSTANCE);
      // and name any attribute added during the edit
      linkedDataUtil.addAttributeValuePropertyIris(newInstance, CedarResourceType.INSTANCE);
    }

    {
      ValidationReport validationReport = validateArtifact(newInstance, verbatim);
      ValidationReportLog.write(logger, validationReport);
      if (!validationReport.canSave()) {
        Response response = CedarResponse.badRequest()
            .header(CustomHttpConstants.HEADER_CEDAR_VALIDATION_STATUS, CedarValidationReport.IS_INVALID)
            .errorKey(CedarErrorKey.INVALID_DATA)
            .errorReasonKey(CedarErrorReasonKey.VALIDATION_ERROR)
            .message(updateValidationErrorMessage(validationReport))
            .object("validationReport", validationReport)
            .build();
        return negotiateArtifactResponse(response, CedarResourceType.INSTANCE);
      }
    }

    Response response = updateOrCreateArtifactInDatabase(id, newInstance, pi, c,
        CedarErrorKey.TEMPLATE_INSTANCE_NOT_CREATED, CedarErrorKey.TEMPLATE_INSTANCE_NOT_UPDATED,
        verbatim, currentTemplateInstance, currentRevision);
    return negotiateArtifactResponse(response, CedarResourceType.INSTANCE);
  }

  @DELETE
  @Timed
  @Path("/{id}")
  @Operation(summary = "Delete a template instance",
      description = "Delete a template instance. Conditional on the current ETag, so a delete can not "
          + "discard a revision written since the instance was read.",
      parameters = @Parameter(in = ParameterIn.HEADER, name = "If-Match", required = true,
          description = ArtifactApiDocs.IF_MATCH_REQUIRED, schema = @Schema(type = "string")))
  @ApiResponses({
      @ApiResponse(responseCode = "204", description = "Deleted"),
      @ApiResponse(responseCode = "400", content = @Content(schema = @Schema(implementation = CedarError.class)), description = "The identifier is not a valid URL"),
      @ApiResponse(responseCode = "401", content = @Content(schema = @Schema(implementation = CedarError.class)), description = "Unauthorized"),
      @ApiResponse(responseCode = "403", content = @Content(schema = @Schema(implementation = CedarError.class)), description = "Forbidden"),
      @ApiResponse(responseCode = "404", content = @Content(schema = @Schema(implementation = CedarError.class)), description = "No such instance"),
      @ApiResponse(responseCode = "412", content = @Content(schema = @Schema(implementation = CedarError.class)), description = ArtifactApiDocs.PRECONDITION_FAILED),
      @ApiResponse(responseCode = "428", content = @Content(schema = @Schema(implementation = CedarError.class)), description = ArtifactApiDocs.PRECONDITION_REQUIRED),
      @ApiResponse(responseCode = "500", content = @Content(schema = @Schema(implementation = CedarError.class)), description = "Internal server error")
  })
  public Response deleteTemplateInstance(
      @Parameter(description = "Instance identifier, as a bare UUID or a percent-encoded absolute IRI.", required = true,
          schema = @Schema(type = "string", pattern = ArtifactApiDocs.ID_PATTERN))
      @PathParam(PP_ID) String id) throws CedarException {
    CedarRequestContext c = buildRequestContext();
    c.must(c.user()).be(LoggedIn);
    id = linkedDataUtil.resolveResourceId(CedarResourceType.INSTANCE, id);
    c.must(id).be(ValidUrl);
    c.must(c.user()).have(CedarPermission.TEMPLATE_INSTANCE_DELETE);
    return deleteArtifactFromDatabase(c, id, CedarErrorKey.TEMPLATE_INSTANCE_NOT_FOUND,
        CedarErrorKey.TEMPLATE_INSTANCE_NOT_DELETED);
  }

  @Override
  protected ArtifactWithRevision<JsonNode> createArtifactWithRevisionInService(JsonNode artifact) throws IOException {
    return templateInstanceService.createTemplateInstanceWithRevision(artifact, validatedTemplateRevision());
  }

  @Override
  protected @Nullable ArtifactWithRevision<JsonNode> findArtifactWithRevisionInService(String id) throws IOException {
    return templateInstanceService.findTemplateInstanceWithRevision(id);
  }

  @Override
  protected JsonNode updateArtifactInService(String id, JsonNode content, long expectedRevision) throws IOException,
      ArtifactServerResourceNotFoundException {
    return templateInstanceService.updateTemplateInstance(id, content, expectedRevision, validatedTemplateRevision());
  }

  @Override
  protected void deleteArtifactInService(String id) throws IOException, ArtifactServerResourceNotFoundException {
    templateInstanceService.deleteTemplateInstance(id);
  }

  @Override
  protected void deleteArtifactInService(String id, long expectedRevision)
      throws IOException, ArtifactServerResourceNotFoundException {
    templateInstanceService.deleteTemplateInstance(id, expectedRevision);
  }

  @Override
  protected List<JsonNode> findAllArtifactsInService(Integer limit, Integer offset, @Nullable List<String> fieldNames,
                                                     FieldNameInEx includeExclude) throws IOException {
    return templateInstanceService.findAllTemplateInstances(limit, offset, fieldNames, includeExclude);
  }

  @Override
  protected long countArtifactsInService() {
    return templateInstanceService.count();
  }

  /**
   * Validates the instance against the template it is based on, and prunes what that template shows to
   * be dead.
   *
   * <p>The prune belongs here because this is where the template is: it is fetched to validate against,
   * on create and on update alike, and an instance whose template cannot be found is refused by that
   * fetch rather than stored. Removing a term needs the template — only it tells an attribute nobody
   * names any more from a child the instance has not filled in — so doing it anywhere else would mean
   * loading the template twice or reaching for one from a class that has no way to.
   *
   * <p>It runs before validation rather than after, because a term for an attribute that no longer
   * exists is not something the instance should be judged on.
   *
   * <p>Nothing prunes a verbatim write. It stores the document its caller stated, and a repair that
   * reported success while storing something else would leave the audit that follows it reading back a
   * document neither side ever agreed on. An instance whose orphan terms make it invalid is refused
   * there rather than silently corrected.
   */
  @Override
  protected ValidationReport validateArtifact(JsonNode templateInstance, boolean verbatim) throws CedarException {
    try {
      var templateSnapshot = getSchemaSourceWithRevision(templateService, templateInstance);
      JsonNode instanceSchema = templateSnapshot.content();
      servletRequest.setAttribute(VALIDATED_TEMPLATE_REVISION, templateSnapshot.revision());
      if (!verbatim) {
        linkedDataUtil.pruneOrphanPropertyIris(templateInstance, instanceSchema, CedarResourceType.INSTANCE);
      }
      return validateTemplateInstance(templateInstance, instanceSchema);
    } catch (IOException e) {
      throw new CedarProcessingException(e);
    }
  }

  private Response sendFormattedTemplateInstance(JsonNode templateInstance, OutputFormatType formatType) throws CedarException {
    // A switch expression over the enum, with no default: a format this cannot render is a compile
    // error, not a runtime 500 with no decided status.
    return switch (formatType) {
      case JSONLD -> Response.ok(templateInstance, MediaType.APPLICATION_JSON).build();
      case JSON -> Response.ok(getJsonString(templateInstance), MediaType.APPLICATION_JSON).build();
      case RDF_NQUAD -> Response.ok(getRdfString(templateInstance), "application/n-quads").build();
    };
  }

  private JsonNode getJsonString(JsonNode templateInstance) {
    return new JsonLdDocument(templateInstance).asJson();
  }

  private String getRdfString(JsonNode templateInstance) throws CedarException {
    try {
      return new JsonLdDocument(templateInstance).asRdf();
    } catch (RdfConversionException e) {
      throw new CedarBadRequestException(new CedarErrorPack()
          .errorKey(CedarErrorKey.INVALID_DATA)
          .message("The stored instance could not be converted to RDF: " + e.getMessage()));
    }
  }

}
