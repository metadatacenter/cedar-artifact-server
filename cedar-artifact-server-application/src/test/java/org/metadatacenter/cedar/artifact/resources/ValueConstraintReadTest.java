package org.metadatacenter.cedar.artifact.resources;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import jakarta.ws.rs.core.HttpHeaders;
import jakarta.ws.rs.core.MediaType;
import jakarta.ws.rs.core.MultivaluedHashMap;
import jakarta.ws.rs.core.MultivaluedMap;
import jakarta.ws.rs.core.Response;
import jakarta.ws.rs.core.UriInfo;
import org.jspecify.annotations.Nullable;
import org.junit.jupiter.api.Test;
import org.metadatacenter.config.ArtifactRESTAPISummary;
import org.metadatacenter.config.CedarConfig;
import org.metadatacenter.config.environment.CedarEnvironmentVariableProvider;
import org.metadatacenter.error.CedarErrorKey;
import org.metadatacenter.model.SystemComponent;
import org.metadatacenter.model.trimmer.JsonLdDocument;
import org.metadatacenter.cedar.util.dw.ratelimit.UserRateLimits;
import org.metadatacenter.exception.ArtifactServerResourceNotFoundException;
import org.metadatacenter.rest.context.CedarRequestContext;
import org.metadatacenter.server.dao.ArtifactWithRevision;
import org.metadatacenter.server.dao.mongodb.ValueConstraintReferenceGuard;
import org.metadatacenter.server.service.ValueConstraintService;
import org.metadatacenter.util.http.RevisionPreconditionParser;
import org.metadatacenter.util.json.JsonMapper;
import jakarta.servlet.http.HttpServletRequest;

import java.io.IOException;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.Optional;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.Mockito.RETURNS_DEEP_STUBS;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.spy;
import static org.mockito.Mockito.when;

/**
 * Direct unit coverage for {@link ValueConstraintsResource} read paths: summary-field fallback,
 * store I/O error handling, {@code format=json} trimming and caching, YAML transcode failure
 * negotiation, and conditional {@code If-None-Match} handling.
 */
class ValueConstraintReadTest {

  private static final String PUBLISHED_ID =
      "https://repo.metadatacenter.org/value-constraints/10000000-0000-4000-8000-000000000001";
  private static final List<String> DEFAULT_SUMMARY_FIELDS =
      List.of("@id", "schema:name", "schema:description");
  private static final MediaType APPLICATION_YAML = MediaType.valueOf("application/yaml");
  private static final CedarConfig BASE_CONFIG = CedarConfig.getInstance(
      CedarEnvironmentVariableProvider.getFor(SystemComponent.SERVER_ARTIFACT));

  private static final class TestableValueConstraintsResource extends ValueConstraintsResource {
    private final CedarRequestContext requestContext;

    TestableValueConstraintsResource(CedarConfig config,
                                     ValueConstraintService<String, JsonNode> service,
                                     ValueConstraintReferenceGuard referenceGuard) {
      super(config, service, referenceGuard);
      this.requestContext = mock(CedarRequestContext.class, RETURNS_DEEP_STUBS);
    }

    void configureRequest(MultivaluedMap<String, String> queryParams, @Nullable HttpHeaders headers) {
      UriInfo mockUriInfo = mock(UriInfo.class);
      when(mockUriInfo.getQueryParameters()).thenReturn(queryParams);
      this.uriInfo = mockUriInfo;
      this.httpHeaders = headers;
    }

    void configureInternalService(boolean verified) {
      HttpServletRequest req = mock(HttpServletRequest.class);
      when(req.getAttribute(UserRateLimits.VERIFIED_INTERNAL_SERVICE)).thenReturn(verified);
      this.request = req;
    }

    @Override
    public CedarRequestContext buildRequestContext() {
      return requestContext;
    }
  }

  @SuppressWarnings("unchecked")
  private static ValueConstraintService<String, JsonNode> mockService() {
    return mock(ValueConstraintService.class);
  }

  private static TestableValueConstraintsResource newResource(
      CedarConfig config, ValueConstraintService<String, JsonNode> service) {
    return new TestableValueConstraintsResource(config, service, mock(ValueConstraintReferenceGuard.class));
  }

  private static CedarConfig configWithSummary(@Nullable ArtifactRESTAPISummary summary) {
    var realApi = BASE_CONFIG.getArtifactRESTAPI();
    var summaries = mock(realApi.getSummaries().getClass());
    when(summaries.getValueConstraint()).thenReturn(summary);
    var api = spy(realApi);
    when(api.getSummaries()).thenReturn(summaries);
    CedarConfig config = spy(BASE_CONFIG);
    when(config.getArtifactRESTAPI()).thenReturn(api);
    return config;
  }

  private static HttpHeaders headers(List<MediaType> acceptable, @Nullable String ifNoneMatch) {
    HttpHeaders h = mock(HttpHeaders.class);
    when(h.getAcceptableMediaTypes()).thenReturn(acceptable);
    when(h.getHeaderString(HttpHeaders.IF_NONE_MATCH)).thenReturn(ifNoneMatch);
    return h;
  }

  private static ObjectNode textFixture() throws IOException {
    try (InputStream in = ValueConstraintReadTest.class.getClassLoader()
        .getResourceAsStream("value-constraints/definitions/text.json")) {
      assertNotNull(in, "missing value-constraints/definitions/text.json fixture");
      return (ObjectNode) JsonMapper.STRICT_MAPPER.readTree(new String(in.readAllBytes(), StandardCharsets.UTF_8));
    }
  }

  private static ObjectNode corruptConstraint() {
    ObjectNode corrupt = JsonMapper.STRICT_MAPPER.createObjectNode();
    corrupt.put("@id", PUBLISHED_ID);
    corrupt.put("schema:name", "Corrupt stored value constraint");
    corrupt.put("unexpectedLegacyKey", true);
    return corrupt;
  }

  private static JsonNode errorBody(Response response) {
    return JsonMapper.MAPPER.valueToTree(response.getEntity());
  }

  @Test
  void constructorFallsBackToDefaultSummaryFieldsWhenSummaryOrFieldsAreMissing() {
    TestableValueConstraintsResource withNullSummary =
        newResource(configWithSummary(null), mockService());
    assertEquals(DEFAULT_SUMMARY_FIELDS, withNullSummary.FIELD_NAMES_SUMMARY_LIST);

    ArtifactRESTAPISummary summaryWithNullFields = mock(ArtifactRESTAPISummary.class);
    when(summaryWithNullFields.getFields()).thenReturn(null);
    TestableValueConstraintsResource withNullFields =
        newResource(configWithSummary(summaryWithNullFields), mockService());
    assertEquals(DEFAULT_SUMMARY_FIELDS, withNullFields.FIELD_NAMES_SUMMARY_LIST);

    ArtifactRESTAPISummary customSummary = mock(ArtifactRESTAPISummary.class);
    List<String> customFields = List.of("@id", "schema:name");
    when(customSummary.getFields()).thenReturn(customFields);
    TestableValueConstraintsResource withCustomFields =
        newResource(configWithSummary(customSummary), mockService());
    assertEquals(customFields, withCustomFields.FIELD_NAMES_SUMMARY_LIST);
  }

  @Test
  void latestReadReturnsInternalServerErrorWhenStoreThrowsIOException() throws Exception {
    ValueConstraintService<String, JsonNode> service = mockService();
    when(service.findValueConstraintWithRevision(PUBLISHED_ID)).thenThrow(new IOException("store unavailable"));
    TestableValueConstraintsResource resource = newResource(BASE_CONFIG, service);
    resource.configureRequest(new MultivaluedHashMap<>(), headers(List.of(MediaType.APPLICATION_JSON_TYPE), null));

    Response response = resource.findValueConstraint(PUBLISHED_ID, null, Optional.empty());

    assertEquals(500, response.getStatus());
    JsonNode body = errorBody(response);
    assertEquals(CedarErrorKey.VALUE_CONSTRAINT_NOT_FOUND.getValue(), body.path("errorKey").asText());
    assertTrue(body.toString().contains("The value constraint can not be read"), body.toString());
    assertTrue(body.toString().contains(PUBLISHED_ID), body.toString());
  }

  @Test
  void formatJsonReturnsTrimmedJsonWithFormatEtagWhenHttpHeadersAreNull() throws Exception {
    ObjectNode clean = textFixture();
    ObjectNode stored = clean.deepCopy();
    stored.put("_id", "mongo-internal-id");

    ValueConstraintService<String, JsonNode> service = mockService();
    when(service.findValueConstraintWithRevision(PUBLISHED_ID))
        .thenReturn(new ArtifactWithRevision<>(stored, 3L));

    TestableValueConstraintsResource resource = newResource(BASE_CONFIG, service);
    MultivaluedMap<String, String> query = new MultivaluedHashMap<>();
    query.putSingle("format", "json");
    resource.configureRequest(query, null);

    Response response = resource.findValueConstraint(PUBLISHED_ID, null, Optional.empty());

    assertEquals(200, response.getStatus());
    assertEquals(MediaType.APPLICATION_JSON_TYPE, response.getMediaType());
    assertEquals(RevisionPreconditionParser.format(3L, "json"), response.getHeaderString(HttpHeaders.ETAG));
    Object expected = new JsonLdDocument(clean).asJson();
    assertEquals(expected, response.getEntity());
    JsonNode entity = response.getEntity() instanceof JsonNode node
        ? node
        : JsonMapper.STRICT_MAPPER.readTree(String.valueOf(response.getEntity()));
    assertFalse(entity.has("@context"), "format=json should trim JSON-LD context");
    assertFalse(entity.has("_id"), "MongoDB _id must be stripped");
  }

  @Test
  void formatJsonReturnsNotModifiedForMatchingWeakIfNoneMatch() throws Exception {
    ValueConstraintService<String, JsonNode> service = mockService();
    when(service.findValueConstraintWithRevision(PUBLISHED_ID))
        .thenReturn(new ArtifactWithRevision<>(textFixture(), 3L));

    String expectedEtag = RevisionPreconditionParser.format(3L, "json");
    TestableValueConstraintsResource resource = newResource(BASE_CONFIG, service);
    MultivaluedMap<String, String> query = new MultivaluedHashMap<>();
    query.putSingle("format", "json");
    resource.configureRequest(query, headers(List.of(MediaType.APPLICATION_JSON_TYPE), "W/" + expectedEtag));

    Response response = resource.findValueConstraint(PUBLISHED_ID, null, Optional.empty());

    assertEquals(304, response.getStatus());
    assertEquals(expectedEtag, response.getHeaderString(HttpHeaders.ETAG));
    assertEquals(HttpHeaders.ACCEPT, response.getHeaderString(HttpHeaders.VARY));
    assertNull(response.getEntity());
  }

  @Test
  void unnegotiableAcceptFallsBackToJsonLdResponse() throws Exception {
    ObjectNode clean = textFixture();
    ObjectNode stored = clean.deepCopy();
    stored.put("_id", "mongo-internal-id");

    ValueConstraintService<String, JsonNode> service = mockService();
    when(service.findValueConstraintWithRevision(PUBLISHED_ID))
        .thenReturn(new ArtifactWithRevision<>(stored, 5L));

    TestableValueConstraintsResource resource = newResource(BASE_CONFIG, service);
    resource.configureRequest(new MultivaluedHashMap<>(), headers(List.of(MediaType.TEXT_PLAIN_TYPE), null));

    Response response = resource.findValueConstraint(PUBLISHED_ID, null, Optional.empty());

    assertEquals(200, response.getStatus());
    assertEquals(MediaType.APPLICATION_JSON_TYPE, response.getMediaType());
    assertEquals(RevisionPreconditionParser.format(5L), response.getHeaderString(HttpHeaders.ETAG));
    assertEquals(HttpHeaders.ACCEPT, response.getHeaderString(HttpHeaders.VARY));
    assertEquals(clean, response.getEntity());
  }

  @Test
  void unrenderableStoredDocumentReturnsNotAcceptableWhenClientAcceptsOnlyYaml() throws Exception {
    ValueConstraintService<String, JsonNode> service = mockService();
    when(service.findValueConstraintWithRevision(PUBLISHED_ID))
        .thenReturn(new ArtifactWithRevision<>(corruptConstraint(), 2L));

    TestableValueConstraintsResource resource = newResource(BASE_CONFIG, service);
    resource.configureRequest(new MultivaluedHashMap<>(), headers(List.of(APPLICATION_YAML), null));

    Response response = resource.findValueConstraint(PUBLISHED_ID, null, Optional.empty());

    assertEquals(406, response.getStatus());
    assertEquals(HttpHeaders.ACCEPT, response.getHeaderString(HttpHeaders.VARY));
    JsonNode body = errorBody(response);
    assertEquals(MediaType.APPLICATION_JSON, body.path("parameters").path("allowed media types").asText());
    assertTrue(body.toString().contains("no YAML form"), body.toString());
    assertTrue(body.toString().contains(PUBLISHED_ID), body.toString());
  }

  @Test
  void unrenderableStoredDocumentFallsBackToJsonWhenClientAlsoAcceptsJson() throws Exception {
    ObjectNode corrupt = corruptConstraint();
    ValueConstraintService<String, JsonNode> service = mockService();
    when(service.findValueConstraintWithRevision(PUBLISHED_ID))
        .thenReturn(new ArtifactWithRevision<>(corrupt.deepCopy(), 2L));

    TestableValueConstraintsResource resource = newResource(BASE_CONFIG, service);
    resource.configureRequest(new MultivaluedHashMap<>(),
        headers(List.of(APPLICATION_YAML, MediaType.valueOf("application/json;q=0.5")), null));

    Response response = resource.findValueConstraint(PUBLISHED_ID, null, Optional.empty());

    assertEquals(200, response.getStatus());
    assertEquals(MediaType.APPLICATION_JSON_TYPE, response.getMediaType());
    assertEquals(RevisionPreconditionParser.format(2L), response.getHeaderString(HttpHeaders.ETAG));
    assertEquals(HttpHeaders.ACCEPT, response.getHeaderString(HttpHeaders.VARY));
    assertEquals(corrupt, response.getEntity());
  }

  @Test
  void publishedReadReturnsInternalServerErrorWhenStoreThrowsIOException() throws Exception {
    ValueConstraintService<String, JsonNode> service = mockService();
    when(service.findPublishedValueConstraint(PUBLISHED_ID, "1.2.2"))
        .thenThrow(new IOException("published store read failed"));

    TestableValueConstraintsResource resource = newResource(BASE_CONFIG, service);
    resource.configureRequest(new MultivaluedHashMap<>(), headers(List.of(MediaType.APPLICATION_JSON_TYPE), null));

    Response response = resource.findValueConstraint(PUBLISHED_ID, "1.2.2", Optional.empty());

    assertEquals(500, response.getStatus());
    JsonNode body = errorBody(response);
    assertEquals(CedarErrorKey.VALUE_CONSTRAINT_NOT_FOUND.getValue(), body.path("errorKey").asText());
    assertTrue(body.toString().contains("The value constraint can not be read"), body.toString());
    assertTrue(body.toString().contains(PUBLISHED_ID), body.toString());
  }

  @Test
  void publishedReadIgnoresBlankIfNoneMatchAndMatchesWeakEtagList() throws Exception {
    ObjectNode clean = textFixture();
    ValueConstraintService<String, JsonNode> service = mockService();
    when(service.findPublishedValueConstraint(PUBLISHED_ID, "1.2.2"))
        .thenAnswer(inv -> new ArtifactWithRevision<>(clean.deepCopy(), 7L));

    String strongEtag = RevisionPreconditionParser.format(7L);
    TestableValueConstraintsResource resource = newResource(BASE_CONFIG, service);

    resource.configureRequest(new MultivaluedHashMap<>(),
        headers(List.of(MediaType.APPLICATION_JSON_TYPE), "   "));
    Response blankHeaderResponse = resource.findValueConstraint(PUBLISHED_ID, "1.2.2", Optional.empty());
    assertEquals(200, blankHeaderResponse.getStatus());
    assertEquals(strongEtag, blankHeaderResponse.getHeaderString(HttpHeaders.ETAG));
    assertEquals(HttpHeaders.ACCEPT, blankHeaderResponse.getHeaderString(HttpHeaders.VARY));
    assertEquals(clean, blankHeaderResponse.getEntity());

    resource.configureRequest(new MultivaluedHashMap<>(),
        headers(List.of(MediaType.APPLICATION_JSON_TYPE), "W/\"6\", W/" + strongEtag));
    Response weakMatchResponse = resource.findValueConstraint(PUBLISHED_ID, "1.2.2", Optional.empty());
    assertEquals(304, weakMatchResponse.getStatus());
    assertEquals(strongEtag, weakMatchResponse.getHeaderString(HttpHeaders.ETAG));
    assertEquals(HttpHeaders.ACCEPT, weakMatchResponse.getHeaderString(HttpHeaders.VARY));
    assertNull(weakMatchResponse.getEntity());

    resource.configureRequest(new MultivaluedHashMap<>(),
        headers(List.of(MediaType.APPLICATION_JSON_TYPE), "W/\"6\""));
    Response weakMissResponse = resource.findValueConstraint(PUBLISHED_ID, "1.2.2", Optional.empty());
    assertEquals(200, weakMissResponse.getStatus());
    assertEquals(strongEtag, weakMissResponse.getHeaderString(HttpHeaders.ETAG));
    assertEquals(clean, weakMissResponse.getEntity());
  }

  @Test
  void referencesRequiresInternalServiceAndMapsGuardOutcomes() throws Exception {
    ValueConstraintService<String, JsonNode> service = mockService();
    ValueConstraintReferenceGuard guard = mock(ValueConstraintReferenceGuard.class);
    TestableValueConstraintsResource resource = new TestableValueConstraintsResource(BASE_CONFIG, service, guard);

    resource.configureInternalService(false);
    Response unverified = resource.findValueConstraintReferences(PUBLISHED_ID);
    assertEquals(403, unverified.getStatus());

    resource.configureInternalService(true);
    String refField = "https://repo.metadatacenter.org/template-fields/20000000-0000-4000-8000-000000000002";
    when(guard.findReferrers(PUBLISHED_ID)).thenReturn(List.of(refField));
    Response ok = resource.findValueConstraintReferences(PUBLISHED_ID);
    assertEquals(200, ok.getStatus());
    assertEquals("no-store", ok.getHeaderString("Cache-Control"));
    assertEquals(java.util.Map.of("references", List.of(refField)), ok.getEntity());

    org.mockito.Mockito.doThrow(new ArtifactServerResourceNotFoundException()).when(guard).findReferrers(PUBLISHED_ID);
    assertEquals(404, resource.findValueConstraintReferences(PUBLISHED_ID).getStatus());

    org.mockito.Mockito.doThrow(new IllegalArgumentException("bad id")).when(guard).findReferrers(PUBLISHED_ID);
    assertEquals(400, resource.findValueConstraintReferences(PUBLISHED_ID).getStatus());

    org.mockito.Mockito.doThrow(new IOException("mongo unavailable")).when(guard).findReferrers(PUBLISHED_ID);
    assertEquals(503, resource.findValueConstraintReferences(PUBLISHED_ID).getStatus());
  }
}
