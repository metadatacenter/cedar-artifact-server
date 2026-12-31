package org.metadatacenter.cedar.artifact.resources;

import com.fasterxml.jackson.databind.JsonNode;
import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpServer;
import io.dropwizard.testing.DropwizardTestSupport;
import io.dropwizard.testing.ResourceHelpers;
import jakarta.ws.rs.client.Client;
import jakarta.ws.rs.client.ClientBuilder;
import jakarta.ws.rs.client.Entity;
import jakarta.ws.rs.core.Response;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.metadatacenter.cedar.artifact.ArtifactServerApplication;
import org.metadatacenter.cedar.artifact.ArtifactServerConfiguration;
import org.metadatacenter.cedar.artifact.resources.utils.TestUtil;
import org.metadatacenter.error.CedarErrorKey;
import org.metadatacenter.util.json.JsonMapper;
import org.metadatacenter.util.test.EmbeddedCedarMongo;
import org.metadatacenter.util.test.TestAuthUtil;

import java.io.IOException;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CopyOnWriteArrayList;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * A schema artifact's controlled-term default is checked against the terminology server before the
 * artifact is stored. A default the terminology server says is outside the field's constraint is refused,
 * and nothing is stored; one it accepts is stored. Templates, elements and fields are each validated by a
 * method of their own, so each kind is written. A write asks the terminology server about each default
 * once, although a template or an element is validated twice.
 */
@Tag("integration")
public class SemanticDefaultOnWriteTest {

  private static final String DEFAULT_TERM = "https://purl.humanatlas.io/vocab/hravs#HRAVS_0000302";
  private static final List<String> CHECKED = new CopyOnWriteArrayList<>();
  private static volatile String verdict = "passed";
  private static final HttpServer TERMINOLOGY;

  static {
    try {
      TERMINOLOGY = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
    } catch (IOException e) {
      throw new IllegalStateException("Could not bind the stub terminology server", e);
    }
    TERMINOLOGY.createContext("/bioportal/validate-term", SemanticDefaultOnWriteTest::answer);
    TERMINOLOGY.start();
    EmbeddedCedarMongo.startAndRedirectEnvironment(Map.of(
        "CEDAR_ARTIFACT_HTTP_PORT", "0", "CEDAR_ARTIFACT_ADMIN_PORT", "0",
        "CEDAR_REDIS_PERSISTENT_PORT", "1",
        "CEDAR_TERMINOLOGY_SERVER_HOST", "127.0.0.1",
        "CEDAR_TERMINOLOGY_HTTP_PORT", Integer.toString(TERMINOLOGY.getAddress().getPort()),
        "CEDAR_BRIDGE_SERVER_HOST", "127.0.0.1", "CEDAR_BRIDGE_HTTP_PORT", "1"));
  }

  private static final DropwizardTestSupport<ArtifactServerConfiguration> SERVER =
      new DropwizardTestSupport<>(ArtifactServerApplication.class, ResourceHelpers.resourceFilePath("test-config.yml"));
  private static Client testClient;
  private static String userAuthorization;

  @BeforeAll
  static void start() throws Exception {
    SERVER.before();
    var config = TestUtil.getCedarConfig();
    TestAuthUtil.installInMemoryUserService(config);
    userAuthorization = TestAuthUtil.getTestUser1AuthHeader(config);
    testClient = ClientBuilder.newClient();
    testClient.register((jakarta.ws.rs.client.ClientRequestFilter) request ->
        request.getHeaders().putSingle(org.metadatacenter.config.ArtifactServiceConfig.HEADER,
            config.getArtifactService().requireApiKey()));
  }

  @AfterAll
  static void stop() {
    if (testClient != null) testClient.close();
    SERVER.after();
    TERMINOLOGY.stop(0);
  }

  /** Answers a membership check with the verdict the case sets, about the term it was asked about. */
  private static void answer(HttpExchange exchange) throws IOException {
    JsonNode asked = JsonMapper.MAPPER.readTree(exchange.getRequestBody());
    String term = asked.path("termIri").asText();
    CHECKED.add(term);
    String code = verdict.equals("passed") ? "controlledTermVerified" : "controlledTermMembership";
    byte[] body = JsonMapper.MAPPER.createObjectNode().put("status", verdict).put("code", code)
        .put("message", "Checked term").put("iri", term).toString().getBytes(StandardCharsets.UTF_8);
    exchange.getResponseHeaders().set("Content-Type", "application/json");
    exchange.sendResponseHeaders(200, body.length);
    exchange.getResponseBody().write(body);
    exchange.close();
  }

  private static final String FIELD = """
      type: controlled-term-field
      name: Dataset type
      default:
        id: %s
        label: Visium (no probes)
      values:
      - type: branch
        vocabulary:
          acronym: HRAVS
          system: bioportal
          name: HRAVS
        termBaseIri: https://purl.humanatlas.io/vocab/hravs#HRAVS_1000361
        termBaseLabel: Dataset type
        termMaxDepth: 0
      """.formatted(DEFAULT_TERM);

  /** The kind's document, holding the controlled-term field with a default directly or as its child. */
  private static String yaml(String kind) {
    if (kind.equals("template-fields")) {
      return FIELD;
    }
    String type = kind.equals("templates") ? "template" : "element";
    StringBuilder document = new StringBuilder("type: " + type + "\nname: Semantic default " + type
        + "\nchildren:\n  - key: dataset_type\n");
    FIELD.lines().forEach(line -> document.append("    ").append(line).append('\n'));
    return document.toString();
  }

  private static long count(String kind) {
    return switch (kind) {
      case "templates" -> TestUtil.templateService.count();
      case "template-elements" -> TestUtil.templateElementService.count();
      default -> TestUtil.templateFieldService.count();
    };
  }

  @ParameterizedTest(name = "{0}, the terminology server answering {1}")
  @CsvSource({"templates, passed", "templates, failed", "template-elements, passed", "template-elements, failed",
      "template-fields, passed", "template-fields, failed"})
  void aControlledTermDefaultIsStoredOnlyWhenTheTerminologyServerAcceptsIt(String kind, String answered)
      throws Exception {
    verdict = answered;
    CHECKED.clear();
    long before = count(kind);

    String body;
    int status;
    try (Response response = testClient.target("http://localhost:" + SERVER.getLocalPort() + "/" + kind)
        .request("application/json").header("Authorization", userAuthorization)
        .post(Entity.entity(yaml(kind), "application/yaml"))) {
      status = response.getStatus();
      body = response.readEntity(String.class);
    }

    // A template or an element is validated again after its children are given identifiers. The second
    // validation reuses the answer the first received, so the write asks about its one default once.
    assertEquals(List.of(DEFAULT_TERM), CHECKED, "the default was not checked exactly once: " + body);
    if (answered.equals("passed")) {
      assertEquals(201, status, body);
      assertEquals(before + 1, count(kind));
    } else {
      assertEquals(400, status, body);
      assertEquals(CedarErrorKey.INVALID_DATA.getValue(), JsonMapper.MAPPER.readTree(body).path("errorKey").asText(),
          body);
      assertTrue(body.contains("_valueConstraints/defaultValue"), body);
      assertEquals(before, count(kind), "a refused artifact was stored");
    }
  }
}
