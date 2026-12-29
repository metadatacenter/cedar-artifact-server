package org.metadatacenter.cedar.artifact.resources;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.NullNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.fasterxml.jackson.databind.node.TextNode;
import com.mongodb.MongoException;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.ws.rs.core.HttpHeaders;
import jakarta.ws.rs.core.MediaType;
import jakarta.ws.rs.core.MultivaluedHashMap;
import jakarta.ws.rs.core.MultivaluedMap;
import jakarta.ws.rs.core.Response;
import jakarta.ws.rs.core.UriBuilder;
import jakarta.ws.rs.core.UriInfo;
import org.jspecify.annotations.Nullable;
import org.junit.jupiter.api.Test;
import org.metadatacenter.artifacts.model.core.TemplateSchemaArtifact;
import org.metadatacenter.artifacts.model.core.TextField;
import org.metadatacenter.artifacts.model.renderer.JsonArtifactRenderer;
import org.metadatacenter.cedar.util.dw.ratelimit.UserRateLimits;
import org.metadatacenter.config.CedarConfig;
import org.metadatacenter.config.ValueConstraintFeaturesConfig;
import org.metadatacenter.config.environment.CedarEnvironmentVariableProvider;
import org.metadatacenter.model.SystemComponent;
import org.metadatacenter.constant.CustomHttpConstants;
import org.metadatacenter.constant.LinkedData;
import org.metadatacenter.error.CedarErrorKey;
import org.metadatacenter.exception.ArtifactServerResourceNotFoundException;
import org.metadatacenter.exception.CedarException;
import org.metadatacenter.exception.CedarProcessingException;
import org.metadatacenter.model.CedarResourceType;
import org.metadatacenter.model.validation.report.CedarValidationReport;
import org.metadatacenter.model.validation.report.ErrorItem;
import org.metadatacenter.model.validation.report.ValidationReport;
import org.metadatacenter.rest.context.CedarRequestContext;
import org.metadatacenter.server.dao.ArtifactWithRevision;
import org.metadatacenter.server.dao.TemplateReferencedException;
import org.metadatacenter.server.model.provenance.ProvenanceInfo;
import org.metadatacenter.server.security.model.auth.CedarPermission;
import org.metadatacenter.server.service.FieldNameInEx;
import org.metadatacenter.server.service.ValueConstraintService;
import org.metadatacenter.util.http.RevisionPreconditionParser;
import org.metadatacenter.util.json.JsonMapper;
import org.metadatacenter.util.provenance.ProvenanceUtil;
import org.slf4j.LoggerFactory;

import java.io.IOException;
import java.net.URI;
import java.util.List;
import java.util.Optional;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.*;

class SchemaBindingAndCrudTest {

  private static final String TEMPLATE_ID = "https://repo.metadatacenter.org/templates/t-1";
  private static final String FIELD_ID = "https://repo.metadatacenter.org/template-fields/f-1";
  private static final String VC_ID = "https://repo.metadatacenter.org/value-constraints/vc-1";
  private static final String VC_VERSION = "1.0.0";

  private static final class TestCrudResource extends AbstractArtifactCrudResource {
    @FunctionalInterface
    interface Finder {
      @Nullable ArtifactWithRevision<JsonNode> find(String id) throws IOException;
    }

    @FunctionalInterface
    interface Creator {
      ArtifactWithRevision<JsonNode> create(JsonNode artifact) throws IOException;
    }

    @FunctionalInterface
    interface Updater {
      JsonNode update(String id, JsonNode content, long expectedRevision)
          throws IOException, ArtifactServerResourceNotFoundException;
    }

    @FunctionalInterface
    interface Validator {
      ValidationReport validate(JsonNode artifact, boolean verbatim) throws CedarException;
    }

    @FunctionalInterface
    interface Deleter {
      void delete(String id, long expectedRevision) throws IOException, ArtifactServerResourceNotFoundException;
    }

    CedarRequestContext requestContext;
    Finder finder = id -> null;
    Creator creator = artifact -> new ArtifactWithRevision<>(artifact, 1L);
    Updater updater = (id, content, rev) -> content;
    Deleter deleter = (id, rev) -> {};
    Validator validator = (artifact, verbatim) -> CedarValidationReport.newEmptyReport();

    TestCrudResource(CedarConfig config, CedarResourceType type, boolean ensureFieldIds) {
      super(config, type, LoggerFactory.getLogger(TestCrudResource.class), "artifact", "artifacts",
          List.of("@id", "schema:name"), ensureFieldIds);
      this.requestContext = mock(CedarRequestContext.class, RETURNS_DEEP_STUBS);
      this.httpHeaders = defaultHeaders();
      this.uriInfo = defaultUriInfo(new MultivaluedHashMap<>());
      this.request = mock(HttpServletRequest.class);
    }

    ProvenanceInfo provenance() throws CedarException {
      return provenanceUtil.build(requestContext.requireCedarUser());
    }

    void uriInfo(UriInfo value) {
      uriInfo = value;
    }

    void request(HttpServletRequest value) {
      request = value;
    }

    void verifyService() {
      when(request.getAttribute(UserRateLimits.VERIFIED_INTERNAL_SERVICE)).thenReturn(Boolean.TRUE);
    }

    @Override
    protected CedarRequestContext buildRequestContext() {
      return requestContext;
    }

    @Override
    protected ArtifactWithRevision<JsonNode> createArtifactWithRevisionInService(JsonNode artifact) throws IOException {
      return creator.create(artifact);
    }

    @Override
    protected @Nullable ArtifactWithRevision<JsonNode> findArtifactWithRevisionInService(String id) throws IOException {
      return finder.find(id);
    }

    @Override
    protected JsonNode updateArtifactInService(String id, JsonNode content, long expectedRevision)
        throws IOException, ArtifactServerResourceNotFoundException {
      return updater.update(id, content, expectedRevision);
    }

    @Override
    protected void deleteArtifactInService(String id) {
    }

    @Override
    protected void deleteArtifactInService(String id, long expectedRevision)
        throws IOException, ArtifactServerResourceNotFoundException {
      deleter.delete(id, expectedRevision);
    }

    @Override
    protected List<JsonNode> findAllArtifactsInService(Integer limit, Integer offset, @Nullable List<String> fieldNames,
                                                       FieldNameInEx includeExclude) {
      return List.of();
    }

    @Override
    protected long countArtifactsInService() {
      return 0;
    }

    @Override
    protected ValidationReport validateArtifact(JsonNode artifact, boolean verbatim) throws CedarException {
      return validator.validate(artifact, verbatim);
    }
  }

  private static CedarConfig configWithBindingWrites(boolean bindingWrites) {
    CedarConfig config = spy(CedarConfig.getInstance(
        CedarEnvironmentVariableProvider.getFor(SystemComponent.SERVER_ARTIFACT)));
    ValueConstraintFeaturesConfig features = mock(ValueConstraintFeaturesConfig.class);
    when(features.isBindingWrites()).thenReturn(bindingWrites);
    doReturn(features).when(config).getValueConstraintFeatures();
    return config;
  }

  private static HttpHeaders defaultHeaders() {
    HttpHeaders headers = mock(HttpHeaders.class);
    when(headers.getAcceptableMediaTypes()).thenReturn(List.of(MediaType.APPLICATION_JSON_TYPE));
    when(headers.getMediaType()).thenReturn(MediaType.APPLICATION_JSON_TYPE);
    return headers;
  }

  private static UriInfo defaultUriInfo(MultivaluedMap<String, String> queryParams) {
    UriInfo uriInfo = mock(UriInfo.class);
    URI base = URI.create("https://artifact.metadatacenter.org/templates");
    when(uriInfo.getQueryParameters()).thenReturn(queryParams);
    when(uriInfo.getRequestUri()).thenReturn(base);
    when(uriInfo.getAbsolutePath()).thenReturn(base);
    when(uriInfo.getBaseUri()).thenReturn(URI.create("https://artifact.metadatacenter.org/"));
    when(uriInfo.getAbsolutePathBuilder()).thenAnswer(inv -> UriBuilder.fromUri(base));
    when(uriInfo.getBaseUriBuilder()).thenAnswer(inv -> UriBuilder.fromUri("https://artifact.metadatacenter.org/"));
    return uriInfo;
  }

  private static void authorizeBindingResolution(TestCrudResource resource) {
    MultivaluedMap<String, String> params = new MultivaluedHashMap<>();
    params.putSingle("resolve_bindings", "true");
    resource.uriInfo(defaultUriInfo(params));
    HttpServletRequest req = mock(HttpServletRequest.class);
    when(req.getAttribute(UserRateLimits.VERIFIED_INTERNAL_SERVICE)).thenReturn(Boolean.TRUE);
    resource.request(req);
  }

  private static ObjectNode boundField(String fieldId, String vcId, String version, int minLength) {
    ObjectNode field = new JsonArtifactRenderer().renderFieldSchemaArtifact(
        TextField.builder().withName("title").build());
    field.put(LinkedData.ID, fieldId);
    field.putObject("_valueConstraintRef").put("id", vcId).put("version", version);
    ((ObjectNode) field.path("_valueConstraints")).put("minLength", minLength);
    return field;
  }

  private static ObjectNode templateWithField(String templateId, String propertyName, ObjectNode childNode) {
    ObjectNode template = new JsonArtifactRenderer().renderTemplateSchemaArtifact(
        TemplateSchemaArtifact.builder().withName("Study").build());
    template.put(LinkedData.ID, templateId);
    ((ObjectNode) template.path("properties")).set(propertyName, childNode);
    return template;
  }

  private static ObjectNode publishedValueConstraint(String vcId, String version, int minLength) {
    ObjectNode vc = JsonMapper.MAPPER.createObjectNode();
    vc.put(LinkedData.ID, vcId);
    vc.put(LinkedData.TYPE, "https://schema.metadatacenter.org/core/ValueConstraint");
    vc.put("schema:name", "Text length rule");
    vc.put("pav:version", version);
    vc.put("bibo:status", "bibo:published");
    vc.putObject("_valueConstraints").put("datatype", "xsd:string").put("minLength", minLength);
    return vc;
  }

  private static JsonNode errorEntity(Response response) {
    return JsonMapper.MAPPER.valueToTree(response.getEntity());
  }

  @Test
  void staleAndConflictingInternalFlagsAreNotOrdinaryWrites() throws Exception {
    for (String legacy : List.of("resolveBindings", "valueConstraintTransition")) {
      var resource = new TestCrudResource(configWithBindingWrites(true), CedarResourceType.TEMPLATE, false);
      var query = new MultivaluedHashMap<String, String>();
      query.putSingle(legacy, "true");
      query.putSingle("resolve_bindings", "true");
      resource.uriInfo(defaultUriInfo(query));
      var result = resource.storeArtifactInDatabase(templateWithField(TEMPLATE_ID, "title", boundField(FIELD_ID, VC_ID, VC_VERSION, 2)),
          resource.provenance(), CedarErrorKey.TEMPLATE_NOT_CREATED);
      assertEquals(400, result.getStatus());
      assertEquals("unexpectedTransition", errorEntity(result).path("errorReasonKey").asText());
    }
  }

  @Test
  @SuppressWarnings("unchecked")
  void setBindingSourcesRejectsReconfiguration() {
    TestCrudResource resource = new TestCrudResource(configWithBindingWrites(true), CedarResourceType.TEMPLATE, false);
    ValueConstraintService<String, JsonNode> sources = mock(ValueConstraintService.class);
    resource.setBindingSources(sources);

    IllegalStateException error = assertThrows(IllegalStateException.class, () -> resource.setBindingSources(sources));
    assertEquals("Binding sources already configured", error.getMessage());
  }

  @Test
  void containsBindingHandlesNonObjectsAndNestedSchemaNodes() {
    assertFalse(AbstractArtifactCrudResource.containsBinding(NullNode.getInstance()));
    assertFalse(AbstractArtifactCrudResource.containsBinding(TextNode.valueOf("_valueConstraintRef")));
    assertFalse(AbstractArtifactCrudResource.containsBinding(JsonMapper.MAPPER.createArrayNode()));

    ObjectNode plain = JsonMapper.MAPPER.createObjectNode();
    plain.put("schema:name", "Plain");
    assertFalse(AbstractArtifactCrudResource.containsBinding(plain));

    ObjectNode multi = JsonMapper.MAPPER.createObjectNode();
    multi.putObject("items").putObject("_valueConstraintRef").put("id", VC_ID).put("version", VC_VERSION);
    assertTrue(AbstractArtifactCrudResource.containsBinding(multi));

    ObjectNode wrapper = JsonMapper.MAPPER.createObjectNode();
    wrapper.putObject("properties").set("nested", multi);
    assertTrue(AbstractArtifactCrudResource.containsBinding(wrapper));
  }

  @Test
  void bindingWritesDisabledRefusesNewBindingAndDetachingPriorBinding() throws Exception {
    TestCrudResource resource = new TestCrudResource(configWithBindingWrites(false), CedarResourceType.TEMPLATE, false);
    AtomicBoolean wrote = new AtomicBoolean(false);
    resource.creator = artifact -> {
      wrote.set(true);
      return new ArtifactWithRevision<>(artifact, 1L);
    };
    resource.updater = (id, content, rev) -> {
      wrote.set(true);
      return content;
    };

    ObjectNode bound = templateWithField(TEMPLATE_ID, "title", boundField(FIELD_ID, VC_ID, VC_VERSION, 3));
    ProvenanceInfo pi = resource.provenance();

    Response createResp = resource.storeArtifactInDatabase(bound, pi, CedarErrorKey.TEMPLATE_NOT_CREATED);
    assertEquals(403, createResp.getStatus());
    assertEquals("bindingWritesDisabled", errorEntity(createResp).path("errorReasonKey").asText());
    assertFalse(wrote.get());

    ObjectNode unbound = new JsonArtifactRenderer().renderTemplateSchemaArtifact(
        TemplateSchemaArtifact.builder().withName("Study").build());
    unbound.put(LinkedData.ID, TEMPLATE_ID);
    Response detachResp = resource.updateOrCreateArtifactInDatabase(TEMPLATE_ID, unbound, pi,
        resource.requestContext, CedarErrorKey.TEMPLATE_NOT_CREATED, CedarErrorKey.TEMPLATE_NOT_UPDATED,
        false, bound, 1L, false);
    assertEquals(403, detachResp.getStatus());
    assertEquals("bindingWritesDisabled", errorEntity(detachResp).path("errorReasonKey").asText());
    assertFalse(wrote.get());

    // Internal rollback restore succeeds even when bindingWrites is disabled.
    TestCrudResource fieldResource = new TestCrudResource(configWithBindingWrites(false), CedarResourceType.FIELD, false);
    AtomicBoolean restored = new AtomicBoolean(false);
    fieldResource.updater = (id, content, rev) -> {
      restored.set(true);
      return content;
    };
    fieldResource.verifyService();
    MultivaluedHashMap<String, String> restoreQuery = new MultivaluedHashMap<>();
    restoreQuery.putSingle(org.metadatacenter.util.http.ValueConstraintQuery.RESTORE, "true");
    fieldResource.uriInfo(defaultUriInfo(restoreQuery));
    ObjectNode priorBound = boundField(FIELD_ID, VC_ID, VC_VERSION, 3);
    ObjectNode unboundField = priorBound.deepCopy();
    unboundField.remove("_valueConstraintRef");
    unboundField.put("schema:schemaVersion", "1.6.0");
    Response restoreResp = fieldResource.updateOrCreateArtifactInDatabase(FIELD_ID, unboundField,
        fieldResource.provenance(), fieldResource.requestContext, CedarErrorKey.TEMPLATE_FIELD_NOT_CREATED,
        CedarErrorKey.TEMPLATE_FIELD_NOT_UPDATED, false, priorBound, 1L, false);
    assertEquals(200, restoreResp.getStatus());
    assertTrue(restored.get());
  }

  @Test
  void explicitDetachAllowsRemovingBindingFromDraftField() throws Exception {
    TestCrudResource resource = new TestCrudResource(configWithBindingWrites(true), CedarResourceType.FIELD, false);
    ObjectNode prior = boundField(FIELD_ID, VC_ID, VC_VERSION, 3);
    ObjectNode detached = prior.deepCopy();
    detached.remove("_valueConstraintRef");
    detached.put("schema:schemaVersion", "1.6.0");
    ProvenanceInfo pi = resource.provenance();

    Response silent = resource.updateOrCreateArtifactInDatabase(FIELD_ID, detached, pi, resource.requestContext,
        CedarErrorKey.TEMPLATE_FIELD_NOT_CREATED, CedarErrorKey.TEMPLATE_FIELD_NOT_UPDATED, false, prior, 2L, false);
    assertEquals(400, silent.getStatus());
    assertEquals("bindingDetached", errorEntity(silent).path("errorReasonKey").asText());

    resource.verifyService();
    MultivaluedHashMap<String, String> detachQuery = new MultivaluedHashMap<>();
    detachQuery.putSingle(org.metadatacenter.util.http.ValueConstraintQuery.DETACH, "true");
    resource.uriInfo(defaultUriInfo(detachQuery));
    Response explicit = resource.updateOrCreateArtifactInDatabase(FIELD_ID, detached, pi, resource.requestContext,
        CedarErrorKey.TEMPLATE_FIELD_NOT_CREATED, CedarErrorKey.TEMPLATE_FIELD_NOT_UPDATED, false, prior, 2L, false);
    assertEquals(200, explicit.getStatus());
  }

  @Test
  void retainedBindingPassesUnchangedWithoutResolutionAndRejectsEffectiveRuleMutation() throws Exception {
    TestCrudResource resource = new TestCrudResource(configWithBindingWrites(true), CedarResourceType.TEMPLATE, false);
    ObjectNode prior = templateWithField(TEMPLATE_ID, "title", boundField(FIELD_ID, VC_ID, VC_VERSION, 3));
    ObjectNode unchanged = prior.deepCopy();
    ProvenanceInfo pi = resource.provenance();

    Response ok = resource.updateOrCreateArtifactInDatabase(TEMPLATE_ID, unchanged, pi, resource.requestContext,
        CedarErrorKey.TEMPLATE_NOT_CREATED, CedarErrorKey.TEMPLATE_NOT_UPDATED, false, prior, 2L, false);
    assertEquals(200, ok.getStatus());
    assertEquals(RevisionPreconditionParser.format(3L), ok.getHeaderString(HttpHeaders.ETAG));

    ObjectNode mutated = templateWithField(TEMPLATE_ID, "title", boundField(FIELD_ID, VC_ID, VC_VERSION, 9));
    AtomicBoolean updated = new AtomicBoolean(false);
    resource.updater = (id, content, rev) -> {
      updated.set(true);
      return content;
    };
    Response refused = resource.updateOrCreateArtifactInDatabase(TEMPLATE_ID, mutated, pi, resource.requestContext,
        CedarErrorKey.TEMPLATE_NOT_CREATED, CedarErrorKey.TEMPLATE_NOT_UPDATED, false, prior, 2L, false);
    assertEquals(400, refused.getStatus());
    assertEquals("bindingSnapshotMismatch", errorEntity(refused).path("errorReasonKey").asText());
    assertFalse(updated.get());
  }

  @Test
  @SuppressWarnings("unchecked")
  void newBindingsRequireInternalVerificationQueryOptInAndConfiguredSources() throws Exception {
    ObjectNode bound = templateWithField(TEMPLATE_ID, "title", boundField(FIELD_ID, VC_ID, VC_VERSION, 3));
    ValueConstraintService<String, JsonNode> sources = mock(ValueConstraintService.class);

    // 1. uriInfo == null
    TestCrudResource r1 = new TestCrudResource(configWithBindingWrites(true), CedarResourceType.TEMPLATE, false);
    r1.setBindingSources(sources);
    r1.uriInfo(null);
    Response resp1 = r1.storeArtifactInDatabase(bound.deepCopy(),
        r1.provenance(), CedarErrorKey.TEMPLATE_NOT_CREATED);
    assertEquals(403, resp1.getStatus());
    assertEquals("bindingVerificationUnavailable", errorEntity(resp1).path("errorReasonKey").asText());

    // 2. request == null
    TestCrudResource r2 = new TestCrudResource(configWithBindingWrites(true), CedarResourceType.TEMPLATE, false);
    r2.setBindingSources(sources);
    r2.request(null);
    Response resp2 = r2.storeArtifactInDatabase(bound.deepCopy(),
        r2.provenance(), CedarErrorKey.TEMPLATE_NOT_CREATED);
    assertEquals(403, resp2.getStatus());
    assertEquals("bindingVerificationUnavailable", errorEntity(resp2).path("errorReasonKey").asText());

    // 3. internal service attribute absent
    TestCrudResource r3 = new TestCrudResource(configWithBindingWrites(true), CedarResourceType.TEMPLATE, false);
    r3.setBindingSources(sources);
    MultivaluedMap<String, String> resolveParams = new MultivaluedHashMap<>();
    resolveParams.putSingle("resolve_bindings", "true");
    r3.uriInfo(defaultUriInfo(resolveParams));
    Response resp3 = r3.storeArtifactInDatabase(bound.deepCopy(),
        r3.provenance(), CedarErrorKey.TEMPLATE_NOT_CREATED);
    assertEquals(403, resp3.getStatus());
    assertEquals("bindingVerificationUnavailable", errorEntity(resp3).path("errorReasonKey").asText());

    // 4. internal service verified but resolve_bindings query param not "true"
    TestCrudResource r4 = new TestCrudResource(configWithBindingWrites(true), CedarResourceType.TEMPLATE, false);
    r4.setBindingSources(sources);
    r4.verifyService();
    Response resp4 = r4.storeArtifactInDatabase(bound.deepCopy(),
        r4.provenance(), CedarErrorKey.TEMPLATE_NOT_CREATED);
    assertEquals(403, resp4.getStatus());
    assertEquals("bindingVerificationUnavailable", errorEntity(resp4).path("errorReasonKey").asText());

    // 5. internal service + resolve_bindings=true, but bindingSources not configured
    TestCrudResource r5 = new TestCrudResource(configWithBindingWrites(true), CedarResourceType.TEMPLATE, false);
    authorizeBindingResolution(r5);
    Response resp5 = r5.storeArtifactInDatabase(bound.deepCopy(),
        r5.provenance(), CedarErrorKey.TEMPLATE_NOT_CREATED);
    assertEquals(403, resp5.getStatus());
    assertEquals("bindingVerificationUnavailable", errorEntity(resp5).path("errorReasonKey").asText());
  }

  @Test
  @SuppressWarnings("unchecked")
  void authorizedBindingVerificationCachesSourcesHandlesItemsAndEscapesPointers() throws Exception {
    TestCrudResource resource = new TestCrudResource(configWithBindingWrites(true), CedarResourceType.TEMPLATE, false);
    authorizeBindingResolution(resource);
    ValueConstraintService<String, JsonNode> sources = mock(ValueConstraintService.class);
    when(sources.findPublishedValueConstraint(VC_ID, VC_VERSION))
        .thenReturn(new ArtifactWithRevision<>(publishedValueConstraint(VC_ID, VC_VERSION, 3), 1L));
    resource.setBindingSources(sources);

    ObjectNode arrayField = JsonMapper.MAPPER.createObjectNode();
    arrayField.put("type", "array");
    arrayField.set("items", boundField(FIELD_ID, VC_ID, VC_VERSION, 3));

    ObjectNode template = templateWithField(TEMPLATE_ID, "a/b~c", arrayField);
    ObjectNode props = (ObjectNode) template.path("properties");
    props.put("nonObjectNote", "ignored");
    props.set("duplicate", boundField("https://repo.metadatacenter.org/template-fields/f-2", VC_ID, VC_VERSION, 3));

    ProvenanceInfo pi = resource.provenance();
    Response created = resource.storeArtifactInDatabase(template, pi, CedarErrorKey.TEMPLATE_NOT_CREATED);
    assertEquals(201, created.getStatus());
    verify(sources, times(1)).findPublishedValueConstraint(VC_ID, VC_VERSION);

    // Retained multi-instance items binding passes update without re-querying source.
    Response updated = resource.updateOrCreateArtifactInDatabase(TEMPLATE_ID, template.deepCopy(), pi,
        resource.requestContext, CedarErrorKey.TEMPLATE_NOT_CREATED, CedarErrorKey.TEMPLATE_NOT_UPDATED,
        false, template, 1L, false);
    assertEquals(200, updated.getStatus());
    verify(sources, times(1)).findPublishedValueConstraint(VC_ID, VC_VERSION);
  }

  @Test
  @SuppressWarnings("unchecked")
  void authorizedBindingVerificationReportsUnavailableSourceAndSourceMismatch() throws Exception {
    TestCrudResource resource = new TestCrudResource(configWithBindingWrites(true), CedarResourceType.TEMPLATE, false);
    authorizeBindingResolution(resource);
    ValueConstraintService<String, JsonNode> sources = mock(ValueConstraintService.class);
    resource.setBindingSources(sources);
    ProvenanceInfo pi = resource.provenance();

    // Missing source -> bindingSourceUnavailable with escaped JSON pointer
    ObjectNode arrayField = JsonMapper.MAPPER.createObjectNode();
    arrayField.put("type", "array");
    arrayField.set("items", boundField(FIELD_ID, VC_ID, VC_VERSION, 3));
    ObjectNode missingSourceTemplate = templateWithField(TEMPLATE_ID, "a/b~c", arrayField);
    when(sources.findPublishedValueConstraint(VC_ID, VC_VERSION)).thenReturn(null);

    Response unavailable = resource.storeArtifactInDatabase(missingSourceTemplate, pi, CedarErrorKey.TEMPLATE_NOT_CREATED);
    assertEquals(400, unavailable.getStatus());
    assertEquals("bindingSourceUnavailable", errorEntity(unavailable).path("errorReasonKey").asText());
    assertEquals("/properties/a~1b~0c/items/_valueConstraintRef",
        errorEntity(unavailable).path("parameters").path("path").asText());

    // Mismatched rules against published source -> 400
    when(sources.findPublishedValueConstraint(VC_ID, VC_VERSION))
        .thenReturn(new ArtifactWithRevision<>(publishedValueConstraint(VC_ID, VC_VERSION, 3), 1L));
    ObjectNode mismatched = templateWithField(TEMPLATE_ID, "title", boundField(FIELD_ID, VC_ID, VC_VERSION, 99));
    Response mismatchResp = resource.storeArtifactInDatabase(mismatched, pi, CedarErrorKey.TEMPLATE_NOT_CREATED);
    assertEquals(400, mismatchResp.getStatus());
    assertEquals("bindingSnapshotMismatch", errorEntity(mismatchResp).path("errorReasonKey").asText());
  }

  @Test
  @SuppressWarnings("unchecked")
  void authorizedBindingVerificationEnforcesDepthAndDependencyLimits() throws Exception {
    TestCrudResource resource = new TestCrudResource(configWithBindingWrites(true), CedarResourceType.TEMPLATE, false);
    authorizeBindingResolution(resource);
    ValueConstraintService<String, JsonNode> sources = mock(ValueConstraintService.class);
    when(sources.findPublishedValueConstraint(anyString(), anyString())).thenAnswer(inv -> {
      String id = inv.getArgument(0);
      String version = inv.getArgument(1);
      return new ArtifactWithRevision<>(publishedValueConstraint(id, version, 3), 1L);
    });
    resource.setBindingSources(sources);
    ProvenanceInfo pi = resource.provenance();

    // Depth > 96
    ObjectNode root = JsonMapper.MAPPER.createObjectNode();
    root.put(LinkedData.ID, TEMPLATE_ID);
    ObjectNode cursor = root;
    for (int i = 0; i < 98; i++) {
      cursor = cursor.putObject("properties").putObject("p");
    }
    cursor.putObject("_valueConstraintRef").put("id", VC_ID).put("version", VC_VERSION);
    Response tooDeep = resource.storeArtifactInDatabase(root, pi, CedarErrorKey.TEMPLATE_NOT_CREATED);
    assertEquals(400, tooDeep.getStatus());
    assertEquals("bindingDepthExceeded", errorEntity(tooDeep).path("errorReasonKey").asText());

    // > 256 distinct value-constraint revisions
    ObjectNode manyDeps = new JsonArtifactRenderer().renderTemplateSchemaArtifact(
        TemplateSchemaArtifact.builder().withName("Wide").build());
    manyDeps.put(LinkedData.ID, TEMPLATE_ID);
    ObjectNode props = (ObjectNode) manyDeps.path("properties");
    for (int i = 0; i < 257; i++) {
      String depId = VC_ID + "-" + i;
      props.set("f" + i, boundField(FIELD_ID + "-" + i, depId, VC_VERSION, 3));
    }
    Response tooMany = resource.storeArtifactInDatabase(manyDeps, pi, CedarErrorKey.TEMPLATE_NOT_CREATED);
    assertEquals(400, tooMany.getStatus());
    assertEquals("bindingDependencyLimit", errorEntity(tooMany).path("errorReasonKey").asText());
  }

  @Test
  void childIdentifierMintingReplacesNonIriOnCreateAndUpdate() throws Exception {
    TestCrudResource resource = new TestCrudResource(configWithBindingWrites(false), CedarResourceType.TEMPLATE, true);
    ProvenanceInfo pi = resource.provenance();

    ObjectNode childOnCreate = new JsonArtifactRenderer().renderFieldSchemaArtifact(
        TextField.builder().withName("title").build());
    childOnCreate.put(LinkedData.ID, "temp-id");
    ObjectNode createDoc = templateWithField(TEMPLATE_ID, "title", childOnCreate);

    Response created = resource.storeArtifactInDatabase(createDoc, pi, CedarErrorKey.TEMPLATE_NOT_CREATED);
    assertEquals(201, created.getStatus());
    assertNotEquals("temp-id", createDoc.path("properties").path("title").path(LinkedData.ID).asText());

    ObjectNode childOnUpdate = new JsonArtifactRenderer().renderFieldSchemaArtifact(
        TextField.builder().withName("title").build());
    childOnUpdate.put(LinkedData.ID, "temp-id-2");
    ObjectNode updateDoc = templateWithField(TEMPLATE_ID, "title", childOnUpdate);

    Response updated = resource.updateOrCreateArtifactInDatabase(TEMPLATE_ID, updateDoc, pi,
        resource.requestContext, CedarErrorKey.TEMPLATE_NOT_CREATED, CedarErrorKey.TEMPLATE_NOT_UPDATED,
        false, createDoc, 1L, false);
    assertEquals(200, updated.getStatus());
    assertNotEquals("temp-id-2", updateDoc.path("properties").path("title").path(LinkedData.ID).asText());
  }

  @Test
  void findArtifactHandlesStoreIoErrorAndCompactParameterVariants() throws Exception {
    TestCrudResource resource = new TestCrudResource(configWithBindingWrites(false), CedarResourceType.TEMPLATE, false);
    resource.finder = id -> {
      throw new IOException("disk error");
    };

    Response error = resource.findArtifact(TEMPLATE_ID, CedarPermission.TEMPLATE_READ,
        CedarErrorKey.TEMPLATE_NOT_FOUND, CedarResourceType.TEMPLATE, Optional.empty());
    assertEquals(500, error.getStatus());

    ObjectNode stored = new JsonArtifactRenderer().renderTemplateSchemaArtifact(
        TemplateSchemaArtifact.builder().withName("Study").build());
    stored.put(LinkedData.ID, TEMPLATE_ID);
    resource.finder = id -> new ArtifactWithRevision<>(stored.deepCopy(), 4L);

    Response compactFalse = resource.findArtifact(TEMPLATE_ID, CedarPermission.TEMPLATE_READ,
        CedarErrorKey.TEMPLATE_NOT_FOUND, CedarResourceType.TEMPLATE, Optional.of(false));
    assertEquals(200, compactFalse.getStatus());
    assertEquals(RevisionPreconditionParser.format(4L), compactFalse.getHeaderString(HttpHeaders.ETAG));

    Response compactTrue = resource.findArtifact(TEMPLATE_ID, CedarPermission.TEMPLATE_READ,
        CedarErrorKey.TEMPLATE_NOT_FOUND, CedarResourceType.TEMPLATE, Optional.of(true));
    assertEquals(200, compactTrue.getStatus());
  }

  @Test
  void updateArtifactWrapsReadIoExceptionAndHandlesNullAndFalseVerbatimParam() throws Exception {
    TestCrudResource resource = new TestCrudResource(configWithBindingWrites(false), CedarResourceType.FIELD, false);
    resource.finder = id -> {
      throw new IOException("read failed");
    };
    assertThrows(CedarProcessingException.class, () -> resource.updateArtifact(FIELD_ID,
        CedarPermission.TEMPLATE_FIELD_CREATE, CedarPermission.TEMPLATE_FIELD_UPDATE,
        CedarResourceType.FIELD, CedarErrorKey.TEMPLATE_FIELD_NOT_UPDATED, CedarErrorKey.TEMPLATE_FIELD_NOT_CREATED,
        "{}", Optional.empty(), Optional.empty()));

    ObjectNode stored = new JsonArtifactRenderer().renderFieldSchemaArtifact(
        TextField.builder().withName("Disease").build());
    stored.put(LinkedData.ID, FIELD_ID);
    resource.finder = id -> new ArtifactWithRevision<>(stored.deepCopy(), 2L);
    when(resource.requestContext.getIfMatchHeader()).thenReturn(RevisionPreconditionParser.format(2L));

    String body = JsonMapper.MAPPER.writeValueAsString(stored);
    Response nullVerbatim = resource.updateArtifact(FIELD_ID, CedarPermission.TEMPLATE_FIELD_CREATE,
        CedarPermission.TEMPLATE_FIELD_UPDATE, CedarResourceType.FIELD, CedarErrorKey.TEMPLATE_FIELD_NOT_UPDATED,
        CedarErrorKey.TEMPLATE_FIELD_NOT_CREATED, body, Optional.empty(), null);
    assertEquals(200, nullVerbatim.getStatus());

    Response falseVerbatim = resource.updateArtifact(FIELD_ID, CedarPermission.TEMPLATE_FIELD_CREATE,
        CedarPermission.TEMPLATE_FIELD_UPDATE, CedarResourceType.FIELD, CedarErrorKey.TEMPLATE_FIELD_NOT_UPDATED,
        CedarErrorKey.TEMPLATE_FIELD_NOT_CREATED, body, Optional.empty(), Optional.of(false));
    assertEquals(200, falseVerbatim.getStatus());
  }

  @Test
  void judgeReplacementValidatesBodyShapeWrapsIoErrorAndSupportsEnsureFieldIdsFalse() throws Exception {
    TestCrudResource resource = new TestCrudResource(configWithBindingWrites(false), CedarResourceType.FIELD, false);

    for (String badBody : new String[]{
        null,
        "   ",
        "{not-json",
        "{\"created\":\"x\",\"replacement\":{}}",
        "{\"created\":{},\"replacement\":[]}",
        "{\"created\":{},\"replacement\":{},\"extra\":1}"
    }) {
      Response resp = resource.judgeReplacementOfArtifactToBeCreated(FIELD_ID,
          CedarPermission.TEMPLATE_FIELD_CREATE, CedarPermission.TEMPLATE_FIELD_UPDATE,
          CedarResourceType.FIELD, CedarErrorKey.TEMPLATE_FIELD_NOT_UPDATED, badBody);
      assertEquals(400, resp.getStatus(), "Expected 400 for body: " + badBody);
    }

    ObjectNode doc = new JsonArtifactRenderer().renderFieldSchemaArtifact(
        TextField.builder().withName("Disease").build());
    doc.put(LinkedData.ID, FIELD_ID);
    ObjectNode envelope = JsonMapper.MAPPER.createObjectNode();
    envelope.set("created", doc.deepCopy());
    envelope.set("replacement", doc.deepCopy());
    String validBody = JsonMapper.MAPPER.writeValueAsString(envelope);

    resource.finder = id -> {
      throw new IOException("lookup error");
    };
    assertThrows(CedarProcessingException.class, () -> resource.judgeReplacementOfArtifactToBeCreated(FIELD_ID,
        CedarPermission.TEMPLATE_FIELD_CREATE, CedarPermission.TEMPLATE_FIELD_UPDATE,
        CedarResourceType.FIELD, CedarErrorKey.TEMPLATE_FIELD_NOT_UPDATED, validBody));

    resource.finder = id -> null;
    Response judged = resource.judgeReplacementOfArtifactToBeCreated(FIELD_ID,
        CedarPermission.TEMPLATE_FIELD_CREATE, CedarPermission.TEMPLATE_FIELD_UPDATE,
        CedarResourceType.FIELD, CedarErrorKey.TEMPLATE_FIELD_NOT_UPDATED, validBody);
    assertEquals(204, judged.getStatus());
    assertEquals(CedarValidationReport.IS_VALID, judged.getHeaderString(CustomHttpConstants.HEADER_CEDAR_VALIDATION_STATUS));
  }

  @Test
  void updateVersionPredecessorRejectsNullAndBlankBody() throws Exception {
    TestCrudResource resource = new TestCrudResource(configWithBindingWrites(false), CedarResourceType.TEMPLATE, false);

    Response nullResp = resource.updateVersionPredecessor(TEMPLATE_ID, null);
    assertEquals(400, nullResp.getStatus());

    Response blankResp = resource.updateVersionPredecessor(TEMPLATE_ID, "   ");
    assertEquals(400, blankResp.getStatus());
  }

  @Test
  void updateGuardsEnforceUnsupportedInclusionMissingRevisionProvenanceRevalidationAndTemplateRefusal() throws Exception {
    TestCrudResource resource = new TestCrudResource(configWithBindingWrites(false), CedarResourceType.FIELD, false);
    ObjectNode current = new JsonArtifactRenderer().renderFieldSchemaArtifact(
        TextField.builder().withName("Disease").build());
    current.put(LinkedData.ID, FIELD_ID);
    current.put(ProvenanceUtil.PAV_CREATED_ON, "2026-01-01T00:00:00Z");
    current.put(ProvenanceUtil.PAV_CREATED_BY, "https://metadatacenter.org/users/original");
    ProvenanceInfo pi = resource.provenance();

    // Default updateUnreferencedArtifactInService throws UnsupportedOperationException
    assertThrows(UnsupportedOperationException.class,
        () -> resource.updateUnreferencedArtifactInService(FIELD_ID, current, 1L));

    // Stored artifact without revision throws IllegalStateException
    assertThrows(IllegalStateException.class, () -> resource.updateOrCreateArtifactInDatabase(FIELD_ID,
        current.deepCopy(), pi, resource.requestContext, CedarErrorKey.TEMPLATE_FIELD_NOT_CREATED,
        CedarErrorKey.TEMPLATE_FIELD_NOT_UPDATED, false, current, null, false));

    // When pav:createdOn matches but pav:createdBy differs, preserveCreationProvenance triggers second validation
    AtomicInteger validationCalls = new AtomicInteger();
    resource.validator = (artifact, verbatim) -> {
      validationCalls.incrementAndGet();
      CedarValidationReport report = CedarValidationReport.newEmptyReport();
      report.addError(new ErrorItem("invalid preserved creator"));
      return report;
    };
    ObjectNode changedCreator = current.deepCopy();
    changedCreator.put(ProvenanceUtil.PAV_CREATED_BY, "https://metadatacenter.org/users/other");
    Response revalidated = resource.updateOrCreateArtifactInDatabase(FIELD_ID, changedCreator, pi,
        resource.requestContext, CedarErrorKey.TEMPLATE_FIELD_NOT_CREATED, CedarErrorKey.TEMPLATE_FIELD_NOT_UPDATED,
        false, current, 1L, false);
    assertEquals(400, revalidated.getStatus());
    assertEquals(1, validationCalls.get());

    // referencedTemplateRefusal when re-read returns null or throws IOException/MongoException
    resource.validator = (artifact, verbatim) -> CedarValidationReport.newEmptyReport();
    resource.updater = (id, content, rev) -> {
      throw mock(TemplateReferencedException.class);
    };
    resource.finder = id -> null;
    Response refNull = resource.updateOrCreateArtifactInDatabase(FIELD_ID, current.deepCopy(), pi,
        resource.requestContext, CedarErrorKey.TEMPLATE_FIELD_NOT_CREATED, CedarErrorKey.TEMPLATE_FIELD_NOT_UPDATED,
        false, current, 1L, false);
    assertEquals(412, refNull.getStatus());
    assertTrue(errorEntity(refNull).path("parameters").path("currentETag").isMissingNode()
        || errorEntity(refNull).path("parameters").path("currentETag").isNull());

    resource.finder = id -> {
      throw new MongoException("store unreachable");
    };
    Response refError = resource.updateOrCreateArtifactInDatabase(FIELD_ID, current.deepCopy(), pi,
        resource.requestContext, CedarErrorKey.TEMPLATE_FIELD_NOT_CREATED, CedarErrorKey.TEMPLATE_FIELD_NOT_UPDATED,
        false, current, 1L, false);
    assertEquals(412, refError.getStatus());
  }

  @Test
  void deleteRefusedWhenValueConstraintStillInUseCarriesValueConstraintBindingReason() throws Exception {
    TestCrudResource resource = new TestCrudResource(configWithBindingWrites(true), CedarResourceType.VALUE_CONSTRAINT, false);
    ObjectNode stored = JsonMapper.MAPPER.createObjectNode().put(LinkedData.ID, VC_ID);
    resource.finder = id -> new ArtifactWithRevision<>(stored, 3L);
    resource.deleter = (id, rev) -> {
      throw new org.metadatacenter.server.dao.ValueConstraintReferencedException(id);
    };
    when(resource.requestContext.getIfMatchHeader()).thenReturn(RevisionPreconditionParser.format(3L));

    Response refused = resource.deleteArtifact(VC_ID, CedarPermission.VALUE_CONSTRAINT_DELETE,
        CedarErrorKey.VALUE_CONSTRAINT_NOT_FOUND, CedarErrorKey.VALUE_CONSTRAINT_NOT_DELETED);
    assertEquals(409, refused.getStatus());
    JsonNode body = errorEntity(refused);
    assertEquals("valueConstraintBinding", body.path("errorReasonKey").asText(), body.toString());
    assertEquals("This revision is still in use and cannot be deleted.", body.path("message").asText());
  }

  @Test
  void etagFallsBackToDefaultFormatForNonYamlMediaTypes() {
    TestCrudResource resource = new TestCrudResource(configWithBindingWrites(false), CedarResourceType.TEMPLATE, false);

    assertEquals(resource.etag(5L), resource.etag(5L, MediaType.APPLICATION_JSON_TYPE, false));
    assertNotEquals(resource.etag(5L), resource.etag(5L, MediaType.valueOf("application/yaml"), false));
    assertNotEquals(resource.etag(5L, MediaType.valueOf("application/yaml"), false),
        resource.etag(5L, MediaType.valueOf("application/yaml"), true));
  }
}
