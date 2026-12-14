package org.metadatacenter.cedar.artifact.resources;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.mongodb.MongoException;
import org.metadatacenter.artifacts.model.core.Artifact;
import org.metadatacenter.artifacts.model.core.ElementSchemaArtifact;
import org.metadatacenter.artifacts.model.core.FieldSchemaArtifact;
import org.metadatacenter.artifacts.model.core.TemplateInstanceArtifact;
import org.metadatacenter.artifacts.model.core.TemplateSchemaArtifact;
import org.metadatacenter.artifacts.model.reader.ArtifactParseException;
import org.metadatacenter.artifacts.model.reader.JsonArtifactReader;
import org.metadatacenter.artifacts.model.renderer.JsonArtifactRenderer;
import org.metadatacenter.artifacts.model.tools.YamlSerializer;
import org.metadatacenter.cedar.util.dw.CedarMicroserviceResource;
import org.metadatacenter.config.CedarConfig;
import org.metadatacenter.constant.LinkedData;
import org.metadatacenter.error.CedarErrorKey;
import org.metadatacenter.error.CedarErrorPack;
import org.metadatacenter.exception.CedarBadRequestException;
import org.metadatacenter.exception.CedarException;
import org.metadatacenter.exception.CedarProcessingException;
import org.metadatacenter.exception.CedarRequestBodyMissingFieldException;
import org.metadatacenter.model.CedarResourceType;
import org.metadatacenter.model.core.CedarModelVocabulary;
import org.metadatacenter.model.validation.CedarValidator;
import org.metadatacenter.model.validation.ModelValidator;
import org.metadatacenter.model.validation.report.CedarValidationReport;
import org.metadatacenter.model.validation.report.ErrorItem;
import org.metadatacenter.model.validation.report.ValidationReport;
import org.metadatacenter.rest.assertion.noun.CedarRequestBody;
import org.metadatacenter.rest.context.HttpRequestEmptyBody;
import org.metadatacenter.rest.context.HttpRequestJsonBody;
import org.metadatacenter.rest.exception.CedarAssertionException;
import org.metadatacenter.server.RevisionPrecondition;
import org.metadatacenter.server.model.provenance.ProvenanceInfo;
import org.metadatacenter.server.service.TemplateService;
import org.metadatacenter.util.JsonPointerValuePair;
import org.metadatacenter.util.ModelUtil;
import org.metadatacenter.util.artifact.ArtifactYamlTranscoder;
import org.metadatacenter.util.http.RevisionPreconditionParser;
import org.metadatacenter.util.json.JsonMapper;
import org.metadatacenter.util.mongo.MongoUtils;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import jakarta.ws.rs.core.HttpHeaders;
import jakarta.ws.rs.core.MediaType;
import jakarta.ws.rs.core.Response;
import java.io.IOException;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Iterator;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.function.BiFunction;
import java.util.function.Function;

import static com.fasterxml.jackson.databind.node.JsonNodeType.NULL;
import org.jspecify.annotations.Nullable;

public abstract class AbstractArtifactServerResource extends CedarMicroserviceResource {

  private static final Logger log = LoggerFactory.getLogger(AbstractArtifactServerResource.class);

  protected static List<String> FIELD_NAMES_EXCLUSION_LIST = List.of();

  protected AbstractArtifactServerResource(CedarConfig cedarConfig) {
    super(cedarConfig);
    FIELD_NAMES_EXCLUSION_LIST = new ArrayList<>();
    FIELD_NAMES_EXCLUSION_LIST.addAll(cedarConfig.getArtifactRESTAPI().getExcludedFields());
  }

  protected void setProvenanceAndId(CedarResourceType cedarResourceType, JsonNode element, ProvenanceInfo pi) {
    if ((element.get(LinkedData.ID) != null) && (!NULL.equals(element.get(LinkedData.ID).getNodeType()))) {
      throw new IllegalArgumentException("Specifying " + LinkedData.ID + " for new objects is not allowed");
    }
    provenanceUtil.addProvenanceInfo(element, pi);

    String id = linkedDataUtil.buildNewLinkedDataId(cedarResourceType);
    ((ObjectNode) element).put(LinkedData.ID, id);

    // add template-element-instance ids (only for instances)
    linkedDataUtil.addElementInstanceIds(element, cedarResourceType);
    // and a property IRI for every attribute the instance names and has none for
    linkedDataUtil.addAttributeValuePropertyIris(element, cedarResourceType);
    // and for every child of a template or element that has none
    linkedDataUtil.addChildPropertyIris(element, cedarResourceType);
  }

  protected Boolean ensureSummary(Optional<Boolean> summary) {
    if (summary == null || !summary.isPresent()) {
      return false;
    } else {
      return summary.get();
    }
  }

  protected static @Nullable List<String> getAndCheckFieldNames(Optional<String> fieldNames, boolean summary) throws CedarException {
    if (fieldNames != null && fieldNames.isPresent()) {
      if (summary) {
        // The two select the fields the listing carries in different ways, so a request naming both
        // is the caller's to fix. The assertion type answers 400 by itself; the key says what.
        throw new CedarAssertionException(
            "It is not allowed to specify parameter 'field_names' and also set 'summary' to true!")
            .errorKey(CedarErrorKey.INVALID_INPUT)
            .parameter("field_names", fieldNames.get())
            .parameter("summary", true);
      } else if (fieldNames.get().length() > 0) {
        List<String> names = Arrays.asList(fieldNames.get().split(","));
        String refusal = fieldNameRefusal(names);
        if (refusal != null) {
          // MongoDB refuses these names in a projection, which used to surface as 500.
          throw new CedarAssertionException(refusal)
              .errorKey(CedarErrorKey.INVALID_INPUT)
              .parameter("field_names", fieldNames.get());
        }
        return names;
      }
    }
    return null;
  }

  /** Why MongoDB would refuse these field names as a projection, or null when it would accept them. */
  static @Nullable String fieldNameRefusal(List<String> names) {
    for (String name : names) {
      if (name.isEmpty()) {
        return "The parameter 'field_names' contains an empty field name";
      }
      if (name.indexOf('\0') >= 0) {
        return "A field name in the parameter 'field_names' contains a null character";
      }
      for (String segment : name.split("\\.", -1)) {
        if (segment.isEmpty()) {
          return "The field name '" + name + "' in the parameter 'field_names' has an empty path segment";
        }
        if (segment.startsWith("$")) {
          return "The field name '" + name + "' in the parameter 'field_names' has a path segment starting with '$'";
        }
      }
    }
    for (String name : names) {
      for (String other : names) {
        if (other.startsWith(name + ".")) {
          return "The field names '" + name + "' and '" + other + "' in the parameter 'field_names' overlap";
        }
      }
    }
    return null;
  }

  protected ValidationReport validateTemplate(JsonNode template) throws CedarException {
    try {
      ValidationReport report = withModelVerdict(newModelValidator().validateTemplate(template), template,
          (reader, artifact) -> reader.readTemplateSchemaArtifact(artifact));
      if (report.canSave() && report instanceof CedarValidationReport cedarReport) {
        SemanticValueVerification verification = semanticVerification();
        verification.defaults(template, "", cedarReport);
        verification.logUnavailable();
      }
      return report;
    } catch (Exception e) {
      throw new CedarProcessingException(e);
    }
  }

  protected ValidationReport validateTemplateElement(JsonNode templateElement) throws CedarException {
    try {
      ValidationReport report = withModelVerdict(newModelValidator().validateTemplateElement(templateElement), templateElement,
          (reader, artifact) -> reader.readElementSchemaArtifact(artifact));
      if (report.canSave() && report instanceof CedarValidationReport cedarReport) {
        SemanticValueVerification verification = semanticVerification();
        verification.defaults(templateElement, "", cedarReport);
        verification.logUnavailable();
      }
      return report;
    } catch (Exception e) {
      throw new CedarProcessingException(e);
    }
  }

  protected ValidationReport validateTemplateField(JsonNode templateField) throws CedarException {
    try {
      ValidationReport report = withModelVerdict(newModelValidator().validateTemplateField(templateField), templateField,
          (reader, artifact) -> reader.readFieldSchemaArtifact(artifact));
      if (report.canSave() && report instanceof CedarValidationReport cedarReport) {
        SemanticValueVerification verification = semanticVerification();
        verification.defaults(templateField, "", cedarReport);
        verification.logUnavailable();
      }
      return report;
    } catch (Exception e) {
      throw new CedarProcessingException(e);
    }
  }

  /**
   * The validator's report, with what the artifact library makes of the artifact added when the
   * validator found nothing wrong: the reader's refusal, or a rendering that fails.
   *
   * The validator checks an artifact against the CEDAR meta-schema, and an instance against its
   * template as well. The reader turns either into the model, and refuses some artifacts the
   * meta-schema accepts: a child stored under a reserved key, such as {@code @foo}, {@code __proto__}
   * or an attribute-value group named {@code name}, among them. Every editor and viewer reads an
   * artifact through the Java reader or its TypeScript twin, so an artifact the reader refuses is one
   * nothing can open, and one that cannot be rendered as JSON or YAML is one the server cannot serve
   * in that form. Refusing either here keeps the server from storing it.
   *
   * The model never replaces the validation it follows: an instance is still judged against its
   * template, and the checks run only on an artifact the validator accepts, so one defect is never
   * reported twice. They work on a copy, the renderings are discarded, and the artifact stored is the
   * one received.
   */
  private static ValidationReport withModelVerdict(ValidationReport report, JsonNode artifact,
                                                   BiFunction<JsonArtifactReader, ObjectNode, ? extends Artifact> read) {
    return withModelVerdict(report, artifact, read, RENDERINGS);
  }

  /** A form the server serves an artifact in, and how the model is written in it. */
  record Rendering(String format, Function<Artifact, ?> render) {}

  /** The renderings a client can ask for: the model as JSON, and the full YAML form. */
  static final List<Rendering> RENDERINGS = List.of(
      new Rendering("JSON", AbstractArtifactServerResource::renderJson),
      new Rendering("YAML", model -> YamlSerializer.getYAML(model, false, true)));

  static ValidationReport withModelVerdict(ValidationReport report, JsonNode artifact,
                                           BiFunction<JsonArtifactReader, ObjectNode, ? extends Artifact> read,
                                           List<Rendering> renderings) {
    if (!report.canSave() || !(artifact instanceof ObjectNode node)) {
      return report;
    }
    Artifact model;
    try {
      model = read.apply(new JsonArtifactReader(), node.deepCopy());
    } catch (ArtifactParseException e) {
      return withError(report, new ErrorItem(e.getParseErrorMessage(), e.getPath()));
    } catch (RuntimeException e) {
      return withError(report, new ErrorItem(String.valueOf(e.getMessage())));
    }
    for (Rendering rendering : renderings) {
      try {
        if (rendering.render().apply(model) == null) {
          return withError(report, new ErrorItem("The artifact can not be rendered as " + rendering.format()
              + ": renderer returned null"));
        }
      } catch (RuntimeException e) {
        return withError(report, new ErrorItem("The artifact can not be rendered as " + rendering.format() + ": "
            + e.getMessage()));
      }
    }
    return report;
  }

  private static Object renderJson(Artifact model) {
    JsonArtifactRenderer renderer = new JsonArtifactRenderer();
    if (model instanceof TemplateSchemaArtifact template) return renderer.renderTemplateSchemaArtifact(template);
    if (model instanceof ElementSchemaArtifact element) return renderer.renderElementSchemaArtifact(element);
    if (model instanceof FieldSchemaArtifact field) return renderer.renderFieldSchemaArtifact(field);
    if (model instanceof TemplateInstanceArtifact instance) return renderer.renderTemplateInstanceArtifact(instance);
    throw new IllegalArgumentException("No JSON rendering for " + model.getClass().getSimpleName());
  }

  private static ValidationReport withError(ValidationReport report, ErrorItem error) {
    if (report instanceof CedarValidationReport cedarReport) {
      cedarReport.addError(error);
      return cedarReport;
    }
    CedarValidationReport combined = CedarValidationReport.newEmptyReport();
    report.getWarnings().forEach(combined::addWarning);
    report.getErrors().forEach(combined::addError);
    combined.addError(error);
    return combined;
  }

  protected ValidationReport validateTemplateInstance(JsonNode templateInstance, JsonNode instanceSchema) throws CedarException {
    try {
      ValidationReport report = withModelVerdict(
          newModelValidator().validateTemplateInstance(templateInstance, instanceSchema), templateInstance,
          (reader, artifact) -> reader.readTemplateInstanceArtifact(artifact));
      if (report.canSave() && report instanceof CedarValidationReport cedarReport) {
        SemanticValueVerification verification = semanticVerification();
        verification.instance(templateInstance, instanceSchema, "", cedarReport);
        verification.logUnavailable();
      }
      return report;
    } catch (Exception e) {
      throw new CedarProcessingException(e);
    }
  }

  /**
   * The semantic checks of this request. Every validation of the request shares them, so the validation a
   * write runs after minting child identifiers reuses each answer the first validation received rather
   * than asking for it again. Minting changes no default and no value, so the second validation asks the
   * same questions. Outside a request each call gets checks of its own.
   */
  private SemanticValueVerification semanticVerification() {
    if (request != null && request.getAttribute(SEMANTIC_VERIFICATION) instanceof SemanticValueVerification shared) {
      return shared;
    }
    SemanticValueVerification verification = new SemanticValueVerification(
        cedarConfig.getServers().getTerminology().getBase(), cedarConfig.getServers().getBridge().getBase(),
        httpHeaders == null ? null : httpHeaders.getHeaderString(HttpHeaders.AUTHORIZATION));
    if (request != null) {
      request.setAttribute(SEMANTIC_VERIFICATION, verification);
    }
    return verification;
  }

  private static final String SEMANTIC_VERIFICATION = SemanticValueVerification.class.getName();

  private static ModelValidator newModelValidator() {
    return new CedarValidator();
  }

  /**
   * The identifier a body must carry to be created: the key, with null in it.
   *
   * <p>Only the server assigns an identifier, so a client asks for one rather than inventing one, and
   * null is how it asks. The key has to be there for the asking to be legible — a body that leaves it
   * out cannot be told from one that forgot, and the meta-schema agrees, typing {@code @id} as
   * {@code ["string", "null"]} and marking it required. That is also what makes a body createable and
   * valid at once: an omitted key was the single shape that created here and failed validation there.
   *
   * <p>A real IRI is refused as it always was. It asserts an identity nothing can resolve, and one the
   * server is about to replace.
   */
  protected void enforceMandatoryNullOrMissingId(JsonNode jsonObject, CedarResourceType resourceType, CedarErrorKey errorKey) throws CedarBadRequestException {
    JsonNode idInRequestNode = jsonObject.get(LinkedData.ID);
    if (idInRequestNode == null) {
      CedarErrorPack errorPack = new CedarErrorPack()
          .message("The " + resourceType.getValue() + " must contain a '" + LinkedData.ID
              + "' field, with null in it: the server assigns the identifier, and null is how a client asks for one.")
          .errorKey(errorKey)
          .parameter(LinkedData.ID, "missing");
      throw new CedarBadRequestException(errorPack);
    }
    if (!idInRequestNode.isNull()) {
      String idInRequest = idInRequestNode.asText();
      if (idInRequest != null) {
        CedarErrorPack errorPack = new CedarErrorPack()
            .message("The " + resourceType.getValue() + " must not contain a non-null '" + LinkedData.ID + "' field!")
            .errorKey(errorKey)
            .parameter(LinkedData.ID, idInRequest);
        throw new CedarBadRequestException(errorPack);
      }
    }
  }

  protected void enforceMandatoryName(JsonNode jsonObject, CedarResourceType resourceType, CedarErrorKey errorKey) throws CedarBadRequestException {
    JsonPointerValuePair namePair = ModelUtil.extractNameFromResource(resourceType, jsonObject);
    if (namePair.hasEmptyValue()) {
      throw new CedarRequestBodyMissingFieldException(namePair.getPointer(), errorKey);
    }
  }

  /**
   * A child of a template or element must declare which of the two artifact kinds it is, because the
   * identifier minted for a child takes its prefix from that declaration. The meta-schemas already require
   * '@type' on a child, and validation reports one that has none where it is, so a write calls this after
   * validating and before minting: the author is told by the validator, and the minting code is never asked
   * to guess. A multi-instance child with no 'items' object is refused here for the same reason.
   */
  protected void enforceChildArtifactTypes(JsonNode jsonObject, CedarResourceType resourceType, CedarErrorKey errorKey)
      throws CedarBadRequestException {
    if (resourceType != CedarResourceType.TEMPLATE && resourceType != CedarResourceType.ELEMENT) {
      return;
    }
    JsonNode properties = jsonObject.get("properties");
    if (properties == null || !properties.isObject()) {
      return;
    }
    Iterator<Map.Entry<String, JsonNode>> it = properties.fields();
    while (it.hasNext()) {
      Map.Entry<String, JsonNode> entry = it.next();
      JsonNode candidate = entry.getValue();
      if (!candidate.isObject() || candidate.get("type") == null || ModelUtil.isSpecialField(entry.getKey())) {
        continue;
      }
      String type = candidate.get("type").asText();
      JsonNode child = candidate;
      if ("array".equals(type)) {
        child = candidate.get("items");
        if (child == null || !child.isObject()) {
          throw new CedarBadRequestException(new CedarErrorPack()
              .message("The multi-instance child '" + entry.getKey() + "' must contain an 'items' object!")
              .parameter("property", entry.getKey())
              .errorKey(errorKey));
        }
      } else if (!"object".equals(type)) {
        continue;
      }
      if (!ModelUtil.hasRecognisedChildType(child)) {
        throw new CedarBadRequestException(new CedarErrorPack()
            .message("The child '" + entry.getKey() + "' must declare a recognised '" + LinkedData.TYPE + "' of "
                + CedarResourceType.AtType.FIELD + ", " + CedarResourceType.AtType.STATIC_FIELD + " or "
                + CedarResourceType.AtType.ELEMENT + "!")
            .parameter("property", entry.getKey())
            .errorKey(errorKey));
      }
    }
  }

  /**
   * Reports children whose identifier prefix contradicts their '@type', which earlier writes produced by
   * minting every child as a field. The write is not refused: the identifier is what other artifacts
   * already refer to, so replacing it belongs to a repair pass that can record what it changed. Logged so
   * that the affected artifacts can be found without reading the whole corpus first.
   */
  protected void reportMismatchedChildIdPrefixes(JsonNode jsonObject, CedarResourceType resourceType, String id) {
    if (resourceType != CedarResourceType.TEMPLATE && resourceType != CedarResourceType.ELEMENT) {
      return;
    }
    List<String> mismatched = ModelUtil.childrenWithMismatchedIdPrefix(jsonObject);
    if (!mismatched.isEmpty()) {
      log.warn("Artifact {} has {} child(ren) whose '@id' prefix contradicts their '{}': {}",
          id, mismatched.size(), LinkedData.TYPE, String.join(", ", mismatched));
    }
  }

  protected void enforceMandatoryFieldsInPut(String id, JsonNode jsonObject, CedarResourceType resourceType, CedarErrorKey errorKey) throws CedarBadRequestException {
    JsonNode idInRequestNode = jsonObject.get(LinkedData.ID);
    String idInRequest = null;
    if (idInRequestNode != null && !idInRequestNode.isNull()) {
      idInRequest = idInRequestNode.asText();
    }
    if (idInRequest == null) {
      CedarErrorPack errorPack = new CedarErrorPack()
          .message("The " + resourceType.getValue() + " must contain a non-null '" + LinkedData.ID + "' field!")
          .errorKey(errorKey);
      throw new CedarBadRequestException(errorPack);
    }
    if (!idInRequest.equals(id)) {
      CedarErrorPack errorPack = new CedarErrorPack()
          .message("The " + LinkedData.ID + " in the body must match the id in the URL!")
          .parameter("idInURL", id)
          .parameter("idInBody", idInRequest)
          .errorKey(errorKey);
      throw new CedarBadRequestException(errorPack);
    }
  }

  protected static JsonNode getSchemaSource(TemplateService<String, JsonNode> templateService, JsonNode templateInstance) throws IOException,
      CedarException {
    return getSchemaSourceWithRevision(templateService, templateInstance).content();
  }

  protected static org.metadatacenter.server.dao.ArtifactWithRevision<JsonNode> getSchemaSourceWithRevision(
      TemplateService<String, JsonNode> templateService, JsonNode templateInstance) throws IOException, CedarException {
    checkInstanceSchemaExists(templateInstance);
    String templateRefId = templateInstance.get(CedarModelVocabulary.SCHEMA_IS_BASED_ON).asText();
    var snapshot = templateService.findTemplateWithRevision(templateRefId);
    if (snapshot == null) {
      throw new CedarBadRequestException(
          new CedarErrorPack()
              .message("The artifact that this instance is based on can not be found.")
              .parameter(CedarModelVocabulary.SCHEMA_IS_BASED_ON, templateRefId)
              .errorKey(CedarErrorKey.INVALID_INPUT)
      );
    }
    MongoUtils.removeIdField(snapshot.content());
    return snapshot;
  }

  protected static JsonNode checkInstanceSchemaExists(JsonNode templateInstance) throws CedarException {
    JsonNode isBasedOnNode = templateInstance.path(CedarModelVocabulary.SCHEMA_IS_BASED_ON);
    if (isBasedOnNode.isMissingNode()) {
      throw new CedarRequestBodyMissingFieldException(CedarModelVocabulary.SCHEMA_IS_BASED_ON, CedarErrorKey
          .INVALID_INPUT);
    }
    return templateInstance;
  }

  protected String concatenateValidationMessages(ValidationReport validationReport) {
    StringBuilder sb = new StringBuilder();
    if (!validationReport.getErrors().isEmpty()) {
      for (ErrorItem ei : validationReport.getErrors()) {
        sb.append(ei.getMessage()).append("\n");
      }
    }
    return sb.toString();
  }

  // YAML content negotiation. Storage is JSON only: YAML is a request and response
  // representation, transcoded per request by ArtifactYamlTranscoder.

  /**
   * The representation the Accept header selects. It is never empty inside a resource method that declares
   * the types it produces, because Jersey answers 406 before the method runs when the header names none of
   * them, and those are the types negotiation chooses among.
   */
  protected Optional<MediaType> negotiatedArtifactResponseType() {
    return ArtifactYamlTranscoder.negotiateResponseType(httpHeaders.getAcceptableMediaTypes());
  }

  /** Whether the request accepts JSON at all, as a read falls back to when it can not produce YAML. */
  protected boolean acceptsJson() {
    return ArtifactYamlTranscoder.acceptsJson(httpHeaders.getAcceptableMediaTypes());
  }

  protected Response noYamlFormResponse(String id, CedarResourceType resourceType,
                                        ArtifactYamlTranscoder.UnreadableArtifactException e) {
    return Response.fromResponse(ArtifactYamlTranscoder.noYamlFormResponse(id, resourceType, e))
        .header(HttpHeaders.VARY, HttpHeaders.ACCEPT)
        .build();
  }

  /**
   * Reads a POST/PUT body into the JSON the storage layer expects. A body sent with Content-Type
   * application/yaml (or application/x-yaml) is transcoded; any other body is parsed as JSON.
   * The result is returned as a CedarRequestBody so callers keep asserting NonEmpty on it, with
   * the same outcome an empty or malformed body produced when the body came off the request
   * context.
   */
  protected CedarRequestBody artifactRequestBody(String requestBody, CedarResourceType resourceType)
      throws CedarException {
    return artifactRequestBody(requestBody, resourceType, null);
  }

  /**
   * As above, with the template lookup a YAML instance needs to be completed against. Only the
   * instance resource passes one; see {@link ArtifactYamlTranscoder#yamlToJsonString} for why the
   * completion belongs to the YAML path alone.
   */
  protected CedarRequestBody artifactRequestBody(String requestBody, CedarResourceType resourceType,
                                                 ArtifactYamlTranscoder.@Nullable TemplateResolver templateResolver)
      throws CedarException {
    if (requestBody == null || requestBody.trim().isEmpty()) {
      return new HttpRequestEmptyBody();
    }
    if (ArtifactYamlTranscoder.isYaml(httpHeaders.getMediaType())) {
      try {
        String json = ArtifactYamlTranscoder.yamlToJsonString(requestBody, resourceType, templateResolver);
        return new HttpRequestJsonBody(JsonMapper.STRICT_MAPPER.readTree(json));
      } catch (ArtifactYamlTranscoder.CompactYamlBodyException e) {
        throw new CedarBadRequestException(e.getMessage(), e);
      } catch (MongoException e) {
        // A YAML instance is completed against its template, read from the store. A store that fails
        // that read is not a malformed body: the shared mapper answers an outage as 503, without the
        // driver's account of the cluster that a 400 would carry to the caller.
        throw e;
      } catch (Exception e) {
        throw new CedarBadRequestException("There was an error converting the YAML request body to JSON", e);
      }
    }
    try {
      return new HttpRequestJsonBody(JsonMapper.STRICT_MAPPER.readTree(requestBody));
    } catch (Exception e) {
      throw new CedarBadRequestException("There was an error deserializing the request body", e);
    }
  }

  /**
   * Applies Accept-header negotiation to a write response, as {@link ArtifactYamlTranscoder} defines
   * it: the artifact's JSON is re-rendered as YAML when the client asked for YAML, and anything that
   * is not the artifact keeps the JSON it was built as.
   */
  protected Response negotiateArtifactResponse(Response jsonResponse, CedarResourceType resourceType) {
    Optional<MediaType> responseType = negotiatedArtifactResponseType();
    Response negotiated = ArtifactYamlTranscoder.negotiatedArtifactResponse(
        jsonResponse, resourceType, responseType);
    Response.ResponseBuilder responseBuilder = Response.fromResponse(negotiated)
        .header(HttpHeaders.VARY, HttpHeaders.ACCEPT);
    if (responseType.isPresent() && ArtifactYamlTranscoder.isYaml(negotiated.getMediaType())) {
      String currentEtag = negotiated.getHeaderString(HttpHeaders.ETAG);
      if (currentEtag != null) {
        RevisionPrecondition precondition = RevisionPreconditionParser.parse(currentEtag);
        if (precondition.revisions().size() == 1) {
          long revision = precondition.revisions().iterator().next();
          responseBuilder.header(HttpHeaders.ETAG, null)
              .header(HttpHeaders.ETAG, RevisionPreconditionParser.format(revision, "yaml"));
        }
      }
    }
    return responseBuilder.build();
  }

  /**
   * Rejects the compact query parameter on write operations. On a read it selects the lossy
   * compact YAML rendering; on a write it can only signal a misunderstanding, since write
   * responses always render the full form and compact bodies are rejected.
   */
  protected void rejectCompactOnWriteOperations(Optional<Boolean> compactParam) throws CedarBadRequestException {
    if (compactParam.isPresent()) {
      throw new CedarBadRequestException(new CedarErrorPack()
          .message("The compact parameter is not supported on write operations: write responses always render "
              + "the full form, and the compact form can not be stored. "
              + "See https://metadatacenter.readthedocs.io/en/latest/yaml-spec/minimal-and-full/"));
    }
  }
}
