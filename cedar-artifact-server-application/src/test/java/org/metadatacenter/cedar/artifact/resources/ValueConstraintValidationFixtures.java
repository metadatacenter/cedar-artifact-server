package org.metadatacenter.cedar.artifact.resources;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import org.junit.jupiter.api.Assertions;
import org.metadatacenter.artifacts.model.core.ElementSchemaArtifact;
import org.metadatacenter.artifacts.model.core.FieldSchemaArtifact;
import org.metadatacenter.artifacts.model.core.TemplateSchemaArtifact;
import org.metadatacenter.artifacts.model.reader.ArtifactSourceParser;
import org.metadatacenter.artifacts.model.reader.JsonValueConstraintReader;
import org.metadatacenter.artifacts.model.reader.YamlArtifactReader;
import org.metadatacenter.artifacts.model.renderer.JsonArtifactRenderer;
import org.metadatacenter.artifacts.model.valueconstraint.MapValueConstraintResolver;
import org.metadatacenter.artifacts.model.valueconstraint.ValueConstraintArtifact;
import org.metadatacenter.artifacts.model.valueconstraint.ValueConstraintProjection;
import org.metadatacenter.artifacts.model.valueconstraint.ValueConstraintResolver;
import org.metadatacenter.constant.LinkedData;
import org.metadatacenter.util.json.JsonMapper;

import java.io.IOException;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.util.List;

/**
 * Canonical value-constraint and bound-schema JSON builders for {@link CommandResource} validation tests.
 * Uses the real artifact-library readers, projection and renderers so every bound fixture is authentic.
 */
final class ValueConstraintValidationFixtures {

  static final String TEXT_ID =
      "https://repo.metadatacenter.org/value-constraints/10000000-0000-4000-8000-000000000001";
  static final String NUMERIC_ID =
      "https://repo.metadatacenter.org/value-constraints/10000000-0000-4000-8000-000000000002";
  static final String BRANCH_ID =
      "https://repo.metadatacenter.org/value-constraints/10000000-0000-4000-8000-000000000003";

  private static final String DEFINITIONS = "value-constraints/definitions/";

  private ValueConstraintValidationFixtures() {
  }

  static String resourceText(String classpathPath) throws IOException {
    try (InputStream in = ValueConstraintValidationFixtures.class.getClassLoader().getResourceAsStream(classpathPath)) {
      Assertions.assertNotNull(in, "missing test resource " + classpathPath);
      return new String(in.readAllBytes(), StandardCharsets.UTF_8);
    }
  }

  static ObjectNode definitionJson(String name) throws IOException {
    return (ObjectNode) JsonMapper.STRICT_MAPPER.readTree(resourceText(DEFINITIONS + name));
  }

  static ObjectNode sampleCrudJson(String name) throws IOException {
    return (ObjectNode) JsonMapper.STRICT_MAPPER.readTree(resourceText("crud/" + name));
  }

  static ObjectNode boundTextFieldJson() throws IOException {
    return (ObjectNode) JsonMapper.STRICT_MAPPER.readTree(resourceText("value-constraints/bound/text.json"));
  }

  /** A valid unminted draft value constraint: null @id, version 0.0.1, status bibo:draft. */
  static ObjectNode draftTextDefinitionJson() throws IOException {
    ObjectNode doc = definitionJson("text.json");
    doc.putNull(LinkedData.ID);
    doc.put("pav:version", "0.0.1");
    doc.put("bibo:status", "bibo:draft");
    return doc;
  }

  /** A valid unpinned floating coded branch draft (no version pin on the branch entry). */
  static ObjectNode floatingBranchDraftJson() throws IOException {
    ObjectNode doc = definitionJson("branch.json");
    doc.putNull(LinkedData.ID);
    doc.put("pav:version", "0.0.1");
    doc.put("bibo:status", "bibo:draft");
    ObjectNode branch = (ObjectNode) doc.path("_valueConstraints").path("values").get(0);
    branch.remove("version");
    return doc;
  }

  /** A valid coded value constraint covering branch, class and ontology operands. */
  static ObjectNode codedMixedOperandsDefinitionJson() throws IOException {
    ObjectNode doc = definitionJson("branch.json");
    ArrayNode values = (ArrayNode) doc.at("/_valueConstraints/values");

    ObjectNode cls = values.addObject();
    cls.put("type", "class");
    cls.put("sourceAcronym", "CL");
    cls.put("termIri", "http://purl.obolibrary.org/obo/CL_0000540");
    cls.put("termType", "class");
    cls.put("termLabel", "neuron");

    ObjectNode ontology = values.addObject();
    ontology.put("type", "ontology");
    ontology.put("sourceAcronym", "CL");
    ontology.put("sourceName", "Cell Ontology");
    ontology.put("sourceUri", "https://data.bioontology.org/ontologies/CL");

    return doc;
  }

  private static ValueConstraintResolver publishedFixturesResolver() throws IOException {
    JsonValueConstraintReader reader = new JsonValueConstraintReader();
    ValueConstraintArtifact text = reader.readValueConstraintArtifact(definitionJson("text.json"));
    ValueConstraintArtifact numeric = reader.readValueConstraintArtifact(definitionJson("numeric.json"));
    ValueConstraintArtifact branch = reader.readValueConstraintArtifact(definitionJson("branch.json"));
    return MapValueConstraintResolver.of(List.of(text, numeric, branch));
  }

  /** A canonical bound 1.7.0 numeric field projected from numeric.json. */
  static ObjectNode boundNumericFieldJson() throws IOException {
    String yaml = """
        type: numeric-field
        name: Cell viability after thawing
        description: Report viable cells as a percentage.
        constraint:
          id: %s
          version: 1.3.3
        """.formatted(NUMERIC_ID);
    FieldSchemaArtifact unresolved = new YamlArtifactReader(true)
        .readFieldSchemaArtifact(ArtifactSourceParser.yaml(yaml));
    FieldSchemaArtifact resolved = ValueConstraintProjection.resolve(unresolved, publishedFixturesResolver());
    return new JsonArtifactRenderer().renderFieldSchemaArtifact(resolved);
  }

  /** A canonical bound 1.7.0 controlled-term field projected from branch.json. */
  static ObjectNode boundControlledTermFieldJson() throws IOException {
    String yaml = """
        type: controlled-term-field
        name: Cell type
        description: Identify the epithelial cell type observed in the specimen.
        constraint:
          id: %s
          version: 1.0.0
        """.formatted(BRANCH_ID);
    FieldSchemaArtifact unresolved = new YamlArtifactReader(true)
        .readFieldSchemaArtifact(ArtifactSourceParser.yaml(yaml));
    FieldSchemaArtifact resolved = ValueConstraintProjection.resolve(unresolved, publishedFixturesResolver());
    return new JsonArtifactRenderer().renderFieldSchemaArtifact(resolved);
  }

  /** A canonical bound 1.7.0 controlled-term field carrying a coded defaultValue for semantic verification tests. */
  static ObjectNode boundControlledTermFieldWithDefaultJson() throws IOException {
    ObjectNode field = boundControlledTermFieldJson();
    ObjectNode constraints = (ObjectNode) field.get("_valueConstraints");
    ObjectNode defaultValue = constraints.putObject("defaultValue");
    defaultValue.put("termUri", "http://purl.obolibrary.org/obo/CL_0000066");
    defaultValue.put("rdfs:label", "epithelial cell");
    return field;
  }

  /** A canonical 1.7.0 template element containing a bound text field projected from text.json. */
  static ObjectNode elementWithBoundFieldJson() throws IOException {
    String yaml = """
        type: element
        name: Specimen collection
        description: Collection metadata.
        version: 0.0.1
        status: draft
        modelVersion: 1.7.0
        children:
          - key: specimenId
            type: text-field
            name: Specimen ID at collection
            description: Enter the identifier on the collection tube.
            configuration:
              propertyIri: https://schema.metadatacenter.org/properties/specimenId
            constraint:
              id: %s
              version: 1.2.2
        """.formatted(TEXT_ID);
    ElementSchemaArtifact unresolved = new YamlArtifactReader(false)
        .readElementSchemaArtifact(ArtifactSourceParser.yaml(yaml));
    ElementSchemaArtifact resolved = ValueConstraintProjection.resolve(unresolved, publishedFixturesResolver());
    return new JsonArtifactRenderer().renderElementSchemaArtifact(resolved);
  }

  /** A canonical 1.7.0 template containing a bound text field projected from text.json. */
  static ObjectNode templateWithBoundFieldJson() throws IOException {
    String yaml = """
        type: template
        name: Specimen study
        description: Study template with a bound specimen identifier field.
        version: 0.0.1
        status: draft
        modelVersion: 1.7.0
        children:
          - key: specimenId
            type: text-field
            name: Specimen ID at collection
            description: Enter the identifier on the collection tube.
            configuration:
              propertyIri: https://schema.metadatacenter.org/properties/specimenId
            constraint:
              id: %s
              version: 1.2.2
        """.formatted(TEXT_ID);
    TemplateSchemaArtifact unresolved = new YamlArtifactReader(false)
        .readTemplateSchemaArtifact(ArtifactSourceParser.yaml(yaml));
    TemplateSchemaArtifact resolved = ValueConstraintProjection.resolve(unresolved, publishedFixturesResolver());
    return new JsonArtifactRenderer().renderTemplateSchemaArtifact(resolved);
  }

  static boolean hasFindingCode(JsonNode report, String code) {
    JsonNode findings = report.path("findings");
    if (!findings.isArray()) {
      return false;
    }
    for (JsonNode finding : findings) {
      if (code.equals(finding.path("code").asText())) {
        return true;
      }
    }
    return false;
  }
}
