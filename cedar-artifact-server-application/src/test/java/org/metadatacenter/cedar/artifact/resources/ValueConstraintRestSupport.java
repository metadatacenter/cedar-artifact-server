package org.metadatacenter.cedar.artifact.resources;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.mongodb.client.MongoClient;
import com.mongodb.client.MongoCollection;
import jakarta.ws.rs.client.Entity;
import jakarta.ws.rs.client.Invocation;
import jakarta.ws.rs.core.HttpHeaders;
import jakarta.ws.rs.core.MediaType;
import jakarta.ws.rs.core.Response;
import org.bson.Document;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Assertions;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.BeforeEach;
import org.metadatacenter.bridge.CedarDataServices;
import org.metadatacenter.cedar.artifact.resources.rest.AbstractRestTest;
import org.metadatacenter.cedar.artifact.resources.utils.TestUtil;
import org.metadatacenter.config.MongoConfig;
import org.metadatacenter.constant.LinkedData;
import org.metadatacenter.model.CedarResourceType;
import org.metadatacenter.server.dao.ArtifactWithRevision;
import org.metadatacenter.server.service.ValueConstraintService;
import org.metadatacenter.server.service.mongodb.ValueConstraintServiceMongoDB;
import org.metadatacenter.util.json.JsonMapper;
import org.metadatacenter.util.mongo.MongoUtils;

import java.io.IOException;
import java.io.InputStream;
import java.net.URLEncoder;
import java.nio.charset.StandardCharsets;
import java.util.Map;

import static jakarta.ws.rs.core.HttpHeaders.AUTHORIZATION;

/** Embedded authorization, persistence and fixture helpers shared by definition write tests. */
abstract class ValueConstraintRestSupport extends AbstractRestTest {

  private boolean previousWrites;
  private static final String FIXTURES = "value-constraints/definitions/";
  static final String TRANSITION = "value_constraint_transition";

  MongoCollection<Document> collection;
  ValueConstraintService<String, JsonNode> service;

  @BeforeAll
  public void provision() {
    MongoConfig mongoConfig = TestUtil.getCedarConfig().getArtifactServerConfig();
    MongoClient client = CedarDataServices.getInstance().getMongoClientFactoryForDocuments().getClient();
    String collectionName = mongoConfig.getMongoCollectionName(CedarResourceType.VALUE_CONSTRAINT);
    collection = client.getDatabase(mongoConfig.getDatabaseName()).getCollection(collectionName);
    clearTestDocuments();
    service = new ValueConstraintServiceMongoDB(client, mongoConfig.getDatabaseName(), collectionName);
  }

  @AfterAll
  public void unprovision() {
    if (collection != null) {
      clearTestDocuments();
    }
  }

  @BeforeEach
  public void enableDefinitionWrites() {
    previousWrites = TestUtil.getCedarConfig().getValueConstraintFeatures().isDefinitionWrites();
    definitionWrites(true);
  }

  @AfterEach
  public void restoreConfiguredFeatures() {
    definitionWrites(previousWrites);
  }

  static void definitionWrites(boolean enabled) {
    try {
      JsonMapper.MAPPER.updateValue(TestUtil.getCedarConfig().getValueConstraintFeatures(),
          Map.of("definitionWrites", enabled));
    } catch (IOException e) {
      throw new AssertionError(e);
    }
  }

  private void clearTestDocuments() {
    collection.deleteMany(new Document());
    MongoConfig mongoConfig = TestUtil.getCedarConfig().getArtifactServerConfig();
    CedarDataServices.getInstance().getMongoClientFactoryForDocuments().getClient()
        .getDatabase(mongoConfig.getDatabaseName())
        .getCollection(collection.getNamespace().getCollectionName() + "_revision_history")
        .deleteMany(new Document());
  }

  static String fixture(String name) throws IOException {
    try (InputStream in = ValueConstraintRestSupport.class.getClassLoader()
        .getResourceAsStream(FIXTURES + name)) {
      Assertions.assertNotNull(in, "missing fixture " + name);
      return new String(in.readAllBytes(), StandardCharsets.UTF_8);
    }
  }

  static ObjectNode newDraftJson() throws IOException {
    ObjectNode body = (ObjectNode) JsonMapper.STRICT_MAPPER.readTree(fixture("text.json"));
    body.putNull(LinkedData.ID);
    body.remove("pav:version");
    body.remove("bibo:status");
    return body;
  }

  String route() {
    return baseTestUrl + "/value-constraints";
  }

  String route(String id) {
    return route() + "/" + URLEncoder.encode(id, StandardCharsets.UTF_8);
  }

  Invocation.Builder asAuthor(String url) {
    return testClient.target(url).request(MediaType.APPLICATION_JSON).header(AUTHORIZATION, authHeaderTestUser1);
  }

  static JsonNode json(Response response) throws IOException {
    response.bufferEntity();
    return JsonMapper.STRICT_MAPPER.readTree(response.readEntity(String.class));
  }

  static void assertStatus(int expected, Response response) {
    response.bufferEntity();
    if (response.getStatus() != expected) {
      Assertions.fail("expected " + expected + " but was " + response.getStatus() + ": "
          + response.readEntity(String.class));
    }
  }

  JsonNode stored(String id) throws IOException {
    ArtifactWithRevision<JsonNode> revision = snapshot(id);
    Assertions.assertNotNull(revision, "nothing is stored under " + id);
    return revision.content();
  }

  long storedCount() {
    return collection.countDocuments();
  }

  ArtifactWithRevision<JsonNode> snapshot(String id) throws IOException {
    ArtifactWithRevision<JsonNode> snapshot = service.findValueConstraintWithRevision(id);
    if (snapshot != null) {
      MongoUtils.removeIdField(snapshot.content());
    }
    return snapshot;
  }

  record Draft(JsonNode document, String etag) {
    String id() {
      return document.path(LinkedData.ID).asText();
    }
  }

  Draft createTextDraft() throws IOException {
    Response response = asAuthor(route()).post(Entity.json(newDraftJson().toString()));
    assertStatus(201, response);
    return new Draft(json(response), response.getHeaderString(HttpHeaders.ETAG));
  }

}
