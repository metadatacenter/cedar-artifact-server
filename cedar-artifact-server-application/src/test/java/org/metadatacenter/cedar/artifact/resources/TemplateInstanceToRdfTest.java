package org.metadatacenter.cedar.artifact.resources;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.mongodb.client.model.Filters;
import com.mongodb.client.model.Updates;
import jakarta.ws.rs.client.Entity;
import jakarta.ws.rs.core.HttpHeaders;
import jakarta.ws.rs.core.Response;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.metadatacenter.bridge.CedarDataServices;
import org.metadatacenter.cedar.artifact.resources.utils.TestUtil;
import org.metadatacenter.constant.LinkedData;
import org.metadatacenter.model.CedarResourceType;
import org.metadatacenter.model.request.OutputFormatType;


import static org.hamcrest.CoreMatchers.is;
import static org.hamcrest.MatcherAssert.assertThat;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.metadatacenter.constant.CustomHttpConstants.HEADER_CEDAR_VALIDATION_STATUS;

public class TemplateInstanceToRdfTest extends BaseServerTest {

  private String templateExampleId;
  private String instanceExampleId;

  private String templateExample;
  private String instanceExample;

  @BeforeAll
  public void loadTestPayload() {
    templateExample = TestResourcesUtils.getStringContent("instances/usecase-template.json");
    instanceExample = TestResourcesUtils.getStringContent("instances/usecase-instance.jsonld");
  }

  private String instanceEtag;

  @BeforeEach
  public void uploadResources() {
    templateExampleId = uploadTemplate(templateExample);
    instanceExampleId = uploadInstance(instanceExample);
    instanceEtag = currentEtag(TestRequestUrls.forCreatingInstances(getPortNumber(), instanceExampleId), authHeaderValue);
  }

  @AfterEach
  public void removeResources() {
    removeInstance(instanceExampleId);
    removeTemplate(templateExampleId);
  }

  @Test
  public void aStoredLabelWithoutALiteralReturnsTheFieldPathInsteadOfAnRdfDownload() {
    // Seed an older record directly because a normal write now rejects this shape.
    var store = TestUtil.getCedarConfig().getArtifactServerConfig();
    var instances = CedarDataServices.getInstance().getMongoClientFactoryForDocuments().getClient()
        .getDatabase(store.getDatabaseName()).getCollection(store.getMongoCollectionName(CedarResourceType.INSTANCE));
    var malformed = new org.bson.Document("@value", null).append("rdfs:label", "Personal");
    assertEquals(1, instances.updateOne(Filters.eq(LinkedData.ID, extractIdFromDocument(instanceExample)),
        Updates.set("Company Name", malformed)).getModifiedCount());

    try (Response response = sendGetRequest(TestRequestUrls.forFindingInstance(getPortNumber(), instanceExampleId,
        OutputFormatType.RDF_NQUAD.getValue()))) {
      assertEquals(400, response.getStatus());
      assertTrue(response.readEntity(String.class).contains("/Company Name"));
    }
  }

  @Test
  public void shouldGetRdfOutput() {
    Response response = sendGetRequest(TestRequestUrls.forFindingInstance(getPortNumber(), instanceExampleId,
        OutputFormatType.RDF_NQUAD.getValue()));
    checkStatusOk(response);
    // Assert header
    assertThat(response.getHeaderString(HttpHeaders.CONTENT_TYPE), is("application/n-quads"));
    assertEquals(instanceEtag.substring(0, instanceEtag.length() - 1) + "-rdf-nquad\"", response.getHeaderString(HttpHeaders.ETAG));
    // N-Quads carry no order, so the statements are compared as a set
    String responseContent = response.readEntity(String.class);
    assertEquals(statements(exportFixture("instances/usecase-instance-export.nq", instanceExampleId)),
        statements(responseContent));
  }

  private static java.util.Set<String> statements(String nquads) {
    return nquads.lines().map(String::strip).filter(line -> !line.isEmpty())
        .collect(java.util.stream.Collectors.toCollection(java.util.TreeSet::new));
  }

  @Test
  public void shouldGetRdfOutputWhenNQuadsIsAccepted() {
    Response response = sendGetRequest(TestRequestUrls.forFindingInstance(getPortNumber(), instanceExampleId,
        OutputFormatType.RDF_NQUAD.getValue()), "application/n-quads");

    checkStatusOk(response);
    assertThat(response.getHeaderString(HttpHeaders.CONTENT_TYPE), is("application/n-quads"));
    assertEquals(instanceEtag.substring(0, instanceEtag.length() - 1) + "-rdf-nquad\"", response.getHeaderString(HttpHeaders.ETAG));
  }

  /**
   * An update that breaks the instance is refused, and the stored artifact is left as it was.
   *
   * <p>This used to switch validation on by reflection, because it was switchable —
   * {@code CEDAR_VALIDATION_ENABLED} — and the test could not assume the environment it ran in had it
   * on. Validation is unconditional now, so the test says what it always meant to: an artifact the
   * model rejects does not reach storage.
   */
  @Test
  public void shouldRejectAnUpdateThatBreaksTheInstance() {
    String instanceUrl = TestRequestUrls.forCreatingInstances(getPortNumber(), instanceExampleId);
    JsonNode storedInstance = sendGetRequest(instanceUrl).readEntity(JsonNode.class);
    ((ObjectNode) storedInstance).remove("Company Name");

    Response updateResponse = testClient.target(instanceUrl)
        .request()
        .header(HttpHeaders.AUTHORIZATION, authHeaderValue)
        .header(HttpHeaders.IF_MATCH, currentEtag(instanceUrl, authHeaderValue))
        .put(Entity.json(storedInstance));

    assertEquals(Response.Status.BAD_REQUEST.getStatusCode(), updateResponse.getStatus());
    assertEquals("false", updateResponse.getHeaderString(HEADER_CEDAR_VALIDATION_STATUS));
    JsonNode unchangedInstance = sendGetRequest(instanceUrl).readEntity(JsonNode.class);
    assertNotNull(unchangedInstance.get("Company Name"));
  }
}
