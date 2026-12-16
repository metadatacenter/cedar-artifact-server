package org.metadatacenter.cedar.artifact.resources;

import com.fasterxml.jackson.databind.node.ObjectNode;
import org.junit.jupiter.api.Test;
import org.metadatacenter.artifacts.model.reader.ArtifactSourceParser;
import org.metadatacenter.artifacts.model.reader.YamlArtifactReader;
import org.metadatacenter.artifacts.model.renderer.JsonArtifactRenderer;
import org.metadatacenter.artifacts.model.valueconstraint.ValueConstraintProjection;
import org.metadatacenter.model.validation.ValueConstraintBindingValidator;
import org.metadatacenter.model.validation.CedarValidator;

import java.util.List;
import java.util.Optional;

import static org.junit.jupiter.api.Assertions.*;

/** Exercise the validator and the server's read/render gate on the same nested answer. */
class DurationWriteTest {
  static ObjectNode durationRules(ObjectNode template) {
    ObjectNode quantity = (ObjectNode) template.at("/properties/Export Good/properties/Quantity");
    quantity.putObject("_ui").put("inputType", "duration");
    return quantity.putObject("_valueConstraints").put("durationType", "xsd:duration")
        .put("requiredValue", false).put("minValue", "PT0S").put("finestGranularity", "minute");
  }

  @Test
  void aPinnedDefaultMustStillFitWhenTheDefinitionChanges() throws Exception {
    String definition = """
        type: value-constraint
        name: Visit duration
        description: Elapsed time.
        id: https://repo.metadatacenter.org/value-constraints/40000000-0000-4000-8000-000000000042
        version: 1.2.2
        status: published
        modelVersion: 1.7.0
        datatype: xsd:duration
        minValue: PT0S
        finestGranularity: minute
        """;
    ObjectNode source = ValueConstraintCodec.requestBodyToJson(definition, true);
    var revision = ValueConstraintCodec.read(source);
    var unresolved = new YamlArtifactReader(true).readFieldSchemaArtifact(ArtifactSourceParser.yaml("""
        type: duration-field
        name: Visit
        description: Enter elapsed time.
        constraint:
          id: https://repo.metadatacenter.org/value-constraints/40000000-0000-4000-8000-000000000042
          version: 1.2.2
        default: PT90M
        """));
    var bound = ValueConstraintProjection.resolve(unresolved, id -> Optional.of(revision));
    ObjectNode field = new JsonArtifactRenderer().renderFieldSchemaArtifact(bound);
    assertTrue(ValueConstraintBindingValidator.verifyBindingAgainstSource(field, source, "").isEmpty());
    assertEquals("PT90M", field.at("/_valueConstraints/defaultValue").asText());
    ObjectNode changed = field.deepCopy();
    changed.withObject("/_valueConstraints").put("finestGranularity", "second");
    assertTrue(ValueConstraintBindingValidator.verifyBindingAgainstSource(changed, source, "").stream()
        .anyMatch(f -> f.code().equals("bindingSnapshotMismatch")));

    ObjectNode next = ValueConstraintCodec.requestBodyToJson(definition.replace("0042", "0043")
        .replace("1.2.2", "1.2.3").replace("minute", "hour"), true);
    ObjectNode rebound = field.deepCopy();
    rebound.withObject("/_valueConstraintRef").put("id", next.path("@id").asText()).put("version", "1.2.3");
    rebound.withObject("/_valueConstraints").put("finestGranularity", "hour");
    assertTrue(ValueConstraintBindingValidator.verifyBindingAgainstSource(rebound, next, "").stream()
        .anyMatch(f -> f.code().equals("durationGranularity")));
    rebound.withObject("/_valueConstraints").put("defaultValue", "PT120M");
    assertTrue(ValueConstraintBindingValidator.verifyBindingAgainstSource(rebound, next, "").isEmpty());
    assertEquals("1.2.2", field.at("/_valueConstraintRef/version").asText());
    assertEquals("PT90M", field.at("/_valueConstraints/defaultValue").asText());
  }

  @Test
  void inlineAndPinnedSnapshotsGiveIdenticalSaveDecisions() throws Exception {
    CedarValidator validator = new CedarValidator();
    for (boolean bound : List.of(false, true)) {
      ObjectNode template = ArtifactSourceParser.json(TestResourcesUtils.getStringContent("instances/usecase-template.json"));
      ObjectNode instance = ArtifactSourceParser.json(TestResourcesUtils.getStringContent("instances/usecase-instance.jsonld"));
      ObjectNode rules = durationRules(template);
      if (bound) {
        ObjectNode element = (ObjectNode) template.at("/properties/Export Good");
        ObjectNode field = (ObjectNode) element.at("/properties/Quantity");
        for (ObjectNode node : List.of(template, element, field)) node.put("schema:schemaVersion", "1.7.0");
        field.putObject("_valueConstraintRef")
            .put("id", "https://repo.metadatacenter.org/value-constraints/40000000-0000-4000-8000-000000000042")
            .put("version", "1.2.2");
      }
      var schema = validator.validateTemplate(template);
      assertTrue(schema.canSave(), () -> schema.getErrors().toString());
      ObjectNode answer = (ObjectNode) instance.at("/Export Good/Quantity");
      answer.put("@type", "xsd:duration");
      for (String value : List.of("PT0S", "PT90M", "PT5400S", "PT1H30M", "P42D")) {
        answer.put("@value", value);
        check(validator, template, instance, true, null);
      }
      answer.put("@value", "-P2D");
      check(validator, template, instance, true, "minValue");
      answer.put("@value", "PT30S");
      check(validator, template, instance, true, "durationGranularity");
      rules.put("maxValue", "P1M");
      answer.put("@value", "P30D");
      check(validator, template, instance, true, "maxValue");
      answer.put("@value", "PT1.5H");
      check(validator, template, instance, false, "durationType");
      answer.putNull("@value");
      check(validator, template, instance, true, null);
      rules.put("requiredValue", true);
      check(validator, template, instance, true, "required");
    }
  }

  private static void check(CedarValidator validator, ObjectNode template, ObjectNode instance,
                            boolean savable, String finding) throws Exception {
    ObjectNode before = instance.deepCopy();
    var report = AbstractArtifactServerResource.withModelVerdict(validator.validateTemplateInstance(instance, template),
        instance, (reader, body) -> reader.readTemplateInstanceArtifact(body), AbstractArtifactServerResource.RENDERINGS);
    assertEquals(finding == null, report.isValid(), () -> report.getFindings().toString());
    assertEquals(savable, report.canSave(), () -> report.getErrors().toString());
    if (finding != null) assertTrue(report.getFindings().stream().anyMatch(f -> finding.equals(f.code())),
        () -> report.getFindings().toString());
    assertEquals(before, instance);
  }
}
