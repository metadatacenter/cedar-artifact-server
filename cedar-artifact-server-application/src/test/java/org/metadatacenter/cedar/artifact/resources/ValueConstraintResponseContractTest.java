package org.metadatacenter.cedar.artifact.resources;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import jakarta.ws.rs.client.Entity;
import jakarta.ws.rs.core.HttpHeaders;
import jakarta.ws.rs.core.Response;
import org.jspecify.annotations.Nullable;
import org.junit.jupiter.api.Assertions;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.metadatacenter.constant.LinkedData;
import org.metadatacenter.util.json.JsonMapper;
import org.metadatacenter.util.test.OpenApiResponseContract;

import java.io.IOException;

/**
 * Real value-constraint responses of this server, as the embedded store answers them, satisfy the schemas the
 * generated OpenAPI document gives them: a draft, a published revision read by its exact version, a composed
 * definition, the write answers and a listing page. Every response schema in the document compiles, so a
 * validator can judge a response at all.
 */
public class ValueConstraintResponseContractTest extends ValueConstraintRestSupport {

  private static final String PIN = "b".repeat(64);
  private static final String ONE = "/value-constraints/{id}";

  private OpenApiResponseContract contract;

  @BeforeAll
  public void readContract() throws IOException {
    contract = OpenApiResponseContract.ofService(getClass());
  }

  @Test
  public void everyResponseSchemaCompiles() {
    contract.assertEveryResponseSchemaCompiles();
  }

  @Test
  public void aDraftAPublishedRevisionAndTheirWriteAnswersSatisfyTheContract() throws Exception {
    Response created = asAuthor(route()).post(Entity.json(newDraftJson().toString()));
    assertStatus(201, created);
    JsonNode draft = json(created);
    contract.assertSatisfied("post", "/value-constraints", 201, draft);
    String id = draft.path(LinkedData.ID).asText();

    Response read = asAuthor(route(id)).get();
    assertStatus(200, read);
    contract.assertSatisfied("get", ONE, 200, json(read));

    ObjectNode publication = draft.deepCopy();
    publication.put("bibo:status", "bibo:published").put("pav:version", "1.0.0");
    Response published = asAuthor(route(id) + "?" + TRANSITION + "=publish")
        .header(HttpHeaders.IF_MATCH, created.getHeaderString(HttpHeaders.ETAG)).put(Entity.json(publication.toString()));
    assertStatus(200, published);
    contract.assertSatisfied("put", ONE, 200, json(published));

    Response exact = asAuthor(route(id) + "?exact_version=1.0.0").get();
    assertStatus(200, exact);
    JsonNode exactBody = json(exact);
    Assertions.assertEquals("bibo:published", exactBody.path("bibo:status").asText());
    contract.assertSatisfied("get", ONE, 200, exactBody);

    ObjectNode successor = newDraftJson();
    successor.put("pav:version", "1.1.0").put("pav:previousVersion", id);
    Response drafted = asAuthor(route() + "?" + TRANSITION + "=successor").post(Entity.json(successor.toString()));
    assertStatus(201, drafted);
    contract.assertSatisfied("post", "/value-constraints", 201, json(drafted));
  }

  /** A composed definition, whose rules hold a reference, an intersection and an exclusion, satisfies it too. */
  @Test
  public void aComposedDefinitionSatisfiesTheContractAndWouldFailTheSchemaArtifactOne() throws Exception {
    ObjectNode cells = coded("Contract cells", list(classOperand("9000301")), null);
    Response cellsDraft = asAuthor(route()).post(Entity.json(cells.toString()));
    assertStatus(201, cellsDraft);
    JsonNode cellsBody = json(cellsDraft);
    ObjectNode cellsPublication = cellsBody.deepCopy();
    cellsPublication.put("bibo:status", "bibo:published").put("pav:version", "1.0.0");
    String cellsId = cellsBody.path(LinkedData.ID).asText();
    assertStatus(200, asAuthor(route(cellsId) + "?" + TRANSITION + "=publish")
        .header(HttpHeaders.IF_MATCH, cellsDraft.getHeaderString(HttpHeaders.ETAG))
        .put(Entity.json(cellsPublication.toString())));

    ObjectNode intersection = JsonMapper.MAPPER.createObjectNode().put("type", "intersection");
    intersection.putArray("of").add(classOperand("9000302")).add(classOperand("9000303"));
    ObjectNode reference = JsonMapper.MAPPER.createObjectNode().put("type", "reference").put("id", cellsId)
        .put("version", "1.0.0");
    ObjectNode composed = coded("Contract composed", list(reference, intersection), list(classOperand("9000304")));
    Response created = asAuthor(route()).post(Entity.json(composed.toString()));
    assertStatus(201, created);
    String id = json(created).path(LinkedData.ID).asText();

    Response read = asAuthor(route(id)).get();
    assertStatus(200, read);
    JsonNode body = json(read);
    Assertions.assertEquals(composed.get("_valueConstraints"), body.get("_valueConstraints"));
    contract.assertSatisfied("get", ONE, 200, body);
    Assertions.assertNotNull(contract.componentProblem("SchemaArtifactDocument", body),
        "a value constraint is not a schema artifact, and the old schema refused it");

    Response page = asAuthor(route() + "?summary=false&limit=50").get();
    assertStatus(200, page);
    contract.assertSatisfied("get", "/value-constraints", 200, json(page));
    Response summaries = asAuthor(route() + "?limit=50").get();
    assertStatus(200, summaries);
    contract.assertSatisfied("get", "/value-constraints", 200, json(summaries));
  }

  private static ObjectNode classOperand(String code) {
    ObjectNode operand = JsonMapper.MAPPER.createObjectNode();
    operand.put("type", "class");
    operand.put("sourceAcronym", "CL");
    operand.put("sourceSystem", "bioportal");
    operand.put("termIri", "http://purl.obolibrary.org/obo/CL_" + code);
    operand.put("termType", "class");
    operand.put("termLabel", "cell " + code);
    operand.putObject("version").put("id", PIN).put("effectiveDate", "2026-07-01")
        .put("declaredVersion", "2026-07-01");
    return operand;
  }

  private static ArrayNode list(ObjectNode... operands) {
    ArrayNode array = JsonMapper.MAPPER.createArrayNode();
    for (ObjectNode operand : operands) {
      array.add(operand);
    }
    return array;
  }

  private static ObjectNode coded(String name, ArrayNode values, @Nullable ArrayNode exclude) throws IOException {
    ObjectNode body = newDraftJson();
    body.put("schema:name", name).put("schema:description", name + ".");
    ObjectNode rules = body.putObject("_valueConstraints");
    rules.put("datatype", "iri");
    rules.set("values", values);
    if (exclude != null) {
      rules.set("exclude", exclude);
    }
    return body;
  }
}
